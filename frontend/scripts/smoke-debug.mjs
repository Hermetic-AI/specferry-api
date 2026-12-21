// 运行前构建前端。仅使用临时 Electron 配置和本机回显，不注册系统协议。
import { _electron, expect } from '@playwright/test'
import { createServer } from 'node:http'
import { cp, mkdtemp, rm } from 'node:fs/promises'
import { join, resolve } from 'node:path'
import { tmpdir } from 'node:os'
import { createRequire } from 'node:module'

const require = createRequire(import.meta.url)
const root = await mkdtemp(join(tmpdir(), 'sf-debug-electron-'))
const hits = []
const server = createServer((req, res) => {
  hits.push(req.url)
  const status = req.url.startsWith('/missing') ? 404 : 200
  res.writeHead(status, { 'Content-Type': 'application/json' })
  res.end(
    JSON.stringify({
      status,
      query: req.url.split('?')[1],
      page: 1,
      count: 0,
      items: [],
      more: false,
      total: 0,
      limit: 20,
      offset: 0,
    }),
  )
})
let app
try {
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  const origin = 'http://127.0.0.1:' + server.address().port
  await cp('electron', join(root, 'electron'), { recursive: true })
  await cp(process.env.SF_DEBUG_DIST ?? 'dist', join(root, 'dist'), { recursive: true })
  const env = {
    ...process.env,
    NODE_PATH: resolve('node_modules'),
    SPECFERRY_SMOKE: '1',
    VITE_DEV: '0',
  }
  delete env.ELECTRON_RUN_AS_NODE
  app = await _electron.launch({
    executablePath: require('electron'),
    args: ['--user-data-dir=' + join(root, 'profile'), join(root, 'electron', 'main.cjs')],
    env,
    timeout: 20000,
  })
  const page = await app.firstWindow()
  page.setDefaultTimeout(8000)
  const debug = page.getByRole('button', { name: '调试 获取订单详情', exact: true })
  await debug.click()
  const address = page.getByLabel('请求地址', { exact: true })
  await expect(page.locator('select.execmode')).toHaveValue('agent')
  await address.fill(origin + '/echo?trace={{$uuid}}&tag=red&tag=blue')
  await address.press('Control+Enter')
  await expect(page.locator('.reshead')).toContainText('200')
  await expect(page.locator('.responseSource')).toContainText('本地 Agent')
  expect(hits).toHaveLength(1)
  expect(new URL(hits[0], origin).searchParams.getAll('tag')).toEqual(['red', 'blue'])
  const trace = new URL(hits[0], origin).searchParams.get('trace')
  expect(trace).toMatch(/^[a-f0-9-]{36}$/)
  await expect(page.locator('#response-panel')).toContainText(trace)
  await page.locator('.historyOpener').click()
  await expect(page.locator('.requestHistory')).toContainText(trace)
  await page.getByRole('button', { name: '按原条件重试' }).first().click()
  await expect.poll(() => hits.length).toBe(2)
  expect(hits[1]).toBe(hits[0])
  await expect(page.locator('#response-panel')).toContainText(trace)
  await page.locator('.historyOpener').click()
  await page.getByRole('button', { name: '预览本次发送' }).first().click()
  const target = await page.locator('.comparison code').last().textContent()
  const nextTrace = new URL(target).searchParams.get('trace')
  expect(nextTrace).toMatch(/^[a-f0-9-]{36}$/)
  expect(nextTrace).not.toBe(trace)
  await page.locator('.dialog .primary').click()
  await expect.poll(() => hits.length).toBe(3)
  await expect(page.locator('#response-panel')).toContainText(nextTrace)
  await page.locator('.historyOpener').click()
  await page.getByRole('button', { name: '查看这次响应' }).last().click()
  await expect(page.locator('#response-panel')).toContainText(trace)
  expect(hits).toHaveLength(3)
  await address.fill(origin + '/missing')
  await address.press('Control+Enter')
  await expect(page.locator('.reshead .warnBadge')).toContainText('404')
  await expect(page.locator('.reshead .passBadge')).toHaveCount(0)
  const win = await app.browserWindow(page)
  for (const dark of [false, true]) {
    if (dark) await page.getByRole('button', { name: '切换主题' }).first().click()
    for (const [width, height] of [
      [1440, 900],
      [1280, 720],
      [1024, 720],
    ]) {
      await win.evaluate(
        (w, [x, y]) => {
          w.unmaximize()
          w.setContentSize(x, y)
        },
        [width, height],
      )
      await expect
        .poll(() => page.evaluate(() => [innerWidth, innerHeight]))
        .toEqual([width, height])
      const rows = await page.locator('.jsonRow').evaluateAll((rows) => {
        const panel = document.querySelector('#response-panel').getBoundingClientRect()
        return rows.filter(
          (el) =>
            el.getBoundingClientRect().bottom <= Math.min(panel.bottom, innerHeight) &&
            el.getBoundingClientRect().top >= panel.top,
        ).length
      })
      console.log(width, height, dark ? 'dark' : 'light', 'rows', rows)
      expect(rows).toBeGreaterThanOrEqual(6)
      if (process.env.SF_DEBUG_SHOTS)
        await page.screenshot({
          path: join(
            process.env.SF_DEBUG_SHOTS,
            'electron' + width + (dark ? '-dark' : '') + '.png',
          ),
        })
    }
  }
  await page.locator('.execmode').selectOption('sim')
  await page.getByRole('button', { name: '模拟发送', exact: true }).click()
  await expect(page.locator('.transport')).toHaveText('未联网')
  expect(hits).toHaveLength(4)
  await page.locator('.reshead .tools button').filter({ hasText: '存为示例' }).click()
  await page.getByLabel('示例名称').fill('离线样例')
  await page.getByRole('button', { name: '保存示例', exact: true }).click()
  await page.locator('.exampleChip .link').first().click()
  await expect(page.locator('.transport')).toContainText('示例预览')
  await expect(page.locator('.reshead')).toContainText('未执行断言')
  expect(hits).toHaveLength(4)
  await page.reload()
  await expect(page.locator('body')).toHaveClass(/dark/)
  console.log(
    'Agent 200 / 404, trace, original retry, fresh send, history view, simulation/example zero traffic and theme reload passed',
  )
} finally {
  server.closeAllConnections()
  server.close()
  try {
    await app?.close()
  } finally {
    await rm(root, { recursive: true, force: true, maxRetries: 6, retryDelay: 300 })
  }
}
