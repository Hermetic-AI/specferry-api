import { desktop } from './runtime'
import { expect, test, type Page } from '@playwright/test'
import { objectDigest, rootDigest } from '../../src/utils/merge3'

test('画布配置传值、条件和缺值阻断，刷新后运行', async ({ page }) => {
  await desktop(page)
  await page.addInitScript(() => {
    if (localStorage.getItem('specferry.scenarios.v1')) return
    const items = ['employee', 'travel/{id}', 'skip', 'missing'].map((path, i) => ({
      id: 'a' + i,
      g: 0,
      m: 'GET',
      name: '查询' + i,
      url: 'https://flow.specferry.test/' + path,
      params: [],
      headers: [],
      body: '',
      examples: [],
    }))
    localStorage.setItem(
      'specferry.workbench.v1',
      JSON.stringify({ items, current: 0, opened: [0], stars: [], history: [], closed: [] }),
    )
    localStorage.setItem(
      'specferry.scenarios.v1',
      JSON.stringify({
        activeId: 'flow',
        scenarios: [
          {
            id: 'flow',
            name: '测试链',
            intervalMs: 0,
            steps: items.map((x, i) => ({
              id: 's' + i,
              apiId: x.id,
              bindings:
                i < 2
                  ? []
                  : [
                      {
                        source: 's0',
                        path: i === 2 ? '$.state' : '$.missing',
                        target: i === 2 ? 'equals' : 'query',
                        key: 'other',
                      },
                    ],
            })),
          },
        ],
      }),
    )
  })
  const hits: string[] = []
  await page.route('https://flow.specferry.test/**', (route) => {
    hits.push(route.request().url())
    return route.fulfill({ json: { data: { id: 'emp-212' }, state: 'ready' } })
  })
  await page.goto('/test?canvas=1')
  await expect(page).toHaveURL(/edit=canvas/)
  await expect(page.locator('#rail').getByRole('button', { name: '接口画布' })).toHaveClass(
    /active/,
  )
  await page.getByLabel('当前步骤', { exact: true }).selectOption('s1')
  await page.getByRole('button', { name: '添加参数映射' }).click()
  await expect(page.getByLabel('响应路径', { exact: true })).toHaveValue('$.data.id')
  await expect
    .poll(() => page.evaluate(() => localStorage.getItem('specferry.scenarios.v1')))
    .toContain('$.data.id')
  await page.reload()
  await page.getByTitle('运行设置').click()
  await page.locator('select[title^="模式"]').selectOption('browser')
  await page.getByRole('dialog', { name: '运行设置' }).getByLabel('关闭', { exact: true }).click()
  await page.getByRole('button', { name: '运行场景', exact: true }).click()
  await page.getByRole('button', { name: /运行 4 个请求/ }).click()
  await expect
    .poll(() => hits)
    .toEqual(['https://flow.specferry.test/employee', 'https://flow.specferry.test/travel/emp-212'])
  await expect(page.locator('#content')).toContainText(/2 通过\s*\/ 0 失败\s*\/ 1 错误\s*\/ 1 跳过/)
  expect(hits.length).toBe(2)
  const dock = page.getByLabel('调试控制台')
  await expect(dock).toBeVisible()
  await dock.locator('.loglist button').first().click()
  await dock.getByRole('button', { name: '响应', exact: true }).click()
  await expect(dock).toContainText('$.data.id')
  await expect(dock).not.toContainText('emp-212')
  await page.getByLabel('当前步骤', { exact: true }).selectOption('s1')
  await page.locator('.picker summary').click()
  await page.locator('.picker button').filter({ hasText: 'id' }).first().click()
  await expect(page.getByLabel('响应路径', { exact: true })).toHaveValue('$.data.id')
  const nodes = page.locator('.wb-node')
  await nodes.first().click({ button: 'right' })
  await page.getByText('设置断点', { exact: true }).click()
  await nodes.nth(1).getByTitle('步骤操作').click()
  await page.getByText('运行此步骤', { exact: true }).click()
  await page.getByRole('button', { name: /运行 2 个请求/ }).click()
  await expect(dock).toContainText('断点暂停')
  expect(hits.length).toBe(2)
  await dock.getByText('单步', { exact: true }).click()
  await expect.poll(() => hits.length).toBe(3)
  await expect(dock).toContainText('断点暂停')
  await dock.getByText('继续', { exact: true }).click()
  await expect(dock).toContainText('2 通过')
  expect(hits.length).toBe(4)
  await nodes.first().click({ button: 'right' })
  await page.getByText('运行此步骤', { exact: true }).click()
  await page.getByRole('button', { name: /运行 1 个请求/ }).click()
  await expect(dock).toContainText('断点暂停')
  await page.getByRole('button', { name: '停止运行', exact: true }).click()
  await expect(dock).toContainText('1 取消')
  expect(hits.length).toBe(4)
  expect(await page.evaluate(() => JSON.stringify([localStorage, sessionStorage]))).not.toContain(
    'emp-212',
  )
})

test('在线源码增量导入、模型引用改名与团队场景', async ({ page }) => {
  const objects: Record<string, Record<string, unknown>> = {}
  await setupOnline(page, objects)
  const button = (name: string) => page.getByRole('button', { name, exact: true })
  await page.goto('/models')

  async function upload(extra = '') {
    await button('导入模型').click()
    await button('Java / Python 源码').click()
    await expect(page.locator('.scan')).toBeVisible()
    await page
      .locator('.scan input[type=file]')
      .first()
      .setInputFiles({
        name: 'demo.py',
        mimeType: 'text/plain',
        buffer: Buffer.from(
          'class User(BaseModel):\n    name: str\n' +
            extra +
            '\n@app.get("/users", response_model=User)\ndef users():\n    return user',
        ),
      })
  }
  await upload()
  await button('确认导入 2 项').click()
  await expect(page).toHaveURL(/\/models$/)
  await page.getByTitle('更多操作').click()
  await expect(button('删除模型')).toBeDisabled()
  await page.keyboard.press('Escape')
  await upload('    age: int\n')
  await page
    .locator('.candidate')
    .filter({ has: page.getByText('User', { exact: true }) })
    .locator('input')
    .check()
  await button('确认导入 1 项').click()
  await expect(page.getByText('age', { exact: true })).toBeVisible()
  page.on('dialog', (dialog) => dialog.accept(dialog.type() === 'prompt' ? 'Traveler' : undefined))
  await page.getByTitle('更多操作').click()
  await button('重命名').click()
  await page.getByLabel('模型新名称').fill('Traveler')
  await button('确认改名').click()
  await expect.poll(() => JSON.stringify(objects)).toContain('#/components/schemas/Traveler')
  await expect(page.locator('h1')).toHaveText('Traveler')
  await page.getByRole('tab', { name: '版本记录' }).click()
  await button('查看模型').click()
  await expect(page.locator('.revision')).toContainText('版本 2 · User')
  await expect(page.locator('.revision')).toContainText('与当前版本不同')
  await expect(page.locator('#content')).not.toContainText('接口画布')
  await page.getByRole('tab', { name: /关联接口/ }).click()
  await expect(page.locator('.wb-ref')).toContainText('/users')
  await page.locator('.wb-ref').click()
  await expect(page).toHaveURL(/\/api$/)
  await expect(page.locator('.apiDocumentation')).toContainText('/users')
  await page.locator('.webnav').getByRole('button', { name: '接口画布' }).click()
  await page.locator('.canvas .wb-endpoint').first().click()
  await page.getByLabel('步骤名称').fill('同步用户清单')
  await page.getByTitle('分享流程').click()
  await button('保存到团队').click()
  await button('确认共享').click()
  await expect.poll(() => JSON.stringify(objects)).toContain('"flowVersion":1')
  await expect.poll(() => JSON.stringify(objects)).toContain('同步用户清单')
  await button('导入为本机副本').click()
  await expect(page.locator('.wb-node').first()).toContainText('同步用户清单')
  await expect(page.locator('.canvas')).toBeVisible()
})

async function setupOnline(
  page: Page,
  objects: Record<string, Record<string, unknown>>,
  writable = true,
) {
  const projectId = 'p',
    lineId = 'line',
    workspaceId = 'w'
  const snapshots: Record<string, Record<string, unknown>>[] = []
  let rev = 0
  await page.route('**/v1/**', async (route) => {
    const req = route.request(),
      key = new URL(req.url()).pathname.split('/').pop()!
    if (key === 'changes') {
      const body = req.postDataJSON()
      expect(body.expectedRev).toBe(rev)
      snapshots[rev] = { ...objects }
      for (const c of body.changes) {
        const id = c.id ?? c.object.id
        if (objects[id]) expect(c.ifDigest).toBe(objectDigest(objects[id]!))
        if (c.op === 'delete') delete objects[id]
        else objects[id] = c.object
      }
      return route.fulfill({ json: { rev: ++rev, rootHash: rootDigest(objects), replay: false } })
    }
    const requested = new URL(req.url()).searchParams.get('rev')
    const snapshotRev = requested === null ? rev : Number(requested)
    const snapshotObjects = snapshots[snapshotRev] ?? objects
    const rootHash = rootDigest(snapshotObjects)
    const fixtures: Record<string, unknown> = {
      meta: { name: 'SpecFerry', version: '1', apiVersion: 'v1' },
      me: { userId: 'a', username: 'writer', displayName: '测试员' },
      workspaces: [{ workspaceId, displayName: '测试', state: 'ACTIVE', canManage: true }],
      projects: [
        {
          projectId,
          workspaceId,
          displayName: '差旅',
          slug: 'travel',
          state: 'ACTIVE',
          canRead: true,
          canManage: true,
        },
      ],
      lines: [{ lineId, name: 'main', rev, rootHash }],
      capabilities: {
        projectId,
        actions: writable
          ? ['contract.read', 'contract.write', 'manual.write', 'test.write']
          : ['contract.read'],
      },
      snapshot: {
        projectId,
        lineId,
        rev: snapshotRev,
        rootHash,
        objects: Object.values(snapshotObjects).map((object) => ({
          object,
          digest: objectDigest(object),
        })),
      },
    }
    return route.fulfill({ json: fixtures[key] ?? [] })
  })
}
test('66 个模型仅在模型库中展开，支持窄屏切换、字段引用、示例与只读权限', async ({ page }) => {
  const objects = Object.fromEntries(
    Array.from({ length: 66 }, (_, i) => {
      const id = 'schema-' + i
      return [
        id,
        {
          id,
          kind: 'schema',
          name: i === 0 ? 'Applicant' : 'DocReleaseActionRequestDto' + i,
          schema: {
            type: 'object',
            properties:
              i === 0
                ? { department: { type: 'string', example: '开发组' } }
                : { user: { $ref: '#/components/schemas/Applicant' } },
          },
        },
      ]
    }),
  )
  await setupOnline(page, objects, false)
  await page.setViewportSize({ width: 1145, height: 795 })
  await page.goto('/models')
  await expect(page.locator('.wb-item')).toHaveCount(66)
  await expect(page.getByRole('tab')).toHaveCount(4)
  await expect(page.getByTitle('编辑模型')).toHaveCount(0)
  await expect(page.getByTitle('导入模型')).toHaveCount(0)
  const search = page.getByPlaceholder('搜索模型')
  await search.fill('Dto65')
  await page.locator('.wb-item').click()
  await expect(page.locator('.lines')).toContainText('开发组')
  const rows = page.locator('.fieldpane tbody tr')
  await expect(rows).toHaveCount(2)
  await rows.first().click()
  await expect(rows).toHaveCount(1)
  await page.getByRole('tab', { name: 'JSON Schema' }).click()
  await expect(page.locator('.lines')).toContainText('#/components/schemas/Applicant')
  await page.setViewportSize({ width: 390, height: 844 })
  await page.getByTitle('模型目录').click()
  await search.fill('Applicant')
  await page.locator('.wb-item').click()
  await expect(page.locator('h1')).toHaveText('Applicant')
  await expect(page.locator('.wb-side')).toBeHidden()
  await page.getByTitle('切换示例预览').click()
  await expect(page.locator('.lines')).toBeVisible()
  await page.getByTitle('关闭示例').click()
  await expect(page.locator('.lines')).toBeHidden()
  expect(
    await page.locator('#content').evaluate((el) => el.scrollWidth <= el.clientWidth),
  ).toBeTruthy()
})

test('独立画布从接口库拖放、连线重排、移动节点、还原布局并保存流程', async ({ page }) => {
  await setupOnline(
    page,
    Object.fromEntries(
      ['查询订单', '确认订单', '读取状态'].map((summary, i) => [
        'op' + i,
        {
          id: 'op' + i,
          kind: 'operation',
          manual: { summary },
          contract: { method: 'GET', path: '/orders/' + i },
        },
      ]),
    ),
  )
  await page.goto('/canvas')
  const stage = page.locator('.wb-stage'),
    nodes = page.locator('.wb-node')
  await page.getByTitle('切换流程').click()
  await page.getByText('新建流程', { exact: true }).click()
  await page.getByLabel('流程名称').fill('订单链路')
  await page.getByText('创建流程', { exact: true }).click()
  const ep = page.locator('.wb-endpoint')
  await ep.first().dragTo(stage)
  await expect(nodes).toHaveCount(1)
  await ep.nth(1).click()
  await ep.nth(2).click()
  await page.getByTitle('自动布局').click()
  await expect(nodes).toHaveCount(3)
  const output = nodes.first().locator('.port.out')
  await output.dragTo(nodes.last())
  await expect(nodes.nth(1)).toContainText('读取状态')
  const before = await nodes.first().boundingBox()
  await page.mouse.move(before!.x + 60, before!.y + 20)
  await page.mouse.down()
  await page.mouse.move(before!.x + 160, before!.y + 30, { steps: 6 })
  await page.mouse.up()
  await expect
    .poll(async () => (await nodes.first().boundingBox())!.x)
    .toBeGreaterThan(before!.x + 60)
  await page.getByTitle('撤销上一次布局调整').click()
  await expect
    .poll(async () => Math.abs((await nodes.first().boundingBox())!.x - before!.x))
    .toBeLessThan(2)
  await page.getByTitle('重做').click()
  await nodes.nth(1).click()
  await page.getByLabel('步骤名称').fill('核对状态')
  await page.getByLabel('步骤名称').blur()
  await page.getByText('复制步骤').click()
  await expect(nodes).toHaveCount(4)
  await page.getByText('删除步骤').click()
  await expect(nodes).toHaveCount(3)
  await page.getByTitle('全屏画布').click()
  await expect(ep.first()).toBeHidden()
  await page.keyboard.press('Escape')
  await expect(ep.first()).toBeVisible()
  await expect.poll(() => page.evaluate(() => JSON.stringify(localStorage))).toContain('核对状态')
  await page.reload()
  await expect(nodes.nth(1)).toContainText('核对状态')
  await expect(page.getByTitle('切换流程')).toContainText('订单链路')
})

test('从项目工具进入源码导入，补齐 DTO 并在窄屏预览', async ({ page }) => {
  await setupOnline(page, {})
  await page.goto('/formats?target=online')
  await page.getByRole('button', { name: /源码导入/ }).click()
  await expect(page.locator('.scan')).toBeVisible()

  const input = page.locator('.scan input[type=file]').first()
  const java = (name: string, text: string) => ({
    name: name + '.java',
    mimeType: 'text/plain',
    buffer: Buffer.from(text),
  })
  await input.setInputFiles(
    java(
      'OrdersController',
      'class OrdersController { @RequestMapping(value="/orders", method=RequestMethod.POST) public OrderResult submit(@RequestBody OrderRequest order){} }',
    ),
  )
  const resolve = page.locator('.scan .resolve')
  await expect(resolve).toContainText('有 2 个模型待补充')
  await expect(page.getByText('自动查找依赖')).toBeVisible()
  await resolve.locator('summary').click()
  await expect(resolve).toContainText('OrderRequest')
  await expect(resolve).toContainText('OrderResult')
  await page.getByLabel('仅导入接口').check()
  await expect(page.getByRole('button', { name: '确认导入 1 项' })).toBeEnabled()
  await page.getByLabel('补齐后导入').check()
  await input.setInputFiles([
    java('OrderRequest', 'class OrderRequest { String id; }'),
    java('OrderResult', 'class OrderResult { int status; }'),
  ])
  await expect(page.getByRole('button', { name: '确认导入 3 项' })).toBeEnabled()
  for (const width of [1145, 768, 390]) {
    await page.setViewportSize({ width, height: 810 })
    expect(
      await page
        .locator('#content,.scan')
        .evaluateAll((els) => els.every((e) => e.scrollWidth <= e.clientWidth + 1)),
    ).toBe(true)
  }
})

test('先导入接口，再单独补充 DTO 并确认关联', async ({ page }) => {
  const objects: Record<string, Record<string, unknown>> = {}
  await setupOnline(page, objects)
  const upload = async (name: string, content: string) => {
    await page.goto('/formats?target=online&source=code')
    await page
      .locator('.scan input[type=file]')
      .first()
      .setInputFiles({ name: name + '.java', mimeType: 'text/plain', buffer: Buffer.from(content) })
  }
  await upload(
    'OrdersController',
    'class OrdersController { @GetMapping("/orders") public OrderResult list(){} }',
  )
  await page.getByLabel('仅导入接口').check()
  await page.getByRole('button', { name: '确认导入 1 项' }).click()
  await expect.poll(() => JSON.stringify(objects)).toContain('OrderResult')
  expect(JSON.stringify(objects)).not.toContain('#/components/schemas/OrderResult')
  await upload('OrderResult', 'class OrderResult { int status; }')
  const link = page.getByLabel(/同步关联/)
  await expect(link).toBeChecked()
  await expect(page.locator('.scan .resolve')).toContainText('GET /orders')
  await link.uncheck()
  await expect(page.getByRole('button', { name: '确认导入 1 项' })).toBeEnabled()
  await link.check()
  await page.getByRole('button', { name: '确认导入 2 项' }).click()
  await expect.poll(() => JSON.stringify(objects)).toContain('#/components/schemas/OrderResult')
})

test('插入、撤销、批量操作和布局切换使用同一份执行顺序', async ({ page }) => {
  await setupOnline(
    page,
    Object.fromEntries(
      ['登录', '读取身份', '查询列表', '退出'].map((summary, i) => [
        'k' + i,
        {
          id: 'k' + i,
          kind: 'operation',
          manual: { summary },
          contract: { method: 'GET', path: '/v1/' + i },
        },
      ]),
    ),
  )
  await page.goto('/canvas')
  const ep = page.locator('.wb-endpoint'),
    nodes = page.locator('.wb-node')
  await ep.first().click()
  await ep.nth(2).click()
  await ep.nth(1).dragTo(page.locator('.edgeplus').nth(1))
  await expect(nodes.nth(1)).toContainText('读取身份')
  await nodes.nth(1).dblclick()
  await expect(nodes).toHaveCount(3)
  await expect(page.getByLabel('步骤名称')).toHaveAttribute('placeholder', '读取身份')
  await page.getByRole('button', { name: '添加参数映射' }).click()
  await expect(page.getByLabel('写入位置')).toHaveValue('query')
  await page.getByLabel('写入位置').selectOption('path')
  await expect(page.locator('.preflight')).toContainText('没有参数 id')
  await page.getByTitle('移除规则').click()
  await page.locator('.edgeplus').last().click({ timeout: 4000 })
  await ep.last().click()
  await expect(nodes).toHaveCount(4)
  await page.getByTitle('布局方向与吸附').click()
  await page.getByText('横向排列', { exact: true }).click()
  await expect(page.locator('.wb-stage')).toHaveClass(/horizontal/)
  await page.keyboard.press('Control+z')
  await expect(page.locator('.wb-stage')).not.toHaveClass(/horizontal/)
  await page.keyboard.press('Control+z')
  await expect(nodes).toHaveCount(3)
  await page.keyboard.press('Control+y')
  await expect(nodes).toHaveCount(4)
  await nodes.nth(1).click()
  await nodes.nth(2).click({ modifiers: ['Shift'] })
  await page.getByRole('button', { name: '批量删除' }).click()
  await expect(nodes).toHaveCount(2)
  await page.keyboard.press('Control+z')
  await expect(nodes).toHaveCount(4)
  await page.getByLabel('收藏登录', { exact: true }).click()
  await page.locator('.libfilters').getByText('收藏', { exact: true }).click()
  await expect(ep).toHaveCount(1)
  await page.locator('.libfilters').getByText('全部', { exact: true }).click()
  for (const width of [1145, 768, 390]) {
    await page.setViewportSize({ width, height: 810 })
    await expect(page.locator('.wb-stage')).toBeVisible()
    expect(
      await page.locator('#content').evaluate((el) => el.scrollWidth <= el.clientWidth + 1),
    ).toBe(true)
  }
})

test('局部运行包含上游写操作时仍需明确授权', async ({ page }) => {
  await desktop(page)
  await page.addInitScript(() => {
    const items = ['session', 'accounts', 'other'].map((path, i) => ({
      id: 'item' + i,
      m: i ? 'GET' : 'POST',
      name: path,
      url: 'https://flow.specferry.test/' + path,
      g: 0,
      params: [],
      headers: [],
      examples: [],
      body: '',
    }))
    localStorage.setItem(
      'specferry.workbench.v1',
      JSON.stringify({ items, current: 0, opened: [0], stars: [], history: [], closed: [] }),
    )
    localStorage.setItem(
      'specferry.scenarios.v1',
      JSON.stringify({
        activeId: 'scope',
        scenarios: [
          {
            id: 'scope',
            name: '验证写操作保护',
            intervalMs: 0,
            steps: items.map((x, i) => ({
              id: 'step' + i,
              apiId: x.id,
              bindings:
                i === 1
                  ? [
                      {
                        source: 'step0',
                        target: 'header',
                        key: 'Authorization',
                        path: '$.token',
                        format: 'Bearer {{token}}',
                      },
                    ]
                  : [],
            })),
          },
        ],
      }),
    )
  })
  const hits: string[] = []
  await page.route('https://flow.specferry.test/**', (route) => {
    if (route.request().method() === 'OPTIONS')
      return route.fulfill({
        status: 204,
        headers: {
          'access-control-allow-origin': '*',
          'access-control-allow-methods': 'GET,POST,OPTIONS',
          'access-control-allow-headers': '*',
        },
      })
    hits.push(route.request().url())
    return route.fulfill({ json: { token: 'scoped-placeholder' } })
  })
  await page.goto('/canvas')
  await page.getByTitle('运行设置').click()
  await page.locator('select[title^="模式"]').selectOption('browser')
  const settings = page.getByRole('dialog', { name: '运行设置' })
  await settings.getByLabel('关闭', { exact: true }).click()
  const nodes = page.locator('.wb-node')
  async function runNode(i: number) {
    await nodes.nth(i).getByTitle('步骤操作').click()
    await page.getByText('运行此步骤', { exact: true }).click()
  }
  await runNode(1)
  await expect(settings).toBeVisible()
  await expect(settings).toContainText('允许执行写操作')
  expect(hits).toEqual([])
  await settings.getByLabel('关闭', { exact: true }).click()
  await runNode(2)
  await page.getByRole('button', { name: /运行 1 个请求/ }).click()
  await expect(page.getByLabel('调试控制台')).toContainText('1 通过')
  expect(hits).toEqual(['https://flow.specferry.test/other'])
})
