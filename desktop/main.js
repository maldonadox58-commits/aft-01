// AFT-01 para Windows (Electron): misma pantalla que la APK, audio por la interfaz USB
const { app, BrowserWindow, session } = require('electron');
const path = require('path');
const os = require('os');
process.env.ELECTRON_DISABLE_SECURITY_WARNINGS = 'true';

function crear() {
  const win = new BrowserWindow({
    width: 1000, height: 900, minWidth: 420, minHeight: 600,
    title: 'AFT-01', backgroundColor: '#0e1014', autoHideMenuBar: true,
    icon: path.join(__dirname, 'icon.ico'),
    webPreferences: { contextIsolation: true, nodeIntegration: false, backgroundThrottling: false },
  });
  win.setMenuBarVisibility(false);
  win.loadFile(path.join(__dirname, 'www', 'index.html'));
}

app.whenReady().then(() => {
  // micrófono / interfaz permitidos para nuestra propia página
  session.defaultSession.setPermissionRequestHandler((wc, permiso, cb) => cb(permiso === 'media'));
  session.defaultSession.setPermissionCheckHandler((wc, permiso) => permiso === 'media');
  // CSV y respaldos: directo a Documentos\AFT-01
  session.defaultSession.on('will-download', (e, item) => {
    item.setSavePath(path.join(os.homedir(), 'Documents', 'AFT-01', item.getFilename()));
  });
  crear();
});
app.on('window-all-closed', () => app.quit());
