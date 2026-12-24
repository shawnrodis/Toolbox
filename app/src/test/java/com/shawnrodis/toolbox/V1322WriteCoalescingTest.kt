package com.shawnrodis.toolbox

import com.shawnrodis.toolbox.data.COALESCED_SETTING_KEYS
import com.shawnrodis.toolbox.data.WriteCoalescer
import com.shawnrodis.toolbox.data.assetNameVersion
import com.shawnrodis.toolbox.data.fingerprintVersion
import com.shawnrodis.toolbox.data.isCriticalStoreKey
import com.shawnrodis.toolbox.data.parseLatestRelease
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * v1.3.22 patch — DataStore write coalescing + arm64 ABI split.
 *
 * Coalescing: a burst of rapid writes (typing, slider steps) lands
 * as one DataStore transaction instead of one per write; the max
 * delay caps how long continuous writing can defer durability;
 * flush() (onStop) writes immediately; a failed write requeues
 * instead of dropping data; critical bookkeeping keys never
 * coalesce. ABI split: arm64 devices prefer the split asset,
 * everyone else (and releases without a split) gets the universal.
 */
class V1322WriteCoalescingTest {

    private class Harness(
        debounceMs: Long = 60,
        maxDelayMs: Long = 5_000,
        failFirstWrites: Int = 0
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val disk = mutableMapOf<String, String?>()
        val writerCalls = AtomicInteger(0)
        val flushedBatches = CopyOnWriteArrayList<Map<String, String?>>()
        val errors = AtomicInteger(0)
        private val failuresLeft = AtomicInteger(failFirstWrites)

        val coalescer = WriteCoalescer(
            scope = scope,
            debounceMs = debounceMs,
            maxDelayMs = maxDelayMs,
            writer = { batch ->
                writerCalls.incrementAndGet()
                if (failuresLeft.getAndDecrement() > 0) {
                    throw IllegalStateException("simulated write failure")
                }
                synchronized(disk) {
                    val old = batch.keys.associateWith { disk[it] }
                    for ((k, v) in batch) {
                        if (v == null) disk.remove(k) else disk[k] = v
                    }
                    old
                }
            },
            onFlushed = { batch, _ -> flushedBatches.add(batch) },
            onError = { errors.incrementAndGet() }
        )

        fun close() = scope.cancel()
    }

    @Test fun twentyRapidWritesSameKeyBecomeOneTransaction() = runBlocking {
        // Wide debounce margin: on a loaded CI runner the 20 enqueues
        // themselves must not stretch past the debounce window.
        val h = Harness(debounceMs = 500, maxDelayMs = 5_000)
        try {
            repeat(20) { h.coalescer.enqueue("toolbox_notes", "draft $it") }
            // Read-your-writes overlay sees the latest before flush.
            assertEquals("draft 19", h.coalescer.pendingFlow.value["toolbox_notes"])
            delay(1_600)
            assertEquals(1, h.writerCalls.get())
            assertEquals("draft 19", h.disk["toolbox_notes"])
            assertTrue(h.coalescer.pendingFlow.value.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test fun twentyRapidWritesAcrossKeysBecomeOneTransaction() = runBlocking {
        val h = Harness(debounceMs = 500, maxDelayMs = 5_000)
        try {
            repeat(20) { h.coalescer.enqueue("key_$it", "v$it") }
            delay(1_600)
            assertEquals(1, h.writerCalls.get())
            assertEquals(20, h.flushedBatches.single().size)
            assertEquals(20, h.disk.size)
        } finally {
            h.close()
        }
    }

    @Test fun flushWritesImmediatelyAndOnlyOnce() = runBlocking {
        val h = Harness(debounceMs = 60_000, maxDelayMs = 60_000)
        try {
            h.coalescer.enqueue("toolbox_notes", "stop-flush")
            h.coalescer.flush()
            assertEquals(1, h.writerCalls.get())
            assertEquals("stop-flush", h.disk["toolbox_notes"])
            h.coalescer.flush()
            delay(150)
            assertEquals(1, h.writerCalls.get())
        } finally {
            h.close()
        }
    }

    @Test fun maxDelayCapsContinuousWriting() = runBlocking {
        // Debounce alone (2 s) would defer while writes keep
        // arriving every 30 ms; the 300 ms max delay forces a flush
        // long before the debounce would.
        val h = Harness(debounceMs = 2_000, maxDelayMs = 300)
        try {
            repeat(12) {
                h.coalescer.enqueue("toolbox_notes", "draft $it")
                delay(30)
            }
            delay(700)
            assertTrue(
                "max delay must flush before the 2 s debounce",
                h.writerCalls.get() >= 1
            )
            h.coalescer.flush()
            assertEquals("draft 11", h.disk["toolbox_notes"])
            assertTrue(
                "expected a capped flush plus at most the final one, " +
                    "was ${h.writerCalls.get()}",
                h.writerCalls.get() in 1..3
            )
        } finally {
            h.close()
        }
    }

    @Test fun removalCoalescesAndDropSupersedes() = runBlocking {
        val h = Harness()
        try {
            h.disk["toolbox_notes"] = "old"
            h.coalescer.enqueue("toolbox_notes", null)
            // A newer authoritative write drops the pending removal.
            h.coalescer.drop(listOf("toolbox_notes"))
            delay(300)
            assertEquals(0, h.writerCalls.get())
            assertEquals("old", h.disk["toolbox_notes"])

            h.coalescer.enqueue("toolbox_notes", null)
            h.coalescer.flush()
            assertEquals(1, h.writerCalls.get())
            assertFalse(h.disk.containsKey("toolbox_notes"))
        } finally {
            h.close()
        }
    }

    @Test fun failedWriteRequeuesAndRetries() = runBlocking {
        val h = Harness(failFirstWrites = 1)
        try {
            h.coalescer.enqueue("toolbox_notes", "keep me")
            delay(800)
            assertEquals(1, h.errors.get())
            assertEquals("keep me", h.disk["toolbox_notes"])
            assertEquals(2, h.writerCalls.get())
        } finally {
            h.close()
        }
    }

    @Test fun criticalKeysNeverCoalesce() {
        assertTrue(isCriticalStoreKey("toolbox_sync_pending"))
        assertTrue(isCriticalStoreKey("toolbox_sync_meta"))
        assertTrue(isCriticalStoreKey("toolbox_sync_url"))
        assertTrue(isCriticalStoreKey("toolbox_sync_token"))
        assertTrue(isCriticalStoreKey("toolbox_sync_fb_refresh"))
        assertTrue(isCriticalStoreKey("toolbox_update_latest_fingerprint"))
        assertFalse(isCriticalStoreKey("toolbox_notes"))
        assertFalse(isCriticalStoreKey("toolbox_ui_scale"))
        assertFalse(isCriticalStoreKey("toolbox_gemini_key_1"))
        // Burst settings coalesce; discrete settings do not.
        assertTrue("toolbox_ui_scale" in COALESCED_SETTING_KEYS)
        assertTrue("toolbox_gemini_key_1" in COALESCED_SETTING_KEYS)
        assertFalse("toolbox_dark" in COALESCED_SETTING_KEYS)
        assertFalse("toolbox_desktop" in COALESCED_SETTING_KEYS)
    }

    // --- arm64 ABI split asset selection ---

    private fun releaseJson(includeSplit: Boolean = true): JSONObject {
        val split = if (includeSplit) """
            {"name":"Toolbox_v1.3.22_arm64-v8a.apk","size":42000000,
             "updated_at":"t2","digest":"sha256:arm",
             "browser_download_url":"https://example.invalid/arm.apk"},
        """ else ""
        return JSONObject(
            """
            {"tag_name":"v1.3.22","html_url":"https://example.invalid/rel",
             "body":"notes","assets":[
              $split
              {"name":"Toolbox_v1.3.22.apk","size":61812723,
               "updated_at":"t1","digest":"sha256:uni",
               "browser_download_url":"https://example.invalid/uni.apk"},
              {"name":"Toolbox_v1.3.22.html","size":625557,
               "updated_at":"t1","digest":"sha256:html",
               "browser_download_url":"https://example.invalid/app.html"}
            ]}
            """.trimIndent()
        )
    }

    @Test fun arm64PrefersSplitAsset() {
        val rel = parseLatestRelease(
            releaseJson(), listOf("arm64-v8a", "armeabi-v7a")
        )!!
        assertEquals("https://example.invalid/arm.apk", rel.apkUrl)
        assertEquals(
            "Toolbox_v1.3.22_arm64-v8a.apk|42000000|t2|sha256:arm",
            rel.apkFingerprint
        )
        assertEquals("sha256:arm", rel.apkDigest)
        assertEquals("https://example.invalid/app.html", rel.htmlUrl)
    }

    @Test fun nonArm64AndMissingSplitFallBackToUniversal() {
        val v7 = parseLatestRelease(releaseJson(), listOf("armeabi-v7a"))!!
        assertEquals("https://example.invalid/uni.apk", v7.apkUrl)

        val noSplit = parseLatestRelease(
            releaseJson(includeSplit = false), listOf("arm64-v8a")
        )!!
        assertEquals("https://example.invalid/uni.apk", noSplit.apkUrl)

        // Default (no ABI info) keeps the old universal behaviour.
        val unknown = parseLatestRelease(releaseJson())!!
        assertEquals("https://example.invalid/uni.apk", unknown.apkUrl)
    }

    @Test fun splitAssetNameStillReadsAsItsVersion() {
        assertEquals("1.3.22", assetNameVersion("Toolbox_v1.3.22_arm64-v8a.apk"))
        assertEquals("1.3.22", assetNameVersion("Toolbox_v1.3.22.apk"))
        assertEquals("1.3.22", assetNameVersion("Toolbox_v1.3.22.html"))
        assertNull(assetNameVersion("other.apk"))
        assertEquals(
            "1.3.22",
            fingerprintVersion("Toolbox_v1.3.22_arm64-v8a.apk|1|t|d")
        )
    }
}
