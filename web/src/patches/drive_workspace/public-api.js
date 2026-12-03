/**
 * drive_workspace/public-api.js - start the Drive workspace panel.
 */
window.__agyDrive = { installed: true, open: agyDriveOpenSheet };

if (document.readyState === 'loading') {
  document.addEventListener('DOMContentLoaded', installDriveWorkspace);
} else {
  installDriveWorkspace();
}
