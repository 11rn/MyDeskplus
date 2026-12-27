// MyDesk rebuilt UI logic. Settings come from the local API (SQLite)
// and every change is saved back immediately — Settings controls all.
'use strict';
let settings = {};
// v3.83: state pehle declare — setDialMode() script ke
// beech mein paintRecentContacts() chalata hai; state baad
// mein declare tha to TDZ error se poora script ruk jata
// tha, poll kabhi chalta hi nahi tha (rn photo: dialpad
// upar).
let state = null;
// Send Tab: dusre device se aaya tab ek hi baar khule.
let lastBrowserTabSeq = 0;
let browserListKind = '';
const $ = (s) => document.querySelector(s);
// rn (27 Dec 2026): Windows par traffic-light dots nahi hote,
// isliye title bar ka naam left kinare se shuru ho; Mac par
// dots ke bagal (CSS left:84px). Class yahin sabse upar lagti
// hai taaki pehle paint se hi sahi jagah dikhe.
document.body.classList.toggle('is-windows',
  /windows/i.test(navigator.userAgent || ''));
// Jad (rn photo 25 Dec 02:35): escHtml define hi nahi tha —
// storage/contacts/notification/log sab "Can't find
// variable: escHtml" par girte the. Sabse upar define karo.
const escHtml = (v) => String(v ?? '')
  .replace(/&/g, '&amp;').replace(/</g, '&lt;')
  .replace(/>/g, '&gt;').replace(/"/g, '&quot;')
  .replace(/'/g, '&#39;');

async function loadSettings() {
  settings = await (await fetch('/api/settings')).json();
  applySettings();
  renderSettings();
  renderEngines();
}
async function saveSettings(patch) {
  const before = { ...settings };
  settings = { ...settings, ...patch };          // turant UI badlo
  applySettings(); renderSettings(); renderEngines();
  try {
    const r = await fetch('/api/settings', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(patch),
    });
    if (!r.ok) throw new Error('Settings could not be saved');
    settings = await r.json();
  } catch (e) {
    settings = before;
    const el = document.querySelector('#homeStatus');
    if (el) {
      el.textContent = e.message;
      el.classList.remove('hidden');
    }
  }
  applySettings(); renderSettings(); renderEngines();
}
function applySettings() {
  // DeepSeek purani localStorage 'off' settings me bhi
  // aa jaye taaki Rust side page bilkul na padhe.
  try {
    if (localStorage.getItem('mydeskDeepSeekExtension')
          === 'off' &&
        settings.deepseekExtensionOn !== false &&
        settings.deepseekExtensionOn !== undefined)
      saveSettings({ deepseekExtensionOn: false });
  } catch { /* localStorage band ho to settings hi sach */ }
  if (typeof paintTempSave === 'function') paintTempSave();
  // Browser mode app appearance ke saath badle jab
  // mode "app" ho; plugins ke button bhi sync rahein.
  if (typeof applyBrowserMode === 'function')
    applyBrowserMode();
  if (typeof paintPlugins === 'function') paintPlugins();
  const dark = settings.appearance !== 'light';
  document.body.classList.toggle('dark', dark);
  document.body.classList.toggle('light', !dark);
  if (settings.mediaControlOnHome === false)
    document.querySelector('#mediaSection')?.classList.add('hidden');
  // Notifications section hamesha dikhe (rn): purani setting
  // band ho to poora section + Allow wala message chhup jaata
  // tha, aur notification na aane ki wajah kahin dikhti nahi thi.
  const notifCard = $('#notifCard');
  if (notifCard) notifCard.style.display = ''; // panel hidden class se band rehta hai
  // v1.0.9 (rn): left panel width drag se badle, Settings
  // me save rahe (240-380px, cards/shortcuts na tutein).
  const sideW = Math.min(380, Math.max(240,
    Number(settings.leftPanelWidth) || 292));
  document.documentElement.style.setProperty(
    '--side-w', sideW + 'px');
}

// --- Navigation (rn, 25 Dec 2026): Home tab gaya — MyDesk
// Settings MyDesk menu se hai. Browser Settings ke left
// side hai. Neeche bottom bar nahi hai.
let currentPage = 'home';
// v1.0.9 final (rn): Browser khula ho to browser wala
// bar (address bar + Bookmarks/History/Clear/Open on
// Phone + Full Screen/Close) neeche alag jagah lene ke
// bajaye title bar ki upar wali row me chala jaye —
// naam ki jagah, traffic lights ke right se. Neeche
// wali line (logo/E2E/stats/Dashboard-Tools-Browser-
// Settings tab) waisi hi rehti hai, takraav nahi.
// Browser band/Dashboard par teeno hisse apni asal
// jagah wapas aur "MyDesk Plus by RN" naam wapas.
// Asal DOM node hi move hote hain, isliye saare button/
// handler waise hi chalte hain, duplicate id nahi.
function moveBrowserBar(toTitlebar) {
  const slot = document.querySelector('#titlebarBrowser');
  const shell = document.querySelector(
    '#page-browser .browser-shell');
  if (!slot || !shell) return;
  const parts = ['.browser-head', '.browser-bar',
    '.browser-toolbar']
    .map((s) => document.querySelector(s))
    .filter(Boolean);
  document.body.classList.toggle('browser-open',
    !!toTitlebar);
  if (toTitlebar) {
    // Naam left me hai (Mac: dots ke bagal 84px se,
    // Windows: 14px se; naam ~122px chauda) — browser
    // bar naam ke right se shuru ho, naam dikhta rahe.
    slot.style.left = /windows/i.test(
      navigator.userAgent || '') ? '156px' : '226px';
    parts.forEach((p) => slot.appendChild(p));
    slot.classList.remove('hidden');
  } else {
    const anchor = document.querySelector('#browserTabs');
    parts.forEach((p) => {
      if (anchor && anchor.parentElement === shell)
        shell.insertBefore(p, anchor);
      else shell.appendChild(p);
    });
    slot.classList.add('hidden');
  }
}
function showPage(page) {
  currentPage = page;
  moveBrowserBar(page === 'browser');
  document.querySelectorAll('[data-page]').forEach((x) =>
    x.classList.toggle('active', x.dataset.page === page));
  const sb = $('#settingsBtn');
  if (sb) sb.classList.toggle('active', page === 'settings');
  document.querySelectorAll('.page').forEach((p) =>
    p.classList.add('hidden'));
  // rn (27 Dec 2026, 1.0.9): Browser aur Settings dono
  // right section ki window me khulte hain — poori
  // window cover nahi, left panel full dikhta rahe, top
  // stats bar highlighted rahe, tabs + gear apni jagah.
  const inSettings = page === 'settings';
  const dash = document.querySelector('#dash');
  if (dash) {
    dash.classList.toggle('hidden',
      page !== 'home' && page !== 'browser' && !inSettings);
    dash.classList.remove('settings-open');
  }
  document.body.classList.remove('settings-open');
  const settingsTab = $('#dashTabSettings');
  if (settingsTab)
    settingsTab.classList.toggle('on', inSettings);
  const pg = document.querySelector('#page-' + page);
  if (pg) pg.classList.remove('hidden');
  if (page === 'browser' &&
      typeof paintBookmarkBar === 'function')
    paintBookmarkBar();
  if (typeof showPanel === 'function') showPanel(null);
}
document.querySelectorAll('[data-page]').forEach((b) => {
  b.onclick = () => showPage(b.dataset.page);
});
// v3.99 (rn): bottom logo gaya. Settings Apple logo ke
// bagal wale MyDesk menu se khulegi; native menu ye
// bridge call karta hai.
window.__mydeskOpenSettings = () => showPage('settings');
window.__mydeskToggleSettings = () =>
  showPage(currentPage === 'settings' ? 'home' : 'settings');
// rn (27 Dec 2026, 1.0.8): Settings ke andar Dashboard
// option nahi — band karne ko close ✕, logo click bhi
// Dashboard le jata hai.
document.addEventListener('keydown',(e)=>{
  if(e.key==='Escape'&&currentPage==='settings') showPage('home');
});
const settingsBtn = $('#settingsBtn');
if (settingsBtn) settingsBtn.onclick = () =>
  showPage(currentPage === 'settings' ? 'home' : 'settings');

// v4.03 (rn correction): window sirf title bar
// click/drag se move hogi, kahin aur pakadne se move
// nahi hogi. Ye v3.99 wale khaali/background drag ko
// supersede karta hai. Title bar phone ke upar wali
// khaali jagah mein hai; traffic lights native overlay
// apna kaam karenge, unpar web drag nahi chalega.
(() => {
  const bridge = () =>
    window.webkit?.messageHandlers?.mydeskWindowDrag;
  let drag = null, suppressClick = false;
  document.addEventListener('pointerdown', (e) => {
    if (e.button !== 0 || e.pointerType !== 'mouse' ||
        !e.target?.closest?.('#appTitleBar'))
      return;
    // Buttons/logo/inputs par drag nahi, unka click chale.
    if (e.target.closest('button,input,select,a,' +
        '#dashLogoHome,.titlebar-nav')) return;
    // v1.0.9 (rn): Tauri window title bar drag se move ho
    // (capability core:window:allow-start-dragging pehle se
    // hai). Purana webkit bridge sirf fallback hai.
    const tauriWin = window.__TAURI__?.window
      ?.getCurrentWindow?.();
    if (tauriWin && tauriWin.startDragging) {
      tauriWin.startDragging().catch(() => {});
      return;
    }
    if (!bridge()) return;
    drag = { x: e.screenX, y: e.screenY, moved: false,
      id: e.pointerId, target: e.target };
  }, true);
  document.addEventListener('pointermove', (e) => {
    if (!drag || e.pointerId !== drag.id) return;
    const dx = e.screenX - drag.x, dy = e.screenY - drag.y;
    if (!drag.moved && Math.hypot(dx, dy) < 4) return;
    if (!drag.moved) {
      drag.moved = true;
      try { drag.target.setPointerCapture?.(drag.id); } catch (_) {}
      bridge()?.postMessage({ type: 'start' });
    }
    bridge()?.postMessage({ type: 'move', dx, dy });
    e.preventDefault();
  }, true);
  const endDrag = (e) => {
    if (!drag || e.pointerId !== drag.id) return;
    if (drag.moved) {
      suppressClick = true;
      bridge()?.postMessage({ type: 'end' });
      setTimeout(() => { suppressClick = false; }, 0);
    }
    drag = null;
  };
  document.addEventListener('pointerup', endDrag, true);
  document.addEventListener('pointercancel', endDrag, true);
  document.addEventListener('dblclick', (e) => {
    if (!bridge() || !e.target?.closest?.('#appTitleBar'))
      return;
    bridge()?.postMessage({ type: 'toggleMaximize' });
  }, true);
  document.addEventListener('click', (e) => {
    if (!suppressClick) return;
    suppressClick = false;
    e.preventDefault(); e.stopPropagation();
  }, true);
})();

// --- Browser search engine: dropdown, search ke left mein (rn) ---
// Search engine (rn, 1.0.9): default Google, order
// Google, Brave, DuckDuckGo, Firefox; Mac par extra
// Safari, Windows par Safari nahi.
const ENGINES = [['google', 'Google'], ['brave', 'Brave'],
                 ['duckduckgo', 'DuckDuckGo'],
                 ['firefox', 'Firefox']]
  .concat(/windows/i.test(navigator.userAgent || '')
    ? [] : [['safari', 'Safari']]);
function renderEngines() {
  const current = ENGINES.some(
    ([id]) => id === settings.browserSearchEngine)
    ? settings.browserSearchEngine : 'google';
  for (const sel of [$('#engines'),
                     $('#browserSettingsEngine')]) {
    if (!sel) continue;
    sel.innerHTML = ENGINES.map(([id, name]) =>
      `<option value="${id}">${name}</option>`).join('');
    sel.value = current;
    sel.onchange = () =>
      saveSettings({ browserSearchEngine: sel.value });
  }
}

// --- Settings page: every feature, controlled by rn ---
// v4.33 (rn): Dark mode Settings ke sabse upar ek hi row
// hai; yahan duplicate nahi. settingsList mein sirf
// Open MyDesk Plus shortcut rehta hai (About se pehle).
const ROWS = [];

// v4.03 (rn): app open karne ke liye custom shortcut.
// Settings mein record karo; Mac par global shortcut
// MyDesk ko saamne layega (minimize/background se bhi).
// Kam se kam ek modifier (⌘/⌥/⌃) zaroori hai taaki
// aam typing se app na khule. Conflict native side
// pakad kar status yahin dikhayega, purana shortcut
// tab tak chalta rahega.
let recordingOpenShortcut = false;
const MAC_KEYCODES = {KeyA:0,KeyS:1,KeyD:2,KeyF:3,KeyH:4,KeyG:5,
  KeyZ:6,KeyX:7,KeyC:8,KeyV:9,KeyB:11,KeyQ:12,KeyW:13,KeyE:14,
  KeyR:15,KeyY:16,KeyT:17,Digit1:18,Digit2:19,Digit3:20,Digit4:21,
  Digit6:22,Digit5:23,Equal:24,Digit9:25,Digit7:26,Minus:27,
  Digit8:28,Digit0:29,BracketRight:30,KeyO:31,KeyU:32,
  BracketLeft:33,KeyI:34,KeyP:35,Enter:36,KeyL:37,KeyJ:38,
  Quote:39,KeyK:40,Semicolon:41,Backslash:42,Comma:43,Slash:44,
  KeyN:45,KeyM:46,Period:47,Tab:48,Space:49,Backquote:50,
  Escape:53,F1:122,F2:120,F3:99,F4:118,F5:96,F6:97,F7:98,F8:100,
  F9:101,F10:109,F11:103,F12:111,ArrowLeft:123,ArrowRight:124,
  ArrowDown:125,ArrowUp:126,Home:115,End:119,PageUp:116,
  PageDown:121,Delete:117};
function openShortcutLabel(sc) {
  if (!sc || typeof sc.keyCode !== 'number') return 'Not set';
  return `${sc.ctrl ? '⌃' : ''}${sc.alt ? '⌥' : ''}` +
    `${sc.shift ? '⇧' : ''}${sc.meta ? '⌘' : ''}${sc.key || ''}`;
}
function openShortcutRowHtml() {
  const sc = settings.openShortcut;
  const status = settings.openShortcutStatus || '';
  return `<div class="setrow"><span>Open MyDesk Plus shortcut ` +
    `<small class="muted">(works anywhere on this Mac)</small></span>` +
    `<span class="shortcut-controls">` +
    `<button class="btn shortcut-record" id="openShortcutBtn" ` +
    `type="button">${recordingOpenShortcut ? 'Press keys…' :
      escHtml(openShortcutLabel(sc))}</button>` +
    (sc ? `<button class="btn" id="openShortcutClear" ` +
      `type="button">Clear</button>` : '') +
    `</span></div>` +
    (status ? `<div class="muted shortcut-status">` +
      `${escHtml(status)}</div>` : '');
}
function wireOpenShortcutRow() {
  const btn = document.querySelector('#openShortcutBtn');
  if (btn) btn.onclick = () => {
    recordingOpenShortcut = true;
    renderSettings();
    const onKey = (e) => {
      e.preventDefault(); e.stopPropagation();
      if (['Meta','Alt','Control','Shift'].includes(e.key)) return;
      document.removeEventListener('keydown', onKey, true);
      recordingOpenShortcut = false;
      if (e.key === 'Escape') { renderSettings(); return; }
      const keyCode = MAC_KEYCODES[e.code];
      if (keyCode === undefined ||
          !(e.metaKey || e.altKey || e.ctrlKey)) {
        settings = { ...settings, openShortcutStatus:
          'Use ⌘, ⌥ or ⌃ with a key — shortcut not changed.' };
        renderSettings(); return;
      }
      const key = e.code === 'Space' ? 'Space' :
        ((e.key || '').length === 1 ?
          e.key.toUpperCase() : (e.key || e.code));
      saveSettings({ openShortcut: { keyCode, key,
        meta: !!e.metaKey, alt: !!e.altKey,
        ctrl: !!e.ctrlKey, shift: !!e.shiftKey },
        openShortcutStatus: '' });
    };
    document.addEventListener('keydown', onKey, true);
  };
  const clear = document.querySelector('#openShortcutClear');
  if (clear) clear.onclick = () =>
    saveSettings({ openShortcut: null, openShortcutStatus: '' });
}
function renderSettings() {
  $('#settingsList').innerHTML = ROWS.map(([key, label, kind]) => {
    if (kind === 'bool' || kind === 'toggle') {
      const on = key === 'appearance'
        ? settings.appearance !== 'light' : !!settings[key];
      return `<div class="setrow"><span>${label}</span>
        <button class="switch ${on ? 'on' : ''}" data-set="${key}" aria-label="${label}"></button></div>`;
    }
    const opts = kind.map((v) =>
      `<option value="${v}" ${String(settings[key]) === String(v) ? 'selected' : ''}>${v}</option>`).join('');
    return `<div class="setrow"><span>${label}</span>
      <select data-set="${key}">${opts}</select></div>`;
  }).join('') + openShortcutRowHtml();
  wireOpenShortcutRow();
  document.querySelectorAll('[data-set]').forEach((el) => {
    // Select par sirf onchange: click par save karne se dropdown
    // khulte hi DOM dobara ban jata tha aur choice kabhi save nahi hoti thi.
    const handler = () => {
      const key = el.dataset.set;
      const row = ROWS.find((r) => r[0] === key);
      let val;
      if (key === 'appearance')
        val = settings.appearance === 'light' ? 'dark' : 'light';
      else if (row[2] === 'bool' || row[2] === 'toggle')
        val = !settings[key];
      else val = isNaN(Number(el.value)) ? el.value : Number(el.value);
      saveSettings({ [key]: val });
    };
    if (el.tagName === 'SELECT') el.onchange = handler;
    else el.onclick = handler;
  });
}
loadSettings();

// ===== Home / Browser / Settings wiring (Music comes in an update) =====
const post = (u, body) => fetch(u, { method:'POST',
  headers:{'Content-Type':'application/json'}, body:JSON.stringify(body||{}) })
  .then(async r => { const d = await r.json().catch(()=>({}));
    if (!r.ok) throw new Error(d.error || 'Something went wrong'); return d; });
// v4.31 (rn photo): status text bottom par Task Manager
// ke text ke upar overlap + window bottom se clip ho raha
// tha. Ab ye ek solid toast hai — wrap hota hai, poora
// window ke andar rehta hai, aur 7 second baad khud hide
// ho jata hai taaki neeche ka content hamesha ke liye
// dhaka na rahe. Progress updates timer reset karte hain.
let statusTimer = null;
const status = (m) => {
  const el = $('#homeStatus');
  if (!el) return;
  el.textContent = m || '';
  el.classList.toggle('hidden', !m);
  clearTimeout(statusTimer); statusTimer = null;
  if (m) statusTimer = setTimeout(() => {
    el.textContent = '';
    el.classList.add('hidden');
  }, 7000);
};
const cmd = (action, data) => post('/api/local/command', {action, data})
  .then(()=>status('Sent to phone')).catch(e=>status(e.message));
const TOGGLES = {}; // DND option removed (rn) — no feature turns DND on
const mediaPermBtn = document.querySelector('#mediaPermBtn');
if (mediaPermBtn) mediaPermBtn.onclick = () => {
  status('Opening Notification Access settings on your phone…');
  cmd('open_notif_access');
};
const notifPermBtn = document.querySelector('#notifPermBtn');
if (notifPermBtn) notifPermBtn.onclick = () => {
  status('Opening Notification Access settings on your phone…');
  cmd('open_notif_access');
};
// v3.98 (rn): Ring/Mute feature removed.
const toggleState = {};
document.querySelectorAll('[data-cmd]').forEach(b => b.onclick = () => {
  const c = b.dataset.cmd;
  if (TOGGLES[c]) {
    // Phone ki asal halat se ulta bhejo — pehle hamesha on jaata tha,
    // isliye off kabhi hota hi nahi tha.
    const cur = toggleState[TOGGLES[c]] ?? state?.phone?.[TOGGLES[c]] ?? false;
    toggleState[TOGGLES[c]] = !cur;
    b.style.opacity = !cur ? '1' : '.45';
    status(`${b.title}: turning ${!cur ? 'on' : 'off'} on phone…`);
    cmd(c, { on: !cur });
    return;
  }
  if (c === 'media_play') b.textContent = b.textContent === '▶' ? '⏸' : '▶';
  cmd(c === 'media_play' && b.textContent === '▶' ? 'media_pause' : c);
});
// Connected-only action row (Ring Phone / Stop Ringing / Disconnect).
const phoneAction = async (action, title, sub) => {
  try {
    await post('/api/local/command', { action, data: {} });
    status(title + (sub ? ' — ' + sub : ''));
    showLiveEvent(title, sub, action !== 'disconnect');
    if (action === 'disconnect') {
      disconnectNoticeUntil = Date.now() + 60000;
      pollState();   // connect interface comes back
    }
  } catch (e) {
    status(e.message);
    showLiveEvent('That did not work', e.message, false);
  }
};
// v4.33 (rn): lower Connect section gaya. Selected device
// ke naam ke bagal ek hi toggle hai: disconnected par
// green Connect, connected par Disconnect. Connect hamesha
// usi selected device ko jaata hai jo click ke pal select
// hai — alag dashConnectDevice variable hi woh jad tha
// jisse Windows tab par phone wala purana message/request
// dikh sakta tha.
window.__mydeskConnectDevice = async (device, btn) => {
  const target = device === 'pc' ? 'pc' : 'phone';
  if (btn) btn.disabled = true;
  status(target === 'pc'
    ? 'Searching for your Windows PC on this Wi-Fi…'
    : 'Searching for your phone on this Wi-Fi…');
  try {
    const d = await post('/api/local/connect-device',
      { device: target });
    const text = d.message || 'Connect request sent';
    status(text);
    showLiveEvent('Connect request sent',
      target === 'pc'
        ? 'Tap Allow on your Windows PC to connect'
        : 'Tap Allow on your phone to connect');
    pollState();
  } catch (e) {
    status(e.message);
    showLiveEvent('Could not connect', e.message, false);
  } finally {
    if (btn) btn.disabled = false;
  }
};
// Allow/Deny prompt: phone/PC wants to connect to this Mac.
let dashAllowShownFor = '';
function paintDashAllowPrompt(st) {
  const overlay = document.querySelector('#dashAllowOverlay');
  if (!overlay) return;
  const req = st && st.connectRequest;
  if (!req || !req.deviceId) {
    overlay.classList.add('hidden');
    dashAllowShownFor = '';
    return;
  }
  const key = req.deviceId + '|' + req.at;
  if (key !== dashAllowShownFor) {
    dashAllowShownFor = key;
    const kind = /^(pc|windows|win32)$/i
      .test(String(req.platform || ''))
      ? 'Windows PC' : 'phone';
    document.querySelector('#dashAllowText').textContent =
      `${req.name || 'A device'} (${kind}) wants to connect ` +
      'to this Mac. Allow it to connect automatically on ' +
      'this Wi-Fi?';
    overlay.dataset.deviceId = req.deviceId;
  }
  overlay.classList.remove('hidden');
}
async function respondDashAllow(allow) {
  const overlay = document.querySelector('#dashAllowOverlay');
  const deviceId = overlay && overlay.dataset.deviceId;
  if (!deviceId) return;
  overlay.classList.add('hidden');
  dashAllowShownFor = '';
  try {
    const r = await post('/api/local/connect-request/respond',
      { deviceId, allow });
    showLiveEvent(allow ? 'Device allowed' : 'Connection denied',
      allow ? 'It will connect automatically on this Wi-Fi'
        : 'Tap Connect on the other device to ask again',
      allow);
    status(r.message || (allow ? 'Allowed' : 'Denied'));
  } catch (e) {
    showLiveEvent('That did not work', e.message, false);
  }
  pollState();
}
document.querySelector('#dashAllowBtn')
  ?.addEventListener('click', () => respondDashAllow(true));
document.querySelector('#dashAllowDenyBtn')
  ?.addEventListener('click', () => respondDashAllow(false));
// v3.98 (rn): Ring Phone bell feature removed.
window.__mydeskDisconnect = () => phoneAction('disconnect',
  'Phone disconnected',
  'Tap Connect and Allow on your phone to reconnect');
document.querySelectorAll('[data-call]').forEach(b => b.onclick = () => {
  const action = b.dataset.call;
  // v4.02 (rn repeat): command kabhi Mac mic permission ke
  // peeche nahi atkega. Pehle wahi await hota tha, isliye
  // Speaker/Answer phone tak pahuncha hi nahi aur controllers
  // kaam nahi kar rahe the. Audio gesture mein shuru karo,
  // command usi pal alag se bhejo.
  // Speaker = phone ka loudspeaker. Mac voice alag Mac/Phone
  // toggle se hai — dono ek button mein ghule hue the.
  if (action === 'answer') startMacCallAudio(action, true);
  if (action === 'mute') callAudio.muted = true;
  if (action === 'unmute') callAudio.muted = false;
  if (action === 'speaker_on' || action === 'speaker_off') {
    b.dataset.call = action === 'speaker_on'
      ? 'speaker_off' : 'speaker_on';
    b.classList.toggle('is-on', action === 'speaker_on');
    b.classList.toggle('is-off', action !== 'speaker_on');
  }
  post('/api/local/call-command', {action}).then(() => {
    status(action === 'speaker_on'
      ? 'Phone speaker on'
      : action === 'speaker_off'
        ? 'Phone speaker off — voice on the phone'
        : action === 'answer'
          ? 'Answering — call voice on this Mac'
          : 'Call command sent to phone');
    if (action === 'end' || action === 'reject' ||
        action === 'speaker_off')
      stopMacCallAudio(false);
  }).catch((e) => status(e.message))
    .finally(() => pollState());
});
// Voice toggle (rn v3.77): ek hi button. Phone par ho to
// pehli baar dabane se voice Mac mein, dobara dabane se
// voice wapas phone mein. Button par woh naam dikhta hai
// jahan dabane se voice jayegi.
let voiceRouteOverride = null;
const voiceRouteBtn = document.querySelector('#voiceRouteBtn');
if (voiceRouteBtn) voiceRouteBtn.onclick = async () => {
  const toMac = voiceRouteBtn.dataset.nextRoute !== 'phone';
  // Turant flip, taaki pollState se pehle dobara dabane par
  // doosri baar phone wala action hi jaye.
  voiceRouteOverride = { route: toMac ? 'mac' : 'phone',
    at: Date.now() };
  paintVoiceRoute(toMac);
  // v4.02: Mac route alag action hai; Speaker button phone
  // loudspeaker hi rahega. Command mic permission se pehle.
  if (toMac) startMacCallAudio('voice-mac', true);
  try {
    await post('/api/local/call-command',
      { action: toMac ? 'audio_mac_on' : 'audio_mac_off' });
    status(toMac
      ? 'Call voice on this Mac — Mac microphone and speaker'
      : 'Call voice on the phone');
  } catch (e) { status(e.message); }
  if (!toMac) stopMacCallAudio(false);
  pollState();
};
function paintVoiceRoute(onMac) {
  const b = document.querySelector('#voiceRouteBtn');
  if (!b) return;
  b.dataset.nextRoute = onMac ? 'phone' : 'mac';
  b.textContent = onMac ? 'Phone' : 'Mac';
  b.classList.toggle('on', onMac);
  b.title = onMac
    ? 'Call voice on this Mac — tap for phone'
    : 'Call voice on phone — tap for Mac';
  b.setAttribute('aria-label', b.title);
  b.setAttribute('aria-pressed', onMac ? 'true' : 'false');
}
const callPermBtn = document.querySelector('#callPermBtn');
if (callPermBtn) callPermBtn.onclick = () => {
  status('Opening call permissions on your phone…');
  cmd('open_call_permissions');
};
// Mac se dial (rn v3.81: Calls/Contacts section nahi).

// Call symbol haalat (rn): Speaker on = bhara rang, off =
// kata nishaan; Mute on = bhara rang + kata, off = saaf mic.
function paintCallSymbols(call) {
  for (const id of ['#liveSpeakerBtn']) {
    const b = $(id); if (!b) continue;
    b.dataset.call = call.speaker ? 'speaker_off' : 'speaker_on';
    b.classList.toggle('is-on', !!call.speaker);
    b.classList.toggle('is-off', !call.speaker);
    b.title = call.speaker
      ? 'Phone speaker on — tap to turn phone speaker off'
      : 'Phone speaker off — tap for phone speaker';
    b.setAttribute('aria-label', b.title);
    b.setAttribute('aria-pressed', call.speaker ? 'true' : 'false');
  }
  const onMacRoute = call.audioRoute === 'mac';
  const muteShown = onMacRoute ? !!call.macMuted : !!call.muted;
  for (const id of ['#liveMuteBtn']) {
    const b = $(id); if (!b) continue;
    b.dataset.call = muteShown ? 'unmute' : 'mute';
    b.classList.toggle('is-on', muteShown);
    b.classList.toggle('is-off', !muteShown);
    b.title = muteShown
      ? 'Microphone muted — tap to unmute'
      : 'Microphone on — tap to mute';
    b.setAttribute('aria-label', b.title);
    b.setAttribute('aria-pressed', muteShown ? 'true' : 'false');
  }
  let onMac = onMacRoute;
  if (voiceRouteOverride) {
    if ((voiceRouteOverride.route === 'mac') === onMac ||
        Date.now() - voiceRouteOverride.at > 8000)
      voiceRouteOverride = null;
    else onMac = voiceRouteOverride.route === 'mac';
  }
  paintVoiceRoute(onMac);
}



// Mac microphone + Mac speaker call audio (rn v3.73).
// 16 kHz PCM16, echo cancellation on, phone tak encrypted route.
const callAudio = { active: false, starting: false, ctx: null,
  stream: null, source: null, processor: null, gain: null,
  samples: [], sendQueue: [], sending: false, phoneSeq: 0,
  nextPlayAt: 0, muted: false, error: '', errorAt: 0,
  session: 0, chunksReceived: 0, lastChunkAt: 0,
  lastLevel: 0, compressor: null };
async function sendMacMicChunks() {
  if (callAudio.sending) return;
  callAudio.sending = true;
  try {
    while (callAudio.active && callAudio.sendQueue.length) {
      const pcm = callAudio.sendQueue.shift();
      await fetch('/api/local/call-audio/mic', {
        method: 'POST',
        headers: { 'Content-Type': 'application/octet-stream' },
        body: pcm,
      });
    }
  } catch (_) {
    // Agla chunk phir koshish karega; call control nahi rukega.
  } finally { callAudio.sending = false; }
}
function queueMacMic(floatSamples, inputRate) {
  const ratio = inputRate / 16000;
  const outLen = Math.floor(floatSamples.length / ratio);
  for (let i = 0; i < outLen; i++) {
    const at = Math.floor(i * ratio);
    callAudio.samples.push(floatSamples[at] || 0);
  }
  while (callAudio.samples.length >= 960) {
    const frame = callAudio.samples.splice(0, 960);
    const pcm = new Int16Array(960);
    if (!callAudio.muted) {
      for (let i = 0; i < frame.length; i++) {
        const v = Math.max(-1, Math.min(1, frame[i] * 1.7));
        pcm[i] = v < 0 ? v * 32768 : v * 32767;
      }
    }
    callAudio.sendQueue.push(pcm.buffer);
    if (callAudio.sendQueue.length > 12)
      callAudio.sendQueue.splice(0,
        callAudio.sendQueue.length - 12);
  }
  sendMacMicChunks();
}
async function pollPhoneCallAudio() {
  while (callAudio.active) {
    try {
      const d = await (await fetch(
        '/api/local/call-audio/phone?since=' +
        callAudio.phoneSeq)).json();
      if (!callAudio.active) break;
      if (d && d.active === false) break;
      const chunks = Array.isArray(d.chunks) ? d.chunks : [];
      if (callAudio.ctx && callAudio.ctx.state === 'suspended')
        callAudio.ctx.resume().catch(() => {});
      for (const chunk of chunks) {
        callAudio.phoneSeq = Math.max(callAudio.phoneSeq,
          Number(chunk.seq) || 0);
        const raw = atob(String(chunk.pcm || ''));
        if (!raw.length || !callAudio.ctx) continue;
        const pcm = new Int16Array(raw.length / 2);
        for (let i = 0; i < pcm.length; i++) {
          let v = raw.charCodeAt(i * 2) |
            (raw.charCodeAt(i * 2 + 1) << 8);
          if (v > 32767) v -= 65536;
          pcm[i] = v;
        }
        const ctx = callAudio.ctx;
        let sum = 0, peak = 0;
        for (let i = 0; i < pcm.length; i++) {
          const v = pcm[i] / 32768; sum += v * v;
          peak = Math.max(peak, Math.abs(v));
        }
        const rms = pcm.length ? Math.sqrt(sum / pcm.length) : 0;
        callAudio.chunksReceived += 1;
        callAudio.lastChunkAt = Date.now();
        callAudio.lastLevel = rms;
        // Halki awaaz ko sunai dene layak karo (rn repeat):
        // adaptive gain, compressor clipping rokega.
        const gain = Math.max(1.9, Math.min(9,
          rms > 0.001 ? 0.16 / rms : 1.9));
        const buffer = ctx.createBuffer(1, pcm.length, 16000);
        const channel = buffer.getChannelData(0);
        for (let i = 0; i < pcm.length; i++)
          channel[i] = Math.max(-1, Math.min(1,
            pcm[i] / 32768 * gain));
        const src = ctx.createBufferSource();
        src.buffer = buffer;
        src.connect(callAudio.compressor || ctx.destination);
        const now = ctx.currentTime;
        if (!callAudio.nextPlayAt ||
            callAudio.nextPlayAt < now + 0.03 ||
            callAudio.nextPlayAt > now + 0.65)
          callAudio.nextPlayAt = now + 0.12;
        src.start(callAudio.nextPlayAt);
        callAudio.nextPlayAt += buffer.duration;
      }
      if (!chunks.length)
        await new Promise((r) => setTimeout(r, 80));
    } catch (_) {
      await new Promise((r) => setTimeout(r, 250));
    }
  }
}
async function startMacCallAudio(reason = 'call', force = false) {
  if (callAudio.active || callAudio.starting) {
    if (callAudio.ctx && callAudio.ctx.state === 'suspended')
      callAudio.ctx.resume().catch(() => {});
    return true;
  }
  if (!force && callAudio.errorAt &&
      Date.now() - callAudio.errorAt < 30000) return false;
  callAudio.starting = true;
  try {
    const started = await post('/api/local/call-audio/start',
      { source: reason });
    callAudio.session = started.session || 0;
    // Speaker playback pehle (rn repeat jad): Mac mic permission
    // fail ho jaye tab bhi saamne wale ki voice Mac speaker par
    // aani chahiye; pehle getUserMedia fail = playback bhi band.
    const AudioCtx = window.AudioContext ||
      window.webkitAudioContext;
    if (!AudioCtx) throw new Error(
      'Mac speaker audio is not available in MyDesk.');
    // v4.02: WKWebView mein 16 kHz context kabhi suspended/
    // silent reh jata tha; default rate par 16 kHz buffer
    // WebAudio khud resample karega, Mac speaker chalega.
    callAudio.ctx = new AudioCtx();
    // Resume par atakna nahi (rn repeat v3.79): bina gesture
    // ke resume() kabhi pura hi nahi hota tha, starting
    // hamesha true reh jata tha aur toggle bhi mar jata tha.
    // Thoda intezaar karke aage badho; poll har chunk par
    // phir resume try karega, click par bhi hoga.
    await Promise.race([
      callAudio.ctx.resume().catch(() => {}),
      new Promise((r) => setTimeout(r, 800)),
    ]);
    try {
      callAudio.compressor =
        callAudio.ctx.createDynamicsCompressor();
      callAudio.compressor.threshold.value = -24;
      callAudio.compressor.ratio.value = 8;
      callAudio.compressor.connect(callAudio.ctx.destination);
    } catch (_) { callAudio.compressor = null; }
    callAudio.active = true;
    callAudio.error = ''; callAudio.errorAt = 0;
    callAudio.phoneSeq = 0; callAudio.nextPlayAt = 0;
    callAudio.chunksReceived = 0; callAudio.lastChunkAt = 0;
    callAudio.lastLevel = 0;
    pollPhoneCallAudio();
    // Mac mic alag koshish: fail ho to sirf mic error, speaker
    // playback chalta rahega.
    try {
      if (!navigator.mediaDevices?.getUserMedia)
        throw new Error('Mac microphone is not available in MyDesk.');
      callAudio.stream = await navigator.mediaDevices.getUserMedia({
        audio: { echoCancellation: true, noiseSuppression: true,
          autoGainControl: true, channelCount: 1 },
        video: false,
      });
      if (!callAudio.active) {
        callAudio.stream?.getTracks().forEach((t) => t.stop());
        return true;
      }
      if (callAudio.ctx.state === 'suspended')
        await Promise.race([
          callAudio.ctx.resume().catch(() => {}),
          new Promise((r) => setTimeout(r, 800)),
        ]);
      callAudio.source =
        callAudio.ctx.createMediaStreamSource(callAudio.stream);
      callAudio.processor =
        callAudio.ctx.createScriptProcessor(1024, 1, 1);
      callAudio.gain = callAudio.ctx.createGain();
      callAudio.gain.gain.value = 0;
      callAudio.processor.onaudioprocess = (e) => {
        if (!callAudio.active) return;
        queueMacMic(e.inputBuffer.getChannelData(0),
          e.inputBuffer.sampleRate);
      };
      callAudio.source.connect(callAudio.processor);
      callAudio.processor.connect(callAudio.gain);
      callAudio.gain.connect(callAudio.ctx.destination);
      status('Call audio on this Mac — Mac microphone and speaker');
    } catch (micError) {
      callAudio.error = /denied|notallowed/i.test(
        `${micError.name || ''} ${micError.message || ''}`)
        ? 'Mac speaker is on. Allow Microphone for MyDesk in ' +
          'Mac Settings so your voice also goes from this Mac.'
        : 'Mac speaker is on. ' +
          (micError.message || 'Mac microphone could not start.');
      status(callAudio.error);
    }
    return true;
  } catch (e) {
    callAudio.error = e.message || 'Mac call audio could not start.';
    callAudio.errorAt = Date.now();
    status(callAudio.error);
    await stopMacCallAudio(true);
    return false;
  } finally { callAudio.starting = false; }
}
async function stopMacCallAudio(tellServer = true) {
  const wasActive = callAudio.active || callAudio.starting;
  callAudio.active = false;
  callAudio.samples = []; callAudio.sendQueue = [];
  try { callAudio.processor?.disconnect(); } catch (_) {}
  try { callAudio.source?.disconnect(); } catch (_) {}
  try { callAudio.gain?.disconnect(); } catch (_) {}
  try {
    callAudio.stream?.getTracks().forEach((t) => t.stop());
  } catch (_) {}
  try { await callAudio.ctx?.close(); } catch (_) {}
  callAudio.ctx = null; callAudio.stream = null;
  callAudio.source = null; callAudio.processor = null;
  callAudio.gain = null; callAudio.compressor = null;
  callAudio.nextPlayAt = 0;
  if (tellServer && wasActive) {
    try { await post('/api/local/call-audio/stop', {}); }
    catch (_) {}
  }
}
// Kahin bhi click ho to suspended Mac speaker jag jaye
// (rn repeat v3.79).
document.addEventListener('pointerdown', () => {
  if (callAudio.active && callAudio.ctx &&
      callAudio.ctx.state === 'suspended')
    callAudio.ctx.resume().catch(() => {});
}, true);
window.startMacCallAudio = startMacCallAudio;
window.stopMacCallAudio = stopMacCallAudio;
window.setMacCallMuted = (muted) => { callAudio.muted = !!muted; };
function callAudioDiagText(audioState) {
  const a = audioState || {};
  if (!a.active && !callAudio.active)
    return 'Call voice on phone — tap Mac for Mac speaker';
  const age = a.lastPhoneAt
    ? Math.max(0, Math.round((Date.now() - a.lastPhoneAt) / 1000))
    : null;
  const level = Math.round(Math.max(
    Number(a.phoneLevel) || 0, callAudio.lastLevel || 0) * 100);
  const chunks = Number(a.phoneChunksReceived) ||
    callAudio.chunksReceived || 0;
  if (callAudio.ctx && callAudio.ctx.state === 'suspended')
    return 'Mac speaker is paused — tap anywhere in MyDesk ' +
      'to start call voice on this Mac';
  if (!chunks)
    return 'Mac voice starting — waiting for phone audio…';
  if (age !== null && age > 4)
    return `Mac voice: no phone audio for ${age}s · ${a.route || ''}`;
  if (level <= 0)
    return `Mac voice: phone sending silence · ${a.route || ''} · ` +
      'speak on the other side to test';
  return `Mac voice on · phone audio ${level}% · ${a.route || ''}`;
}
function syncMacCallAudio(call, audioState) {
  const ongoing = call && (call.state === 'ongoing' ||
    call.state === 'offhook');
  if (!ongoing) {
    if (callAudio.active) stopMacCallAudio(false);
    return;
  }
  callAudio.muted = !!call.macMuted;
  // Sirf tab auto-start jab Mac route asal mein chuna gaya
  // ho (dial/answer/toggle). Har chalti call par khud
  // start hone se toggle ka pehla-Mac order bigadta tha
  // aur bina gesture ke speaker atak jata tha (rn v3.79).
  if (audioState && audioState.active &&
      audioState.desired && !callAudio.active)
    startMacCallAudio('ongoing-call', false);
  if (audioState && audioState.desired === false &&
      callAudio.active)
    stopMacCallAudio(false);
}

// Android template class path asal text nahi hai (rn):
// purani History mein pada ho to bhi kabhi na dikhe.
function cleanNotifText(value) {
  return String(value || '')
    .replace(/\b(?:[a-z][\w]*\.)+[A-Za-z][\w]*\$[A-Za-z][\w]*\b/gi, '')
    .split(/\r?\n/).map((line) => line.trim())
    .filter(Boolean).join('\n').trim();
}
// Notification app theme rang (rn): phone se aaya asal rang,
// na ho to jaane-pehchane app ka rang, warna MyDesk accent.
function notifColor(n) {
  const c = Number(n.color) >>> 0;
  if (c && (c & 0xffffff) !== 0)
    return '#' + (c & 0xffffff).toString(16).padStart(6, '0');
  const app = String(n.app || '').toLowerCase();
  const known = [
    ['whatsapp', '#25d366'], ['telegram', '#229ed9'],
    ['instagram', '#e1306c'], ['facebook', '#1877f2'],
    ['messenger', '#0084ff'], ['youtube', '#ff0033'],
    ['gmail', '#ea4335'], ['messages', '#1a73e8'],
    ['phone', '#34a853'], ['chrome', '#f9ab00'],
    ['spotify', '#1db954'], ['twitter', '#1d9bf0'],
    ['x', '#e7e9ea'], ['snapchat', '#f7c948'],
    ['signal', '#3a76f0'], ['paytm', '#00b9f1'],
    ['phonepe', '#5f259f'], ['gpay', '#4285f4'],
    ['google pay', '#4285f4']];
  for (const [name, hex] of known)
    if (app.includes(name)) return hex;
  return 'var(--accent2,#7dd3fc)';
}

// WhatsApp / Instagram / Facebook web (rn, 1.0.9):
// shortcut se web version Browser window me khule —
// phone connected ho ya na ho, login wahi karna hoga.
// Chupke se message bhejna mumkin nahi: draft bhara
// mil sakta hai, SEND rn khud dabayega.
const SOCIAL_SVG = {
  whatsapp: '<svg viewBox="0 0 24 24" aria-hidden="true"><path fill="currentColor" d="M17.5 14.4c-.3-.15-1.76-.87-2.03-.97-.27-.1-.47-.15-.67.15-.2.3-.77.97-.94 1.17-.17.2-.35.22-.65.07-.3-.15-1.26-.46-2.4-1.48-.89-.79-1.48-1.77-1.66-2.07-.17-.3-.02-.46.13-.61.14-.14.3-.35.45-.52.15-.18.2-.3.3-.5.1-.2.05-.38-.02-.53-.08-.15-.67-1.62-.92-2.22-.24-.58-.49-.5-.67-.51h-.57c-.2 0-.52.07-.8.37-.27.3-1.04 1.02-1.04 2.5 0 1.47 1.07 2.9 1.22 3.1.15.2 2.11 3.22 5.1 4.51.71.31 1.27.49 1.7.63.72.23 1.37.2 1.88.12.58-.09 1.76-.72 2.01-1.42.25-.7.25-1.29.17-1.42-.07-.13-.27-.2-.57-.35M12.04 21.79h-.01a9.87 9.87 0 0 1-5.03-1.38l-.36-.21-3.74.98 1-3.65-.24-.37a9.86 9.86 0 1 1 8.38 4.63m0-21.79C5.5 0 .16 5.34.16 11.9c0 2.1.55 4.14 1.59 5.95L.06 24l6.3-1.65a11.9 11.9 0 0 0 5.68 1.45h.01c6.55 0 11.89-5.34 11.89-11.9C23.93 5.35 18.6 0 12.04 0"/></svg>',
  instagram: '<svg viewBox="0 0 24 24" aria-hidden="true"><path fill="currentColor" d="M12 2.16c3.2 0 3.58.01 4.85.07 3.25.15 4.77 1.69 4.92 4.92.06 1.27.07 1.65.07 4.85s-.01 3.58-.07 4.85c-.15 3.23-1.66 4.77-4.92 4.92-1.27.06-1.64.07-4.85.07s-3.58-.01-4.85-.07c-3.26-.15-4.77-1.7-4.92-4.92C2.17 15.58 2.16 15.2 2.16 12s.01-3.58.07-4.85C2.38 3.92 3.9 2.38 7.15 2.23 8.42 2.17 8.8 2.16 12 2.16M12 0C8.74 0 8.33.01 7.05.07 2.7.27.27 2.69.07 7.05.01 8.33 0 8.74 0 12s.01 3.41.07 4.95c.2 4.36 2.62 6.78 6.98 6.98C8.33 23.99 8.74 24 12 24s3.67-.01 4.95-.07c4.35-.2 6.78-2.62 6.98-6.98.06-1.28.07-1.69.07-4.95s-.01-3.41-.07-4.95C23.73 2.7 21.31.27 16.95.07 15.67.01 15.26 0 12 0m0 5.84A6.16 6.16 0 1 0 18.16 12 6.16 6.16 0 0 0 12 5.84M12 16a4 4 0 1 1 4-4 4 4 0 0 1-4 4m6.41-11.85a1.44 1.44 0 1 0 1.44 1.44 1.44 1.44 0 0 0-1.44-1.44"/></svg>',
  facebook: '<svg viewBox="0 0 24 24" aria-hidden="true"><path fill="currentColor" d="M24 12.07C24 5.45 18.63.07 12 .07S0 5.45 0 12.07c0 5.99 4.39 10.95 10.13 11.86v-8.39H7.08v-3.47h3.05V9.43c0-3.01 1.79-4.67 4.53-4.67 1.31 0 2.69.24 2.69.24v2.95h-1.52c-1.49 0-1.95.93-1.95 1.87v2.25h3.32l-.53 3.47h-2.8v8.39C19.62 23.02 24 18.06 24 12.07"/></svg>',
};
const SOCIAL_WEB = {
  whatsapp: { label: 'WhatsApp', icon: SOCIAL_SVG.whatsapp,
    url: 'https://web.whatsapp.com/' },
  instagram: { label: 'Instagram', icon: SOCIAL_SVG.instagram,
    url: 'https://www.instagram.com/' },
  facebook: { label: 'Facebook', icon: SOCIAL_SVG.facebook,
    url: 'https://www.facebook.com/' },
};
function socialKeyOf(value) {
  const v = String(value || '').toLowerCase();
  if (/whatsapp|com\.whatsapp/.test(v)) return 'whatsapp';
  if (/instagram|com\.instagram/.test(v)) return 'instagram';
  if (/facebook|com\.facebook|katana/.test(v))
    return 'facebook';
  return '';
}
// Notification me app ka saaf naam (rn): package naam
// (com.whatsapp / com.instagram.android /
// com.facebook.katana) kabhi na dikhe.
function notifAppLabel(n) {
  const key = socialKeyOf(n && (n.package || '')) ||
    socialKeyOf(n && (n.app || ''));
  if (key) return SOCIAL_WEB[key].label;
  const app = cleanNotifText(n && n.app);
  if (/telegram|org\.telegram|thunderdog/i
      .test(String((n && n.package) || '') + ' ' + app))
    return 'Telegram';
  if (/messenger|com\.facebook\.orca/i
      .test(String((n && n.package) || '') + ' ' + app))
    return 'Messenger';
  if (app && !/^[a-z][\w]*(\.[\w]+)+$/i.test(app))
    return app;
  const pkg = String((n && n.package) || app || '')
    .split('.').filter(Boolean).pop() || '';
  return pkg ? pkg.charAt(0).toUpperCase() + pkg.slice(1)
    : 'Phone';
}
function openSocialWeb(key, urlOverride, note) {
  const app = SOCIAL_WEB[key];
  if (!app) return false;
  if (typeof showPage === 'function')
    showPage('browser');
  const addr = $('#addr');
  const url = urlOverride || app.url;
  if (addr) addr.value = url;
  openPage(url, { newTab: true });
  status(note || (app.label + ' Web opening in Browser — ' +
    'log in there if it asks.'));
  return true;
}
function socialShortcutControls() {
  return Object.keys(SOCIAL_WEB).map((key) => ({
    i: SOCIAL_WEB[key].icon, l: SOCIAL_WEB[key].label,
    cls: 'social-' + key,
    title: 'Open ' + SOCIAL_WEB[key].label + ' Web',
    fn: () => openSocialWeb(key),
  }));
}
// Voice draft ke liye naam -> number: favourites, phone
// contacts, recent calls — jo pehle se app me hai wahi.
// Ek se zyada alag number mile to guess nahi.
function findContactNumber(name) {
  const want = String(name || '').toLowerCase()
    .replace(/\s+/g, ' ').trim();
  if (!want) return { matches: [] };
  const pool = [
    ...((settings && settings.favouriteContacts) || []),
    ...((state && state.contacts &&
      state.contacts.contacts) || []),
    ...((state && state.recents &&
      state.recents.recents) || []),
  ].filter((c) => c && c.name && c.number);
  const norm = (v) => String(v).toLowerCase()
    .replace(/\s+/g, ' ').trim();
  let hits = pool.filter((c) => norm(c.name) === want);
  if (!hits.length)
    hits = pool.filter((c) =>
      norm(c.name).startsWith(want + ' ') ||
      norm(c.name).split(' ')[0] === want);
  if (!hits.length)
    hits = pool.filter((c) => norm(c.name).includes(want));
  const byNumber = new Map();
  for (const c of hits) {
    const d = String(c.number).replace(/\D/g, '');
    if (d.length >= 10) byNumber.set(d.slice(-10), c);
  }
  return { matches: [...byNumber.values()] };
}
function whatsappIntlNumber(number) {
  let d = String(number || '').replace(/\D/g, '');
  if (d.length === 11 && d.startsWith('0')) d = d.slice(1);
  // 10 ank ka number: India ka maan kar 91 jodo, warna
  // WhatsApp Web chat khol hi nahi payega.
  if (d.length === 10) d = '91' + d;
  return d.length >= 11 ? d : '';
}
// Draft bhara WhatsApp Web kholo; SEND rn khud dabayega.
// Number na mile / kai mile to saaf batao, message copy
// karne ki koshish karo — jhootha "bhej diya" kabhi nahi.
async function openWhatsAppDraft(name, message) {
  const text = String(message || '').trim();
  const { matches } = findContactNumber(name);
  if (matches.length === 1) {
    const phone = whatsappIntlNumber(matches[0].number);
    if (phone) {
      const url = 'https://web.whatsapp.com/send?phone=' +
        phone + (text
          ? '&text=' + encodeURIComponent(text) : '');
      openSocialWeb('whatsapp', url,
        'WhatsApp Web: ' + matches[0].name +
        ' ki chat khul rahi hai, message bhara milega — ' +
        'check karke SEND aap khud dabayein. ' +
        'Message abhi bheja nahi gaya hai.');
      return 'draft';
    }
  }
  let copied = false;
  if (text && navigator.clipboard &&
      navigator.clipboard.writeText) {
    try {
      await navigator.clipboard.writeText(text);
      copied = true;
    } catch { copied = false; }
  }
  const why = matches.length > 1
    ? '"' + name + '" naam ke ' + matches.length +
      ' alag number mile, isliye chat khud nahi chuni gayi.'
    : '"' + name + '" ka number contacts / favourites / ' +
      'recent calls me nahi mila.';
  openSocialWeb('whatsapp', null,
    'WhatsApp Web khul raha hai. ' + why + ' Chat khud ' +
    'chunein' + (text
      ? (copied
        ? ', message copy ho gaya hai — paste karke ' +
          'SEND aap khud dabayein.'
        : ', message "' + text + '" likh kar SEND aap ' +
          'khud dabayein.')
      : ' aur SEND aap khud dabayein.') +
    ' Message abhi bheja nahi gaya hai.');
  return copied ? 'copied' : 'manual';
}

// Mac se reply (rn): box khule, draft poll par na ude,
// Send asal notification action se phone se jaye.
let openReplyKey = '';
const replyDrafts = {};
function wireNotifReply(list) {
  list.querySelectorAll('[data-reply-key]').forEach((b) => {
    b.onclick = () => {
      const key = b.dataset.replyKey;
      openReplyKey = openReplyKey === key ? '' : key;
      list.dataset.sig = '';
      pollState();
      setTimeout(() => {
        const input = list.querySelector(
          '.notif-reply-input');
        if (input) input.focus();
      }, 350);
    };
  });
  const input = list.querySelector('.notif-reply-input');
  if (input) {
    input.oninput = () => {
      replyDrafts[openReplyKey] = input.value;
    };
    input.onkeydown = (e) => {
      if (e.key === 'Enter') {
        const send = list.querySelector(
          '[data-reply-send]');
        if (send) send.click();
      }
    };
  }
  list.querySelectorAll('[data-reply-send]').forEach((b) => {
    b.onclick = () => {
      const key = b.dataset.replySend;
      const box = list.querySelector('.notif-reply-input');
      const text = (box?.value || '').trim();
      if (!text) { status('Write a reply first'); return; }
      b.disabled = true; b.textContent = 'Sending…';
      post('/api/local/notification-reply', { key, text })
        .then((d) => {
          if (d.ok) {
            status('Reply sent from this Mac');
            delete replyDrafts[key];
            openReplyKey = '';
            list.dataset.sig = '';
          } else {
            status(d.error ||
              'Reply could not be sent');
            b.disabled = false; b.textContent = 'Send';
          }
          pollState();
        })
        .catch((e) => {
          status(e.message);
          b.disabled = false; b.textContent = 'Send';
        });
    };
  });
}

// Slide ya double-tap karke notification remove (rn):
// dono tareeke — list se turant hate, phone par bhi
// dismiss ho, sweep se wapas na aaye (server tombstone).
function wireNotifSwipe(list) {
  const dismiss = (el, dir = 1) => {
    el.style.transition = 'transform .18s,opacity .18s';
    el.style.transform = `translateX(${dir > 0 ? 420 : -420}px)`;
    el.style.opacity = '0';
    const body = { key: el.dataset.notifKey || '',
      app: el.dataset.notifApp || '',
      title: el.dataset.notifTitle || '',
      text: el.dataset.notifText || '' };
    setTimeout(() => el.remove(), 190);
    post('/api/local/notification-dismiss', body)
      .then(() => { status('Notification removed');
        list.dataset.sig = ''; pollState(); })
      .catch((err) => status(err.message));
  };
  list.querySelectorAll('.notif-item').forEach((el) => {
    el.ondblclick = (e) => {
      if (e.target.closest('button,input')) return;
      dismiss(el);
    };
    el.onpointerdown = (e) => {
      if (e.target.closest('button,input')) return;
      const startX = e.clientX, startY = e.clientY;
      let dx = 0, dragging = false;
      el.setPointerCapture(e.pointerId);
      el.onpointermove = (ev) => {
        dx = ev.clientX - startX;
        if (!dragging && Math.abs(dx) > 8 &&
            Math.abs(dx) > Math.abs(ev.clientY - startY))
          dragging = true;
        if (dragging) {
          el.style.transform = `translateX(${dx}px)`;
          el.style.opacity =
            String(Math.max(0.25, 1 - Math.abs(dx) / 220));
        }
      };
      el.onpointerup = el.onpointercancel = () => {
        el.onpointermove = null;
        if (dragging && Math.abs(dx) > 90) {
          dismiss(el, dx > 0 ? 1 : -1);
        } else {
          el.style.transition = 'transform .15s,opacity .15s';
          el.style.transform = ''; el.style.opacity = '';
          setTimeout(() => { el.style.transition = ''; }, 160);
        }
      };
    };
  });
}


async function dialNumber(number) {
  const n = String(number || '').trim();
  if (!n) { status('Enter a number first'); return; }
  status(`Calling ${n}…`);
  await startMacCallAudio('dial', true);
  post('/api/local/call-dial', { number: n })
    .then((d) => {
      status(d.ok ? `Calling ${n} — Mac microphone and ` +
        'Mac speaker will be used'
        : (d.error || 'Call could not be dialled'));
      pollState();
    })
    .catch((e) => status(e.message));
}
// Dial kiya poora number ek saath dikhe (rn): input poori
// chaudaai par hai, lamba number ho to font khud chhota ho.
function fitDialNumber() {
  const input = $('#dialNumber');
  if (!input) return;
  const len = input.value.length;
  input.style.fontSize = (len <= 13 ? 15 :
    len <= 16 ? 13 : len <= 19 ? 12 : 11) + 'px';
  input.title = input.value;
}

// Dial digits se matching contacts (rn v3.63): number dabate
// hi jinke number mein woh digits aayein woh contact dikhein;
// click par seedha call lag jaye (rn v3.67).
function dialFieldValue() {
  return String($('#dialNumber')?.value || '').trim();
}
// rn (27 Dec 2026): minimum 10 digit wala rule gaya —
// kam number par bhi call hoga. Lamba number (+91 ke
// saath) bhi chalega, isliye cap 15.
const DIAL_MAX_DIGITS = 15;
function dialDigitCount(v) {
  return String(v || '').replace(/\D/g, '').length;
}
function capDialValue(v) {
  let digits = 0, out = '';
  for (const ch of String(v || '')) {
    if (/\d/.test(ch)) {
      if (digits >= DIAL_MAX_DIGITS) continue;
      digits++;
    }
    out += ch;
  }
  return out;
}
function syncDialCallBtn() {
  const btn = document.querySelector('#dialCallBtn');
  if (!btn) return;
  const ready = dialDigitCount(dialFieldValue()) >= 3;
  btn.disabled = !ready;
  btn.classList.toggle('dial-call-off', !ready);
  btn.setAttribute('aria-disabled', String(!ready));
}
document.querySelectorAll('[data-digit]').forEach((b) => {
  b.onclick = () => {
    const input = $('#dialNumber');
    if (!input) return;
    if (dialDigitCount(input.value) >= DIAL_MAX_DIGITS)
      return;
    input.value = capDialValue(input.value + b.dataset.digit);
    refreshDialField();
  };
});
const dialBackBtn = document.querySelector('#dialBackBtn');
if (dialBackBtn) {
  // Single click: one digit. Quick double press only: clear all.
  // Slow repeated clicks keep deleting one digit at a time (rn).
  let lastDialBackAt = 0;
  dialBackBtn.onclick = () => {
    const input = $('#dialNumber');
    if (!input) return;
    const now = Date.now();
    if (now - lastDialBackAt < 350) {
      input.value = '';
      lastDialBackAt = 0;
    } else {
      input.value = input.value.slice(0, -1);
      lastDialBackAt = now;
    }
    refreshDialField();
  };
}
const dialCallBtn = document.querySelector('#dialCallBtn');
if (dialCallBtn) dialCallBtn.onclick = () => {
  if (dialDigitCount(dialFieldValue()) < 3) return;
  dialNumber($('#dialNumber')?.value);
};
syncDialCallBtn();
// Dialpad open par 4 recent contacts (rn): sirf naam,
// number bilkul nahi dikhega. Naam click = seedha call.
// Naam phone ke recent call history (CallLog CACHED_NAME)
// se aate hain — Contacts permission bilkul nahi (rn).
// v3.85 jad: pehle ek hi baar manga jata tha aur woh bhi
// app load par disconnected haalat mein; server ok:false
// deta tha (error nahi), isliye latch kabhi reset nahi
// hota tha aur connect ke baad recents kabhi aate hi nahi
// the. Ab: sirf connected par mango, khaali/error par
// throttled retry, dialpad khulne par refresh.
let recentContactsAskedAt = 0;
let recentContactsInFlight = false;
let recentContactsSig = '';
function paintRecentContacts() {
  const box = document.querySelector('#recentContacts');
  if (!box) return;
  const rows = (state?.recents?.recents || []);
  const seen = new Set(); const top = [];
  for (const r of rows) {
    const name = String(r?.name || '').trim();
    const number = String(r?.number || '').trim();
    if (!name || !number) continue;
    // Naam ki jagah sirf number ho to woh naam nahi hai.
    const nameDigits = name.replace(/\D/g, '');
    const numberDigits = number.replace(/\D/g, '');
    if (name === number ||
        (nameDigits && nameDigits === numberDigits) ||
        nameDigits.length >= name.replace(/[\s+()-]/g, '').length)
      continue;
    const key = numberDigits.slice(-10);
    if (seen.has(key)) continue;
    seen.add(key); top.push({ name, number });
    if (top.length >= 10) break;
  }
  const typedValue = dialFieldValue();
  const typed = !!typedValue;
  const needsPerm = !!state?.recents?.needsCallLogPermission;
  // v4.33: digits type karte hi matching recent contacts
  // neeche dikhein, matched digits blue. Bina type kiye
  // sirf naam (purana rule waisa hi).
  const typedDigits = typedValue.replace(/\D/g, '');
  const matches = typed && typedDigits
    ? top.filter((r) =>
        r.number.replace(/\D/g, '').includes(typedDigits))
    : [];
  // v1.0.9 (rn): Recent Calls column hamesha dikhe — 10
  // naam tak; naam na hon to saaf hint, khaali jagah nahi.
  const show = dialModeNow() === 'dial' &&
    (typed ? matches.length > 0 : true);
  // Har 300 ms poll par innerHTML dobara banane se click
  // beech mein kho jata tha; sirf badlaav par repaint.
  const shown = typed ? matches : top;
  const sig = show
    ? shown.map((r) => r.name + '|' + r.number).join('~') +
      '|' + typedDigits +
      (!top.length ? (needsPerm ? '|perm' : '|empty') : '')
    : '';
  if (sig === recentContactsSig) return;
  recentContactsSig = sig;
  box.classList.toggle('hidden', !show);
  if (!show) { box.innerHTML = ''; return; }
  if (!top.length) {
    box.innerHTML = '<div class="recent-contact-hint">' +
      (needsPerm
        ? 'Allow Call Control on your phone to see recent ' +
          'names here.'
        : 'No recent calls yet.') + '</div>';
    return;
  }
  const highlight = (number) => {
    if (!typedDigits) return '';
    const digits = number.replace(/\D/g, '');
    const at = digits.indexOf(typedDigits);
    if (at < 0) return escHtml(number);
    return escHtml(digits.slice(0, at)) +
      '<mark class="dial-match">' +
      escHtml(digits.slice(at, at + typedDigits.length)) +
      '</mark>' + escHtml(digits.slice(at + typedDigits.length));
  };
  box.innerHTML = shown.map((r, i) =>
    `<button type="button" class="recent-contact" ` +
    `data-recent="${i}">${escHtml(r.name)}` +
    (typed ? `<small class="recent-number">` +
      `${highlight(r.number)}</small>` : '') +
    `</button>`).join('');
  box.querySelectorAll('[data-recent]').forEach((b) => {
    b.onclick = () => dialNumber(shown[+b.dataset.recent].number);
  });
}
function askRecentContacts(force = false) {
  if (recentContactsInFlight) return;
  // Disconnected par mangna bekaar hai aur purana latch
  // yahi phansta tha — connected hote hi poll mangega.
  if (!state?.connected) return;
  const now = Date.now();
  const have = (state?.recents?.recents || []).length > 0;
  const wait = force ? 5000 : (have ? 60000 : 8000);
  if (now - recentContactsAskedAt < wait) return;
  recentContactsAskedAt = now;
  recentContactsInFlight = true;
  post('/api/local/recents', {})
    .then(() => pollState())
    .catch(() => {})
    .finally(() => { recentContactsInFlight = false; });
}
function setDialMode(mode) {
  // Dial pad ab dashboard ke Call sheet mein hai (rn:
  // purana phone visual gaya). 'home' = sheet band.
  const card = document.querySelector('#callCard');
  if (!card) return;
  const home = mode === 'home';
  card.classList.remove('show-recents', 'show-contacts');
  card.classList.toggle('show-home', home);
  const overlay = document.querySelector('#dashCallOverlay');
  if (overlay) overlay.classList.toggle('hidden', home);
  if (!home) askRecentContacts(true);
  paintRecentContacts();
  syncDialResults();
}
function setDialRecents(on) {
  if (!on && dialModeNow() !== 'home') setDialMode('dial');
}
function dialModeNow() {
  const card = document.querySelector('#callCard');
  if (card?.classList.contains('show-home'))
    return 'home';
  return 'dial';
}
// App khulne par dashboard; dial pad Call control se khulega.
setDialMode('home');
// Results (rn v3.66): contact results phone ke top se dial
// pad tak ki jagah lein aur usi area mein scroll hon.
function syncDialResults() {
  const card = document.querySelector('#callCard');
  const panel = document.querySelector('#typedPanel');
  const display = document.querySelector('#typedNumberDisplay');
  if (!card) return;
  const value = dialFieldValue();
  const typed = !!value && dialModeNow() === 'dial';
  card.classList.toggle('has-typed-number', typed);
  card.classList.toggle('has-dial-results', typed);
  if (panel) panel.classList.toggle('hidden', !typed);
  if (display) {
    display.textContent = value;
    display.style.fontSize = (value.length <= 6 ? 44 :
      value.length <= 10 ? 36 : value.length <= 13 ? 30 : 24) + 'px';
  }
}
const dialInput = document.querySelector('#dialNumber');
// Ek hi dial/search field (rn v3.64): naam likho to contact
// search (dial pad hide, contacts ko jagah), ank likho/dabao
// to matching contacts pad ke upar. Alag search section nahi.
function paintDialPadForSearch() {
  // v3.81: sirf numpad hai, search par bhi hide nahi hoga.
  document.querySelector('#dialPad')
    ?.classList.remove('hidden');
}
function refreshDialField() {
  const input = $('#dialNumber');
  if (input) input.value = capDialValue(input.value);
  syncDialCallBtn();
  if (dialFieldValue() && dialModeNow() === 'home')
    setDialMode('dial');
  fitDialNumber();
  paintDialPadForSearch();
  syncDialResults();
  paintRecentContacts();
}
if (dialInput) {
  dialInput.addEventListener('input', refreshDialField);
  dialInput.addEventListener('keydown', (e) => {
    if (e.key !== 'Enter') return;
    if (dialDigitCount(dialInput.value) < 3) return;
    dialNumber(dialInput.value);
  });
  fitDialNumber();
}
const typedDisplay = document.querySelector('#typedNumberDisplay');
if (typedDisplay) typedDisplay.onclick = () => dialInput?.focus();
document.addEventListener('keydown', (e) => {
  if (dialModeNow() !== 'dial' || e.metaKey || e.ctrlKey || e.altKey)
    return;
  const t = e.target;
  if (t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' ||
      t.isContentEditable)) return;
  if (/^[0-9*#]$/.test(e.key) && dialInput) {
    if (dialDigitCount(dialInput.value) >= DIAL_MAX_DIGITS)
      return;
    dialInput.value = capDialValue(dialInput.value + e.key);
    refreshDialField();
  } else if (e.key === 'Backspace' && dialInput && dialInput.value) {
    dialInput.value = dialInput.value.slice(0, -1);
    refreshDialField();
  }
});
// Load contacts option gaya (rn): contacts apne aap load hon.
let contactsAutoTried = false;
function autoLoadContacts() {
  // Contacts option + permission band (rn v3.78): phone se
  // contacts load hi nahi honge.
  return;
  if (contactsAutoTried) return;
  contactsAutoTried = true;
  post('/api/local/contacts', {})
    .then(() => {})
    .catch(() => { contactsAutoTried = false; });
}
const contactsAllowBtn =
  document.querySelector('#contactsAllowBtn');
if (contactsAllowBtn) contactsAllowBtn.onclick = () => {
  status('Opening Contacts permission on your phone…');
  cmd('open_call_permissions');
  setTimeout(() => {
    contactsAutoTried = false; autoLoadContacts();
  }, 8000);
};
const smAllowBtn = document.querySelector('#secondMonitorAllowBtn');
if (smAllowBtn) smAllowBtn.onclick = () => {
  status('Opening second monitor permissions on your phone…');
  cmd('open_second_monitor_permissions');
};

// event notice: recent event for 3 seconds, then back to the
// waiting / connected message.
let liveEventAt = 0, liveTimer = null;
let activeTransferXhr = null, transferCancelled = false;
// v4.27 (rn): Live section deleted.
// Event feedback ab chhote toast mein, aur chalti transfer
// ka progress + Cancel transfer bar mein dikhta hai.
let notifLiveSeen = new Map();
function paintLive(title, sub, ok, filePath, kind) {
  // Phone notification sirf Live Activity me (rn) —
  // toast/banner/pop-up duplicate bilkul nahi.
  // Notification History page alag hai, wahan history
  // rehti hai.
  const isNotification = kind === 'notification' ||
    String(title || '').startsWith('🔔');
  if (isNotification &&
      /android system/i.test(String(title || '')) &&
      !/windows/i.test(navigator.userAgent || ''))
    return;
  const bar = document.querySelector('#transferBar');
  const isTransfer =
    /^(Sending|Receiving|Copying)/.test(String(title || ''));
  if (bar) {
    bar.classList.toggle('hidden', !isTransfer);
    if (isTransfer) {
      const t = document.querySelector('#transferText');
      if (t) t.textContent =
        title + (sub ? ' — ' + sub : '');
    }
  }
  const la = document.querySelector('#dashLiveActivity');
  if (la) la.textContent = title + (sub ? ' — ' + sub : '');
  // Badi/long activity par bar khud bada ho jaye taaki
  // poori activity dikhe; chhoti par wapas chhota
  // (dashboard IIFE ka dashLiveAutoExpand).
  if (typeof window.__mydeskLiveAutoExpand === 'function')
    window.__mydeskLiveAutoExpand(
      title + (sub ? ' — ' + sub : ''));
  // v1.0.9 (rn): bottom Live Activity bar khulne par
  // pichhli activity bhi dikhe. Ek jaisi lagatar entry
  // dobara nahi (transfer progress spam na bane).
  const liveList = document.querySelector('#dashLiveList');
  if (liveList && title) {
    const line = title + (sub ? ' — ' + sub : '');
    // Dedupe: wahi notification dobara aaye to Live
    // Activity me duplicate entry nahi (10 minute).
    if (isNotification) {
      const seenAt = notifLiveSeen.get(line) || 0;
      if (Date.now() - seenAt < 600000) return;
      notifLiveSeen.set(line, Date.now());
      for (const [k, at] of notifLiveSeen)
        if (Date.now() - at >= 600000)
          notifLiveSeen.delete(k);
    }
    if (liveList.firstElementChild?.dataset.line !== line) {
      const row = document.createElement('div');
      row.className = 'dash-live-row' + (ok ? '' : ' is-off');
      row.dataset.line = line;
      const when = new Date().toLocaleTimeString([], {
        hour: 'numeric', minute: '2-digit' });
      row.innerHTML = '<span class="dash-live-when">' +
        escHtml(when) + '</span><span>' + escHtml(line) +
        '</span>';
      liveList.prepend(row);
      while (liveList.children.length > 30)
        liveList.lastElementChild.remove();
    }
  }
  if (isTransfer || isNotification) return;
  const toast = document.querySelector('#dashToast');
  if (toast) {
    const msg = (ok ? '' : '! ') + title + (sub ? ' — ' + sub : '');
    // Change 21 (rn): phone se aayi file ka popup clickable —
    // click / "Show in Finder" par Finder mein file reveal.
    if (filePath) {
      toast.textContent = '';
      const span = document.createElement('span');
      span.textContent = msg + ' ';
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'toast-reveal-btn';
      btn.textContent = 'Show in Finder';
      const reveal = (e) => {
        if (e) e.stopPropagation();
        post('/api/local/reveal-file', { path: filePath })
          .catch((err) => status(err.message));
      };
      btn.onclick = reveal;
      toast.append(span, btn);
      toast.onclick = reveal;
      toast.style.cursor = 'pointer';
      toast.title = 'Click to show this file in Finder';
    } else {
      toast.textContent = msg;
      toast.onclick = null;
      toast.style.cursor = '';
      toast.title = '';
    }
    toast.classList.remove('hidden');
  }
}
let disconnectNoticeUntil = 0;
function defaultLive() {
  // Event toast 3 second baad hide (v4.27: section deleted).
  document.querySelector('#dashToast')
    ?.classList.add('hidden');
  liveTimer = null;
}
function showLiveEvent(text, sub, ok = true, hold = false) {
  liveEventAt = Date.now();
  paintLive(text, sub || '', ok);
  clearTimeout(liveTimer); liveTimer = null;
  // File transfer progress (rn): 100% tak dikhta rahe,
  // 3 second mein gayab na ho. Baaki event 3 second.
  if (!hold) liveTimer = setTimeout(defaultLive, 3000);
}
function updateLiveStatus(st) {
  // Call chal rahi hai to event notice call hi dikhayega,
  // 3-second wala hide nahi chalega (rn).
  if (st.call && st.call.state && st.call.state !== 'idle') return;
  const liveBtns = document.querySelector('#liveCallBtns');
  if (liveBtns) liveBtns.classList.add('hidden');
  const ev = st.liveStatus;
  const liveMs = Number(ev && ev.durationMs) || 3000;
  if (ev && ev.at && ev.at !== liveEventAt &&
      (ev.hold || Date.now() - ev.at < liveMs)) {
    liveEventAt = ev.at;
    paintLive(ev.text, ev.sub || '', ev.ok !== false,
      ev.filePath || '', ev.kind || '');
    clearTimeout(liveTimer); liveTimer = null;
    if (!ev.hold) liveTimer = setTimeout(defaultLive,
      Math.max(0, liveMs - (Date.now() - ev.at)));
  } else if (!ev || (!ev.hold &&
      Date.now() - (ev.at || 0) >= 3000)) {
    if (!liveTimer) document.querySelector('#dashToast')
      ?.classList.add('hidden');
  }
}
// v4.33 (rn): Connect/Disconnect ek hi toggle selected
// device ke naam ke bagal (dashboard IIFE paint karta hai).
let pollInFlight = false;
let wasPhoneConnected = false;
async function pollState() {
  if (pollInFlight) return;
  pollInFlight = true;
  try { state = await (await fetch('/api/local/state', {cache:'no-store'})).json(); }
  catch { pollInFlight = false; status('MyDesk Plus is restarting or reconnecting…'); return; }
  pollInFlight = false;
  // Send Tab buttons sirf connected device ke dikhein.
  paintSendTabButtons();
  // Save buttons bhi wahi rule (rn): disconnected ka
  // option gayab, apna device hamesha.
  if (typeof paintSaveButtons === 'function')
    paintSaveButtons();
  // Dusre device se aaya tab: Browser section khule aur
  // wahi page load ho (seq se ek hi baar; purana atka tab
  // app dobara khulne par phir nahi khulega).
  const incomingTab = state.browserOpenTab;
  if (incomingTab && incomingTab.url &&
      Number(incomingTab.seq) > lastBrowserTabSeq) {
    lastBrowserTabSeq = Number(incomingTab.seq);
    if (Date.now() - Number(incomingTab.at || 0) < 120000 &&
        /^https?:\/\//i.test(incomingTab.url)) {
      showPage('browser');
      const invoke = window.__TAURI__?.core?.invoke;
      if (invoke) invoke('open_main_window').catch(() => {});
      openPage(incomingTab.url);
      status('Tab received — opening in Browser: ' +
        incomingTab.url);
    }
  }
  const p = state.phone, c = state.computer;
  const connected = !!state.connected;
  // v3.96 (rn): connect hote hi phone visual default home
  // screen par aaye — dialpad/media/storage/notification
  // panel khula na rahe, wallpaper + home row dikhe.
  if (connected && !wasPhoneConnected) {
    closePhonePanels();
    document.querySelector('#storageModal')?.classList.add('hidden');
    setDialMode('home');
  }
  wasPhoneConnected = connected;
  document.body.classList.toggle('phone-connected', connected);
  // Connect panel device click par khulta hai (rn v4.25).
  paintDashAllowPrompt(state);
  if (!connected) {
    document.querySelector('#dashCallOverlay')
      ?.classList.add('hidden');
  }
  const detected = !connected && state.detectedDevice &&
    Date.now() - state.detectedDevice.at < 9000
    ? state.detectedDevice : null;
  // Connected wali jagah symbol + dot (rn): 📱 phone,
  // 📶 Wi-Fi, ᛒ Bluetooth — green dot connected, red dot
  // not connected. Full text nahi; pollState 300 ms par hai
  // isliye dot turant badalta hai, purana atka nahi rehta.
  // v4.07 (rn): internet speed + Wi-Fi symbol removed; battery stays.
  // v3.96 (rn): Android phone heading/paragraph removed.
  // Camera notch ke neeche green dot + device (Oppo) +
  // ms + cellular ek chhoti line mein (rn photo).
  const devName = (connected && p?.name) || detected?.name || '';
  const devMeta = connected
    ? [p?.latencyMs > 0 ? Math.round(p.latencyMs) + ' ms' : '',
       p?.network || ''].filter(Boolean).join(' · ')
    : detected ? 'Detected' : '';
  // v4.02 (rn photo): phone ke peeche notch ke neeche hari
  // blurred patti (green dot + device line) remove.
  // Connect button connect card mein hamesha (detected ho ya
  // search Connect dabane par hoga).
  // Saare status live (rn): phone storage live when connected,
  // dash (not fake zero / not stale) when not. Internet speed is
  // this Mac's own live speed, always live.
  for (const [c2, k] of Object.entries(TOGGLES)) {
    if (p && p[k] !== undefined) toggleState[k] = !!p[k];
    const btn = document.querySelector(`[data-cmd="${c2}"]`);
    if (btn) btn.style.opacity = toggleState[k] ? '1' : '.45';
  }
  // Phone volume/ringer error: show the phone's reason in event notice
  // once per distinct error, so it is clear why nothing changed.
  if (p?.toggle_error && p.toggle_error !== window._toggleErrorShown) {
    window._toggleErrorShown = p.toggle_error;
    status('Phone says: ' + p.toggle_error);
    showLiveEvent('Phone could not change that', p.toggle_error, false);
  } else if (!p?.toggle_error) {
    window._toggleErrorShown = '';
  }
  const rawMedia = state.media || {};
  // Song ka naam sirf tab, jab asal mein play ho raha ho (rn):
  // paused/stopped session ka purana naam nahi dikhega.
  const m = rawMedia.playing ? rawMedia
    : { ...rawMedia, title: '', artist: '', app: '', art: '',
        thumbnail: '', albumArt: '', artwork: '',
        position: -1, duration: -1 };
  // Media control hamesha dikhe (rn): sirf-playing-par
  // wala rule ulta, jahan remove hua tha wahi wapas.
  document.body.classList.toggle('media-playing',
    !!rawMedia.playing);
  const playBtn = document.querySelector('[data-cmd="media_play"]');
  if (playBtn) playBtn.textContent = m.playing ? '⏸' : '▶';
  if (m.error && m.title) status('Phone says: ' + m.error);
  $('#mediaTitle').textContent = m.title || 'Nothing is playing';
  $('#mediaArtist').textContent = m.title
    ? (m.artist || m.app || '') : 'Play a song on your phone';
  $('#mediaInfo').textContent = m.title
    ? `${m.title}${m.artist ? ' — ' + m.artist : ''}` : 'Nothing is playing';
  // Thumbnail cache (rn: thumbnail dikhta nahi tha) — art
  // kisi report mein na aaye to usi gaane ka purana thumbnail
  // bana rahe; gaana badle aur art na ho to fallback.
  const artKey = m.title ? `${m.title}|${m.artist || ''}` : '';
  let art = m.art || m.thumbnail || m.albumArt || m.artwork || '';
  if (art && artKey) window._artCache = { key: artKey, art };
  else if (!art && artKey && window._artCache &&
      window._artCache.key === artKey) art = window._artCache.art;
  if (art) {
    const thumb = $('#mediaThumb');
    const src = art.startsWith('data:') ? art
      : 'data:image/jpeg;base64,' + art;
    if (thumb.dataset.src !== src) { thumb.src = src; thumb.dataset.src = src; }
    thumb.classList.remove('hidden');
    $('#mediaThumbFallback').classList.add('hidden');
  } else {
    $('#mediaThumb').classList.add('hidden');
    $('#mediaThumbFallback').classList.remove('hidden');
  }
  // Notification Access na ho to phone media session dekh hi nahi
  // sakta: gaana naam/seek nahi aayega. Saaf English message +
  // ek-tap route phone par permission kholne ke liye.
  // Notification Access ki asal haalat phone device report se
  // (media report purana ho to bhi sahi dikhe).
  const notifAccess = p && typeof p.notifAccess === 'boolean'
    ? p.notifAccess : rawMedia.notifAccess;
  const notifListener = p && typeof p.notifListener === 'boolean'
    ? p.notifListener : null;
  const mediaPerm = $('#mediaPerm');
  if (mediaPerm) mediaPerm.classList.toggle('hidden',
    !(state.connected && notifAccess === false));
  const notifPerm = $('#notifPerm');
  if (notifPerm) {
    // Allow banner sirf asal permission band ho tab (rn
    // screenshot: permission already allowed thi, phir bhi
    // "Allow on phone" dikh raha tha kyunki list khaali thi).
    // List khaali hona permission band hona nahi hai.
    const showPerm = state.connected &&
      (notifAccess === false || notifListener === false);
    notifPerm.classList.toggle('hidden', !showPerm);
    const t = $('#notifPermText');
    const notifSeenAt = p ? Number(p.notifLastSeenAt) || 0 : 0;
    const notifPostedAt = p ? Number(p.notifLastPostedAt) || 0 : 0;
    const notifPending = p ? Number(p.notifPending) || 0 : 0;
    const notifError = p && p.notifLastError
      ? String(p.notifLastError) : '';
    if (t) t.textContent = notifAccess === false
      ? 'Allow Notification Access on your phone so ' +
        'notifications reach this Mac.'
      : 'Notification Access is allowed on the phone. ' +
        'The listener is reconnecting — notifications ' +
        'will sync automatically.';
    const b = $('#notifPermBtn');
    // Permission allowed ho to Allow button kabhi nahi (rn).
    if (b) b.classList.toggle('hidden',
      !(state.connected && notifAccess === false));
  }
  const notifList = $('#notifList');
  if (notifList) {
    // Poori notification (rn photo 25 Dec 02:46): 4 proper,
    // 5th aadhi kati, neeche bada khaali hissa. Jad: list
    // ki unchai 300px par atki thi aur har 300 ms poll par
    // innerHTML dobara banne se scroll upar kud jaata tha —
    // neeche scroll kar hi nahi paate the. Ab list badle
    // tabhi dobara banti hai, scroll jagah bani rehti hai,
    // aur CSS mein list card ki poori height leti hai.
    // Duplicate safety (rn): server ek entry rakhta hai,
    // phir bhi ek jaisi do dikhein to yahan ek hi dikhe.
    const seenNotif = new Set();
    // History mode (rn): Notifications aur Clear all ke
    // beech wala History button. Section se 10 second baad
    // hati notification yahan 24 ghante rehti hai.
    const histMode = !!window._notifHistoryMode;
    const histBtn = $('#notifHistoryBtn');
    if (histBtn) {
      histBtn.textContent = histMode ? 'Live' : 'History';
      histBtn.classList.toggle('primary', histMode);
    }
    const notifs = ((histMode
      ? state.notificationHistory : state.notifications) ||
      []).map((n) => ({ ...n,
        app: cleanNotifText(n.app),
        title: cleanNotifText(n.title),
        text: cleanNotifText(n.text),
        sender: cleanNotifText(n.sender) }))
      .filter((n) => {
      const k = [n.app, n.title,
        String(n.text || '').replace(/[0-9]+/g, '#')]
        .join('|').toLowerCase();
      if (seenNotif.has(k)) return false;
      seenNotif.add(k); return true;
    });
    const sig = notifs.map((n) =>
      [n.app, n.package, n.sender, n.title, n.text, n.ts,
       n.key, n.color, n.canReply].join('|'))
      .join('~') + '#' + notifAccess + '#' + notifListener +
      '#' + state.connected + '#' + openReplyKey +
      '#' + histMode;
    if (notifList.dataset.sig !== sig) {
      const keepScroll = notifList.scrollTop;
      const fmtTime = (ts) => {
        const d = new Date(Number(ts) * 1000);
        return Number(ts) > 0 && !isNaN(d)
          ? d.toLocaleString([], { day: 'numeric',
              month: 'short', hour: 'numeric',
              minute: '2-digit' }) : '';
      };
      notifList.innerHTML = notifs.length
        ? notifs.map((n) => {
          const who = n.sender && n.sender !== n.title
            ? n.sender : '';
          const color = notifColor(n);
          const key = String(n.key || '');
          const open = key && key === openReplyKey;
          // Reply sirf WhatsApp/Instagram/Telegram (rn);
          // baaki notification par Reply button nahi.
          const messaging = /whatsapp|instagram|telegram/i
            .test(String(n.app || '')) ||
            /whatsapp|instagram|telegram|thunderdog/i
            .test(String(n.package || ''));
          return '<div class="notif-item" title="Slide or double-tap to remove" ' +
            'data-notif-key="' + escHtml(key) + '" ' +
            'data-notif-app="' + escHtml(n.app || '') + '" ' +
            'data-notif-title="' + escHtml(n.title || '') + '" ' +
            'data-notif-text="' + escHtml(n.text || '') + '" ' +
            'style="--notif-color:' + color + '">' +
            '<div class="notif-head"><span class="notif-app">' +
            escHtml(notifAppLabel(n)) + '</span>' +
            '<span class="notif-time">' +
            escHtml(fmtTime(n.ts)) + '</span></div>' +
            (n.title ? '<div class="notif-title">' +
              escHtml(n.title) + '</div>' : '') +
            (who ? '<div class="notif-sender">' +
              escHtml(who) + '</div>' : '') +
            (n.text ? '<div class="notif-text">' +
              escHtml(n.text) + '</div>' : '') +
            (messaging && key
              ? '<div class="notif-reply-row">' +
                '<button class="btn notif-reply-btn" ' +
                'type="button" data-reply-key="' +
                escHtml(key) + '">' +
                (open ? 'Close reply' : '↩ Reply') +
                '</button></div>' +
                (open
                  ? '<div class="notif-reply-box">' +
                    '<input class="notif-reply-input" ' +
                    'placeholder="Reply from this Mac…" ' +
                    'value="' +
                    escHtml(replyDrafts[key] || '') + '">' +
                    '<button class="btn primary ' +
                    'notif-reply-send" type="button" ' +
                    'data-reply-send="' + escHtml(key) +
                    '">Send</button></div>'
                  : '')
              : '') +
            '</div>';
        }).join('')
        : `<div class="notif-empty">` +
          `<div class="notif-empty-title">${histMode
            ? 'No notification history yet'
            : 'No notifications yet'}</div>` +
          `<div class="muted">${histMode
            ? 'Notifications move here after 10 seconds ' +
              'and stay for 24 hours.'
            : state.connected && notifAccess === false
            ? 'Allow Notification Access on your phone to see them here.'
            : state.connected && notifListener === false
            ? 'Listener is reconnecting on your phone…'
            : 'Phone notifications will appear here.'}</div></div>`;
      notifList.dataset.sig = sig;
      notifList.scrollTop = keepScroll;
      wireNotifReply(notifList);
      if (!histMode) wireNotifSwipe(notifList);
    }
  }
  const call = state.call || {};
  const inCall = call.state && call.state !== 'idle';
  const callOn = !state.settings ||
    state.settings.callControl !== false;
  // Phone call section hamesha dikhe (rn: "calling feature
  // add nahi kiya" — card sirf call ke time dikhta tha).
  // Dial pad + contacts bhi yahi hain.
  $('#callCard').classList.toggle('hidden', !callOn);
  if (state.connected) askRecentContacts();
  paintRecentContacts();
  const show = (id, on) => {
    const el = $(id);
    if (el) el.classList.toggle('hidden', !on);
  };
  const ringing = call.state === 'ringing';
  if (inCall || call.error) {
    const label = ringing ? 'Incoming call'
      : (call.state === 'offhook' || call.state === 'ongoing')
        ? 'Call in progress' : 'Phone call';
    const who = call.name || call.number || 'Unknown caller';
    // Incoming: Answer/End/Mute (rn). Chalti call:
    // End/Speaker/Mute.
    const liveBtns = $('#liveCallBtns');
    if (liveBtns) {
      liveBtns.classList.toggle('hidden', !inCall);
      show('#liveAnswerBtn', ringing);
      show('#liveSpeakerBtn', !ringing);
      show('#voiceRoute', !ringing);
      paintCallSymbols(call);
    }
    // v4.30 (rn): Call in Progress popup deleted. Call
    // status + Answer/End/Speaker/Mute sirf Call section
    // (dial sheet) ke andar dikhte hain, popup kabhi nahi.
    const csl = $('#callStatusLine');
    if (csl) {
      csl.textContent = inCall
        ? label + ' — ' + who +
          (ringing ? '' : (call.audioError ||
            callAudio.error ||
            callAudioDiagText(state.callAudio)
            ? ' · ' + (call.audioError || callAudio.error ||
              callAudioDiagText(state.callAudio)) : ''))
        : (call.error || '');
      csl.classList.toggle('hidden', !(inCall || call.error));
    }
    paintCallSymbols(call);
  } else {
    const liveBtns = $('#liveCallBtns');
    if (liveBtns) liveBtns.classList.add('hidden');
    $('#callStatusLine')?.classList.add('hidden');
  }
  syncMacCallAudio(call, state.callAudio);
  // Permission kam ho to wajah + Allow hamesha dikhe, call
  // aane ka intezaar nahi (rn).
  const perm = $('#callPerm');
  if (perm) {
    const p = state.phone || {};
    const missing = [];
    if (p.callReadPhoneState === false)
      missing.push('Phone');
    if (p.callAnswerPerm === false) missing.push('Answer calls');
    if (p.callDialPerm === false) missing.push('Call');
    if (p.callMicPerm === false) missing.push('Microphone');
    const needsPerm = state.connected &&
      (missing.length > 0 ||
        /permission/i.test(call.error || ''));
    perm.classList.toggle('hidden', !needsPerm);
    if (needsPerm) $('#callPermText').textContent =
      'Allow on the phone: ' +
      (missing.length ? missing.join(', ') + ' permission(s)' :
        'the Phone permissions') +
      ' — then incoming calls, dialling, contacts and ' +
      'Mac microphone/speaker call audio work from this Mac.';
  }
  if (!state.connected) contactsAutoTried = false;
  else autoLoadContacts();
  updateSeekFromState(m);
  updateVolumeFromState(Number(m.volumePercent) >= 0 ? m
    : { volumePercent: p?.volumePercent });
  paintSecondMonitor(state.secondMonitor);
  updateLiveStatus(state);
  handleVoiceState(state && state.voice);
  voiceWakeSync();
  const payload = state.update.phonePayload || {};
  // v5.0.7 (rn): update ka message/error poll se mite nahi.
  // v5.0.8 (rn): "Phone update ready: no APK" jhoothi line
  // gayi — phone ki asal sthiti dikhti hai.
  const phoneVer = state.update.phoneVersionName || '';
  if (window.__updateSticky) {
    $('#updateInfo').textContent = window.__updateSticky;
  } else $('#updateInfo').textContent =
    (state.connected
      ? (phoneVer
          ? `Phone connected · MyDesk Plus v${phoneVer} on phone`
          : 'Phone connected · phone version unknown ' +
            '(update the phone app)')
      : 'Phone not connected') +
    (payload.state === 'failed'
      ? ` · ⚠ Phone update v${payload.versionName} install FAILED: ` +
        `${payload.error} — apply the Mac update file again`
      : '');
  // v5.0.8 (rn): About me teeno ke asal version.
  const av = $('#setAboutVersions');
  if (av) {
    const pcVer = (state.pc && state.pc.appVersion) || '';
    av.textContent =
      `This device: v${state.version || '…'} · ` +
      (state.connected
        ? `Phone: ${phoneVer ? 'v' + phoneVer : 'version unknown'}`
        : 'Phone: not connected') + ' · ' +
      (state.pcConnected
        ? `PC: ${pcVer ? 'v' + pcVer : 'version unknown'}`
        : 'PC: not connected');
  }
  // Connect card sirf disconnected state mein (rn);
  // connected par QR/code kahin nahi dikhega.
  document.body.classList.toggle('phone-connected', connected);
}
// Wallpaper click -> live phone screen NAYI window mein (rn):
// main window waisi hi rehti hai; nayi window drag karke kahin bhi
// (left/right) rakho, chhoti-badi karo — screen scale hoti hai aur
// full control (tap/swipe/long-press/typing/Back/Home/Recents)
// usi window mein kaam karta hai. Native Mac window mein
// window.open ko native_window.py nayi NSWindow banata hai.
let phoneWin = null;
function openPhoneScreenWindow() {
  // Wallpaper click hamesha window khole (rn: kabhi kabhi screen
  // open hi nahi hoti thi). Connected status ek pal ke liye
  // flicker ho to bhi window kholo — window khud status dikhati
  // hai aur auto-retry karti hai. Pehle se khuli window sirf
  // focus hokar band/stuck state mein atki na rahe: use dobara
  // Start bhejo, na chale to reload karo.
  if (phoneWin && !phoneWin.closed) {
    try {
      phoneWin.focus();
      if (typeof phoneWin.mydeskStart === 'function') {
        phoneWin.mydeskStart();
        return;
      }
      phoneWin.location.href = 'phone.html?t=' + Date.now();
      return;
    } catch { phoneWin = null; }
  }
  const w = window.open('phone.html?t=' + Date.now(), 'mydesk-phone',
    'width=430,height=880,resizable=yes,scrollbars=no');
  if (w) { phoneWin = w; try { w.focus(); } catch {} }
  else status('Phone screen window could not open — ' +
    'quit MyDesk completely and open it again.');
  if (!state?.connected)
    status('Phone does not look connected — the window is ' +
      'open; open MyDesk on the phone, same Wi-Fi');
}
// Phone Screen dashboard ke control se khulta hai (rn:
// purana notch/phone visual gaya).
// Dial sheet par click sheet ke andar hi rahe.
const callCardEl = document.querySelector('#callCard');
if (callCardEl) {
  callCardEl.addEventListener('click', (e) => e.stopPropagation());
  callCardEl.addEventListener('keydown', (e) => e.stopPropagation());
}
setInterval(pollState, 300);   // saare status live: 300 ms refresh

// --- Media seek bar: live position, drag to seek on the phone ---
let seekDragging = false;
let seekBase = { pos: 0, dur: 0, playing: false, at: 0, title: '' };
const fmtTime = (ms) => {
  if (!Number.isFinite(ms) || ms < 0) return '0:00';
  const t = Math.floor(ms / 1000);
  return `${Math.floor(t / 60)}:${String(t % 60).padStart(2, '0')}`;
};
function seekEstimate() {
  if (!seekBase.playing) return seekBase.pos;
  return Math.min(seekBase.dur || Infinity,
    seekBase.pos + (Date.now() - seekBase.at));
}
function paintSeek() {
  const bar = $('#seekBar'); if (!bar || seekDragging) return;
  const pos = seekEstimate(), dur = seekBase.dur;
  bar.max = dur > 0 ? dur : 1000;
  bar.value = dur > 0 ? Math.min(pos, dur) : 0;
  bar.disabled = !(dur > 0);
  $('#seekPos').textContent = fmtTime(dur > 0 ? pos : 0);
  $('#seekDur').textContent = fmtTime(dur);
}
function updateSeekFromState(m) {
  const pos = Number(m.position), dur = Number(m.duration);
  const title = m.title || '';
  if (dur > 0 && pos >= 0) {
    // Smooth: keep the local estimate if the phone agrees within
    // 2 seconds (no jumping); snap only on a real seek/song change.
    const est = seekEstimate();
    if (title !== seekBase.title || Math.abs(est - pos) > 2000 ||
        !!m.playing !== seekBase.playing) {
      seekBase = { pos, dur, playing: !!m.playing, at: Date.now(), title };
    } else {
      seekBase.dur = dur;
    }
  } else {
    // Not playing: seek bar bhi clear, purani position nahi.
    seekBase = { pos: 0, dur: 0, playing: false, at: Date.now(), title };
  }
  paintSeek();
}
setInterval(paintSeek, 250);
(() => {
  const bar = $('#seekBar'); if (!bar) return;
  bar.addEventListener('pointerdown', () => { seekDragging = true; });
  bar.addEventListener('input', () => {
    $('#seekPos').textContent = fmtTime(Number(bar.value));
  });
  bar.addEventListener('change', () => {
    seekDragging = false;
    const target = Number(bar.value);
    if (!(seekBase.dur > 0)) return;
    seekBase.pos = target; seekBase.at = Date.now();
    status(`Seeking to ${fmtTime(target)}…`);
    cmd('media_seek', { positionMs: Math.round(target) });
    paintSeek();
  });
})();

// Shortcuts: Send file / Send folder / Clipboard History.
// Folder: har file relative path ke saath streaming jaati hai,
// phone par Downloads mein waisa hi folder (subfolder samet) banta
// hai. Badi file bhi RAM mein nahi aati (fetch body = File stream).
const pick = () => { const f = $('#filePick'); f.value = ''; f.click(); };
async function sendFilesToPhone(items) {
  // items: [{file, path}] path = "Folder/sub/file.txt" ya sirf naam
  if (!items.length) return false;
  transferCancelled = false;
  const totalBytes = items.reduce((a, i) => a + (i.file.size || 0), 0);
  let doneBytes = 0;
  try {
    for (let i = 0; i < items.length; i++) {
      const { file, path: rel } = items[i];
      const pct = totalBytes > 0
        ? Math.round(doneBytes * 100 / totalBytes) : 0;
      status(`Sending ${i + 1}/${items.length}: ${rel} (${pct}%)`);
      showLiveEvent(`Sending to phone ${pct}%`,
        `${i + 1}/${items.length} · ${rel}`, true, true);
      if (transferCancelled) throw new Error('Transfer cancelled');
      await new Promise((resolve, reject) => {
        const xhr = new XMLHttpRequest();
        activeTransferXhr = xhr;
        xhr.open('POST', '/api/local/upload');
        xhr.setRequestHeader('x-file-name',
          encodeURIComponent(file.name));
        xhr.setRequestHeader('x-file-path', encodeURIComponent(rel));
        xhr.upload.onprogress = (ev) => {
          if (!ev.lengthComputable || !totalBytes) return;
          const p = Math.min(100, Math.round(
            (doneBytes + ev.loaded) * 100 / totalBytes));
          status(`Sending ${i + 1}/${items.length}: ${rel} (${p}%)`);
          showLiveEvent(`Sending to phone ${p}%`,
            `${i + 1}/${items.length} · ${rel}`, true, true);
        };
        xhr.onload = () => {
          if (xhr.status >= 200 && xhr.status < 300) resolve();
          else {
            let msg = `Could not send ${rel}`;
            try { msg = JSON.parse(xhr.responseText).error || msg; }
            catch {}
            reject(new Error(msg));
          }
        };
        xhr.onerror = () =>
          reject(new Error(`Could not send ${rel}`));
        xhr.onabort = () =>
          reject(new Error('Transfer cancelled'));
        xhr.send(file);
      });
      doneBytes += file.size || 0;
    }
    const top = items[0].path.split('/')[0];
    const isFolder = items.some((i) => i.path.includes('/'));
    status(`Sent ${items.length} file(s) — saved in phone Downloads` +
      (isFolder ? `/${top}` : ''));
    showLiveEvent(`Sent to phone 100% ✓`,
      `${items.length} file(s) · saved in phone Downloads`);
    return true;
  } catch (err) {
    status(err.message);
    showLiveEvent(transferCancelled
      ? 'Transfer cancelled' : 'File/folder could not be sent',
      err.message, false);
    return false;
  } finally { activeTransferXhr = null; }
}
document.querySelector('#cancelTransferBtn')?.addEventListener(
  'click', async () => {
    transferCancelled = true;
    try { activeTransferXhr?.abort(); } catch {}
    showLiveEvent('Cancelling transfer…',
      'Partial file will be removed', true, true);
    try {
      await fetch('/api/local/transfer-cancel', { method: 'POST' });
    } catch {}
    showLiveEvent('Transfer cancelled',
      'Partial file removed', false);
  });
// Direct picker (rn): no File/Folder chooser. In the Mac app
// the native panel selects files AND folders together; in a
// plain browser the file input selects files.
window.mydeskPickStatus = (text, done) => {
  status(text);
  showLiveEvent(done ? 'Sent to phone 100% ✓' : 'Sending to phone',
    text, !/fail|error/i.test(text), !done);
};
$('#filePick').onchange = (e) => sendFilesToPhone(
  [...e.target.files].map((f) => ({ file: f, path: f.name })));
let secondMonitorOn = false;
function paintSecondMonitor(sm) {
  if (!sm) return;
  secondMonitorOn = !!sm.active;
  const title = $('#secondMonitorTitle');
  const sub = $('#secondMonitorSub');
  if (title) title.textContent = sm.active
    ? 'Second monitor' : 'Second monitor';
  if (sub) sub.textContent = sm.starting
    ? 'Starting the phone display…'
    : sm.active && sm.phoneMessage
    ? sm.phoneMessage
    : sm.active && sm.phoneOpen
    ? 'Phone shows this computer live, full screen · ' +
      'tap to turn off'
    : sm.active
    ? 'Opening full screen on the phone… · tap to turn off'
    : sm.error
    ? sm.error
    : 'One click — phone opens full screen by itself';
  // Na khule to wajah + ek-tap Allow pakka dikhe (rn).
  const help = $('#secondMonitorHelp');
  if (help) {
    const msg = sm.active && sm.phoneMessage
      ? sm.phoneMessage : (!sm.active && sm.error ? sm.error : '');
    help.classList.toggle('hidden', !msg);
    if (msg) $('#secondMonitorHelpText').textContent = msg;
  }
}
// v3.91 (rn): Media control aur Notifications main screen
// par nahi — dono phone visual ke andar panel mein khulte
// hain. Music symbol file manager/storage ke bagal home
// row mein hai; Notifications phone ke upar se swipe ya
// top par click karne se notification centre jaise khulta hai.
function closePhonePanels(exceptId = '') {
  ['mediaSection', 'notifCard', 'toolsPanel', 'imageToolPanel'].forEach((id) => {
    if (id !== exceptId)
      document.querySelector('#' + id)?.classList.add('hidden');
  });
}
function openMediaPanel() {
  closePhonePanels('mediaSection');
  document.querySelector('#mediaSection')?.classList.remove('hidden');
}
function openNotifPanel() {
  closePhonePanels('notifCard');
  document.querySelector('#notifCard')?.classList.remove('hidden');
}
document.querySelector('#mediaCloseBtn')?.addEventListener('click', (e) => {
  e.stopPropagation();
  document.querySelector('#mediaSection')?.classList.add('hidden');
});
// Dashboard controls yahi actions chalate hain (purane
// purane symbol buttons gaye, function wahi hai).
function dashAction(act) {
  if (act === 'pdf-tool') { openToolsPanel(); return; }
  if (act === 'image-tool') { openImageToolPanel(); return; }
  if (state && !state.connected && act !== 'shelf') {
    const msg = 'Phone is not connected. Connect the phone ' +
      'first (tap the device card, tap Connect, then Allow), then ' +
      'this shortcut will work.';
    status(msg);
    showLiveEvent('Phone not connected', msg, false);
    if (act === 'send-files' || act === 'send-folder') return;
  }
  if (act === 'media-control') { openMediaPanel(); return; }
  if (act === 'phone-storage') { closePhonePanels(); openStorage(''); return; }
  if (act === 'shelf') {
    // Shelf Mac + PC dono par hai (rn): phone connected ho
    // ya na ho, Shelf khule. Band sirf rn khud karega.
    if (window.__mydeskOpenShelf) window.__mydeskOpenShelf();
    return;
  }
  if (act === 'second-monitor') {
    // Asal second monitor (rn): virtual display on/off.
    // Workspace window wala purana rasta gaya.
    const turnOn = !secondMonitorOn;
    status(turnOn ? 'Starting second monitor…'
      : 'Turning second monitor off…');
    post('/api/local/second-monitor', { on: turnOn })
      .then((d) => {
        paintSecondMonitor(d.secondMonitor);
        if (d.ok && turnOn) {
          status('Second monitor — this computer is ' +
            'live on the phone, full screen');
          showLiveEvent('Second monitor',
            'The phone opens by itself, no tap needed ' +
            'on the phone');
        } else if (d.ok) {
          status('Second monitor is off');
          showLiveEvent('Second monitor',
            'Phone display is off');
        } else {
          status(d.error || 'Second monitor could not start');
          showLiveEvent('Second monitor',
            d.error || '', false);
        }
        pollState();
      })
      .catch((e) => status(e.message));
    return;
  }
  if (act === 'send-files') {
    const bridge = window.webkit?.messageHandlers?.mydeskPick;
    if (bridge) bridge.postMessage('pick');
    else pick();
  }
}

// Browser: har search/URL naya page/tab (rn), page settings
// (back/forward/reload/zoom/share/bookmark) wahin milti hain.
let currentUrl = '';
const browserTabs = [];
let activeTab = -1;
function paintTabs() {
  // New tab plus hamesha aakhiri tab ke bagal me — tab
  // badhne par plus aage badhta rahe, fixed jagah nahi.
  $('#browserTabs').innerHTML = browserTabs.map((t, i) =>
    `<button class="browser-tab${i === activeTab ? ' on' : ''}" data-tab="${i}" type="button"><span>${escHtml(t.title || 'Welcome to MyDesk Browser')}</span><i data-close-tab="${i}" title="Close">✕</i></button>`).join('') +
    '<button class="browser-tab browser-tab-plus" id="newTabBtn" type="button" title="New tab" aria-label="New tab">+</button>';
  const plus = $('#newTabBtn');
  if (plus) plus.onclick = () => newBrowserTab();
  document.querySelectorAll('[data-tab]').forEach(b =>
    b.onclick = (e) => {
      const close = e.target.closest('[data-close-tab]');
      if (close) { closeTab(+close.dataset.closeTab); return; }
      switchTab(+b.dataset.tab);
    });
  const t = browserTabs[activeTab];
  $('#pageZoomLabel').textContent = (t ? t.zoom : 100) + '%';
  paintBrowserPagebar();
}
// Back/forward/refresh/home control bar (rn, 1.0.9):
// website khuli ho tabhi dikhe, home/new tab par bilkul
// nahi. Mac+PC dono par yahi rule.
function paintBrowserPagebar() {
  const bar = $('#browserPagebar');
  if (!bar) return;
  const t = browserTabs[activeTab];
  const open = !!(t && t.url) || !!currentUrl;
  bar.classList.toggle('show', open);
  const back = $('#pageBackBtn');
  const fwd = $('#pageForwardBtn');
  if (back) back.disabled = !(t && t.at > 0);
  if (fwd) fwd.disabled =
    !(t && t.at >= 0 && t.at < t.stack.length - 1);
}
// Address bar me pura full URL (rn): short/hostname
// nahi; lamba ho to font chhota, title me bhi pura.
function setAddrFullUrl(url) {
  const addr = $('#addr');
  if (!addr) return;
  addr.value = url || '';
  addr.title = url || '';
  addr.style.fontSize = !url ? ''
    : url.length > 110 ? '10px'
    : url.length > 75 ? '11px'
    : url.length > 52 ? '12px' : '';
  addr.scrollLeft = 0;
}
function tabTitleFor(url) {
  if (!url) return 'Welcome to MyDesk Browser';
  try { return new URL(url).hostname || url; }
  catch { return url; }
}
function showTab(t) {
  // Tab badalna sirf Browser section ke andar hai — alag
  // window nahi banti, tab/page waisa ka waisa rehta hai.
  currentUrl = t.url || '';
  setAddrFullUrl(t.url || '');
  $('#browserStatus').textContent = t.url
    ? t.url : 'Welcome to MyDesk Browser';
  $('#pageView').innerHTML = t.html || '';
  $('#pageView').style.zoom = (t.zoom || 100) + '%';
  $('#browserView').classList.toggle('loaded', !!t.html);
  paintBrowserPagebar();
  refreshBookmark();
}
function goBrowserHome() {
  const t = browserTabs[activeTab];
  if (!t) return;
  // Home bhi tab history me rahe taaki Forward se wapas
  // website par ja sakein; bar home par hide ho jata hai.
  if (t.stack[t.at] !== '') {
    t.stack = t.stack.slice(0, t.at + 1);
    t.stack.push('');
    t.at = t.stack.length - 1;
  }
  t.url = '';
  t.title = 'Welcome to MyDesk Browser';
  showTab(t);
  paintTabs();
  $('#addr').focus();
}
function newBrowserTab() {
  const t = browserTabs[activeTab];
  if (t && !t.url) { $('#addr').focus(); return; }
  browserTabs.push({ url: '', title: 'Welcome to MyDesk Browser', zoom: 100,
    html: '', stack: [], at: -1 });
  activeTab = browserTabs.length - 1;
  showTab(browserTabs[activeTab]);
  paintTabs();
  $('#addr').focus();
}
function switchTab(i) {
  if (!browserTabs[i]) return;
  activeTab = i; showTab(browserTabs[i]); paintTabs();
}
function closeTab(i) {
  browserTabs.splice(i, 1);
  if (!browserTabs.length) {
    activeTab = -1; currentUrl = '';
    setAddrFullUrl('');
    $('#browserStatus').textContent = 'Welcome to MyDesk Browser';
    $('#pageView').innerHTML = '';
    $('#browserView').classList.remove('loaded');
    paintTabs(); refreshBookmark(); return;
  }
  switchTab(Math.min(i, browserTabs.length - 1));
}
paintTabs();
const ENGINE_URLS = {
  google: 'https://www.google.com/search?q={q}',
  brave: 'https://search.brave.com/search?q={q}',
  duckduckgo: 'https://duckduckgo.com/?q={q}',
  firefox: 'https://www.google.com/search?client=firefox-b-d&q={q}',
  safari: 'https://www.google.com/search?client=safari&q={q}' };
function resolveBrowserUrl(input) {
  const q = String(input || '').trim();
  if (!q) return '';
  if (/^https?:\/\//i.test(q)) return q;
  if (!/\s/.test(q) && q.includes('.') && !q.includes('://'))
    return 'https://' + q;
  const tpl = ENGINE_URLS[settings.browserSearchEngine] ||
    ENGINE_URLS.google;
  return tpl.replace('{q}',
    encodeURIComponent(q).replace(/%20/g, '+'));
}
function openPage(input, opts) {
  opts = opts || {};
  // Search result nayi window mein (rn): page/tab mein nahi.
  // Asli web page nayi window mein khulta hai — Mac aur
  // Windows PC dono par (rn, 1.0.9). Tauri window pakki
  // hai; window.open sirf plain-browser fallback hai.
  const url = resolveBrowserUrl(input);
  if (!url) return;
  currentUrl = url;
  setAddrFullUrl(url);
  // Section tab me ye page record karo taaki tab badalna/
  // band karna/back-forward/shortcuts asal me chalein.
  // Reload ya back/forward par history stack dobara nahi
  // badhta (opts.keepStack).
  let tab = browserTabs[activeTab];
  if (!tab || opts.newTab) {
    tab = { url: '', title: 'Welcome to MyDesk Browser', zoom: 100, html: '',
      stack: [], at: -1 };
    browserTabs.push(tab);
    activeTab = browserTabs.length - 1;
  }
  tab.url = url;
  tab.title = tabTitleFor(url);
  if (!opts.keepStack && tab.stack[tab.at] !== url) {
    tab.stack = tab.stack.slice(0, tab.at + 1);
    tab.stack.push(url);
    tab.at = tab.stack.length - 1;
  }
  paintTabs();
  const invoke = window.__TAURI__?.core?.invoke;
  if (invoke) {
    $('#browserStatus').textContent =
      'Opening in a new window: ' + url;
    invoke('open_browser_window', { url })
      .then(() => {
        $('#browserStatus').textContent =
          'Opened in a new window: ' + url;
      })
      .catch((e) => {
        $('#browserStatus').textContent =
          'Browser window could not open: ' + e;
      });
  } else {
    const win = window.open(url, '_blank',
      'width=1180,height=820');
    $('#browserStatus').textContent = win
      ? 'Opened in a new window: ' + url
      : 'New window could not open — try Go again.';
  }
  if (settings.browserDataMode !== 'temp')
    post('/api/browser/history', { url }).catch(() => {});
  refreshBookmark();
}
function tabNav(dir) {
  const t = browserTabs[activeTab]; if (!t) return;
  const next = t.at + dir;
  if (next < 0 || next >= t.stack.length) {
    $('#browserStatus').textContent = dir < 0
      ? 'No earlier page in this tab.'
      : 'No later page in this tab.';
    return;
  }
  t.at = next;
  if (!t.stack[next]) {
    t.url = '';
    t.title = 'Welcome to MyDesk Browser';
    showTab(t);
    paintTabs();
    return;
  }
  openPage(t.stack[next], { keepStack: true });
}
$('#pageHomeBtn').onclick = goBrowserHome;
$('#pageBackBtn').onclick = () => tabNav(-1);
$('#pageForwardBtn').onclick = () => tabNav(1);
function reloadBrowserTab() {
  const url = currentUrl || ($('#addr').value || '').trim();
  if (!url) {
    $('#browserStatus').textContent =
      'Open a page first — then reload it.';
    return;
  }
  openPage(url, { keepStack: true });
}
$('#pageReloadBtn').onclick = reloadBrowserTab;
function tabZoom(delta) {
  const t = browserTabs[activeTab]; if (!t) return;
  t.zoom = Math.min(200, Math.max(50, t.zoom + delta));
  $('#pageView').style.zoom = t.zoom + '%'; paintTabs();
}
$('#pageZoomInBtn').onclick = () => tabZoom(10);
$('#pageZoomOutBtn').onclick = () => tabZoom(-10);
$('#pageShareBtn').onclick = async () => {
  if (!currentUrl) return;
  try {
    if (navigator.share) await navigator.share({ url: currentUrl });
    else { await navigator.clipboard.writeText(currentUrl);
      $('#browserStatus').textContent = 'Link copied: ' + currentUrl; }
  } catch { /* share band kiya */ }
};
$('#pageBookmarkBtn').onclick = () => $('#bookmarkBtn').click();
$('#openBtn').onclick = () => openPage($('#addr').value);
$('#searchBtn').onclick = () => openPage($('#addr').value);
$('#addr').onkeydown = (e) => { if (e.key === 'Enter') openPage($('#addr').value); };
// Send Tab (rn, 1.0.9): ek click me current tab dusre
// connected device ko. Mac par Send Tab to Phone /
// Send Tab to PC, PC par Send Tab to Mac / Send Tab to
// Phone. Disconnected device ka button hide rehta hai.
function sendTabPeerLabel() {
  return /windows/i.test(navigator.userAgent || '')
    ? 'Mac' : 'PC';
}
function paintSendTabButtons() {
  const phoneBtn = $('#sendTabPhoneBtn');
  const peerBtn = $('#sendTabPeerBtn');
  if (phoneBtn)
    phoneBtn.classList.toggle('hidden', !(state && state.connected));
  if (peerBtn) {
    peerBtn.textContent = 'Send Tab to ' + sendTabPeerLabel();
    peerBtn.classList.toggle('hidden', !(state && state.pcConnected));
  }
}
async function sendTabTo(target, linkUrl) {
  const label = target === 'phone' ? 'Phone' : sendTabPeerLabel();
  const typed = ($('#addr')?.value || '').trim();
  const url = resolveBrowserUrl(linkUrl || typed || currentUrl);
  const note = (m) => {
    const el = $('#browserStatus');
    if (el) el.textContent = m;
    status(m);
  };
  if (!url || !/^https?:\/\//i.test(url)) {
    note('Open a page first — then send its tab to ' + label + '.');
    return;
  }
  note('Sending tab to ' + label + '…');
  try {
    const d = await post('/api/local/browser/send-tab',
      { target, url });
    note(d.message || ('Tab sent to ' + label + ' ✓'));
  } catch (e) {
    note('Tab could not be sent to ' + label + ': ' + e.message);
  }
}
const sendTabPhoneBtn = $('#sendTabPhoneBtn');
if (sendTabPhoneBtn)
  sendTabPhoneBtn.onclick = () => sendTabTo('phone');
const sendTabPeerBtn = $('#sendTabPeerBtn');
if (sendTabPeerBtn)
  sendTabPeerBtn.onclick = () => sendTabTo('pc');
paintSendTabButtons();
// Link par right-click: wahi link bhejo (Bookmarks/
// History/page links/shortcut tiles/browser tabs).
// Sirf connected device ke option menu me aayenge; koi
// connected na ho to aam right-click hi rahega. Alag
// Browser window ke andar ka right-click webview ka apna
// hai, wahan ye menu nahi banta.
let sendTabMenu = null;
function closeSendTabMenu() {
  if (sendTabMenu) { sendTabMenu.remove(); sendTabMenu = null; }
}
document.addEventListener('click', closeSendTabMenu);
document.addEventListener('keydown', (e) => {
  if (e.key === 'Escape') closeSendTabMenu();
});
document.addEventListener('contextmenu', (e) => {
  if (e.defaultPrevented) return;
  const phoneOn = !!(state && state.connected);
  const peerOn = !!(state && state.pcConnected);
  if (!phoneOn && !peerOn) return;
  let linkUrl = '';
  const a = e.target.closest?.(
    '#page-browser a[data-open], #page-browser a[data-link], ' +
    '#page-browser a[href^="http"]');
  const tabBtn = e.target.closest?.('#browserTabs [data-tab]');
  const tile = e.target.closest?.(
    '#browserQuick [data-shortcut]');
  if (a) {
    linkUrl = a.dataset.open || a.dataset.link
      ? decodeURIComponent(a.dataset.open || a.dataset.link)
      : a.href;
  } else if (tabBtn) {
    linkUrl = browserTabs[+tabBtn.dataset.tab]?.url || '';
  } else if (tile) {
    const all = [...DEFAULT_SHORTCUTS, ...userShortcuts()];
    linkUrl = all[+tile.dataset.shortcut]?.url || '';
  }
  if (!linkUrl) return;
  e.preventDefault();
  closeSendTabMenu();
  sendTabMenu = document.createElement('div');
  sendTabMenu.className = 'send-tab-menu';
  const addItem = (text, target) => {
    const b = document.createElement('button');
    b.type = 'button';
    b.textContent = text;
    b.onclick = () => { closeSendTabMenu(); sendTabTo(target, linkUrl); };
    sendTabMenu.appendChild(b);
  };
  if (phoneOn) addItem('Send Tab to Phone', 'phone');
  if (peerOn)
    addItem('Send Tab to ' + sendTabPeerLabel(), 'pc');
  document.body.appendChild(sendTabMenu);
  const w = sendTabMenu.offsetWidth || 200;
  const h = sendTabMenu.offsetHeight || 90;
  sendTabMenu.style.left =
    Math.max(8, Math.min(e.clientX, innerWidth - w - 8)) + 'px';
  sendTabMenu.style.top =
    Math.max(8, Math.min(e.clientY, innerHeight - h - 8)) + 'px';
});
// Browser full screen (rn, 1.0.9): Mac + PC dono par.
// Button dabane par poori screen, wapas dabane ya Esc
// par right section size (940x800 fixed wapas). Asal
// kaam Rust command karta hai (setFullscreen + size
// restore); capability me allow-set-fullscreen bhi hai.
let browserFullscreen = false;
const paintFullscreenBtn = () => {
  const b = $('#browserFullscreenBtn');
  if (!b) return;
  b.textContent = browserFullscreen
    ? '⛶ Exit Full Screen' : '⛶ Full Screen';
  b.setAttribute('aria-pressed', String(browserFullscreen));
  b.title = browserFullscreen
    ? 'Exit full screen (Esc)' : 'Full screen';
};
const setBrowserFullscreen = async (on) => {
  const invoke = window.__TAURI__?.core?.invoke;
  if (invoke) {
    try {
      browserFullscreen =
        !!(await invoke('set_main_fullscreen', { on }));
    } catch (e) {
      $('#browserStatus').textContent =
        'Full screen could not change: ' + e;
    }
  } else if (on && document.documentElement
      .requestFullscreen) {
    try { await document.documentElement.requestFullscreen(); }
    catch { /* plain browser me na chale to chup */ }
    browserFullscreen = !!document.fullscreenElement;
  } else if (!on && document.fullscreenElement) {
    try { await document.exitFullscreen(); } catch {}
    browserFullscreen = false;
  }
  paintFullscreenBtn();
  // AI extension sirf full screen par (rn): full
  // screen band = DeepSeek panel + side window band.
  if (typeof syncDeepSeekFullscreen === 'function')
    syncDeepSeekFullscreen();
  if (!on && currentPage === 'browser') {
    // Full screen se wapas: usi app window ke right
    // section me Browser khula rahe, tab/page waisa ka
    // waisa — alag window bilkul nahi banti (openPage
    // yahan jaan-boojh kar nahi chalta).
    showPage('browser');
    if (currentUrl) setAddrFullUrl(currentUrl);
    paintTabs();
  }
};
const browserFsBtn = $('#browserFullscreenBtn');
if (browserFsBtn) browserFsBtn.onclick = () =>
  setBrowserFullscreen(!browserFullscreen);
document.addEventListener('keydown', (e) => {
  if (e.key === 'Escape' && browserFullscreen)
    setBrowserFullscreen(false);
});
// OS se full screen band ho (Mac green button/Esc) to
// button ki halat bhi asal halat se sync rahe.
setInterval(async () => {
  const win = window.__TAURI__?.window
    ?.getCurrentWindow?.();
  if (!win || !win.isFullscreen) return;
  try {
    const actual = await win.isFullscreen();
    if (actual !== browserFullscreen) {
      const wasFullscreen = browserFullscreen;
      browserFullscreen = actual;
      paintFullscreenBtn();
      if (typeof syncDeepSeekFullscreen === 'function')
        syncDeepSeekFullscreen();
      if (wasFullscreen && !actual &&
          currentPage === 'browser') {
        showPage('browser');
        if (currentUrl) setAddrFullUrl(currentUrl);
        paintTabs();
      }
    }
  } catch { /* capability na ho to button hi sach hai */ }
}, 1500);
paintFullscreenBtn();
// Full screen Browser minimize/hide ho (Mac yellow/red
// se hide, Windows minimize) to restore par wapas usi
// app window ke right section me khule — full screen
// band, tab/page waisa ka waisa, alag window nahi.
// Sirf focus badalna (dusri app par jana) isme nahi
// aata: visibility sirf minimize/hide par badalti hai.
let browserHiddenFullscreen = false;
document.addEventListener('visibilitychange', () => {
  if (document.hidden) {
    if (browserFullscreen && currentPage === 'browser')
      browserHiddenFullscreen = true;
    return;
  }
  if (!browserHiddenFullscreen) return;
  browserHiddenFullscreen = false;
  if (currentPage !== 'browser') return;
  showPage('browser');
  if (currentUrl) setAddrFullUrl(currentUrl);
  paintTabs();
  setBrowserFullscreen(false);
});
// Browser keyboard shortcuts (rn, 1.0.9): Mac Cmd /
// Windows Ctrl ke saath, sirf Browser khula ho tab.
// Baaki app shortcuts (open shortcut record, Settings
// Esc, typing) isse nahi tutte — modifier zaroori hai
// aur Browser band ho to handler kuch nahi karta.
// Alag page window focused ho to ye shortcuts wahan
// nahi lagte (wo webview/OS ke hain); Mac Cmd+Tab OS ka
// app-switcher hai, app use rok hi nahi sakti — tab
// badalne ko Ctrl+Tab / Cmd+number hai.
document.addEventListener('keydown', (e) => {
  if (currentPage !== 'browser') return;
  const mod = e.metaKey || e.ctrlKey;
  const key = (e.key || '').toLowerCase();
  const digit = /^Digit([1-9])$/.exec(e.code || '');
  // Tab badalna: Ctrl+Tab / Ctrl+Shift+Tab, Cmd/Ctrl+1..9
  if (e.ctrlKey && key === 'tab') {
    e.preventDefault();
    if (!browserTabs.length) return;
    const dir = e.shiftKey ? -1 : 1;
    switchTab((activeTab + dir + browserTabs.length) %
      browserTabs.length);
    return;
  }
  if (mod && digit && !e.shiftKey && !e.altKey) {
    e.preventDefault();
    const n = Number(digit[1]);
    const i = n === 9 ? browserTabs.length - 1 : n - 1;
    if (browserTabs[i]) switchTab(i);
    return;
  }
  // Back/forward: Cmd/Ctrl+[ ] , Cmd/Ctrl+←/→, Alt+←/→
  if ((mod && (key === '[' || key === 'arrowleft')) ||
      (e.altKey && key === 'arrowleft')) {
    e.preventDefault(); tabNav(-1); return;
  }
  if ((mod && (key === ']' || key === 'arrowright')) ||
      (e.altKey && key === 'arrowright')) {
    e.preventDefault(); tabNav(1); return;
  }
  if (!mod || e.altKey) return;
  // Full screen: Cmd/Ctrl+F ya Ctrl+Cmd+F
  if (key === 'f' && !e.shiftKey) {
    e.preventDefault();
    if (!e.repeat) setBrowserFullscreen(!browserFullscreen);
    return;
  }
  if (e.shiftKey) return;
  switch (key) {
    case 't':
      e.preventDefault();
      if (!e.repeat) newBrowserTab();
      break;
    case 'w':
      e.preventDefault();
      if (!e.repeat && browserTabs[activeTab])
        closeTab(activeTab);
      break;
    case 'l': {
      e.preventDefault();
      const addr = $('#addr');
      if (addr) { addr.focus(); addr.select(); }
      break;
    }
    case 'r':
      e.preventDefault();
      if (!e.repeat) reloadBrowserTab();
      break;
    case 'd':
      e.preventDefault();
      if (!e.repeat) {
        if (currentUrl) $('#bookmarkBtn').click();
        else $('#browserStatus').textContent =
          'Open a page first — then bookmark it.';
      }
      break;
  }
});
// Shortcuts 6x9 grid (rn): chaar hain to baaki blank,
// + tile se naya shortcut, grid automatically adjust.
const DEFAULT_SHORTCUTS = [
  { name: 'YouTube', url: 'youtube.com', mark: '▶', cls: 'yt' },
  { name: 'YouTube Music', url: 'music.youtube.com', mark: '♪', cls: 'ym' },
  { name: 'Google', url: 'google.com', mark: 'G', cls: 'gg' },
  { name: 'Wikipedia', url: 'wikipedia.org', mark: 'W', cls: 'wk' }];
function userShortcuts() {
  try { return JSON.parse(localStorage.getItem('mydeskShortcuts') || '[]'); }
  catch { return []; }
}
function renderShortcuts() {
  const all = [...DEFAULT_SHORTCUTS, ...userShortcuts()].slice(0, 53);
  const cells = all.map((x, i) =>
    `<button class="browser-tile" data-shortcut="${i}" type="button" title="${escHtml(x.name)}"><span class="browser-tile-mark ${x.cls || 'wk'}">${escHtml(x.mark || x.name[0] || 'S')}</span>${escHtml(x.name)}</button>`);
  cells.push('<button class="browser-tile add" id="addShortcutBtn" type="button" title="Add shortcut"><span class="browser-tile-mark wk">+</span>Add</button>');
  while (cells.length < 54)
    cells.push('<div class="browser-tile blank" aria-hidden="true"></div>');
  $('#browserQuick').innerHTML = cells.join('');
  document.querySelectorAll('[data-shortcut]').forEach(b => {
    b.onclick = () => openPage(all[+b.dataset.shortcut].url);
    b.oncontextmenu = (e) => {
      const i = +b.dataset.shortcut;
      if (i < DEFAULT_SHORTCUTS.length) return;
      e.preventDefault();
      const list = userShortcuts();
      list.splice(i - DEFAULT_SHORTCUTS.length, 1);
      localStorage.setItem('mydeskShortcuts', JSON.stringify(list));
      renderShortcuts();
    };
  });
  $('#addShortcutBtn').onclick = () => {
    const name = prompt('Shortcut name');
    if (!name) return;
    const url = prompt('Shortcut URL or search');
    if (!url) return;
    const list = userShortcuts();
    list.push({ name: name.trim(), url: url.trim(),
      mark: name.trim()[0].toUpperCase(), cls: 'wk' });
    localStorage.setItem('mydeskShortcuts', JSON.stringify(list));
    renderShortcuts();
  };
}
renderShortcuts();
// Temp/Save (rn, 1.0.9): exact naam "Temp/Save", naam
// ke neeche right corner me. Temp on = browser band
// hone par history/cookies/cache/site data delete;
// Save = data bacha rahe. Setting saved rehti hai.
function paintTempSave() {
  const temp = settings.browserDataMode === 'temp';
  for (const b of [$('#tempSaveBtn')]) {
  if (!b) continue;
  // Ek hi chhota switch: ek tap Temp, dusra tap Save;
  // jo chalu hai wo hissa green dikhta hai.
  b.classList.toggle('temp-on', temp);
  b.classList.toggle('save-on', !temp);
  b.setAttribute('aria-checked', String(temp));
  b.title = temp
    ? 'Temp/Save: Temp — browser band hone par history, cookies, cache aur site data delete hoga. Save ke liye dabao.'
    : 'Temp/Save: Save — browser data bacha rahega. Temp ke liye dabao.';
  }
}
async function toggleTempSave() {
  const next = settings.browserDataMode === 'temp'
    ? 'save' : 'temp';
  await saveSettings({ browserDataMode: next });
  paintTempSave();
  const m = next === 'temp'
    ? 'Temp/Save: Temp — browser band hone par history, cookies, cache aur site data delete hoga.'
    : 'Temp/Save: Save — browser data bacha rahega.';
  $('#browserStatus').textContent = m;
  status(m);
}
const tempSaveBtnEl = $('#tempSaveBtn');
if (tempSaveBtnEl) tempSaveBtnEl.onclick = toggleTempSave;
paintTempSave();
function faviconFor(url, saved) {
  if (saved && /^https?:\/\//i.test(saved)) return saved;
  try { return new URL(url).origin + '/favicon.ico'; }
  catch { return ''; }
}
async function refreshBookmark() {
  const list = await (await fetch('/api/browser/bookmarks')).json();
  $('#bookmarkBtn').textContent = list.some(b => b.url === currentUrl) ? '★' : '☆';
}
$('#bookmarkBtn').onclick = async () => {
  if (!currentUrl) return;
  const d = await post('/api/browser/bookmarks',
    { title: tabTitleFor(currentUrl), url: currentUrl,
      favicon: faviconFor(currentUrl) });
  $('#bookmarkBtn').textContent = d.bookmarked ? '★' : '☆';
  if (browserListKind === 'bookmarks')
    showBrowserListTracked('bookmarks');
};
$('#pdfBtn').onclick = async () => {
  // PDF plugin (rn, 1.0.9): page ka print dialog khulta
  // hai, wahan Save as PDF chunein. WebView seedha PDF
  // file save nahi kar sakta — purana /api/browser/pdf
  // stub tha, isliye woh raasta hata diya.
  if (settings.pluginPdf === false) return;
  const invoke = window.__TAURI__?.core?.invoke;
  if (!invoke) {
    $('#browserStatus').textContent =
      'PDF needs the MyDesk Plus app page window.';
    return;
  }
  try {
    await invoke('browser_print');
    $('#browserStatus').textContent =
      'Print dialog is open — choose Save as PDF there.';
  } catch (e) {
    $('#browserStatus').textContent =
      'PDF could not start: ' + (e.message || e);
  }
};
const showBrowserList = async (kind) => {
  const list = await (await fetch('/api/browser/' + kind)).json();
  $('#browserList').innerHTML = list.length ? list.map(x => {
    const fav = faviconFor(x.url, x.favicon);
    return `<div class="browser-row"><a href="#" data-open="${encodeURIComponent(x.url)}" title="${escHtml(x.url)}">${fav ? `<img class="bookmark-favicon" src="${escHtml(fav)}" alt="" referrerpolicy="no-referrer" onerror="this.remove()">` : ''}<span>${escHtml(x.title || x.url)}</span></a>
     ${kind === 'bookmarks' ? `<button class="browser-link" data-del="${encodeURIComponent(x.url)}">Remove</button>` : ''}</div>`;
  }).join('')
    : '<div class="muted">Nothing here yet.</div>';
  document.querySelectorAll('[data-open]').forEach(a => a.onclick = (e) => {
    e.preventDefault(); openPage(decodeURIComponent(a.dataset.open)); });
  document.querySelectorAll('[data-del]').forEach(b => b.onclick = async () => {
    await post('/api/browser/bookmarks/delete', { url: decodeURIComponent(b.dataset.del) });
    showBrowserList('bookmarks'); refreshBookmark(); });
};
const showBrowserListTracked = async (kind) => {
  browserListKind = kind;
  await showBrowserList(kind);
};
$('#bookmarksBtn').onclick = () => {
  if (browserListKind === 'bookmarks' &&
      settings.browserBookmarkBar === false) {
    browserListKind = '';
    $('#browserList').innerHTML = '';
    return;
  }
  showBrowserListTracked('bookmarks');
};
$('#historyBtn').onclick = () =>
  showBrowserListTracked('history');
async function clearBrowserHistory() {
  await post('/api/browser/history/clear');
  $('#browserStatus').textContent = 'History cleared.';
  if (browserListKind === 'history')
    showBrowserListTracked('history');
}
$('#clearHistoryBtn').onclick = clearBrowserHistory;
// Bookmark bar setting: on ho to bookmarks title bar ke
// neeche bar ki tarah dikhte rahein, off ho to list band
// (Bookmarks button se tab bhi khul sakti hai).
function paintBookmarkBar() {
  if (settings.browserBookmarkBar === false) {
    if (browserListKind === 'bookmarks') {
      browserListKind = '';
      $('#browserList').innerHTML = '';
    }
  } else if (currentPage === 'browser' &&
             browserListKind !== 'history') {
    showBrowserListTracked('bookmarks');
  }
}
// Browser ki apni Settings (rn, 1.0.9): search engine,
// Temp/Save, ad-block, bookmark bar, downloads folder,
// history clear, Extensions — sab saved.
function paintBrowserSettings() {
  renderEngines();
  paintTempSave();
  const modeSel = $('#browserModeSelect');
  if (modeSel)
    modeSel.value = settings.browserMode || 'app';
  paintPlugins();
  const bar = $('#browserBookmarkBarToggle');
  if (bar) bar.classList.toggle('on',
    settings.browserBookmarkBar !== false);
  paintAiExtensionToggles();
  paintDefaultExtensionToggles();
  const folder = $('#browserDownloadFolder');
  const custom = $('#browserDownloadCustom');
  if (folder && custom) {
    const v = settings.browserDownloadFolder || 'downloads';
    if (['downloads', 'desktop', 'documents'].includes(v)) {
      folder.value = v;
      custom.classList.add('hidden');
    } else {
      folder.value = 'custom';
      custom.value = v;
      custom.classList.remove('hidden');
    }
  }
}
const browserSettingsBtn = $('#browserSettingsBtn');
if (browserSettingsBtn) browserSettingsBtn.onclick = () => {
  const panel = $('#browserSettingsPanel');
  panel.classList.toggle('hidden');
  if (!panel.classList.contains('hidden')) {
    paintBrowserSettings();
    loadExtensionsList();
  }
};
const bookmarkBarToggle = $('#browserBookmarkBarToggle');
if (bookmarkBarToggle)
  bookmarkBarToggle.onclick = async () => {
    await saveSettings({
      browserBookmarkBar:
        settings.browserBookmarkBar === false });
    paintBrowserSettings();
    paintBookmarkBar();
  };
const downloadFolderSel = $('#browserDownloadFolder');
if (downloadFolderSel) downloadFolderSel.onchange = async () => {
  const custom = $('#browserDownloadCustom');
  if (downloadFolderSel.value === 'custom') {
    custom.classList.remove('hidden');
    custom.focus();
    return;
  }
  custom.classList.add('hidden');
  await saveSettings({
    browserDownloadFolder: downloadFolderSel.value });
  $('#browserStatus').textContent =
    'Downloads folder saved: ' +
    downloadFolderSel.options[
      downloadFolderSel.selectedIndex].text;
};
const downloadCustom = $('#browserDownloadCustom');
if (downloadCustom) downloadCustom.onchange = async () => {
  const path = downloadCustom.value.trim();
  if (!path) return;
  await saveSettings({ browserDownloadFolder: path });
  paintBrowserSettings();
  $('#browserStatus').textContent =
    'Downloads folder saved: ' + path;
};
const clearHistorySettingsBtn = $('#browserClearHistoryBtn');
if (clearHistorySettingsBtn)
  clearHistorySettingsBtn.onclick = clearBrowserHistory;
// Extensions: Chrome Web Store khul sakta hai, .crx/.zip
// file save ho sakti hai — par Chrome extension is
// WebView me chal hi nahi sakta, message saaf hai.
async function loadExtensionsList() {
  const el = $('#extensionsList');
  if (!el) return;
  try {
    const d = await (await fetch(
      '/api/local/browser/extensions')).json();
    el.textContent = d.extensions && d.extensions.length
      ? 'Saved extension files (not active):\n' +
        d.extensions.join('\n')
      : 'No extension files saved yet.';
  } catch {
    el.textContent = 'Extension files could not be listed.';
  }
}
document.querySelectorAll('[data-ext-download]')
  .forEach((b) => {
    b.onclick = () => {
      // AI extension (ChatGPT) sirf full screen
      // Browser par (rn); baaki default extension
      // download page waise hi khulega. Claude ka
      // download button hai hi nahi.
      if (/chatgpt/i.test(b.dataset.extDownload) &&
          !aiFullscreenGate()) return;
      openPage(b.dataset.extDownload);
    };
  });
document.querySelectorAll('[data-ext-activate]')
  .forEach((b) => {
    b.onclick = () => {
      const m = b.dataset.extActivate +
        ' cannot be activated: Chrome extensions cannot ' +
        "run in this app's WebView (WKWebView on Mac, " +
        'WebView2 on Windows). It is not active.';
      const note = $('#extensionsNote');
      if (note) note.textContent = m;
      $('#browserStatus').textContent = m;
    };
  });
// AI extensions (ChatGPT/Gemini) by default list me
// hain, har ek ka on/off switch hai — par switch sirf
// pasand save karta hai (localStorage; settings backend
// unknown key nahi rakhta). Sach saaf dikhta hai: on
// hone par bhi extension is WebView me active NAHI hota,
// site/browser data read/write asal me nahi hota.
const AI_EXT_KEY = 'mydeskAiExtensions';
function aiExtensionPrefs() {
  let saved = {};
  try {
    saved = JSON.parse(
      localStorage.getItem(AI_EXT_KEY) || '{}') || {};
  } catch { saved = {}; }
  // Claude yahan nahi hai (rn): paid plan hai, download
  // nahi hoga — na button, na switch, na saved pasand.
  return {
    chatgpt: saved.chatgpt !== false,
    gemini: saved.gemini !== false,
  };
}
function paintAiExtensionToggles() {
  const prefs = aiExtensionPrefs();
  document.querySelectorAll('[data-ai-ext-toggle]')
    .forEach((b) => {
      const on = prefs[b.dataset.aiExtToggle] !== false;
      b.classList.toggle('on', on);
      b.setAttribute('aria-checked', String(on));
      const status = document.querySelector(
        '[data-ai-ext-status="' +
        b.dataset.aiExtToggle + '"]');
      if (status) status.textContent = on
        ? 'On (saved preference) — not active: this ' +
          'WebView cannot run Chrome extensions, so it ' +
          'cannot read or write site or browser data here.'
        : 'Off — not active in this WebView.';
    });
}
document.querySelectorAll('[data-ai-ext-toggle]')
  .forEach((b) => {
    b.onclick = () => {
      // AI extension option sirf full screen Browser
      // par kaam karega (rn).
      if (!aiFullscreenGate()) return;
      const prefs = aiExtensionPrefs();
      const key = b.dataset.aiExtToggle;
      prefs[key] = prefs[key] === false;
      try {
        localStorage.setItem(AI_EXT_KEY,
          JSON.stringify(prefs));
      } catch { /* pasand save na ho to bhi message saaf */ }
      paintAiExtensionToggles();
      const m = prefs[key]
        ? b.dataset.aiExtName + ' is on as a saved ' +
          'preference only — it is NOT active: Chrome ' +
          "extensions cannot run in this app's WebView " +
          '(WKWebView on Mac, WebView2 on Windows), so ' +
          'it cannot read or write site or browser data ' +
          'here. ' + (key === 'gemini'
            ? 'Gemini is built into Google Chrome itself, ' +
              'so there is no extension to download.'
            : 'Use Download to open its Chrome Web ' +
              'Store page for Google Chrome.')
        : b.dataset.aiExtName + ' is off. It was not ' +
          'active in this WebView.';
      const note = $('#extensionsNote');
      if (note) note.textContent = m;
      $('#browserStatus').textContent = m;
    };
  });
paintAiExtensionToggles();
// Default extensions (uBlock Origin / Adaptive Tab Color /
// Muse) — teeno ka ALAG on/off switch (rn, 1.0.9). AI
// walo ki tarah switch sirf pasand save karta hai: Chrome
// extension is WebView me chal hi nahi sakta, isliye on
// hone par bhi active NAHI dikhaya jata. Built-in ad-block
// alag hai, uBlock Origin ke naam par nahi.
const DEFAULT_EXT_KEY = 'mydeskDefaultExtensions';
function defaultExtensionPrefs() {
  let saved = {};
  try {
    saved = JSON.parse(
      localStorage.getItem(DEFAULT_EXT_KEY) || '{}') || {};
  } catch { saved = {}; }
  return {
    ublock: saved.ublock !== false,
    adaptiveTabColor: saved.adaptiveTabColor !== false,
    muse: saved.muse !== false,
  };
}
function paintDefaultExtensionToggles() {
  const prefs = defaultExtensionPrefs();
  document.querySelectorAll('[data-default-ext-toggle]')
    .forEach((b) => {
      const on = prefs[b.dataset.defaultExtToggle] !== false;
      b.classList.toggle('on', on);
      b.setAttribute('aria-checked', String(on));
      const status = document.querySelector(
        '[data-default-ext-status="' +
        b.dataset.defaultExtToggle + '"]');
      if (status) status.textContent = on
        ? 'On (saved preference) — not active: this ' +
          'WebView cannot run Chrome extensions.'
        : 'Off — not active in this WebView.';
    });
}
document.querySelectorAll('[data-default-ext-toggle]')
  .forEach((b) => {
    b.onclick = () => {
      const prefs = defaultExtensionPrefs();
      const key = b.dataset.defaultExtToggle;
      prefs[key] = prefs[key] === false;
      try {
        localStorage.setItem(DEFAULT_EXT_KEY,
          JSON.stringify(prefs));
      } catch { /* pasand save na ho to bhi message saaf */ }
      paintDefaultExtensionToggles();
      const m = prefs[key]
        ? b.dataset.defaultExtName + ' is on as a saved ' +
          'preference only — it is NOT active: Chrome ' +
          "extensions cannot run in this app's WebView " +
          '(WKWebView on Mac, WebView2 on Windows). Use ' +
          'Download to open its Chrome Web Store page ' +
          'for Google Chrome.'
        : b.dataset.defaultExtName + ' is off. It was not ' +
          'active in this WebView.';
      const note = $('#extensionsNote');
      if (note) note.textContent = m;
      $('#browserStatus').textContent = m;
    };
  });
paintDefaultExtensionToggles();
// DeepSeek built-in extension (rn, 1.0.9): apna side
// panel Browser me, website bagal wali side window me
// (chat.deepseek.com iframe embed mana karta hai:
// frame-ancestors 'none' — panel ke andar website
// dikhana jhooth hota). Read/write asal hai: Rust
// command page window me script chala kar title/URL/
// text laata hai aur focused text box me text bharta
// hai; DeepSeek ke chat box me bhi wahi tareeka hai,
// Send nahi dabta. Login rn khud site par karega,
// password yahan kabhi nahi maanga/store hota.
// AI extension sirf full screen Browser par kaam
// karte hain (rn): full screen na ho to panel/option
// kaam nahi karega, saaf message dikhega.
const DEEPSEEK_EXT_KEY = 'mydeskDeepSeekExtension';
const AI_FULLSCREEN_MSG = 'AI Chat opens here in ' +
  'MyDesk Plus. Internet is required.';
function deepseekExtensionOn() {
  // Privacy (rn): extension off = page/data bilkul nahi
  // padha jayega. Pasand settings me bhi save hoti hai
  // taaki Rust side bhi gate kar sake; purani
  // localStorage 'off' bhi off hi maani jayegi.
  if (settings && settings.deepseekExtensionOn === false)
    return false;
  try {
    return localStorage.getItem(DEEPSEEK_EXT_KEY) !== 'off';
  } catch { return true; }
}
function deepseekOffGate() {
  if (deepseekExtensionOn()) return true;
  hideDeepSeekPanel(true);
  deepseekStatus('AI Chat (DeepSeek) is off — ' +
    'nothing was read or sent. Turn it on in ' +
    'Browser Settings > Extensions first.');
  return false;
}
function aiFullscreenGate() {
  // rn (27 Dec 2026): AI Chat isi window me use hoga,
  // full-screen ki shart nahi.
  return true;
}
function paintDeepSeekExtension() {
  const on = deepseekExtensionOn();
  const toggle = $('#deepseekExtToggle');
  if (toggle) {
    toggle.classList.toggle('on', on);
    toggle.setAttribute('aria-checked', String(on));
  }
  const st = $('#deepseekExtStatus');
  if (st) st.textContent = on
    ? 'On — AI Chat button in the full-screen ' +
      'Browser toolbar. Internet required; no API key.'
    : 'Off — AI Chat panel is hidden.';
  const btn = $('#deepseekBtn');
  if (btn) btn.classList.toggle('hidden', !on);
  if (!on) hideDeepSeekPanel(true);
}
function hideDeepSeekPanel(closeWindow) {
  const panel = $('#deepseekPanel');
  if (panel) panel.classList.add('hidden');
  const btn = $('#deepseekBtn');
  if (btn) btn.setAttribute('aria-pressed', 'false');
  if (closeWindow) {
    const invoke = window.__TAURI__?.core?.invoke;
    if (invoke)
      invoke('deepseek_panel', { open: false })
        .catch(() => {});
  }
}
// Full screen band hote hi panel band + side window
// band, taaki AI extension full screen ke bahar kaam
// na kare. Full screen khulne par panel khud nahi
// khulta — DeepSeek button dabana hoga.
function syncDeepSeekFullscreen() {
  // rn: full screen band hone par bhi AI Chat chale.
}
function deepseekStatus(m) {
  const el = $('#deepseekStatus');
  if (el) el.textContent = m;
  $('#browserStatus').textContent = m;
}
async function openDeepSeekSite() {
  const invoke = window.__TAURI__?.core?.invoke;
  if (invoke) {
    await invoke('deepseek_panel', { open: true });
    return true;
  }
  // Plain browser fallback: alag window hi khul sakti
  // hai, page read/write wahan mumkin nahi.
  return !!window.open('https://chat.deepseek.com/',
    '_blank', 'width=430,height=820');
}
const deepseekBtn = $('#deepseekBtn');
if (deepseekBtn) deepseekBtn.onclick = async () => {
  if (!deepseekExtensionOn()) return;
  if (!aiFullscreenGate()) return;
  const panel = $('#deepseekPanel');
  const showing = panel &&
    !panel.classList.contains('hidden');
  if (showing) { hideDeepSeekPanel(false); return; }
  if (panel) panel.classList.remove('hidden');
  deepseekBtn.setAttribute('aria-pressed', 'true');
  try {
    const ok = await openDeepSeekSite();
    deepseekStatus(ok
      ? 'AI Chat (DeepSeek) is open in the side ' +
        'window. Log in there if needed, then type ' +
        'your question here or use Read current page.'
      : 'AI Chat window could not open — check the ' +
        'internet connection and try again.');
  } catch (e) {
    deepseekStatus('DeepSeek could not open: ' + e);
  }
};
const deepseekPanelClose = $('#deepseekPanelClose');
if (deepseekPanelClose)
  deepseekPanelClose.onclick = () =>
    hideDeepSeekPanel(false);
const deepseekOpenBtn = $('#deepseekOpenBtn');
if (deepseekOpenBtn) deepseekOpenBtn.onclick = async () => {
  if (!deepseekOffGate()) return;
  if (!aiFullscreenGate()) return;
  try {
    const ok = await openDeepSeekSite();
    deepseekStatus(ok
      ? 'AI Chat side window is open.'
      : 'AI Chat window could not open — check the ' +
        'internet connection and try again.');
  } catch (e) {
    deepseekStatus('DeepSeek could not open: ' + e);
  }
};
const deepseekReadBtn = $('#deepseekReadBtn');
if (deepseekReadBtn) deepseekReadBtn.onclick = async () => {
  if (!deepseekOffGate()) return;
  if (!aiFullscreenGate()) return;
  const invoke = window.__TAURI__?.core?.invoke;
  const box = $('#deepseekText');
  if (!invoke) {
    // Plain browser: dusri window ka page padhna
    // cross-origin ki wajah se mumkin nahi — sirf
    // current URL/title jo app ko pata hai.
    if (box) box.value = (currentUrl || '') +
      '\n\n(Page text cannot be read in a plain ' +
      'browser window — open MyDesk Plus app for ' +
      'page read/write.)';
    deepseekStatus('Only the page URL is available ' +
      'here; page text read needs the MyDesk Plus app.');
    return;
  }
  deepseekStatus('Reading current page…');
  try {
    const d = await invoke('browser_page_read');
    if (!d || d.ok === false)
      throw new Error((d && d.error) ||
        'Page could not be read.');
    const parts = [d.title || '', d.url || ''];
    if (d.selection)
      parts.push('Selected text:\n' + d.selection);
    if (d.text) parts.push(d.text);
    if (box) box.value = parts.filter(Boolean)
      .join('\n\n');
    deepseekStatus('Page read ✓ — check the text, ' +
      'then Send text to DeepSeek.');
  } catch (e) {
    deepseekStatus('Page could not be read: ' +
      (e.message || e));
  }
};
const deepseekSendBtn = $('#deepseekSendBtn');
if (deepseekSendBtn) deepseekSendBtn.onclick = async () => {
  if (!deepseekOffGate()) return;
  if (!aiFullscreenGate()) return;
  const text = ($('#deepseekText')?.value || '').trim();
  if (!text) {
    deepseekStatus('Nothing to send — read the page ' +
      'or type text first.');
    return;
  }
  const invoke = window.__TAURI__?.core?.invoke;
  if (!invoke) {
    try {
      await navigator.clipboard.writeText(text);
      deepseekStatus('Text copied ✓ — paste it into ' +
        'DeepSeek (a plain browser cannot fill the ' +
        'DeepSeek chat box directly).');
    } catch {
      deepseekStatus('Copy the text and paste it into ' +
        'DeepSeek.');
    }
    return;
  }
  deepseekStatus('Sending text to DeepSeek…');
  try {
    await openDeepSeekSite();
    // Side window abhi khuli ho to page load/login me
    // time lag sakta hai — chat box milne tak kuch
    // baar try karo, phir saaf message.
    let lastErr = '';
    for (let i = 0; i < 10; i++) {
      const d = await invoke('deepseek_fill', { text });
      if (d && d.ok) {
        deepseekStatus('Text is in DeepSeek\'s chat ' +
          'box ✓ — check it and press Send there.');
        return;
      }
      lastErr = (d && d.error) || lastErr;
      await new Promise((r) => setTimeout(r, 800));
    }
    throw new Error(lastErr ||
      'DeepSeek chat box not found.');
  } catch (e) {
    deepseekStatus('Text could not be sent to ' +
      'DeepSeek: ' + (e.message || e));
  }
};
const deepseekInsertBtn = $('#deepseekInsertBtn');
if (deepseekInsertBtn)
  deepseekInsertBtn.onclick = async () => {
    if (!deepseekOffGate()) return;
    if (!aiFullscreenGate()) return;
    const text = $('#deepseekText')?.value || '';
    if (!text.trim()) {
      deepseekStatus('Nothing to insert — type or ' +
        'read text first.');
      return;
    }
    const invoke = window.__TAURI__?.core?.invoke;
    if (!invoke) {
      try {
        await navigator.clipboard.writeText(text);
        deepseekStatus('Text copied ✓ — paste it into ' +
          'the page (a plain browser cannot insert ' +
          'into another window\'s page).');
      } catch {
        deepseekStatus('Copy the text and paste it ' +
          'into the page.');
      }
      return;
    }
    deepseekStatus('Inserting into page…');
    try {
      const d = await invoke('browser_page_write',
        { text });
      if (!d || d.ok === false)
        throw new Error((d && d.error) ||
          'Text could not be inserted.');
      deepseekStatus('Inserted into the page ✓' +
        (d.target ? ' (' + d.target + ')' : '') +
        ' — check the page window.');
    } catch (e) {
      deepseekStatus('Text could not be inserted: ' +
        (e.message || e));
    }
  };
const deepseekExtToggle = $('#deepseekExtToggle');
if (deepseekExtToggle)
  deepseekExtToggle.onclick = async () => {
    const next = !deepseekExtensionOn();
    // On karna full screen par hi; OFF kabhi bhi ho
    // sake taaki page padhna turant band ho.
    if (next && !aiFullscreenGate()) return;
    try {
      localStorage.setItem(DEEPSEEK_EXT_KEY,
        next ? 'on' : 'off');
    } catch { /* pasand save na ho to bhi toggle chale */ }
    await saveSettings({ deepseekExtensionOn: next });
    paintDeepSeekExtension();
    if (!next) hideDeepSeekPanel(true);
    const m = next
      ? 'AI Chat (DeepSeek) is on. Use the AI Chat ' +
        'button in full-screen Browser (internet ' +
        'required).'
      : 'AI Chat (DeepSeek) is off. Panel and side ' +
        'window are closed.';
    const note = $('#extensionsNote');
    if (note) note.textContent = m;
    $('#browserStatus').textContent = m;
  };
paintDeepSeekExtension();

// Voice control (rn, 1.0.9): mic button title bar me.
// Bolne se isi device par app ke command chalte hain —
// Dashboard/Tools/Browser/Settings, naya tab, tab band,
// search, AI Chat, back/forward/reload. Web Speech API
// (SpeechRecognition) SIRF on-device (processLocally)
// chalega — privacy (rn): awaaz cloud par kabhi nahi
// jayegi. Jahan on-device recognition nahi hai
// (WKWebView/WebView2 me aam taur par API hi nahi,
// Chrome me cloud wala) wahan mic dabane par saaf
// message dikhega, jhootha "listening" nahi.
function voiceCommandFor(raw) {
  const orig = String(raw || '')
    .replace(/[.!?।]/g, ' ').replace(/\s+/g, ' ')
    .trim();
  const t = orig.toLowerCase()
    .replace(/,/g, ' ').replace(/\s+/g, ' ').trim();
  if (!t) return null;
  // WhatsApp draft (rn, 1.0.9): "WhatsApp par <naam> ko
  // Hello message karo" — chat/message bhara khule jahan
  // mumkin, SEND rn khud dabayega. Naam/message asal
  // case me rakho, isliye orig par match.
  const cleanName = (v) => String(v || '').trim()
    .replace(/\s+(ji|bhaiya|bhai|didi|sir|madam|जी)$/i, '')
    .trim();
  const cleanMsg = (v) => {
    const m = String(v || '').trim()
      .replace(/^(?:ki|that)\s+/i, '');
    return m ? m.charAt(0).toUpperCase() + m.slice(1) : m;
  };
  const WA = '(?:whatsapp|व्हाट्सएप|वाट्सएप)';
  const KO = '\\s+(?:ko|को)\\s+';
  const MSG = '\\s+(?:message|msg|मैसेज|संदेश)\\s+' +
    '(?:karo|kar do|bhejo|bhej do|करो|भेजो)$';
  let w = orig.match(new RegExp('^' + WA +
      '(?:\\s+web)?(?:\\s+(?:par|पर))?\\s+(.+?)' + KO +
      '(.+?)' + MSG, 'i')) ||
    orig.match(new RegExp('^(.+?)' + KO + WA +
      '(?:\\s+(?:par|पर))?\\s+(.+?)' + MSG, 'i')) ||
    orig.match(new RegExp('^' + WA +
      '(?:\\s+web)?(?:\\s+(?:par|पर))?\\s+(.+?)' + KO +
      '(.+?)\\s+(?:bhejo|bhej do|भेजो)$', 'i'));
  if (w && cleanName(w[1]) && cleanMsg(w[2]))
    return { action: 'whatsapp-draft',
      name: cleanName(w[1]), message: cleanMsg(w[2]) };
  w = orig.match(/^message\s+(.+?)\s+on\s+whatsapp(?:\s+(?:saying|with))?\s*(.*)$/i) ||
    orig.match(/^send\s+(.+?)\s+to\s+(.+?)\s+on\s+whatsapp$/i);
  if (w) {
    const sendForm = /^send\s/i.test(orig);
    const name = cleanName(sendForm ? w[2] : w[1]);
    const message = cleanMsg(sendForm ? w[1] : w[2]);
    if (name)
      return { action: 'whatsapp-draft', name, message };
  }
  // Social web kholo: "WhatsApp kholo" / "Instagram open".
  const socialOf = (v) => /whatsapp|व्हाट्सएप|वाट्सएप/.test(v)
    ? 'whatsapp'
    : /instagram|इंस्टाग्राम|इन्स्टाग्राम/.test(v)
    ? 'instagram'
    : /facebook|फेसबुक/.test(v) ? 'facebook' : '';
  const SOC = '(?:whatsapp|instagram|facebook|' +
    'व्हाट्सएप|वाट्सएप|इंस्टाग्राम|इन्स्टाग्राम|फेसबुक)';
  if (new RegExp('^' + SOC + '(?:\\s+web)?' +
        '(?:\\s+(?:kholo|khol do|open karo|open|' +
        'खोलो|चलाओ))?$').test(t) ||
      new RegExp('^(?:kholo|khol do|open|खोलो)\\s+' +
        SOC + '(?:\\s+web)?$').test(t)) {
    const key = socialOf(t);
    if (key) return { action: 'social-open', key };
  }
  let m = t.match(/^(?:search for|search|google|खोजो|सर्च करो|सर्च)\s+(.+)$/) ||
    t.match(/^(.+?)\s+(?:search karo|search kar do|search|खोजो|सर्च करो)$/);
  if (m && m[1].trim())
    return { action: 'search', query: m[1].trim() };
  if (/new tab|naya tab|नया टैब|tab kholo|tab banao|टैब खोलो/.test(t))
    return { action: 'new-tab' };
  if (/close tab|tab band|tab close|टैब बंद/.test(t))
    return { action: 'close-tab' };
  if (/ai chat|deepseek|एआई चैट|डीपसीक/.test(t))
    return { action: 'ai-chat' };
  if (/pdf tool|पीडीएफ/.test(t))
    return { action: 'pdf-tool' };
  if (/image tool|photo tool|इमेज टूल/.test(t))
    return { action: 'image-tool' };
  if (/devices|device tab|डिवाइस/.test(t))
    return { action: 'devices' };
  if (/social|सोशल/.test(t))
    return { action: 'social' };
  if (/files|file tab|फाइल/.test(t))
    return { action: 'files' };
  if (/^ai( tab)?$|एआई टैब/.test(t))
    return { action: 'ai' };
  if (/dashboard|home|डैशबोर्ड|होम/.test(t))
    return { action: 'dashboard' };
  if (/tools|टूल्स|टूल/.test(t))
    return { action: 'tools' };
  if (/browser|ब्राउज़र|ब्राउजर/.test(t))
    return { action: 'browser' };
  if (/settings|सेटिंग/.test(t))
    return { action: 'settings' };
  if (/^(back|peeche|पीछे|वापस)/.test(t))
    return { action: 'back' };
  if (/^(forward|aage|आगे)/.test(t))
    return { action: 'forward' };
  if (/reload|refresh|रीलोड/.test(t))
    return { action: 'reload' };
  return null;
}
let voiceStatusTimer = null;
function voiceStatus(m, holdMs) {
  const el = $('#voiceCmdStatus');
  if (!el) return;
  el.textContent = m;
  el.classList.remove('hidden');
  clearTimeout(voiceStatusTimer);
  voiceStatusTimer = setTimeout(() =>
    el.classList.add('hidden'), holdMs || 4200);
}
function runVoiceCommand(cmd, heard) {
  const click = (sel) => { const b = $(sel);
    if (b) b.click(); return !!b; };
  const toBrowser = () => {
    if (currentPage !== 'browser')
      click('#dashTabBrowser');
  };
  switch (cmd.action) {
    case 'dashboard':
      click('#dashTabDash');
      voiceStatus('Dashboard open ✓'); break;
    case 'tools':
      click('#dashTabTools');
      voiceStatus('Tools open ✓'); break;
    case 'devices':
      click('#dashTabTools');
      voiceStatus('Devices open ✓'); break;
    case 'ai':
      click('#dashTabTools');
      voiceStatus('AI open ✓'); break;
    case 'social':
      click('#dashTabSocial');
      voiceStatus('Social open ✓'); break;
    case 'files':
      click('#dashTabTools');
      voiceStatus('Files open ✓'); break;
    case 'browser':
      click('#dashTabBrowser');
      voiceStatus('Browser open ✓'); break;
    case 'settings':
      if (currentPage !== 'settings')
        click('#dashTabSettings');
      voiceStatus('Settings open ✓'); break;
    case 'pdf-tool':
      click('#dashTabTools'); click('#dashToolPdfBtn');
      voiceStatus('PDF Tool open ✓'); break;
    case 'image-tool':
      click('#dashTabTools'); click('#dashToolImgBtn');
      voiceStatus('Image Tool open ✓'); break;
    case 'new-tab':
      toBrowser(); newBrowserTab();
      voiceStatus('New tab ✓ — say "search …" or type ' +
        'in the address bar.'); break;
    case 'close-tab':
      if (activeTab < 0 || !browserTabs.length) {
        voiceStatus('No browser tab is open to close.');
      } else {
        toBrowser(); closeTab(activeTab);
        voiceStatus('Tab closed ✓');
      } break;
    case 'search': {
      toBrowser();
      const addr = $('#addr');
      if (addr) addr.value = cmd.query;
      openPage(cmd.query);
      voiceStatus('Searching: ' + cmd.query + ' ✓');
      break;
    }
    case 'ai-chat': {
      toBrowser();
      const panel = $('#deepseekPanel');
      if (panel && !panel.classList.contains('hidden')) {
        voiceStatus('AI Chat is already open ✓');
      } else if (!deepseekExtensionOn() ||
          !click('#deepseekBtn')) {
        voiceStatus('AI Chat is off — turn it on in ' +
          'Browser Settings > AI Chat (DeepSeek).');
      }
      // Full screen na ho to AI Chat button khud saaf
      // message deta hai (aiFullscreenGate).
      break;
    }
    case 'social-open':
      openSocialWeb(cmd.key);
      voiceStatus(SOCIAL_WEB[cmd.key].label +
        ' Web opening in Browser — log in there if ' +
        'it asks.', 7000);
      break;
    case 'whatsapp-draft':
      // Draft hi bharega, bhejna rn ka kaam — success
      // ka jhootha daava kabhi nahi.
      voiceStatus('WhatsApp Web khul raha hai — ' +
        'message abhi bheja nahi gaya hai. Chat check ' +
        'karke SEND aap khud dabayein.', 9000);
      openWhatsAppDraft(cmd.name, cmd.message);
      break;
    case 'back':
      toBrowser(); tabNav(-1);
      voiceStatus('Back ✓'); break;
    case 'forward':
      toBrowser(); tabNav(1);
      voiceStatus('Forward ✓'); break;
    case 'reload':
      toBrowser(); reloadBrowserTab();
      voiceStatus('Reloading ✓'); break;
    default:
      voiceStatus('Heard: "' + heard + '" — command ' +
        'not recognised. Try: "Dashboard kholo", ' +
        '"WhatsApp kholo", "WhatsApp par <naam> ko ' +
        'Hello message karo", "search …".', 7000);
  }
}
const VOICE_UNAVAILABLE_MSG = 'On-device voice ' +
  'recognition is not available here, so voice ' +
  'control cannot run. Your voice is never sent to ' +
  'the cloud for recognition.';
let voiceRec = null;
let voiceListening = false;
// Wake mode (rn): 'off' | 'wake' (phrase ka intezaar)
// | 'command' (phrase ke baad kaam sun raha hai).
let voiceMode = 'off';
let voiceSeqSeen = -1;
let voiceCommandUntil = 0;
let voiceWakeRetryAt = 0;
function voiceWakePhrase() {
  const p = settings && settings.voiceWakePhrase;
  return (p && String(p).trim()) || 'Hey Desk';
}
function paintVoiceBtn() {
  const b = $('#voiceCmdBtn');
  if (!b) return;
  b.classList.toggle('listening',
    voiceListening || voiceMode === 'command');
  b.classList.toggle('wake-listening',
    voiceMode === 'wake');
  b.setAttribute('aria-pressed',
    String(voiceListening || voiceMode !== 'off'));
  b.title = voiceMode === 'command'
    ? 'Listening… speak a command'
    : voiceMode === 'wake'
    ? 'Voice wake on — say "' + voiceWakePhrase() +
      '" (mic is listening for the wake phrase)'
    : voiceListening
    ? 'Listening… tap to stop'
    : 'Voice control — tap and speak a command';
}
async function voiceNativeStart(wake) {
  const r = await post('/api/local/voice/start',
    { wake: !!wake, phrase: voiceWakePhrase() });
  voiceMode = wake ? 'wake' : 'command';
  if (!wake) voiceCommandUntil = Date.now() + 15000;
  paintVoiceBtn();
  return r;
}
async function voiceNativeStop() {
  voiceMode = 'off';
  paintVoiceBtn();
  try { await post('/api/local/voice/stop', {}); }
  catch { /* helper pehle se band */ }
}
// Wake toggle ON ho to helper wake mode me chale;
// OFF ho to mic bilkul band (privacy, rn).
async function voiceWakeSync() {
  const on = !!(settings && settings.voiceWakeOn);
  if (on && voiceMode === 'off' &&
      Date.now() >= voiceWakeRetryAt) {
    try {
      await voiceNativeStart(true);
      voiceStatus('Voice wake on — say "' +
        voiceWakePhrase() + '" then a command.', 5000);
    } catch (e) {
      voiceWakeRetryAt = Date.now() + 60000;
      voiceStatus('Voice wake could not start: ' +
        e.message, 7000);
    }
  } else if (!on && voiceMode === 'wake') {
    await voiceNativeStop();
  }
}
function voiceHeard(raw) {
  const text = String(raw || '').trim();
  if (!text) return;
  const phrase = voiceWakePhrase().toLowerCase();
  const low = text.toLowerCase();
  const at = low.indexOf(phrase);
  if (voiceMode === 'wake') {
    if (at < 0) return; // wake phrase nahi, ignore
    const rest = text.slice(at + phrase.length)
      .replace(/^[\s,.:-]+/, '').trim();
    voiceMode = 'command';
    voiceCommandUntil = Date.now() + 8000;
    paintVoiceBtn();
    if (rest) { voiceHeard(rest); return; }
    voiceStatus('Listening… speak a command: ' +
      '"open Tools", "open Browser", "Settings".', 8000);
    return;
  }
  if (voiceMode === 'command') {
    const cmdText = at >= 0
      ? text.slice(at + phrase.length)
          .replace(/^[\s,.:-]+/, '').trim() || text
      : text;
    const cmd = voiceCommandFor(cmdText);
    runVoiceCommand(cmd || { action: 'unknown' },
      cmdText);
    // Kaam ho gaya: wake ON ho to wake mode, warna band.
    if (settings && settings.voiceWakeOn) {
      voiceMode = 'wake'; paintVoiceBtn();
    } else {
      voiceNativeStop();
    }
  }
}
function handleVoiceState(v) {
  if (!v) return;
  if (voiceSeqSeen < 0) voiceSeqSeen = v.seq || 0;
  if ((v.seq || 0) !== voiceSeqSeen) {
    voiceSeqSeen = v.seq || 0;
    if (voiceMode !== 'off') voiceHeard(v.text);
  }
  if (voiceMode === 'command' &&
      Date.now() > voiceCommandUntil &&
      !(settings && settings.voiceWakeOn)) {
    voiceNativeStop();
    voiceStatus('Voice control stopped — nothing ' +
      'heard. Tap the mic to try again.');
  } else if (voiceMode === 'command' &&
      Date.now() > voiceCommandUntil &&
      settings && settings.voiceWakeOn) {
    voiceMode = 'wake'; paintVoiceBtn();
  }
  if (!v.listening && voiceMode !== 'off' &&
      Date.now() > voiceCommandUntil) {
    voiceMode = 'off'; paintVoiceBtn();
    // Helper gir gaya to turant restart loop nahi —
    // 15 second baad wake dobara try hoga.
    if (settings && settings.voiceWakeOn)
      voiceWakeRetryAt = Date.now() + 15000;
  }
}
const voiceCmdBtn = $('#voiceCmdBtn');
if (voiceCmdBtn) voiceCmdBtn.onclick = async () => {
  // Native bridge (Mac NSSpeechRecognizer / Windows
  // System.Speech) — WebView me Web Speech nahi hai,
  // yahi asal rasta hai. Band karne par ruk jata hai.
  if (voiceMode === 'command') {
    if (settings && settings.voiceWakeOn) {
      voiceMode = 'wake'; paintVoiceBtn();
      voiceStatus('Voice wake on — say "' +
        voiceWakePhrase() + '".');
    } else {
      await voiceNativeStop();
      voiceStatus('Voice control stopped.');
    }
    return;
  }
  try {
    await voiceNativeStart(false);
    voiceStatus('Listening… speak a command: ' +
      '"open Tools", "open Browser", "Settings", ' +
      '"WhatsApp kholo". Tap the mic to stop.', 9000);
    return;
  } catch (e) {
    voiceMode = 'off'; paintVoiceBtn();
    // Native na chale to Web Speech on-device try karo.
  }
  const Rec = window.SpeechRecognition ||
    window.webkitSpeechRecognition;
  if (!Rec) { voiceStatus(VOICE_UNAVAILABLE_MSG, 7000);
    return; }
  if (voiceListening && voiceRec) {
    try { voiceRec.stop(); } catch { /* band ho raha */ }
    return;
  }
  const rec = new Rec();
  // Privacy pakka: cloud recognition wala rasta band.
  // processLocally support na ho to shuru hi mat karo.
  if (!('processLocally' in rec)) {
    voiceStatus(VOICE_UNAVAILABLE_MSG, 7000);
    return;
  }
  try { rec.processLocally = true; } catch {
    voiceStatus(VOICE_UNAVAILABLE_MSG, 7000);
    return;
  }
  voiceRec = rec;
  rec.lang = 'hi-IN';
  rec.interimResults = false;
  rec.maxAlternatives = 3;
  rec.continuous = false;
  rec.onstart = () => {
    voiceListening = true; paintVoiceBtn();
    voiceStatus('Listening… say a command: ' +
      '"Dashboard kholo", "WhatsApp kholo", ' +
      '"search …" (voice recognition here may use ' +
      'the internet)', 8000);
  };
  rec.onresult = (e) => {
    const alts = [];
    for (const r of e.results)
      for (let i = 0; i < r.length; i++)
        alts.push(r[i].transcript);
    for (const a of alts) {
      const cmd = voiceCommandFor(a);
      if (cmd) { runVoiceCommand(cmd, a); return; }
    }
    runVoiceCommand({ action: 'unknown' },
      alts[0] || '');
  };
  rec.onerror = (e) => {
    const err = (e && e.error) || '';
    if (err === 'not-allowed' ||
        err === 'service-not-allowed')
      voiceStatus('Microphone permission is blocked. ' +
        'Allow the microphone for MyDesk Plus, then ' +
        'tap the mic again.', 7000);
    else if (err === 'no-speech')
      voiceStatus('Nothing heard — tap the mic and ' +
        'speak again.');
    else if (err === 'network' ||
        err === 'language-not-supported')
      voiceStatus('On-device voice recognition could ' +
        'not run here. Your voice was not sent to ' +
        'the cloud.', 7000);
    else if (err !== 'aborted')
      voiceStatus('Voice recognition could not run ' +
        'on this device (' + (err || 'unknown') + ').',
        7000);
  };
  rec.onend = () => {
    voiceListening = false; voiceRec = null;
    paintVoiceBtn();
  };
  try { rec.start(); } catch {
    voiceListening = false; paintVoiceBtn();
    voiceStatus(VOICE_UNAVAILABLE_MSG, 7000);
  }
};
paintVoiceBtn();
// Browser mode (rn, 1.0.9): by default app ke dark/
// light jaisa; Browser Settings se Dark/Light chunein
// to Browser usi mode me rahe, saved (browserMode).
// Page windows ka theme Rust badalta hai.
function resolvedBrowserMode() {
  const mode = settings.browserMode || 'app';
  if (mode === 'dark' || mode === 'light') return mode;
  return settings.appearance === 'light'
    ? 'light' : 'dark';
}
function applyBrowserMode() {
  const page = $('#page-browser');
  if (!page) return;
  const mode = resolvedBrowserMode();
  page.classList.toggle('browser-dark', mode === 'dark');
  page.classList.toggle('browser-light',
    mode === 'light');
  const invoke = window.__TAURI__?.core?.invoke;
  if (invoke)
    invoke('browser_set_mode').catch(() => {});
}
const browserModeSelect = $('#browserModeSelect');
if (browserModeSelect)
  browserModeSelect.onchange = async () => {
    await saveSettings({
      browserMode: browserModeSelect.value });
    applyBrowserMode();
    paintBrowserSettings();
    $('#browserStatus').textContent =
      browserModeSelect.value === 'app'
        ? 'Browser mode: follows the app (saved).'
        : 'Browser mode: ' + browserModeSelect.value +
          ' (saved).';
  };
// Plugins (rn, 1.0.9): ad block, password manager,
// dark mode, video download, screenshot, translate,
// PDF — sab built-in, har ek on/off saved. Jo plugin
// off hai uska button hide. Seema har plugin ke neeche
// Browser Settings me saaf likhi hai; password manager
// asal password store nahi karta.
function pluginOn(key) {
  return settings[key] !== false;
}
function paintPlugins() {
  document.querySelectorAll('[data-plugin-key]')
    .forEach((b) => {
      const on = pluginOn(b.dataset.pluginKey);
      b.classList.toggle('on', on);
      b.setAttribute('aria-checked', String(on));
    });
  const buttons = {
    pluginTranslate: '#pluginTranslateBtn',
    pluginScreenshot: '#pluginScreenshotBtn',
    pluginVideoDownload: '#pluginVideoBtn',
    pluginPasswordManager: '#pluginPasswordBtn',
    pluginDarkMode: '#pluginDarkBtn',
    pluginPdf: '#pdfBtn',
  };
  for (const [key, sel] of Object.entries(buttons)) {
    const el = $(sel);
    if (el) el.classList.toggle('hidden', !pluginOn(key));
  }
  const darkBtn = $('#pluginDarkBtn');
  if (darkBtn) darkBtn.setAttribute('aria-pressed',
    String(pluginOn('pluginDarkMode')));
}
function pluginStatus(m) {
  const note = $('#pluginsNote');
  if (note) note.textContent = m;
  $('#browserStatus').textContent = m;
}
async function setPlugin(key, on, name) {
  await saveSettings({ [key]: on });
  paintPlugins();
  let m = name + (on ? ' plugin is on.' :
    ' plugin is off — its button is hidden.');
  if (key === 'browserAdBlock')
    m = on
      ? 'Ad block on — common ad spaces will be ' +
        'hidden on new pages.'
      : 'Ad block off — new pages will show ad spaces.';
  if (key === 'browserAdBlock') {
    const invoke = window.__TAURI__?.core?.invoke;
    if (invoke) {
      try {
        await invoke('browser_adblock_apply', { on });
      } catch { /* nayi page par setting lagegi */ }
    }
  }
  if (key === 'pluginDarkMode') {
    const invoke = window.__TAURI__?.core?.invoke;
    if (invoke) {
      try {
        await invoke('browser_dark_mode_apply', { on });
        m = on
          ? 'Dark mode on — light pages turn dark.'
          : 'Dark mode off — pages keep their colours.';
      } catch (e) {
        m = (on ? 'Dark mode on for new pages. '
          : 'Dark mode off for new pages. ') +
          (e.message || e);
      }
    }
  }
  pluginStatus(m);
}
document.querySelectorAll('[data-plugin-key]')
  .forEach((b) => {
    b.onclick = () => setPlugin(b.dataset.pluginKey,
      !pluginOn(b.dataset.pluginKey),
      b.dataset.pluginName);
  });
const pluginDarkBtn = $('#pluginDarkBtn');
if (pluginDarkBtn) pluginDarkBtn.onclick = () =>
  setPlugin('pluginDarkMode',
    !pluginOn('pluginDarkMode'), 'Dark mode');
const pluginTranslateBtn = $('#pluginTranslateBtn');
if (pluginTranslateBtn)
  pluginTranslateBtn.onclick = async () => {
    if (!pluginOn('pluginTranslate')) return;
    const invoke = window.__TAURI__?.core?.invoke;
    if (!invoke) {
      pluginStatus('Translate needs the MyDesk Plus ' +
        'app page window.');
      return;
    }
    pluginStatus('Reading page for translate…');
    try {
      const d = await invoke('browser_page_read');
      if (!d || d.ok === false)
        throw new Error((d && d.error) ||
          'Page could not be read.');
      const text = (d.selection || d.text || '')
        .slice(0, 1500);
      if (!text.trim())
        throw new Error('No page text found to ' +
          'translate.');
      // Privacy (rn): page text khud Google ko nahi
      // bheja jata. Text copy hota hai, Translate
      // khaali khulta hai — paste rn khud kare to hi
      // text Google ko jayega.
      let copied = false;
      try {
        await navigator.clipboard.writeText(text);
        copied = true;
      } catch { /* clipboard band ho to aage nahi */ }
      if (!copied)
        throw new Error('Page text could not be ' +
          'copied, so nothing was sent anywhere. ' +
          'Select the text and copy it yourself.');
      openPage('https://translate.google.com/' +
        '?sl=auto&tl=hi&op=translate');
      pluginStatus('Page text copied \u2713 — Google ' +
        'Translate opened empty. Paste there only if ' +
        'you want Google to translate it; nothing ' +
        'has been sent yet.');
    } catch (e) {
      pluginStatus('Translate could not start: ' +
        (e.message || e));
    }
  };
const pluginScreenshotBtn = $('#pluginScreenshotBtn');
if (pluginScreenshotBtn)
  pluginScreenshotBtn.onclick = async () => {
    if (!pluginOn('pluginScreenshot')) return;
    const invoke = window.__TAURI__?.core?.invoke;
    if (!invoke) {
      pluginStatus('Screenshot needs the MyDesk Plus ' +
        'app.');
      return;
    }
    pluginStatus('Screenshot: select the area…');
    try {
      const d = await invoke('browser_screenshot');
      if (!d || d.ok === false)
        throw new Error((d && d.error) ||
          'Screenshot could not be taken.');
      pluginStatus(d.message ||
        ('Screenshot saved: ' + d.path));
    } catch (e) {
      pluginStatus('Screenshot failed: ' +
        (e.message || e));
    }
  };
const pluginVideoBtn = $('#pluginVideoBtn');
if (pluginVideoBtn) pluginVideoBtn.onclick = async () => {
  if (!pluginOn('pluginVideoDownload')) return;
  const invoke = window.__TAURI__?.core?.invoke;
  if (!invoke) {
    pluginStatus('Video download needs the MyDesk ' +
      'Plus app page window.');
    return;
  }
  pluginStatus('Looking for a direct video file…');
  try {
    const d = await invoke('browser_video_download');
    if (!d || d.ok === false)
      throw new Error((d && d.error) ||
        'Video could not be downloaded.');
    pluginStatus('Downloading ' + d.name + ' to ' +
      d.folder + ' — Live Activity will show when ' +
      'it finishes.');
  } catch (e) {
    pluginStatus('Video download: ' + (e.message || e));
  }
};
const pluginPasswordBtn = $('#pluginPasswordBtn');
if (pluginPasswordBtn)
  pluginPasswordBtn.onclick = async () => {
    if (!pluginOn('pluginPasswordManager')) return;
    // Strong password banao + copy karo; store kahin
    // nahi hota. Page par login form hai ya nahi, bas
    // ye check hota hai — password padha nahi jata.
    const chars = 'ABCDEFGHJKLMNPQRSTUVWXYZ' +
      'abcdefghijkmnpqrstuvwxyz23456789' +
      '!@#$%^&*()-_=+';
    const buf = new Uint32Array(20);
    crypto.getRandomValues(buf);
    const pwd = [...buf]
      .map((n) => chars[n % chars.length]).join('');
    let copied = false;
    try {
      await navigator.clipboard.writeText(pwd);
      copied = true;
    } catch { /* clipboard na mile to message saaf */ }
    let loginNote = '';
    const invoke = window.__TAURI__?.core?.invoke;
    if (invoke) {
      try {
        const d = await invoke('browser_login_check');
        if (d && d.ok)
          loginNote = d.passwordFields > 0
            ? ' This page (' + d.host + ') has a ' +
              'login form — paste the password there ' +
              'and save it in your system keychain ' +
              'or password manager.'
            : ' No login form found on this page.';
      } catch { /* page na ho to sirf generator */ }
    }
    pluginStatus((copied
      ? 'Strong password copied ✓ — paste it where ' +
        'you need it.'
      : 'Password could not be copied — clipboard ' +
        'is not available here.') +
      ' MyDesk does not store passwords.' + loginNote);
  };
paintPlugins();
const chromeWebStoreBtn = $('#chromeWebStoreBtn');
if (chromeWebStoreBtn) chromeWebStoreBtn.onclick = () =>
  openPage('https://chromewebstore.google.com/');
const extensionFileBtn = $('#extensionFileBtn');
const extensionFileInput = $('#extensionFileInput');
if (extensionFileBtn && extensionFileInput) {
  extensionFileBtn.onclick = () => extensionFileInput.click();
  extensionFileInput.onchange = async () => {
    const file = extensionFileInput.files &&
      extensionFileInput.files[0];
    extensionFileInput.value = '';
    if (!file) return;
    const note = $('#extensionsNote');
    try {
      const r = await fetch('/api/local/browser/extension', {
        method: 'POST',
        headers: { 'X-File-Name':
          encodeURIComponent(file.name) },
        body: file,
      });
      const d = await r.json().catch(() => ({}));
      if (!r.ok) throw new Error(d.error ||
        'Extension file could not be saved.');
      if (note) note.textContent = d.message;
      $('#browserStatus').textContent = d.message;
    } catch (e) {
      if (note) note.textContent = e.message;
      $('#browserStatus').textContent = e.message;
    }
    loadExtensionsList();
  };
}
// engine change re-runs current search immediately
const oldRenderEngines = renderEngines;
renderEngines = function() { oldRenderEngines();
  const sel = $('#engines'); const prev = sel.onchange;
  sel.onchange = async () => { await prev();
    if ($('#addr').value) openPage($('#addr').value); }; };

// Settings: permissions (phone se Mac control)
async function loadPermissions() {
  try {
    const d = await (await fetch('/api/local/permissions')).json();
    const yn = (v) => v === true ? 'ON ✓' : v === false ? 'OFF — needed' : 'unknown';
    const ps = document.querySelector('#permStatus');
    if (ps) ps.textContent =
      `Screen Recording: ${yn(d.screen)} · Accessibility: ${yn(d.accessibility)}` +
      (d.screen && d.accessibility
        ? ' — phone control of this Mac is ready.'
        : ' — turn the permission ON, then quit and reopen MyDesk.');
  } catch { /* settings khulne par phir try hoga */ }
}
async function openPermission(which) {
  try {
    const d = await post('/api/local/permissions/open', { which });
    const ps2 = document.querySelector('#permStatus'); if (ps2) ps2.textContent = d.message || 'Settings opened.';
    setTimeout(loadPermissions, 4000);
  } catch (err) { const ps3 = document.querySelector('#permStatus'); if (ps3) ps3.textContent = err.message; }
}
document.querySelector('#permScreenBtn')?.addEventListener('click', () => openPermission('screen'));
document.querySelector('#permAccessBtn')?.addEventListener('click', () => openPermission('accessibility'));

// Settings: sync + updates
document.querySelector('#syncBtn')?.addEventListener('click', async () => {
  await post('/api/local/sync', { on: !state.syncEnabled }); pollState(); });
// rn sudhaar (27 Dec 2026): alag "Check for Updates"
// button gaya — sirf ek "Check and Install Updates"
// button: dabane par pehle check, naya ho to confirmation
// ke baad download+install (progress bar percent ke saath
// saamne), naya na ho to up to date dikhe. Purana
// sirf-check wala rule supersede. Bagal me Previous
// Version (rollback) option.
function setUpdateInfo(text) {
  window.__updateSticky = text;
  const el = $('#updateInfo');
  if (el) el.textContent = text;
}
function showUpdateProgress(pct, text) {
  const wrap = $('#updateProgressWrap');
  const bar = $('#updateProgressBar');
  const label = $('#updateProgressText');
  if (!wrap || !bar || !label) return;
  wrap.classList.remove('hidden');
  if (pct == null) {
    bar.style.width = '100%';
    bar.style.opacity = '.45';
  } else {
    bar.style.opacity = '1';
    bar.style.width = Math.max(0, Math.min(100, pct)) + '%';
  }
  label.textContent = text || '';
}
function hideUpdateProgress() {
  const wrap = $('#updateProgressWrap');
  if (wrap) wrap.classList.add('hidden');
}
// App ke andar ka confirmation dialog (OK/Cancel).
// Dialog na mile to false — bina confirmation kabhi aage nahi.
function askUpdateConfirm(versionName, opts) {
  const o = opts || {};
  return new Promise((resolve) => {
    const overlay = $('#updateConfirmOverlay');
    const okBtn = $('#updateConfirmOk');
    const cancelBtn = $('#updateConfirmCancel');
    const text = $('#updateConfirmText');
    const title = $('#updateConfirmTitle');
    if (!overlay || !okBtn || !cancelBtn) {
      resolve(false); return;
    }
    if (title) title.textContent = o.title || 'Install update?';
    okBtn.textContent = o.okLabel || 'OK — Download & Install';
    if (text) text.textContent = o.text ||
      (`Update ${versionName} is available. Download and ` +
      'install it now? The app will restart after installing.');
    const done = (v) => {
      overlay.classList.add('hidden');
      okBtn.onclick = null; cancelBtn.onclick = null;
      overlay.onclick = null;
      resolve(v);
    };
    okBtn.onclick = () => done(true);
    cancelBtn.onclick = () => done(false);
    overlay.onclick = (e) => { if (e.target === overlay) done(false); };
    overlay.classList.remove('hidden');
    cancelBtn.focus();
  });
}
// Download/install progress poll — update aur Previous
// Version dono ka ek hi rasta, ek hi progress bar.
function pollUpdateProgress(label) {
  const started = Date.now();
  const timer = setInterval(async () => {
    try {
      const p = await post('/api/local/update-progress');
      if (p.phase === 'downloading' || p.phase === 'installing') {
        showUpdateProgress(p.percent, p.message);
        setUpdateInfo(p.message);
      } else if (p.phase === 'error') {
        clearInterval(timer);
        window.__updateBusy = false;
        hideUpdateProgress();
        setUpdateInfo(p.message);
      } else if (p.phase === 'done') {
        clearInterval(timer);
        window.__updateBusy = false;
        showUpdateProgress(100, p.message);
        setUpdateInfo(p.message);
      }
    } catch (e) {
      // App restart ke liye band ho rahi ho sakti hai.
      if (Date.now() - started > 20000) {
        clearInterval(timer);
        window.__updateBusy = false;
        setUpdateInfo(`Installing ${label} — the app will restart…`);
      }
    }
    if (Date.now() - started > 5 * 60 * 1000) {
      clearInterval(timer);
      window.__updateBusy = false;
      hideUpdateProgress();
      setUpdateInfo(`⚠ ${label} is taking too long — check the internet connection and try again.`);
    }
  }, 400);
}
async function downloadInstallUpdate() {
  if (window.__updateBusy) return;
  window.__updateBusy = true;
  setUpdateInfo('Checking for updates…');
  let d;
  try {
    d = await post('/api/local/update-check');
  } catch (e) {
    window.__updateBusy = false;
    setUpdateInfo('⚠ Update check failed: ' + e.message);
    return;
  }
  if (!d.newer) {
    window.__updateBusy = false;
    setUpdateInfo(d.message ||
      `MyDesk Plus is up to date (${d.currentVersion}).`);
    return;
  }
  if (!d.downloadReady) {
    window.__updateBusy = false;
    setUpdateInfo('⚠ ' + (d.message ||
      `Update ${d.versionName} is published, but this platform's file is not in the release yet.`));
    return;
  }
  // rn (27 Dec 2026): Install dabate hi bina confirmation
  // install shuru ho gaya aur app band ho gaya. Wajah:
  // window.confirm Tauri ke WebView (Mac/Windows) mein
  // dialog dikhata hi nahi, seedha aage badh jata hai.
  // Isliye app ke andar ka OK/Cancel dialog — OK ke bina
  // download/install bilkul shuru nahi, Cancel par kuch
  // nahi hota.
  const confirmed = await askUpdateConfirm(d.versionName);
  if (!confirmed) {
    window.__updateBusy = false;
    setUpdateInfo('Update cancelled — nothing was downloaded.');
    return;
  }
  showUpdateProgress(0, `Downloading update ${d.versionName}… 0%`);
  setUpdateInfo(`Downloading update ${d.versionName}…`);
  try {
    const r = await post('/api/local/update-download',
      { confirm: true });
    if (r.ok === false) throw new Error(r.error || 'Update failed');
  } catch (e) {
    window.__updateBusy = false;
    hideUpdateProgress();
    setUpdateInfo('⚠ Update failed: ' + e.message);
    return;
  }
  // Progress bar percent ke saath, install step bhi dikhe.
  pollUpdateProgress('update');
}
// Previous Version (rollback, rn): ek click -> pehle
// GitHub releases se current se pehle wala version dhundo,
// confirmation dikhao, OK par hi wahi download+install
// rasta chale jo update ka hai (uninstall kabhi nahi,
// pairing/settings bache rehte hain). Previous na mile ya
// download fail ho to saaf error — jhootha success nahi.
async function previousVersion() {
  if (window.__updateBusy) return;
  window.__updateBusy = true;
  setUpdateInfo('Checking for previous version…');
  let d;
  try {
    d = await post('/api/local/update-previous-check');
  } catch (e) {
    window.__updateBusy = false;
    setUpdateInfo('⚠ Previous Version failed: ' + e.message);
    return;
  }
  if (!d.found || !d.downloadReady) {
    window.__updateBusy = false;
    setUpdateInfo('⚠ ' + (d.message ||
      'No previous version found — nothing was installed.'));
    return;
  }
  const confirmed = await askUpdateConfirm(d.versionName, {
    title: 'Go back to previous version?',
    text: `Go back to previous version ${d.versionName}? ` +
      `You have ${d.currentVersion}. Pairing and settings ` +
      'will be kept. The app will restart after installing.',
    okLabel: `OK — Install ${d.versionName}`,
  });
  if (!confirmed) {
    window.__updateBusy = false;
    setUpdateInfo('Previous Version cancelled — nothing was downloaded.');
    return;
  }
  showUpdateProgress(0,
    `Downloading previous version ${d.versionName}… 0%`);
  setUpdateInfo(`Downloading previous version ${d.versionName}…`);
  try {
    const r = await post('/api/local/update-rollback',
      { confirm: true, versionName: d.versionName });
    if (r.ok === false) throw new Error(r.error || 'Previous Version failed');
  } catch (e) {
    window.__updateBusy = false;
    hideUpdateProgress();
    setUpdateInfo('⚠ Previous Version failed: ' + e.message);
    return;
  }
  pollUpdateProgress(`previous version ${d.versionName}`);
}
const openActionsBtn = document.querySelector('#openActionsBtn');
if (openActionsBtn) openActionsBtn.onclick = downloadInstallUpdate;
const previousVersionBtn =
  document.querySelector('#previousVersionBtn');
if (previousVersionBtn) {
  previousVersionBtn.onclick = previousVersion;
}
// v1.0.5 ke baad ka fix (rn, 27 Dec 2026): Update from
// File option hataya gaya tha, lekin yahan uske
// #updatePick input ka onchange handler bacha reh gaya.
// Input HTML mein hai hi nahi, isliye ye line TypeError
// phenkti thi aur iske baad ka poora script (dashboard
// tiles, Task Manager, Connect handler, pollState)
// chalta hi nahi tha — Mac par sirf khaali panel dikhta
// tha. Dead handler hata diya; koi bhi optional element
// bina null-check ke bind mat karo.
pollState();

// --- Phone volume bar: asal % phone se aata hai, drag = exact set ---
let volDragging = false, volLastSent = -1, volHoldUntil = 0, volTimer = null;
let volMuted = false, volPrevPercent = 0;
function syncVolumeIcon(v) {
  const icon = $('#volIconBtn'); if (!icon) return;
  const n = Number(v);
  if (Number.isFinite(n) && n > 0) { volPrevPercent = n; volMuted = false; }
  const muted = volMuted || (Number.isFinite(n) && n === 0);
  icon.textContent = muted ? '🔇' : '🔊';
  icon.classList.toggle('muted', muted);
  icon.title = muted ? 'Restore volume' : 'Mute volume';
}
function updateVolumeFromState(m) {
  const bar = $('#volBar'), pct = $('#volPct');
  if (!bar || !pct) return;
  const v = Number(m && m.volumePercent);
  if (!Number.isFinite(v) || v < 0) { if (!volDragging) pct.textContent = '—%'; return; }
  // Command jaane ke baad purani phone report bar ko wapas na kheenche.
  if (!volDragging && Date.now() > volHoldUntil) {
    // Phone stream steps ki wajah se 12/18/25% report karta hai;
    // control 10% steps ka hai, isliye dikhaya % nearest 10 par
    // snap — 0,10,20...100 hi dikhega.
    const exact = Math.max(0, Math.min(100, Math.round(v)));
    bar.value = exact; pct.textContent = `${exact}%`;
    syncVolumeIcon(exact);
  }
}
(() => {
  const bar = $('#volBar'); if (!bar) return;
  const send = (force) => {
    const v = Math.max(0, Math.min(100, Math.round(Number(bar.value))));
    $('#volPct').textContent = `${v}%`; syncVolumeIcon(v);
    volHoldUntil = Date.now() + 3000;
    if (!force && v === volLastSent) return;
    if (state && !state.connected) {
      status('Phone is not connected — volume was not changed. ' +
        'Keep MyDesk Plus open on the phone on the same Wi-Fi.');
      showLiveEvent('Phone not connected',
        'Volume was not changed. Connect the phone first.', false);
      return;
    }
    volLastSent = v;
    post('/api/local/volume', { percent: v })
      .then(() => {
        status(`Phone volume ${v}% sent`);
        showLiveEvent(`Phone volume ${v}%`,
          'Sent to your phone just now');
      })
      .catch((e) => {
        volLastSent = -1;
        status(e.message);
        showLiveEvent('Phone volume was not changed', e.message, false);
      });
  };
  // Plus/minus (rn): har tap par sirf 10% up/down, 0-100 ke andar,
  // percentage asal phone volume se sync rehta hai.
  const stepVol = (delta) => {
    if (state && !state.connected) {
      status('Phone is not connected — volume was not changed. ' +
        'Keep MyDesk Plus open on the phone on the same Wi-Fi.');
      showLiveEvent('Phone not connected',
        'Volume was not changed. Connect the phone first.', false);
      return;
    }
    // Relative +/- bhejo (rn: volume control nahi ho rahi thi).
    // Pehle bar ki value se absolute % banta tha — bar purana/
    // 0 ho to + dabane par volume 10% par gir jaata tha. Ab
    // phone asal volume ko nearest 10 par snap karke exactly
    // ±10% karta hai; bar phone ki asal report se sync hoga.
    const cur = Math.max(0, Math.min(100,
      Math.round((Number(bar.value) || 0) / 10) * 10));
    const guess = Math.max(0, Math.min(100, cur + delta));
    bar.value = guess;
    $('#volPct').textContent = `${guess}%`; syncVolumeIcon(guess);
    volHoldUntil = Date.now() + 2500;
    volLastSent = -1;
    post('/api/local/volume', { delta })
      .then((d) => {
        if (d && d.percent !== undefined) {
          bar.value = d.percent;
          $('#volPct').textContent = `${d.percent}%`;
        }
        status(delta > 0 ? 'Phone volume up 10%'
          : 'Phone volume down 10%');
        showLiveEvent(delta > 0 ? 'Volume up 10%'
          : 'Volume down 10%', 'Sent to your phone just now');
      })
      .catch((e) => {
        status(e.message);
        showLiveEvent('Phone volume was not changed', e.message, false);
      });
  };
  const downBtn = $('#volDownBtn'), upBtn = $('#volUpBtn');
  if (downBtn) downBtn.onclick = () => stepVol(-10);
  if (upBtn) upBtn.onclick = () => stepVol(10);
  // Volume symbol click (rn): mute 0 + red, phir click par
  // pehle wala volume wapas.
  const iconBtn = $('#volIconBtn');
  if (iconBtn) iconBtn.onclick = () => {
    if (state && !state.connected) {
      status('Phone is not connected — volume was not changed. ' +
        'Keep MyDesk Plus open on the phone on the same Wi-Fi.');
      showLiveEvent('Phone not connected',
        'Volume was not changed. Connect the phone first.', false);
      return;
    }
    const cur = Math.max(0, Math.min(100,
      Math.round((Number(bar.value) || 0) / 10) * 10));
    let target;
    if (!volMuted && cur > 0) {
      volPrevPercent = cur; volMuted = true; target = 0;
    } else {
      target = volPrevPercent > 0 ? volPrevPercent : 50;
      volMuted = false;
    }
    bar.value = target;
    $('#volPct').textContent = `${target}%`;
    volHoldUntil = Date.now() + 3000;
    volLastSent = target;
    syncVolumeIcon(target);
    if (target === 0) { // syncVolumeIcon(0) muted state rakhe
      iconBtn.textContent = '🔇'; iconBtn.classList.add('muted');
    }
    post('/api/local/volume', { percent: target })
      .then(() => {
        status(target === 0 ? 'Phone volume muted'
          : `Phone volume restored to ${target}%`);
        showLiveEvent(target === 0 ? 'Volume muted' :
          `Volume ${target}%`, 'Sent to your phone just now');
      })
      .catch((e) => {
        status(e.message);
        showLiveEvent('Phone volume was not changed', e.message, false);
      });
  };
  // v3.63 (rn: volume bar se control nahi ho rahi thi): bar
  // sankri thi aur native drag miss hota tha. Ab pointer jahan
  // dabey/kheencha jaye wahi % banta hai (click = jump, drag =
  // live), pointer capture se bar ke bahar jaane par bhi drag
  // nahi tootta, aur final % ek hi baar pakka bheja jaata hai.
  const setFromPointer = (e) => {
    const r = bar.getBoundingClientRect();
    if (!r.width) return;
    const pct = Math.max(0, Math.min(100,
      Math.round((e.clientX - r.left) / r.width * 100)));
    bar.value = pct;
    $('#volPct').textContent = `${pct}%`; syncVolumeIcon(pct);
    volHoldUntil = Date.now() + 3000;
    clearTimeout(volTimer);
    volTimer = setTimeout(() => send(false), 80);
  };
  bar.addEventListener('pointerdown', (e) => {
    volDragging = true;
    try { bar.setPointerCapture(e.pointerId); } catch {}
    setFromPointer(e);
  });
  bar.addEventListener('pointermove', (e) => {
    if (volDragging) setFromPointer(e);
  });
  bar.addEventListener('input', () => {
    if (volDragging) return; // pointer handler hi chal raha hai
    $('#volPct').textContent = `${bar.value}%`;
    volHoldUntil = Date.now() + 3000;
    clearTimeout(volTimer); volTimer = setTimeout(() => send(false), 60);
  });
  const finish = () => {
    if (!volDragging && Number(bar.value) === volLastSent) return;
    volDragging = false; clearTimeout(volTimer); send(true);
  };
  bar.addEventListener('change', finish);
  bar.addEventListener('pointerup', finish);
  bar.addEventListener('pointercancel', finish);
  bar.addEventListener('keyup', finish);
})();
// --- Phone storage (rn): storage par click karke poori storage
// ghumo. File drag-and-drop se Mac mein copy hogi (rn): koi
// Copy/Download option button nahi — file kheench kar Mac par
// chhodo, woh Mac Downloads mein copy ho jayegi.
let storageCurPath = '';
let storageHistory = [''];
let storageHistIdx = 0;
function paintStorageUndoRedo() {
  const u = document.querySelector('#storageUndoBtn');
  const r = document.querySelector('#storageRedoBtn');
  if (u) u.disabled = storageHistIdx <= 0;
  if (r) r.disabled =
    storageHistIdx >= storageHistory.length - 1;
}
function fmtSize(n) {
  n = Number(n) || 0;
  if (n < 1024) return n + ' B';
  if (n < 1024 ** 2) return (n / 1024).toFixed(1) + ' KB';
  if (n < 1024 ** 3) return (n / 1024 ** 2).toFixed(1) + ' MB';
  return (n / 1024 ** 3).toFixed(2) + ' GB';
}
async function openStorage(path, fromHistory, attempt) {
  const modal = $('#storageModal');
  if (!modal) return;
  modal.classList.remove('hidden');
  storageCurPath = String(path || '');
  if (!fromHistory &&
      storageHistory[storageHistIdx] !== storageCurPath) {
    storageHistory = storageHistory.slice(0, storageHistIdx + 1);
    storageHistory.push(storageCurPath);
    storageHistIdx = storageHistory.length - 1;
  }
  paintStorageUndoRedo();
  const _sp=$('#storagePath'); if(_sp) _sp.textContent='/'+storageCurPath;
  $('#storageStatus').textContent = 'Loading phone storage…';
  $('#storageList').innerHTML = '';
  try {
    const r = await fetch('/api/local/device-files?path=' +
      encodeURIComponent(storageCurPath));
    const d = await r.json();
    const perm = $('#storagePerm');
    // All Files Access band ho to wajah + Allow on phone
    // pakka dikhe (rn) — flag aaye ya error mein likha ho.
    if (perm) perm.classList.toggle('hidden',
      !(d.needsAllFilesAccess ||
        /All Files/i.test(d.error || '')));
    const retry = $('#storageRetryBtn');
    if (retry) retry.classList.toggle('hidden', !d.error);
    // Error ke saath file list bhi aayi ho (All Files Access
    // band, kuch folder dikh rahe hon) to list dikhao, wajah
    // upar likho — khaali screen par atka na rahe (rn).
    if (d.error && !(d.files || []).length) {
      // v1.0.5 (rn): phone app band ho to background
      // service jaagne tak khud retry — Loading par
      // atka na rahe, file apne aap load ho.
      const modalNow = $('#storageModal');
      if ((attempt || 0) < 5 && modalNow &&
          !modalNow.classList.contains('hidden') &&
          storageCurPath === String(path || '')) {
        $('#storageStatus').textContent =
          'Waking phone… loading phone storage…';
        setTimeout(() => openStorage(path, true,
          (attempt || 0) + 1), 3000);
        return;
      }
      $('#storageStatus').textContent = d.error;
      return;
    }
    $('#storageStatus').textContent = d.error ||
      ((d.files || []).length ? '' : 'This folder is empty.');
    $('#storageList').innerHTML = (d.files || []).map((f) =>
      `<div class="storage-item" tabindex="0" ` +
      `data-path="${escHtml(f.path || '')}" ` +
      `data-name="${escHtml(f.name || '')}" ` +
      `data-dir="${f.dir ? '1' : ''}" ` +
      `draggable="true" title="Drag to copy to Mac Downloads">` +
      `<span>${f.dir ? '📁' : '📄'}</span>` +
      `<span class="sname">${escHtml(f.name || '')}</span>` +
      `<span class="ssize">${f.dir ? '' : fmtSize(f.size)}</span>` +
      `</div>`).join('');
    document.querySelectorAll('.storage-item').forEach((el) => {
      el.onclick = () => {
        document.querySelectorAll('.storage-item.selected')
          .forEach((x) => x.classList.remove('selected'));
        el.classList.add('selected');
        el.focus();
        if (el.dataset.dir) openStorage(el.dataset.path);
      };
      // Right-click: file/folder Shelf mein daalo (rn).
      el.oncontextmenu = async (e) => {
        e.preventDefault();
        document.querySelectorAll('.storage-item.selected')
          .forEach((x) => x.classList.remove('selected'));
        el.classList.add('selected');
        const st = $('#storageStatus');
        if (st) st.textContent =
          `Copying ${el.dataset.name} to Shelf…`;
        try {
          const d = await post(
            '/api/local/device-file-to-shelf',
            { name: el.dataset.name, path: el.dataset.path,
              dir: !!el.dataset.dir });
          if (st) st.textContent = d.message || d.error || '';
          if (d.ok && d.path && window.__mydeskShelfAddPath)
            window.__mydeskShelfAddPath(d.path, d.name,
              !!d.dir);
        } catch (err) {
          if (st) st.textContent =
            'Shelf add could not start: ' + err.message;
        }
      };
      el.ondragstart = (e) => {
        e.dataTransfer.effectAllowed = 'copy';
        e.dataTransfer.setData('text/plain', el.dataset.path);
        window._storageDrag = { path: el.dataset.path,
          name: el.dataset.name, dir: !!el.dataset.dir };
      };
      el.ondragend = (e) => {
        // Storage window ke BAHAR drag karke chhoda tabhi
        // Mac Downloads (rn). Andar chhoda to Shelf
        // khulega (document drop sambhalta hai), Downloads
        // nahi. Bahar = dropEffect none / window se bahar.
        const drag = window._storageDrag;
        if (drag && drag.path && !drag.dropped) {
          window._storageDrag = null;
          const outside = !e.dataTransfer ||
            e.dataTransfer.dropEffect === 'none' ||
            e.clientX <= 0 || e.clientY <= 0 ||
            e.clientX >= window.innerWidth ||
            e.clientY >= window.innerHeight;
          if (outside) copyStorageToDownloads(drag);
        }
      };
    });
  } catch (e) {
    $('#storageStatus').textContent =
      'Phone storage could not be loaded: ' + e.message;
    const retry = $('#storageRetryBtn');
    if (retry) retry.classList.remove('hidden');
  }
}
const storageCloseBtn2 = document.querySelector('#storageCloseBtn2');
if (storageCloseBtn2) storageCloseBtn2.onclick = () =>
  document.querySelector('#storageModal')?.classList.add('hidden');
const storageCloseBtn = document.querySelector('#storageCloseBtn');
if (storageCloseBtn) storageCloseBtn.onclick = () =>
  $('#storageModal').classList.add('hidden');
// Upar ek hi line mein Back, Forward, Close (rn):
// Back = pichhle folder, Forward = agle folder.
const storageUndoBtn = document.querySelector('#storageUndoBtn');
if (storageUndoBtn) storageUndoBtn.onclick = () => {
  if (storageHistIdx > 0) {
    storageHistIdx -= 1;
    openStorage(storageHistory[storageHistIdx], true);
  }
};
const storageRedoBtn = document.querySelector('#storageRedoBtn');
if (storageRedoBtn) storageRedoBtn.onclick = () => {
  if (storageHistIdx < storageHistory.length - 1) {
    storageHistIdx += 1;
    openStorage(storageHistory[storageHistIdx], true);
  }
};
const storageRetryBtn = document.querySelector('#storageRetryBtn');
if (storageRetryBtn) storageRetryBtn.onclick = () =>
  openStorage(storageCurPath);
const storagePermBtn = document.querySelector('#storagePermBtn');
if (storagePermBtn) storagePermBtn.onclick = () => {
  status('Opening All Files Access settings on your phone…');
  cmd('open_all_files_access');
  // Phone par Allow karne ke baad storage khud dobara khule —
  // rn ko baar-baar click na karna pade.
  let tries = 0;
  const iv = setInterval(() => {
    tries += 1;
    const modal = $('#storageModal');
    const perm = $('#storagePerm');
    if (!modal || modal.classList.contains('hidden') ||
        tries > 12 || (perm && perm.classList.contains('hidden'))) {
      clearInterval(iv); return;
    }
    openStorage(storageCurPath);
  }, 5000);
};

// Drag-drop copy (rn): phone storage ki file kheench kar
// kahin bhi chhodo — is zone par, MyDesk window mein kahin
// bhi, ya bahar desktop par — file hamesha Mac Downloads
// folder mein hi copy hogi, progress event notice mein.
// Koi Copy/Download button nahi hai.
async function copyStorageToDownloads(drag) {
  const st = document.querySelector('#storageStatus');
  if (st) st.textContent =
    `Copying ${drag.name} to Mac Downloads…`;
  try {
    const d = await post('/api/local/device-file-save',
      { name: drag.name, path: drag.path, dir: !!drag.dir });
    if (st) st.textContent = d.message ||
      (d.saved ? `Copied to Mac Downloads: ${drag.name} ✓`
        : `Copying ${drag.name} to Mac Downloads — ` +
          'progress is in the transfer bar');
    status(`Copying ${drag.name} to Mac Downloads`);
  } catch (err) {
    if (st) st.textContent =
      'Copy could not start: ' + err.message;
  }
}
(function () {
  const modal = document.querySelector('#storageModal');
  if (!modal) return;
  const zone = document.createElement('div');
  zone.id = 'storageDropZone';
  zone.className = 'hidden';
  zone.textContent =
    'Drop anywhere — file copies to Mac Downloads';
  document.body.appendChild(zone);
  const finishDrop = async (e) => {
    e.preventDefault();
    zone.classList.add('hidden');
    zone.classList.remove('over');
    const drag = window._storageDrag;
    if (!drag || !drag.path || drag.dropped) return;
    drag.dropped = true;
    window._storageDrag = null;
    // Storage window ke ANDAR drop = Dropbox khule,
    // file Dropbox mein (rn). Bahar drop = Downloads.
    if (modal.contains(e.target)) {
      const st = document.querySelector('#storageStatus');
      if (st) st.textContent =
        `Adding ${drag.name} to Shelf…`;
      try {
        const d = await post(
          '/api/local/device-file-to-shelf',
          { name: drag.name, path: drag.path,
            dir: !!drag.dir });
        if (st) st.textContent = d.message || d.error || '';
        if (d.ok && d.path && window.__mydeskShelfAddPath)
          window.__mydeskShelfAddPath(d.path, d.name,
            !!d.dir);
      } catch (err) {
        if (st) st.textContent =
          'Shelf add could not start: ' + err.message;
      }
    } else copyStorageToDownloads(drag);
  };
  zone.ondragover = (e) => {
    e.preventDefault();
    e.dataTransfer.dropEffect = 'copy';
    zone.classList.add('over');
  };
  zone.ondragleave = () => zone.classList.remove('over');
  zone.ondrop = finishDrop;
  // Window mein kahin bhi drop = Downloads copy (rn).
  document.addEventListener('dragover', (e) => {
    if (window._storageDrag) {
      e.preventDefault();
      e.dataTransfer.dropEffect = 'copy';
    }
  });
  document.addEventListener('drop', (e) => {
    if (window._storageDrag) finishDrop(e);
  });
})();

// Space preview (rn): Finder Quick Look jaisa — storage mein
// file select karke Space dabao, photo/video/pdf/text
// preview khule; dobara Space ya Esc band.
let previewOpenFor = '';
function closePreview() {
  previewOpenFor = '';
  document.querySelector('#previewOverlay')?.remove();
}
async function openPreview(el) {
  const name = el.dataset.name, path = el.dataset.path;
  if (previewOpenFor === path) { closePreview(); return; }
  closePreview();
  previewOpenFor = path;
  const ov = document.createElement('div');
  ov.id = 'previewOverlay';
  ov.innerHTML = '<div class="preview-box">' +
    '<div class="preview-head"><b>' + escHtml(name) + '</b>' +
    '<span class="muted">Space / Esc to close</span>' +
    '<button class="btn" type="button" id="previewCloseBtn" ' +
    'title="Close">✕</button></div>' +
    '<div class="preview-body muted">Loading preview from ' +
    'phone…</div></div>';
  document.body.appendChild(ov);
  ov.querySelector('#previewCloseBtn').onclick = closePreview;
  ov.onclick = (e) => { if (e.target === ov) closePreview(); };
  const body = ov.querySelector('.preview-body');
  try {
    const d = await post('/api/local/device-file-preview',
      { name, path });
    if (previewOpenFor !== path) return;
    if (!d.ok) { body.textContent = d.error; return; }
    // Tauri port: relative preview URL -> Rust backend origin
    if (d.url) d.url = window.__mydeskApiUrl(d.url);
    const ext = (name.split('.').pop() || '').toLowerCase();
    if (['jpg','jpeg','png','gif','webp','bmp','svg','heic']
        .includes(ext))
      body.innerHTML = '<img class="preview-media" src="' +
        d.url + '" alt="">';
    else if (['mp4','mov','webm','m4v'].includes(ext))
      body.innerHTML = '<video class="preview-media" ' +
        'controls autoplay src="' + d.url + '"></video>';
    else if (['mp3','wav','m4a','ogg'].includes(ext))
      body.innerHTML = '<audio controls autoplay src="' +
        d.url + '"></audio>';
    else if (ext === 'pdf')
      body.innerHTML = '<iframe class="preview-frame" src="' +
        d.url + '"></iframe>';
    else if (['txt','md','log','json','csv','xml','html']
        .includes(ext)) {
      const t = await (await fetch(d.url)).text();
      body.innerHTML = '<pre class="preview-text">' +
        escHtml(t.slice(0, 200000)) + '</pre>';
    } else
      body.textContent = 'No preview for this file type — ' +
        'drag it to copy it to Mac Downloads.';
  } catch (e) { body.textContent = e.message; }
}
document.addEventListener('keydown', (e) => {
  const modal = document.querySelector('#storageModal');
  if (!modal || modal.classList.contains('hidden')) return;
  if (e.key === 'Escape' && previewOpenFor) {
    closePreview(); return;
  }
  if (e.key !== ' ' || e.target.closest('input,textarea'))
    return;
  const el = document.querySelector('.storage-item.selected') ||
    document.activeElement?.closest?.('.storage-item');
  if (!el || el.dataset.dir) return;
  e.preventDefault();
  openPreview(el);
});

// Clear all notifications ek click (rn): Mac list saaf,
// phone par bhi dismiss sync.
document.addEventListener('click', (e) => {
  if (e.target && e.target.id === 'notifHistoryBtn') {
    window._notifHistoryMode = !window._notifHistoryMode;
    const list = $('#notifList');
    if (list) list.dataset.sig = '';
    pollState();
  }
  if (e.target && e.target.id === 'notifClearAll') {
    post('/api/local/notification-dismiss', { all: true })
      .catch(() => {});
  }
});


// PDF Tool (purana Image Tool v4.19 mein delete;
// naya sketch Image Tool neeche alag hai).
// Offline, result Mac Downloads mein save hota hai.
const TOOL_DEFS = {
  pdf: { title: 'PDF Tool', upload: 'Upload PDF', accept: '.pdf,application/pdf',
    icon: '<svg viewBox="0 0 48 48"><path d="M10 3h19l9 9v30a3 3 0 0 1-3 3H10a3 3 0 0 1-3-3V6a3 3 0 0 1 3-3z" fill="#dc2626"/><path d="M29 3v10h9z" fill="#fecaca"/><text x="22.5" y="35" text-anchor="middle" font-family="Arial" font-size="12" font-weight="800" fill="#fff">PDF</text></svg>',
    // v4.14 (rn): PDF to Image remove.
    options: [['pdf-compress','Compress']] },
};
let toolsMode = 'pdf', toolsOperation = 'pdf-compress', toolsFiles = [];
// v4.13 (rn): clickable side-by-side options (dropdown nahi).
let toolsSaveFormatVal = 'pdf';
let toolsPendingId = '';
// Save buttons rule (rn, 1.0.9): Save to Phone/Mac/PC me
// jo device connected na ho uska option pura gayab
// (grey/disabled nahi); sirf connected device + apna
// device (Mac par Mac, Windows par PC) hamesha dikhe.
// PDF/Image dono tools par yahi. Peer (dusra computer)
// ka save backend me hai hi nahi — tool-save sirf
// phone/local leta hai, isliye peer ka jhootha button
// nahi banaya; Universal Search me peer save pehle se
// sirf connected par dikhta hai.
function paintSaveButtons() {
  const phoneOn = !!(state && state.connected);
  const win = /windows/i.test(navigator.userAgent || '') ||
    !!(state && state.computer &&
       state.computer.platform === 'windows');
  const pairs = [
    ['#toolsSaveMacBtn', '#toolsSavePhoneBtn',
      typeof toolsPendingId !== 'undefined' &&
        !!toolsPendingId],
    ['#imageToolSaveMacBtn', '#imageToolSavePhoneBtn',
      typeof imageToolPendingId !== 'undefined' &&
        !!imageToolPendingId],
  ];
  for (const [ownSel, phoneSel, ready] of pairs) {
    const own = $(ownSel), phone = $(phoneSel);
    if (own) {
      own.classList.remove('hidden');
      own.innerHTML = '<span class="save-sym" ' +
        'aria-hidden="true">💻</span> Save to ' +
        (win ? 'PC' : 'Mac');
      own.disabled = !ready;
    }
    if (phone) {
      phone.classList.toggle('hidden', !phoneOn);
      phone.disabled = !ready;
    }
  }
}
// v4.16 (rn): protected PDF preview lock screen se unlock;
// wahi password Compress mein use hota hai,
// neeche alag Password bar nahi.
let toolsProtected = false, toolsUnlockedPassword = '',
  toolsUnlockedFile = null;
function paintChips(box, options, current, onPick) {
  box.innerHTML = '';
  for (const [value, label] of options) {
    const b = document.createElement('button');
    b.type = 'button'; b.className = 'tools-chip' +
      (value === current ? ' selected' : '');
    b.dataset.value = value; b.textContent = label;
    b.setAttribute('aria-pressed', value === current ? 'true' : 'false');
    b.onclick = () => onPick(value);
    box.appendChild(b);
  }
}
function openToolsPanel() {
  // v4.11 (rn): PDF mein Select option nahi, default
  // Compress PDF; dropdown se change kar sakte hain.
  toolsMode = 'pdf';
  toolsOperation = 'pdf-compress';
  toolsFiles = [];
  const def = TOOL_DEFS.pdf, panel = $('#toolsPanel');
  closePhonePanels();
  panel.classList.remove('hidden');
  $('#toolsTitle').textContent = def.title;
  $('#toolsIcon').innerHTML = def.icon;
  $('#toolsUploadBtn').textContent = def.upload;
  $('#toolsFileInput').accept = def.accept;
  $('#toolsFileInput').multiple = false;
  showToolsPreview([]);
  $('#toolsStatus').textContent = '';
  toolsPendingId = '';
  // Save rule (rn): apna device hamesha, Phone sirf
  // connected ho tabhi; Target KB blank.
  paintSaveButtons();
  $('#toolsTargetKb').value = '';
  toolsProtected = false; toolsUnlockedPassword = '';
  toolsUnlockedFile = null; $('#toolsUnlockPassword').value = '';
  // v4.18 (rn): Choose action section remove, settings direct.
  paintToolFields();
}
function selectToolOperation(op) {
  toolsOperation = op;
  toolsPendingId = '';
  paintSaveButtons();
  paintToolFields();
}
function estimatedPdfSize(bytes, quality) {
  // v4.22 (rn): percentage bar gaya — sirf Custom KB.
  // Custom enter = exact utna (original se bada nahi),
  // blank = default live estimate.
  const entered = Number($('#toolsTargetKb').value) || 0;
  if (entered > 0)
    return Math.min(entered, Math.ceil(bytes / 1024)) * 1024;
  const ratio = Math.min(0.92, Math.max(0.30,
    0.30 + quality / 100 * 0.62));
  // rn: live size hi saved exact size (poora KB).
  return Math.ceil(Math.min(bytes,
    Math.round(bytes * ratio)) / 1024) * 1024;
}
function paintToolsEstimate() {
  const el = $('#toolsEstimate');
  const pdfShow = toolsFiles.length > 0;
  el.classList.toggle('hidden', !pdfShow);
  const est = pdfShow ? estimatedPdfSize(toolsFiles[0].size, 72) : 0;
  el.textContent = est ? 'After ' + formatToolSize(est) : '';
  // v4.22 (rn): minimum/maximum criteria delete — chhota
  // target bhi chalega, Compress kabhi size par block nahi.
  $('#toolsRunBtn').disabled = !pdfShow;
  $('#toolsTargetKb').disabled = !pdfShow;
  document.querySelectorAll('#toolsSaveFormat .tools-chip').forEach(b=>b.disabled=!pdfShow);
  // v4.22 (rn): jo change karo upar live preview turant
  // badle — Custom KB badalte hi preview quality/size
  // ka asar dikhe, bina button click.
  if (pdfShow) {
    $('#toolsPreview').style.filter = ''; // rn v4.37: original quality preview, blur nahi
  }
}
function paintToolFields() {
  // v4.20 (rn): PDF UI Image Tool jaisa, settings direct.
  $('#toolsFields').classList.remove('hidden');
  $('#toolsRunBtn').classList.remove('hidden');
  $('#toolsRunBtn').textContent = 'Compress';
  paintToolsSaveFormat();
  paintToolsEstimate();
}
function toolsInvalidatePending() {
  if (!toolsPendingId) return;
  toolsPendingId = '';
  paintSaveButtons();
  $('#toolsStatus').textContent =
    'Settings changed — press Compress again';
}
function paintToolsSaveFormat() {
  const formats = [['pdf','PDF'],['png','PNG'],['jpeg','JPEG']];
  if (!formats.some(([v]) => v === toolsSaveFormatVal))
    toolsSaveFormatVal = formats[0][0];
  paintChips($('#toolsSaveFormat'), formats, toolsSaveFormatVal,
    (v) => { if (v !== toolsSaveFormatVal)
        toolsInvalidatePending();
      toolsSaveFormatVal = v; paintToolsSaveFormat();
      paintToolsEstimate();
      $('#toolsSaveRow').classList.remove('hidden');
      $('#toolsSaveRow').scrollIntoView({ block: 'end' }); });
}
$('#toolsCloseBtn').onclick = () => $('#toolsPanel').classList.add('hidden');
$('#toolsUploadBtn').onclick = () => $('#toolsFileInput').click();
let toolsPreviewUrl = ''; let toolsPreviewPage = 1; let toolsPreviewScale = 1;
function formatToolSize(bytes) {
  if (bytes < 1024) return bytes + ' B';
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
  return (bytes / 1024 / 1024).toFixed(2) + ' MB';
}
// v4.09 (rn): upload par preview + real-time size;
// PDF tool mein sirf PDF accept, baaki reject.
function showToolsPreview(files) {
  const wrap = $('#toolsPreviewWrap'), frame = $('#toolsPreview'), size = $('#toolsFileSize');
  if (toolsPreviewUrl) URL.revokeObjectURL(toolsPreviewUrl);
  toolsPreviewUrl = '';
  if (!files.length) {
    wrap.classList.add('hidden'); size.classList.add('hidden');
    $('#toolsLock').classList.add('hidden');
    frame.removeAttribute('src');
    return;
  }
  toolsPreviewUrl = URL.createObjectURL(files[0]); toolsPreviewPage = 1; toolsPreviewScale = 1;
  frame.style.transform = '';
  const locked = toolsProtected && !toolsUnlockedFile;
  $('#toolsLock').classList.toggle('hidden', !locked);
  frame.classList.toggle('hidden', locked);
  if (!locked) frame.src = toolsPreviewUrl + '#page=1&view=Fit&toolbar=0&navpanes=0&scrollbar=0';
  wrap.classList.remove('hidden');
  const total = files.reduce((a, f) => a + f.size, 0);
  size.textContent = 'Before Size ' + formatToolSize(total);
  size.classList.remove('hidden');
}

$('#toolsFileInput').onchange = async (e) => {
  const chosen = [...e.target.files];
  const valid = chosen.filter(f =>
    f.type === 'application/pdf' || /\.pdf$/i.test(f.name));
  if (valid.length !== chosen.length)
    $('#toolsStatus').textContent =
      'Only PDF files are supported in PDF Tool — ' +
      'please choose a PDF file.';
  toolsFiles = valid;
  // v4.16 (rn): nayi file par target blank, purana unlock clear.
  $('#toolsTargetKb').value = '';
  toolsProtected = false; toolsUnlockedPassword = '';
  toolsUnlockedFile = null; $('#toolsUnlockPassword').value = '';
  $('#toolsLockError').textContent = '';
  if (toolsFiles.length) {
    try {
      const buf = await toolsFiles[0].arrayBuffer();
      const text = new TextDecoder('iso-8859-1').decode(buf);
      toolsProtected = text.includes('/Encrypt');
      const mb = text.match(
        /\/MediaBox\s*\[\s*([\d.]+)\s+([\d.]+)\s+([\d.]+)\s+([\d.]+)\s*\]/);
      if (mb) {
        const pw = Math.abs(Number(mb[3]) - Number(mb[1]));
        const ph = Math.abs(Number(mb[4]) - Number(mb[2]));
        if (pw > 0 && ph > 0)
          $('#toolsPreviewWrap').style.setProperty(
            '--pdf-ratio', String(pw / ph));
      }
    } catch { toolsProtected = false; }
  }
  showToolsPreview(toolsFiles); paintToolsEstimate();
  e.target.value = '';
};
$('#toolsTargetKb').oninput = () => {
  toolsInvalidatePending(); paintToolsEstimate();
};
function fileToBase64(file) {
  return new Promise((resolve, reject) => {
    const r = new FileReader();
    r.onload = () => resolve(String(r.result).split(',')[1] || '');
    r.onerror = reject; r.readAsDataURL(file);
  });
}
// v4.16 (rn): preview lock screen se hi PDF unlock.
async function unlockToolsPdf() {
  const pwd = $('#toolsUnlockPassword').value;
  const err = $('#toolsLockError');
  if (!pwd) { err.textContent = 'Enter the password first'; return; }
  err.textContent = ''; $('#toolsUnlockBtn').disabled = true;
  try {
    const result = await post('/api/local/tool', {
      tool: 'remove-password', saveFormat: 'pdf', returnData: true,
      password: pwd,
      files: [{ name: toolsFiles[0].name,
        data: await fileToBase64(toolsFiles[0]) }],
    });
    const bytes = Uint8Array.from(atob(result.data),
      (c) => c.charCodeAt(0));
    toolsUnlockedPassword = pwd;
    toolsUnlockedFile = new File([bytes], toolsFiles[0].name,
      { type: 'application/pdf' });
    showToolsPreview([toolsUnlockedFile]);
    // Original size purani (protected) file ka hi rahe.
    $('#toolsFileSize').textContent = 'Before Size ' +
      formatToolSize(toolsFiles[0].size);
    paintToolsEstimate();
  } catch (e) { err.textContent = e.message; }
  finally { $('#toolsUnlockBtn').disabled = false; }
}
$('#toolsUnlockBtn').onclick = unlockToolsPdf;
$('#toolsUnlockPassword').onkeydown = (e) => {
  if (e.key === 'Enter') unlockToolsPdf();
};
$('#toolsRunBtn').onclick = async () => {
  const st = $('#toolsStatus');
  try {
    if (!toolsFiles.length) throw new Error('Upload a PDF first');
    if (!toolsOperation) throw new Error('Choose an option first');
    // v4.22 (rn): min/max criteria nahi — koi bhi Custom KB.
    if (toolsProtected &&
        !toolsUnlockedPassword)
      throw new Error('Unlock the PDF in the preview first');
    st.textContent = 'Working…';
    $('#toolsRunBtn').disabled = true;
    const files = [];
    for (const f of toolsFiles) {
      // v4.16: Compress unlocked PDF par wahi password se.
      const src = toolsOperation === 'pdf-compress' &&
        toolsUnlockedFile ? toolsUnlockedFile : f;
      files.push({ name: f.name, data: await fileToBase64(src) });
    }
    const result = await post('/api/local/tool', {
      tool: toolsOperation, files,
      saveFormat: toolsSaveFormatVal,
      // v4.13 (rn): process par auto-save nahi.
      pending: true,
      removePassword: true,
      password: toolsUnlockedPassword,
      page: '', pages: '',
      quality: 72,
      // rn: compressed output estimated size se upar nahi
      targetKb: Number($('#toolsTargetKb').value) > 0
        ? Math.round(estimatedPdfSize(toolsFiles[0].size, 72)
            / 1024)
        : toolsFiles.length
        ? Math.round(estimatedPdfSize(toolsFiles[0].size, 72)
            / 1024) : 0,
      // v4.14 (rn): target exact, zyada nahi.
      // rn: har setting ka live size hi saved exact size.
      targetExact: toolsOperation === 'pdf-compress',
    });
    toolsPendingId = result.pendingId || '';
    paintSaveButtons();
    // v4.15 (rn): Save buttons ke neeche Ready text nahi;
    // before/after size upar preview ke neeche size-row mein.
    st.textContent = '';
    if (result.size) {
      const est = $('#toolsEstimate');
      est.textContent = 'After ' + formatToolSize(result.size);
      est.classList.remove('hidden');
    }
  } catch (e) {
    st.textContent = e.message;
  } finally {
    $('#toolsRunBtn').disabled = !pdfShow;
  $('#toolsTargetKb').disabled = !pdfShow;
  document.querySelectorAll('#toolsSaveFormat .tools-chip').forEach(b=>b.disabled=!pdfShow);
  }
};

// v4.13 (rn): final save bottom ke do option se.
async function saveToolsPending(destination) {
  const st = $('#toolsStatus');
  if (!toolsPendingId) return;
  // Disconnected device ka option hai hi nahi; phir bhi
  // purana click aa jaye to save mat bhejo.
  if (destination === 'phone' &&
      !(state && state.connected)) {
    paintSaveButtons();
    st.textContent = 'Phone is not connected — ' +
      'connect it first, then Save to Phone will show.';
    return;
  }
  $('#toolsSaveMacBtn').disabled = true;
  $('#toolsSavePhoneBtn').disabled = true;
  try {
    const result = await post('/api/local/tool-save',
      { pendingId: toolsPendingId, destination });
    toolsPendingId = '';
    st.textContent = result.message || 'Saved';
    status(st.textContent);
  } catch (e) {
    st.textContent = e.message;
  } finally {
    // Pending bacha ho (error) tabhi dobara enable;
    // success par disabled hi rahe, dobara save nahi.
    paintSaveButtons();
  }
}
$('#toolsSaveMacBtn').onclick = () => saveToolsPending('mac');
$('#toolsSavePhoneBtn').onclick = () => saveToolsPending('phone');

// v4.15 (rn): Mac preview mouse/trackpad pinch zoom
// in/out (trackpad pinch = ctrl+wheel; Safari gesture bhi).
(function () {
  const wrap = $('#toolsPreviewWrap');
  const apply = () => {
    const el = $('#toolsPreview');
    el.style.transform = `scale(${toolsPreviewScale})`;
  };
  wrap.addEventListener('wheel', (e) => {
    if (!e.ctrlKey) return;
    e.preventDefault();
    toolsPreviewScale = Math.min(4, Math.max(1,
      toolsPreviewScale * Math.exp(-e.deltaY * 0.01)));
    apply();
  }, { passive: false });
  let gesture0 = 1;
  wrap.addEventListener('gesturestart', (e) => {
    e.preventDefault(); gesture0 = toolsPreviewScale;
  });
  wrap.addEventListener('gesturechange', (e) => {
    e.preventDefault();
    toolsPreviewScale = Math.min(4, Math.max(1,
      gesture0 * e.scale));
    apply();
  });
})();

// v4.10 (rn): PDF preview left-right swipe pages +
// two-finger pinch zoom in/out.
(function(){
  const wrap = $('#toolsPreviewWrap');
  let sx=0, sy=0, pinch0=0, scale0=1;
  const dist=t=>Math.hypot(t[0].clientX-t[1].clientX,
    t[0].clientY-t[1].clientY);
  wrap.addEventListener('touchstart', e=>{
    if(e.touches.length===2){pinch0=dist(e.touches);scale0=toolsPreviewScale;}
    else if(e.touches.length===1){sx=e.touches[0].clientX;sy=e.touches[0].clientY;}
  },{passive:true});
  wrap.addEventListener('touchmove', e=>{
    if(e.touches.length===2 && pinch0){
      e.preventDefault();
      toolsPreviewScale=Math.min(4,Math.max(1,
        scale0*dist(e.touches)/pinch0));
      const el=$('#toolsPreview');
      el.style.transform=`scale(${toolsPreviewScale})`;
      el.style.transformOrigin='center center';
    }
  },{passive:false});
  wrap.addEventListener('touchend', e=>{
    if(!toolsPreviewUrl||e.changedTouches.length!==1)return;
    const dx=e.changedTouches[0].clientX-sx;
    const dy=e.changedTouches[0].clientY-sy;
    if(Math.abs(dx)>50&&Math.abs(dx)>Math.abs(dy)){
      toolsPreviewPage=Math.max(1,toolsPreviewPage+(dx<0?1:-1));
      $('#toolsPreview').src=toolsPreviewUrl+'#page='+toolsPreviewPage+'&view=Fit&toolbar=0&navpanes=0&scrollbar=0';
    }
  },{passive:true});
})();

// v4.19 (rn sketch): NEW Image Tool — purana delete,
// same home symbol. Sirf sketch wali settings.
// v4.20 (rn, sirf Mac): Size unit Pixel/mm/cm + right
// side on/off toggle; off ya unit select na ho to
// Height/Width/DPI disabled. Format badalne par purana
// pending save nahi hoga. Live size original se zyada
// kabhi nahi, saved size wahi exact.
let imageToolFile = null, imageToolDpiVal = 0,
  imageToolFormatVal = 'jpg', imageToolPendingId = '',
  imageToolSizeOn = false, imageToolUnitVal = '',
  imageToolNaturalW = 0, imageToolNaturalH = 0;
function imageToolEffectiveDpi() {
  const dpi = imageToolDpiVal === -1
    ? Number($('#imageToolDpiCustom').value) || 0
    : imageToolDpiVal;
  return dpi > 0 ? dpi : 72;
}
// px <-> unit conversion ek hi DPI formula se, dono
// Height/Width par same (purana 1.3/110 mismatch nahi).
function imageToolPxToUnit(px, unit) {
  if (unit === 'mm') return px / imageToolEffectiveDpi() * 25.4;
  if (unit === 'cm') return px / imageToolEffectiveDpi() * 2.54;
  return px;
}
function imageToolUnitToPx(v, unit) {
  if (unit === 'mm') return v / 25.4 * imageToolEffectiveDpi();
  if (unit === 'cm') return v / 2.54 * imageToolEffectiveDpi();
  return v;
}
function imageToolDimsPx() {
  if (imageToolSizeOn && imageToolUnitVal) {
    return {
      w: Math.round(imageToolUnitToPx(
        Number($('#imageToolWidth').value) || 0,
        imageToolUnitVal)),
      h: Math.round(imageToolUnitToPx(
        Number($('#imageToolHeight').value) || 0,
        imageToolUnitVal)),
    };
  }
  return { w: imageToolNaturalW, h: imageToolNaturalH };
}
function imageToolAfterKb() {
  if (!imageToolFile) return 0;
  const capKb = Math.max(1,
    Math.ceil(imageToolFile.size / 1024));
  const custom = Number($('#imageToolCustomKb').value) || 0;
  if (custom > 0)
    return Math.min(capKb, Math.max(1, Math.round(custom)));
  const { w, h } = imageToolDimsPx();
  const q = 99; // v4.22: percentage bar gaya, internal default
  const bpp = imageToolFormatVal === 'png' ? 1.15
    : 0.06 + q / 100 * 0.34;
  const est = w && h ? Math.round(w * h * bpp)
    : Math.round(imageToolFile.size * q / 100);
  return Math.max(1, Math.ceil(Math.min(imageToolFile.size, est) / 1024));
}
function imageToolInvalidatePending() {
  if (!imageToolPendingId) return;
  imageToolPendingId = '';
  paintSaveButtons();
  $('#imageToolStatus').textContent =
    'Settings changed — press Compress again';
}
function paintImageTool() {
  $('#imageToolSize').textContent = imageToolFile
    ? 'Size ' + formatToolSize(imageToolFile.size) : '';
  $('#imageToolAfter').textContent = imageToolFile
    ? 'After ' + imageToolAfterKb() + ' KB' : '';
  // v4.22 (rn): live preview — Height/Width/unit/DPI/
  // Custom KB/format jo bhi badle, upar preview turant
  // naye size/aspect/quality par dikhe, bina button click.
  if (imageToolFile && imageToolNaturalW) {
    const dims = imageToolDimsPx();
    const w = dims.w || imageToolNaturalW;
    const h = dims.h || imageToolNaturalH;
    const wrap = $('#imageToolPreviewWrap');
    wrap.style.setProperty('--img-ratio', String(w / h));
    // v4.32: preview width/height CSS se window ke saath
    // responsive hai; inline width preview ko crop/squeeze
    // kar deti thi. Image hamesha poori dikhegi (contain).
    wrap.style.width = '';
    $('#imageToolPreview').style.filter = ''; // rn v4.37: original quality
  }
  const sizeReady = !!imageToolFile && imageToolSizeOn && !!imageToolUnitVal;
  $('#imageToolUnit').disabled = !imageToolFile || !imageToolSizeOn;
  $('#imageToolSizeToggle').disabled = !imageToolFile;
  $('#imageToolCustomKb').disabled = !imageToolFile;
  $('#imageToolCompressBtn').disabled = !imageToolFile;
  document.querySelectorAll('#imageToolSaveFormat .tools-chip').forEach(b=>b.disabled=!imageToolFile);
  $('#imageToolSizeToggle')
    .setAttribute('aria-checked', String(imageToolSizeOn));
  const sizeState = $('#imageToolSizeState');
  if (sizeState) sizeState.textContent =
    imageToolSizeOn ? 'Enable' : 'Disable';
  $('#imageToolHeight').disabled = !sizeReady;
  $('#imageToolWidth').disabled = !sizeReady;
  document.querySelectorAll('#imageToolDpi .tools-chip')
    .forEach(b => {
      b.disabled = !sizeReady;
      b.classList.toggle('selected',
        String(imageToolDpiVal) === b.dataset.value ||
        (imageToolDpiVal === -1 && b.dataset.value === 'custom'));
    });
  $('#imageToolDpiCustom').disabled = !sizeReady;
  $('#imageToolDpiCustom').classList.toggle('hidden',
    imageToolDpiVal !== -1);
  document.querySelectorAll('#imageToolSaveFormat .tools-chip')
    .forEach(b => b.classList.toggle('selected',
      b.dataset.value === imageToolFormatVal));
}
function openImageToolPanel() {
  closePhonePanels();
  // v4.33 (rn): har fresh open par Size Disable —
  // Height/Width/DPI tab tak disabled jab tak Enable na ho.
  imageToolSizeOn = false;
  imageToolUnitVal = '';
  const unitSel = $('#imageToolUnit');
  if (unitSel) unitSel.value = '';
  $('#imageToolPanel').classList.remove('hidden');
  paintImageTool();
}
$('#imageToolCloseBtn').onclick = () =>
  $('#imageToolPanel').classList.add('hidden');
$('#imageToolUploadBtn').onclick = () =>
  $('#imageToolFileInput').click();
// v4.32 (rn): preview crop after upload — drag on the preview
// to select, Crop applies it to the file Compress will use,
// Reset brings the original back. Preview itself always shows
// the full image (object-fit: contain, never cut).
let imageToolOriginalFile = null;
let imageToolCropSel = null;   // fractions of displayed image
let imageToolCropDrag = null;
function imageToolShowFile(file, keepOriginal) {
  imageToolFile = file;
  if (!keepOriginal) imageToolOriginalFile = file;
  imageToolPendingId = '';
  imageToolNaturalW = 0; imageToolNaturalH = 0;
  imageToolCropSel = null;
  $('#imageToolCropBox').classList.add('hidden');
  $('#imageToolCropBtn').disabled = true;
  $('#imageToolCropResetBtn').disabled =
    !imageToolOriginalFile || file === imageToolOriginalFile;
  paintSaveButtons();
  if (file) {
    const img = $('#imageToolPreview');
    img.onload = () => {
      imageToolNaturalW = img.naturalWidth;
      imageToolNaturalH = img.naturalHeight;
      const unit = imageToolUnitVal || 'px';
      const fmt = (px) => unit === 'px' ? px
        : Math.round(imageToolPxToUnit(px, unit) * 10) / 10;
      $('#imageToolWidth').value = fmt(img.naturalWidth);
      $('#imageToolHeight').value = fmt(img.naturalHeight);
      $('#imageToolPreviewWrap').style.setProperty(
        '--img-ratio',
        String(img.naturalWidth / img.naturalHeight));
      paintImageTool();
    };
    img.src = URL.createObjectURL(file);
    $('#imageToolPreviewWrap').classList.remove('hidden');
    $('#imageToolCropRow').classList.remove('hidden');
  } else {
    $('#imageToolPreviewWrap').classList.add('hidden');
    $('#imageToolCropRow').classList.add('hidden');
  }
  paintImageTool();
}
function imageToolDisplayedRect() {
  const wrap = $('#imageToolPreviewWrap');
  const r = wrap.getBoundingClientRect();
  if (!imageToolNaturalW || !imageToolNaturalH) return r;
  const ratio = imageToolNaturalW / imageToolNaturalH;
  let w = r.width, h = w / ratio;
  if (h > r.height) { h = r.height; w = h * ratio; }
  return { left: r.left + (r.width - w) / 2,
    top: r.top + (r.height - h) / 2, width: w, height: h,
    wrapLeft: r.left, wrapTop: r.top };
}
function paintImageToolCropBox() {
  const box = $('#imageToolCropBox');
  if (!imageToolCropSel) { box.classList.add('hidden'); return; }
  const d = imageToolDisplayedRect();
  const x0 = Math.min(imageToolCropSel.x0, imageToolCropSel.x1);
  const y0 = Math.min(imageToolCropSel.y0, imageToolCropSel.y1);
  const x1 = Math.max(imageToolCropSel.x0, imageToolCropSel.x1);
  const y1 = Math.max(imageToolCropSel.y0, imageToolCropSel.y1);
  box.style.left = (d.left - d.wrapLeft + x0 * d.width) + 'px';
  box.style.top = (d.top - d.wrapTop + y0 * d.height) + 'px';
  box.style.width = ((x1 - x0) * d.width) + 'px';
  box.style.height = ((y1 - y0) * d.height) + 'px';
  box.classList.remove('hidden');
  $('#imageToolCropBtn').disabled =
    (x1 - x0) < 0.02 || (y1 - y0) < 0.02;
}
(() => {
  const wrap = $('#imageToolPreviewWrap');
  const frac = (e) => {
    const d = imageToolDisplayedRect();
    return {
      x: Math.max(0, Math.min(1, (e.clientX - d.left) / d.width)),
      y: Math.max(0, Math.min(1, (e.clientY - d.top) / d.height)),
    };
  };
  wrap.addEventListener('pointerdown', (e) => {
    if (!imageToolFile) return;
    e.preventDefault();
    wrap.setPointerCapture(e.pointerId);
    const f = frac(e);
    imageToolCropDrag = f;
    imageToolCropSel = { x0: f.x, y0: f.y, x1: f.x, y1: f.y };
    paintImageToolCropBox();
  });
  wrap.addEventListener('pointermove', (e) => {
    if (!imageToolCropDrag) return;
    const f = frac(e);
    imageToolCropSel.x1 = f.x; imageToolCropSel.y1 = f.y;
    paintImageToolCropBox();
  });
  const end = () => { imageToolCropDrag = null; };
  wrap.addEventListener('pointerup', end);
  wrap.addEventListener('pointercancel', end);
})();
$('#imageToolCropBtn').onclick = async () => {
  if (!imageToolFile || !imageToolCropSel ||
      !imageToolNaturalW) return;
  const x0 = Math.min(imageToolCropSel.x0, imageToolCropSel.x1);
  const y0 = Math.min(imageToolCropSel.y0, imageToolCropSel.y1);
  const x1 = Math.max(imageToolCropSel.x0, imageToolCropSel.x1);
  const y1 = Math.max(imageToolCropSel.y0, imageToolCropSel.y1);
  const sx = Math.round(x0 * imageToolNaturalW);
  const sy = Math.round(y0 * imageToolNaturalH);
  const sw = Math.max(1, Math.round((x1 - x0) * imageToolNaturalW));
  const sh = Math.max(1, Math.round((y1 - y0) * imageToolNaturalH));
  try {
    const bmp = await createImageBitmap(imageToolFile);
    const canvas = document.createElement('canvas');
    canvas.width = sw; canvas.height = sh;
    canvas.getContext('2d').drawImage(bmp, sx, sy, sw, sh,
      0, 0, sw, sh);
    const type = imageToolFile.type === 'image/png'
      ? 'image/png' : 'image/jpeg';
    const blob = await new Promise((r) =>
      canvas.toBlob(r, type, 0.95));
    if (!blob) throw new Error('Crop failed — try again');
    const ext = type === 'image/png' ? '.png' : '.jpg';
    const name = imageToolFile.name
      .replace(/\.(jpe?g|png)$/i, '') + '-crop' + ext;
    imageToolShowFile(new File([blob], name, { type }), true);
    $('#imageToolStatus').textContent =
      `Cropped to ${sw} × ${sh} — now press Compress`;
  } catch (err) {
    $('#imageToolStatus').textContent = err.message;
  }
};
$('#imageToolCropResetBtn').onclick = () => {
  if (!imageToolOriginalFile) return;
  imageToolShowFile(imageToolOriginalFile, true);
  $('#imageToolStatus').textContent = 'Original image restored';
};
$('#imageToolFileInput').onchange = (e) => {
  const f = e.target.files[0];
  const valid = f && ((f.type === 'image/jpeg' ||
    f.type === 'image/png') ||
    /\.(jpe?g|png)$/i.test(f.name)) ? f : null;
  $('#imageToolStatus').textContent = valid
    ? '' : (f ? 'Only image files (JPG/PNG) are supported ' +
      'in Image Tool — please choose an image file.' : '');
  imageToolShowFile(valid, false);
  e.target.value = '';
};
['#imageToolHeight','#imageToolWidth','#imageToolCustomKb',
 '#imageToolDpiCustom'].forEach(id =>
  $(id).oninput = () => {
    imageToolInvalidatePending(); paintImageTool();
  });
$('#imageToolSizeToggle').onclick = () => {
  imageToolSizeOn = !imageToolSizeOn;
  imageToolInvalidatePending(); paintImageTool();
};
$('#imageToolUnit').onchange = (e) => {
  const oldUnit = imageToolUnitVal || 'px';
  const newUnit = e.target.value;
  if (newUnit && imageToolNaturalW) {
    const cur = imageToolDimsPx();
    const wPx = cur.w || imageToolNaturalW;
    const hPx = cur.h || imageToolNaturalH;
    const fmt = (px) => newUnit === 'px' ? Math.round(px)
      : Math.round(imageToolPxToUnit(px, newUnit) * 10) / 10;
    $('#imageToolWidth').value = fmt(wPx);
    $('#imageToolHeight').value = fmt(hPx);
  }
  imageToolUnitVal = newUnit;
  imageToolInvalidatePending(); paintImageTool();
};
document.querySelectorAll('#imageToolDpi .tools-chip')
  .forEach(b => b.onclick = () => {
    imageToolDpiVal = b.dataset.value === 'custom'
      ? -1 : Number(b.dataset.value);
    imageToolInvalidatePending(); paintImageTool();
  });
document.querySelectorAll('#imageToolSaveFormat .tools-chip')
  .forEach(b => b.onclick = () => {
    if (b.dataset.value !== imageToolFormatVal)
      imageToolInvalidatePending();
    imageToolFormatVal = b.dataset.value; paintImageTool();
  });
$('#imageToolCompressBtn').onclick = async () => {
  const st = $('#imageToolStatus');
  try {
    if (!imageToolFile) throw new Error('Upload an image first');
    const sizeReady = imageToolSizeOn && !!imageToolUnitVal;
    const dpi = sizeReady ? (imageToolDpiVal === -1
      ? Number($('#imageToolDpiCustom').value) || 0
      : imageToolDpiVal) : 0;
    const dims = sizeReady ? imageToolDimsPx() : { w: 0, h: 0 };
    st.textContent = 'Working…';
    $('#imageToolCompressBtn').disabled = true;
    const result = await post('/api/local/tool', {
      tool: 'image-tool', pending: true,
      saveFormat: imageToolFormatVal,
      quality: 99,
      targetKb: imageToolAfterKb(), targetExact: true,
      width: dims.w, height: dims.h,
      dpi,
      files: [{ name: imageToolFile.name,
        data: await fileToBase64(imageToolFile) }],
    });
    const wantExt = '.' + imageToolFormatVal;
    if (!result.files || !result.files.length ||
        !result.files.every(f =>
          f.toLowerCase().endsWith(wantExt)))
      throw new Error('Save format mismatch — try again');
    imageToolPendingId = result.pendingId || '';
    paintSaveButtons();
    st.textContent = '';
    if (result.size) $('#imageToolAfter').textContent =
      'After ' + formatToolSize(result.size);
  } catch (err) { st.textContent = err.message; }
  finally { $('#imageToolCompressBtn').disabled = false; }
};
async function saveImageToolPending(destination) {
  if (!imageToolPendingId) return;
  if (destination === 'phone' &&
      !(state && state.connected)) {
    paintSaveButtons();
    $('#imageToolStatus').textContent =
      'Phone is not connected — connect it first, ' +
      'then Save to Phone will show.';
    return;
  }
  $('#imageToolSaveMacBtn').disabled = true;
  $('#imageToolSavePhoneBtn').disabled = true;
  try {
    const result = await post('/api/local/tool-save',
      { pendingId: imageToolPendingId, destination });
    imageToolPendingId = '';
    $('#imageToolStatus').textContent = result.message || 'Saved';
  } catch (err) {
    $('#imageToolStatus').textContent = err.message;
  } finally {
    paintSaveButtons();
  }
}
$('#imageToolSaveMacBtn').onclick = () => saveImageToolPending('mac');
$('#imageToolSavePhoneBtn').onclick = () => saveImageToolPending('phone');

// ============================================================
// v4.23 (rn final design): MyDesk Plus Mac dashboard.
// Sirf Phone + PC cards, beech mein link symbol — Mac card
// nahi. Phone Settings nahi, Extend PC nahi. Notifications
// click = notification history, Clipboard click = clipboard
// history. PDF + Image ek Tools tab mein. PC connected nahi
// hai to PC side honest offline — mock live kabhi nahi.
// Saare feature dashboard controls/panels se milte hain.
// ============================================================
(() => {
  const dashEl = document.querySelector('#dash');
  if (!dashEl) return;
  // Settings right section ki window me (rn, 1.0.9):
  // page-settings ko shortcut windows wale area me rakho,
  // saare option waise hi, close cross kone par hai hi.
  const settingsPageEl =
    document.querySelector('#page-settings');
  const windowAreaEl =
    document.querySelector('#dashWindowArea');
  if (settingsPageEl && windowAreaEl &&
      settingsPageEl.parentElement !== windowAreaEl)
    windowAreaEl.appendChild(settingsPageEl);
  let dashDevice = 'phone';        // 'phone' | 'pc'
  // Upar tab bar (rn): Dashboard, Devices, AI, Social,
  // Files, Tools, Browser, Settings. Category tabs
  // andar alag nahi — har tab apni category khole,
  // har feature sirf ek category me, duplicate nahi.
  let dashTab = 'dash';
  let dashCat = '';  // '' = Dashboard (koi tile nahi)
  // v4.33 (rn): TM hamesha selected device ka; Mac TM
  // sirf 'Mac Task Manager' button se, device reselect
  // karte hi wapas usi device ka TM.
  let dashTmView = 'device';      // 'device' | 'mac'
  let dashTmAutoMac = false;      // disconnected par auto Mac TM
  let dashTmData = null;
  let dashTmAt = 0;
  let dashSig = '';
  // rn (27 Dec 2026, 1.0.8): Settings me Phone / Windows
  // PC ke alag on/off — off wala left panel me dikhe
  // hi nahi. Setting backend settings.json me save hoti
  // hai, isliye app band karke kholne par bhi yaad rahe.
  const dashShowPhone = () =>
    !(settings && settings.showPhone === false);
  // Windows app me dusra computer Mac hai, Mac app me
  // Windows PC — wahi peer card, naam/setting platform
  // ke hisab se (rn: Windows par Mac on/off, Mac par
  // Windows PC on/off; Phone dono par).
  const dashIsWindows = () =>
    /windows/i.test(navigator.userAgent || '') ||
    !!(state && state.computer &&
       state.computer.platform === 'windows');
  const dashPeerName = () =>
    dashIsWindows() ? 'MacBook' : 'Windows PC';
  const dashPeerShort = () =>
    dashIsWindows() ? 'Mac' : 'PC';
  const dashShowPc = () => dashIsWindows()
    ? !(settings && settings.showMac === false)
    : !(settings && settings.showPc === false);
  // Selected device hide ho jaye to dusra visible device
  // select ho; dono hide hon to selection waisa hi rahe
  // (dashboard saaf message dikhayega, crash nahi).
  const dashEnsureVisibleSelection = () => {
    if (dashDevice === 'phone' && !dashShowPhone() &&
        dashShowPc()) dashDevice = 'pc';
    else if (dashDevice === 'pc' && !dashShowPc() &&
        dashShowPhone()) dashDevice = 'phone';
  };
  let toastTimer = null;
  const dashToast = (m) => {
    const t = $('#dashToast');
    t.textContent = m;
    t.classList.remove('hidden');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() =>
      t.classList.add('hidden'), 2600);
  };
  const pcOffline = () =>
    dashToast(state && state.pcPaired
      ? dashPeerName() + ' is offline — keep MyDesk Plus ' +
        'open on it on the same Wi-Fi.'
      : dashPeerName() + ' is not connected yet — tap ' +
        'the link symbol beside ' + dashPeerName() +
        ', then Allow on it.');
  const needPhone = () => {
    if (state && state.connected) return false;
    dashToast('Phone is not connected — tap the link ' +
      'symbol beside the phone name, then Allow on ' +
      'the phone.');
    return true;
  };
  const relTime = (ts) => {
    const s = Math.max(0,
      Math.floor((Date.now() - Number(ts)) / 1000));
    if (!Number.isFinite(s)) return '';
    if (s < 60) return 'now';
    if (s < 3600) return Math.floor(s / 60) + ' min ago';
    if (s < 86400) return Math.floor(s / 3600) + ' hr ago';
    return Math.floor(s / 86400) + ' day ago';
  };

  // ---- upar wale tabs: Dashboard / Devices / AI /
  // Social / Files / Tools (Browser/Settings neeche) ----
  // rn (27 Dec 2026): tab bar sirf Dashboard, Tools,
  // Social, Settings. AI/Devices/Files ke feature
  // Tools category me aate hain taaki koi feature
  // gayab na ho.
  const DASH_CATS = { social: 'Social', tools: 'Tools' };
  const DASH_TAB_IDS = { dash: '#dashTabDash',
    social: '#dashTabSocial', tools: '#dashTabTools' };
  function dashPaintTabOn() {
    for (const [tab, sel] of Object.entries(DASH_TAB_IDS))
      $(sel)?.classList.toggle('on', dashTab === tab);
  }
  function dashShowTab(tab) {
    dashTab = DASH_TAB_IDS[tab] ? tab : 'dash';
    // dashCat hamesha lowercase category key hai
    // ('devices'/'ai'/...) — controls ke cat se match
    // yahi karta hai. Capital label (DASH_CATS value)
    // sirf title ke liye hai; use dashCat me rakhne se
    // filter khaali ho jata tha aur Devices/AI/Social/
    // Files/Tools blank dikhte the.
    dashCat = DASH_CATS[dashTab] ? dashTab : '';
    dashPaintTabOn();
    // Category grid Dashboard wale view me hi (left
    // panel + right window area); Tools me PDF/Image
    // tile dabane par tools view khulta hai
    // (dashOpenTool), QR/OCR/Notes yahin overlay me.
    $('#dashViewDash').classList.remove('hidden');
    $('#dashViewTools').classList.add('hidden');
    $('#dashFmtHead')?.classList.add('hidden');
    const title = $('#dashCatTitle');
    if (title) {
      // Dashboard par bhi selected device ke shortcuts
      // device cards ke neeche hamesha dikhen (rn) —
      // category tab usi grid ko filter karta hai.
      title.textContent = DASH_CATS[dashTab] || 'Shortcuts';
      title.classList.remove('hidden');
    }
    $('#dashControls')?.classList.remove('hidden');
    dashSig = ''; dashPaint();
  }
  for (const [tab, sel] of Object.entries(DASH_TAB_IDS)) {
    const el = $(sel);
    if (el) el.onclick = () => {
      if (currentPage !== 'home') showPage('home');
      dashShowTab(tab);
    };
  }
  // Browser tab (rn): usi window ke right section me
  // khulta hai, category grid me duplicate nahi hai.
  window.__mydeskOpenBrowser = () => {
    dashShowTab('dash');
    showPage('browser');
  };
  // Tab ki on-state asal page se sync rahe (Browser
  // Home/close button se band ho tab bhi sahi dikhe).
  setInterval(() => {
    const inBrowser = currentPage === 'browser';
    const st = $('#dashTabSettings');
    if (st) st.classList.toggle('on',
      currentPage === 'settings');
    if (inBrowser || currentPage === 'settings')
      for (const sel of Object.values(DASH_TAB_IDS))
        $(sel)?.classList.remove('on');
    else dashPaintTabOn();
  }, 500);
  const dashOpenTool = (which) => {
    dashTab = 'tools'; dashCat = 'tools';
    dashPaintTabOn();
    $('#dashViewDash').classList.add('hidden');
    $('#dashViewTools').classList.remove('hidden');
    $('#dashFmtHead')?.classList.remove('hidden');
    $('#dashToolPdfBtn').classList.toggle('on',
      which === 'pdf');
    $('#dashToolImgBtn').classList.toggle('on',
      which === 'img');
    // v4.29 (rn): PDF/Image Tool nayi window nahi — Tools
    // ke neeche usi window mein inline khulta hai.
    if (which === 'pdf') openToolsPanel();
    else openImageToolPanel();
  };
  $('#dashToolPdfBtn').onclick = () => dashOpenTool('pdf');
  $('#dashToolImgBtn').onclick = () => dashOpenTool('img');
  // v4.26 (rn): Settings gear toggle — ek click Settings
  // open, dusra click Settings band (wapas Dashboard/Tools
  // jahan the wahin). Gear Settings khuli ho tab bhi dikhta
  // hai, tabs nahi dikhte.
  // Settings chautha tab (rn, 1.0.9): right section me
  // khule, gear duplicate nahi. Dobara dabane par band.
  const dashTabSettingsEl = $('#dashTabSettings');
  if (dashTabSettingsEl) dashTabSettingsEl.onclick = () => {
    if (currentPage === 'settings') {
      showPage('home');
      dashShowTab('dash');
      return;
    }
    dashShowTab('dash');
    showPage('settings');
  };

  // ---- device select ----
  function dashSelect(dev) {
    if (dev === 'phone' && !dashShowPhone()) return;
    if (dev === 'pc' && !dashShowPc()) return;
    const changedDevice = dashDevice !== dev;
    dashDevice = dev;
    // Reselect = usi device ka Task Manager wapas (rn).
    dashTmView = 'device';
    dashSig = '';
    if (changedDevice &&
        typeof dashCloseAllWindows === 'function')
      dashCloseAllWindows();
    dashPaint();
  }
  for (const [id, dev] of [['#dashDevPhone', 'phone'],
      ['#dashDevPc', 'pc']]) {
    const el = $(id);
    el.onclick = () => dashSelect(dev);
    el.onkeydown = (e) => {
      if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault(); dashSelect(dev);
      }
    };
  }

  // ---- Auto Clipboard Sync toggle: Settings mein (rn
  // v4.33), wahi clipboardSync setting/gate ----
  const dashClipBtn = $('#dashClipToggle');
  if (dashClipBtn) dashClipBtn.onclick = () =>
    $('#setClipToggle').click();
  $('#setClipToggle').onclick = () => {
    const on = !(settings && settings.clipboardSync);
    saveSettings({ clipboardSync: on });
    dashToast('Auto Clipboard Sync ' + (on ? 'ON' : 'OFF'));
    dashSig = ''; dashPaint();
  };

  // ---- Notifications toggle (Settings, rn 1.0.9):
  // default ON; off = dusre device ke notification is
  // device par na aayein, na dikhein (server gate). ----
  const notifToggleEl = $('#setNotifToggle');
  if (notifToggleEl) notifToggleEl.onclick = () => {
    const on = settings &&
      settings.notificationsOn === false;
    saveSettings({ notificationsOn: on });
    dashToast(on ? 'Notifications ON'
      : 'Notifications OFF');
    dashSig = ''; dashPaint();
  };

  // ---- Voice Wake toggle + phrase (Settings, rn):
  // default phrase "Hey Desk", toggle default OFF.
  // OFF = mic bilkul nahi sunta; ON = wake listening
  // + mic button par indicator. ----
  const voiceWakeEl = $('#setVoiceWakeToggle');
  if (voiceWakeEl) voiceWakeEl.onclick = async () => {
    const on = !(settings && settings.voiceWakeOn);
    await saveSettings({ voiceWakeOn: on });
    voiceWakeRetryAt = 0;
    if (on) await voiceWakeSync();
    else if (voiceMode === 'wake')
      await voiceNativeStop();
    dashToast(on
      ? 'Voice Wake ON — say "' + voiceWakePhrase() + '"'
      : 'Voice Wake OFF — microphone is not listening');
    dashSig = ''; dashPaint();
  };
  const voicePhraseEl = $('#setVoiceWakePhrase');
  if (voicePhraseEl) {
    const savePhrase = async () => {
      const phrase = voicePhraseEl.value.trim() ||
        'Hey Desk';
      voicePhraseEl.value = phrase;
      if (settings &&
          settings.voiceWakePhrase === phrase) return;
      await saveSettings({ voiceWakePhrase: phrase });
      dashToast('Wake phrase: "' + phrase + '"');
      // Helper naye phrase ke saath restart.
      if (settings && settings.voiceWakeOn) {
        await voiceNativeStop();
        voiceWakeRetryAt = 0;
        await voiceWakeSync();
      }
      paintVoiceBtn();
    };
    voicePhraseEl.onchange = savePhrase;
    voicePhraseEl.onkeydown = (e) => {
      if (e.key === 'Enter') voicePhraseEl.blur();
    };
  }

  // ---- Desktop Widget toggle (Settings, rn 1.0.9):
  // default OFF; on = widget window bane, off = band.
  // Setting server me save, restart par yaad rahe. ----
  const widgetToggleEl = $('#setWidgetToggle');
  if (widgetToggleEl) widgetToggleEl.onclick = async () => {
    const on = !(settings && settings.widgetOn);
    await saveSettings({ widgetOn: on });
    const invoke = window.__TAURI__?.core?.invoke;
    if (invoke) {
      try {
        await invoke('set_desktop_widget', { on });
        dashToast(on ? 'Desktop Widget ON'
          : 'Desktop Widget OFF');
      } catch (e) {
        dashToast('Desktop Widget could not ' +
          (on ? 'open' : 'close') + ': ' + e);
      }
    } else {
      dashToast('Desktop Widget works in the MyDesk Plus app');
    }
    dashSig = ''; dashPaint();
  };

  // ---- Shelf toggle (Settings, rn 1.0.9): default ON;
  // off = drag par bhi nahi khulta, shortcut hide. ----
  const shelfToggleEl = $('#setShelfToggle');
  if (shelfToggleEl) shelfToggleEl.onclick = () => {
    const on = settings && settings.shelfOn === false;
    saveSettings({ shelfOn: on });
    if (!on && window.__mydeskCloseShelf)
      window.__mydeskCloseShelf();
    dashToast(on ? 'Shelf ON' : 'Shelf OFF');
    dashSig = ''; dashPaint();
  };
  const shelfOpenEl = $('#setShelfOpenBtn');
  if (shelfOpenEl) shelfOpenEl.onclick = () => {
    if (window.__mydeskOpenShelf) window.__mydeskOpenShelf();
  };

  // ---- Show Phone / Show Windows PC toggles (Settings) ----
  const dashDeviceVisibilityToggle = (key, label) => () => {
    const on = !(settings && settings[key] !== false);
    saveSettings({ [key]: on });
    dashToast(label + (on ? ' shown' : ' hidden'));
    dashSig = ''; dashPaint();
  };
  $('#setShowPhoneToggle').onclick =
    dashDeviceVisibilityToggle('showPhone', 'Phone');
  $('#setShowPcToggle').onclick = () =>
    dashDeviceVisibilityToggle(
      dashIsWindows() ? 'showMac' : 'showPc',
      dashPeerName())();

  // ---- Link symbol = Connect/Disconnect (v1.0.9, rn):
  // dashboard par alag Disconnect button nahi. Link click
  // usi device ko select karke connect/disconnect karta
  // hai; Allow flow bilkul waisa hi (selected-only). ----
  async function dashToggleConnect(dev, btn) {
    dashSelect(dev);
    if (dev === 'pc') {
      if (!(state && state.pcConnected)) {
        window.__mydeskConnectDevice('pc', btn);
        return;
      }
      try {
        const r = await post('/api/local/disconnect-pc', {});
        dashToast(r.message || dashPeerName() + ' disconnected');
      } catch (err) { dashToast(err.message); }
      dashSig = ''; dashPaint(); pollState();
      return;
    }
    if (!(state && state.connected)) {
      window.__mydeskConnectDevice('phone', btn);
      return;
    }
    phoneAction('disconnect',
      'Phone disconnected',
      'Tap the link symbol and Allow on your phone ' +
      'to reconnect');
  }
  for (const [id, dev] of [['#dashPhoneLink', 'phone'],
      ['#dashPcLink', 'pc']]) {
    const el = $(id);
    if (el) el.onclick = (e) => {
      e.stopPropagation();
      dashToggleConnect(dev, el);
    };
  }

  // ---- overlays band ----
  document.querySelectorAll('[data-dash-close]')
    .forEach((b) => {
      b.onclick = () => {
        // Calls numpad band = dashboard wapas (rn, 1.0.8):
        // sirf overlay chhupana kaafi nahi, dial mode bhi
        // home ho taaki numpad dobara na khul jaye.
        if (b.dataset.dashClose === 'dashCallOverlay') {
          setDialMode('home');
          return;
        }
        document
          .querySelector('#' + b.dataset.dashClose)
          ?.classList.add('hidden');
      };
    });
  // v1.0.5 (rn): har window/sheet me close button.
  const allowClose = $('#dashAllowClose');
  if (allowClose) allowClose.onclick = () =>
    $('#dashAllowDenyBtn')?.click();
  const notifClose = $('#notifCardCloseBtn');
  if (notifClose) notifClose.onclick = () =>
    $('#notifCard')?.classList.add('hidden');
  const smClose = $('#secondMonitorHelpClose');
  if (smClose) smClose.onclick = () =>
    $('#secondMonitorHelp')?.classList.add('hidden');
  const browserClose = $('#browserCloseBtn');
  if (browserClose) browserClose.onclick = () => {
    // Temp/Save = Temp ho to Browser band hote hi
    // history/cookies/cache/site data saaf; Save par
    // kuch nahi mitta. Khuli page window band hone par
    // Rust phir se saaf karta hai.
    if (settings.browserDataMode === 'temp') {
      post('/api/browser/history/clear').catch(() => {});
      const invoke = window.__TAURI__?.core?.invoke;
      if (invoke) invoke('clear_temp_browser').catch(() => {});
      status('Temp/Save: Temp browser data cleared.');
    }
    showPage('home');
  };
  const settingsClose = $('#settingsCloseBtn');
  if (settingsClose) settingsClose.onclick = () =>
    showPage('home');

  // ---- Notifications click = notification history ----
  function dashOpenNotifications() {
    const list = $('#dashNotifList');
    const hist = (state && state.notificationHistory) || [];
    const live = (state && state.notifications) || [];
    const seen = new Set();
    const all = [...live, ...hist].filter((n) => {
      // rn (27 Dec 2026): Android System notifications
      // (hotspot data wagera) Mac Notification History
      // me nahi dikhengi.
      const sys = /android system/i.test(
        String(n.app || '') + ' ' +
        String(n.package || '')) ||
        String(n.package || '') === 'android';
      if (sys && !dashIsWindows()) return false;
      const k = [n.app, n.title, n.text, n.ts].join('|');
      if (seen.has(k)) return false;
      seen.add(k); return true;
    });
    $('#dashNotifSub').textContent =
      'All notifications from ' +
      ((state && state.phone && state.phone.name) ||
        'your phone');
    const msgApp = /whatsapp|instagram|telegram/i;
    list.innerHTML = all.length ? all.map((n) => {
      const app = notifAppLabel(n);
      const title = cleanNotifText(n.title);
      const text = cleanNotifText(n.text);
      const sender = cleanNotifText(n.sender);
      const social = socialKeyOf(n.package || '') ||
        socialKeyOf(n.app || '');
      const when = n.ts ? relTime(Number(n.ts) * 1000) : '';
      const canReply = !!(n.key && (n.canReply || msgApp.test(app)));
      const reply = canReply
        ? `<div class="notif-reply-row">` +
          `<input class="notif-reply-input" type="text" ` +
          `placeholder="Reply" aria-label="Reply">` +
          `<button type="button" class="dash-end" ` +
          `data-hist-reply="${escHtml(n.key)}">Send</button></div>`
        : '';
      const openWeb = social
        ? `<div class="notif-reply-row">` +
          `<button type="button" class="dash-end" ` +
          `data-open-social="${social}">Open ` +
          `${escHtml(SOCIAL_WEB[social].label)} Web` +
          `</button></div>`
        : '';
      return `<div class="dash-srow dash-notif-row"><span ` +
        `style="font-size:18px">${social
          ? SOCIAL_WEB[social].icon : '🔔'}</span>` +
        `<div style="flex:1;min-width:0">` +
        `<div>${escHtml(app)}</div>` +
        `<div class="mt">${escHtml(
          [sender && sender !== title ? sender : '',
           title, text].filter(Boolean).join(': '))}</div>` +
        reply + openWeb +
        `</div><span class="right">${escHtml(when)}` +
        `</span></div>`;
    }).join('')
      : '<div class="dash-srow"><div><div>' +
        'No notifications yet</div><div class="mt">' +
        'Notifications from your phone will appear here.' +
        '</div></div></div>';
    list.querySelectorAll('[data-hist-reply]').forEach((b) => {
      const send = async () => {
        const input = b.parentElement.querySelector('.notif-reply-input');
        const text = (input?.value || '').trim();
        if (!text) { dashToast('Write a reply first'); return; }
        b.disabled = true; b.textContent = 'Sending…';
        try {
          const d = await post('/api/local/notification-reply',
            { key: b.dataset.histReply, text });
          dashToast(d.ok ? 'Reply sent' :
            (d.error || 'Reply could not be sent — the notification may no longer be active on your phone'));
          if (d.ok && input) input.value = '';
        } catch (e) { dashToast(e.message); }
        b.disabled = false; b.textContent = 'Send';
      };
      b.onclick = send;
      const input = b.parentElement.querySelector('.notif-reply-input');
      if (input) input.onkeydown = (e) => { if (e.key === 'Enter') send(); };
    });
    list.querySelectorAll('[data-open-social]')
      .forEach((b) => { b.onclick = () =>
        openSocialWeb(b.dataset.openSocial); });
    $('#dashNotifOverlay').classList.remove('hidden');
  }
  $('#dashNotifClear').onclick = async () => {
    const btn = document.querySelector('#notifClearAll');
    if (btn) btn.click();
    $('#dashNotifList').innerHTML =
      '<div class="dash-srow"><div><div>' +
      'Notifications cleared</div></div></div>';
    dashToast('Notifications cleared');
  };

  // ---- Clipboard click = recent + full history ----
  async function dashOpenClipboard() {
    const list = $('#dashClipList');
    list.innerHTML = '<div class="dash-srow"><div>' +
      '<div>Loading…</div></div></div>';
    $('#dashClipOverlay').classList.remove('hidden');
    try {
      const d = await (await fetch(
        '/api/local/clipboard-history')).json();
      const items = d.items || [];
      list.innerHTML = items.length ? items.map((i) =>
        `<div class="dash-srow"><span ` +
        `style="font-size:16px">📋</span>` +
        `<div style="min-width:0"><div style="white-space:` +
        `nowrap;overflow:hidden;text-overflow:ellipsis;` +
        `max-width:340px">${escHtml(i.text)}</div>` +
        `<div class="mt">${escHtml(relTime(i.at))}` +
        `${i.source ? ' · ' + escHtml(i.source) : ''}</div>` +
        `</div><span class="right"><button type="button" ` +
        `class="dash-end" data-dash-copy="${i.id}">Copy` +
        `</button></span></div>`).join('')
        : '<div class="dash-srow"><div><div>' +
          'Clipboard history is empty</div><div class="mt">' +
          'Copy something on your phone or this Mac.' +
          '</div></div></div>';
      list.querySelectorAll('[data-dash-copy]')
        .forEach((b) => {
          b.onclick = async () => {
            try {
              const r = await post(
                '/api/local/clipboard-history/copy',
                { id: Number(b.dataset.dashCopy) });
              dashToast(r.ok ? 'Copied to this Mac'
                : (r.error || 'Could not copy'));
            } catch (e) { dashToast(e.message); }
          };
        });
    } catch (e) {
      list.innerHTML = '<div class="dash-srow"><div>' +
        `<div>${escHtml(e.message)}</div></div></div>`;
    }
  }

  // ---- Send Files + Camera (Mac par sirf Camera, rn) ----
  function dashSendFiles() {
    if (dashDevice === 'pc') {
      if (!(state && state.pcConnected)) pcOffline();
      else dashToast('Send Files to PC will work from ' +
        'the Windows app side — Mac to PC sending is ' +
        'not wired yet.');
      return;
    }
    if (needPhone()) return;
    const bridge = window.webkit?.messageHandlers?.mydeskPick;
    if (bridge) bridge.postMessage('pick');
    else pick();
  }
  let camStream = null;
  function dashCamStop() {
    if (camStream) {
      camStream.getTracks().forEach((t) => t.stop());
      camStream = null;
    }
    $('#dashCamOverlay').classList.add('hidden');
  }
  // ---- Change 23 (rn): Desktop Mode ----
  function dashDesktopPaint(st) {
    const el = $('#dashDesktopStatus');
    if (!el || !st) return;
    el.textContent = st.running
      ? 'Desktop Mode is open (' + (st.serial || '') +
        ') — phone apps run in resizable windows there.'
      : st.error ? st.error
      : (st.adbFound && st.scrcpyFound)
        ? 'Tools ready' + (st.bundled ? ' (bundled)' : '') +
          ((st.devices || []).length
            ? ' · Phone seen: ' + st.devices.map(
                (d) => d.serial + ' (' + d.state + ')')
                .join(', ')
            : ' · No phone seen yet — follow the steps below.')
        : 'Desktop Mode tools are missing on this Mac — ' +
          'reinstall MyDesk Plus to get them back.';
    $('#dashDesktopStopBtn')?.classList.toggle(
      'hidden', !st.running);
  }
  async function dashDesktopStatus() {
    try {
      dashDesktopPaint(await (await fetch(
        '/api/local/desktop-mode/status')).json());
    } catch {
      dashDesktopPaint({ error:
        'Could not check Desktop Mode tools.' });
    }
  }
  function dashOpenDesktopMode() {
    $('#dashDesktopOverlay').classList.remove('hidden');
    dashDesktopStatus();
  }
  async function dashDesktopStart(mode) {
    const btn = mode === 'wifi'
      ? $('#dashDesktopWifiBtn') : $('#dashDesktopUsbBtn');
    btn.disabled = true;
    $('#dashDesktopStatus').textContent =
      'Connecting to the phone…';
    try {
      const r = await post('/api/local/desktop-mode/start', {
        mode,
        address: $('#dashDesktopAddr').value.trim(),
        pairAddress: $('#dashDesktopPairAddr').value.trim(),
        pairCode: $('#dashDesktopPairCode').value.trim(),
      });
      dashDesktopPaint({ running: !!r.ok,
        serial: r.serial, error: r.ok ? '' : r.error,
        adbFound: true, scrcpyFound: true, devices: [] });
      if (r.ok) {
        dashToast('Desktop Mode is open');
        $('#dashDesktopOverlay').classList.add('hidden');
      }
    } catch (e) {
      dashDesktopPaint({ error: e.message });
    } finally { btn.disabled = false; }
  }
  $('#dashDesktopWifiBtn').onclick = () =>
    dashDesktopStart('wifi');
  $('#dashDesktopUsbBtn').onclick = () =>
    dashDesktopStart('usb');
  $('#dashDesktopStopBtn').onclick = async () => {
    await post('/api/local/desktop-mode/stop', {})
      .catch(() => {});
    dashDesktopStatus();
  };

  async function dashCamera() {
    if (dashDevice === 'pc') { pcOffline(); return; }
    // Camera khulna phone connection par nirbhar nahi hona
    // chahiye; photo bhejte samay connection check hoga.
    if (!navigator.mediaDevices ||
        !navigator.mediaDevices.getUserMedia) {
      dashToast('Camera is not available in this window — ' +
        'use Send Files to send a photo instead.');
      return;
    }
    $('#dashCamOverlay').classList.remove('hidden');
    try {
      camStream = await navigator.mediaDevices
        .getUserMedia({ video: { facingMode: 'user' },
          audio: false });
      $('#dashCamVideo').srcObject = camStream;
      $('#dashCamOverlay').classList.remove('hidden');
    } catch (e) {
      dashToast('Camera could not open: ' + e.message +
        ' — allow camera for MyDesk in System Settings ' +
        '> Privacy & Security > Camera.');
    }
  }
  $('#dashCamClose').onclick = dashCamStop;
  $('#dashCamCancel').onclick = dashCamStop;
  $('#dashCamSnap').onclick = () => {
    const video = $('#dashCamVideo');
    const canvas = document.createElement('canvas');
    canvas.width = video.videoWidth || 1280;
    canvas.height = video.videoHeight || 960;
    canvas.getContext('2d').drawImage(video, 0, 0);
    canvas.toBlob((blob) => {
      dashCamStop();
      if (!blob) {
        dashToast('Photo could not be taken — try again.');
        return;
      }
      const name = 'MyDesk-Photo-' +
        new Date().toISOString().replace(/[:.]/g, '-') +
        '.jpg';
      sendFilesToPhone([{ file: new File([blob], name,
        { type: 'image/jpeg' }), path: name }]);
    }, 'image/jpeg', 0.9);
  };

  // ---- Task Manager panel ----
  // v4.26 (rn): CPU/GPU/RAM live — asal device ke values,
  // har 1-2 second update, mock/static kabhi nahi.
  let dashTmLoading = false;
  async function dashLoadTm(force = false) {
    if (dashTmLoading) return;
    if (!force && Date.now() - dashTmAt < 1400) return;
    dashTmAt = Date.now();
    dashTmLoading = true;
    try {
      dashTmData = await (await fetch(
        '/api/local/task-manager')).json();
    } catch { dashTmData = null; }
    dashTmLoading = false;
    dashSig = ''; dashPaint();
  }
  // Mac Task Manager dikh raha ho to har 1.5s asal naye
  // values lao (dashPaint ke signature par nirbhar nahi —
  // wahi static values ki wajah thi).
  setInterval(() => {
    if (currentPage === 'home' && dashTmView === 'mac') dashLoadTm();
  }, 1500);
  async function dashQuitApp(name, force) {
    const label = force ? 'Force Quit' : 'Quit';
    if (!window.confirm(`${label} ${name}?` +
        (force ? '\nUnsaved work in it can be lost.' : '')))
      return;
    try {
      const r = await post('/api/local/app-quit',
        { name, force });
      dashToast(r.ok ? r.message
        : (r.error || 'Could not quit ' + name));
    } catch (e) { dashToast(e.message); }
    dashLoadTm(true);
  }
  // v4.33 (rn): TM footer har view mein ek jaisa —
  // Refresh ke bagal Mac Task Manager button. Refresh
  // wahi data refresh karta hai jo dikh raha hai.
  function dashTmFooter(note, text) {
    // v4.36 (rn): Mac view mein Refresh ke upar wala
    // paragraph gaya — text khaali ho to sirf buttons,
    // beech mein khaali gap bhi nahi.
    note.innerHTML = (text ? escHtml(text) + ' ' : '') +
      '<span class="dash-tm-btns">' +
      '<button type="button" class="dash-end" ' +
      'id="dashTmRefresh">↻ Refresh</button> ' +
      '<button type="button" class="dash-end' +
      (dashTmView === 'mac' ? ' on' : '') + '" ' +
      'id="dashTmMacBtn">Mac Task Manager</button></span>';
    $('#dashTmRefresh').onclick = async () => {
      if (dashTmView === 'mac') { dashLoadTm(true); return; }
      await pollState();
      dashSig = ''; dashPaint();
    };
    $('#dashTmMacBtn').onclick = () => {
      dashTmView = 'mac';
      dashLoadTm(true);
      dashSig = ''; dashPaint();
    };
  }
  function dashPaintTm() {
    const title = $('#dashTmTitle');
    const bars = $('#dashTmBars');
    const procs = $('#dashTmProcs');
    const note = $('#dashTmNote');
    const stateEl = $('#dashTmState');
    // rn (27 Dec 2026): Task Manager left panel se hata
    // diya — card na ho to chupchaap wapas, error nahi
    // (missing element par girna hi v1.0.5 wala bug tha).
    if (!title || !bars || !procs || !note || !stateEl) return;
    const bar = (label, v) => {
      const ok = Number.isFinite(v) && v >= 0;
      return `<div><div class="dash-bar-l"><span>${label}` +
        `</span><b>${ok ? v + '%' : '—'}</b></div>` +
        `<div class="dash-track"><div class="dash-fill" ` +
        `style="width:${ok ? v : 0}%"></div></div></div>`;
    };
    const pct = (live, v) => live && v != null &&
      Number.isFinite(Number(v)) && Number(v) >= 0
      ? Math.min(100, Math.round(Number(v))) : -1;
    // Running apps sirf tab, jab device asal mein bheje.
    // Phone/PC app band karna Mac se supported nahi hai —
    // fake Quit button kabhi nahi (rn v4.33).
    const remoteProcs = (list) => {
      const apps = (Array.isArray(list) ? list : [])
        .filter((a) => a && a.name).slice(0, 15);
      procs.innerHTML = apps.map((a) =>
        `<div class="dash-proc"><div class="dash-proc-main">` +
        `<span class="dash-proc-nm">${escHtml(a.name)}</span>` +
        `<span class="dash-proc-v">` +
        `${a.cpu != null ? 'CPU ' + escHtml(a.cpu) : ''}` +
        `${a.cpu != null && a.ram != null ? ' · ' : ''}` +
        `${a.ram != null ? 'RAM ' + escHtml(a.ram) : ''}` +
        `</span></div></div>`).join('');
      return apps.length;
    };
    if (dashTmView !== 'mac' && dashDevice === 'pc') {
      const pc = (state && state.pc) || {};
      const live = !!(state && state.pcConnected);
      title.textContent = 'Windows Task Manager';
      stateEl.textContent = live ? '● Live' : '○ Offline';
      bars.innerHTML = bar('CPU', pct(live, pc.cpu)) +
        bar('GPU', pct(live, pc.gpu)) +
        bar('RAM', pct(live, pc.ram)) +
        bar('Disk', pct(live, pc.disk));
      const n = live
        ? remoteProcs(pc.processes || pc.runningApps) : 0;
      if (!live) procs.innerHTML = '';
      dashTmFooter(note, live
        ? (n ? 'Live from your Windows PC.'
          : 'Live from your Windows PC — running apps ' +
            'are not being sent yet, so none are shown.')
        : 'Windows PC is not connected — no live data, ' +
          'nothing stale or mock.');
      return;
    }
    // Phone connected na ho to Task Manager khaali/offline
    // bars na dikhaye — Mac ke asal live values dikhen
    // (rn, 27 Dec 2026). Phone connect hote hi Phone TM
    // wapas aa jata hai; Mac button se kabhi bhi Mac TM.
    if (dashTmView !== 'mac' && dashDevice === 'phone' &&
        !(state && state.connected)) {
      dashTmView = 'mac'; dashTmAutoMac = true;
      dashLoadTm();
    } else if (dashTmAutoMac && state && state.connected) {
      dashTmView = 'device'; dashTmAutoMac = false;
    }
    if (dashTmView !== 'mac') {
      const ph = (state && state.phone) || {};
      const live = !!(state && state.connected);
      const pcpu = pct(live, ph.cpu), pgpu = pct(live, ph.gpu),
        pram = pct(live, ph.ram), batt = pct(live, ph.battery);
      title.textContent = 'Phone Task Manager';
      stateEl.textContent = live ? '● Live' : '○ Offline';
      bars.innerHTML = bar('CPU', pcpu) + bar('GPU', pgpu) +
        bar('RAM', pram) + bar('Battery', batt);
      const n = live
        ? remoteProcs(ph.processes || ph.runningApps) : 0;
      if (!live) procs.innerHTML = '';
      dashTmFooter(note, !live
        ? 'Phone is not connected — no live data, ' +
          'nothing stale or mock.'
        : (pcpu >= 0 || pgpu >= 0 || pram >= 0
          ? 'Live from your phone — updates every 1-2 seconds.'
          : 'Phone CPU/GPU/RAM are not being sent yet, so ' +
            'they stay “—” (never mock). Battery is live.') +
          (n ? '' : ' Running apps are not being sent yet.'));
      return;
    }
    title.textContent = 'Mac Task Manager';
    stateEl.textContent = '● Live';
    const d = dashTmData || {};
    bars.innerHTML = bar('CPU', d.cpu) + bar('GPU', d.gpu) +
      bar('RAM', d.ram) + bar('Disk', d.disk);
    const apps = d.processes || [];
    procs.innerHTML = apps.length ? apps.map((a) =>
      `<div class="dash-proc"><div class="dash-proc-main">` +
      `<span class="dash-proc-nm">${escHtml(a.name)}</span>` +
      `<span class="dash-proc-v">` +
      `CPU ${escHtml(a.cpu)} · RAM ${escHtml(a.ram)}</span>` +
      `</div><span class="dash-proc-btns">` +
      `<button type="button" class="dash-end" ` +
      `data-dash-quit="${escHtml(a.name)}">Quit</button>` +
      `<button type="button" class="dash-end force" ` +
      `data-dash-force="${escHtml(a.name)}">Force Quit` +
      `</button></span></div>`).join('')
      : '<div class="dash-tm-note">Loading running apps…</div>';
    procs.querySelectorAll('[data-dash-quit]')
      .forEach((b) => { b.onclick = () =>
        dashQuitApp(b.dataset.dashQuit, false); });
    procs.querySelectorAll('[data-dash-force]')
      .forEach((b) => { b.onclick = () =>
        dashQuitApp(b.dataset.dashForce, true); });
    dashTmFooter(note, '');
  }

  // ---- v1.0.9 features: Find Phone / Phone Camera /
  // Universal Search / Notes / Screenshot / OCR ----
  const fmtBytes = (n) => {
    const v = Number(n);
    if (!Number.isFinite(v) || v < 0) return '';
    if (v >= 1e9) return (v / 1e9).toFixed(2) + ' GB';
    if (v >= 1e6) return (v / 1e6).toFixed(1) + ' MB';
    if (v >= 1e3) return Math.round(v / 1e3) + ' KB';
    return v + ' B';
  };
  const fmtBps = (bps) => {
    const v = Number(bps);
    if (!Number.isFinite(v) || v < 0) return '';
    if (v >= 1e6) return (v / 1e6).toFixed(1) + ' Mbps';
    if (v >= 1e3) return Math.round(v / 1e3) + ' Kbps';
    return Math.round(v) + ' bps';
  };
  async function dashFindPhone() {
    const ringing = !!(state && state.findPhone &&
      state.findPhone.ringing);
    try {
      const r = await post('/api/local/find-phone',
        { action: ringing ? 'stop' : 'ring' });
      dashToast(r.ok
        ? (r.message || (ringing
            ? 'Phone ringing stopped'
            : 'Ringing your phone'))
        : (r.error || 'Find Phone did not work'));
    } catch (e) { dashToast(e.message); }
    pollState();
  }
  // Phone Camera delete (rn, 27 Dec 2026 Mac).

  // Universal Search + result se Save to Mac/PC/Phone.
  // Scope (rn): teeno devices ki files (this computer +
  // connected phone + connected peer; offline device ka
  // saaf note, jhootha result nahi) AUR is desktop ki
  // app Settings. Type karte hi live search (debounce
  // 300ms), Enter zaroori nahi; purani query ka late
  // jawab nayi query ko overwrite nahi karega (seq).
  let dashSearchSeq = 0;
  let dashSearchTimer = null;
  function dashSearchStatus(m) {
    const el = $('#dashSearchStatus');
    if (el) el.textContent = m;
  }
  // Settings index: sirf asal UI options (index.html ke
  // wahi rows/toggles), nakli option nahi. Click par
  // Settings/Browser Settings khule, option tak scroll
  // + highlight ho.
  function dashSettingsIndex() {
    const peer = dashPeerName();
    const S = (label, target, keywords, expand) =>
      ({ label, target, keywords, expand,
         kind: 'settings', sub: 'Settings' });
    const B = (label, target, keywords) =>
      ({ label, target, keywords,
         kind: 'browser', sub: 'Browser Settings' });
    return [
      S('Dark mode', '#setThemeToggle',
        'dark light theme appearance settings'),
      S('Connected Devices', '#setConnDevicesSummary',
        'connected devices phone pc mac settings'),
      S('Add Device', '#setAddDeviceRow',
        'add device connect phone computer wifi hotspot ' +
        'pair settings', '#setAddDeviceDetail'),
      S('Show Phone', '#setShowPhoneToggle',
        'show phone left panel settings'),
      S('Show ' + peer, '#setShowPcToggle',
        'show pc mac windows left panel settings'),
      S('File Transfer', '#setFileTransferRow',
        'file transfer access permission folder settings'),
      S('Auto Clipboard Sync', '#setClipToggle',
        'auto clipboard sync copy paste settings'),
      S('Notifications', '#setNotifToggle',
        'notifications history settings'),
      S('Voice Wake', '#setVoiceWakeRow',
        'voice wake phrase hey desk mic listening ' +
        'voice control'),
      S('Desktop Widget', '#setWidgetToggle',
        'desktop widget wallpaper settings'),
      S('Shelf', '#setShelfToggle',
        'shelf drag files settings'),
      S('Privacy & Security', '#setPrivacyRow',
        'privacy security unlock password keychain ' +
        'encryption settings', '#setPrivacyDetail'),
      S('Open MyDesk Plus shortcut', '#openShortcutBtn',
        'open shortcut keyboard hotkey settings'),
      S('Storage', '#setStorageRow',
        'storage cache space settings',
        '#setStorageDetail'),
      S('Clean Cache', '#setCleanCacheBtn',
        'clean cache storage settings',
        '#setStorageDetail'),
      S('About', '#setAboutRow',
        'about version settings', '#setAboutDetail'),
      S('Check and Install Updates', '#openActionsBtn',
        'check install updates update version settings',
        '#setAboutDetail'),
      S('Previous Version', '#previousVersionBtn',
        'previous version rollback update settings',
        '#setAboutDetail'),
      B('Search engine', '#browserSettingsEngine',
        'browser search engine google settings'),
      B('Browser mode', '#browserModeSelect',
        'browser mode follow app settings'),
      B('Bookmark bar', '#browserBookmarkBarToggle',
        'browser bookmark bar settings'),
      B('Downloads folder', '#browserDownloadFolder',
        'browser downloads folder settings'),
      B('History', '#browserClearHistoryBtn',
        'browser history clear settings'),
      B('Ad block', '[data-plugin-key="browserAdBlock"]',
        'browser ad block plugin settings'),
      B('Password manager',
        '[data-plugin-key="pluginPasswordManager"]',
        'browser password manager plugin settings'),
      B('Dark mode (pages)',
        '[data-plugin-key="pluginDarkMode"]',
        'browser dark mode pages plugin settings'),
      B('Video download',
        '[data-plugin-key="pluginVideoDownload"]',
        'browser video download plugin settings'),
      B('Screenshot',
        '[data-plugin-key="pluginScreenshot"]',
        'browser screenshot plugin settings'),
      B('Translate',
        '[data-plugin-key="pluginTranslate"]',
        'browser translate plugin settings'),
      B('PDF', '[data-plugin-key="pluginPdf"]',
        'browser pdf plugin settings'),
      B('Extensions', '#extensionFileBtn',
        'browser extensions plugin settings'),
      B('AI Chat — DeepSeek', '#deepseekExtToggle',
        'ai chat deepseek extension browser settings'),
    ];
  }
  function dashSettingsMatches(query) {
    const words = query.toLowerCase().split(/\s+/)
      .filter(Boolean);
    if (!words.length) return [];
    return dashSettingsIndex()
      .filter((e) => {
        const hay = (e.label + ' ' + e.keywords)
          .toLowerCase();
        return words.every((w) => hay.includes(w));
      })
      .slice(0, 8);
  }
  function dashOpenSettingResult(entry) {
    if (entry.kind === 'browser') {
      showPage('browser');
      const panel = $('#browserSettingsPanel');
      if (panel) panel.classList.remove('hidden');
      if (typeof paintBrowserSettings === 'function')
        paintBrowserSettings();
    } else {
      showPage('settings');
      if (entry.expand)
        $(entry.expand)?.classList.remove('hidden');
    }
    setTimeout(() => {
      const el = document.querySelector(entry.target);
      if (!el) return;
      const row = el.closest(
        '.dash-srow,.setrow,.browser-settings-row') || el;
      row.scrollIntoView({ block: 'center',
        behavior: 'smooth' });
      row.classList.add('search-highlight');
      setTimeout(() =>
        row.classList.remove('search-highlight'), 2400);
    }, 80);
  }
  function dashPaintSettingsResults(query) {
    const list = $('#dashSearchResults');
    if (!list) return 0;
    let box = $('#dashSearchSettings');
    if (!box) {
      box = document.createElement('div');
      box.id = 'dashSearchSettings';
      // rn: Settings results hamesha files ke neeche.
      list.appendChild(box);
    }
    const matches = dashSettingsMatches(query);
    box.innerHTML = '';
    if (!matches.length) return 0;
    const head = document.createElement('div');
    head.className = 'dash-search-device';
    head.textContent = 'Settings on this computer';
    box.appendChild(head);
    for (const entry of matches) {
      const row = document.createElement('div');
      row.className = 'dash-srow dash-search-result';
      row.setAttribute('role', 'button');
      row.tabIndex = 0;
      row.innerHTML = '<span style="font-size:16px">⚙️' +
        '</span><div style="min-width:0"><div>' +
        escHtml(entry.label) + '</div><div class="mt">' +
        escHtml(entry.sub) + '</div></div>';
      row.onclick = () => dashOpenSettingResult(entry);
      row.onkeydown = (e) => {
        if (e.key === 'Enter' || e.key === ' ') {
          e.preventDefault();
          dashOpenSettingResult(entry);
        }
      };
      box.appendChild(row);
    }
    return matches.length;
  }
  // Main Universal Search bar upar wali line me naam +
  // E2E pill ke bagal hai (rn); duplicate search nahi.
  function dashOpenSearch() {
    if (currentPage !== 'home') showPage('home');
    dashShowTab('files');
    $('#dashSearchOverlay').classList.remove('hidden');
  }
  async function dashRunSearch() {
    const query =
      ($('#titlebarSearchInput')?.value || '').trim();
    const seq = ++dashSearchSeq;
    if (!query) {
      // Khaali text: results saaf, purana jawab bhi
      // seq badhne se overwrite nahi karega.
      const list = $('#dashSearchResults');
      if (list) list.innerHTML = '';
      dashSearchStatus('Type a file name or a setting ' +
        'in the search bar at the top — results ' +
        'appear as you type.');
      return;
    }
    dashOpenSearch();
    // Settings results turant (local), files live aayenge.
    const list = $('#dashSearchResults');
    if (list) list.innerHTML = '';
    const settingCount = dashPaintSettingsResults(query);
    dashSearchStatus('Searching this computer, phone ' +
      'and the other computer…');
    try {
      const r = await post('/api/local/universal-search',
        { query });
      if (seq !== dashSearchSeq) return;
      if (!r.ok) {
        dashSearchStatus(r.error || 'Search did not work.');
        return;
      }
      dashPaintSearch(r, settingCount);
    } catch (e) {
      if (seq !== dashSearchSeq) return;
      dashSearchStatus(e.message);
    }
  }
  function dashPaintSearch(r, settingCount) {
    const list = $('#dashSearchResults');
    const total = (r.devices || []).reduce(
      (n, d) => n + (d.results || []).length, 0);
    const offline = (r.devices || [])
      .filter((d) => !d.connected)
      .map((d) => d.device);
    const offlineNote = offline.length
      ? offline.join(' and ') +
        ' offline — its files were not searched. '
      : '';
    dashSearchStatus(
      (total || settingCount
        ? (total + (settingCount || 0)) +
          ' result(s). Tap a file for Send options, ' +
          'or tap a setting to open it. '
        : 'No file or setting found. ') +
      offlineNote + (r.limitNote || ''));
    // Settings section upar rahe, file results uske
    // neeche naye box me (purane file results saaf).
    let filesBox = $('#dashSearchFiles');
    if (!filesBox) {
      filesBox = document.createElement('div');
      filesBox.id = 'dashSearchFiles';
      list.appendChild(filesBox);
    }
    filesBox.innerHTML = '';
    const settingsBox = $('#dashSearchSettings');
    if (settingsBox && settingsBox.parentElement === list)
      list.appendChild(settingsBox);
    const list2 = filesBox;
    for (const dev of r.devices || []) {
      const head = document.createElement('div');
      head.className = 'dash-search-device';
      head.textContent = dev.device +
        (dev.connected ? '' : ' — not connected');
      list2.appendChild(head);
      if (dev.error) {
        const err = document.createElement('div');
        err.className = 'dash-srow';
        err.innerHTML = '<div><div class="mt">' +
          escHtml(dev.error) + '</div></div>';
        list2.appendChild(err);
      }
      if (dev.searched && !(dev.results || []).length &&
          !dev.error) {
        const none = document.createElement('div');
        none.className = 'dash-srow';
        none.innerHTML = '<div><div class="mt">' +
          'No match here.</div></div>';
        list2.appendChild(none);
      }
      for (const f of dev.results || []) {
        const row = document.createElement('div');
        row.className = 'dash-srow dash-search-result';
        row.setAttribute('role', 'button');
        row.tabIndex = 0;
        row.innerHTML = '<span style="font-size:16px">' +
          (f.dir ? '📁' : '📄') + '</span><div ' +
          'style="min-width:0"><div>' + escHtml(f.name) +
          '</div><div class="mt">' +
          escHtml(dev.device) + ' · ' +
          escHtml(f.folder || '') +
          (f.size ? ' · ' + fmtBytes(f.size) : '') +
          '</div></div>';
        // Ek tap par file ke side me Send button(s)
        // (rn, sabse naya): sirf CONNECTED destination
        // ka button dikhega — Mac par Send to Windows
        // PC / Send to Phone, Windows par Send to Mac /
        // Send to Phone. Dono connected = do button, ek
        // = ek, koi na ho = koi Send button nahi (sirf
        // chhota note). Disconnected ka disabled/offline
        // button bhi nahi. Source device ka button
        // nahi. Setting result par ye nahi aata.
        const actions = document.createElement('div');
        actions.className = 'dash-search-actions hidden';
        row.onclick = () => {
          const open = !actions.classList
            .contains('hidden');
          list2.querySelectorAll('.dash-search-actions')
            .forEach((a) => a.classList.add('hidden'));
          if (!open) actions.classList.remove('hidden');
        };
        const targets = [
          ['peer', 'Send to ' + dashPeerName(),
            !!(state && state.pcConnected),
            dashIsWindows() ? '💻' : '🖥️'],
          ['phone', 'Send to Phone',
            !!(state && state.connected), '📱'],
          ['local', 'Send to ' +
            (dashIsWindows() ? 'This PC' : 'This Mac'), true,
            dashIsWindows() ? '🖥️' : '💻'],
        ].filter(([kind, , connected]) =>
          connected && kind !== dev.kind);
        if (!targets.length) {
          const span = document.createElement('span');
          span.className = 'mt';
          span.textContent = 'No other device connected ' +
            'to send to.';
          actions.appendChild(span);
        }
        // Find (rn): Send button(s) ke bagal hamesha —
        // jis device par file hai usi par uski asli
        // jagah/folder khule, highlight ke saath.
        // Success tabhi jab woh device confirm kare.
        const findBtn = document.createElement('button');
        findBtn.type = 'button';
        findBtn.className = 'dash-end dash-icon-btn';
        findBtn.innerHTML = '🔍';
        findBtn.setAttribute('aria-label', 'Find');
        findBtn.title = 'Show this file on ' + dev.device;
        findBtn.onclick = async (ev) => {
          ev.stopPropagation();
          findBtn.disabled = true;
          dashSearchStatus('Showing ' + f.name +
            ' on ' + dev.device + '…');
          try {
            const res = await post(
              '/api/local/universal-search/find', {
                source: dev.kind,
                name: f.name, path: f.path,
                dir: !!f.dir,
              });
            dashSearchStatus(res.ok
              ? (res.message || 'Shown ✓')
              : (res.error || 'Find did not work.'));
            dashToast(res.ok
              ? (res.message || 'Shown ✓')
              : (res.error || 'Find did not work.'));
          } catch (e) {
            dashSearchStatus(e.message);
            dashToast(e.message);
          } finally {
            findBtn.disabled = false;
          }
        };
        actions.appendChild(findBtn);
        for (const [kind, label, , symbol] of targets) {
          const b = document.createElement('button');
          b.type = 'button';
          b.className = 'dash-end dash-icon-btn';
          b.textContent = symbol;
          b.setAttribute('aria-label', label);
          b.title = label;
          b.onclick = async (ev) => {
            ev.stopPropagation();
            actions.querySelectorAll('button')
              .forEach((x) => { x.disabled = true; });
            dashSearchStatus('Copying ' + f.name +
              ' — ' + label + '…');
            try {
              const res = await post(
                '/api/local/universal-search/save', {
                  source: dev.kind, target: kind,
                  name: f.name, path: f.path,
                  dir: !!f.dir,
                });
              dashSearchStatus(res.ok
                ? (res.message || 'Saved ✓')
                : (res.error || 'Copy did not work.'));
              dashToast(res.ok
                ? (res.message || 'Saved ✓')
                : (res.error || 'Copy did not work.'));
            } catch (e) {
              dashSearchStatus(e.message);
            } finally {
              actions.querySelectorAll('button')
                .forEach((x) => { x.disabled = false; });
            }
          };
          actions.appendChild(b);
        }
        row.appendChild(actions);
        list2.appendChild(row);
      }
    }
  }
  $('#titlebarSearchInput')
    ?.addEventListener('keydown', (e) => {
      if (e.key === 'Enter') {
        clearTimeout(dashSearchTimer);
        dashRunSearch();
      }
    });
  // Live search: type karte hi, debounce 300ms.
  $('#titlebarSearchInput')
    ?.addEventListener('input', () => {
      clearTimeout(dashSearchTimer);
      dashSearchTimer = setTimeout(dashRunSearch, 300);
    });

  // Notes sync section.
  let dashNoteId = '';
  function dashNotesStatus(m) {
    const el = $('#dashNotesStatus');
    if (el) el.textContent = m;
  }
  function dashPaintNotes(notes) {
    const list = $('#dashNotesList');
    if (!list) return;
    list.innerHTML = '';
    if (!notes || !notes.length) {
      list.innerHTML = '<div class="dash-srow"><div>' +
        '<div>No notes yet</div><div class="mt">Write ' +
        'below and Save — it will sync on local Wi-Fi.' +
        '</div></div></div>';
      return;
    }
    for (const n of notes) {
      const row = document.createElement('div');
      row.className = 'dash-srow dash-note-row';
      row.innerHTML = '<span style="font-size:16px">📝' +
        '</span><div style="min-width:0"><div>' +
        escHtml(n.title || 'Untitled note') +
        '</div><div class="mt">' +
        escHtml(String(n.text || '').slice(0, 90)) +
        '</div></div>';
      row.onclick = () => {
        dashNoteId = n.id;
        $('#dashNoteTitle').value = n.title || '';
        $('#dashNoteText').value = n.text || '';
        dashNotesStatus('Note open — edit and Save, ' +
          'or Delete.');
      };
      list.appendChild(row);
    }
  }
  async function dashLoadNotes(sync) {
    try {
      const r = sync
        ? await post('/api/local/notes', { action: 'sync' })
        : await (await fetch('/api/local/notes')).json();
      dashPaintNotes(r.notes || []);
      if (sync && r.phone && r.peer)
        dashNotesStatus(r.phone.message + '\n' +
          r.peer.message);
      return r;
    } catch (e) {
      dashNotesStatus(e.message);
      return null;
    }
  }
  function dashOpenNotes() {
    $('#dashNotesOverlay').classList.remove('hidden');
    dashNotesStatus('Loading notes…');
    dashLoadNotes(true);
  }
  $('#dashNotesSyncBtn').onclick = () => {
    dashNotesStatus('Syncing notes on local Wi-Fi…');
    dashLoadNotes(true);
  };
  $('#dashNoteNewBtn').onclick = () => {
    dashNoteId = '';
    $('#dashNoteTitle').value = '';
    $('#dashNoteText').value = '';
    $('#dashNoteTitle').focus();
    dashNotesStatus('New note — write and Save.');
  };
  $('#dashNoteSaveBtn').onclick = async () => {
    const title = $('#dashNoteTitle').value.trim();
    const text = $('#dashNoteText').value;
    if (!title && !text.trim()) {
      dashNotesStatus('Write something in the note first.');
      return;
    }
    dashNotesStatus('Saving note…');
    try {
      const r = await post('/api/local/notes', {
        action: 'save',
        note: { id: dashNoteId, title, text },
      });
      if (!r.ok) {
        dashNotesStatus(r.error || 'Note could not save.');
        return;
      }
      dashPaintNotes(r.notes || []);
      const sync = r.sync || {};
      dashNotesStatus((r.message || 'Note saved.') +
        (sync.phone ? '\n' + sync.phone.message : '') +
        (sync.peer ? '\n' + sync.peer.message : ''));
      dashToast('Note saved ✓');
    } catch (e) { dashNotesStatus(e.message); }
  };
  $('#dashNoteDeleteBtn').onclick = async () => {
    if (!dashNoteId) {
      dashNotesStatus('Open a note first, then Delete.');
      return;
    }
    if (!window.confirm('Delete this note on all ' +
        'synced devices?')) return;
    try {
      const r = await post('/api/local/notes', {
        action: 'delete',
        note: { id: dashNoteId,
          title: $('#dashNoteTitle').value,
          text: $('#dashNoteText').value },
      });
      dashNoteId = '';
      $('#dashNoteTitle').value = '';
      $('#dashNoteText').value = '';
      dashPaintNotes(r.notes || []);
      dashNotesStatus(r.message || 'Note deleted.');
    } catch (e) { dashNotesStatus(e.message); }
  };

  // Screenshot option delete (rn, 27 Dec 2026 Mac).

  // OCR: photo -> text; Copy par note automatic save.
  let dashOcrFile = null;
  function dashOcrStatus(m) {
    const el = $('#dashOcrStatus');
    if (el) el.textContent = m;
  }
  function dashOpenOcr() {
    $('#dashOcrOverlay').classList.remove('hidden');
  }
  $('#dashOcrPickBtn').onclick = () =>
    $('#dashOcrFile').click();
  $('#dashOcrFile').onchange = () => {
    const file = $('#dashOcrFile').files &&
      $('#dashOcrFile').files[0];
    dashOcrFile = file || null;
    $('#dashOcrRunBtn').disabled = !file;
    if (file) {
      const img = $('#dashOcrImg');
      img.src = URL.createObjectURL(file);
      img.classList.remove('hidden');
      dashOcrStatus(file.name +
        ' — tap Extract Text.');
    }
  };
  $('#dashOcrRunBtn').onclick = async () => {
    if (!dashOcrFile) return;
    $('#dashOcrRunBtn').disabled = true;
    dashOcrStatus('Reading text from photo…');
    try {
      const r = await fetch('/api/local/ocr', {
        method: 'POST',
        headers: { 'X-File-Name':
          encodeURIComponent(dashOcrFile.name) },
        body: dashOcrFile,
      });
      const d = await r.json().catch(() => ({}));
      if (!d.ok) {
        dashOcrStatus(d.error || 'OCR did not work.');
        return;
      }
      const box = $('#dashOcrText');
      box.value = d.text || '';
      box.classList.remove('hidden');
      $('#dashOcrCopyBtn').classList.remove('hidden');
      dashOcrStatus(d.message ||
        'Text read ✓ — Copy will also save it as a note.');
    } catch (e) {
      dashOcrStatus(e.message);
    } finally {
      $('#dashOcrRunBtn').disabled = false;
    }
  };
  $('#dashOcrCopyBtn').onclick = async () => {
    const text = $('#dashOcrText').value;
    if (!text.trim()) return;
    let copied = false;
    try {
      await navigator.clipboard.writeText(text);
      copied = true;
    } catch { copied = false; }
    // Copy par note me automatic save (notes sync se
    // teeno device par jayega).
    try {
      const title = 'OCR — ' +
        new Date().toLocaleString();
      const r = await post('/api/local/notes', {
        action: 'save',
        note: { id: '', title, text },
      });
      dashOcrStatus((copied
        ? 'Text copied ✓ and saved as a note ✓'
        : 'Copy was blocked here, but the text is ' +
          'saved as a note ✓') +
        (r.sync && r.sync.phone
          ? '\n' + r.sync.phone.message : '') +
        (r.sync && r.sync.peer
          ? '\n' + r.sync.peer.message : ''));
      dashToast('OCR text saved as note ✓');
    } catch (e) {
      dashOcrStatus((copied ? 'Text copied ✓. ' : '') +
        'Note could not be saved: ' + e.message);
    }
  };

  // QR banana + scan. Link ek tap par MyDesk Browser me
  // khulega (openPage), bahar ke browser me nahi.
  let dashQrStream = null;
  let dashQrScanTimer = null;
  let dashQrResultText = '';
  let dashQrSvg = '';
  function dashQrStatus(m) {
    const el = $('#dashQrStatus');
    if (el) el.textContent = m;
  }
  function dashOpenQr() {
    $('#dashQrOverlay').classList.remove('hidden');
  }
  function dashQrStopCamera() {
    if (dashQrScanTimer) {
      clearInterval(dashQrScanTimer);
      dashQrScanTimer = null;
    }
    if (dashQrStream) {
      dashQrStream.getTracks().forEach((t) => t.stop());
      dashQrStream = null;
    }
    $('#dashQrVideo').classList.add('hidden');
    $('#dashQrCamCloseBtn')?.classList.add('hidden');
    $('#dashQrCameraBtn').textContent = 'Scan with Camera';
  }
  $('#dashQrClose').onclick = () => {
    dashQrStopCamera();
    $('#dashQrOverlay').classList.add('hidden');
  };
  $('#dashQrMakeBtn').onclick = async () => {
    const text = $('#dashQrText').value.trim();
    if (!text) {
      dashQrStatus('Type text or a link first.');
      return;
    }
    dashQrStatus('Making QR code…');
    try {
      const r = await post('/api/local/qr/generate',
        { text });
      if (!r.ok) {
        dashQrStatus(r.error || 'QR could not be made.');
        return;
      }
      dashQrSvg = r.svg;
      const box = $('#dashQrBox');
      box.innerHTML = r.svg;
      box.classList.remove('hidden');
      $('#dashQrDownloadBtn').classList.remove('hidden');
      dashQrStatus('QR code ready ✓');
    } catch (e) { dashQrStatus(e.message); }
  };
  $('#dashQrDownloadBtn').onclick = () => {
    if (!dashQrSvg) return;
    const url = URL.createObjectURL(new Blob(
      [dashQrSvg], { type: 'image/svg+xml' }));
    const a = document.createElement('a');
    a.href = url;
    a.download = 'MyDesk-QR.svg';
    a.click();
    setTimeout(() => URL.revokeObjectURL(url), 4000);
  };
  function dashQrShowResult(d) {
    dashQrResultText = d.text || '';
    $('#dashQrResult').classList.remove('hidden');
    $('#dashQrResultText').textContent = dashQrResultText;
    $('#dashQrOpenBtn').classList.toggle('hidden',
      !d.isLink);
    dashQrStatus(d.isLink
      ? 'Link found ✓ — tap Open in MyDesk Browser.'
      : 'QR text found ✓');
  }
  async function dashQrScanBlob(blob) {
    const r = await fetch('/api/local/qr/scan', {
      method: 'POST', body: blob,
    });
    return r.json().catch(() => ({}));
  }
  $('#dashQrImageBtn').onclick = () =>
    $('#dashQrFile').click();
  $('#dashQrFile').onchange = async () => {
    const file = $('#dashQrFile').files &&
      $('#dashQrFile').files[0];
    $('#dashQrFile').value = '';
    if (!file) return;
    dashQrStatus('Scanning QR from image…');
    try {
      const d = await dashQrScanBlob(file);
      if (d.ok) dashQrShowResult(d);
      else dashQrStatus(d.error || 'No QR code found.');
    } catch (e) { dashQrStatus(e.message); }
  };
  $('#dashQrCameraBtn').onclick = async () => {
    if (dashQrStream) {
      dashQrStopCamera();
      dashQrStatus('Camera stopped.');
      return;
    }
    if (!navigator.mediaDevices ||
        !navigator.mediaDevices.getUserMedia) {
      dashQrStatus('Camera is not available in this ' +
        'window — use Scan from Image instead.');
      return;
    }
    try {
      dashQrStream = await navigator.mediaDevices
        .getUserMedia({ video: { facingMode: 'environment' },
          audio: false });
    } catch (e) {
      dashQrStatus('Camera could not open: ' + e.message +
        ' — allow camera for MyDesk Plus in system ' +
        'settings, or use Scan from Image.');
      return;
    }
    const video = $('#dashQrVideo');
    video.srcObject = dashQrStream;
    video.classList.remove('hidden');
    $('#dashQrCamCloseBtn')?.classList.remove('hidden');
    $('#dashQrCameraBtn').textContent = 'Stop Camera';
    dashQrStatus('Point the camera at a QR code…');
    let busy = false;
    dashQrScanTimer = setInterval(async () => {
      if (busy || !dashQrStream ||
          !video.videoWidth) return;
      busy = true;
      try {
        const canvas = document.createElement('canvas');
        canvas.width = video.videoWidth;
        canvas.height = video.videoHeight;
        canvas.getContext('2d').drawImage(video, 0, 0);
        const blob = await new Promise((resolve) =>
          canvas.toBlob(resolve, 'image/jpeg', 0.9));
        if (blob) {
          const d = await dashQrScanBlob(blob);
          if (d.ok) {
            dashQrStopCamera();
            dashQrShowResult(d);
          }
        }
      } catch { /* agla frame try hoga */ }
      busy = false;
    }, 900);
  };
  const qrCamClose = $('#dashQrCamCloseBtn');
  if (qrCamClose) qrCamClose.onclick = () => {
    dashQrStopCamera();
    dashQrStatus('Camera closed.');
  };
  $('#dashQrOpenBtn').onclick = () => {
    if (!/^https?:\/\//i.test(dashQrResultText)) return;
    dashQrStopCamera();
    $('#dashQrOverlay').classList.add('hidden');
    // MyDesk Browser ke andar hi khulega, bahar nahi.
    showPage('browser');
    openPage(dashQrResultText, { newTab: true });
  };
  $('#dashQrCopyBtn').onclick = async () => {
    try {
      await navigator.clipboard.writeText(dashQrResultText);
      dashQrStatus('Copied ✓');
    } catch {
      dashQrStatus('Copy was blocked here — select the ' +
        'text above and copy it.');
    }
  };

  // ---- category info sheet: Presentation Remote /
  // Hotspot Data / Do Not Disturb. Ye phone se chalte
  // hain; desktop par asal halat + saaf raasta dikhe,
  // jhootha on/off control nahi. ----
  function dashInfo(title, body, statusText) {
    $('#dashInfoTitle').textContent = title;
    $('#dashInfoBody').textContent = body;
    $('#dashInfoStatus').textContent = statusText || '';
    $('#dashInfoOverlay').classList.remove('hidden');
  }
  function dashOpenHotspotUnused() {
    const hs = (state && state.hotspot) || {};
    const used = hs.dataUsedBytes != null
      ? fmtBytes(hs.dataUsedBytes) : '';
    const down = hs.downBps != null
      ? fmtBps(hs.downBps) : '';
    const up = hs.upBps != null ? fmtBps(hs.upBps) : '';
    const live = !!(state && state.connected &&
      hs.hasData && (used || down || up));
    dashInfo('📶 Hotspot Data',
      'Data used through your phone hotspot and the ' +
      'live speed, as reported by the phone. The same ' +
      'line also shows under the phone card on the left.',
      live ? 'Hotspot' + (hs.on === false ? ' (off)' : '') +
          (used ? ' · ' + used + ' used' : '') +
          (down || up ? ' · ↓' + (down || '—') +
            ' ↑' + (up || '—') : '')
        : (hs.note || 'No hotspot data yet — connect ' +
          'the phone and turn its hotspot on; only real ' +
          'numbers from the phone are shown.'));
  }
  function dashOpenDnd() {
    const raw = state && (state.dnd ??
      (state.phone && (state.phone.dnd ??
        state.phone.doNotDisturb)));
    dashInfo('🔕 Do Not Disturb',
      'Do Not Disturb is set on the phone and syncs to ' +
      'your devices. Turn it on or off in MyDesk Plus ' +
      'on the phone (Settings > Do Not Disturb); this ' +
      'computer follows the phone.',
      typeof raw === 'boolean'
        ? 'Phone Do Not Disturb is ' +
          (raw ? 'ON' : 'OFF') + ' now.'
        : 'No Do Not Disturb state received from the ' +
          'phone yet — connect the phone, then set it ' +
          'there.');
  }
  // AI Chat tile: Browser khule, phir wahi AI Chat
  // button chale (full-screen gate ka saaf message
  // Browser me dikhega). Feature ek hi hai.
  const AI_PROVIDERS = {
    claude: ['Claude', 'https://claude.ai/'],
    chatgpt: ['ChatGPT', 'https://chatgpt.com/'],
    flow: ['Google Flow',
      'https://labs.google/fx/tools/flow'],
    deepseek: ['DeepSeek', 'https://chat.deepseek.com/'],
  };
  function dashOpenAiChat() {
    // rn: AI Chat isi window me — Claude / ChatGPT /
    // Google Flow / DeepSeek, ek baar sign in, model
    // usi AI ke andar choose hoga. Session Browser
    // webview me save rehta hai (sign in bana rahe).
    $('#dashAiOverlay')?.classList.remove('hidden');
    document.querySelectorAll('[data-ai-provider]')
      .forEach((b) => {
        b.onclick = () => {
          const p = AI_PROVIDERS[b.dataset.aiProvider];
          if (!p) return;
          $('#dashAiOverlay')?.classList.add('hidden');
          if (currentPage !== 'browser' &&
              typeof showPage === 'function')
            showPage('browser');
          const addr = $('#addr');
          if (addr) addr.value = p[1];
          openPage(p[1], { newTab: true });
          dashToast(p[0] + ' opening here — sign in ' +
            'once, choose the model inside ' + p[0] + '.');
        };
      });
  }

  // ---- controls grid: har feature sirf ek category me.
  // Dashboard tab par selected device ke saare shortcuts
  // (Browser tile duplicate nahi — woh upar tab hai);
  // category tab usi grid ko filter karta hai. ----
  function dashControls() {
    // Sab category me common entry: AI + Tools ke
    // PDF/Image + Devices ke phone-wale feature.
    const common = [
      { cat: 'tools', i: '🌐', l: 'Browser',
        fn: () => window.__mydeskOpenBrowser?.() },
      { cat: 'tools', i: '🤖', l: 'AI Chat',
        fn: dashOpenAiChat },
      { cat: 'tools', i: '🎙️', l: 'Voice Control',
        fn: () => $('#voiceCmdBtn')?.click() },
      { cat: 'tools', i: '📄', l: 'PDF Tool',
        fn: () => dashOpenTool('pdf') },
      { cat: 'tools', i: '🖼️', l: 'Image Tool',
        fn: () => dashOpenTool('img') },
      { cat: 'tools', i: '🔕', l: 'Do Not Disturb',
        fn: dashOpenDnd },
    ];
    const social = socialShortcutControls()
      .map((c) => ({ ...c, cat: 'social' }));
    if (dashDevice === 'pc') {
      // Extend PC nahi (rn). PC connected nahi — sab
      // honest offline, click par saaf message.
      // Lock/Unlock ek hi toggle; Sleep gaya (rn).
      // rn (27 Dec 2026): PC select par Dashboard
      // Shortcuts sirf ye chaar. Baaki cheezein apne
      // category tab me (Tools/Social/Files/AI/Devices).
      const pcDash = [
        ['📁', 'Send Files'],
        ['🔒', 'Lock ' + dashPeerShort()],
        ['⏻', 'Shutdown'],
        ['🔄', 'Restart'],
      ].map(([i, l]) =>
        ({ i, l, cat: 'dashboard', dis: true,
           fn: pcOffline }));
      const pcList = [...pcDash,
        { i: '🔊', l: 'Volume', cat: 'tools',
          dis: true, fn: pcOffline },
        { i: '🔇', l: 'Mute', cat: 'tools',
          dis: true, fn: pcOffline },
      ];
      // Shelf is machine ka apna hai (rn, 1.0.9): peer
      // connected ho ya na ho chale; Settings se off
      // ho to shortcut hi hide.
      if (!(settings && settings.shelfOn === false))
        pcList.push({ cat: 'tools', i: '🗂️', l: 'Shelf',
          fn: () => dashAction('shelf') });
      pcList.push(...social);
      // Search/Notes/OCR/QR is machine par hamesha;
      // Find Phone + Phone Camera sirf phone connected
      // par; Screenshot sirf koi device connected ho.
      pcList.push(
        { cat: 'tools', i: '📝', l: 'Notes',
          fn: dashOpenNotes },
        { cat: 'tools', i: '🔤', l: 'OCR',
          fn: dashOpenOcr },
        { cat: 'tools', i: '⬛', l: 'QR Code',
          fn: dashOpenQr },
      );
      if (state && state.connected)
        pcList.push(
          { cat: 'tools', i: '🔔',
            l: state.findPhone && state.findPhone.ringing
              ? 'Stop Ringing' : 'Find Phone',
            fn: dashFindPhone });
      // rn: Phone Camera + Screenshot delete (Mac).
      // Dashboard (dashCat khaali) = sirf selected
      // device ke options; category tab = sirf usi
      // category ke, device options wahan nahi.
      return [...pcList, ...common].filter((c) =>
        dashCat ? c.cat === dashCat
                : c.cat === 'dashboard');
    }
    const off = !(state && state.connected);
    const phoneList = [
      { cat: 'dashboard', i: '📁', l: 'Send Files',
        dis: off, fn: dashSendFiles },
      { cat: 'dashboard', i: '📷', l: 'Camera',
        dis: off, fn: dashCamera },
      { cat: 'dashboard', i: '📞', l: 'Recent Call',
        dis: off, fn: () => {
          if (needPhone()) return;
          setDialMode('dial');
          dashRequestPhoneContacts();
          dashPaintFavContacts(true);
        } },
      { cat: 'dashboard', i: '📋', l: 'Clipboard',
        dis: off, fn: dashOpenClipboard },
      { cat: 'dashboard', i: '🔔', l: 'Notifications',
        dis: off, fn: dashOpenNotifications },
      // Phone Screen entry gaya (rn); Desktop Mode /
      // second monitor isse alag, band nahi hue.
      { cat: 'dashboard', i: '📁', l: 'Phone Storage',
        dis: off, fn: () => {
          if (needPhone()) return;
          closePhonePanels(); openStorage(''); } },
      { cat: 'tools', i: '🖥️', l: 'Desktop Mode',
        fn: dashOpenDesktopMode },
      { cat: 'dashboard', i: '🖥️', l: 'Second Monitor',
        dis: off,
        fn: () => dashAction('second-monitor') },
      // Shelf: phone connected ho ya na ho khule;
      // Settings se off ho to shortcut hide.
      ...(!(settings && settings.shelfOn === false)
        ? [{ cat: 'tools', i: '🗂️', l: 'Shelf',
            fn: () => dashAction('shelf') }]
        : []),
      ...social,
      // Find Phone sirf connected par dikhe (rn);
      // ringing par wahi Stop Ringing.
      ...(!off ? [{ cat: 'tools', i: '🔔',
          l: state.findPhone && state.findPhone.ringing
            ? 'Stop Ringing' : 'Find Phone',
          fn: dashFindPhone }] : []),
      { cat: 'tools', i: '📝', l: 'Notes',
        fn: dashOpenNotes },
      { cat: 'tools', i: '🔤', l: 'OCR',
        fn: dashOpenOcr },
      { cat: 'tools', i: '⬛', l: 'QR Code',
        fn: dashOpenQr },
      // Lock Phone gaya (rn).
    ];
    // rn: Dashboard = sirf phone ke 7 options;
    // category tab = sirf usi category ke options,
    // phone/PC options Browser/other tab par nahi.
    return [...phoneList, ...common].filter((c) =>
      dashCat ? c.cat === dashCat
              : c.cat === 'dashboard');
  }


  // ======================================================
  // v1.0.9 (rn): right section = shortcut window area.
  // Jo shortcut click ho uski window yahin khule; koi
  // bottom sheet/overlay top bar ko dim nahi karega.
  // Ek samay ek hi window; band karne par home state.
  // ======================================================
  const dashWindowIds = ['dashNotifOverlay',
    'dashClipOverlay', 'dashCamOverlay',
    'dashSearchOverlay', 'dashAiOverlay',
    'dashNotesOverlay', 'dashOcrOverlay',
    'dashQrOverlay',
    'dashInfoOverlay',
    'dashDesktopOverlay', 'dashCallOverlay',
    'storageModal', 'mediaSection', 'notifCard',
    'page-browser', 'page-settings'];
  const dashWindowVisible = (id) => {
    const el = document.getElementById(id);
    if (!el || el.classList.contains('hidden')) return false;
    // Media/Notifications disconnected par CSS se chhupe
    // hain; unhe khula window mat mano.
    if ((id === 'mediaSection' || id === 'notifCard') &&
        !(state && state.connected)) return false;
    return true;
  };
  function dashSyncWindowArea(openedId) {
    if (openedId && dashWindowVisible(openedId)) {
      for (const id of dashWindowIds) {
        if (id === openedId) continue;
        if (id === 'page-browser') {
          if (dashWindowVisible(id)) showPage('home');
        } else if (id === 'dashCallOverlay') {
          if (dashWindowVisible(id)) setDialMode('home');
        } else {
          document.getElementById(id)
            ?.classList.add('hidden');
        }
      }
    }
    if (openedId && openedId !== 'page-settings' &&
        currentPage === 'settings') {
      currentPage = 'home';
      $('#dashTabSettings')?.classList.remove('on');
    }
    const anyOpen = dashWindowIds.some(dashWindowVisible);
    if (!anyOpen)
      document.querySelectorAll('#dashControls .dash-ctl.on')
        .forEach((x) => x.classList.remove('on'));
    const home = $('#dashHomeState');
    if (home) home.classList.toggle('hidden',
      anyOpen || !dashShowPhone() && !dashShowPc());
  }
  function dashCloseAllWindows() {
    for (const id of dashWindowIds) {
      if (id === 'page-browser') continue;
      document.getElementById(id)?.classList.add('hidden');
    }
    if (dialModeNow() !== 'home') setDialMode('home');
    if (currentPage === 'browser') showPage('home');
    dashSyncWindowArea(null);
  }
  const dashWindowObserver = new MutationObserver(
    (records) => {
      for (const r of records) {
        if (r.target.id &&
            dashWindowIds.includes(r.target.id) &&
            dashWindowVisible(r.target.id))
          dashSyncWindowArea(r.target.id);
      }
      dashSyncWindowArea(null);
    });
  for (const id of dashWindowIds) {
    const el = document.getElementById(id);
    if (el) dashWindowObserver.observe(el,
      { attributes: true, attributeFilter: ['class'] });
  }

  // ---- Left panel width: right edge drag, Settings save ----
  (() => {
    const handle = $('#dashSideResize');
    const side = $('#dashSide');
    if (!handle || !side) return;
    let drag = null;
    handle.addEventListener('pointerdown', (e) => {
      e.preventDefault(); e.stopPropagation();
      drag = { x: e.clientX,
        w: side.getBoundingClientRect().width };
      handle.setPointerCapture?.(e.pointerId);
    });
    handle.addEventListener('pointermove', (e) => {
      if (!drag) return;
      const w = Math.min(380, Math.max(240,
        Math.round(drag.w + e.clientX - drag.x)));
      document.documentElement.style.setProperty(
        '--side-w', w + 'px');
      drag.now = w;
    });
    const end = () => {
      if (!drag) return;
      const w = drag.now || Math.round(
        side.getBoundingClientRect().width);
      drag = null;
      if (Number(settings.leftPanelWidth) !== w)
        saveSettings({ leftPanelWidth: w });
    };
    handle.addEventListener('pointerup', end);
    handle.addEventListener('pointercancel', end);
  })();

  // ---- Live Activity bottom bar: arrow toggle + drag
  // + long activity par auto expand (rn). Bar right
  // section ke flow me hai — bada hone par window area
  // chhota hota hai, left panel cover nahi hota.
  // Manual arrow/drag hamesha jeetega: manual open ko
  // auto band nahi karega. ----
  (() => {
    const bar = $('#dashLiveBar');
    const toggle = $('#dashLiveToggle');
    const dragStrip = $('#dashLiveDrag');
    if (!bar || !toggle) return;
    const COLLAPSED = 46;
    let openHeight = 240;
    let manualOpen = false;
    let autoTimer = null;
    const paint = (targetH) => {
      const h = targetH != null ? targetH
        : bar.getBoundingClientRect().height;
      const open = h > COLLAPSED + 20;
      bar.classList.toggle('open', open);
      toggle.textContent = open ? '⌄' : '⌃';
      toggle.setAttribute('aria-expanded', String(open));
      toggle.title = open ? 'Close Live Activity'
        : 'Open Live Activity';
      toggle.setAttribute('aria-label', toggle.title);
    };
    const setHeight = (h) => {
      bar.style.height = h + 'px';
      paint(h);
    };
    const autoCollapse = () => {
      autoTimer = null;
      if (manualOpen) return;
      bar.classList.remove('auto-open');
      setHeight(COLLAPSED);
    };
    // Long activity: poori dikhe itna bada, phir kuch
    // der baad original size. Chhoti activity aaye to
    // jaldi wapas chhota.
    window.__mydeskLiveAutoExpand = (text) => {
      const line = String(text || '');
      const latest = $('#dashLiveActivity');
      const clipped = latest &&
        latest.scrollWidth > latest.clientWidth + 4;
      const long = line.length > 90 || clipped;
      if (manualOpen) return;
      clearTimeout(autoTimer);
      if (long) {
        const lines = Math.ceil(line.length / 52);
        const h = Math.min(240,
          Math.max(120, COLLAPSED + 44 + lines * 20));
        bar.classList.add('auto-open');
        setHeight(h);
        autoTimer = setTimeout(autoCollapse, 6000);
      } else if (bar.classList.contains('auto-open')) {
        autoTimer = setTimeout(autoCollapse, 1500);
      }
    };
    toggle.onclick = () => {
      clearTimeout(autoTimer);
      bar.classList.remove('auto-open');
      const h = bar.getBoundingClientRect().height;
      manualOpen = !(h > COLLAPSED + 20);
      setHeight(manualOpen ? openHeight : COLLAPSED);
    };
    if (dragStrip) {
      let drag = null;
      dragStrip.addEventListener('pointerdown', (e) => {
        e.preventDefault();
        drag = { y: e.clientY,
          h: bar.getBoundingClientRect().height };
        dragStrip.setPointerCapture?.(e.pointerId);
        bar.classList.add('dragging');
      });
      dragStrip.addEventListener('pointermove', (e) => {
        if (!drag) return;
        clearTimeout(autoTimer);
        bar.classList.remove('auto-open');
        const h = Math.min(340, Math.max(COLLAPSED,
          Math.round(drag.h + drag.y - e.clientY)));
        bar.style.height = h + 'px';
        manualOpen = h > COLLAPSED + 20;
        if (manualOpen) openHeight = h;
        paint();
      });
      const end = () => {
        drag = null;
        bar.classList.remove('dragging');
        paint();
      };
      dragStrip.addEventListener('pointerup', end);
      dragStrip.addEventListener('pointercancel', end);
    }
    paint();
  })();

  // ======================================================
  // v1.0.9 (rn): Contacts — 10 favourite, add/remove,
  // tap = call. Phone contacts existing API se
  // (/api/local/contacts -> state.contacts); phone na
  // bheje to naam+number manually add. Fake data kabhi
  // nahi. Favourites Settings me save.
  // ======================================================
  const dashFavourites = () =>
    (Array.isArray(settings.favouriteContacts)
      ? settings.favouriteContacts : [])
      .filter((c) => c && c.name && c.number).slice(0, 10);
  let dashFavSig = '';
  let dashContactsAskedAt = 0;
  function dashRequestPhoneContacts() {
    if (!(state && state.connected)) return;
    const now = Date.now();
    if (now - dashContactsAskedAt < 30000) return;
    dashContactsAskedAt = now;
    post('/api/local/contacts', {})
      .then(() => pollState()).catch(() => {});
  }
  function dashSaveFavourites(list) {
    saveSettings({ favouriteContacts: list.slice(0, 10) });
    dashFavSig = '';
    dashPaintFavContacts(true);
  }
  function dashAddFavourite(name, number) {
    const msg = $('#favContactsMsg');
    const cleanName = String(name || '').trim();
    const cleanNumber = String(number || '')
      .replace(/[\s()-]/g, '');
    const digits = cleanNumber.replace(/\D/g, '');
    if (!cleanName || digits.length < 10 ||
        digits.length > 13) {
      if (msg) msg.textContent =
        'Enter a name and a valid number.';
      return false;
    }
    const list = dashFavourites();
    if (list.some((c) => String(c.number)
        .replace(/\D/g, '').slice(-10) ===
        digits.slice(-10))) {
      if (msg) msg.textContent =
        cleanName + ' is already in favourites.';
      return false;
    }
    if (list.length >= 10) {
      if (msg) msg.textContent =
        'Favourites are full (10). Remove one first.';
      return false;
    }
    if (msg) msg.textContent = '';
    dashSaveFavourites([...list,
      { name: cleanName, number: cleanNumber }]);
    return true;
  }
  function dashPaintFavContacts(force = false) {
    const listEl = $('#favContactsList');
    const phoneEl = $('#phoneContactsList');
    if (!listEl || !phoneEl) return;
    const favs = dashFavourites();
    const phone = ((state && state.contacts &&
      state.contacts.contacts) || [])
      .filter((c) => c && c.name && c.number);
    const sig = JSON.stringify(favs) + '|' +
      phone.map((c) => c.name + '|' + c.number).join('~');
    if (!force && sig === dashFavSig) return;
    dashFavSig = sig;
    const count = $('#favContactsCount');
    if (count) count.textContent =
      favs.length + '/10 favourites';
    listEl.innerHTML = favs.length ? favs.map((c, i) =>
      `<div class="fav-row"><button type="button" ` +
      `class="fav-call" data-fav-call="${i}" ` +
      `title="Call ${escHtml(c.name)}">⭐ ` +
      `${escHtml(c.name)}</button>` +
      `<button type="button" class="fav-remove" ` +
      `data-fav-remove="${i}" title="Remove" ` +
      `aria-label="Remove ${escHtml(c.name)}">✕</button>` +
      `</div>`).join('')
      : '<div class="recent-contact-hint">No favourites ' +
        'yet — add up to 10 below.</div>';
    listEl.querySelectorAll('[data-fav-call]')
      .forEach((b) => { b.onclick = () =>
        dialNumber(favs[+b.dataset.favCall].number); });
    listEl.querySelectorAll('[data-fav-remove]')
      .forEach((b) => { b.onclick = () => {
        const next = dashFavourites();
        next.splice(+b.dataset.favRemove, 1);
        dashSaveFavourites(next);
      }; });
    const favKeys = new Set(favs.map((c) =>
      String(c.number).replace(/\D/g, '').slice(-10)));
    const phoneShown = phone.filter((c) => !favKeys.has(
      String(c.number).replace(/\D/g, '').slice(-10)))
      .slice(0, 30);
    phoneEl.innerHTML = phoneShown.length
      ? '<div class="call-col-sub phone-contacts-head">' +
        'From your phone — tap + to favourite</div>' +
        phoneShown.map((c, i) =>
          `<div class="fav-row"><span class="fav-name">` +
          `${escHtml(c.name)}</span>` +
          `<button type="button" class="fav-remove" ` +
          `data-phone-add="${i}" title="Add to favourites" ` +
          `aria-label="Add ${escHtml(c.name)} to ` +
          `favourites">＋</button></div>`).join('')
      : '<div class="recent-contact-hint">Phone contacts ' +
        'will appear here when your phone sends them. ' +
        'You can also add a favourite manually above.</div>';
    phoneEl.querySelectorAll('[data-phone-add]')
      .forEach((b) => { b.onclick = () => {
        const c = phoneShown[+b.dataset.phoneAdd];
        if (c) dashAddFavourite(c.name, c.number);
      }; });
  }
  const favAddBtn = $('#favAddBtn');
  if (favAddBtn) favAddBtn.onclick = () => {
    const nameEl = $('#favNameInput');
    const numEl = $('#favNumberInput');
    if (dashAddFavourite(nameEl?.value, numEl?.value)) {
      if (nameEl) nameEl.value = '';
      if (numEl) numEl.value = '';
    }
  };
  setInterval(() => {
    if (dashWindowVisible('dashCallOverlay'))
      dashPaintFavContacts();
  }, 1500);

  // v1.0.5 (rn): logo click = Dashboard/home wapas.
  const logoHome = $('#dashLogoHome');
  if (logoHome) {
    const goHome = () => {
      const t = $('#dashTabDash'); if (t) t.click();
      if (currentPage === 'settings') showPage('home');
      closePhonePanels();
      dashCloseAllWindows();
    };
    logoHome.onclick = goHome;
    logoHome.onkeydown = (e) => {
      if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault(); goHome(); } };
  }


  // ---- Pairing panel (rn): disconnected selected
  // device par right section me QR/code; connected par
  // hide. Codes local backend se aate hain
  // (/api/local/pairing-info, loopback only). ----
  let dashPairInfo = null;
  let dashPairInfoAt = 0;
  let dashPairFetching = false;
  const dashFmtCode = (code) => {
    const d = String(code || '').replace(/\D/g, '');
    return d.length === 6
      ? d.slice(0, 3) + ' ' + d.slice(3) : '------';
  };
  function dashPaintPairInfo() {
    if (!dashPairInfo) return;
    const qr = $('#dashPairQr');
    if (qr && dashPairInfo.qrSvg &&
        qr.dataset.payload !== dashPairInfo.qrPayload) {
      qr.innerHTML = dashPairInfo.qrSvg;
      qr.dataset.payload = dashPairInfo.qrPayload || '';
    }
    const pc = $('#dashPairPhoneCode');
    if (pc) pc.textContent =
      dashFmtCode(dashPairInfo.phoneCode);
    const cc = $('#dashPairComputerCode');
    if (cc) cc.textContent =
      dashFmtCode(dashPairInfo.computerCode);
  }
  function dashLoadPairInfo(force) {
    if (dashPairFetching) return;
    if (!force && dashPairInfo &&
        Date.now() - dashPairInfoAt < 10000) {
      dashPaintPairInfo();
      return;
    }
    dashPairFetching = true;
    fetch('/api/local/pairing-info')
      .then((r) => r.json())
      .then((d) => {
        if (d && d.ok) {
          dashPairInfo = d;
          dashPairInfoAt = Date.now();
          dashPaintPairInfo();
        }
      })
      .catch(() => {})
      .finally(() => { dashPairFetching = false; });
  }
  function dashPaintPairPanel(noDevice, homeConn) {
    const panel = $('#dashPairPanel');
    if (!panel) return;
    const show = !noDevice && !homeConn;
    panel.classList.toggle('hidden', !show);
    if (!show) return;
    const isPc = dashDevice === 'pc';
    $('#dashPairPhone')?.classList.toggle('hidden', isPc);
    $('#dashPairPc')?.classList.toggle('hidden', !isPc);
    if (isPc) {
      const title = $('#dashPairPcTitle');
      if (title) title.textContent =
        'Connect ' + dashPeerName();
      const own = $('#dashPairOwnLabel');
      if (own) own.textContent =
        "This computer's code — enter it on your " +
        dashPeerName();
      const text = $('#dashPairPcText');
      if (text) text.textContent =
        'Or tap the link symbol beside ' +
        dashPeerName() + ' and Allow on it. ' +
        'Keep both on the same Wi-Fi.';
      const input = $('#dashPairCodeInput');
      if (input) input.placeholder =
        'Enter 6-digit code from your ' + dashPeerName();
    }
    dashLoadPairInfo(false);
    dashPaintPairInfo();
  }
  async function dashConnectWithCode() {
    const input = $('#dashPairCodeInput');
    const btn = $('#dashPairConnectBtn');
    const status = $('#dashPairStatus');
    const code = (input?.value || '').replace(/\D/g, '');
    const say = (m) => { if (status) status.textContent = m; };
    if (code.length !== 6) {
      say('Enter the 6-digit computer code shown on your ' +
        dashPeerName() + '.');
      input?.focus();
      return;
    }
    if (btn) btn.disabled = true;
    say('Connecting to ' + dashPeerName() + '…');
    try {
      const r = await post('/api/local/connect-device',
        { device: 'pc', pairingCode: code });
      if (r && r.ok) {
        say(r.message || (dashPeerName() + ' connected ✓'));
        dashToast(r.message ||
          (dashPeerName() + ' connected ✓'));
        if (input) input.value = '';
        dashSig = '';
        if (typeof pollState === 'function') pollState();
      } else {
        say((r && r.error) ||
          'That code did not connect — check it and ' +
          'try again.');
      }
    } catch (e) {
      say(e.message);
    } finally {
      if (btn) btn.disabled = false;
    }
  }
  $('#dashPairConnectBtn')?.addEventListener('click',
    dashConnectWithCode);
  $('#dashPairCodeInput')?.addEventListener('keydown',
    (e) => { if (e.key === 'Enter') dashConnectWithCode(); });

  // ---- paint (state poll ke saath, sig badle tabhi) ----
  function dashPaint() {
    dashEnsureVisibleSelection();
    const showPhone = dashShowPhone();
    const showPc = dashShowPc();
    const noDevice = !showPhone && !showPc;
    const connected = !!(state && state.connected);
    const p = (state && state.phone) || {};
    const phoneName = (connected && p.name) ||
      (state && state.detectedDevice &&
        state.detectedDevice.name) || 'Phone';
    const batt = connected && p.battery != null &&
      Number(p.battery) >= 0
      ? Math.round(Number(p.battery)) : null;
    const meta = connected
      ? ['Android', p.network || 'Wi-Fi',
          p.latencyMs > 0
            ? Math.round(p.latencyMs) + ' ms' : '',
          batt != null ? 'Battery ' + batt + '%' : '']
          .filter(Boolean).join(' · ')
      : 'Not connected';
    const clipOn = !!(settings && settings.clipboardSync);
    const pcSt = (state && state.pc) || {};
    const sig = [dashDevice, dashCat, showPhone, showPc,
      dashIsWindows(),
      connected, phoneName, meta,
      state && state.pcConnected, state && state.pcPaired,
      batt, clipOn, dashTmView,
      settings && settings.shelfOn,
      settings && settings.widgetOn,
      settings && settings.notificationsOn,
      p.cpu, p.gpu, p.ram, p.battery, p.charging,
      p.storageUsedGB, p.storageTotalGB,
      p.storage_used, p.storage_total, p.storage,
      (p.processes || p.runningApps || []).length,
      pcSt.cpu, pcSt.gpu, pcSt.ram, pcSt.disk,
      pcSt.battery, pcSt.charging, pcSt.name,
      pcSt.storage, pcSt.storage_used, pcSt.storage_total,
      (pcSt.processes || pcSt.runningApps || []).length,
      state && state.computer && state.computer.locked,
      state && state.findPhone && state.findPhone.ringing,
      state && state.hotspot &&
        state.hotspot.dataUsedBytes,
      state && state.hotspot &&
        Math.round(Number(state.hotspot.downBps) || 0),
      state && state.hotspot &&
        Math.round(Number(state.hotspot.upBps) || 0),
      state && state.hotspot && state.hotspot.hasData,
      dashTmData && dashTmData.at].join('|');
    if (sig === dashSig) return;
    dashSig = sig;

    // v4.30 (rn): connected device hamesha GREEN — chahe
    // dusra device select ho. Selected par disconnected /
    // not-paired device RED, green kabhi nahi.
    const pcConn = !!(state && state.pcConnected);
    const pcPaired = !!(state && state.pcPaired);
    const phoneEl = $('#dashDevPhone'), pcEl = $('#dashDevPc');
    phoneEl.classList.toggle('sel', dashDevice === 'phone');
    pcEl.classList.toggle('sel', dashDevice === 'pc');
    phoneEl.classList.toggle('hidden', !showPhone);
    pcEl.classList.toggle('hidden', !showPc);
    const pcNameEl = $('#dashPcName');
    if (pcNameEl) pcNameEl.textContent =
      (pcConn && pcSt.name) || dashPeerName();
    const peerLbl = $('#setShowPeerLabel');
    if (peerLbl) peerLbl.textContent =
      'Show ' + dashPeerName();
    phoneEl.classList.toggle('dev-connected', connected);
    pcEl.classList.toggle('dev-connected', pcConn);
    // rn (27 Dec 2026): connect = green, connect nahi
    // = red — selected ho ya na ho, dono cards par.
    // Selected alag se moti border + ring se dikhega,
    // colour rule nahi tootega.
    phoneEl.classList.toggle('dev-offline', !connected);
    pcEl.classList.toggle('dev-offline', !pcConn);
    phoneEl.setAttribute('aria-pressed',
      String(dashDevice === 'phone'));
    pcEl.setAttribute('aria-pressed',
      String(dashDevice === 'pc'));
    phoneEl.classList.toggle('sel-offline',
      dashDevice === 'phone' && !connected);
    pcEl.classList.toggle('sel-offline',
      dashDevice === 'pc' && !pcConn);
    const pcDot = $('#dashPcDot');
    if (pcDot) pcDot.classList.toggle('off', !pcConn);
    const pcMeta = $('#dashPcMeta');
    if (pcMeta) pcMeta.textContent = pcConn
      ? 'Connected' : pcPaired ? 'Remembered · Offline'
      : 'Not connected';
    $('#dashPhoneName').textContent = phoneName;
    $('#dashPhoneMeta').textContent = connected
      ? [p.network || 'Wi-Fi',
          p.latencyMs > 0
            ? Math.round(p.latencyMs) + ' ms' : '']
          .filter(Boolean).join(' · ')
      : 'Not connected';
    $('#dashPhoneDot').classList.toggle('off', !connected);
    // v1.0.9 (rn): card ke neeche CPU/GPU/RAM live asal
    // value; disconnected/missing = laal dash, stale/fake
    // kabhi nahi. Phone GPU na aaye to dash hi rahega.
    // Battery device symbol ke left, storage right side.
    const statOk = (live, v) => live && v != null &&
      Number.isFinite(Number(v)) && Number(v) >= 0;
    const setStat = (id, live, v) => {
      const el = $(id);
      if (!el) return;
      const ok = statOk(live, v);
      el.textContent = ok
        ? Math.min(100, Math.round(Number(v))) + '%' : '—';
      el.classList.toggle('is-off', !ok);
    };
    const setBatt = (id, live, v, charging) => {
      const el = $(id);
      if (!el) return;
      const ok = statOk(live, v);
      el.textContent = ok
        ? Math.round(Number(v)) + '%' +
          (charging ? ' ⚡' : '') : '—%';
      el.title = 'Battery';
      el.classList.toggle('is-off', !ok);
    };
    const fmtGb = (used, total) => {
      const u = Number(used), t = Number(total);
      if (!(t > 0) || !(u >= 0)) return '';
      const f = (n) => n >= 100 ? Math.round(n)
        : Math.round(n * 10) / 10;
      return f(u) + '/' + f(t) + ' GB';
    };
    const phoneStorage = connected
      ? (fmtGb(p.storageUsedGB, p.storageTotalGB) ||
         fmtGb(Number(p.storage_used) / 1073741824,
           Number(p.storage_total) / 1073741824) ||
         (p.storage || '')) : '';
    const pcStorage = pcConn
      ? (fmtGb(Number(pcSt.storage_used) / 1073741824,
           Number(pcSt.storage_total) / 1073741824) ||
         (pcSt.storage || '') ||
         (statOk(true, pcSt.disk)
           ? Math.round(Number(pcSt.disk)) +
             '% used' : '')) : '';
    const setStorage = (id, text) => {
      const el = $(id);
      if (!el) return;
      el.textContent = text || '— GB';
      el.classList.toggle('is-off', !text);
      el.title = 'Storage used / total';
    };
    setBatt('#dashPhoneBattery', connected, batt,
      p.charging);
    setStorage('#dashPhoneStorage', phoneStorage);
    setStat('#dashPhoneRam', connected, p.ram);
    // Hotspot (rn, 1.0.9): phone card me battery/storage
    // ke neeche data use + live speed. Sirf asal number jo
    // phone bheje; na mile to dash + saaf note (title me).
    {
      const el = $('#dashPhoneHotspot');
      if (el) {
        const hs = (state && state.hotspot) || {};
        const used = hs.dataUsedBytes != null
          ? fmtBytes(hs.dataUsedBytes) : '';
        const down = hs.downBps != null
          ? fmtBps(hs.downBps) : '';
        const up = hs.upBps != null
          ? fmtBps(hs.upBps) : '';
        if (connected && hs.hasData &&
            (used || down || up)) {
          el.textContent = 'Hotspot' +
            (hs.on === false ? ' (off)' : '') +
            (used ? ' ' + used + ' used' : '') +
            (down || up
              ? ' · ↓' + (down || '—') +
                ' ↑' + (up || '—') : '');
          el.classList.remove('is-off');
        } else {
          el.textContent = 'Hotspot —';
          el.classList.add('is-off');
        }
        el.title = hs.note ||
          'Phone hotspot data used and live speed';
      }
    }
    setBatt('#dashPcBattery', pcConn, pcSt.battery,
      pcSt.charging);
    setStorage('#dashPcStorage', pcStorage);
    setStat('#dashPcCpu', pcConn, pcSt.cpu);
    setStat('#dashPcGpu', pcConn, pcSt.gpu);
    setStat('#dashPcRam', pcConn, pcSt.ram);
    // rn (27 Dec 2026): link symbol connected = green,
    // disconnect = red — har card, har platform.
    // v1.0.9: link click hi Connect/Disconnect hai.
    const paintLink = (id, live, label) => {
      const el = $(id);
      if (!el) return;
      el.classList.toggle('link-on', live);
      el.classList.toggle('link-off', !live);
      el.title = (live ? 'Disconnect ' : 'Connect ') + label;
      el.setAttribute('aria-label', el.title);
    };
    paintLink('#dashPhoneLink', connected, 'phone');
    paintLink('#dashPcLink', pcConn, dashPeerName());
    const meshEl = $('#dashMeshState');
    if (noDevice) {
      meshEl.textContent = '○ No device shown';
      meshEl.classList.add('off');
    } else if (showPhone) {
      meshEl.textContent = connected
        ? '● Phone connected' : '○ Phone offline';
      meshEl.classList.toggle('off', !connected);
    } else {
      meshEl.textContent = pcConn
        ? '● ' + dashPeerShort() + ' connected'
        : '○ ' + dashPeerShort() + ' offline';
      meshEl.classList.toggle('off', !pcConn);
    }
    // v5.0.3 (rn design file): titlebar device badge +
    // active-device pill, design HTML jaise.
    const devBadge = $('#titlebarDeviceBadge');
    if (devBadge) devBadge.innerHTML = noDevice
      ? '<span class="dev-off">No device</span>'
      : [showPhone
          ? '<span class="' +
            (connected ? 'dev-on' : 'dev-off') + '">' +
            (connected ? '1' : '0') + ' Phone</span>' : '',
         showPc
          ? '<span class="' + (pcConn ? 'dev-on' : 'dev-off') +
            '">' + (pcConn ? '1' : '0') + ' ' +
            dashPeerShort() + '</span>' : '']
          .filter(Boolean).join(' + ');
    // rn (27 Dec 2026): live stats upar wali line me,
    // E2E + Phone/PC badge ke bagal chhote pills me —
    // Live Activity panel me nahi. Selected device ke
    // asal live number; disconnected/na mile to dash,
    // jhootha number kabhi nahi. Phone Disk asal
    // storageUsedGB/storageTotalGB se.
    const tbStats = $('#titlebarStats');
    if (tbStats) {
      const selPc = dashDevice === 'pc';
      const live = !noDevice &&
        (selPc ? pcConn : connected);
      const src = selPc ? pcSt : p;
      const diskPct = selPc ? src.disk
        : (Number(p.storageTotalGB) > 0 &&
           Number(p.storageUsedGB) >= 0
          ? Number(p.storageUsedGB) /
            Number(p.storageTotalGB) * 100 : -1);
      const fmt = (v) => live && v != null &&
        Number.isFinite(Number(v)) && Number(v) >= 0
        ? Math.min(100, Math.round(Number(v))) + '%' : '—';
      const setTb = (id, v) => {
        const el = $(id); if (el) el.textContent = fmt(v); };
      setTb('#tbCpu', src.cpu); setTb('#tbGpu', src.gpu);
      setTb('#tbRam', src.ram); setTb('#tbDisk', diskPct);
      // rn (27 Dec 2026, 1.0.9): phone select ho to CPU/GPU
      // pill hi hide (dash wala bhi nahi); RAM/Disk/speed
      // rahen. PC select ho to sab dikhen.
      const cpuPill = $('#tbCpuPill'), gpuPill = $('#tbGpuPill');
      if (cpuPill) cpuPill.style.display = selPc ? '' : 'none';
      if (gpuPill) gpuPill.style.display = selPc ? '' : 'none';
      // Internet speed: jis machine par app chal raha hai
      // uske current Wi-Fi ki live speed (selected device
      // ki nahi), compact pill Disk ke bagal me.
      const net = (typeof state !== 'undefined' &&
        state && state.internetSpeed) || {};
      const fmtSpd = (bps) => {
        const v = Number(bps);
        if (!Number.isFinite(v) || v < 0) return '—';
        const B = v / 8;
        if (B >= 1e6) return (B / 1e6).toFixed(1) + 'M';
        if (B >= 1e3) return Math.round(B / 1e3) + 'K';
        return '0K';
      };
      const nd = $('#tbNetDown'), nu = $('#tbNetUp');
      if (nd) nd.textContent = fmtSpd(net.downBps);
      if (nu) nu.textContent = fmtSpd(net.upBps);
      tbStats.classList.toggle('off', !live);
      tbStats.title = noDevice ? 'No device shown'
        : live
        ? 'Live stats: ' + (selPc ? dashPeerName() : 'Phone')
        : 'Selected device offline';
    }
    const setClip = $('#setClipToggle');
    if (setClip) {
      setClip.classList.toggle('off', !clipOn);
      setClip.setAttribute('aria-checked', String(clipOn));
    }
    const dashClip = $('#dashClipToggle');
    if (dashClip) {
      dashClip.classList.toggle('off', !clipOn);
      dashClip.setAttribute('aria-checked', String(clipOn));
    }
    const notifTgl = $('#setNotifToggle');
    if (notifTgl) {
      const notifOn = !(settings &&
        settings.notificationsOn === false);
      notifTgl.classList.toggle('off', !notifOn);
      notifTgl.setAttribute('aria-checked', String(notifOn));
    }
    const voiceWakeTgl = $('#setVoiceWakeToggle');
    if (voiceWakeTgl) {
      const wakeOn = !!(settings &&
        settings.voiceWakeOn);
      voiceWakeTgl.classList.toggle('off', !wakeOn);
      voiceWakeTgl.setAttribute('aria-checked',
        String(wakeOn));
      const sub = $('#setVoiceWakeSub');
      if (sub) sub.textContent = 'Say "' +
        ((settings && settings.voiceWakePhrase) ||
          'Hey Desk') + '"';
      const phraseEl = $('#setVoiceWakePhrase');
      if (phraseEl &&
          document.activeElement !== phraseEl)
        phraseEl.value = (settings &&
          settings.voiceWakePhrase) || 'Hey Desk';
    }
    const widgetTgl = $('#setWidgetToggle');
    if (widgetTgl) {
      const widgetOn = !!(settings && settings.widgetOn);
      widgetTgl.classList.toggle('off', !widgetOn);
      widgetTgl.setAttribute('aria-checked', String(widgetOn));
    }
    const shelfTgl = $('#setShelfToggle');
    if (shelfTgl) {
      const shelfOn = !(settings &&
        settings.shelfOn === false);
      shelfTgl.classList.toggle('off', !shelfOn);
      shelfTgl.setAttribute('aria-checked', String(shelfOn));
      const shelfOpenBtn = $('#setShelfOpenBtn');
      if (shelfOpenBtn)
        shelfOpenBtn.classList.toggle('hidden', !shelfOn);
    }
    const showPhoneTgl = $('#setShowPhoneToggle');
    if (showPhoneTgl) {
      showPhoneTgl.classList.toggle('off', !showPhone);
      showPhoneTgl.setAttribute('aria-checked',
        String(showPhone));
    }
    const showPcTgl = $('#setShowPcToggle');
    if (showPcTgl) {
      showPcTgl.classList.toggle('off', !showPc);
      showPcTgl.setAttribute('aria-checked', String(showPc));
      showPcTgl.setAttribute('aria-label',
        'Show ' + dashPeerName() + ' in left panel');
    }
    const noDevSub = $('#dashNoDeviceSub');
    if (noDevSub) noDevSub.textContent =
      'Phone and ' + dashPeerName() + ' are both turned ' +
      'off in Settings. Turn one on to show it here.';
    // Dono hide: right panel me saaf message, shortcuts nahi.
    const noDevEl = $('#dashNoDevice');
    if (noDevEl) noDevEl.classList.toggle('hidden', !noDevice);
    const controlsEl = $('#dashControls');
    if (controlsEl) controlsEl.classList.toggle('hidden',
      noDevice);
    const catTitleEl = $('#dashCatTitle');
    if (catTitleEl) {
      catTitleEl.classList.toggle('hidden', noDevice);
      catTitleEl.textContent =
        DASH_CATS[dashCat] || 'Shortcuts';
    }
    // v1.0.9 (rn): right section default home state —
    // selected device summary + shortcut hint. OPPO bar /
    // Disconnect button wala purana active-head gaya.
    const homeIc = $('#dashHomeIc');
    const homeName = $('#dashHomeName');
    const homeMeta = $('#dashHomeMeta');
    const homeHint = $('#dashHomeHint');
    if (dashDevice === 'phone') {
      if (homeIc) homeIc.textContent = '📱';
      if (homeName) homeName.textContent = phoneName;
      if (homeMeta) homeMeta.textContent = meta;
    } else {
      if (homeIc) homeIc.textContent = '🖥️';
      if (homeName) homeName.textContent =
        (pcConn && pcSt.name) || dashPeerName();
      if (homeMeta) homeMeta.textContent = pcConn
        ? 'Connected' : pcPaired ? 'Remembered · Offline'
        : 'Not connected · Offline';
    }
    const homeConn = dashDevice === 'pc' ? pcConn : connected;
    if (homeMeta) {
      homeMeta.classList.toggle('dev-on', homeConn);
      homeMeta.classList.toggle('dev-off', !homeConn);
    }
    if (homeHint) homeHint.textContent = !homeConn
      ? 'Tap the link symbol beside the device name to ' +
        'connect, then Allow on the device.'
      : dashCat
        ? 'Select a ' + (DASH_CATS[dashCat] || '') +
          ' shortcut on the left — it will open here.'
        : 'Select a shortcut on the left — it will ' +
          'open here.';
    dashPaintPairPanel(noDevice, homeConn);
    dashSyncWindowArea(null);

    const grid = $('#dashControls');
    grid.innerHTML = '';
    for (const c of dashControls()) {
      const b = document.createElement('button');
      b.type = 'button';
      b.className = 'dash-ctl' +
        (c.cls ? ' ' + c.cls : '');
      if (c.title) b.title = c.title;
      b.innerHTML = `<span class="i">${c.i}</span>` +
        `<span class="l">${escHtml(c.l)}</span>`;
      // v4.29 (rn): device connected na ho to uske features
      // grey + not clickable; connect action hamesha on.
      b.disabled = !!c.dis;
      if (c.dis) b.title =
        'Connect the device first to use this';
      b.onclick = () => {
        grid.querySelectorAll('.dash-ctl.on')
          .forEach((x) => x.classList.remove('on'));
        b.classList.add('on');
        c.fn();
      };
      grid.appendChild(b);
    }
    dashPaintTm();
    if (dashTmView === 'mac') dashLoadTm();
  }

  // v4.25 (rn): Settings Theme Dark/Light asal mein poora
  // app badle; choice SQLite mein save (restart ke baad bhi).
  // Startup option Settings se gaya (rn).
  const setThemeToggleEl = document.querySelector('#setThemeToggle');
  if (setThemeToggleEl) setThemeToggleEl.onclick = () => {
    const light = !(settings && settings.appearance === 'light');
    saveSettings({ appearance: light ? 'light' : 'dark' });
    dashToast(light ? 'Light theme' : 'Dark theme');
  };
  const paintTheme = () => {
    const light = !!(settings &&
      settings.appearance === 'light');
    if (setThemeToggleEl) {
      setThemeToggleEl.classList.toggle('off', light);
      setThemeToggleEl.setAttribute('aria-checked', String(!light));
    }
    const lbl = document.querySelector('#setThemeLabel');
    if (lbl) lbl.textContent = light ? 'Light mode' : 'Dark mode';
  };
  setInterval(paintTheme, 800);
  paintTheme();
  // v4.25 (rn correction): File Transfer toggle NAHI —
  // click par Mac file/folder access permission Allow
  // prompt aaye, bas.
  const ftRow = document.querySelector('#setFileTransferRow');
  const ftStatus = document.querySelector(
    '#setFileTransferStatus');
  window.mydeskFilePermissionStatus = (text) => {
    if (ftStatus && text) ftStatus.textContent = text;
    dashToast(text || 'File access permission checked');
  };
  const askFilePermission = async () => {
    if (ftStatus) ftStatus.textContent =
      'Asking macOS for permission…';
    const bridge = window.webkit?.messageHandlers?.mydeskPick;
    if (bridge) { bridge.postMessage('file-permission'); return; }
    try {
      const d = await (await fetch(
        '/api/local/file-permission', { method: 'POST' })).json();
      window.mydeskFilePermissionStatus(d.message ||
        'File access permission checked');
    } catch {
      window.mydeskFilePermissionStatus(
        'Could not ask for permission — open MyDesk Plus ' +
        'app on this Mac and try again');
    }
  };
  if (ftRow) {
    ftRow.onclick = askFilePermission;
    ftRow.onkeydown = (e) => {
      if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault(); askFilePermission();
      }
    };
  }
  // v4.25 (rn): About click = logo, naam, tagline, version
  // + Check for Updates / Update from File wahin (existing
  // updater logic, same button ids).
  const aboutRow = document.querySelector('#setAboutRow');
  const aboutDetail = document.querySelector('#setAboutDetail');
  const toggleAbout = () => {
    if (!aboutDetail) return;
    const open = aboutDetail.classList.toggle('hidden');
    aboutRow?.setAttribute('aria-expanded', String(!open));
    const chev = document.querySelector('#setAboutChevron');
    if (chev) chev.textContent = open ? '▸' : '▾';
  };
  if (aboutRow) {
    aboutRow.onclick = toggleAbout;
    aboutRow.onkeydown = (e) => {
      if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault(); toggleAbout();
      }
    };
  }

  // v4.34 (rn): Storage sizes + safe Clean Cache. About stays
  // at the very bottom; Storage sits directly above it.
  const storageRow = document.querySelector('#setStorageRow');
  const storageDetail = document.querySelector('#setStorageDetail');
  const storageSummary = document.querySelector('#setStorageSummary');
  const storageSizes = document.querySelector('#setStorageSizes');
  const storageStatus = document.querySelector('#setStorageStatus');
  const cleanCacheBtn = document.querySelector('#setCleanCacheBtn');
  const paintStorage = (sizes) => {
    if (!sizes) return;
    // Server asal bytes deta hai; undefined kabhi na
    // dikhe (rn screenshot: "App undefined").
    const fmt = (v) => Number.isFinite(Number(v))
      ? fmtSize(Number(v)) : '—';
    const data = fmt(sizes.appDataBytes ?? sizes.totalBytes);
    const cache = fmt(sizes.cacheBytes);
    if (storageSummary) storageSummary.textContent =
      `Data ${data} · Cache ${cache}`;
    if (storageSizes) storageSizes.textContent =
      `App data: ${data} · ` +
      `Update backups/cache: ${cache} · ` +
      `Transfer staging: ${fmt(sizes.encStoreBytes)}`;
  };
  const loadStorage = async () => {
    try {
      const d = await (await fetch('/api/local/storage')).json();
      paintStorage(d.sizes);
    } catch {
      if (storageSummary) storageSummary.textContent = 'Unavailable';
    }
  };
  const toggleStorage = () => {
    if (!storageDetail) return;
    const open = storageDetail.classList.toggle('hidden');
    storageRow?.setAttribute('aria-expanded', String(!open));
    const chev = document.querySelector('#setStorageChevron');
    if (chev) chev.textContent = open ? '▸' : '▾';
    if (!open) loadStorage();
  };
  if (storageRow) {
    storageRow.onclick = toggleStorage;
    storageRow.onkeydown = (e) => {
      if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault(); toggleStorage();
      }
    };
    loadStorage();
  }
  if (cleanCacheBtn) cleanCacheBtn.onclick = async () => {
    cleanCacheBtn.disabled = true;
    if (storageStatus) storageStatus.textContent = 'Cleaning cache…';
    try {
      const d = await (await fetch('/api/local/storage/clean', {
        method: 'POST' })).json();
      paintStorage(d.sizes);
      if (storageStatus) storageStatus.textContent = d.message ||
        `Cleaned ${d.reclaimed || '0 B'}.`;
      dashToast(d.message || `Cleaned ${d.reclaimed || '0 B'}`);
    } catch {
      if (storageStatus) storageStatus.textContent =
        'Clean Cache could not run. Nothing was deleted.';
    } finally { cleanCacheBtn.disabled = false; }
  };
  // rn (27 Dec 2026, 1.0.9): Add Device sirf Settings
  // me (Dashboard par plus/add-device icon nahi).
  // Same Wi-Fi + phone hotspot: wahi purana connect
  // flow (discovery, hotspot gateway, last known IP),
  // Allow dusre device par. Already connected ho to
  // disconnect NAHI hota — backend 'already connected'
  // bolta hai. Other network: address se asal try;
  // relay server nahi hai, isliye na pahunche to saaf
  // message, jhootha connect kabhi nahi.
  const addDeviceRow =
    document.querySelector('#setAddDeviceRow');
  const addDeviceDetail =
    document.querySelector('#setAddDeviceDetail');
  const addDeviceStatus =
    document.querySelector('#setAddDeviceStatus');
  const paintAddDeviceLabels = () => {
    const pcBtn = document.querySelector('#setAddPcBtn');
    if (pcBtn) pcBtn.textContent =
      'Add ' + dashPeerName();
    const addrPcBtn =
      document.querySelector('#setAddAddrPcBtn');
    if (addrPcBtn) addrPcBtn.textContent =
      'Connect ' + dashPeerName();
  };
  const toggleAddDevice = () => {
    if (!addDeviceDetail) return;
    const open = addDeviceDetail.classList.toggle('hidden');
    addDeviceRow?.setAttribute('aria-expanded',
      String(!open));
    const chev =
      document.querySelector('#setAddDeviceChevron');
    if (chev) chev.textContent = open ? '▸' : '▾';
    if (!open) paintAddDeviceLabels();
  };
  if (addDeviceRow) {
    addDeviceRow.onclick = toggleAddDevice;
    addDeviceRow.onkeydown = (e) => {
      if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault(); toggleAddDevice();
      }
    };
  }
  // Backend denied par 'message' bhejta hai, post()
  // sirf 'error' padhta hai — asal wajah yahan rakho.
  const addDevicePost = async (body) => {
    const r = await fetch('/api/local/connect-device', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body) });
    const d = await r.json().catch(() => ({}));
    if (!r.ok || d.ok === false)
      throw new Error(d.message || d.error ||
        'Connect request was not accepted');
    return d;
  };
  const addDeviceLocal = async (dev, btn) => {
    const label = dev === 'pc' ? dashPeerName() : 'phone';
    if (addDeviceStatus) addDeviceStatus.textContent =
      'Searching for your ' + label +
      ' on this Wi-Fi / hotspot… keep MyDesk Plus ' +
      'open there and tap Allow.';
    btn.disabled = true;
    try {
      const d = await addDevicePost({ device: dev });
      if (addDeviceStatus) addDeviceStatus.textContent =
        d.connected ? label + ' is already connected.'
          : d.message || ('Connect request sent — ' +
            'tap Allow on your ' + label + '.');
    } catch (e) {
      if (addDeviceStatus) addDeviceStatus.textContent =
        'Could not connect to your ' + label + ' (' +
        e.message + '). Check both devices are on ' +
        'the same Wi-Fi, or this computer is on your ' +
        'phone hotspot, with MyDesk Plus open there, ' +
        'then try again. Nothing was connected.';
    } finally {
      btn.disabled = false;
      pollState();
    }
  };
  const addPhoneBtn =
    document.querySelector('#setAddPhoneBtn');
  if (addPhoneBtn) addPhoneBtn.onclick = () =>
    addDeviceLocal('phone', addPhoneBtn);
  const addPcBtn = document.querySelector('#setAddPcBtn');
  if (addPcBtn) addPcBtn.onclick = () =>
    addDeviceLocal('pc', addPcBtn);
  const addDeviceByAddr = async (dev, btn) => {
    const label = dev === 'pc' ? dashPeerName() : 'phone';
    const ip = (document
      .querySelector('#setAddDeviceAddr')?.value || '')
      .trim();
    const parts = ip.split('.');
    const valid = parts.length === 4 && parts.every(
      (p) => /^\d{1,3}$/.test(p) && Number(p) <= 255);
    if (!valid) {
      if (addDeviceStatus) addDeviceStatus.textContent =
        'Enter the ' + label + "'s IP address first " +
        '(for example 192.168.1.20). Nothing was sent.';
      return;
    }
    btn.disabled = true;
    if (addDeviceStatus) addDeviceStatus.textContent =
      'Trying to reach your ' + label + ' at ' + ip +
      '… tap Allow there if a request appears.';
    try {
      const d = await addDevicePost(
        { device: dev, ip });
      if (addDeviceStatus) addDeviceStatus.textContent =
        d.message || ('Connect request sent — tap ' +
          'Allow on your ' + label + '.');
    } catch (e) {
      if (addDeviceStatus) addDeviceStatus.textContent =
        'Could not reach your ' + label + ' at ' + ip +
        ' (' + e.message + '). On a different network ' +
        'the address must be reachable, for example ' +
        'over a VPN or with port forwarding — there ' +
        'is no relay server yet, so internet-only ' +
        'connect is not available. Nothing was ' +
        'connected.';
    } finally {
      btn.disabled = false;
      pollState();
    }
  };
  const addAddrPhoneBtn =
    document.querySelector('#setAddAddrPhoneBtn');
  if (addAddrPhoneBtn) addAddrPhoneBtn.onclick = () =>
    addDeviceByAddr('phone', addAddrPhoneBtn);
  const addAddrPcBtn =
    document.querySelector('#setAddAddrPcBtn');
  if (addAddrPcBtn) addAddrPcBtn.onclick = () =>
    addDeviceByAddr('pc', addAddrPcBtn);
  paintAddDeviceLabels();

  // v4.26 (rn): Privacy & Security click = Mac unlock
  // password ek baar Keychain mein save/remove. Password
  // save ke baad input saaf, kabhi wapas nahi dikhta.
  const privacyRow = document.querySelector('#setPrivacyRow');
  const privacyDetail =
    document.querySelector('#setPrivacyDetail');
  const unlockStatus =
    document.querySelector('#setUnlockStatus');
  const paintUnlockStatus = (saved) => {
    if (unlockStatus) unlockStatus.textContent = saved
      ? 'Saved in Keychain ✓ — Unlock from your phone ' +
        'will open this Mac without typing the password.'
      : 'Not saved yet — Unlock from your phone will ' +
        'only turn on the display until you save it here.';
  };
  const togglePrivacy = () => {
    if (!privacyDetail) return;
    const open = privacyDetail.classList.toggle('hidden');
    privacyRow?.setAttribute('aria-expanded', String(!open));
    const chev = document.querySelector('#setPrivacyChevron');
    if (chev) chev.textContent = open ? '▸' : '▾';
    if (!open) fetch('/api/local/unlock-password')
      .then((r) => r.json())
      .then((d) => paintUnlockStatus(!!d.saved))
      .catch(() => {});
  };
  if (privacyRow) {
    privacyRow.onclick = togglePrivacy;
    privacyRow.onkeydown = (e) => {
      if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault(); togglePrivacy();
      }
    };
  }
  const unlockSaveBtn =
    document.querySelector('#setUnlockSaveBtn');
  if (unlockSaveBtn) unlockSaveBtn.onclick = async () => {
    const input = document.querySelector('#setUnlockPassword');
    const password = input ? input.value : '';
    if (!password) {
      if (unlockStatus) unlockStatus.textContent =
        'Type this Mac\'s password first, then Save.';
      return;
    }
    try {
      const r = await post('/api/local/unlock-password',
        { password });
      if (input) input.value = '';
      paintUnlockStatus(!!r.saved);
      dashToast(r.saved
        ? 'Mac unlock password saved in Keychain'
        : 'Could not save unlock password');
    } catch (e) {
      if (unlockStatus) unlockStatus.textContent = e.message;
    }
  };
  const unlockRemoveBtn =
    document.querySelector('#setUnlockRemoveBtn');
  if (unlockRemoveBtn) unlockRemoveBtn.onclick = async () => {
    try {
      const r = await post('/api/local/unlock-password',
        { password: '' });
      const input = document.querySelector('#setUnlockPassword');
      if (input) input.value = '';
      paintUnlockStatus(!!r.saved);
      dashToast('Mac unlock password removed');
    } catch (e) {
      if (unlockStatus) unlockStatus.textContent = e.message;
    }
  };
  setInterval(() => {
    const el = document.querySelector('#setAboutVerDetail');
    if (el && state && state.version)
      el.textContent = 'Version ' + state.version +
        (state.computer && state.computer.appVersionCode
          ? ' (code ' + state.computer.appVersionCode + ')' : '');
  }, 1000);
  // v4.30 (rn): Account section gaya — sirf Connected
  // Devices summary live status state se, mock nahi.
  const paintConnSummary = () => {
    const c = (state && state.computer) || {};
    const p = (state && state.phone) || {};
    const connected = !!(state && state.connected);
    const set = (id, v) => {
      const el = document.querySelector(id);
      if (el && v) el.textContent = v;
    };
    const pcConn = !!(state && state.pcConnected);
    const pcPaired = !!(state && state.pcPaired);
    set('#setPcStatus', pcConn ? '● Connected'
      : pcPaired ? '○ Remembered · Disconnected'
      : '○ Not connected · Disconnected');
    const pcStatusEl = document.querySelector('#setPcStatus');
    if (pcStatusEl) {
      pcStatusEl.classList.toggle('dev-on', pcConn);
      pcStatusEl.classList.toggle('dev-off', !pcConn);
    }
    const summaryEl =
      document.querySelector('#setConnDevicesSummary');
    if (summaryEl) summaryEl.innerHTML =
      '<span class="' + (connected ? 'dev-on' : 'dev-off') +
      '">' + (connected ? 'Phone connected'
        : 'Phone disconnected') + '</span> · ' +
      '<span class="' + (pcConn ? 'dev-on' : 'dev-off') +
      '">' + (pcConn ? 'PC connected'
        : pcPaired ? 'PC remembered' : 'PC not connected') +
      '</span>';
  };
  setInterval(paintConnSummary, 1000);
  paintConnSummary();
  setInterval(() => {
    const about = document.querySelector('#setAboutVersion');
    if (about && state && state.version)
      about.textContent = 'MyDesk Plus v' + state.version;
  }, 1500);
  setInterval(dashPaint, 1200);  // sig-gated; pollState 300ms main hai
  dashPaint();
})();

// Browser se dashboard wapas (rn: purana design gaya,
// Browser dashboard control se khulta hai).
const browserHomeBtn = document.querySelector('#browserHomeBtn');
if (browserHomeBtn) browserHomeBtn.onclick = () =>
  showPage('home');

/* Change 28 (rn, 26 Dec 2026): Storage window se file
   Windows PC option par drag-drop = file seedhe PC ke
   Downloads folder me (Mac relay kare to bhi user ko
   seedha lage). */
(function () {
  const pc = document.querySelector('#dashDevPc');
  if (!pc) return;
  pc.addEventListener('dragover', (e) => {
    if (!window._storageDrag) return;
    e.preventDefault(); e.stopPropagation();
    e.dataTransfer.dropEffect = 'copy';
    pc.classList.add('drop-target');
  }, true);
  pc.addEventListener('dragleave', () =>
    pc.classList.remove('drop-target'), true);
  pc.addEventListener('drop', async (e) => {
    const drag = window._storageDrag;
    if (!drag || !drag.path) return;
    e.preventDefault(); e.stopPropagation();
    pc.classList.remove('drop-target');
    drag.dropped = true;
    window._storageDrag = null;
    const st = document.querySelector('#storageStatus');
    if (st) st.textContent =
      `Sending ${drag.name} to PC Downloads…`;
    status(`Sending ${drag.name} to PC Downloads`);
    try {
      const d = await post('/api/local/device-file-to-pc',
        { name: drag.name, path: drag.path,
          dir: !!drag.dir, target: 'downloads' });
      const msg = d.message || d.error ||
        (d.ok ? `Sent to PC Downloads: ${drag.name} ✓`
          : 'Could not send to PC');
      if (st) st.textContent = msg;
      status(msg);
    } catch (err) {
      const msg = 'Send to PC could not start: ' + err.message;
      if (st) st.textContent = msg;
      status(msg);
    }
  }, true);
})();

// ============================================================
// Shelf (rn, 27 Dec 2026, 1.0.9): purana Drop wapas, naam
// Shelf. Mac + Windows PC dono par.
// - File drag karne par khule (app khulne par auto-open
//   NAHI), Settings se off ho to drag par bhi nahi khule.
// - Chhoti kaali rounded floating shelf, bottom handle se
//   resize, green + se file add (nayi file upar), tap
//   select, ek select par upar Select All, double-click
//   sirf image/PDF/folder khole, copy per file, pencil
//   icon nahi, copied text apne aap Shelf me nahi aata.
// - 7 din history localStorage me (naam/path/time); file
//   gayab ho to saaf "Missing" dikhe.
// - Selected par bottom toolbar: Clear + Send button
//   SIRF connected device ke (disconnected ka button
//   poori tarah hide, rn). Mac: Send to Phone + Send to
//   PC; PC: Send to Mac + Send to Phone. Ek tap me file
//   usi device ko, progress/success/failure Shelf me hi.
// ============================================================
(() => {
  const panel = document.querySelector('#shelfPanel');
  if (!panel) return;
  const listEl = document.querySelector('#shelfList');
  const emptyEl = document.querySelector('#shelfEmpty');
  const statusEl = document.querySelector('#shelfStatus');
  const toolbarEl = document.querySelector('#shelfToolbar');
  const sendBtnsEl = document.querySelector('#shelfSendBtns');
  const selectAllBtn =
    document.querySelector('#shelfSelectAllBtn');
  const progressWrap =
    document.querySelector('#shelfProgressWrap');
  const progressBar =
    document.querySelector('#shelfProgressBar');
  const filePick = document.querySelector('#shelfFilePick');
  const KEY = 'mydeskShelfV1';
  const WEEK = 7 * 24 * 60 * 60 * 1000;
  let items = [];
  const selected = new Set();
  let sending = false;
  let connSig = '';

  const shelfOn = () =>
    !(settings && settings.shelfOn === false);
  const isWindows = () =>
    /windows/i.test(navigator.userAgent || '') ||
    !!(state && state.computer &&
       state.computer.platform === 'windows');
  // rn: Live Activity Mac par remove, Windows par rahe.
  const paintOsClass = () => document.body.classList
    .toggle('is-windows', isWindows());
  paintOsClass();
  setInterval(paintOsClass, 2000);
  const peerShort = () => (isWindows() ? 'Mac' : 'PC');
  const peerName = () =>
    (isWindows() ? 'Mac' : 'Windows PC');

  function load() {
    try {
      const raw = JSON.parse(
        localStorage.getItem(KEY) || '[]');
      items = Array.isArray(raw) ? raw.filter((i) =>
        i && i.path && i.name &&
        Date.now() - Number(i.at || 0) < WEEK) : [];
    } catch { items = []; }
  }
  function save() {
    try {
      localStorage.setItem(KEY, JSON.stringify(items));
    } catch { /* storage full: history is session tak */ }
  }
  function shelfStatus(msg, kind) {
    if (!statusEl) return;
    statusEl.textContent = msg || '';
    statusEl.className = 'shelf-status' +
      (msg ? '' : ' hidden') +
      (kind === 'bad' ? ' bad' : kind === 'good' ? ' good' : '');
  }
  function setProgress(pct) {
    if (!progressWrap || !progressBar) return;
    if (pct == null) {
      progressWrap.classList.add('hidden');
      progressBar.style.width = '0%';
    } else {
      progressWrap.classList.remove('hidden');
      progressBar.style.width =
        Math.min(100, Math.max(0, pct)) + '%';
    }
  }
  const iconFor = (item) => {
    if (item.dir) return '📁';
    const ext = String(item.name).split('.').pop()
      .toLowerCase();
    if (['png', 'jpg', 'jpeg', 'gif', 'webp', 'bmp',
      'heic', 'heif', 'svg'].includes(ext)) return '🖼️';
    if (ext === 'pdf') return '📄';
    if (['mp4', 'mov', 'mkv', 'webm'].includes(ext))
      return '🎬';
    if (['mp3', 'wav', 'm4a', 'ogg'].includes(ext))
      return '🎵';
    if (['zip', 'rar', '7z'].includes(ext)) return '🗜️';
    return '📄';
  };

  function paint() {
    if (!listEl) return;
    listEl.innerHTML = items.map((item) => {
      const sel = selected.has(item.path);
      const meta = item.missing
        ? '<span class="shelf-missing-txt">Missing — ' +
          'file not found</span>'
        : escHtml(fmtSize(item.size || 0)) +
          (item.dir ? ' · Folder' : '');
      return `<div class="shelf-item${sel ? ' selected' : ''}` +
        `${item.missing ? ' missing' : ''}" ` +
        `data-shelf-path="${escHtml(item.path)}" ` +
        `title="${escHtml(item.path)}">` +
        `<span class="shelf-ic">${iconFor(item)}</span>` +
        `<span class="shelf-main">` +
        `<span class="shelf-name">${escHtml(item.name)}</span>` +
        `<div class="shelf-meta">${meta}</div></span>` +
        `<button type="button" class="shelf-act" ` +
        `data-shelf-copy="${escHtml(item.path)}" ` +
        `title="Copy file path" aria-label="Copy file path">⧉</button>` +
        `<button type="button" class="shelf-act" ` +
        `data-shelf-remove="${escHtml(item.path)}" ` +
        `title="Remove from Shelf" ` +
        `aria-label="Remove from Shelf">✕</button></div>`;
    }).join('');
    if (emptyEl)
      emptyEl.classList.toggle('hidden', items.length > 0);
    if (selectAllBtn)
      selectAllBtn.classList.toggle('hidden',
        selected.size === 0);
    paintToolbar();
    listEl.querySelectorAll('.shelf-item').forEach((el) => {
      const path = el.dataset.shelfPath;
      el.onclick = (e) => {
        if (e.target.closest('[data-shelf-copy]') ||
            e.target.closest('[data-shelf-remove]')) return;
        if (selected.has(path)) selected.delete(path);
        else selected.add(path);
        paint();
      };
      el.ondblclick = (e) => {
        if (e.target.closest('button')) return;
        openItem(path);
      };
      // Swipe se remove (side kheenchne par).
      let startX = null;
      el.addEventListener('pointerdown', (e) => {
        startX = e.clientX;
      });
      el.addEventListener('pointerup', (e) => {
        if (startX == null) return;
        const dx = e.clientX - startX;
        startX = null;
        if (Math.abs(dx) > 80) removeItem(path);
      });
    });
    listEl.querySelectorAll('[data-shelf-copy]')
      .forEach((b) => {
        b.onclick = async (e) => {
          e.stopPropagation();
          const path = b.dataset.shelfCopy;
          try {
            await navigator.clipboard.writeText(path);
            shelfStatus('Copied: ' + path, 'good');
          } catch {
            const ta = document.createElement('textarea');
            ta.value = path;
            document.body.appendChild(ta);
            ta.select();
            try { document.execCommand('copy'); } catch {}
            ta.remove();
            shelfStatus('Copied: ' + path, 'good');
          }
        };
      });
    listEl.querySelectorAll('[data-shelf-remove]')
      .forEach((b) => {
        b.onclick = (e) => {
          e.stopPropagation();
          removeItem(b.dataset.shelfRemove);
        };
      });
  }

  // Bottom toolbar: Clear + SIRF connected device ke Send
  // button. Disconnected device ka button hide rehta hai
  // (grey/red nahi, rn). Dono disconnected = koi send
  // button nahi, Shelf baaki kaam karta rahe.
  function paintToolbar() {
    if (!toolbarEl || !sendBtnsEl) return;
    toolbarEl.classList.toggle('hidden',
      selected.size === 0);
    const phoneOn = !!(state && state.connected);
    const peerOn = !!(state && state.pcConnected);
    connSig = [phoneOn, peerOn, isWindows()].join('|');
    let html = '';
    if (phoneOn)
      html += '<button type="button" ' +
        'class="shelf-tool shelf-send" ' +
        'data-shelf-send="phone">Send to Phone</button>';
    if (peerOn)
      html += '<button type="button" ' +
        'class="shelf-tool shelf-send" ' +
        'data-shelf-send="pc">Send to ' +
        peerShort() + '</button>';
    sendBtnsEl.innerHTML = html;
    sendBtnsEl.querySelectorAll('[data-shelf-send]')
      .forEach((b) => {
        b.disabled = sending;
        b.onclick = () => sendSelected(b.dataset.shelfSend);
      });
  }
  // Connection badle to send button turant hide/show hon.
  setInterval(() => {
    if (panel.classList.contains('hidden')) return;
    const sig = [!!(state && state.connected),
      !!(state && state.pcConnected),
      isWindows()].join('|');
    if (sig !== connSig) paintToolbar();
  }, 700);

  function removeItem(path) {
    items = items.filter((i) => i.path !== path);
    selected.delete(path);
    save();
    paint();
  }

  async function checkMissing() {
    if (!items.length) return;
    try {
      const d = await post('/api/local/shelf-check',
        { paths: items.map((i) => i.path) });
      const byPath = {};
      (d.items || []).forEach((x) => { byPath[x.path] = x; });
      let changed = false;
      items.forEach((item) => {
        const found = byPath[item.path];
        if (!found) return;
        const missing = !found.exists;
        if (item.missing !== missing) changed = true;
        item.missing = missing;
        if (found.exists) {
          item.dir = !!found.dir;
          if (found.size) item.size = found.size;
        }
      });
      if (changed) { save(); paint(); }
    } catch { /* check na ho to purani halat dikhe */ }
  }

  function addItem(path, name, dir, size) {
    if (!path || !name) return;
    items = items.filter((i) => i.path !== path);
    items.unshift({ path, name, dir: !!dir,
      size: Number(size) || 0, at: Date.now(),
      missing: false });
    items = items.slice(0, 100);
    save();
    paint();
  }
  window.__mydeskShelfAddPath = (path, name, dir) => {
    if (!shelfOn()) return;
    openShelf();
    addItem(path, name, dir, 0);
    checkMissing();
  };

  function openShelf() {
    if (!shelfOn()) {
      status('Shelf is OFF — turn it on in Settings.');
      return;
    }
    load();
    panel.classList.remove('hidden');
    paint();
    checkMissing();
  }
  function closeShelf() {
    panel.classList.add('hidden');
    panel.classList.remove('shelf-drag-over');
  }
  window.__mydeskOpenShelf = openShelf;
  window.__mydeskCloseShelf = closeShelf;
  document.querySelector('#shelfCloseBtn')
    ?.addEventListener('click', closeShelf);
  if (selectAllBtn) selectAllBtn.onclick = () => {
    const usable = items.filter((i) => !i.missing);
    if (selected.size >= usable.length && usable.length)
      selected.clear();
    else usable.forEach((i) => selected.add(i.path));
    paint();
  };
  document.querySelector('#shelfClearBtn')
    ?.addEventListener('click', () => {
      // Clear = selected Shelf se hatein (asal file
      // delete nahi hoti).
      const n = selected.size;
      items = items.filter((i) => !selected.has(i.path));
      selected.clear();
      save();
      paint();
      shelfStatus('Removed ' + n +
        ' file(s) from Shelf. Files were not deleted.',
        'good');
    });

  async function openItem(path) {
    const item = items.find((i) => i.path === path);
    if (!item) return;
    if (item.missing) {
      shelfStatus('This file is missing — it is no ' +
        'longer at its Shelf location.', 'bad');
      return;
    }
    const ext = String(item.name).split('.').pop()
      .toLowerCase();
    const image = ['png', 'jpg', 'jpeg', 'gif', 'webp',
      'bmp', 'heic', 'heif', 'tif', 'tiff', 'svg']
      .includes(ext);
    if (!item.dir && !image && ext !== 'pdf') {
      shelfStatus('Only an image, PDF or folder opens ' +
        'from Shelf.', 'bad');
      return;
    }
    try {
      const d = await post('/api/local/shelf-open', { path });
      shelfStatus(d.ok ? 'Opened: ' + item.name
        : (d.error || 'This file could not be opened.'),
        d.ok ? 'good' : 'bad');
      if (!d.ok) checkMissing();
    } catch (e) { shelfStatus(e.message, 'bad'); }
  }

  // Ek tap = selected file usi device ko. Har file alag
  // request, progress Shelf me; device beech me disconnect
  // ho jaye to wahin ruk jaye, galat device ko kabhi na
  // jaye (server bhi target pakka check karta hai).
  async function sendSelected(target) {
    if (sending) return;
    const destLabel = target === 'phone'
      ? 'Phone' : peerName();
    const chosen = items.filter((i) =>
      selected.has(i.path) && !i.missing);
    const missingCount = items.filter((i) =>
      selected.has(i.path) && i.missing).length;
    if (!chosen.length) {
      shelfStatus(missingCount
        ? 'Selected file(s) are missing — nothing was sent.'
        : 'Select a file in Shelf first.', 'bad');
      return;
    }
    const stillConnected = () => target === 'phone'
      ? !!(state && state.connected)
      : !!(state && state.pcConnected);
    if (!stillConnected()) {
      shelfStatus(destLabel + ' is not connected, so ' +
        'nothing was sent.', 'bad');
      paintToolbar();
      return;
    }
    sending = true;
    paintToolbar();
    let sent = 0;
    const failed = [];
    try {
      for (let i = 0; i < chosen.length; i++) {
        if (!stillConnected()) {
          failed.push(destLabel +
            ' disconnected — remaining file(s) not sent');
          break;
        }
        shelfStatus('Sending ' + (i + 1) + '/' +
          chosen.length + ' to ' + destLabel + ': ' +
          chosen[i].name + '…');
        setProgress(Math.round(i * 100 / chosen.length));
        try {
          const d = await post('/api/local/shelf-send',
            { target, paths: [chosen[i].path] });
          if (d.ok) sent += 1;
          else failed.push(chosen[i].name + ' (' +
            (d.error || 'could not send') + ')');
        } catch (e) {
          failed.push(chosen[i].name + ' (' + e.message + ')');
        }
        setProgress(Math.round(
          (i + 1) * 100 / chosen.length));
      }
    } finally {
      sending = false;
      setProgress(null);
      paintToolbar();
    }
    if (sent && !failed.length)
      shelfStatus('Sent ' + sent + ' file(s) to ' +
        destLabel + ' ✓', 'good');
    else if (sent)
      shelfStatus('Sent ' + sent + ' file(s) to ' +
        destLabel + ', but: ' + failed.join(', '), 'bad');
    else
      shelfStatus('Could not send to ' + destLabel +
        ': ' + failed.join(', '), 'bad');
    if (missingCount)
      shelfStatus((statusEl.textContent || '') +
        ' ' + missingCount +
        ' missing file(s) were not sent.',
        failed.length ? 'bad' : 'good');
  }

  // Green + : asal file picker (Tauri) se path mile to
  // wahi file Shelf me; warna file input + copy Shelf
  // folder me (server shelf-add).
  async function addFiles(files) {
    const list = [...files];
    for (let i = 0; i < list.length; i++) {
      const file = list[i];
      shelfStatus('Adding ' + (i + 1) + '/' + list.length +
        ': ' + file.name + '…');
      setProgress(Math.round(i * 100 / list.length));
      try {
        const r = await fetch('/api/local/shelf-add', {
          method: 'POST',
          headers: { 'x-file-name':
            encodeURIComponent(file.name) },
          body: file,
        });
        const d = await r.json().catch(() => ({}));
        if (d.ok && d.path)
          addItem(d.path, d.name || file.name, false,
            d.size || file.size);
        else shelfStatus(d.error ||
          'File could not be added to Shelf.', 'bad');
      } catch (e) {
        shelfStatus('File could not be added to Shelf: ' +
          e.message, 'bad');
      }
      setProgress(Math.round((i + 1) * 100 / list.length));
    }
    setProgress(null);
    if (list.length)
      shelfStatus('Added to Shelf ✓', 'good');
  }
  document.querySelector('#shelfPlusBtn')
    ?.addEventListener('click', async () => {
      const invoke = window.__TAURI__?.core?.invoke;
      if (invoke) {
        try {
          const paths = await invoke('pick_files');
          (paths || []).slice().reverse().forEach((path) => {
            const name = String(path).split(/[\\/]/).pop();
            addItem(path, name, false, 0);
          });
          if (paths && paths.length) {
            shelfStatus('Added to Shelf ✓', 'good');
            checkMissing();
          }
          return;
        } catch { /* picker na chale to file input */ }
      }
      if (filePick) { filePick.value = ''; filePick.click(); }
    });
  if (filePick) filePick.onchange = (e) =>
    addFiles(e.target.files || []);

  // File drag karne par Shelf khule (auto-open nahi);
  // Shelf off ho to drag par bhi nahi khule. Phone
  // storage ke andar wala drag (text) Shelf nahi kholta.
  const hasFiles = (e) => !!(
    e.dataTransfer &&
    [...(e.dataTransfer.types || [])].includes('Files'));
  // v1.0.9 final (rn): left panel ke Phone/PC card par
  // drop = seedha usi device ko bhejo (neeche wala
  // card-drop handler), Shelf beech me na aaye.
  const overDeviceCard = (e) => !!(
    e.target && e.target.closest &&
    e.target.closest('#dashDevPhone,#dashDevPc'));
  document.addEventListener('dragenter', (e) => {
    if (!hasFiles(e) || !shelfOn()) return;
    if (overDeviceCard(e)) return;
    e.preventDefault();
    openShelf();
    panel.classList.add('shelf-drag-over');
  });
  document.addEventListener('dragover', (e) => {
    if (!hasFiles(e) || !shelfOn()) return;
    if (overDeviceCard(e)) return;
    e.preventDefault();
    e.dataTransfer.dropEffect = 'copy';
    panel.classList.add('shelf-drag-over');
  });
  document.addEventListener('dragleave', (e) => {
    if (e.relatedTarget) return;
    panel.classList.remove('shelf-drag-over');
  });
  document.addEventListener('drop', async (e) => {
    if (!hasFiles(e)) return;
    // Phone/PC card par drop card wala handler lega.
    if (overDeviceCard(e)) return;
    panel.classList.remove('shelf-drag-over');
    if (!shelfOn()) return;
    // PC card par storage-drag wala purana rasta apna
    // kaam kare; asal file drop Shelf me jaye.
    if (window._storageDrag) return;
    e.preventDefault();
    e.stopPropagation();
    openShelf();
    const files = [];
    const entries = [...(e.dataTransfer.items || [])]
      .map((i) => i.webkitGetAsEntry &&
        i.webkitGetAsEntry()).filter(Boolean);
    const walk = async (entry) => {
      if (entry.isFile) {
        await new Promise((resolve) =>
          entry.file((f) => { files.push(f); resolve(); },
            resolve));
      } else if (entry.isDirectory) {
        const reader = entry.createReader();
        const batch = await new Promise((resolve) =>
          reader.readEntries(resolve, () => resolve([])));
        for (const child of batch) await walk(child);
      }
    };
    if (entries.length) {
      for (const entry of entries) await walk(entry);
    } else {
      files.push(...(e.dataTransfer.files || []));
    }
    if (files.length) addFiles(files.reverse());
  }, true);

  // Bottom handle se resize (height ke saath width bhi
  // thodi badle, window ke andar rahe).
  const handle = document.querySelector('#shelfResize');
  if (handle) {
    let drag = null;
    handle.addEventListener('pointerdown', (e) => {
      e.preventDefault();
      drag = { y: e.clientY,
        h: panel.getBoundingClientRect().height,
        w: panel.getBoundingClientRect().width };
      handle.setPointerCapture?.(e.pointerId);
    });
    handle.addEventListener('pointermove', (e) => {
      if (!drag) return;
      const dh = drag.y - e.clientY;
      const h = Math.min(window.innerHeight - 24,
        Math.max(260, Math.round(drag.h + dh)));
      const w = Math.min(window.innerWidth - 24, 520,
        Math.max(300, Math.round(drag.w + dh * 0.5)));
      panel.style.height = h + 'px';
      panel.style.width = w + 'px';
    });
    const end = () => { drag = null; };
    handle.addEventListener('pointerup', end);
    handle.addEventListener('pointercancel', end);
  }

  // rn: Shelf press karke drag/move ho (head pakad kar),
  // bottom-right corner se chhota-bada ho.
  const head = panel.querySelector('.shelf-head');
  if (head) {
    let mv = null;
    head.addEventListener('pointerdown', (e) => {
      if (e.target.closest('button')) return;
      const r = panel.getBoundingClientRect();
      mv = { x: e.clientX - r.left, y: e.clientY - r.top };
      panel.style.left = r.left + 'px';
      panel.style.top = r.top + 'px';
      panel.style.right = 'auto';
      panel.style.bottom = 'auto';
      head.setPointerCapture?.(e.pointerId);
    });
    head.addEventListener('pointermove', (e) => {
      if (!mv) return;
      const w = panel.offsetWidth, h = panel.offsetHeight;
      panel.style.left = Math.min(
        window.innerWidth - 60,
        Math.max(-w + 80, e.clientX - mv.x)) + 'px';
      panel.style.top = Math.min(
        window.innerHeight - 50,
        Math.max(0, e.clientY - mv.y)) + 'px';
      void h;
    });
    const endMv = () => { mv = null; };
    head.addEventListener('pointerup', endMv);
    head.addEventListener('pointercancel', endMv);
  }
  const corner = document.querySelector(
    '#shelfCornerResize');
  if (corner) {
    let rz = null;
    corner.addEventListener('pointerdown', (e) => {
      e.preventDefault(); e.stopPropagation();
      const r = panel.getBoundingClientRect();
      rz = { x: e.clientX, y: e.clientY,
        w: r.width, h: r.height };
      corner.setPointerCapture?.(e.pointerId);
    });
    corner.addEventListener('pointermove', (e) => {
      if (!rz) return;
      panel.style.width = Math.min(
        window.innerWidth - 16,
        Math.max(280, rz.w + e.clientX - rz.x)) + 'px';
      panel.style.height = Math.min(
        window.innerHeight - 16,
        Math.max(240, rz.h + e.clientY - rz.y)) + 'px';
    });
    const endRz = () => { rz = null; };
    corner.addEventListener('pointerup', endRz);
    corner.addEventListener('pointercancel', endRz);
  }
  // rn: file shake karne par Shelf khule (Mac + PC).
  // Drag ke dauraan tez disha-badal (shake) ginna:
  // 700ms me 3 baar direction reverse = shake.
  let shakePts = [];
  document.addEventListener('dragover', (e) => {
    if (!hasFiles(e) || !shelfOn()) return;
    if (overDeviceCard(e)) return;
    const now = Date.now();
    shakePts.push({ x: e.clientX, t: now });
    shakePts = shakePts.filter((q) => now - q.t < 700);
    let reversals = 0, lastDir = 0;
    for (let i = 1; i < shakePts.length; i++) {
      const dx = shakePts[i].x - shakePts[i - 1].x;
      if (Math.abs(dx) < 14) continue;
      const dir = dx > 0 ? 1 : -1;
      if (lastDir && dir !== lastDir) reversals++;
      lastDir = dir;
    }
    if (reversals >= 3) {
      shakePts = [];
      openShelf();
      panel.classList.add('shelf-drag-over');
    }
  });

  load();
  save(); // 7 din se purani history saaf
  paint();
})();

// ============================================================
// Card par drop = usi device ko bhejo (rn, 1.0.9 final):
// Browser (ya kahin se bhi) file/photo/text drag karke
// left panel ke connected Phone/PC card par drop karo to
// wahi cheez SIRF usi device ko jaati hai, progress/
// success/failure transfer bar + Live Activity + toast
// me dikhta hai. Disconnected card drop accept hi nahi
// karta (red outline + saaf message, kuch nahi bheja
// jata). Existing send API hi use hoti hai: Phone =
// sendFilesToPhone (/api/local/upload), dusra computer =
// /api/local/shelf-add + /api/local/shelf-send
// {target:'pc'} (server bhi target + connection pakka
// check karta hai, galat device kabhi nahi). Text/link
// .txt file bankar jaata hai; photo URL se download na
// ho paye (site CORS roke) to link wali .txt jaati hai
// aur message me saaf likha aata hai. Phone storage ke
// andar wala purana drag (_storageDrag) isse alag hai,
// uska purana rasta waisa hi chalta hai.
// ============================================================
(() => {
  const cards = [
    { el: document.querySelector('#dashDevPhone'),
      target: 'phone' },
    { el: document.querySelector('#dashDevPc'),
      target: 'pc' },
  ].filter((c) => c.el);
  if (!cards.length) return;
  let sending = false;
  const isWin = () =>
    /windows/i.test(navigator.userAgent || '') ||
    !!(state && state.computer &&
       state.computer.platform === 'windows');
  const label = (t) => t === 'phone' ? 'Phone'
    : (isWin() ? 'Mac' : 'Windows PC');
  const connected = (t) => t === 'phone'
    ? !!(state && state.connected)
    : !!(state && state.pcConnected);
  const usable = (e) => {
    const types = [...((e.dataTransfer &&
      e.dataTransfer.types) || [])];
    return types.some((t) => ['Files', 'text/plain',
      'text/uri-list', 'text/html'].includes(t));
  };
  const stamp = () => {
    const d = new Date();
    const p = (n) => String(n).padStart(2, '0');
    return d.getFullYear() + '-' + p(d.getMonth() + 1) +
      '-' + p(d.getDate()) + ' ' + p(d.getHours()) +
      p(d.getMinutes()) + p(d.getSeconds());
  };
  const textFile = (base, text) => new File([text],
    base + ' ' + stamp() + '.txt',
    { type: 'text/plain' });
  async function fetchAsFile(url) {
    const r = await fetch(url);
    if (!r.ok) throw new Error('download failed');
    const blob = await r.blob();
    if (!blob.size ||
        /^text\/html/i.test(blob.type || ''))
      throw new Error('not a photo');
    let name = '';
    try {
      name = decodeURIComponent(new URL(url).pathname
        .split('/').filter(Boolean).pop() || '');
    } catch { /* data: URL — naam neeche banta hai */ }
    name = name.replace(/[\\/:*?"<>|]/g, '_').trim();
    if (!/\.[a-z0-9]{2,5}$/i.test(name)) {
      const ext = { 'image/png': 'png',
        'image/jpeg': 'jpg', 'image/gif': 'gif',
        'image/webp': 'webp', 'image/bmp': 'bmp',
        'image/svg+xml': 'svg',
        'image/avif': 'avif' }[blob.type] || 'jpg';
      name = (name || 'Dropped photo') + '.' + ext;
    }
    return new File([blob], name,
      { type: blob.type || 'image/jpeg' });
  }
  // Drop payload -> [{file,path}] (+ note agar photo ki
  // jagah link gaya ho). File/folder pehle, phir photo
  // URL, phir link/text.
  async function collectItems(dt) {
    const items = [];
    const entries = [...(dt.items || [])]
      .map((i) => i.webkitGetAsEntry &&
        i.webkitGetAsEntry()).filter(Boolean);
    if (entries.length) {
      const walk = async (entry, rel) => {
        if (entry.isFile) {
          await new Promise((resolve) =>
            entry.file((f) => {
              items.push({ file: f, path: rel
                ? rel + '/' + f.name : f.name });
              resolve();
            }, resolve));
        } else if (entry.isDirectory) {
          const reader = entry.createReader();
          let batch;
          do {
            batch = await new Promise((resolve) =>
              reader.readEntries(resolve,
                () => resolve([])));
            for (const child of batch)
              await walk(child, rel
                ? rel + '/' + entry.name : entry.name);
          } while (batch.length);
        }
      };
      for (const entry of entries) await walk(entry, '');
    }
    if (!items.length && dt.files && dt.files.length)
      items.push(...[...dt.files]
        .map((f) => ({ file: f, path: f.name })));
    if (items.length) return { items, note: '' };
    const html = dt.getData('text/html') || '';
    const uri = (dt.getData('text/uri-list') || '')
      .split(/\r?\n/).map((s) => s.trim())
      .find((s) => s && !s.startsWith('#')) || '';
    const plain = (dt.getData('text/plain') || '').trim();
    let imgSrc = '';
    let htmlText = '';
    if (html) {
      const doc = new DOMParser()
        .parseFromString(html, 'text/html');
      imgSrc = doc.querySelector('img')
        ?.getAttribute('src') || '';
      htmlText = (doc.body?.textContent || '').trim();
    }
    const url = imgSrc || uri ||
      (/^https?:\/\/\S+$/.test(plain) ? plain : '');
    const looksImage = !!imgSrc ||
      /\.(png|jpe?g|gif|webp|bmp|svg|avif)(\?|#|$)/i
        .test(url);
    if (url && looksImage) {
      try {
        const file = await fetchAsFile(url);
        return { items: [{ file, path: file.name }],
          note: '' };
      } catch {
        const f = textFile('Dropped link', url);
        return { items: [{ file: f, path: f.name }],
          note: 'Photo download was blocked by the ' +
            'site, so its link was sent instead. ' };
      }
    }
    const text = plain || htmlText || uri;
    if (text) {
      const f = textFile(
        url && text === url ? 'Dropped link'
          : 'Dropped text', text);
      return { items: [{ file: f, path: f.name }],
        note: '' };
    }
    return { items: [], note: '' };
  }
  // Dusre computer ko bhejna: pehle file is computer par
  // shelf-add se rakho (upload progress ke saath), phir
  // shelf-send target:'pc' — server connection dobara
  // check karta hai, disconnected ho to kuch nahi jaata.
  function shelfAdd(file, onProgress) {
    return new Promise((resolve, reject) => {
      const xhr = new XMLHttpRequest();
      activeTransferXhr = xhr;
      xhr.open('POST', '/api/local/shelf-add');
      xhr.setRequestHeader('x-file-name',
        encodeURIComponent(file.name));
      xhr.upload.onprogress = (ev) => {
        if (ev.lengthComputable && ev.total)
          onProgress(ev.loaded / ev.total);
      };
      xhr.onload = () => {
        let d = {};
        try { d = JSON.parse(xhr.responseText); }
        catch { /* neeche wala error chalega */ }
        if (xhr.status >= 200 && xhr.status < 300 &&
            d.ok && d.path) resolve(d.path);
        else reject(new Error(d.error ||
          'File could not be prepared for sending'));
      };
      xhr.onerror = () =>
        reject(new Error('Could not send ' + file.name));
      xhr.onabort = () =>
        reject(new Error('Transfer cancelled'));
      xhr.send(file);
    });
  }
  async function sendItemsToPc(items) {
    transferCancelled = false;
    let sent = 0;
    const failed = [];
    for (let i = 0; i < items.length; i++) {
      const { file } = items[i];
      if (transferCancelled) {
        failed.push('Transfer cancelled');
        break;
      }
      if (!connected('pc')) {
        failed.push(label('pc') +
          ' disconnected — remaining file(s) not sent');
        break;
      }
      const show = (frac) => {
        const p = Math.min(100, Math.round(
          (i + frac) * 100 / items.length));
        status('Sending ' + (i + 1) + '/' +
          items.length + ': ' + file.name +
          ' (' + p + '%)');
        showLiveEvent('Sending to ' + label('pc') +
          ' ' + p + '%', (i + 1) + '/' + items.length +
          ' · ' + file.name, true, true);
      };
      show(0);
      try {
        const path = await shelfAdd(file, show);
        if (transferCancelled)
          throw new Error('Transfer cancelled');
        if (!connected('pc'))
          throw new Error(label('pc') +
            ' disconnected — file not sent');
        const d = await post('/api/local/shelf-send',
          { target: 'pc', paths: [path] });
        if (!d.ok)
          throw new Error(d.error || 'Could not send');
        sent += 1;
      } catch (err) {
        failed.push(file.name + ' (' + err.message + ')');
        if (transferCancelled) break;
      }
    }
    return { sent, failed };
  }
  async function handleDrop(target, dt) {
    if (sending) {
      status('A file is already being sent — ' +
        'wait for it to finish.');
      return;
    }
    if (!connected(target)) {
      status(label(target) +
        ' is not connected, so nothing was sent.');
      showLiveEvent('Not sent', label(target) +
        ' is not connected', false);
      return;
    }
    sending = true;
    try {
      const { items, note } = await collectItems(dt);
      if (!items.length) {
        status('Nothing was dropped that can be sent.');
        return;
      }
      // Photo download me time laga ho aur beech me
      // device disconnect ho gaya ho to wahin ruk jao.
      if (!connected(target)) {
        status(label(target) +
          ' disconnected, so nothing was sent.');
        showLiveEvent('Not sent', label(target) +
          ' disconnected', false);
        return;
      }
      if (window.__mydeskCloseShelf)
        window.__mydeskCloseShelf();
      if (target === 'phone') {
        const ok = await sendFilesToPhone(items);
        if (ok && note) status(note +
          'Sent to Phone — saved in phone Downloads');
      } else {
        const { sent, failed } =
          await sendItemsToPc(items);
        if (sent && !failed.length) {
          status(note + 'Sent ' + sent +
            ' file(s) to ' + label('pc') + ' ✓');
          showLiveEvent('Sent to ' + label('pc') +
            ' 100% ✓', note + sent +
            ' file(s) · saved on ' + label('pc'));
        } else if (sent) {
          status(note + 'Sent ' + sent +
            ' file(s) to ' + label('pc') + ', but: ' +
            failed.join(', '));
          showLiveEvent('Sent to ' + label('pc') +
            ' with errors', failed.join(', '), false);
        } else {
          status('Could not send to ' + label('pc') +
            ': ' + failed.join(', '));
          showLiveEvent('Could not send to ' +
            label('pc'), failed.join(', '), false);
        }
      }
    } finally {
      sending = false;
      activeTransferXhr = null;
    }
  }
  cards.forEach(({ el, target }) => {
    el.addEventListener('dragenter', (e) => {
      if (window._storageDrag || !usable(e)) return;
      if (connected(target)) {
        e.preventDefault();
        el.classList.remove('drop-off');
        el.classList.add('drop-target');
      } else if (!el.classList.contains('drop-off')) {
        el.classList.add('drop-off');
        status(label(target) + ' is not connected — ' +
          'drop will not be accepted. Connect it first.');
      }
    });
    el.addEventListener('dragover', (e) => {
      if (window._storageDrag || !usable(e)) return;
      if (connected(target)) {
        e.preventDefault();
        e.stopPropagation();
        e.dataTransfer.dropEffect = 'copy';
        el.classList.remove('drop-off');
        el.classList.add('drop-target');
      } else {
        // preventDefault nahi = drop accept nahi hoga.
        e.dataTransfer.dropEffect = 'none';
        el.classList.add('drop-off');
      }
    });
    el.addEventListener('dragleave', (e) => {
      if (e.relatedTarget &&
          el.contains(e.relatedTarget)) return;
      el.classList.remove('drop-target', 'drop-off');
    });
    el.addEventListener('drop', (e) => {
      el.classList.remove('drop-target', 'drop-off');
      if (window._storageDrag || !usable(e)) return;
      e.preventDefault();
      e.stopPropagation();
      handleDrop(target, e.dataTransfer);
    });
  });
  document.addEventListener('dragend', () =>
    cards.forEach(({ el }) =>
      el.classList.remove('drop-target', 'drop-off')));
})();
