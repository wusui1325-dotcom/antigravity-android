/**
 * patches/zh_hant_i18n/install.js - Zero-blind-spot Traditional Chinese (zh-TW)
 * bootstrap and runtime DOM fallback translator.
 *
 * 1. Forces documentElement.lang = 'zh-TW' and window.__APP_CONFIG__.locale = 'zh-TW'
 *    before main.js initializes its i18n loader.
 * 2. Runs a lightweight, requestAnimationFrame-batched MutationObserver that
 *    translates any remaining hardcoded English UI labels, buttons, placeholders,
 *    and aria-labels that bypass chrome.i18n.getMessage, while strictly pruning
 *    code blocks, editors, terminal output, and user-editable subtrees via
 *    TreeWalker NodeFilter.FILTER_REJECT.
 */
(function () {
  var global = typeof window !== 'undefined' ? window : globalThis;
  if (global.__AG_ZH_HANT_INSTALLED__) return;
  global.__AG_ZH_HANT_INSTALLED__ = true;

  var doc = global.document;
  if (doc && doc.documentElement) {
    doc.documentElement.lang = 'zh-TW';
  }
  try {
    global.__APP_CONFIG__ = Object.assign({ locale: 'zh-TW' }, global.__APP_CONFIG__ || {});
  } catch (_) {}

  // Exact-match UI string fallback dictionary for hardcoded English labels
  // that are not routed through i18n/zh-TW.json.
  var EXACT_MAP = {
    'Desktop Mode': '桌面模式',
    'Use desktop viewport and user agent for the workspace': '使用桌面版檢視與 User-Agent 顯示工作區',
    'Jetski Web': 'Antigravity',
    'Loading...': '載入中…',
    'Loading': '載入中',
    'New Chat': '新對話',
    'New Conversation': '新對話',
    'New Thread': '新對話串',
    'New Workspace': '新工作區',
    'Open Workspace': '開啟工作區',
    'Open Folder': '開啟資料夾',
    'Recent Workspaces': '最近的工作區',
    'Search': '搜尋',
    'Search...': '搜尋…',
    'Settings': '設定',
    'Appearance': '外觀',
    'General': '一般',
    'Account': '帳戶',
    'Sign in': '登入',
    'Sign In': '登入',
    'Sign out': '登出',
    'Sign Out': '登出',
    'Send': '送出',
    'Stop': '停止',
    'Cancel': '取消',
    'Confirm': '確認',
    'Close': '關閉',
    'Save': '儲存',
    'Delete': '刪除',
    'Rename': '重新命名',
    'Edit': '編輯',
    'Copy': '複製',
    'Copied': '已複製',
    'Copied!': '已複製！',
    'Paste': '貼上',
    'Retry': '重試',
    'Refresh': '重新整理',
    'Reload': '重新載入',
    'Back': '返回',
    'Next': '下一步',
    'Done': '完成',
    'Apply': '套用',
    'Reset': '重設',
    'Clear': '清除',
    'Accept': '接受',
    'Accept All': '全部接受',
    'Reject': '拒絕',
    'Reject All': '全部拒絕',
    'Allow': '允許',
    'Allow Once': '僅允許一次',
    'Always Allow': '一律允許',
    'Deny': '拒絕',
    'Approve': '核准',
    'Run': '執行',
    'Run Command': '執行指令',
    'Terminal': '終端機',
    'Files': '檔案',
    'Changes': '變更',
    'Diff': '差異',
    'History': '歷史紀錄',
    'Models': '模型',
    'Model': '模型',
    'Tools': '工具',
    'Extensions': '擴充功能',
    'Plugins': '外掛程式',
    'Skills': '技能',
    'Rules': '規則',
    'Workflows': '工作流程',
    'MCP Servers': 'MCP 伺服器',
    'Knowledge': '知識庫',
    'Memory': '記憶',
    'Artifacts': '產出物',
    'Browser': '瀏覽器',
    'Preview': '預覽',
    'Theme': '主題',
    'System': '跟隨系統',
    'Light': '淺色',
    'Dark': '深色',
    'Font': '字型',
    'Font Size': '字體大小',
    'Language': '語言',
    'Notifications': '通知',
    'Privacy': '隱私權',
    'About': '關於',
    'Help': '說明',
    'Feedback': '意見回饋',
    'Shortcuts': '快捷鍵',
    'Keyboard Shortcuts': '鍵盤快捷鍵',
    'Check for Updates': '檢查更新',
    'Update Available': '有可用的更新',
    'Download': '下載',
    'Upload': '上傳',
    'Attach': '附加',
    'Attach File': '附加檔案',
    'Ask anything...': '輸入任何問題…',
    'Ask anything': '輸入任何問題',
    'Type a message...': '輸入訊息…',
    'Write a message...': '輸入訊息…',
    'Send a message...': '傳送訊息…',
    'Press Enter to send': '按 Ctrl/Cmd+Enter 或點擊送出',
    'Enter to send': 'Ctrl/Cmd+Enter 送出',
    'Shift+Enter for new line': 'Enter 換行',
    'Thinking...': '思考中…',
    'Thinking': '思考中',
    'Thought': '已思考',
    'Generating...': '產生中…',
    'Working...': '處理中…',
    'Running...': '執行中…',
    'Connecting...': '連線中…',
    'Reconnecting...': '重新連線中…',
    'Connected': '已連線',
    'Disconnected': '已中斷連線',
    'Offline': '離線',
    'Online': '線上',
    'No results found': '找不到結果',
    'No results': '無結果',
    'Show more': '顯示更多',
    'Show less': '顯示較少',
    'Expand': '展開',
    'Collapse': '收合',
    'More options': '更多選項',
    'Copy code': '複製程式碼',
    'Copy Logs': '複製日誌',
    'Save Logs': '儲存日誌'
  };

  var SKIP_TAGS = {
    SCRIPT: 1, STYLE: 1, CODE: 1, PRE: 1, TEXTAREA: 1,
    NOSCRIPT: 1, SVG: 1, MATH: 1, KBD: 1, SAMP: 1, VAR: 1
  };

  function isSkippedElement(el) {
    if (!el || el.nodeType !== 1) return false;
    if (SKIP_TAGS[el.tagName]) return true;
    if (el.isContentEditable) return true;
    var cls = el.className;
    if (typeof cls === 'string' && cls.length > 0 && (
      cls.indexOf('monaco-editor') !== -1 ||
      cls.indexOf('cm-editor') !== -1 ||
      cls.indexOf('xterm') !== -1 ||
      cls.indexOf('prism-code') !== -1 ||
      cls.indexOf('diff-line') !== -1
    )) {
      return true;
    }
    return false;
  }

  function isSkippedNode(node) {
    var el = node.nodeType === 1 ? node : node.parentElement;
    while (el && el !== doc.body) {
      if (isSkippedElement(el)) return true;
      el = el.parentElement;
    }
    return false;
  }

  var WALKER_FILTER = {
    acceptNode: function (node) {
      if (node.nodeType === 1) {
        // FILTER_REJECT (2) prunes the entire subtree (code/terminal/editor/SVG)
        return isSkippedElement(node) ? 2 : 1;
      }
      return 1;
    }
  };

  function translateElementAttrs(el) {
    if (!el || el.nodeType !== 1 || SKIP_TAGS[el.tagName]) return;
    var attrs = ['placeholder', 'aria-label', 'title'];
    for (var i = 0; i < attrs.length; i++) {
      var a = attrs[i];
      var v = el.getAttribute(a);
      if (v && Object.prototype.hasOwnProperty.call(EXACT_MAP, v)) {
        el.setAttribute(a, EXACT_MAP[v]);
      }
    }
  }

  function translateTree(root) {
    if (!root || isSkippedNode(root)) return;
    if (root.nodeType === 3) {
      var raw = root.nodeValue;
      if (!raw) return;
      var trimmed = raw.trim();
      if (trimmed && Object.prototype.hasOwnProperty.call(EXACT_MAP, trimmed)) {
        root.nodeValue = raw.replace(trimmed, EXACT_MAP[trimmed]);
      }
      return;
    }
    if (root.nodeType !== 1) return;
    translateElementAttrs(root);

    var walker = doc.createTreeWalker(root, 5 /* SHOW_ELEMENT | SHOW_TEXT */, WALKER_FILTER);
    var cur = walker.nextNode();
    while (cur) {
      if (cur.nodeType === 1) {
        translateElementAttrs(cur);
      } else if (cur.nodeType === 3) {
        var text = cur.nodeValue;
        if (text) {
          var t = text.trim();
          if (t && Object.prototype.hasOwnProperty.call(EXACT_MAP, t)) {
            cur.nodeValue = text.replace(t, EXACT_MAP[t]);
          }
        }
      }
      cur = walker.nextNode();
    }
  }

  var pending = new Set();
  var rafScheduled = false;

  function flush() {
    rafScheduled = false;
    pending.forEach(function (node) {
      try { translateTree(node); } catch (_) {}
    });
    pending.clear();
  }

  function schedule(node) {
    if (!node || isSkippedNode(node)) return;
    pending.add(node);
    if (!rafScheduled) {
      rafScheduled = true;
      (global.requestAnimationFrame || setTimeout)(flush, 16);
    }
  }

  function startObserver() {
    if (!doc || !doc.body) return;
    translateTree(doc.body);
    if (typeof MutationObserver === 'undefined') return;
    var obs = new MutationObserver(function (mutations) {
      for (var i = 0; i < mutations.length; i++) {
        var m = mutations[i];
        if (m.type === 'childList') {
          for (var j = 0; j < m.addedNodes.length; j++) {
            schedule(m.addedNodes[j]);
          }
        } else if (m.type === 'characterData') {
          schedule(m.target);
        }
      }
    });
    obs.observe(doc.body, { childList: true, subtree: true, characterData: true });
  }

  if (doc) {
    if (doc.readyState === 'loading') {
      doc.addEventListener('DOMContentLoaded', startObserver, { once: true });
    } else {
      startObserver();
    }
  }
})();

