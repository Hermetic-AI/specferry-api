import { desktop } from './runtime'
import { enterDebug } from './enterDebug'
import { test, expect, type Page } from '@playwright/test'
import type { usePlatform } from '../../src/stores/platform'
import type { useApis } from '../../src/stores/apis'

declare global {
  interface Window {
    reviewStores: { platform: ReturnType<typeof usePlatform>; apis: ReturnType<typeof useApis> }
  }
}

// 直接使用生产构建已挂载的 Pinia，不在发行代码中添加测试入口。
async function open(page: Page) {
  await desktop(page)
  await page.goto('/api')
  await expect(page.locator('#content')).toContainText('获取订单详情')
  await page.evaluate(() => {
    const host = document.querySelector('#app') as unknown as {
      __vue_app__: { config: { globalProperties: { $pinia: { _s: Map<string, unknown> } } } }
    }
    const stores = host.__vue_app__.config.globalProperties.$pinia._s
    window.reviewStores = Object.fromEntries(stores) as Window['reviewStores']
  })
}

test('真实 IndexedDB 存储嵌套代理、跨页竞争和 100 次版本回收', async ({ page, context }) => {
  const other = await context.newPage()
  await Promise.all([open(page), open(other)])
  for (const tab of [page, other]) {
    await tab.evaluate(() => {
      const p = window.reviewStores.platform
      p.user = { userId: 'local-test', displayName: '测试', username: 'test' }
      p.projectId = 'a'
      p.lineId = 'main'
    })
  }
  const results = await Promise.all(
    [page, other].map((tab, index) =>
      tab.evaluate(async (index) => {
        const { platform: p, apis: a } = window.reviewStores
        const result = p.saveDraftEnvelope(
          'test',
          {
            projectId: 'a',
            lineId: 'main',
            baseRev: 0,
            meta: {},
            heavy: { index, objects: a.items },
            pending: { item: a.items[0] },
          },
          { expectedRevision: 0 },
        )
        p.projectId = 'b'
        return result
      }, index),
    ),
  )
  const winner = results.findIndex((x) => x.ok)
  expect(results.filter((x) => x.conflict)).toHaveLength(1)
  expect(results[winner]?.storage).toBe('idb+ls')
  const result = await page.evaluate(async () => {
    const p = window.reviewStores.platform
    const b = await p.loadDraftEnvelope('test')
    p.projectId = 'a'
    const first = (await p.loadDraftEnvelope('test')).record!
    for (let i = 1; i <= 100; i++) {
      const res = await p.saveDraftEnvelope(
        'test',
        {
          projectId: 'a',
          lineId: 'main',
          baseRev: i,
          meta: {},
          heavy: { index: i },
          pending: { index: i },
        },
        { expectedRevision: i },
      )
      if (!res.ok || res.storage !== 'idb+ls') throw new Error(JSON.stringify(res))
    }
    const last = (await p.loadDraftEnvelope('test')).record
    const count = await new Promise<number>((resolve, reject) => {
      const req = indexedDB.open('specferry')
      req.onerror = () => reject(req.error)
      req.onsuccess = () => {
        const keys = req.result.transaction('kv').objectStore('kv').getAllKeys()
        keys.onsuccess = () =>
          resolve(keys.result.filter((k) => String(k).startsWith('sf-draft-')).length)
        req.result.close()
      }
    })
    return { first, last, count, b }
  })
  expect(result.b.record).toBeNull()
  expect(result.first).toMatchObject({
    heavyMissing: false,
    heavy: { index: winner },
    pending: { item: { name: '获取订单详情' } },
  })
  expect(result.last).toMatchObject({
    revision: 101,
    heavy: { index: 100 },
    pending: { index: 100 },
  })
  expect(result.count).toBe(1)
})

test('只读接口不下载编辑器，首次脚本编辑保留输入', async ({ page }) => {
  const editorRequests: string[] = []
  page.on('request', (r) => {
    if (/\/(CodeEditor-|cm-lang-|codemirror-)/.test(r.url())) editorRequests.push(r.url())
  })
  await open(page)
  expect(editorRequests).toEqual([])
  const read = await page.evaluate(() => performance.now())
  await enterDebug(page)
  await page.getByRole('tab', { name: '脚本', exact: true }).click()
  const editor = page.locator('.cm-content').first()
  await expect(editor).toBeEditable()
  const edit = await page.evaluate(() => performance.now())
  console.log('冷启动只读就绪 ms', Math.round(read), '首次脚本可编辑 ms', Math.round(edit - read))
  await editor.click()
  await page.keyboard.type('abc')
  await expect(editor).toContainText('abc')
  expect(editorRequests.length).toBeGreaterThan(0)
})

test('两个真实页面同时手动保存同一接口，分歧必须提示', async ({ page, context }) => {
  const other = await context.newPage()
  await Promise.all([open(page), open(other)])
  await Promise.all(
    [page, other].map((tab, i) =>
      tab.evaluate((i) => {
        const a = window.reviewStores.apis
        a.item().name = 'edited-' + i
        a.edit()
      }, i),
    ),
  )
  await Promise.all([page, other].map((tab) => tab.evaluate(() => window.reviewStores.apis.save())))
  await expect
    .poll(async () =>
      Promise.all(
        [page, other].map((tab) => tab.evaluate(() => window.reviewStores.apis.unresolved)),
      ),
    )
    .toContain(true)
})

test('旧版信封可回读，存储降级可见且配额失败不破坏已提交版本', async ({ page }) => {
  await open(page)
  const results = await page.evaluate(async () => {
    const p = window.reviewStores.platform
    p.user = { userId: 'test', displayName: '测试', username: 'test' }
    p.projectId = 'a'
    p.lineId = 'main'
    const key = p.draftStorageKey('edit')
    const input = { projectId: 'a', lineId: 'main', baseRev: 1, meta: {}, heavy: { n: 1 } }
    localStorage.setItem(
      key,
      JSON.stringify({ ...input, format: 'sf-draft-envelope.v2', version: 2, revision: 3 }),
    )
    const legacy = await p.loadDraftEnvelope('edit')
    const put = IDBObjectStore.prototype.put
    IDBObjectStore.prototype.put = () => {
      throw new DOMException('full', 'QuotaExceededError')
    }
    const fallback = await p.saveDraftEnvelope(
      'edit',
      { ...input, heavy: { n: 2 } },
      { expectedRevision: 3 },
    )
    IDBObjectStore.prototype.put = put
    const set = Storage.prototype.setItem
    Storage.prototype.setItem = () => {
      throw new DOMException('full', 'QuotaExceededError')
    }
    const failure = await p.saveDraftEnvelope('edit', input, { expectedRevision: 4 })
    Storage.prototype.setItem = set
    return { legacy, fallback, failure, last: await p.loadDraftEnvelope('edit') }
  })
  expect(results.legacy.record).toMatchObject({ revision: 3, heavy: { n: 1 } })
  expect(results.fallback).toMatchObject({ ok: true, storage: 'ls-only', fallback: 'quota' })
  expect(results.failure.ok).toBe(false)
  expect(results.last.record).toMatchObject({ revision: 4, heavy: { n: 2 } })
})

test('编辑器资源加载失败后可在原位置重试', async ({ page }) => {
  await page.route('**/CodeEditor-*.js', (route) => route.abort())
  await open(page)
  await enterDebug(page)
  await page.getByRole('tab', { name: '脚本', exact: true }).click()
  const retry = page.getByRole('button', { name: '重试加载' })
  await expect(retry).toBeVisible({ timeout: 4000 })
  await page.unroute('**/CodeEditor-*.js')
  await retry.click()
  await expect(page.locator('.cm-content').first()).toBeEditable({ timeout: 4000 })
})
