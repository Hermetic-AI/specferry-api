import { test, expect } from '@playwright/test'
import { objectDigest, rootDigest } from '../../src/utils/merge3'
import { desktop, onlineProject, workbench } from './runtime'
import { enterDebug } from './enterDebug'
import { createServer } from 'node:http'
import type { AddressInfo } from 'node:net'

for (const shell of ['web', 'desk']) {
  test(shell + ' 调试工作台 · 真实回显', async ({ page }) => {
    const hits: string[] = []
    const server = createServer((req, res) => {
      res.setHeader('Access-Control-Allow-Origin', '*')
      res.setHeader('Access-Control-Allow-Headers', '*')
      if (req.method === 'OPTIONS') return res.end()
      hits.push(req.url!)
      res.writeHead(404, { 'Content-Type': 'application/json' })
      res.end(
        JSON.stringify({
          message: '没有匹配的记录',
          path: req.url,
          status: 404,
          offset: 0,
          count: 0,
          records: [],
          page: 1,
          total: 0,
          more: false,
        }),
      )
    })
    await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
    try {
      await workbench(page, shell)
      await page.goto('/api?shell=' + shell)
      await enterDebug(page)
      const address = page.getByLabel('请求地址', { exact: true })
      const base = 'http://127.0.0.1:' + (server.address() as AddressInfo).port
      await address.fill(base + '/echo?trace={{$uuid}}')
      await page.locator('select.execmode').selectOption('browser')
      await address.press('Control+Enter')
      await expect(page.locator('.reshead')).toContainText('404')
      {
        for (const dark of [false, true]) {
          await page.setViewportSize({ width: 1440, height: 900 })
          if (dark) await page.getByRole('button', { name: '切换主题' }).first().click()
          for (const [width, height] of (shell === 'web'
            ? [
                [768, 900],
                [390, 844],
              ]
            : [
                [1440, 900],
                [1280, 720],
                [1024, 720],
              ]) as [number, number][]) {
            await page.setViewportSize({ width, height })
            if (width === 390) await page.getByRole('button', { name: '查看响应' }).click()
            await expect(page.locator('#response-panel .jsonRow').first()).toBeInViewport()
            if (height === 720) {
              const visible = await page.locator('#response-panel .jsonRow').evaluateAll((rows) => {
                const panel = document.querySelector('#response-panel')!.getBoundingClientRect()
                return rows.filter((row) => {
                  const r = row.getBoundingClientRect()
                  return r.top >= panel.top && r.bottom <= Math.min(panel.bottom, innerHeight)
                }).length
              })
              expect(visible, String(width)).toBeGreaterThanOrEqual(6)
            }
            if (process.env.G2_SHOTS)
              await page.screenshot({
                path: process.env.G2_SHOTS + '/' + shell + width + (dark ? '-dark' : '') + '.png',
                animations: 'disabled',
              })
            if (width === 390) await page.getByRole('button', { name: '返回请求' }).click()
          }
        }
      }
      expect(hits).toHaveLength(1)
      await expect(page.locator('.reshead .passBadge')).toHaveCount(0)
      await page.setViewportSize({ width: 1280, height: 720 })
      await page.locator('.historyOpener').click()
      await expect(page.locator('.requestHistory')).toContainText(
        new URL(hits[0]!, base).searchParams.get('trace')!,
      )
      await page.keyboard.press('Escape')
      const divider = page.getByRole('separator', { name: '调整请求与响应高度' })
      const before = await page.locator('.req').evaluate((el) => el.clientHeight)
      await divider.press('ArrowUp')
      await expect
        .poll(() => page.locator('.req').evaluate((el) => el.clientHeight))
        .toBeLessThan(before)
      await divider.press('Enter')
      await expect.poll(() => page.locator('.req').evaluate((el) => el.clientHeight)).toBe(before)
      await page.reload()
      await expect(page.locator('body')).toHaveClass(/dark/)
    } finally {
      server.closeAllConnections()
      server.close()
    }
  })
}

test('粘贴 cURL、晚到文件和组合输入都不能应用旧结果，命令面板归还选区', async ({ page }) => {
  await onlineProject(page)
  await page.goto('/api')
  await expect(page.locator('.overview')).toBeVisible()
  await page.keyboard.press('Control+i')
  const input = page.locator('.dialog textarea')
  const parse = page.getByRole('button', { name: '解析', exact: true })
  const apply = page.getByRole('button', { name: '应用到表单' })
  await input.fill('curl http://localhost/alpha')
  await parse.click()
  await expect(apply).toBeVisible()
  await input.fill('curl http://localhost/beta')
  await expect(apply).toHaveCount(0)
  await expect(page.getByRole('alert')).toContainText('重新解析')
  await parse.click()
  await page.evaluate(() => {
    File.prototype.text = () =>
      new Promise((resolve) => {
        document.addEventListener('read-late', () => resolve('curl http://localhost/stale'), {
          once: true,
        })
      })
  })
  await page
    .locator('.dialog input[type=file]')
    .setInputFiles({ name: 'delayed.sh', mimeType: 'text/plain', buffer: Buffer.from('delayed') })
  await expect(apply).toHaveCount(0)
  await input.fill('curl http://localhost/beta?tag=red&tag=blue')
  await parse.click()
  await page.evaluate(() => document.dispatchEvent(new Event('read-late')))
  await apply.click()
  const name = page.locator('#dlgName')
  await expect(page.locator('#dlgEndpoint')).toHaveValue('/beta')
  await expect(page.locator('.addressPreview')).toContainText('tag、tag')
  await name.fill('测试名称')
  await name.evaluate((el) => (el as HTMLInputElement).setSelectionRange(1, 3))
  await name.dispatchEvent('keydown', { key: 'k', ctrlKey: true, isComposing: true })
  await expect(page.locator('#query')).toHaveCount(0)
  await name.press('Control+k')
  await expect(page.locator('#query')).toBeFocused()
  await page.keyboard.press('Escape')
  await expect(name).toBeFocused()
  await expect(name).toHaveValue('测试名称')
  expect(
    await name.evaluate((el) => [
      (el as HTMLInputElement).selectionStart,
      (el as HTMLInputElement).selectionEnd,
    ]),
  ).toEqual([1, 3])
})

test('清单键盘进入、编辑切换、关闭取消与保留草稿', async ({ page }) => {
  await desktop(page)
  await page.goto('/api')
  const filter = page.getByLabel('搜索接口清单')
  await filter.fill('详情')
  await filter.press('Control+Enter')
  const nav = page.locator('.endpointNav')
  await expect(page.locator('.req h1')).toHaveText('获取订单详情')
  const name = page.getByLabel('接口名称', { exact: true })
  await nav.getByText('编辑').click()
  await name.fill('未提交的新名称')
  await nav.getByText('调试').click()
  await expect(page.locator('.draftDot')).toBeVisible()
  await nav.getByText('编辑').click()
  await expect(name).toHaveValue('未提交的新名称')
  const close = page.locator('.tabWrap.active [aria-label=关闭标签]')
  await close.click()
  await page.keyboard.press('Escape')
  await expect(name).toHaveValue('未提交的新名称')
  await close.click()
  await page.getByText('保留草稿并关闭').click()
  if (await nav.isVisible()) await nav.getByRole('button', { name: '返回接口列表' }).click()
  await expect(filter).toHaveValue('详情')
  await filter.press('Enter')
  await nav.getByText('编辑').click()
  await expect(name).toHaveValue('未提交的新名称')
  await page.getByText('丢弃草稿', { exact: true }).click()
  await expect(name).toHaveValue('获取订单详情')
})

test('完整地址仅提交定义，冲突重读后显式核对再保存', async ({ page }) => {
  await onlineProject(page)
  let rev = 1
  let conflict = true
  let offline = true
  const objects: Record<string, Record<string, unknown>> = {}
  const writes: string[] = []
  await page.route('**/v1/**', async (route) => {
    const req = route.request()
    const path = new URL(req.url()).pathname.split('/').pop()
    if (path === 'changes') {
      const data = req.postDataJSON()
      writes.push(req.postData()!)
      expect(data.expectedRev).toBe(rev)
      const change = data.changes[0]
      const id = change.object.id
      if (objects[id]) {
        expect(change.ifDigest).toBe(objectDigest(objects[id]!))
        if (offline) {
          offline = false
          return route.abort('internetdisconnected')
        }
        if (conflict) {
          conflict = false
          rev++
          objects[id]!.manual = { summary: '其他成员的更新' }
          return route.fulfill({ status: 409, json: { message: 'conflict' } })
        }
      }
      objects[id] = change.object
      rev++
      return route.fulfill({ json: { rev, rootHash: rootDigest(objects), replay: false } })
    }
    const rootHash = rootDigest(objects)
    if (path === 'snapshot')
      return route.fulfill({
        json: {
          projectId: 'online',
          lineId: 'main',
          rev,
          rootHash,
          objects: Object.values(objects).map((object) => ({
            object,
            digest: objectDigest(object),
          })),
        },
      })
    if (path === 'lines')
      return route.fulfill({ json: [{ lineId: 'main', name: 'main', rev, rootHash }] })
    return route.fallback()
  })
  await page.goto('/api')
  await page.getByRole('button', { name: '新建接口', exact: true }).first().click()
  await page.locator('#dlgName').fill('地址拆分')
  await page
    .locator('#dlgEndpoint')
    .fill('http://127.0.0.1:4567/lookup?tag=red&tag=blue&token=private')
  await expect(page.locator('.addressPreview')).toContainText('tag、tag、token')
  await page.getByText('创建并调试', { exact: true }).click()
  await expect(page.locator('.req h1')).toHaveText('地址拆分')
  await expect(page.locator('.address')).toHaveText('http://127.0.0.1:4567/lookup')
  await expect(page.locator('.reqbody [aria-label=参数值]')).toHaveCount(3)
  await page.locator('.endpointNav').getByText('编辑').click()
  const name = page.getByLabel('接口名称', { exact: true })
  await name.fill('我的更新')
  const save = page.locator('[data-save-document]')
  await save.click()
  await expect(page.getByRole('alert')).toContainText('草稿仍在当前窗口')
  await expect(name).toHaveValue('我的更新')
  await page.getByText('重新读取项目').click()
  await expect(page.getByRole('alert')).toContainText('可以重试保存')
  await save.click()
  await expect(page.getByRole('alert')).toContainText('他人修改')
  await page.getByText('重新读取项目').click()
  await expect(name).toHaveValue('我的更新')
  await expect(save).toBeDisabled()
  await page.getByText('已核对，保留草稿继续编辑').click()
  await save.click()
  await expect(page.locator('.docReader h1')).toHaveText('我的更新')
  expect(writes).toHaveLength(4)
  await page.locator('.endpointNav').getByText('调试', { exact: true }).click()
  await expect(page.locator('.reqbody [aria-label=参数值]')).toHaveCount(3)
  await expect(page.locator('.address')).toHaveText('http://127.0.0.1:4567/lookup')
  for (const request of writes) expect(request).not.toMatch(/127\.0\.0\.1|private|"red"|"blue"/)
})

test('独立请求：快慢交叉、预期 404、500、超时、取消和模拟', async ({ page }) => {
  const requests: string[] = []
  const server = createServer((req, res) => {
    const path = req.url!.split('?')[0]!
    res.setHeader('Access-Control-Allow-Origin', '*')
    res.setHeader('Access-Control-Allow-Headers', '*')
    if (req.method === 'OPTIONS') return res.end()
    requests.push(path)
    if (path === '/cancel' || path === '/timeout') return
    const status = path === '/expected' ? 404 : path === '/fail' ? 500 : 200
    const send = () => {
      res.writeHead(status, { 'Content-Type': 'application/json' })
      res.end(JSON.stringify({ path, status }))
    }
    if (path === '/expected') setTimeout(send, 1300)
    else send()
  })
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  try {
    await desktop(page)
    const origin = 'http://127.0.0.1:' + (server.address() as AddressInfo).port
    await page.addInitScript((origin) => {
      const items = ['expected', 'fail', 'timeout', 'cancel', 'ok'].map((name, i) => ({
        id: 'r' + i,
        g: 0,
        name,
        m: 'GET',
        url: origin + '/' + name,
        params: [],
        headers: [],
        auth: '无需认证',
        token: '',
        pre: '',
        post: '',
        assert: i === 0 ? 'assertEq(status(), 404)' : '',
        body: '',
        timeoutMs: i === 2 ? 300 : 8000,
      }))
      localStorage.setItem(
        'specferry.workbench.v1',
        JSON.stringify({
          items,
          current: 0,
          opened: [0, 1, 2, 3, 4],
          stars: [],
          closed: [],
          history: [],
        }),
      )
    }, origin)
    await page.goto('/api')
    await enterDebug(page, 'expected')
    await page.locator('select.execmode').selectOption('browser')
    const send = page.locator('.req .send button').first()
    const head = page.locator('.reshead')
    const select = async (name: string) => {
      await page.locator('.tabstrip').getByTitle(name, { exact: true }).click()
      await page.locator('.endpointNav').getByText('调试', { exact: true }).click()
    }
    await send.click()
    await expect.poll(() => requests).toEqual(['/expected'])
    await select('fail')
    await send.click()
    await expect(head.locator('.failBadge')).toContainText('500')
    const ms = await head.locator('button.metric').innerText()
    await expect(head).toContainText('未配置业务断言')
    await select('expected')
    await expect(head.locator('.warnBadge')).toContainText('404')
    await expect(head).toContainText('断言 1/1 通过')
    await expect(page.locator('#response-panel')).toContainText('/expected')
    await expect(head.locator('.passBadge')).toHaveCount(0)
    const more = page.getByRole('button', { name: '更多操作', exact: true })
    await more.click()
    await page.keyboard.press('Escape')
    await expect(more).toBeFocused()
    const assertions = page.locator('.req .tabs').getByText('断言', { exact: true })
    await assertions.click()
    await page.getByText('仅用当前响应试算', { exact: true }).click()
    await expect(page.locator('.dryRunBox')).toBeVisible()
    await select('fail')
    await assertions.click()
    await expect(page.locator('.dryRunBox')).toHaveCount(0)
    await select('expected')
    await assertions.click()
    await expect(page.locator('.dryRunBox')).toBeVisible()
    await select('fail')
    await expect(head.locator('button.metric')).toHaveText(ms)
    await expect(page.locator('#response-panel')).toContainText('/fail')
    await select('timeout')
    await send.click()
    await expect(head).toContainText('请求超时')
    await expect(head).toContainText('未执行断言')
    await select('cancel')
    await send.click()
    await expect.poll(() => requests.includes('/cancel')).toBe(true)
    await send.click()
    await expect(head).toContainText('已取消')
    await select('ok')
    await page
      .getByLabel('请求地址', { exact: true })
      .dispatchEvent('keydown', { key: 'Enter', ctrlKey: true, isComposing: true })
    await expect(head).toContainText('未发送')
    await send.click()
    await expect(head.locator('.passBadge')).toContainText('200')
    await page.locator('select.execmode').selectOption('sim')
    await send.click()
    await expect(head).toContainText('未联网')
    expect(requests).toEqual(['/expected', '/fail', '/timeout', '/cancel', '/ok'])
  } finally {
    server.closeAllConnections()
    server.close()
  }
})

test('窄屏发送后自动查看、返回改值，项目只读时解释原因', async ({ page }) => {
  await onlineProject(page)
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto('/api')
  await enterDebug(page)
  await page.locator('.executionSummary').click()
  await page.locator('.execmode').selectOption('sim')
  await page.locator('.req .send button').first().click()
  await expect(page.locator('.req')).toBeHidden()
  await expect(page.locator('.transport')).toHaveText('未联网')
  await expect(page.locator('.jsonRow').first()).toBeInViewport()
  await page.keyboard.press('Escape')
  await expect(page.locator('.req .address')).toBeFocused()
  await page.locator('.paramSummary button').first().click()
  await page.locator('.editing input[aria-label=参数值]').fill('42')
  await page.locator('.req .send button').first().click()
  await expect(page.locator('.transport')).toHaveText('未联网')
  await page.getByRole('button', { name: '返回请求' }).click()
  await expect(page.locator('.editing input[aria-label=参数值]')).toHaveValue('42')
  await page.route('**/capabilities*', (r) =>
    r.fulfill({ json: { projectId: 'online', actions: ['contract.read'] } }),
  )
  await page.reload()
  await enterDebug(page)
  await expect(page.locator('.req .title')).toContainText('无接口定义写入权限')
  await expect(page.getByRole('button', { name: '保存接口定义' })).toHaveCount(0)
})
test('同 ID 跨协作线隔离定义和调试，返回后恢复', async ({ page }) => {
  await onlineProject(page)
  const lines = ['main', 'other'].map((lineId) => {
    const object = {
      kind: 'operation',
      id: 'operation-0',
      manual: { summary: lineId + ' 接口' },
      contract: { method: 'GET', path: '/path' },
    }
    return { lineId, name: lineId, rev: 1, rootHash: rootDigest({ [object.id]: object }), object }
  })
  await page.route('**/v1/**', async (route) => {
    const url = new URL(route.request().url())
    if (url.pathname.endsWith('/lines')) return route.fulfill({ json: lines })
    if (url.pathname.endsWith('/snapshot')) {
      const { object, ...line } = lines.find((l) => url.pathname.includes('/' + l.lineId + '/'))!
      return route.fulfill({
        json: { projectId: 'online', ...line, objects: [{ object, digest: objectDigest(object) }] },
      })
    }
    return route.fallback()
  })
  await page.goto('/api')
  const address = page.getByLabel('请求地址', { exact: true })
  const name = page.getByLabel('接口名称', { exact: true })
  const nav = page.locator('.endpointNav')
  for (const line of ['main', 'other']) {
    await enterDebug(page, line + ' 接口')
    await expect(address).not.toHaveText(/127.0.0.1/)
    await address.fill('http://127.0.0.1/' + line)
    await nav.getByText('编辑', { exact: true }).click()
    await expect(name).toHaveValue(line + ' 接口')
    await name.fill(line + ' 草稿')
    await page.getByRole('button', { name: '当前项目', exact: true }).click()
    await page.getByLabel('切换协作线').selectOption(line === 'main' ? 'other' : 'main')
    await page.getByText('保留草稿并切换').click()
    await page.keyboard.press('Escape')
  }
  await enterDebug(page, 'main 接口')
  await expect(address).toHaveText('http://127.0.0.1/main')
  await nav.getByText('编辑', { exact: true }).click()
  await expect(name).toHaveValue('main 草稿')
})

const sizes = [
  [1440, 900],
  [1280, 720],
  [1024, 720],
  [768, 900],
  [390, 844],
] as const
for (const [width, height] of sizes) {
  test('长标题与路径、只读、空态和错误态 ' + width, async ({ page }) => {
    await onlineProject(page)
    const name = '查询成员的所有项目与最近的协作记录'.repeat(8)
    let write = false
    const path = '/projects/' + 'long-part/'.repeat(22) + 'items'
    const object = {
      kind: 'operation',
      id: 'operation-0',
      manual: { summary: name },
      contract: { method: 'GET', path },
    }
    const rootHash = rootDigest({ [object.id]: object })
    await page.route('**/v1/**', (route) => {
      const key = new URL(route.request().url()).pathname.split('/').pop()
      if (key === 'capabilities' && !write)
        return route.fulfill({ json: { projectId: 'online', actions: ['contract.read'] } })
      if (key === 'snapshot')
        return route.fulfill({
          json: {
            projectId: 'online',
            lineId: 'main',
            rev: 1,
            rootHash,
            objects: [{ object, digest: objectDigest(object) }],
          },
        })
      if (key === 'lines')
        return route.fulfill({ json: [{ lineId: 'main', name: 'main', rev: 1, rootHash }] })
      return route.fallback()
    })
    await page.route('http://127.0.0.1:38910/**', (route) =>
      route.fulfill({
        status: 500,
        json: { message: '本机测试' },
        headers: { 'access-control-allow-origin': '*' },
      }),
    )
    for (const dark of [false, true]) {
      await page.setViewportSize({ width: 1440, height: 900 })
      write = false
      await page.goto('/api')
      await expect(page.locator('.overview')).toBeVisible()
      if (dark) await page.getByRole('button', { name: '切换主题' }).first().click()
      await page.setViewportSize({ width, height })
      const search = page.getByLabel('搜索接口清单')
      await search.fill('NoMatchingOperation')
      await expect(page.getByText('没有匹配的接口', { exact: true })).toBeVisible()
      await search.fill('成员')
      await search.press('Control+Enter')
      const address = page.getByLabel('请求地址', { exact: true })
      await expect(page.locator('.req h1')).toHaveAttribute('title', name)
      await expect(page.locator('.req .title')).toContainText('无接口定义写入权限')
      await expect(page.locator('.req .send button').first()).toBeInViewport()
      await expect(address).toHaveAttribute('contenteditable', 'false')
      write = true
      await page.reload()
      await search.fill('成员')
      await search.press('Control+Enter')
      await expect(address).toBeEditable()
      await address.fill('http://127.0.0.1:38910' + path)
      await address.evaluate((el) => {
        const selection = window.getSelection()!
        const text = document.createTreeWalker(el, NodeFilter.SHOW_TEXT).nextNode()!
        selection.setBaseAndExtent(text, 7, text, 16)
      })
      await address.press('Control+k')
      await expect(page.locator('#query')).toBeFocused()
      await page.keyboard.press('Escape')
      await expect(address).toBeFocused()
      await expect(address).toHaveText('http://127.0.0.1:38910' + path)
      await expect
        .poll(() => page.evaluate(() => window.getSelection()?.toString()))
        .toBe('127.0.0.1')
      await address.press('Control+Enter')
      await expect(page.locator('.reshead .failBadge')).toContainText('500')
      await expect(page.locator('#response-panel .jsonRow').first()).toBeInViewport()
      expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(
        width,
      )
      if (process.env.G2_SHOTS)
        await page.screenshot({
          path: process.env.G2_SHOTS + '/error' + width + (dark ? '-dark' : '') + '.png',
          animations: 'disabled',
        })
      if (width < 768) await page.keyboard.press('Escape')
      await page.locator('.endpointNav').getByRole('button', { name: '返回接口列表' }).click()
      await expect(search).toHaveValue('成员')
    }
  })
}

test('粘贴 cURL 创建后真实回显，改路径保存后多值和域名仍可复现', async ({ page }) => {
  const hits: string[] = []
  const server = createServer((req, res) => {
    res.setHeader('Access-Control-Allow-Origin', '*')
    res.setHeader('Access-Control-Allow-Headers', '*')
    if (req.method === 'OPTIONS') return res.end()
    hits.push(req.url!)
    res.writeHead(200, { 'Content-Type': 'application/json' })
    res.end(JSON.stringify({ path: req.url, trace: req.headers['x-trace'] }))
  })
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  try {
    const origin = 'http://127.0.0.1:' + (server.address() as AddressInfo).port
    await onlineProject(page)
    const objects: Record<string, Record<string, unknown>> = {}
    let rev = 1
    const writes: string[] = []
    await page.route('**/v1/**', (route) => {
      const req = route.request()
      const key = new URL(req.url()).pathname.split('/').pop()
      if (key === 'changes') {
        writes.push(req.postData()!)
        const object = req.postDataJSON().changes[0].object
        if (writes.length === 2) {
          rev++
          objects[object.id]!.manual = { summary: '成员重命名' }
          return route.fulfill({ status: 409, json: { message: 'conflict' } })
        }
        expect(req.postDataJSON().expectedRev).toBe(rev)
        objects[object.id] = object
        return route.fulfill({ json: { rev: ++rev, rootHash: rootDigest(objects), replay: false } })
      }
      const rootHash = rootDigest(objects)
      if (key === 'lines')
        return route.fulfill({ json: [{ lineId: 'main', name: 'main', rev, rootHash }] })
      if (key === 'snapshot')
        return route.fulfill({
          json: {
            projectId: 'online',
            lineId: 'main',
            rev,
            rootHash,
            objects: Object.values(objects).map((object) => ({
              object,
              digest: objectDigest(object),
            })),
          },
        })
      return route.fallback()
    })
    await page.goto('/api')
    await expect(page.getByRole('heading', { name: '线上订单还没有接口' })).toBeVisible()
    await page.keyboard.press('Control+i')
    await page
      .locator('.dialog textarea')
      .fill(
        "curl -H 'X-Trace: {{$uuid}}' '" +
          origin +
          "/echo?tag=red&tag=blue&trace={{$uuid}}&token=private-test'",
      )
    await page.getByRole('button', { name: '解析', exact: true }).click()
    await page.getByRole('button', { name: '应用到表单' }).click()
    await page.locator('#dlgName').fill('回显测试')
    await page.locator('.dialog .actions .primary').click()
    await expect(page.locator('.address')).toHaveText(origin + '/echo')
    const send = page.locator('.req .send button').first()
    await send.click()
    await expect(page.locator('.reshead')).toContainText('200')
    const trace = new URL(hits[0]!, origin).searchParams.get('trace')!
    expect(trace).toMatch(/^[a-f0-9-]{36}$/)
    await expect(page.locator('#response-panel')).toContainText(trace)
    await expect(page.locator('#response-panel')).not.toContainText('private-test')
    await page.getByRole('button', { name: '保存接口定义', exact: true }).click()
    await page.locator('#dlgEndpoint').fill(origin + '/updated')
    const submit = page.getByRole('button', { name: '保存到项目', exact: true })
    await submit.click()
    await page.getByText('重新读取项目').click()
    await expect(page.locator('.dialog')).toContainText('成员重命名')
    await expect(page.locator('#dlgEndpoint')).toHaveValue(origin + '/updated')
    await expect(submit).toBeDisabled()
    await page.getByText('已核对，继续编辑').click()
    await submit.click()
    await expect(page.locator('.address')).toHaveText(origin + '/updated')
    await expect(page.locator('.reqbody [aria-label=参数值]')).toHaveCount(4)
    await send.click()
    await expect.poll(() => hits.length).toBe(2)
    expect(hits[1]).toContain('/updated?tag=red&tag=blue')
    expect(hits[1]).not.toContain(trace)
    expect(writes).toHaveLength(3)
    for (const w of writes) expect(w).not.toMatch(/127\.0\.0\.1|private-test|"red"|"blue"|\$uuid/)
  } finally {
    server.closeAllConnections()
    server.close()
  }
})

test('同 ID 项目之间切换可取消，保留后回到原项目恢复', async ({ page }) => {
  await onlineProject(page)
  const projects = ['online', 'second'].map((projectId, i) => ({
    projectId,
    displayName: i ? '第二项目' : '第一项目',
    workspaceId: 'w',
    slug: projectId,
  }))
  await page.route('**/v1/**', (route) => {
    const url = new URL(route.request().url())
    const key = url.pathname.split('/').pop()
    if (key === 'projects') return route.fulfill({ json: projects })
    const projectId = url.pathname.includes('/second/') ? 'second' : 'online'
    const object = {
      kind: 'operation',
      id: 'operation-0',
      manual: { summary: projectId + ' 接口' },
      contract: { method: 'GET', path: '/lookup' },
    }
    const rootHash = rootDigest({ [object.id]: object })
    if (key === 'capabilities')
      return route.fulfill({
        json: { projectId, actions: ['manual.write', 'contract.write', 'contract.read'] },
      })
    if (key === 'lines')
      return route.fulfill({ json: [{ lineId: 'main', name: 'main', rev: 1, rootHash }] })
    if (key === 'snapshot')
      return route.fulfill({
        json: {
          projectId,
          lineId: 'main',
          rev: 1,
          rootHash,
          objects: [{ object, digest: objectDigest(object) }],
        },
      })
    return route.fallback()
  })
  await page.goto('/api')
  const title = page.getByLabel('接口名称', { exact: true })
  const edit = page.locator('.endpointNav').getByText('编辑', { exact: true })
  const choose = async (label: string) => {
    const target = page.locator('.item strong').filter({ hasText: label })
    if (!(await target.isVisible()))
      await page.getByRole('button', { name: '当前项目', exact: true }).click()
    await target.click()
  }
  await enterDebug(page, 'online 接口')
  await edit.click()
  await title.fill('第一项目的草稿')
  await choose('第二项目')
  await page.getByRole('dialog').getByRole('button', { name: '取消' }).click()
  await expect(title).toHaveValue('第一项目的草稿')
  await choose('第二项目')
  await page.getByText('保留草稿并切换').click()
  await enterDebug(page, 'second 接口')
  await edit.click()
  await expect(title).toHaveValue('second 接口')
  await choose('第一项目')
  await enterDebug(page, 'online 接口')
  await edit.click()
  await expect(title).toHaveValue('第一项目的草稿')
})
