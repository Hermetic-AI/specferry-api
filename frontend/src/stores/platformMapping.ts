/**
 * 本地接口 ID（req-*）↔ 在线对象 UUID v4 的独立映射（D6–D7 / W08）。
 *
 * - 按「服务端基址 / 账号 / 本地集合 / 项目 / 协作线」分别保存在独立键位（v2），
 *   不进入本地集合；账号切换、切线或恢复备份后不会自动复用他人/旧条目。
 * - 旧映射（缺少账号/集合字段，v1 键位或旧备份）加载时标记为 pending-claim（待认领），
 *   必须与当前在线快照校验对象类型、ID、摘要后才激活；不一致/远端已删进入待处理列表。
 * - 复制映射不再凭空生成在线 UUID（避免制造空映射），需指定当前快照中的目标对象。
 */
import { computed, ref, watch } from 'vue'
import { defineStore } from 'pinia'
import { getApiBase } from '@/api/http'
import type { SnapshotObject, SnapshotResponse } from '@/api/types'
import { usePlatform } from '@/stores/platform'
import { useScenarios } from '@/stores/scenarios'
import { useWorkspace } from '@/stores/workspace'
import { uuidV4 } from '@/utils/onlineEdit'

export const ID_MAPPING_VERSION = 2
const STORAGE_PREFIX = 'specferry.platform.mapping.v2.'
const LEGACY_STORAGE_PREFIX = 'specferry.platform.mapping.v1.'
const UUID_V4 = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/

export type MappingStatus = 'active' | 'pending-claim' | 'invalid' | 'missing'

export interface IdMapEntry {
  localId: string
  onlineId: string
  kind: string
  label: string
  updatedAt: string
  /** 认领/校验时的在线对象摘要 */
  digest: string
  status: MappingStatus
  reason: string
  verifiedAt: string
  userId: string
  collectionKey: string
}

export interface MappingScopeMeta {
  server: string
  userId: string
  collectionKey: string
  projectId: string
  lineId: string
}

export interface SnapshotIndexItem {
  id: string
  kind: string
  label: string
  digest: string
}

export interface VerifySummary {
  checked: boolean
  total: number
  active: number
  pending: number
  invalid: number
  missing: number
}

export interface AffectedScenarioRef {
  scenarioId: string
  scenarioName: string
  stepCount: number
}

let localSeq = 0
function newLocalReqId(): string {
  localSeq += 1
  return `req-${Date.now().toString(36)}-${localSeq.toString(36)}-${Math.random().toString(36).slice(2, 6)}`
}

function normalizeLocalId(localId: string): string {
  return typeof localId === 'string' ? localId.trim() : ''
}

/** 校验规范小写 UUID v4；非 v4 一律拒绝，不猜测或改写服务端 ID。 */
export function isUuidV4(value: string): boolean {
  return UUID_V4.test(value)
}

function str(v: unknown): string {
  return typeof v === 'string' ? v : ''
}

function asRecord(v: unknown): Record<string, unknown> | null {
  return v && typeof v === 'object' && !Array.isArray(v) ? (v as Record<string, unknown>) : null
}

function objectKind(obj: Record<string, unknown>): string {
  return str(obj['kind']) || 'unknown'
}

function objectLabel(obj: Record<string, unknown>): string {
  const kind = objectKind(obj)
  const manual = asRecord(obj['manual'])
  const contract = asRecord(obj['contract'])
  const name = str(obj['name'])
  const id = str(obj['id'])
  const method = str(contract?.['method'])
  const path = str(contract?.['path'])
  if (kind === 'operation') return str(manual?.['summary']) || [method, path].filter(Boolean).join(' ') || id
  if (kind === 'folder' || kind === 'schema') return name || id
  if (kind === 'settings') return str(obj['title']) || '文档设置'
  return str(manual?.['summary']) || name || str(obj['title']) || id
}

function localCollectionKey(): string {
  try {
    const ws = useWorkspace()
    if (ws.root) return `ws:${ws.root}`
  } catch {
    /* 非组件上下文或 store 未就绪时回退 */
  }
  return 'local:workbench.v1'
}

function scopeStorageKey(parts: MappingScopeMeta): string {
  const raw = [
    parts.server,
    parts.userId || '-',
    parts.collectionKey || '-',
    parts.projectId || '-',
    parts.lineId || '-',
  ]
    .map((p) => encodeURIComponent(p))
    .join('|')
  return `${STORAGE_PREFIX}${raw}`
}

function legacyScopeKey(server: string, projectId: string, lineId: string): string {
  const raw = [server, projectId || '-', lineId || '-'].map((p) => encodeURIComponent(p)).join('|')
  return `${LEGACY_STORAGE_PREFIX}${raw}`
}

interface NormalizeContext {
  legacy?: boolean
  userId: string
  collectionKey: string
}

function normalizeEntry(raw: unknown, ctx: NormalizeContext): IdMapEntry | null {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null
  const o = raw as Record<string, unknown>
  const localId = typeof o.localId === 'string' ? o.localId.trim() : ''
  const onlineId = typeof o.onlineId === 'string' ? o.onlineId.trim().toLowerCase() : ''
  if (!localId || !isUuidV4(onlineId)) return null
  const statusRaw = str(o.status)
  const status: MappingStatus =
    statusRaw === 'active' || statusRaw === 'pending-claim' || statusRaw === 'invalid' || statusRaw === 'missing'
      ? statusRaw
      : 'pending-claim'
  const entry: IdMapEntry = {
    localId,
    onlineId,
    kind: str(o.kind),
    label: str(o.label),
    updatedAt: str(o.updatedAt),
    digest: str(o.digest),
    status,
    reason: str(o.reason),
    verifiedAt: str(o.verifiedAt),
    userId: str(o.userId),
    collectionKey: str(o.collectionKey),
  }
  const missingScope = ctx.legacy || !entry.userId || !entry.collectionKey
  const foreignScope =
    !!entry.userId && entry.userId !== ctx.userId
      ? true
      : !!entry.collectionKey && entry.collectionKey !== ctx.collectionKey
  if (missingScope || foreignScope) {
    entry.status = 'pending-claim'
    entry.reason =
      missingScope
        ? '旧映射缺少账号或本地集合标识，需与在线快照校验后认领'
        : '映射属于其他账号或本地集合，需手动认领后才生效'
    entry.userId = ctx.userId
    entry.collectionKey = ctx.collectionKey
    entry.digest = ''
    entry.verifiedAt = ''
  }
  return entry
}

function parseEntryList(raw: string | null, ctx: NormalizeContext): { entries: IdMapEntry[]; version: number } {
  if (!raw) return { entries: [], version: 0 }
  try {
    const parsed = JSON.parse(raw) as unknown
    const container = asRecord(parsed)
    const list = container && Array.isArray(container['entries']) ? container['entries'] : parsed
    if (!Array.isArray(list)) return { entries: [], version: 0 }
    const seenLocal = new Set<string>()
    const seenOnline = new Set<string>()
    const out: IdMapEntry[] = []
    for (const item of list) {
      const entry = normalizeEntry(item, ctx)
      if (!entry) continue
      if (seenLocal.has(entry.localId) || seenOnline.has(entry.onlineId)) continue
      seenLocal.add(entry.localId)
      seenOnline.add(entry.onlineId)
      out.push(entry)
    }
    const version = container && typeof container['version'] === 'number' ? container['version'] : 1
    return { entries: out, version }
  } catch {
    return { entries: [], version: 0 }
  }
}

function snapshotEntries(input: SnapshotResponse | SnapshotObject[]): SnapshotIndexItem[] {
  const objects = Array.isArray(input) ? input : input.objects
  const out: SnapshotIndexItem[] = []
  for (const item of objects ?? []) {
    const obj = asRecord(item?.object)
    if (!obj) continue
    const id = str(obj['id']).toLowerCase()
    if (!id) continue
    out.push({
      id,
      kind: objectKind(obj),
      label: objectLabel(obj),
      digest: str(item.digest),
    })
  }
  return out
}

export const usePlatformMapping = defineStore('platformMapping', () => {
  const platform = usePlatform()
  const entries = ref<IdMapEntry[]>([])
  const loadedKey = ref('')
  const verifiedAt = ref('')
  const verifySummary = ref<VerifySummary>({
    checked: false,
    total: 0,
    active: 0,
    pending: 0,
    invalid: 0,
    missing: 0,
  })
  const snapshotInfo = ref<{ loaded: boolean; rev: number; rootHash: string; objectCount: number }>({
    loaded: false,
    rev: 0,
    rootHash: '',
    objectCount: 0,
  })

  let snapshotIndex: Map<string, SnapshotIndexItem> | null = null

  const scopeParts = computed<MappingScopeMeta>(() => ({
    server: getApiBase(),
    userId: platform.user?.userId ?? '',
    collectionKey: localCollectionKey(),
    projectId: platform.projectId,
    lineId: platform.lineId,
  }))
  const scopeKey = computed(() => scopeStorageKey(scopeParts.value))

  const activeEntries = computed(() => entries.value.filter((e) => e.status === 'active'))
  const pendingEntries = computed(() => entries.value.filter((e) => e.status !== 'active'))

  function persist(): boolean {
    const key = loadedKey.value || scopeKey.value
    const ctx = scopeParts.value
    try {
      localStorage.setItem(
        key,
        JSON.stringify({
          version: ID_MAPPING_VERSION,
          server: ctx.server,
          userId: ctx.userId,
          collectionKey: ctx.collectionKey,
          projectId: ctx.projectId,
          lineId: ctx.lineId,
          entries: entries.value,
        }),
      )
      return true
    } catch {
      return false
    }
  }

  function resetSnapshotIndex(): void {
    snapshotIndex = null
    verifiedAt.value = ''
    snapshotInfo.value = { loaded: false, rev: 0, rootHash: '', objectCount: 0 }
    verifySummary.value = { checked: false, total: entries.value.length, active: activeEntries.value.length, pending: pendingEntries.value.length, invalid: 0, missing: 0 }
  }

  function reload(): void {
    const key = scopeKey.value
    loadedKey.value = key
    const ctx = scopeParts.value
    resetSnapshotIndex()
    if (!platform.projectId || !platform.lineId || !platform.user?.userId) {
      entries.value = []
      return
    }
    let raw: string | null = null
    try {
      raw = localStorage.getItem(key)
    } catch {
      raw = null
    }
    const parsed = parseEntryList(raw, {
      userId: ctx.userId,
      collectionKey: ctx.collectionKey,
    })
    if (parsed.entries.length) {
      entries.value = parsed.entries
      return
    }
    // 兼容旧版映射（缺账号/集合字段）：迁移为待认领，不自动生效
    const legacyKey = legacyScopeKey(ctx.server, ctx.projectId, ctx.lineId)
    let legacyRaw: string | null = null
    try {
      legacyRaw = localStorage.getItem(legacyKey)
    } catch {
      legacyRaw = null
    }
    const legacy = parseEntryList(legacyRaw, {
      legacy: true,
      userId: ctx.userId,
      collectionKey: ctx.collectionKey,
    })
    if (legacy.entries.length) {
      entries.value = legacy.entries
      if (persist()) {
        try {
          localStorage.removeItem(legacyKey)
        } catch {
          /* ignore */
        }
      }
      return
    }
    entries.value = []
  }

  watch(scopeKey, reload, { immediate: true })

  function anyEntryLocal(localId: string): IdMapEntry | undefined {
    const id = normalizeLocalId(localId)
    if (!id) return undefined
    return entries.value.find((e) => e.localId === id)
  }

  function anyEntryOnline(onlineId: string): IdMapEntry | undefined {
    const id = typeof onlineId === 'string' ? onlineId.trim().toLowerCase() : ''
    if (!id) return undefined
    return entries.value.find((e) => e.onlineId === id)
  }

  /** 仅返回已生效（active）的映射，待认领/失效映射不会自动参与读写。 */
  function findLocal(localId: string): IdMapEntry | undefined {
    const entry = anyEntryLocal(localId)
    return entry?.status === 'active' ? entry : undefined
  }

  function findOnline(onlineId: string): IdMapEntry | undefined {
    const entry = anyEntryOnline(onlineId)
    return entry?.status === 'active' ? entry : undefined
  }

  function sameScope(entry: IdMapEntry): boolean {
    const ctx = scopeParts.value
    return entry.userId === ctx.userId && entry.collectionKey === ctx.collectionKey
  }

  /** 绑定一对本地 ID 与在线 UUID v4；任一冲突时替换旧绑定，保持一对一。 */
  function bind(
    localId: string,
    onlineId: string,
    meta: { kind?: string; label?: string; assumePending?: boolean } = {},
  ): IdMapEntry | null {
    const local = normalizeLocalId(localId)
    const online = typeof onlineId === 'string' ? onlineId.trim().toLowerCase() : ''
    if (!local || !isUuidV4(online)) return null
    const ctx = scopeParts.value
    const now = new Date().toISOString()
    const existing = anyEntryLocal(local)
    const snap = snapshotIndex?.get(online) ?? null
    entries.value = entries.value.filter((e) => e.localId !== local && e.onlineId !== online)
    const kind = meta.kind ?? snap?.kind ?? existing?.kind ?? ''
    const label = meta.label ?? snap?.label ?? existing?.label ?? ''
    let status: MappingStatus
    let reason = ''
    if (meta.assumePending) {
      status = 'pending-claim'
      reason = '新建映射尚未与在线快照校验'
    } else if (snap) {
      status = 'active'
    } else if (snapshotIndex) {
      status = 'missing'
      reason = '当前在线快照中未找到该对象 ID'
    } else {
      status = 'pending-claim'
      reason = '尚未与在线快照校验'
    }
    const entry: IdMapEntry = {
      localId: local,
      onlineId: online,
      kind,
      label,
      updatedAt: now,
      digest: snap?.digest ?? '',
      status,
      reason,
      verifiedAt: status === 'active' ? now : '',
      userId: ctx.userId,
      collectionKey: ctx.collectionKey,
    }
    entries.value = [...entries.value, entry]
    persist()
    return entry
  }

  /** 为本地 ID 获取或生成在线 UUID v4（新建映射，需在线快照校验后生效）。 */
  function ensureOnlineId(
    localId: string,
    meta: { kind?: string; label?: string } = {},
  ): IdMapEntry | null {
    const existing = anyEntryLocal(localId)
    if (existing) return existing
    return bind(localId, uuidV4(), { ...meta, assumePending: true })
  }

  function unbindLocal(localId: string): void {
    const id = normalizeLocalId(localId)
    if (!id) return
    const next = entries.value.filter((e) => e.localId !== id)
    if (next.length === entries.value.length) return
    entries.value = next
    persist()
  }

  function unbindOnline(onlineId: string): void {
    const id = onlineId.trim().toLowerCase()
    if (!id) return
    const next = entries.value.filter((e) => e.onlineId !== id)
    if (next.length === entries.value.length) return
    entries.value = next
    persist()
  }

  /** 移动 / 改名保留 ID：仅同步展示标签与种类，不改绑定。 */
  function updateMeta(onlineId: string, meta: { kind?: string; label?: string }): void {
    const entry = anyEntryOnline(onlineId)
    if (!entry) return
    const next = entries.value.map((e) =>
      e.onlineId === entry.onlineId
        ? {
            ...e,
            kind: meta.kind ?? e.kind,
            label: meta.label ?? e.label,
            updatedAt: new Date().toISOString(),
          }
        : e,
    )
    entries.value = next
    persist()
  }

  function summarize(): VerifySummary {
    const summary: VerifySummary = {
      checked: verifySummary.value.checked,
      total: entries.value.length,
      active: 0,
      pending: 0,
      invalid: 0,
      missing: 0,
    }
    for (const e of entries.value) {
      if (e.status === 'active') summary.active++
      else if (e.status === 'pending-claim') summary.pending++
      else if (e.status === 'invalid') summary.invalid++
      else if (e.status === 'missing') summary.missing++
    }
    return summary
  }

  /**
   * 与在线快照校验映射：对象类型、ID、摘要一致才激活；缺失/不一致进入待处理列表。
   * 可传入最新快照，或复用上次传入的快照索引。
   */
  function verifyAgainstSnapshot(input?: SnapshotResponse | SnapshotObject[]): VerifySummary {
    if (input) {
      const items = snapshotEntries(input)
      const map = new Map<string, SnapshotIndexItem>()
      for (const item of items) map.set(item.id, item)
      snapshotIndex = map
      snapshotInfo.value = {
        loaded: true,
        rev: Array.isArray(input) ? 0 : input.rev,
        rootHash: Array.isArray(input) ? '' : input.rootHash,
        objectCount: items.length,
      }
    }
    if (!snapshotIndex) {
      verifySummary.value = summarize()
      return verifySummary.value
    }
    const now = new Date().toISOString()
    let changed = false
    const index = snapshotIndex
    const next = entries.value.map((entry) => {
      const nextEntry: IdMapEntry = { ...entry }
      const found = index.get(entry.onlineId)
      if (!thisEntryScopeOk(entry)) {
        nextEntry.status = 'pending-claim'
        nextEntry.reason = '映射不属于当前账号或本地集合，需手动认领'
        nextEntry.digest = ''
        nextEntry.verifiedAt = ''
        changed = true
        return nextEntry
      }
      if (!found) {
        if (nextEntry.status !== 'missing' || !nextEntry.reason) {
          nextEntry.status = 'missing'
          nextEntry.reason = '当前在线快照中未找到该对象（可能已删除）'
          changed = true
        }
        if (nextEntry.digest) {
          nextEntry.digest = ''
          changed = true
        }
        return nextEntry
      }
      if (nextEntry.kind && nextEntry.kind !== found.kind) {
        const reason = `类型不一致：映射记录为 ${nextEntry.kind}，快照对象为 ${found.kind}`
        if (nextEntry.status !== 'invalid' || nextEntry.reason !== reason) {
          nextEntry.status = 'invalid'
          nextEntry.reason = reason
          changed = true
        }
        return nextEntry
      }
      if (nextEntry.digest && nextEntry.digest !== found.digest) {
        const reason = '对象摘要与认领时不一致（内容可能已被修改），请重新确认'
        if (nextEntry.status !== 'invalid' || nextEntry.reason !== reason) {
          nextEntry.status = 'invalid'
          nextEntry.reason = reason
          changed = true
        }
        return nextEntry
      }
      // 校验通过：待认领/失效/缺失且内容一致时激活并记录当前摘要
      if (
        nextEntry.status !== 'active' ||
        !nextEntry.digest ||
        (!nextEntry.kind && !!found.kind) ||
        (!nextEntry.label && !!found.label)
      ) {
        nextEntry.status = 'active'
        nextEntry.reason = ''
        nextEntry.digest = found.digest
        nextEntry.verifiedAt = now
        if (!nextEntry.kind) nextEntry.kind = found.kind
        if (!nextEntry.label) nextEntry.label = found.label
        changed = true
      }
      return nextEntry
    })
    if (changed) {
      entries.value = next
      persist()
    }
    verifiedAt.value = now
    verifySummary.value = { ...summarize(), checked: true }
    return verifySummary.value
  }

  function thisEntryScopeOk(entry: IdMapEntry): boolean {
    const ctx = scopeParts.value
    if (!entry.userId || !entry.collectionKey) return false
    if (entry.userId !== ctx.userId || entry.collectionKey !== ctx.collectionKey) return false
    return sameScope(entry)
  }

  /** 手动认领/重新选择在线对象：需已加载当前在线快照；对象不存在时标为 missing。 */
  function claimMapping(localId: string, onlineId?: string): IdMapEntry | null {
    const entry = anyEntryLocal(localId)
    if (!entry || !snapshotIndex) return null
    const now = new Date().toISOString()
    const targetId = (onlineId?.trim().toLowerCase() || entry.onlineId).trim()
    if (!isUuidV4(targetId)) return null
    const found = snapshotIndex.get(targetId)
    const nextEntry: IdMapEntry = {
      ...entry,
      onlineId: targetId,
      userId: scopeParts.value.userId,
      collectionKey: scopeParts.value.collectionKey,
    }
    if (!found) {
      nextEntry.status = 'missing'
      nextEntry.reason = '当前在线快照中未找到该对象（可能已删除）'
      nextEntry.digest = ''
      nextEntry.verifiedAt = ''
    } else {
      nextEntry.status = 'active'
      nextEntry.reason = ''
      nextEntry.kind = found.kind
      nextEntry.label = found.label || nextEntry.label
      nextEntry.digest = found.digest
      nextEntry.verifiedAt = now
    }
    // 保持一对一：移除与新目标在线 ID 冲突的其他条目
    entries.value = entries.value
      .filter((e) => e.localId === entry.localId || e.onlineId !== targetId)
      .map((e) => (e.localId === entry.localId ? nextEntry : e))
    persist()
    verifySummary.value = { ...summarize(), checked: verifySummary.value.checked }
    return nextEntry
  }

  /** 受影响的本地场景引用（scenarios.steps[].apiId 引用 localId 或 onlineId）。 */
  function affectedScenarios(localId: string, onlineId = ''): AffectedScenarioRef[] {
    try {
      const scenarios = useScenarios()
      const ids = new Set<string>()
      const local = normalizeLocalId(localId)
      if (local) ids.add(local)
      if (onlineId) ids.add(onlineId.trim().toLowerCase())
      if (!ids.size) return []
      const out: AffectedScenarioRef[] = []
      for (const sc of scenarios.scenarios) {
        const stepCount = sc.steps.filter((st) => ids.has(st.apiId) || ids.has(st.apiId.trim().toLowerCase())).length
        if (stepCount > 0) out.push({ scenarioId: sc.id, scenarioName: sc.name, stepCount })
      }
      return out
    } catch {
      return []
    }
  }

  /** 重写本地场景步骤中对旧本地 ID 的引用（复制生成新 ID 时显式调用）。 */
  function rewriteScenarioRefs(oldLocalId: string, newLocalId: string): number {
    const from = normalizeLocalId(oldLocalId)
    const to = normalizeLocalId(newLocalId)
    if (!from || !to || from === to) return 0
    let changed = 0
    try {
      const scenarios = useScenarios()
      for (const sc of scenarios.scenarios) {
        for (const step of sc.steps) {
          if (step.apiId === from) {
            step.apiId = to
            changed++
          }
        }
      }
    } catch {
      return 0
    }
    return changed
  }

  /**
   * 复制映射：必须显式指定当前在线快照中已存在的目标对象（targetOnlineId），
   * 不再凭空生成在线 UUID（避免制造空映射）；不存在的目标直接返回 null。
   */
  function copyAsNew(
    source: { localId?: string; onlineId?: string },
    opts: {
      newLocalId?: string
      label?: string
      rewriteScenarioRefs?: boolean
      targetOnlineId?: string
    } = {},
  ): { entry: IdMapEntry; rewrittenScenarios: number } | null {
    const src =
      (source.localId ? anyEntryLocal(source.localId) : undefined) ??
      (source.onlineId ? anyEntryOnline(source.onlineId) : undefined)
    if (!src) return null
    const targetId = (opts.targetOnlineId ?? '').trim().toLowerCase()
    if (!targetId || !isUuidV4(targetId)) return null
    const found = snapshotIndex?.get(targetId)
    if (!found) return null
    const newLocal = normalizeLocalId(opts.newLocalId ?? '') || newLocalReqId()
    if (newLocal === src.localId) return null
    const entry = bind(newLocal, targetId, {
      kind: found.kind,
      label: opts.label ?? found.label ?? src.label,
    })
    if (!entry || entry.status !== 'active') return null
    const rewrittenScenarios = opts.rewriteScenarioRefs
      ? rewriteScenarioRefs(src.localId, entry.localId)
      : 0
    return { entry, rewrittenScenarios }
  }

  return {
    entries,
    activeEntries,
    pendingEntries,
    scopeKey,
    scopeParts,
    snapshotInfo,
    verifiedAt,
    verifySummary,
    total: computed(() => entries.value.length),
    activeTotal: computed(() => activeEntries.value.length),
    pendingTotal: computed(() => pendingEntries.value.length),
    findLocal,
    findOnline,
    anyEntryLocal,
    anyEntryOnline,
    reload,
    bind,
    ensureOnlineId,
    unbindLocal,
    unbindOnline,
    updateMeta,
    verifyAgainstSnapshot,
    claimMapping,
    affectedScenarios,
    rewriteScenarioRefs,
    copyAsNew,
  }
})
