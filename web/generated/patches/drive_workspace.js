(function(){
/**
 * drive_workspace/panel.js - Google Drive workspace picker and sync controls.
 * Local folders keep using the existing Android directory picker.
 */
var agyDrivePending = {};
var agyDriveSeq = 0;
var agyDrivePicker = null;
var agyDriveTimer = null;
var agyDriveStack = ['root'];

function agyT(text) {
  return (window.__agT ? window.__agT(text) : text);
}

function agyDriveCall(method, args) {
  return new Promise(function (resolve) {
    var android = window.Android;
    if (!android || typeof android[method] !== 'function') {
      resolve({ ok: false, error: 'unavailable', message: agyT('Could not reach Google Drive') });
      return;
    }
    var id = 'd' + (++agyDriveSeq);
    agyDrivePending[id] = resolve;
    try {
      android[method].apply(android, [id].concat(args || []));
    } catch (e) {
      delete agyDrivePending[id];
      resolve({ ok: false, error: 'unavailable', message: agyT('Could not reach Google Drive') });
    }
  });
}

window.__agyDriveOn = function (id, payload) {
  if (id === 'progress') {
    var label = document.getElementById('agy-drive-progress');
    if (label && payload) {
      label.textContent = agyT('Syncing…') + ' ' + (payload.done || 0) + '/' + (payload.total || 0);
    }
    return;
  }
  var fn = agyDrivePending[id];
  if (fn) {
    delete agyDrivePending[id];
    fn(payload || { ok: false });
  }
};

function agyDriveState() {
  try {
    if (window.Android && typeof window.Android.driveGetState === 'function') {
      return JSON.parse(window.Android.driveGetState());
    }
  } catch (e) {}
  return { configured: false, signedIn: false };
}

function agyDriveCss() {
  if (document.getElementById('agy-drive-style')) return;
  var style = document.createElement('style');
  style.id = 'agy-drive-style';
  style.textContent = ''
    + '#agy-drive-root{position:fixed;z-index:2147483000;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI","Noto Sans TC",sans-serif}'
    + '#agy-drive-btn{position:fixed;top:10px;right:10px;z-index:2147483000;border:0;border-radius:999px;'
    + 'padding:8px 12px;background:#1a73e8;color:#fff;font-size:13px;line-height:1.2}'
    + '#agy-drive-sheet{position:fixed;inset:0;background:rgba(0,0,0,.45);display:flex;align-items:flex-end;justify-content:center}'
    + '#agy-drive-card{background:#16181d;color:#f3f4f6;width:min(560px,100%);max-height:88vh;overflow:auto;'
    + 'border-radius:16px 16px 0 0;padding:16px 16px 24px;box-sizing:border-box}'
    + '#agy-drive-card h2{margin:0 0 8px;font-size:18px}'
    + '#agy-drive-card p,#agy-drive-card li{font-size:14px;line-height:1.45}'
    + '#agy-drive-card button{font-size:14px}'
    + '.agy-row{display:flex;gap:8px;flex-wrap:wrap;margin:8px 0}'
    + '.agy-row button,.agy-item button{border:0;border-radius:10px;padding:10px 12px;background:#2a2f3a;color:#fff}'
    + '.agy-primary{background:#1a73e8 !important}'
    + '.agy-item{display:flex;justify-content:space-between;gap:8px;align-items:center;padding:8px 0;border-bottom:1px solid rgba(255,255,255,.08)}'
    + '.agy-item span{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}'
    + '#agy-drive-msg{min-height:1.2em;color:#f6c36b}'
    + '@media (prefers-color-scheme: light){#agy-drive-card{background:#fff;color:#1f2328}'
    + '.agy-row button,.agy-item button{background:#eef1f4;color:#1f2328}.agy-primary{color:#fff !important}}';
  document.head.appendChild(style);
}

function agyDriveEl(tag, text, className) {
  var el = document.createElement(tag);
  if (className) el.className = className;
  if (text != null) el.textContent = text;
  return el;
}

function agyDriveClose() {
  var sheet = document.getElementById('agy-drive-sheet');
  if (sheet) sheet.remove();
  if (agyDrivePicker) {
    var resolve = agyDrivePicker;
    agyDrivePicker = null;
    resolve({ kind: 'cancel' });
  }
}

function agyDriveFinish(result) {
  var resolve = agyDrivePicker;
  agyDrivePicker = null;
  var sheet = document.getElementById('agy-drive-sheet');
  if (sheet) sheet.remove();
  if (resolve) resolve(result);
}

function agyDriveSummary(result) {
  if (!result || result.ok === false) return (result && result.message) || agyT('Could not reach Google Drive');
  var parts = [];
  if (result.downloaded) parts.push('↓' + result.downloaded);
  if (result.uploaded) parts.push('↑' + result.uploaded);
  if (result.conflicts) parts.push(agyT('Conflict copies were kept next to the original files.'));
  if (result.truncated) parts.push(agyT('Listing was truncated'));
  if (result.skipped) parts.push(agyT('Sync skipped some files'));
  return parts.length ? parts.join(' · ') : agyT('Synced');
}

function agyDriveOpenSheet() {
  agyDriveCss();
  var existing = document.getElementById('agy-drive-sheet');
  if (existing) existing.remove();
  var sheet = document.createElement('div');
  sheet.id = 'agy-drive-sheet';
  var card = agyDriveEl('div');
  card.id = 'agy-drive-card';
  sheet.appendChild(card);
  document.body.appendChild(sheet);
  sheet.addEventListener('click', function (event) {
    if (event.target === sheet) agyDriveClose();
  });
  agyDriveRender(card, 'workspaces', 'root');
}

function agyDriveRender(card, mode, folderId) {
  var state = agyDriveState();
  card.textContent = '';
  var title = agyDriveEl('h2', mode === 'browse' ? agyT('Browse Drive') : agyT('Google Drive workspaces'));
  card.appendChild(title);
  var msg = agyDriveEl('p', '');
  msg.id = 'agy-drive-msg';
  var progress = agyDriveEl('p', '');
  progress.id = 'agy-drive-progress';

  function note(text) { msg.textContent = text || ''; }

  var account = agyDriveEl('p');
  if (!state.configured) {
    account.textContent = agyT('Drive is not configured. Add a Desktop OAuth client ID at build time.');
  } else if (state.signedIn) {
    account.textContent = (state.email || state.displayName || agyT('Account connected'));
  } else {
    account.textContent = agyT('Not connected');
  }
  card.appendChild(account);

  var actions = agyDriveEl('div', null, 'agy-row');
  function addBtn(label, className, onClick) {
    var btn = agyDriveEl('button', agyT(label), className);
    btn.type = 'button';
    btn.addEventListener('click', onClick);
    actions.appendChild(btn);
    return btn;
  }

  if (state.configured && !state.signedIn) {
    addBtn('Connect Google Drive', 'agy-primary', function () {
      note(agyT('Signing in…'));
      agyDriveCall('driveStartSignIn').then(function (result) {
        if (!result || result.ok === false) note((result && result.message) || agyT('Google Drive sign-in failed'));
        agyDriveRender(card, mode, folderId);
      });
    });
  }
  if (state.signedIn) {
    addBtn('Sync now', 'agy-primary', function () {
      note(agyT('Syncing…'));
      agyDriveCall('driveSync', ['']).then(function (result) {
        note(agyDriveSummary(result));
        if (result && result.ok !== false && result.localPath && agyDrivePicker) {
          agyDriveFinish({ kind: 'path', path: result.localPath });
        }
      });
    });
    addBtn('New Drive workspace', '', function () {
      // WebView does not show window.prompt unless onJsPrompt is implemented.
      var box = document.getElementById('agy-drive-create');
      if (box) return;
      box = agyDriveEl('div', null, 'agy-row');
      box.id = 'agy-drive-create';
      var input = document.createElement('input');
      input.type = 'text';
      input.maxLength = 80;
      input.placeholder = agyT('Enter a folder name');
      input.style.cssText = 'flex:1;min-width:0;padding:10px;border-radius:10px;border:1px solid #555;background:transparent;color:inherit';
      var go = agyDriveEl('button', agyT('Create'), 'agy-primary');
      go.type = 'button';
      go.addEventListener('click', function () {
        var name = (input.value || '').trim();
        if (!name) {
          note(agyT('Enter a folder name'));
          return;
        }
        note(agyT('Working…'));
        agyDriveCall('driveCreateWorkspace', [name]).then(function (result) {
          if (!result || result.ok === false) {
            note((result && result.message) || agyT('Could not reach Google Drive'));
            return;
          }
          if (agyDrivePicker && result.localPath) agyDriveFinish({ kind: 'path', path: result.localPath });
          else agyDriveRender(card, 'workspaces', 'root');
        });
      });
      box.appendChild(input);
      box.appendChild(go);
      actions.parentNode.insertBefore(box, actions.nextSibling);
      input.focus();
    });
    addBtn(mode === 'browse' ? 'Back to app workspaces' : 'Browse Drive', '', function () {
      if (mode === 'browse') {
        agyDriveStack = ['root'];
        agyDriveRender(card, 'workspaces', 'root');
      } else {
        agyDriveStack = ['root'];
        agyDriveRender(card, 'browse', 'root');
      }
    });
    addBtn('Sign out of Google Drive', '', function () {
      agyDriveCall('driveSignOut').then(function () { agyDriveRender(card, 'workspaces', 'root'); });
    });
  }
  addBtn('Open a local folder', '', function () {
    if (window.Android && typeof window.Android.driveClearActive === 'function') {
      window.Android.driveClearActive();
    }
    agyDriveFinish({ kind: 'local' });
  });
  addBtn('Close panel', '', agyDriveClose);
  card.appendChild(actions);
  card.appendChild(progress);
  card.appendChild(msg);

  var list = agyDriveEl('div');
  card.appendChild(list);
  var lang = agyDriveEl('div', null, 'agy-row');
  addLang(lang);
  card.appendChild(lang);

  if (!state.signedIn) return;
  var loader = mode === 'browse'
    ? agyDriveCall('driveBrowse', [folderId || 'root'])
    : agyDriveCall('driveListWorkspaces');
  loader.then(function (result) {
    list.textContent = '';
    if (!result || result.ok === false) {
      note((result && result.message) || agyT('Could not reach Google Drive'));
      return;
    }
    if (mode === 'browse' && agyDriveStack.length > 1) {
      var up = agyDriveEl('div', null, 'agy-item');
      var upBtn = agyDriveEl('button', agyT('Up one level'));
      upBtn.type = 'button';
      upBtn.addEventListener('click', function () {
        agyDriveStack.pop();
        agyDriveRender(card, 'browse', agyDriveStack[agyDriveStack.length - 1] || 'root');
      });
      up.appendChild(upBtn);
      list.appendChild(up);
    }
    var entries = result.entries || [];
    if (!entries.length) {
      list.appendChild(agyDriveEl('p', mode === 'browse' ? agyT('Empty folder') : agyT('No Drive workspaces yet')));
      return;
    }
    entries.forEach(function (entry) {
      if (mode !== 'browse' && entry.folder === false) return;
      var row = agyDriveEl('div', null, 'agy-item');
      row.appendChild(agyDriveEl('span', (entry.folder === false ? '' : '📁 ') + (entry.name || '')));
      var buttons = agyDriveEl('div', null, 'agy-row');
      if (entry.folder !== false) {
        var use = agyDriveEl('button', agyT('Use this folder'), 'agy-primary');
        use.type = 'button';
        use.addEventListener('click', function () {
          note(agyT('Working…'));
          agyDriveCall('driveOpenWorkspace', [entry.id]).then(function (opened) {
            if (!opened || opened.ok === false || !opened.localPath) {
              note((opened && opened.message) || agyT('Only folders can be opened as workspaces.'));
              return;
            }
            note(agyDriveSummary(opened));
            if (agyDrivePicker) agyDriveFinish({ kind: 'path', path: opened.localPath });
          });
        });
        buttons.appendChild(use);
        if (mode === 'browse') {
          var into = agyDriveEl('button', agyT('Open this folder'));
          into.type = 'button';
          into.addEventListener('click', function () {
            agyDriveStack.push(entry.id);
            agyDriveRender(card, 'browse', entry.id);
          });
          buttons.appendChild(into);
        }
      }
      row.appendChild(buttons);
      list.appendChild(row);
    });
  });
}

function addLang(row) {
  var btn = agyDriveEl('button', window.__agLocale === 'en' ? '繁體中文' : 'English');
  btn.type = 'button';
  btn.addEventListener('click', function () {
    if (window.__agSetLocale) window.__agSetLocale(window.__agLocale === 'en' ? 'zh-Hant' : 'en');
  });
  row.appendChild(btn);
}

function agyDriveInstallButton() {
  if (document.getElementById('agy-drive-btn')) return;
  agyDriveCss();
  var btn = agyDriveEl('button', agyT('Google Drive'));
  btn.id = 'agy-drive-btn';
  btn.type = 'button';
  btn.addEventListener('click', function () { agyDriveOpenSheet(); });
  document.body.appendChild(btn);
}

function agyDriveWrapDialog() {
  var dialog = window.dialog;
  if (!dialog || typeof dialog.showOpenDialog !== 'function' || dialog.__agyDriveWrapped) return false;
  var original = dialog.showOpenDialog.bind(dialog);
  dialog.showOpenDialog = function () {
    agyDriveOpenSheet();
    return new Promise(function (resolve) {
      agyDrivePicker = function (result) {
        if (!result || result.kind === 'cancel') {
          resolve(null);
          return;
        }
        if (result.kind === 'local') {
          Promise.resolve(original()).then(function (path) { resolve(path); }, function () { resolve(null); });
          return;
        }
        resolve(result.path || null);
      };
    });
  };
  dialog.__agyDriveWrapped = true;
  return true;
}

function agyDriveScheduleSync() {
  if (agyDriveTimer) return;
  agyDriveTimer = setInterval(function () {
    var state = agyDriveState();
    if (!state.signedIn || !state.active || !state.active.folderId) return;
    if (document.hidden) return;
    agyDriveCall('driveSync', [state.active.folderId]);
  }, 90000);
}

function installDriveWorkspace() {
  agyDriveInstallButton();
  agyDriveWrapDialog();
  var tries = 0;
  var timer = setInterval(function () {
    tries++;
    if (agyDriveWrapDialog() || tries > 40) clearInterval(timer);
  }, 250);
  agyDriveScheduleSync();
}

/**
 * drive_workspace/public-api.js - start the Drive workspace panel.
 */
window.__agyDrive = { installed: true, open: agyDriveOpenSheet };

if (document.readyState === 'loading') {
  document.addEventListener('DOMContentLoaded', installDriveWorkspace);
} else {
  installDriveWorkspace();
}


})();
