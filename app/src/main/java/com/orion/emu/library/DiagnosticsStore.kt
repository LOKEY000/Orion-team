package com.orion.emu.library

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.preference.PreferenceManager
import com.orion.emu.BuildConfig
import com.orion.emu.hud.PerfAnalyzer
import com.orion.emu.ingame.GameLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Local-only emulator diagnostics, crash, and performance telemetry store. Captures active feature
 * flags at launch, guest stdout/stderr, PulseAudio daemon logs, component logs, uncaught
 * exceptions, Android ApplicationExitInfo crash/ANR/OOM events, and Performance Monitor summaries
 * & live snapshots.
 */
object DiagnosticsStore {
    private const val MAX_SESSIONS = 25
    private const val RING_LINES = 1_200
    private const val MAX_FILE_READ_BYTES = 128 * 1024
    private const val PREF_ACTIVE_ID = "diag_active_session_id"
    private const val PREF_EXITS_SEEN = "diag_exits_seen"
    private const val PREF_NEXT_RUN_DEBUG = "diag_next_run_debug"
    private const val PREF_NEXT_RUN_PERF = "diag_next_run_perf"
    private const val PREF_PERF_ALWAYS = "diag_perf_monitor_always"
    private const val PREF_PERF_DXML_STATS = "diag_perf_dxml_framestats"

    data class SessionRecord(
        val id: String,
        val game: String,
        val container: String,
        val status: String,
        val exitCode: Int?,
        val exitDescription: String,
        val startedAtMs: Long,
        val endedAtMs: Long,
        val features: Map<String, String>,
        val analysis: DiagnosticsAnalyzer.AnalysisResult,
        val dir: File,
        val perfSummary: PerfAnalyzer.PerfSummary? = null,
    )

    data class ExportZipResult(
        val zipFile: File,
        val logFiles: Int,
        val sessionCount: Int,
    )

    /** Live ring buffer of guest stdout/stderr lines for the running session. */
    val ring = LineRing(RING_LINES)

    @Volatile
    var activeDebugCapture: Boolean = false
        private set

    @Volatile
    private var activeId: String? = null

    private fun prefs(context: Context) = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)

    private fun sessionsRoot(context: Context): File =
        File(context.applicationContext.filesDir, "diagnostics/sessions").also { it.mkdirs() }

    private fun sessionDir(context: Context, id: String): File = File(sessionsRoot(context), id)

    fun currentAppVersion(): String =
        "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, ${BuildConfig.BUILD_TYPE})"

    fun currentDeviceSummary(): String {
        val soc = if (Build.VERSION.SDK_INT >= 31 && !Build.SOC_MODEL.isNullOrBlank()) " (${Build.SOC_MODEL})" else ""
        return "${Build.MANUFACTURER} ${Build.MODEL}$soc · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) · ${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}"
    }

    fun isNextRunDebug(context: Context): Boolean = prefs(context).getBoolean(PREF_NEXT_RUN_DEBUG, false)

    fun setNextRunDebug(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(PREF_NEXT_RUN_DEBUG, enabled).apply()
    }

    /** Reads and clears the one-shot verbose log capture flag at launch. */
    fun consumeNextRunDebug(context: Context): Boolean {
        val p = prefs(context)
        val enabled = p.getBoolean(PREF_NEXT_RUN_DEBUG, false)
        if (enabled) p.edit().putBoolean(PREF_NEXT_RUN_DEBUG, false).apply()
        return enabled
    }

    fun isPerfMonitorAlways(context: Context): Boolean = prefs(context).getBoolean(PREF_PERF_ALWAYS, false)

    fun setPerfMonitorAlways(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(PREF_PERF_ALWAYS, enabled).apply()
    }

    fun isNextRunPerfMonitor(context: Context): Boolean = prefs(context).getBoolean(PREF_NEXT_RUN_PERF, false)

    fun setNextRunPerfMonitor(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(PREF_NEXT_RUN_PERF, enabled).apply()
    }

    /** Reads and clears the one-shot performance monitor flag at launch. */
    fun consumeNextRunPerfMonitor(context: Context): Boolean {
        val p = prefs(context)
        val enabled = p.getBoolean(PREF_NEXT_RUN_PERF, false)
        if (enabled) p.edit().putBoolean(PREF_NEXT_RUN_PERF, false).apply()
        return enabled
    }

    fun isPerfDxmlStats(context: Context): Boolean = prefs(context).getBoolean(PREF_PERF_DXML_STATS, true)

    fun setPerfDxmlStats(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(PREF_PERF_DXML_STATS, enabled).apply()
    }

    /**
     * Installs an uncaught-exception hook and reconciles any crashed/killed prior session on startup.
     */
    fun install(app: Application) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { recordUncaughtCrash(app, thread.name, error.stackTraceToString()) }
            previous?.uncaughtException(thread, error)
        }
        Thread { runCatching { reconcilePreviousSessions(app) } }.apply { priority = Thread.MIN_PRIORITY }.start()
    }

    /**
     * Writes session metadata immediately at game/container launch so an instant native crash
     * or OOM kill still leaves behind the exact active feature flags and log paths.
     */
    fun startSession(
        context: Context,
        game: String,
        container: String,
        features: Map<String, String>,
        gameLogPath: String?,
        pulseLogPath: String?,
        componentLogFolder: String?,
        debugCapture: Boolean = false,
    ) {
        activeDebugCapture = debugCapture
        val now = System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))
        val id = "${stamp}_${UUID.randomUUID().toString().take(6)}"
        activeId = id
        ring.clear()

        val dir = sessionDir(context, id).also { it.mkdirs() }
        val meta = JSONObject()
            .put("id", id)
            .put("game", game)
            .put("container", container)
            .put("status", "running")
            .put("startedAt", now)
            .put("endedAt", 0L)
            .put("appVersion", currentAppVersion())
            .put("deviceSummary", currentDeviceSummary())
            .put("gameLogPath", gameLogPath.orEmpty())
            .put("pulseLogPath", pulseLogPath.orEmpty())
            .put("componentLogFolder", componentLogFolder.orEmpty())
            .put("componentLogSince", now - 5_000L)
            .put("features", JSONObject().apply { features.forEach { (k, v) -> put(k, v) } })

        writeJson(File(dir, "meta.json"), meta)
        prefs(context).edit().putString(PREF_ACTIVE_ID, id).commit()
        pruneOldSessions(context)
    }

    fun updateFeatures(context: Context, updates: Map<String, String>) {
        val id = activeId ?: prefs(context).getString(PREF_ACTIVE_ID, null) ?: return
        val metaFile = File(sessionDir(context, id), "meta.json")
        val meta = readJson(metaFile) ?: return
        val features = meta.optJSONObject("features") ?: JSONObject().also { meta.put("features", it) }
        updates.forEach { (k, v) -> features.put(k, v) }
        writeJson(metaFile, meta)
    }

    fun updatePaths(
        context: Context,
        gameLogPath: String? = null,
        pulseLogPath: String? = null,
        componentLogFolder: String? = null,
    ) {
        val id = activeId ?: prefs(context).getString(PREF_ACTIVE_ID, null) ?: return
        val metaFile = File(sessionDir(context, id), "meta.json")
        val meta = readJson(metaFile) ?: return
        if (!gameLogPath.isNullOrBlank()) meta.put("gameLogPath", gameLogPath)
        if (!pulseLogPath.isNullOrBlank()) meta.put("pulseLogPath", pulseLogPath)
        if (!componentLogFolder.isNullOrBlank()) meta.put("componentLogFolder", componentLogFolder)
        writeJson(metaFile, meta)
    }

    /** Saves the current [PerfAnalyzer.PerfSummary] into the active session directory. */
    fun savePerfSummary(context: Context, summary: PerfAnalyzer.PerfSummary?) {
        if (summary == null || summary.sampleCount == 0) return
        val id = activeId ?: prefs(context).getString(PREF_ACTIVE_ID, null) ?: return
        val dir = sessionDir(context, id)
        writeJson(File(dir, "perf.json"), summaryToJson(summary))
    }

    /** Saves a live performance snapshot into Orion/logs AND attaches it to the active session. */
    fun saveLiveSnapshot(context: Context, gameTitle: String, markdown: String): File {
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val safeName = gameTitle.lowercase(Locale.US).replace(Regex("[^a-z0-9._-]+"), "_").trim('_').ifEmpty { "orion" }

        val id = activeId ?: prefs(context).getString(PREF_ACTIVE_ID, null)
        if (id != null) {
            runCatching {
                val snapsDir = File(sessionDir(context, id), "snapshots").also { it.mkdirs() }
                File(snapsDir, "snapshot_$stamp.md").writeText(markdown)
            }
        }

        val logsFolder = GameLog.folder(context)
        val out = File(logsFolder, "perf_${safeName}_$stamp.md")
        out.writeText(markdown)
        return out
    }

    /** Captures a tail of live runtime/component logs for live mid-game perf snapshots. */
    fun captureLiveLogTail(context: Context, maxLines: Int = 40): List<String> {
        val out = ArrayList<String>()
        val id = activeId ?: prefs(context).getString(PREF_ACTIVE_ID, null)
        val meta = id?.let { readJson(File(sessionDir(context, it), "meta.json")) }
        val wineTail = ring.snapshot().takeLast(maxLines)
        wineTail.forEach { out += "[wine] $it" }

        val compDir = meta?.optString("componentLogFolder").orEmpty()
        val since = meta?.optLong("componentLogSince", 0L) ?: 0L
        if (compDir.isNotBlank()) {
            File(compDir).listFiles { f -> f.isFile && f.name.endsWith(".log") && f.lastModified() >= since }
                .orEmpty()
                .sortedByDescending { it.lastModified() }
                .take(3)
                .forEach { src ->
                    readFileTailLines(src).takeLast(12).forEach { line -> out += "[${src.name}] $line" }
                }
        }

        val pulsePath = meta?.optString("pulseLogPath").orEmpty()
        if (pulsePath.isNotBlank()) {
            readFileTailLines(File(pulsePath)).takeLast(10).forEach { line -> out += "[pulse] $line" }
        }
        return out.takeLast(maxLines)
    }

    /** Captures logs and finalizes the running game session on termination or user exit. */
    fun finishSession(
        context: Context,
        exitStatus: Int,
        ranMs: Long,
        byPlayer: Boolean,
        perfSummary: PerfAnalyzer.PerfSummary? = null,
    ) {
        activeDebugCapture = false
        val id = activeId ?: prefs(context).getString(PREF_ACTIVE_ID, null) ?: return
        activeId = null
        prefs(context).edit().remove(PREF_ACTIVE_ID).apply()

        val dir = sessionDir(context, id)
        val metaFile = File(dir, "meta.json")
        val meta = readJson(metaFile) ?: return
        if (meta.optString("status") == "app-crash") return

        if (perfSummary != null && perfSummary.sampleCount > 0) {
            writeJson(File(dir, "perf.json"), summaryToJson(perfSummary))
        }

        val abnormal = !byPlayer && (exitStatus >= 128 || (exitStatus != 0 && ranMs < 30_000L))
        val statusLabel = if (abnormal) "game-crash" else "ok"
        meta.put("status", statusLabel)
        meta.put("exitCode", exitStatus)
        meta.put("endedAt", System.currentTimeMillis())
        writeJson(metaFile, meta)

        captureArtifacts(dir, meta, logcatLimit = if (abnormal) 700 else 500)
    }

    private fun recordUncaughtCrash(context: Context, threadName: String, stack: String) {
        activeDebugCapture = false
        val now = System.currentTimeMillis()
        val id = activeId ?: prefs(context).getString(PREF_ACTIVE_ID, null) ?: run {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))
            "${stamp}_app_${UUID.randomUUID().toString().take(4)}"
        }
        activeId = null
        prefs(context).edit().remove(PREF_ACTIVE_ID).commit()

        val dir = sessionDir(context, id).also { it.mkdirs() }
        val metaFile = File(dir, "meta.json")
        val meta = readJson(metaFile) ?: JSONObject()
            .put("id", id)
            .put("game", "Orion App")
            .put("container", "")
            .put("startedAt", now)
            .put("appVersion", currentAppVersion())
            .put("deviceSummary", currentDeviceSummary())
            .put("features", JSONObject().put("thread", threadName))

        meta.put("status", "app-crash")
        meta.put("endedAt", now)
        meta.put("exitDescription", "Uncaught exception on thread $threadName")
        writeJson(metaFile, meta)

        File(dir, "stack.txt").writeText(stack)
        captureArtifacts(dir, meta, logcatLimit = 600)
    }

    private fun reconcilePreviousSessions(context: Context) {
        val appPrefs = prefs(context)
        val pendingId = appPrefs.getString(PREF_ACTIVE_ID, null)

        var matchedCrashKind: String? = null
        var matchedExitCode: Int? = null
        var matchedDescription = ""
        var matchedTime = System.currentTimeMillis()

        if (Build.VERSION.SDK_INT >= 30) {
            val seen = appPrefs.getLong(PREF_EXITS_SEEN, 0L)
            val ends = context.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(context.packageName, 0, 6)
                ?.filter { it.timestamp > seen }
                ?.sortedBy { it.timestamp }
                .orEmpty()
            for (end in ends) {
                val kind = when (end.reason) {
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "native-crash"
                    ApplicationExitInfo.REASON_ANR -> "anr"
                    ApplicationExitInfo.REASON_LOW_MEMORY ->
                        if (end.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE) "oom" else null
                    ApplicationExitInfo.REASON_CRASH -> "app-crash"
                    else -> null
                } ?: continue
                matchedCrashKind = kind
                matchedExitCode = end.status
                matchedDescription = end.description.orEmpty()
                matchedTime = end.timestamp
            }
            if (ends.isNotEmpty()) {
                appPrefs.edit().putLong(PREF_EXITS_SEEN, ends.last().timestamp).apply()
            }
        }

        if (pendingId != null) {
            appPrefs.edit().remove(PREF_ACTIVE_ID).apply()
            val dir = sessionDir(context, pendingId)
            val metaFile = File(dir, "meta.json")
            val meta = readJson(metaFile)
            if (meta != null && meta.optString("status") == "running") {
                val startedAt = meta.optLong("startedAt", 0L)
                val useExitInfo = matchedCrashKind != null && matchedTime >= startedAt - 2_000L
                meta.put("status", if (useExitInfo) matchedCrashKind else "killed")
                if (useExitInfo && matchedExitCode != null) meta.put("exitCode", matchedExitCode)
                if (useExitInfo && matchedDescription.isNotBlank()) meta.put("exitDescription", matchedDescription)
                meta.put("endedAt", if (useExitInfo) matchedTime else System.currentTimeMillis())
                writeJson(metaFile, meta)
                captureArtifacts(dir, meta, logcatLimit = 700)
                return
            }
        }

        if (matchedCrashKind != null) {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(matchedTime))
            val id = "${stamp}_${matchedCrashKind}_${UUID.randomUUID().toString().take(4)}"
            val dir = sessionDir(context, id).also { it.mkdirs() }
            val meta = JSONObject()
                .put("id", id)
                .put("game", "Orion App")
                .put("container", "")
                .put("status", matchedCrashKind)
                .put("exitCode", matchedExitCode ?: JSONObject.NULL)
                .put("exitDescription", matchedDescription)
                .put("startedAt", matchedTime)
                .put("endedAt", matchedTime)
                .put("appVersion", currentAppVersion())
                .put("deviceSummary", currentDeviceSummary())
                .put("features", JSONObject())
            writeJson(File(dir, "meta.json"), meta)
            captureArtifacts(dir, meta, logcatLimit = 700)
            pruneOldSessions(context)
        }
    }

    private fun captureArtifacts(dir: File, meta: JSONObject, logcatLimit: Int) {
        val wineLines = ring.snapshot().ifEmpty {
            val path = meta.optString("gameLogPath")
            if (path.isNotBlank()) readFileTailLines(File(path)) else emptyList()
        }
        if (wineLines.isNotEmpty()) {
            runCatching { File(dir, "wine.txt").writeText(wineLines.joinToString("\n")) }
        }

        val pulsePath = meta.optString("pulseLogPath")
        if (pulsePath.isNotBlank()) {
            val lines = readFileTailLines(File(pulsePath))
            if (lines.isNotEmpty()) {
                runCatching { File(dir, "pulse.log").writeText(lines.joinToString("\n")) }
            }
        }

        val compDir = meta.optString("componentLogFolder")
        val since = meta.optLong("componentLogSince", 0L)
        if (compDir.isNotBlank()) {
            val compOut = File(dir, "components").also { it.mkdirs() }
            File(compDir).listFiles { f -> f.isFile && f.name.endsWith(".log") && f.lastModified() >= since }
                .orEmpty()
                .sortedBy { it.name }
                .take(8)
                .forEach { src ->
                    val lines = readFileTailLines(src)
                    if (lines.isNotEmpty()) {
                        runCatching { File(compOut, src.name).writeText(lines.joinToString("\n")) }
                    }
                }
        }

        val logcat = readLogcatTail(logcatLimit)
        if (logcat.isNotEmpty()) {
            runCatching { File(dir, "logcat.txt").writeText(logcat.joinToString("\n")) }
        }
    }

    fun listSessions(context: Context): List<SessionRecord> {
        val root = sessionsRoot(context)
        return root.listFiles { f -> f.isDirectory }
            .orEmpty()
            .mapNotNull { loadRecord(it) }
            .sortedByDescending { it.startedAtMs }
    }

    fun loadInput(record: SessionRecord): DiagnosticsAnalyzer.AnalysisInput {
        val dir = record.dir
        val meta = readJson(File(dir, "meta.json"))
        val stack = runCatching { File(dir, "stack.txt").takeIf { it.isFile }?.readText().orEmpty() }.getOrDefault("")
        val wineLines = readLinesSafe(File(dir, "wine.txt")).ifEmpty {
            meta?.optString("gameLogPath")?.takeIf { it.isNotBlank() }?.let { readFileTailLines(File(it)) }.orEmpty()
        }
        val pulseLines = readLinesSafe(File(dir, "pulse.log")).ifEmpty {
            meta?.optString("pulseLogPath")?.takeIf { it.isNotBlank() }?.let { readFileTailLines(File(it)) }.orEmpty()
        }
        val logcatLines = readLinesSafe(File(dir, "logcat.txt"))
        val componentLogs = LinkedHashMap<String, List<String>>()
        File(dir, "components").listFiles { f -> f.isFile }.orEmpty().sortedBy { it.name }.forEach { f ->
            val lines = readLinesSafe(f)
            if (lines.isNotEmpty()) componentLogs[f.name] = lines
        }

        val startedText = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(record.startedAtMs))
        val ranSec = if (record.endedAtMs > record.startedAtMs) "${(record.endedAtMs - record.startedAtMs) / 1000}s" else ""
        return DiagnosticsAnalyzer.AnalysisInput(
            status = record.status,
            exitCode = record.exitCode,
            exitDescription = record.exitDescription,
            appVersion = meta?.optString("appVersion").orEmpty(),
            deviceSummary = meta?.optString("deviceSummary").orEmpty(),
            startedAt = startedText,
            ranLabel = ranSec,
            features = record.features,
            stack = stack,
            wineLines = wineLines,
            componentLogs = componentLogs,
            pulseLines = pulseLines,
            logcatLines = logcatLines,
            perfSummary = record.perfSummary,
        )
    }

    fun formatSessionReport(context: Context, record: SessionRecord): String =
        DiagnosticsAnalyzer.formatReport(loadInput(record), record.analysis)

    fun saveSessionReportToLogs(context: Context, record: SessionRecord): File {
        val folder = GameLog.folder(context)
        val safeName = record.game.lowercase(Locale.US).replace(Regex("[^a-z0-9._-]+"), "_").trim('_').ifEmpty { "orion" }
        val file = File(folder, "report_${safeName}_${record.id}.md")
        file.writeText(formatSessionReport(context, record))
        return file
    }

    fun exportLogsZip(context: Context, sessionId: String? = null): ExportZipResult {
        val exportsDir = File(context.applicationContext.cacheDir, "log_exports").also { it.mkdirs() }
        exportsDir.listFiles { f -> f.isFile && f.name.endsWith(".zip") }.orEmpty().forEach { it.delete() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val prefix = if (sessionId != null) "orion_session_$stamp" else "orion_logs_$stamp"
        val target = File(exportsDir, "$prefix.zip")
        return writeLogsZip(sessionsRoot(context), GameLog.folder(context), target, sessionId)
    }

    internal fun writeLogsZip(
        sessionsRoot: File,
        orionLogsDir: File,
        targetZip: File,
        sessionId: String? = null,
    ): ExportZipResult {
        targetZip.parentFile?.mkdirs()
        val tmp = File(targetZip.parentFile, targetZip.name + ".part")
        val targetCanon = runCatching { targetZip.canonicalPath }.getOrDefault(targetZip.absolutePath)
        val tmpCanon = runCatching { tmp.canonicalPath }.getOrDefault(tmp.absolutePath)

        var logCount = 0
        var sessionCount = 0
        val seen = HashSet<String>()

        ZipOutputStream(BufferedOutputStream(FileOutputStream(tmp))).use { zip ->
            fun addUniqueFile(entryName: String, src: File) {
                if (!src.isFile) return
                var safeName = entryName.replace('\\', '/').trimStart('/')
                if (safeName.isEmpty() || safeName in seen) {
                    var n = 2
                    while ("${safeName}_$n" in seen) n++
                    safeName = "${safeName}_$n"
                }
                seen += safeName
                zip.putNextEntry(ZipEntry(safeName).apply { time = src.lastModified() })
                src.inputStream().use { it.copyTo(zip, 16 * 1024) }
                zip.closeEntry()
            }

            fun addTextEntry(entryName: String, content: String) {
                if (entryName in seen) return
                seen += entryName
                zip.putNextEntry(ZipEntry(entryName))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }

            if (orionLogsDir.isDirectory) {
                orionLogsDir.walkTopDown()
                    .filter { f ->
                        if (!f.isFile || f.name.endsWith(".part")) return@filter false
                        val canon = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                        canon != targetCanon && canon != tmpCanon
                    }
                    .sortedBy { it.relativeTo(orionLogsDir).path }
                    .forEach { src ->
                        val rel = src.relativeTo(orionLogsDir).path.replace('\\', '/')
                        addUniqueFile("orion_logs/$rel", src)
                        logCount++
                    }
            }

            val allSessions = sessionsRoot.listFiles { f -> f.isDirectory }.orEmpty()
                .mapNotNull { loadRecord(it) }
                .sortedByDescending { it.startedAtMs }
            val chosen = if (sessionId != null) allSessions.filter { it.id == sessionId } else allSessions
            for (rec in chosen) {
                sessionCount++
                val prefix = "diagnostics/${rec.id}"
                val reportText = DiagnosticsAnalyzer.formatReport(loadInput(rec), rec.analysis)
                addTextEntry("$prefix/report.md", reportText)
                rec.dir.walkTopDown()
                    .filter { it.isFile }
                    .sortedBy { it.relativeTo(rec.dir).path }
                    .forEach { f ->
                        val rel = f.relativeTo(rec.dir).path.replace('\\', '/')
                        addUniqueFile("$prefix/$rel", f)
                    }
            }
        }

        if (targetZip.exists()) targetZip.delete()
        if (!tmp.renameTo(targetZip)) {
            tmp.copyTo(targetZip, overwrite = true)
            tmp.delete()
        }
        return ExportZipResult(targetZip, logCount, sessionCount)
    }

    fun deleteSession(context: Context, id: String) {
        sessionDir(context, id).deleteRecursively()
    }

    fun clearAll(context: Context) {
        sessionsRoot(context).listFiles().orEmpty().forEach { it.deleteRecursively() }
        GameLog.folder(context).listFiles { f -> f.isFile }.orEmpty().forEach { it.delete() }
    }

    private fun loadRecord(dir: File): SessionRecord? {
        val meta = readJson(File(dir, "meta.json")) ?: return null
        val id = meta.optString("id", dir.name)
        val status = meta.optString("status", "unknown")
        val exitCode = if (meta.has("exitCode") && !meta.isNull("exitCode")) meta.optInt("exitCode") else null
        val exitDesc = meta.optString("exitDescription")
        val started = meta.optLong("startedAt", dir.lastModified())
        val ended = meta.optLong("endedAt", 0L)
        val features = LinkedHashMap<String, String>()
        meta.optJSONObject("features")?.let { obj ->
            obj.keys().forEach { key -> features[key] = obj.optString(key) }
        }
        val perfSummary = loadPerfSummary(File(dir, "perf.json"))
        val baseRecord = SessionRecord(
            id = id,
            game = meta.optString("game", "Session"),
            container = meta.optString("container"),
            status = status,
            exitCode = exitCode,
            exitDescription = exitDesc,
            startedAtMs = started,
            endedAtMs = ended,
            features = features,
            analysis = DiagnosticsAnalyzer.AnalysisResult(emptyList(), status),
            dir = dir,
            perfSummary = perfSummary,
        )
        val analysis = DiagnosticsAnalyzer.analyze(
            DiagnosticsAnalyzer.AnalysisInput(
                status = status,
                exitCode = exitCode,
                exitDescription = exitDesc,
                features = features,
                stack = runCatching { File(dir, "stack.txt").takeIf { it.isFile }?.readText().orEmpty() }.getOrDefault(""),
                wineLines = readLinesSafe(File(dir, "wine.txt")),
                componentLogs = File(dir, "components").listFiles { f -> f.isFile }.orEmpty().associate { it.name to readLinesSafe(it) },
                pulseLines = readLinesSafe(File(dir, "pulse.log")),
                logcatLines = readLinesSafe(File(dir, "logcat.txt")),
                perfSummary = perfSummary,
            ),
        )
        return baseRecord.copy(analysis = analysis)
    }

    private fun pruneOldSessions(context: Context) {
        val dirs = sessionsRoot(context).listFiles { f -> f.isDirectory }.orEmpty().sortedByDescending { it.name }
        if (dirs.size > MAX_SESSIONS) {
            dirs.drop(MAX_SESSIONS).forEach { it.deleteRecursively() }
        }
    }

    private val logcatNoise = Regex(" XServerDisplayActivity: on(ModifyWindowProperty|MapWindow|DestroyWindow):| I chatty\\s+:| type=1400 audit\\(.*sysfs_mm")

    private fun readLogcatTail(lines: Int): List<String> = runCatching {
        val fetch = maxOf(lines * 6, 2_500)
        val proc = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", fetch.toString()).redirectErrorStream(true).start()
        Thread { runCatching { Thread.sleep(2500); proc.destroy() } }.apply { isDaemon = true }.start()
        proc.inputStream.bufferedReader().readLines()
            .asSequence()
            .filter { it.isNotBlank() && !logcatNoise.containsMatchIn(it) }
            .toList()
            .takeLast(lines)
            .also { proc.destroy() }
    }.getOrDefault(emptyList())

    private fun readLinesSafe(file: File): List<String> =
        if (!file.isFile) emptyList() else readFileTailLines(file)

    private fun readFileTailLines(file: File): List<String> = runCatching {
        if (!file.isFile || file.length() == 0L) return emptyList()
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            val keep = minOf(len, MAX_FILE_READ_BYTES.toLong()).toInt()
            val bytes = ByteArray(keep)
            raf.seek(len - keep)
            raf.readFully(bytes)
            String(bytes, Charsets.UTF_8).lines().filter { it.isNotEmpty() }
        }
    }.getOrDefault(emptyList())

    private fun readJson(file: File): JSONObject? = runCatching {
        if (!file.isFile) return null
        JSONObject(file.readText())
    }.getOrNull()

    private fun writeJson(file: File, json: JSONObject) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json.toString(2))
            if (!tmp.renameTo(file)) {
                file.writeText(json.toString(2))
                tmp.delete()
            }
        }
    }

    private fun JSONObject.putOptNum(key: String, value: Number?) {
        if (value == null) put(key, JSONObject.NULL)
        else if (value is Float) put(key, if (value.isFinite()) value.toDouble() else JSONObject.NULL)
        else put(key, value)
    }

    private fun JSONObject.optFloatOrNull(key: String): Float? =
        if (!has(key) || isNull(key)) null else optDouble(key).toFloat().takeIf { it.isFinite() }

    private fun JSONObject.optIntOrNull(key: String): Int? =
        if (!has(key) || isNull(key)) null else optInt(key)

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

    internal fun summaryToJson(s: PerfAnalyzer.PerfSummary): JSONObject {
        val obj = JSONObject()
        obj.put("sampleCount", s.sampleCount)
        obj.put("activeSeconds", s.activeSeconds)
        obj.put("startedAtMs", s.startedAtMs)
        obj.put("endedAtMs", s.endedAtMs)
        obj.putOptNum("avgFps", s.avgFps)
        obj.putOptNum("minFps", s.minFps)
        obj.putOptNum("maxFps", s.maxFps)
        obj.putOptNum("avgLow1Fps", s.avgLow1Fps)
        obj.putOptNum("worstLow1Fps", s.worstLow1Fps)
        obj.putOptNum("p50Ms", s.p50Ms)
        obj.putOptNum("p95Ms", s.p95Ms)
        obj.putOptNum("worstFrameMs", s.worstFrameMs)
        obj.put("totalHitches50Ms", s.totalHitches50Ms)
        obj.put("totalFreezes150Ms", s.totalFreezes150Ms)
        obj.putOptNum("avgGpuLoad", s.avgGpuLoad)
        obj.putOptNum("peakGpuLoad", s.peakGpuLoad)
        obj.putOptNum("avgGpuMhz", s.avgGpuMhz)
        obj.putOptNum("peakGpuMhz", s.peakGpuMhz)
        obj.putOptNum("minGpuMhz", s.minGpuMhz)
        obj.putOptNum("gpuMaxMhz", s.gpuMaxMhz)
        obj.putOptNum("avgCpuLoad", s.avgCpuLoad)
        obj.putOptNum("peakCpuLoad", s.peakCpuLoad)
        obj.putOptNum("avgCpuMhz", s.avgCpuMhz)
        obj.putOptNum("peakCpuMhz", s.peakCpuMhz)
        obj.putOptNum("minCpuMhz", s.minCpuMhz)
        obj.putOptNum("cpuMaxMhz", s.cpuMaxMhz)
        obj.putOptNum("avgBigMhz", s.avgBigMhz)
        obj.putOptNum("peakBigMhz", s.peakBigMhz)
        obj.putOptNum("minBigMhz", s.minBigMhz)
        obj.putOptNum("bigMaxMhz", s.bigMaxMhz)
        obj.put("avgRamUsedMb", s.avgRamUsedMb)
        obj.put("peakRamUsedMb", s.peakRamUsedMb)
        obj.put("ramTotalMb", s.ramTotalMb)
        obj.putOptNum("peakCpuC", s.peakCpuC)
        obj.putOptNum("peakGpuC", s.peakGpuC)
        obj.putOptNum("peakBatteryC", s.peakBatteryC)
        obj.put("peakThermal", s.peakThermal)
        obj.putOptNum("avgWatts", s.avgWatts)
        obj.put("apiObserved", s.apiObserved ?: "")
        obj.put("gameResolution", s.gameResolution ?: "")
        obj.put("scalerObserved", s.scalerObserved ?: "")
        obj.put("fgObserved", s.fgObserved ?: "")

        val hitchesArr = JSONArray()
        s.hitches.forEach { h ->
            hitchesArr.put(
                JSONObject().apply {
                    put("elapsedSec", h.elapsedSec)
                    put("maxFrameMs", h.maxFrameMs.toDouble())
                    putOptNum("fpsBefore", h.fpsBefore)
                    putOptNum("gpuLoad", h.gpuLoad)
                    putOptNum("gpuMhz", h.gpuMhz)
                    putOptNum("cpuLoad", h.cpuLoad)
                    putOptNum("bigMhz", h.bigMhz)
                    put("thermal", h.thermal)
                    put("logLine", h.logLine ?: "")
                },
            )
        }
        obj.put("hitches", hitchesArr)

        val procsArr = JSONArray()
        s.topProcesses.forEach { p ->
            procsArr.put(
                JSONObject().apply {
                    put("pid", p.pid)
                    put("name", p.name)
                    put("rssMb", p.rssMb)
                    put("cpuPct", p.cpuPct.toDouble())
                },
            )
        }
        obj.put("topProcesses", procsArr)

        val timelineArr = JSONArray()
        s.recentTimeline.forEach { t ->
            timelineArr.put(
                JSONObject().apply {
                    put("elapsedSec", t.elapsedSec)
                    putOptNum("fps", t.fps)
                    putOptNum("low1Fps", t.low1Fps)
                    putOptNum("p50Ms", t.p50Ms)
                    putOptNum("p95Ms", t.p95Ms)
                    putOptNum("maxFrameMs", t.maxFrameMs)
                    put("hitches50Ms", t.hitches50Ms)
                    put("freezes150Ms", t.freezes150Ms)
                    putOptNum("cpuLoad", t.cpuLoad)
                    putOptNum("bigMhz", t.bigMhz)
                    putOptNum("cpuMhz", t.cpuMhz)
                    putOptNum("gpuLoad", t.gpuLoad)
                    putOptNum("gpuMhz", t.gpuMhz)
                    put("ramUsedMb", t.ramUsedMb)
                    put("ramTotalMb", t.ramTotalMb)
                    put("thermal", t.thermal)
                    put("note", t.note ?: "")
                },
            )
        }
        obj.put("timeline", timelineArr)

        obj.put(
            "diagnosis",
            JSONObject().apply {
                put("primary", s.diagnosis.primary.name)
                put("secondary", JSONArray().apply { s.diagnosis.secondary.forEach { put(it.name) } })
                put("summary", s.diagnosis.summary)
                put("recommendations", JSONArray().apply { s.diagnosis.recommendations.forEach { put(it) } })
            },
        )
        return obj
    }

    internal fun loadPerfSummary(file: File): PerfAnalyzer.PerfSummary? = runCatching {
        val obj = readJson(file) ?: return null
        val diagObj = obj.optJSONObject("diagnosis")
        val primary = diagObj?.optString("primary")?.let { name ->
            PerfAnalyzer.BottleneckKind.values().firstOrNull { it.name == name }
        } ?: PerfAnalyzer.BottleneckKind.INSUFFICIENT_DATA
        val secondary = buildList {
            val arr = diagObj?.optJSONArray("secondary")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    PerfAnalyzer.BottleneckKind.values().firstOrNull { it.name == arr.optString(i) }?.let(::add)
                }
            }
        }
        val recs = buildList {
            val arr = diagObj?.optJSONArray("recommendations")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                }
            }
        }
        val hitches = buildList {
            val arr = obj.optJSONArray("hitches")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val h = arr.optJSONObject(i) ?: continue
                    add(
                        PerfAnalyzer.PerfHitch(
                            elapsedSec = h.optInt("elapsedSec"),
                            maxFrameMs = h.optDouble("maxFrameMs").toFloat(),
                            fpsBefore = h.optFloatOrNull("fpsBefore"),
                            gpuLoad = h.optIntOrNull("gpuLoad"),
                            gpuMhz = h.optIntOrNull("gpuMhz"),
                            cpuLoad = h.optIntOrNull("cpuLoad"),
                            bigMhz = h.optIntOrNull("bigMhz"),
                            thermal = h.optInt("thermal"),
                            logLine = h.optStringOrNull("logLine"),
                        ),
                    )
                }
            }
        }
        val procs = buildList {
            val arr = obj.optJSONArray("topProcesses")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    add(
                        PerfAnalyzer.ProcessStat(
                            pid = p.optInt("pid"),
                            name = p.optString("name"),
                            rssMb = p.optInt("rssMb"),
                            cpuPct = p.optDouble("cpuPct", 0.0).toFloat(),
                        ),
                    )
                }
            }
        }
        val timeline = buildList {
            val arr = obj.optJSONArray("timeline")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val t = arr.optJSONObject(i) ?: continue
                    add(
                        PerfAnalyzer.PerfSample(
                            elapsedSec = t.optInt("elapsedSec"),
                            fps = t.optFloatOrNull("fps"),
                            low1Fps = t.optFloatOrNull("low1Fps"),
                            p50Ms = t.optFloatOrNull("p50Ms"),
                            p95Ms = t.optFloatOrNull("p95Ms"),
                            maxFrameMs = t.optFloatOrNull("maxFrameMs"),
                            hitches50Ms = t.optInt("hitches50Ms"),
                            freezes150Ms = t.optInt("freezes150Ms"),
                            cpuLoad = t.optIntOrNull("cpuLoad"),
                            cpuMhz = t.optIntOrNull("cpuMhz"),
                            bigMhz = t.optIntOrNull("bigMhz"),
                            gpuLoad = t.optIntOrNull("gpuLoad"),
                            gpuMhz = t.optIntOrNull("gpuMhz"),
                            ramUsedMb = t.optInt("ramUsedMb"),
                            ramTotalMb = t.optInt("ramTotalMb"),
                            thermal = t.optInt("thermal"),
                            note = t.optStringOrNull("note"),
                        ),
                    )
                }
            }
        }
        PerfAnalyzer.PerfSummary(
            sampleCount = obj.optInt("sampleCount"),
            activeSeconds = obj.optInt("activeSeconds"),
            startedAtMs = obj.optLong("startedAtMs"),
            endedAtMs = obj.optLong("endedAtMs"),
            avgFps = obj.optFloatOrNull("avgFps"),
            minFps = obj.optFloatOrNull("minFps"),
            maxFps = obj.optFloatOrNull("maxFps"),
            avgLow1Fps = obj.optFloatOrNull("avgLow1Fps"),
            worstLow1Fps = obj.optFloatOrNull("worstLow1Fps"),
            p50Ms = obj.optFloatOrNull("p50Ms"),
            p95Ms = obj.optFloatOrNull("p95Ms"),
            worstFrameMs = obj.optFloatOrNull("worstFrameMs"),
            totalHitches50Ms = obj.optInt("totalHitches50Ms"),
            totalFreezes150Ms = obj.optInt("totalFreezes150Ms"),
            avgGpuLoad = obj.optIntOrNull("avgGpuLoad"),
            peakGpuLoad = obj.optIntOrNull("peakGpuLoad"),
            avgGpuMhz = obj.optIntOrNull("avgGpuMhz"),
            peakGpuMhz = obj.optIntOrNull("peakGpuMhz"),
            minGpuMhz = obj.optIntOrNull("minGpuMhz"),
            gpuMaxMhz = obj.optIntOrNull("gpuMaxMhz"),
            avgCpuLoad = obj.optIntOrNull("avgCpuLoad"),
            peakCpuLoad = obj.optIntOrNull("peakCpuLoad"),
            avgCpuMhz = obj.optIntOrNull("avgCpuMhz"),
            peakCpuMhz = obj.optIntOrNull("peakCpuMhz"),
            minCpuMhz = obj.optIntOrNull("minCpuMhz"),
            cpuMaxMhz = obj.optIntOrNull("cpuMaxMhz"),
            avgBigMhz = obj.optIntOrNull("avgBigMhz"),
            peakBigMhz = obj.optIntOrNull("peakBigMhz"),
            minBigMhz = obj.optIntOrNull("minBigMhz"),
            bigMaxMhz = obj.optIntOrNull("bigMaxMhz"),
            avgRamUsedMb = obj.optInt("avgRamUsedMb"),
            peakRamUsedMb = obj.optInt("peakRamUsedMb"),
            ramTotalMb = obj.optInt("ramTotalMb"),
            peakCpuC = obj.optIntOrNull("peakCpuC"),
            peakGpuC = obj.optIntOrNull("peakGpuC"),
            peakBatteryC = obj.optFloatOrNull("peakBatteryC"),
            peakThermal = obj.optInt("peakThermal"),
            avgWatts = obj.optFloatOrNull("avgWatts"),
            apiObserved = obj.optStringOrNull("apiObserved"),
            gameResolution = obj.optStringOrNull("gameResolution"),
            scalerObserved = obj.optStringOrNull("scalerObserved"),
            fgObserved = obj.optStringOrNull("fgObserved"),
            hitches = hitches,
            topProcesses = procs,
            recentTimeline = timeline,
            diagnosis = PerfAnalyzer.Diagnosis(
                primary = primary,
                secondary = secondary,
                summary = diagObj?.optString("summary").orEmpty(),
                recommendations = recs,
            ),
        )
    }.getOrNull()
}
