import { readFile } from 'node:fs/promises'
import { desktop, workbench } from './runtime'
import { expect, test } from '@playwright/test'

for (const shell of ['web', 'desk']) {
  test(shell + ' 从目录导出指定接口，在清单直接修改并从文档下载', async ({ page }) => {
    await workbench(page, shell)
    await page.goto('/api?shell=' + shell)
    const list = page.getByRole('region', { name: '接口清单' })
    await list.getByLabel('搜索接口清单').fill('详情')
    const treeRow = page.locator('#tree .nodeRow').filter({ hasText: '获取订单详情' })
    await treeRow.hover()
    const more = '更多操作 · 获取订单详情'
    await treeRow.getByRole('button', { name: more }).click()
    const pop = page.locator('#pop')
    await expect(pop.getByText('删除接口')).toBeVisible()
    const first = page.waitForEvent('download')
    await pop.getByText('导出 Markdown').click()
    const file = await first
    expect(file.suggestedFilename()).toBe('获取订单详情.md')
    const content = await readFile(await file.path(), 'utf8')
    expect(content).toContain('# 获取订单详情')
    expect(content).toContain('/orders/{orderId}')
    expect(content).toContain('订单编号')
    expect(content).not.toContain('更新订单')
    await expect(list).toBeVisible()
    const trigger = list.getByRole('button', { name: more })
    await trigger.press('Enter')
    await expect(pop.getByRole('button', { name: '修改接口' })).toBeFocused()
    await page.keyboard.press('Escape')
    await expect(trigger).toBeFocused()
    if (shell === 'desk') {
      await trigger.click()
      await pop.getByText('删除接口').click()
      await expect(page.locator('.dialog')).toContainText('获取订单详情')
      await page.locator('.dialog').getByText('取消', { exact: true }).click()
    }
    await trigger.click()
    await pop.getByText('修改接口').click()
    await expect(page.locator('.apiDocumentation [aria-label="接口名称"]')).toHaveValue('获取订单详情')
    const nav = page.getByRole('navigation', { name: '接口详情' })
    await nav.getByText('文档', { exact: true }).click()
    const second = page.waitForEvent('download')
    await nav.getByRole('button', { name: '导出 Markdown' }).click()
    expect(await readFile(await (await second).path(), 'utf8')).toBe(content)
  })

  test(shell + ' 宽屏下五个接口页签的内容左右对齐', async ({ page }) => {
    await page.setViewportSize({ width: 2560, height: 1271 })
    await workbench(page, shell)
    await page.goto('/api?shell=' + shell)
    await page.locator('#tree .node').filter({ hasText: '获取订单详情' }).click()
    const nav = page.getByRole('navigation', { name: '接口详情' })
    const edges = async (selector: string) => {
      const box = await page.locator(selector).first().boundingBox()
      if (!box) throw new Error('未显示 ' + selector)
      return [Math.round(box.x), Math.round(box.x + box.width)]
    }
    const content = await edges('.docReader .endpoint')
    expect(await edges('.docReader .fields')).toEqual(content)
    await nav.getByText('编辑', { exact: true }).click()
    expect(await edges('.apiDocumentation .saveBar')).toEqual(content)
    expect(await edges('.apiDocumentation [aria-label="接口名称"]')).toEqual(content)
    expect(await edges('.apiDocumentation .requestLine')).toEqual(content)
    expect(await edges('.apiDocumentation textarea')).toEqual(content)
    await nav.getByText('调试', { exact: true }).click()
    expect(await edges('.req .urlrow')).toEqual(content)
    for (const name of ['测试用例', 'Mock']) {
      await nav.getByText(name, { exact: true }).click()
      expect(await edges('.checks h1')).toEqual(content)
    }
  })

  test(shell + ' 进入项目先看清单，从目录筛选，进入文档并保留条件返回', async ({ page }) => {
    await workbench(page, shell)
    await page.goto('/api?shell=' + shell)
    const list = page.getByRole('region', { name: '接口清单' })
    const tree = page.locator('#tree')
    const rows = list.locator('tbody tr')
    await expect(list.locator('h1')).toHaveText('全部接口')
    await expect(rows).toHaveCount(shell === 'web' ? 10 : 14)
    await tree.locator('.folder').filter({ hasText: '订单管理' }).click()
    await expect(rows).toHaveCount(5)
    await list.getByLabel('按请求方法筛选').selectOption('GET')
    await expect(rows).toHaveCount(2)
    await list.getByLabel('搜索接口清单').fill('详情')
    await expect(rows).toHaveCount(1)
    await expect(page.locator('#filter')).toHaveValue('详情')
    await rows.locator('code').click()
    const nav = page.getByRole('navigation', { name: '接口详情' })
    await expect(nav.locator('[aria-current=page]')).toHaveText('文档')
    await expect(page.locator('.docReader h1')).toHaveText('获取订单详情')
    await expect(page.locator('.docReader')).toContainText('订单编号')
    await nav.getByRole('button', { name: '返回接口列表' }).click()
    await expect(list.locator('h1')).toHaveText('订单管理')
    await expect(rows).toHaveCount(1)
    await list.getByText('重置筛选').click()
    await expect(rows).toHaveCount(5)
    await tree.getByRole('button', { name: /^全部接口/ }).click()
    await expect(rows).toHaveCount(shell === 'web' ? 10 : 14)
    await tree.locator('.node').filter({ hasText: '获取订单详情' }).click()
    await nav.getByText('调试', { exact: true }).click()
    await expect(page.locator('.req h1')).toHaveText('获取订单详情')
    await tree.locator('.node').filter({ hasText: '获取订单详情' }).click()
    await expect(nav.locator('[aria-current=page]')).toHaveText('文档')
  })
}

test('子目录只含本目录和后代，翻页不丢失原始下标和返回位置', async ({ page }) => {
  await desktop(page)
  await page.addInitScript(() => {
    const items = Array.from({ length: 30 }, (_, i) => ({
      id: 'req-' + i,
      g: 0,
      m: 'GET',
      name: '订单查询 ' + i,
      url: '/orders/' + i,
      folder: i === 0 ? '明细副本' : i === 1 ? '明细' : '明细/历史',
      params: [],
      headers: [],
      token: '',
      auth: '',
      body: '',
      pre: '',
      post: '',
      assert: '',
    }))
    localStorage.setItem(
      'specferry.workbench.v1',
      JSON.stringify({ items, opened: [0], current: 0, stars: [], closed: [], history: [] }),
    )
  })
  await page.goto('/api')
  const list = page.getByRole('region', { name: '接口清单' })
  await page.locator('#tree .folder[title="明细"]').click()
  await expect(list.locator('.count')).toHaveText('29')
  await expect(list.locator('tbody tr')).toHaveCount(25)
  await list.getByLabel('下一页').click()
  await expect(list.locator('tbody tr')).toHaveCount(4)
  await list.getByRole('button', { name: '订单查询 27', exact: true }).click()
  await expect(page.locator('.docReader h1')).toHaveText('订单查询 27')
  await expect(page.locator('.docReader .endpoint')).toContainText('/orders/27')
  await page.getByRole('button', { name: '返回接口列表' }).click()
  await expect(list.locator('footer')).toContainText('26–29')
  await list.getByLabel('每页条数').selectOption('50')
  await expect(list.locator('tbody tr')).toHaveCount(29)
  await page.locator('#tree .folder[title="历史"]').click()
  await expect(list.locator('.count')).toHaveText('28')
  await list.locator('.crumbs').getByText('明细', { exact: true }).click()
  await expect(list.locator('.count')).toHaveText('29')
  for (const width of [1024, 768, 390, 320]) {
    await page.setViewportSize({ width, height: 720 })
    await expect(list.getByLabel('按请求方法筛选')).toBeInViewport()
    expect(
      await page.locator('#content').evaluate((el) => el.scrollWidth - el.clientWidth),
    ).toBeLessThanOrEqual(1)
  }
})
test('清单创建接口直接进入调试，普通点击再次进入文档', async ({ page }) => {
  await desktop(page)
  await page.goto('/api')
  const list = page.getByRole('region', { name: '接口清单' })
  await list.getByRole('button', { name: '新建接口' }).click()
  await page.getByText('HTTP 接口', { exact: true }).last().click()
  await page.locator('#dlgName').fill('订单概览')
  await page.locator('#dlgEndpoint').fill('/orders/summary')
  await page.getByRole('button', { name: '创建并调试', exact: true }).click()
  await expect(page.locator('.req h1')).toHaveText('订单概览')
  await expect(page).toHaveURL(/\/api$/)
  await page.locator('.endpointNav .backList').click()
  await list.getByText('订单概览', { exact: true }).click()
  await expect(page.locator('.docReader .endpoint')).toContainText('/orders/summary')
})
