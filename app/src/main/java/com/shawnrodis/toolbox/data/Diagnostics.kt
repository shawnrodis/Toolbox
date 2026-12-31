package com.shawnrodis.toolbox.data

import android.Manifest
import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.StatFs
import android.provider.MediaStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import java.io.File
import java.net.URLEncoder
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
 * Records startup (version/build, device, Android, display,
 * network), lifecycle, navigation, update-check, sync, storage,
 * OCR/PDF and export outcomes with timings, and uncaught
 * exceptions. A crash also writes a standalone report to the real
 * Downloads folder (MediaStore on API 29+, legacy public Downloads
 * on API 26-28 when the storage permission is granted, otherwise
 * the app-specific external Downloads folder) — only while logging
 * is on; off means no log lines and no crash file.
 *
 * Send log opens a prefilled GitHub issue form in the browser
 * (sanitised, truncated); the user reviews and submits it — the
 * app itself sends nothing and holds no GitHub token.
 *
 * Never records API keys, tokens, passwords, sync hostnames, file
 * names/paths, or user data contents; messages are sanitised as a
 * backstop (whole URLs and paths dropped, token/key/password
 * values and email addresses redacted).
 */
const val DIAGNOSTICS_KEY = "toolbox_diagnostics"
const val DIAGNOSTICS_CAP = 262144 // 256 KB of text
const val DIAGNOSTICS_LINE_MAX = 500

/** On unless the stored toggle value is exactly "off" (absent = on). */
fun diagnosticsOn(stored: String?): Boolean = stored != "off"

// Precompiled once: diagSanitize runs on every log line (and on
// every line of a crash report tail), so recompiling these per
// call was pure overhead. Patterns unchanged.
private val DIAG_URL_RE = Regex("""https?://[^\s'")]+""")
private val DIAG_CONTENT_URI_RE = Regex("""content://[^\s'")]+""")
private val DIAG_PATH_RE = Regex("""(?<![\w.])/(?:storage|data|sdcard|mnt|home|Users)/[^\s'")]*""")
private val DIAG_EMAIL_RE = Regex("""[\w.+-]+@[\w-]+\.[\w.-]+""")
private val DIAG_FILE_RE = Regex("""\b[\w.-]+\.(?:jpe?g|png|heic|heif|webp|gif|pdf|mp4|mov)\b""", RegexOption.IGNORE_CASE)
private val DIAG_SECRET_RE = Regex("""\b(token|api[-_ ]?key|password|secret|authorization|auth)\b\s*[:=]\s*\S+""", RegexOption.IGNORE_CASE)
private val DIAG_BEARER_RE = Regex("""\bBearer\s+\S+""", RegexOption.IGNORE_CASE)
private val DIAG_WHITESPACE_RE = Regex("""\s+""")

/** Backstop sanitiser, mirroring the web edition's diagSanitize(). */
fun diagSanitize(msg: String?): String {
    var out = msg ?: ""
    // Whole URLs go, host included: a sync server hostname is the
    // user's own infrastructure and never belongs in a shared log.
    out = DIAG_URL_RE.replace(out, "[url]")
    out = DIAG_CONTENT_URI_RE.replace(out, "[content-uri]")
    // Absolute paths (photo/document locations) go too.
    out = DIAG_PATH_RE.replace(out, "[path]")
    out = DIAG_EMAIL_RE.replace(out, "[email]")
    // Bare photo/document file names (incl. pre-patch log tails).
    out = DIAG_FILE_RE.replace(out, "[file]")
    out = DIAG_SECRET_RE.replace(out, "$1=[redacted]")
    out = DIAG_BEARER_RE.replace(out, "Bearer [redacted]")
    out = out.replace(DIAG_WHITESPACE_RE, " ").trim()
    if (out.length > DIAGNOSTICS_LINE_MAX) {
        out = out.substring(0, DIAGNOSTICS_LINE_MAX) + "…"
    }
    return out
}

/** Crash report file name: unique per crash, never overwrites. */
fun crashFileName(app: String, millis: Long, unique: String): String {
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date(millis))
    return "$app-crash-$stamp-$unique.log"
}

/** Last [maxChars] of [lines], whole lines only. */
fun diagTail(lines: List<String>, maxChars: Int = 32768): List<String> {
    var size = 0
    var from = lines.size
    while (from > 0 && size + lines[from - 1].length + 1 <= maxChars) {
        size += lines[from - 1].length + 1
        from--
    }
    return lines.subList(from, lines.size)
}

/**
 * Classifies crashes that smell like R8/resource shrinking removed
 * something still needed at runtime (missing class/method/field,
 * resource, or native library) — the failure mode to watch after
 * a shrink change. Matched by class name over the cause chain so
 * this stays a pure function. Null for ordinary crashes.
 */
fun shrinkSuspectKind(error: Throwable): String? {
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth < 8) {
        when (current.javaClass.name) {
            "java.lang.NoClassDefFoundError",
            "java.lang.ClassNotFoundException" -> return "missing-class"
            "java.lang.NoSuchMethodError" -> return "missing-method"
            "java.lang.NoSuchFieldError" -> return "missing-field"
            "android.content.res.Resources\$NotFoundException" ->
                return "missing-resource"
            "java.lang.UnsatisfiedLinkError" -> return "missing-native-lib"
            "java.lang.VerifyError",
            "java.lang.IncompatibleClassChangeError",
            "java.lang.AbstractMethodError" -> return "binary-incompatible"
        }
        current = current.cause
        depth++
    }
    return null
}

/**
 * Standalone crash report for the Downloads folder. Exception
 * messages pass the same sanitiser as log lines; stack frames keep
 * class/method/line (source file names only, never user paths).
 */
fun buildCrashReport(
    app: String,
    version: String,
    build: String,
    device: String,
    android: String,
    timestampIso: String,
    threadName: String,
    error: Throwable,
    recentLog: List<String>,
    healthLine: String? = null
): String {
    val sb = StringBuilder()
    if (!healthLine.isNullOrBlank()) sb.append(healthLine).append('\n')
    sb.append(app).append(" crash report\n")
    sb.append("App: ").append(app).append('\n')
    sb.append("Version: ").append(version).append(" (build ").append(build).append(")\n")
    sb.append("Device: ").append(device).append('\n')
    sb.append("Android: ").append(android).append('\n')
    sb.append("Time: ").append(timestampIso).append('\n')
    sb.append("Thread: ").append(threadName).append('\n')
    sb.append("Exception: ").append(error.javaClass.name)
        .append(": ").append(diagSanitize(error.message)).append('\n')
    shrinkSuspectKind(error)?.let {
        sb.append("Shrink-suspect: ").append(it)
            .append(" (possible R8/resource-shrink removal)").append('\n')
    }
    var cause = error.cause
    var depth = 0
    while (cause != null && depth < 8) {
        sb.append("Caused by: ").append(cause.javaClass.name)
            .append(": ").append(diagSanitize(cause.message)).append('\n')
        cause = cause.cause
        depth++
    }
    sb.append("\nStack trace:\n")
    var current: Throwable? = error
    depth = 0
    while (current != null && depth < 8) {
        if (depth > 0) sb.append("Caused by: ").append(current.javaClass.name).append('\n')
        for (frame in current.stackTrace.take(60)) {
            sb.append("    at ").append(frame.className).append('.')
                .append(frame.methodName)
            if (frame.lineNumber >= 0) sb.append(':').append(frame.lineNumber)
            sb.append('\n')
        }
        current = current.cause
        depth++
    }
    sb.append("\nRecent diagnostics log (oldest first):\n")
    if (recentLog.isEmpty()) sb.append("(empty)\n")
    else recentLog.forEach { sb.append(diagSanitize(it)).append('\n') }
    return sb.toString()
}

/**
 * Prefilled GitHub "new issue" URL carrying the recent log, for the
 * Send log button. No token and nothing is submitted by the app: the
 * browser opens the issue form and the user reviews/edits/submits it
 * themselves (GitHub issues are public, so the form is the review
 * step). Every line is re-sanitised here as a backstop, and oldest
 * lines drop until the encoded URL fits a conservative length cap —
 * long URLs get truncated by some browsers/GitHub, which would lose
 * the tail of the log instead of the head.
 */
fun githubIssueUrl(repo: String, appLabel: String, logText: String): String {
    val title = "Bug report: $appLabel"
    var lines = logText.lines().map { diagSanitize(it) }.filter { it.isNotEmpty() }
    if (lines.isEmpty()) lines = listOf("(log is empty)")
    fun build(ls: List<String>): String {
        val log = ls.joinToString("\n").replace("```", "` ` `")
        val body = "Describe the problem here:\n\n\n---\n" +
            "$appLabel diagnostics log (sanitised, most recent part — " +
            "please review before submitting):\n\n```text\n$log\n```\n"
        return "https://github.com/$repo/issues/new?title=" +
            URLEncoder.encode(title, "UTF-8") +
            "&body=" + URLEncoder.encode(body, "UTF-8")
    }
    var url = build(lines)
    // The health summary is the first line; truncation drops the
    // oldest log lines after it, never the health line itself.
    val head = if (lines.firstOrNull()?.startsWith("health:") == true) lines.first() else null
    while (url.length > 7000 && lines.size > 1) {
        lines = lines.drop(maxOf(1, lines.size / 10))
        if (head != null && lines.firstOrNull() != head) lines = listOf(head) + lines
        url = build(lines)
    }
    return url
}

/** ApplicationExitInfo reason code -> stable name for the log. */
fun exitReasonName(code: Int): String = when (code) {
    1 -> "exit_self"
    2 -> "signaled"
    3 -> "low_memory"
    4 -> "crash"
    5 -> "crash_native"
    6 -> "anr"
    7 -> "initialization_failure"
    8 -> "permission_change"
    9 -> "excessive_resource_usage"
    10 -> "user_requested"
    11 -> "user_stopped"
    12 -> "dependency_died"
    13 -> "other"
    else -> "unknown($code)"
}

/**
 * Short form of an update asset fingerprint
 * (name|size|updated_at|sha256:<hex>) for log lines: asset name
 * plus the first 12 hex of the digest — enough to tell same-version
 * patched builds apart without a 64-char hash in every line.
 */
fun shortFingerprint(fingerprint: String?): String {
    if (fingerprint.isNullOrBlank()) return "none"
    val parts = fingerprint.split("|")
    val digest = parts.getOrNull(3)?.removePrefix("sha256:") ?: ""
    return if (digest.length >= 12) "${parts[0]}@${digest.take(12)}"
    else parts[0]
}

/** Errors in the last hour of [lines] (ISO-prefixed [error] lines). */
fun diagRecentErrorCount(lines: List<String>, nowMs: Long): Int {
    val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
    return lines.count { line ->
        if (!line.contains(" [error] ")) return@count false
        val at = try { fmt.parse(line.substringBefore(' '))?.time } catch (e: Exception) { null }
        at != null && nowMs - at in 0..3_600_000L
    }
}

/** One-line health summary, first line of every copied/shared log. */
fun diagHealthLine(
    app: String, version: String, os: String, uptimeSec: Long,
    updateState: String, recentErrors: Int, entries: Int
): String = "health: app=$app version=$version os=$os " +
    "uptime=${uptimeSec.coerceAtLeast(0)}s update=$updateState " +
    "errorsLastHour=$recentErrors entries=$entries"

/** Device clock minus server clock; null when either is unknown. */
fun diagClockSkewMs(serverMs: Long, nowMs: Long): Long? =
    if (serverMs > 0) nowMs - serverMs else null

/** Asset size from a name|size|updated_at|digest fingerprint. */
fun diagFingerprintSize(fingerprint: String?): Long =
    fingerprint?.split("|")?.getOrNull(1)?.toLongOrNull() ?: 0L

/**
 * Warn-only pre-update checks: free disk vs the download (install
 * needs the APK plus room to unpack it) and clock skew vs GitHub
 * (a skewed clock breaks TLS and update timing). Never blocks.
 */
fun diagPreUpdateWarnings(freeBytes: Long, neededBytes: Long, clockSkewMs: Long?): List<String> {
    val out = mutableListOf<String>()
    if (freeBytes >= 0 && neededBytes > 0) {
        val want = maxOf(neededBytes * 2, neededBytes + 50L * 1024 * 1024)
        if (freeBytes < want) out += "low free disk: ${freeBytes / (1024 * 1024)}MB free, " +
            "update is ${neededBytes / (1024 * 1024)}MB"
    }
    if (clockSkewMs != null && kotlin.math.abs(clockSkewMs) > 5 * 60_000L) {
        out += "device clock differs from GitHub by ${clockSkewMs / 1000}s"
    }
    return out
}

/** Stall watchdog decision: >2s without a main-thread beat, once per episode. */
fun diagStallShouldLog(gapMs: Long, foreground: Boolean, alreadyLogged: Boolean): Boolean =
    foreground && !alreadyLogged && gapMs > 2_000L

/** Signing-certificate SHA-256 prefix (signer continuity check). */
fun signerSummary(context: Context): String = try {
    val pm = context.packageManager
    val sig = if (Build.VERSION.SDK_INT >= 28) {
        @Suppress("DEPRECATION")
        pm.getPackageInfo(
            context.packageName, PackageManager.GET_SIGNING_CERTIFICATES
        ).signingInfo?.apkContentsSigners?.firstOrNull()
    } else {
        @Suppress("DEPRECATION")
        pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            .signatures?.firstOrNull()
    }
    if (sig == null) "unknown" else {
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(sig.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(16)
    }
} catch (e: Exception) {
    "unknown"
}

/**
 * Why the previous process ended (API 30+ ApplicationExitInfo):
 * crash vs low-memory kill vs user stop vs ANR, with its status
 * code and memory footprint. Null when unavailable / no record.
 * The free-text description is deliberately not logged.
 */
fun previousExitSummary(context: Context): String? {
    if (Build.VERSION.SDK_INT < 30) return null
    return try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE)
            as? ActivityManager ?: return null
        val info = am.getHistoricalProcessExitReasons(
            context.packageName, 0, 1
        ).firstOrNull() ?: return null
        val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(info.timestamp))
        "previous session ended: reason=${exitReasonName(info.reason)} " +
            "status=${info.status} importance=${info.importance} " +
            "pss=${info.pss}KB rss=${info.rss}KB at=$stamp"
    } catch (e: Exception) {
        null
    }
}

/**
 * GPU renderer/vendor/GL version from a throwaway 1x1 EGL pbuffer
 * context, plus the advertised GLES version and Vulkan support.
 * Call off the main thread; every failure degrades to "unknown".
 */
fun gpuSummary(context: Context): String {
    val am = context.getSystemService(Context.ACTIVITY_SERVICE)
        as? ActivityManager
    val gles = am?.deviceConfigurationInfo?.glEsVersion ?: "?"
    val vulkan = try {
        context.packageManager.hasSystemFeature(
            PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL
        )
    } catch (e: Exception) {
        false
    }
    var renderer = "unknown"
    var vendor = "unknown"
    var gl = "unknown"
    try {
        val display = android.opengl.EGL14.eglGetDisplay(
            android.opengl.EGL14.EGL_DEFAULT_DISPLAY
        )
        if (display != android.opengl.EGL14.EGL_NO_DISPLAY) {
            val version = IntArray(2)
            if (android.opengl.EGL14.eglInitialize(display, version, 0, version, 1)) {
                val configAttribs = intArrayOf(
                    android.opengl.EGL14.EGL_SURFACE_TYPE,
                    android.opengl.EGL14.EGL_PBUFFER_BIT,
                    android.opengl.EGL14.EGL_RENDERABLE_TYPE,
                    android.opengl.EGL14.EGL_OPENGL_ES2_BIT,
                    android.opengl.EGL14.EGL_NONE
                )
                val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
                val numConfigs = IntArray(1)
                if (android.opengl.EGL14.eglChooseConfig(
                        display, configAttribs, 0, configs, 0, 1, numConfigs, 0
                    ) && numConfigs[0] > 0
                ) {
                    val contextAttribs = intArrayOf(
                        android.opengl.EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                        android.opengl.EGL14.EGL_NONE
                    )
                    val eglContext = android.opengl.EGL14.eglCreateContext(
                        display, configs[0],
                        android.opengl.EGL14.EGL_NO_CONTEXT, contextAttribs, 0
                    )
                    val surfaceAttribs = intArrayOf(
                        android.opengl.EGL14.EGL_WIDTH, 1,
                        android.opengl.EGL14.EGL_HEIGHT, 1,
                        android.opengl.EGL14.EGL_NONE
                    )
                    val surface = android.opengl.EGL14.eglCreatePbufferSurface(
                        display, configs[0], surfaceAttribs, 0
                    )
                    if (eglContext != android.opengl.EGL14.EGL_NO_CONTEXT &&
                        surface != android.opengl.EGL14.EGL_NO_SURFACE &&
                        android.opengl.EGL14.eglMakeCurrent(
                            display, surface, surface, eglContext
                        )
                    ) {
                        renderer = android.opengl.GLES20.glGetString(
                            android.opengl.GLES20.GL_RENDERER
                        ) ?: renderer
                        vendor = android.opengl.GLES20.glGetString(
                            android.opengl.GLES20.GL_VENDOR
                        ) ?: vendor
                        gl = android.opengl.GLES20.glGetString(
                            android.opengl.GLES20.GL_VERSION
                        ) ?: gl
                        android.opengl.EGL14.eglMakeCurrent(
                            display,
                            android.opengl.EGL14.EGL_NO_SURFACE,
                            android.opengl.EGL14.EGL_NO_SURFACE,
                            android.opengl.EGL14.EGL_NO_CONTEXT
                        )
                    }
                    if (surface != android.opengl.EGL14.EGL_NO_SURFACE) {
                        android.opengl.EGL14.eglDestroySurface(display, surface)
                    }
                    if (eglContext != android.opengl.EGL14.EGL_NO_CONTEXT) {
                        android.opengl.EGL14.eglDestroyContext(display, eglContext)
                    }
                }
                android.opengl.EGL14.eglTerminate(display)
            }
        }
    } catch (e: Exception) {
        // GPU probe is best-effort diagnostics only.
    }
    return "gpu: renderer=$renderer vendor=$vendor gl=$gl " +
        "gles=$gles vulkan=$vulkan"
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
    private var appContext: Context? = null
    private var logFile: File? = null
    private var buffer: MutableList<String> = mutableListOf()
    private var version: String = ""
    private var build: String = ""
    @Volatile private var enabled: Boolean = true
    @Volatile private var suspended: Boolean = false
    @Volatile private var initialized: Boolean = false
    private var lastSig: String = ""
    private var lastAt: Long = 0L
    // Per-signature throttle: alternating repeats (A B A B) are
    // capped too, not just back-to-back ones. Bounded; oldest drop.
    private val recentSigs = LinkedHashMap<String, Long>()
    @Volatile private var foreground = false
    @Volatile private var lastBeatMs = 0L
    @Volatile private var stallLogged = false
    @Volatile private var watchdogStarted = false

    /**
     * Plain-file mirror of the toggle. The real toggle lives in
     * DataStore (async), but a crash can happen before init() reads
     * it — the mirror lets installCrashHandler honour "off" (no log,
     * no crash file) from the first moment. Not a storage key: it
     * never syncs and Reset deletes it.
     */
    private fun mirrorFile(context: Context) =
        File(context.applicationContext.filesDir, "diagnostics.enabled")

    private fun writeMirror(value: Boolean) {
        try {
            appContext?.let { mirrorFile(it).writeText(if (value) "on" else "off") }
        } catch (e: Exception) { /* best effort */ }
    }

    private fun packageVersion(context: Context): Pair<String, String> = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode
            else @Suppress("DEPRECATION") info.versionCode.toLong()
        (info.versionName ?: "") to code.toString()
    } catch (e: Exception) {
        "" to ""
    }

    /** Coarse network state for the startup line; never an address. */
    fun networkSummary(context: Context): String = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager
        val network = cm?.activeNetwork
        val caps = network?.let { cm.getNetworkCapabilities(it) }
        when {
            cm == null || network == null || caps == null -> "offline"
            else -> {
                val transport = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                    else -> "other"
                }
                val validated =
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                "$transport${if (validated) "" else " (unvalidated)"}" +
                    if (cm.isActiveNetworkMetered) " metered" else ""
            }
        }
    } catch (e: Exception) {
        "unknown"
    }

    private fun deviceSummary(): String =
        "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    private fun androidSummary(): String =
        "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"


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
            appContext = context.applicationContext
            if (logFile == null) {
                logFile = File(context.applicationContext.filesDir, "diagnostics.log")
            }
            // Honour last session's toggle before DataStore loads.
            enabled = try {
                mirrorFile(context).takeIf { it.exists() }
                    ?.readText()?.trim() != "off"
            } catch (e: Exception) {
                true
            }
            val (v, b) = packageVersion(context)
            if (version.isEmpty()) version = v
            if (build.isEmpty()) build = b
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
                if (enabled && !suspended) {
                    val frames = error.stackTrace.take(5)
                        .joinToString(" <- ") { "${it.className}.${it.methodName}:${it.lineNumber}" }
                    val cause = error.cause?.let {
                        " caused by ${it.javaClass.simpleName}: ${it.message ?: ""}"
                    } ?: ""
                    log(
                        "error",
                        "uncaught ${error.javaClass.simpleName}: ${error.message ?: ""}$cause at $frames"
                    )
                    shrinkSuspectKind(error)?.let {
                        log("error", "shrink-suspect crash: $it")
                    }
                    // Standalone report in the real Downloads folder
                    // so it survives even if the app won't reopen.
                    val now = System.currentTimeMillis()
                    val unique = "%04x".format(
                        (System.nanoTime() xor android.os.Process.myPid().toLong()) and 0xffff
                    )
                    val name = crashFileName("Toolbox", now, unique)
                    val tail = synchronized(lock) {
                        val lines = if (buffer.isNotEmpty()) buffer.toList()
                        else try {
                            logFile?.takeIf { it.exists() }?.readLines()
                                ?.filter { it.isNotEmpty() } ?: emptyList()
                        } catch (e: Exception) {
                            emptyList()
                        }
                        diagTail(lines)
                    }
                    val report = buildCrashReport(
                        app = "Toolbox",
                        version = version.ifEmpty { "unknown" },
                        build = build.ifEmpty { "unknown" },
                        device = deviceSummary(),
                        android = androidSummary(),
                        timestampIso = SimpleDateFormat(
                            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US
                        ).apply { timeZone = TimeZone.getTimeZone("UTC") }
                            .format(Date(now)),
                        threadName = thread.name,
                        error = error,
                        recentLog = tail,
                        healthLine = healthLine(tail)
                    )
                    val outcome = writeCrashFile(context.applicationContext, name, report)
                    log("error", "crash report $outcome: $name")
                }
            } catch (e: Exception) { /* never mask the crash */ }
            previous?.uncaughtException(thread, error)
        }
    }

    /**
     * Writes the crash report to Downloads. API 29+: MediaStore
     * Downloads (no permission), IS_PENDING cleared after the write.
     * API 26-28: public Downloads when WRITE_EXTERNAL_STORAGE is
     * granted, else the app-specific external Downloads folder.
     * Any failure falls back the same way. Never overwrites: the
     * name carries milliseconds + a unique suffix, and legacy file
     * creation retries with a counter. Returns a short outcome
     * phrase for the log line.
     */
    private fun writeCrashFile(context: Context, name: String, text: String): String {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (Build.VERSION.SDK_INT >= 29) {
            var uri: android.net.Uri? = null
            try {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                uri = context.contentResolver.insert(
                    MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    values
                )
                if (uri != null) {
                    context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                        ?: throw IllegalStateException("no output stream")
                    val done = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    context.contentResolver.update(uri, done, null, null)
                    return "written to Downloads"
                }
            } catch (e: Exception) {
                try { uri?.let { context.contentResolver.delete(it, null, null) } }
                catch (e2: Exception) { /* best effort */ }
            }
        } else if (context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            try {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS
                )
                if (writeUniqueFile(dir, name, bytes)) return "written to Downloads"
            } catch (e: Exception) { /* fall through to app folder */ }
        }
        return try {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: File(context.filesDir, "Downloads")
            if (writeUniqueFile(dir, name, bytes)) {
                "written to app Downloads folder (fallback)"
            } else {
                "could not be written"
            }
        } catch (e: Exception) {
            "could not be written"
        }
    }

    /** Creates [name] in [dir] without overwriting; counter suffix on clash. */
    private fun writeUniqueFile(dir: File, name: String, bytes: ByteArray): Boolean {
        if (!dir.exists()) dir.mkdirs()
        val stem = name.removeSuffix(".log")
        for (attempt in 0 until 100) {
            val candidate = if (attempt == 0) name else "$stem-$attempt.log"
            val file = File(dir, candidate)
            try {
                if (file.createNewFile()) {
                    file.writeBytes(bytes)
                    return true
                }
            } catch (e: Exception) {
                return false
            }
        }
        return false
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
        synchronized(lock) { appContext = context.applicationContext }
        writeMirror(enabled)
        val dm = context.resources.displayMetrics
        val config = context.resources.configuration
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val freeMb = try {
            StatFs(context.filesDir.absolutePath).availableBytes / (1024 * 1024)
        } catch (e: Exception) {
            -1L
        }
        log(
            "info",
            "startup: Toolbox Android v$appVersion (build ${build.ifEmpty { "?" }}) " +
                "on ${deviceSummary()}, Android ${androidSummary()} " +
                "osBuild=${Build.ID} patch=${Build.VERSION.SECURITY_PATCH} " +
                "abi=${Build.SUPPORTED_ABIS.firstOrNull() ?: "?"} " +
                "signer=${signerSummary(context)}, " +
                "display ${dm.widthPixels}x${dm.heightPixels} @${dm.densityDpi}dpi " +
                "density=${dm.density} fontScale=${config.fontScale} " +
                "smallestWidth=${config.smallestScreenWidthDp}dp " +
                "orientation=${config.orientation}, " +
                "locale=${config.locales[0].toLanguageTag()} " +
                "tz=${TimeZone.getDefault().id}, " +
                "network=${networkSummary(context)}, " +
                "memoryClass=${am?.memoryClass ?: -1}MB maxHeap=" +
                "${Runtime.getRuntime().maxMemory() / (1024 * 1024)}MB, " +
                "freeStorage=${freeMb}MB, logging ${if (enabled) "on" else "off"}"
        )
        // Session context: how the previous process ended, and the
        // GPU (probed off-thread so startup never waits on EGL).
        previousExitSummary(context)?.let { log("info", it) }
        Thread {
            try {
                log("info", gpuSummary(context.applicationContext))
            } catch (e: Exception) { /* best effort */ }
        }.apply { isDaemon = true; name = "diagnostics-gpu" }.start()
    }

    /** Keeps the gate current with the Settings toggle / synced value. */
    fun setEnabled(value: Boolean) {
        enabled = value
        writeMirror(value)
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
                // failing every second) are recorded once, even
                // when other lines interleave.
                val seenAt = recentSigs[sig]
                if (seenAt != null && now - seenAt < 30_000) return
                recentSigs[sig] = now
                if (recentSigs.size > 128) {
                    val it = recentSigs.entries.iterator()
                    while (recentSigs.size > 96 && it.hasNext()) { it.next(); it.remove() }
                }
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

    /** One-line health summary from live state (see diagHealthLine). */
    fun healthLine(lines: List<String>? = null): String {
        val snapshot = lines ?: synchronized(lock) { buffer.toList() }
        val update = try {
            val st = UpdateManager.peek()?.state?.value
            when {
                st == null -> "unknown"
                st.downloading -> "downloading ${st.downloadPercent}%"
                st.checking -> "checking"
                st.downloadError != null -> "download-failed"
                else -> (st.lastCheckResult ?: "unknown").replace(' ', '-')
            }
        } catch (e: Exception) { "unknown" }
        val uptimeSec = try {
            (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()) / 1000
        } catch (e: Exception) { 0L }
        return diagHealthLine(
            "Toolbox", version.ifEmpty { "unknown" },
            "Android-${androidSummary().replace(' ', '-')}",
            uptimeSec, update,
            diagRecentErrorCount(snapshot, System.currentTimeMillis()),
            snapshot.size
        )
    }

    /** MainActivity onResume/onPause: stalls only count in foreground. */
    fun setForeground(value: Boolean) {
        foreground = value
        lastBeatMs = SystemClock.elapsedRealtime()
        stallLogged = false
    }

    /**
     * UI stall watchdog: a main-thread heartbeat every 500 ms; a
     * background thread logs once per episode when the beat is
     * >2 s late while foregrounded (background/process-freeze gaps
     * never count — the beat resets on resume). Idempotent.
     */
    fun startStallWatchdog() {
        synchronized(lock) {
            if (watchdogStarted) return
            watchdogStarted = true
        }
        lastBeatMs = SystemClock.elapsedRealtime()
        val handler = Handler(Looper.getMainLooper())
        val beat = object : Runnable {
            override fun run() {
                lastBeatMs = SystemClock.elapsedRealtime()
                stallLogged = false
                handler.postDelayed(this, 500)
            }
        }
        handler.post(beat)
        Thread {
            while (true) {
                try { Thread.sleep(500) } catch (e: InterruptedException) { break }
                val gap = SystemClock.elapsedRealtime() - lastBeatMs
                if (diagStallShouldLog(gap, foreground, stallLogged)) {
                    stallLogged = true
                    log("warn", "ui stall: main thread unresponsive >2s (gap ${gap}ms)")
                }
            }
        }.apply { isDaemon = true; name = "diagnostics-stall-watchdog" }.start()
    }

    /** Health line + header + buffer, ready for the clipboard. */
    fun text(): String = synchronized(lock) {
        val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date())
        val head = "Toolbox diagnostics log · Android Edition v$version" +
            " · copied $stamp · logging ${if (enabled) "on" else "off"}"
        healthLine(buffer.toList()) + "\n" + head + "\n" +
            if (buffer.isEmpty()) "(log is empty)" else buffer.joinToString("\n")
    }

    /** Send log button: issue-form URL for this app's own repo. */
    fun sendLogUrl(): String {
        log("info", "send log: opening GitHub issue form")
        return githubIssueUrl(
            "shawnrodis/Toolbox", "Toolbox Android v$version", text()
        )
    }

    fun entryCount(): Int = synchronized(lock) { buffer.size }

    fun sizeBytes(): Int = synchronized(lock) { buffer.sumOf { it.length + 1 } }

    /** Clear log button: empties the buffer, logging continues. */
    fun clear() {
        synchronized(lock) {
            buffer = mutableListOf()
            lastSig = ""
            recentSigs.clear()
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
        // Next launch defaults back to on; drop the mirror too.
        try { appContext?.let { mirrorFile(it).delete() } }
        catch (e: Exception) { /* best effort */ }
    }
}
