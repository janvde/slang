package nl.endevelopment

import codegen.CodeGenerator
import nl.endevelopment.ast.Program
import nl.endevelopment.interpreter.Interpreter
import nl.endevelopment.parser.ASTBuilder
import nl.endevelopment.parser.SlangLexer
import nl.endevelopment.parser.SlangParser
import nl.endevelopment.semantic.TypeChecker
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Execute generated IR directly: Compiler.compile also runs the interpreter, which can hide native bugs. */
class NativeListTest {
    private data class Result(val status: Int, val output: String)

    private val clang = System.getenv("SLANG_TEST_CLANG") ?: "clang"

    private fun parse(source: String): Program {
        val lexer = SlangLexer(CharStreams.fromString(source))
        val parser = SlangParser(CommonTokenStream(lexer))
        val tree = parser.program()
        assertEquals(0, parser.numberOfSyntaxErrors)
        return (ASTBuilder().visit(tree) as Program).also { TypeChecker().check(it) }
    }

    private fun interpret(program: Program): String {
        val output = ByteArrayOutputStream()
        val previous = System.out
        try {
            PrintStream(output).use { stream ->
                System.setOut(stream)
                Interpreter().interpret(program)
            }
        } finally {
            System.setOut(previous)
        }
        return output.toString().replace("\r\n", "\n")
    }

    private fun run(command: List<String>, directory: File): Result {
        val log = File(directory, "process.log")
        val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start()
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly().waitFor()
            throw AssertionError("Timed out running $command")
        }
        return Result(process.exitValue(), log.readText().replace("\r\n", "\n"))
    }

    private fun native(program: Program, optimization: String, allocationFailure: Int? = null): Result {
        val directory = createTempDirectory("slang-native-list-").toFile()
        try {
            val available = try {
                run(listOf(clang, "--version"), directory).status == 0
            } catch (_: java.io.IOException) {
                false
            }
            assumeTrue(available, "Native list tests require clang; set SLANG_TEST_CLANG to its path")
            val ir = File(directory, "program.ll")
            val generator = CodeGenerator()
            try {
                generator.generate(program)
                generator.writeIRToFile(ir.absolutePath)
            } finally {
                generator.dispose()
            }
            val executable = File(directory, "program")
            val command = mutableListOf(clang, optimization, ir.absolutePath, "-o", executable.absolutePath)
            if (allocationFailure != null) {
                // Redirect only the generated IR's malloc calls, leaving libc's own allocations alone.
                ir.writeText(ir.readText().replace("@malloc(", "@slang_test_malloc("))
                val allocator = File(directory, "allocator.c")
                allocator.writeText(
                    """
                    #include <stdlib.h>
                    void *slang_test_malloc(size_t size) {
                        static int calls = 0;
                        if (++calls == $allocationFailure) return NULL;
                        return malloc(size);
                    }
                    """.trimIndent()
                )
                command.add(allocator.absolutePath)
            }
            val compiled = run(command, directory)
            assertEquals(0, compiled.status, "Native compilation failed: ${compiled.output}")
            return run(listOf(executable.absolutePath), directory)
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun assertParity(source: String, expected: String, status: Int = 0) {
        val program = parse(source.trimIndent())
        assertEquals(expected, interpret(program), "Interpreter output")
        for (optimization in listOf("-O0", "-O2")) {
            val result = native(program, optimization)
            assertEquals(status, result.status, "$optimization exit status: ${result.output}")
            assertEquals(expected, result.output, "$optimization native output")
        }
    }

    @Test
    fun returnedListsSurviveLaterCallsAndAliasing() {
        assertParity(
            """
            fn make(seed: Int): List[Int] { return [seed, seed + 1]; }
            fn identity(xs: List[Int]): List[Int] { return xs; }
            let first: List[Int] = make(10);
            let alias: List[Int] = identity(first);
            let second: List[Int] = make(20);
            for (var i: Int = 0; i < 100; i = i + 1) { make(i); }
            print(len(first));
            print(first[0]);
            print(alias[1]);
            print(second[0]);
            """,
            "2\n10\n11\n20\n"
        )
    }

    @Test
    fun listsEscapeThroughMethodsFieldsAndNestedLists() {
        assertParity(
            """
            class Holder(var values: List[String]) {
                fn words(): List[String] { return ["a" + "b", "cd"]; }
            }
            fn holder(): Holder { return Holder(["hello", "world"]); }
            fn nested(seed: Int): List[List[Int]] { return [[seed], [seed + 1]]; }
            let h: Holder = holder();
            let words: List[String] = h.words();
            let matrix: List[List[Int]] = nested(7);
            let other: List[List[Int]] = nested(30);
            print(h.values[1]);
            print(words[0]);
            print(matrix[0][0]);
            print(matrix[1][0]);
            print(other[0][0]);
            """,
            "world\nab\n7\n8\n30\n"
        )
    }

    @Test
    fun scalarAndObjectElementsKeepTheirLayout() {
        assertParity(
            """
            class Point(var x: Int) {}
            fn flags(): List[Bool] { return [true, false]; }
            fn floats(): List[Float] { return [1.5, 2.5]; }
            fn points(): List[Point] { return [Point(4), Point(5)]; }
            let bs: List[Bool] = flags();
            let fs: List[Float] = floats();
            let ps: List[Point] = points();
            if (bs[0] && !(bs[1]) && fs[0] == 1.5 && fs[1] == 2.5) { print(ps[1].x); }
            print(len(bs));
            """,
            "5\n2\n"
        )
    }

    @Test
    fun emptyListsCanEscapeAndReportLength() {
        assertParity(
            """
            fn empty(): List[String] { return []; }
            let xs: List[String] = empty();
            print(len(xs));
            """,
            "0\n"
        )
    }

    @Test
    fun invalidIndicesMatchInterpreterAndStopExecution() {
        for (index in listOf("0 - 1", "2", "2147483647", "0 - 2147483647 - 1")) {
            val value = when (index) {
                "0 - 1" -> "-1"
                "0 - 2147483647 - 1" -> "-2147483648"
                else -> index
            }
            assertParity(
                """
                let xs: List[Int] = [10, 20];
                print(xs[$index]);
                print(999);
                """,
                "Runtime Error: Error at line 2, col 10: List index out of bounds: $value.\n",
                status = 1
            )
        }
    }

    @Test
    fun emptyAndNestedListsRejectInvalidReads() {
        assertParity(
            """
            let xs: List[String] = [];
            print(xs[0]);
            """,
            "Runtime Error: Error at line 2, col 10: List index out of bounds: 0.\n",
            status = 1
        )
        assertParity(
            """
            let xs: List[List[Int]] = [[1]];
            print(xs[0][1]);
            """,
            "Runtime Error: Error at line 2, col 13: List index out of bounds: 1.\n",
            status = 1
        )
    }

    @Test
    fun boundsChecksPreserveEvaluationOrderAndShortCircuiting() {
        assertParity(
            """
            fn values(): List[Int] { print(10); return [42]; }
            fn index(): Int { print(20); return 0; }
            fn bad(): Bool { let xs: List[Int] = []; return xs[0] == 1; }
            print(values()[index()]);
            if (false && bad()) { print(999); }
            if (true || bad()) { print(30); }
            let xs: List[Int] = [1, 2];
            for (var i: Int = 0; i < len(xs); i = i + 1) {
                if (xs[i] > 0 && xs[i] < 3) { print(xs[i]); }
            }
            """,
            "10\n20\n42\n30\n1\n2\n"
        )
    }

    @Test
    fun userFunctionsCannotShadowListRuntimeSymbols() {
        assertParity(
            """
            fn malloc(): Int { return 7; }
            fn exit(): Int { return 8; }
            let xs: List[Int] = [42];
            print(malloc());
            print(exit());
            print(xs[0]);
            print(xs[1]);
            print(999);
            """,
            "7\n8\n42\nRuntime Error: Error at line 7, col 10: List index out of bounds: 1.\n",
            status = 1
        )
    }

    @Test
    fun failedListAllocationsExitWithSourceDiagnostic() {
        val program = parse("let xs: List[Int] = [1]; print(999);")
        for (allocation in listOf(1, 2)) {
            val result = native(program, "-O0", allocationFailure = allocation)
            assertEquals(1, result.status)
            assertEquals(
                "Runtime Error: Error at line 1, col 21: Unable to allocate list storage.\n",
                result.output
            )
        }
        val empty = native(parse("let xs: List[Int] = []; print(999);"), "-O0", allocationFailure = 1)
        assertEquals(1, empty.status)
        assertTrue(empty.output.contains("Unable to allocate list storage."))
    }
}
