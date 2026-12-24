package com.shawnrodis.toolbox

import com.shawnrodis.toolbox.data.UPDATE_AUTO_DEFERRED_RETRY_MS
import com.shawnrodis.toolbox.data.UPDATE_AUTO_FAILURE_BASE_MS
import com.shawnrodis.toolbox.data.UPDATE_AUTO_INTERVAL_MS
import com.shawnrodis.toolbox.data.UPDATE_AUTO_JITTER_MS
import com.shawnrodis.toolbox.data.UPDATE_PROMPT_BACKOFF_MS
import com.shawnrodis.toolbox.data.autoDownloadDeferredReason
import com.shawnrodis.toolbox.data.autoUpdateWanted
import com.shawnrodis.toolbox.data.UPDATE_STAGED_ROLLOUT_MS
import com.shawnrodis.toolbox.data.changelogExcerpt
import com.shawnrodis.toolbox.data.isQuietHours
import com.shawnrodis.toolbox.data.parseIsoMs
import com.shawnrodis.toolbox.data.parseLatestRelease
import com.shawnrodis.toolbox.data.stagedRolloutReady
import com.shawnrodis.toolbox.data.updateCheckDelayMs
import org.json.JSONObject
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.3.22 — automatic updates by default: periodic-while-open
 * scheduling (cadence, jitter, failure backoff), the wanted-build
 * decision (newer/patch vs banner dismissal and prompt backoff),
 * and the network/battery conditions that defer the download.
 * The download/installer plumbing around these is platform code.
 */
class V1322AutoUpdateTest {

    // ---------------------------------------------------------- scheduling

    @Test
    fun delay_successIsCadencePlusJitter() {
        assertEquals(UPDATE_AUTO_INTERVAL_MS, updateCheckDelayMs(0, 0.0))
        assertEquals(
            UPDATE_AUTO_INTERVAL_MS + UPDATE_AUTO_JITTER_MS,
            updateCheckDelayMs(0, 1.0)
        )
        val mid = updateCheckDelayMs(0, 0.5)
        assertTrue(mid in UPDATE_AUTO_INTERVAL_MS..UPDATE_AUTO_INTERVAL_MS + UPDATE_AUTO_JITTER_MS)
    }

    @Test
    fun delay_failuresBackOffDoublingToCadence() {
        assertEquals(UPDATE_AUTO_FAILURE_BASE_MS, updateCheckDelayMs(1, 0.0))
        assertEquals(UPDATE_AUTO_FAILURE_BASE_MS * 2, updateCheckDelayMs(2, 0.0))
        assertEquals(UPDATE_AUTO_FAILURE_BASE_MS * 4, updateCheckDelayMs(3, 0.0))
        // Capped at the normal cadence, however many failures.
        assertEquals(UPDATE_AUTO_INTERVAL_MS, updateCheckDelayMs(10, 0.0))
        assertEquals(UPDATE_AUTO_INTERVAL_MS, updateCheckDelayMs(100, 0.0))
    }

    @Test
    fun delay_jitterFractionIsClamped() {
        assertEquals(UPDATE_AUTO_INTERVAL_MS, updateCheckDelayMs(0, -1.0))
        assertEquals(
            UPDATE_AUTO_INTERVAL_MS + UPDATE_AUTO_JITTER_MS,
            updateCheckDelayMs(0, 5.0)
        )
    }

    @Test
    fun cadenceIsAFewHours() {
        // "Periodically while running" — hours, not minutes (battery,
        // GitHub rate limits) and not a day (a long-open app updates).
        assertTrue(UPDATE_AUTO_INTERVAL_MS in 2 * 60 * 60 * 1000L..6 * 60 * 60 * 1000L)
        assertTrue(UPDATE_AUTO_DEFERRED_RETRY_MS < UPDATE_AUTO_INTERVAL_MS)
        assertEquals(24L * 60 * 60 * 1000, UPDATE_PROMPT_BACKOFF_MS)
    }

    // ------------------------------------------------------------ decision

    private val installed = "Toolbox_v1.3.22.apk|100|2026-12-24T00:00:00Z|sha256:aaa"
    private val patched = "Toolbox_v1.3.22.apk|101|2026-12-25T00:00:00Z|sha256:bbb"
    private val newerFp = "Toolbox_v1.3.23.apk|102|2026-12-26T00:00:00Z|sha256:ccc"
    private val now = 1_800_000_000_000L

    private fun wanted(
        current: String = "1.3.22",
        latest: String? = "1.3.23",
        dismissedVersion: String? = null,
        installedFp: String? = installed,
        latestFp: String? = newerFp,
        dismissedPatch: String? = null,
        backoffFp: String? = null,
        backoffUntil: Long = 0L
    ) = autoUpdateWanted(
        current, latest, dismissedVersion, installedFp, latestFp,
        dismissedPatch, backoffFp, backoffUntil, now
    )

    @Test
    fun wanted_newerVersionByDefault() {
        assertTrue(wanted())
        assertFalse(wanted(latest = "1.3.22", latestFp = installed)) // same build
        assertFalse(wanted(latest = "1.3.21"))                        // never downgrade
        assertFalse(wanted(latest = null))
    }

    @Test
    fun wanted_sameVersionPatch() {
        assertTrue(wanted(latest = "1.3.22", latestFp = patched))
        assertFalse(wanted(latest = "1.3.22", latestFp = installed))
    }

    @Test
    fun wanted_bannerDismissalStopsAutoForThatBuildOnly() {
        assertFalse(wanted(dismissedVersion = "1.3.23"))
        assertTrue(wanted(dismissedVersion = "1.3.22")) // older dismissal
        assertFalse(
            wanted(latest = "1.3.22", latestFp = patched, dismissedPatch = patched)
        )
        // A re-uploaded patch is a different asset: offered again.
        val reuploaded = "Toolbox_v1.3.22.apk|103|2026-12-27T00:00:00Z|sha256:ddd"
        assertTrue(
            wanted(latest = "1.3.22", latestFp = reuploaded, dismissedPatch = patched)
        )
    }

    @Test
    fun wanted_promptDismissalBacksOffThatExactBuild() {
        val until = now + UPDATE_PROMPT_BACKOFF_MS
        assertFalse(wanted(backoffFp = newerFp, backoffUntil = until))
        // Backoff expired: offered again.
        assertTrue(wanted(backoffFp = newerFp, backoffUntil = now - 1))
        // A different build is never held back by an older backoff.
        assertTrue(wanted(backoffFp = patched, backoffUntil = until))
        assertTrue(
            wanted(
                latest = "1.3.22", latestFp = patched,
                backoffFp = installed, backoffUntil = until
            )
        )
    }

    // ------------------------------------------------------------ conditions

    @Test
    fun deferred_networkAndBatteryConditions() {
        fun reason(
            metered: Boolean = false,
            dataSaver: Boolean = false,
            batterySaver: Boolean = false,
            batteryPercent: Int = 80,
            charging: Boolean = false
        ) = autoDownloadDeferredReason(
            metered, dataSaver, batterySaver, batteryPercent, charging
        )

        assertNull(reason())
        assertTrue(reason(metered = true)!!.contains("unmetered"))
        assertTrue(reason(dataSaver = true)!!.contains("Data Saver"))
        assertTrue(reason(batterySaver = true)!!.contains("Battery Saver"))
        assertTrue(reason(batteryPercent = 15)!!.contains("battery"))
        assertNull(reason(batteryPercent = 16))
        // Plugged in or unknown battery never defers.
        assertNull(reason(batteryPercent = 5, charging = true))
        assertNull(reason(batteryPercent = -1))
    }

    // ------------------------------------------------- quiet / staged / notes

    @Test
    fun quietHours_shiftWindowEastern() {
        fun at(iso: String) = isQuietHours(Instant.parse(iso).toEpochMilli())
        // Thu 2026-12-24 18:00Z = 1:00 PM EST, inside Tue-Sat 12:30-21:00.
        assertTrue(at("2026-12-24T18:00:00Z"))
        // Thu 12:29 PM EST: just before the shift.
        assertFalse(at("2026-12-24T17:29:00Z"))
        // Thu 9:00 PM EST: shift over.
        assertFalse(at("2026-12-25T02:00:00Z"))
        // Thu 8:59 PM EST: still quiet.
        assertTrue(at("2026-12-25T01:59:00Z"))
        // Mon 2026-12-28 1:00 PM EST: not a shift day.
        assertFalse(at("2026-12-28T18:00:00Z"))
        // Sun 2026-12-27 1:00 PM EST: not a shift day.
        assertFalse(at("2026-12-27T18:00:00Z"))
        // Sat 2026-12-26 1:00 PM EST: shift day.
        assertTrue(at("2026-12-26T18:00:00Z"))
        // Summer (EDT, UTC-4): Tue 2026-07-07 16:30Z = 12:30 PM EDT.
        assertTrue(at("2026-07-07T16:30:00Z"))
        assertFalse(at("2026-07-07T16:29:00Z"))
    }

    @Test
    fun stagedRollout_waitsAboutAnHour() {
        val released = 1_800_000_000_000L
        assertFalse(stagedRolloutReady(released, released))
        assertFalse(stagedRolloutReady(released, released + UPDATE_STAGED_ROLLOUT_MS - 1))
        assertTrue(stagedRolloutReady(released, released + UPDATE_STAGED_ROLLOUT_MS))
        // Unknown release time never blocks.
        assertTrue(stagedRolloutReady(0L, released))
    }

    @Test
    fun changelogExcerpt_stripsMarkdownAndCaps() {
        assertEquals(
            "What's new Faster sync and a fix.",
            changelogExcerpt("## What's new\n\n**Faster** sync and [a fix](https://example.com).")
        )
        assertEquals("", changelogExcerpt(null))
        assertEquals("", changelogExcerpt("   "))
        val long = changelogExcerpt("x".repeat(1000))
        assertTrue(long.length <= 401)
        assertTrue(long.endsWith("\u2026"))
    }

    @Test
    fun parse_releaseTimeAndChangelog() {
        val rel = parseLatestRelease(
            JSONObject(
                """{"tag_name": "v1.3.22", "published_at": "2026-12-24T06:00:00Z",
                    "body": "## Notes\nAutomatic updates.",
                    "assets": [{"name": "Toolbox_v1.3.22.apk", "size": 10,
                      "updated_at": "2026-12-24T07:30:00Z", "digest": "sha256:abc",
                      "browser_download_url": "https://example.com/Toolbox_v1.3.22.apk"}]}"""
            )
        )!!
        // Re-upload time wins over publish time for the staged wait.
        assertEquals(parseIsoMs("2026-12-24T07:30:00Z"), rel.releaseAtMs)
        assertEquals("Notes Automatic updates.", rel.changelog)
        assertEquals(0L, parseIsoMs("not a date"))
        assertEquals(0L, parseIsoMs(null))
    }
}
