package com.shawnrodis.toolbox.data

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.random.Random

/**
 * v1.2.0 — in-app update checker (both editions share the design; the
 * web counterpart lives in web/Toolbox.html's "Toolbox Update Checker"
 * block and uses the same keys and comparison rules).
 *
 * Source of truth for "latest": the public GitHub Releases API of the
 * app's own repo — one unauthenticated GET per check, no identifiers
 * sent beyond the ordinary HTTP request. Checks run automatically on
 * every launch (v1.3.19, per Shawn: every app checks for updates
 * upon opening) and manually any time from Settings → App updates.
 * Auto-check failures are silent; manual failures are reported on
 * the Settings card.
 *
 * v1.3.21 adds same-version patch detection (asset fingerprint
 * name|size|updated_at|digest, dismiss per asset, SHA-256 verified
 * download), matching the desktop apps.
 *
 * v1.3.22 makes updating automatic by default (Shawn, 2026-12-24):
 * check on every fresh opening AND periodically while the app stays
 * open, download + verify in the background, then present the system
 * installer with no in-app button press. Android still asks the user
 * to confirm the install itself — that system prompt is the one step
 * a sideloaded app cannot do silently. Dismissing that prompt (or
 * the Home banner) backs that exact build off instead of nagging;
 * the manual Settings buttons stay and always work. There is no
 * toggle: automatic is simply how it behaves.
 *
 * Bookkeeping is device-local DataStore (the toolbox_update_* keys
 * below) — never in SYNC_KEYS, never touched by Reset Everything,
 * mirroring the toolbox_sync_fb_* pattern.
 */
const val UPDATE_API_URL =
    "https://api.github.com/repos/shawnrodis/toolbox/releases/latest"
const val UPDATE_RELEASES_PAGE_URL =
    "https://github.com/shawnrodis/toolbox/releases/latest"

const val UPDATE_LAST_CHECK_KEY = "toolbox_update_last_check"       // epoch ms of last attempt
const val UPDATE_LATEST_VERSION_KEY = "toolbox_update_latest_version"
const val UPDATE_APK_URL_KEY = "toolbox_update_apk_url"
const val UPDATE_HTML_URL_KEY = "toolbox_update_html_url"
const val UPDATE_RELEASE_URL_KEY = "toolbox_update_release_url"
const val UPDATE_DISMISSED_KEY = "toolbox_update_dismissed"         // version dismissed on Home
const val UPDATE_LATEST_FINGERPRINT_KEY = "toolbox_update_latest_fingerprint"
const val UPDATE_LATEST_DIGEST_KEY = "toolbox_update_latest_digest"
const val UPDATE_INSTALLED_FINGERPRINT_KEY = "toolbox_update_installed_fingerprint"
const val UPDATE_DISMISSED_PATCH_KEY = "toolbox_update_dismissed_patch" // exact asset dismissed
const val UPDATE_PENDING_FINGERPRINT_KEY = "toolbox_update_pending_fingerprint"
const val UPDATE_PENDING_SINCE_KEY = "toolbox_update_pending_since" // package lastUpdateTime before install
const val UPDATE_PROMPT_BACKOFF_FP_KEY = "toolbox_update_prompt_backoff_fp"
const val UPDATE_PROMPT_BACKOFF_UNTIL_KEY = "toolbox_update_prompt_backoff_until"
const val UPDATE_LAST_RESULT_KEY = "toolbox_update_last_result"
const val UPDATE_CHANGELOG_KEY = "toolbox_update_changelog"
const val UPDATE_CHANGELOG_FOR_FP_KEY = "toolbox_update_changelog_for_fp"
const val UPDATE_CHANGELOG_SHOWN_FP_KEY = "toolbox_update_changelog_shown_fp"
const val UPDATE_DELTA_MANIFEST_URL_KEY = "toolbox_update_delta_manifest_url"
const val UPDATE_DELTA_ASSET_URLS_KEY = "toolbox_update_delta_asset_urls"
const val UPDATE_APK_ASSET_NAME_KEY = "toolbox_update_apk_asset_name"
const val UPDATE_FIRST_LAUNCH_FP_KEY = "toolbox_update_first_launch_fp"
const val UPDATE_FIRST_LAUNCH_ATTEMPTS_KEY = "toolbox_update_first_launch_attempts"

/**
 * Numeric parts of a version string: a leading "v"/"V" is stripped,
 * any pre-release/build suffix ("-beta", "+5") is dropped, and each
 * dot-separated part is parsed as an int (non-numeric → 0), so
 * "v1.10.0" → [1, 10, 0] and "1.2" → [1, 2]. Never throws.
 */
fun versionParts(version: String): List<Int> {
    var v = version.trim()
    if (v.startsWith("v") || v.startsWith("V")) v = v.substring(1)
    v = v.split('-', '+').firstOrNull()?.trim().orEmpty()
    if (v.isEmpty()) return listOf(0)
    return v.split('.').map { it.trim().toIntOrNull() ?: 0 }
}

/** -1 / 0 / 1 as [a] is older than / equal to / newer than [b]. Missing parts count as 0. */
fun compareVersions(a: String, b: String): Int {
    val pa = versionParts(a)
    val pb = versionParts(b)
    for (i in 0 until maxOf(pa.size, pb.size)) {
        val x = pa.getOrElse(i) { 0 }
        val y = pb.getOrElse(i) { 0 }
        if (x != y) return if (x < y) -1 else 1
    }
    return 0
}

fun isUpdateAvailable(current: String, latest: String?): Boolean =
    !latest.isNullOrBlank() && compareVersions(latest, current) > 0

/** Home banner shows only for an undismissed, actually-newer version. */
fun updateBannerVisible(current: String, latest: String?, dismissed: String?): Boolean =
    isUpdateAvailable(current, latest) && dismissed?.trim() != latest?.trim()

/**
 * v1.3.21 patch detection, matching the desktop apps: a release asset's
 * fingerprint is name|size|updated_at|digest. Same version + a latest
 * fingerprint different from the installed one = a patched build was
 * re-uploaded under the same version.
 */
fun assetFingerprint(name: String, size: Long, updatedAt: String, digest: String): String =
    "$name|$size|$updatedAt|$digest"

/**
 * Version embedded in a Toolbox_vX.Y.Z[.html|_arm64-v8a.apk|.apk]
 * asset name, or null. The arm64 split suffix (v1.3.22 patch) is
 * not part of the version, so a split fingerprint still reads as
 * its release version for patch detection.
 */
fun assetNameVersion(name: String): String? =
    Regex("^Toolbox_v(.+?)(?:_arm64-v8a)?\\.(?:apk|html)$")
        .matchEntire(name.trim())?.groupValues?.get(1)

/** The universal APK asset name for a version — exact match. */
fun universalApkAssetName(version: String): String = "Toolbox_v$version.apk"

/**
 * Per-ABI asset (arm64 split, v1.3.22 patch); the universal asset
 * stays published so older updaters that only know the universal
 * name still update normally.
 */
fun abiApkAssetName(version: String, abi: String): String =
    "Toolbox_v${version}_$abi.apk"

/** Version embedded in a fingerprint's asset name, or null. */
fun fingerprintVersion(fingerprint: String?): String? =
    fingerprint?.substringBefore('|')?.let { assetNameVersion(it) }

/**
 * True when offering [latestFingerprint] over the installed build
 * would be an ABI split -> universal downgrade: the arm64 split is
 * versionCode base+1 and the universal is base (see build.gradle),
 * so a SAME-version universal asset can never install over a split
 * install — Android refuses it as a downgrade. That happens when a
 * same-version re-upload drops the split asset (the updater then
 * falls back to the universal name); without this guard the patch
 * looks perpetually available and the automatic flow re-downloads
 * and re-presents a build Android will always refuse. A newer
 * release's universal has a higher base and installs fine.
 */
fun splitToUniversalDowngrade(
    current: String,
    latest: String?,
    installedFingerprint: String?,
    latestFingerprint: String?
): Boolean {
    if (latest.isNullOrBlank() || compareVersions(latest, current) != 0) return false
    val installedName = installedFingerprint?.substringBefore('|') ?: return false
    val latestName = latestFingerprint?.substringBefore('|') ?: return false
    return installedName.endsWith("_arm64-v8a.apk") &&
        latestName.endsWith(".apk") && !latestName.endsWith("_arm64-v8a.apk")
}

/**
 * True when a downloaded archive's versionCode is lower than the
 * installed build's (Android will refuse it as a downgrade), or
 * unreadable (fail closed). The post-download belt to
 * [splitToUniversalDowngrade]'s pre-download guard: it also covers
 * a future release whose versionCode scheme breaks the base+offset
 * assumption, and the manual reinstall path.
 */
fun isVersionCodeDowngrade(archiveVersionCode: Long, installedVersionCode: Long): Boolean =
    archiveVersionCode <= 0 || archiveVersionCode < installedVersionCode

/**
 * True when the latest release is the SAME version as installed but its
 * asset fingerprint differs from the installed build's, and that exact
 * asset was not dismissed. An installed fingerprint from another version
 * (manual install of a newer release) is not a patch signal.
 */
fun patchAvailable(
    current: String,
    latest: String?,
    installedFingerprint: String?,
    latestFingerprint: String?,
    dismissedPatch: String?
): Boolean =
    !latest.isNullOrBlank() &&
        compareVersions(latest, current) == 0 &&
        !installedFingerprint.isNullOrBlank() &&
        fingerprintVersion(installedFingerprint)?.let { compareVersions(it, current) == 0 } == true &&
        !latestFingerprint.isNullOrBlank() &&
        latestFingerprint != installedFingerprint &&
        latestFingerprint != dismissedPatch &&
        // A same-version universal asset over a split install is a
        // versionCode downgrade Android refuses; never offer it.
        !splitToUniversalDowngrade(
            current, latest, installedFingerprint, latestFingerprint
        )

/** Home banner: an undismissed newer version, or an undismissed patch. */
fun updateBannerVisible(
    current: String,
    latest: String?,
    dismissed: String?,
    installedFingerprint: String?,
    latestFingerprint: String?,
    dismissedPatch: String?
): Boolean =
    updateBannerVisible(current, latest, dismissed) ||
        patchAvailable(current, latest, installedFingerprint, latestFingerprint, dismissedPatch)

/** Persisted delta asset name -> URL map (JSON object); empty on junk. */
fun parseDeltaAssetUrls(json: String?): Map<String, String> = try {
    if (json.isNullOrBlank()) emptyMap() else {
        val obj = JSONObject(json)
        obj.keys().asSequence().associateWith { obj.optString(it) }
            .filterValues { it.isNotEmpty() }
    }
} catch (e: Exception) {
    emptyMap()
}

/** Lowercase hex SHA-256 of [bytes]. */
fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

/**
 * Verified download, fail-closed (matching the web edition and
 * MasteringReality): GitHub must report a "sha256:<64 hex>" digest
 * for the asset and the downloaded bytes must match it. No digest
 * (or a malformed/other-algorithm one) means nothing trustworthy
 * to verify against, so the install is refused and the current
 * version keeps running.
 */
fun digestMatches(expectedDigest: String?, actualSha256Hex: String): Boolean {
    val expected = expectedDigest?.trim()?.lowercase().orEmpty()
        .removePrefix("sha256:")
    if (expected.length != 64 ||
        expected.any { it !in '0'..'9' && it !in 'a'..'f' }
    ) return false
    return expected == actualSha256Hex.lowercase()
}

// ------------------------------------------------------ v1.3.22 auto-update

/** Periodic re-check cadence while the app stays open: about every 4 hours. */
const val UPDATE_AUTO_INTERVAL_MS = 4L * 60 * 60 * 1000

/** Random spread added to each periodic delay so checks don't align. */
const val UPDATE_AUTO_JITTER_MS = 30L * 60 * 1000

/** After a failed check, retry sooner, doubling up to the normal cadence. */
const val UPDATE_AUTO_FAILURE_BASE_MS = 30L * 60 * 1000

/** While an update waits on network/battery conditions, re-test them this often. */
const val UPDATE_AUTO_DEFERRED_RETRY_MS = 30L * 60 * 1000

/** Dismissing the system install prompt quiets that exact build for a day. */
const val UPDATE_PROMPT_BACKOFF_MS = 24L * 60 * 60 * 1000

/**
 * Warm-resume recheck threshold: returning to a process that stayed
 * alive in the background rechecks when the last check is older
 * than this, instead of waiting out the periodic delay (whose
 * timer freezes while the process is cached, so a phone that kept
 * Toolbox warm for a day would otherwise resume on a day-old check
 * and only recheck hours later).
 */
const val UPDATE_WARM_RESUME_RECHECK_MS = 60L * 60 * 1000

/**
 * True when a warm resume should recheck now: no check has ever run
 * ([lastCheckAtMs] <= 0 — the fresh-opening check covers that case
 * and the duplicate-check guard collapses the overlap), or the last
 * check is at least [UPDATE_WARM_RESUME_RECHECK_MS] old. A clock
 * that moved backwards is never due.
 */
fun updatingBannerText(
    downloading: Boolean, latestVersion: String?,
    downloadPercent: Int, autoStatus: String?
): String? = when {
    downloading -> "Updating to v${latestVersion ?: ""} — downloading" +
        if (downloadPercent >= 0) " $downloadPercent%" else "…"
    autoStatus != null -> autoStatus
    else -> null
}

fun warmResumeRecheckDue(lastCheckAtMs: Long, nowMs: Long): Boolean =
    lastCheckAtMs <= 0 || nowMs - lastCheckAtMs >= UPDATE_WARM_RESUME_RECHECK_MS

/**
 * Delay before the next automatic check. Success: the ~4-hour cadence
 * plus jitter. Failure: 30 min doubling per consecutive failure,
 * capped at the cadence, plus jitter. [jitterFraction] is 0.0..1.0
 * (injected so tests are deterministic).
 */
fun updateCheckDelayMs(consecutiveFailures: Int, jitterFraction: Double): Long {
    val jitter = (UPDATE_AUTO_JITTER_MS * jitterFraction.coerceIn(0.0, 1.0)).toLong()
    if (consecutiveFailures <= 0) return UPDATE_AUTO_INTERVAL_MS + jitter
    var backoff = UPDATE_AUTO_FAILURE_BASE_MS
    repeat(consecutiveFailures - 1) {
        backoff = minOf(UPDATE_AUTO_INTERVAL_MS, backoff * 2)
    }
    return minOf(UPDATE_AUTO_INTERVAL_MS, backoff) + jitter
}

/**
 * True when the automatic flow should fetch and present this build:
 * a newer version that wasn't banner-dismissed, or an undismissed
 * same-version patch — and not inside the post-dismissal backoff for
 * that exact asset. A different (newer/re-uploaded) asset is never
 * held back by an older asset's backoff or dismissal.
 */
fun autoUpdateWanted(
    current: String,
    latest: String?,
    dismissedVersion: String?,
    installedFingerprint: String?,
    latestFingerprint: String?,
    dismissedPatch: String?,
    backoffFingerprint: String?,
    backoffUntilMs: Long,
    nowMs: Long
): Boolean {
    // An exact asset recorded as dismissed is never auto-fetched
    // again, newer version or patch: the post-download downgrade
    // guard records refused assets this way so they cannot loop.
    // (The banner/manual buttons are unaffected; a re-uploaded
    // asset is a different fingerprint and is offered normally.)
    if (!latestFingerprint.isNullOrBlank() &&
        latestFingerprint == dismissedPatch
    ) return false
    val wanted = updateBannerVisible(
        current, latest, dismissedVersion,
        installedFingerprint, latestFingerprint, dismissedPatch
    )
    if (!wanted) return false
    if (!latestFingerprint.isNullOrBlank() &&
        latestFingerprint == backoffFingerprint && nowMs < backoffUntilMs
    ) return false
    return true
}

/**
 * Why an automatic download should wait, or null to go ahead. The APK
 * is tens of MB, so metered connections, Data Saver, Battery Saver,
 * and a nearly-empty unplugged battery all defer it; the check itself
 * (one small request) still runs. [batteryPercent] < 0 means unknown
 * and never defers. Manual downloads ignore this entirely.
 */
fun autoDownloadDeferredReason(
    metered: Boolean,
    dataSaver: Boolean,
    batterySaver: Boolean,
    batteryPercent: Int,
    charging: Boolean
): String? = when {
    dataSaver -> "waiting for Data Saver to turn off"
    metered -> "waiting for an unmetered connection (Wi-Fi)"
    batterySaver -> "waiting for Battery Saver to turn off"
    batteryPercent in 0..15 && !charging -> "waiting for the battery to charge"
    else -> null
}

/**
 * Short plain-text excerpt of a release body for the after-update
 * note: markdown headings/links/emphasis stripped, whitespace
 * collapsed, capped. Never throws.
 */
fun changelogExcerpt(body: String?, maxChars: Int = 400): String {
    var out = body.orEmpty()
    out = out.replace(Regex("!\\[[^\\]]*\\]\\([^)]*\\)"), "")
    out = out.replace(Regex("\\[([^\\]]+)\\]\\([^)]*\\)"), "$1")
    out = out.replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
    out = out.replace(Regex("[*_`>]+"), "")
    out = out.replace(Regex("\\s+"), " ").trim()
    return if (out.length > maxChars) out.substring(0, maxChars).trim() + "\u2026" else out
}

/** The pieces of a GitHub release the updater needs. */
data class LatestRelease(
    val version: String,          // tag_name without the leading "v"
    val apkUrl: String?,
    val htmlUrl: String?,
    val releasePageUrl: String?,
    val apkFingerprint: String? = null, // name|size|updated_at|digest of the APK asset
    val apkDigest: String? = null,       // GitHub "sha256:<hex>" digest, when reported
    val changelog: String = "",          // plain-text excerpt of the release body
    val apkAssetName: String? = null,    // exact APK asset picked above
    // Delta updates (patched 2026-12-31): the release's
    // delta-manifest.json URL and every .bsdiff asset's verbatim
    // download URL by exact name. URLs are never constructed.
    val deltaManifestUrl: String? = null,
    val deltaAssetUrls: Map<String, String> = emptyMap()
)

/**
 * Parses a GitHub "latest release" response. Assets are picked by
 * exact NAME for the release's own version — an asset for any other
 * version is never picked, wherever it sits in the list — and their
 * browser_download_url is used verbatim: the download URL pattern is
 * never constructed locally. Returns null when there is no usable tag.
 *
 * On arm64 devices the arm64 split asset
 * (Toolbox_v<version>_arm64-v8a.apk, ~20 MB smaller: no armeabi-v7a
 * ONNX Runtime) is preferred; everyone else, and any release
 * without a split, gets the universal Toolbox_v<version>.apk.
 */
fun parseLatestRelease(
    json: JSONObject,
    supportedAbis: List<String> = emptyList()
): LatestRelease? {
    val tag = json.optString("tag_name").trim()
    if (tag.isEmpty()) return null
    val version = tag.removePrefix("v").removePrefix("V")
    val wantedApkNames = buildList {
        if ("arm64-v8a" in supportedAbis) add(abiApkAssetName(version, "arm64-v8a"))
        add(universalApkAssetName(version))
    }
    var apk: String? = null
    var html: String? = null
    var apkFingerprint: String? = null
    var apkDigest: String? = null
    var apkAssetName: String? = null
    var deltaManifestUrl: String? = null
    val deltaAssetUrls = mutableMapOf<String, String>()
    val assets = json.optJSONArray("assets")
    if (assets != null) {
        for (want in wantedApkNames) {
            var found = false
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                if (a.optString("name") != want) continue
                val url = a.optString("browser_download_url")
                if (url.isEmpty()) continue
                apk = url
                apkAssetName = want
                apkDigest = a.optString("digest").ifEmpty { null }
                apkFingerprint = assetFingerprint(
                    name = want,
                    size = a.optLong("size", 0L),
                    updatedAt = a.optString("updated_at"),
                    digest = a.optString("digest")
                )
                found = true
                break
            }
            if (found) break
        }
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val url = a.optString("browser_download_url")
            if (url.isEmpty()) continue
            val name = a.optString("name")
            if (html == null && name == "Toolbox_v$version.html") {
                html = url
            }
            if (name == "delta-manifest.json") deltaManifestUrl = url
            if (name.endsWith(".bsdiff")) deltaAssetUrls[name] = url
        }
    }
    return LatestRelease(
        version = version,
        apkUrl = apk,
        htmlUrl = html,
        releasePageUrl = json.optString("html_url").ifEmpty { null },
        apkFingerprint = apkFingerprint,
        apkDigest = apkDigest,
        changelog = changelogExcerpt(json.optString("body")),
        apkAssetName = apkAssetName,
        deltaManifestUrl = deltaManifestUrl,
        deltaAssetUrls = deltaAssetUrls
    )
}

/** UI state shared by the Home banner and the Settings App-updates card. */
data class UpdateUiState(
    val checking: Boolean = false,
    val latestVersion: String? = null,
    val apkUrl: String? = null,
    val htmlUrl: String? = null,
    val releasePageUrl: String? = null,
    val apkFingerprint: String? = null,
    val apkDigest: String? = null,
    val installedFingerprint: String? = null,
    val dismissedPatch: String? = null,
    val error: String? = null,           // manual-check failures only
    val downloading: Boolean = false,
    val downloadPercent: Int = -1,       // -1 = indeterminate
    val downloadError: String? = null,
    val readyFile: File? = null,
    val note: String? = null,           // reinstall progress note
    val dismissedVersion: String? = null,
    val autoStatus: String? = null,     // automatic flow: deferred/backed-off reason
    val lastCheckAtMs: Long = 0L,
    val lastCheckResult: String? = null,
    val changelogNote: String? = null,  // dismissible after-update note
    val apkAssetName: String? = null,
    val deltaManifestUrl: String? = null,
    val deltaAssetUrls: Map<String, String> = emptyMap()
)

class UpdateManager private constructor(
    private val appContext: Context,
    private val store: AppStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(UpdateUiState())
    val state: StateFlow<UpdateUiState> = _state

    @Volatile
    private var hydrated = false

    // v1.3.22 automatic flow bookkeeping (process-local; the durable
    // dismissal/backoff records live in the store).
    @Volatile private var autoStarted = false
    @Volatile private var foreground = false
    @Volatile private var promptAwaitingReturn = false
    @Volatile private var promptWasCovered = false
    @Volatile private var promptFingerprint: String? = null
    @Volatile private var promptPackageSince = 0L
    @Volatile private var downloadedFingerprint: String? = null
    @Volatile private var memoryBackoffFp: String? = null
    @Volatile private var memoryBackoffUntil = 0L
    @Volatile private var lastAutoAttemptFp: String? = null
    @Volatile private var lastAutoAttemptAt = 0L
    @Volatile private var rollbackFile: File? = null
    // Last completed check (any kind), for collapsing duplicate
    // automatic checks that race on a fresh opening / warm resume.
    @Volatile private var lastCheckFinishedAtMs = 0L
    @Volatile private var lastCheckOk = false
    // Device-vs-GitHub clock skew from the last check's Date header.
    @Volatile private var lastClockSkewMs: Long? = null
    private val checkClaimLock = Any()

    /** Set by MainActivity: true while the app is fullscreen. The
     *  automatic install prompt waits for a non-fullscreen moment. */
    @Volatile var fullscreenProvider: () -> Boolean = { false }
    private val downloadMutex = Mutex()

    fun currentVersion(): String = try {
        @Suppress("DEPRECATION")
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName ?: ""
    } catch (e: Exception) {
        ""
    }

    private fun currentVersionCode(): Long = try {
        @Suppress("DEPRECATION")
        appContext.packageManager
            .getPackageInfo(appContext.packageName, 0).versionCode.toLong()
    } catch (e: Exception) {
        -1L
    }

    private fun packageLastUpdateTime(): Long = try {
        @Suppress("DEPRECATION")
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).lastUpdateTime
    } catch (e: Exception) {
        0L
    }

    /** Loads the persisted last-known release info once (instant UI). */
    private suspend fun hydrate() {
        if (hydrated) return
        val snap = store.snapshot(
            listOf(
                UPDATE_LATEST_VERSION_KEY, UPDATE_APK_URL_KEY,
                UPDATE_HTML_URL_KEY, UPDATE_RELEASE_URL_KEY,
                UPDATE_LATEST_FINGERPRINT_KEY, UPDATE_LATEST_DIGEST_KEY,
                UPDATE_INSTALLED_FINGERPRINT_KEY, UPDATE_DISMISSED_PATCH_KEY,
                UPDATE_PENDING_FINGERPRINT_KEY, UPDATE_PENDING_SINCE_KEY,
                UPDATE_DISMISSED_KEY, UPDATE_LAST_CHECK_KEY,
                UPDATE_DELTA_MANIFEST_URL_KEY, UPDATE_DELTA_ASSET_URLS_KEY,
                UPDATE_APK_ASSET_NAME_KEY,
                UPDATE_LAST_RESULT_KEY, UPDATE_CHANGELOG_KEY,
                UPDATE_CHANGELOG_FOR_FP_KEY, UPDATE_CHANGELOG_SHOWN_FP_KEY
            )
        )
        // A verified download was handed to the system installer before
        // the last restart. Android gives no install result back, so the
        // package's lastUpdateTime is the witness: if it moved and the
        // running version is the pending asset's version, that exact
        // asset landed and becomes the installed fingerprint. If it did
        // not move, the install was cancelled and the patch stays on
        // offer.
        var installed = snap[UPDATE_INSTALLED_FINGERPRINT_KEY]?.ifEmpty { null }
        var dismissedPatch = snap[UPDATE_DISMISSED_PATCH_KEY]?.ifEmpty { null }
        val pending = snap[UPDATE_PENDING_FINGERPRINT_KEY]?.ifEmpty { null }
        val pendingSince = snap[UPDATE_PENDING_SINCE_KEY]?.toLongOrNull() ?: 0L
        var justInstalledFp: String? = null
        if (pending != null && packageLastUpdateTime() != pendingSince &&
            fingerprintVersion(pending)?.let { compareVersions(it, currentVersion()) == 0 } == true
        ) {
            installed = pending
            justInstalledFp = pending
            if (dismissedPatch == pending) dismissedPatch = null
            // One batched transaction for all promotion bookkeeping.
            // (First-launch crash watch armed here; startAutoUpdate
            // counts crashes until one launch stays healthy.)
            store.setStringStatesRaw(
                mapOf(
                    UPDATE_INSTALLED_FINGERPRINT_KEY to pending,
                    UPDATE_DISMISSED_PATCH_KEY to (dismissedPatch ?: ""),
                    UPDATE_PENDING_FINGERPRINT_KEY to "",
                    UPDATE_PENDING_SINCE_KEY to "",
                    UPDATE_FIRST_LAUNCH_FP_KEY to pending,
                    UPDATE_FIRST_LAUNCH_ATTEMPTS_KEY to "0"
                )
            )
            Diagnostics.log(
                "info",
                "auto-update installed (landed): Toolbox v${currentVersion()} " +
                    "fp=${shortFingerprint(pending)}"
            )
        }
        // Dismissible after-update note: shown once for the build
        // that just landed (changelog stored by the previous copy's
        // check), until dismissed.
        val changelogFor = snap[UPDATE_CHANGELOG_FOR_FP_KEY]?.ifEmpty { null }
        val changelogShown = snap[UPDATE_CHANGELOG_SHOWN_FP_KEY]?.ifEmpty { null }
        val changelogNote = if (justInstalledFp != null &&
            changelogFor == justInstalledFp && changelogShown != justInstalledFp
        ) {
            val body = snap[UPDATE_CHANGELOG_KEY]?.ifEmpty { null }
            if (body != null) "Updated to Toolbox v${currentVersion()} — $body"
            else "Updated to Toolbox v${currentVersion()}"
        } else null
        _state.update {
            it.copy(
                latestVersion = snap[UPDATE_LATEST_VERSION_KEY]?.ifEmpty { null },
                apkUrl = snap[UPDATE_APK_URL_KEY]?.ifEmpty { null },
                htmlUrl = snap[UPDATE_HTML_URL_KEY]?.ifEmpty { null },
                releasePageUrl = snap[UPDATE_RELEASE_URL_KEY]?.ifEmpty { null },
                apkFingerprint = snap[UPDATE_LATEST_FINGERPRINT_KEY]?.ifEmpty { null },
                apkDigest = snap[UPDATE_LATEST_DIGEST_KEY]?.ifEmpty { null },
                installedFingerprint = installed,
                dismissedPatch = dismissedPatch,
                dismissedVersion = snap[UPDATE_DISMISSED_KEY]?.ifEmpty { null },
                lastCheckAtMs = snap[UPDATE_LAST_CHECK_KEY]?.toLongOrNull() ?: 0L,
                lastCheckResult = snap[UPDATE_LAST_RESULT_KEY]?.ifEmpty { null },
                changelogNote = changelogNote,
                apkAssetName = snap[UPDATE_APK_ASSET_NAME_KEY]?.ifEmpty { null },
                deltaManifestUrl = snap[UPDATE_DELTA_MANIFEST_URL_KEY]?.ifEmpty { null },
                deltaAssetUrls = parseDeltaAssetUrls(
                    snap[UPDATE_DELTA_ASSET_URLS_KEY]
                )
            )
        }
        hydrated = true
    }

    /**
     * Automatic updating (v1.3.22, the default — no toggle): check
     * immediately on every fresh opening, then keep checking about
     * every 4 hours (jittered, backing off after failures) for as
     * long as the process stays open. A wanted build is downloaded
     * and verified in the background and handed to the system
     * installer with no button press; Android's own confirm prompt
     * is the only manual step. Idempotent per process.
     */
    fun startAutoUpdate() {
        if (autoStarted) return
        autoStarted = true
        scope.launch {
            runCatching {
                hydrate()
                firstLaunchWatch()
                var failures = 0
                var nextCheckAt = 0L
                while (true) {
                    val now = System.currentTimeMillis()
                    if (now >= nextCheckAt) {
                        val ok = check(manual = false)
                        failures = if (ok) 0 else failures + 1
                        nextCheckAt = System.currentTimeMillis() +
                            updateCheckDelayMs(failures, Random.nextDouble())
                    }
                    val deferred = maybeAutoInstall()
                    // An update waiting on Wi-Fi/battery re-tests its
                    // conditions every 30 min without re-asking GitHub;
                    // otherwise sleep until the next periodic check.
                    // Either way this is one sleeping coroutine — no
                    // polling, no wake locks.
                    val sleepMs = if (deferred) {
                        minOf(
                            UPDATE_AUTO_DEFERRED_RETRY_MS,
                            (nextCheckAt - System.currentTimeMillis()).coerceAtLeast(60_000L)
                        )
                    } else {
                        (nextCheckAt - System.currentTimeMillis()).coerceAtLeast(60_000L)
                    }
                    delay(sleepMs)
                }
            }
        }
    }

    /** Back-compat name: the launch check is now the automatic loop. */
    fun autoCheck() = startAutoUpdate()

    /** Dismisses the after-update changelog note for this build. */
    fun dismissChangelog() {
        val fp = _state.value.installedFingerprint
        _state.update { it.copy(changelogNote = null) }
        if (!fp.isNullOrBlank()) {
            scope.launch {
                store.setStringStateRaw(UPDATE_CHANGELOG_SHOWN_FP_KEY, fp)
            }
        }
    }

    /** Manual check from Settings: reports errors, then the automatic
     *  flow takes it from there if a build is wanted. */
    fun checkNow() {
        scope.launch {
            hydrate()
            if (check(manual = true)) maybeAutoInstall()
        }
    }

    /**
     * First-launch crash watch / rollback (as far as Android
     * allows). Before an install, the running build's APK is stashed
     * (see stashPreviousApk). If the new build crash-loops on its
     * first launches (two uncaught crashes before one launch stays
     * healthy ~15 seconds; closing the app quickly never counts):
     * a same-versionCode previous build (a patched build) is
     * re-presented to the installer automatically; an older
     * versionCode cannot be installed over a newer one by Android
     * at all, so that limit is logged and surfaced plainly instead
     * of wiping data to force it. A healthy first launch clears the
     * watch and the stash.
     */
    private suspend fun firstLaunchWatch() {
        val snap = store.snapshot(
            listOf(UPDATE_FIRST_LAUNCH_FP_KEY, UPDATE_FIRST_LAUNCH_ATTEMPTS_KEY)
        )
        val watchFp = snap[UPDATE_FIRST_LAUNCH_FP_KEY]?.ifEmpty { null } ?: return
        val crashed = Diagnostics.consumeCrashMarker(appContext)
        val attempts = (snap[UPDATE_FIRST_LAUNCH_ATTEMPTS_KEY]?.toIntOrNull() ?: 0) +
            if (crashed) 1 else 0
        store.setStringStateRaw(UPDATE_FIRST_LAUNCH_ATTEMPTS_KEY, attempts.toString())
        if (attempts >= 2) {
            Diagnostics.log(
                "error",
                "auto-update: Toolbox v${currentVersion()} crashed on " +
                    "$attempts first launches; rolling back if Android allows"
            )
            store.setStringStateRaw(UPDATE_FIRST_LAUNCH_FP_KEY, "")
            store.setStringStateRaw(UPDATE_FIRST_LAUNCH_ATTEMPTS_KEY, "")
            val prev = File(File(appContext.filesDir, "updates"), "previous.apk")
            val prevCode = archiveVersionCode(prev)
            val currentCode = archiveVersionCode(
                File(appContext.applicationInfo.sourceDir)
            )
            when {
                prev.exists() && prevCode > 0 && prevCode == currentCode -> {
                    rollbackFile = prev
                    _state.update {
                        it.copy(
                            autoStatus = "This build keeps crashing on launch — " +
                                "rolling back to the previous build"
                        )
                    }
                    if (foreground) presentRollback()
                }
                prev.exists() && prevCode > 0 && prevCode < currentCode -> {
                    // Platform limit, stated plainly: no silent or
                    // in-place downgrade exists for sideloaded apps.
                    _state.update {
                        it.copy(
                            autoStatus = "This build keeps crashing on launch. " +
                                "Android will not install the previous, older " +
                                "build over it, so it cannot roll back " +
                                "automatically; your data is untouched. " +
                                "See Settings > Diagnostics."
                        )
                    }
                }
                else -> {
                    _state.update {
                        it.copy(
                            autoStatus = "This build keeps crashing on launch " +
                                "and no previous build was stashed to roll " +
                                "back to. See Settings > Diagnostics."
                        )
                    }
                }
            }
            return
        }
        // Healthy = still alive after 15 seconds: clear watch + stash.
        scope.launch {
            delay(15_000)
            val still = store.snapshot(listOf(UPDATE_FIRST_LAUNCH_FP_KEY))
            if (still[UPDATE_FIRST_LAUNCH_FP_KEY] == watchFp) {
                store.setStringStateRaw(UPDATE_FIRST_LAUNCH_FP_KEY, "")
                store.setStringStateRaw(UPDATE_FIRST_LAUNCH_ATTEMPTS_KEY, "")
                File(File(appContext.filesDir, "updates"), "previous.apk").delete()
                Diagnostics.log(
                    "info",
                    "auto-update: first launch of v${currentVersion()} healthy"
                )
            }
        }
    }

    private fun archiveVersionCode(file: File): Long = try {
        @Suppress("DEPRECATION")
        appContext.packageManager
            .getPackageArchiveInfo(file.absolutePath, 0)?.versionCode?.toLong() ?: -1L
    } catch (e: Exception) {
        -1L
    }

    /** Presents the stashed previous build (same versionCode only). */
    private fun presentRollback() {
        val file = rollbackFile ?: return
        if (!foreground) return
        try {
            appContext.startActivity(installIntent(file))
            noteInstallerPresented()
            rollbackFile = null
            Diagnostics.log("info", "auto-update: rollback installer presented")
        } catch (e: Exception) {
            Diagnostics.log("error", "auto-update: rollback installer failed [${e.javaClass.simpleName}]: ${e.message}")
        }
    }

    /**
     * One automatic pass over the last known release: if a build is
     * wanted (newer, or an undismissed patch, outside any dismissal
     * backoff) and conditions allow, download + verify it and present
     * the system installer. Returns true when a wanted build is being
     * deferred by network/battery conditions (retry soon, no network
     * check needed). Dismissals and backoff are re-read from the
     * store every pass, so a banner dismissal takes effect at once.
     */
    private suspend fun maybeAutoInstall(): Boolean {
        val st = _state.value
        if (st.latestVersion.isNullOrBlank() || st.apkUrl.isNullOrBlank()) return false
        val snap = store.snapshot(
            listOf(
                UPDATE_DISMISSED_KEY, UPDATE_DISMISSED_PATCH_KEY,
                UPDATE_PROMPT_BACKOFF_FP_KEY, UPDATE_PROMPT_BACKOFF_UNTIL_KEY
            )
        )
        val dismissedVersion = snap[UPDATE_DISMISSED_KEY]?.ifEmpty { null }
        val dismissedPatch = snap[UPDATE_DISMISSED_PATCH_KEY]?.ifEmpty { null }
        _state.update {
            it.copy(dismissedVersion = dismissedVersion, dismissedPatch = dismissedPatch)
        }
        val wanted = autoUpdateWanted(
            current = currentVersion(),
            latest = st.latestVersion,
            dismissedVersion = dismissedVersion,
            installedFingerprint = st.installedFingerprint,
            latestFingerprint = st.apkFingerprint,
            dismissedPatch = dismissedPatch,
            backoffFingerprint = memoryBackoffFp
                ?: snap[UPDATE_PROMPT_BACKOFF_FP_KEY]?.ifEmpty { null },
            backoffUntilMs = maxOf(
                memoryBackoffUntil,
                snap[UPDATE_PROMPT_BACKOFF_UNTIL_KEY]?.toLongOrNull() ?: 0L
            ),
            nowMs = System.currentTimeMillis()
        )
        if (!wanted) {
            // Clear only transient deferral notes; a postponed or
            // rollback message stays until the next wanted build.
            val status = _state.value.autoStatus
            if (status != null && (status.contains("waiting") ||
                    status.contains("ready to fetch"))
            ) {
                _state.update { it.copy(autoStatus = null) }
            }
            return false
        }
        // No staged rollout and no deferral: a wanted build
        // downloads and verifies as soon as it is detected, even
        // during fullscreen — that work is silent and steals no
        // focus. Only the system install prompt (the
        // focus-stealing step) waits out fullscreen, in
        // presentInstaller.
        if (!canInstall()) {
            // Never auto-open system Settings; the banner/Settings
            // manual flow is where the user grants this once.
            _state.update {
                it.copy(autoStatus = "Allow Toolbox to install updates in Settings > App Updates")
            }
            return false
        }
        val battery = batteryIntent()
        val deferredReason = autoDownloadDeferredReason(
            metered = isMeteredConnection(),
            dataSaver = isDataSaverOn(),
            batterySaver = isBatterySaverOn(),
            batteryPercent = batteryPercent(battery),
            charging = isCharging(battery)
        )
        if (deferredReason != null) {
            _state.update {
                it.copy(autoStatus = "Update v${st.latestVersion} ready to fetch — $deferredReason")
            }
            return true
        }
        _state.update { it.copy(autoStatus = null) }
        // Already downloaded and verified this exact build: just
        // present it (e.g. the app was backgrounded when it finished).
        val ready = _state.value.readyFile
        if (ready != null && ready.exists() &&
            downloadedFingerprint == st.apkFingerprint
        ) {
            return presentInstaller(ready)
        }
        if (_state.value.downloading) return false
        // A failed automatic download of this exact build retries on
        // the periodic cadence, not on every resume.
        if (lastAutoAttemptFp == st.apkFingerprint &&
            System.currentTimeMillis() - lastAutoAttemptAt < UPDATE_AUTO_DEFERRED_RETRY_MS
        ) return true
        lastAutoAttemptFp = st.apkFingerprint
        lastAutoAttemptAt = System.currentTimeMillis()
        Diagnostics.log("info", "auto-update: downloading Toolbox v${st.latestVersion}")
        // A failed download retries on the 30-minute deferred
        // cadence (the attempt guard above prevents hammering),
        // not only at the next 4-hour periodic check.
        val file = downloadUpdate() ?: return true
        downloadedFingerprint = _state.value.apkFingerprint
        return presentInstaller(file)
    }

    private fun isMeteredConnection(): Boolean = try {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager
        cm?.isActiveNetworkMetered ?: false
    } catch (e: Exception) {
        false
    }

    private fun isDataSaverOn(): Boolean = try {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager
        cm?.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
    } catch (e: Exception) {
        false
    }

    private fun isBatterySaverOn(): Boolean = try {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isPowerSaveMode ?: false
    } catch (e: Exception) {
        false
    }

    private fun batteryIntent() = try {
        appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    } catch (e: Exception) {
        null
    }

    private fun batteryPercent(intent: Intent?): Int {
        if (intent == null) return -1
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (level >= 0 && scale > 0) level * 100 / scale else -1
    }

    private fun isCharging(intent: Intent?): Boolean {
        val status = intent
            ?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    /**
     * Presents the verified APK to the system installer — but only
     * while Toolbox is in the foreground. A download that finishes
     * in the background waits quietly and is presented on the next
     * opening/resume instead of hijacking whatever the user moved
     * on to (Android also blocks background activity starts).
     * Returns true when presentation is deferred (retry later).
     */
    private fun presentInstaller(file: File): Boolean {
        if (!foreground) {
            Diagnostics.log("info", "auto-update: verified build waiting for next opening")
            return false
        }
        // The only prompt deferral: never interrupt a
        // fullscreen app with the install prompt. Right away the verified build presents as
        // soon as fullscreen ends.
        if (fullscreenProvider()) {
            _state.update {
                it.copy(
                    autoStatus = "Update downloaded and verified — " +
                        "waiting until you leave fullscreen to install"
                )
            }
            return true
        }
        try {
            appContext.startActivity(installIntent(file))
            noteInstallerPresented()
            Diagnostics.log(
                "info",
                "auto-update: installer presented for Toolbox v${_state.value.latestVersion}"
            )
        } catch (e: Exception) {
            Diagnostics.log("error", "auto-update: couldn't open installer [${e.javaClass.simpleName}]: ${e.message}")
            _state.update {
                it.copy(autoStatus = "Couldn't open the installer — use Settings > App Updates")
            }
        }
        return false
    }

    /**
     * Records that the system install prompt is on screen (automatic
     * or manual), so returning without installing can be told apart
     * from installing: see [onForeground].
     */
    fun noteInstallerPresented() {
        promptAwaitingReturn = true
        promptWasCovered = false
        promptFingerprint = _state.value.apkFingerprint
        promptPackageSince = packageLastUpdateTime()
    }

    /** MainActivity resumed. Presents a waiting verified build, and
     *  settles a dismissed install prompt into its backoff. */
    fun onForeground() {
        foreground = true
        if (promptAwaitingReturn && promptWasCovered) {
            promptAwaitingReturn = false
            promptWasCovered = false
            if (packageLastUpdateTime() == promptPackageSince) {
                // Back from the installer with the package unchanged:
                // the user dismissed/cancelled. Quiet this exact
                // build for a day instead of re-presenting it on the
                // next periodic pass; manual buttons still work, and
                // a different build is never held back.
                val fp = promptFingerprint
                if (!fp.isNullOrBlank()) {
                    // In memory first, synchronously: the resume pass
                    // below must already see the backoff.
                    memoryBackoffFp = fp
                    memoryBackoffUntil =
                        System.currentTimeMillis() + UPDATE_PROMPT_BACKOFF_MS
                    scope.launch {
                        store.setStringStatesRaw(
                            mapOf(
                                UPDATE_PROMPT_BACKOFF_FP_KEY to fp,
                                UPDATE_PROMPT_BACKOFF_UNTIL_KEY to
                                    (System.currentTimeMillis() +
                                        UPDATE_PROMPT_BACKOFF_MS).toString()
                            )
                        )
                    }
                }
                Diagnostics.log("info", "auto-update: install prompt dismissed; backing off")
                _state.update {
                    it.copy(
                        autoStatus = "Update postponed — Toolbox will offer it again tomorrow"
                    )
                }
            }
        }
        if (rollbackFile != null) presentRollback()
        // A verified build that finished while backgrounded, and the
        // warm-resume recheck: a process kept alive in the
        // background resumes on however old its last check is (the
        // periodic delay freezes while the process is cached), so
        // recheck on resume when that check is over an hour old
        // instead of waiting out the rest of the ~4-hour cadence.
        // The duplicate-check guard collapses this with the
        // fresh-opening check when both race.
        scope.launch {
            runCatching {
                hydrate()
                if (warmResumeRecheckDue(
                        _state.value.lastCheckAtMs, System.currentTimeMillis()
                    )
                ) {
                    check(manual = false)
                }
                maybeAutoInstall()
            }
        }
    }

    /** MainActivity paused (including the installer covering us). */
    fun onBackground() {
        foreground = false
        if (promptAwaitingReturn) promptWasCovered = true
    }

    /**
     * Reinstall / patch from Settings: fetch the latest release and
     * download its APK even when it is the same version — the repair
     * path for a broken install. A newer release simply updates; an
     * older one is refused so a reinstall can never downgrade.
     * Returns the verified APK file for the installer, or null (with
     * [UpdateUiState.error]/[UpdateUiState.downloadError] set).
     */
    suspend fun reinstallNow(): File? {
        hydrate()
        // A failed check must stop here: the persisted release info
        // may describe an asset that has since been replaced under
        // the same name, and downloading the new bytes against the
        // old digest fails verification every time.
        if (!check(manual = true)) return null
        val st = _state.value
        val latest = st.latestVersion
        if (latest.isNullOrBlank()) return null // failure already reported
        val current = currentVersion()
        if (compareVersions(latest, current) < 0) {
            Diagnostics.log(
                "warn",
                "reinstall skipped: latest v$latest is older than current v$current"
            )
            _state.update {
                it.copy(
                    note = null,
                    error = "Latest release is v$latest, older than your v$current — " +
                        "reinstall skipped so it cannot downgrade you."
                )
            }
            return null
        }
        if (splitToUniversalDowngrade(
                current, latest, st.installedFingerprint, st.apkFingerprint
            )
        ) {
            // The release has no arm64 split asset, so the only APK
            // on offer is the universal build — a versionCode
            // downgrade over this split install that Android would
            // refuse. Say so instead of downloading it to fail.
            Diagnostics.log(
                "warn",
                "reinstall skipped: v$latest universal APK cannot install " +
                    "over the arm64 split build"
            )
            _state.update {
                it.copy(
                    note = null,
                    error = "This copy is the arm64 build, and the v$latest " +
                        "release only has the universal APK, which Android " +
                        "will not install over it. Nothing was downloaded."
                )
            }
            return null
        }
        _state.update {
            it.copy(
                note = if (compareVersions(latest, current) > 0) {
                    "Installing v$latest (you have v$current)…"
                } else {
                    "Reinstalling v$latest over this copy…"
                }
            )
        }
        return downloadUpdate()
    }

    /** Result of a check that finished moments ago, or null. */
    private fun recentCheckResult(): Boolean? =
        if (lastCheckFinishedAtMs > 0 &&
            System.currentTimeMillis() - lastCheckFinishedAtMs < 30_000L
        ) lastCheckOk else null

    /**
     * Fetches the latest release info. Returns true on success.
     * The HTTP call runs on IO no matter which dispatcher the caller
     * is on: Reinstall / patch is launched from Compose (Main), and
     * a blocking call there dies with NetworkOnMainThreadException,
     * leaving stale release info (and a stale asset digest) behind.
     */
    private suspend fun check(manual: Boolean, force: Boolean = false): Boolean {
        // Claim the check atomically. Automatic callers that lose
        // the claim (the fresh-opening loop and the warm-resume
        // recheck racing, or either racing the periodic tick) wait
        // for the winner and take its result instead of asking
        // GitHub twice; manual callers still run their own check
        // afterwards, as before. [force] is the checksum-mismatch
        // refresh, which must re-ask even moments after a check.
        var waited = 0
        while (true) {
            if (!manual && !force) recentCheckResult()?.let { return it }
            val claimed = synchronized(checkClaimLock) {
                if (_state.value.checking) {
                    false
                } else {
                    _state.update {
                        it.copy(
                            checking = true,
                            error = if (manual) null else it.error,
                            lastCheckAtMs = System.currentTimeMillis()
                        )
                    }
                    true
                }
            }
            if (claimed) break
            if (waited >= 300) return false
            delay(100)
            waited++
        }
        // Stamp the attempt time up front, before the network call.
        store.setStringStateRaw(UPDATE_LAST_CHECK_KEY, System.currentTimeMillis().toString())
        try {
            val rel = parseLatestRelease(
                JSONObject(withContext(Dispatchers.IO) { httpGet(UPDATE_API_URL) }),
                Build.SUPPORTED_ABIS?.toList() ?: emptyList()
            )
                ?: throw IllegalStateException("Unexpected response from GitHub")
            Diagnostics.log(
                "info",
                "update check ok: current v${currentVersion()}, latest v${rel.version}"
            )
            diagPreUpdateWarnings(-1L, 0L, lastClockSkewMs).forEach {
                Diagnostics.log("warn", "pre-update check: $it (continuing anyway)")
            }
            // One batched transaction for all check bookkeeping.
            val bookkeeping = mutableMapOf(
                UPDATE_LATEST_VERSION_KEY to rel.version,
                UPDATE_APK_URL_KEY to (rel.apkUrl ?: ""),
                UPDATE_HTML_URL_KEY to (rel.htmlUrl ?: ""),
                UPDATE_RELEASE_URL_KEY to (rel.releasePageUrl ?: ""),
                UPDATE_LATEST_FINGERPRINT_KEY to (rel.apkFingerprint ?: ""),
                UPDATE_LATEST_DIGEST_KEY to (rel.apkDigest ?: ""),
                UPDATE_APK_ASSET_NAME_KEY to (rel.apkAssetName ?: ""),
                UPDATE_DELTA_MANIFEST_URL_KEY to (rel.deltaManifestUrl ?: ""),
                UPDATE_DELTA_ASSET_URLS_KEY to JSONObject(
                    rel.deltaAssetUrls
                ).toString()
            )
            if (rel.apkFingerprint != null) {
                bookkeeping[UPDATE_CHANGELOG_KEY] = rel.changelog
                bookkeeping[UPDATE_CHANGELOG_FOR_FP_KEY] = rel.apkFingerprint
            }
            store.setStringStatesRaw(bookkeeping)
            // Baseline: the first same-version check with patch
            // detection records the current asset as this install's
            // fingerprint (a patch shipped before that check cannot be
            // told apart from the installed build). The same applies
            // when the recorded fingerprint is from another version,
            // i.e. a newer release was installed by hand.
            val current = currentVersion()
            var installed = _state.value.installedFingerprint
            if (compareVersions(rel.version, current) == 0 &&
                rel.apkFingerprint != null &&
                (installed.isNullOrBlank() ||
                    fingerprintVersion(installed)?.let { compareVersions(it, current) != 0 } != false)
            ) {
                installed = rel.apkFingerprint
                store.setStringStateRaw(UPDATE_INSTALLED_FINGERPRINT_KEY, installed)
            }
            val result = when {
                isUpdateAvailable(current, rel.version) ->
                    "update v${rel.version} available"
                patchAvailable(
                    current, rel.version, installed,
                    rel.apkFingerprint, _state.value.dismissedPatch
                ) -> "patched build of v${rel.version} available"
                else -> "up to date"
            }
            Diagnostics.log(
                "info",
                "update fingerprints: installed=${shortFingerprint(installed)} " +
                    "latest=${shortFingerprint(rel.apkFingerprint)} result=$result"
            )
            store.setStringStateRaw(UPDATE_LAST_RESULT_KEY, result)
            _state.update {
                it.copy(
                    checking = false,
                    lastCheckAtMs = System.currentTimeMillis(),
                    lastCheckResult = result,
                    latestVersion = rel.version,
                    apkUrl = rel.apkUrl,
                    htmlUrl = rel.htmlUrl,
                    releasePageUrl = rel.releasePageUrl,
                    apkFingerprint = rel.apkFingerprint,
                    apkDigest = rel.apkDigest,
                    apkAssetName = rel.apkAssetName,
                    deltaManifestUrl = rel.deltaManifestUrl,
                    deltaAssetUrls = rel.deltaAssetUrls,
                    installedFingerprint = installed,
                    error = null
                )
            }
            lastCheckOk = true
            lastCheckFinishedAtMs = System.currentTimeMillis()
            return true
        } catch (e: Exception) {
            Diagnostics.log("error", "update check failed [${e.javaClass.simpleName}]: ${e.message}")
            store.setStringStateRaw(UPDATE_LAST_RESULT_KEY, "check failed")
            _state.update {
                it.copy(
                    lastCheckAtMs = System.currentTimeMillis(),
                    lastCheckResult = "check failed"
                )
            }
            _state.update {
                it.copy(
                    checking = false,
                    error = if (manual) {
                        "Couldn't check for updates — check your connection and try again."
                    } else {
                        it.error
                    }
                )
            }
            lastCheckOk = false
            lastCheckFinishedAtMs = System.currentTimeMillis()
            return false
        }
    }

    private fun httpGet(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "Toolbox-Android/${currentVersion()}")
        try {
            if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode}")
            // Clock-skew witness for the pre-update check (warn-only).
            lastClockSkewMs = diagClockSkewMs(
                conn.getHeaderFieldDate("Date", 0L), System.currentTimeMillis()
            )
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** True when Android allows Toolbox to hand an APK to the installer. */
    fun canInstall(): Boolean =
        appContext.packageManager.canRequestPackageInstalls()

    /**
     * Downloads the release APK (the URL chosen by [parseLatestRelease])
     * into cacheDir/updates/, tracking progress in [state]. The result
     * is verified to really be this app's package before it is offered
     * to the installer. Returns the verified file, or null (with
     * [UpdateUiState.downloadError] set) on any failure.
     *
     * Network I/O always runs on [Dispatchers.IO] regardless of the
     * caller's dispatcher: v1.3.2 fix — the Settings call site launches
     * on Main, so before this wrap every download died immediately with
     * NetworkOnMainThreadException, which the catch below reported as a
     * generic "Download failed". (The check worked all along because
     * [autoCheck]/[checkNow] launch on this manager's own IO scope.)
     */
    /**
     * Delta path (patched 2026-12-31): if this release carries a
     * delta-manifest.json and an APK already on the device (the
     * installed copy, else the rollback stash) hashes to one of
     * its `from_sha256` entries, download the bsdiff delta,
     * reconstruct the new APK into [out], and verify it against
     * the release digest. Returns the verified SHA-256, or null
     * with the reason logged — the caller then does the normal
     * full download. Never throws.
     */
    private fun tryDeltaDownload(dir: File, out: File): String? {
        val startedAt = System.currentTimeMillis()
        val st = _state.value
        val manifestUrl = st.deltaManifestUrl
        val assetName = st.apkAssetName
        val version = st.latestVersion
        val digest = st.apkDigest
        if (manifestUrl.isNullOrEmpty() || assetName.isNullOrEmpty() ||
            version.isNullOrEmpty() || digest.isNullOrEmpty()
        ) {
            Diagnostics.log(
                "info",
                "delta update: not offered (manifest=${manifestUrl != null} " +
                    "asset=$assetName); full download"
            )
            return null
        }
        val deltaFile = File(dir, "update.bsdiff.part")
        val rebuilt = File(dir, "Toolbox-update.rebuilt.apk")
        try {
            val manifestJson = httpGetCapped(manifestUrl, 1024 * 1024)
            val manifest = parseDeltaManifest(manifestJson)
            val bases = listOf(
                "installed" to File(appContext.applicationInfo.sourceDir),
                "rollback-stash" to File(
                    File(appContext.filesDir, "updates"), "previous.apk"
                )
            )
            var chosen: Triple<DeltaEntry, File, String>? = null
            var lastReason = "no-base"
            for ((label, base) in bases) {
                if (!base.isFile) continue
                val hashStarted = System.currentTimeMillis()
                val baseSha = deltaSha256Hex(base)
                Diagnostics.log(
                    "info",
                    "delta update: $label base ${base.length()} bytes " +
                        "sha=${baseSha.take(12)}… hashed in " +
                        "${System.currentTimeMillis() - hashStarted}ms"
                )
                val (entry, reason) = selectDelta(
                    manifest, "toolbox", version, assetName,
                    digest, baseSha, base.length()
                )
                lastReason = reason
                if (entry != null) {
                    chosen = Triple(entry, base, label)
                    break
                }
            }
            val (entry, base, label) = chosen ?: run {
                Diagnostics.log(
                    "info",
                    "delta update: no usable delta ($lastReason); full download"
                )
                return null
            }
            val deltaUrl = st.deltaAssetUrls[entry.deltaAsset] ?: run {
                Diagnostics.log(
                    "warn",
                    "delta update: ${entry.deltaAsset} not in release " +
                        "assets; full download"
                )
                return null
            }
            Diagnostics.log(
                "info",
                "delta update: downloading ${entry.deltaSize} bytes " +
                    "instead of ${diagFingerprintSize(st.apkFingerprint)} " +
                    "(base=$label)"
            )
            downloadToFile(deltaUrl, deltaFile, entry.deltaSize)
            if (deltaFile.length() != entry.deltaSize ||
                deltaSha256Hex(deltaFile) != entry.deltaSha256
            ) {
                Diagnostics.log(
                    "warn",
                    "delta update: delta file failed size/hash check; " +
                        "full download"
                )
                return null
            }
            applyBsdiffPatch(base, deltaFile, rebuilt)
            val rebuiltSha = deltaSha256Hex(rebuilt)
            if (!digestMatches(digest, rebuiltSha)) {
                Diagnostics.log(
                    "warn",
                    "delta update: reconstructed APK hash mismatch " +
                        "(got ${rebuiltSha.take(12)}…); full download"
                )
                return null
            }
            if (out.exists()) out.delete()
            if (!rebuilt.renameTo(out)) {
                Diagnostics.log(
                    "warn", "delta update: could not finalize APK; full download"
                )
                return null
            }
            Diagnostics.log(
                "info",
                "delta update: reconstructed and verified " +
                    "${out.length()} bytes from a ${entry.deltaSize}-byte " +
                    "delta in ${System.currentTimeMillis() - startedAt}ms"
            )
            return rebuiltSha
        } catch (e: Exception) {
            Diagnostics.log(
                "warn",
                "delta update: failed [${e.javaClass.simpleName}]: " +
                    "${e.message}; full download"
            )
            return null
        } finally {
            deltaFile.delete()
            rebuilt.delete()
        }
    }

    /** GET with a hard size cap (the delta manifest is small). */
    private fun httpGetCapped(url: String, maxBytes: Int): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("User-Agent", "Toolbox-Android/${currentVersion()}")
        try {
            if (conn.responseCode != 200) {
                throw IllegalStateException("HTTP ${conn.responseCode}")
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            if (bytes.size > maxBytes) {
                throw IllegalStateException("response over $maxBytes bytes")
            }
            return String(bytes, Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }

    /** Downloads [url] to [dest], tracking percent against [total]. */
    private fun downloadToFile(url: String, dest: File, total: Long) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 60_000
        conn.setRequestProperty("User-Agent", "Toolbox-Android/${currentVersion()}")
        try {
            if (conn.responseCode != 200) {
                throw IllegalStateException("HTTP ${conn.responseCode}")
            }
            conn.inputStream.use { input ->
                dest.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var read = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        read += n
                        if (total > 0) {
                            _state.update {
                                it.copy(
                                    downloadPercent =
                                        (read * 100 / total).toInt()
                                            .coerceIn(0, 100)
                                )
                            }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    suspend fun downloadUpdate(): File? {
        // One download at a time: the automatic flow and a manual tap
        // must never write the same file concurrently.
        if (!downloadMutex.tryLock()) return null
        try {
            return downloadUpdateLocked(retriedAfterMismatch = false)
        } finally {
            downloadMutex.unlock()
        }
    }

    private suspend fun downloadUpdateLocked(retriedAfterMismatch: Boolean): File? {
        val url = _state.value.apkUrl
        if (url.isNullOrEmpty()) {
            _state.update { it.copy(downloadError = "No APK was attached to that release.") }
            return null
        }
        _state.update {
            it.copy(downloading = true, downloadPercent = -1, downloadError = null, readyFile = null)
        }
        // Warn-only pre-update check: free disk vs asset size and
        // clock skew vs GitHub. Logged, never blocks the download.
        try {
            val freeBytes = StatFs(appContext.cacheDir.absolutePath).availableBytes
            val neededBytes = diagFingerprintSize(_state.value.apkFingerprint)
            Diagnostics.log(
                "info",
                "pre-update check: freeDisk=${freeBytes / (1024 * 1024)}MB " +
                    "updateSize=${neededBytes / (1024 * 1024)}MB " +
                    "clockSkew=${lastClockSkewMs?.let { "${it / 1000}s" } ?: "unknown"}"
            )
            diagPreUpdateWarnings(freeBytes, neededBytes, lastClockSkewMs).forEach {
                Diagnostics.log("warn", "pre-update check: $it (continuing anyway)")
            }
        } catch (e: Exception) { /* diagnostics only */ }
        return withContext(Dispatchers.IO) {
            try {
            val dir = File(appContext.cacheDir, "updates").apply { mkdirs() }
            val out = File(dir, "Toolbox-update.apk")
            // Delta first when offered and the on-device base
            // matches; any failure logs its reason and falls
            // through to the full download below.
            var downloadedSha = tryDeltaDownload(dir, out) ?: ""
            if (downloadedSha.isEmpty()) {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.setRequestProperty("User-Agent", "Toolbox-Android/${currentVersion()}")
            try {
                if (conn.responseCode != 200) throw IllegalStateException("HTTP ${conn.responseCode}")
                val total = conn.contentLengthLong
                val sha = MessageDigest.getInstance("SHA-256")
                conn.inputStream.use { input ->
                    out.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        var read = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            sha.update(buf, 0, n)
                            read += n
                            if (total > 0) {
                                val pct = (read * 100 / total).toInt().coerceIn(0, 100)
                                _state.update { it.copy(downloadPercent = pct) }
                            }
                        }
                    }
                }
                downloadedSha = sha.digest().joinToString("") { "%02x".format(it) }
            } finally {
                conn.disconnect()
            }
            }
            if (!digestMatches(_state.value.apkDigest, downloadedSha)) {
                val expectedDigest = _state.value.apkDigest
                Diagnostics.log(
                    "error",
                    "update download checksum mismatch; install cancelled, " +
                        "staying on v${currentVersion()} (rollback) " +
                        "(expected ${expectedDigest?.take(19)}…, got ${downloadedSha.take(12)}…, " +
                        "${out.length()} bytes)"
                )
                out.delete()
                // The asset may have been replaced under the same name
                // since the last successful check (same-version patch),
                // making the stored digest stale. Refresh the release
                // info once and retry against the fresh digest.
                if (!retriedAfterMismatch && check(manual = false, force = true) &&
                    _state.value.apkDigest != expectedDigest
                ) {
                    Diagnostics.log("info", "release asset changed since last check; retrying download")
                    return@withContext downloadUpdateLocked(retriedAfterMismatch = true)
                }
                _state.update {
                    it.copy(
                        downloading = false,
                        downloadError = "That download didn't match the release checksum — install cancelled."
                    )
                }
                return@withContext null
            }
            val archive = appContext.packageManager.getPackageArchiveInfo(
                out.absolutePath, PackageManager.GET_META_DATA
            )
            val pkg = archive?.packageName
            // The archive must be this app AND the exact version the
            // release promised — never a stale or swapped asset.
            val archiveVersion = archive?.versionName
            val expectedVersion = _state.value.latestVersion
            if (pkg == appContext.packageName && archiveVersion != null &&
                expectedVersion != null &&
                compareVersions(archiveVersion, expectedVersion) != 0
            ) {
                Diagnostics.log(
                    "error",
                    "update download version v$archiveVersion != release v$expectedVersion; install cancelled"
                )
                out.delete()
                _state.update {
                    it.copy(
                        downloading = false,
                        downloadError = "That download wasn't the expected version — install cancelled."
                    )
                }
                return@withContext null
            }
            if (pkg != appContext.packageName) {
                Diagnostics.log(
                    "error",
                    "update download was not a Toolbox package; install " +
                        "cancelled, staying on v${currentVersion()} (rollback)"
                )
                out.delete()
                _state.update {
                    it.copy(
                        downloading = false,
                        downloadError = "That download wasn't a Toolbox package — install cancelled."
                    )
                }
                return@withContext null
            }
            // Downgrade guard: Android refuses an archive whose
            // versionCode is below the installed build's (the
            // same-version universal APK over an arm64 split install
            // is exactly that). Refuse it here instead of presenting
            // an installer that will fail, and record the exact asset
            // as dismissed so the automatic flow never re-downloads
            // it in a loop; a re-uploaded asset is a different
            // fingerprint and is offered normally.
            @Suppress("DEPRECATION")
            val archiveCode = archive?.versionCode?.toLong() ?: -1L
            if (isVersionCodeDowngrade(archiveCode, currentVersionCode())) {
                Diagnostics.log(
                    "error",
                    "update download versionCode $archiveCode is below the " +
                        "installed ${currentVersionCode()}; install cancelled " +
                        "(Android would refuse it as a downgrade)"
                )
                out.delete()
                val refusedFp = _state.value.apkFingerprint
                if (!refusedFp.isNullOrBlank()) {
                    store.setStringStateRaw(UPDATE_DISMISSED_PATCH_KEY, refusedFp)
                }
                _state.update {
                    it.copy(
                        downloading = false,
                        dismissedPatch = refusedFp ?: it.dismissedPatch,
                        downloadError = "That build is older than the copy " +
                            "installed (Android will not install it over this " +
                            "one) — install cancelled."
                    )
                }
                return@withContext null
            }
            // Record the pending asset before the installer runs; the
            // next launch promotes it to the installed fingerprint only
            // if the package actually changed (see hydrate()).
            val pendingFp = _state.value.apkFingerprint
            if (pendingFp != null) {
                store.setStringStateRaw(UPDATE_PENDING_FINGERPRINT_KEY, pendingFp)
                store.setStringStateRaw(
                    UPDATE_PENDING_SINCE_KEY, packageLastUpdateTime().toString()
                )
            }
            stashPreviousApk()
            _state.update { it.copy(downloading = false, downloadPercent = 100, readyFile = out) }
            Diagnostics.log("info", "update download verified: Toolbox v${_state.value.latestVersion}")
            out
        } catch (e: Exception) {
            Diagnostics.log("error", "update download failed [${e.javaClass.simpleName}]: ${e.message}")
            _state.update {
                it.copy(
                    downloading = false,
                    downloadError = "Download failed — check your connection and try again."
                )
            }
            null
        }
        }
    }

    /**
     * Copies the currently installed build aside before an install,
     * so a same-versionCode patched build that crash-loops on first
     * launch can roll back (see firstLaunchWatch). One copy only,
     * deleted after a healthy first launch. Best-effort: a failed
     * stash never blocks the update itself.
     */
    private fun stashPreviousApk() {
        try {
            val src = File(appContext.applicationInfo.sourceDir)
            if (!src.exists()) return
            val dir = File(appContext.filesDir, "updates").apply { mkdirs() }
            val tmp = File(dir, "previous.apk.tmp")
            src.inputStream().use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            val dest = File(dir, "previous.apk")
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) tmp.delete()
            Diagnostics.log(
                "info",
                "auto-update: previous build v${currentVersion()} stashed for rollback"
            )
        } catch (e: Exception) {
            Diagnostics.log(
                "warn", "auto-update: could not stash previous build: ${e.message}"
            )
        }
    }

    /** System package-installer intent for a verified downloaded APK. */
    fun installIntent(file: File): Intent {
        val uri = FileProvider.getUriForFile(
            appContext, appContext.packageName + ".fileprovider", file
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /** The system screen where the user allows installs from Toolbox. */
    fun unknownSourcesIntent(): Intent =
        Intent(
            android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:" + appContext.packageName)
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    companion object {
        @Volatile
        private var instance: UpdateManager? = null

        /** The shared manager if it exists yet (MainActivity lifecycle). */
        fun peek(): UpdateManager? = instance

        /** One shared manager per process (Home + Settings + MainActivity). */
        fun get(appContext: Context, store: AppStore): UpdateManager =
            instance ?: synchronized(this) {
                instance ?: UpdateManager(appContext.applicationContext, store)
                    .also { instance = it }
            }
    }
}
