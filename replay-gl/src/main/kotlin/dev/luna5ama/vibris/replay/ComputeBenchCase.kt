package dev.luna5ama.vibris.replay

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.lwjgl.opengl.GL46C as Gl

@Serializable
internal data class BenchImageSize(val width: Int, val height: Int) {
    init {
        require(width > 0 && height > 0) { "Image dimensions must be positive: ${width}x$height" }
    }

    val byteCount: Int get() = Math.multiplyExact(Math.multiplyExact(width, height), 8)
}

@Serializable
internal enum class BenchFilter(val gl: Int) {
    @SerialName("linear") LINEAR(Gl.GL_LINEAR),
    @SerialName("nearest") NEAREST(Gl.GL_NEAREST),
}

@Serializable
internal enum class BenchWrap(val gl: Int) {
    @SerialName("clamp-to-edge") CLAMP_TO_EDGE(Gl.GL_CLAMP_TO_EDGE),
    @SerialName("repeat") REPEAT(Gl.GL_REPEAT),
    @SerialName("mirrored-repeat") MIRRORED_REPEAT(Gl.GL_MIRRORED_REPEAT),
}

@Serializable
internal data class BenchSampler(
    val filter: BenchFilter = BenchFilter.LINEAR,
    val wrapS: BenchWrap = BenchWrap.CLAMP_TO_EDGE,
    val wrapT: BenchWrap = BenchWrap.CLAMP_TO_EDGE,
)

@Serializable
internal data class BenchVariant(val name: String, val shader: String)

@Serializable
internal data class BenchCase(
    val shader: String,
    val input: String,
    val inputSize: BenchImageSize,
    val outputSize: BenchImageSize,
    val shaderRoot: String = ".",
    val warmup: Int = 16,
    val samples: Int = 64,
    val warmupMs: Long = 0,
    val variants: List<BenchVariant> = emptyList(),
    val sampler: BenchSampler = BenchSampler(),
    val expectRenderer: String? = null,
) {
    init {
        require(warmup >= 0 && warmupMs >= 0 && samples > 0) {
            "Use nonnegative warmup and warmupMs, and at least one measured sample"
        }
        val names = setOf("baseline") + variants.map { it.name }
        require(variants.none { it.name.isBlank() } && names.size == variants.size + 1) {
            "Variant names must be nonblank and unique. The primary shader is named baseline."
        }
        require(expectRenderer == null || expectRenderer.isNotBlank()) { "expectRenderer must contain a renderer name" }
    }
}

@Serializable
internal data class BenchResult(
    val renderer: String,
    val glVersion: String,
    val resolverVersion: Int,
    val shaderSha256: String,
    val inputSha256: String,
    val outputSha256: String,
    val inputSize: BenchImageSize,
    val outputSize: BenchImageSize,
    val sampler: BenchSampler,
    val localSize: IntArray,
    val groups: IntArray,
    val warmup: Int,
    val warmupMs: Long,
    val warmupRounds: Int,
    val warmupElapsedMs: Double,
    val unwrittenPixels: Int,
    val minNs: Long,
    val medianNs: Double,
    val p95Ns: Double,
    val elapsedNs: LongArray,
)

@Serializable
internal data class BenchComparison(
    val name: String,
    val directory: String,
    val medianNs: Double,
    val p95Ns: Double,
    val medianRatioToBaseline: Double?,
    val identicalToBaseline: Boolean,
    val ratioBlockRounds: Int,
    val completeRatioBlocks: Int,
    val medianBlockRatioToBaseline: Double?,
)