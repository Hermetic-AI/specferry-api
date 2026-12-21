import { randomUUID } from 'node:crypto'
import { createServer } from 'node:http'
import { expect, test, type Page } from '@playwright/test'
import { objectDigest, rootDigest } from '../../src/utils/merge3'
import { desktop } from './runtime'

const hits: string[] = []
let proxy = 0,
  ipc = 0,
  origin = '',
  redirect = false
const server = createServer((req, res) => {
  res.setHeader('Access-Control-Allow-Origin', '*')
  res.setHeader('Access-Control-Allow-Headers', '*')
  res.setHeader('Access-Control-Allow-Methods', 'GET,POST')
  if (req.method !== 'OPTIONS') hits.push(req.method + ' ' + req.url)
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
  proxy = ipc = 0
  redirect = false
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
    await page.locator('.tabs button').filter({ hasText: '集合运行' }).click()
    await page.locator('select[title^="模式"]').selectOption('browser')
    await start(page).click()
    await dialog(page)
      .locator('button.primary')
      .evaluate((el) => {
        const button = el as HTMLButtonElement
        button.click()
        button.click()
      })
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
    await expect(page.getByText('导出 JUnit')).toBeVisible()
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
  await expect(page.getByText('导出 JUnit')).toBeVisible()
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
  await page.locator('.tabs button').filter({ hasText: '集合运行' }).click()
  await start(page).click()
  await expect(dialog(page)).toContainText('浏览器直连')
  await dialog(page).locator('button.primary').click()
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
  await expect(page.locator('#content')).toContainText('历史报告（2）')
  expect(hits).toEqual([...pair, ...pair])
  await page.getByRole('button', { name: /报告 1 ·/ }).click()
  await expect(page.locator('#content')).toContainText('2 项')
  await page.locator('.tabs button').filter({ hasText: '集合运行' }).click()
  await data(page, '[{"row":2}]')
  await page.locator('.tabs button').filter({ hasText: '运行记录' }).click()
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
