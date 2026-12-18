/**
 * 统一数据源上下文（F04 / W10）：
 * - 明确区分「本地集合 / 在线项目 / 桌面工作区」三种数据源，壳层、标题、目录树、
 *   文档、模型与导入导出共用同一上下文。
 * - 在线模式读取协作线快照并映射为统一 ViewModel（只读，不隐式覆盖本地集合）；
 *   切换项目 / 协作线 / 账号时递增代次并丢弃迟到响应，主树不残留旧数据。
 * - 映射只用于自动匹配与状态展示：返回 仅本地 / 已绑定 / 线上有更新 / 待确认，
 *   并可一键打开在线差异面板。
 */
import { effectScope, computed, ref, watch, type Ref } from 'vue'
import { isApiError } from '@/api/http'
import { platformApi } from '@/api/platform'
import type { SnapshotObject, SnapshotResponse } from '@/api/types'
import { platformErrorInfo, usePlatform } from '@/stores/platform'
import { usePlatformMapping } from '@/stores/platformMapping'
import { useWorkspace } from '@/stores/workspace'
import { desktopApi } from '@/desktop'

export type DataSourceMode = 'local' | 'online' | 'workspace'

export interface OnlineObjectVM {
  /** 在线对象稳定 ID（UUID） */
  id: string
  kind: string
  /** 展示标题（summary / name / title / 方法+路径 / id） */
  name: string
  summary: string
  method: string
  path: string
  folder: string
  schemaType: string
  tags: string[]
  rev: number
  digest: string
  /** 原始扁平 IR 对象（只读） */
  raw: Record<string, unknown>
}

export type OnlineBindingState = 'local-only' | 'unbound' | 'bound' | 'remote-updated' | 'pending'

export interface OnlineStatusVM {
  state: OnlineBindingState
  label: string
  onlineId?: string
  rev?: number
  reason?: string
}

function str(v: unknown): string {
  return typeof v === 'string' ? v : ''
}

function asRecord(v: unknown): Record<string, unknown> | null {
  return v && typeof v === 'object' && !Array.isArray(v) ? (v as Record<string, unknown>) : null
}

/** 把服务端快照对象映射为统一 ViewModel（与 SnapshotPanel / 在线编辑同一数据口径）。 */
export function mapSnapshotObject(
  item: SnapshotObject,
  index: number,
  rev: number,
): OnlineObjectVM {
  const raw = asRecord(item?.object) ?? {}
  const id = str(raw['id']) || `#${index}`
  const kind = str(raw['kind']) || 'unknown'
  const manual = asRecord(raw['manual'])
  const contract = asRecord(raw['contract'])
  const schema = asRecord(raw['schema'])
  const method = str(contract?.['method']).toUpperCase()
  const path = str(contract?.['path'])
  const name = str(raw['name'])
  const title = str(raw['title'])
  const summary = str(manual?.['summary'])
  let display = ''
  if (kind === 'operation') display = summary || [method, path].filter(Boolean).join(' ') || id
  else if (kind === 'folder' || kind === 'schema') display = name || id
  else if (kind === 'settings') display = title || '文档设置'
  else display = summary || name || title || id
  const tagRaw = raw['tags']
  const tags = Array.isArray(tagRaw) ? tagRaw.filter((t): t is string => typeof t === 'string') : []
  const folder =
    str(raw['folder']) ||
    str(contract?.['folder']) ||
    (Array.isArray(raw['folderPath']) ? raw['folderPath'].filter((x): x is string => typeof x === 'string').join('/') : '')
  return {
    id,
    kind,
    name: display || id,
    summary,
    method,
    path,
    folder,
    schemaType: kind === 'schema' ? str(schema?.['type']) || 'schema' : '',
    tags,
    rev,
    digest: str(item?.digest),
    raw,
  }
}

function createDataSource() {
  const platform = usePlatform()
  const mapping = usePlatformMapping()
  const workspace = useWorkspace()

  // 只有未登录的桌面端使用本机数据。工作区是本地集合的存储位置。
  const mode = computed<DataSourceMode>(() => {
    if (!desktopApi() || platform.isOnline) return 'online'
    return workspace.root ? 'workspace' : 'local'
  })
  const onlineLoading = ref(false)
  const onlineError = ref('')
  const onlineSnapshot: Ref<SnapshotResponse | null> = ref(null)
  const onlineObjects: Ref<OnlineObjectVM[]> = ref([])
  const selectedModel = ref('')
  const onlineRev = ref(0)
  const onlineRootHash = ref('')
  const onlineLoadedAt = ref('')
  const onlineContextKey = ref('')
  /** 绑定后线上对象摘要发生变化的对象 ID 集合（用于「线上有更新」提示） */
  const remoteUpdatedIds = ref<Set<string>>(new Set())

  let token = 0
  let controller: AbortController | null = null

  const workspaceAvailable = computed(() => !!workspace.root)
  const onlineAvailable = computed(() => platform.isOnline)

  const modeLabel = computed(() => {
    if (mode.value === 'online') return '在线项目'
    if (mode.value === 'workspace') return '桌面工作区'
    return '本地集合'
  })

  /** 当前上下文说明（标题 / 壳层展示） */
  const contextLabel = computed(() => {
    if (mode.value === 'online') {
      const p = platform.currentProject
      const l = platform.currentLine
      if (!platform.isOnline) return '在线模式（未登录）'
      if (!p) return '在线项目（未选择项目）'
      return `${p.displayName || p.slug || p.projectId}${l ? ' / ' + l.name + ' · rev ' + l.rev : ''}`
    }
    if (mode.value === 'workspace') {
      return workspace.name || workspace.root || '桌面工作区'
    }
    return '本地集合'
  })

  const currentOnlineKey = (): string => {
    if (!platform.isOnline) return ''
    return [
      platform.user?.userId ?? '',
      platform.projectId || '-',
      platform.lineId || '-',
      platform.can('contract.read') ? 'r' : 'n',
    ].join('|')
  }

  function resetOnline(message = ''): void {
    token++
    controller?.abort()
    controller = null
    onlineLoading.value = false
    onlineError.value = message
    onlineSnapshot.value = null
    onlineObjects.value = []
    onlineRev.value = 0
    onlineRootHash.value = ''
    onlineLoadedAt.value = ''
    onlineContextKey.value = ''
    selectedModel.value = ''
    remoteUpdatedIds.value = new Set()
  }

  function applySnapshot(res: SnapshotResponse): void {
    const prevDigests = new Map<string, string>()
    for (const entry of mapping.entries) {
      if (entry.onlineId && entry.digest) prevDigests.set(entry.onlineId, entry.digest)
    }
    onlineSnapshot.value = res
    onlineRev.value = res.rev
    onlineRootHash.value = res.rootHash
    onlineObjects.value = res.objects.map((item, i) => mapSnapshotObject(item, i, res.rev))
    onlineLoadedAt.value = new Date().toISOString()
    onlineContextKey.value = currentOnlineKey()
    // 与在线快照校验映射（对象类型/ID/摘要）；失败不影响快照只读展示
    try {
      mapping.verifyAgainstSnapshot(res)
    } catch {
      /* mapping store 校验失败不阻塞展示 */
    }
    const updated = new Set<string>()
    for (const item of res.objects) {
      const id = str(asRecord(item.object)?.['id'])
      const prev = prevDigests.get(id)
      if (id && prev && item.digest && prev !== item.digest) updated.add(id)
    }
    remoteUpdatedIds.value = updated
  }

  async function refreshOnline(): Promise<void> {
    if (!platform.isOnline) {
      resetOnline('')
      return
    }
    if (!platform.projectId || !platform.lineId) {
      resetOnline('尚未选择项目或协作线，无法读取在线快照')
      return
    }
    if (!platform.can('contract.read')) {
      resetOnline('当前账号在当前项目缺少 contract.read 权限，无法读取在线快照')
      return
    }
    const capturedKey = currentOnlineKey()
    if (onlineContextKey.value && onlineContextKey.value !== capturedKey) resetOnline('')
    token += 1
    const myToken = token
    controller?.abort()
    const ctrl = new AbortController()
    controller = ctrl
    onlineLoading.value = true
    onlineError.value = ''
    try {
      const res = await platformApi.snapshot(
        platform.projectId,
        platform.lineId,
        undefined,
        ctrl.signal,
      )
      if (myToken !== token) return
      if (currentOnlineKey() !== capturedKey) return
      applySnapshot(res)
    } catch (err) {
      if (myToken !== token) return
      if (isApiError(err) && err.aborted) return
      onlineError.value = platformErrorInfo(err).message
      onlineSnapshot.value = null
      onlineObjects.value = []
      onlineRev.value = 0
      onlineRootHash.value = ''
    } finally {
      if (myToken === token) onlineLoading.value = false
    }
  }

  // 账号、项目、协作线或读取权限变化时，丢弃旧请求和快照。
  watch(currentOnlineKey, (key) => {
    if (!key) resetOnline()
    else void refreshOnline()
  }, { immediate: true })

  function findOnlineById(onlineId: string): OnlineObjectVM | undefined {
    const id = typeof onlineId === 'string' ? onlineId.trim().toLowerCase() : ''
    if (!id) return undefined
    return onlineObjects.value.find((o) => o.id.toLowerCase() === id)
  }

  function latestEntryForLocal(localId: string) {
    const id = typeof localId === 'string' ? localId.trim() : ''
    if (!id) return undefined
    return mapping.anyEntryLocal(id)
  }

  function onlineStatusOf(localId: string): OnlineStatusVM {
    if (!platform.isOnline) return { state: 'local-only', label: '仅本地' }
    const entry = latestEntryForLocal(localId)
    if (!entry) return { state: 'unbound', label: '仅本地（未绑定在线对象）' }
    const rev = onlineSnapshot.value?.rev
    if (entry.status === 'pending-claim') {
      return {
        state: 'pending',
        label: '待确认（映射待认领）',
        onlineId: entry.onlineId,
        rev,
        reason: entry.reason,
      }
    }
    if (entry.status !== 'active') {
      return {
        state: 'unbound',
        label: '仅本地（映射已失效）',
        onlineId: undefined,
        rev,
        reason: entry.reason || '在线映射无效或对象已删除',
      }
    }
    if (!onlineSnapshot.value) {
      return { state: 'bound', label: '已绑定', onlineId: entry.onlineId, rev }
    }
    const online = findOnlineById(entry.onlineId)
    if (!online) {
      return {
        state: 'pending',
        label: '待确认（线上对象缺失）',
        onlineId: entry.onlineId,
        rev,
        reason: '当前在线快照中未找到该对象，可能已删除',
      }
    }
    if (remoteUpdatedIds.value.has(entry.onlineId)) {
      return {
        state: 'remote-updated',
        label: '线上有更新',
        onlineId: entry.onlineId,
        rev,
        reason: '在线对象摘要与绑定/上次校验时不同',
      }
    }
    return { state: 'bound', label: '已绑定', onlineId: entry.onlineId, rev }
  }

  function onlineIdFor(localId: string): string | undefined {
    const entry = latestEntryForLocal(localId)
    if (!entry) return undefined
    if (entry.status === 'active' || entry.status === 'pending-claim') return entry.onlineId
    return undefined
  }

  /** 本地条目对应的在线对象只读 VM（在线模式右侧/详情展示用） */
  function onlineObjectFor(localId: string): OnlineObjectVM | null {
    const onlineId = onlineIdFor(localId)
    if (onlineId) {
      const found = findOnlineById(onlineId)
      if (found) return found
    }
    // 在线模式下本地 ID 可能直接等于在线对象 ID（导入后的统一引用）
    return findOnlineById(localId) ?? null
  }

  /** 打开在线差异面板：定位到设置页在线面板的指定对象；未绑定/无在线对象时抛出说明。 */
  function openOnlineDiff(localId: string, onlineId?: string): void {
    const target = (onlineId || onlineIdFor(localId || '') || '').trim()
    if (!target) throw new Error('该接口尚未绑定在线对象，请先选择目标在线对象')
    if (!platform.isOnline) throw new Error('请先登录在线服务并选择项目与协作线')
    void import('@/router').then(({ default: router }) => {
      void router.push({ path: '/settings', query: { panel: 'online', id: target } })
    })
  }

  /** 标记线上更新已查看（打开差异后由调用方/面板按需调用） */
  function clearRemoteUpdated(onlineId: string): void {
    if (!onlineId) return
    const next = new Set(remoteUpdatedIds.value)
    next.delete(onlineId.trim().toLowerCase())
    remoteUpdatedIds.value = next
  }

  const onlineSummary = computed(() => {
    const counts = new Map<string, number>()
    for (const obj of onlineObjects.value) counts.set(obj.kind, (counts.get(obj.kind) ?? 0) + 1)
    return {
      total: onlineObjects.value.length,
      byKind: Object.fromEntries(counts) as Record<string, number>,
    }
  })

  const isReadOnlyOnline = computed(() => mode.value === 'online')

  return {
    // 数据源模式
    mode,
    modeLabel,
    contextLabel,
    workspaceAvailable,
    onlineAvailable,
    isReadOnlyOnline,
    // 在线快照状态
    onlineLoading,
    onlineError,
    onlineSnapshot,
    onlineObjects,
    selectedModel,
    onlineRev,
    onlineRootHash,
    onlineLoadedAt,
    onlineContextKey,
    onlineSummary,
    refreshOnline,
    // 绑定状态 / 差异
    onlineStatusOf,
    onlineIdFor,
    onlineObjectFor,
    getOnlineObject: onlineObjectFor,
    findOnlineById,
    openOnlineDiff,
    clearRemoteUpdated,
    // 桌面工作区只读引用
    workspaceRoot: computed(() => workspace.root),
    workspaceName: computed(() => workspace.name),
    workspaceDirty: computed(() => workspace.dirty),
    workspaceCollections: computed(() => workspace.collections),
    workspaceActiveCollectionId: computed(() => workspace.activeCollectionId),
    workspaceReadOnlyPreview: computed(() => workspace.readOnlyPreview),
    isDesktop: computed(() => !!desktopApi()),
  }
}

export type DataSourceStore = ReturnType<typeof createDataSource>

// 同一应用共享快照及监听器，不复用其他 Pinia 实例的会话。
const instances = new WeakMap<ReturnType<typeof usePlatform>, DataSourceStore>()

export function useDataSource(): DataSourceStore {
  const platform = usePlatform()
  let source = instances.get(platform)
  if (!source) {
    source = effectScope(true).run(createDataSource)!
    instances.set(platform, source)
  }
  return source
}
