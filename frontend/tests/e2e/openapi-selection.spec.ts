import { expect, test } from '@playwright/test'
import { readFile } from 'node:fs/promises'
import { desktop, onlineProject } from './runtime'

test('本地同名接口须按 ID 选择，切换保留项使旧下载失效', async ({ page }, info) => {
  await desktop(page)
  await page.addInitScript(() => {
    const items = ['local-first', 'local-second'].map((id) => ({
      id,
      name: '查询订单',
      g: 0,
      m: 'GET',
      url: '{{baseUrl}}/orders',
      params: [['q', '', 'Query', id]],
      headers: [],
      auth: '无需认证',
    }))
    localStorage.setItem(
      'specferry.workbench.v1',
      JSON.stringify({
        items,
        current: 0,
        opened: [0],
        closed: [],
        stars: [],
        history: [],
      }),
    )
  })
  await page.goto('/export')
  const panel = page.locator('#exportPanel')
  await panel.getByRole('button', { name: '整个集合' }).click()
  await panel.locator('select').first().selectOption('openapi-json')
  const generate = panel.getByTitle('生成转换预览')
  await expect(generate).toBeDisabled()
  await expect(panel).toContainText('GET /orders')
  await page.screenshot({ path: info.outputPath('local-before.png') })
  await panel.getByRole('radio', { name: /local-first/ }).check()
  await expect(panel).toContainText('local-second）未选中')
  await generate.click()
  const confirm = page.getByRole('button', { name: /确认脱敏并生成|已核对，生成分享副本/ })
  if (await confirm.isVisible()) await confirm.click()
  const download = panel.getByRole('button', { name: /下载 specferry/ })
  await expect(download).toBeEnabled()
  const [file] = await Promise.all([page.waitForEvent('download'), download.click()])
  const doc = JSON.parse(await readFile(await file.path(), 'utf8'))
  expect(doc.paths['/orders'].get.parameters[0].description).toBe('local-first')
  await panel.getByRole('radio', { name: /local-second/ }).check()
  await expect(download).toBeDisabled()
  await expect(panel).toContainText('预览已过期')
  await page.screenshot({ path: info.outputPath('local-after.png') })
})

test('在线下载前由服务端确认同一版本和所选 ID，列出实际损失', async ({ page }, info) => {
  await onlineProject(page)
  const candidates = ['team-first', 'team-second'].map((id) => ({ id, name: '查询订单' }))
  const selection = { expectedRev: 8, keep: ['team-second'] }
  const calls: string[] = []
  await page.route('**/v1/projects/online/lines/main/export/openapi**', async (route) => {
    const req = route.request()
    const preview = req.url().endsWith('/preview')
    const initial = req.method() === 'GET'
    calls.push(req.method() + (preview ? ' preview' : ' download'))
    if (!initial) expect(req.postDataJSON()).toEqual(selection)
    if (preview) {
      return route.fulfill({
        json: {
          rev: 8,
          conflicts: [{ method: 'GET', path: '/orders', candidates }],
          losses: initial
            ? [{ severity: 'blocked', fallback: '需选择保留项' }]
            : [{ severity: 'warning', objectId: 'team-first', fallback: '未导出对象' }],
        },
      })
    }
    return route.fulfill({ json: { openapi: '3.1.0' } })
  })
  await page.goto('/export')
  await page.getByRole('button', { name: '检查冲突与损失' }).click()
  const download = page.getByRole('button', { name: '下载文档' })
  await expect(download).toBeDisabled()
  await expect(page.locator('#serverPanel')).toContainText('第 8 版')
  await page.getByRole('radio', { name: /team-second/ }).check()
  await expect(page.locator('#serverPanel')).toContainText('未导出对象')
  await page.screenshot({ path: info.outputPath('online-stub.png') })
  await Promise.all([page.waitForEvent('download'), download.click()])
  expect(calls).toEqual(['GET preview', 'POST preview', 'POST download'])
})

test('在线分支版本变化后禁止旧预览下载，重新检查才能继续', async ({ page }) => {
  await onlineProject(page)
  let rev = 4
  let downloads = 0
  page.on('download', () => downloads++)
  await page.route('**/v1/projects/online/lines/main/export/openapi**', async (route) => {
    if (route.request().method() === 'GET') {
      return route.fulfill({ json: { rev, conflicts: [], losses: [] } })
    }
    expect(route.request().postDataJSON()).toEqual({ expectedRev: 4, keep: [] })
    rev++
    return route.fulfill({
      status: 409,
      json: { code: 'EXPECTED_REV_MISMATCH', message: '版本不一致' },
    })
  })
  await page.goto('/export')
  const check = page.getByRole('button', { name: '检查冲突与损失' })
  await check.click()
  const download = page.getByRole('button', { name: '下载文档' })
  await download.click()
  await expect(download).toHaveCount(0)
  await expect(page.locator('#serverPanel')).toContainText('请重新检查冲突与损失')
  await check.click()
  await expect(page.locator('#serverPanel')).toContainText('第 5 版')
  await expect(download).toBeEnabled()
  expect(downloads).toBe(0)
})
