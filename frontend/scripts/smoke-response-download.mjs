import assert from 'node:assert/strict'
import { cp, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { _electron, expect } from '@playwright/test'

// Run against the built renderer and the real main process in a disposable profile.
// Only native save dialogs are replaced. No OS clipboard or system protocol registration.
const temp = await mkdtemp(join(tmpdir(), 'g1download-'))
const profile = join(temp, 'profile')
const previewLimit = 5 * 1024 * 1024
const payload = Buffer.alloc(previewLimit + 1024, 0x8f)
const hits = []
const echo = createServer((req, res) => {
  hits.push(req.method + ' ' + req.url)
  req.resume()
  res.setHeader('content-type', 'application/octet-stream')
  res.end(payload)
})
let app
try {
  await new Promise((done) => echo.listen(0, '127.0.0.1', done))
  const url = 'http://127.0.0.1:' + echo.address().port + '/big'
  await cp(resolve('electron'), join(temp, 'electron'), { recursive: true })
  await cp(resolve(process.argv[2] || 'dist'), join(temp, 'dist'), { recursive: true })
  // Observe the real handler at registration time. Forward unchanged, with a loopback guard.
  await writeFile(
    join(temp, 'probe.cjs'),
    `
    const { ipcMain } = require('electron')
    const register = ipcMain.handle.bind(ipcMain)
    globalThis.executions = 0
    ipcMain.handle = (name, fn) => {
      if (name !== 'net:request') return register(name, fn)
      return register(name, (event, request) => {
        globalThis.executions++
        if (new URL(request.url).origin !== ${JSON.stringify(new URL(url).origin)}) throw Error('Non-echo request')
        return fn(event, request)
      })
    }
    require('./electron/main.cjs')
  `,
  )
  app = await _electron.launch({
    args: ['--user-data-dir=' + profile, join(temp, 'probe.cjs')],
    env: {
      ...process.env,
      VITE_DEV: '0',
      SPECFERRY_SMOKE: '1',
      NODE_PATH: resolve('node_modules'),
    },
  })
  assert.equal(await app.evaluate(({ app }) => app.getPath('userData')), profile)
  const page = await app.firstWindow()
  page.setDefaultTimeout(10000)
  const fullFile = join(temp, 'full.bin')
  await app.evaluate(({ dialog }, path) => {
    globalThis.saveCalls = 0
    dialog.showSaveDialog = async () => {
      globalThis.saveCalls++
      return globalThis.saveCalls === 1 ? { canceled: true } : { canceled: false, filePath: path }
    }
  }, fullFile)
  await page.getByRole('button', { name: '调试 获取订单详情', exact: true }).click()
  const full = page.getByRole('button', { name: '重新请求完整内容' })
  const partial = page.getByRole('button', { name: '下载响应预览' })
  for (const method of ['POST', 'GET']) {
    await page.evaluate(
      ({ method, url }) => {
        const stores = document.querySelector('#app').__vue_app__.config.globalProperties.$pinia._s
        const store = stores.get('apis')
        store.setExecMode('agent')
        Object.assign(store.item(), {
          m: method,
          url,
          headers: [],
          params: [],
          auth: '无需认证',
          token: '',
          pre: '',
          post: '',
          assert: '',
          body: '',
          bodyType: 'none',
        })
      },
      { method, url },
    )
    await page.getByRole('button', { name: '发送', exact: true }).click()
    await expect(partial).toBeVisible()
    await expect(page.locator('.reshead')).toContainText('200')
    const count = method === 'POST' ? 1 : 2
    assert.equal(hits.length, count)
    assert.equal(hits.at(-1), method + ' /big')
    const path = join(temp, method + '.partial.bin')
    await app.evaluate(({ session }, path) => {
      globalThis.partialResult = null
      session.defaultSession.once('will-download', (_, item) => {
        const name = item.getFilename()
        item.setSavePath(path)
        item.once('done', (_, state) => {
          globalThis.partialResult = { state, name }
        })
      })
    }, path)
    await partial.click()
    await expect
      .poll(() => app.evaluate(() => globalThis.partialResult))
      .toMatchObject({
        state: 'completed',
        name: expect.stringContaining('partial'),
      })
    assert.ok((await readFile(path)).equals(payload.subarray(0, previewLimit)))
    assert.equal(hits.length, count)
    assert.equal(await app.evaluate(() => globalThis.saveCalls), 0)
    if (method === 'POST') {
      await expect(full).toBeDisabled()
      await expect(page.locator('.dlFullBar')).toContainText('POST')
      const denied = await page.evaluate(
        (url) => window.specferry.net.download({ method: 'POST', url, headers: [] }),
        url,
      )
      assert.equal(denied.ok, false)
      assert.equal(await app.evaluate(() => globalThis.saveCalls), 0)
    }
  }
  const confirm = page.getByRole('button', { name: '确认重新请求并保存' })
  for (const status of ['已取消', '完整下载完成']) {
    await full.click()
    await expect(page.getByRole('dialog')).toContainText('GET ' + url)
    await confirm.click()
    await expect(page.locator('.dlFullBar')).toContainText(status)
    assert.equal(hits.length, status === '已取消' ? 2 : 3)
  }
  assert.equal(await app.evaluate(() => globalThis.saveCalls), 2)
  assert.ok((await readFile(fullFile)).equals(payload))
  assert.deepEqual(hits, ['POST /big', 'GET /big', 'GET /big'])
  const executions = () => app.evaluate(() => globalThis.executions)
  assert.equal(await executions(), 2)
  await page.evaluate(async () => {
    const { $pinia, $router } = document.querySelector('#app').__vue_app__.config.globalProperties
    const store = $pinia._s.get('apis')
    const item = store.item()
    store.items = [item]
    store.current = 0
    await $router.push('/test')
  })
  const run = page.getByRole('button', { name: '运行集合', exact: true })
  const dialog = page.locator('.runConfirm')
  await page.locator('select[title^="模式"]').selectOption('agent')
  await run.click()
  await expect(dialog).toContainText('本地 Agent')
  await dialog.getByText('取消').click()
  assert.equal(await executions(), 2)
  await run.click()
  await dialog.getByText('改用模拟').click()
  await expect(page.locator('#content')).toContainText('模拟执行 / sim')
  assert.equal(await executions(), 2)
  assert.equal(hits.length, 3)
  await page.locator('.tabs button').filter({ hasText: '集合运行' }).click()
  await run.click()
  await dialog.getByRole('button', { name: '运行 1 个请求' }).click()
  await expect(page.locator('#content')).toContainText('历史报告（2）')
  assert.equal(await executions(), 3)
  assert.deepEqual(hits, ['POST /big', 'GET /big', 'GET /big', 'GET /big'])
  console.log('Electron 集合 · 取消/改模拟均新增 0 IPC 和 0 HTTP，确认 Agent 后各新增 1 次。')
  console.log(
    'Electron Agent · POST/GET 各保存 5 MiB 预览，普通保存与取消均无新增调用，明确确认后 GET 一次且文件字节相同。',
  )
} finally {
  if (app) await app.evaluate(({ app }) => app.exit(0)).catch(() => {})
  echo.closeAllConnections()
  echo.close()
  await rm(temp, { recursive: true, force: true, maxRetries: 8 })
}
