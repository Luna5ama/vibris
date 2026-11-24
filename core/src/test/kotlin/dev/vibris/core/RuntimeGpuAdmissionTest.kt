package dev.vibris.core

import dev.vibris.protocol.v2.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class RuntimeGpuAdmissionTest {
    @TempDir lateinit var temp: Path

    private fun job(slot: Int, action: Action): JobSpec = JobSpec.newBuilder()
        .setJobId("arm-$slot").setSchedulingGroupId("round").setTimingBlockSlot(slot)
        .setTimeouts(JobTimeouts.newBuilder().setExecutionTimeoutMs(1000))
        .setActionSequence(ActionSequence.newBuilder().addActions(action)).build()

    @Test fun actualMeasurementActionsSelectTimingEvenInsideMatrix() {
        val sample = job(0, Action.newBuilder().setGetGpuMetrics(GetGpuMetrics.getDefaultInstance()).build())
        val picture = job(0, Action.newBuilder().setTakeScreenshot(TakeScreenshot.getDefaultInstance()).build())
        assertEquals("timing", RuntimeGpuAdmission.modeFor(sample))
        assertEquals("functional", RuntimeGpuAdmission.modeFor(picture))
        val matrix = MatrixRequest.newBuilder().addCases(MatrixCase.newBuilder().setActions(picture.actionSequence))
            .addCases(MatrixCase.newBuilder().setActions(sample.actionSequence))
        assertEquals("timing", RuntimeGpuAdmission.modeFor(picture.toBuilder().setMatrix(matrix).build()))
    }

    @Test fun roundReusesOneGrantAndRejectsAnInterruptedContinuation() {
        val fixture = temp.resolve("Scope.java")
        Files.writeString(fixture, """class Scope {
            public static void main(String[] args) throws Exception {
                System.out.println("{\"state\":\"held\",\"ticket\":\"fixture\"}");
                while (System.in.read() != -1) {}
            }
        }""")
        val children = mutableListOf<Process>()
        val provider = RuntimeGpuAdmission("fixture") { command ->
            assertEquals("timing", command[2])
            ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                fixture.toString()).start().also(children::add)
        }
        val timing = Action.newBuilder().setGetGpuMetrics(GetGpuMetrics.getDefaultInstance()).build()
        try {
            for (slot in 1..4) provider.acquire(job(slot, timing), 1, false) {}
            assertEquals(1, children.size)
            provider.release()
            assertTrue(children.single().waitFor(5, TimeUnit.SECONDS))
            provider.acquire(job(1, timing), 2, false) {}
            assertThrows(IllegalStateException::class.java) { provider.acquire(job(2, timing), 3, false) {} }
            assertEquals(2, children.size)
        } finally { provider.release() }
    }
}
