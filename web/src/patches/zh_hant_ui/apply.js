/**
 * zh_hant_ui/apply.js - translate chrome text without touching editors or file names.
 */
var ZH_SKIP = {
  SCRIPT: 1, STYLE: 1, TEXTAREA: 1, INPUT: 1, CODE: 1, PRE: 1, NOSCRIPT: 1
};

function zhLookup(text) {
  if (!text || text.length > 180) return null;
  var lead = text.match(/^\s*/)[0];
  var trail = text.match(/\s*$/)[0];
  var core = text.slice(lead.length, text.length - trail.length);
  if (!core || !Object.prototype.hasOwnProperty.call(ZH_HANT, core)) return null;
  var mapped = ZH_HANT[core];
  if (!mapped || mapped === text) return null;
  return lead + mapped + trail;
}

function zhClassName(el) {
  if (!el || el.nodeType !== 1) return '';
  var cls = el.className;
  return typeof cls === 'string' ? cls : '';
}

function zhBlocked(el) {
  var depth = 0;
  while (el && depth < 8) {
    if (el.nodeType === 1) {
      if (ZH_SKIP[el.tagName]) return true;
      if (el.getAttribute) {
        var role = el.getAttribute('role');
        if (role === 'textbox' || el.getAttribute('contenteditable') === 'true') return true;
      }
      if (/monaco|cm-editor|cm-content|xterm|terminal-view|file-tree|filetree/i.test(zhClassName(el))) {
        return true;
      }
    }
    el = el.parentElement;
    depth++;
  }
  return false;
}

function zhChrome(el) {
  var depth = 0;
  while (el && depth < 4) {
    if (el.nodeType === 1) {
      var tag = el.tagName;
      if (tag === 'BUTTON' || tag === 'A' || tag === 'LABEL' || tag === 'OPTION'
          || tag === 'SUMMARY' || tag === 'H1' || tag === 'H2' || tag === 'H3'
          || tag === 'H4' || tag === 'TH') {
        return true;
      }
      var role = el.getAttribute && el.getAttribute('role');
      if (role === 'button' || role === 'menuitem' || role === 'tab' || role === 'option'
          || role === 'heading' || role === 'dialog' || role === 'switch' || role === 'menuitemradio') {
        return true;
      }
      if (/menu|title|header|label|setting|tab|dialog|toast|banner|sidebar|toolbar/i.test(zhClassName(el))) {
        return true;
      }
    }
    el = el.parentElement;
    depth++;
  }
  return false;
}

function zhShouldTranslate(node, core) {
  if (zhBlocked(node.parentElement)) return false;
  if (zhChrome(node.parentElement)) return true;
  return core.indexOf(' ') >= 0 && core.length >= 8;
}

function zhTranslateNode(node) {
  if (!node || node.nodeType !== 3) return;
  var core = node.nodeValue ? node.nodeValue.trim() : '';
  if (!core || !zhShouldTranslate(node, core)) return;
  var mapped = zhLookup(node.nodeValue);
  if (mapped && mapped !== node.nodeValue) node.nodeValue = mapped;
}

function zhTranslateAttrs(el) {
  if (!el || el.nodeType !== 1 || zhBlocked(el)) return;
  var attrs = ['placeholder', 'aria-label', 'title'];
  for (var i = 0; i < attrs.length; i++) {
    var name = attrs[i];
    var value = el.getAttribute && el.getAttribute(name);
    var mapped = zhLookup(value);
    if (mapped && mapped !== value) el.setAttribute(name, mapped.trim());
  }
}

function zhWalk(node) {
  if (!node || zhApplying) return;
  if (node.nodeType === 3) {
    zhTranslateNode(node);
    return;
  }
  if (node.nodeType !== 1) return;
  if (ZH_SKIP[node.tagName] || node.id === 'agy-drive-root') return;
  zhTranslateAttrs(node);
  var kids = node.childNodes;
  for (var i = 0; i < kids.length; i++) zhWalk(kids[i]);
}

var zhApplying = false;

function zhApplyTree(root) {
  if (!root || zhApplying) return;
  zhApplying = true;
  try {
    zhWalk(root);
  } finally {
    zhApplying = false;
  }
}

function installTranslator() {
  var root = document.getElementById('root') || document.body;
  zhApplyTree(root);
  if (typeof MutationObserver !== 'function') return;
  var queued = false;
  var pending = [];
  var observer = new MutationObserver(function (records) {
    if (zhApplying) return;
    for (var r = 0; r < records.length; r++) pending.push(records[r]);
    if (queued) return;
    queued = true;
    setTimeout(function () {
      queued = false;
      var batch = pending;
      pending = [];
      zhApplying = true;
      try {
        for (var i = 0; i < batch.length; i++) {
          var record = batch[i];
          if (record.type === 'characterData') zhTranslateNode(record.target);
          else if (record.type === 'attributes') zhTranslateAttrs(record.target);
          else {
            var added = record.addedNodes;
            for (var n = 0; n < added.length; n++) zhWalk(added[n]);
          }
        }
      } finally {
        zhApplying = false;
      }
    }, 30);
  });
  observer.observe(root, {
    subtree: true,
    childList: true,
    characterData: true,
    attributes: true,
    attributeFilter: ['placeholder', 'aria-label', 'title']
  });
}
