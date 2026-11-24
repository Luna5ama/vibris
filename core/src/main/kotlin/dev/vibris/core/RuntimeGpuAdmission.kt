package dev.vibris.core

import dev.vibris.protocol.v2.ActionSequence
import dev.vibris.protocol.v2.JobSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Accessed only by the serial runtime worker, or after it has joined. */
internal class RuntimeGpuAdmission(
    private val executable: String,
    private val start: (List<String>) -> Process = { ProcessBuilder(it).redirectError(ProcessBuilder.Redirect.INHERIT).start() },
) {
    private var guard: Process? = null
    private var mode = ""
    private var turnId = -1L
    private var nextSlot = 0
    private var coveredUntil = 0L

    fun acquire(job: JobSpec, turn: Long, recovering: Boolean, checkWaiting: () -> Unit) {
        val next = modeFor(job)
        val duration = job.timeouts.executionTimeoutMs.takeIf { it > 0 } ?: 120_000
        if (guard != null && recovering) {
            check(guard!!.isAlive) { "GPU provider exited during runtime recovery" }
            return
        }
        val slot = job.timingBlockSlot
        require(slot == 0 || (slot in 1..4 && job.schedulingGroupId.isNotBlank() && next == "timing"))
        if (slot > 1) {
            check(guard?.isAlive == true && turnId == turn && nextSlot == slot &&
                TimeUnit.NANOSECONDS.toMillis(coveredUntil - System.nanoTime()) >= duration) {
                "Paired GPU timing window interrupted before slot $slot. Restart the complete four-arm round."
            }
            nextSlot++
            return
        }
        if (slot == 0 && nextSlot == 0 && guard != null && guard!!.isAlive && next == mode && turn == turnId &&
            TimeUnit.NANOSECONDS.toMillis(coveredUntil - System.nanoTime()) >= duration) return
        release()
        checkWaiting()
        val estimate = when {
            slot == 1 -> 4 * duration + 3 * FairJobScheduler.TIMING_HANDOFF_MS
            job.schedulingGroupId.isNotBlank() -> duration + FairJobScheduler.MAX_GROUP_TURN_DURATION_MS
            else -> duration
        }
        val command = mutableListOf(executable, "gpu-scope", next, "--label", "vibris/${job.jobId}",
            "--client-pid", ProcessHandle.current().pid().toString(), "--exclude-client-load",
            "--seconds", ((estimate + 999) / 1000).coerceAtLeast(1).toString())
        System.getenv("VELA_GPU_PARENT_TICKET")?.let { command += listOf("--parent-ticket", it) }
        System.getenv("VELA_GPU_WAIT_SECONDS")?.let { command += listOf("--wait-seconds", it) }
        System.getenv("VELA_GPU_MIN_FREE_MIB")?.let { command += listOf("--min-free-mib", it) }
        val child = start(command)
        val reader = CompletableFuture.supplyAsync { child.inputStream.bufferedReader().use { it.readLine() } }
        try {
            while (true) {
                checkWaiting()
                val line = try { reader.get(100, TimeUnit.MILLISECONDS) } catch (_: TimeoutException) { continue }
                val reply = line?.let { Json.parseToJsonElement(it).jsonObject }
                check(reply?.get("state")?.jsonPrimitive?.content == "held" && !reply["ticket"]?.jsonPrimitive?.content.isNullOrBlank()) {
                    "GPU provider exited without granting $next admission"
                }
                break
            }
            guard = child
            nextSlot = if (slot == 1) 2 else 0
            mode = next
            turnId = turn
            coveredUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(estimate)
        } finally {
            if (guard !== child) child.outputStream.close()
        }
    }

    fun lost(): Boolean = guard?.isAlive == false

    fun release() {
        val process = guard ?: return
        guard = null
        process.outputStream.close()
    }

    companion object {
        fun discover(): RuntimeGpuAdmission? {
            System.getenv("VELA_GPU_PROVIDER")?.let { return RuntimeGpuAdmission(it) }
            val name = if (File.separatorChar == '\\') "vela-resource.exe" else "vela-resource"
            val executable = System.getenv("PATH").orEmpty().split(File.pathSeparator)
                .filter(String::isNotBlank).map { Path.of(it.trim('"')).resolve(name) }
                .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) } ?: return null
            return RuntimeGpuAdmission(executable.toString())
        }

        internal fun modeFor(job: JobSpec): String {
            fun measured(sequence: ActionSequence) = sequence.actionsList.any {
                it.hasGetGpuMetrics() || it.hasNsightGpuTrace() || it.actionCase.number == 0
            }
            val timing = when {
                job.hasActionSequence() -> measured(job.actionSequence)
                job.hasMatrix() -> job.matrix.casesList.any { measured(it.actions) }
                job.hasCompileValidation() -> false
                else -> true
            }
            return if (timing) "timing" else "functional"
        }
    }
}
