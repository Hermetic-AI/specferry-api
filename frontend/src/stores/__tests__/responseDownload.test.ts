import { createServer } from 'node:http'
import { createPinia, setActivePinia } from 'pinia'
import { afterAll, afterEach, beforeAll, beforeEach, expect, it, vi } from 'vitest'
import { createApi } from '@/mocks/apis'
import { useApis, useOnlineApis } from '@/stores/apis'
import { useProject } from '@/stores/project'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import { downloadResponseFull } from '@/exec'

const hits: string[] = []
const bytes = 1_160_000
const server = createServer((req, res) => {
  res.setHeader('access-control-allow-origin', '*')
  res.setHeader('access-control-allow-methods', 'POST, GET, OPTIONS')
  res.setHeader('access-control-allow-headers', '*')
  if (req.method === 'OPTIONS') return res.end()
  hits.push(req.method + ' ' + req.url?.split('?')[0])
  res.setHeader('content-type', 'text/plain')
  res.end('X'.repeat(bytes))
})
let origin: string
beforeAll(async () => {
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve))
  const address = server.address()
  if (!address || typeof address === 'string') throw new Error('本机回显服务未启动')
  origin = 'http://127.0.0.1:' + address.port
})
afterAll(() => {
  server.closeAllConnections()
  server.close()
})

const downloads: string[] = []
beforeEach(() => {
  setActivePinia(createPinia())
  localStorage.clear()
  hits.length = downloads.length = 0
  vi.stubGlobal('showSaveFilePicker', undefined)
  vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (
    this: HTMLAnchorElement,
  ) {
    downloads.push(this.download)
  })
})
afterEach(() => vi.unstubAllGlobals())

async function send(method: 'POST' | 'GET', online = false) {
  const store = online ? useOnlineApis() : useApis()
  store.items = ['/other', '/big'].map((path) => ({
    ...createApi([0, method, '回显', origin + path]),
    pre: '',
    post: '',
    assert: '',
    auth: '无需认证' as const,
    token: '',
    headers: [],
    body: '',
  }))
  store.current = 1
  store.setExecMode('browser')
  store.send()
  await vi.waitFor(() => expect(store.liveRow?.truncated).toBe(true))
  expect(hits).toEqual([method + ' /big'])
  return store
}

it.each(['POST', 'GET'] as const)('在线 %s 截断后普通下载只保存收到的字节', async (method) => {
  const store = await send(method, true)
  const file = vi.spyOn(URL, 'createObjectURL')
  store.downloadResponse()
  await vi.waitFor(() => expect(downloads).toHaveLength(1))
  expect(hits).toEqual([method + ' /big'])
  expect(downloads[0]).toContain('partial')
  expect(file.mock.calls[0]?.[0]).toHaveProperty('size', 1024 * 1024)
})

it('即使直接触发完整下载动作，也禁止重复 POST', async () => {
  const store = await send('POST')
  await store.downloadFullResponse()
  expect(hits).toEqual(['POST /big'])
  expect(useUi().modal).toBeNull()
  expect(store.fullDownload.message).toContain('POST')
})

it('删除前序接口且切换环境后只允许确认原请求，拒绝重读表单', async () => {
  const project = useProject()
  project.envs[project.envIndex]!.name = '原回显环境'
  const store = await send('GET')
  store.deleteItem(0)
  const ui = useUi()
  const remove = ui.modal!.props!.onConfirm as () => void
  ui.closeModal()
  remove()
  expect(store.current).toBe(0)
  project.envIndex = project.envIndex === 0 ? 1 : 0
  store.item().url = origin + '/changed'
  await store.downloadFullResponse()
  expect(hits).toEqual(['GET /big'])
  const props = ui.modal!.props!
  const review = JSON.stringify(props)
  expect(review).toContain('原回显环境')
  expect(review).toContain('GET ' + origin + '/big')
  expect(review).not.toContain('/changed')
  const confirm = props.onConfirm as () => Promise<void>
  ui.closeModal()
  await Promise.all([confirm(), confirm()])
  expect(hits).toEqual(['GET /big', 'GET /big'])
  expect(store.fullDownload.status).toBe('done')
  expect(store.fullDownload.size).toBe(bytes)
})

it('找不到原请求时拒绝用当前表单重建', async () => {
  const store = await send('GET')
  store.liveRow!.requestId = 'missing'
  store.item().url = origin + '/changed'
  await store.downloadFullResponse()
  expect(hits).toEqual(['GET /big'])
  expect(useUi().modal).toBeNull()
  expect(store.fullDownload.status).toBe('error')
})

it('同一接口的上次请求 ID 不能串用，复核使用前置脚本后的脱敏目标', async () => {
  const store = await send('GET', true)
  const previous = store.liveRow!.requestId
  const marker = 'fictitious-preview-' + Math.random().toString(36).slice(2)
  store.item().url = origin + '/{{downloadPath}}?token=' + marker + '&page=4'
  store.item().pre = 'setRun("downloadPath", "big")'
  store.send()
  await vi.waitFor(() => expect(store.liveRow?.truncated).toBe(true))
  expect(hits).toEqual(['GET /big', 'GET /big'])
  const current = store.liveRow!.requestId
  expect(current).not.toBe(previous)
  store.liveRow!.requestId = previous
  store.downloadFullResponse()
  const ui = useUi()
  expect(ui.modal).toBeNull()
  expect(store.fullDownload.status).toBe('error')
  store.liveRow!.requestId = current
  store.downloadFullResponse()
  const review = JSON.stringify(ui.modal!.props)
  expect(review.includes(marker)).toBe(false)
  expect(review.includes('GET ' + origin + '/big?')).toBe(true)
  expect(review.includes('page=4')).toBe(true)
  ui.closeModal()
  expect(hits).toEqual(['GET /big', 'GET /big'])
})

it.each(['save', 'cancel', 'denied', 'empty'] as const)(
  'Web 文件选择器 %s，只有确认并取得文件后才重新请求',
  async (action) => {
    const store = await send('GET', true)
    const close = vi.fn()
    let written = 0
    const picker = vi.fn(async () => {
      if (action === 'cancel') throw new DOMException('取消', 'AbortError')
      if (action === 'denied') throw new DOMException('拒绝', 'NotAllowedError')
      if (action === 'empty') return undefined
      return {
        createWritable: async () => ({
          write: (chunk: Uint8Array) => {
            written += chunk.byteLength
          },
          close,
        }),
      }
    })
    vi.stubGlobal('showSaveFilePicker', picker)
    store.downloadResponse()
    expect(downloads).toEqual(['response.partial.txt'])
    const ui = useUi()
    store.downloadFullResponse()
    ui.closeModal()
    expect(picker).not.toHaveBeenCalled()
    expect(hits).toEqual(['GET /big'])
    const requestId = store.liveRow!.requestId
    const previousCount = store.historyList.length
    store.downloadFullResponse()
    const confirm = ui.modal!.props!.onConfirm as () => Promise<void>
    ui.closeModal()
    await confirm()
    expect(picker).toHaveBeenCalledTimes(1)
    expect(store.fullDownload.status).toBe(
      action === 'save' ? 'done' : action === 'denied' ? 'error' : 'cancelled',
    )
    expect(store.fullDownload.requestId).toBe(requestId)
    expect(store.liveRow!.requestId).toBe(requestId)
    expect(store.historyList).toHaveLength(previousCount)
    expect(close).toHaveBeenCalledTimes(action === 'save' ? 1 : 0)
    expect(written).toBe(action === 'save' ? bytes : 0)
    expect(hits).toEqual(action === 'save' ? ['GET /big', 'GET /big'] : ['GET /big'])
  },
)

it.each(['权限', '模式', '响应'] as const)('确认前变更%s，拒绝旧确认', async (target) => {
  const store = await send('GET')
  store.downloadFullResponse()
  const ui = useUi()
  const confirm = ui.modal!.props!.onConfirm as () => Promise<void>
  ui.closeModal()
  if (target === '权限') useSession().actingRole = '只读访客'
  if (target === '模式') store.setExecMode('sim')
  if (target === '响应') store.liveRow!.requestId = 'new-response'
  await confirm()
  expect(hits).toEqual(['GET /big'])
  expect(downloads).toEqual([])
})

it.each(['POST', 'PUT', 'PATCH', 'DELETE'])('独立执行通道直接拒绝 %s', async (method) => {
  const result = await downloadResponseFull('http', 'browser', {
    method,
    url: origin + '/big',
    headers: [],
  })
  expect(result.ok).toBe(false)
  expect(hits).toEqual([])
})
