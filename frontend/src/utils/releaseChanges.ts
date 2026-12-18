import type { SnapshotResponse } from '@/api/types'
function objects(snapshot: SnapshotResponse | null) {
  return new Map(
    (snapshot?.objects ?? []).map(({ object, digest }) => {
      const id = String(object.id)
      const contract = object.contract as { method?: string; path?: string } | undefined
      const name = contract?.path
        ? [contract.method, contract.path].join(' ')
        : String(object.summary || object.name || object.path || object.kind || '对象')
      return [id, { digest, title: name + ' · ' + id }]
    }),
  )
}

export function releaseChanges(published: SnapshotResponse | null, current: SnapshotResponse) {
  const before = objects(published)
  const after = objects(current)
  const changes: string[] = []
  for (const [id, entry] of after) {
    if (!before.has(id)) changes.push('新增 · ' + entry.title)
    else if (before.get(id)?.digest !== entry.digest) changes.push('修改 · ' + entry.title)
  }
  for (const [id, entry] of before) if (!after.has(id)) changes.push('删除 · ' + entry.title)
  return changes
}
