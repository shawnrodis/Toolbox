package com.shawnrodis.toolbox

import com.shawnrodis.toolbox.data.applyBsdiffPatch
import com.shawnrodis.toolbox.data.deltaSha256Hex
import com.shawnrodis.toolbox.data.parseDeltaManifest
import com.shawnrodis.toolbox.data.selectDelta
import com.shawnrodis.toolbox.data.shrinkSuspectKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.Base64

/**
 * Delta updates (patched 2026-12-31): manifest selection is
 * fail-closed, and a real BSDIFF40 patch (made by
 * tools/make_delta.py's built-in generator) reconstructs the new
 * file byte for byte.
 */
class DeltaUpdateTest {

    private val manifestJson = """
        {"schema":1,"app":"toolbox","version":"1.3.22","assets":[{"platform":"android","asset_name":"Toolbox_v1.3.22_arm64-v8a.apk","full_sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","full_size":42000000,"deltas":[{"from_sha256":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","from_size":41000000,"delta_asset":"Toolbox_v1.3.22_arm64-v8a.apk.from-bbbbbbbbbbbb.bsdiff","delta_sha256":"cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc","delta_size":3000000,"algorithm":"bsdiff"}]}]}
    """.trimIndent()

    @Test
    fun selectDeltaAcceptsExactBase() {
        val manifest = parseDeltaManifest(manifestJson)
        assertNotNull(manifest)
        val (entry, reason) = selectDelta(
            manifest, "toolbox", "1.3.22", "Toolbox_v1.3.22_arm64-v8a.apk",
            "sha256:" + "a".repeat(64), "b".repeat(64), 41000000L
        )
        assertEquals("ok", reason)
        assertNotNull(entry)
        assertEquals(3000000L, entry!!.deltaSize)
    }

    @Test
    fun selectDeltaRejectsMismatches() {
        val manifest = parseDeltaManifest(manifestJson)
        fun reason(
            app: String = "toolbox", version: String = "1.3.22",
            asset: String = "Toolbox_v1.3.22_arm64-v8a.apk", full: String = "a".repeat(64),
            base: String = "b".repeat(64), baseSize: Long = 41000000L
        ) = selectDelta(manifest, app, version, asset, full, base, baseSize).second
        assertEquals("app-mismatch", reason(app = "other"))
        assertEquals("version-mismatch", reason(version = "9.9.9"))
        assertEquals("asset-not-in-manifest", reason(asset = "nope.apk"))
        assertEquals("full-hash-mismatch", reason(full = "d".repeat(64)))
        assertEquals("base-is-current", reason(base = "a".repeat(64)))
        assertEquals("no-delta-for-base", reason(base = "e".repeat(64)))
        assertEquals("no-delta-for-base", reason(baseSize = 1L))
        assertEquals("no-manifest", selectDelta(
            null, "toolbox", "1.3.22", "Toolbox_v1.3.22_arm64-v8a.apk",
            "a".repeat(64), "b".repeat(64), 41000000L
        ).second)
        assertNull(parseDeltaManifest("not json"))
    }

    /** Same LCG the fixture patch was generated against. */
    private fun block(seed: Int, n: Int = 4096): ByteArray {
        var x = seed.toLong()
        return ByteArray(n) {
            x = (x * 1103515245L + 12345L) and 0x7fffffffL
            ((x shr 16) and 0xff).toByte()
        }
    }

    @Test
    fun bsdiffPatchReconstructsNewFile() {
        val blocks = (0 until 20).map { block(1000 + it) }
        val old = blocks.fold(ByteArray(0)) { acc, b -> acc + b }
        val newParts = blocks.subList(0, 5) + listOf(block(9999)) +
            blocks.subList(6, 15) + blocks.subList(16, 20)
        val expected = newParts.fold(ByteArray(0)) { acc, b -> acc + b } +
            "tail".toByteArray()
        val patchB64 =
        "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" +
        "WRf58B3v+LuSKcKEhAAEatA="
        val dir = createTempDir("delta-test")
        try {
            val oldFile = File(dir, "old.apk").apply { writeBytes(old) }
            val patchFile = File(dir, "patch.bsdiff").apply {
                writeBytes(Base64.getDecoder().decode(patchB64))
            }
            val outFile = File(dir, "new.apk")
            applyBsdiffPatch(oldFile, patchFile, outFile)
            assertTrue(expected.contentEquals(outFile.readBytes()))
            assertEquals(
                "6a98a741a17a71e6e9e061150808196b1d1bd7807da89e8a929ba9a3692d9da8",
                deltaSha256Hex(outFile)
            )
            // A corrupted patch must throw, never produce output
            // the caller could mistake for verified.
            val bad = File(dir, "bad.bsdiff").apply {
                writeBytes(byteArrayOf(1, 2, 3))
            }
            try {
                applyBsdiffPatch(oldFile, bad, File(dir, "bad.apk"))
                fail("corrupt patch should throw")
            } catch (e: IllegalArgumentException) {
                // expected
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun shrinkSuspectClassification() {
        assertEquals(
            "missing-class",
            shrinkSuspectKind(NoClassDefFoundError("x"))
        )
        assertEquals(
            "missing-class",
            shrinkSuspectKind(RuntimeException(ClassNotFoundException("x")))
        )
        assertEquals(
            "missing-method",
            shrinkSuspectKind(NoSuchMethodError("x"))
        )
        assertEquals(
            "missing-native-lib",
            shrinkSuspectKind(UnsatisfiedLinkError("x"))
        )
        assertNull(shrinkSuspectKind(IllegalStateException("x")))
    }
}
