// MyDesk Plus — Tauri UI shim (the ONLY porting layer).
//
// The Mac UI was written for a same-origin local server and calls
// relative paths like fetch('/api/local/state'). Inside the Tauri
// webview the page origin is tauri://localhost, so those relative
// calls would never reach the Rust backend. This shim points every
// '/api/...' request at the backend's local HTTP server instead:
//
//     http://127.0.0.1:8765
//
// It must load BEFORE app.js and before any inline script that
// talks to the API (index.html update handler, phone.html mirror).
// Nothing else in the UI changes: same features, same markup,
// same relative '/api/...' strings in app.js.
//
// The Rust backend must answer CORS preflights (OPTIONS) and send
// Access-Control-Allow-Origin for the tauri://localhost origin,
// because these requests are cross-origin from the webview.
(function () {
  'use strict';
  var API_BASE = 'http://127.0.0.1:8765';
  window.API_BASE = API_BASE;

  function rewrite(url) {
    return (typeof url === 'string' && url.indexOf('/api/') === 0)
      ? API_BASE + url
      : url;
  }
  // For the rare non-fetch use (img/video/iframe src built from a
  // backend-returned relative URL, e.g. device-file preview).
  window.__mydeskApiUrl = rewrite;

  // fetch('/api/...') — string and Request inputs.
  var origFetch = window.fetch.bind(window);
  window.fetch = function (input, init) {
    if (typeof input === 'string') {
      input = rewrite(input);
    } else if (input && typeof input.url === 'string' &&
               input.url.indexOf('/api/') !== -1) {
      var path = input.url.slice(input.url.indexOf('/api/'));
      input = new Request(API_BASE + path, input);
    }
    return origFetch(input, init);
  };

  // XMLHttpRequest (file upload with progress in app.js).
  var origOpen = XMLHttpRequest.prototype.open;
  XMLHttpRequest.prototype.open = function (method, url) {
    arguments[1] = rewrite(url);
    return origOpen.apply(this, arguments);
  };

  // navigator.sendBeacon cannot do a CORS preflight, and the
  // phone.html stop beacon sends an application/json body, so a
  // cross-origin beacon to the backend would be blocked silently.
  // Returning false makes phone.html fall back to its existing
  // fetch(..., { keepalive: true }) path, which can preflight.
  if (navigator.sendBeacon) {
    var origBeacon = navigator.sendBeacon.bind(navigator);
    navigator.sendBeacon = function (url, data) {
      if (typeof url === 'string' && url.indexOf('/api/') === 0)
        return false;
      return origBeacon(url, data);
    };
  }
})();
