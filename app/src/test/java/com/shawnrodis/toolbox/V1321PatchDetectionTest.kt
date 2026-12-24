package com.shawnrodis.toolbox

import com.shawnrodis.toolbox.data.assetFingerprint
import com.shawnrodis.toolbox.data.digestMatches
import com.shawnrodis.toolbox.data.fingerprintVersion
import com.shawnrodis.toolbox.data.parseLatestRelease
import com.shawnrodis.toolbox.data.patchAvailable
import com.shawnrodis.toolbox.data.sha256Hex
import com.shawnrodis.toolbox.data.updateBannerVisible
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.3.21 — same-version patch detection: asset fingerprint
 * (name|size|updated_at|digest), per-asset dismissal, and the
 * SHA-256 verified download, matching the desktop apps.
 */
class V1321PatchDetectionTest {

    private val installed = "Toolbox_v1.3.21.apk|100|2026-12-19T00:00:00Z|sha256:aaa"
    private val patched = "Toolbox_v1.3.21.apk|101|2026-12-20T00:00:00Z|sha256:bbb"

    @Test
    fun fingerprint_format() {
        assertEquals(
            installed,
            assetFingerprint("Toolbox_v1.3.21.apk", 100L, "2026-12-19T00:00:00Z", "sha256:aaa")
        )
        assertEquals("1.3.21", fingerprintVersion(installed))
        assertNull(fingerprintVersion(""))
        assertNull(fingerprintVersion(null))
        assertNull(fingerprintVersion("other.apk|1|t|d"))
    }

    @Test
    fun patch_sameVersionDifferentFingerprint() {
        assertTrue(patchAvailable("1.3.21", "1.3.21", installed, patched, null))
        assertFalse(patchAvailable("1.3.21", "1.3.21", installed, installed, null))
    }

    @Test
    fun patch_dismissedAssetStaysQuietButReuploadIsOffered() {
        assertFalse(patchAvailable("1.3.21", "1.3.21", installed, patched, patched))
        val reuploaded = "Toolbox_v1.3.21.apk|102|2026-12-21T00:00:00Z|sha256:ccc"
        assertTrue(patchAvailable("1.3.21", "1.3.21", installed, reuploaded, patched))
    }

    @Test
    fun patch_notForNewerOlderOrBaseline() {
        // Newer release is an update, not a patch.
        assertFalse(patchAvailable("1.3.20", "1.3.21", installed, patched, null))
        // Older latest is never offered.
        assertFalse(patchAvailable("1.3.22", "1.3.21", installed, patched, null))
        // No installed fingerprint yet: baseline, not a patch.
        assertFalse(patchAvailable("1.3.21", "1.3.21", null, patched, null))
        assertFalse(patchAvailable("1.3.21", "1.3.21", "", patched, null))
        // Installed fingerprint from another version (manual install of
        // a newer release) is not a patch signal.
        val old = "Toolbox_v1.3.20.apk|99|2026-12-16T00:00:00Z|sha256:old"
        assertFalse(patchAvailable("1.3.21", "1.3.21", old, patched, null))
        assertFalse(patchAvailable("1.3.21", null, installed, patched, null))
        assertFalse(patchAvailable("1.3.21", "1.3.21", installed, null, null))
    }

    @Test
    fun banner_patchAndNewer() {
        assertTrue(
            updateBannerVisible("1.3.21", "1.3.21", null, installed, patched, null)
        )
        assertFalse(
            updateBannerVisible("1.3.21", "1.3.21", null, installed, patched, patched)
        )
        assertTrue(
            updateBannerVisible("1.3.20", "1.3.21", null, installed, patched, null)
        )
        assertFalse(
            updateBannerVisible("1.3.20", "1.3.21", "1.3.21", installed, patched, null)
        )
    }

    @Test
    fun parse_fingerprintAndDigestFromApkAsset() {
        val rel = parseLatestRelease(
            JSONObject(
                """
                {"tag_name": "v1.3.21", "html_url": "https://example.com/rel", "assets": [
                  {"name": "Toolbox_v1.3.21.html", "size": 5,
                   "updated_at": "2026-12-19T00:00:00Z", "digest": "sha256:html",
                   "browser_download_url": "https://example.com/Toolbox_v1.3.21.html"},
                  {"name": "Toolbox_v1.3.21.apk", "size": 101,
                   "updated_at": "2026-12-20T00:00:00Z", "digest": "sha256:bbb",
                   "browser_download_url": "https://example.com/Toolbox_v1.3.21.apk"}
                ]}
                """.trimIndent()
            )
        )!!
        assertEquals(patched, rel.apkFingerprint)
        assertEquals("sha256:bbb", rel.apkDigest)
    }

    @Test
    fun parse_missingDigestFieldsStillFingerprint() {
        val rel = parseLatestRelease(
            JSONObject(
                """
                {"tag_name": "v1.3.21", "assets": [
                  {"name": "Toolbox_v1.3.21.apk",
                   "browser_download_url": "https://example.com/Toolbox_v1.3.21.apk"}
                ]}
                """.trimIndent()
            )
        )!!
        assertEquals("Toolbox_v1.3.21.apk|0||", rel.apkFingerprint)
        assertNull(rel.apkDigest)
    }

    @Test
    fun digest_verifiedDownload() {
        // SHA-256 of "abc" is a well-known test vector.
        val abc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals(abc, sha256Hex("abc".toByteArray()))
        assertTrue(digestMatches("sha256:$abc", abc))
        assertTrue(digestMatches("sha256:${abc.uppercase()}", abc))
        assertFalse(digestMatches("sha256:0000", abc))
        // No/malformed digest: fail closed, never install.
        assertFalse(digestMatches(null, abc))
        assertFalse(digestMatches("", abc))
        assertFalse(digestMatches("md5:whatever", abc))
        assertFalse(digestMatches("sha256:abc", abc))
    }
}
