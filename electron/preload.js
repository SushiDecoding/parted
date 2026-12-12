const { contextBridge, ipcRenderer, webUtils } = require('electron');

function subscribe(channel) {
  return (callback) => {
    const listener = (_event, payload) => callback(payload);
    ipcRenderer.on(channel, listener);
    return () => ipcRenderer.removeListener(channel, listener);
  };
}

contextBridge.exposeInMainWorld('parted', {
  info: () => ipcRenderer.invoke('app:info'),
  pathForFile: (file) => {
    try {
      return webUtils.getPathForFile(file);
    } catch {
      return '';
    }
  },
  openFiles: (mode) => ipcRenderer.invoke('dialog:open-files', mode),
  chooseDir: () => ipcRenderer.invoke('dialog:output-dir'),
  saveFile: (options) => ipcRenderer.invoke('dialog:save', options),
  confirmOverwrite: (options) => ipcRenderer.invoke('dialog:confirm-overwrite', options),
  inspect: (paths) => ipcRenderer.invoke('api:inspect', paths),
  split: (options) => ipcRenderer.invoke('api:split', options),
  merge: (options) => ipcRenderer.invoke('api:merge', options),
  job: (id) => ipcRenderer.invoke('api:job', id),
  reveal: (target) => ipcRenderer.invoke('shell:reveal', target),
  openPath: (target) => ipcRenderer.invoke('shell:open-path', target),
  copyText: (text) => ipcRenderer.invoke('clipboard:write', text),
  onOpenFiles: subscribe('app:open-files'),
  onBackendStatus: subscribe('backend:status')
});
