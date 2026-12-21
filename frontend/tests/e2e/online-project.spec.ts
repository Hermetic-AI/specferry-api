import { expect, test } from '@playwright/test'
import { objectDigest, rootDigest } from '../../src/utils/merge3'

test('在线目录和接口写入、回读、移动与删除，管理页可往返', async ({ page }) => {
  const projectId = 'p',
    lineId = 'line',
    workspaceId = 'w'
  let rev = 0
  const objects: Record<string, Record<string, unknown>> = {}
  const project = {
    projectId,
    workspaceId,
    displayName: '差旅',
    slug: 'private-project',
    state: 'ACTIVE',
    canManage: true,
    canRead: true,
  }
  const space = {
    workspaceId,
    displayName: '飞鹤',
    slug: 'private-space',
    state: 'ACTIVE',
    canManage: true,
  }
  await page.route('**/v1/**', async (route) => {
    const req = route.request(),
      key = new URL(req.url()).pathname.split('/').pop()!
    if (key === 'changes') {
      const body = req.postDataJSON()
      expect(body.expectedRev).toBe(rev)
      expect(req.headers()['idempotency-key']).toBeTruthy()
      for (const c of body.changes) {
        const id = c.id ?? c.object.id
        if (objects[id]) expect(c.ifDigest).toBe(objectDigest(objects[id]!))
        if (c.op === 'delete') delete objects[id]
        else objects[id] = c.object
      }
      rev++
      return route.fulfill({ json: { rev, rootHash: rootDigest(objects), replay: false } })
    }
    const rootHash = rootDigest(objects)
    const fixtures: Record<string, unknown> = {
      meta: { name: 'SpecFerry', version: '1', apiVersion: 'v1' },
      me: { userId: 'a', username: 'writer', displayName: '测试员' },
      workspaces: [space],
      management: [space],
      projects: [project],
      lines: [{ lineId, name: 'main', rev, rootHash }],
      capabilities: {
        projectId,
        actions: ['contract.read', 'contract.write', 'manual.write', 'member.manage'],
      },
      snapshot: {
        projectId,
        lineId,
        rev,
        rootHash,
        objects: Object.values(objects).map((object) => ({ object, digest: objectDigest(object) })),
      },
    }
    return route.fulfill({ json: fixtures[key] ?? [] })
  })
  const btn = (name: string) => page.getByRole('button', { name, exact: true })
  await page.goto('/api')
  await expect(btn('当前项目')).toContainText('差旅')
  await expect(page.getByText('差旅还没有接口')).toBeVisible()
  await page.locator('.newEntry').click()
  await page.getByText('接口目录', { exact: true }).last().click()
  await page.locator('.dialog input').first().fill('订单管理')
  await btn('创建目录').click()
  const folder = page.locator('#tree .folder')
  await expect(folder).toContainText('订单管理')
  await page.locator('.newEntry').click()
  await page.getByText('HTTP 接口', { exact: true }).last().click()
  await expect(page).toHaveURL(/\/api$/)
  await page.locator('#dlgName').fill('订单详情')
  await page.locator('#dlgEndpoint').fill('/orders')
  await page.getByLabel('保存目录').selectOption({ label: '订单管理' })
  await btn('创建并调试').click()
  await expect(page.locator('.req h1')).toHaveText('订单详情')
  await expect(folder).toContainText('1')
  await page.locator('.req .title .btn').click()
  await page.locator('#dlgName').fill('订单明细')
  await btn('保存到项目').click()
  await expect(page.locator('.req h1')).toHaveText('订单明细')
  await btn('目录操作').click()
  await page.getByText('删除目录', { exact: true }).last().click()
  await btn('确认删除').click()
  await expect(folder).toHaveCount(0)
  await expect(page.locator('#tree .node')).toHaveText(/订单明细/)
  expect(Object.values(objects)[0]?.parentId).toBeNull()
  await page.reload()
  await expect(page.locator('#tree .node')).toContainText('订单明细')
  await page.locator('#tree .node').hover()
  await page.locator('#tree').getByRole('button', { name: '更多操作 · 订单明细' }).click()
  await expect(page.locator('#pop')).not.toContainText('导出 Markdown')
  await btn('删除接口').click()
  await btn('确认删除').click()
  await expect(page.getByText('差旅还没有接口')).toBeVisible()
  expect(rev).toBe(5)
  for (const [label, address] of [
    ['WebSocket', 'wss://example.test/live'],
    ['MCP 服务', 'https://example.test/mcp'],
    ['A2A 智能体', 'https://example.test/agent'],
  ] as const) {
    await page.locator('.newEntry').click()
    await page.locator('#pop').getByText(label, { exact: true }).click()
    await page.locator('#dlgName').fill('示例 ' + label)
    await page.locator('#dlgEndpoint').fill(address)
    await page.locator('.dialog .actions .primary').click()
    await expect(page.locator('#tree')).toContainText('示例 ' + label)
  }
  await page.reload()
  await expect(page.locator('#tree .node')).toHaveCount(3)
  await page.locator('.newEntry').click()
  await page.locator('#pop').getByText('导入 cURL').click()
  await page.locator('.dialog textarea').first().fill("curl 'https://example.test/orders?page=private-value' -H 'X-Client: private-header'")
  await btn('解析').click()
  await btn('应用到表单').click()
  await page.locator('#dlgName').fill('导入订单')
  await page.locator('.dialog .actions .primary').click()
  await expect(page.locator('#tree')).toContainText('导入订单')
  expect(JSON.stringify(objects)).not.toContain('private-')
  await page.reload()
  await expect(page.locator('#tree .node')).toHaveCount(4)
  await btn('空间与项目').click()
  await expect(page).toHaveURL(/\/projects$/)
  await expect(page.locator('.projectFace')).toContainText('差旅')
  await expect(page.locator('.management')).not.toContainText(/private-space|private-project/)
  await btn('列表视图').click()
  await page.locator('.directory .btn.primary').click()
  await expect(page.getByText('从 OpenAPI 开始')).toBeVisible()
  await btn('取消').click()
  const crumbs = page.getByRole('navigation', { name: '管理路径' })
  await expect(crumbs).toContainText('飞鹤')
  await expect(crumbs).toContainText('差旅')
  await crumbs.getByRole('button', {name: '空间操作'}).click()
  await page.locator('#pop').getByText('编辑空间').click()
  await expect(page.getByLabel('空间名称')).toHaveValue('飞鹤')
  await btn('取消').click()
  await btn('项目操作').click()
  await page.locator('#pop').getByText('编辑项目').click()
  await expect(page.getByLabel('项目名称')).toHaveValue('差旅')
  await btn('取消').click()
  await expect(page.locator('.webnav svg')).toHaveCount(0)
  await page.locator('.projectFace').click()
  await expect(page).toHaveURL(/\/api$/)
  await page.goto('/settings?panel=online&create=http')
  await expect(page.locator('#dlgName')).toBeVisible()
  await expect(page).toHaveURL(/\/api$/)
})
