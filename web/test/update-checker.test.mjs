// v1.2.0 — web edition update-checker tests.
//
// Same harness style as sync-api-keys.test.mjs: extract the real
// "Toolbox Update Checker" block from web/Toolbox.html and evaluate
// it against stubbed localStorage / document / fetch, then drive the
// REAL functions: version comparison, GitHub asset picking,
// per-version banner dismissal, a full check round trip
// (auto-check on load, then a failing manual check), same-version
// patch detection, and the checksum-verified download.
//
// Run: node web/test/update-checker.test.mjs   (exit code 0 = pass)

import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';
import { createHash } from 'node:crypto';

const html = readFileSync(join(dirname(fileURLToPath(import.meta.url)), '..', 'Toolbox.html'), 'utf8');
const BEGIN = '/* ============ Toolbox Update Checker : BEGIN ============ */';
const END = '/* ============ Toolbox Update Checker : END ============ */';
const chunk = html.slice(html.indexOf(BEGIN), html.indexOf(END) + END.length);
if (!chunk.includes('function updatePickAssets')) {
    throw new Error('update chunk extraction failed (updatePickAssets not found)');
}

let failures = 0;
function check(name, cond) {
    console.log((cond ? '  ok  ' : ' FAIL ') + name);
    if (!cond) failures++;
}
async function waitFor(cond, ms = 5000) {
    const t0 = Date.now();
    while (!cond()) {
        if (Date.now() - t0 > ms) throw new Error('waitFor timeout');
        await new Promise(r => setTimeout(r, 10));
    }
}

function makeLocalStorage(seed) {
    const map = new Map(Object.entries(seed || {}));
    return {
        getItem: k => (map.has(k) ? map.get(k) : null),
        setItem: (k, v) => { map.set(k, String(v)); },
        removeItem: k => { map.delete(k); },
        _map: map
    };
}

function makeElement() {
    const classes = new Set();
    return {
        textContent: '', href: '', download: '', clicked: false, removed: false,
        click() { this.clicked = true; },
        remove() { this.removed = true; },
        classList: {
            add: c => classes.add(c),
            remove: c => classes.delete(c),
            contains: c => classes.has(c)
        },
        _classes: classes
    };
}

function makeDocument(currentVersion, anchors) {
    const els = {};
    return {
        getElementById: id => els[id] || (els[id] = makeElement()),
        querySelector: sel => (sel === 'meta[name="version"]' ? { content: currentVersion } : null),
        createElement: () => { const el = makeElement(); anchors.push(el); return el; },
        body: { appendChild() {} },
        _els: els
    };
}

function makeDevice({ seed = {}, current = '1.2.0', fetchImpl }) {
    const localStorage = makeLocalStorage(seed);
    const anchors = [];
    const document = makeDocument(current, anchors);
    const device = { localStorage, document, calls: [], anchors, objectUrls: [],
        installedAtSave: [] };
    const urlStub = {
        createObjectURL: blob => {
            device.objectUrls.push(blob);
            // What the installed fingerprint was at the moment of
            // saving: it may only be recorded after this point.
            device.installedAtSave.push(
                localStorage.getItem('toolbox_update_installed_fingerprint'));
            return 'blob:stub-' + device.objectUrls.length;
        },
        revokeObjectURL: () => {}
    };
    const fetchStub = async (url, opts = {}) => {
        device.calls.push({ url: String(url), method: opts.method || 'GET' });
        return fetchImpl(String(url), opts, device);
    };
    const factory = new Function(
        'localStorage', 'document', 'fetch', 'URL', 'crypto', 'Blob',
        chunk + '\n;return { updateCompareVersions, updateVersionParts, updateIsAvailable,' +
        ' updatePickAssets, updateBannerVisible, updatePatchAvailable,' +
        ' updateAssetFingerprint, updateRunCheck, updateDownloadNow,' +
        ' updateReinstallNow, updateCheckNow, updateDismissBanner, toolboxVersion };'
    );
    device.api = factory(localStorage, document, fetchStub, urlStub,
        globalThis.crypto, globalThis.Blob);
    return device;
}

const jsonRes = (obj, status = 200) => ({
    ok: status >= 200 && status < 300, status, json: async () => obj
});

const FIXTURE = {
    tag_name: 'v9.9.9',
    html_url: 'https://github.com/shawnrodis/toolbox/releases/tag/v9.9.9',
    assets: [
        { name: 'Other_v1.0.0.apk', browser_download_url: 'https://example.com/other.apk' },
        { name: 'Toolbox_v9.9.9.apk', browser_download_url: 'https://example.com/Toolbox_v9.9.9.apk' },
        { name: 'Toolbox_v9.9.9.html', size: 123, updated_at: '2026-12-19T00:00:00Z', digest: 'sha256:abc', browser_download_url: 'https://example.com/Toolbox_v9.9.9.html' },
        { name: 'checksums.txt', browser_download_url: 'https://example.com/checksums.txt' }
    ]
};

// ---------------------------------------------------------------- U1
console.log('U1: version comparison');
{
    const d = makeDevice({ fetchImpl: async () => jsonRes(FIXTURE) });
    const c = d.api.updateCompareVersions;
    check('equal', c('1.2.0', '1.2.0') === 0);
    check('v-prefix ignored', c('v1.2.0', '1.2.0') === 0 && c('1.2.0', 'V1.2.0') === 0);
    check('older/newer', c('1.1.1', '1.2.0') < 0 && c('1.2.0', '1.1.1') > 0);
    check('numeric not lexicographic', c('1.10.0', '1.9.0') > 0);
    check('partial pads with zero', c('1.2', '1.2.0') === 0 && c('2', '1.9.9') > 0);
    check('prerelease suffix does not crash', c('1.2.0-beta', '1.2.0') === 0);
    check('garbage does not crash', JSON.stringify(d.api.updateVersionParts('abc')) === '[0]');
    check('current version read from meta stamp', d.api.toolboxVersion() === '1.2.0');
    check('isAvailable strictly newer only',
        d.api.updateIsAvailable('1.2.0', '1.2.1') === true &&
        d.api.updateIsAvailable('1.2.0', '1.2.0') === false &&
        d.api.updateIsAvailable('1.2.0', null) === false);
}

// ---------------------------------------------------------------- U2
console.log('U2: GitHub release parsing / asset picking');
{
    const d = makeDevice({ fetchImpl: async () => jsonRes(FIXTURE) });
    const info = d.api.updatePickAssets(FIXTURE);
    check('version stripped of v', info.version === '9.9.9');
    check('apk picked by name (not the Other_ decoy first in list)',
        info.apkUrl === 'https://example.com/Toolbox_v9.9.9.apk');
    check('html picked by name', info.htmlUrl === 'https://example.com/Toolbox_v9.9.9.html');
    check('release page from html_url', info.releaseUrl === FIXTURE.html_url);
    const decoy = d.api.updatePickAssets({
        tag_name: 'v1.3.21',
        assets: [
            { name: 'Toolbox_v1.3.20.apk', browser_download_url: 'https://example.com/old.apk' },
            { name: 'Toolbox_v9.9.9.html', size: 1, updated_at: 't', digest: 'sha256:old',
              browser_download_url: 'https://example.com/wrong.html' },
            { name: 'Toolbox_v1.3.21.html', size: 124, updated_at: '2026-12-20T00:00:00Z',
              digest: 'sha256:def', browser_download_url: 'https://example.com/Toolbox_v1.3.21.html' },
            { name: 'Toolbox_v1.3.21.0.html', browser_download_url: 'https://example.com/near.html' }
        ]
    });
    check('only exact-version assets are picked',
        decoy.apkUrl === null &&
        decoy.htmlUrl === 'https://example.com/Toolbox_v1.3.21.html' &&
        decoy.fingerprint === 'Toolbox_v1.3.21.html|124|2026-12-20T00:00:00Z|sha256:def');
    const bare = d.api.updatePickAssets({ tag_name: 'v1.0.1', assets: [] });
    check('no assets -> null urls', bare.apkUrl === null && bare.htmlUrl === null);
    check('missing tag -> null', d.api.updatePickAssets({ assets: [] }) === null);
}

// ---------------------------------------------------------------- U3
console.log('U3: banner dismissal rules');
{
    const d = makeDevice({ fetchImpl: async () => jsonRes(FIXTURE) });
    const b = d.api.updateBannerVisible;
    check('banner for undismissed newer', b('1.2.0', '9.9.9', null) === true);
    check('banner hidden once that version dismissed', b('1.2.0', '9.9.9', '9.9.9') === false);
    check('older dismissal does not hide a newer version', b('1.2.0', '9.9.9', '9.9.8') === true);
    check('no banner when up to date', b('9.9.9', '9.9.9', null) === false);
}

// ---------------------------------------------------------------- U4
console.log('U4: auto-check on load populates state; manual failure is reported; dismiss hides banner');
{
    let fail = false;
    const d = makeDevice({
        fetchImpl: async () => {
            if (fail) throw new Error('network down');
            return jsonRes(FIXTURE);
        }
    });
    // updateInit() already ran during evaluation: the auto-check fires.
    await waitFor(() => d.localStorage.getItem('toolbox_update_latest_version') === '9.9.9');
    check('auto-check hit the GitHub latest-release endpoint',
        d.calls.some(c => c.url === 'https://api.github.com/repos/shawnrodis/toolbox/releases/latest'));
    check('html asset url cached', d.localStorage.getItem('toolbox_update_html_url') === 'https://example.com/Toolbox_v9.9.9.html');
    await waitFor(() => d.document._els['update-status'].textContent === 'Update available: v9.9.9');
    check('status shows the available update', true);
    check('download button points at the html asset',
        d.document._els['update-download'].href === 'https://example.com/Toolbox_v9.9.9.html');
    check('banner visible', !d.document._els['update-banner']._classes.has('hidden'));

    d.api.updateDismissBanner();
    check('dismissal recorded', d.localStorage.getItem('toolbox_update_dismissed') === '9.9.9');
    check('banner hidden after dismiss', d.document._els['update-banner']._classes.has('hidden'));

    fail = true;
    d.api.updateCheckNow(); // manual check must surface the error
    await waitFor(() => d.document._els['update-status'].textContent.includes("Couldn't check"));
    check('manual check failure is reported plainly', true);
}

// ---------------------------------------------------------------- U5
console.log('U5: check on every opening');
{
    const d = makeDevice({
        seed: { toolbox_update_last_check: String(Date.now()) },
        fetchImpl: async () => jsonRes(FIXTURE)
    });
    await waitFor(() => d.calls.length > 0);
    check('fetch runs even with a fresh last-check stamp', d.calls.length > 0);
}

// ---------------------------------------------------------------- U6
console.log('U6: same-version patch detection (v1.3.21)');
{
    const fp = v => 'Toolbox_v' + v + '.html|123|2026-12-19T00:00:00Z|sha256:abc';
    const patchedFp = 'Toolbox_v1.3.21.html|124|2026-12-20T00:00:00Z|sha256:def';
    const rel = f => ({
        tag_name: 'v1.3.21',
        html_url: 'https://example.com/rel',
        assets: [{ name: 'Toolbox_v1.3.21.html', size: 124,
            updated_at: '2026-12-20T00:00:00Z', digest: 'sha256:def',
            browser_download_url: 'https://example.com/Toolbox_v1.3.21.html' }]
    });
    // Baseline: first same-version check records the asset, no banner.
    const base = makeDevice({ current: '1.3.21', fetchImpl: async () => jsonRes(rel()) });
    await waitFor(() => base.localStorage.getItem('toolbox_update_installed_fingerprint') === patchedFp);
    check('baseline fingerprint recorded', true);
    check('no banner on baseline', base.document._els['update-banner']._classes.has('hidden'));
    // Installed older build of same version: patch offered.
    const d = makeDevice({
        current: '1.3.21',
        seed: { toolbox_update_installed_fingerprint: fp('1.3.21') },
        fetchImpl: async () => jsonRes(rel())
    });
    await waitFor(() => d.document._els['update-status'].textContent.includes('Patched build'));
    check('patched build status shown', true);
    check('banner visible for patch', !d.document._els['update-banner']._classes.has('hidden'));
    check('download points at patched html',
        d.document._els['update-download'].href === 'https://example.com/Toolbox_v1.3.21.html');
    d.api.updateDismissBanner();
    check('dismissal is per exact asset',
        d.localStorage.getItem('toolbox_update_dismissed_patch') === patchedFp);
    check('banner hidden after patch dismiss', d.document._els['update-banner']._classes.has('hidden'));
    // Pure rules.
    const info = d.api.updatePickAssets(rel());
    check('fingerprint is name|size|updated_at|digest', info.fingerprint === patchedFp);
    check('same fingerprint is not a patch',
        d.api.updatePatchAvailable('1.3.21', info, patchedFp, null) === false);
    check('dismissed asset stays quiet',
        d.api.updatePatchAvailable('1.3.21', info, fp('1.3.21'), patchedFp) === false);
    check('installed fingerprint from another version is not a patch',
        d.api.updatePatchAvailable('1.3.21', info, fp('1.3.20'), null) === false);
    check('newer version is an update, not a patch',
        d.api.updatePatchAvailable('1.3.20', info, fp('1.3.20'), null) === false);
}


// ---------------------------------------------------------------- U7
console.log('U7: verified download (size + SHA-256 vs fingerprint)');
{
    const payload = new TextEncoder().encode('<html>patched Toolbox</html>');
    const sha = createHash('sha256').update(payload).digest('hex');
    const oldFp = 'Toolbox_v1.3.21.html|100|2026-12-19T00:00:00Z|sha256:aaa';
    const newFp = 'Toolbox_v1.3.21.html|' + payload.byteLength +
        '|2026-12-20T00:00:00Z|sha256:' + sha;
    const rel = {
        tag_name: 'v1.3.21',
        html_url: 'https://example.com/rel',
        assets: [{ name: 'Toolbox_v1.3.21.html', size: payload.byteLength,
            updated_at: '2026-12-20T00:00:00Z', digest: 'sha256:' + sha,
            browser_download_url: 'https://example.com/Toolbox_v1.3.21.html' }]
    };
    const bufRes = bytes => ({ ok: true, status: 200,
        arrayBuffer: async () => bytes.buffer.slice(
            bytes.byteOffset, bytes.byteOffset + bytes.byteLength) });
    const PAGES = 'https://shawnrodis.github.io/Toolbox/';

    // Asset URL fetch is blocked (no CORS headers on that host);
    // the Pages copy verifies, is saved via object URL, and only
    // then becomes the installed fingerprint.
    const d = makeDevice({
        current: '1.3.21',
        seed: { toolbox_update_installed_fingerprint: oldFp },
        fetchImpl: async url => {
            if (url.includes('api.github.com')) return jsonRes(rel);
            if (url === PAGES) return bufRes(payload);
            throw new Error('CORS blocked');
        }
    });
    await waitFor(() => d.document._els['update-status'].textContent.includes('Patched build'));
    let prevented = false;
    const ok = await d.api.updateDownloadNow({ preventDefault: () => { prevented = true; } });
    check('download click is intercepted', prevented);
    check('verified download reports success', ok === true);
    check('saved through an object URL with the asset name',
        d.anchors.length === 1 && d.anchors[0].href === 'blob:stub-1' &&
        d.anchors[0].download === 'Toolbox_v1.3.21.html' && d.anchors[0].clicked);
    check('saved blob is the verified bytes', d.objectUrls.length === 1 &&
        d.objectUrls[0].size === payload.byteLength);
    check('installed fingerprint was still the old build at save time',
        d.installedAtSave[0] === oldFp);
    check('installed fingerprint recorded after the verified save',
        d.localStorage.getItem('toolbox_update_installed_fingerprint') === newFp);
    check('status says checksum verified',
        d.document._els['update-status'].textContent.includes('checksum verified'));

    // Same size, wrong bytes: nothing is saved as verified, the
    // plain download runs, and the fingerprint is left alone.
    const wrong = new TextEncoder().encode('<html>patched ToolboX</html>');
    const d2 = makeDevice({
        current: '1.3.21',
        seed: { toolbox_update_installed_fingerprint: oldFp },
        fetchImpl: async url => {
            if (url.includes('api.github.com')) return jsonRes(rel);
            if (url === PAGES) return bufRes(wrong);
            throw new Error('CORS blocked');
        }
    });
    await waitFor(() => d2.document._els['update-status'].textContent.includes('Patched build'));
    const ok2 = await d2.api.updateDownloadNow({ preventDefault: () => {} });
    check('mismatched download is not verified', ok2 === false);
    check('no object URL save on mismatch', d2.objectUrls.length === 0);
    check('plain download runs on mismatch',
        d2.anchors.length === 1 &&
        d2.anchors[0].href === 'https://example.com/Toolbox_v1.3.21.html' &&
        d2.anchors[0].clicked);
    check('installed fingerprint untouched on mismatch',
        d2.localStorage.getItem('toolbox_update_installed_fingerprint') === oldFp);
    check('status explains the unverified download',
        d2.document._els['update-status'].textContent.includes('Could not verify'));

    // Reinstall takes the same verified path.
    const d3 = makeDevice({
        current: '1.3.21',
        seed: { toolbox_update_installed_fingerprint: oldFp },
        fetchImpl: async url => {
            if (url.includes('api.github.com')) return jsonRes(rel);
            if (url === PAGES) return bufRes(payload);
            throw new Error('CORS blocked');
        }
    });
    await waitFor(() => d3.document._els['update-status'].textContent.includes('Patched build'));
    await d3.api.updateReinstallNow();
    check('reinstall saves the verified file',
        d3.anchors.length === 1 && d3.anchors[0].href === 'blob:stub-1' &&
        d3.anchors[0].download === 'Toolbox_v1.3.21.html');
    check('reinstall records the fingerprint only after saving',
        d3.installedAtSave[0] === oldFp &&
        d3.localStorage.getItem('toolbox_update_installed_fingerprint') === newFp);
}

console.log(failures === 0 ? '\nALL PASS' : '\n' + failures + ' FAILURE(S)');
process.exit(failures === 0 ? 0 : 1);
