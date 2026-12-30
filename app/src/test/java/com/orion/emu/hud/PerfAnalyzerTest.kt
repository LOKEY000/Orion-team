package com.orion.emu.hud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PerfAnalyzerTest {

    @Test
    fun frameStatsReadWindowComputesPercentilesAndHitchCounts() {
        val stats = FrameStats()
        var tNs = 1_000_000_000L
        assertNull(stats.readWindow(tNs, tNs + 1_000_000_000L))

        val startNs = tNs
        // 10 smooth 16ms frames, one 65ms hitch, one 170ms freeze
        val deltasMs = listOf(16, 16, 16, 16, 16, 65, 16, 16, 170, 16, 16, 16)
        stats.frame(tNs)
        for (ms in deltasMs) {
            tNs += ms * 1_000_000L
            stats.frame(tNs)
        }

        val win = stats.readWindow(startNs, tNs + 1L)
        assertNotNull(win)
        assertEquals(deltasMs.size, win!!.frameCount)
        assertEquals(16f, win.p50Ms, 0.5f)
        assertEquals(170f, win.maxMs, 0.5f)
        assertTrue(win.p95Ms >= 65f)
        assertEquals(2, win.hitches50Ms) // 65ms + 170ms
        assertEquals(1, win.freezes150Ms) // 170ms only
        assertTrue(win.fps > 10f && win.fps < 40f)
    }

    @Test
    fun diagnosesGpuBoundWhenGpuSaturatedAndCpuLow() {
        val samples = (0..4).map { sec ->
            PerfAnalyzer.PerfSample(
                elapsedSec = sec,
                wallMs = 10_000L + sec * 1_000L,
                fps = 24.0f,
                low1Fps = 18.0f,
                p50Ms = 41.5f,
                p95Ms = 51.0f,
                maxFrameMs = 54.0f,
                gpuLoad = 95,
                gpuMhz = 860,
                gpuMaxMhz = 900,
                cpuLoad = 28,
                bigMhz = 1800,
                bigMaxMhz = 2850,
                ramUsedMb = 3500,
                ramTotalMb = 8192,
                thermal = 1,
            )
        }

        val summary = PerfAnalyzer.summarize(samples)
        assertEquals(PerfAnalyzer.BottleneckKind.GPU_BOUND, summary.diagnosis.primary)
        assertTrue(summary.diagnosis.recommendations.any { it.contains("resolution", ignoreCase = true) })
    }

    @Test
    fun diagnosesCpuBoundWhenGpuHasHeadroomAndCpuOrBigCoreSaturated() {
        val samples = (0..4).map { sec ->
            PerfAnalyzer.PerfSample(
                elapsedSec = sec,
                wallMs = 20_000L + sec * 1_000L,
                fps = 26.0f,
                low1Fps = 19.0f,
                p50Ms = 38.0f,
                p95Ms = 48.0f,
                maxFrameMs = 52.0f,
                gpuLoad = 44,
                gpuMhz = 520,
                gpuMaxMhz = 900,
                cpuLoad = 78,
                bigMhz = 2700,
                bigMaxMhz = 2850,
                ramUsedMb = 3400,
                ramTotalMb = 8192,
                thermal = 0,
            )
        }

        val summary = PerfAnalyzer.summarize(samples)
        assertEquals(PerfAnalyzer.BottleneckKind.CPU_BOUND, summary.diagnosis.primary)
        assertTrue(summary.diagnosis.recommendations.any { it.contains("FEXCore", ignoreCase = true) || it.contains("Sync", ignoreCase = true) })
    }

    @Test
    fun diagnosesThermalThrottleOnSevereStatusOrClockSagUnderHeat() {
        val samples = (0..9).map { sec ->
            val sagged = sec >= 5
            PerfAnalyzer.PerfSample(
                elapsedSec = sec,
                wallMs = 30_000L + sec * 1_000L,
                fps = if (sagged) 18f else 32f,
                low1Fps = if (sagged) 12f else 24f,
                p50Ms = if (sagged) 55f else 31f,
                p95Ms = if (sagged) 68f else 39f,
                gpuLoad = 75,
                gpuMhz = if (sagged) 480 else 900,
                gpuMaxMhz = 900,
                cpuLoad = 48,
                gpuC = 46,
                batteryC = 42.5f,
                thermal = 2,
                ramUsedMb = 3200,
                ramTotalMb = 8192,
            )
        }

        val summary = PerfAnalyzer.summarize(samples)
        assertEquals(PerfAnalyzer.BottleneckKind.THERMAL_THROTTLE, summary.diagnosis.primary)
    }

    @Test
    fun diagnosesMemoryPressureWhenRamNearLimit() {
        val samples = (0..4).map { sec ->
            PerfAnalyzer.PerfSample(
                elapsedSec = sec,
                wallMs = 40_000L + sec * 1_000L,
                fps = 29f,
                low1Fps = 14f,
                p50Ms = 34f,
                p95Ms = 58f,
                gpuLoad = 60,
                cpuLoad = 45,
                ramUsedMb = 7680,
                ramTotalMb = 8192,
                thermal = 0,
            )
        }

        val summary = PerfAnalyzer.summarize(samples)
        assertEquals(PerfAnalyzer.BottleneckKind.MEMORY_PRESSURE, summary.diagnosis.primary)
        assertTrue(summary.diagnosis.recommendations.any { it.contains("RAM Booster", ignoreCase = true) })
    }

    @Test
    fun diagnosesStutterWhenRepeatedFreezesOccur() {
        val samples = (0..4).map { sec ->
            PerfAnalyzer.PerfSample(
                elapsedSec = sec,
                wallMs = 50_000L + sec * 1_000L,
                fps = 42f,
                low1Fps = 8f,
                p50Ms = 19f,
                p95Ms = 95f,
                maxFrameMs = 210f,
                hitches50Ms = 2,
                freezes150Ms = 1,
                gpuLoad = 65,
                cpuLoad = 42,
                ramUsedMb = 3100,
                ramTotalMb = 8192,
                thermal = 0,
            )
        }

        val summary = PerfAnalyzer.summarize(samples)
        assertEquals(PerfAnalyzer.BottleneckKind.STUTTER, summary.diagnosis.primary)
    }

    @Test
    fun diagnosesBalancedWhenSmoothAndHeadroomAvailable() {
        val samples = (0..4).map { sec ->
            PerfAnalyzer.PerfSample(
                elapsedSec = sec,
                wallMs = 60_000L + sec * 1_000L,
                fps = 59.4f,
                low1Fps = 56.0f,
                p50Ms = 16.8f,
                p95Ms = 18.2f,
                maxFrameMs = 19.5f,
                gpuLoad = 55,
                gpuMhz = 600,
                gpuMaxMhz = 900,
                cpuLoad = 35,
                bigMhz = 1800,
                bigMaxMhz = 2850,
                ramUsedMb = 2800,
                ramTotalMb = 8192,
                thermal = 0,
            )
        }

        val summary = PerfAnalyzer.summarize(samples)
        assertEquals(PerfAnalyzer.BottleneckKind.BALANCED, summary.diagnosis.primary)
    }

    @Test
    fun handlesEmptySamplesAndBoundsLiveSnapshotLength() {
        val empty = PerfAnalyzer.summarize(emptyList())
        assertEquals(PerfAnalyzer.BottleneckKind.INSUFFICIENT_DATA, empty.diagnosis.primary)

        val samples = (0..4).map { sec ->
            PerfAnalyzer.PerfSample(
                elapsedSec = sec,
                wallMs = 70_000L + sec * 1_000L,
                fps = 35f,
                low1Fps = 25f,
                p50Ms = 28f,
                p95Ms = 36f,
                maxFrameMs = 64f,
                gpuLoad = 88,
                gpuMhz = 820,
                gpuMaxMhz = 900,
                cpuLoad = 40,
                ramUsedMb = 4000,
                ramTotalMb = 8192,
                apiName = "Vulkan",
                apiBy = "DXML",
                gameWidth = 960,
                gameHeight = 540,
            )
        }
        val summary = PerfAnalyzer.summarize(
            samples = samples,
            hitches = listOf(PerfAnalyzer.PerfHitch(2, 64f, 35f, 90, 820, 42, 2200, 1, "shader compile stall")),
            topProcesses = listOf(PerfAnalyzer.ProcessStat(101, "game.exe", 950, 44.2f)),
        )

        val fullSnapshot = PerfAnalyzer.formatLiveSnapshot(
            gameTitle = "MotorSlice.exe",
            appVersion = "1.0.0-beta.7",
            deviceSummary = "TestDevice",
            features = mapOf("dxwrapper" to "dxml"),
            summary = summary,
            recentLogs = listOf("line 1", "line 2"),
            sanitize = { it },
        )
        assertTrue(fullSnapshot.contains("### Orion Live Performance Snapshot"))
        assertTrue(fullSnapshot.contains("#### Active Config"))
        assertTrue(fullSnapshot.contains("#### Worst Frame Hitches"))
        assertTrue(fullSnapshot.contains("#### Recent Timeline"))
        assertTrue(fullSnapshot.contains("#### Recent Log Context"))

        val bounded = PerfAnalyzer.formatLiveSnapshot(
            gameTitle = "MotorSlice.exe",
            appVersion = "1.0.0-beta.7",
            deviceSummary = "TestDevice",
            features = mapOf("dxwrapper" to "dxml"),
            summary = summary,
            recentLogs = List(50) { "verbose log line $it " + "x".repeat(80) },
            maxChars = 600,
            sanitize = { it },
        )
        assertTrue(bounded.length <= 600)
        assertTrue(bounded.endsWith("...(truncated)\n"))
    }
}
