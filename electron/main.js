const { app, BrowserWindow, Menu, clipboard, dialog, ipcMain, nativeTheme, shell } = require('electron');
const { spawn } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { Backend } = require('./backend');

let mainWindow = null;
let backend = null;
let backendState = { ready: false, error: null };
const pendingFiles = [];

if (!app.requestSingleInstanceLock()) {
  app.quit();
} else {
  bootstrap();
}

function bootstrap() {
  app.setName('Parted');
  pendingFiles.push(...collectFiles(process.argv));

  app.on('open-file', (event, filePath) => {
    event.preventDefault();
    openFiles([filePath]);
  });

  app.on('second-instance', (_event, argv) => {
    const files = collectFiles(argv);
    if (mainWindow) {
      if (mainWindow.isMinimized()) mainWindow.restore();
      mainWindow.show();
      mainWindow.focus();
    }
    openFiles(files);
  });

  app.whenReady().then(start);
  app.on('window-all-closed', () => {
    if (process.platform !== 'darwin') {
      app.quit();
    }
  });
  app.on('activate', () => {
    if (!mainWindow || mainWindow.isDestroyed()) {
      createWindow();
      broadcastBackend();
    }
  });
  app.on('before-quit', () => {
    if (backend) {
      backend.stop();
    }
  });
}

async function start() {
  app.setAppUserModelId('com.evanlee.parted');
  nativeTheme.themeSource = 'dark';
  configureMenu();
  createWindow();
  installCliShortcut();
  registerMimeDefault();
  backend = new Backend({
    isPackaged: app.isPackaged,
    resourcesPath: process.resourcesPath,
    appRoot: app.getAppPath(),
    onStatus: (status) => {
      backendState = status;
      broadcastBackend();
    }
  });
  try {
    await backend.start();
    backendState = { ready: true, error: null };
  } catch (error) {
    backendState = { ready: false, error: error.message || String(error) };
  }
  broadcastBackend();
}

function configureMenu() {
  if (process.platform !== 'darwin') {
    Menu.setApplicationMenu(null);
    return;
  }
  Menu.setApplicationMenu(Menu.buildFromTemplate([
    { role: 'appMenu' },
    { role: 'editMenu' },
    { role: 'windowMenu' }
  ]));
}

function installCliShortcut() {
  if (!app.isPackaged || process.platform === 'win32' || process.env.APPIMAGE) {
    return;
  }
  if (process.platform === 'darwin' && app.getAppPath().startsWith('/Volumes/')) {
    return;
  }
  const launcher = path.resolve(process.resourcesPath, '..', 'cli', 'parted-cli');
  if (!fs.existsSync(launcher)) {
    return;
  }
  try {
    fs.chmodSync(launcher, 0o755);
  } catch {
    // read-only install location
  }
  if (process.platform === 'linux' && fs.existsSync('/usr/bin/parted-cli')) {
    return;
  }
  const candidates = ['/usr/local/bin', path.join(os.homedir(), '.local', 'bin')];
  for (const dir of candidates) {
    const link = path.join(dir, 'parted-cli');
    try {
      if (fs.lstatSync(link)) {
        continue;
      }
    } catch {
      // no existing entry
    }
    try {
      fs.mkdirSync(dir, { recursive: true });
      fs.accessSync(dir, fs.constants.W_OK);
      fs.symlinkSync(launcher, link);
      console.log(`[cli] parted-cli linked at ${link}`);
      return;
    } catch {
      // try next candidate directory
    }
  }
}

function registerMimeDefault() {
  if (process.platform !== 'linux' || !app.isPackaged || process.env.APPIMAGE) {
    return;
  }
  if (!fs.existsSync('/usr/share/applications/parted-desktop.desktop')) {
    return;
  }
  try {
    const child = spawn('xdg-mime', ['default', 'parted-desktop.desktop', 'application/x-parted-part'], {
      detached: true,
      stdio: 'ignore'
    });
    child.on('error', () => {});
    child.unref();
  } catch {
    // xdg-mime unavailable
  }
}

function titleBarOptions() {
  if (process.platform === 'win32') {
    return {
      titleBarStyle: 'hidden',
      titleBarOverlay: {
        color: '#3a3a3c',
        symbolColor: 'rgba(255, 255, 255, 0.92)',
        height: 52
      }
    };
  }
  if (process.platform === 'darwin') {
    return {
      titleBarStyle: 'hiddenInset',
      trafficLightPosition: { x: 20, y: 19 }
    };
  }
  return {};
}

function createWindow() {
  if (mainWindow && !mainWindow.isDestroyed()) {
    mainWindow.focus();
    return;
  }
  mainWindow = new BrowserWindow({
    width: 1120,
    height: 740,
    minWidth: 900,
    minHeight: 620,
    show: false,
    ...titleBarOptions(),
    backgroundColor: '#1c1c1e',
    title: 'Parted',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      spellcheck: false
    }
  });
  mainWindow.loadFile(path.join(__dirname, '..', 'ui', 'index.html'));
  mainWindow.once('ready-to-show', () => {
    mainWindow.show();
  });
  mainWindow.on('closed', () => {
    mainWindow = null;
  });
  mainWindow.webContents.on('did-finish-load', () => {
    broadcastBackend();
  });
  mainWindow.webContents.on('console-message', (_event, ...args) => {
    const details = args[0];
    if (details && typeof details === 'object') {
      console.log(`[renderer:${details.level}]`, details.message);
    } else {
      console.log('[renderer]', args[1]);
    }
  });
}

function broadcastBackend() {
  if (mainWindow && !mainWindow.isDestroyed()) {
    mainWindow.webContents.send('backend:status', backendState);
  }
}

function collectFiles(argv) {
  const files = [];
  const appPath = path.resolve(app.getAppPath());
  for (const arg of argv.slice(1)) {
    if (!arg || arg.startsWith('-')) {
      continue;
    }
    const absolute = path.resolve(arg);
    if (absolute === appPath) {
      continue;
    }
    try {
      if (fs.statSync(absolute).isFile()) {
        files.push(absolute);
      }
    } catch {
      // not a file argument
    }
  }
  return [...new Set(files)];
}

const MAX_EXPAND_FILES = 5000;
const MAX_EXPAND_DEPTH = 20;

async function expandPaths(inputs) {
  const files = [];
  const seen = new Set();
  let directoryRoots = 0;
  for (const input of inputs || []) {
    if (!input) continue;
    const absolute = path.resolve(input);
    try {
      const stat = await fs.promises.lstat(absolute);
      if (stat.isDirectory()) {
        directoryRoots++;
        await walkDirectory(absolute, files, seen, 0);
      } else if (stat.isFile()) {
        if (!seen.has(absolute)) {
          seen.add(absolute);
          files.push(absolute);
        }
      }
    } catch {
      // skip unreadable paths
    }
    if (files.length > MAX_EXPAND_FILES) {
      throw new Error(`文件夹内文件过多（超过 ${MAX_EXPAND_FILES} 个）`);
    }
  }
  return { files, directoryRoots };
}

async function walkDirectory(directory, files, seen, depth) {
  if (depth > MAX_EXPAND_DEPTH) {
    return;
  }
  let entries;
  try {
    entries = await fs.promises.readdir(directory, { withFileTypes: true });
  } catch {
    return;
  }
  entries.sort((a, b) => a.name.localeCompare(b.name, 'zh-CN'));
  for (const entry of entries) {
    if (files.length > MAX_EXPAND_FILES) {
      throw new Error(`文件夹内文件过多（超过 ${MAX_EXPAND_FILES} 个）`);
    }
    if (entry.isSymbolicLink()) continue;
    const child = path.join(directory, entry.name);
    if (entry.isDirectory()) {
      await walkDirectory(child, files, seen, depth + 1);
    } else if (entry.isFile() && !seen.has(child)) {
      seen.add(child);
      files.push(child);
    }
  }
}

function openFiles(files) {
  if (!files || files.length === 0) {
    return;
  }
  if (!mainWindow || mainWindow.isDestroyed() || mainWindow.webContents.isLoading()) {
    for (const file of files) {
      if (!pendingFiles.includes(file)) {
        pendingFiles.push(file);
      }
    }
    return;
  }
  mainWindow.webContents.send('app:open-files', files);
}

function wrap(fn) {
  return async (_event, ...args) => {
    try {
      return { ok: true, data: await fn(...args) };
    } catch (error) {
      return {
        ok: false,
        error: {
          message: error.message || String(error),
          code: error.code || 'ERROR',
          status: error.status || 0
        }
      };
    }
  };
}

function safeName(name) {
  const base = path.basename(String(name || 'merged.bin'))
    .replace(/[<>:"/\\|?*\u0000-\u001f]/g, '_')
    .trim();
  return base || 'merged.bin';
}

ipcMain.handle('app:info', () => ({
  version: app.getVersion(),
  platform: process.platform,
  initialFiles: pendingFiles.splice(0),
  backend: backendState
}));

ipcMain.handle('dialog:open-files', async (_event, mode, options = {}) => {
  const filters = mode === 'merge'
    ? [
        { name: 'Parted 分片', extensions: ['part'] },
        { name: '所有文件', extensions: ['*'] }
      ]
    : [{ name: '所有文件', extensions: ['*'] }];
  const dialogOptions = {
    title: mode === 'merge' ? '选择 .part 分片' : '选择要拆分的文件',
    properties: ['openFile', 'multiSelections'],
    filters,
    defaultPath: options.defaultDir || undefined
  };
  const result = mainWindow
    ? await dialog.showOpenDialog(mainWindow, dialogOptions)
    : await dialog.showOpenDialog(dialogOptions);
  return result.canceled ? [] : result.filePaths;
});

ipcMain.handle('dialog:output-dir', async (_event, options = {}) => {
  const dialogOptions = {
    title: options.title || '选择输出目录',
    properties: ['openDirectory', 'createDirectory']
  };
  const result = mainWindow
    ? await dialog.showOpenDialog(mainWindow, dialogOptions)
    : await dialog.showOpenDialog(dialogOptions);
  return result.canceled || result.filePaths.length === 0 ? '' : result.filePaths[0];
});

ipcMain.handle('dialog:save', async (_event, options = {}) => {
  const dir = options.defaultDir || app.getPath('documents');
  let defaultPath = path.join(dir, safeName(options.defaultName));
  if (fs.existsSync(defaultPath)) {
    const ext = path.extname(defaultPath);
    const base = path.basename(defaultPath, ext);
    defaultPath = path.join(dir, `${base}-merged${ext}`);
  }
  const dialogOptions = {
    title: '保存合并后的文件',
    defaultPath,
    properties: ['showOverwriteConfirmation', 'createDirectory']
  };
  const result = mainWindow
    ? await dialog.showSaveDialog(mainWindow, dialogOptions)
    : await dialog.showSaveDialog(dialogOptions);
  return result.canceled || !result.filePath ? '' : result.filePath;
});

ipcMain.handle('dialog:confirm-overwrite', async (_event, options = {}) => {
  const dialogOptions = {
    type: 'warning',
    buttons: ['取消', '覆盖'],
    defaultId: 1,
    cancelId: 0,
    noLink: true,
    message: options.message || '文件已存在',
    detail: options.detail || '继续将覆盖已有文件。'
  };
  const result = mainWindow
    ? await dialog.showMessageBox(mainWindow, dialogOptions)
    : await dialog.showMessageBox(dialogOptions);
  return result.response === 1;
});

ipcMain.handle('api:inspect', wrap((paths) => backend.request('POST', '/api/inspect', {
  body: paths.join('\n')
})));

ipcMain.handle('api:split', wrap((options) => backend.request('POST', '/api/split', {
  query: {
    partSize: options.partSize,
    outputDir: options.outputDir,
    overwrite: options.overwrite ? 1 : 0
  },
  body: options.sourcePath
})));

ipcMain.handle('api:merge', wrap((options) => backend.request('POST', '/api/merge', {
  query: {
    outputPath: options.outputPath,
    overwrite: options.overwrite ? 1 : 0
  },
  body: options.partPaths.join('\n')
})));

ipcMain.handle('api:job', wrap((id) => backend.request('GET', `/api/jobs/${encodeURIComponent(id)}`)));

ipcMain.handle('api:job-action', wrap((options) => backend.request(
  'POST',
  `/api/jobs/${encodeURIComponent(options.id)}/${encodeURIComponent(options.action)}`
)));

ipcMain.handle('files:expand', wrap((paths) => expandPaths(paths)));

ipcMain.handle('shell:reveal', wrap((target) => {
  shell.showItemInFolder(target);
  return true;
}));

ipcMain.handle('shell:open-path', wrap(async (target) => {
  const message = await shell.openPath(target);
  if (message) {
    throw new Error(message);
  }
  return true;
}));

ipcMain.handle('clipboard:write', wrap((text) => {
  clipboard.writeText(String(text));
  return true;
}));
