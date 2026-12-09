package codegen

import nl.endevelopment.ast.Expr
import nl.endevelopment.ast.SourceLocation
import nl.endevelopment.ast.Stmt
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
            val capacityPtr = LLVMBuildStructGEP2(builder, listStructType, listPtr, 2, "list_capacity_ptr")
            LLVMBuildStore(builder, lenValue, capacityPtr)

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
            val index64 = checkedIndex(listPtr, indexValue, expr.index.location)
            val elemPtr = elementPointer(listPtr, index64, elementType)
            return LLVMBuildLoad2(builder, types.llvmTypeFor(elementType), elemPtr, "list_elem")
        }
    }

    fun buildIndexAssignment(stmt: Stmt.IndexAssignStmt) {
        with(state) {
            val elementType = expressionTypes.inferExprType(Expr.Index(stmt.target, stmt.index, stmt.location))
            if (expressionTypes.inferExprType(stmt.index) != Type.INT) {
                fail(stmt.index.location, "List index must be an Int.")
            }
            val listPtr = state.emit(stmt.target)
            val index = state.emit(stmt.index)
            val rawValue = state.emit(stmt.expr)
            val value = caster.castValueIfNeeded(rawValue, expressionTypes.inferExprType(stmt.expr), elementType)
            // Evaluate the RHS before checking bounds or deriving a data pointer: it may resize this list.
            val index64 = checkedIndex(listPtr, index, stmt.index.location)
            LLVMBuildStore(builder, value, elementPointer(listPtr, index64, elementType))
        }
    }

    fun buildPush(expr: Expr.Call): LLVMValueRef {
        with(state) {
            val elementType = mutationElementType(expr)
            val listPtr = state.emit(expr.args[0])
            val rawValue = state.emit(expr.args[1])
            val value = caster.castValueIfNeeded(rawValue, expressionTypes.inferExprType(expr.args[1]), elementType)
            val lenPtr = fieldPointer(listPtr, 0, "list_len_ptr")
            val length = loadSize(lenPtr, "list_len")
            val maxLength = sizeConstant(Int.MAX_VALUE.toLong())
            guard(LLVMBuildICmp(builder, LLVMIntULT, length, maxLength, "list_can_append"), expr.location, "List size limit exceeded.")
            val capPtr = fieldPointer(listPtr, 2, "list_capacity_ptr")
            val capacity = loadSize(capPtr, "list_capacity")
            val parent = LLVMGetBasicBlockParent(LLVMGetInsertBlock(builder))
            val growBlock = LLVMAppendBasicBlockInContext(context, parent, "list_grow")
            val appendBlock = LLVMAppendBasicBlockInContext(context, parent, "list_append")
            LLVMBuildCondBr(builder, LLVMBuildICmp(builder, LLVMIntEQ, length, capacity, "list_full"), growBlock, appendBlock)

            LLVMPositionBuilderAtEnd(builder, growBlock)
            val doubled = LLVMBuildMul(builder, capacity, sizeConstant(2), "list_doubled_capacity")
            val capped = LLVMBuildSelect(builder, LLVMBuildICmp(builder, LLVMIntUGT, doubled, maxLength, "list_capacity_limit"), maxLength, doubled, "list_capped_capacity")
            val newCapacity = LLVMBuildSelect(builder, LLVMBuildICmp(builder, LLVMIntEQ, capacity, sizeConstant(0), "list_was_empty"), sizeConstant(4), capped, "list_new_capacity")
            val bytes = LLVMBuildMul(builder, newCapacity, LLVMSizeOf(types.llvmTypeFor(elementType)), "list_bytes")
            val dataPtrPtr = fieldPointer(listPtr, 1, "list_data_ptr")
            val oldData = LLVMBuildLoad2(builder, charPtrType, dataPtrPtr, "list_old_data")
            val reallocFn = LLVMGetNamedFunction(module, "realloc")
            val args = PointerPointer<LLVMValueRef>(2).apply { put(0, oldData); put(1, bytes) }
            val newData = LLVMBuildCall2(builder, LLVMGlobalGetValueType(reallocFn), reallocFn, args, 2, "list_resized_data")
            guard(LLVMBuildICmp(builder, LLVMIntNE, newData, LLVMConstNull(charPtrType), "list_resized"), expr.location, "Unable to allocate list storage.")
            LLVMBuildStore(builder, newData, dataPtrPtr)
            LLVMBuildStore(builder, newCapacity, capPtr)
            LLVMBuildBr(builder, appendBlock)

            LLVMPositionBuilderAtEnd(builder, appendBlock)
            LLVMBuildStore(builder, value, elementPointer(listPtr, length, elementType))
            return LLVMBuildStore(builder, LLVMBuildAdd(builder, length, sizeConstant(1), "list_new_len"), lenPtr)
        }
    }

    fun buildPop(expr: Expr.Call): LLVMValueRef {
        with(state) {
            val elementType = mutationElementType(expr)
            val listPtr = state.emit(expr.args[0])
            val lenPtr = fieldPointer(listPtr, 0, "list_len_ptr")
            val length = loadSize(lenPtr, "list_len")
            guard(LLVMBuildICmp(builder, LLVMIntNE, length, sizeConstant(0), "list_not_empty"), expr.location, "Cannot pop an empty list.")
            val lastIndex = LLVMBuildSub(builder, length, sizeConstant(1), "list_last_index")
            val value = LLVMBuildLoad2(builder, types.llvmTypeFor(elementType), elementPointer(listPtr, lastIndex, elementType), "list_popped")
            LLVMBuildStore(builder, lastIndex, lenPtr)
            return value
        }
    }

    private fun mutationElementType(expr: Expr.Call): Type {
        // Validate arity and element compatibility even when codegen is called without the type checker.
        state.expressionTypes.inferExprType(expr)
        return (state.expressionTypes.inferExprType(expr.args[0]) as Type.LIST).elementType!!
    }

    private fun fieldPointer(list: LLVMValueRef, field: Int, name: String): LLVMValueRef =
        LLVMBuildStructGEP2(state.builder, state.listStructType, list, field, name)

    private fun loadSize(ptr: LLVMValueRef, name: String): LLVMValueRef =
        LLVMBuildLoad2(state.builder, LLVMInt64TypeInContext(state.context), ptr, name)

    private fun sizeConstant(value: Long): LLVMValueRef = LLVMConstInt(LLVMInt64TypeInContext(state.context), value, 0)

    private fun checkedIndex(list: LLVMValueRef, index: LLVMValueRef, location: SourceLocation): LLVMValueRef {
        with(state) {
            val index64 = LLVMBuildSExt(builder, index, LLVMInt64TypeInContext(context), "list_index")
            val length = loadSize(fieldPointer(list, 0, "list_len_ptr"), "list_len")
            // Sign extension makes negative indices large unsigned values, so this also rejects them.
            val inBounds = LLVMBuildICmp(builder, LLVMIntULT, index64, length, "list_in_bounds")
            guard(inBounds, location, "List index out of bounds: %d.", index, blockName = "list_index")
            return index64
        }
    }

    private fun elementPointer(listPtr: LLVMValueRef, index64: LLVMValueRef, elementType: Type): LLVMValueRef {
        with(state) {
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
            return elemPtr
        }
    }

    private fun allocate(size: LLVMValueRef, name: String, location: SourceLocation): LLVMValueRef {
        with(state) {
            val mallocFn = LLVMGetNamedFunction(module, "malloc") ?: runtime.declareMalloc()
            val args = PointerPointer<LLVMValueRef>(1).apply { put(0, size) }
            val ptr = LLVMBuildCall2(builder, mallocFuncType, mallocFn, args, 1, name)
            val allocated = LLVMBuildICmp(builder, LLVMIntNE, ptr, LLVMConstNull(charPtrType), "list_allocated")
            guard(allocated, location, "Unable to allocate list storage.", blockName = "list_alloc")
            return ptr
        }
    }

    private fun guard(condition: LLVMValueRef, location: SourceLocation, message: String, vararg values: LLVMValueRef, blockName: String = "list_check") {
        with(state) {
            val parentFunction = LLVMGetBasicBlockParent(LLVMGetInsertBlock(builder))
            val validBlock = LLVMAppendBasicBlockInContext(context, parentFunction, "${blockName}_valid")
            val errorBlock = LLVMAppendBasicBlockInContext(context, parentFunction, "${blockName}_error")
            LLVMBuildCondBr(builder, condition, validBlock, errorBlock)

            LLVMPositionBuilderAtEnd(builder, errorBlock)
            fatalError(location, message, *values)

            LLVMPositionBuilderAtEnd(builder, validBlock)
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
