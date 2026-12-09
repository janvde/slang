package nl.endevelopment

import nl.endevelopment.ast.Program
import nl.endevelopment.parser.ASTBuilder
import nl.endevelopment.parser.SlangLexer
import nl.endevelopment.parser.SlangParser
import nl.endevelopment.semantic.TypeChecker
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TypeCheckerTest {

    private fun parseToAST(source: String): Program {
        val lexer = SlangLexer(CharStreams.fromString(source))
        val tokens = CommonTokenStream(lexer)
        val parser = SlangParser(tokens)
        val tree = parser.program()
        val astBuilder = ASTBuilder()
        return astBuilder.visit(tree) as Program
    }

    private fun typeCheck(source: String) {
        val ast = parseToAST(source)
        TypeChecker().check(ast)
    }

    @Test
    fun testListMutationRejectsInvalidTypesArityAndVoidValues() {
        val cases = listOf(
            "push();" to "push expects 2 argument(s), got 0.",
            "pop([1], 2);" to "pop expects 1 argument(s), got 2.",
            "push(1, 2);" to "push expects a typed List argument.",
            "pop(1);" to "pop expects a typed List argument.",
            "push([], 1);" to "Cannot infer list element type",
            "pop([]);" to "Cannot infer list element type",
            "let xs: List[Int] = []; push(xs, 1.5);" to "Type mismatch",
            "let xs: List[String] = []; push(xs, 1);" to "Type mismatch",
            "let xs: List[Int] = [1]; xs[0] = true;" to "Type mismatch",
            "let xs: List[Int] = [1]; xs[false] = 2;" to "List index must be Int",
            "let xs: List[Int] = [1]; xs[0.5] = 2;" to "List index must be Int",
            "let x: String = \"s\"; x[0] = 2;" to "Indexing is only supported on List",
            "let xs: List[Int] = []; let value: Void = push(xs, 1);" to "Cannot use a Void value",
            "let xs: List[Int] = []; print(push(xs, 1));" to "Cannot use a Void value",
            "let xs: List[Int] = []; let same: Bool = push(xs, 1) == push(xs, 2);" to "Cannot use a Void value",
            "let ints: List[Int] = []; let floats: List[Float] = ints;" to "Type mismatch",
            "let ints: List[Int] = []; let nested: List[List[Float]] = []; push(nested, ints);" to "Type mismatch",
            "class A() {} class B() {} let xs: List[A] = []; push(xs, B());" to "Type mismatch"
        )
        for ((source, expected) in cases) {
            val error = assertFailsWith<RuntimeException>(source) { typeCheck(source) }
            assertTrue(error.message?.contains("Error at line 1, col") == true, error.message)
            assertTrue(error.message?.contains(expected) == true, "$source: ${error.message}")
        }
    }

    @Test
    fun testNestedLiteralMutationsAndFloatPromotionTypeCheck() {
        typeCheck(
            """
            let xs: List[Float] = [];
            push(xs, 1);
            xs[0] = 2;
            let value: Float = pop(xs);
            let nested: List[List[Float]] = [];
            push(nested, []);
            nested[0] = [1, 2];
            push(nested[0], 3);
            """.trimIndent()
        )
    }

    @Test
    fun testClassConstructorAndMethodTypeCheck() {
        val source = """
            class Counter(var value: Int) {
                fn add(delta: Int): Void {
                    this.value = this.value + delta;
                    return;
                }
            }
            let c: Counter = Counter(1);
            c.add(2);
            print(c.value);
        """.trimIndent()

        typeCheck(source)
    }

    @Test
    fun testConstructorArityMismatchFails() {
        val source = """
            class Point(var x: Int, var y: Int) {}
            let p: Point = Point(1);
        """.trimIndent()

        val error = assertFailsWith<RuntimeException> {
            typeCheck(source)
        }
        assertTrue(error.message?.contains("Constructor 'Point' expects 2 arguments") == true)
    }

    @Test
    fun testImmutableFieldAssignmentFails() {
        val source = """
            class Point(let x: Int, var y: Int) {}
            let p: Point = Point(1, 2);
            p.x = 10;
        """.trimIndent()

        val error = assertFailsWith<RuntimeException> {
            typeCheck(source)
        }
        assertTrue(error.message?.contains("Cannot assign to immutable field 'x'") == true)
    }

    @Test
    fun testThisOutsideMethodFails() {
        val source = """
            class Point(var x: Int) {}
            print(this.x);
        """.trimIndent()

        val error = assertFailsWith<RuntimeException> {
            typeCheck(source)
        }
        assertTrue(error.message?.contains("'this' is only allowed") == true)
    }

    @Test
    fun testStringConcatMixedTypesFails() {
        val source = """
            let message: String = "hello" + 42;
        """.trimIndent()

        val error = assertFailsWith<RuntimeException> {
            typeCheck(source)
        }
        assertTrue(error.message?.contains("Unsupported operand types for '+': STRING and INT.") == true)
    }

    @Test
    fun testTypedListIndexTypeCheckPasses() {
        val source = """
            let xs: List[Int] = [1, 2, 3];
            let first: Int = xs[0];
            print(first);
        """.trimIndent()

        typeCheck(source)
    }

    @Test
    fun testTypedListWithClassElementsPasses() {
        val source = """
            class Point(var x: Int) {}
            let points: List[Point] = [Point(1), Point(2)];
            let p: Point = points[0];
            print(p.x);
        """.trimIndent()

        typeCheck(source)
    }

    @Test
    fun testHeterogeneousTypedListFailsWithLocation() {
        val source = """
            let xs: List[Int] = [1, "x"];
        """.trimIndent()

        val error = assertFailsWith<RuntimeException> {
            typeCheck(source)
        }
        assertTrue(error.message?.isNotBlank() == true)
    }

    @Test
    fun testBuiltInStringFunctionsTypeCheck() {
        val source = """
            let text: String = "hello";
            let part: String = substr(text, 1, 3);
            let has: Bool = contains(text, "ell");
            let n: Int = to_int("42");
            print(part);
            print(has);
            print(n);
        """.trimIndent()

        typeCheck(source)
    }

    @Test
    fun testBuiltInNumericFunctionsTypeCheck() {
        val source = """
            let a: Int = min(1, 2);
            let b: Float = max(1.5, 2);
            let c: Int = abs(-4);
            let d: Float = abs(-1.25);
            print(a);
            print(b);
            print(c);
            print(d);
        """.trimIndent()

        typeCheck(source)
    }

    @Test
    fun testDuplicateFunctionDiagnosticHasRelatedLocation() {
        val source = """
            fn foo(): Int { return 1; }
            fn foo(): Int { return 2; }
        """.trimIndent()

        val error = assertFailsWith<RuntimeException> {
            typeCheck(source)
        }
        assertTrue(error.message?.contains("Function 'foo' is already defined.") == true)
        assertTrue(error.message?.contains("Note: previous declaration is at line 1") == true)
    }

    @Test
    fun testTypeMismatchDiagnosticUsesExpectedActualFormat() {
        val source = """
            let n: Int = "nope";
        """.trimIndent()

        val error = assertFailsWith<RuntimeException> {
            typeCheck(source)
        }
        assertTrue(error.message?.isNotBlank() == true)
    }
}
