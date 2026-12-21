import type { OnlineObjectVM } from '@/stores/dataSource'
import type { ChangeItem } from '@/api/types'
import {
  createOperationObject,
  uuidV4,
  nextOrderKey,
  deepEqual,
  isPlainObject,
} from '@/utils/onlineEdit'
import { dependencies } from './references'
import type { scan } from './scan'

type Obj = Record<string, unknown>
export interface Candidate {
  key: string
  before?: Obj
  after: Obj
  change?: ChangeItem
  conflicts: string[]
  additions: string[]
  refs: Set<string>
}

// Only add information the scanner knows. Never infer deletion from an incomplete source set.
export function mergeStructure(
  current: Obj,
  incoming: Obj,
  conflicts: string[],
  additions: string[],
  path = '',
): Obj {
  if (
    !path &&
    ((current.type && incoming.type && incoming.type !== current.type) ||
      current.$ref ||
      current.oneOf ||
      current.anyOf ||
      current.allOf)
  ) {
    conflicts.push('现有结构与扫描模型不兼容，保留项目定义')
    return current
  }
  const out = { ...current }
  for (const [key, value] of Object.entries(incoming)) {
    const where = path + '/' + key
    const old = current[key]
    if (!Object.hasOwn(current, key)) {
      if (value === '' || value === undefined) continue
      Object.defineProperty(out, key, {
        value,
        enumerable: true,
        writable: true,
        configurable: true,
      })
      additions.push(where)
    } else if (isPlainObject(old) && isPlainObject(value)) {
      if (old[pendingKey] && value.$ref) {
        if (value.$ref !== '#/components/schemas/' + old[pendingKey])
          conflicts.push(where + ' 待补充类型不同，保留项目定义')
        continue
      }
      if (
        ((old.$ref || value.$ref) && old.$ref !== value.$ref) ||
        (old.type && value.type && old.type !== value.type)
      ) {
        conflicts.push(where + ' 结构不同，保留项目定义')
        continue
      }
      out[key] = mergeStructure(old, value, conflicts, additions, where)
    } else if (!deepEqual(old, value) && value !== '' && value !== undefined) {
      conflicts.push(where + ' 已保留项目值，源码值为 ' + JSON.stringify(value))
    }
  }
  return out
}
export function sourcePlan(
  result: ReturnType<typeof scan>,
  objects: OnlineObjectVM[],
  manual: boolean,
) {
  const rows: Candidate[] = []
  const seen = new Set<string>()
  function add(label: string, kind: 'schema' | 'operation', incoming: Obj, create: () => Obj) {
    const key = kind + ' ' + label
    if (seen.has(key)) throw Error('源码中有重复定义 ' + label)
    seen.add(key)
    const hits = objects.filter(
      (o) =>
        o.kind === kind &&
        (kind === 'schema' ? o.name === label : o.method + ' ' + o.path === label),
    )
    if (hits.length > 1) throw Error('项目中存在多个匹配对象 ' + label)
    const old = hits[0],
      field = kind === 'schema' ? 'schema' : 'contract'
    const before = old?.raw[field]
    const conflicts: string[] = [],
      additions: string[] = []
    if (old && !isPlainObject(before)) throw Error('无法安全合并 ' + label)
    const after = isPlainObject(before)
      ? mergeStructure(before, incoming, conflicts, additions)
      : incoming
    const object = old ? { ...old.raw, [field]: after } : create()
    const change: ChangeItem | undefined =
      old && !additions.length ? undefined : { op: 'upsert', object, ifDigest: old?.digest }
    rows.push({
      key,
      before: isPlainObject(before) ? before : undefined,
      after,
      change,
      conflicts,
      additions,
      refs: dependencies(after),
    })
  }
  for (const [name, schema] of result.models)
    add(name, 'schema', schema, () => ({
      id: uuidV4(),
      kind: 'schema',
      irVersion: 1,
      parentId: null,
      orderKey: nextOrderKey(),
      name,
      schema,
    }))
  for (const api of result.apis)
    add(api.method + ' ' + api.path, 'operation', api.contract, () => ({
      ...createOperationObject({
        id: uuidV4(),
        parentId: '',
        form: { ...api, parentId: '', description: '' },
        allowManual: manual,
      }),
      contract: api.contract,
    }))
  return rows
}
export function selectPlan(rows: Candidate[], selected: Set<string>, existing: Set<string>) {
  const included = new Set(selected),
    missing = new Set<string>()
  const index = new Map(rows.map((r) => [r.key, r]))
  for (const key of included) {
    for (const name of index.get(key)?.refs ?? []) {
      if (existing.has(name)) continue
      const dependency = 'schema ' + name
      if (index.has(dependency)) included.add(dependency)
      else missing.add(name)
    }
  }
  return {
    included,
    missing,
    changes: rows.flatMap((r) => (included.has(r.key) && r.change ? [r.change] : [])),
  }
}

// Keep unresolved names as schema extensions, never as dangling OpenAPI references.
const pendingKey = 'x-specferry-pending-model'
export function pendingNames(contract: unknown) {
  const names = new Set<string>()
  walkMedia(contract, (schema) => {
    const name = schema[pendingKey]
    if (typeof name === 'string') names.add(name)
  })
  return names
}
function walkMedia(contract: unknown, visit: (schema: Obj) => void) {
  if (!isPlainObject(contract)) return
  const bodies = [
    contract.requestBody,
    ...(isPlainObject(contract.responses) ? Object.values(contract.responses) : []),
  ]
  for (const body of bodies) {
    if (!isPlainObject(body) || !isPlainObject(body.content)) continue
    const media = body.content['application/json']
    if (!isPlainObject(media)) continue
    let schema = media.schema
    while (isPlainObject(schema)) {
      visit(schema)
      schema = schema.items
    }
  }
}
export function prepareImport(
  rows: Candidate[],
  selected: Set<string>,
  objects: OnlineObjectVM[],
  mode: 'full' | 'api' | 'skip',
  link = true,
) {
  const existing = new Set(objects.filter((o) => o.kind === 'schema').map((o) => o.name))
  const full = selectPlan(rows, selected, existing)
  const reasons = new Map<string, string[]>()
  if (full.missing.size)
    for (const key of full.included) {
      const missing = selectPlan(rows, new Set([key]), existing).missing
      if (missing.size) reasons.set(key, [...missing])
    }
  const plan =
    mode === 'full'
      ? full
      : mode === 'skip'
        ? selectPlan(rows, new Set([...selected].filter((k) => !reasons.has(k))), existing)
        : selectPlan(
            rows.filter((r) => r.key.startsWith('operation ')),
            new Set([...selected].filter((k) => k.startsWith('operation '))),
            existing,
          )
  const changes = [...plan.changes]
  const available = new Set<string>()
  for (const item of changes)
    if (item.object?.kind === 'schema') available.add(String(item.object.name))
  // Re-selecting an identical DTO can finish a previously deferred link without rewriting the model.
  if (mode !== 'api') {
    for (const row of rows) {
      if (row.key.startsWith('schema ') && row.before && !row.change && !row.conflicts.length)
        available.add(row.key.slice('schema '.length))
    }
  }
  const links: string[] = []
  const previews = new Map<string, Obj>()
  for (const row of rows) {
    if (
      !row.key.startsWith('operation ') ||
      !row.change ||
      !plan.included.has(row.key) ||
      mode !== 'api'
    )
      continue
    const contract: Obj = JSON.parse(JSON.stringify(row.after))
    walkMedia(contract, (schema) => {
      const ref = schema.$ref
      if (typeof ref !== 'string' || !ref.startsWith('#/components/schemas/')) return
      const name = ref.slice('#/components/schemas/'.length)
      if (existing.has(name) || (row.before && dependencies(row.before).has(name))) return
      delete schema.$ref
      schema[pendingKey] = name
    })
    previews.set(row.key, contract)
    changes[changes.indexOf(row.change)] = {
      ...row.change,
      object: { ...row.change.object, contract },
    }
  }
  if (available.size)
    for (const old of objects) {
      if (old.kind !== 'operation' || !pendingNames(old.raw.contract).size) continue
      const i = changes.findIndex((c) => c.object?.id === old.id)
      const source = changes[i]?.object ?? old.raw
      const contract = JSON.parse(JSON.stringify(source.contract))
      const matched = new Set<string>()
      walkMedia(contract, (schema) => {
        const name = schema[pendingKey]
        if (
          typeof name !== 'string' ||
          !available.has(name) ||
          Object.keys(schema).some(
            (k) => ![pendingKey, '$ref', 'description', 'example'].includes(k),
          )
        )
          return
        const ref = '#/components/schemas/' + name
        if (schema.$ref && schema.$ref !== ref) return
        delete schema[pendingKey]
        schema.$ref = ref
        matched.add(name)
      })
      if (!matched.size) continue
      links.push(old.method + ' ' + old.path + ' → ' + [...matched].join('、'))
      if (link) {
        previews.set('operation ' + old.method + ' ' + old.path, contract)
        changes[i < 0 ? changes.length : i] = {
          op: 'upsert',
          object: { ...source, contract },
          ifDigest: old.digest,
        }
      }
    }
  return { included: plan.included, missing: full.missing, reasons, changes, links, previews }
}
