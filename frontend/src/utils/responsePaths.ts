import type { OnlineObjectVM } from '@/stores/dataSource'
import { asObject } from '@/utils/onlineEdit'

// Suggest paths from documented successful responses only. Never retain live response values.
export function responsePaths(objects: OnlineObjectVM[], id: string): string[] {
  const contract = asObject(
    objects.find((o) => o.kind === 'operation' && o.id === id)?.raw.contract,
  )
  const schemas = new Map(
    objects.filter((o) => o.kind === 'schema').map((o) => [o.name, o.raw.schema]),
  )
  const paths = new Set<string>()
  let remaining = 300
  function walk(raw: unknown, path: string, depth: number) {
    if (--remaining < 0 || depth > 12) return
    const def = asObject(raw)
    if (!def) return
    const ref = def.$ref
    if (typeof ref === 'string' && ref.startsWith('#/components/schemas/')) {
      walk(schemas.get(ref.slice('#/components/schemas/'.length)), path, depth + 1)
    } else if (def.items) walk(def.items, path + '[0]', depth + 1)
    else if (def.properties) {
      for (const [key, value] of Object.entries(asObject(def.properties) ?? {})) {
        const segment = /^[A-Za-z_]\w*$/.test(key) ? '.' + key : '[' + JSON.stringify(key) + ']'
        walk(value, path + segment, depth + 1)
      }
    } else if (def.type !== 'object' && def.type !== 'array') paths.add(path)
  }
  for (const [status, response] of Object.entries(asObject(contract?.responses) ?? {})) {
    if (!status.startsWith('2')) continue
    for (const [mime, media] of Object.entries(asObject(asObject(response)?.content) ?? {})) {
      if (mime.includes('json')) walk(asObject(media)?.schema, '$', 0)
    }
  }
  return [...paths]
}
