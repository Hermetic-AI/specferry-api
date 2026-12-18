import { it, expect } from 'vitest'
import { bindPath, bindRequest, resolveInputs, issue, type Binding } from './flow'
const source = { source: 'first', path: '$.data.id' }
const rule: Binding = { ...source, target: 'path', key: 'id' }
it('resolves independent steps and keeps false and zero', () => {
  const input = resolveInputs(
    [rule, { ...rule, source: 'second' }],
    new Map<string, unknown>([
      ['first', { data: { id: 0 } }],
      ['second', { data: { id: false } }],
    ]),
  )
  expect(input?.map((x) => x.value)).toEqual([0, false])
  expect(() => resolveInputs([rule], new Map())).toThrow()
})
it('tests conditions before bindings and rejects invalid order', () => {
  const cond: Binding = { ...rule, target: 'different', key: '1' }
  expect(
    resolveInputs(
      [{ ...rule, path: '$.missing' }, cond],
      new Map([['first', { data: { id: 1 } }]]),
    ),
  ).toBeNull()
  const second = { id: 'second', bindings: [rule] }
  expect(issue([second, { id: 'first' }])).not.toBe('')
  expect(issue([{ id: 'first', enabled: false }, second])).not.toBe('')
  expect(issue([{ id: 'first' }, second])).toBe('')
})
it('keeps request template intact for path, query, header and nested JSON inputs', () => {
  const req = {
    method: 'POST',
    url: 'https://test.invalid/path',
    headers: [] as [string, string][],
    body: '{"data":{}}',
  }
  const next = bindRequest(req, [
    { ...source, target: 'query', key: 'id', value: 'a&b' },
    { ...source, target: 'header', key: 'X-Id', value: 12 },
    { ...source, target: 'body', key: 'data.ids', value: 42 },
  ])
  expect(next.url).toContain('id=a%26b')
  expect(next.headers[0]).toEqual(['X-Id', '12'])
  expect(JSON.parse(next.body!)).toEqual({ data: { ids: 42 } })
  expect(req.headers).toEqual([])
  expect(req.body).toBe('{"data":{}}')
  expect(bindPath('{{baseUrl}}/users/{id}?x=1', [{ ...rule, value: 'a/b' }])).toBe(
    '{{baseUrl}}/users/a%2Fb?x=1',
  )
  expect(() => bindPath('https://{id}/path', [{ ...rule, value: 12 }])).toThrow()
})
