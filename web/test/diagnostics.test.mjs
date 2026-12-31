// Diagnostics log — web edition tests.
//
// Extracts the real "Toolbox Diagnostics" block from web/Toolbox.html
// and evaluates it against stubbed localStorage / document / window,
// then drives the REAL functions: default-on toggle, ring-buffer cap,
// repeat de-dupe, sanitising (no keys/tokens/passwords, no URL query
// strings), toggle off/on, copy text, clear, error handlers, and the
// storage-key hygiene lists (toggle in SYNC_KEYS + Reset list + reset
// dialog; the log itself never syncs).
//
// Run: node web/test/diagnostics.test.mjs   (exit code 0 = pass)

import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

const html = readFileSync(join(dirname(fileURLToPath(import.meta.url)), '..', 'Toolbox.html'), 'utf8');
const BEGIN = '/* ============ Toolbox Diagnostics : BEGIN ============ */';
const END = '/* ============ Toolbox Diagnostics : END ============ */';
const chunk = html.slice(html.indexOf(BEGIN), html.indexOf(END) + END.length);
if (!chunk.includes('function diagLog')) {
    throw new Error('diagnostics chunk extraction failed (diagLog not found)');
}

let failures = 0;
function check(name, cond) {
    console.log((cond ? '  ok  ' : ' FAIL ') + name);
    if (!cond) failures++;
}

function makeDevice(seed = {}) {
    const map = new Map(Object.entries(seed));
    const localStorage = {
        getItem: k => (map.has(k) ? map.get(k) : null),
        setItem: (k, v) => { map.set(k, String(v)); },
        removeItem: k => { map.delete(k); },
        _map: map
    };
    const els = {};
    const document = {
        getElementById: id => els[id] || (els[id] = { textContent: '' }),
        querySelector: sel => (sel === 'meta[name="version"]' ? { content: '1.3.21' } : null),
        addEventListener() {},
        createElement: () => ({ style: {}, select() {}, remove() {} }),
        body: { appendChild() {} },
        execCommand: () => true
    };
    const handlers = {};
    const window = { addEventListener: (ev, fn) => { handlers[ev] = fn; } };
    const navigator = { clipboard: { writeText: async t => { device.copied = t; } } };
    const device = { localStorage, document, window, navigator, handlers, copied: null, toasts: [] };
    const showToast = m => device.toasts.push(m);
    const fn = new Function(
        'localStorage', 'document', 'window', 'navigator', 'showToast',
        chunk + '\n;return { diagLog, diagEnabled, diagToggle, diagCopy, diagClear,' +
        ' diagText, diagSanitize, diagLoad, diagSendUrl, diagShortFingerprint, diagHealthLine,' +
        ' diagRecentErrorCount, diagClockSkewMs, diagPreUpdateWarnings, diagStallShouldLog,' +
        ' diagPlatform, DIAG_KEY, DIAG_LOG_KEY, DIAG_CAP };'
    );
    device.api = fn(localStorage, document, window, navigator, showToast);
    return device;
}

// Default on + startup line.
{
    const d = makeDevice();
    check('logging defaults on', d.api.diagEnabled() === true);
    const log = d.localStorage.getItem('toolbox_diagnostics_log') || '';
    check('startup line recorded with version', log.includes('startup: Toolbox web v1.3.21'));
    check('error handler registered', typeof d.handlers.error === 'function');
    check('unhandledrejection handler registered', typeof d.handlers.unhandledrejection === 'function');
    d.handlers.error({ message: 'boom', filename: '/home/user/Toolbox.html', lineno: 42, colno: 7 });
    d.handlers.unhandledrejection({ reason: new Error('nope') });
    const log2 = d.localStorage.getItem('toolbox_diagnostics_log') || '';
    check('window error recorded with line only', log2.includes('[error] boom at line 42:7'));
    check('raw filename never logged', !log2.includes('/home/user'));
    check('crash download outcome logged', log2.includes('crash report download'));
    check('unhandled rejection recorded', log2.includes('unhandled rejection: nope'));
}

// Sanitising: secrets and URL query strings never land in the log.
{
    const d = makeDevice();
    const s = d.api.diagSanitize(
        'fetch https://api.example.com/x?key=SECRET1&token=SECRET2 failed token=SECRET3 password: SECRET4'
    );
    check('URL query stripped', !s.includes('SECRET1') && !s.includes('SECRET2'));
    check('token redacted', !s.includes('SECRET3'));
    check('password redacted', !s.includes('SECRET4'));
    check('whole URL dropped, host included',
        !s.includes('api.example.com') && s.includes('[url]'));
}

// De-dupe + cap.
{
    const d = makeDevice();
    d.api.diagLog('error', 'sync push failed: HTTP 500');
    d.api.diagLog('error', 'sync push failed: HTTP 500');
    const lines = (d.localStorage.getItem('toolbox_diagnostics_log') || '').split('\n');
    check('identical repeat within 30s recorded once',
        lines.filter(l => l.includes('HTTP 500')).length === 1);
    for (let i = 0; i < 3000; i++) d.api.diagLog('info', 'entry ' + i + ' ' + 'x'.repeat(120));
    const raw = d.localStorage.getItem('toolbox_diagnostics_log') || '';
    check('ring buffer capped at 256 KB', raw.length <= d.api.DIAG_CAP);
    check('newest entry kept', raw.includes('entry 2999'));
    check('oldest entries dropped', !raw.includes('entry 0 '));
}

// Toggle off stops logging; copy + clear work.
{
    const d = makeDevice();
    d.api.diagToggle(); // off
    check('toggle persists off', d.localStorage.getItem('toolbox_diagnostics') === 'off');
    check('enabled() false when off', d.api.diagEnabled() === false);
    const before = d.localStorage.getItem('toolbox_diagnostics_log') || '';
    d.api.diagLog('info', 'should not appear');
    check('nothing logged while off',
        (d.localStorage.getItem('toolbox_diagnostics_log') || '') === before);
    d.api.diagToggle(); // on again
    check('toggle persists on', d.localStorage.getItem('toolbox_diagnostics') === 'on');
    await d.api.diagCopy();
    check('copy includes header + entries',
        d.copied.includes('Toolbox diagnostics log') && d.copied.includes('startup:'));
    d.api.diagClear();
    check('clear empties the stored log',
        d.localStorage.getItem('toolbox_diagnostics_log') === null);
    check('copy after clear says empty', d.api.diagText().includes('(log is empty)'));
}

// Send log: prefilled GitHub issue URL, sanitised + truncated.
{
    const d = makeDevice();
    for (let i = 0; i < 400; i++) d.api.diagLog('info', 'send entry ' + i + ' ' + 'y'.repeat(80));
    d.api.diagLog('error', 'fetch https://sync.example.com/x?token=<redacted> failed');
    const url = d.api.diagSendUrl();
    check('send url targets Toolbox issues/new',
        url.startsWith('https://github.com/shawnrodis/Toolbox/issues/new?title='));
    check('send url length capped', url.length <= 7000);
    const body = decodeURIComponent(url.split('&body=')[1]);
    check('send body keeps the newest line', body.includes('send entry 399'));
    check('send body drops oldest lines', !body.includes('send entry 0 '));
    check('send body sanitised (no host/secret)',
        !body.includes('sync.example.com') && !body.includes('SECRET9'));
    check('send body asks for a description + review',
        body.includes('Describe the problem') && body.includes('review before'));
    check('Settings card has Send log button', html.includes('onclick="diagSend()"'));
}

// Instrumentation helpers: short fingerprint + coarse platform.
{
    const d = makeDevice();
    check('short fingerprint keeps name + 12 hex',
        d.api.diagShortFingerprint('Toolbox_v1.3.22.apk|123|2026-12-27|sha256:abcdef0123456789')
            === 'Toolbox_v1.3.22.apk@abcdef012345');
    check('short fingerprint of none', d.api.diagShortFingerprint(null) === 'none');
    check('platform is coarse (no UA string)',
        !d.api.diagPlatform().includes('Mozilla'));
    check('pagehide handler registered', typeof d.handlers.pagehide === 'function');
    d.handlers.pagehide({ persisted: false });
    const log = d.localStorage.getItem('toolbox_diagnostics_log') || '';
    check('session end recorded on pagehide', log.includes('session end: pagehide'));
}

// Health summary first line + pre-update warnings + stall watchdog.
{
    const d = makeDevice({ toolbox_update_last_result: 'up to date' });
    d.api.diagLog('error', 'recent boom');
    const text = d.api.diagText();
    const first = text.split('\n')[0];
    check('health line is first in copied log', first.startsWith('health: app=Toolbox'));
    check('health line has version/os/uptime/update/errors',
        first.includes('version=1.3.21') && first.includes('os=') &&
        /uptime=\d+s/.test(first) && first.includes('update=up-to-date') &&
        first.includes('errorsLastHour=1'));
    for (let i = 0; i < 400; i++) d.api.diagLog('info', 'send entry ' + i + ' ' + 'y'.repeat(80));
    const body = decodeURIComponent(d.api.diagSendUrl().split('&body=')[1]);
    check('send log keeps health line first under truncation',
        body.includes('health: app=Toolbox') &&
        body.indexOf('health: app=Toolbox') < body.indexOf('send entry 399'));
    check('clock skew from Date header',
        d.api.diagClockSkewMs(new Date(1000000).toUTCString(), 1005000) === 5000);
    check('clock skew unknown without header', d.api.diagClockSkewMs(null, 1) === null);
    check('pre-update ok when disk + clock fine',
        d.api.diagPreUpdateWarnings(500 * 1048576, 42 * 1048576, 1000).length === 0);
    check('pre-update warns low disk',
        d.api.diagPreUpdateWarnings(50 * 1048576, 42 * 1048576, 0).length === 1);
    check('pre-update warns clock skew',
        d.api.diagPreUpdateWarnings(null, 0, 10 * 60000).length === 1);
    check('stall watchdog threshold/hidden/dedupe',
        d.api.diagStallShouldLog(2600, false, false) === true &&
        d.api.diagStallShouldLog(2500, false, false) === false &&
        d.api.diagStallShouldLog(9000, true, false) === false &&
        d.api.diagStallShouldLog(9000, false, true) === false);
    check('no new storage keys from health line',
        [...d.localStorage._map.keys()].every(k =>
            ['toolbox_diagnostics_log', 'toolbox_update_last_result'].includes(k)));
}

// Storage-key hygiene: toggle in all three lists, log never syncs.
{
    const syncKeys = html.slice(html.indexOf('const SYNC_KEYS'), html.indexOf('];', html.indexOf('const SYNC_KEYS')));
    check('toolbox_diagnostics in SYNC_KEYS', syncKeys.includes("'toolbox_diagnostics'"));
    check('toolbox_diagnostics_log NOT in SYNC_KEYS', !syncKeys.includes('toolbox_diagnostics_log'));
    const reset = html.slice(html.indexOf('async function resetSettings()'),
        html.indexOf('/* ============ Toolbox Self-Hosted Sync'));
    check('toggle in reset key-clear list', reset.includes("'toolbox_diagnostics'"));
    check('log in reset key-clear list', reset.includes("'toolbox_diagnostics_log'"));
    check('reset dialog mentions diagnostics', reset.includes('Diagnostics setting & log'));
    check('toolbox_haptics in SYNC_KEYS', syncKeys.includes("'toolbox_haptics'"));
    check('haptics in reset key-clear list', reset.includes("'toolbox_haptics'"));
    check('reset dialog mentions haptics', reset.includes('sound, haptics'));
    check('firebase sign-in in reset key-clear list',
        reset.includes("'toolbox_sync_fb_refresh'") && reset.includes("'toolbox_sync_provider'"));
    check('Settings card has Copy log button', html.includes('onclick="diagCopy()"'));
    check('Settings card has logging toggle', html.includes('id="settings-diag-toggle"'));
}

console.log(failures ? `\n${failures} FAILURE(S)` : '\nAll diagnostics tests passed.');
process.exit(failures ? 1 : 0);
