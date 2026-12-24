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
        hidden: false,
        fullscreenElement: null,
        addEventListener() {},
        querySelectorAll: () => [],
        getElementById: id => els[id] || (els[id] = makeElement()),
        querySelector: sel => (sel === 'meta[name="version"]' ? { content: currentVersion } : null),
        createElement: () => { const el = makeElement(); anchors.push(el); return el; },
        body: { appendChild() {} },
        _els: els
    };
}

// Fixed clock: Mon 2026-12-28 15:00Z = 10:00 AM EST, outside quiet
// hours, so auto-apply tests never depend on when they run.
const FIXED_NOW = Date.parse('2026-12-28T15:00:00Z');
class FakeDate extends Date {
    constructor(...args) { super(...(args.length ? args : [FIXED_NOW])); }
    static now() { return FIXED_NOW; }
}

function makeDevice({ seed = {}, current = '1.2.0', fetchImpl, hosted = false }) {
    const localStorage = makeLocalStorage(seed);
    const anchors = [];
    const document = makeDocument(current, anchors);
    const sessionStorage = makeLocalStorage();
    const location = {
        hostname: hosted ? 'shawnrodis.github.io' : '',
        pathname: hosted ? '/Toolbox/' : '/Toolbox_v1.3.21.html',
        replacedWith: null,
        replace(url) { this.replacedWith = url; }
    };
    const navigator = { connection: {} };
    const windowStub = { scrollY: 0, scrollTo() {} };
    const device = { localStorage, sessionStorage, document, location,
        calls: [], anchors, objectUrls: [], installedAtSave: [] };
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
        'location', 'navigator', 'sessionStorage', 'window', 'Date',
        chunk + '\n;return { updateCompareVersions, updateVersionParts, updateIsAvailable,' +
        ' updatePickAssets, updateBannerVisible, updatePatchAvailable,' +
        ' updateAssetFingerprint, updateRunCheck, updateDownloadNow,' +
        ' updateReinstallNow, updateCheckNow, updateDismissBanner, toolboxVersion,' +
        ' updateCheckDelayMs, updateAutoWanted, updateAutoDeferredReason,' +
        ' updateQuietHours, updateDownloadDeferredReason,' +
        ' updateApplyDeferredReason, updateChangelogExcerpt,' +
        ' updateIsHostedPages, updateMaybeAutoApply };'
    );
    device.api = factory(localStorage, document, fetchStub, urlStub,
        globalThis.crypto, globalThis.Blob, location, navigator,
        sessionStorage, windowStub, FakeDate);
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
    await waitFor(() => d.document._els['update-status'].textContent.includes('could not be verified'));
    check('auto download unverified: nothing applied, status says so', true);
    check('diagnostics line has version + last check + result',
        d.document._els['diag-update-line'].textContent.includes('Toolbox v1.2.0') &&
        d.document._els['diag-update-line'].textContent.includes('update v9.9.9 available'));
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
    await waitFor(() => d.document._els['update-status'].textContent.includes('could not be verified'));
    check('patched build auto-attempt unverified: stays on current build', true);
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
    // v1.3.22: the verified patched build is saved automatically,
    // with no button press. It is not marked installed until opened.
    await waitFor(() => d.anchors.length === 1);
    check('auto-save with no press, verified bytes, asset name',
        d.anchors[0].href === 'blob:stub-1' &&
        d.anchors[0].download === 'Toolbox_v1.3.21.html' && d.anchors[0].clicked &&
        d.objectUrls.length === 1 && d.objectUrls[0].size === payload.byteLength);
    check('auto-save does not mark the build installed',
        d.localStorage.getItem('toolbox_update_installed_fingerprint') === oldFp);
    await waitFor(() => d.document._els['update-status'].textContent.includes('open it to finish'));
    check('status states the browser limit plainly', true);
    // The manual button remains and still works.
    let prevented = false;
    const ok = await d.api.updateDownloadNow({ preventDefault: () => { prevented = true; } });
    check('download click is intercepted', prevented);
    check('verified manual download reports success', ok === true);
    check('manual save is a second verified save',
        d.anchors.length === 2 && d.anchors[1].href === 'blob:stub-2');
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
    await waitFor(() => d2.document._els['update-status'].textContent.includes('could not be verified'));
    check('auto mismatch saves nothing (rollback: stay on current build)',
        d2.anchors.length === 0);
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
    await waitFor(() => d3.anchors.length === 1); // automatic save first
    await d3.api.updateReinstallNow();
    check('reinstall saves the verified file again (manual bypass)',
        d3.anchors.length === 2 && d3.anchors[1].href === 'blob:stub-2' &&
        d3.anchors[1].download === 'Toolbox_v1.3.21.html');
    check('reinstall records the fingerprint only after saving',
        d3.installedAtSave[0] === oldFp &&
        d3.localStorage.getItem('toolbox_update_installed_fingerprint') === newFp);
}

// ---------------------------------------------------------------- U8
console.log('U8: automatic scheduling / decision / quiet (v1.3.22)');
{
    const d = makeDevice({ fetchImpl: async () => jsonRes(FIXTURE) });
    const delay = d.api.updateCheckDelayMs;
    check('success delay is ~4h + jitter',
        delay(0, 0) === 4 * 3600e3 && delay(0, 1) === 4.5 * 3600e3);
    check('failure backoff doubles to the cadence',
        delay(1, 0) === 1800e3 && delay(2, 0) === 3600e3 &&
        delay(3, 0) === 7200e3 && delay(20, 0) === 4 * 3600e3);
    const info = { version: '9.9.9', htmlUrl: 'https://example.com/x.html',
        fingerprint: 'Toolbox_v9.9.9.html|1|t|sha256:abc' };
    check('auto wanted for undismissed newer',
        d.api.updateAutoWanted('1.2.0', info, null, null, null, null, 0, FIXED_NOW));
    check('banner dismissal stops auto for that version',
        !d.api.updateAutoWanted('1.2.0', info, '9.9.9', null, null, null, 0, FIXED_NOW));
    check('recent auto attempt backs off that exact build',
        !d.api.updateAutoWanted('1.2.0', info, null, null, null,
            info.fingerprint, FIXED_NOW - 3600e3, FIXED_NOW));
    check('attempt backoff expires after a day',
        d.api.updateAutoWanted('1.2.0', info, null, null, null,
            info.fingerprint, FIXED_NOW - 25 * 3600e3, FIXED_NOW));
    const reason = d.api.updateAutoDeferredReason;
    check('deferred: hidden/fullscreen/quiet/save-data/2g/low battery',
        !!reason({ hidden: true }) && !!reason({ fullscreen: true }) &&
        !!reason({ quiet: true }) && !!reason({ saveData: true }) &&
        !!reason({ effectiveType: '2g' }) &&
        !!reason({ batteryLevel: 0.1, charging: false }));
    check('not deferred: visible, charged or unknown battery',
        reason({}) === null &&
        reason({ batteryLevel: 0.1, charging: true }) === null &&
        reason({ batteryLevel: null }) === null);
    const q = iso => d.api.updateQuietHours(new Date(iso));
    check('quiet hours Tue-Sat 12:30-21:00 ET',
        q('2026-12-24T18:00:00Z') === true &&   // Thu 1 PM EST
        q('2026-12-24T17:29:00Z') === false &&  // Thu 12:29 PM
        q('2026-12-25T02:00:00Z') === false &&  // Thu 9 PM
        q('2026-12-28T18:00:00Z') === false &&  // Mon 1 PM
        q('2026-12-26T18:00:00Z') === true);    // Sat 1 PM
    check('fullscreen/quiet defer only applying, never downloading',
        d.api.updateDownloadDeferredReason({ fullscreen: true, quiet: true }) === null &&
        !!d.api.updateApplyDeferredReason({ fullscreen: true }) &&
        !!d.api.updateApplyDeferredReason({ quiet: true }) &&
        d.api.updateApplyDeferredReason({}) === null);
    check('changelog excerpt strips markdown',
        d.api.updateChangelogExcerpt("## What's new\n**Faster** [sync](https://x).") ===
            "What's new Faster sync.");
    check('hosted Pages detection',
        d.api.updateIsHostedPages({ hostname: 'shawnrodis.github.io', pathname: '/Toolbox/' }) &&
        !d.api.updateIsHostedPages({ hostname: '', pathname: '/Toolbox_v1.3.22.html' }));
}

// ---------------------------------------------------------------- U9
console.log('U9: hosted auto-apply reloads into the verified build');
{
    const payload = new TextEncoder().encode('<html>new Toolbox</html>');
    const sha = createHash('sha256').update(payload).digest('hex');
    const oldFp = 'Toolbox_v1.3.21.html|100|2026-12-19T00:00:00Z|sha256:aaa';
    const newFp = 'Toolbox_v1.3.21.html|' + payload.byteLength +
        '|2026-12-20T00:00:00Z|sha256:' + sha;
    const rel = {
        tag_name: 'v1.3.21', html_url: 'https://example.com/rel',
        published_at: '2026-12-20T00:00:00Z', body: '## Notes\nAutomatic updates.',
        assets: [{ name: 'Toolbox_v1.3.21.html', size: payload.byteLength,
            updated_at: '2026-12-20T00:00:00Z', digest: 'sha256:' + sha,
            browser_download_url: 'https://example.com/Toolbox_v1.3.21.html' }]
    };
    const bufRes = bytes => ({ ok: true, status: 200,
        arrayBuffer: async () => bytes.buffer.slice(
            bytes.byteOffset, bytes.byteOffset + bytes.byteLength) });
    const d = makeDevice({
        current: '1.3.21', hosted: true,
        seed: { toolbox_update_installed_fingerprint: oldFp },
        fetchImpl: async url => {
            if (url.includes('api.github.com')) return jsonRes(rel);
            if (url === 'https://shawnrodis.github.io/Toolbox/') return bufRes(payload);
            throw new Error('CORS blocked');
        }
    });
    await waitFor(() => d.location.replacedWith !== null);
    check('reloads to cache-busted hosted page with no press',
        d.location.replacedWith ===
            'https://shawnrodis.github.io/Toolbox/?v=1.3.21-' + sha.slice(0, 12));
    check('installed fingerprint + first-launch watch recorded',
        d.localStorage.getItem('toolbox_update_installed_fingerprint') === newFp &&
        d.localStorage.getItem('toolbox_update_first_launch_fp') === newFp);
    check('place snapshot saved for restore',
        d.sessionStorage.getItem('toolbox_update_restore_state') !== null);
    check('changelog stored for the after-update note',
        d.localStorage.getItem('toolbox_update_changelog') === 'Notes Automatic updates.');
    check('no file save on the hosted copy', d.anchors.length === 0);
}

console.log(failures === 0 ? '\nALL PASS' : '\n' + failures + ' FAILURE(S)');
process.exit(failures === 0 ? 0 : 1);
