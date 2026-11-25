package dev.luna5ama.vibris.common

import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ShaderIncludesTest {
    private val header = "#ifndef H\n#define H\nint value;\n#endif"

    private fun resolve(entry: String, vararg headers: Pair<String, String>): String {
        val root = Files.createTempDirectory("vibris-includes-")
        try {
            val program = root.resolve("pass/entry.csh")
            Files.createDirectories(program.parent)
            program.writeText(entry)
            for ((path, source) in headers) {
                val child = root.resolve(path)
                Files.createDirectories(child.parent)
                child.writeText(source)
            }
            return resolveShaderIncludes(program, root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun conditionalIncludesDoNotSuppressLaterBranches() {
        val source = resolve(
            "#if 0\n#include \"/v.glsl\"\n#else\n#include \"../v.glsl\"\n#endif\n#include \"/v.glsl\"",
            "v.glsl" to header,
        )
        assertEquals(3, source.lines().count { it == "int value;" })
    }

    @Test
    fun predefinedGuardDoesNotClaimDependencies() {
        val source = resolve(
            "#define A\n#include \"/a\"\n#include \"/b\"\n#include \"/b\"",
            "a" to "#ifndef A\n#define A\nint hidden;\n#include \"b\"\n#endif",
            "b" to header,
        )
        assertEquals(0, source.lines().count { it == "int hidden;" })
        assertEquals(1, source.lines().count { it == "int value;" })
    }

    @Test
    fun unguardedIncludesAndPossibleUndefArePreserved() {
        val source = resolve(
            "#include \"/v\"\n#if FLAG\n#un\\\ndef H\n#endif\n#include \"/v\"\n#include \"/macro\"\n#include \"/macro\"",
            "v" to header, "macro" to "MAKE_ITEM(X)",
        )
        assertEquals(2, source.lines().count { it == "int value;" })
        assertEquals(2, source.lines().count { it == "MAKE_ITEM(X)" })
    }

    @Test
    fun keepCommentsAndBothArmsOfHeadersWithElse() {
        val source = resolve(
            "/*\n#include \"/missing\"\n*/ #include \"/v\" /* trailing\ncomment */\n#include \"/v\"",
            "v" to "#ifndef H\n#define H\nint first;\n#else\nint later;\n#endif",
        )
        assertContains(source, "/* trailing\ncomment */")
        assertEquals(2, source.lines().count { it == "int later;" })
    }

    @Test
    fun rejectsCyclesThroughAlreadySeenNestedHeaders() {
        val error = assertFailsWith<IllegalStateException> {
            resolve("#include \"/a\"", "a" to "#include \"b\"", "b" to "#include \"a\"")
        }
        assertContains(error.message.orEmpty(), "Include cycle")
    }
}