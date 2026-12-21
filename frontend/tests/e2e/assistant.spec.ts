import { expect, test } from '@playwright/test'
import { objectDigest, rootDigest } from '../../src/utils/merge3'

const projectId = '10000000-0000-4000-8000-000000000001'
const lineId = '20000000-0000-4000-8000-000000000001'
const object = {
  id: 'order',
  kind: 'operation',
  manual: { summary: '查询订单' },
  contract: { method: 'GET', path: '/orders/{id}' },
}
const digest = objectDigest(object)
const rootHash = rootDigest({ order: object })
const source = {
  id: object.id,
  digest,
  kind: 'operation',
  title: '查询订单',
  method: 'GET',
  path: '/orders/{id}',
  folder: '',
}

test.beforeEach(async ({ page }) => {
  await page.route('**/v1/**', (route) => {
    const key = new URL(route.request().url()).pathname.split('/').pop()!
    const data: Record<string, unknown> = {
      meta: { name: 'SpecFerry', apiVersion: 'v1', version: '1' },
      me: { userId: 'alice', username: 'reader', displayName: '测试员' },
      projects: [{ projectId, workspaceId: 'w', displayName: '订单中心', slug: 'orders' }],
      lines: [{ lineId, name: 'main', rev: 7, rootHash }],
      capabilities: { projectId, actions: ['contract.read'] },
      context: { rev: 7, mode: 'agent', examples: [] },
      snapshot: { projectId, lineId, rev: 7, rootHash, objects: [{ object, digest }] },
    }
    return route.fulfill({ json: data[key] ?? [] })
  })
})

test('只读成员可从接口清单提问、追问、打开原文并限定接口', async ({ page }, testInfo) => {
  const requests: Record<string, unknown>[] = []
  await page.route('**/projects/' + projectId + '/lines/' + lineId + '/assistant/ask', (route) => {
    requests.push(route.request().postDataJSON())
    return route.fulfill({
      json: {
        rev: 7,
        mode: 'agent',
        actions: ['检索目录，匹配 1 项', '阅读 查询订单'],
        answer: '使用 GET /orders/{id} 查询订单。将订单编号填入路径参数 id。',
        sources: [source],
      },
    })
  })
  await page.goto('/api')
  await page.getByRole('button', { name: '问接口' }).click()
  const panel = page.getByRole('dialog', { name: '接口助手' })
  const input = panel.getByLabel('接口问题')
  await panel.getByText('查询订单详情用哪个接口？').click()
  await input.press('Enter')
  await expect(panel).toContainText('填入路径参数')
  await panel.locator('summary').click()
  await expect(panel.getByText('阅读 查询订单')).toBeVisible()
  await page.screenshot({ path: testInfo.outputPath('answer.png') })
  await input.fill('有哪些参数？')
  await input.press('Enter')
  await expect(panel.locator('article')).toHaveCount(2)
  expect(requests[1]).toMatchObject({ rev: 7, previous: ['查询订单详情用哪个接口？'] })
  await panel
    .getByRole('button', { name: /GET 查询订单/ })
    .last()
    .click()
  await expect(panel).toBeHidden()
  await page.getByRole('button', { name: '问这个接口' }).click()
  await input.fill('如何调用？')
  await input.press('Enter')
  await expect(panel).toContainText('填入路径参数')
  expect(requests[2]).toMatchObject({ objectId: 'order', previous: [] })
  await panel.getByText('新对话').click()
  await expect(panel.locator('article')).toHaveCount(0)
})
test('窄屏能检索文档并阻止打开摘要不一致的来源', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await page.route('**/assistant/context?*', (route) =>
    route.fulfill({ json: { rev: 7, mode: 'search', examples: ['查询订单'] } }),
  )
  await page.route('**/assistant/ask', (route) =>
    route.fulfill({
      json: {
        rev: 7,
        mode: 'search',
        answer: '当前仅检索文档。',
        sources: [{ ...source, digest: 'outdated' }],
        actions: [],
      },
    }),
  )
  await page.goto('/api')
  await page.getByRole('button', { name: '问接口' }).click()
  await page.getByLabel('接口问题').fill('订单')
  await page.getByRole('button', { name: '发送问题' }).click()
  const panel = page.getByRole('dialog', { name: '接口助手' })
  await panel.getByRole('button', { name: /GET 查询订单/ }).click()
  await expect(panel).toContainText('来源已变化')
  expect(await panel.evaluate((el) => el.scrollWidth <= el.clientWidth)).toBeTruthy()
})

test('发问前显示当前项目关键词，未命中可缩短关键词并核实版本后打开引用', async ({
  page,
}, testInfo) => {
  await page.route('**/assistant/context?*', (route) => {
    expect(new URL(route.request().url()).searchParams.get('rev')).toBe('7')
    return route.fulfill({
      json: { rev: 7, mode: 'search', examples: ['查询订单', 'GET /orders/{id}'] },
    })
  })
  await page.route('**/assistant/ask', (route) => {
    const ask = route.request().postDataJSON()
    expect(ask).toMatchObject({ rev: 7, mode: 'search' })
    const hit = ask.question === '订单'
    return route.fulfill({
      json: {
        rev: 7,
        mode: 'search',
        actions: [],
        answer: hit ? '匹配 1 项' : '没有匹配项',
        suggestions: hit ? [] : ['订单'],
        sources: hit ? [source] : [],
      },
    })
  })
  await page.goto('/api')
  await page.getByRole('button', { name: '问接口' }).click()
  const panel = page.getByRole('dialog', { name: '接口助手' })
  await expect(panel).toContainText('文档检索')
  await expect(panel).toContainText('关键词')
  await expect(panel).not.toContainText('查询订单详情用哪个接口？')
  await page.screenshot({ path: testInfo.outputPath('keywords.png') })
  const input = panel.getByLabel('接口问题')
  await panel.getByText('GET /orders/{id}', { exact: true }).click()
  await expect(input).toHaveValue('GET /orders/{id}')
  await input.fill('查询订单详情用哪个接口？')
  await input.press('Enter')
  await expect(panel).toContainText('没有匹配项')
  await panel.getByRole('button', { name: '订单', exact: true }).click()
  await input.press('Enter')
  await expect(panel).toContainText('匹配 1 项')
  await page.screenshot({ path: testInfo.outputPath('retry.png') })
  await page.route('**/projects/*/lines', (route) =>
    route.fulfill({ json: [{ lineId, name: 'main', rev: 8, rootHash: 'new' }] }),
  )
  await panel.getByRole('button', { name: /GET 查询订单/ }).click()
  await expect(panel).toContainText('来源已变化')
  await expect(panel).toBeVisible()
})

test('同名模型引用按已保存的对象 ID 打开目标结构', async ({ page }, testInfo) => {
  const schema = (id: string, field: string) => ({
    id,
    kind: 'schema',
    name: 'Order',
    schema: { type: 'object', properties: { [field]: { type: 'string' } } },
  })
  const first = schema('first', 'firstOnly')
  const target = schema('target', 'targetOnly')
  const rootHash = rootDigest({ order: object, first, target })
  const objects = [object, first, target].map((object) => ({
    object,
    digest: objectDigest(object),
  }))
  await page.route('**/projects/*/lines', (route) =>
    route.fulfill({ json: [{ lineId, name: 'main', rev: 7, rootHash }] }),
  )
  await page.route('**/snapshot?*', (route) =>
    route.fulfill({ json: { projectId, lineId, rev: 7, rootHash, objects } }),
  )
  await page.route('**/assistant/context?*', (route) =>
    route.fulfill({ json: { rev: 7, mode: 'search', examples: ['Order'] } }),
  )
  await page.route('**/assistant/ask', (route) =>
    route.fulfill({
      json: {
        rev: 7,
        mode: 'search',
        answer: '匹配 2 项',
        actions: [],
        sources: [first, target].map((obj) => ({
          id: obj.id,
          digest: objectDigest(obj),
          kind: 'schema',
          title: 'Order',
        })),
      },
    }),
  )
  await page.goto('/api')
  await page.getByRole('button', { name: '问接口' }).click()
  const panel = page.getByRole('dialog', { name: '接口助手' })
  await panel.getByRole('button', { name: 'Order', exact: true }).click()
  await panel.getByLabel('接口问题').press('Enter')
  await panel.getByRole('button', { name: /模型 Order.*target/ }).click()
  await expect(page.getByText('targetOnly', { exact: true }).first()).toBeVisible()
  await expect(page.getByText('firstOnly', { exact: true })).toHaveCount(0)
  await page.screenshot({ path: testInfo.outputPath('target.png') })
})
