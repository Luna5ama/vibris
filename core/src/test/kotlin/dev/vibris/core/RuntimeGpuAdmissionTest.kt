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

    @Test fun failureCarriesExitAndBoundedStderrEvenWhenThePipeFills() {
        val fixture = temp.resolve("FailedScope.java")
        Files.writeString(fixture, """class FailedScope {
            public static void main(String[] args) {
                System.err.print("reserved_until=1234 note=playtest " + "x".repeat(256 * 1024));
                System.exit(23);
            }
        }""")
        val provider = RuntimeGpuAdmission("fixture") {
            ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                fixture.toString()).start()
        }
        val picture = Action.newBuilder().setTakeScreenshot(TakeScreenshot.getDefaultInstance()).build()
        val failure = assertThrows(IllegalStateException::class.java) {
            provider.acquire(job(0, picture), 1, false) {}
        }
        val message = failure.message.orEmpty()
        assertTrue(message.contains("functional") && message.contains("job=arm-0"))
        assertTrue(message.contains("exit=23") && message.contains("reserved_until=1234 note=playtest"))
        assertTrue(message.length < 4500)
    }

    @Test fun reservationReasonIsReadableFromProviderJson() {
        val fixture = temp.resolve("Reserved.java")
        Files.writeString(fixture, """class Reserved {
            public static void main(String[] args) {
                System.err.println("{\"error\":\"reserved_until=1234 note=\\\"playtest\\\"\"}");
                System.exit(1);
            }
        }""")
        val provider = RuntimeGpuAdmission("fixture") {
            ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                fixture.toString()).start()
        }
        val timing = Action.newBuilder().setGetGpuMetrics(GetGpuMetrics.getDefaultInstance()).build()
        val failure = assertThrows(IllegalStateException::class.java) {
            provider.acquire(job(1, timing), 1, false) {}
        }
        assertTrue(failure.message.orEmpty().endsWith("reserved_until=1234 note=\"playtest\""))
    }

    @Test fun unexpectedReplyIsNeverAValidGrant() {
        val fixture = temp.resolve("NotHeld.java")
        Files.writeString(fixture, """class NotHeld {
            public static void main(String[] args) throws Exception {
                System.out.println("{\"state\":\"busy\"}");
                while (System.in.read() != -1) {}
            }
        }""")
        val provider = RuntimeGpuAdmission("fixture") {
            ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                fixture.toString()).start()
        }
        val timing = Action.newBuilder().setGetGpuMetrics(GetGpuMetrics.getDefaultInstance()).build()
        val failure = assertThrows(IllegalStateException::class.java) {
            provider.acquire(job(1, timing), 1, false) {}
        }
        assertTrue(failure.message.orEmpty().contains("busy"))
        assertTrue(failure.message.orEmpty().contains("exit=0"))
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