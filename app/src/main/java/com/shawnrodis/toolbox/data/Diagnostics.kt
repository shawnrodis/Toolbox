package com.shawnrodis.toolbox.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Diagnostics log (Settings > Diagnostics) — the native counterpart of
 * the web edition's Toolbox Diagnostics block. On by default; the
 * toggle ([DIAGNOSTICS_KEY]) syncs like other settings, but the log
 * itself is device-local and NEVER synced. On Android the buffer is
 * an internal file (diagnostics.log) rather than a DataStore key so
 * appends are synchronous and an uncaught-exception entry survives
 * the crash; Reset Everything deletes it. Ring buffer capped at
 * 256 KB, oldest entries drop off.
 *
 * Records startup/version, update-check and sync results, and
 * uncaught exceptions. Never records API keys, tokens, passwords, or
 * user data contents; messages are sanitised as a backstop (URL
 * query strings stripped, token/key/password values redacted).
 */
const val DIAGNOSTICS_KEY = "toolbox_diagnostics"
const val DIAGNOSTICS_CAP = 262144 // 256 KB of text
const val DIAGNOSTICS_LINE_MAX = 500

/** On unless the stored toggle value is exactly "off" (absent = on). */
fun diagnosticsOn(stored: String?): Boolean = stored != "off"

/** Backstop sanitiser, mirroring the web edition's diagSanitize(). */
fun diagSanitize(msg: String?): String {
    var out = msg ?: ""
    out = Regex("""https?://[^\s'")]+""").replace(out) { m ->
        m.value.substringBefore('?').substringBefore('#')
    }
    out = Regex(
        """\b(token|api[-_ ]?key|password|secret|authorization|auth)\b\s*[:=]\s*\S+""",
        RegexOption.IGNORE_CASE
    ).replace(out, "$1=[redacted]")
    out = out.replace(Regex("""\s+"""), " ").trim()
    if (out.length > DIAGNOSTICS_LINE_MAX) {
        out = out.substring(0, DIAGNOSTICS_LINE_MAX) + "…"
    }
    return out
}

/** Drops oldest lines until the joined text fits [cap] characters. */
fun diagTrim(lines: List<String>, cap: Int = DIAGNOSTICS_CAP): List<String> {
    var size = lines.sumOf { it.length + 1 }
    var from = 0
    while (size > cap && lines.size - from > 1) {
        size -= lines[from].length + 1
        from++
    }
    return if (from == 0) lines else lines.subList(from, lines.size)
}

object Diagnostics {
    private val lock = Any()
    private var logFile: File? = null
    private var buffer: MutableList<String> = mutableListOf()
    private var version: String = ""
    @Volatile private var enabled: Boolean = true
    @Volatile private var suspended: Boolean = false
    @Volatile private var initialized: Boolean = false
    private var lastSig: String = ""
    private var lastAt: Long = 0L

    /** Bumped on every change so the Settings card can re-render. */
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision

    /**
     * Installs the uncaught-exception logger (delegating to the
     * previous handler, so crashes still crash). Call early in
     * MainActivity.onCreate; [init] loads the toggle + buffer.
     */
    fun installCrashHandler(context: Context) {
        synchronized(lock) {
            if (logFile == null) {
                logFile = File(context.applicationContext.filesDir, "diagnostics.log")
            }
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                // Crash marker for the updater's first-launch watch:
                // a plain file, written synchronously, consumed by
                // the next launch. Only an actual crash counts —
                // closing the app quickly never does.
                File(context.applicationContext.filesDir, "update-crash.marker")
                    .writeText(System.currentTimeMillis().toString())
            } catch (e: Exception) { /* never mask the crash */ }
            try {
                val frames = error.stackTrace.take(5)
                    .joinToString(" <- ") { "${it.className}.${it.methodName}:${it.lineNumber}" }
                log(
                    "error",
                    "uncaught ${error.javaClass.simpleName}: ${error.message ?: ""} at $frames"
                )
            } catch (e: Exception) { /* never mask the crash */ }
            previous?.uncaughtException(thread, error)
        }
    }

    /** True (once) if the previous process died on an uncaught crash. */
    fun consumeCrashMarker(context: Context): Boolean = try {
        val marker = File(context.applicationContext.filesDir, "update-crash.marker")
        val existed = marker.exists()
        if (existed) marker.delete()
        existed
    } catch (e: Exception) {
        false
    }

    /** Loads the toggle + saved buffer once per process; logs startup. */
    suspend fun init(context: Context, store: AppStore, appVersion: String) {
        synchronized(lock) {
            if (initialized) return
            initialized = true
            version = appVersion
            if (logFile == null) {
                logFile = File(context.applicationContext.filesDir, "diagnostics.log")
            }
            buffer = try {
                logFile?.takeIf { it.exists() }
                    ?.readLines()?.filter { it.isNotEmpty() }?.toMutableList()
                    ?: mutableListOf()
            } catch (e: Exception) {
                mutableListOf()
            }
        }
        enabled = diagnosticsOn(store.stringState(DIAGNOSTICS_KEY, "").first().ifEmpty { null })
        log("info", "startup: Toolbox Android v$appVersion")
    }

    /** Keeps the gate current with the Settings toggle / synced value. */
    fun setEnabled(value: Boolean) {
        enabled = value
    }

    fun isEnabled(): Boolean = enabled

    fun log(level: String, msg: String) {
        try {
            if (suspended || !enabled) return
            val clean = diagSanitize(msg)
            if (clean.isEmpty()) return
            synchronized(lock) {
                val now = System.currentTimeMillis()
                val sig = "$level $clean"
                // Identical repeats within 30 s (e.g. auto-sync
                // failing every second) are recorded once.
                if (sig == lastSig && now - lastAt < 30_000) return
                lastSig = sig
                lastAt = now
                val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                    .apply { timeZone = TimeZone.getTimeZone("UTC") }
                    .format(Date(now))
                val line = "$stamp [$level] $clean"
                buffer.add(line)
                val trimmed = diagTrim(buffer)
                val file = logFile
                if (file != null) {
                    if (trimmed.size != buffer.size) {
                        buffer = trimmed.toMutableList()
                        file.writeText(buffer.joinToString("\n") + "\n")
                    } else {
                        file.appendText(line + "\n")
                    }
                } else {
                    buffer = trimmed.toMutableList()
                }
                _revision.value++
            }
        } catch (e: Exception) { /* logging must never break the app */ }
    }

    /** Header + buffer, ready for the clipboard. */
    fun text(): String = synchronized(lock) {
        val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date())
        val head = "Toolbox diagnostics log · Android Edition v$version" +
            " · copied $stamp · logging ${if (enabled) "on" else "off"}"
        head + "\n" + if (buffer.isEmpty()) "(log is empty)" else buffer.joinToString("\n")
    }

    fun entryCount(): Int = synchronized(lock) { buffer.size }

    fun sizeBytes(): Int = synchronized(lock) { buffer.sumOf { it.length + 1 } }

    /** Clear log button: empties the buffer, logging continues. */
    fun clear() {
        synchronized(lock) {
            buffer = mutableListOf()
            lastSig = ""
            try { logFile?.delete() } catch (e: Exception) { /* best effort */ }
            _revision.value++
        }
    }

    /**
     * Reset Everything: erase the log and stop logging for the rest
     * of this process, so the reset's own sync push cannot resurrect
     * it. The next launch starts fresh (toggle back to default on).
     */
    fun clearAndSuspend() {
        suspended = true
        clear()
    }
}
