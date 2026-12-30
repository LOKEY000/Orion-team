package com.orion.emu.hud

import com.orion.emu.library.Scrub
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure-Kotlin frame-time, thermal, memory, and CPU/GPU bottleneck analyzer and Markdown report
 * formatter. Produces compact, paste-ready diagnostics both mid-session ("live snapshot") and
 * after a session ends.
 */
object PerfAnalyzer {

    enum class BottleneckKind(val label: String) {
        GPU_BOUND("GPU-bound"),
        CPU_BOUND("CPU / Translator-bound"),
        THERMAL_THROTTLE("Thermal throttling"),
        MEMORY_PRESSURE("Memory pressure"),
        STUTTER("Shader / Sync stutter"),
        BALANCED("Balanced / Smooth"),
        INSUFFICIENT_DATA("Collecting telemetry..."),
    }

    data class PerfSample(
        val elapsedSec: Int,
        val wallMs: Long = 0L,
        val fps: Float? = null,
        val low1Fps: Float? = null,
        val p50Ms: Float? = null,
        val p95Ms: Float? = null,
        val maxFrameMs: Float? = null,
        val hitches50Ms: Int = 0,
        val freezes150Ms: Int = 0,
        val cpuLoad: Int? = null,
        val shizukuCpuLoad: Int? = null,
        val cpuMhz: Int? = null,
        val cpuMaxMhz: Int? = null,
        val littleMhz: Int? = null,
        val littleMaxMhz: Int? = null,
        val bigMhz: Int? = null,
        val bigMaxMhz: Int? = null,
        val gpuLoad: Int? = null,
        val shizukuGpuLoad: Int? = null,
        val gpuMhz: Int? = null,
        val gpuMaxMhz: Int? = null,
        val ramUsedMb: Int = 0,
        val ramTotalMb: Int = 0,
        val cpuC: Int? = null,
        val gpuC: Int? = null,
        val batteryC: Float? = null,
        val socC: Int? = null,
        val thermal: Int = 0,
        val watts: Float? = null,
        val charging: Boolean = false,
        val apiName: String? = null,
        val apiBy: String? = null,
        val fgState: Int = 0,
        val fgGameFps: Float = 0f,
        val fgShownFps: Float = 0f,
        val fgMs: Float = 0f,
        val gameWidth: Int = 0,
        val gameHeight: Int = 0,
        val scalerText: String? = null,
        val note: String? = null,
    ) {
        fun effectiveGpuLoad(): Int? = gpuLoad ?: shizukuGpuLoad
        fun effectiveCpuLoad(): Int? = cpuLoad ?: shizukuCpuLoad
    }

    data class PerfHitch(
        val elapsedSec: Int,
        val maxFrameMs: Float,
        val fpsBefore: Float? = null,
        val gpuLoad: Int? = null,
        val gpuMhz: Int? = null,
        val cpuLoad: Int? = null,
        val bigMhz: Int? = null,
        val thermal: Int = 0,
        val logLine: String? = null,
    )

    data class ProcessStat(
        val pid: Int,
        val name: String,
        val rssMb: Int,
        val cpuPct: Float = 0f,
    )

    data class Diagnosis(
        val primary: BottleneckKind,
        val secondary: List<BottleneckKind>,
        val summary: String,
        val recommendations: List<String>,
    )

    data class PerfSummary(
        val sampleCount: Int,
        val activeSeconds: Int,
        val startedAtMs: Long = 0L,
        val endedAtMs: Long = 0L,
        val avgFps: Float? = null,
        val minFps: Float? = null,
        val maxFps: Float? = null,
        val avgLow1Fps: Float? = null,
        val worstLow1Fps: Float? = null,
        val p50Ms: Float? = null,
        val p95Ms: Float? = null,
        val worstFrameMs: Float? = null,
        val totalHitches50Ms: Int = 0,
        val totalFreezes150Ms: Int = 0,
        val avgGpuLoad: Int? = null,
        val peakGpuLoad: Int? = null,
        val avgGpuMhz: Int? = null,
        val peakGpuMhz: Int? = null,
        val minGpuMhz: Int? = null,
        val gpuMaxMhz: Int? = null,
        val avgCpuLoad: Int? = null,
        val peakCpuLoad: Int? = null,
        val avgCpuMhz: Int? = null,
        val peakCpuMhz: Int? = null,
        val minCpuMhz: Int? = null,
        val cpuMaxMhz: Int? = null,
        val avgBigMhz: Int? = null,
        val peakBigMhz: Int? = null,
        val minBigMhz: Int? = null,
        val bigMaxMhz: Int? = null,
        val avgRamUsedMb: Int = 0,
        val peakRamUsedMb: Int = 0,
        val ramTotalMb: Int = 0,
        val peakCpuC: Int? = null,
        val peakGpuC: Int? = null,
        val peakBatteryC: Float? = null,
        val peakThermal: Int = 0,
        val avgWatts: Float? = null,
        val apiObserved: String? = null,
        val gameResolution: String? = null,
        val scalerObserved: String? = null,
        val fgObserved: String? = null,
        val hitches: List<PerfHitch> = emptyList(),
        val topProcesses: List<ProcessStat> = emptyList(),
        val recentTimeline: List<PerfSample> = emptyList(),
        val diagnosis: Diagnosis = Diagnosis(
            BottleneckKind.INSUFFICIENT_DATA,
            emptyList(),
            "Not enough telemetry yet",
            emptyList(),
        ),
    )

    data class LiveStatus(
        val active: Boolean,
        val activeSeconds: Int,
        val current: PerfSample?,
        val summary: PerfSummary,
    )

    fun summarize(
        samples: List<PerfSample>,
        hitches: List<PerfHitch> = emptyList(),
        topProcesses: List<ProcessStat> = emptyList(),
        startedAtMs: Long = samples.firstOrNull()?.wallMs ?: 0L,
        endedAtMs: Long = samples.lastOrNull()?.wallMs ?: startedAtMs,
        timelineTail: Int = 30,
    ): PerfSummary {
        if (samples.isEmpty()) {
            val emptyDiag = Diagnosis(
                BottleneckKind.INSUFFICIENT_DATA,
                emptyList(),
                "Waiting for frames and hardware telemetry...",
                listOf("Play for a few seconds with gameplay visible so FPS and load stabilize."),
            )
            return PerfSummary(
                sampleCount = 0,
                activeSeconds = 0,
                startedAtMs = startedAtMs,
                endedAtMs = endedAtMs,
                topProcesses = topProcesses,
                diagnosis = emptyDiag,
            )
        }

        val fpsVals = samples.mapNotNull { it.fps?.takeIf { f -> f > 0.1f && f.isFinite() } }
        val lowVals = samples.mapNotNull { it.low1Fps?.takeIf { f -> f > 0.1f && f.isFinite() } }
        val p50Vals = samples.mapNotNull { it.p50Ms?.takeIf { m -> m > 0f && m.isFinite() } }.sorted()
        val p95Vals = samples.mapNotNull { it.p95Ms?.takeIf { m -> m > 0f && m.isFinite() } }.sorted()
        val maxFrame = samples.mapNotNull { it.maxFrameMs?.takeIf { m -> m > 0f && m.isFinite() } }.maxOrNull()

        val gpuLoads = samples.mapNotNull { it.effectiveGpuLoad() }
        val gpuMhzs = samples.mapNotNull { it.gpuMhz?.takeIf { m -> m > 0 } }
        val gpuMax = samples.mapNotNull { it.gpuMaxMhz?.takeIf { m -> m > 0 } }.maxOrNull()

        val cpuLoads = samples.mapNotNull { it.effectiveCpuLoad() }
        val cpuMhzs = samples.mapNotNull { it.cpuMhz?.takeIf { m -> m > 0 } }
        val cpuMax = samples.mapNotNull { it.cpuMaxMhz?.takeIf { m -> m > 0 } }.maxOrNull()
        val bigMhzs = samples.mapNotNull { it.bigMhz?.takeIf { m -> m > 0 } }
        val bigMax = samples.mapNotNull { it.bigMaxMhz?.takeIf { m -> m > 0 } }.maxOrNull()

        val ramSamples = samples.filter { it.ramTotalMb > 0 }
        val ramTotal = ramSamples.maxOfOrNull { it.ramTotalMb } ?: 0
        val avgRam = if (ramSamples.isEmpty()) 0 else (ramSamples.sumOf { it.ramUsedMb.toLong() } / ramSamples.size).toInt()
        val peakRam = ramSamples.maxOfOrNull { it.ramUsedMb } ?: 0

        val wattsSamples = samples.mapNotNull { it.watts?.takeIf { w -> w > 0f && w.isFinite() } }

        val lastApi = samples.lastNotNullOrNull { sample ->
            sample.apiName?.let { name -> sample.apiBy?.let { by -> "$name via $by" } ?: name }
        }
        val lastRes = samples.lastNotNullOrNull { s ->
            if (s.gameWidth > 0 && s.gameHeight > 0) "${s.gameWidth}x${s.gameHeight}" else null
        }
        val lastScaler = samples.lastNotNullOrNull { it.scalerText?.takeIf { s -> s != "–" && !s.startsWith("off ") } }
        val lastFg = samples.lastNotNullOrNull { s ->
            when (s.fgState) {
                2 -> String.format(Locale.US, "active %.0f -> %.0f FPS (%.1f ms)", s.fgGameFps, s.fgShownFps, s.fgMs)
                4 -> String.format(Locale.US, "paused (GPU too busy at %.0f FPS)", s.fgGameFps)
                3 -> "unavailable"
                else -> null
            }
        }

        val partial = PerfSummary(
            sampleCount = samples.size,
            activeSeconds = (samples.last().elapsedSec - samples.first().elapsedSec + 1).coerceAtLeast(samples.size),
            startedAtMs = startedAtMs,
            endedAtMs = endedAtMs,
            avgFps = fpsVals.averageOrNull(),
            minFps = fpsVals.minOrNull(),
            maxFps = fpsVals.maxOrNull(),
            avgLow1Fps = lowVals.averageOrNull(),
            worstLow1Fps = lowVals.minOrNull(),
            p50Ms = medianOf(p50Vals),
            p95Ms = percentileOf(p95Vals, 0.90),
            worstFrameMs = maxFrame,
            totalHitches50Ms = samples.sumOf { it.hitches50Ms },
            totalFreezes150Ms = samples.sumOf { it.freezes150Ms },
            avgGpuLoad = gpuLoads.intAverageOrNull(),
            peakGpuLoad = gpuLoads.maxOrNull(),
            avgGpuMhz = gpuMhzs.intAverageOrNull(),
            peakGpuMhz = gpuMhzs.maxOrNull(),
            minGpuMhz = gpuMhzs.minOrNull(),
            gpuMaxMhz = gpuMax,
            avgCpuLoad = cpuLoads.intAverageOrNull(),
            peakCpuLoad = cpuLoads.maxOrNull(),
            avgCpuMhz = cpuMhzs.intAverageOrNull(),
            peakCpuMhz = cpuMhzs.maxOrNull(),
            minCpuMhz = cpuMhzs.minOrNull(),
            cpuMaxMhz = cpuMax,
            avgBigMhz = bigMhzs.intAverageOrNull(),
            peakBigMhz = bigMhzs.maxOrNull(),
            minBigMhz = bigMhzs.minOrNull(),
            bigMaxMhz = bigMax,
            avgRamUsedMb = avgRam,
            peakRamUsedMb = peakRam,
            ramTotalMb = ramTotal,
            peakCpuC = samples.mapNotNull { it.cpuC }.maxOrNull(),
            peakGpuC = samples.mapNotNull { it.gpuC }.maxOrNull(),
            peakBatteryC = samples.mapNotNull { it.batteryC }.maxOrNull(),
            peakThermal = samples.maxOfOrNull { it.thermal } ?: 0,
            avgWatts = wattsSamples.averageOrNull(),
            apiObserved = lastApi,
            gameResolution = lastRes,
            scalerObserved = lastScaler,
            fgObserved = lastFg,
            hitches = hitches.sortedByDescending { it.maxFrameMs }.take(8),
            topProcesses = topProcesses.take(6),
            recentTimeline = samples.takeLast(timelineTail),
        )
        return partial.copy(diagnosis = diagnose(partial, samples))
    }

    fun diagnose(summary: PerfSummary, samples: List<PerfSample> = summary.recentTimeline): Diagnosis {
        if (summary.sampleCount < 3) {
            return Diagnosis(
                BottleneckKind.INSUFFICIENT_DATA,
                emptyList(),
                "Need a few more seconds of gameplay telemetry to diagnose accurately.",
                listOf("Keep playing for at least 5–10 seconds, then capture a snapshot."),
            )
        }

        val scores = linkedMapOf<BottleneckKind, Int>()
        val reasons = linkedMapOf<BottleneckKind, String>()
        val advice = LinkedHashSet<String>()

        val avgFps = summary.avgFps ?: 0f
        val gpuAvg = summary.avgGpuLoad
        val cpuAvg = summary.avgCpuLoad
        val bigRatio = if (summary.avgBigMhz != null && summary.bigMaxMhz != null && summary.bigMaxMhz > 0) {
            summary.avgBigMhz.toFloat() / summary.bigMaxMhz.toFloat()
        } else null
        val gpuRatio = if (summary.avgGpuMhz != null && summary.gpuMaxMhz != null && summary.gpuMaxMhz > 0) {
            summary.avgGpuMhz.toFloat() / summary.gpuMaxMhz.toFloat()
        } else null

        // 1. Thermal throttling check: OS thermal warning >= moderate (2/3+) or clock sag under heat
        val gpuSag = summary.sampleCount >= 8 && summary.peakGpuMhz != null && summary.minGpuMhz != null &&
            summary.peakGpuMhz > 0 && (summary.peakGpuMhz - summary.minGpuMhz).toFloat() / summary.peakGpuMhz >= 0.25f &&
            ((summary.peakGpuC ?: 0) >= 43 || (summary.peakBatteryC ?: 0f) >= 40f || summary.peakThermal >= 2)
        val cpuSag = summary.sampleCount >= 8 && summary.peakBigMhz != null && summary.minBigMhz != null &&
            summary.peakBigMhz > 0 && (summary.peakBigMhz - summary.minBigMhz).toFloat() / summary.peakBigMhz >= 0.25f &&
            ((summary.peakCpuC ?: 0) >= 52 || (summary.peakBatteryC ?: 0f) >= 40f || summary.peakThermal >= 2)

        if (summary.peakThermal >= 3 || gpuSag || cpuSag) {
            val score = when {
                summary.peakThermal >= 3 -> 95
                gpuSag || cpuSag -> 84
                else -> 70
            }
            scores[BottleneckKind.THERMAL_THROTTLE] = score
            reasons[BottleneckKind.THERMAL_THROTTLE] = buildString {
                append("Device is thermally throttling (status=${thermalLabel(summary.peakThermal)}")
                summary.peakGpuC?.let { append(", GPU ${it}C") }
                summary.peakCpuC?.let { append(", CPU ${it}C") }
                summary.peakBatteryC?.let { append(String.format(Locale.US, ", Bat %.1fC", it)) }
                if (gpuSag) append(", GPU clock dropped ${summary.peakGpuMhz}->${summary.minGpuMhz} MHz")
                if (cpuSag) append(", Big CPU dropped ${summary.peakBigMhz}->${summary.minBigMhz} MHz")
                append(")")
            }
            advice += "Cap FPS (e.g. 30 FPS or Power target) and lower render resolution to stabilize clocks"
            if (summary.fgObserved != null && summary.fgObserved.startsWith("active")) {
                advice += "Set Frame Gen GPU cost to Fast or turn FG off while hot"
            }
        } else if (summary.peakThermal == 2) {
            scores[BottleneckKind.THERMAL_THROTTLE] = 55
            reasons[BottleneckKind.THERMAL_THROTTLE] = "Thermal status reached Warm/High; clocks may drop soon"
        }

        // 2. Memory pressure check: >88% used or <550 MB free
        if (summary.ramTotalMb > 0) {
            val freeMinMb = (summary.ramTotalMb - summary.peakRamUsedMb).coerceAtLeast(0)
            val usedPct = (summary.peakRamUsedMb * 100f / summary.ramTotalMb).roundToInt()
            if (usedPct >= 88 || freeMinMb <= 550) {
                scores[BottleneckKind.MEMORY_PRESSURE] = if (freeMinMb <= 350 || usedPct >= 93) 92 else 78
                reasons[BottleneckKind.MEMORY_PRESSURE] = "Low free RAM (${freeMinMb} MB free at peak, $usedPct% of ${summary.ramTotalMb} MB used)"
                advice += "Enable RAM Booster (Smart Auto) in Processor settings"
                advice += "If running Mali BCn conversion, test Texture Conversion -> Low memory (Level 1–2)"
            }
        }

        // 3. GPU-bound check
        if ((gpuAvg != null && gpuAvg >= 84 && (avgFps <= 0f || avgFps < 55f)) ||
            (summary.fgObserved?.startsWith("paused") == true) ||
            (gpuRatio != null && gpuRatio >= 0.85f && (cpuAvg ?: 0) < 60 && avgFps in 1f..45f)
        ) {
            val score = when {
                (gpuAvg ?: 0) >= 92 -> 90
                (gpuAvg ?: 0) >= 84 -> 82
                else -> 74
            }
            scores[BottleneckKind.GPU_BOUND] = score
            reasons[BottleneckKind.GPU_BOUND] = buildString {
                append("GPU is saturated (avg ${gpuAvg ?: "?"}% load")
                summary.avgGpuMhz?.let { mhz ->
                    append(" at $mhz")
                    summary.gpuMaxMhz?.let { append("/$it") }
                    append(" MHz")
                }
                if (avgFps > 0f) append(String.format(Locale.US, ", %.1f FPS", avgFps))
                append(")")
            }
            advice += "Lower container/game resolution (e.g. 960x540 or 854x480) + enable GSR upscaling"
            advice += "Lower shadows, AO, and anti-aliasing in-game; compare DXML vs DXVK for this title"
        }

        // 4. CPU / Translator-bound check (especially when GPU isn't maxed, OR high CPU/big-core saturation)
        val lowGpuWithSlowFps = gpuAvg != null && gpuAvg < 72 && avgFps in 1f..50f && ((cpuAvg ?: 0) >= 35 || (bigRatio ?: 0f) >= 0.70f)
        val highCpuOrBigCore = (cpuAvg != null && cpuAvg >= 60) || (bigRatio != null && bigRatio >= 0.85f && (gpuAvg ?: 0) < 82)
        if (lowGpuWithSlowFps || highCpuOrBigCore) {
            val score = when {
                lowGpuWithSlowFps && ((cpuAvg ?: 0) >= 55 || (bigRatio ?: 0f) >= 0.80f) -> 88
                lowGpuWithSlowFps -> 79
                (cpuAvg ?: 0) >= 72 -> 80
                else -> 70
            }
            scores[BottleneckKind.CPU_BOUND] = score
            reasons[BottleneckKind.CPU_BOUND] = buildString {
                append("CPU / translator bottleneck (CPU ${cpuAvg ?: "?"}%")
                if (summary.avgBigMhz != null && summary.bigMaxMhz != null) {
                    append(", Big cores ${summary.avgBigMhz}/${summary.bigMaxMhz} MHz")
                }
                gpuAvg?.let { append(", GPU only $it%") }
                append(")")
            }
            advice += "Test FEXCore Preset (Intermediate/Performance) + keep Force SSBS enabled"
            advice += "Compare Sync Mode (esync vs fsync vs ntsync) and pin game.exe to Fast cores only in Task Manager"
            advice += "On 64-bit games, also test Box64EC vs FEXCore in Processor settings"
        }

        // 5. Shader / Sync stutter check (frame pacing erratic or large freezes)
        val pacingRatio = if (summary.p95Ms != null && summary.p50Ms != null && summary.p50Ms > 0f) {
            summary.p95Ms / summary.p50Ms
        } else 1f
        val hitchRatePerMin = if (summary.activeSeconds > 0) summary.totalHitches50Ms * 60f / summary.activeSeconds else 0f
        if (summary.totalFreezes150Ms >= 2 || (summary.totalHitches50Ms >= 4 && (pacingRatio >= 2.2f || hitchRatePerMin >= 12f))) {
            val score = when {
                summary.totalFreezes150Ms >= 4 -> 86
                summary.totalHitches50Ms >= 10 -> 78
                else -> 68
            }
            scores[BottleneckKind.STUTTER] = score
            reasons[BottleneckKind.STUTTER] = String.format(
                Locale.US,
                "Severe frame pacing stutters (%d hitches >50ms, %d freezes >150ms, p50=%.1fms vs p95=%.1fms)",
                summary.totalHitches50Ms,
                summary.totalFreezes150Ms,
                summary.p50Ms ?: 0f,
                summary.p95Ms ?: 0f,
            )
            advice += "Check worst hitch timestamps below — spikes paired with log lines indicate shader compile or DX/audio stalls"
            if (avgFps >= 35f && advice.none { it.contains("Sync") }) {
                advice += "Try locking FPS slightly below average (e.g. 30 FPS) or testing esync/fsync for steadier frame pacing"
            }
        }

        if (scores.isEmpty()) {
            val summaryText = if (avgFps > 0f) {
                String.format(
                    Locale.US,
                    "Running cleanly around %.1f FPS (1%% low %.1f, GPU %s, CPU %s).",
                    avgFps,
                    summary.avgLow1Fps ?: avgFps,
                    gpuAvg?.let { "$it%" } ?: "n/a",
                    cpuAvg?.let { "$it%" } ?: "n/a",
                )
            } else {
                "No CPU, GPU, thermal, or memory bottleneck detected in this window."
            }
            return Diagnosis(
                primary = BottleneckKind.BALANCED,
                secondary = emptyList(),
                summary = summaryText,
                recommendations = listOf(
                    "Frame pacing looks balanced — you can try raising resolution/FPS cap or enabling Frame Gen if desired.",
                ),
            )
        }

        val ranked = scores.entries.sortedByDescending { it.value }.map { it.key }
        val primary = ranked.first()
        val secondary = ranked.drop(1).filter { (scores[it] ?: 0) >= 65 }
        val primaryText = reasons[primary] ?: primary.label
        val secondaryText = if (secondary.isNotEmpty()) {
            " Secondary pressure: ${secondary.joinToString(", ") { it.label }}."
        } else ""
        return Diagnosis(
            primary = primary,
            secondary = secondary,
            summary = "$primaryText.$secondaryText",
            recommendations = advice.take(5),
        )
    }

    fun formatPerfSection(
        summary: PerfSummary,
        maxTimelineRows: Int = 20,
        sanitize: (String) -> String = { Scrub.clean(it) },
    ): String {
        val sb = StringBuilder()
        sb.appendLine("#### Performance Telemetry (${summary.sampleCount} samples over ${summary.activeSeconds}s)")
        sb.appendLine("- **Bottleneck**: `${summary.diagnosis.primary.label}` — ${sanitize(summary.diagnosis.summary)}")
        summary.diagnosis.secondary.takeIf { it.isNotEmpty() }?.let { sec ->
            sb.appendLine("- **Secondary**: ${sec.joinToString(", ") { "`${it.label}`" }}")
        }
        val fpsLine = buildString {
            append(summary.avgFps?.let { String.format(Locale.US, "avg %.1f FPS", it) } ?: "avg n/a")
            summary.avgLow1Fps?.let { append(String.format(Locale.US, " · 1%% low %.1f", it)) }
            summary.minFps?.let { min ->
                summary.maxFps?.let { max -> append(String.format(Locale.US, " · range %.0f–%.0f", min, max)) }
            }
            summary.p50Ms?.let { p50 ->
                append(String.format(Locale.US, " · p50 %.1fms", p50))
            }
            summary.p95Ms?.let { p95 ->
                append(String.format(Locale.US, " · p95 %.1fms", p95))
            }
            summary.worstFrameMs?.let { worst ->
                append(String.format(Locale.US, " · worst %.0fms", worst))
            }
            append(" · hitches(>50ms)=${summary.totalHitches50Ms}, freezes(>150ms)=${summary.totalFreezes150Ms}")
        }
        sb.appendLine("- **Frames**: $fpsLine")

        val hwLine = buildString {
            append("GPU ")
            append(summary.avgGpuLoad?.let { "avg $it% (peak ${summary.peakGpuLoad ?: it}%)" } ?: "n/a")
            summary.avgGpuMhz?.let { avgM ->
                append(" @ $avgM")
                summary.peakGpuMhz?.let { if (it != avgM) append("–$it") }
                summary.gpuMaxMhz?.let { append("/$it") }
                append(" MHz")
            }
            append(" | CPU ")
            append(summary.avgCpuLoad?.let { "avg $it% (peak ${summary.peakCpuLoad ?: it}%)" } ?: "n/a")
            summary.avgBigMhz?.let { bigAvg ->
                append(" · Big $bigAvg")
                summary.minBigMhz?.let { if (it != bigAvg) append(" (min $it)") }
                summary.bigMaxMhz?.let { append("/$it") }
                append(" MHz")
            } ?: summary.avgCpuMhz?.let { cAvg ->
                append(" @ $cAvg MHz")
            }
        }
        sb.appendLine("- **Compute**: $hwLine")

        val memThermal = buildString {
            if (summary.ramTotalMb > 0) {
                append("RAM avg ${summary.avgRamUsedMb} / peak ${summary.peakRamUsedMb} MB of ${summary.ramTotalMb} MB")
            } else {
                append("RAM n/a")
            }
            val temps = listOfNotNull(
                summary.peakCpuC?.let { "CPU ${it}C" },
                summary.peakGpuC?.let { "GPU ${it}C" },
                summary.peakBatteryC?.let { String.format(Locale.US, "Bat %.1fC", it) },
            )
            if (temps.isNotEmpty()) append(" | Peak temps: ${temps.joinToString(", ")}")
            append(" | Thermal: `${thermalLabel(summary.peakThermal)}`")
            summary.avgWatts?.let { append(String.format(Locale.US, " | Avg power: %.1f W", it)) }
        }
        sb.appendLine("- **Memory & Thermals**: $memThermal")

        val pipeline = listOfNotNull(
            summary.apiObserved?.let { "API: `${sanitize(it)}`" },
            summary.gameResolution?.let { "Render: `${sanitize(it)}`" },
            summary.scalerObserved?.let { "Upscaler: `${sanitize(it)}`" },
            summary.fgObserved?.let { "FG: `${sanitize(it)}`" },
        )
        if (pipeline.isNotEmpty()) {
            sb.appendLine("- **Pipeline**: ${pipeline.joinToString(" · ")}")
        }

        if (summary.diagnosis.recommendations.isNotEmpty()) {
            sb.appendLine("- **Suggested Tweaks**:")
            summary.diagnosis.recommendations.forEach { tip ->
                sb.appendLine("  - ${sanitize(tip)}")
            }
        }

        if (summary.topProcesses.isNotEmpty()) {
            sb.appendLine("- **Top Processes**: " + summary.topProcesses.joinToString(", ") {
                "`${sanitize(it.name)}` (${it.rssMb}MB${if (it.cpuPct > 0f) String.format(Locale.US, ", %.0f%%cpu", it.cpuPct) else ""})"
            })
        }

        if (summary.hitches.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("#### Worst Frame Hitches")
            summary.hitches.take(6).forEach { h ->
                val metrics = buildString {
                    append(String.format(Locale.US, "t+%ds: %.0fms", h.elapsedSec, h.maxFrameMs))
                    h.fpsBefore?.let { append(String.format(Locale.US, " (at %.0f FPS)", it)) }
                    h.gpuLoad?.let { append(", GPU $it%") }
                    h.gpuMhz?.let { append("@${it}MHz") }
                    h.cpuLoad?.let { append(", CPU $it%") }
                    h.bigMhz?.let { append(", Big@${it}MHz") }
                    if (h.thermal >= 2) append(", therm=${thermalLabel(h.thermal)}")
                }
                sb.append("- `$metrics`")
                h.logLine?.takeIf { it.isNotBlank() }?.let { sb.append(" — log: `${sanitize(it.take(140))}`") }
                sb.appendLine()
            }
        }

        val tail = summary.recentTimeline.takeLast(maxTimelineRows)
        if (tail.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("#### Recent Timeline (1s intervals, last ${tail.size})")
            sb.appendLine("```text")
            tail.forEach { s ->
                val fpsStr = s.fps?.let { String.format(Locale.US, "%4.1f", it) } ?: "  --"
                val lowStr = s.low1Fps?.let { String.format(Locale.US, "%4.1f", it) } ?: "  --"
                val maxStr = s.maxFrameMs?.let { String.format(Locale.US, "%4.0f", it) } ?: "  --"
                val gpuStr = s.effectiveGpuLoad()?.let { "$it%".padStart(4) } ?: "  --"
                val gpuClk = s.gpuMhz?.let { "${it}M" } ?: "--"
                val cpuStr = s.effectiveCpuLoad()?.let { "$it%".padStart(4) } ?: "  --"
                val bigClk = s.bigMhz?.let { "${it}M" } ?: (s.cpuMhz?.let { "${it}M" } ?: "--")
                val noteStr = s.note?.takeIf { it.isNotBlank() }?.let { " | ${sanitize(it.take(60))}" } ?: ""
                sb.appendLine(
                    String.format(
                        Locale.US,
                        "t+%4ds fps=%s 1%%=%s max=%sms gpu=%s(%s) cpu=%s(big:%s) ram=%dMB%s",
                        s.elapsedSec, fpsStr, lowStr, maxStr, gpuStr, gpuClk, cpuStr, bigClk, s.ramUsedMb, noteStr,
                    ),
                )
            }
            sb.appendLine("```")
        }
        return sb.toString()
    }

    fun formatLiveSnapshot(
        gameTitle: String,
        appVersion: String,
        deviceSummary: String,
        features: Map<String, String>,
        summary: PerfSummary,
        recentLogs: List<String> = emptyList(),
        maxChars: Int = 36_000,
        sanitize: (String) -> String = { Scrub.clean(it) },
    ): String {
        val sb = StringBuilder()
        sb.appendLine("### Orion Live Performance Snapshot")
        sb.appendLine("- **Game**: `${sanitize(gameTitle)}`")
        if (appVersion.isNotBlank()) sb.appendLine("- **Orion**: $appVersion")
        if (deviceSummary.isNotBlank()) sb.appendLine("- **Device**: $deviceSummary")
        if (features.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("#### Active Config")
            features.forEach { (k, v) ->
                if (v.isNotBlank()) sb.appendLine("- **$k**: `${sanitize(v)}`")
            }
        }
        sb.appendLine()
        sb.append(formatPerfSection(summary, maxTimelineRows = 30, sanitize = sanitize))

        val filteredLogs = recentLogs.filter { it.isNotBlank() }.takeLast(40)
        if (filteredLogs.isNotEmpty() && sb.length < maxChars - 512) {
            sb.appendLine()
            sb.appendLine("#### Recent Log Context (last ${filteredLogs.size} lines)")
            sb.appendLine("```text")
            for (line in filteredLogs) {
                val clean = sanitize(line)
                if (sb.length + clean.length + 16 >= maxChars) break
                sb.appendLine(clean)
            }
            sb.appendLine("```")
        }

        val out = sb.toString()
        return if (out.length > maxChars) out.take(maxChars - 32) + "\n...(truncated)\n" else out
    }

    fun thermalLabel(status: Int): String = when {
        status >= 4 -> "critical($status)"
        status == 3 -> "severe(3)"
        status == 2 -> "high(2)"
        status == 1 -> "light(1)"
        else -> "ok(0)"
    }

    private fun List<Float>.averageOrNull(): Float? =
        if (isEmpty()) null else (sumOf { it.toDouble() } / size).toFloat()

    private fun List<Int>.intAverageOrNull(): Int? =
        if (isEmpty()) null else (sumOf { it.toLong() } * 1.0 / size).roundToInt()

    private fun medianOf(sorted: List<Float>): Float? =
        if (sorted.isEmpty()) null else sorted[sorted.size / 2]

    private fun percentileOf(sorted: List<Float>, p: Double): Float? {
        if (sorted.isEmpty()) return null
        val idx = ((sorted.size - 1) * p).roundToInt().coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    private inline fun <T, R : Any> List<T>.lastNotNullOrNull(block: (T) -> R?): R? {
        for (i in lastIndex downTo 0) {
            block(this[i])?.let { return it }
        }
        return null
    }
}
