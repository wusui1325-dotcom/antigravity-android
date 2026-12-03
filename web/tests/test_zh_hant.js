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

console.log('zh-Hant dictionary OK (' + keys.length + ' entries)');
