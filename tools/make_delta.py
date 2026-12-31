#!/usr/bin/env python3
"""Build bsdiff deltas + delta-manifest.json for a release.

Usage:
  make_delta.py --app toolbox --version 1.3.22 --out-dir dist \
      --new Toolbox_v1.3.22.apk=path/to/universal.apk \
      --new Toolbox_v1.3.22_arm64-v8a.apk=path/to/arm64.apk \
      --prev path/to/previous-universal.apk \
      --prev path/to/previous-arm64.apk

For every new asset, a delta is made from every previous asset
(so an arm64 install can delta to the universal and vice versa).
A delta is only listed when it is smaller than 90% of the full
asset. Every delta is verified by reconstructing the new asset
and checking its SHA-256 before it is written to the manifest;
any failure aborts the whole run (fail closed).

The system `bsdiff` is used when present (CI installs it). Without
it, a built-in exact-block matcher emits the same BSDIFF40 format
— larger than bsdiff's output, still far smaller than the full
APK when most entries are unchanged, and verified the same way.
"""
import argparse
import bz2
import hashlib
import json
import os
import shutil
import subprocess
import sys


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def offt_encode(value):
    buf = bytearray(8)
    mag = abs(value)
    for i in range(8):
        buf[i] = mag & 0xFF
        mag >>= 8
    if value < 0:
        buf[7] |= 0x80
    return bytes(buf)


def offt_decode(buf, pos):
    value = buf[pos + 7] & 0x7F
    for i in range(6, -1, -1):
        value = (value << 8) | buf[pos + i]
    return -value if buf[pos + 7] & 0x80 else value


def apply_patch(old, patch):
    """Reference bspatch; used to verify every delta we emit."""
    if patch[:8] != b"BSDIFF40":
        raise ValueError("bad patch magic")
    ctrl_len = offt_decode(patch, 8)
    diff_len = offt_decode(patch, 16)
    new_size = offt_decode(patch, 24)
    ctrl = bz2.decompress(patch[32:32 + ctrl_len])
    diff = bz2.decompress(patch[32 + ctrl_len:32 + ctrl_len + diff_len])
    extra = bz2.decompress(patch[32 + ctrl_len + diff_len:])
    out = bytearray()
    old_pos = new_pos = ctrl_pos = diff_pos = extra_pos = 0
    while new_pos < new_size:
        x = offt_decode(ctrl, ctrl_pos)
        y = offt_decode(ctrl, ctrl_pos + 8)
        z = offt_decode(ctrl, ctrl_pos + 16)
        ctrl_pos += 24
        for i in range(x):
            old_byte = old[old_pos + i] if 0 <= old_pos + i < len(old) else 0
            out.append((diff[diff_pos + i] + old_byte) & 0xFF)
        diff_pos += x
        old_pos += x
        new_pos += x
        out += extra[extra_pos:extra_pos + y]
        extra_pos += y
        new_pos += y
        old_pos += z
    if len(out) != new_size:
        raise ValueError("reconstructed size mismatch")
    return bytes(out)


def _extend(old, new, old_pos, new_pos, limit_new):
    """Length of the exact match at (old_pos, new_pos), capped."""
    max_len = min(len(old) - old_pos, limit_new - new_pos)
    length = 0
    while length < max_len:
        step = min(65536, max_len - length)
        if old[old_pos + length:old_pos + length + step] == \
                new[new_pos + length:new_pos + length + step]:
            length += step
        else:
            # Binary-search the first differing byte in this step.
            lo, hi = 0, step
            while lo < hi:
                mid = (lo + hi) // 2
                if old[old_pos + length:old_pos + length + mid + 1] == \
                        new[new_pos + length:new_pos + length + mid + 1]:
                    lo = mid + 1
                else:
                    hi = mid
            length += lo
            break
    return length


def builtin_bsdiff(old, new):
    """Exact-block matcher emitting BSDIFF40.

    Anchors: 64-byte hashes of the old file every 256 bytes. The
    new file is scanned every 64 bytes; a hit is extended both
    ways. Matched regions become diff blocks (all zero bytes,
    which bzip2 crushes); everything else is extra data.
    """
    anchor_len, old_step, new_step, min_match = 64, 256, 64, 512
    index = {}
    for pos in range(0, max(0, len(old) - anchor_len), old_step):
        key = hash(old[pos:pos + anchor_len])
        bucket = index.setdefault(key, [])
        if len(bucket) < 8:
            bucket.append(pos)
    # Segments: list of ("extra", start, end) / ("match", old_start, new_start, len)
    segments = []
    new_pos = 0
    extra_start = 0
    while new_pos + anchor_len <= len(new):
        candidates = index.get(hash(new[new_pos:new_pos + anchor_len]))
        best = None
        if candidates:
            for old_pos in candidates:
                if old[old_pos:old_pos + anchor_len] != \
                        new[new_pos:new_pos + anchor_len]:
                    continue
                # Extend backwards into the pending extra region.
                back = 0
                while (back < new_pos - extra_start and old_pos - back > 0
                       and old[old_pos - back - 1] == new[new_pos - back - 1]):
                    back += 1
                length = back + _extend(old, new, old_pos, new_pos, len(new))
                if best is None or length > best[2]:
                    best = (old_pos - back, new_pos - back, length)
        if best and best[2] >= min_match:
            old_start, match_new_start, length = best
            if match_new_start > extra_start:
                segments.append(("extra", extra_start, match_new_start))
            segments.append(("match", old_start, match_new_start, length))
            new_pos = match_new_start + length
            extra_start = new_pos
        else:
            new_pos += new_step
    if extra_start < len(new):
        segments.append(("extra", extra_start, len(new)))

    ctrl = bytearray()
    diff = bytearray()
    extra = bytearray()
    old_pos = 0
    pending_extra = b""
    for seg in segments:
        if seg[0] == "extra":
            pending_extra += new[seg[1]:seg[2]]
            continue
        _, old_start, match_new_start, length = seg
        # One tuple: diff block (the match, zero diff bytes), then
        # the extra bytes before it would come after in the output,
        # so flush extra first as its own tuple with the seek.
        if pending_extra:
            ctrl += offt_encode(0) + offt_encode(len(pending_extra)) \
                + offt_encode(old_start - old_pos)
            extra += pending_extra
            pending_extra = b""
            old_pos = old_start
        elif old_start != old_pos:
            ctrl += offt_encode(0) + offt_encode(0) \
                + offt_encode(old_start - old_pos)
            old_pos = old_start
        ctrl += offt_encode(length) + offt_encode(0) + offt_encode(0)
        diff += bytes(length)
        old_pos += length
    if pending_extra:
        ctrl += offt_encode(0) + offt_encode(len(pending_extra)) \
            + offt_encode(0)
        extra += pending_extra

    ctrl_c = bz2.compress(bytes(ctrl), 9)
    diff_c = bz2.compress(bytes(diff), 9)
    extra_c = bz2.compress(bytes(extra), 9)
    header = b"BSDIFF40" + offt_encode(len(ctrl_c)) \
        + offt_encode(len(diff_c)) + offt_encode(len(new))
    return header + ctrl_c + diff_c + extra_c


def make_patch(old_path, new_path, old, new):
    bsdiff = shutil.which(os.environ.get("BSDIFF", "bsdiff"))
    if bsdiff:
        tmp = new_path + ".bsdiff.tmp"
        subprocess.run([bsdiff, old_path, new_path, tmp], check=True)
        with open(tmp, "rb") as f:
            patch = f.read()
        os.unlink(tmp)
        return patch, "bsdiff"
    return builtin_bsdiff(old, new), "builtin"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--app", required=True)
    ap.add_argument("--version", required=True)
    ap.add_argument("--out-dir", required=True)
    ap.add_argument("--new", action="append", required=True,
                    help="asset_name=path")
    ap.add_argument("--prev", action="append", default=[],
                    help="previous release asset path")
    args = ap.parse_args()

    os.makedirs(args.out_dir, exist_ok=True)
    prevs = []
    for path in args.prev:
        with open(path, "rb") as f:
            data = f.read()
        prevs.append((path, data, sha256(data)))
        print(f"prev {os.path.basename(path)} {len(data)} bytes "
              f"sha256={prevs[-1][2][:12]}...")

    assets = []
    for spec in args.new:
        name, _, path = spec.partition("=")
        with open(path, "rb") as f:
            new = f.read()
        full_sha = sha256(new)
        print(f"new {name} {len(new)} bytes sha256={full_sha[:12]}...")
        deltas = []
        for prev_path, old, old_sha in prevs:
            if old_sha == full_sha:
                print(f"  skip delta from {os.path.basename(prev_path)}: "
                      "identical to new asset")
                continue
            patch, how = make_patch(prev_path, path, old, new)
            rebuilt = apply_patch(old, patch)
            if sha256(rebuilt) != full_sha:
                print(f"ERROR: delta from {prev_path} does not "
                      "reconstruct the new asset", file=sys.stderr)
                return 1
            ratio = len(patch) / len(new)
            print(f"  delta from {os.path.basename(prev_path)} via {how}: "
                  f"{len(patch)} bytes ({ratio:.1%} of full), verified")
            if ratio >= 0.90:
                print("  not listed: not meaningfully smaller")
                continue
            delta_name = f"{name}.from-{old_sha[:12]}.bsdiff"
            with open(os.path.join(args.out_dir, delta_name), "wb") as f:
                f.write(patch)
            deltas.append({
                "from_sha256": old_sha,
                "from_size": len(old),
                "delta_asset": delta_name,
                "delta_sha256": sha256(patch),
                "delta_size": len(patch),
                "algorithm": "bsdiff",
            })
        assets.append({
            "platform": "android",
            "asset_name": name,
            "full_sha256": full_sha,
            "full_size": len(new),
            "deltas": deltas,
        })

    manifest = {
        "schema": 1,
        "app": args.app,
        "version": args.version,
        "assets": assets,
    }
    manifest_path = os.path.join(args.out_dir, "delta-manifest.json")
    with open(manifest_path, "w") as f:
        json.dump(manifest, f, indent=2)
        f.write("\n")
    print(f"wrote {manifest_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
