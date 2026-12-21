import { it, expect } from 'vitest'
import { debugScope, issue, normalizeBindings, pathKeys, resolveInputs, type Binding } from './flow'
import { displayName, insertionIndex, layoutSteps, connections } from '@/views/test/scenarioLayout'
import { jsonFields } from '@/views/test/flowTrace'

const token: Binding = {
  source: 'login',
  path: '$.data.token',
  target: 'header',
  key: 'Authorization',
  format: 'Bearer {{token}}',
}
const steps = [
  { id: 'login' },
  { id: 'unused' },
  { id: 'auth', bindings: [token] },
  { id: 'list', bindings: [{ ...token, source: 'auth' }] },
  { id: 'end' },
]
it('includes transitive upstream sources, in scope only', () => {
  expect([...debugScope(steps, 'list', 'single')].sort()).toEqual(['auth', 'list', 'login'])
  expect(debugScope(steps, 'list', 'from').has('end')).toBe(true)
  expect(debugScope(steps, 'list', 'to').has('end')).toBe(false)
  expect(debugScope(steps, 'missing', 'to').size).toBe(0)
})
it('accepts path segments only and blocks missing placeholders before sending', () => {
  expect(pathKeys('{{baseUrl}}/v1/{id}/:slug/{{code}}?param={bad}')).toEqual(['id', 'slug', 'code'])
  expect(pathKeys('https://{id}.test/a/{n}')).toEqual(['n'])
  expect(
    issue(
      [{ id: 'login' }, { id: 'b', bindings: [{ ...token, target: 'path', key: 'id' }] }],
      () => '/fixed',
    ),
  ).toContain('没有参数')
  expect(
    issue([{ id: 'login' }, { id: 'b', bindings: [{ ...token, format: 'Bearer {{unknown}}' }] }]),
  ).toContain('模板')
})
it('round-trips casting and interpolation without replacement expansion', () => {
  const values = new Map([['login', { data: { token: 'a$&b', ok: 'false', count: '12' } }]])
  const rules = normalizeBindings([
    token,
    { ...token, path: '$.data.ok', format: '', cast: 'boolean' },
    { ...token, path: '$.data.count', format: '', cast: 'number' },
  ])
  expect(resolveInputs(rules, values)?.map((i) => i.value)).toEqual(['Bearer a$&b', false, 12])
  expect(() => resolveInputs([{ ...token, cast: 'number' }], values)).toThrow()
})
it('shows structure only and bounds depth and array traversal', () => {
  const fields = jsonFields('{"token":"secret","users":[{"id":2},{"secret":true}],"__proto__":1}')
  expect(fields).toEqual(['$.token', '$.users[0].id'])
  expect(jsonFields('broken')).toEqual([])
})
it('inserts between nodes in both directions and repairs legacy overlaps', () => {
  const raw = steps.map((s) => ({ ...s, apiId: s.id, script: '' }))
  for (const horizontal of [true, false]) {
    const nodes = layoutSteps(raw, new Map(), {}, horizontal)
    const wire = connections(nodes, '', 0, 900, horizontal)[1]!
    expect(insertionIndex(nodes, wire.plus, horizontal)).toBe(1)
    expect(wire.before).toBe('unused')
    const repaired = layoutSteps(
      raw.map((s) => ({ ...s, position: { x: 80, y: 90 } })),
      new Map(),
      {},
      horizontal,
    )
    expect(new Set(repaired.map((n) => (horizontal ? n.x : n.y))).size).toBe(raw.length)
  }
  expect(displayName('/auth/login', '/auth/login', 'POST')).toBe('登录')
  expect(displayName('我的登录', '/auth/login', 'POST')).toBe('我的登录')
})
