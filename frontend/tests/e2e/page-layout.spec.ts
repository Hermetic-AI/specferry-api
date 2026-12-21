import { desktop, workbench } from './runtime'
import { enterDebug } from './enterDebug'
import { expect, test, type Page } from '@playwright/test'

const widths = [390, 768, 1020, 1024, 1280, 1366, 1440]
async function checkLayout(page: Page, selector: string) {
  const issues = await page.locator('#content').evaluate((el, selector) => {
    const issues: string[] = []
    if (el.scrollWidth > el.clientWidth + 1) issues.push('内容横向溢出')
    const controls = [...el.querySelectorAll(selector)].filter(
      (node) => node.getClientRects().length,
    )
    for (const [index, node] of controls.entries()) {
      const a = node.getBoundingClientRect()
      const parent = node.closest('.req, .settingRow, .page, .benchPanel')!.getBoundingClientRect()
      if (
        !a.width ||
        a.left < parent.left - 1 ||
        a.right > parent.right + 1 ||
        a.right > innerWidth + 1
      )
        issues.push(node.outerHTML.slice(0, 90))
      for (const other of controls.slice(index + 1)) {
        const b = other.getBoundingClientRect()
        if (
          Math.min(a.right, b.right) - Math.max(a.left, b.left) > 1 &&
          Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top) > 1
        )
          issues.push(node.className + ' 与 ' + other.className + ' 重叠')
      }
    }
    return issues
  }, selector)
  expect(issues).toEqual([])
}

for (const shell of ['web', 'desk']) {
  test(shell + ' 调试页标题、发送和反馈', async ({ page }) => {
    await workbench(page, shell)
    await page.goto('/api?shell=' + shell)
    await enterDebug(page)
    const title = page.locator('.req h1')
    await expect(title).toHaveText('获取订单详情')
    for (const width of widths) {
      await page.setViewportSize({ width, height: width === 1024 ? 640 : 844 })
      await expect(page.locator('.send button').first()).toBeInViewport({ ratio: 1 })
      if (shell === 'desk') await expect(page.locator('.stateControl')).toBeVisible()
      else await expect(page.locator('.req .title')).toContainText('线上订单')
      expect(
        await title.evaluate((el) => el.clientWidth > 0 && el.clientWidth >= el.scrollWidth),
      ).toBe(true)
      await checkLayout(
        page,
        '.title h1,.title button,.urlrow .url,.urlrow select,.executionSummary,.send,.hostLine button',
      )
      if (width === 1024) await expect(page.locator('.sampleNotice')).toBeInViewport({ ratio: 1 })
    }
  })
}
test('设置行可见并能用键盘访问、导出脱敏备份', async ({ page }) => {
  await desktop(page)
  await page.goto('/settings')
  const controls = page.locator('.settingRow button,.settingRow select,.settingRow summary')
  await expect(controls.first()).toBeVisible()
  for (const width of widths) {
    await page.setViewportSize({ width, height: 768 })
    await checkLayout(
      page,
      '.settingRow button,.settingRow select,.settingRow summary,.settingRow label',
    )
    for (const ctrl of await controls.all()) {
      await ctrl.focus()
      await expect(ctrl).toBeInViewport()
    }
  }
  const downloaded = page.waitForEvent('download')
  await page.getByRole('button', { name: '导出', exact: true }).click()
  expect((await downloaded).suggestedFilename()).toMatch(/backup.*json/)
})

test('窄屏参数、模型编辑、分区导航和测试范围', async ({ page }) => {
  await desktop(page)
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto('/api')
  await enterDebug(page)
  await page.locator('.stateControl').click()
  await expect(page.locator('#save-details')).toContainText('复制全名')
  await page.locator('.paramSummary button').first().click()
  await expect(page.getByPlaceholder('参数名', { exact: true }).first()).toBeVisible()
  await page.goto('/models')
  await page.getByTitle('编辑模型').click()
  await page.locator('.fieldSummary button').first().click()
  const row = page.locator('.modelFields .editing')
  const text = row.locator('input[type=text]')
  await text.first().fill('payment.method')
  await text.last().fill('支付渠道与收款信息'.repeat(10))
  await expect(row.locator('.fieldSummary')).toContainText('payment.method')
  await checkLayout(page, '.fieldSummary button,.editing input,.editing select,.editing .icon')
  await page.goto('/collection')
  await page.getByLabel('集合设置分区').selectOption('basic')
  await expect(page.locator('.pane h3').first()).toBeFocused()
  await page.goto('/test')
  await expect(page.locator('.runSummary')).toContainText('6/11')
  await page.locator('.runItem').last().scrollIntoViewIfNeeded()
  await expect(page.locator('.runActions')).toBeInViewport({ ratio: 1 })
  await page.getByText('按自定义场景', { exact: true }).click()
  await expect(page.locator('.runSummary')).toContainText('场景')
})

test('任务页在手机宽度下保留主要操作', async ({ page }) => {
  await desktop(page)
  await page.setViewportSize({ width: 390, height: 844 })
  for (const route of ['docs', 'history', 'catalog', 'envs', 'login', 'team', 'formats', 'sync']) {
    await page.goto('/' + route)
    await expect(page.locator('#content h1').first()).toBeVisible()
    await checkLayout(
      page,
      '.publishingActions button,.envTools button,.historyRows button,.flow-choice select',
    )
    if (route === 'history') {
      await page.getByText('快照', { exact: true }).first().click()
      await expect(page.locator('.panel[tabindex="-1"]')).toBeFocused()
    }
    if (route === 'login') await expect(page.locator('#side')).toHaveCount(0)
  }
})

test('在线预览按目标隔离，提交携带基准，冲突后不可直接写入', async ({ page }) => {
  const writes: URL[] = []
  let conflicts = false
  await page.route('**/v1/**', async (route) => {
    const url = new URL(route.request().url())
    if (url.pathname.endsWith('/import/openapi/preview')) {
      await route.fulfill({
        json: {
          baseRev: 7,
          planToken: 'plan-check',
          changes: [
            { action: 'update', identity: 'GET /orders', kind: 'operation', objectId: 'obj1' },
          ],
          conflicts: conflicts ? [{ message: '同名冲突' }] : [],
          losses: [],
        },
      })
    } else if (url.pathname.endsWith('/import/openapi')) {
      writes.push(url)
      await route.fulfill({ status: 409, json: { code: 'PLAN_STALE', message: '版本已变化' } })
    } else {
      const fixtures: Record<string, unknown> = {
        meta: { name: 'SpecFerry', version: '1', apiVersion: 'v1' },
        me: { userId: 'local-test', displayName: '测试', username: 'test' },
        projects: [
          { projectId: 'alpha', displayName: '预览项目', slug: 'alpha', workspaceId: 'w' },
        ],
        capabilities: { projectId: 'alpha', actions: ['contract.write', 'contract.read'] },
        lines: [{ lineId: 'lineA', name: '测试线', rev: 7, rootHash: 'a'.repeat(64) }],
      }
      await route.fulfill({ json: fixtures[url.pathname.split('/').pop()!] ?? [] })
    }
  })
  await page.goto('/formats')
  await expect(page.locator('.flow-choice')).toContainText('预览项目')
  const panel = page.locator('#serverPanel')
  const source = panel.locator('textarea').first()
  await source.fill('{"openapi":"3.1.0"}')
  const preview = panel.getByText('预览服务端变更', { exact: true })
  const confirm = panel.getByRole('button', { name: '确认按计划导入' })
  await preview.click()
  await expect(panel.locator('.review-plan')).toContainText('预览项目 / 测试线 · 第 7 版')
  await expect(confirm).toBeEnabled()
  await page.locator('.flow-choice select').selectOption('export')
  await page.locator('.flow-choice select').selectOption('import')
  await expect(confirm).toHaveCount(0)
  await preview.click()
  await expect(confirm).toBeEnabled()
  await source.fill('{"openapi":"3.1.1"}')
  await expect(confirm).toHaveCount(0)
  conflicts = true
  await preview.click()
  await expect(confirm).toBeDisabled()
  expect(writes).toHaveLength(0)
  conflicts = false
  await preview.click()
  await confirm.click()
  await expect.poll(() => writes.length).toBe(1)
  expect(writes[0]?.searchParams.get('expectedRev')).toBe('7')
  expect(writes[0]?.searchParams.get('planToken')).toBe('plan-check')
  await expect(confirm).toHaveCount(0)
})

test('同名接口切换使用当前路径，返回调试保留选中接口', async ({ page }) => {
  await desktop(page)
  await page.goto('/api')
  await enterDebug(page)
  await expect(page.locator('.req h1')).toBeVisible()
  await page.locator('.title .btn').click()
  await expect
    .poll(() => page.evaluate(() => !!localStorage.getItem('specferry.workbench.v1')))
    .toBe(true)
  await page.evaluate(() => {
    const key = 'specferry.workbench.v1'
    const state = JSON.parse(localStorage.getItem(key)!)
    state.items[1].name = state.items[0].name
    localStorage.setItem(key, JSON.stringify(state))
  })
  await page.reload()
  await page.setViewportSize({ width: 390, height: 844 })
  const duplicates = page.locator('.overview .name').filter({ hasText: '获取订单详情' })
  await expect(duplicates).toHaveCount(2)
  await duplicates.first().click()
  const endpoint = page.locator('.docReader .endpoint')
  await expect(endpoint).toContainText('GET')
  const initial = await endpoint.locator('code').innerText()
  await page.locator('.endpointNav .backList').click()
  await duplicates.last().click()
  await expect(endpoint).toContainText('POST')
  await expect(endpoint.locator('code')).not.toHaveText(initial)
  await page.locator('.endpointNav').getByText('调试', { exact: true }).click()
  await expect(page.locator('.url .method')).toContainText('POST')
})

test('切换环境后主机自动展开，执行位置独立', async ({ page }) => {
  await desktop(page)
  await page.goto('/api')
  await enterDebug(page)
  const host = page.locator('.hostLine code')
  await expect(host).toContainText('dev.')
  await page.locator('.execmode').selectOption('sim')
  await page.locator('.environment').selectOption('1')
  await expect(page.locator('.varsDetail')).toBeVisible()
  await expect(page.locator('.varsDetail')).toContainText(await host.innerText())
  await expect(page.locator('.execmode')).toHaveValue('sim')
  await page.locator('.varsToggle').click()
  await expect(page.locator('.varsDetail')).toBeHidden()
})

test('桌面端本地导入切换操作后必须重新解析', async ({ page }) => {
  await desktop(page)
  await page.goto('/formats')
  const local = page.locator('#importPanel')
  await local.getByLabel('文件格式').selectOption('curl')
  await local.locator('textarea').first().fill('curl https://example.test/orders')
  await local.getByRole('button', { name: '解析预览' }).click()
  const confirm = local.getByRole('button', { name: /确认导入 1 条/ })
  await expect(confirm).toBeVisible()
  const target = page.locator('.flow-choice select')
  await target.selectOption('export')
  await target.selectOption('import')
  await expect(confirm).toHaveCount(0)
})
