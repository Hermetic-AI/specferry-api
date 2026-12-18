// preload —— 通过 contextBridge 向渲染进程暴露桌面能力（window.specferry）
// 仅依赖 electron 模块，兼容 sandbox: true（不读取 fs/path/node 内置模块）。
const { contextBridge, ipcRenderer } = require('electron')

let appVersion = '0.0.0'
try {
  const argv = Array.isArray(process.argv) ? process.argv : []
  const hit = argv.find((a) => typeof a === 'string' && a.startsWith('--specferry-version='))
  if (hit) appVersion = hit.slice('--specferry-version='.length) || appVersion
} catch {
  /* ignore */
}

function subscribe(channel, cb) {
  const listener = (_event, payload) => {
    try {
      cb(payload)
    } catch {
      /* 渲染侧异常不影响桥 */
    }
  }
  ipcRenderer.on(channel, listener)
  return () => ipcRenderer.removeListener(channel, listener)
}

contextBridge.exposeInMainWorld('specferry', {
  isDesktop: true,
  // platform 键即下方平台服务 API 组（info/configure/request/cancel/test）；
  // 此前曾在此处重复声明 platform: process.platform，运行时会被本 API 组覆盖，故移除。
  version: appVersion,
  app: {
    info: () => ipcRenderer.invoke('app:info'),
    openExternal: (url) => ipcRenderer.invoke('app:openExternal', url),
    showItemInFolder: (p) => ipcRenderer.invoke('app:showItemInFolder', p),
    onMenu: (cb) => subscribe('app:menu', cb),
    onDeepLink: (cb) => subscribe('app:deepLink', cb),
  },
  net: {
    request: (payload) => ipcRenderer.invoke('net:request', payload),
    cancel: (id) => ipcRenderer.invoke('net:cancel', id),
    download: (payload, defaultName) => ipcRenderer.invoke('net:download', payload, defaultName),
    cookies: () => ipcRenderer.invoke('net:cookies'),
    clearCookies: () => ipcRenderer.invoke('net:clearCookies'),
    wsConnect: (payload) => ipcRenderer.invoke('net:wsConnect', payload),
    wsSend: (id, text) => ipcRenderer.invoke('net:wsSend', id, text),
    wsClose: (id) => ipcRenderer.invoke('net:wsClose', id),
    tcpConnect: (payload) => ipcRenderer.invoke('net:tcpConnect', payload),
    tcpSend: (id, data) => ipcRenderer.invoke('net:tcpSend', id, data),
    tcpClose: (id) => ipcRenderer.invoke('net:tcpClose', id),
    grpcServices: (proto) => ipcRenderer.invoke('net:grpcServices', proto),
    grpcInvoke: (payload) => ipcRenderer.invoke('net:grpcInvoke', payload),
    grpcCancel: (id) => ipcRenderer.invoke('net:grpcCancel', id),
    onEvent: (cb) => subscribe('net:event', cb),
  },
  platform: {
    info: () => ipcRenderer.invoke('platform:info'),
    configure: (baseUrl) => ipcRenderer.invoke('platform:configure', baseUrl),
    request: (payload) => ipcRenderer.invoke('platform:request', payload),
    cancel: (requestId) => ipcRenderer.invoke('platform:cancel', requestId),
    test: () => ipcRenderer.invoke('platform:test'),
  },
  workspace: {
    openDirectory: () => ipcRenderer.invoke('workspace:openDirectory'),
    authorize: (root) => ipcRenderer.invoke('workspace:authorize', root),
    chooseSavePath: (defaultName) => ipcRenderer.invoke('workspace:chooseSavePath', defaultName),
    load: (root) => ipcRenderer.invoke('workspace:load', root),
    sync: (root, payload) => ipcRenderer.invoke('workspace:sync', root, payload),
    watch: (root) => ipcRenderer.invoke('workspace:watch', root),
    unwatch: () => ipcRenderer.invoke('workspace:unwatch'),
    recent: () => ipcRenderer.invoke('workspace:recent'),
    addRecent: (root) => ipcRenderer.invoke('workspace:addRecent', root),
    reveal: (p) => ipcRenderer.invoke('workspace:reveal', p),
    onCloseRequest: (cb) => {
      const off = subscribe('workspace:close-request', ({ id, action }) => {
        const reply = result => ipcRenderer.send('workspace:close-reply', { ...result, id })
        Promise.resolve(cb(action, info => reply({ ...info, start: true })))
          .then(reply, () => reply({ ok: false }))
      })
      const cancel = subscribe('workspace:close-cancel', () => cb('cancel', () => {}))
      ipcRenderer.send('workspace:close-ready')
      return () => { off(); cancel() }
    },
    onChanged: (cb) => subscribe('workspace:changed', cb),
  },
  fs: {
    openFile: () => ipcRenderer.invoke('fs:openFile'),
    saveAs: (defaultName, content) => ipcRenderer.invoke('fs:saveAs', defaultName, content),
  },
  secrets: {
    get: (key) => ipcRenderer.invoke('secrets:get', key),
    set: (key, value) => ipcRenderer.invoke('secrets:set', key, value),
    remove: (key) => ipcRenderer.invoke('secrets:remove', key),
    available: () => ipcRenderer.invoke('secrets:available'),
    mode: () => ipcRenderer.invoke('secrets:mode'),
  },
  mock: {
    start: (config) => ipcRenderer.invoke('mock:start', config),
    stop: () => ipcRenderer.invoke('mock:stop'),
    status: () => ipcRenderer.invoke('mock:status'),
    onRequest: (cb) => subscribe('mock:hit', cb),
  },
  sync: {
    gitVersion: () => ipcRenderer.invoke('sync:gitVersion'),
    git: (args, opts) => ipcRenderer.invoke('sync:git', args, opts),
  },
})
