import { expect, test, type Page } from '@playwright/test'
import { randomUUID } from 'node:crypto'
import { readFile } from 'node:fs/promises'

// Writes only to an explicitly enabled disposable service.
test.skip(process.env.SF_IDENTITY_IT !== '1' || !process.env.E2E_BASE_URL, '需要隔离联调实例')
test.use({ trace: 'off' })
const prefix = '/api/v1'
async function post(page: Page, path: string, data?: unknown) {
  const { request } = page
  await request.get(prefix + '/meta')
  const token = (await page.context().cookies()).find((c) => c.name === 'XSRF-TOKEN')
  const res = await request.post(prefix + path, {
    data,
    headers: { 'X-XSRF-TOKEN': token?.value ?? '', 'Idempotency-Key': randomUUID() },
  })
  if (!res.ok()) throw Error(path + ' ' + res.status() + ' ' + (await res.text()).slice(0, 300))
  return res.json()
}
function operation(path: string, schema: object) {
  const content = { 'application/json': { schema } }
  return {
    irVersion: 1,
    id: randomUUID(),
    kind: 'operation',
    protocol: 'http',
    parentId: null,
    orderKey: 'op-' + path.slice(1),
    manual: { summary: '获取订单详情' },
    contract: {
      method: 'POST',
      path,
      requestBody: { content },
      responses: { '200': { description: 'OK', content } },
    },
  }
}
async function setup(page: Page) {
  const login = () =>
    post(page, '/auth/login', {
      username: 'admin',
      password: process.env.SPECFERRY_SEED_ADMIN_PASSWORD,
    })
  await login()
  const create = (displayName: string) =>
    post(page, '/projects', { displayName, slug: 'm3-' + randomUUID() })
  const a = await create('订单中心'),
    b = await create('空白对照')
  const main = a.defaultLineId
  const lines = '/projects/' + a.projectId + '/lines'
  const review = (await post(page, lines, { name: 'review' })).lineId
  const write = (projectId: string, lineId: string, objects: object[]) =>
    post(page, '/projects/' + projectId + '/lines/' + lineId + '/changes', {
      expectedRev: 0,
      changes: objects.map((object) => ({ op: 'upsert', object })),
    })
  const model = (field: string) => ({
    irVersion: 1,
    id: randomUUID(),
    kind: 'schema',
    parentId: null,
    orderKey: 'dto',
    name: 'Order',
    schema: { type: 'object', properties: { [field]: { type: 'string' } }, required: [field] },
  })
  const ref = { $ref: '#/components/schemas/Order' }
  const order = model('cloudCode'),
    other = model('branchCode')
  const op = operation('/cloud', ref)
  const pending = operation('/pending', { 'x-specferry-pending-model': 'Delivery' })
  await write(a.projectId, main, [order, op, pending])
  await write(a.projectId, review, [other, operation('/review', ref)])
  await write(b.projectId, b.defaultLineId, [operation('/blank', {})])
  const initial = page.waitForResponse((r) => new URL(r.url()).pathname.endsWith('/snapshot'))
  await page.goto('/api')
  await initial
  await page.evaluate(() => {
    const item = {
      id: 'local-order',
      g: 0,
      m: 'POST',
      name: '获取订单详情',
      url: '/local-only',
      headers: [],
      params: [],
      body: '{}',
      modelRefs: { request: 'model-order' },
    }
    localStorage.setItem(
      'specferry.workbench.v1',
      JSON.stringify({
        items: [item],
        current: 0,
        opened: [0],
        stars: [],
        history: [],
        closed: [],
      }),
    )
  })
  async function open(projectId: string, lineId: string, route = '/api') {
    await page.evaluate(
      (selection) => {
        localStorage.setItem('specferry.platform.selection.v1.%2Fapi', JSON.stringify(selection))
      },
      { projectId, lineId },
    )
    const read = page.waitForResponse((r) => r.url().includes('/lines/' + lineId + '/snapshot'))
    await page.goto(route)
    expect((await read).status()).toBe(200)
  }
  async function relogin() {
    await post(page, '/auth/logout')
    await login()
    await open(a.projectId, main)
  }
  return { a, b, main, review, lines, order, other, op, pending, open, relogin }
}
async function shot(page: Page, name: string) {
  if (process.env.SF_IDENTITY_SHOTS)
    await page.screenshot({ path: process.env.SF_IDENTITY_SHOTS + '/' + name + '.png' })
}
async function body(page: Page) {
  await page.getByRole('tab', { name: '请求体' }).click()
  return page.getByLabel('请求体绑定模型')
}
test('空项目不列本地种子，协议中心按对象 ID 打开调试', async ({ page }) => {
  test.setTimeout(60000)
  const { a, b, main, open, order } = await setup(page)
  await open(b.projectId, b.defaultLineId)
  await page.locator('#tree .node').first().click()
  await page.locator('.quickDebug').click()
  const select = await body(page)
  await expect(select).toBeVisible()
  await shot(page, 'empty')
  await expect.soft(select.locator('option')).toHaveCount(1, { timeout: 1000 })
  await page.getByRole('link', { name: '从示例提取' }).click()
  await page.getByLabel('模型名称').fill('Order')
  await page.getByLabel('模型内容').fill('{"isolatedCode":"test"}')
  await page.getByRole('button', { name: '生成字段结构' }).click()
  await page.getByRole('button', { name: '保存', exact: true }).click()
  await expect(page.locator('.mainmodel')).toContainText('isolatedCode')
  await page.getByRole('button', { name: '返回原接口' }).click()
  await expect((await body(page)).locator('option')).toHaveText(['不绑定', 'Order'])
  const created = await select.locator('option').last().getAttribute('value')
  expect(created).toMatch(/^[0-9a-f-]{36}$/)
  expect(created).not.toBe(order.id)
  await open(a.projectId, main, '/catalog')
  const row = page.locator('#inventory .inventoryRow').filter({ hasText: '/cloud' })
  await expect(row).toBeVisible()
  await shot(page, 'catalog')
  await row.click()
  await expect(page).toHaveURL(/\/api$/)
  await expect(await body(page)).toHaveValue(order.id)
})
test('同名模型按项目线回读，解除和重绑保存为契约引用，缺失 DTO 可回原接口', async ({ page }) => {
  test.setTimeout(75000)
  const { a, main, review, lines, order, other, op, pending, open, relogin } = await setup(page)
  await open(a.projectId, review)
  await page.locator('#tree .node').first().click()
  await expect(page.locator('.docReader')).toContainText('branchCode')
  await page.locator('.quickDebug').click()
  const select = await body(page)
  await shot(page, 'branch')
  await expect(select).toHaveValue(other.id)
  await page.locator('.sampleNotice button').click()
  await expect(page.locator('#response-panel')).toContainText('branchCode', { timeout: 1800 })
  await expect(page.locator('#response-panel')).not.toContainText('orderId')
  await page.locator('.responseModels summary').click()
  const response = page.getByLabel('响应绑定模型')
  await expect(response).toHaveValue(other.id)
  await page.getByLabel('响应绑定状态码').selectOption('201')
  page.on('dialog', (d) => d.accept())
  const branchRead = page.waitForResponse((r) =>
    new URL(r.url()).pathname.endsWith(review + '/snapshot'),
  )
  await response.selectOption(other.id)
  const branch = await (await branchRead).json()
  expect(branch.rev).toBe(2)
  const changed = branch.objects.find(
    (e: { object: { kind: string } }) => e.object.kind === 'operation',
  ).object
  expect(changed.contract.responses['201'].content['application/json'].schema.$ref).toBe(
    '#/components/schemas/Order',
  )
  await expect(response).toHaveValue(other.id)
  await shot(page, 'branch-response')
  await open(a.projectId, main, '/catalog')
  const row = (path: string) => page.locator('#inventory .inventoryRow').filter({ hasText: path })
  await row('/cloud').click()
  await expect(await body(page)).toHaveValue(order.id)
  const saved = async (value: string, rev: number) => {
    const read = page.waitForResponse((r) => new URL(r.url()).pathname.endsWith(main + '/snapshot'))
    await select.selectOption(value)
    const snap = await (await read).json()
    expect(snap.rev).toBe(rev)
    const obj = snap.objects.find((e: { object: { id: string } }) => e.object.id === op.id).object
    expect(obj.contract.requestBody.content['application/json'].schema?.$ref).toBe(
      value ? '#/components/schemas/Order' : undefined,
    )
    expect(obj.contract.responses['200'].content['application/json'].schema.$ref).toBe(
      '#/components/schemas/Order',
    )
  }
  await saved('', 2)
  await saved(order.id, 3)
  await relogin()
  await open(a.projectId, review, '/catalog')
  await row('/review').click()
  await page.locator('.responseModels summary').click()
  await page.getByLabel('响应绑定状态码').selectOption('201')
  await expect(response).toHaveValue(other.id)
  await open(a.projectId, main)
  await page.goto('/catalog')
  await row('/cloud').click()
  await expect(await body(page)).toHaveValue(order.id)
  await shot(page, 'bound')
  await page.goto('/catalog')
  await row('/pending').click()
  await page.getByRole('link', { name: '补充源码' }).click()
  await page
    .locator('.scan input[type=file]')
    .first()
    .setInputFiles({
      name: 'Delivery.java',
      mimeType: 'text/plain',
      buffer: Buffer.from('class Delivery { String parcelCode; }'),
    })
  await expect(page.locator('.scan .resolve')).toContainText('POST /pending')
  await shot(page, 'impact')
  await page.getByRole('button', { name: '确认导入 2 项' }).click()
  await expect(page.locator('.req h1')).toBeVisible()
  const data = await (await page.request.get(prefix + lines + '/' + main + '/snapshot')).json()
  expect(data.rev).toBe(4)
  const delivery = data.objects.find(
    (e: { object: { name: string } }) => e.object.name === 'Delivery',
  ).object
  await expect(await body(page)).toHaveValue(delivery.id)
  await shot(page, 'return')
  await page.locator('.endpointNav').getByText('文档', { exact: true }).click()
  await expect(page.locator('.docReader')).toContainText('parcelCode')

  const button = (name: string) => page.getByRole('button', { name, exact: true })
  await page.locator('#top').getByRole('button', { name: '文档管理', exact: true }).click()
  await button('站点与发布').click()
  await button('待发布预览').click()
  await page.locator('.pick button').filter({ hasText: '/pending' }).click()
  await expect(page.locator('.preview')).toContainText('main · r4')
  await expect(page.locator('.docReader')).toContainText('parcelCode')
  await button('发布记录').click()
  await page.getByLabel('新建成员站 slug').fill('orders-' + a.projectId.slice(0, 8))
  await button('创建成员站').click()
  await button('发布当前协作线 r4').click()
  await button('确认发布').click()
  const section = page.getByLabel('已发布章节')
  await section.selectOption(op.id, { timeout: 35000 })
  const published = page.locator('.memberBody')
  await expect(published).toContainText('cloudCode')
  await expect(published).not.toContainText('branchCode')
  await section.selectOption(pending.id)
  await expect(published).toContainText('parcelCode')
  await expect(published).not.toContainText('cloudCode')
  await published.scrollIntoViewIfNeeded()
  await shot(page, 'member-ref')
  await button('去调试').click()
  await expect(await body(page)).toHaveValue(delivery.id)
})

test('关键词命中同名接口，引用打开当前分支的原定义', async ({ page }) => {
  const { a, main, open, op } = await setup(page)
  await open(a.projectId, main)
  const list = page.getByRole('region', { name: '接口清单' })
  await expect(list).toContainText('main · r1', { timeout: 1800 })
  await expect(list).toContainText('/cloud')
  await expect(list).not.toContainText('/local-only')
  await shot(page, 'inventory')
  await page.getByRole('button', { name: '问接口' }).click()
  const panel = page.getByRole('dialog', { name: '接口助手' })
  await expect(panel).toContainText('文档检索 · 关键词')
  await panel.locator('.intro button').filter({ hasText: '获取订单详情' }).click()
  const answer = page.waitForResponse((r) => r.url().endsWith('/assistant/ask'))
  await panel.getByLabel('接口问题').press('Enter')
  expect(await (await answer).json()).toMatchObject({
    mode: 'search',
    rev: 1,
    sources: expect.arrayContaining([expect.objectContaining({ id: op.id })]),
  })
  const source = panel.locator('.refs button').filter({ hasText: '/cloud' })
  await expect(source).toBeVisible()
  await shot(page, 'search')
  await source.click()
  await expect(page.locator('.docReader')).toContainText('cloudCode')
  await expect(page.locator('.docReader')).not.toContainText('branchCode')
  await shot(page, 'reference')
})

test('同路径先核对损失，下载文件包含选中的接口及本分支模型，定义未更改', async ({ page }) => {
  const { a, main, open, lines, op } = await setup(page)
  const duplicate = operation('/cloud', { type: 'integer' })
  duplicate.manual.summary = '重复接口'
  duplicate.orderKey = 'duplicate'
  await post(page, lines + '/' + main + '/changes', {
    expectedRev: 1,
    changes: [{ op: 'upsert', object: duplicate }],
  })
  await open(a.projectId, main, '/export')
  await page.getByRole('button', { name: '检查冲突与损失' }).click()
  const download = page.getByRole('button', { name: '下载文档' })
  await expect(download).toBeDisabled()
  const group = page.getByLabel('OpenAPI 路径冲突')
  await expect(group).toContainText('POST /cloud')
  await group.locator('input[value="' + op.id + '"]').check()
  await expect(download).toBeEnabled()
  await expect(page.locator('#serverPanel')).toContainText('损失清单')
  await shot(page, 'conflicts')
  const result = page.waitForEvent('download')
  await download.click()
  const file = JSON.parse(await readFile(await (await result).path(), 'utf-8'))
  expect(file.paths['/cloud'].post.requestBody.content['application/json'].schema.$ref).toBe(
    '#/components/schemas/Order',
  )
  expect(file.components.schemas.Order.properties.cloudCode.type).toBe('string')
  expect(JSON.stringify(file)).not.toMatch(/branchCode|local-only|重复接口/)
  const snapshot = await (await page.request.get(prefix + lines + '/' + main + '/snapshot')).json()
  expect(snapshot.rev).toBe(2)
  expect(snapshot.objects).toHaveLength(4)
})
