package com.shawnrodis.toolbox.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Native replacement for the HTML app's localStorage.
 * Keys deliberately keep the original localStorage key names so the mapping
 * web -> native stays 1:1 and auditable.
 */
val Context.toolboxDataStore: DataStore<Preferences> by preferencesDataStore(name = "toolbox_prefs")

/** Settings subset that drives theming and the Settings screen. */
data class AppSettings(
    // Source: setThemeMode() — invalid/absent mode falls back to "black";
    // modes are "light" | "dark" | "black" (toolbox_dark).
    val themeMode: String = "black",
    // Source: toolbox_accent, default accent in CSS is indigo.
    val accent: String = "indigo",
    // Source: toolbox_custom_accent (hex string, only used when accent == "custom").
    val customAccent: String = "#6366f1",
    // Source: toolboxSoundOn() — sound is on unless explicitly turned off.
    val sound: Boolean = true,
    // v1.1.0: toolbox_haptics — haptic feedback is ON unless explicitly
    // turned off ("off"), mirroring toolboxSoundOn(). Synced and
    // cleared by Reset Everything like other settings (v1.3.22 patch).
    val haptics: Boolean = true,
    // API keys: USER-ENTERED ONLY, stored on-device. Never hardcoded.
    val aviationstackKey: String = "",
    val geminiKey1: String = "",
    val geminiKey2: String = "",
    // Parity pass — source getHomeView(): toolbox_home_view, default "iphone",
    // invalid values fall back to "iphone" (setHomeView validation).
    val homeView: String = "iphone",
    // Parity pass — source toolbox_desktop: Desktop Mode on/off. The web app
    // stores the boolean via localStorage.setItem (string "true"/"false").
    val desktopMode: Boolean = false,
    // Parity pass — source toolbox_ui_scale / updateUIScale(): root scale
    // percent, slider range 25..150 step 5, default 100.
    val uiScale: Int = 100,
    // Diagnostics logging toggle (toolbox_diagnostics): on unless
    // explicitly "off", like sound/haptics. The toggle syncs; the log
    // itself is device-local and never synced (see Diagnostics.kt).
    val diagnostics: Boolean = true
)

/** Source resetSettings(): the exact key lists it clears (in order). */
val RESET_KEYS_PRIMARY: List<String> = listOf(
    "toolbox_accent", "toolbox_custom_accent", "toolbox_dark", "toolbox_ui_scale",
    "toolbox_desktop", "toolbox_tools_config", "toolbox_taskbar_pins",
    "toolbox_desktop_icon_pos", "toolbox_desktop_icon_opts", "toolbox_home_view",
    "toolbox_pto_logs", "toolbox_pto_settings", "toolbox_tally_items",
    "toolbox_tally_sound", "toolbox_sound", "toolbox_tracked_times",
    "toolbox_comparison_options", "toolbox_shop_items", "skytrack_mobile_state",
    "pdf_suite_preview_scale", "toolbox_currency_state", "toolbox_time_state",
    "toolbox_uc_state", "toolbox_sbm_state", "toolbox_notes",
    "toolbox_split_state", "toolbox_tip_state", "toolbox_aviationstack_key",
    "toolbox_gemini_key_1", "toolbox_gemini_key_2", "toolbox_diagnostics",
    "toolbox_haptics",
    // Cached exchange rates (Android-only derived cache; reset-only,
    // never synced — toolbox_currency_state above is the user state).
    "toolbox_currency_rates"
    // The diagnostics log itself is an internal file on Android
    // (localStorage key toolbox_diagnostics_log on the web); Reset
    // Everything deletes it via Diagnostics.clearAndSuspend().
)

/** Source resetSettings(): sync state cleared after the wipe is pushed. */
val RESET_KEYS_SYNC: List<String> = listOf(
    "toolbox_sync_url", "toolbox_sync_token", "toolbox_sync_interval",
    "toolbox_sync_meta", "toolbox_sync_pending",
    // Firebase provider choice + sign-in, cleared with the server
    // credentials above so Reset Everything leaves no session behind
    // (v1.3.22 patch; these are still never synced themselves).
    "toolbox_sync_provider", "toolbox_sync_fb_config",
    "toolbox_sync_fb_email", "toolbox_sync_fb_refresh",
    "toolbox_sync_fb_uid"
)

/**
 * v1.1.0: haptics are on unless the stored toolbox_haptics value is
 * exactly "off" (absent = on) — the same rule as the web editions'
 * toolboxHapticsOn() and the sound setting's toolboxSoundOn().
 */
fun hapticsOn(stored: String?): Boolean = stored != "off"

/**
 * v1.1.1 — the source's API-key save semantics (saveAviationstackKey /
 * saveGeminiKeys in the HTML): the value is trimmed, and a blank result
 * REMOVES the key (returns null) rather than storing an empty string.
 * Removal matters for sync: a removed SYNC_KEYS entry pushes as a
 * deletion, so clearing a key on one device clears it on every synced
 * device — an "" update would leave the two editions holding different
 * representations of "no key" (absent vs empty), and an untrimmed key
 * would fail API calls that the web edition's trimmed reads tolerate.
 */
fun normalizeApiKeyValue(raw: String): String? = raw.trim().ifEmpty { null }

/**
 * v1.3.22 patch — write coalescing. Typing in Notes, dragging the
 * UI-scale slider, or editing an API-key field used to run one
 * DataStore transaction (a full file rewrite) per keystroke/step:
 * 20 rapid writes = 20 transactions. Ordinary tool/setting writes
 * now coalesce in [WriteCoalescer]: a burst lands as ONE transaction
 * after a short debounce, and never waits longer than the max delay
 * even if writes keep coming. Reads overlay the pending values, so
 * the UI and sync snapshots see the latest value immediately; only
 * the disk write is deferred. MainActivity flushes on stop, so
 * leaving the app (Home, installer prompt, recents swipe) makes
 * everything durable first.
 *
 * Durability-critical keys never coalesce — they write through
 * immediately, exactly as before: sync config/pending/meta and
 * Firebase session keys (toolbox_sync_*), and updater bookkeeping
 * (toolbox_update_*). Losing a sync-pending mark or an update record
 * to a kill inside the debounce window would corrupt bookkeeping
 * that other state already depends on; losing the last fraction of
 * a second of typing to a force-stop is the bounded trade the
 * debounce makes, and the max delay caps it.
 */
fun isCriticalStoreKey(key: String): Boolean =
    key.startsWith("toolbox_sync_") || key.startsWith("toolbox_update_")

/**
 * Settings written in bursts (slider steps, hex/API-key typing) that
 * coalesce; every other setting is a discrete tap (theme, accent,
 * home view, Desktop Mode, diagnostics) and writes through at once
 * so the toggle feedback is never deferred.
 */
val COALESCED_SETTING_KEYS: Set<String> = setOf(
    "toolbox_ui_scale", "toolbox_custom_accent",
    "toolbox_aviationstack_key", "toolbox_gemini_key_1", "toolbox_gemini_key_2"
)

/**
 * Debounce coalescer for pending string writes (null value = remove).
 *
 * [writer] applies one batch in a single transaction and returns the
 * previous on-disk value per key; [onFlushed] runs after a successful
 * write with (batch, previous values) so change hooks fire only for
 * durable writes. A failed write requeues its batch (newer pending
 * values for the same key win) and retries with backoff — pending
 * data is never silently dropped. [drop] is the one deliberate
 * discard, used when a newer authoritative write (immediate, raw
 * sync-pull, or Reset) supersedes the pending value for a key.
 */
class WriteCoalescer(
    private val scope: CoroutineScope,
    private val debounceMs: Long = 400,
    private val maxDelayMs: Long = 2_500,
    private val writer: suspend (Map<String, String?>) -> Map<String, String?>,
    private val onFlushed: (Map<String, String?>, Map<String, String?>) -> Unit =
        { _, _ -> },
    private val onError: (Exception) -> Unit = {}
) {
    private val mutex = Mutex()
    private val flushMutex = Mutex()
    private val pending = LinkedHashMap<String, String?>()
    private var firstPendingAtMs = 0L
    private var lastEnqueueAtMs = 0L
    private var nextAttemptAtMs = 0L
    private var consecutiveFailures = 0
    private var loopJob: Job? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)

    private val _pendingFlow = MutableStateFlow<Map<String, String?>>(emptyMap())

    /** Latest pending values, for read-your-writes overlays. */
    val pendingFlow: StateFlow<Map<String, String?>> = _pendingFlow

    private fun publishLocked() {
        _pendingFlow.value = LinkedHashMap(pending)
    }

    private fun ensureLoopLocked() {
        if (loopJob?.isActive == true) return
        loopJob = scope.launch {
            while (true) {
                wake.receive()
                while (true) {
                    // Null = nothing pending. A negative wait is NOT
                    // the empty signal: it means the due time already
                    // passed and the batch must flush now.
                    val waitMs: Long? = mutex.withLock {
                        if (pending.isEmpty()) return@withLock null
                        val due = maxOf(
                            nextAttemptAtMs,
                            minOf(
                                lastEnqueueAtMs + debounceMs,
                                firstPendingAtMs + maxDelayMs
                            )
                        )
                        due - System.currentTimeMillis()
                    }
                    if (waitMs == null) break
                    if (waitMs > 0) {
                        // A new enqueue wakes us to recompute the due
                        // time (debounce extends, max delay caps).
                        withTimeoutOrNull(waitMs) { wake.receive() }
                    } else {
                        flush()
                    }
                }
            }
        }
    }

    suspend fun enqueue(key: String, value: String?) {
        mutex.withLock {
            val now = System.currentTimeMillis()
            if (pending.isEmpty()) firstPendingAtMs = now
            pending[key] = value
            lastEnqueueAtMs = now
            publishLocked()
            ensureLoopLocked()
        }
        wake.trySend(Unit)
    }

    /** Discard pending values for [keys] (superseded by a newer write). */
    suspend fun drop(keys: Collection<String>) {
        if (keys.isEmpty()) return
        mutex.withLock {
            var changed = false
            for (k in keys) {
                // Presence check, not remove()'s return: a pending
                // removal also stores null.
                if (k in pending) {
                    pending.remove(k)
                    changed = true
                }
            }
            if (changed) publishLocked()
        }
    }

    /**
     * Write everything pending now, in one transaction. Safe to call
     * concurrently and when empty. On failure the batch is requeued
     * for a backed-off retry and the exception is reported via
     * [onError], never thrown into a caller's save path.
     */
    suspend fun flush() {
        flushMutex.withLock {
            val batch: Map<String, String?>
            mutex.withLock {
                if (pending.isEmpty()) return
                batch = LinkedHashMap(pending)
                pending.clear()
                publishLocked()
            }
            try {
                val old = writer(batch)
                mutex.withLock {
                    consecutiveFailures = 0
                    nextAttemptAtMs = 0L
                }
                onFlushed(batch, old)
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Scope is going away; do not requeue into a dead
                // loop or report it as a write failure.
                throw e
            } catch (e: Exception) {
                mutex.withLock {
                    // Requeue what a newer pending value has not
                    // already superseded; retry with backoff capped
                    // at 30 s so a broken store cannot spin.
                    if (pending.isEmpty()) {
                        firstPendingAtMs = System.currentTimeMillis()
                    }
                    for ((k, v) in batch) if (k !in pending) pending[k] = v
                    consecutiveFailures++
                    val backoff = minOf(
                        30_000L,
                        debounceMs shl minOf(consecutiveFailures, 6)
                    )
                    nextAttemptAtMs = System.currentTimeMillis() + backoff
                    lastEnqueueAtMs = System.currentTimeMillis()
                    publishLocked()
                    ensureLoopLocked()
                }
                wake.trySend(Unit)
                onError(e)
            }
        }
    }

    /** Fire-and-forget flush on the coalescer's own scope (onStop). */
    fun flushAsync() {
        scope.launch { flush() }
    }
}

class AppStore(private val context: Context) {
    private val ds: DataStore<Preferences> get() = context.toolboxDataStore

    // One coalescer per process, shared by every AppStore instance
    // (MainActivity's and the sync worker's): pending values must be
    // visible to reads through any instance, and a flush from one
    // must not race a batch from another. The underlying DataStore
    // is already a per-file singleton; this matches it.
    private val coalescer: WriteCoalescer
        get() = sharedCoalescer(context.applicationContext)

    /**
     * Phase 3 Sync dirty-tracking hook — the native equivalent of the source
     * wrapping localStorage.setItem/removeItem: every write that CHANGES a
     * SYNC_KEYS value reports the key here so SyncManager can mark it pending
     * and schedule a debounced push. Set once by SyncManager at app start.
     * Redundant writes (same value) are ignored, exactly like the source,
     * so init-time restores don't cause push/reload loops. For coalesced
     * writes the hook fires when the batch is durable, not at enqueue:
     * sync never pushes a value a kill could still take back.
     */
    var syncedKeyChangedHook: ((String) -> Unit)?
        get() = sharedHook
        set(value) {
            sharedHook = value
        }

    private fun notifyIfSyncedKeyChanged(key: String, old: String?, new: String?) =
        notifySyncedKeyChanged(sharedHook, key, old, new)

    val settings: Flow<AppSettings> =
        ds.data.combine(coalescer.pendingFlow) { p, pending ->
            // Read-your-writes: a coalesced value still in its
            // debounce window is what the UI (and any snapshot)
            // already sees; the disk catches up at flush.
            fun str(key: String): String? =
                if (key in pending) pending[key] else p[stringPreferencesKey(key)]
            AppSettings(
                themeMode = str("toolbox_dark") ?: "black",
                accent = str("toolbox_accent") ?: "indigo",
                customAccent = str("toolbox_custom_accent") ?: "#6366f1",
                sound = p[booleanPreferencesKey("toolbox_sound")] ?: true,
                haptics = hapticsOn(str("toolbox_haptics")),
                aviationstackKey = str("toolbox_aviationstack_key") ?: "",
                geminiKey1 = str("toolbox_gemini_key_1") ?: "",
                geminiKey2 = str("toolbox_gemini_key_2") ?: "",
                homeView = str("toolbox_home_view")?.takeIf {
                    it == "list" || it == "iphone" || it == "android"
                } ?: "iphone",
                desktopMode = str("toolbox_desktop") == "true",
                uiScale = str("toolbox_ui_scale")?.toIntOrNull()
                    ?.coerceIn(25, 150) ?: 100,
                diagnostics = diagnosticsOn(str(DIAGNOSTICS_KEY))
            )
        }

    /** Immediate durable write (critical keys, discrete settings). */
    private suspend fun writeImmediate(key: String, value: String?, notify: Boolean) {
        // A pending coalesced value for this key is superseded;
        // dropping it stops a later flush resurrecting the older
        // value over this newer one.
        coalescer.drop(listOf(key))
        val k = stringPreferencesKey(key)
        var old: String? = null
        try {
            ds.edit { p ->
                old = p[k]
                if (value == null) p.remove(k) else p[k] = value
            }
        } catch (e: Exception) {
            // Key name/value stay out of the log.
            Diagnostics.log(
                "error",
                "store write failed: " + (e.message ?: e.javaClass.simpleName)
            )
            throw e
        }
        if (notify) notifyIfSyncedKeyChanged(key, old, value)
    }

    suspend fun setSetting(key: String, value: String) {
        if (key in COALESCED_SETTING_KEYS && !isCriticalStoreKey(key)) {
            coalescer.enqueue(key, value)
        } else {
            writeImmediate(key, value, notify = true)
        }
    }

    /**
     * v1.1.1: save an API-key field with the source's semantics —
     * trimmed, and blank removes the key (a sync deletion), via
     * [normalizeApiKeyValue]. Used by the three Settings API-key fields
     * so a key entered or cleared here behaves exactly as in the web
     * edition, including across sync. Typing coalesces (see
     * [COALESCED_SETTING_KEYS]); reads overlay the pending value, so
     * the key is usable in-app at once and durable at flush/onStop.
     */
    suspend fun setApiKey(key: String, raw: String) {
        val v = normalizeApiKeyValue(raw)
        if (v == null) removeStringState(key) else setSetting(key, v)
    }

    suspend fun setSound(value: Boolean) {
        coalescer.drop(listOf("toolbox_sound"))
        ds.edit { it[booleanPreferencesKey("toolbox_sound")] = value }
    }

    /** v1.1.0: persist the haptics toggle as "on"/"off" (web parity). */
    suspend fun setHaptics(value: Boolean) {
        writeImmediate(
            "toolbox_haptics", if (value) "on" else "off", notify = true
        )
    }

    /** Raw persisted state (usually JSON), keyed by the original localStorage key name. */
    fun stringState(key: String, default: String = ""): Flow<String> =
        ds.data.combine(coalescer.pendingFlow) { p, pending ->
            if (key in pending) pending[key] ?: default
            else p[stringPreferencesKey(key)] ?: default
        }

    suspend fun setStringState(key: String, value: String) {
        if (isCriticalStoreKey(key)) {
            writeImmediate(key, value, notify = true)
        } else {
            coalescer.enqueue(key, value)
        }
    }

    /**
     * Raw write that bypasses dirty tracking — the native equivalent of the
     * source's _lsSetItem. Sync pull uses this when applying server values so
     * downloaded state is not immediately re-marked as a local change. The
     * pulled value is authoritative at that moment, so any pending local
     * value for the key is dropped rather than flushed over it later.
     */
    suspend fun setStringStateRaw(key: String, value: String) {
        writeImmediate(key, value, notify = false)
    }

    /**
     * Batch raw write: many keys in ONE DataStore transaction
     * instead of one disk transaction per key (the updater's
     * bookkeeping was ~9 sequential edits per check).
     */
    suspend fun setStringStatesRaw(values: Map<String, String>) {
        if (values.isEmpty()) return
        coalescer.drop(values.keys)
        ds.edit { p ->
            for ((key, value) in values) p[stringPreferencesKey(key)] = value
        }
    }

    /** Raw remove, bypassing dirty tracking (source's _lsRemoveItem). */
    suspend fun removeStringStateRaw(key: String) {
        writeImmediate(key, null, notify = false)
    }

    /** Removes a key. A removal of a SYNC_KEYS entry is a sync deletion. */
    suspend fun removeStringState(key: String) {
        if (isCriticalStoreKey(key)) {
            writeImmediate(key, null, notify = true)
        } else {
            coalescer.enqueue(key, null)
        }
    }

    /**
     * Parity pass — resetSettings(): clears exactly the keys the source
     * clears. toolbox_sound / toolbox_tally_sound live as booleans in the
     * web app's localStorage (strings there); here the sound flag is a
     * boolean pref, so it is removed by its boolean key as well. Removals go
     * through the sync-aware path so a configured sync sees the deletions,
     * exactly like the source's hooked localStorage.removeItem.
     *
     * One transaction for the whole list (was one per key), and any
     * pending coalesced values for cleared keys are dropped first so
     * a later flush cannot resurrect reset data.
     */
    suspend fun clearKeys(keys: List<String>) {
        coalescer.drop(keys + listOf("toolbox_sound", "toolbox_tally_sound"))
        var olds: Map<String, String?> = emptyMap()
        ds.edit { p ->
            olds = keys.associateWith { p[stringPreferencesKey(it)] }
            for (key in keys) p.remove(stringPreferencesKey(key))
            p.remove(booleanPreferencesKey("toolbox_sound"))
            p.remove(stringPreferencesKey("toolbox_tally_sound"))
        }
        Diagnostics.log("info", "store reset: cleared ${keys.size} key(s)")
        for (key in keys) notifyIfSyncedKeyChanged(key, olds[key], null)
    }

    /** One-shot snapshot of the given keys (null = absent), for Sync push. */
    suspend fun snapshot(keys: List<String>): Map<String, String?> {
        val p = ds.data.first()
        val pending = coalescer.pendingFlow.value
        return keys.associateWith { key ->
            if (key in pending) pending[key] else p[stringPreferencesKey(key)]
        }
    }

    /** Make every coalesced write durable now, in one transaction. */
    suspend fun flushPendingWrites() = coalescer.flush()

    /** Flush on the coalescer's scope; MainActivity calls this onStop. */
    fun flushPendingWritesAsync() = coalescer.flushAsync()

    companion object {
        @Volatile
        private var sharedHook: ((String) -> Unit)? = null

        @Volatile
        private var shared: WriteCoalescer? = null

        private fun sharedCoalescer(appContext: Context): WriteCoalescer =
            shared ?: synchronized(this) {
                shared ?: WriteCoalescer(
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                    writer = { batch ->
                        val ds = appContext.toolboxDataStore
                        var olds: Map<String, String?> = emptyMap()
                        ds.edit { p ->
                            olds = batch.keys.associateWith {
                                p[stringPreferencesKey(it)]
                            }
                            for ((key, value) in batch) {
                                val k = stringPreferencesKey(key)
                                if (value == null) p.remove(k) else p[k] = value
                            }
                        }
                        olds
                    },
                    onFlushed = { batch, olds ->
                        Diagnostics.log(
                            "info", "store flush ok: ${batch.size} key(s)"
                        )
                        for ((key, value) in batch) {
                            notifySyncedKeyChanged(sharedHook, key, olds[key], value)
                        }
                    },
                    onError = { e ->
                        // Key names/values stay out of the log; the
                        // batch is requeued and retried with backoff.
                        Diagnostics.log(
                            "error",
                            "store write failed, will retry: " +
                                (e.message ?: e.javaClass.simpleName)
                        )
                    }
                ).also { shared = it }
            }
    }
}

private fun notifySyncedKeyChanged(
    hook: ((String) -> Unit)?,
    key: String,
    old: String?,
    new: String?
) {
    if (key in SYNC_KEYS && old != new) {
        try {
            hook?.invoke(key)
        } catch (e: Exception) {
            // Sync bookkeeping must never break a tool's own save.
        }
    }
}
