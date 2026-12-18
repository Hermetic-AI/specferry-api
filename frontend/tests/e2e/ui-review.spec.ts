import { desktop, onlineProject } from './runtime'
import { enterDebug } from './enterDebug'
import { expect, test, type Page } from '@playwright/test'

const key = 'specferry.workbench.v1'
const param = (page: Page) => page.getByPlaceholder('参数名', { exact: true }).first()
const saved = (page: Page) => page.evaluate((k) => JSON.parse(localStorage.getItem(k) || '{}'), key)
const history = (page: Page) => page.locator('.historyOpener').click()
test.beforeEach(async ({ context, page }, info) => {
  if (info.title.startsWith('web ')) await onlineProject(page)
  else await desktop(page)
  await context.route('**/*.specferry.test/**', (route) => route.abort())
})

test('首次快存、刷新、自动保存后手动保存，ID 稳定且没有自身冲突', async ({ page }) => {
  await page.goto('/api')
  await enterDebug(page)
  for (const name of ['fast', 'autosave']) {
    await param(page).fill(name)
    if (name === 'autosave')
      await expect.poll(async () => (await saved(page)).items[0].params[0][0]).toBe(name)
    await page.keyboard.press('Control+s')
    await expect(page.locator('.stateControl')).toContainText('已存本机')
    await page.waitForTimeout(600)
    await expect(page.getByRole('dialog')).toHaveCount(0)
    const { items } = await saved(page)
    expect(items[0].dirty).toBe(false)
    expect(items[0].params[0][0]).toBe(name)
    await page.reload()
    await enterDebug(page)
    await expect(param(page)).toHaveValue(name)
    await page.keyboard.press('Control+s')
    await page.waitForTimeout(400)
    expect((await saved(page)).items[0].id).toBe(items[0].id)
  }
})

test('两页修改同一项，关闭后可重新处理，另存副本保留两份', async ({ page, context }) => {
  const other = await context.newPage()
  await desktop(other)
  await Promise.all([page.goto('/api'), other.goto('/api')])
  await Promise.all([enterDebug(page), enterDebug(other)])
  await Promise.all([param(page).fill('one'), param(other).fill('two')])
  await page.keyboard.press('Control+s')
  const modal = other.getByRole('dialog')
  await expect(modal).toContainText('1 个接口')
  await expect(modal).toContainText('我的改动 · 请求参数')
  await expect(modal).toContainText('已存版本的改动 · 请求参数')
  await other.keyboard.press('Escape')
  await expect(param(other)).toHaveValue('two')
  await other.getByRole('button', { name: '处理冲突' }).click()
  await modal.getByText('将我的改动另存副本').click()
  await expect(modal).toHaveCount(0)
  await expect.poll(async () => (await saved(page)).items.length).toBe(15)
  const data = (await saved(other)).items
  expect(data[0].params[0][0]).toBe('one')
  expect(data.at(-1).params[0][0]).toBe('two')
})

test('写入失败保留编辑，提示保存失败', async ({ page }) => {
  await page.addInitScript((k) => {
    const set = Storage.prototype.setItem
    Storage.prototype.setItem = function (name, value) {
      if (name === k) throw new DOMException('quota', 'QuotaExceededError')
      set.call(this, name, value)
    }
  }, key)
  await page.goto('/api')
  await enterDebug(page)
  await param(page).fill('unsaved')
  await page.keyboard.press('Control+s')
  await expect(page.locator('.stateControl')).toContainText('保存失败')
  await expect(param(page)).toHaveValue('unsaved')
  await expect(page.getByText('已保存到本地')).toHaveCount(0)
})

for (const shell of ['web', 'desk']) {
  test(shell + ' 展开确实放大响应，搜索、展开逐层关闭', async ({ page }) => {
    await page.goto('/api?shell=' + shell)
    await enterDebug(page)
    const expand = page.getByRole('button', { name: '展开响应' })
    await expect(expand).toBeVisible()
    const height = () => page.locator('#response').evaluate((el) => el.clientHeight)
    const before = await height()
    const scroll = await page.locator('#content').evaluate((el) => {
      el.scrollTop = 36
      return el.scrollTop
    })
    await expand.click()
    await expect(page.locator('.req')).toBeHidden()
    expect(await height()).toBeGreaterThan(before)
    await page.keyboard.press('Control+k')
    await page.keyboard.type('order')
    const input = page.locator('#query')
    await expect(input).toHaveValue('order')
    await input.fill('no_such_item_xxx')
    await expect(page.getByText('没有匹配结果')).toBeVisible()
    await input.fill('订单')
    await input.dispatchEvent('keydown', { key: 'Enter', isComposing: true })
    await expect(input).toBeFocused()
    await input.fill('')
    for (let i = 0; i < 15; i++) await page.keyboard.press('ArrowDown')
    const selected = page
      .getByRole('option', { selected: true })
      .and(page.locator('#results .choice'))
    await expect(selected).toBeInViewport()
    expect(
      await selected.evaluate(
        (el) =>
          el.getBoundingClientRect().bottom <= el.parentElement!.getBoundingClientRect().bottom + 1,
      ),
    ).toBe(true)
    await page.keyboard.press('Escape')
    await expect(page.getByRole('button', { name: '还原响应' })).toBeFocused()
    await expect(page.locator('.req')).toBeHidden()
    await page.keyboard.press('Escape')
    await expect(expand).toBeFocused()
    expect(await page.locator('#content').evaluate((el) => el.scrollTop)).toBe(scroll)
  })
}

for (const width of [320, 390, 768, 1020, 1024]) {
  test('目录首次聚焦和键盘输入 ' + width, async ({ page }) => {
    await page.setViewportSize({ width, height: 844 })
    await page.goto('/api')
    await expect(page.locator('.overview')).toBeVisible()
    await page.keyboard.press('/')
    await page.keyboard.type('test/')
    await expect(page.locator('#filter')).toHaveValue('test/')
    await page.locator('#filter').fill('订单')
    if (width <= 1020) {
      await page.keyboard.press('Escape')
      await expect(page.locator('.overview [aria-label="目录"]')).toBeFocused()
      await page.keyboard.press('/')
      await page.locator('#side .node').filter({ hasText: '创建订单' }).first().click()
      await expect(page.locator('.docReader h1')).toBeFocused()
    }
    expect(
      await page.locator('#content').evaluate((el) => el.scrollWidth - el.clientWidth),
    ).toBeLessThanOrEqual(1)
  })
}

test('页签键盘选中、面板关联与示例折叠', async ({ page }) => {
  await page.goto('/api')
  await enterDebug(page)
  await expect(page.locator('#response-panel')).toBeEmpty()
  await page.getByText('查看内置示例').click()
  await expect(page.locator('#response-panel')).toContainText('orderId')
  for (const group of await page.getByRole('tablist').all()) {
    const tabs = group.getByRole('tab')
    const count = await tabs.count()
    await tabs.first().focus()
    for (const [key, index] of [
      ['End', count - 1],
      ['ArrowRight', 0],
      ['ArrowLeft', count - 1],
      ['Home', 0],
    ] as const) {
      await page.keyboard.press(key)
      await expect(tabs.nth(index)).toBeFocused()
      await expect(group.getByRole('tab', { selected: true })).toHaveCount(1)
      await expect(
        page.locator('#' + (await tabs.nth(index).getAttribute('aria-controls'))),
      ).toHaveAttribute('aria-labelledby', (await tabs.nth(index).getAttribute('id'))!)
    }
  }
})

test('模拟重试、切换环境预览和取消、旧记录只读', async ({ page }) => {
  let traffic = 0
  page.on('request', (request) => {
    if (request.url().includes('api.specferry.test')) traffic++
  })
  await page.goto('/api')
  await enterDebug(page)
  await page.getByRole('button', { name: '切换主题' }).first().click()
  await page.locator('.execmode').selectOption('sim')
  await page.getByRole('button', { name: '模拟发送', exact: true }).click()
  await expect(page.locator('.responseSource')).toContainText('开发环境 · 模拟执行')
  await expect(page.locator('#response-panel')).toContainText('orderId')
  await history(page)
  await page.getByText('按原条件重试').click()
  await expect.poll(async () => (await saved(page)).history?.length).toBe(5)
  await page.locator('.environment').selectOption('1')
  await expect(page.locator('.responseSource')).toContainText('开发环境')
  await history(page)
  await page.getByLabel('历史范围').selectOption({ label: '全部接口' })
  await expect(page.locator('.histItem').filter({ hasText: '旧记录' })).toHaveCount(3)
  await expect(
    page.locator('.histItem').filter({ hasText: '旧记录' }).getByRole('button'),
  ).toHaveCount(0)
  await page.getByText('预览本次发送').first().click()
  await expect(page.locator('.comparison')).toContainText('开发环境')
  await expect(page.locator('.comparison')).toContainText('测试环境')
  await page.getByText('取消', { exact: true }).click()
  expect((await saved(page)).history.length).toBe(5)
  await history(page)
  await page.getByText('预览本次发送').first().click()
  await page.getByRole('button', { name: '模拟发送 GET 获取订单详情' }).click()
  await expect.poll(async () => (await saved(page)).history?.length).toBe(6)
  expect(traffic).toBe(0)
})

test('搜索回车打开当前选中项，参数中的斜杠保留', async ({ page }) => {
  await page.goto('/api')
  await enterDebug(page)
  await param(page).fill('')
  await page.keyboard.type('a/b')
  await expect(param(page)).toHaveValue('a/b')
  await page.keyboard.press('Control+k')
  await page.keyboard.insertText('创建订单')
  await expect(page.locator('#results .sel')).toContainText('创建订单')
  await page.keyboard.press('Enter')
  await expect(page.locator('.docReader h1')).toHaveText('创建订单')
  await page.locator('.endpointNav').getByText('调试', { exact: true }).click()
  await expect(page.locator('.req h1')).toHaveText('创建订单')
  await expect(
    page.getByRole('tablist', { name: '请求' }).getByRole('tab', { selected: true }),
  ).toHaveText('请求体')
})

test('窄屏发送摘要可展开，切换后更新环境与位置', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto('/api')
  await enterDebug(page)
  const summary = page.locator('.executionSummary')
  await expect(summary).toContainText('开发环境')
  await summary.click()
  await page.locator('.environment').selectOption('1')
  await page.locator('.execmode').selectOption('sim')
  await summary.click()
  await expect(summary).toContainText('测试环境 · 模拟执行')
  await expect(page.getByRole('button', { name: '模拟发送', exact: true })).toBeVisible()
})

test('拦截请求验证 HTTP、断言及网络失败仍标记来源', async ({ page }) => {
  let status = 503
  await page.route('**/*.specferry.test/**', async (route) => {
    if (!status) return route.abort()
    await route.fulfill({
      status,
      json: { data: {} },
      headers: { 'Access-Control-Allow-Origin': '*' },
    })
  })
  await page.goto('/api')
  await enterDebug(page)
  await page.locator('.execmode').selectOption('browser')
  const send = page.locator('.send button').first()
  for (status of [503, 201, 0]) {
    await send.click()
    if (status) await expect(page.locator('.reshead')).toContainText(String(status))
    else await expect(page.locator('#response-panel .failcard')).toBeVisible()
    if (status === 201) await expect(page.locator('.assertFailBar')).toContainText('断言失败')
    await expect(page.locator('.responseSource')).toContainText('开发环境 · 浏览器直连')
  }
})
