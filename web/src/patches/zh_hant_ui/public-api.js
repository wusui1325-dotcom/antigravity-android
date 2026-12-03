/**
 * zh_hant_ui/public-api.js - edition default is zh-Hant, with an English override.
 */
function resolveAgyLocale() {
  var saved = null;
  try { saved = localStorage.getItem('ag_locale'); } catch (e) {}
  if (saved === 'en' || saved === 'zh-Hant') return saved;
  var cfg = window.__APP_CONFIG__ || {};
  if (cfg.defaultLocale === 'en' || cfg.defaultLocale === 'zh-Hant') return cfg.defaultLocale;
  return 'zh-Hant';
}

var agyLocale = resolveAgyLocale();
window.__agLocale = agyLocale;
window.__agT = function (text) {
  if (agyLocale !== 'zh-Hant' || text == null) return text;
  return Object.prototype.hasOwnProperty.call(ZH_HANT, text) ? ZH_HANT[text] : text;
};
window.__agSetLocale = function (next) {
  try { localStorage.setItem('ag_locale', next === 'en' ? 'en' : 'zh-Hant'); } catch (e) {}
  window.location.reload();
};

try { document.documentElement.lang = agyLocale === 'en' ? 'en' : 'zh-Hant'; } catch (e) {}

if (agyLocale === 'zh-Hant') {
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', installTranslator);
  } else {
    installTranslator();
  }
}
