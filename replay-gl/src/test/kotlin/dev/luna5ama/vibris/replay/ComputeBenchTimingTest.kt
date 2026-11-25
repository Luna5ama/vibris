package dev.luna5ama.vibris.replay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ComputeBenchTimingTest {
    @Test
    fun groupsQuantizedSamplesInMatchedCompleteBlocks() {
        val baseline = LongArray(49) { 32L }
        val candidate = baseline.copyOf()
        for (i in 0 until 48 step 4) candidate[i] += 4L
        candidate[0] += 1024L
        candidate[48] = 9999L

        assertEquals(1.0, medianPairedTimeRatio(baseline, candidate, 1))
        assertEquals(33.0 / 32.0, medianPairedTimeRatio(baseline, candidate, 16))
        assertNull(medianPairedTimeRatio(baseline, candidate, 64))
        assertNull(medianPairedTimeRatio(LongArray(16), LongArray(16), 16))
    }
}