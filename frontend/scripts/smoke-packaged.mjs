import brand from '../electron/brand.cjs'
import assert from 'node:assert/strict'
import { mkdtemp, mkdir, readFile, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { _electron } from '@playwright/test'

const temp = await mkdtemp(join(tmpdir(), 'specferry-smoke-'))
const profile = join(temp, 'profile')
const root = join(temp, 'workspace')
await mkdir(root)
const executablePath = resolve(process.argv[2] || 'release/win-unpacked/' + (brand?.name ?? 'SpecFerry') + '.exe')
const collection = async () =>
  JSON.parse(await readFile(join(root, 'collections/default.json'), 'utf8'))
let app
async function launch() {
  app = await _electron.launch({
    executablePath,
    args: ['--user-data-dir=' + profile],
    env: { ...process.env, VITE_DEV: '0', SPECFERRY_SMOKE: '1' },
    timeout: 30000,
  })
  await app.evaluate(({ dialog }) => {
    dialog.showMessageBox = async (_, options) => {
      console.log('unexpected dialog', options.message)
      return { response: 2 }
    }
  })
  const page = await app.firstWindow()
  page.on('pageerror', (e) => console.error(e.message))
  await page.locator('#content').waitFor()
  assert.equal(await page.evaluate(() => window.specferry.isDesktop), true)
  assert.equal(await app.evaluate(({ app }) => app.getPath('userData')), profile)
  await page.evaluate(() => {
    const stores = document.querySelector('#app').__vue_app__.config.globalProperties.$pinia._s
    window.smoke = { a: stores.get('apis'), ws: stores.get('workspace'), ui: stores.get('ui') }
  })
  return page
}
async function exit(menu) {
  const closed = app.waitForEvent('close', { timeout: 30000 })
  await app.evaluate(({ app, BrowserWindow }, menu) => {
    if (menu) app.quit()
    else {
      const win = BrowserWindow.getAllWindows()[0]
      win.close()
      if (!win.isDestroyed()) win.close()
    }
  }, menu)
  await closed
  app = null
}
try {
  const first = await launch()
  assert.equal(
    await first.evaluate(async (root) => {
      const { ws } = window.smoke
      if (!(await ws.open(root)) && ws.status !== 'empty') throw new Error(ws.errors.join())
      if (!(await ws.initializeEmpty('copy'))) throw new Error(ws.errors.join() || ws.status)
      return true
    }, root),
    true,
  )
  await first.evaluate(() => {
    const { a } = window.smoke
    a.addQuick()
    a.item().body = 'session-only'
    a.items[0].name = 'first edit'
  })
  await first.waitForFunction(() => !window.smoke.ws.pendingFlush)
  assert.ok(!(await collection()).apis.some((x) => x.scratch || x.body === 'session-only'))
  await first.evaluate(async () => {
    const { a, ws } = window.smoke
    const index = a.items.push({ ...a.items[0], id: 'smoke-official', name: 'official' }) - 1
    a.jump(index)
    a.stars.add(index)
    if (!(await ws.createCollection('smoke-second')) || !(await ws.switchCollection('default')))
      throw new Error('切换集合失败 ' + ws.errors.join() + window.smoke.ui.message)
    if (a.item().id !== 'smoke-official' || !a.stars.has(a.current))
      throw new Error('切换集合后选中或收藏错位')
    a.items[0].name = 'in flight'
    void ws.syncNow(false)
    if (!ws.syncing) throw new Error('未触发写入')
    a.items[0].name = 'final edit'
  })
  await exit(false)
  assert.equal((await collection()).apis[0].name, 'final edit')
  const second = await launch()
  await second.waitForFunction(() => window.smoke.ws.status === 'valid')
  assert.equal(await second.evaluate(() => window.smoke.a.items[0].name), 'final edit')
  await second.evaluate(() => {
    const { a } = window.smoke
    a.addQuick()
    a.item().name = 'promoted'
    a.save()
  })
  await exit(true)
  assert.equal(
    (await collection()).apis.filter((x) => x.name === 'promoted' && !x.scratch).length,
    1,
  )
  console.log('打包应用已通过页面、桥接、工作区保存、关闭和重开检查')
} finally {
  if (app) await app.evaluate(({ app }) => app.exit(1)).catch(() => {})
  await rm(temp, { recursive: true, force: true, maxRetries: 5 })
}
