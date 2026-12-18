/**
 * 迭代分支（Apifox「迭代分支管理」本地版）：
 * 集合级命名快照 = 接口集合（items + collection 配置，不含 scratch 临时标签）+ 数据模型。
 * 纯本地 localStorage（键 specferry.branches.v1）；切换分支 = 保存当前 → 恢复目标快照。
 * 写入走 design 权限位（与集合编辑一致）。
 */
import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import { loadLocal, mergeById, persistWatch, pickField } from '@/storage/persist'
import { useApis, type CollectionSnapshot } from '@/stores/apis'
import { useModels } from '@/stores/models'
import { type ModelSchema } from '@/mocks/models'
import type { ApiItem, CollectionConfig } from '@/mocks/apis'

/** 持久化键（persistWatch 统一加 specferry. 前缀 → specferry.branches.v1） */
const BRANCHES_KEY = 'branches.v1'

/** 单个分支快照：接口集合纯数据 + 模型列表（恢复时整体替换） */
export interface BranchEntry {
  id: string
  name: string
  createdAt: string
  apis: {
    items: ApiItem[]
    collection: CollectionConfig
    current: number
    opened: number[]
    closed: number[]
    stars: number[]
    history: CollectionSnapshot['history']
  }
  models: ModelSchema[]
}

/** 分支与当前集合的接口差异（按 id 或 方法+路径+名称 匹配） */
export interface BranchDiff {
  added: ApiItem[]
  removed: ApiItem[]
  changed: { name: string; method: string; url: string; fields: string[] }[]
}

/** 持久化形状（含当前激活分支，null = 未在分支上） */
interface BranchesPersisted {
  branches: BranchEntry[]
  active: string | null
}

function nowStampLocal(): string {
  const d = new Date()
  const p = (n: number): string => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
}

function normalizeEntry(raw: unknown): BranchEntry | null {
  if (!raw || typeof raw !== 'object') return null
  const o = raw as Record<string, unknown>
  if (typeof o.id !== 'string' || typeof o.name !== 'string') return null
  const apis = (o.apis ?? {}) as Record<string, unknown>
  if (!Array.isArray(apis.items)) return null
  return {
    id: o.id,
    name: o.name,
    createdAt: typeof o.createdAt === 'string' ? o.createdAt : '',
    apis: {
      items: apis.items as ApiItem[],
      collection: (apis.collection ?? {}) as CollectionConfig,
      current: typeof apis.current === 'number' ? apis.current : 0,
      opened: Array.isArray(apis.opened) ? (apis.opened as number[]) : [],
      closed: Array.isArray(apis.closed) ? (apis.closed as unknown[]) as number[] : [],
      stars: Array.isArray(apis.stars) ? (apis.stars as unknown[]) as number[] : [],
      history: Array.isArray(apis.history) ? (apis.history as CollectionSnapshot['history']) : [],
    },
    models: Array.isArray(o.models) ? (o.models as ModelSchema[]) : [],
  }
}

export const useBranches = defineStore('branches', () => {
  const session = useSession()
  const ui = useUi()
  const apis = useApis()
  const modelsStore = useModels()

  /* —— 状态（localStorage 恢复，损坏回退空） —— */
  const raw = loadLocal<unknown>(BRANCHES_KEY, () => ({ branches: [], active: null }))
  const restored =
    raw && typeof raw === 'object' && !Array.isArray(raw)
      ? (raw as BranchesPersisted)
      : { branches: [], active: null }
  const branches = ref<BranchEntry[]>(
    Array.isArray(restored.branches)
      ? restored.branches.map(normalizeEntry).filter((b): b is BranchEntry => !!b)
      : [],
  )
  const active = ref<string | null>(
    typeof restored.active === 'string' && branches.value.some((b) => b.id === restored.active)
      ? restored.active
      : null,
  )

  /* —— 持久化（防抖 watch；F-04 跨标签按分支 id 三路合并） —— */
  persistWatch(
    BRANCHES_KEY,
    [branches, active],
    () => ({
      branches: JSON.parse(JSON.stringify(branches.value)),
      active: active.value,
    }),
    {
      reconcile: ({ externalRaw, baseRaw, localValue }) => {
        try {
          const external = JSON.parse(externalRaw) as BranchesPersisted
          const local = localValue as BranchesPersisted
          const base = baseRaw ? (JSON.parse(baseRaw) as BranchesPersisted) : { branches: [], active: null }
          const { merged, conflicts } = mergeById(
            Array.isArray(base.branches) ? base.branches : [],
            Array.isArray(local.branches) ? local.branches : [],
            Array.isArray(external.branches) ? external.branches : [],
          )
          const activePick = pickField(base.active, local.active, external.active)
          const nextActive = merged.some((b) => b.id === activePick.value)
            ? (activePick.value as string)
            : null
          branches.value = merged
          active.value = nextActive
          if (conflicts.length) {
            ui.toast('迭代分支在另一标签页同时被修改，冲突分支已采用另一标签页版本')
          }
          return { value: { branches: merged, active: nextActive } }
        } catch {
          return { value: localValue }
        }
      },
    },
  )

  /* —— 权限 —— */
  function editable(): boolean {
    if (session.can('design')) return true
    ui.toast('当前角色无此权限 · ' + session.actingRole)
    return false
  }

  function newBranchId(): string {
    return `branch-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`
  }

  /** 活跃分支名（顶栏 / 树头展示用；null = 主干（未命名状态）） */
  const activeName = computed(() => {
    if (!active.value) return null
    return branches.value.find((b) => b.id === active.value)?.name ?? null
  })

  /** 抓取当前集合 + 模型的纯数据快照（exportSnapshot 已排除 scratch 临时标签） */
  function capture(name: string): BranchEntry {
    const snap = apis.exportSnapshot()
    return {
      id: newBranchId(),
      name: name.trim() || `分支 ${nowStampLocal()}`,
      createdAt: nowStampLocal(),
      apis: {
        items: JSON.parse(JSON.stringify(snap.items)) as ApiItem[],
        collection: JSON.parse(JSON.stringify(snap.collection)) as CollectionConfig,
        current: snap.current,
        opened: [...snap.opened],
        closed: [...snap.closed],
        stars: [...snap.stars],
        history: JSON.parse(JSON.stringify(snap.history)),
      },
      models: JSON.parse(JSON.stringify(modelsStore.models)) as ModelSchema[],
    }
  }

  /** 保存当前集合为命名分支（保存后该分支即为「当前所在分支」） */
  function create(name: string): BranchEntry | null {
    if (!editable()) return null
    const entry = capture(name)
    branches.value.push(entry)
    active.value = entry.id
    ui.toast(`已保存分支「${entry.name}」· ${entry.apis.items.length} 个接口`)
    return entry
  }

  /** 重命名分支 */
  function rename(id: string, name: string): void {
    if (!editable()) return
    const b = branches.value.find((x) => x.id === id)
    if (b && name.trim()) {
      b.name = name.trim()
      ui.toast('分支已重命名')
    }
  }

  /** 删除分支（删除的是快照本身，不影响当前集合） */
  function remove(id: string): void {
    if (!editable()) return
    const i = branches.value.findIndex((x) => x.id === id)
    if (i < 0) return
    const [gone] = branches.value.splice(i, 1)
    if (active.value === id) active.value = null
    ui.toast(`已删除分支「${gone?.name ?? ''}」`)
  }

  /** 用持久化集合配置覆盖响应式 collection（apis store 私有，这里走 restoreSnapshot） */

  /** 对比分支与当前集合的接口差异 */
  function diff(id: string): BranchDiff {
    const b = branches.value.find((x) => x.id === id)
    const cur = apis.exportSnapshot().items
    if (!b) return { added: [], removed: [], changed: [] }
    const keyOf = (x: ApiItem): string => x.id || `${x.m} ${x.url} ${x.name}`
    const branchMap = new Map<string, ApiItem>(b.apis.items.map((x) => [keyOf(x), x]))
    const curMap = new Map<string, ApiItem>(cur.map((x) => [keyOf(x), x]))
    const added = cur.filter((x) => !branchMap.has(keyOf(x)))
    const removed = b.apis.items.filter((x) => !curMap.has(keyOf(x)))
    const changed: BranchDiff['changed'] = []
    for (const [k, curItem] of curMap) {
      const old = branchMap.get(k)
      if (!old) continue
      const fields: string[] = []
      if (old.name !== curItem.name) fields.push('名称')
      if (old.m !== curItem.m) fields.push('方法')
      if (old.url !== curItem.url) fields.push('地址')
      if (JSON.stringify(old.params ?? []) !== JSON.stringify(curItem.params ?? []))
        fields.push('参数')
      if (JSON.stringify(old.headers ?? []) !== JSON.stringify(curItem.headers ?? []))
        fields.push('请求头')
      if ((old.body ?? '') !== (curItem.body ?? '')) fields.push('请求体')
      if (JSON.stringify(old.config ?? null) !== JSON.stringify(curItem.config ?? null))
        fields.push('协议配置')
      if (fields.length) changed.push({ name: curItem.name, method: curItem.m, url: curItem.url, fields })
    }
    return { added, removed, changed }
  }

  /**
   * 切换到分支（= 从快照恢复，整体替换当前集合与模型）。
   * saveCurrentAs 非空时先把当前状态存为同名分支（防丢工作）。
   */
  function checkout(id: string, saveCurrentAs: string | null): boolean {
    if (!editable()) return false
    const b = branches.value.find((x) => x.id === id)
    if (!b) return false
    if (saveCurrentAs) create(saveCurrentAs)
    apis.restoreSnapshot(b.apis as unknown as CollectionSnapshot)
    modelsStore.replaceModels(JSON.parse(JSON.stringify(b.models)) as ModelSchema[])
    active.value = id
    ui.toast(`已切换到分支「${b.name}」· ${b.apis.items.length} 个接口`)
    return true
  }

  return { branches, active, activeName, create, rename, remove, diff, checkout }
})
