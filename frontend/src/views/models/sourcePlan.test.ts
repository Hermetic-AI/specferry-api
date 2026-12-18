import { expect, it } from 'vitest'
import { sourcePlan, selectPlan } from './sourcePlan'
import { scan } from './scan'
import { modelChanges } from './references'
import type { OnlineObjectVM } from '@/stores/dataSource'
const sample = scan([
  {
    name: 'x.py',
    text: 'class User(BaseModel):\n    name: str\n    age: int\n@app.get("/users",response_model=User)\ndef read():\n    pass',
  },
])
function model(name: string, properties: unknown): OnlineObjectVM {
  return {
    id: name,
    kind: 'schema',
    name,
    digest: 'abc',
    raw: { id: name, name, schema: { type: 'object', properties } },
    method: '',
    path: '',
    folder: '',
    summary: '',
    schemaType: 'object',
    tags: [],
    rev: 1,
  } satisfies OnlineObjectVM
}
it('selects required models and blocks unresolved dependencies', () => {
  const rows = sourcePlan(sample, [], true)
  const selected = new Set(['operation GET /users'])
  expect(selectPlan(rows, selected, new Set()).changes.length).toBe(2)
  expect(selectPlan(rows.slice(1), selected, new Set()).missing.has('User')).toBe(true)
})
it('merges additively without overwriting changed types or descriptions', () => {
  const old = model('User', {
    name: { type: 'integer', description: '手工' },
    id: { type: 'string' },
  })
  const r = sourcePlan(sample, [old], true)[0]!
  expect(r.change?.ifDigest).toBe('abc')
  expect(r.conflicts.length).toBeGreaterThan(0)
  expect(r.after.properties).toMatchObject({
    name: { type: 'integer', description: '手工' },
    id: { type: 'string' },
    age: { type: 'integer' },
  })
  expect(sourcePlan(sample, [{ ...old, raw: r.change!.object! }], true)[0]!.change).toBeUndefined()
})
it('rewrites references including recursion and blocks deletion with external usages', () => {
  const link = { $ref: '#/components/schemas/User' }
  const user = model('User', { parent: link }),
    order = model('Order', { buyer: link })
  const changes = modelChanges([user, order], user, 'Traveler')
  expect(changes.length).toBe(2)
  expect(JSON.stringify(changes)).not.toContain('schemas/User')
  expect(link.$ref).toContain('schemas/User')
  expect(() => modelChanges([user, order], user)).toThrow()
  expect(modelChanges([user], user)[0]?.op).toBe('delete')
})
