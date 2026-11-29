// What the page may ask of the desktop shell: bring the window back (e.g. when a notification is clicked), and fetch a public-library page.
const { contextBridge, ipcRenderer } = require('electron');
contextBridge.exposeInMainWorld('hamsaDesktop', {
  show: () => ipcRenderer.send('hamsa-show'),
  refocus: () => ipcRenderer.send('hamsa-refocus'),
  secure: on => ipcRenderer.send('hamsa-secure', !!on),     // block screenshots / screen recording of the window
  get: url => ipcRenderer.invoke('hamsa-get', String(url))   // a page of the public library (open book sites only)
});
