// Local validation that runs anywhere Node exists (no Rust needed):
// JSON validity, protocol test-vector self-consistency, Tauri
// config essentials, and that the ported Mac UI (src/) is wired to
// the Rust backend's local HTTP server via the api-base.js shim.
'use strict';
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const root = path.join(__dirname, '..');
let failures = 0;
function check(name, ok) {
  console.log((ok ? 'PASS' : 'FAIL') + ' ' + name);
  if (!ok) failures++;
}
const read = (f) => fs.readFileSync(path.join(root, f), 'utf8');

// 1. JSON files parse
for (const f of ['package.json', 'src-tauri/tauri.conf.json',
                 'src-tauri/capabilities/default.json',
                 'protocol/test-vectors.json']) {
  try {
    JSON.parse(read(f));
    check('JSON parses: ' + f, true);
  } catch (e) {
    check('JSON parses: ' + f + ' (' + e.message + ')', false);
  }
}

// 2. Tauri config essentials
const conf = JSON.parse(read('src-tauri/tauri.conf.json'));
check('productName is MyDesk Plus', conf.productName === 'MyDesk Plus');
check('frontendDist points at ../src', conf.build.frontendDist === '../src');
// rn (27 Dec 2026): naam sirf ek jagah — title bar ke
// centre me MYDESK PLUS. Native window title khaali,
// warna traffic lights ke bagal duplicate dikhta hai.
// macOS menu bar wala naam system ka hai, woh rahega.
check('native window title empty (no duplicate name)',
  conf.app.windows[0].title === '');
// Old bundle id on purpose: existing pairing/settings survive.
check('identifier is com.rn.twindesk',
  conf.identifier === 'com.rn.twindesk');
// rn (27 Dec 2026): teeno platforms ka version ek hi — 1.0.1 se shuru.
check('version is 1.0.7', conf.version === '1.0.7');
check('package version matches tauri version',
  JSON.parse(read('package.json')).version === conf.version);
check('android versionName matches (1.0.7)',
  read('android/app/build.gradle').includes("versionName '1.0.7'"));
check('cargo version matches (1.0.7)',
  read('src-tauri/Cargo.toml').includes('version = "1.0.7"'));
// rn (27 Dec 2026): update file naam me version, purana naam fallback.
check('mac updater versioned+old asset pattern',
  read('src-tauri/src/server.rs').includes('name.ends_with("-Mac.dmg")') &&
  read('src-tauri/src/server.rs').includes('"MyDesk-Plus-Mac.dmg"'));
check('windows updater versioned+old asset pattern',
  read('src-tauri/src/server.rs').includes('name.ends_with("-Windows-Setup.exe")'));
check('update cleanup after success, keep on fail',
  read('src-tauri/src/server.rs').includes('cleanup_pending_update') &&
  read('android/app/src/main/java/com/rn/twindesk/MainActivity.kt')
    .includes('cleanupPendingUpdate'));
check('android updater versioned+old asset pattern',
  read('android/app/src/main/java/com/rn/twindesk/MainActivity.kt')
    .includes('"MyDesk-Plus-v$name-Android.apk"'));
check('bundle icons configured',
  Array.isArray(conf.bundle.icon) && conf.bundle.icon.length > 0 &&
  conf.bundle.icon.every((i) =>
    fs.existsSync(path.join(root, 'src-tauri', i))));
// Tauri bundle fails "No matching IconType" if a PNG icon has an
// unsupported size (v1.0.6 Mac CI: icon.png was 1024x1024).
// Supported here: 32, 128, 256 (128@2x), 512 (icon.png).
check('bundle png icon sizes supported by Tauri', (() => {
  const want = { '32x32.png': 32, '128x128.png': 128,
                 '128x128@2x.png': 256, 'icon.png': 512 };
  return Object.entries(want).every(([name, size]) => {
    const buf = fs.readFileSync(
      path.join(root, 'src-tauri/icons', name));
    return buf.readUInt32BE(16) === size &&
           buf.readUInt32BE(20) === size;
  });
})());
// CSP must let the webview reach the Rust backend and run the
// UI's inline scripts; otherwise every /api call is blocked.
const csp = conf.app.security.csp || '';
check('CSP allows backend http://127.0.0.1:8765',
  csp.includes('connect-src') &&
  csp.includes('http://127.0.0.1:8765'));
check('CSP allows inline scripts (index/phone inline blocks)',
  /script-src[^;]*'unsafe-inline'/.test(csp));
check('CSP allows blob: previews (PDF/image tools)',
  csp.includes('blob:'));
// HTML5 file drag-drop (Send Files / Drop) needs Tauri native
// drag-drop off, else the webview swallows OS file drops.
check('dragDropEnabled is false (HTML5 file drop)',
  conf.app.windows[0].dragDropEnabled === false);

// 3. Protocol vectors self-consistency
const vec = JSON.parse(read('protocol/test-vectors.json'));
check('protocol version is 1', vec.protocol_version === 1);
const sha = crypto.createHash('sha256')
  .update(vec.sha256.input_utf8).digest('hex');
check('SHA-256 vector matches', sha === vec.sha256.digest);
const chunk = Buffer.alloc(1024);
for (let i = 0; i < 1024; i++) chunk[i] = i % 256;
const chunkSha = crypto.createHash('sha256').update(chunk).digest('hex');
check('file chunk SHA-256 vector matches',
  chunkSha === vec.file_chunk.sha256);
const frame = Buffer.from(vec.frame_encoding.frame_hex, 'hex');
check('frame length prefix matches JSON length',
  frame.readUInt32BE(0) === Buffer.byteLength(vec.frame_encoding.json) &&
  frame.subarray(4).toString('utf8') === vec.frame_encoding.json);
check('wrong-device vector expects WRONG_DEVICE',
  vec.wrong_device_case.expected_error === 'WRONG_DEVICE');
check('version-mismatch vector expects VERSION_MISMATCH',
  vec.version_mismatch_case.expected_error === 'VERSION_MISMATCH');

// 4. Ported UI files present (full Mac UI, nothing dropped)
for (const f of ['index.html', 'app.js', 'style.css', 'logo.svg',
                 'phone.html', 'second.html', 'music_symbol.png',
                 'settings-gear.svg', 'api-base.js']) {
  const p = path.join(root, 'src', f);
  check('src/' + f + ' exists and non-empty',
    fs.existsSync(p) && fs.statSync(p).size > 0);
}

// 5. api-base.js shim wiring
const shim = read('src/api-base.js');
check('shim API_BASE is http://127.0.0.1:8765',
  shim.includes("var API_BASE = 'http://127.0.0.1:8765'"));
check('shim rewrites fetch', shim.includes('window.fetch ='));
check('shim rewrites XMLHttpRequest.open',
  shim.includes('XMLHttpRequest.prototype.open ='));
check('shim handles sendBeacon fallback',
  shim.includes('navigator.sendBeacon ='));

const html = read('src/index.html');
const phone = read('src/phone.html');
const appJs = read('src/app.js');
// Shim must load before the inline update handler and app.js.
check('index.html loads api-base.js before inline script + app.js',
  html.indexOf('src="api-base.js"') > -1 &&
  html.indexOf('src="api-base.js"') < html.indexOf('<script>') &&
  html.indexOf('src="api-base.js"') < html.indexOf('src="app.js"'));
check('phone.html loads api-base.js before inline script',
  phone.indexOf('src="api-base.js"') > -1 &&
  phone.indexOf('src="api-base.js"') < phone.indexOf('<script>'));
// UI keeps its relative /api/... calls; only the shim knows the port.
check('app.js has no hardcoded backend origin',
  !appJs.includes('127.0.0.1'));
check('index/phone have no hardcoded backend origin',
  !html.includes('127.0.0.1') && !phone.includes('127.0.0.1'));
// Backend-returned relative preview URL is prefixed once in app.js
// (innerHTML img/video/iframe src cannot go through fetch shim).
check('app.js prefixes preview URL via __mydeskApiUrl',
  appJs.includes('d.url = window.__mydeskApiUrl(d.url)'));

// 6. Endpoint inventory: every /api/... path the UI calls.
// (Informational list for the backend; count must stay > 40 so a
// truncated app.js copy cannot pass silently.)
const uiText = appJs + html + phone;
const endpoints = [...new Set(
  [...uiText.matchAll(/'(\/api\/[^'?]+)/g)].map((m) => m[1]))].sort();
console.log('UI endpoints (' + endpoints.length + '): ' +
  endpoints.join(', '));
check('UI calls at least 40 distinct /api endpoints',
  endpoints.length >= 40);
for (const must of ['/api/settings', '/api/local/state',
                    '/api/local/command', '/api/local/upload',
                    '/api/local/mirror', '/api/local/tool',
                    ]) {
  check('UI calls ' + must, endpoints.includes(must));
}

// 7. Settings order in HTML: Dark mode, Storage, About
const iDark = html.indexOf('id="setThemeLabel"');
const iStorage = html.indexOf('id="setStorageRow"');
const iAbout = html.indexOf('id="setAboutRow"');
check('Settings order Dark mode < Storage < About',
  iDark > -1 && iDark < iStorage && iStorage < iAbout);
// No device pairing-code entry (connect = Connect + Allow).
// The Desktop Mode section legitimately mentions the scrcpy
// wireless "6-digit pairing code" — that is not device pairing.
check('No Update from File option (rn v1.0.5)',
  !html.includes('updateFileBtn') &&
  !read('android/app/src/main/java/com/rn/twindesk/MainActivity.kt')
    .includes('btn("Update from File")'));
check('Phone Storage naam (rn v1.0.5)',
  html.includes('Phone Storage') &&
  appJs.includes("'Phone Storage'"));
check('Title MYDESK PLUS uppercase (rn v1.0.5)',
  html.includes('MYDESK PLUS'));
check('No device pairing-code entry UI',
  !/id="[^"]*[Pp]airing[Cc]ode/.test(html) &&
  !html.includes('Enter pairing code'));

// rn (27 Dec 2026) v1.0.5 Mac bug: Update from File hataya
// lekin #updatePick handler bacha tha — null par .onchange
// se poora dashboard script ruk gaya, tiles gayab.
// Regression: app.js jin ids ko $('#...') se leta hai woh
// HTML me hon ya JS me bante hon (allowlist).
check('No dead updatePick handler',
  !appJs.includes("$('#updatePick')"));
{
  // Sirf seedha dereference khatarnak hai: $('#id').onclick
  // bina null-check ke. Guarded optional ids theek hain.
  const htmlIds = new Set([...html.matchAll(/id="([^"]+)"/g)]
    .map((m) => m[1]));
  const dynamic = new Set(['dashTmRefresh', 'dashTmMacBtn',
    'addShortcutBtn']);
  const missing = [...new Set(
    [...appJs.matchAll(/\$\('#([A-Za-z0-9_-]+)'\)\./g)]
      .map((m) => m[1]))]
    .filter((id) => !htmlIds.has(id) && !dynamic.has(id) &&
      !appJs.includes('id="' + id + '"'));
  check('All direct $(#id). derefs exist in HTML (missing: ' +
    (missing.join(',') || 'none') + ')', missing.length === 0);
}
// Update confirmation: window.confirm Tauri WebView me
// dikhta nahi — app ke andar OK/Cancel dialog hona chahiye.
check('Update confirm in-page dialog (no window.confirm)',
  html.includes('updateConfirmOverlay') &&
  appJs.includes('askUpdateConfirm') &&
  !appJs.includes('window.confirm(\n    `Update'));
check('Window fixed size, not resizable (rn)',
  conf.app.windows[0].resizable === false);
check('Left panel: no Task Manager, Live Activity bottom',
  !html.includes('id="dashTmBars"') &&
  html.includes('dash-liveactivity'));
check('Mac volume/Bluetooth handlers in Rust',
  read('src-tauri/src/server.rs').includes('"mac_volume"') &&
  read('src-tauri/src/server.rs').includes('"mac_bluetooth"'));

console.log(failures ? failures + ' FAILURE(S)' : 'ALL CHECKS PASSED');
process.exit(failures ? 1 : 0);
