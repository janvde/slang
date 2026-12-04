package codegen

import nl.endevelopment.ast.Expr
import nl.endevelopment.ast.SourceLocation
import nl.endevelopment.semantic.Type
import org.bytedeco.javacpp.PointerPointer
import org.bytedeco.llvm.LLVM.*
import org.bytedeco.llvm.global.LLVM.*

/** Lists and their backing arrays live on the heap until process exit. */
internal class ListEmitter(private val state: CodegenContext) {
    fun buildListLiteral(expr: Expr.ListLiteral): LLVMValueRef {
        with(state) {
            val listType = expressionTypes.inferExprType(expr) as? Type.LIST
                ?: throw Exception("List literal must infer to a List type.")
            val elementType = listType.elementType ?: Type.INT
            val elementLLVMType = types.llvmTypeFor(elementType)

            val length = expr.elements.size
            val lenValue = LLVMConstInt(LLVMInt64TypeInContext(context), length.toLong(), 0)
            val dataPtr = if (length == 0) {
                LLVMConstNull(charPtrType)
            } else {
                val arrayType = LLVMArrayType(elementLLVMType, length)
                val arrayPtr = allocate(LLVMSizeOf(arrayType), "list_data", expr.location)
                expr.elements.forEachIndexed { index, element ->
                    val rawElemValue = state.emit(element)
                    val elemType = expressionTypes.inferExprType(element)
                    val elemValue = caster.castValueIfNeeded(rawElemValue, elemType, elementType)
                    val indices = PointerPointer<LLVMValueRef>(2).apply {
                        put(0, LLVMConstInt(LLVMInt32TypeInContext(context), 0, 0))
                        put(1, LLVMConstInt(LLVMInt32TypeInContext(context), index.toLong(), 0))
                    }
                    val elemPtr = LLVMBuildGEP2(
                        builder,
                        arrayType,
                        arrayPtr,
                        indices,
                        2,
                        "list_elem_ptr"
                    )
                    LLVMBuildStore(builder, elemValue, elemPtr)
                }

                val dataIndices = PointerPointer<LLVMValueRef>(2).apply {
                    put(0, LLVMConstInt(LLVMInt32TypeInContext(context), 0, 0))
                    put(1, LLVMConstInt(LLVMInt32TypeInContext(context), 0, 0))
                }
                val rawDataPtr = LLVMBuildGEP2(
                    builder,
                    arrayType,
                    arrayPtr,
                    dataIndices,
                    2,
                    "list_data_ptr"
                )
                LLVMBuildBitCast(builder, rawDataPtr, charPtrType, "list_data_i8")
            }

            val listPtr = allocate(LLVMSizeOf(listStructType), "list_struct", expr.location)
            val lenPtr = LLVMBuildStructGEP2(builder, listStructType, listPtr, 0, "list_len_ptr")
            LLVMBuildStore(builder, lenValue, lenPtr)
            val dataPtrPtr = LLVMBuildStructGEP2(builder, listStructType, listPtr, 1, "list_data_ptr")
            LLVMBuildStore(builder, dataPtr, dataPtrPtr)

            return listPtr
        }
    }

    fun buildListLength(listPtr: LLVMValueRef): LLVMValueRef {
        with(state) {
            val lenPtr = LLVMBuildStructGEP2(builder, listStructType, listPtr, 0, "list_len_ptr")
            val lenVal = LLVMBuildLoad2(builder, LLVMInt64TypeInContext(context), lenPtr, "list_len")
            return LLVMBuildTrunc(builder, lenVal, LLVMInt32TypeInContext(context), "list_len_i32")
        }
    }

    fun buildIndexExpr(expr: Expr.Index): LLVMValueRef {
        with(state) {
            val targetType = expressionTypes.inferExprType(expr.target) as? Type.LIST
                ?: fail(expr.target.location, "Indexing is only supported on List values.")
            val elementType = targetType.elementType ?: Type.INT
            if (expressionTypes.inferExprType(expr.index) != Type.INT) {
                fail(expr.index.location, "List index must be an Int.")
            }

            val listPtr = state.emit(expr.target)
            val indexValue = state.emit(expr.index)
            val index64 = LLVMBuildSExt(builder, indexValue, LLVMInt64TypeInContext(context), "list_index")
            val lenPtr = LLVMBuildStructGEP2(builder, listStructType, listPtr, 0, "list_len_ptr")
            val length = LLVMBuildLoad2(builder, LLVMInt64TypeInContext(context), lenPtr, "list_len")
            // Sign extension makes negative indices large unsigned values, so this also rejects them.
            val inBounds = LLVMBuildICmp(builder, LLVMIntULT, index64, length, "list_in_bounds")
            val parentFunction = LLVMGetBasicBlockParent(LLVMGetInsertBlock(builder))
            val validBlock = LLVMAppendBasicBlockInContext(context, parentFunction, "list_index_valid")
            val errorBlock = LLVMAppendBasicBlockInContext(context, parentFunction, "list_index_error")
            LLVMBuildCondBr(builder, inBounds, validBlock, errorBlock)

            LLVMPositionBuilderAtEnd(builder, errorBlock)
            fatalError(expr.index.location, "List index out of bounds: %d.", indexValue)

            LLVMPositionBuilderAtEnd(builder, validBlock)
            val dataPtrPtr = LLVMBuildStructGEP2(builder, listStructType, listPtr, 1, "list_data_ptr")
            val dataPtrI8 = LLVMBuildLoad2(
                builder,
                charPtrType,
                dataPtrPtr,
                "list_data"
            )
            val dataPtr = LLVMBuildBitCast(
                builder,
                dataPtrI8,
                LLVMPointerType(types.llvmTypeFor(elementType), 0),
                "typed_list_data"
            )
            val elemIndices = PointerPointer<LLVMValueRef>(1).apply {
                put(0, index64)
            }
            val elemPtr = LLVMBuildGEP2(
                builder,
                types.llvmTypeFor(elementType),
                dataPtr,
                elemIndices,
                1,
                "list_elem_ptr"
            )
            return LLVMBuildLoad2(builder, types.llvmTypeFor(elementType), elemPtr, "list_elem")
        }
    }

    private fun allocate(size: LLVMValueRef, name: String, location: SourceLocation): LLVMValueRef {
        with(state) {
            val mallocFn = LLVMGetNamedFunction(module, "malloc") ?: runtime.declareMalloc()
            val args = PointerPointer<LLVMValueRef>(1).apply { put(0, size) }
            val ptr = LLVMBuildCall2(builder, mallocFuncType, mallocFn, args, 1, name)
            val allocated = LLVMBuildICmp(builder, LLVMIntNE, ptr, LLVMConstNull(charPtrType), "list_allocated")
            val parentFunction = LLVMGetBasicBlockParent(LLVMGetInsertBlock(builder))
            val validBlock = LLVMAppendBasicBlockInContext(context, parentFunction, "list_alloc_valid")
            val errorBlock = LLVMAppendBasicBlockInContext(context, parentFunction, "list_alloc_error")
            LLVMBuildCondBr(builder, allocated, validBlock, errorBlock)

            LLVMPositionBuilderAtEnd(builder, errorBlock)
            fatalError(location, "Unable to allocate list storage.")

            LLVMPositionBuilderAtEnd(builder, validBlock)
            return ptr
        }
    }

    /** Emits a terminating runtime error; callers must position the builder on their success path. */
    private fun fatalError(location: SourceLocation, message: String, vararg values: LLVMValueRef) {
        with(state) {
            val format = LLVMBuildGlobalStringPtr(builder, "Runtime Error: ${location.format(message)}\n", "list_error")
            val printfArgs = PointerPointer<LLVMValueRef>((values.size + 1).toLong()).apply {
                put(0, format)
                values.forEachIndexed { index, value -> put((index + 1).toLong(), value) }
            }
            LLVMBuildCall2(builder, printfFuncType, LLVMGetNamedFunction(module, "printf"), printfArgs, values.size + 1, "")

            val exitFn = LLVMGetNamedFunction(module, "exit") ?: runtime.declareExit()
            val exitArgs = PointerPointer<LLVMValueRef>(1).apply {
                put(0, LLVMConstInt(LLVMInt32TypeInContext(context), 1, 0))
            }
            LLVMBuildCall2(builder, LLVMGlobalGetValueType(exitFn), exitFn, exitArgs, 1, "")
            LLVMBuildUnreachable(builder)
        }
    }
}
