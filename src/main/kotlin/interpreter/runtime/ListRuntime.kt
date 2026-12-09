package nl.endevelopment.interpreter.runtime

import nl.endevelopment.ast.SourceLocation
import nl.endevelopment.interpreter.Value
import nl.endevelopment.semantic.Type

/** Runtime element checks also support interpreting an AST without a type-checking pass. */
internal object ListRuntime {
    fun typeOf(value: Value): Type = when (value) {
        is Value.IntValue -> Type.INT
        is Value.FloatValue -> Type.FLOAT
        is Value.BoolValue -> Type.BOOL
        is Value.StringValue -> Type.STRING
        is Value.ListValue -> Type.LIST(value.elementType)
        is Value.ObjectValue -> Type.CLASS(value.className)
        Value.VoidValue -> Type.VOID
    }

    fun coerce(value: Value, expected: Type?, location: SourceLocation): Value {
        if (expected == null) return value
        if (expected == Type.FLOAT && value is Value.IntValue) return Value.FloatValue(value.value.toFloat())
        if (expected is Type.LIST && value is Value.ListValue) {
            if (value.elementType == null) {
                value.elementType = expected.elementType
                value.elements.indices.forEach { index ->
                    value.elements[index] = coerce(value.elements[index], expected.elementType, location)
                }
            }
            if (expected.elementType == null || value.elementType == expected.elementType) return value
        } else if (typeOf(value) == expected) {
            return value
        }
        throw RuntimeException(location.format("List element type mismatch: expected $expected, got ${typeOf(value)}."))
    }

    fun checkIndex(list: Value.ListValue, index: Int, location: SourceLocation) {
        if (index < 0 || index >= list.elements.size) {
            throw RuntimeException(location.format("List index out of bounds: $index."))
        }
    }
}
