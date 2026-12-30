package com.orion.emu.library

import com.orion.emu.hud.PerfAnalyzer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

class DiagnosticsAnalyzerTest {

    @Test
    fun identifiesDirectAudioPulseFrameGenGraphicsAndTranslatorFailures() {
        val input = DiagnosticsAnalyzer.AnalysisInput(
            status = "crashed",
            exitCode = 139,
            exitDescription = "SIGSEGV",
            appVersion = "1.0.0-beta.7",
            deviceSummary = "TestPhone · Android 15 · arm64-v8a",
            features = mapOf(
                "audioDriver" to "directaudio",
                "dxwrapper" to "dxml",
                "emulator" to "fexcore",
            ),
            wineLines = listOf(
                "winedirectaudio: error opening AAudio stream (-899)",
                "err:vulkan:VK_ERROR_DEVICE_LOST during swapchain submit",
                "ZeroFG: VK_ERROR_OUT_OF_DEVICE_MEMORY",
            ),
            pulseLines = listOf(
                "E: [pulseaudio] module-aaudio-sink.c: failed to start stream",
            ),
            logcatLines = listOf(
                "Fatal signal 11 (SIGSEGV) in thread fexcore-jit",
            ),
        )

        val result = DiagnosticsAnalyzer.analyze(input)
        val features = result.issues.map { it.feature }

        assertTrue(features.contains("App / Android Runtime"))
        assertTrue(features.contains("DirectAudio"))
        assertTrue(features.contains("PulseAudio"))
        assertTrue(features.contains("Frame Gen"))
        assertTrue(features.contains("Graphics / Vulkan / DX"))
        assertTrue(features.contains("Translator / CPU / Sync"))
        assertEquals(DiagnosticsAnalyzer.IssueSeverity.CRASH, result.issues.first().severity)
    }

    @Test
    fun treatsBenignWineFixmeAsCleanWhenStatusOk() {
        val input = DiagnosticsAnalyzer.AnalysisInput(
            status = "ok",
            exitCode = 0,
            wineLines = listOf(
                "0024:fixme:ntdll:NtQuerySystemInformation error stub",
                "[info]: create_bcn_compute_pipelines took 2 ms",
            ),
        )

        val result = DiagnosticsAnalyzer.analyze(input)
        assertTrue(result.issues.isEmpty())
        assertEquals("No errors detected", result.headline)
    }

    @Test
    fun detectsZinkCapabilityWarningAndLongBcnComputeStall() {
        val input = DiagnosticsAnalyzer.AnalysisInput(
            status = "ok",
            wineLines = listOf(
                "WARNING: Some incorrect rendering might occur because the selected Vulkan device (Mali-G610 MC4) doesn't support base Zink requirements: feats.features.logicOp",
                "[info]: create_bcn_compute_pipelines took 85 ms",
            ),
        )

        val result = DiagnosticsAnalyzer.analyze(input)
        val gfx = result.issues.firstOrNull { it.feature == "Graphics / Vulkan / DX" }
        assertNotNull(gfx)
        assertEquals(DiagnosticsAnalyzer.IssueSeverity.WARN, gfx!!.severity)
        assertEquals(2, gfx.evidence.size)
    }

    @Test
    fun surfacesPerfSummaryBottleneckAndEmbedsTelemetryInReport() {
        val samples = (0..4).map { sec ->
            PerfAnalyzer.PerfSample(
                elapsedSec = sec,
                wallMs = 1_000L + sec * 1_000L,
                fps = 22.5f,
                low1Fps = 16.0f,
                p50Ms = 44.0f,
                p95Ms = 56.0f,
                maxFrameMs = 62.0f,
                gpuLoad = 94,
                gpuMhz = 820,
                gpuMaxMhz = 900,
                cpuLoad = 32,
                ramUsedMb = 4100,
                ramTotalMb = 8192,
                apiName = "Vulkan",
                apiBy = "DXML",
                gameWidth = 1280,
                gameHeight = 720,
            )
        }
        val perfSummary = PerfAnalyzer.summarize(samples)

        val input = DiagnosticsAnalyzer.AnalysisInput(
            status = "ok",
            exitCode = 0,
            appVersion = "1.0.0-beta.7",
            features = mapOf("game" to "C:\\Users\\Alice\\Games\\TestGame.exe"),
            perfSummary = perfSummary,
        )

        val analysis = DiagnosticsAnalyzer.analyze(input)
        val perfIssue = analysis.issues.firstOrNull { it.feature == "Performance (GPU-bound)" }
        assertNotNull(perfIssue)
        assertEquals(DiagnosticsAnalyzer.IssueSeverity.WARN, perfIssue!!.severity)

        val report = DiagnosticsAnalyzer.formatReport(
            input = input,
            analysis = analysis,
            sanitize = { it.replace("Alice", "<user>") },
        )
        assertTrue(report.contains("### Orion Diagnostics Report"))
        assertTrue(report.contains("#### Active Features"))
        assertTrue(report.contains("#### Performance Telemetry"))
        assertTrue(report.contains("GPU-bound"))
        assertTrue(report.contains("<user>"))
        assertFalse(report.contains("Alice"))
    }

    @Test
    fun writeLogsZipIncludesPerfJsonReportAndSkipsTargetZipItself() {
        val tempRoot = Files.createTempDirectory("orion_diag_zip_test").toFile()
        try {
            val sessionsRoot = File(tempRoot, "sessions").apply { mkdirs() }
            val orionLogsDir = File(tempRoot, "orion_logs").apply { mkdirs() }

            val guestLog = File(orionLogsDir, "game_run.txt").apply {
                writeText("hello from guest\nframe ok\n")
            }
            assertTrue(guestLog.isFile)

            val sid = "20261230_100000_ab12"
            val sDir = File(sessionsRoot, sid).apply { mkdirs() }
            File(sDir, "meta.json").writeText(
                """
                {
                  "id": "$sid",
                  "game": "MotorSlice.exe",
                  "container": "Default",
                  "status": "ok",
                  "exitCode": 0,
                  "exitDescription": "",
                  "startedAt": 1735550000000,
                  "endedAt": 1735550015000,
                  "features": {
                    "dxwrapper": "dxml",
                    "emulator": "fexcore"
                  }
                }
                """.trimIndent(),
            )
            File(sDir, "wine.txt").writeText("esync: up and running.\n")

            val summary = PerfAnalyzer.summarize(
                samples = (0..3).map { sec ->
                    PerfAnalyzer.PerfSample(
                        elapsedSec = sec,
                        wallMs = 1735550000000L + sec * 1_000L,
                        fps = 28.0f,
                        low1Fps = 20.0f,
                        p50Ms = 35.0f,
                        p95Ms = 45.0f,
                        maxFrameMs = 48.0f,
                        gpuLoad = 93,
                        gpuMhz = 850,
                        gpuMaxMhz = 900,
                        cpuLoad = 30,
                        ramUsedMb = 3600,
                        ramTotalMb = 8192,
                    )
                },
                hitches = listOf(
                    PerfAnalyzer.PerfHitch(
                        elapsedSec = 2,
                        maxFrameMs = 74.0f,
                        fpsBefore = 29.0f,
                        gpuLoad = 95,
                        logLine = "create_bcn_compute_pipelines took 68 ms",
                    ),
                ),
                topProcesses = listOf(
                    PerfAnalyzer.ProcessStat(pid = 4242, name = "MotorSlice.exe", rssMb = 1420, cpuPct = 62.5f),
                ),
            )
            val perfFile = File(sDir, "perf.json")
            perfFile.writeText(DiagnosticsStore.summaryToJson(summary).toString(2))

            val reloaded = DiagnosticsStore.loadPerfSummary(perfFile)
            assertNotNull(reloaded)
            assertEquals(PerfAnalyzer.BottleneckKind.GPU_BOUND, reloaded!!.diagnosis.primary)
            assertEquals(28.0f, reloaded.avgFps!!, 0.05f)
            assertEquals(1, reloaded.hitches.size)
            assertEquals("MotorSlice.exe", reloaded.topProcesses.first().name)
            assertEquals(4, reloaded.recentTimeline.size)

            // Place target ZIP inside orionLogsDir to verify self-skipping does not recurse/corrupt.
            val targetZip = File(orionLogsDir, "Orion_Logs_test.zip")
            targetZip.writeText("stale bytes")

            val result = DiagnosticsStore.writeLogsZip(
                sessionsRoot = sessionsRoot,
                orionLogsDir = orionLogsDir,
                targetZip = targetZip,
            )

            assertEquals(1, result.logFiles)
            assertEquals(1, result.sessionCount)
            assertTrue(targetZip.isFile && targetZip.length() > 0L)

            ZipFile(targetZip).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toSet()
                assertTrue(names.contains("orion_logs/game_run.txt"))
                assertFalse(names.contains("orion_logs/Orion_Logs_test.zip"))
                assertTrue(names.contains("diagnostics/$sid/meta.json"))
                assertTrue(names.contains("diagnostics/$sid/perf.json"))
                assertTrue(names.contains("diagnostics/$sid/report.md"))

                val reportContent = zip.getInputStream(zip.getEntry("diagnostics/$sid/report.md")).bufferedReader().readText()
                assertTrue(reportContent.contains("#### Performance Telemetry"))
                assertTrue(reportContent.contains("MotorSlice.exe"))
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
