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
import { resolveSources } from './sourceFiles'
import { pendingNames, prepareImport } from './sourcePlan'
it('indexes large directories and reads only imported and nested Java models', async () => {
  function file(path: string, text: string) {
    return {
      name: path.split('/').pop(),
      webkitRelativePath: path,
      text: async () => text,
      size: text.length,
    } as File
  }
  const controller = file(
    'AController.java',
    'import a.User;\nclass AController { @GetMapping("/u") public User get(){} }',
  )
  const directory = [
    ...Array(350).fill(file('other/User.java', 'class User { int wrong; }')),
    file('module/a/User.java', 'class User { List<Address> addresses; }'),
    file('module/a/Address.java', 'class Address { String street; }'),
  ]
  const { files, result } = await resolveSources([controller], directory, new Set())
  expect(files.length).toBe(3)
  expect([...result.models.keys()]).toEqual(['User', 'Address'])
})
it('defers unresolved responses, skips incomplete endpoints and links later without changing manual data', () => {
  const apiRows = sourcePlan({ ...sample, models: new Map() }, [], true)
  const keys = new Set(apiRows.map((r) => r.key))
  expect(prepareImport(apiRows, keys, [], 'skip').changes).toHaveLength(0)
  const raw = prepareImport(apiRows, keys, [], 'api').changes[0]!.object!
  expect([...pendingNames(raw.contract)]).toEqual(['User'])
  expect(JSON.stringify(raw)).not.toContain('$ref')
  const old = {
    ...model('User', {}),
    kind: 'operation' as const,
    id: String(raw.id),
    method: 'GET',
    path: '/users',
    raw: { ...raw, manual: 'kept' },
  }
  const rows = sourcePlan({ ...sample, apis: [] }, [old], true)
  const selected = new Set(['schema User'])
  const plan = prepareImport(rows, selected, [old], 'full')
  expect(plan.links).toHaveLength(1)
  expect(plan.changes[1]?.object?.manual).toBe('kept')
  expect(JSON.stringify(plan.changes)).toContain('#/components/schemas/User')
  expect(JSON.stringify(plan.changes)).not.toContain('x-specferry')
  expect(prepareImport(rows, selected, [old], 'full', false).changes).toHaveLength(1)
  // A model may already have been imported with the "link" option off.
  const existing = model('User', {name: {type:'string'}, age: {type:'integer'}})
  const retry = sourcePlan({ ...sample, apis: [] }, [old,existing], true)
  const relink = prepareImport(retry, new Set(), [old,existing], 'full')
  expect(relink.links).toEqual(['GET /users → User'])
  expect(relink.changes).toHaveLength(1)
  expect(relink.changes[0]?.object?.id).toBe(old.id)
})
