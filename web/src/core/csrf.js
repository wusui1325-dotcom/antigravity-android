/**
 * core/csrf.js - CSRF token resolution and cookie/localStorage sync.
 *
 * Sources (first hit wins): explicit global, meta tag, generated fallback.
 * Publishes `csrfToken`/`csrf_token` cookies AND keeps localStorage's
 * `agy_session_csrf_token` in sync with the active core session so main.js
 * never sends a stale CSRF token from a previous launch on trajectory/chat RPCs.
 */
function readCsrf() {
  try {
    if (window.__AG_CSRF__) return String(window.__AG_CSRF__);
    var m = document.querySelector('meta[name="csrf-token"], meta[name="csrfToken"]');
    if (m && m.getAttribute('content')) return m.getAttribute('content');
  } catch (e) {}
  return CONFIG.csrfToken || 'agy-standalone-token';
}

function syncCsrf() {
  var token = readCsrf();
  CONFIG.csrfToken = token;
  CONFIG.csrf_token = token;
  try {
    if (window.__APP_CONFIG__) {
      window.__APP_CONFIG__.csrfToken = token;
    }
  } catch (e) {}
  try {
    if (window.localStorage && token && token !== 'agy-standalone-token') {
      window.localStorage.setItem('agy_session_csrf_token', token);
    }
  } catch (e) {}
  try {
    if (document && document.cookie !== undefined) {
      document.cookie = 'csrfToken=' + token + '; path=/; SameSite=Lax';
      document.cookie = 'csrf_token=' + token + '; path=/; SameSite=Lax';
    }
  } catch (e) {}
  return token;
}

syncCsrf();
