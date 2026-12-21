import { makeDocumentation } from '@/utils/apiDocumentation'
import { applyLocalDocumentation, draftFrom, prepareDraft } from '@/utils/documentationEdit'
import { it, expect } from 'vitest'
import { parseCurl } from '@/formats/curl'
it('绝对 cURL 只拆分一次 Query，保留次序、问号和空格，忽略片段', () => {
  const item = parseCurl("curl 'http://localhost/echo?q=a+b?c&q=%2B#part'").apis[0]!
  expect(item.url).toBe('http://localhost/echo')
  expect(item.params.map((r) => r.slice(0, 2))).toEqual([
    ['q', 'a b?c'],
    ['q', '+'],
  ])
})

it('保留基址变量与 Basic 密码里的冒号', () => {
  const item = parseCurl("curl -u 'dev:first:second' '{{baseUrl}}/echo?tag=a&tag=b'").apis[0]!
  expect(item.url).toBe('{{baseUrl}}/echo')
  expect(item.authConfig).toMatchObject({ username: 'dev', password: 'first:second' })
  expect(item.params.map((r) => r[0])).toEqual(['tag', 'tag'])
})

it('本地编辑参数说明时保留同名 Query 的次序和所有值', () => {
  const item = parseCurl("curl 'http://localhost/echo?tag=a&other=2&tag=b'").apis[0]!
  const doc = makeDocumentation(item)
  const draft = draftFrom(item, doc)
  expect(draft.parameters.map((p) => p.name)).toEqual(['tag', 'other'])
  draft.parameters[0]!.description = '颜色'
  expect(prepareDraft(draft)).toBe('')
  applyLocalDocumentation(item, draft, doc)
  expect(item.params.map((r) => r.slice(0, 2))).toEqual([
    ['tag', 'a'],
    ['other', '2'],
    ['tag', 'b'],
  ])
  expect(item.params[2]![3]).toBe('颜色')
})
