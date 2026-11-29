// Hamsa for Windows: the same app page as on Android, in its own window.
// Closing the window keeps Hamsa running next to the clock (system tray), so messages and calls still arrive.
const { app, BrowserWindow, shell, session, Menu, Tray, nativeImage, ipcMain, powerMonitor, net } = require('electron');
const path = require('path');

// the app was called Hamsa before: keep its data folder, so chats stay after the rename
app.setPath('userData', path.join(app.getPath('appData'), 'Hamsa'));
app.setAppUserModelId('com.hamsa.chat');                 // needed for Windows notifications
if (!app.requestSingleInstanceLock()) { app.quit(); process.exit(0); }

let win = null, tray = null, quitting = false;
// started by Windows at sign-in: run quietly next to the clock, so messages arrive before the app is opened
const HIDDEN_ARG = '--hidden';
const startedHidden = process.argv.includes(HIDDEN_ARG);
// the portable edition runs from a temporary copy: Windows must start the real file
const exePath = () => process.env.PORTABLE_EXECUTABLE_FILE || process.execPath;
const loginOpts = () => ({ path: exePath(), args: [HIDDEN_ARG] });
const autoStartOn = () => { try { return !!app.getLoginItemSettings(loginOpts()).openAtLogin; } catch (e) { return false; } };
function setAutoStart(on) { try { app.setLoginItemSettings(Object.assign({ openAtLogin: !!on }, loginOpts())); } catch (e) {} }
const ICON = path.join(__dirname, 'icon.png');
const outside = url => /^(https?|mailto):/i.test(url);

function createWindow(quiet) {
  win = new BrowserWindow({
    width: 1100, height: 760, minWidth: 360, minHeight: 520,
    title: 'Telewhisp', icon: ICON, backgroundColor: '#ffffff', autoHideMenuBar: true, show: false,
    webPreferences: { preload: path.join(__dirname, 'preload.js'), contextIsolation: true, sandbox: true, backgroundThrottling: false, spellcheck: false }
  });
  win.loadFile(path.join(__dirname, 'app', 'index.html'));
  if (!quiet) win.once('ready-to-show', () => { win.show(); win.focus(); win.webContents.focus(); });
  win.setMenuBarVisibility(false);
  // typing goes to the page whenever the window is in front (Windows sometimes leaves it with the frame instead)
  win.on('focus', () => win.webContents.focus());
  win.on('show', () => win.webContents.focus());
  // links open in the normal browser / mail app, never inside Hamsa
  win.webContents.setWindowOpenHandler(({ url }) => { if (outside(url)) shell.openExternal(url); return { action: 'deny' }; });
  win.webContents.on('will-navigate', (e, url) => { if (!url.startsWith('file:')) { e.preventDefault(); if (outside(url)) shell.openExternal(url); } });
  win.on('close', e => {
    if (quitting) return;
    e.preventDefault(); win.hide();
    // closed with X: next time it opens on the main list, not the last chat or page
    win.webContents.executeJavaScript('window.hamsaHome && hamsaHome(); window.hamsaClosed && hamsaClosed()').catch(() => {});
  });
}
function showWindow() {
  if (!win) createWindow();
  if (win.isMinimized()) win.restore();
  win.show(); win.focus(); win.webContents.focus();
}
// after a message box (alert / confirm) Windows can leave the text boxes without the keyboard: give it back
function refocus() {
  if (!win) return;
  win.blur(); setTimeout(() => { win.focus(); win.webContents.focus(); }, 30);
}

app.whenReady().then(() => {
  // a hidden menu that only carries the usual editing keys (Ctrl+C / V / X / Z / A)
  Menu.setApplicationMenu(Menu.buildFromTemplate([{ role: 'editMenu' }]));
  const allowed = ['media', 'notifications', 'clipboard-sanitized-write', 'fullscreen'];
  session.defaultSession.setPermissionRequestHandler((wc, perm, cb) => cb(allowed.includes(perm)));
  session.defaultSession.setPermissionCheckHandler((wc, perm) => allowed.includes(perm));
  if (app.isPackaged) {
    const fs = require('fs'), flag = path.join(app.getPath('userData'), 'autostart-set');
    if (!fs.existsSync(flag)) { setAutoStart(true); try { fs.writeFileSync(flag, '1'); } catch (e) {} }   // on by default, once; the tray menu turns it off
  }
  createWindow(startedHidden);
  tray = new Tray(nativeImage.createFromPath(ICON).resize({ width: 16, height: 16 }));
  tray.setToolTip('Telewhisp');
  tray.setContextMenu(Menu.buildFromTemplate([
    { label: 'فتح Telewhisp — Open Telewhisp', click: showWindow },
    { label: 'التشغيل مع ويندوز — Start with Windows', type: 'checkbox', checked: autoStartOn(), click: item => { setAutoStart(item.checked); item.checked = autoStartOn(); } },
    { type: 'separator' },
    { label: 'خروج — Quit', click: () => { quitting = true; app.quit(); } }
  ]));
  tray.on('click', showWindow);
  // right after Windows starts, the network often comes up a little after the app: wake the connections again
  // a few times, whenever the network comes back, and after sleep / unlocking
  const nudge = () => { if (win && !win.isDestroyed()) win.webContents.executeJavaScript('window.hamsaNet && hamsaNet()').catch(() => {}); };
  win.webContents.once('did-finish-load', () => { [8, 20, 45, 90, 180].forEach(s => setTimeout(nudge, s * 1000)); });
  let wasOnline = true;
  setInterval(() => { let on = true; try { on = net.isOnline(); } catch (e) {} if (on && !wasOnline) { nudge(); setTimeout(nudge, 10000); } wasOnline = on; }, 5000);
  try { ['resume', 'unlock-screen'].forEach(ev => powerMonitor.on(ev, () => { setTimeout(nudge, 3000); setTimeout(nudge, 15000); })); } catch (e) {}
});
// the public library: books from open sources only (Project Gutenberg, Wikisource), fetched here so the page needs no CORS
const NET_HOSTS = /^(gutendex\.com|(www\.)?gutenberg\.org|(ar|en)\.wikisource\.org|(www\.)?librivox\.org|([a-z0-9-]+\.)*archive\.org)$/;
const netOk = u => { try { const x = new URL(u); return x.protocol === 'https:' && NET_HOSTS.test(x.hostname); } catch (e) { return false; } };
ipcMain.handle('hamsa-get', async (e, url) => {
  if (!netOk(url)) return { status: 0, b64: '' };
  try {
    let at = String(url), r = null;
    for (let hop = 0; hop < 5; hop++) {
      r = await require('electron').net.fetch(at, { redirect: 'manual', headers: { 'User-Agent': session.defaultSession.getUserAgent().replace(/\s*(Electron|hamsa|telewhisp)\/\S+/gi, '') + ' Telewhisp/1.0 (reading app; kerfalkhaled7@gmail.com)' } });
      if (r.status >= 300 && r.status < 400 && r.headers.get('location')) { at = new URL(r.headers.get('location'), at).toString(); if (!netOk(at)) return { status: 0, b64: '', err: 'redirect ' + new URL(at).hostname }; continue; }
      break;
    }
    const buf = Buffer.from(await r.arrayBuffer());
    if (buf.length > 40 * 1024 * 1024) return { status: 0, b64: '' };
    return { status: r.status, b64: buf.toString('base64') };
  } catch (err) { return { status: 0, b64: '', err: String((err && (err.code || err.name)) || 'error').slice(0, 40) }; }
});
ipcMain.on('hamsa-show', showWindow);
ipcMain.on('hamsa-refocus', refocus);
ipcMain.on('hamsa-secure', (e, on) => { if (win) win.setContentProtection(!!on); });
app.on('second-instance', showWindow);
app.on('before-quit', () => { quitting = true; });
app.on('window-all-closed', () => { /* stay in the tray */ });
