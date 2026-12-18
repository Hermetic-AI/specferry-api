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
