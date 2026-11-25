package dev.luna5ama.vibris.replay

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ComputeBenchRuntimeTest {
    @Test
    fun countsMissingStoresEvenWhenTimedOutputsMatch() {
        if (!System.getProperty("vibris.runtimeTest").toBoolean()) return
        val root = Files.createTempDirectory("vibris-bench-")
        try {
            val shader = """
                #version 460 core
                layout(local_size_x=4, local_size_y=3) in;
                layout(rgba16f, binding=0) writeonly uniform image2D target;
                void main() {
                    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                    if (any(greaterThanEqual(p, imageSize(target)))) return;
                    imageStore(target, p, vec4(float(p.x & 1)));
                }
            """.trimIndent()
            root.resolve("base.comp").writeText(shader)
            root.resolve("skip.comp").writeText(shader.replace("imageStore(", "if (p.x == 4) return; imageStore("))
            root.resolve("input.bin").writeBytes(ByteArray(8))
            val case = root.resolve("case.json")
            case.writeText("""{
                "shader":"base.comp", "input":"input.bin", "inputSize":{"width":1,"height":1},
                "outputSize":{"width":5,"height":2}, "warmup":1, "warmupMs":10, "samples":5,
                "variants":[{"name":"missing last column","shader":"skip.comp"}]
            }""")
            val output = root.resolve("run")
            runComputeBench(case, output)
            val base = Json.parseToJsonElement(output.resolve("result.json").readText()).jsonObject
            val skipDir = output.resolve("variant-1")
            val skip = Json.parseToJsonElement(skipDir.resolve("result.json").readText()).jsonObject
            assertEquals(0, base.getValue("unwrittenPixels").jsonPrimitive.int)
            assertEquals(2, skip.getValue("unwrittenPixels").jsonPrimitive.int)
            assertEquals(5, base.getValue("elapsedNs").jsonArray.size)
            assertContentEquals(output.resolve("output.rgba16f").readBytes(), skipDir.resolve("output.rgba16f").readBytes())
            val rows = Json.parseToJsonElement(output.resolve("comparison.json").readText()).jsonArray
            assertTrue(rows[1].jsonObject.getValue("identicalToBaseline").jsonPrimitive.boolean)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}