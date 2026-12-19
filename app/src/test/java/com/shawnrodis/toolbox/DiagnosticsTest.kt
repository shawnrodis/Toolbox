package com.shawnrodis.toolbox

import com.shawnrodis.toolbox.data.DIAGNOSTICS_KEY
import com.shawnrodis.toolbox.data.RESET_KEYS_PRIMARY
import com.shawnrodis.toolbox.data.SYNC_KEYS
import com.shawnrodis.toolbox.data.diagSanitize
import com.shawnrodis.toolbox.data.diagTrim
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
        assertTrue(s.contains("https://api.example.com/x"))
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
    fun storageKeyHygiene_toggleSyncsAndResets_logNeverSyncs() {
        assertEquals("toolbox_diagnostics", DIAGNOSTICS_KEY)
        assertTrue(SYNC_KEYS.contains(DIAGNOSTICS_KEY))
        assertTrue(RESET_KEYS_PRIMARY.contains(DIAGNOSTICS_KEY))
        assertFalse(SYNC_KEYS.contains("toolbox_diagnostics_log"))
    }
}
