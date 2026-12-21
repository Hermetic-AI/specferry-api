import { httpMethods } from '@/mocks/apis'

export interface OpenApiConflict {
  method: string
  path: string
  candidates: { id: string; name: string }[]
}

interface Candidate<T> {
  method: string
  path: string
  name: string
  id?: string
  operationId?: string
  item: T
}

/** 所有导出入口按实际写入的路径和方法分组，只接受每组一个明确的对象 ID。 */
export function selectOpenApiOperations<T>(
  items: Candidate<T>[],
  keep: string[] | Record<string, string>,
) {
  const groups = new Map<string, Candidate<T>[]>()
  const selected: T[] = []
  const conflicts: OpenApiConflict[] = []
  const skipped: string[] = []
  const errors: string[] = []
  const operations = new Set<string>()
  const ids = Object.values(keep)
  const choices = new Set(ids)
  if (choices.size !== ids.length) errors.push('不能重复选择同一个对象')
  for (const item of items) {
    if (!httpMethods.some((method) => method === item.method)) {
      skipped.push(`${item.method} · ${item.name}（${item.id ?? ''}）不支持 OpenAPI`)
      continue
    }
    const key = item.method + ' ' + item.path
    if (!groups.has(key)) groups.set(key, [])
    groups.get(key)!.push(item)
  }
  for (const [key, group] of groups) {
    let winner = group[0]!
    if (group.length > 1) {
      const candidates = group.map(({ id, name }) => ({ id: id ?? '', name }))
      conflicts.push({ method: winner.method, path: winner.path, candidates })
      const matches = group.filter(
        ({ id }) => id && choices.has(id) && (Array.isArray(keep) || id === keep[key]),
      )
      if (matches.length !== 1) {
        errors.push(`${key} 有 ${group.length} 个接口冲突，请选择一个要保留的对象`)
        continue
      }
      winner = matches[0]!
      choices.delete(winner.id!)
      for (const item of group) {
        if (item !== winner) skipped.push(`${key} · ${item.name}（${item.id}）未选中`)
      }
    }
    if (winner.operationId) {
      if (operations.has(winner.operationId))
        errors.push(`${key} 的 operationId 重复，请修改后重试`)
      operations.add(winner.operationId)
    }
    selected.push(winner.item)
  }
  if (choices.size) errors.push('所选对象不属于当前冲突项，请重新检查')
  return { conflicts, selected, skipped, errors, blocked: !!errors.length }
}
