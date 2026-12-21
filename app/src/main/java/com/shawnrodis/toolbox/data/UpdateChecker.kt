package com.shawnrodis.toolbox.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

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

/** Version embedded in a Toolbox_vX.Y.Z.apk/.html asset name, or null. */
fun assetNameVersion(name: String): String? =
    Regex("^Toolbox_v(.+)\\.(?:apk|html)$").matchEntire(name.trim())?.groupValues?.get(1)

/** Version embedded in a fingerprint's asset name, or null. */
fun fingerprintVersion(fingerprint: String?): String? =
    fingerprint?.substringBefore('|')?.let { assetNameVersion(it) }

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
        latestFingerprint != dismissedPatch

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

/** Lowercase hex SHA-256 of [bytes]. */
fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

/**
 * Verified download: when GitHub reports a "sha256:<hex>" digest for the
 * asset, the downloaded bytes must match it. No digest (or a digest in
 * another algorithm) means nothing to verify against, so it passes.
 */
fun digestMatches(expectedDigest: String?, actualSha256Hex: String): Boolean {
    val expected = expectedDigest?.trim()?.lowercase().orEmpty()
    if (!expected.startsWith("sha256:")) return true
    return expected.removePrefix("sha256:") == actualSha256Hex.lowercase()
}

/** The pieces of a GitHub release the updater needs. */
data class LatestRelease(
    val version: String,          // tag_name without the leading "v"
    val apkUrl: String?,
    val htmlUrl: String?,
    val releasePageUrl: String?,
    val apkFingerprint: String? = null, // name|size|updated_at|digest of the APK asset
    val apkDigest: String? = null       // GitHub "sha256:<hex>" digest, when reported
)

/**
 * Parses a GitHub "latest release" response. Assets are picked by
 * exact NAME for the release's own version (Toolbox_v<version>.apk /
 * Toolbox_v<version>.html) — an asset for any other version is never
 * picked, wherever it sits in the list — and their
 * browser_download_url is used verbatim: the download URL pattern is
 * never constructed locally. Returns null when there is no usable tag.
 */
fun parseLatestRelease(json: JSONObject): LatestRelease? {
    val tag = json.optString("tag_name").trim()
    if (tag.isEmpty()) return null
    val version = tag.removePrefix("v").removePrefix("V")
    var apk: String? = null
    var html: String? = null
    var apkFingerprint: String? = null
    var apkDigest: String? = null
    val assets = json.optJSONArray("assets")
    if (assets != null) {
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name")
            val url = a.optString("browser_download_url")
            if (url.isEmpty()) continue
            if (apk == null && name == "Toolbox_v$version.apk") {
                apk = url
                apkDigest = a.optString("digest").ifEmpty { null }
                apkFingerprint = assetFingerprint(
                    name = name,
                    size = a.optLong("size", 0L),
                    updatedAt = a.optString("updated_at"),
                    digest = a.optString("digest")
                )
            }
            if (html == null && name == "Toolbox_v$version.html") html = url
        }
    }
    return LatestRelease(
        version = version,
        apkUrl = apk,
        htmlUrl = html,
        releasePageUrl = json.optString("html_url").ifEmpty { null },
        apkFingerprint = apkFingerprint,
        apkDigest = apkDigest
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
    val note: String? = null            // reinstall progress note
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

    fun currentVersion(): String = try {
        @Suppress("DEPRECATION")
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName ?: ""
    } catch (e: Exception) {
        ""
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
                UPDATE_PENDING_FINGERPRINT_KEY, UPDATE_PENDING_SINCE_KEY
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
        if (pending != null && packageLastUpdateTime() != pendingSince &&
            fingerprintVersion(pending)?.let { compareVersions(it, currentVersion()) == 0 } == true
        ) {
            installed = pending
            if (dismissedPatch == pending) dismissedPatch = null
            store.setStringStateRaw(UPDATE_INSTALLED_FINGERPRINT_KEY, pending)
            store.setStringStateRaw(UPDATE_DISMISSED_PATCH_KEY, dismissedPatch ?: "")
            store.setStringStateRaw(UPDATE_PENDING_FINGERPRINT_KEY, "")
            store.setStringStateRaw(UPDATE_PENDING_SINCE_KEY, "")
        }
        _state.update {
            it.copy(
                latestVersion = snap[UPDATE_LATEST_VERSION_KEY]?.ifEmpty { null },
                apkUrl = snap[UPDATE_APK_URL_KEY]?.ifEmpty { null },
                htmlUrl = snap[UPDATE_HTML_URL_KEY]?.ifEmpty { null },
                releasePageUrl = snap[UPDATE_RELEASE_URL_KEY]?.ifEmpty { null },
                apkFingerprint = snap[UPDATE_LATEST_FINGERPRINT_KEY]?.ifEmpty { null },
                apkDigest = snap[UPDATE_LATEST_DIGEST_KEY]?.ifEmpty { null },
                installedFingerprint = installed,
                dismissedPatch = dismissedPatch
            )
        }
        hydrated = true
    }

    /** Launch check: every opening; failures silent. */
    fun autoCheck() {
        scope.launch {
            runCatching {
                hydrate()
                check(manual = false)
            }
        }
    }

    /** Manual check from Settings: reports errors. */
    fun checkNow() {
        scope.launch {
            hydrate()
            check(manual = true)
        }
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

    /**
     * Fetches the latest release info. Returns true on success.
     * The HTTP call runs on IO no matter which dispatcher the caller
     * is on: Reinstall / patch is launched from Compose (Main), and
     * a blocking call there dies with NetworkOnMainThreadException,
     * leaving stale release info (and a stale asset digest) behind.
     */
    private suspend fun check(manual: Boolean): Boolean {
        var waited = 0
        while (_state.value.checking && waited < 300) {
            delay(100)
            waited++
        }
        if (_state.value.checking) return false
        _state.update { it.copy(checking = true, error = if (manual) null else it.error) }
        // Stamp the attempt time up front, before the network call.
        store.setStringStateRaw(UPDATE_LAST_CHECK_KEY, System.currentTimeMillis().toString())
        try {
            val rel = parseLatestRelease(
                JSONObject(withContext(Dispatchers.IO) { httpGet(UPDATE_API_URL) })
            )
                ?: throw IllegalStateException("Unexpected response from GitHub")
            Diagnostics.log(
                "info",
                "update check ok: current v${currentVersion()}, latest v${rel.version}"
            )
            store.setStringStateRaw(UPDATE_LATEST_VERSION_KEY, rel.version)
            store.setStringStateRaw(UPDATE_APK_URL_KEY, rel.apkUrl ?: "")
            store.setStringStateRaw(UPDATE_HTML_URL_KEY, rel.htmlUrl ?: "")
            store.setStringStateRaw(UPDATE_RELEASE_URL_KEY, rel.releasePageUrl ?: "")
            store.setStringStateRaw(UPDATE_LATEST_FINGERPRINT_KEY, rel.apkFingerprint ?: "")
            store.setStringStateRaw(UPDATE_LATEST_DIGEST_KEY, rel.apkDigest ?: "")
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
            _state.update {
                it.copy(
                    checking = false,
                    latestVersion = rel.version,
                    apkUrl = rel.apkUrl,
                    htmlUrl = rel.htmlUrl,
                    releasePageUrl = rel.releasePageUrl,
                    apkFingerprint = rel.apkFingerprint,
                    apkDigest = rel.apkDigest,
                    installedFingerprint = installed,
                    error = null
                )
            }
            return true
        } catch (e: Exception) {
            Diagnostics.log("error", "update check failed: ${e.message ?: e.javaClass.simpleName}")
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
    suspend fun downloadUpdate(retriedAfterMismatch: Boolean = false): File? {
        val url = _state.value.apkUrl
        if (url.isNullOrEmpty()) {
            _state.update { it.copy(downloadError = "No APK was attached to that release.") }
            return null
        }
        _state.update {
            it.copy(downloading = true, downloadPercent = -1, downloadError = null, readyFile = null)
        }
        return withContext(Dispatchers.IO) {
            try {
            val dir = File(appContext.cacheDir, "updates").apply { mkdirs() }
            val out = File(dir, "Toolbox-update.apk")
            var downloadedSha = ""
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
            if (!digestMatches(_state.value.apkDigest, downloadedSha)) {
                val expectedDigest = _state.value.apkDigest
                Diagnostics.log(
                    "error",
                    "update download checksum mismatch; install cancelled " +
                        "(expected ${expectedDigest?.take(19)}…, got ${downloadedSha.take(12)}…, " +
                        "${out.length()} bytes)"
                )
                out.delete()
                // The asset may have been replaced under the same name
                // since the last successful check (same-version patch),
                // making the stored digest stale. Refresh the release
                // info once and retry against the fresh digest.
                if (!retriedAfterMismatch && check(manual = false) &&
                    _state.value.apkDigest != expectedDigest
                ) {
                    Diagnostics.log("info", "release asset changed since last check; retrying download")
                    return@withContext downloadUpdate(retriedAfterMismatch = true)
                }
                _state.update {
                    it.copy(
                        downloading = false,
                        downloadError = "That download didn't match the release checksum — install cancelled."
                    )
                }
                return@withContext null
            }
            val pkg = appContext.packageManager.getPackageArchiveInfo(
                out.absolutePath, PackageManager.GET_META_DATA
            )?.packageName
            if (pkg != appContext.packageName) {
                Diagnostics.log("error", "update download was not a Toolbox package; install cancelled")
                out.delete()
                _state.update {
                    it.copy(
                        downloading = false,
                        downloadError = "That download wasn't a Toolbox package — install cancelled."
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
            _state.update { it.copy(downloading = false, downloadPercent = 100, readyFile = out) }
            Diagnostics.log("info", "update download verified: Toolbox v${_state.value.latestVersion}")
            out
        } catch (e: Exception) {
            Diagnostics.log("error", "update download failed: ${e.message ?: e.javaClass.simpleName}")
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

        /** One shared manager per process (Home + Settings + MainActivity). */
        fun get(appContext: Context, store: AppStore): UpdateManager =
            instance ?: synchronized(this) {
                instance ?: UpdateManager(appContext.applicationContext, store)
                    .also { instance = it }
            }
    }
}
