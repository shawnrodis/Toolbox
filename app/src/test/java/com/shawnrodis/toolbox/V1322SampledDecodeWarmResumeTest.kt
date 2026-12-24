package com.shawnrodis.toolbox

import com.shawnrodis.toolbox.data.UPDATE_WARM_RESUME_RECHECK_MS
import com.shawnrodis.toolbox.data.autoUpdateWanted
import com.shawnrodis.toolbox.data.isVersionCodeDowngrade
import com.shawnrodis.toolbox.data.patchAvailable
import com.shawnrodis.toolbox.data.splitToUniversalDowngrade
import com.shawnrodis.toolbox.data.warmResumeRecheckDue
import com.shawnrodis.toolbox.tools.imageSampleSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.3.22 patch (2026-12-24): sampled image decodes (Square Pic's
 * 2048 export and the PDF Tools image preview no longer full-decode
 * a 50 MP photo into ~200 MB), the warm-resume update recheck (a
 * process kept alive in the background rechecks on resume when the
 * last check is over an hour old instead of waiting out the ~4-hour
 * periodic delay, whose timer freezes while the process is cached),
 * and the ABI split -> universal downgrade-loop guard (the arm64
 * split is versionCode 401, the universal 400, so a same-version
 * universal asset can never install over a split install; offering
 * it would re-download and re-present a build Android refuses).
 */
class V1322SampledDecodeWarmResumeTest {

    // ------------------------------------------------------ sampled decode

    @Test
    fun sample_50mpFor2048Export() {
        // 8160x6120 full decode is 199,756,800 bytes of ARGB; sampled
        // by 2 it is 4080x3060 = 49,939,200 bytes, still at least the
        // 2048 export size on BOTH axes (fit needs the long axis,
        // fill-and-crop needs the short one).
        assertEquals(2, imageSampleSize(8160, 6120, 2048, 2048, 8192))
        assertEquals(2, imageSampleSize(6120, 8160, 2048, 2048, 8192))
    }

    @Test
    fun sample_smallOrShortAxisLimitedStaysFull() {
        assertEquals(1, imageSampleSize(800, 600, 2048, 2048, 8192))
        // Short axis already below the request: sampling would drop
        // the fill-and-crop axis under export resolution.
        assertEquals(1, imageSampleSize(3000, 2000, 2048, 2048, 8192))
        assertEquals(1, imageSampleSize(0, 0, 2048, 2048, 8192))
    }

    @Test
    fun sample_maxDimensionCapsExtremeAspect() {
        // Panorama: the both-axes rule alone would keep it whole;
        // the max-dimension cap still bounds the held bitmap.
        assertEquals(2, imageSampleSize(12000, 2000, 2048, 2048, 8192))
        assertEquals(4, imageSampleSize(20000, 5000, 2048, 2048, 8192))
    }

    @Test
    fun sample_pdfPreviewNearDisplaySize() {
        // Preview request 1024 with a 2048 max dimension.
        assertEquals(4, imageSampleSize(8160, 6120, 1024, 1024, 2048))
        assertEquals(8, imageSampleSize(12000, 2000, 1024, 1024, 2048))
        assertEquals(1, imageSampleSize(800, 600, 1024, 1024, 2048))
    }

    // ------------------------------------------------------ warm resume

    @Test
    fun warmResume_dueOnlyAfterAboutAnHour() {
        val now = 1_800_000_000_000L
        assertEquals(60L * 60 * 1000, UPDATE_WARM_RESUME_RECHECK_MS)
        assertFalse(warmResumeRecheckDue(now - 59 * 60 * 1000L, now))
        assertTrue(warmResumeRecheckDue(now - UPDATE_WARM_RESUME_RECHECK_MS, now))
        assertTrue(warmResumeRecheckDue(now - 5 * 60 * 60 * 1000L, now))
        // Never checked: due (the fresh-opening check covers it, and
        // the duplicate-check guard collapses the overlap).
        assertTrue(warmResumeRecheckDue(0L, now))
        // Clock moved backwards: not due.
        assertFalse(warmResumeRecheckDue(now + 60_000L, now))
    }

    // ------------------------------------------------------ ABI downgrade

    private val installedSplit =
        "Toolbox_v1.3.22_arm64-v8a.apk|100|2026-12-24T00:00:00Z|sha256:aaa"
    private val latestUniversal =
        "Toolbox_v1.3.22.apk|200|2026-12-25T00:00:00Z|sha256:bbb"
    private val latestSplit =
        "Toolbox_v1.3.22_arm64-v8a.apk|101|2026-12-25T00:00:00Z|sha256:ccc"
    private val installedUniversal =
        "Toolbox_v1.3.22.apk|199|2026-12-24T00:00:00Z|sha256:ddd"

    @Test
    fun abi_sameVersionUniversalOverSplitIsDowngrade() {
        assertTrue(
            splitToUniversalDowngrade(
                "1.3.22", "1.3.22", installedSplit, latestUniversal
            )
        )
        // Split over split and split over universal install fine.
        assertFalse(
            splitToUniversalDowngrade(
                "1.3.22", "1.3.22", installedSplit, latestSplit
            )
        )
        assertFalse(
            splitToUniversalDowngrade(
                "1.3.22", "1.3.22", installedUniversal, latestSplit
            )
        )
        // A newer release's universal has a higher versionCode base.
        assertFalse(
            splitToUniversalDowngrade(
                "1.3.22", "1.3.23", installedSplit,
                "Toolbox_v1.3.23.apk|300|2026-12-26T00:00:00Z|sha256:eee"
            )
        )
        assertFalse(
            splitToUniversalDowngrade("1.3.22", "1.3.22", null, latestUniversal)
        )
    }

    @Test
    fun abi_downgradePatchIsNeverOffered() {
        // Not a patch, no banner, no automatic download loop.
        assertFalse(
            patchAvailable(
                "1.3.22", "1.3.22", installedSplit, latestUniversal, null
            )
        )
        assertFalse(
            autoUpdateWanted(
                "1.3.22", "1.3.22", null, installedSplit, latestUniversal,
                null, null, 0L, 1_800_000_000_000L
            )
        )
        // The split patch itself is still offered normally.
        assertTrue(
            patchAvailable(
                "1.3.22", "1.3.22", installedSplit, latestSplit, null
            )
        )
        // An exact asset recorded as dismissed (the post-download
        // downgrade guard does this) is never auto-fetched again,
        // even when it is a newer version; a different asset is.
        val newerUniversal =
            "Toolbox_v1.3.23.apk|300|2026-12-26T00:00:00Z|sha256:eee"
        assertFalse(
            autoUpdateWanted(
                "1.3.22", "1.3.23", null, installedSplit, newerUniversal,
                newerUniversal, null, 0L, 1_800_000_000_000L
            )
        )
        assertTrue(
            autoUpdateWanted(
                "1.3.22", "1.3.23", null, installedSplit, newerUniversal,
                latestUniversal, null, 0L, 1_800_000_000_000L
            )
        )
    }

    @Test
    fun abi_archiveVersionCodeGuard() {
        assertTrue(isVersionCodeDowngrade(400, 401))   // universal over split
        assertFalse(isVersionCodeDowngrade(401, 401))  // split patch
        assertFalse(isVersionCodeDowngrade(401, 400))  // split over universal
        assertFalse(isVersionCodeDowngrade(410, 401))  // next release
        assertTrue(isVersionCodeDowngrade(0, 401))     // unreadable: fail closed
        assertTrue(isVersionCodeDowngrade(-1, 401))
    }
}
