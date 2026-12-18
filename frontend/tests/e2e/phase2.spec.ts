import { desktop } from './runtime'
import { expect, test } from '@playwright/test'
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
  await page.getByLabel('当前步骤', { exact: true }).selectOption('s1')
  await page.getByRole('button', { name: '添加参数映射' }).click()
  await expect(page.getByLabel('响应路径', { exact: true })).toHaveValue('$.data.id')
  await expect
    .poll(() => page.evaluate(() => localStorage.getItem('specferry.scenarios.v1')))
    .toContain('$.data.id')
  await page.reload()
  await page.locator('select[title^="模式"]').selectOption('browser')
  await page.getByRole('button', { name: '运行场景', exact: true }).click()
  await page.getByRole('button', { name: /运行 4 个请求/ }).click()
  await expect
    .poll(() => hits)
    .toEqual(['https://flow.specferry.test/employee', 'https://flow.specferry.test/travel/emp-212'])
  await expect(page.locator('#content')).toContainText(/2 通过\s*\/ 0 失败\s*\/ 1 错误\s*\/ 1 跳过/)
  expect(hits.length).toBe(2)
  expect(await page.evaluate(() => JSON.stringify([localStorage, sessionStorage]))).not.toContain(
    'emp-212',
  )
})

test('在线源码增量导入、模型引用改名与团队场景', async ({ page }) => {
  const projectId = 'p',
    lineId = 'line',
    workspaceId = 'w'
  let rev = 0
  const objects: Record<string, Record<string, unknown>> = {}
  await page.route('**/v1/**', async (route) => {
    const req = route.request(),
      key = new URL(req.url()).pathname.split('/').pop()!
    if (key === 'changes') {
      const body = req.postDataJSON()
      expect(body.expectedRev).toBe(rev)
      for (const c of body.changes) {
        const id = c.id ?? c.object.id
        if (objects[id]) expect(c.ifDigest).toBe(objectDigest(objects[id]!))
        if (c.op === 'delete') delete objects[id]
        else objects[id] = c.object
      }
      return route.fulfill({ json: { rev: ++rev, rootHash: rootDigest(objects), replay: false } })
    }
    const rootHash = rootDigest(objects)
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
        actions: ['contract.read', 'contract.write', 'manual.write', 'test.write'],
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
  const button = (name: string) => page.getByRole('button', { name, exact: true })
  await page.goto('/models')

  async function upload(extra = '') {
    await expect(page.locator('.scan')).toBeVisible()
    if (!(await page.locator('.scan[open]').count()))
      await page.locator('.scan summary').first().click()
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
  await expect(button('删除模型')).toBeDisabled()
  await upload('    age: int\n')
  await page.locator('.candidate').filter({ hasText: 'schema User' }).locator('input').check()
  await button('确认导入 1 项').click()
  await expect(page.getByText('age', { exact: true })).toBeVisible()
  page.on('dialog', (dialog) => dialog.accept(dialog.type() === 'prompt' ? 'Traveler' : undefined))
  await button('重命名').click()
  await page.getByLabel('模型新名称').fill('Traveler')
  await button('确认改名').click()
  await expect.poll(() => JSON.stringify(objects)).toContain('#/components/schemas/Traveler')
  await page.getByText('接口流程画布', { exact: true }).click()
  await page.locator('.canvas aside button').first().click()
  await button('保存到团队').click()
  await button('确认共享').click()
  await expect.poll(() => JSON.stringify(objects)).toContain('"flowVersion":1')
  await button('导入为本机副本').click()
  await expect(page.locator('.canvas')).toBeVisible()
})
