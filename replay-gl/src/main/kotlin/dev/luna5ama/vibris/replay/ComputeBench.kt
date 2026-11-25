package dev.luna5ama.vibris.replay

import dev.luna5ama.vibris.common.SHADER_INCLUDE_RESOLVER_VERSION
import dev.luna5ama.vibris.common.resolveShaderIncludes
import kotlinx.serialization.json.Json
import org.lwjgl.BufferUtils
import org.lwjgl.opengl.GL46C as Gl
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.math.ceil
import kotlin.math.floor

private val benchJson = Json { prettyPrint = true; encodeDefaults = true }

private fun ByteArray.sha256(): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(this))

private fun percentile(sorted: DoubleArray, fraction: Double): Double {
    val position = (sorted.size - 1) * fraction
    val lower = floor(position).toInt()
    return sorted[lower] + (sorted[ceil(position).toInt()] - sorted[lower]) * (position - lower)
}

private const val RATIO_BLOCK_ROUNDS = 16

internal fun medianPairedTimeRatio(baseline: LongArray, candidate: LongArray, roundsPerBlock: Int): Double? {
    require(candidate.size == baseline.size && roundsPerBlock > 0)
    val blocks = baseline.size / roundsPerBlock
    if (blocks == 0) return null
    val ratios = DoubleArray(blocks)
    for (block in ratios.indices) {
        var baselineNs = 0.0
        var candidateNs = 0.0
        val start = block * roundsPerBlock
        for (i in start until start + roundsPerBlock) {
            baselineNs += baseline[i]
            candidateNs += candidate[i]
        }
        if (baselineNs == 0.0) return null
        ratios[block] = candidateNs / baselineNs
    }
    ratios.sort()
    return percentile(ratios, 0.5)
}

private class BenchPass(val name: String, val path: Path, val source: String, samples: Int) {
    private var program = 0
    private var target = 0
    private val queries = IntArray(samples)
    val local = IntArray(3)
    val groups = IntArray(3)

    fun initialize(size: BenchImageSize) {
        program = compileComputeProgram(source, path)
        checkBenchBindings(program)
        Gl.glGetProgramiv(program, Gl.GL_COMPUTE_WORK_GROUP_SIZE, local)
        require(local[2] == 1) { "The 2D bench requires local_size_z = 1 in $path" }
        groups[0] = Math.ceilDiv(size.width, local[0])
        groups[1] = Math.ceilDiv(size.height, local[1])
        groups[2] = 1
        target = Gl.glCreateTextures(Gl.GL_TEXTURE_2D)
        Gl.glTextureStorage2D(target, 1, Gl.GL_RGBA16F, size.width, size.height)
        Gl.glClearTexImage(target, 0, Gl.GL_RGBA, Gl.GL_FLOAT, null as ByteBuffer?)
        Gl.glGenQueries(queries)
    }

    fun dispatch(sample: Int? = null) {
        Gl.glUseProgram(program)
        Gl.glBindImageTexture(0, target, 0, false, 0, Gl.GL_WRITE_ONLY, Gl.GL_RGBA16F)
        if (sample != null) Gl.glBeginQuery(Gl.GL_TIME_ELAPSED, queries[sample])
        Gl.glDispatchCompute(groups[0], groups[1], groups[2])
        if (sample != null) Gl.glEndQuery(Gl.GL_TIME_ELAPSED)
        Gl.glMemoryBarrier(Gl.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)
    }

    fun times() = LongArray(queries.size) { Gl.glGetQueryObjectui64(queries[it], Gl.GL_QUERY_RESULT) }

    fun readOutput(byteCount: Int): Pair<ByteArray, Int> {
        val readback = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.LITTLE_ENDIAN)
        fun read() {
            Gl.glMemoryBarrier(Gl.GL_TEXTURE_UPDATE_BARRIER_BIT)
            Gl.glGetTextureImage(target, 0, Gl.GL_RGBA, Gl.GL_HALF_FLOAT, readback)
        }
        read()
        val pixels = ByteArray(byteCount)
        readback.get(pixels).rewind()

        // Save the timed output first. A missing store preserves both different clear colors.
        // A legitimate constant zero or one cannot match both on this deterministic pass.
        Gl.glClearTexImage(target, 0, Gl.GL_RGBA, Gl.GL_FLOAT, floatArrayOf(1f, 1f, 1f, 1f))
        dispatch()
        read()
        val timed = ByteBuffer.wrap(pixels).order(ByteOrder.LITTLE_ENDIAN).asLongBuffer()
        val probe = readback.asLongBuffer()
        var unwritten = 0
        for (i in 0 until timed.remaining()) {
            if (timed[i] == 0L && probe[i] == 0x3c003c003c003c00L) unwritten++
        }
        return pixels to unwritten
    }

    fun destroy() {
        Gl.glDeleteQueries(queries)
        Gl.glDeleteTextures(target)
        Gl.glDeleteProgram(program)
    }
}

private fun uploadInput(texture: Int, spec: BenchCase, pixels: ByteArray) {
    val size = spec.inputSize
    Gl.glTextureStorage2D(texture, 1, Gl.GL_RGBA16F, size.width, size.height)
    Gl.glTextureParameteri(texture, Gl.GL_TEXTURE_MIN_FILTER, spec.sampler.filter.gl)
    Gl.glTextureParameteri(texture, Gl.GL_TEXTURE_MAG_FILTER, spec.sampler.filter.gl)
    Gl.glTextureParameteri(texture, Gl.GL_TEXTURE_WRAP_S, spec.sampler.wrapS.gl)
    Gl.glTextureParameteri(texture, Gl.GL_TEXTURE_WRAP_T, spec.sampler.wrapT.gl)
    val upload = ByteBuffer.allocateDirect(pixels.size).put(pixels).flip()
    Gl.glTextureSubImage2D(texture, 0, 0, 0, size.width, size.height, Gl.GL_RGBA, Gl.GL_HALF_FLOAT, upload)
    Gl.glBindTextureUnit(0, texture)
}

private data class PassOutput(val pixels: ByteArray, val result: BenchResult)

private fun measure(spec: BenchCase, passes: List<BenchPass>, pixels: ByteArray): List<PassOutput> {
    val renderer = Gl.glGetString(Gl.GL_RENDERER)!!
    val glVersion = Gl.glGetString(Gl.GL_VERSION)!!
    require(spec.expectRenderer == null || renderer.contains(spec.expectRenderer, ignoreCase = true)) {
        "Expected a renderer containing '${spec.expectRenderer}', found '$renderer'"
    }
    check(Gl.glGetQueryi(Gl.GL_TIME_ELAPSED, Gl.GL_QUERY_COUNTER_BITS) > 0) {
        "This OpenGL context does not provide elapsed-time queries"
    }
    val outputBytes = spec.outputSize.byteCount
    val inputHash = pixels.sha256()
    val input = Gl.glCreateTextures(Gl.GL_TEXTURE_2D)
    try {
        uploadInput(input, spec, pixels)
        passes.forEach { it.initialize(spec.outputSize) }
        checkGl("setup")
        val reverse = passes.asReversed()
        fun round(index: Int, sample: Int?) {
            val order = if (index % 2 == 0) passes else reverse
            order.forEach { it.dispatch(sample) }
        }

        Gl.glFinish()
        val start = System.nanoTime()
        var rounds = 0
        repeat(spec.warmup) { round(rounds++, null) }
        Gl.glFinish()
        while ((System.nanoTime() - start) / 1_000_000 < spec.warmupMs) {
            repeat(32) { round(rounds++, null) }
            Gl.glFinish()
        }
        val warmupElapsedMs = (System.nanoTime() - start) / 1e6
        repeat(spec.samples) { round(it, it) }
        return passes.map { pass ->
            val (output, unwritten) = pass.readOutput(outputBytes)
            val times = pass.times()
            checkGl("dispatch and readback for ${pass.name}")
            val sorted = DoubleArray(times.size) { times[it].toDouble() }.apply { sort() }
            val result = BenchResult(
                renderer, glVersion, SHADER_INCLUDE_RESOLVER_VERSION, pass.source.toByteArray().sha256(),
                inputHash, output.sha256(), spec.inputSize, spec.outputSize, spec.sampler, pass.local, pass.groups,
                spec.warmup, spec.warmupMs, rounds, warmupElapsedMs, unwritten, times.min(),
                percentile(sorted, 0.5), percentile(sorted, 0.95), times,
            )
            PassOutput(output, result)
        }
    } finally {
        Gl.glUseProgram(0)
        passes.forEach { it.destroy() }
        Gl.glDeleteTextures(input)
    }
}

internal fun runComputeBench(casePath: Path, outputDirectory: Path) {
    val spec = benchJson.decodeFromString<BenchCase>(casePath.readText())
    val base = casePath.toAbsolutePath().parent
    val directory = outputDirectory.toAbsolutePath().normalize()
    require(!Files.exists(directory)) { "Output directory already exists: $directory" }
    val sources = HashMap<Path, String>()
    val passes = (listOf(BenchVariant("baseline", spec.shader)) + spec.variants).map { variant ->
        val path = base.resolve(variant.shader).normalize()
        val source = sources.getOrPut(path) { resolveShaderIncludes(path, base.resolve(spec.shaderRoot)) }
        BenchPass(variant.name, path, source, spec.samples)
    }
    val pixels = base.resolve(spec.input).readBytes()
    require(pixels.size == spec.inputSize.byteCount) {
        "Expected ${spec.inputSize.byteCount} RGBA16F input bytes, found ${pixels.size}"
    }
    val outputs = withHiddenGlContext { measure(spec, passes, pixels) }
    val baseline = outputs.first()
    Files.createDirectories(directory.parent)
    val staging = Files.createTempDirectory(directory.parent, ".compute-bench-")
    try {
        val comparisons = outputs.mapIndexed { index, (image, result) ->
            val relative = if (index == 0) "." else "variant-$index"
            val destination = if (index == 0) staging else Files.createDirectory(staging.resolve(relative))
            destination.resolve("output.rgba16f").writeBytes(image)
            destination.resolve("expanded.comp.glsl").writeText(passes[index].source)
            destination.resolve("result.json").writeText(benchJson.encodeToString(result))
            val baseTimes = baseline.result.elapsedNs
            BenchComparison(
                passes[index].name, relative, result.medianNs, result.p95Ns,
                medianPairedTimeRatio(baseTimes, result.elapsedNs, 1), image.contentEquals(baseline.pixels),
                RATIO_BLOCK_ROUNDS, baseTimes.size / RATIO_BLOCK_ROUNDS,
                medianPairedTimeRatio(baseTimes, result.elapsedNs, RATIO_BLOCK_ROUNDS),
            )
        }
        if (passes.size > 1) staging.resolve("comparison.json").writeText(benchJson.encodeToString(comparisons))
        Files.move(staging, directory)
    } finally {
        if (Files.exists(staging)) Files.walk(staging).use { files ->
            files.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
        }
    }
    println("${baseline.result.renderer}: median ${baseline.result.medianNs / 1e6} ms over ${spec.samples} rounds. $directory")
}

private fun checkGl(stage: String) {
    val error = Gl.glGetError()
    check(error == Gl.GL_NO_ERROR) { "OpenGL error 0x${error.toString(16)} during $stage" }
}

private fun checkBenchBindings(program: Int) {
    require(Gl.glGetProgramInterfacei(program, Gl.GL_SHADER_STORAGE_BLOCK, Gl.GL_ACTIVE_RESOURCES) == 0) {
        "The image bench does not bind SSBOs"
    }
    val count = BufferUtils.createIntBuffer(1)
    val type = BufferUtils.createIntBuffer(1)
    var images = 0
    var samplers = 0
    for (index in 0 until Gl.glGetProgrami(program, Gl.GL_ACTIVE_UNIFORMS)) {
        val name = Gl.glGetActiveUniform(program, index, count, type)
        require(count[0] == 1) { "Unsupported uniform array: $name" }
        when (type[0]) {
            Gl.GL_IMAGE_2D -> images++
            Gl.GL_SAMPLER_2D -> samplers++
            else -> throw IllegalArgumentException("Unsupported active uniform: $name")
        }
        val location = Gl.glGetUniformLocation(program, name)
        require(Gl.glGetUniformi(program, location) == 0) { "$name must use binding 0" }
    }
    require(images == 1 && samplers <= 1) {
        "Expected one active image2D and at most one sampler2D, found $images image(s) and $samplers sampler(s)"
    }
}