import { beforeEach, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useApis } from '@/stores/apis'
import { definitionScope } from '@/stores/definitionDrafts'
import { useUi } from '@/stores/ui'

beforeEach(() => {
  localStorage.clear()
  setActivePinia(createPinia())
})
it('Query 同层保序，地址与表格同级，覆盖集合整组，禁用不覆盖', () => {
  const apis = useApis()
  apis.collection.query = [
    ['tag', 'common', 'Query', ''],
    ['tag', 'old', 'Query', ''],
    ['q', 'a b', 'Query', ''],
    ['q', '+', 'Query', ''],
  ]
  const item = apis.item()
  item.url = 'http://localhost/path?tag=one%20two&tag=x#end'
  item.params = [
    ['tag', 'red', 'Query', ''],
    ['a', '&', 'Query', ''],
    ['tag', 'blue', 'Query', ''],
    ['q', 'off', 'Query', '', true],
  ]
  expect(apis.buildUrl()).toBe(
    'http://localhost/path?tag=one%20two&tag=x&q=a%20b&q=%2B&tag=red&a=%26&tag=blue#end',
  )
  item.params[0]![4] = true
  expect(apis.buildUrl()).toContain('&a=%26&tag=blue#end')
  expect(apis.buildUrl()).not.toContain('red')
})

it('同一请求动态值在预览、不同字段、历史和原样重试一致，新发重新求值', async () => {
  const apis = useApis()
  apis.setExecMode('sim')
  const item = apis.item()
  item.url = 'http://localhost/path?trace={{$uuid}}'
  item.params = [['test', '{{$uuid}}', 'Query', '']]
  item.headers = [['Trace', '{{$uuid}}', 'Header', '']]
  item.pre = ''
  const preview = apis.maskedUrlAt(apis.current)
  const trace = new URL(preview).searchParams.get('trace')
  expect(new URL(preview).searchParams.get('test')).toBe(trace)
  expect(apis.buildRequestAt(apis.current, 'http').headers).toContainEqual(['Trace', trace])
  const done = () => vi.waitFor(() => expect(apis.sending).toBe(false), { timeout: 3000 })
  apis.send()
  await done()
  const row = apis.historyList[0]!
  expect(row[4]?.maskedUrl).toBe(preview)
  expect(apis.historyTarget(row)?.original).toBe(true)
  apis.retryWithOriginal(row[4]!.requestId!)
  await done()
  expect(apis.historyList[0]![4]?.maskedUrl).toBe(preview)
  apis.sendWithCurrentSettings(0)
  const modal = useUi().modal!
  const target = modal.props!.target as { url: string }
  expect(target.url).not.toBe(preview)
  const confirm = modal.props!.onConfirm as () => void
  confirm()
  await done()
  expect(apis.historyList[0]![4]?.maskedUrl).toBe(target.url)
  const id = row[4]!.requestId!
  expect(apis.hasStoredResponse(id)).toBe(true)
  const count = apis.historyList.length
  apis.viewStoredResponse(id)
  expect(apis.liveRow?.requestId).toBe(id)
  expect(apis.historyList).toHaveLength(count)
  apis.clearHistory()
  expect(apis.hasStoredResponse(id)).toBe(false)
})

it('工作区、服务、账号、项目、分支的草稿键各自独立', () => {
  const base = ['online:test', 'alice', 'one', 'main'] as const
  const keys = [
    definitionScope(...base),
    definitionScope('workspace', 'alice', 'one', 'main'),
    definitionScope('online:two', 'alice', 'one', 'main'),
    definitionScope('online:test', 'bob', 'one', 'main'),
    definitionScope('online:test', 'alice', 'two', 'main'),
    definitionScope('online:test', 'alice', 'one', 'dev'),
  ]
  expect(new Set(keys).size).toBe(keys.length)
})
it('快捷请求独立且没有默认凭据和样例断言，放弃其中一个不清空另一个', () => {
  const apis = useApis()
  apis.addQuick()
  const first = apis.item()
  first.url = 'http://localhost/a'
  apis.addQuick()
  const second = apis.item()
  expect(second.id).not.toBe(first.id)
  expect(second).toMatchObject({
    auth: '无需认证',
    headers: [],
    token: '',
    pre: '',
    post: '',
    assert: '',
    body: '',
  })
  apis.discardScratch(second.id!)
  expect(apis.items.find((x) => x.id === first.id)?.url).toBe(first.url)
  expect(apis.items.some((x) => x.id === second.id)).toBe(false)
})
