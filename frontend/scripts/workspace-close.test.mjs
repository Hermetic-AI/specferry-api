import { test } from 'node:test'
import assert from 'node:assert/strict'
import { EventEmitter } from 'node:events'
import { setImmediate as tick } from 'node:timers/promises'
import coordinate from '../electron/workspace-close.cjs'

function scenario(buttons, timeout = 2000) {
  const app = new EventEmitter()
  const win = new EventEmitter()
  const ipcMain = new EventEmitter()
  const sent = []
  let closed = 0
  app.quit = win.close = () => {
    closed++
    win.emit('closed')
  }
  win.isDestroyed = () => !!closed
  const sender = (win.webContents = { send: (channel, data) => sent.push({ channel, ...data }) })
  const dialog = { showMessageBox: async () => ({ response: buttons.shift() ?? 2 }) }
  coordinate({ app, win, ipcMain, dialog, timeout })
  ipcMain.emit('workspace:close-ready', { sender })
  const event = { preventDefault() {} }
  win.emit('close', event)
  win.emit('close', event)
  app.emit('before-quit', event)
  assert.equal(sent.length, 1)
  function reply(ok, persisted = 2) {
    const info = { id: sent.at(-1).id, workspace: 'a', seq: 1 }
    ipcMain.emit('workspace:close-reply', { sender }, { ...info, start: true })
    ipcMain.emit('workspace:close-reply', { sender }, { ...info, seq: 2, ok, persisted })
  }
  return { sent, reply, closed: () => closed }
}

test('旧序号不能放行，重试后只关闭一次', async () => {
  const s = scenario([0])
  s.reply(true, 1)
  await tick()
  assert.equal(s.closed(), 0)
  assert.equal(s.sent.length, 2)
  s.reply(true)
  await tick()
  assert.equal(s.closed(), 1)
})
test('不可写时另存，取消另存后可以取消退出', async () => {
  const s = scenario([1, 2])
  s.reply(false)
  await tick()
  assert.equal(s.sent.at(-1).action, 'copy')
  s.reply(false)
  await tick()
  assert.equal(s.sent.at(-1).channel, 'workspace:close-cancel')
  assert.equal(s.closed(), 0)
})
test('超时后用户明确放弃才退出', async () => {
  const s = scenario([3], 10)
  await new Promise((resolve) => setTimeout(resolve, 40))
  assert.equal(s.closed(), 1)
})
