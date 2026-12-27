package com.shawnrodis.toolbox

import com.shawnrodis.toolbox.data.DIAGNOSTICS_KEY
import com.shawnrodis.toolbox.data.RESET_KEYS_PRIMARY
import com.shawnrodis.toolbox.data.SYNC_KEYS
import com.shawnrodis.toolbox.data.buildCrashReport
import com.shawnrodis.toolbox.data.crashFileName
import com.shawnrodis.toolbox.data.diagSanitize
import com.shawnrodis.toolbox.data.diagTail
import com.shawnrodis.toolbox.data.diagTrim
import com.shawnrodis.toolbox.data.exitReasonName
import com.shawnrodis.toolbox.data.githubIssueUrl
import com.shawnrodis.toolbox.data.shortFingerprint
import com.shawnrodis.toolbox.data.diagnosticsOn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Diagnostics log: default-on toggle, sanitising (no keys/tokens/
 * passwords, no URL query strings), ring-buffer cap, and storage-key
 * hygiene (toggle in SYNC_KEYS + Reset list; the log never syncs).
 */
class DiagnosticsTest {

    @Test
    fun toggle_defaultsOn_onlyOffDisables() {
        assertTrue(diagnosticsOn(null))
        assertTrue(diagnosticsOn(""))
        assertTrue(diagnosticsOn("on"))
        assertFalse(diagnosticsOn("off"))
    }

    @Test
    fun sanitize_stripsSecretsAndQueryStrings() {
        val s = diagSanitize(
            "fetch https://api.example.com/x?key=SECRET1&token=SECRET2 " +
                "failed token=SECRET3 password: SECRET4"
        )
        assertFalse(s.contains("SECRET1"))
        assertFalse(s.contains("SECRET2"))
        assertFalse(s.contains("SECRET3"))
        assertFalse(s.contains("SECRET4"))
        // Whole URL dropped, host included (sync hostname privacy).
        assertFalse(s.contains("api.example.com"))
        assertTrue(s.contains("[url]"))
    }

    @Test
    fun sanitize_flattensAndCapsLineLength() {
        val s = diagSanitize("a\nb   c " + "x".repeat(600))
        assertFalse(s.contains("\n"))
        assertTrue(s.length <= 501)
    }

    @Test
    fun trim_dropsOldestUntilUnderCap() {
        val lines = (0 until 100).map { "entry $it " + "x".repeat(100) }
        val trimmed = diagTrim(lines, cap = 1000)
        assertTrue(trimmed.sumOf { it.length + 1 } <= 1000)
        assertEquals(lines.last(), trimmed.last())
        assertFalse(trimmed.contains(lines.first()))
        // Under the cap: untouched.
        assertEquals(lines, diagTrim(lines, cap = 1_000_000))
    }

    @Test
    fun sanitize_dropsPathsEmailsAndBearer() {
        val s = diagSanitize(
            "open /storage/emulated/0/DCIM/IMG_0001.jpg for user@example.com " +
                "Bearer abc123 content://media/external/images/42"
        )
        assertFalse(s.contains("IMG_0001"))
        assertFalse(s.contains("user@example.com"))
        assertFalse(s.contains("abc123"))
        assertFalse(s.contains("content://"))
    }

    @Test
    fun crashFileName_uniqueAndTimestamped() {
        val a = crashFileName("Toolbox", 1_700_000_000_123L, "00ff")
        val b = crashFileName("Toolbox", 1_700_000_000_123L, "0a10")
        assertTrue(a.startsWith("Toolbox-crash-"))
        assertTrue(a.endsWith("-00ff.log"))
        assertTrue(a.contains("-123-"))
        assertFalse(a == b)
    }

    @Test
    fun crashReport_hasHeaderCauseStackAndSanitizedTail() {
        val error = IllegalStateException(
            "boom https://sync.example.com/x?token=<redacted>",
            java.io.IOException("disk /storage/emulated/0/secret.jpg")
        )
        val report = buildCrashReport(
            app = "Toolbox", version = "1.3.22", build = "401",
            device = "Google Pixel", android = "15 (API 35)",
            timestampIso = "2026-12-27T00:00:00.000Z",
            threadName = "main", error = error,
            recentLog = listOf("line one", "fetch https://sync.example.com failed")
        )
        assertTrue(report.contains("Toolbox crash report"))
        assertTrue(report.contains("Version: 1.3.22 (build 401)"))
        assertTrue(report.contains("Thread: main"))
        assertTrue(report.contains("Caused by: java.io.IOException"))
        assertTrue(report.contains("Stack trace:"))
        assertTrue(report.contains("line one"))
        assertFalse(report.contains("sync.example.com"))
        assertFalse(report.contains("SECRET"))
        assertFalse(report.contains("secret.jpg"))
    }

    @Test
    fun tail_keepsWholeRecentLinesUnderCap() {
        val lines = (0 until 100).map { "entry $it " + "x".repeat(50) }
        val tail = diagTail(lines, maxChars = 500)
        assertTrue(tail.sumOf { it.length + 1 } <= 500)
        assertEquals(lines.last(), tail.last())
    }

    @Test
    fun sendLogUrl_prefilledSanitisedAndTruncated() {
        val lines = (0 until 400).map { "send entry $it " + "y".repeat(80) } +
            "fetch https://sync.example.com/x?token=<redacted> failed"
        val url = githubIssueUrl(
            "shawnrodis/Toolbox", "Toolbox Android v1.3.22", lines.joinToString("\n")
        )
        assertTrue(url.startsWith("https://github.com/shawnrodis/Toolbox/issues/new?title="))
        assertTrue(url.length <= 7000)
        val body = java.net.URLDecoder.decode(url.substringAfter("&body="), "UTF-8")
        assertTrue(body.contains("send entry 399"))
        assertFalse(body.contains("send entry 0 "))
        assertFalse(body.contains("sync.example.com"))
        assertFalse(body.contains("SECRET9"))
        assertTrue(body.contains("Describe the problem"))
        assertTrue(body.contains("review before"))
    }

    @Test
    fun exitReasonAndShortFingerprint() {
        assertEquals("crash", exitReasonName(4))
        assertEquals("low_memory", exitReasonName(3))
        assertEquals("anr", exitReasonName(6))
        assertEquals("user_requested", exitReasonName(10))
        assertEquals("unknown(99)", exitReasonName(99))
        assertEquals(
            "Toolbox_v1.3.22.apk@abcdef012345",
            shortFingerprint("Toolbox_v1.3.22.apk|123|2026-12-27|sha256:abcdef0123456789")
        )
        assertEquals("none", shortFingerprint(null))
        assertEquals("none", shortFingerprint(""))
    }

    @Test
    fun storageKeyHygiene_toggleSyncsAndResets_logNeverSyncs() {
        assertEquals("toolbox_diagnostics", DIAGNOSTICS_KEY)
        assertTrue(SYNC_KEYS.contains(DIAGNOSTICS_KEY))
        assertTrue(RESET_KEYS_PRIMARY.contains(DIAGNOSTICS_KEY))
        assertFalse(SYNC_KEYS.contains("toolbox_diagnostics_log"))
    }
}
