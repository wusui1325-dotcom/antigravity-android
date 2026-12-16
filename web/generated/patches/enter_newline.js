/**
 * patches/enter_newline/install.js - Prevent Enter from immediately sending messages.
 *
 * On Android soft keyboards and CJK IMEs, pressing Enter frequently fires
 * submit instead of inserting a newline. This patch:
 *   1. Defaults window.__AG_ENTER_NEWLINE__ to true (persisted in localStorage
 *      under 'ag_enter_newline' and configurable in Appearance settings).
 *   2. Coordinates with the patched Lexical KEY_ENTER_COMMAND handler in main.js
 *      so plain Enter inserts a newline while Ctrl/Cmd+Enter or the Send button
 *      submits.
 *   3. Guards plain <textarea> inputs and CJK IME composition (isComposing /
 *      keyCode 229) in the capture phase so Enter never triggers accidental
 *      submissions outside Lexical either.
 */
(function () {
  var global = typeof window !== 'undefined' ? window : globalThis;
  if (global.__AG_ENTER_NEWLINE_INSTALLED__) return;
  global.__AG_ENTER_NEWLINE_INSTALLED__ = true;

  var STORAGE_KEY = 'ag_enter_newline';

  function readEnabled() {
    try {
      var v = global.localStorage && global.localStorage.getItem(STORAGE_KEY);
      return v === null ? true : v === 'true';
    } catch (_) {
      return true;
    }
  }

  function writeEnabled(val) {
    var enabled = !!val;
    global.__AG_ENTER_NEWLINE__ = enabled;
    try {
      if (global.localStorage) {
        global.localStorage.setItem(STORAGE_KEY, String(enabled));
      }
    } catch (_) {}
    return enabled;
  }

  global.__AG_ENTER_NEWLINE__ = readEnabled();
  global.__agEnterNewline = {
    isEnabled: function () { return global.__AG_ENTER_NEWLINE__ !== false; },
    setEnabled: writeEnabled
  };

  function isComposingEvent(e) {
    return !!(e && (e.isComposing || e.keyCode === 229 || e.which === 229));
  }

  // Track IME composition state explicitly for older Android WebViews where
  // KeyboardEvent.isComposing can lag behind compositionstart/compositionend.
  var composing = false;
  var doc = global.document;
  if (!doc) return;

  doc.addEventListener('compositionstart', function () { composing = true; }, true);
  doc.addEventListener('compositionend', function () {
    setTimeout(function () { composing = false; }, 0);
  }, true);

  // Capture-phase guard for non-Lexical <textarea> chat inputs and IME commits.
  doc.addEventListener('keydown', function (e) {
    if (!e || (e.key !== 'Enter' && e.keyCode !== 13 && e.keyCode !== 229)) return;

    // Never allow a keydown during CJK IME composition to submit.
    if (composing || isComposingEvent(e)) {
      if (e.key === 'Enter' || e.keyCode === 13) {
        e.stopPropagation();
      }
      return;
    }

    if (global.__AG_ENTER_NEWLINE__ === false) return;

    var target = e.target;
    if (!target || !target.tagName) return;
    var tag = target.tagName.toUpperCase();

    // Plain <textarea>: block app-level Enter-to-submit listeners unless
    // Ctrl/Cmd+Enter is pressed; let the browser's default newline proceed.
    if (tag === 'TEXTAREA') {
      if (e.ctrlKey || e.metaKey) return;
      e.stopPropagation();
      return;
    }
  }, true);
})();

