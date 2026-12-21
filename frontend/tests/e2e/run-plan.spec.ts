import { randomUUID } from 'node:crypto'
import { createServer } from 'node:http'
import { expect, test, type Page } from '@playwright/test'
import { objectDigest, rootDigest } from '../../src/utils/merge3'
import { desktop } from './runtime'

const hits: string[] = []
const auths: string[] = []
let proxy = 0,
  ipc = 0,
  origin = '',
  redirect = false,
  failA = 0,
  aToken = false
const server = createServer((req, res) => {
  res.setHeader('Access-Control-Allow-Origin', '*')
  res.setHeader('Access-Control-Allow-Headers', '*')
  res.setHeader('Access-Control-Allow-Methods', 'GET,POST')
  if (req.method !== 'OPTIONS') {
    hits.push(req.method + ' ' + req.url)
    if (req.headers.authorization) auths.push(req.headers.authorization)
  }
  if (aToken && req.url === '/a') {
    // 认证步骤用例：/a 充当登录接口返回 token
    res.setHeader('Content-Type', 'application/json')
    res.end('{"data":{"token":"tk-123"}}')
    return
  }
  if (failA > 0 && req.url === '/a') {
    failA -= 1
    res.statusCode = 503
    res.setHeader('Content-Type', 'application/json')
    res.end('{"e":1}')
    return
  }
  if (redirect && req.url === '/a') {
    res.statusCode = 307
    res.setHeader('Location', origin + '/unplanned')
  }
  res.setHeader('Content-Type', 'application/json')
  res.end('{"ok":true}')
})
test.beforeAll(async () => {
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  const addr = server.address()
  if (!addr || typeof addr === 'string') throw Error('missing echo port')
  origin = 'http://127.0.0.1:' + addr.port
})
test.afterAll(() => server.close())
test.beforeEach(() => {
  hits.length = 0
  auths.length = 0
  proxy = ipc = 0
  redirect = false
  failA = 0
  aToken = false
})

async function open(page: Page, client: 'web' | 'local' | 'connected', write = false) {
  const online = client !== 'local'
  if (client !== 'web') await desktop(page, online)
  if (online) {
    const objects = ['a', 'b'].map((id) => ({
      kind: 'operation',
      id,
      manual: { summary: 'online-' + id },
      contract: { method: 'GET', path: '/' + id },
    }))
    const rootHash = rootDigest(Object.fromEntries(objects.map((o) => [o.id, o])))
    const fixtures: Record<string, unknown> = {
      meta: { name: 'SpecFerry', version: '1', apiVersion: 'v1' },
      me: { userId: 'g1', username: 'g1', displayName: 'Runner' },
      projects: [{ projectId: 'p', workspaceId: 'w', slug: 'echo', displayName: '回显项目' }],
      capabilities: {
        projectId: 'p',
        actions: ['contract.read', 'contract.write', 'manual.write'],
      },
      lines: [{ lineId: 'line', name: 'main', rev: 7, rootHash }],
      snapshot: {
        projectId: 'p',
        lineId: 'line',
        rev: 7,
        rootHash,
        objects: objects.map((object) => ({ object, digest: objectDigest(object) })),
      },
    }
    await page.route('**/v1/**', (r) =>
      r.fulfill({ json: fixtures[new URL(r.request().url()).pathname.split('/').pop()!] ?? [] }),
    )
  }
  page.on('request', (req) => {
    if (new URL(req.url()).pathname === '/__dev-proxy') proxy++
  })
  await page.exposeFunction('countAgent', () => {
    ipc++
  })
  await page.addInitScript(
    ({ origin, online, write }) => {
      const items = ['a', 'b'].map((id) => ({
        id,
        name: 'local-' + id,
        g: 0,
        m: write && id === 'a' ? 'POST' : 'GET',
        url: (online ? 'http://127.0.0.1:1' : '{{baseUrl}}') + '/' + id,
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
              name: '回显环境',
              id: 'echo',
              vars: [{ key: 'baseUrl', value: origin, enabled: true }],
            },
          ],
        }),
      )
    },
    { origin, online, write },
  )
  await page.goto('/test')
  await expect(page.locator('.runItem')).toHaveCount(2)
  await configureTransport(page, online)
}

async function configureTransport(page: Page, online: boolean) {
  await page.evaluate(
    ({ online, origin }) => {
      const app = document.querySelector('#app') as unknown as {
        __vue_app__: {
          config: {
            globalProperties: {
              $pinia: {
                _s: Map<string, { items: { url: string }[]; envs: { vars: { value: string }[] }[] }>
              }
            }
          }
        }
      }
      const stores = app.__vue_app__.config.globalProperties.$pinia._s
      if (online) {
        const local = stores.get('apis')!.items
        local[0] = { ...local[0]!, url: 'http://127.0.0.1:1/local' }
        local[1] = { ...local[1]!, url: 'http://127.0.0.1:1/local' }
      }
      stores.get('project')!.envs[0]!.vars[0]!.value = origin
      if (window.specferry)
        Object.assign(window.specferry, {
          net: {
            onEvent: () => () => {},
            request: () => (window as unknown as { countAgent(): Promise<void> }).countAgent(),
          },
        })
    },
    { online, origin },
  )
  await page.locator('select[title^="模式"]').selectOption('browser')
  await page.getByRole('button', { name: '全选', exact: true }).click()
}
const start = (page: Page) => page.getByRole('button', { name: '运行集合', exact: true })
const dialog = (page: Page) => page.locator('.runConfirm')
const counts = () => ({ hits: [...hits], proxy, ipc })
const zero = { hits: [], proxy: 0, ipc: 0 }
for (const client of ['web', 'connected', 'local'] as const) {
  test(client + ' 取消、改用模拟不访问任何传输，确认只发送一次', async ({ page }) => {
    await open(page, client)
    await start(page).click()
    const summary = await dialog(page).innerText()
    const target = await dialog(page).locator('.targetGroup code').allTextContents()
    await dialog(page).getByText('取消').click()
    expect(counts()).toEqual(zero)
    await start(page).click()
    await dialog(page).getByText('改用模拟').click()
    await expect(page.getByText('导出 JUnit')).toBeVisible()
    expect(counts()).toEqual(zero)
    expect(summary).toContain(new URL(origin).host)
    expect(target).toEqual([origin])
    if (client !== 'local') expect(summary).toContain('回显项目')
    await expect(page.locator('#content')).toContainText('模拟执行 / sim')
    await expect(page.locator('#content')).toContainText(new URL(origin).host)
    // 运行结束留在测试页；报告历史在「运行记录」页签
    await page.locator('.tabs button').filter({ hasText: '运行记录' }).click()
    await page.locator('.tabs button').filter({ hasText: '测试' }).click()
    await page.locator('select[title^="模式"]').selectOption('browser')
    await start(page).click()
    await dialog(page)
      .locator('button.primary')
      .evaluate((el) => {
        const button = el as HTMLButtonElement
        button.click()
        button.click()
      })
    await page.locator('.tabs button').filter({ hasText: '运行记录' }).click()
    await expect(page.locator('#content')).toContainText('历史报告（2）')
    expect(counts()).toEqual({ ...zero, hits: ['GET /a', 'GET /b'] })
  })
}

async function data(page: Page, text = '[{"row":1},{"row":2},{"row":3}]') {
  await page.locator('.pasteBox').fill(text)
  await page.getByText('解析粘贴数据').click()
}
for (const n of [1, 2]) {
  test('选中 ' + n + ' 行，按选择范围执行', async ({ page }) => {
    await open(page, 'local')
    await data(page)
    await page.locator('.dataTable thead input').uncheck()
    for (let i = 0; i < n; i++)
      await page.locator('.dataTable tbody input[type=checkbox]').nth(i).check()
    await page.getByLabel('迭代次数').fill(String(n))
    await start(page).click()
    const summary = await dialog(page).innerText()
    await dialog(page).locator('button.primary').click()
    // 运行结束后留在测试页；「导出 JUnit」在报告生成后才可用，以此等待运行完成
    await expect(page.getByText('导出 JUnit')).toBeEnabled()
    expect(hits).toEqual(Array.from({ length: n * n }, () => ['GET /a', 'GET /b']).flat())
    expect(summary).toContain('运行 ' + 2 * n * n + ' 个请求')
  })
}
test('有文件零选和解析失败均阻止执行', async ({ page }) => {
  await open(page, 'local')
  await data(page)
  await page.locator('.dataTable thead input').uncheck()
  await expect(start(page)).toBeDisabled()
  await data(page, '[invalid')
  await expect(start(page)).toBeDisabled()
  await page.getByText('清除数据文件').click()
  await expect(start(page)).toBeEnabled()
  expect(counts()).toEqual(zero)
})

test('读取未完成时不得发送，随后粘贴的数据不受旧文件覆盖', async ({ page }) => {
  await open(page, 'local')
  await page.evaluate(() => {
    const gate = window as unknown as { release: () => void }
    const text = File.prototype.text
    File.prototype.text = function () {
      if (this.name !== 'slow.json') return text.call(this)
      return new Promise<string>((done) => {
        gate.release = () => done('[{"row":"old"}]')
      })
    }
  })
  await page.locator('input[type=file][accept*=csv]').setInputFiles({
    name: 'slow.json',
    mimeType: 'application/json',
    buffer: Buffer.from('[]'),
  })
  await expect(start(page)).toBeDisabled()
  await data(page)
  await page.evaluate(() => (window as unknown as { release: () => void }).release())
  await expect(page.locator('.dataTable tbody tr')).toHaveCount(3)
  await expect(page.locator('.dataTable tbody .cellInput').first()).toHaveValue('1')
  await data(page, 'header\n"unclosed')
  await expect(start(page)).toBeDisabled()
  expect(counts()).toEqual(zero)
})

test('确认期间环境发生改变，旧确认不得向任何一端发请求', async ({ page }) => {
  await open(page, 'web')
  await start(page).click()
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
    project.envs[0]!.vars[0]!.value = 'http://127.0.0.1:1'
  })
  await dialog(page).locator('button.primary').click()
  await expect(page.getByText('运行计划已变更或不支持该模式，请重新确认')).toBeVisible()
  expect(counts()).toEqual(zero)
})

test('批量请求不跟随未复核的 307', async ({ page }) => {
  await open(page, 'local')
  redirect = true
  await start(page).click()
  await dialog(page).locator('button.primary').click()
  await expect(page.getByText('导出 JUnit')).toBeEnabled()
  expect(hits).toEqual(['GET /a', 'GET /b'])
})

test('隔离平台真库 · 在线改用模拟零请求，直连按选中行发送', async ({ page }) => {
  test.skip(process.env.SF_MANAGEMENT_IT !== '1', '需要独立的管理测试账号和平台服务')
  if (new URL(process.env.E2E_BASE_URL!).hostname !== '127.0.0.1') throw Error('Requires loopback')
  async function post(path: string, data: unknown) {
    await page.request.get('/api/v1/meta')
    const token = (await page.context().cookies()).find((c) => c.name === 'XSRF-TOKEN')
    const res = await page.request.post('/api/v1' + path, {
      data,
      maxRedirects: 0,
      headers: { 'X-XSRF-TOKEN': token?.value || '', 'Idempotency-Key': randomUUID() },
    })
    expect(res.ok()).toBe(true)
    return res.json()
  }
  await post('/auth/login', {
    username: 'admin',
    password: process.env.SPECFERRY_SEED_ADMIN_PASSWORD,
  })
  const { projectId, defaultLineId: lineId } = await post('/projects', {
    slug: 'run-' + randomUUID(),
    displayName: '运行验证',
  })
  await post('/projects/' + projectId + '/lines/' + lineId + '/changes', {
    expectedRev: 0,
    changes: ['a', 'b'].map((id) => ({
      op: 'upsert',
      object: {
        irVersion: 1,
        id: randomUUID(),
        kind: 'operation',
        protocol: 'http',
        parentId: null,
        orderKey: id,
        manual: { summary: '真实回显' + id },
        contract: { method: 'GET', path: '/' + id, responses: { '200': { description: 'OK' } } },
      },
    })),
  })
  await page.addInitScript(
    (selection) => {
      localStorage.setItem('specferry.platform.selection.v1.%2Fapi', JSON.stringify(selection))
    },
    { projectId, lineId },
  )
  page.on('request', (r) => {
    if (new URL(r.url()).pathname === '/__dev-proxy') proxy++
  })
  await page.goto('/test')
  await expect(page.locator('.runItem')).toHaveCount(2)
  await configureTransport(page, true)
  await data(page)
  await page.locator('.dataTable thead input').uncheck()
  await page.locator('.dataTable tbody input[type=checkbox]').nth(1).check()
  await start(page).click()
  await expect(dialog(page)).toContainText('运行验证')
  await expect(dialog(page)).toContainText('运行 2 个请求')
  await dialog(page).getByText('改用模拟').click()
  await expect(page.locator('#content')).toContainText('模拟执行 / sim')
  expect(counts()).toEqual(zero)
  await page.locator('.tabs button').filter({ hasText: '测试' }).click()
  await start(page).click()
  await expect(dialog(page)).toContainText('浏览器直连')
  await dialog(page).locator('button.primary').click()
  await page.locator('.tabs button').filter({ hasText: '运行记录' }).click()
  await expect(page.locator('#content')).toContainText('历史报告（2）')
  expect(hits).toEqual(['GET /a', 'GET /b'])
})

test('写操作按原行复核并生成新报告，换表后不能以旧下标重发', async ({ page }) => {
  await open(page, 'local', true)
  await data(page, '[{"row":1}]')
  await start(page).click()
  await expect(page.getByText(/请先勾选「允许执行写操作」/).first()).toBeVisible()
  expect(counts()).toEqual(zero)
  await page.getByLabel(/允许执行写操作/).check()
  await start(page).click()
  await dialog(page).locator('button.primary').click()
  // 等待运行完成（报告生成后导出按钮才可用）
  await expect(page.getByText('导出 JUnit')).toBeEnabled()
  const retry = page.getByText('重跑该行', { exact: true }).first()
  await expect(retry).toBeVisible()
  const pair = ['POST /a', 'GET /b']
  expect(hits).toEqual(pair)
  await retry.click()
  await expect(dialog(page)).toContainText('POST')
  await dialog(page).getByText('取消').click()
  expect(hits).toEqual(pair)
  await retry.click()
  await dialog(page).locator('button.primary').click()
  await page.locator('.tabs button').filter({ hasText: '运行记录' }).click()
  await expect(page.locator('#content')).toContainText('历史报告（2）')
  expect(hits).toEqual([...pair, ...pair])
  await page.getByRole('button', { name: /报告 1 ·/ }).click()
  await expect(page.locator('#content')).toContainText('2 项')
  // 换数据后按旧报告里的「重跑该行」会被原行校验拦下（测试页留在结果表，行操作在步骤表里）
  await page.locator('.tabs button').filter({ hasText: '测试' }).click()
  await data(page, '[{"row":2}]')
  await retry.click()
  await expect(page.getByText('原数据行已不存在，请重新选择')).toBeVisible()
  await expect(dialog(page)).toHaveCount(0)
  expect(hits).toEqual([...pair, ...pair])
})

test('数据覆盖目标，从脚本换主机时在传输前阻止', async ({ page }) => {
  await open(page, 'local')
  await data(page, JSON.stringify([{ baseUrl: origin.replace('127.0.0.1', 'localhost') }]))
  await start(page).click()
  await expect(dialog(page).locator('.targetGroup code')).toHaveText(
    origin.replace('127.0.0.1', 'localhost'),
  )
  await dialog(page).getByText('取消').click()
  await page.getByText('清除数据文件').click()
  await page.evaluate((origin) => {
    const app = document.querySelector('#app') as unknown as {
      __vue_app__: {
        config: { globalProperties: { $pinia: { _s: Map<string, { items: { pre: string }[] }> } } }
      }
    }
    app.__vue_app__.config.globalProperties.$pinia._s.get('apis')!.items[0]!.pre =
      'setRun("baseUrl", "' + origin.replace('127.0.0.1', 'localhost') + '")'
  }, origin)
  await start(page).click()
  await dialog(page).locator('button.primary').click()
  await expect(page.locator('#content')).toContainText('目标主机变化')
  expect(counts()).toEqual(zero)
})

test('在线桌面选择 Agent 再改模拟，执行桥调用为零', async ({ page }) => {
  await open(page, 'connected')
  await page.locator('select[title^="模式"]').selectOption('agent')
  await start(page).click()
  await expect(dialog(page)).toContainText('本地 Agent')
  await dialog(page).getByText('改用模拟').click()
  await expect(page.locator('#content')).toContainText('模拟执行 / sim')
  expect(counts()).toEqual(zero)
})

test('运行栏临时 Token 注入 Authorization，值不进页面，运行结束清除（P0·08）', async ({ page }) => {
  await open(page, 'local')
  await page.getByRole('button', { name: /认证 ·/ }).click()
  await page.getByText('临时指定，仅本次运行').click()
  await page.getByLabel('临时 Bearer Token').fill('sekret-token-123')
  await start(page).click()
  // 确认框不显示临时值
  await expect(dialog(page)).not.toContainText('sekret-token-123')
  await dialog(page).locator('button.primary').click()
  await expect(page.getByText('导出 JUnit')).toBeEnabled()
  // 两个请求都带上了临时 Authorization
  expect(hits).toEqual(['GET /a', 'GET /b'])
  expect(auths).toEqual(['Bearer sekret-token-123', 'Bearer sekret-token-123'])
  // 报告与结果表不出现临时值
  await expect(page.locator('#content')).not.toContainText('sekret-token-123')
  // 运行结束：临时认证被清除，chip 回到集合认证
  await expect(page.getByRole('button', { name: /认证 · 无需认证/ })).toBeVisible()
  // 再次运行不再注入
  await start(page).click()
  await dialog(page).locator('button.primary').click()
  await expect(page.getByText('导出 JUnit')).toBeEnabled({ timeout: 8000 })
  expect(auths).toEqual(['Bearer sekret-token-123', 'Bearer sekret-token-123'])
})

test('失败自动重试只读请求，写操作不重试（P1·15）', async ({ page }) => {
  failA = 1 // 首次 GET /a 返回 503，自动重试后成功
  await open(page, 'local')
  await page.getByLabel('自动重试次数').fill('2')
  await start(page).click()
  await dialog(page).locator('button.primary').click()
  await expect(page.getByText('导出 JUnit')).toBeEnabled()
  // /a 请求了两次（首次 + 1 次自动重试），/b 一次；重试成功后计为通过
  expect(hits.filter((h) => h === 'GET /a')).toHaveLength(2)
  expect(hits.filter((h) => h === 'GET /b')).toHaveLength(1)
  await expect(page.getByText('重试 2').first()).toBeVisible()
})

test('测试集保存、载入与跨刷新恢复（P1·10）', async ({ page }) => {
  await open(page, 'local')
  // 保存当前勾选（全选 2 个只读接口）为测试集
  await page.getByRole('button', { name: '保存为测试集' }).click()
  await expect(page.getByText(/已保存测试集「测试集 1」/)).toBeVisible()
  // 改动勾选后，从计划菜单载回
  await page.getByRole('button', { name: '清空', exact: true }).click()
  await expect(page.locator('.runItem input:checked')).toHaveCount(0)
  await page.getByRole('button', { name: /测试集 1/ }).click()
  await page.locator('.planMenu .mi', { hasText: '测试集 1' }).click()
  await expect(page.locator('.runItem input:checked')).toHaveCount(2)
  // 跨刷新仍在（localStorage）；页面级的「当前选中计划」回到未保存的选择，从菜单重新载入
  await page.reload()
  await expect(page.locator('.runItem').first()).toBeVisible()
  await page.getByRole('button', { name: /未保存的选择/ }).click()
  await page.locator('.planMenu .mi', { hasText: '测试集 1' }).click()
  await expect(page.locator('.runItem input:checked')).toHaveCount(2)
  // 重命名后菜单显示新名称
  await page.getByRole('button', { name: '重命名', exact: true }).click()
  await page.locator('input[placeholder="新名称"]').fill('冒烟集')
  await page.getByRole('button', { name: '确定', exact: true }).click()
  await expect(page.getByRole('button', { name: /冒烟集/ })).toBeVisible()
})

test('测试套件按成员分组运行（P1·19）', async ({ page }) => {
  await open(page, 'local')
  await page.getByRole('button', { name: '全选', exact: true }).click()
  await page.getByRole('button', { name: '保存为测试集' }).click()
  await expect(page.getByText(/已保存测试集「测试集 1」/)).toBeVisible()
  // 新建套件并加入成员
  await page.getByRole('button', { name: /测试集 1/ }).click()
  await page.getByRole('button', { name: /新建套件/ }).click()
  await expect(page.getByText('套件成员（按顺序依次运行）')).toBeVisible()
  await page.getByRole('button', { name: '添加成员' }).click()
  await page.locator('.planMenu .mi', { hasText: '测试集 1' }).click()
  await page.getByRole('button', { name: '保存修改' }).click()
  await expect(page.getByText(/已更新套件「套件 1」/)).toBeVisible()
  // 运行套件：两个请求按顺序发出，结果按成员分组
  await start(page).click()
  await dialog(page).locator('button.primary').click()
  await expect(page.getByText('导出 JUnit')).toBeEnabled()
  expect(hits).toEqual(['GET /a', 'GET /b'])
  await expect(page.locator('.groupHead').first()).toContainText('测试集 1')
  await expect(page.locator('.groupStat').first()).toContainText('全部通过')
})

test('运行前先取 token 并自动注入 Bearer（P1·16）', async ({ page }) => {
  aToken = true
  await open(page, 'local')
  await page.getByRole('button', { name: /认证 ·/ }).click()
  await page.getByText('运行前先取 token', { exact: true }).click()
  await page.getByLabel('认证步骤接口').selectOption('a')
  // 收起弹层后运行
  await page.getByRole('button', { name: /认证 ·/ }).click()
  await start(page).click()
  await dialog(page).locator('button.primary').click()
  await expect(page.getByText('导出 JUnit')).toBeEnabled()
  // /a 作为认证步骤最先单独执行；/b 自动带上提取的 token
  expect(hits).toEqual(['GET /a', 'GET /b'])
  expect(auths).toEqual(['Bearer tk-123'])
  await expect(page.getByRole('button', { name: /认证 · 先取 token/ })).toBeVisible()
})

test('命名数据集保存并按行运行（P1·20）', async ({ page }) => {
  await open(page, 'local')
  // 打开数据集编辑器，建一个 3 行数据集
  await page.getByRole('button', { name: '管理数据集' }).click()
  await page.getByLabel('数据集名称').fill('订单参数')
  await page.getByRole('button', { name: '添加行', exact: true }).click()
  await page.getByRole('button', { name: '添加行', exact: true }).click()
  const cells = page.locator('.tablebox input')
  for (let i = 0; i < 3; i++) {
    await cells.nth(i * 2).fill('A' + (i + 1))
    await cells.nth(i * 2 + 1).fill(String(i + 1))
  }
  await page.getByRole('button', { name: '完成', exact: true }).click()
  // 选择数据集 → 运行：3 行 × 2 接口 = 6 个请求
  await page.getByLabel('选择数据集').selectOption({ index: 1 })
  await expect(page.getByText(/已载入数据集「订单参数」：3 行/)).toBeVisible()
  await start(page).click()
  await dialog(page).locator('button.primary').click()
  await expect(page.getByText('导出 JUnit')).toBeEnabled()
  expect(hits.filter((h) => h === 'GET /a')).toHaveLength(3)
  expect(hits.filter((h) => h === 'GET /b')).toHaveLength(3)
})

test('步骤绑定接口用例，用例检查计入断言（P1·21）', async ({ page }) => {
  await open(page, 'local')
  // 给接口 a 预置一个用例：期望 200 + 包含 nope（必定不包含 → 用例检查失败）
  await page.evaluate(() => {
    const app: never = document.querySelector('#app')
    const apis = (app as unknown as {
      __vue_app__?: { config?: { globalProperties?: { $pinia?: { _s?: Map<string, unknown> } } } }
    }).__vue_app__?.config?.globalProperties?.$pinia?._s?.get('apis') as {
      items: Array<{ id?: string }>
      checksKey: (x: unknown) => string
    }
    localStorage.setItem(apis.checksKey(apis.items[0]), JSON.stringify({ cases: [{ id: 'c1', name: '异常用例', group: '', status: 200, contains: 'nope', variables: '' }] }))
  })
  // 刷新让目录用例数重算；恢复传输桥接与勾选（reload 会清掉 window.specferry 与运行模式）
  await page.reload()
  await expect(page.locator('.runItem').first()).toBeVisible()
  await configureTransport(page, false)
  await expect(page.locator('.runItem')).toHaveCount(2)
  // 绑定用例到第一个接口
  await page.locator('.runItem').first().getByRole('button', { name: /用例 1/ }).click()
  await page.locator('.caseMenu .mi', { hasText: '异常用例' }).click()
  await expect(page.locator('.runItem').first().getByRole('button', { name: /用例 1 · 异常用例/ })).toBeVisible()
  // 运行：a 步通过接口断言但用例检查失败 → 结果降级为失败（行类 rowFailed，断言 1/2）
  await start(page).click()
  await dialog(page).locator('button.primary').click()
  await expect(page.getByText('导出 JUnit')).toBeEnabled()
  const firstRow = page.locator('.tablebox tbody tr').first()
  await expect(firstRow).toHaveClass(/rowFailed/)
  await expect(firstRow).toContainText('1/2')
  // 详情抽屉里有用例断言明细
  await firstRow.getByRole('button', { name: 'local-a' }).click()
  await expect(page.locator('.tablebox tbody tr').first()).toContainText('1/2')
  const drawerAssert = await page.evaluate(() => document.body.innerText.includes('[用例] 包含「nope」'))
  expect(drawerAssert).toBe(true)
})

test('Cookie 管理对话框与从空 Cookie 开始（P1·22）', async ({ page }) => {
  await open(page, 'local')
  // 给桌面桥打桩：本地 Cookie 容器里有一条 SESSION
  await page.evaluate(() => {
    const jar: Array<{ name: string; value: string; domain: string }> = [
      { name: 'SESSION', value: 'abc123def456', domain: '127.0.0.1' },
    ]
    const bridge = (window as unknown as { specferry: { net: Record<string, unknown> } }).specferry
    bridge.net.cookies = async () => jar.map((c) => ({ ...c }))
    bridge.net.clearCookies = async () => { jar.length = 0 }
    ;(window as unknown as { __jar: Array<{ name: string }> }).__jar = jar
  })
  await page.getByRole('button', { name: 'Cookie', exact: true }).click()
  await expect(page.getByText('SESSION')).toBeVisible()
  await page.getByRole('button', { name: '全部清空' }).click()
  await expect(page.getByText('当前没有保存的 Cookie。')).toBeVisible()
  await page.getByLabel('关闭', { exact: true }).click()
  // 从空 Cookie 开始：运行前清空容器（重新放一条再运行验证）
  await page.evaluate(() => {
    (window as unknown as { __jar: Array<{ name: string }> }).__jar.push({ name: 'AGAIN' })
  })
  await page.getByLabel('从空 Cookie 开始').check()
  await start(page).click()
  await dialog(page).locator('button.primary').click()
  await expect(page.getByText('导出 JUnit')).toBeEnabled()
  const emptied = await page.evaluate(() => (window as unknown as { __jar: unknown[] }).__jar.length === 0)
  expect(emptied).toBe(true)
})

test('画布并入测试页并可返回（P1·13）', async ({ page }) => {
  await open(page, 'local')
  await page.getByRole('button', { name: '按自定义场景', exact: true }).click()
  await page.getByRole('button', { name: '流程画布' }).click()
  await expect(page).toHaveURL(/\/test\?edit=canvas/)
  await expect(page.getByRole('button', { name: '返回步骤列表' })).toBeVisible()
  await page.getByRole('button', { name: '返回步骤列表' }).click()
  await expect(page).toHaveURL(/\/test$/)
})

test('/canvas 旧链接落到画布模式（P1·13）', async ({ page }) => {
  await open(page, 'local')
  await page.goto('/canvas')
  await expect(page).toHaveURL(/\/test\?edit=canvas/)
  await expect(page.getByRole('button', { name: '返回步骤列表' })).toBeVisible()
})
