#!/usr/bin/env node
/**
 * Checks the Traditional Chinese dictionary: every entry is a real translation,
 * values are not also keys, and the Drive panel calls the native bridge.
 */
'use strict';

const fs = require('fs');
const path = require('path');
const vm = require('vm');

const root = path.join(__dirname, '..');
const dictSrc = fs.readFileSync(path.join(root, 'src/patches/zh_hant_ui/dictionary.js'), 'utf8');
const panelSrc = fs.readFileSync(path.join(root, 'src/patches/drive_workspace/panel.js'), 'utf8');
const bridgeSrc = fs.readFileSync(
  path.join(root, '../app/src/main/java/com/agy/bridge/AndroidBridge.java'), 'utf8');

const ctx = { window: {}, document: { documentElement: {} } };
vm.runInNewContext(dictSrc + '\nthis.ZH_HANT = ZH_HANT;', ctx);
const dict = ctx.ZH_HANT;
const keys = Object.keys(dict);
if (keys.length < 200) {
  throw new Error('dictionary too small: ' + keys.length);
}
const cjk = /[\u4e00-\u9fff]/;
keys.forEach((key) => {
  const value = dict[key];
  if (typeof value !== 'string' || !value.trim()) {
    throw new Error('empty translation for ' + key);
  }
  if (value === key) {
    throw new Error('untranslated key ' + key);
  }
  if (!cjk.test(value)) {
    throw new Error('translation has no Traditional Chinese text: ' + key + ' -> ' + value);
  }
  if (Object.prototype.hasOwnProperty.call(dict, value)) {
    throw new Error('translation collides with a key: ' + value);
  }
});

['driveGetState', 'driveStartSignIn', 'driveSignOut', 'driveListWorkspaces',
  'driveBrowse', 'driveCreateWorkspace', 'driveOpenWorkspace', 'driveSync',
  'driveClearActive'].forEach((name) => {
  if (!bridgeSrc.includes(name)) throw new Error('AndroidBridge missing ' + name);
});
['driveStartSignIn', 'driveOpenWorkspace', 'driveSync', 'driveClearActive',
  'showOpenDialog'].forEach((name) => {
  if (!panelSrc.includes(name)) throw new Error('drive panel missing ' + name);
});
if (/agy-drive-btn|agyDriveInstallButton/.test(panelSrc)) {
  throw new Error('Drive chrome button is still installed');
}

const home = {
  'Projects': '專案',
  'Unknown Project': '未知專案',
  'No conversations yet': '還沒有對話',
  'Ask anything, @ to mention, / for actions': '輸入任何內容，@ 提及，/ 執行動作',
  'Gemini 4 Neon High': 'Gemini 4 Neon 高階'
};
Object.keys(home).forEach((key) => {
  if (dict[key] !== home[key]) {
    throw new Error('home screen string missing: ' + key + ' -> ' + dict[key]);
  }
});

// The on-device UI stayed English because zhApplyTree set zhApplying and
// zhWalk returned immediately. Replay the home screen and a later React commit.
const observers = [];
let notifyScheduled = false;
function notify(record) {
  observers.forEach((observer) => {
    if (!observer.active) return;
    observer.buf.push(record);
  });
  if (notifyScheduled) return;
  notifyScheduled = true;
  queueMicrotask(() => {
    notifyScheduled = false;
    observers.forEach((observer) => {
      if (!observer.buf.length) return;
      const batch = observer.buf;
      observer.buf = [];
      observer.cb(batch);
    });
  });
}

class TextNode {
  constructor(value) {
    this.nodeType = 3;
    this.parentNode = null;
    this.parentElement = null;
    this.childNodes = [];
    this._value = String(value);
  }
  get nodeValue() { return this._value; }
  set nodeValue(value) {
    this._value = value == null ? '' : String(value);
    notify({ type: 'characterData', target: this });
  }
}

class El {
  constructor(tag) {
    this.nodeType = 1;
    this.tagName = String(tag).toUpperCase();
    this.className = '';
    this.id = '';
    this.attrs = {};
    this.childNodes = [];
    this.parentNode = null;
    this.parentElement = null;
    this.shadowRoot = null;
  }
  getAttribute(name) {
    return Object.prototype.hasOwnProperty.call(this.attrs, name) ? this.attrs[name] : null;
  }
  setAttribute(name, value) {
    this.attrs[name] = String(value);
    notify({ type: 'attributes', target: this, attributeName: name });
  }
  appendChild(child) {
    child.parentNode = this;
    child.parentElement = this;
    this.childNodes.push(child);
    notify({ type: 'childList', target: this, addedNodes: [child] });
    return child;
  }
  get textContent() {
    return this.childNodes.map((node) => (
      node.nodeType === 3 ? node.nodeValue : node.textContent
    )).join('');
  }
  set textContent(value) {
    this.childNodes.length = 0;
    if (value) this.appendChild(new TextNode(value));
  }
}

function findId(node, id) {
  if (!node || node.nodeType !== 1) return null;
  if (node.id === id) return node;
  for (const child of node.childNodes) {
    const found = findId(child, id);
    if (found) return found;
  }
  return null;
}

const documentElement = new El('html');
const body = new El('body');
documentElement.appendChild(body);
const appRoot = new El('div');
appRoot.id = 'root';
body.appendChild(appRoot);

function addText(parent, tag, className, text, attrs) {
  const el = new El(tag);
  if (className) el.className = className;
  if (attrs) Object.keys(attrs).forEach((name) => el.setAttribute(name, attrs[name]));
  el.textContent = text;
  parent.appendChild(el);
  return el;
}

const projects = addText(appRoot, 'h2', 'm-0 text-xs font-medium text-muted-foreground select-none', 'Projects');
const unknown = addText(appRoot, 'div', '', 'Unknown Project');
const empty = addText(appRoot, 'div', '', 'No conversations yet');
const placeholderWrap = new El('div');
placeholderWrap.setAttribute('aria-hidden', 'true');
appRoot.appendChild(placeholderWrap);
const prompt = addText(
  placeholderWrap,
  'p',
  'pointer-events-none absolute left-2 select-none',
  'Ask anything, @ to mention, / for actions'
);
const model = addText(appRoot, 'button', '', 'Gemini 4 Neon High');
const editor = addText(appRoot, 'div', 'monaco-editor', 'Projects');
const fileTree = addText(appRoot, 'div', 'file-tree', 'Unknown Project');
const typed = addText(appRoot, 'div', '', 'Ask anything, @ to mention, / for actions', {
  contenteditable: 'true'
});

const timers = [];
let clock = 0;
function fakeSetTimeout(fn, ms) {
  const timer = { fn, at: clock + (ms || 0) };
  timers.push(timer);
  return timer;
}
function flush(ms) {
  clock += ms;
  let progressed = true;
  while (progressed) {
    progressed = false;
    const due = timers.filter((timer) => timer.at <= clock);
    due.forEach((timer) => {
      const index = timers.indexOf(timer);
      if (index < 0) return;
      timers.splice(index, 1);
      timer.fn();
      progressed = true;
    });
  }
}

const document = {
  readyState: 'complete',
  documentElement,
  body,
  getElementById(id) { return findId(documentElement, id); },
  createElement(tag) { return new El(tag); },
  createTextNode(text) { return new TextNode(text); },
  addEventListener() {}
};

const live = {
  window: {},
  document,
  localStorage: { getItem() { return null; }, setItem() {} },
  MutationObserver: function MutationObserver(cb) {
    this.cb = cb;
    this.buf = [];
    this.active = false;
  },
  setTimeout: fakeSetTimeout,
  clearTimeout() {},
  console
};
live.MutationObserver.prototype.observe = function observe() {
  this.active = true;
  observers.push(this);
};
live.MutationObserver.prototype.disconnect = function disconnect() {
  this.active = false;
};
live.window.document = document;
vm.createContext(live);
vm.runInContext(
  dictSrc + '\n' +
    fs.readFileSync(path.join(root, 'src/patches/zh_hant_ui/apply.js'), 'utf8') + '\n' +
    fs.readFileSync(path.join(root, 'src/patches/zh_hant_ui/public-api.js'), 'utf8'),
  live
);

function assertText(node, expected, label) {
  if (node.textContent !== expected) {
    throw new Error(label + ' rendered ' + JSON.stringify(node.textContent) + ', expected ' + JSON.stringify(expected));
  }
}

assertText(projects, home.Projects, 'Projects');
assertText(unknown, home['Unknown Project'], 'Unknown Project');
assertText(empty, home['No conversations yet'], 'No conversations yet');
assertText(prompt, home['Ask anything, @ to mention, / for actions'], 'composer');
assertText(model, home['Gemini 4 Neon High'], 'model');
assertText(editor, 'Projects', 'editor');
assertText(fileTree, 'Unknown Project', 'file tree');
assertText(typed, 'Ask anything, @ to mention, / for actions', 'composer input');

async function proveHomeScreen() {
projects.childNodes[0].nodeValue = 'Projects';
const late = new El('div');
late.textContent = 'No conversations yet';
appRoot.appendChild(late);
await Promise.resolve();
flush(40);
assertText(projects, home.Projects, 'Projects after React reset');
assertText(late, home['No conversations yet'], 'late empty state');
flush(3000);
assertText(prompt, home['Ask anything, @ to mention, / for actions'], 'composer after repeat walk');
assertText(editor, 'Projects', 'editor after repeat walk');

console.log('home screen renders in zh-Hant:');
console.log('  ' + [projects, unknown, empty, prompt, model].map((node) => node.textContent).join(' | '));
console.log('zh-Hant dictionary OK (' + keys.length + ' entries)');
}

proveHomeScreen().catch((err) => {
  console.error(err);
  process.exit(1);
});
