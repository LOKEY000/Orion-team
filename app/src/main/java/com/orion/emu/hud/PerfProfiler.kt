package com.orion.emu.hud

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.system.Os
import android.system.OsConstants
import com.orion.emu.library.DiagnosticsStore
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Runtime performance and bottleneck profiler. Reuses [PerformanceHud]'s hardware/frame sampling
 * without creating duplicate Mali/sysfs readers, enriches each 1s bucket with per-cluster CPU
 * clocks, process CPU/RSS breakdown, game render size, and correlated log lines, and produces
 * live clipboard-ready snapshots or persisted session telemetry.
 */
class PerfProfiler(
    private val context: Context,
    private val hud: PerformanceHud,
    private val gameSizeSupplier: (() -> Pair<Int, Int>)? = null,
) {
    data class SnapshotResult(
        val file: File,
        val summary: PerfAnalyzer.PerfSummary,
        val markdown: String,
    )

    private val app = context.applicationContext
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OrionPerfProfiler").apply { priority = Thread.MIN_PRIORITY }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)

    @Volatile
    private var paused = false

    private val lock = Any()
    private val samples = ArrayDeque<PerfAnalyzer.PerfSample>(MAX_SAMPLES)
    private val hitches = ArrayList<PerfAnalyzer.PerfHitch>()
    private var topProcesses: List<PerfAnalyzer.ProcessStat> = emptyList()
    private var lastSummary: PerfAnalyzer.PerfSummary? = null

    private var activeStartedAtMs = 0L
    private var elapsedSeconds = 0
    private var prevTickNanos = 0L
    private var prevFrameWindowNanos = 0L
    private var lastProcessScanNanos = 0L
    private var lastRingTailSeen: String? = null

    // Per-process tick tracking on the worker thread only.
    private val ticksPerSec = Os.sysconf(OsConstants._SC_CLK_TCK).coerceAtLeast(1L)
    private val pageSizeKb = (Os.sysconf(OsConstants._SC_PAGESIZE) / 1024L).coerceAtLeast(4L)
    private val cpuCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    private var prevProcTicks = emptyMap<Int, Long>()
    private var prevProcSampleNanos = 0L

    private val clusters = discoverClusters(cpuCount)

    val isActive: Boolean get() = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        synchronized(lock) {
            if (activeStartedAtMs == 0L) activeStartedAtMs = System.currentTimeMillis()
            val now = System.nanoTime()
            prevTickNanos = 0L
            prevFrameWindowNanos = now
            lastRingTailSeen = DiagnosticsStore.ring.snapshot().lastOrNull()
        }
        hud.sampleObserver = { snap ->
            if (running.get()) {
                runCatching { worker.execute { processSnapshot(snap) } }
            }
        }
    }

    fun stop() {
        if (running.getAndSet(false)) {
            hud.sampleObserver = null
            flushToStore()
        }
    }

    fun setPaused(isPaused: Boolean) {
        paused = isPaused
        if (isPaused) {
            synchronized(lock) {
                prevFrameWindowNanos = System.nanoTime()
            }
        }
    }

    fun destroy() {
        running.set(false)
        hud.sampleObserver = null
        runCatching { worker.shutdownNow() }
    }

    fun liveStatus(): PerfAnalyzer.LiveStatus {
        synchronized(lock) {
            val sum = lastSummary ?: PerfAnalyzer.summarize(samples.toList(), hitches, topProcesses)
            lastSummary = sum
            return PerfAnalyzer.LiveStatus(
                active = running.get(),
                activeSeconds = sum.activeSeconds,
                current = samples.lastOrNull(),
                summary = sum,
            )
        }
    }

    fun buildSummary(): PerfAnalyzer.PerfSummary {
        synchronized(lock) {
            val sum = PerfAnalyzer.summarize(
                samples = samples.toList(),
                hitches = hitches.toList(),
                topProcesses = topProcesses,
                startedAtMs = activeStartedAtMs,
                endedAtMs = System.currentTimeMillis(),
            )
            lastSummary = sum
            return sum
        }
    }

    fun flushToStore() {
        val sum = buildSummary()
        if (sum.sampleCount > 0) {
            DiagnosticsStore.savePerfSummary(app, sum)
        }
    }

    /**
     * Captures a live snapshot right now: writes `perf.json`, saves a `.md` report in `Orion/logs/`
     * and the active diagnostic session, and optionally copies the compact Markdown report to the
     * Android clipboard so it can be pasted immediately while the game is still running.
     */
    fun captureLiveSnapshot(
        gameTitle: String,
        features: Map<String, String>,
        copyToClipboard: Boolean,
    ): SnapshotResult {
        val sum = buildSummary()
        if (sum.sampleCount > 0) {
            DiagnosticsStore.savePerfSummary(app, sum)
        }
        val recentLogs = DiagnosticsStore.captureLiveLogTail(app, maxLines = 45)
        val markdown = PerfAnalyzer.formatLiveSnapshot(
            gameTitle = gameTitle,
            appVersion = DiagnosticsStore.currentAppVersion(),
            deviceSummary = DiagnosticsStore.currentDeviceSummary(),
            features = features,
            summary = sum,
            recentLogs = recentLogs,
        )
        val file = DiagnosticsStore.saveLiveSnapshot(app, gameTitle, markdown)
        if (copyToClipboard) {
            val postCopy = {
                val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Orion Perf Snapshot ($gameTitle)", markdown))
                Unit
            }
            if (Looper.myLooper() == Looper.getMainLooper()) postCopy() else mainHandler.post { postCopy() }
        }
        return SnapshotResult(file, sum, markdown)
    }

    private fun processSnapshot(snap: PerformanceHud.SampleSnapshot) {
        if (!running.get()) return
        if (paused) {
            synchronized(lock) { prevFrameWindowNanos = snap.nanos }
            return
        }
        synchronized(lock) {
            if (prevTickNanos != 0L && (snap.nanos - prevTickNanos) < SAMPLE_MIN_INTERVAL_NS) return
            val winStart = if (prevFrameWindowNanos > 0L) prevFrameWindowNanos else snap.nanos - 1_000_000_000L
            prevTickNanos = snap.nanos
            prevFrameWindowNanos = snap.nanos
            elapsedSeconds++

            val window = hud.frames.readWindow(winStart, snap.nanos)
            val dev = snap.device
            val clusterClocks = readClusterClocks()
            val (gw, gh) = runCatching { gameSizeSupplier?.invoke() ?: (0 to 0) }.getOrDefault(0 to 0)

            val fgArr = snap.fg
            val fgState = if (fgArr != null && fgArr.isNotEmpty()) fgArr[0].toInt() else 0
            val fgGameFps = if (fgArr != null && fgArr.size > 2) fgArr[2] else 0f
            val fgShownFps = if (fgArr != null && fgArr.size > 3) fgArr[3] else 0f
            val fgMs = if (fgArr != null && fgArr.size > 4) fgArr[4] else 0f

            val fps = snap.frameReading?.fps ?: window?.fps
            val low1 = snap.frameReading?.low
            val ramUsedMb = if (dev != null) (dev.ramUsed / (1024L * 1024L)).toInt() else 0
            val ramTotalMb = if (dev != null) (dev.ramTotal / (1024L * 1024L)).toInt() else 0

            val ringLines = DiagnosticsStore.ring.snapshot()
            val latestMeaningfulLog = findNewestMeaningfulLine(ringLines)
            val hasHitch = window != null && (window.hitches50Ms > 0 || window.freezes150Ms > 0)
            val note = when {
                dev != null && dev.thermal >= 3 -> "THERMAL-${dev.thermal}"
                hasHitch && latestMeaningfulLog != null -> latestMeaningfulLog
                window != null && window.freezes150Ms > 0 -> "FREEZE ${window.maxMs.roundToInt()}ms"
                window != null && window.hitches50Ms > 0 -> "HITCH ${window.maxMs.roundToInt()}ms"
                fgState == 4 -> "FG PAUSED"
                else -> null
            }

            val sample = PerfAnalyzer.PerfSample(
                elapsedSec = elapsedSeconds,
                wallMs = snap.wallMs,
                fps = fps,
                low1Fps = low1,
                p50Ms = window?.p50Ms,
                p95Ms = window?.p95Ms,
                maxFrameMs = window?.maxMs,
                hitches50Ms = window?.hitches50Ms ?: 0,
                freezes150Ms = window?.freezes150Ms ?: 0,
                cpuLoad = dev?.cpuLoad,
                shizukuCpuLoad = dev?.shizukuCpuLoad,
                cpuMhz = dev?.cpuMhz,
                cpuMaxMhz = dev?.cpuMaxMhz,
                littleMhz = clusterClocks.littleMhz,
                littleMaxMhz = clusters.littleMaxMhz,
                bigMhz = clusterClocks.bigMhz,
                bigMaxMhz = clusters.bigMaxMhz,
                gpuLoad = dev?.gpuLoad,
                shizukuGpuLoad = dev?.shizukuGpuLoad,
                gpuMhz = dev?.gpuMhz,
                gpuMaxMhz = dev?.gpuMaxMhz,
                ramUsedMb = ramUsedMb,
                ramTotalMb = ramTotalMb,
                cpuC = dev?.shizukuCpuCelsius ?: dev?.cpuCelsius,
                gpuC = dev?.shizukuGpuCelsius ?: dev?.gpuCelsius,
                batteryC = dev?.batteryCelsius,
                socC = dev?.socCelsius,
                thermal = dev?.thermal ?: 0,
                watts = dev?.watts,
                charging = dev?.charging ?: false,
                apiName = snap.api?.name,
                apiBy = snap.api?.by,
                fgState = fgState,
                fgGameFps = fgGameFps,
                fgShownFps = fgShownFps,
                fgMs = fgMs,
                gameWidth = gw,
                gameHeight = gh,
                scalerText = PerformanceHud.scalingText(snap.scalingState),
                note = note,
            )

            if (samples.size >= MAX_SAMPLES) samples.removeFirst()
            samples.addLast(sample)

            if (window != null && window.maxMs >= 50f) {
                hitches += PerfAnalyzer.PerfHitch(
                    elapsedSec = elapsedSeconds,
                    maxFrameMs = window.maxMs,
                    fpsBefore = fps,
                    gpuLoad = dev?.gpuLoad ?: dev?.shizukuGpuLoad,
                    gpuMhz = dev?.gpuMhz,
                    cpuLoad = dev?.cpuLoad ?: dev?.shizukuCpuLoad,
                    bigMhz = clusterClocks.bigMhz,
                    thermal = dev?.thermal ?: 0,
                    logLine = latestMeaningfulLog,
                )
                if (hitches.size > MAX_HITCHES_KEPT) {
                    val sorted = hitches.sortedByDescending { it.maxFrameMs }.take(MAX_HITCHES_TOP)
                    hitches.clear()
                    hitches.addAll(sorted)
                }
            }

            if (snap.nanos - lastProcessScanNanos >= PROCESS_SCAN_INTERVAL_NS) {
                lastProcessScanNanos = snap.nanos
                topProcesses = scanTopProcesses(snap.nanos)
            }

            lastSummary = PerfAnalyzer.summarize(
                samples = samples.toList(),
                hitches = hitches.toList(),
                topProcesses = topProcesses,
                startedAtMs = activeStartedAtMs,
                endedAtMs = snap.wallMs,
            )
            // Persist periodically (~every 15s) so abrupt OOM kills still keep recent perf data.
            if (elapsedSeconds % 15 == 0) {
                DiagnosticsStore.savePerfSummary(app, lastSummary)
            }
        }
    }

    private fun findNewestMeaningfulLine(ringLines: List<String>): String? {
        if (ringLines.isEmpty()) return null
        val newest = ringLines.lastOrNull() ?: return null
        if (newest == lastRingTailSeen) return null
        lastRingTailSeen = newest
        for (i in ringLines.lastIndex downTo maxOf(0, ringLines.lastIndex - 12)) {
            val line = ringLines[i].trim()
            if (line.isEmpty() || line.contains(":fixme:")) continue
            if (line.contains("err:", ignoreCase = true) ||
                line.contains("shader", ignoreCase = true) ||
                line.contains("warning", ignoreCase = true) ||
                line.contains("DXMALI", ignoreCase = true) ||
                line.contains("pipeline", ignoreCase = true) ||
                line.contains("bcn", ignoreCase = true)
            ) {
                return line.take(140)
            }
        }
        return null
    }

    private class ClusterLayout(
        val littleCores: List<Int>,
        val bigCores: List<Int>,
        val littleMaxMhz: Int?,
        val bigMaxMhz: Int?,
    )

    private data class ClusterClocks(val littleMhz: Int?, val bigMhz: Int?)

    private fun discoverClusters(cores: Int): ClusterLayout {
        val maxKhz = (0 until cores).map { c ->
            readNumber("/sys/devices/system/cpu/cpu$c/cpufreq/cpuinfo_max_freq") ?: 0L
        }
        val valid = maxKhz.filter { it > 0L }
        if (valid.isEmpty()) return ClusterLayout((0 until cores).toList(), emptyList(), null, null)
        val minK = valid.min()
        val maxK = valid.max()
        val threshold = minK + ((maxK - minK) * 0.45).toLong()
        val little = ArrayList<Int>()
        val big = ArrayList<Int>()
        for (c in 0 until cores) {
            if (maxK > minK && maxKhz[c] >= threshold) big += c else little += c
        }
        if (big.isEmpty()) big.addAll(little)
        val littleMax = little.mapNotNull { maxKhz[it].takeIf { v -> v > 0 } }.maxOrNull()?.let { (it / 1000).toInt() }
        val bigMax = big.mapNotNull { maxKhz[it].takeIf { v -> v > 0 } }.maxOrNull()?.let { (it / 1000).toInt() }
        return ClusterLayout(little, big, littleMax, bigMax)
    }

    private fun readClusterClocks(): ClusterClocks {
        fun meanMhz(list: List<Int>): Int? {
            if (list.isEmpty()) return null
            var sum = 0L
            var count = 0
            for (c in list) {
                val khz = readNumber("/sys/devices/system/cpu/cpu$c/cpufreq/scaling_cur_freq") ?: continue
                if (khz > 0) {
                    sum += khz / 1000L
                    count++
                }
            }
            return if (count == 0) null else (sum / count).toInt()
        }
        return ClusterClocks(meanMhz(clusters.littleCores), meanMhz(clusters.bigCores))
    }

    private fun scanTopProcesses(nowNanos: Long): List<PerfAnalyzer.ProcessStat> {
        val currentTicks = HashMap<Int, Long>()
        val entries = ArrayList<PerfAnalyzer.ProcessStat>()
        val elapsedSec = if (prevProcSampleNanos > 0L) (nowNanos - prevProcSampleNanos) / 1e9 else 0.0

        val procDirs = File("/proc").list().orEmpty()
        for (entry in procDirs) {
            val pid = entry.toIntOrNull() ?: continue
            val statText = runCatching { File("/proc/$pid/stat").bufferedReader().use { it.readLine() } }.getOrNull() ?: continue
            val ticks = ProcessCpu.parseTicks(statText) ?: continue
            currentTicks[pid] = ticks

            val rssPages = runCatching {
                val statm = File("/proc/$pid/statm").bufferedReader().use { it.readLine() } ?: return@runCatching 0L
                statm.trim().split(' ').getOrNull(1)?.toLongOrNull() ?: 0L
            }.getOrDefault(0L)
            val rssMb = ((rssPages * pageSizeKb) / 1024L).toInt()

            val prev = prevProcTicks[pid]
            val cpuPct = if (prev != null && elapsedSec > 0.2) {
                (((ticks - prev).coerceAtLeast(0L) * 100.0) / (elapsedSec * ticksPerSec * cpuCount)).toFloat()
            } else 0f

            if (rssMb < 8 && cpuPct < 1.0f) continue

            val name = readProcessName(pid, statText)
            entries += PerfAnalyzer.ProcessStat(pid, name, rssMb, cpuPct)
        }

        prevProcTicks = currentTicks
        prevProcSampleNanos = nowNanos
        return entries.sortedWith(compareByDescending<PerfAnalyzer.ProcessStat> { it.cpuPct }.thenByDescending { it.rssMb }).take(6)
    }

    private fun readProcessName(pid: Int, statLine: String): String {
        val cmdline = runCatching {
            File("/proc/$pid/cmdline").readText().replace('\u0000', ' ').trim()
        }.getOrNull().orEmpty()
        if (cmdline.isNotEmpty()) {
            val exeToken = cmdline.split(Regex("\\s+")).firstOrNull {
                it.endsWith(".exe", ignoreCase = true) || it.contains("\\")
            }
            if (!exeToken.isNullOrBlank()) {
                return exeToken.substringAfterLast('\\').substringAfterLast('/').take(32)
            }
            val first = cmdline.substringBefore(' ').substringAfterLast('/')
            if (first.isNotBlank() && !first.equals("wine", true) && !first.equals("wine64", true)) {
                return first.take(32)
            }
        }
        val open = statLine.indexOf('(')
        val close = statLine.lastIndexOf(')')
        if (open in 0 until close) return statLine.substring(open + 1, close).take(32)
        return "pid:$pid"
    }

    private fun readNumber(path: String): Long? = runCatching {
        File(path).bufferedReader().use { it.readLine() }?.trim()?.toLongOrNull()
    }.getOrNull()

    private companion object {
        const val MAX_SAMPLES = 3_600
        const val MAX_HITCHES_TOP = 16
        const val MAX_HITCHES_KEPT = 32
        const val SAMPLE_MIN_INTERVAL_NS = 850_000_000L
        const val PROCESS_SCAN_INTERVAL_NS = 5_000_000_000L
    }
}
