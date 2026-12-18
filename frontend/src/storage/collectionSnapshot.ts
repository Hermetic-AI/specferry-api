import type { CollectionSnapshot, HistoryRow } from '@/stores/apis'
import { mergeById, sameJson } from './merge'

type Items = CollectionSnapshot['items']
export type Workbench = CollectionSnapshot & { historyCleared?: boolean }

/** closed 保存分组号，只有标签、收藏和历史使用接口下标。 */
export function reindex(source: Workbench, items: Items): Workbench {
  const positions = new Map(items.map((x, i) => [x.id, i]))
  const index = (i: number) => positions.get(source.items[i]?.id) ?? -1
  const indices = (list: number[]) => list.map(index).filter((i) => i >= 0)
  const opened = indices(source.opened)
  const selected = index(source.current)
  const current = selected >= 0 ? selected : (opened[0] ?? 0)
  if (items.length && !opened.includes(current)) opened.push(current)
  const scratch = new Set(source.items.filter((x) => x.scratch).map((x) => x.id))
  const history: HistoryRow[] = []
  for (const row of source.history) {
    const id = row[4]?.apiId || source.items[row[0]]?.id
    const next = id ? positions.get(id) : undefined
    if (next === undefined && id && scratch.has(id)) continue
    const copy: HistoryRow = [...row]
    copy[0] = next ?? -1
    history.push(copy)
  }
  return { ...source, items, current, opened, stars: indices(source.stars), history }
}

export function sharedSnapshot(source: Workbench, saveId?: string): Workbench {
  const items = source.items
    .filter((x) => !x.scratch || x.id === saveId)
    .map((x) =>
      saveId && x.id === saveId
        ? { ...x, dirty: false, ...(x.scratch ? { scratch: false } : {}) }
        : x,
    )
  return reindex(source, items)
}

export function mergeSnapshots(base: Workbench, local: Workbench, external: Workbench) {
  // dirty 只描述保存状态。两边内容相同或一边只点了保存，都不应要求用户取舍。
  const content = (item?: Items[number]) => item && { ...item, dirty: undefined }
  const { merged: items, conflicts } = mergeById(base.items, local.items, external.items, (a, b) =>
    sameJson(content(a), content(b)),
  )
  const localById = new Map(local.items.map((item) => [item.id, item]))
  for (const [index, item] of items.entries()) {
    const own = localById.get(item.id)
    if (own?.dirty === false && item.dirty !== false && sameJson(content(own), content(item))) {
      items[index] = { ...item, dirty: false }
    }
  }
  const left = reindex(local, items)
  const right = reindex(external, items)
  const original = reindex(base, items)
  const merged = { ...left }
  for (const key of [
    'opened',
    'current',
    'closed',
    'stars',
    'history',
    'historyCleared',
    'collection',
  ] as const) {
    if (sameJson(left[key], original[key])) Object.assign(merged, { [key]: right[key] })
  }
  return { merged, conflicts }
}

// 只展示变动的字段名称，避免把认证信息、脚本或正文带进弹窗。
export function changedFields(base: Items[number] | undefined, next: Items[number] | undefined) {
  if (!next) return '删除接口'
  if (!base) return '新增接口'
  const labels: Record<string, string> = {
    name: '名称',
    m: '方法',
    url: '地址',
    params: '请求参数',
    headers: '请求头',
    body: '请求体',
    bodyFields: '表单字段',
    bodyType: '正文类型',
    auth: '认证方式',
    authConfig: '认证配置',
    token: '令牌',
    pre: '前置脚本',
    post: '后置脚本',
    assert: '断言',
    assertRules: '断言规则',
    description: '说明',
    examples: '示例',
    folder: '目录',
    g: '分组',
    config: '协议配置',
  }
  const keys = Object.keys({ ...base, ...next }) as (keyof Items[number])[]
  return (
    keys
      .filter((k) => k !== 'dirty' && !sameJson(base[k], next[k]))
      .map((k) => labels[k] ?? k)
      .join('、') || '保存状态'
  )
}
