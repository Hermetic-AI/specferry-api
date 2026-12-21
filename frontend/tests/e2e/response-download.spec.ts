import { readFile } from 'node:fs/promises'
import { createServer } from 'node:http'
import { expect, test, type Page } from '@playwright/test'
import { onlineProject } from './runtime'
import { enterDebug } from './enterDebug'

// The team platform is stubbed. Business requests cross a real loopback HTTP socket.
const body = Buffer.alloc(1_160_000, 65)
const hits: string[] = []
let origin: string
const server = createServer((req, res) => {
  res.setHeader('Access-Control-Allow-Origin', '*')
  res.setHeader('Access-Control-Allow-Methods', 'GET, POST, OPTIONS')
  res.setHeader('Access-Control-Allow-Headers', '*')
  req.resume()
  if (req.method === 'OPTIONS') return res.end()
  hits.push(req.method + ' ' + req.url?.split('?')[0])
  res.setHeader('Content-Type', 'application/octet-stream')
  res.end(body)
})
test.beforeAll(async () => {
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  const address = server.address()
  if (!address || typeof address === 'string') throw new Error('回显服务未启动')
  origin = 'http://127.0.0.1:' + address.port
})
test.afterAll(() => {
  server.closeAllConnections()
  server.close()
})
test.beforeEach(async ({ page, baseURL }) => {
  hits.length = 0
  await page.route('**/*', (route) => {
    const target = new URL(route.request().url()).origin
    return target === origin || target === new URL(baseURL!).origin
      ? route.continue()
      : route.abort()
  })
  await onlineProject(page)
})

async function savePreview(page: Page) {
  const file = page.waitForEvent('download')
  await page.getByRole('button', { name: '下载响应预览' }).click()
  const result = await file
  expect(result.suggestedFilename()).toContain('partial')
  expect((await readFile(await result.path())).equals(body.subarray(0, 1024 * 1024))).toBe(true)
}

test('Web 在线 · 不支持文件选择器时截断 POST 只保存预览', async ({ page }) => {
  await page.addInitScript(() =>
    Object.defineProperty(window, 'showSaveFilePicker', { value: undefined }),
  )
  await page.goto('/api')
  await enterDebug(page, '创建订单')
  await page.getByRole('textbox', { name: '请求地址' }).fill(origin + '/big')
  await page.getByRole('button', { name: '发送', exact: true }).click()
  const full = page.getByRole('button', { name: '重新请求完整内容' })
  await expect(full).toBeDisabled()
  await expect(page.locator('.dlFullBar')).toContainText('POST')
  expect(hits).toEqual(['POST /big'])
  await savePreview(page)
  expect(hits).toEqual(['POST /big'])
})

test('Web 在线 · 重新请求 GET 分别取消确认、取消选文件和确认保存', async ({ page }) => {
  await page.addInitScript(() => {
    let attempts = 0
    Object.defineProperty(window, 'showSaveFilePicker', {
      value: async () => {
        if (++attempts === 1) throw new DOMException('取消', 'AbortError')
        const parts: Uint8Array[] = []
        return {
          createWritable: async () => ({
            write: (chunk: Uint8Array) => parts.push(chunk),
            close: () => {
              document.body.dataset.savedBytes = String(
                parts.reduce((sum, part) => sum + part.byteLength, 0),
              )
            },
          }),
        }
      },
    })
  })
  await page.goto('/api')
  await enterDebug(page)
  const input = page.getByRole('textbox', { name: '请求地址' })
  await input.fill(origin + '/big')
  await page.getByRole('button', { name: '发送', exact: true }).click()
  await savePreview(page)
  await input.fill(origin + '/changed')
  const full = page.getByRole('button', { name: '重新请求完整内容' })
  const dialog = page.getByRole('dialog')
  await full.click()
  await expect(dialog).toContainText('GET ' + origin + '/big')
  await expect(dialog).toContainText('原环境')
  await expect(dialog).toContainText('副作用')
  await dialog.getByRole('button', { name: '取消', exact: true }).click()
  expect(hits).toEqual(['GET /big'])
  for (const status of ['取消', '完整下载完成']) {
    await full.click()
    await dialog.getByRole('button', { name: '确认重新请求并保存' }).click()
    await expect(page.locator('.dlFullBar')).toContainText(status)
    expect(hits).toEqual(status === '取消' ? ['GET /big'] : ['GET /big', 'GET /big'])
  }
  await expect(page.locator('body')).toHaveAttribute('data-saved-bytes', String(body.length))
})
