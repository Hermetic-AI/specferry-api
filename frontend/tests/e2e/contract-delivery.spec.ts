import { desktop } from './runtime'
import { expect, test } from '@playwright/test'
import { objectDigest, rootDigest } from '../../src/utils/merge3'

const projectId = '10000000-0000-4000-8000-000000000001'
const lineId = '20000000-0000-4000-8000-000000000001'
const rootHash = rootDigest({})
test.beforeEach(async ({ page }) => {
  await page.route('**/v1/**', (route) => {
    const path = new URL(route.request().url()).pathname.split('/').pop()
    const fixtures: Record<string, unknown> = {
      meta: { name: 'SpecFerry', version: '1', apiVersion: 'v1' },
      me: { userId: 'a', username: 'writer', displayName: '测试员' },
      projects: [{ projectId, workspaceId: 'w', displayName: '交付测试', slug: 'hello' }],
      lines: [{ lineId, name: 'main', rev: 0, rootHash }],
      capabilities: {
        projectId,
        actions: [
          'contract.read',
          'contract.write',
          'manual.write',
          'member.manage',
          'project.sync',
        ],
      },
      snapshot: { projectId, lineId, rev: 0, rootHash, objects: [] },
      workspaces: [],
      roles: [{ code: 'author', actions: ['contract.write'] }],
    }
    return route.fulfill({ json: fixtures[path!] ?? [] })
  })
})

test('在线导入必须重新确认过期计划，输入变化后计划失效', async ({ page }) => {
  let revision = 1
  const writes: string[][] = []
  await page.route('**/import/openapi**', (route) => {
    const args = new URL(route.request().url()).searchParams
    writes.push([args.get('expectedRev')!, args.get('planToken')!])
    revision++
    return route.fulfill({ status: 409, json: { code: 'EXPECTED_REV_MISMATCH', message: '过期' } })
  })
  await page.route('**/import/openapi/preview', (route) =>
    route.fulfill({
      json: {
        baseRev: revision,
        planToken: 'plan-' + revision,
        losses: [],
        conflicts: [],
        changes: [
          { kind: 'operation', action: 'update', objectId: 'op1', identity: 'GET /orders' },
        ],
      },
    }),
  )
  await page.goto('/formats?target=online')
  const text = page.locator('#serverPanel textarea').first()
  await text.fill('{"openapi":"3.0.3"}')
  const preview = page.getByRole('button', { name: '预览服务端变更' })
  await preview.click()
  await expect(page.locator('.review-plan')).toContainText('GET /orders')
  await expect(page.locator('.review-plan')).toContainText('服务端未提供字段明细')
  await text.fill('{"openapi":"3.1.0"}')
  await expect(page.locator('.review-plan')).toHaveCount(0)
  await preview.click()
  await expect(page.locator('.review-plan')).toContainText('第 1 版')
  expect(writes).toHaveLength(0)
  await page.getByRole('button', { name: '确认按计划导入' }).click()
  await expect(page.locator('.review-plan')).toContainText('第 2 版')
  expect(writes).toEqual([['1', 'plan-1']])
})

test('在线重导预览逐项标出删除、不兼容和保留的字段，冲突阻止提交', async ({ page }) => {
  await page.route('**/import/openapi/preview', (route) =>
    route.fulfill({
      json: {
        baseRev: 2,
        planToken: 'review-2',
        losses: [],
        conflicts: [{ reason: 'AUTH_REF_INCOMPATIBLE', message: '请先核对 /execution/authRef' }],
        changes: [
          {
            kind: 'operation', action: 'update', objectId: 'op1', identity: 'GET /orders',
            fieldChanges: [
              { path: '/contract/responses/404', reason: 'removed' },
              { path: '/orderKey', reason: 'retained' },
            ],
          },
          {
            kind: 'schema', action: 'update', objectId: 's1', identity: 'name=Order',
            fieldChanges: [{ path: '/schema/properties/id/type', reason: 'incompatible' }],
          },
        ],
      },
    }),
  )
  await page.goto('/formats?target=online')
  await page.locator('#serverPanel textarea').first().fill('{"openapi":"3.0.3"}')
  await page.getByRole('button', { name: '预览服务端变更' }).click()
  const plan = page.locator('.review-plan')
  await expect(plan).toContainText('将删除 /contract/responses/404')
  await expect(plan).toContainText('可能不兼容 /schema/properties/id/type')
  await expect(plan).toContainText('保留现值 /orderKey')
  await expect(plan).toContainText('请先核对 /execution/authRef')
  await expect(page.getByRole('button', { name: '确认按计划导入' })).toBeDisabled()
})

test('在线格式提示只列当前操作支持的文件，窄屏可展开说明', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto('/formats?target=online')
  const help = page.locator('.format-help')
  const summary = help.locator('summary')
  await expect(page.getByText('格式支持矩阵')).toHaveCount(0)
  await expect(summary).toContainText('支持导入 OpenAPI 3（JSON / YAML）、YApi JSON、cURL')
  await page.getByRole('button', { name: '导入 cURL', exact: true }).click()
  await expect(page.locator('.dialog .importPanel')).toBeVisible()
  await page.locator('.dialog').getByText('取消', { exact: true }).click()
  await expect(help.locator('p')).toBeHidden()
  await summary.click()
  await expect(help.locator('p')).toBeVisible()
  expect(await help.evaluate(el => el.getBoundingClientRect().right <= innerWidth)).toBe(true)
  await page.locator('.flow-choice select').selectOption('export')
  await expect(summary).toContainText('支持导出 OpenAPI 3.1（JSON / YAML）')
  await expect(summary).not.toContainText('YApi')
  await expect(help.locator('p')).toBeHidden()
})

test('网页忽略旧的本地偏好和导入链接，不能写入本地集合', async ({ page }) => {
  await page.addInitScript(() => sessionStorage.setItem('specferry.datasource.mode.v1', 'local'))
  await page.goto('/formats?target=local')
  await expect(page.locator('#serverPanel')).toBeVisible()
  await expect(page.locator('#importPanel')).toHaveCount(0)
  await expect(page.locator('.flow-choice')).toContainText('交付测试')
  await page.goto('/collection')
  // P0·08：在线项目（含网页端）开放集合设置；集合认证等配置按账号存本机、不上传，
  // 不写本地集合，页面上也不会出现本地集合专属的「导出本地备份」。
  await expect(page).toHaveURL(/\/collection$/)
  await expect(page.getByText('导出本地备份')).toHaveCount(0)
})

test('空项目提供起步操作，可清除搜索条件', async ({ page }) => {
  await page.goto('/api')
  await page.getByRole('button', { name: '当前项目', exact: true }).click()
  await expect(page.getByRole('group', { name: '数据源上下文' })).toHaveCount(0)
  await page.keyboard.press('Escape')
  const start = page.getByRole('button', { name: '导入 OpenAPI' })
  await expect(start).toBeVisible()
  await page.getByLabel('搜索接口或协议').fill('missing')
  await expect(page.locator('#tree')).toContainText('清除筛选')
  await page.getByRole('button', { name: '清除筛选' }).click()
  await start.click()
  await expect(page.locator('#serverPanel')).toBeVisible()
})

test('协作线 r12 与在用 r9 分开显示', async ({ page }) => {
  const site = {
    siteId: 's1',
    slug: 'members',
    audience: 'MEMBERS',
    projectId,
    lockVersion: 2,
    currentReleaseId: 'v9',
  }
  const releases = [9, 7].map((rev) => ({
    releaseId: 'v' + rev,
    siteId: 's1',
    lineId,
    projectId,
    rev,
    state: 'READY',
    creator: 'a',
  }))
  await page.route('**/lines', (r) =>
    r.fulfill({ json: [{ lineId, name: 'main', rev: 12, rootHash }] }),
  )
  await page.route('**/sites', (r) => r.fulfill({ json: [site] }))
  await page.route('**/sites/s1', (r) => r.fulfill({ json: { site, releases } }))
  await page.goto('/docs')
  await page.getByRole('button', { name: '站点与发布', exact: true }).click()
  await page.getByRole('button', { name: '发布记录', exact: true }).click()
  await expect(page.locator('#content')).toContainText('协作线最新 r12')
  await expect(page.locator('#content')).toContainText('成员站在用 r9')
})

test('同一环境换地址只重跑失败行，原报告不变', async ({ page }) => {
  await desktop(page)
  await page.addInitScript(() => {
    const items = ['a', 'b'].map((id) => ({
      id,
      name: 'example-' + id,
      g: 0,
      m: 'GET',
      url: '{{baseUrl}}/' + id,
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
      'specferry.project.v2',
      JSON.stringify({
        envs: [
          {
            name: '测试',
            id: 'test',
            vars: [{ key: 'baseUrl', value: 'https://a.specferry.test', enabled: true }],
          },
        ],
      }),
    )
  })
  const hits: string[] = []
  await page.route('https://*.specferry.test/**', (route) => {
    const url = route.request().url()
    hits.push(url)
    return route.fulfill({
      status: url === 'https://a.specferry.test/b' ? 500 : 200,
      json: { ok: true },
    })
  })
  await page.goto('/test')
  await page.locator('select[title^="模式"]').selectOption('browser')
  await page.getByRole('button', { name: /运行集合/ }).click()
  await page.getByRole('button', { name: /运行 2 个请求/ }).click()
  const retry = page.getByRole('button', { name: /仅重跑失败步骤/ })
  await expect(retry).toBeEnabled()
  await page.evaluate(() => {
    const app = document.querySelector('#app') as unknown as {
      __vue_app__: {
        config: {
          globalProperties: {
            $pinia: { _s: Map<string, { envs: { vars: { value: string }[] }[] }> }
          }
        }
      }
    }
    const project = app.__vue_app__.config.globalProperties.$pinia._s.get('project')!
    project.envs[0]!.vars[0]!.value = 'https://b.specferry.test'
  })
  await retry.click()
  await expect(page.locator('.runConfirm')).toContainText('b.specferry.test')
  expect(hits).toHaveLength(2)
  await page.getByRole('button', { name: /运行 1 个请求/ }).click()
  // 运行结束留在测试页，报告历史切到「运行记录」查看
  await page.locator('.tabs button').filter({ hasText: '运行记录' }).click()
  await expect(page.locator('#content')).toContainText('历史报告（2）')
  await expect(page.locator('#content')).toContainText(/1 项\s*· 1 通过/)
  expect(hits.filter((x) => x.startsWith('https://b.'))).toEqual(['https://b.specferry.test/b'])
  await page.getByRole('button', { name: /报告 1 ·/ }).click()
  await expect(page.locator('#content')).toContainText(/2 项\s*· 1 通过/)
})

test('成员管理只列出当前空间目录中的角色', async ({ page }) => {
  await page.goto('/team')
  await page.getByRole('button', { name: '添加已有账号', exact: true }).click()
  const dialog = page.getByRole('dialog').filter({ has: page.getByRole('combobox', { name: '项目角色' }) })
  await dialog.locator('select').selectOption('author')
  await expect(dialog).toContainText('contract.write')
  await expect(dialog).not.toContainText('readonly')
})

test('网页交接只复制核对资料，不发送写请求', async ({ page }) => {
  const writes: string[] = []
  page.on('request', (request) => {
    if (request.method() === 'POST') writes.push(request.url())
  })
  await page.goto('/sync')
  await page.locator('summary').filter({ hasText: 'Git 交接' }).click()
  await page.getByRole('button', { name: '复制交接摘要' }).click()
  const text = page.getByPlaceholder('粘贴网页端交接摘要')
  await expect(text).toBeVisible()
  expect(JSON.parse(await text.inputValue())).toMatchObject({ projectId, lineId, rootHash, rev: 0 })
  expect(writes).toHaveLength(0)
})


test('旧本地偏好不影响在线目录、文档和调试器', async ({ page }) => {
  const objects = [
    { id: 'f', kind: 'folder', name: 'orders' },
    { id: 'op1', kind: 'operation', parentId: 'f', manual: { summary: '查询订单' },
      contract: { method: 'GET', path: '/orders' } },
    { id: 'op2', kind: 'operation', parentId: 'f', manual: { summary: '联调探针' },
      contract: { method: 'GET', path: '/health' } },
    { id: 'settings', kind: 'settings', title: '订单服务' },
    { id: 'schema', kind: 'schema', name: 'OrderView' },
  ]
  await page.route('**/snapshot?*', route => route.fulfill({ json: {
    projectId, lineId, rev: 1, rootHash: rootDigest(Object.fromEntries(objects.map(o => [o.id, o]))),
    objects: objects.map(object => ({ object, digest: objectDigest(object) })),
  } }))
  await page.addInitScript(()=>sessionStorage.setItem('specferry.datasource.mode.v1','local'))
  await page.goto('/api')
  const title = page.locator('.req h1')
  const tree = page.locator('#tree')
  await expect(tree.locator('.folder')).toContainText('orders')
  await expect(tree.locator('.node')).toHaveCount(2)
  await expect(tree).not.toContainText(/rev|settings|schema|OrderView|订单服务/)
  const overview = page.getByRole('region', { name: '接口清单' })
  await expect(overview.locator('tbody tr')).toHaveCount(2)
  await expect(overview).not.toContainText('获取订单详情')
  await tree.getByRole('button', { name: '折叠orders' }).click()
  await expect(tree.locator('.node')).toHaveCount(0)
  await tree.locator('.folder').click()
  await expect(overview.locator('h1')).toHaveText('orders')
  await overview.getByText('查询订单', { exact: true }).click()
  await expect(page.locator('.docReader h1')).toHaveText('查询订单')
  await tree.getByText('联调探针').click()
  await expect(page.locator('.docReader h1')).toHaveText('联调探针')
  await page.locator('.endpointNav').getByText('调试', { exact: true }).click()
  await expect(title).toHaveText('联调探针')
  await expect(page.locator('.urlrow .url')).toContainText('/health')
  await expect(page).toHaveURL(/\/api$/)
  await expect(page.locator('.onlineNotice, .onlineBox')).toHaveCount(0)
  await page.route('https://*.specferry.test/health', route =>
    route.fulfill({ json: { probe: 'online-ok' } }),
  )
  await page.locator('.execmode').selectOption('browser')
  await page.locator('.send button').first().click()
  await expect(page.locator('#content')).toContainText('online-ok')
  await page.reload()
  await expect(tree).toContainText('联调探针')
})
