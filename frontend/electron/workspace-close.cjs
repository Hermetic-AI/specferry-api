const { randomUUID } = require('node:crypto')

// 一个窗口同一时刻只允许一轮退出协商。迟到回执、其他窗口的回执都不能放行。
module.exports = function coordinateClose({ app, win, ipcMain, dialog, timeout = 15000 }) {
  let allowed = false
  let quitting = false
  let pending = false
  let ready = false
  let request
  const contents = win.webContents
  const register = (event) => {
    if (event.sender === contents) ready = true
  }
  const receive = (event, reply) => {
    if (event.sender !== contents || !request || reply?.id !== request.id) return
    if (reply.start) {
      request.workspace = reply.workspace
      request.seq = reply.seq
      return
    }
    request.finish(
      reply.ok === true &&
        request.workspace === reply.workspace &&
        Number.isSafeInteger(request.seq) &&
        reply.seq >= request.seq &&
        reply.persisted >= reply.seq,
    )
  }
  function ask(action) {
    return new Promise((resolve) => {
      const id = randomUUID()
      const timer = setTimeout(() => finish(false), timeout)
      function finish(ok) {
        clearTimeout(timer)
        request = undefined
        resolve(ok)
      }
      request = { id, finish }
      try {
        contents.send('workspace:close-request', { id, action })
      } catch {
        finish(false)
      }
    })
  }
  async function confirmClose() {
    let action = 'flush'
    while (!win.isDestroyed()) {
      if (await ask(action)) return true
      if (win.isDestroyed()) break
      const { response } = await dialog.showMessageBox(win, {
        type: 'warning',
        title: '工作区尚未保存',
        message: '未能确认工作区写入完成',
        detail:
          '写入失败、存在文件冲突或等待超时。可另存当前集合、环境与清单的恢复副本。放弃会丢失未写入的改动。',
        buttons: ['重试', '另存副本并退出', '取消关闭', '放弃改动并退出'],
        defaultId: 0,
        cancelId: 2,
        noLink: true,
      })
      if (response === 3) return true
      if (response !== 0 && response !== 1) return false
      action = response === 1 ? 'copy' : 'flush'
    }
    return false
  }
  function block(event) {
    if (allowed || !ready) return
    event.preventDefault()
    if (pending) return
    pending = true
    confirmClose()
      .catch(() => false)
      .then((ok) => {
        pending = false
        if (win.isDestroyed()) return
        if (!ok) {
          quitting = false
          contents.send('workspace:close-cancel')
          return
        }
        allowed = true
        if (quitting) app.quit()
        else win.close()
      })
  }
  function quit(event) {
    quitting = true
    block(event)
  }
  ipcMain.on('workspace:close-ready', register)
  ipcMain.on('workspace:close-reply', receive)
  app.on('before-quit', quit)
  win.on('close', block)
  win.once('closed', () => {
    request?.finish(false)
    ipcMain.off('workspace:close-ready', register)
    ipcMain.off('workspace:close-reply', receive)
    app.off('before-quit', quit)
  })
}
