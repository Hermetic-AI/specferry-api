export const sameJson = (a: unknown, b: unknown): boolean => JSON.stringify(a) === JSON.stringify(b)

/**
 * 按稳定 id 三路合并（F-04 多标签防护）：
 * 双方对不同条目的改动同时保留；同一条目双方都改/删记为冲突，采用外部（另一标签）版本，
 * 由调用方提示用户。基线缺失时视为空集（首次写入即被另一标签抢先的场景）。
 */
export function mergeById<T extends { id?: string }>(
  base: T[],
  local: T[],
  external: T[],
  equal: (a: T | undefined, b: T | undefined) => boolean = sameJson,
): { merged: T[]; conflicts: T[] } {
  const baseMap = new Map(base.map((x) => [x.id, x]))
  const localMap = new Map(local.map((x) => [x.id, x]))
  const extMap = new Map(external.map((x) => [x.id, x]))
  const localChanged = new Set<string | undefined>()
  const localRemoved = new Set<string | undefined>()
  const extChanged = new Set<string | undefined>()
  const extRemoved = new Set<string | undefined>()
  for (const [id, x] of localMap) {
    const b = baseMap.get(id)
    if (!b || !equal(b, x)) localChanged.add(id)
  }
  for (const id of baseMap.keys()) if (!localMap.has(id)) localRemoved.add(id)
  for (const [id, x] of extMap) {
    const b = baseMap.get(id)
    if (!b || !equal(b, x)) extChanged.add(id)
  }
  for (const id of baseMap.keys()) if (!extMap.has(id)) extRemoved.add(id)

  const conflicts: T[] = []
  const conflictIds = new Set<string | undefined>()
  for (const id of [...localChanged, ...localRemoved]) {
    if ((extChanged.has(id) || extRemoved.has(id)) && !equal(localMap.get(id), extMap.get(id))) {
      conflictIds.add(id)
      const it = extMap.get(id) ?? localMap.get(id) ?? baseMap.get(id)
      if (it) conflicts.push(it)
    }
  }
  const merged: T[] = external.map((x) => {
    if (conflictIds.has(x.id)) return x
    return localChanged.has(x.id) ? (localMap.get(x.id) ?? x) : x
  })
  for (const id of localChanged) {
    if (!conflictIds.has(id) && !extMap.has(id)) {
      const it = localMap.get(id)
      if (it) merged.push(it)
    }
  }
  for (const id of localRemoved) {
    if (conflictIds.has(id)) continue
    if (!extChanged.has(id) && !extRemoved.has(id)) {
      const idx = merged.findIndex((x) => x.id === id)
      if (idx >= 0) merged.splice(idx, 1)
    }
  }
  return { merged, conflicts }
}
