package com.v2ray.ang

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class StartupTimingTest {
    @Test
    fun stagesAndTotalUseMonotonicNanosecondDurations() {
        var now = 0L
        val timings = StartupStageTimings { now }

        now = 12_000_000L
        timings.mark("MMKV")
        now = 14_500_000L
        timings.mark("Locale")
        now = 20_000_000L

        assertEquals(
            "total=20.000ms, MMKV=12.000ms, Locale=2.500ms",
            timings.finish(),
        )
    }

    @Test
    fun emptyTraceStillReportsTotalElapsedTime() {
        var now = 1_000_000L
        val timings = StartupStageTimings { now }
        now += 250_000L

        assertEquals("total=0.250ms", timings.finish())
    }
}
