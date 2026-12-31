package com.shawnrodis.toolbox.data

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Delta updates (patched 2026-12-31).
 *
 * A release may carry a `delta-manifest.json` asset plus bsdiff
 * delta assets. When the APK already on the device (the installed
 * copy, or the rollback stash) hashes to a delta's `from_sha256`,
 * the updater downloads the small delta instead of the whole APK,
 * reconstructs the new APK, and verifies it against the full
 * SHA-256 before handing it to the system installer (which checks
 * the signature again). Any mismatch or failure falls back to the
 * normal full download; the reason is logged either way.
 *
 * Manifest shape (schema 1, shared across the fleet):
 * {"schema":1,"app":"<slug>","version":"<ver>","assets":[
 *   {"platform":"android","asset_name":"<apk>",
 *    "full_sha256":"<hex>","full_size":<bytes>,"deltas":[
 *      {"from_sha256":"<hex>","from_size":<bytes>,
 *       "delta_asset":"<file>","delta_sha256":"<hex>",
 *       "delta_size":<bytes>,"algorithm":"bsdiff"}]}]}
 *
 * Delta asset download URLs are never constructed here: the caller
 * resolves [DeltaEntry.deltaAsset] against the release's own asset
 * list (exact name) and passes the verbatim browser_download_url.
 */

data class DeltaEntry(
    val fromSha256: String,
    val fromSize: Long,
    val deltaAsset: String,
    val deltaSha256: String,
    val deltaSize: Long,
    val algorithm: String
)

data class DeltaAssetEntry(
    val platform: String,
    val assetName: String,
    val fullSha256: String,
    val fullSize: Long,
    val deltas: List<DeltaEntry>
)

data class DeltaManifest(
    val schema: Int,
    val app: String,
    val version: String,
    val assets: List<DeltaAssetEntry>
)

/** Parses a delta manifest; null on anything malformed. Never throws. */
fun parseDeltaManifest(json: String): DeltaManifest? = try {
    val obj = JSONObject(json)
    val assetsJson = obj.optJSONArray("assets")
    val assets = mutableListOf<DeltaAssetEntry>()
    if (assetsJson != null) {
        for (i in 0 until assetsJson.length()) {
            val a = assetsJson.optJSONObject(i) ?: continue
            val deltasJson = a.optJSONArray("deltas")
            val deltas = mutableListOf<DeltaEntry>()
            if (deltasJson != null) {
                for (j in 0 until deltasJson.length()) {
                    val d = deltasJson.optJSONObject(j) ?: continue
                    deltas += DeltaEntry(
                        fromSha256 = d.optString("from_sha256").lowercase(),
                        fromSize = d.optLong("from_size", -1L),
                        deltaAsset = d.optString("delta_asset"),
                        deltaSha256 = d.optString("delta_sha256").lowercase(),
                        deltaSize = d.optLong("delta_size", -1L),
                        algorithm = d.optString("algorithm")
                    )
                }
            }
            assets += DeltaAssetEntry(
                platform = a.optString("platform"),
                assetName = a.optString("asset_name"),
                fullSha256 = a.optString("full_sha256").lowercase(),
                fullSize = a.optLong("full_size", -1L),
                deltas = deltas
            )
        }
    }
    DeltaManifest(
        schema = obj.optInt("schema", -1),
        app = obj.optString("app"),
        version = obj.optString("version"),
        assets = assets
    )
} catch (e: Exception) {
    null
}

private fun isSha256Hex(s: String): Boolean =
    s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }

/**
 * Picks the delta to use, or null with a short reason for the log.
 * Fail-closed: schema, app, version, platform, asset name and the
 * full hash must all agree with what the release promised, the
 * base must match exactly, and the delta must actually be smaller
 * than the full APK.
 */
fun selectDelta(
    manifest: DeltaManifest?,
    appSlug: String,
    version: String,
    assetName: String,
    fullSha256: String,
    baseSha256: String,
    baseSize: Long
): Pair<DeltaEntry?, String> {
    if (manifest == null) return null to "no-manifest"
    if (manifest.schema != 1) return null to "bad-schema-${manifest.schema}"
    if (manifest.app != appSlug) return null to "app-mismatch"
    if (manifest.version != version) return null to "version-mismatch"
    val asset = manifest.assets.firstOrNull {
        it.platform == "android" && it.assetName == assetName
    } ?: return null to "asset-not-in-manifest"
    val wantFull = fullSha256.lowercase().removePrefix("sha256:")
    if (!isSha256Hex(asset.fullSha256) || asset.fullSha256 != wantFull) {
        return null to "full-hash-mismatch"
    }
    if (asset.fullSize <= 0) return null to "bad-full-size"
    if (baseSha256 == wantFull) return null to "base-is-current"
    val entry = asset.deltas.firstOrNull {
        it.fromSha256 == baseSha256.lowercase() && it.fromSize == baseSize
    } ?: return null to "no-delta-for-base"
    if (entry.algorithm != "bsdiff") return null to "bad-algorithm-${entry.algorithm}"
    if (!isSha256Hex(entry.deltaSha256)) return null to "bad-delta-hash"
    if (entry.deltaSize <= 0 || entry.deltaSize >= asset.fullSize) {
        return null to "delta-not-smaller"
    }
    if (entry.deltaAsset.isEmpty() || entry.deltaAsset.contains('/') ||
        entry.deltaAsset.contains('\\')
    ) {
        return null to "bad-delta-asset-name"
    }
    return entry to "ok"
}

/** Lowercase hex SHA-256 of a file, streamed. */
fun deltaSha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** BSDIFF40 signed-magnitude little-endian offset. */
private fun bsdiffOfft(buf: ByteArray, pos: Int): Long {
    var value = (buf[pos + 7].toInt() and 0x7F).toLong()
    for (i in 6 downTo 0) {
        value = (value shl 8) or (buf[pos + i].toInt() and 0xFF).toLong()
    }
    return if (buf[pos + 7].toInt() and 0x80 != 0) -value else value
}

private fun readFully(input: InputStream, buf: ByteArray, len: Int): Boolean {
    var done = 0
    while (done < len) {
        val n = input.read(buf, done, len - done)
        if (n < 0) return false
        done += n
    }
    return true
}

/**
 * Applies a BSDIFF40 patch: [oldFile] + [patchFile] -> [outFile].
 * Streamed (the APKs are tens of MB; nothing whole-file is held in
 * memory). Throws IllegalArgumentException with a short reason on
 * a malformed patch; the caller verifies the output hash and
 * falls back to a full download on any failure.
 */
fun applyBsdiffPatch(oldFile: File, patchFile: File, outFile: File) {
    val header = ByteArray(32)
    FileInputStream(patchFile).use { raw ->
        if (!readFully(raw, header, 32)) {
            throw IllegalArgumentException("patch too small")
        }
    }
    if (!header.copyOfRange(0, 8).contentEquals("BSDIFF40".toByteArray(Charsets.US_ASCII))) {
        throw IllegalArgumentException("bad patch magic")
    }
    val ctrlLen = bsdiffOfft(header, 8)
    val diffLen = bsdiffOfft(header, 16)
    val newSize = bsdiffOfft(header, 24)
    if (ctrlLen < 0 || diffLen < 0 || newSize < 0 ||
        32 + ctrlLen + diffLen > patchFile.length()
    ) {
        throw IllegalArgumentException("bad patch lengths")
    }

    fun blockStream(offset: Long): BZip2CompressorInputStream {
        val fis = FileInputStream(patchFile)
        var skipped = 0L
        while (skipped < offset) {
            val n = fis.skip(offset - skipped)
            if (n <= 0) {
                // skip() may refuse; fall back to reading.
                if (fis.read() < 0) break
                skipped++
            } else {
                skipped += n
            }
        }
        return BZip2CompressorInputStream(BufferedInputStream(fis))
    }

    val ctrl = blockStream(32)
    val diff = blockStream(32 + ctrlLen)
    val extra = blockStream(32 + ctrlLen + diffLen)
    val old = RandomAccessFile(oldFile, "r")
    try {
        BufferedOutputStream(FileOutputStream(outFile)).use { out ->
            val ctrlBuf = ByteArray(24)
            val buf = ByteArray(64 * 1024)
            val oldBuf = ByteArray(64 * 1024)
            var oldPos = 0L
            var newPos = 0L
            while (newPos < newSize) {
                if (!readFully(ctrl, ctrlBuf, 24)) {
                    throw IllegalArgumentException("truncated control block")
                }
                val x = bsdiffOfft(ctrlBuf, 0)  // diff bytes
                val y = bsdiffOfft(ctrlBuf, 8)  // extra bytes
                val z = bsdiffOfft(ctrlBuf, 16) // old seek
                if (x < 0 || y < 0 || newPos + x + y > newSize) {
                    throw IllegalArgumentException("control out of bounds")
                }
                var remaining = x
                while (remaining > 0) {
                    val chunk = minOf(remaining, buf.size.toLong()).toInt()
                    if (!readFully(diff, buf, chunk)) {
                        throw IllegalArgumentException("truncated diff block")
                    }
                    // Add the old bytes where they exist; bytes past
                    // either end of the old file count as zero
                    // (the bspatch rule).
                    if (oldPos < old.length() && oldPos + chunk > 0) {
                        val from = maxOf(oldPos, 0L)
                        val to = minOf(oldPos + chunk, old.length())
                        if (to > from) {
                            old.seek(from)
                            val want = (to - from).toInt()
                            old.readFully(oldBuf, 0, want)
                            val shift = (from - oldPos).toInt()
                            for (i in 0 until want) {
                                buf[shift + i] =
                                    (buf[shift + i] + oldBuf[i]).toByte()
                            }
                        }
                    }
                    out.write(buf, 0, chunk)
                    oldPos += chunk
                    newPos += chunk
                    remaining -= chunk
                }
                remaining = y
                while (remaining > 0) {
                    val chunk = minOf(remaining, buf.size.toLong()).toInt()
                    if (!readFully(extra, buf, chunk)) {
                        throw IllegalArgumentException("truncated extra block")
                    }
                    out.write(buf, 0, chunk)
                    newPos += chunk
                    remaining -= chunk
                }
                oldPos += z
            }
        }
    } finally {
        try { ctrl.close() } catch (e: Exception) { /* closing */ }
        try { diff.close() } catch (e: Exception) { /* closing */ }
        try { extra.close() } catch (e: Exception) { /* closing */ }
        try { old.close() } catch (e: Exception) { /* closing */ }
    }
    if (outFile.length() != newSize) {
        throw IllegalArgumentException(
            "reconstructed size ${outFile.length()} != $newSize"
        )
    }
}
