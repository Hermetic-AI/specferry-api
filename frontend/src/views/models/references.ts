import type { OnlineObjectVM } from '@/stores/dataSource'
import type { ChangeItem } from '@/api/types'

const prefix = '#/components/schemas/'
export function visitRefs(
  value: unknown,
  visit: (name: string, replace: (next: string) => void) => void,
) {
  if (!value || typeof value !== 'object') return
  const obj = value as Record<string, unknown>
  const ref = obj.$ref
  if (typeof ref === 'string' && ref.startsWith(prefix)) {
    const name = ref.slice(prefix.length).split('/')[0]!
    visit(name, (next) => {
      obj.$ref = prefix + next + ref.slice(prefix.length + name.length)
    })
  }
  for (const child of Object.values(obj)) visitRefs(child, visit)
}
export function dependencies(value: unknown) {
  const names = new Set<string>()
  visitRefs(value, (name) => names.add(name))
  return names
}
export function modelChanges(
  objects: OnlineObjectVM[],
  model: OnlineObjectVM,
  next?: string,
): ChangeItem[] {
  if (next !== undefined && (!/^[\w.-]+$/.test(next) || next === model.name))
    throw Error('请填写不同的有效模型名称')
  if (
    objects.some(
      (x) => x.kind === 'schema' && x.id !== model.id && (x.name === next || x.name === model.name),
    )
  )
    throw Error('模型名称重复，无法确定引用')
  const changes: ChangeItem[] = []
  for (const o of objects) {
    if (o.kind !== 'operation' && o.kind !== 'schema') continue
    const own = o.id === model.id
    if (own && !next) {
      changes.push({ op: 'delete', id: o.id, ifDigest: o.digest })
      continue
    }
    const key = o.kind === 'schema' ? 'schema' : 'contract'
    if (!own && !dependencies(o.raw[key]).has(model.name)) continue
    if (!next) throw Error('仍被 ' + o.name + ' 引用，请先解除引用')
    const object = JSON.parse(JSON.stringify(o.raw))
    if (own) object.name = next
    visitRefs(object[key], (name, replace) => {
      if (name === model.name) replace(next)
    })
    changes.push({ op: 'upsert', object, ifDigest: o.digest })
  }
  return changes
}
