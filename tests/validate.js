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
// Windows checkout CRLF deta hai; checks LF par likhe hain,
// isliye read par normalize (v1.0.8 Windows CI validate fail).
const read = (f) => fs.readFileSync(path.join(root, f), 'utf8')
  .replace(/\r\n/g, '\n');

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
check('native window title MyDesk Plus by RN (rn, 1.0.9)',
  conf.app.windows[0].title === 'MyDesk Plus by RN');
// Old bundle id on purpose: existing pairing/settings survive.
check('identifier is com.rn.twindesk',
  conf.identifier === 'com.rn.twindesk');
// rn (27 Dec 2026): teeno platforms ka version ek hi — 1.0.1 se shuru.
check('version is 1.0.13', conf.version === '1.0.13');
check('package version matches tauri version',
  JSON.parse(read('package.json')).version === conf.version);
check('android versionName matches (1.0.13)',
  read('android/app/build.gradle').includes("versionName '1.0.13'") &&
  read('android/app/build.gradle').includes('versionCode 157'));
check('cargo version matches (1.0.13)',
  read('src-tauri/Cargo.toml').includes('version = "1.0.13"'));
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
check('Title MyDesk Plus by RN (rn, 1.0.9)',
  html.includes('MyDesk Plus by RN') &&
  !html.includes('Aryan'));
// rn: 6-digit pairing code + QR ab asal feature hai —
// disconnected selected device par right section me
// pairing panel (phone QR+code, peer code entry).
check('Pairing panel QR + 6-digit code UI (rn)', (() => {
  const server = read('src-tauri/src/server.rs');
  return html.includes('id="dashPairPanel"') &&
    html.includes('id="dashPairQr"') &&
    html.includes('id="dashPairPhoneCode"') &&
    html.includes('id="dashPairComputerCode"') &&
    html.includes('id="dashPairCodeInput"') &&
    html.includes('Connect with code') &&
    html.includes('Scan this QR code in the MyDesk Plus phone app') &&
    appJs.includes('/api/local/pairing-info') &&
    appJs.includes('pairingCode: code') &&
    server.includes('"/api/local/pairing-info"') &&
    server.includes('mydesk://pair?code=') &&
    server.includes('fn connect_pc_with_code') &&
    server.includes('authSlot') &&
    // Galat code par adopt nahi: verify pehle, adopt baad me.
    server.indexOf('auth_slot != "pc"') <
      server.indexOf('adopt_token("pc", &code)') &&
    // Code dikhna pairing nahi: pcPaired asal flag se.
    server.includes('"pcPaired": inner.pc_paired') &&
    server.includes('fn ensure_computer_code');
})());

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
// rn photo (27 Dec 2026, 21:53 IST): dialog ka title/text
// upar clip tha aur "OK" label button se overlap kar
// raha tha. Overlay About/Settings scroll area ke bahar
// (body level, </main> ke baad) hona chahiye, label sirf
// "Download & Install", aur CSS sirf isi overlay par
// scoped — baaki dash-overlay sheets nahi badalni.
check('Update confirm dialog not clipped, no OK overlap (rn)', (() => {
  const css = read('src/style.css');
  return html.indexOf('id="updateConfirmOverlay"') >
      html.indexOf('</main>') &&
    html.includes('id="updateConfirmOk">Download &amp; Install</button>') &&
    !html.includes('OK — Download') &&
    appJs.includes("o.okLabel || 'Download & Install'") &&
    !appJs.includes('OK — Download') &&
    !appJs.includes('OK — Install') &&
    css.includes('#updateConfirmOverlay.hidden{display:none!important}') &&
    css.includes('position:fixed!important;inset:0!important') &&
    css.includes('#updateConfirmOverlay .dash-sheet{') &&
    css.includes('width:min(460px,100%)!important') &&
    css.includes('#updateConfirmOverlay .dash-sheet-btns .dash-btn{') &&
    css.includes('flex:1 1 0;min-width:0') &&
    css.includes('z-index:1100') &&
    appJs.includes("e.key === 'Escape'") &&
    appJs.includes('cancelBtn.focus()');
})());
check('Window fixed size, not resizable (rn)',
  conf.app.windows[0].resizable === false);
check('Left panel: no Task Manager, Live Activity bottom',
  !html.includes('id="dashTmBars"') &&
  html.includes('id="dashLiveBar"'));
check('Mac volume/Bluetooth handlers in Rust',
  read('src-tauri/src/server.rs').includes('"mac_volume"') &&
  read('src-tauri/src/server.rs').includes('"mac_bluetooth"'));

check('Bundled blueutil for Mac Bluetooth (rn, 1.0.8)',
  conf.bundle.resources &&
  conf.bundle.resources['resources/blueutil'] === 'blueutil' &&
  read('src-tauri/src/server.rs').includes('Resources/blueutil') &&
  require('fs').existsSync('src-tauri/resources/LICENSE-blueutil.txt'));

check('Android selected-device name guard (PC select par Mac naam nahi)',
  read('android/app/src/main/java/com/rn/twindesk/MainActivity.kt')
    .includes('cleanDeviceName') &&
  read('android/app/src/main/java/com/rn/twindesk/MainActivity.kt')
    .includes('paintSelectedPanel()'));

// rn (27 Dec 2026): yellow minimize dot disabled
// (minimizable:false — Mac yellow + Windows minimize
// button dono band); red hide/close aur grey
// fullscreen/maximize (maximizable/resizable false)
// behaviour waisa hi, Dock reopen bhi.
check('Minimize disabled, red hide + Dock reopen (rn)', (() => {
  const w = conf.app.windows[0];
  const lib = read('src-tauri/src/lib.rs');
  return w.minimizable === false &&
    w.maximizable === false && w.resizable === false &&
    !lib.includes('set_minimizable(true)') &&
    lib.includes('cfg!(target_os = "macos")') &&
    lib.includes('is_minimized') &&
    lib.includes('RunEvent::Reopen');
})());

// rn (27 Dec 2026): upar wali line left se — dots ke
// bagal naam, uske bagal E2E pill, right ki bachi jagah
// me bada Universal Search (flex grow). Bada logo
// neeche wali line me, duplicate naam/E2E/search nahi.
check('Naam+E2E left, bada search right (rn)', (() => {
  const iTop = html.indexOf('titlebar-row-top');
  const iName = html.indexOf('class="titlebar-name">MyDesk Plus by RN<');
  const iPill = html.indexOf('🔒 End-to-End Encrypted');
  const iSearch = html.indexOf('id="titlebarSearchInput"');
  const iBadges = html.indexOf('titlebar-row-badges');
  const iLogo = html.indexOf('id="dashLogoHome"');
  const iDash = html.indexOf('class="dash-head"');
  const css = read('src/style.css');
  return iTop > -1 && iTop < iName && iName < iPill &&
    iPill < iSearch && iSearch < iBadges &&
    iBadges < iLogo && iLogo < iDash &&
    html.split('id="titlebarSearchInput"').length === 2 &&
    html.split('titlebar-badge-e2ee').length === 2 &&
    html.split('class="titlebar-name">MyDesk Plus by RN<').length === 2 &&
    !html.includes('titlebar-logo') &&
    html.split('id="dashLogoHome"').length === 2 &&
    css.includes('.titlebar-badges .dash-logo') &&
    // Naam dots ke bagal (84px), Windows par kinare se;
    // search right jagah me flex grow — 940 fit.
    css.includes('#appTitleBar .titlebar-title{left:84px;right:14px') &&
    css.includes('body.is-windows #appTitleBar .titlebar-title{left:14px}') &&
    css.includes('#appTitleBar .titlebar-search{flex:1 1 280px') &&
    appJs.includes("classList.toggle('is-windows'") &&
    appJs.includes("'156px' : '226px'") &&
    css.includes('@media (max-width:1100px)') &&
    css.includes('#titlebarDeviceBadge{flex:none;white-space:nowrap}');
})());

// rn (27 Dec 2026): MYDESK PLUS traffic lights wali
// upar ki row ke beech me, E2E pill+logo neeche wali
// line me. Overlay + hiddenTitle, duplicate naam nahi.
check('MyDesk Plus by RN in traffic-light row (rn, 1.0.9)', (() => {
  const w = conf.app.windows[0];
  const iTop = html.indexOf('titlebar-row-top');
  const iName = html.indexOf('class="titlebar-name">MyDesk Plus by RN<');
  const iBadges = html.indexOf('titlebar-row-badges');
  return w.titleBarStyle === 'Overlay' &&
    w.hiddenTitle === true && w.title === 'MyDesk Plus by RN' &&
    iTop > -1 && iTop < iName && iName < iBadges &&
    html.split('class="titlebar-name">MyDesk Plus by RN<').length === 2 &&
    read('src/style.css').includes('.titlebar-row-top');
})());


// rn (27 Dec 2026): Phone/PC connect = green, connect
// nahi = red (selected ho ya na ho); Phone offline
// green wala bug nahi; E2E green. Android bhi yahi.
check('Device colour green/red + E2E green (rn, 1.0.8)', (() => {
  const css = read('src/style.css');
  const kt = read('android/app/src/main/java/com/rn/twindesk/MainActivity.kt');
  return html.includes('titlebar-badge-e2ee') &&
    css.includes('.titlebar-badge-e2ee{color:#34D399') &&
    css.includes('.dash-dev.dev-offline') &&
    css.includes('.dash-dot.off{background:#EF4444}') &&
    css.includes('.dash-sec-ok.off{color:#F87171}') &&
    appJs.includes("classList.toggle('dev-offline', !connected)") &&
    appJs.includes("classList.toggle('dev-offline', !pcConn)") &&
    appJs.includes("meshEl.classList.toggle('off', !connected)") &&
    kt.includes('if (connected) GREEN else RED') &&
    kt.includes('if (pcConnected) GREEN else RED') &&
    !kt.includes('mac -> AppTheme.dangerBg') &&
    !kt.includes('!mac -> AppTheme.dangerBg');
})());

// rn (27 Dec 2026): live stats upar wali line me
// E2E + Phone/PC badge ke bagal chhote pills me,
// selected device ke asal number, offline dash.
// Live Activity bottom panel waisa hi, duplicate nahi.
check('Live stats pills in top line (rn, 1.0.8)', (() => {
  const iBadge = html.indexOf('id="titlebarDeviceBadge"');
  const iStats = html.indexOf('id="titlebarStats"');
  const iDash = html.indexOf('class="dash-head"');
  return iBadge > -1 && iBadge < iStats && iStats < iDash &&
    ['tbCpu','tbGpu','tbRam','tbDisk'].every((id) =>
      html.includes('id="' + id + '"')) &&
    html.includes('id="dashLiveBar"') &&
    appJs.includes("$('#titlebarStats')") &&
    appJs.includes('storageUsedGB') &&
    appJs.includes("'Selected device offline'") &&
    read('src/style.css').includes('.titlebar-stats{display:flex');
})());

// rn (27 Dec 2026): Dashboard/Tools/Settings gear E2E
// wali line ke right side, neeche duplicate nahi.
check('Dashboard/Tools/Browser/Settings tabs neeche wali line me (rn, 1.0.9)', (() => {
  const iStats = html.indexOf('id="titlebarStats"');
  const iNav = html.indexOf('class="titlebar-nav"');
  const iDashTab = html.indexOf('id="dashTabDash"');
  const iToolsTab = html.indexOf('id="dashTabTools"');
  const iBrowserTab = html.indexOf('id="dashTabSettings"');
  const iGear = html.indexOf('id="dashTabSettings"');
  const iDash = html.indexOf('class="dash-head"');
  const css = read('src/style.css');
  return iStats > -1 && iStats < iNav && iNav < iDashTab &&
    iDashTab < iToolsTab && iToolsTab < iGear && iGear < iDash &&
    ['dashTabDash','dashTabTools','dashTabSettings'].every((id) =>
      html.split('id="' + id + '"').length === 2) &&
    css.includes('.titlebar-nav{display:flex') &&
    css.includes('body.settings-open .titlebar-nav') &&
    css.includes('.dash-head:has(>#dashFmtHead.hidden)') &&
    appJs.includes("if (currentPage !== 'home') showPage('home')");
})());

// rn (27 Dec 2026): Live Activity window bottom se
// attach, poori dikhe, cut/gap nahi.
check('Live Activity bottom full bar, arrow toggle (rn, 1.0.9)', (() => {
  const css = read('src/style.css');
  return html.includes('id="dashLiveBar"') &&
    html.includes('id="dashLiveToggle"') &&
    html.includes('id="dashLiveDrag"') &&
    html.indexOf('id="dashLiveBar"') > html.indexOf('</aside>') &&
    appJs.includes('dashLiveToggle') &&
    css.includes('.dash-livebar');
})());

// rn (27 Dec 2026): Live Activity auto adjustable —
// khaali jagah me expand/fit, andar scroll.
check('Live Activity auto-adjusts to free space (rn, 1.0.8)', (() => {
  const css = read('src/style.css');
  return css.includes(
      '.dash-side>*:not(.dash-liveactivity){flex:none}') &&
    css.includes('flex:1 1 auto;min-height:0;\n' +
      '  display:flex;flex-direction:column;') &&
    css.includes(
      '.dash-side .dash-liveactivity #dashLiveActivity{') &&
    css.includes('flex:1 1 auto;min-height:0;overflow-y:auto}');
})());

// rn (27 Dec 2026): poora left panel ek rectangle me,
// titlebar ke neeche se window bottom tak; Connected
// Devices + Phone + PC + Live Activity usi ke andar.
check('Left panel attach + shortcuts + resize (rn, 1.0.9)', (() => {
  const iSide = html.indexOf('id="dashSide"');
  const iConn = html.indexOf('Connected Devices', iSide);
  const iPhone = html.indexOf('id="dashDevPhone"', iSide);
  const iPc = html.indexOf('id="dashDevPc"', iSide);
  const iGrid = html.indexOf('id="dashControls"', iSide);
  const iAsideEnd = html.indexOf('</aside>', iSide);
  return iSide > -1 && iSide < iConn && iConn < iPhone &&
    iPhone < iPc && iPc < iGrid && iGrid < iAsideEnd &&
    html.includes('id="dashSideResize"') &&
    appJs.includes('leftPanelWidth') &&
    !html.includes('id="dashDisconnectBtn"');
})());

// rn (27 Dec 2026): Settings me Show Phone / Show
// Windows PC on/off — off wala left panel me nahi,
// setting backend me save (restart par yaad), selected
// hide ho to dusra select, dono hide to saaf message.
check('Show Phone/PC toggles hide left-panel cards (rn, 1.0.8)', (() => {
  const server = read('src-tauri/src/server.rs');
  return html.includes('id="setShowPhoneToggle"') &&
    html.includes('id="setShowPcToggle"') &&
    html.includes('id="dashNoDevice"') &&
    html.includes('No device shown') &&
    appJs.includes('settings.showPhone === false') &&
    appJs.includes('settings.showPc === false') &&
    appJs.includes('dashEnsureVisibleSelection') &&
    appJs.includes("classList.toggle('hidden', !showPhone)") &&
    appJs.includes("classList.toggle('hidden', !showPc)") &&
    server.includes('"showPhone": true') &&
    server.includes('"showPc": true');
})());

// rn (27 Dec 2026): Android Settings me Show MacBook /
// Show Windows PC; Windows app me Show Mac / Show Phone
// (peer card Mac), Mac app me Show Windows PC / Phone.
// Off device dashboard par nahi, setting yaad rahe.
check('Android+Windows device show toggles (rn, 1.0.8)', (() => {
  const kt = read('android/app/src/main/java/com/rn/twindesk/MainActivity.kt');
  const server = read('src-tauri/src/server.rs');
  return kt.includes('settingSwitch("show_mac", true') &&
    kt.includes('settingSwitch("show_pc", true') &&
    kt.includes('ensureVisibleSelection()') &&
    kt.includes('noDeviceShown()') &&
    kt.includes('No device shown') &&
    appJs.includes('dashIsWindows') &&
    appJs.includes("settings.showMac === false") &&
    appJs.includes('dashPeerName') &&
    html.includes('id="setShowPeerLabel"') &&
    server.includes('"showMac": true');
})());

// rn (27 Dec 2026): link symbol beech se hata kar har
// device card me dot ke upar wale corner me — Mac par
// Phone+PC, Windows par Phone+Mac (wahi UI), Android
// par Mac+PC cards ke corner me.
check('Link symbol button in every device card (rn, 1.0.9)', (() => {
  const kt = read('android/app/src/main/java/com/rn/twindesk/MainActivity.kt');
  return html.split('dash-beam-link').length >= 3 &&
    html.includes('<button type="button" class="dash-beam-link') &&
    !html.includes('dash-beam-line') &&
    kt.includes('onLinkTap') &&
    !kt.includes('macDisconnectBtn') &&
    !kt.includes('pcDisconnectBtn');
})());

// rn (27 Dec 2026): link symbol connected = green,
// disconnect = red — sab cards/platforms.
check('Link symbol green/red by connection (rn, 1.0.9)', (() => {
  const kt = read('android/app/src/main/java/com/rn/twindesk/MainActivity.kt');
  const css = read('src/style.css');
  return html.includes('id="dashPhoneLink"') &&
    html.includes('id="dashPcLink"') &&
    css.includes('.dash-beam-link.link-on{color:#34D399') &&
    css.includes('.dash-beam-link.link-off{color:#F87171') &&
    kt.includes('R.drawable.ic_link');
})());

// rn (27 Dec 2026): Calls numpad phone-size sheet me
// right top chhota close ✕; click par numpad band,
// dashboard wapas. callCard sheet ko dhake nahi.
check('Calls numpad close symbol (rn, 1.0.8)', (() => {
  const css = read('src/style.css');
  return html.includes('id="dashCallClose"') &&
    html.includes('data-dash-close="dashCallOverlay"') &&
    css.includes('#dashCallOverlay #dashCallClose') &&
    css.includes('#dash #dashCallOverlay .dash-dial-sheet #callCard') &&
    appJs.includes("b.dataset.dashClose === 'dashCallOverlay'") &&
    appJs.includes("setDialMode('home')");
})());


// rn (27 Dec 2026): Settings ke andar Dashboard option
// nahi; close ✕ aur logo click Dashboard rahe.
check('No Dashboard button inside Settings (rn, 1.0.8)', (() =>
  !html.includes('id="settingsHomeBtn"') &&
  html.includes('id="settingsCloseBtn"') &&
  html.includes('id="dashLogoHome"') &&
  appJs.includes("settingsClose.onclick") &&
  appJs.includes('logoHome'))());


// rn (27 Dec 2026): window width 940 (1180 se kam),
// height 800, fixed/non-resizable; Dashboard 8 icon
// ek line me 3 — 3+3+2 rows; stats hide rule 900px,
// 940 par stats dikhenge.
check('Window 940x800 fixed, Dashboard 3 per row (rn, 1.0.8)', (() => {
  const w = conf.app.windows[0];
  const css = read('src/style.css');
  return w.width === 940 && w.height === 800 &&
    w.resizable === false && w.maximizable === false &&
    css.includes('.dash-grid{grid-template-columns:' +
      'repeat(3,minmax(0,1fr))!important}') &&
    css.includes('@media (max-width:900px)' +
      '{.titlebar-stats{display:none}}');
})());


// rn (27 Dec 2026, 1.0.9): nayi list ke regressions.
check('Recent Call + 10 recents + 10 favourites (rn, 1.0.9)', (() =>
  html.includes('Recent Call') &&
  appJs.includes("'Recent Call'") &&
  appJs.includes('favouriteContacts') &&
  appJs.includes('slice(0, 10)') &&
  read('src-tauri/src/server.rs').includes('favouriteContacts'))());
check('Windows GPU real counter, dash on missing (rn, 1.0.9)', (() =>
  read('src-tauri/src/sysinfo.rs').includes('GPU Engine') &&
  read('src-tauri/src/sysinfo.rs').includes('engtype_3D'))());
check('Android swipe to Tools + PC GPU parse (rn, 1.0.9)', (() => {
  const kt = read('android/app/src/main/java/com/rn/twindesk/MainActivity.kt');
  return kt.includes('parsePct') && kt.includes('ToolsHubActivity');
})());
check('Top stats bar never dimmed (rn, 1.0.9)', (() =>
  read('src/style.css').includes(
    '.titlebar-stats{opacity:1!important;filter:none!important}'))());
check('Titlebar drag, normal cursor (rn, 1.0.9)', (() =>
  html.includes('data-tauri-drag-region') &&
  appJs.includes('startDragging'))());
check('Device card battery/storage/CPU-GPU-RAM (rn, 1.0.9)', (() =>
  ['dashPhoneBattery','dashPhoneStorage',
   'dashPhoneRam','dashPcBattery',
   'dashPcStorage','dashPcCpu','dashPcGpu','dashPcRam']
    .every((id) => html.includes('id="' + id + '"')))());


check('Latency lite ping + keep-alive + nodelay (rn, 1.0.9)', (() => {
  const server = read('src-tauri/src/server.rs');
  const hub = read('android/app/src/main/java/com/rn/twindesk/Hub.kt');
  return server.includes('query_get("lite")') &&
    server.includes('Connection: keep-alive') &&
    server.includes('set_nodelay(true)') &&
    server.includes('handle_one_request') &&
    hub.includes('pingLite') &&
    hub.includes('/api/ping?lite=1');
})());

check('Mac menu bar own live stats + speed (rn, 1.0.9)', (() => {
  const lib = read('src-tauri/src/lib.rs');
  const sys = read('src-tauri/src/sysinfo.rs');
  return lib.includes('mydesk-stats') &&
    lib.includes('menu_bar_title') &&
    sys.includes('netstat') &&
    read('src-tauri/Cargo.toml').includes('tray-icon');
})());

check('Top bar Wi-Fi speed pill + phone CPU/GPU hide (rn, 1.0.9)', (() =>
  html.includes('id="tbNetDown"') &&
  html.includes('id="tbNetUp"') &&
  html.includes('id="tbCpuPill"') &&
  !html.includes('id="dashPhoneCpu"') &&
  !html.includes('id="dashPhoneGpu"') &&
  appJs.includes('internetSpeed') &&
  appJs.includes("cpuPill.style.display = selPc ? '' : 'none'"))());


check('Widgets all three + Shelf rename/direct/hide (rn, 1.0.9)', (() => {
  const fs = require('fs');
  const man = read('android/app/src/main/AndroidManifest.xml');
  const kt = read('android/app/src/main/java/com/rn/twindesk/MainActivity.kt');
  return fs.existsSync('src/widget.html') &&
    fs.existsSync('src-tauri/capabilities/widget.json') &&
    fs.existsSync('android/app/src/main/java/com/rn/twindesk/MyDeskWidgetProvider.kt') &&
    man.includes('MyDeskWidgetProvider') &&
    html.includes('Shelf') && !/\bDrop\b/.test(html) &&
    appJs.includes('shelf-send') &&
    kt.includes('MyDesk Plus by RN') && !kt.includes('Aryan');
})());
check('Browser tabs/Temp/fullscreen + toggles (rn, 1.0.9)', (() => {
  const fs = require('fs');
  const br = read('android/app/src/main/java/com/rn/twindesk/BrowserSection.kt');
  const server = read('src-tauri/src/server.rs');
  return fs.existsSync('android/app/src/main/java/com/rn/twindesk/BrowserSection.kt') &&
    br.includes('Temp') && !br.includes('Temporary') &&
    appJs.includes('setFullscreen') &&
    server.includes('shelfOn') &&
    html.includes('Notifications') &&
    html.includes('Auto Clipboard');
})());


check('Update buttons + Browser/AI/social final (rn, 1.0.9)', (() => {
  const fs = require('fs');
  const kt = read('android/app/src/main/java/com/rn/twindesk/BrowserSection.kt');
  return html.includes('Check and Install Updates') &&
    html.includes('Previous Version') &&
    !html.includes('>Check for Updates<') &&
    html.includes('Welcome to MyDesk Browser') &&
    fs.existsSync('android/app/src/main/java/com/rn/twindesk/AiVoice.kt') &&
    fs.existsSync('android/app/src/main/java/com/rn/twindesk/Social.kt') &&
    kt.includes('Welcome to MyDesk Browser');
})());


// rn: Devices/AI/Social/Files/Tools blank bug —
// dashCat lowercase key, capital label sirf title.
check('Category tabs blank nahi, dashCat lowercase (rn)', (() =>
  appJs.includes("dashCat = DASH_CATS[dashTab] ? dashTab : '';") &&
  !appJs.includes("dashCat = DASH_CATS[dashTab] || '';") &&
  appJs.includes("c.cat === dashCat"))());

// rn: Dashboard par bhi shortcuts device cards ke
// neeche, category usi grid ko filter kare, grid
// left panel height me scroll (cut nahi), Browser
// tile duplicate nahi.
check('Shortcuts hamesha left panel me (rn)', (() => {
  const css = read('src/style.css');
  return html.includes('id="dashCatTitle">Shortcuts<') &&
    !html.includes('dash-shortcuts-sec hidden') &&
    appJs.includes("dashCat ? c.cat === dashCat") &&
    appJs.includes(": c.cat === 'dashboard')") &&
    appJs.includes("DASH_CATS[dashCat] || 'Shortcuts'") &&
    css.includes('#dashControls{flex:1 1 auto;min-height:0;') &&
    css.includes('overflow-y:auto;align-content:flex-start;') &&
    !appJs.includes("l: 'Browser'") && !appJs.includes("l: 'AI Chat'") && !appJs.includes("l: 'QR Code'") && !html.includes('id="dashTabSocial"') &&
    !html.includes('id="dashTabBrowser"') &&
    !html.includes('id="dashTabAi"') &&
    !html.includes('id="dashTabDevices"') &&
    !html.includes('id="dashTabFiles"');
})());

// rn: Mac<->Windows connect root — opposite desktop
// hi pc slot, apna platform phone kabhi nahi.
check('Mac/Windows peer slot identity (rn)', (() => {
  const server = read('src-tauri/src/server.rs');
  return server.includes('fn identity_slot_for') &&
    server.includes('fn connect_slot_for') &&
    server.includes('pf != own') &&
    server.includes('mac_peer_is_pc_slot_on_windows') &&
    server.includes('windows_peer_is_pc_slot_on_mac') &&
    server.includes('own_platform_and_unknown_are_never_phone') &&
    server.includes('their_id == state.lock().device_id');
})());

// rn: paired peer presence telemetry dono taraf live.
check('Peer presence telemetry (rn)', (() => {
  const server = read('src-tauri/src/server.rs');
  return server.includes('fn send_peer_presence') &&
    server.includes('fn start_peer_presence') &&
    server.includes('"/api/device"') &&
    server.includes('crypto.enc_obj(&telemetry)') &&
    server.includes('"kind": "peer"') &&
    !server.includes('obj["kind"] = json!("windows-pc")');
})());

// Peer encrypted payload/response pc_crypto alignment,
// plaintext fallback nahi (notes/search/file).
check('Peer crypto pc_crypto alignment (rn)', (() => {
  const server = read('src-tauri/src/server.rs');
  const payloadFn = server.slice(
    server.indexOf('fn peer_payload'),
    server.indexOf('fn peer_enc_call'));
  const responseFn = server.slice(
    server.indexOf('fn peer_enc_response'),
    server.indexOf('fn handle_peer_file_search'));
  return payloadFn.includes('pc_crypto') &&
    !payloadFn.includes('state.lock().crypto.dec_obj') &&
    responseFn.includes('pc_crypto') &&
    !responseFn.includes('crypto.enc_obj(&payload)') &&
    server.includes('peer_crypto_round_trip_same_code');
})());

// Live Activity: long par auto bada, phir wapas chhota,
// manual arrow/drag jeete, smooth transition.
check('Live Activity auto expand (rn)', (() => {
  const css = read('src/style.css');
  return appJs.includes('__mydeskLiveAutoExpand') &&
    appJs.includes("bar.classList.add('auto-open')") &&
    appJs.includes('setTimeout(autoCollapse, 6000)') &&
    appJs.includes('manualOpen') &&
    css.includes('.dash-livebar{transition:height .28s ease}');
})());

// Universal Search live typing + settings + Send File.
check('Universal Search live + settings + Send File (rn)', (() => {
  const server = read('src-tauri/src/server.rs');
  return appJs.includes("addEventListener('input'") &&
    appJs.includes('setTimeout(dashRunSearch, 300)') &&
    appJs.includes('dashSearchSeq') &&
    appJs.includes('seq !== dashSearchSeq') &&
    appJs.includes('dashSettingsIndex') &&
    appJs.includes("'Auto Clipboard Sync'") &&
    appJs.includes("'Check and Install Updates'") &&
    appJs.includes("'Add Device'") &&
    appJs.includes('dashOpenSettingResult') &&
    appJs.includes('search-highlight') &&
    appJs.includes('offline — its files were not searched') &&
    appJs.includes("'Send to Phone'") &&
    appJs.includes("'Send to ' + dashPeerName()") &&
    appJs.includes('connected && kind !== dev.kind') &&
    !appJs.includes("' · Offline'") &&
    appJs.includes('kind !== dev.kind') &&
    // Server scope: local + phone + peer, fetch+relay.
    server.includes('fn universal_search') &&
    server.includes('fn universal_search_save') &&
    server.includes('relay_file_to_pc') &&
    server.includes('"/api/file-send"') &&
    // Find button + asal reveal protocol.
    appJs.includes("findBtn.innerHTML = '🔍'") &&
    appJs.includes('/api/local/universal-search/find') &&
    server.includes('fn reveal_local_path') &&
    server.includes('"/api/file-reveal"') &&
    server.includes('"file_reveal"') &&
    server.includes('file_reveal_result') &&
    server.includes('path_in_search_roots(&canon)') &&
    // Phone se Find: file_search_reveal handle +
    // file_search_reveal_result confirm (requestId ke saath).
    server.includes('"file_search_reveal" =>') &&
    server.includes('"file_search_reveal_result"') &&
    server.includes('"requestId": request_id');
})());


// rn: phone notification sirf Live Activity me, toast/
// pop-up duplicate nahi; dedupe bhi. History alag.
check('Notification sirf Live Activity, duplicate nahi (rn)', (() => {
  const server = read('src-tauri/src/server.rs');
  return appJs.includes("kind === 'notification'") &&
    appJs.includes('if (isTransfer || isNotification) return;') &&
    appJs.includes('notifLiveSeen') &&
    server.includes('inner.live_status["kind"] = json!("notification")') &&
    !server.includes('set_notification_popup') &&
    html.includes('Notification History');
})());


// rn tab order: Dashboard, Tools, Browser, AI,
// Devices, Social, Files, Settings — koi duplicate nahi.
check('Top bar tab order (rn)', (() => {
  const ids = ['dashTabDash', 'dashTabTools', 'dashTabSettings'];
  const at = ids.map((id) => html.indexOf('id="' + id + '"'));
  return at.every((x) => x >= 0) &&
    at.every((x, i) => i === 0 || x > at[i - 1]) &&
    ids.every((id) =>
      html.split('id="' + id + '"').length === 2);
})());


// rn: mic native bridge + wake phrase "Hey Desk"
// default, Settings toggle/phrase saved, off = mic band.
check('Voice Control/Wake removed (rn, 1.0.13)', (() => { const server = read('src-tauri/src/server.rs'); return !html.includes('setVoiceWakeToggle') && !html.includes('voiceCmdBtn') && server.includes('Voice control has been removed') && appJs.includes('const on = false;'); })());


// rn 27 Dec 2026 evening WhatsApp list (Mac scope).
check('WhatsApp evening list (rn)', (() => {
  const css = read('src/style.css');
  return !html.includes('id="dashClipClear"') &&
    !html.includes('dashPhoneCamOverlay') &&
    !html.includes('dashShotOverlay') &&
    !appJs.includes("l: 'Media'") &&
    !appJs.includes("l: 'Phone Camera'") &&
    !appJs.includes("l: 'Screenshot', fn: dashOpenScreenshot") &&
    !appJs.includes("l: 'Hotspot Data'") &&
    !appJs.includes("l: 'Presentation Remote'") &&
    css.includes('body:not(.is-windows) .dash-livebar') &&
    appJs.includes('dialDigitCount(dialFieldValue()) >= 3') &&
    appJs.includes('SOCIAL_SVG') &&
    !html.includes('data-ai-provider') &&
    !appJs.includes('only in full-screen Browser. Tap') &&
    !html.includes('id="dashQrOverlay"') &&
    css.includes('.dash-ocr-preview{width:100%;height:240px') &&
    css.includes('#dashNotesList{max-height:180px;overflow-y:auto') &&
    html.includes('id="dashNoteText" rows="11"') &&
    css.includes('#shelfPanel .shelf-plus{position:absolute;right:14px;bottom:14px') &&
    appJs.includes('shelfCornerResize') &&
    appJs.includes('reversals >= 3') &&
    appJs.includes('/android system/i') &&
    !html.includes('Search this computer,') &&
    appJs.includes('list.appendChild(box)') &&
    !appJs.includes("'browser mode dark light settings'");
})());

console.log(failures ? failures + ' FAILURE(S)' : 'ALL CHECKS PASSED');
process.exit(failures ? 1 : 0);
