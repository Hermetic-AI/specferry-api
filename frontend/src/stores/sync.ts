/**
 * 桌面端 Git 双向同步真实链路 store。
 *
 * 链路：绑定管理 → 生成 plan → 还原基线 / 构建远端快照 → 本地三方合并（BASE/OURS/THEIRS）
 * → 冲突解决 → 校验合并结果根摘要 → 服务端 apply → 写入本地工作区（工作区 API 原子写 + 本机快照）
 * → 校验本地内容摘要 → git merge --ff-only → 校验 HEAD → ack。
 *
 * 恢复语义：
 * - 每步状态按「实例 / 用户 / 项目 / 协作线 / 绑定」隔离持久化到 localStorage，
 *   本地快照同时写入打开工作区的活动集合文件 `specferrySync.snapshots[scope]` 扩展字段；
 * - 断网发生在 apply 后 / ACK 前，重启后可「核对并继续」：先 GET /runs/{runId}，
 *   DB_APPLIED/ACKED 不重复 apply，仅补做本地写盘 / Git 快进 / ACK（ACK 幂等）；
 * - 绝不伪造提交号或 ACK；apply 响应根摘要与本地合并摘要不一致时停止并阻止 ACK；
 * - BASE_EXPIRED 引导重新 plan（保留本地快照/改动）；
 * - 放弃 run 仅终止未确认 run，不撤销服务端已落库版本与本机已写入内容。
 */
import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { getApiBase, isApiError } from '@/api/http'
import { platformApi } from '@/api/platform'
import {
  isBaseExpiredError,
  syncApi,
  type SyncAckRequest,
  type SyncApplyRequest,
  type SyncBinding,
  type SyncChangeItem,
  type SyncConflictItem,
  type SyncPlan,
  type SyncRun,
} from '@/api/sync'
import { desktopApi } from '@/desktop'
import {
  makeLocalError,
  platformErrorInfo,
  usePlatform,
  type PlatformErrorInfo,
} from '@/stores/platform'
import { useWorkspace } from '@/stores/workspace'
import {
  EMPTY_ROOT_DIGEST,
  applyPlanChanges,
  cloneJson,
  cloneObjectMap,
  diffToRemote,
  isFlatObject,
  isHexDigest,
  mergeObjectMaps,
  objectDigest,
  resolveMergeConflicts,
  rootDigest,
  shortDigest,
  toServerConflicts,
  type ChangeItem,
  type ConflictResolution,
  type ConflictResolutionDraft,
  type ConflictResolutionMap,
  type MergeConflict,
  type ObjectMap,
} from '@/utils/merge3'

/* ---------------- 桌面桥接（types 由并行 Agent 补充前用局部接口访问） ---------------- */

export interface DesktopGitResult {
  ok: boolean
  code: number
  stdout: string
  stderr: string
  error?: string
}

export interface DesktopSyncBridge {
  gitVersion(): Promise<{ ok: boolean; version?: string; error?: string }>
  git(
    args: string[],
    opts?: { cwd?: string; timeoutMs?: number },
  ): Promise<DesktopGitResult>
}

function desktopSyncBridge(): DesktopSyncBridge | null {
  const api = desktopApi() as unknown as { sync?: Partial<DesktopSyncBridge> } | null
  const sync = api?.sync
  if (!sync || typeof sync.git !== 'function' || typeof sync.gitVersion !== 'function') return null
  return sync as DesktopSyncBridge
}

/* ---------------- 类型 ---------------- */

export type SyncStep =
  | 'idle'
  | 'planning'
  | 'merge-conflict'
  | 'ready'
  | 'applying'
  | 'apply-unknown'
  | 'db-applied'
  | 'local-written'
  | 'git-done'
  | 'ack-unknown'
  | 'acked'
  | 'base-expired'
  | 'failed'

export interface PersistedRun {
  runId: string
  request: SyncApplyRequest
  serverResult?: { rev: number; rootHash: string; replay: boolean }
  remoteState?: string
  localWritten?: boolean
  gitDone?: boolean
  resultHead?: string
  ackRequest?: SyncAckRequest
}

interface BaseSnapshot {
  rev: number
  root: string
  head: string | null
  objects: ObjectMap
}

export interface PersistedSyncState {
  version: 1
  scope: {
    instance: string
    userId: string
    projectId: string
    lineId: string
    bindingId: string
  }
  step: SyncStep
  updatedAt: string
  plan: SyncPlan | null
  base: BaseSnapshot | null
  ours: ObjectMap | null
  theirs: ObjectMap | null
  preliminaryMerged: ObjectMap | null
  merged: ObjectMap | null
  conflicts: MergeConflict[]
  resolutions: ConflictResolutionMap
  changes: ChangeItem[] | null
  resultRoot: string | null
  run: PersistedRun | null
  baseExpired: boolean
  lastMessage: string
}

export interface WorkspaceSnapshotEntry {
  bindingId: string
  projectId: string
  lineId: string
  baseRev: number
  baseRoot: string
  baseHead: string | null
  updatedAt: string
  baseObjects: ObjectMap
  objects: ObjectMap
}

export interface GitProbe {
  available: boolean
  version: string
  head: string
  branch: string
  dirty: boolean
  statusText: string
  repoReady: boolean
  error: string
  loading: boolean
}

const STATE_PREFIX = 'specferry.sync.state.v1'
const PENDING_STEPS: ReadonlySet<SyncStep> = new Set([
  'applying',
  'apply-unknown',
  'db-applied',
  'local-written',
  'git-done',
  'ack-unknown',
  'failed',
])

function enc(v: string): string {
  return encodeURIComponent(v)
}

function isRecord(v: unknown): v is Record<string, unknown> {
  return !!v && typeof v === 'object' && !Array.isArray(v)
}

function makeUuid(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  const bytes = new Uint8Array(16)
  if (typeof crypto !== 'undefined' && typeof crypto.getRandomValues === 'function') {
    crypto.getRandomValues(bytes)
  } else {
    for (let i = 0; i < 16; i++) bytes[i] = Math.floor(Math.random() * 256)
  }
  bytes[6] = ((bytes[6] ?? 0) & 0x0f) | 0x40
  bytes[8] = ((bytes[8] ?? 0) & 0x3f) | 0x80
  const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}

/* ---------------- Store ---------------- */

export const useSync = defineStore('sync', () => {
  const platform = () => usePlatform()
  const workspace = () => useWorkspace()

  const initialized = ref(false)
  const initializedUserId = ref('')
  let loadedBindingKey = ''
  const projectId = ref('')
  const lineId = ref('')
  let epoch = 0

  const bindings = ref<SyncBinding[]>([])
  const bindingsLoading = ref(false)
  const bindingsError = ref<PlatformErrorInfo | null>(null)
  const selectedBindingId = ref('')

  const step = ref<SyncStep>('idle')
  const plan = ref<SyncPlan | null>(null)
  const base = ref<BaseSnapshot | null>(null)
  const ours = ref<ObjectMap | null>(null)
  const theirs = ref<ObjectMap | null>(null)
  const preliminaryMerged = ref<ObjectMap | null>(null)
  const merged = ref<ObjectMap | null>(null)
  const conflicts = ref<MergeConflict[]>([])
  const resolutions = ref<ConflictResolutionMap>({})
  const changes = ref<ChangeItem[] | null>(null)
  const resultRoot = ref<string | null>(null)
  const run = ref<PersistedRun | null>(null)
  const error = ref<PlatformErrorInfo | null>(null)
  const baseExpired = ref(false)
  const lastMessage = ref('')
  const storageError = ref('')
  const busy = ref(false)
  const gitInfo = ref<GitProbe>({
    available: false,
    version: '',
    head: '',
    branch: '',
    dirty: false,
    statusText: '',
    repoReady: false,
    error: '',
    loading: false,
  })

  const selectedBinding = computed<SyncBinding | null>(() => {
    const list = bindings.value
    const selected = list.find((b) => b.bindingId === selectedBindingId.value && !b.disabled)
    if (selected) return selected
    return list.find((b) => !b.disabled) ?? null
  })

  const enabledBindings = computed(() => bindings.value.filter((b) => !b.disabled))
  const disabledBindings = computed(() => bindings.value.filter((b) => b.disabled))

  const unresolvedConflicts = computed(() => conflicts.value.filter((c) => !resolutions.value[c.key]))
  const unresolvedCount = computed(() => unresolvedConflicts.value.length)
  const resolvedConflictCount = computed(() => conflicts.value.length - unresolvedCount.value)

  const localChangeCount = computed(() => {
    if (!ours.value || !base.value) return 0
    return diffToRemote(ours.value, base.value.objects).length
  })

  const changesToUpload = computed<SyncChangeItem[]>(() => {
    const list = changes.value ?? []
    return list.map((item) => {
      if (item.op === 'upsert') {
        return { op: 'upsert' as const, object: item.object, ...(item.ifDigest ? { ifDigest: item.ifDigest } : {}) }
      }
      return { op: 'delete' as const, id: item.id, ...(item.ifDigest ? { ifDigest: item.ifDigest } : {}) }
    })
  })

  const hasPendingRun = computed(() => !!run.value?.runId && PENDING_STEPS.has(step.value))

  const applyReady = computed(
    () =>
      step.value === 'ready' &&
      !bindingsLoading.value &&
      !!plan.value?.bindingId &&
      plan.value.bindingId === selectedBindingId.value &&
      plan.value.bindingId === selectedBinding.value?.bindingId &&
      !!merged.value &&
      !!resultRoot.value &&
      conflicts.value.length === 0,
  )

  /* ---------------- 作用域键 / 持久化 ---------------- */

  function scopeParts(binding: SyncBinding | null) {
    const p = platform()
    return {
      instance: getApiBase(),
      userId: p.user?.userId ?? 'anon',
      projectId: projectId.value,
      lineId: lineId.value,
      bindingId: binding?.bindingId ?? '',
    }
  }

  function stateStorageKey(binding: SyncBinding | null): string {
    const s = scopeParts(binding)
    return [STATE_PREFIX, enc(s.instance), enc(s.userId), enc(s.projectId), enc(s.lineId), enc(s.bindingId || 'none')].join('.')
  }

  function workspaceScopeId(binding: SyncBinding | null): string {
    if (!binding) return ''
    return `${projectId.value}|${lineId.value}|${binding.bindingId || `${binding.ref}|${binding.subdir}`}`
  }

  function readPersisted(binding: SyncBinding | null): PersistedSyncState | null {
    if (!binding) return null
    try {
      const raw = localStorage.getItem(stateStorageKey(binding))
      if (!raw) return null
      const parsed = JSON.parse(raw) as unknown
      if (!isRecord(parsed) || parsed.version !== 1) return null
      const scope = parsed.scope
      if (!isRecord(scope) || scope.bindingId !== (binding.bindingId ?? '')) return null
      // 旧版待确认记录只在已核对本地存储作用域后补齐绑定，服务端仍按运行记录复核。
      if (isRecord(parsed.run) && isRecord(parsed.run.request)) {
        parsed.run.request.bindingId ??= binding.bindingId
        if (parsed.run.request.bindingId !== binding.bindingId) return null
      }
      return parsed as unknown as PersistedSyncState
    } catch {
      return null
    }
  }

  function buildPersistedState(binding: SyncBinding | null): PersistedSyncState | null {
    if (!binding) return null
    return {
      version: 1,
      scope: scopeParts(binding),
      step: step.value,
      updatedAt: new Date().toISOString(),
      plan: plan.value ? cloneJson(plan.value) : null,
      base: base.value ? cloneJson(base.value) : null,
      ours: ours.value ? cloneJson(ours.value) : null,
      theirs: theirs.value ? cloneJson(theirs.value) : null,
      preliminaryMerged: preliminaryMerged.value ? cloneJson(preliminaryMerged.value) : null,
      merged: merged.value ? cloneJson(merged.value) : null,
      conflicts: cloneJson(conflicts.value),
      resolutions: cloneJson(resolutions.value),
      changes: changes.value ? cloneJson(changes.value) : null,
      resultRoot: resultRoot.value,
      run: run.value ? cloneJson(run.value) : null,
      baseExpired: baseExpired.value,
      lastMessage: lastMessage.value,
    }
  }

  function persistCurrent(): boolean {
    const binding = selectedBinding.value
    if (!binding) return true
    const state = buildPersistedState(binding)
    if (!state) return true
    try {
      localStorage.setItem(stateStorageKey(binding), JSON.stringify(state))
      storageError.value = ''
      return true
    } catch (err) {
      storageError.value =
        '无法持久化同步状态（localStorage 配额不足或不可用）：' +
        (err instanceof Error ? err.message : String(err))
      return false
    }
  }

  function restorePersisted(state: PersistedSyncState): void {
    step.value = state.step
    plan.value = state.plan
    base.value = state.base
    ours.value = state.ours
    theirs.value = state.theirs
    preliminaryMerged.value = state.preliminaryMerged
    merged.value = state.merged
    conflicts.value = state.conflicts ?? []
    resolutions.value = state.resolutions ?? {}
    changes.value = state.changes
    resultRoot.value = state.resultRoot
    run.value = state.run
    baseExpired.value = state.baseExpired
    lastMessage.value = state.lastMessage || ''
    error.value = null
  }

  function resetPlanState(): void {
    plan.value = null
    base.value = null
    theirs.value = null
    preliminaryMerged.value = null
    merged.value = null
    conflicts.value = []
    resolutions.value = {}
    changes.value = null
    resultRoot.value = null
    baseExpired.value = false
    storageError.value = ''
  }

  function clearRunState(keepLocalSnapshot: boolean): void {
    run.value = null
    plan.value = null
    theirs.value = null
    preliminaryMerged.value = null
    merged.value = null
    conflicts.value = []
    resolutions.value = {}
    changes.value = null
    resultRoot.value = null
    baseExpired.value = false
    if (!keepLocalSnapshot) {
      base.value = null
      ours.value = null
    }
  }

  /* ---------------- 本地工作区快照（集合文件 specferrySync 扩展字段） ---------------- */

  async function readWorkspaceSnapshot(scope: string): Promise<{
    entry?: WorkspaceSnapshotEntry
    unavailable?: boolean
    error?: string
  }> {
    const d = desktopApi()
    const ws = workspace()
    if (!d?.workspace || !ws.root || ws.status !== 'valid') return { unavailable: true }
    try {
      const load = await d.workspace.load(ws.root)
      if (!load || load.status !== 'valid' || !load.manifest) {
        return { error: load?.status ? `本地工作区状态：${load.status}` : '读取本地工作区失败' }
      }
      const cid =
        load.manifest.activeCollectionId ||
        ws.activeCollectionId ||
        load.manifest.collections?.[0]?.id ||
        ''
      if (!cid) return { error: '本地工作区清单未声明活动集合' }
      const path = `collections/${cid}.json`
      const file = load.files.find((f) => f.path === path)
      if (!file) return { error: `本地工作区缺少集合文件 ${path}` }
      let doc: unknown
      try {
        doc = JSON.parse(file.content)
      } catch {
        return { error: `集合文件 ${path} 不是合法 JSON` }
      }
      if (!isRecord(doc)) return { error: `集合文件 ${path} 格式非法` }
      const ext = doc.specferrySync
      if (!isRecord(ext) || !isRecord(ext.snapshots)) return {}
      const entry = ext.snapshots[scope]
      if (!isRecord(entry)) return {}
      if (
        typeof entry.baseRev !== 'number' ||
        typeof entry.baseRoot !== 'string' ||
        !isRecord(entry.objects) ||
        !isRecord(entry.baseObjects)
      ) {
        return { error: '工作区同步快照扩展字段格式非法' }
      }
      return { entry: entry as unknown as WorkspaceSnapshotEntry }
    } catch (err) {
      return { error: err instanceof Error ? err.message : String(err) }
    }
  }

  async function writeWorkspaceSnapshot(
    scope: string,
    entry: WorkspaceSnapshotEntry,
  ): Promise<{ ok: boolean; error?: string; path?: string }> {
    const d = desktopApi()
    const ws = workspace()
    if (!d?.workspace || !ws.root || ws.status !== 'valid') {
      return { ok: false, error: '未打开有效的本地工作区，无法写入合并结果' }
    }
    if (ws.conflict?.open) {
      return { ok: false, error: '本地工作区存在未解决冲突，请先处理工作区冲突后再同步' }
    }
    const flushed = await ws.flushPending()
    if (!flushed) {
      return { ok: false, error: '本地工作区待写入改动落盘失败，已中止写入' }
    }
    try {
      const load = await d.workspace.load(ws.root)
      if (!load || load.status !== 'valid' || !load.manifest) {
        return { ok: false, error: '读取本地工作区失败或工作区无效' }
      }
      const cid =
        load.manifest.activeCollectionId ||
        ws.activeCollectionId ||
        load.manifest.collections?.[0]?.id ||
        ''
      if (!cid) return { ok: false, error: '本地工作区清单未声明活动集合' }
      const path = `collections/${cid}.json`
      const file = load.files.find((f) => f.path === path)
      if (!file) return { ok: false, error: `本地工作区缺少集合文件 ${path}` }
      let doc: Record<string, unknown>
      try {
        const parsed = JSON.parse(file.content) as unknown
        if (!isRecord(parsed)) return { ok: false, error: `集合文件 ${path} 不是 JSON 对象` }
        doc = parsed
      } catch {
        return { ok: false, error: `集合文件 ${path} 不是合法 JSON` }
      }
      const oldExt = isRecord(doc.specferrySync) ? doc.specferrySync : {}
      const oldSnapshots = isRecord(oldExt.snapshots) ? oldExt.snapshots : {}
      const nextDoc: Record<string, unknown> = {
        ...doc,
        specferrySync: {
          version: 1,
          snapshots: {
            ...oldSnapshots,
            [scope]: entry,
          },
        },
      }
      const res = await d.workspace.sync(ws.root, {
        manifest: load.manifest,
        files: [{ path, content: JSON.stringify(nextDoc, null, 2) }],
      })
      if (!res?.ok) {
        return { ok: false, error: res?.error || '写入本地工作区失败' }
      }
      return { ok: true, path }
    } catch (err) {
      return { ok: false, error: err instanceof Error ? err.message : String(err) }
    }
  }

  /* ---------------- Git 探测 ---------------- */

  async function refreshGitInfo(): Promise<GitProbe> {
    gitInfo.value = { ...gitInfo.value, loading: true }
    const bridge = desktopSyncBridge()
    const ws = workspace()
    if (!bridge) {
      gitInfo.value = {
        available: false,
        version: '',
        head: '',
        branch: '',
        dirty: false,
        statusText: '',
        repoReady: false,
        error: '桌面端未注入 sync 桥接（electron/sync.cjs 未注册或 preload 未暴露 window.specferry.sync）',
        loading: false,
      }
      return gitInfo.value
    }
    const versionRes = await bridge.gitVersion().catch((err: unknown) => ({
      ok: false,
      version: '',
      error: err instanceof Error ? err.message : String(err),
    }))
    if (!versionRes.ok) {
      gitInfo.value = {
        available: false,
        version: '',
        head: '',
        branch: '',
        dirty: false,
        statusText: '',
        repoReady: false,
        error: versionRes.error || '无法执行 git --version，请确认已安装 Git',
        loading: false,
      }
      return gitInfo.value
    }
    if (!ws.root || ws.status !== 'valid') {
      gitInfo.value = {
        available: true,
        version: versionRes.version || '',
        head: '',
        branch: '',
        dirty: false,
        statusText: '',
        repoReady: false,
        error: '未打开本地工作区，无法执行 Git 操作',
        loading: false,
      }
      return gitInfo.value
    }
    const cwd = ws.root
    const [headRes, branchRes, statusRes] = await Promise.all([
      bridge.git(['rev-parse', '--verify', '--quiet', 'HEAD'], { cwd, timeoutMs: 10000 }),
      bridge.git(['rev-parse', '--abbrev-ref', 'HEAD'], { cwd, timeoutMs: 10000 }),
      bridge.git(['status', '--porcelain'], { cwd, timeoutMs: 15000 }),
    ])
    const statusText = statusRes.ok ? statusRes.stdout.trim() : ''
    const repoReady = headRes.ok && headRes.stdout.trim().length > 0
    gitInfo.value = {
      available: true,
      version: versionRes.version || '',
      head: repoReady ? headRes.stdout.trim() : '',
      branch: branchRes.ok ? branchRes.stdout.trim() : '',
      dirty: statusText.length > 0,
      statusText,
      repoReady,
      error: repoReady
        ? ''
        : `本地工作区不是 Git 仓库或尚无提交：${(headRes.stderr || headRes.error || '').trim().slice(0, 200)}`,
      loading: false,
    }
    return gitInfo.value
  }

  async function runGit(args: string[], timeoutMs = 30000): Promise<DesktopGitResult> {
    const bridge = desktopSyncBridge()
    const ws = workspace()
    if (!bridge) {
      return {
        ok: false,
        code: -1,
        stdout: '',
        stderr: '',
        error: '桌面端未注入 sync 桥接（window.specferry.sync）',
      }
    }
    if (!ws.root || ws.status !== 'valid') {
      return { ok: false, code: -1, stdout: '', stderr: '', error: '未打开有效的本地工作区' }
    }
    try {
      const res = await bridge.git(args, { cwd: ws.root, timeoutMs })
      return {
        ok: !!res?.ok,
        code: typeof res?.code === 'number' ? res.code : res?.ok ? 0 : 1,
        stdout: typeof res?.stdout === 'string' ? res.stdout : '',
        stderr: typeof res?.stderr === 'string' ? res.stderr : '',
        error: res?.error,
      }
    } catch (err) {
      return {
        ok: false,
        code: -1,
        stdout: '',
        stderr: '',
        error: err instanceof Error ? err.message : String(err),
      }
    }
  }

  /* ---------------- 绑定管理 ---------------- */

  async function loadBindings(): Promise<void> {
    const p = platform()
    const pid = projectId.value
    const lid = lineId.value
    if (!p.isOnline || !pid || !lid) {
      bindings.value = []
      selectedBindingId.value = ''
      bindingsError.value = null
      return
    }
    const token = ++epoch
    bindingsLoading.value = true
    bindingsError.value = null
    try {
      const list = await syncApi.listBindings(pid, lid)
      if (token !== epoch) return
      bindings.value = list
      const enabled = list.filter((b) => !b.disabled)
      if (!enabled.some((b) => b.bindingId === selectedBindingId.value)) {
        selectedBindingId.value = enabled[0]?.bindingId ?? list[0]?.bindingId ?? ''
      }
      await restoreForBinding(token)
    } catch (err) {
      if (token !== epoch) return
      bindings.value = []
      bindingsError.value = platformErrorInfo(err)
    } finally {
      if (token === epoch) bindingsLoading.value = false
    }
  }

  async function restoreForBinding(token: number): Promise<void> {
    const binding = selectedBinding.value
    if (token !== epoch) return
    if (!binding) {
      loadedBindingKey = ''
      resetPlanState()
      step.value = 'idle'
      ours.value = null
      run.value = null
      error.value = null
      return
    }
    loadedBindingKey = binding.bindingId ?? ''
    const persisted = readPersisted(binding)
    const wsRes = await readWorkspaceSnapshot(workspaceScopeId(binding))
    if (token !== epoch) return
    const pending = persisted && PENDING_STEPS.has(persisted.step) && persisted.run?.runId
    if (pending && persisted) {
      restorePersisted(persisted)
      if (!ours.value && wsRes.entry?.objects) ours.value = cloneObjectMap(wsRes.entry.objects)
      if (run.value?.serverResult && !theirs.value && persisted.theirs) theirs.value = persisted.theirs
      lastMessage.value = `检测到未完成同步 run（${persisted.step}），可点击「核对并继续」恢复`
      return
    }
    resetPlanState()
    run.value = null
    error.value = null
    step.value = 'idle'
    const localObjects = wsRes.entry?.objects ?? persisted?.ours ?? null
    ours.value = localObjects ? cloneObjectMap(localObjects) : null
    lastMessage.value = wsRes.entry
      ? '已载入本地工作区中的同步快照'
      : persisted?.ours
        ? '已载入本机保存的同步快照'
        : ''
  }

  async function initialize(pid: string, lid: string): Promise<void> {
    const uid = platform().user?.userId ?? ''
    if (
      initialized.value &&
      projectId.value === pid &&
      lineId.value === lid &&
      initializedUserId.value === uid
    ) {
      return
    }
    initialized.value = true
    initializedUserId.value = uid
    projectId.value = pid
    lineId.value = lid
    selectedBindingId.value = ''
    resetPlanState()
    ours.value = null
    run.value = null
    error.value = null
    lastMessage.value = ''
    await refreshGitInfo()
    await loadBindings()
  }

  async function createBinding(ref: string, subdir: string): Promise<{ ok: boolean; error?: string }> {
    const p = platform()
    if (!p.isOnline || !projectId.value || !lineId.value) {
      return { ok: false, error: '请先登录并选择项目与协作线' }
    }
    const cleanRef = ref.trim()
    if (!cleanRef) return { ok: false, error: 'Git 引用不能为空（如 refs/heads/main）' }
    const cleanSubdir = subdir.trim().replace(/\\/g, '/').replace(/^\/+|\/+$/g, '')
    busy.value = true
    error.value = null
    try {
      const created = await syncApi.createBinding({
        projectId: projectId.value,
        lineId: lineId.value,
        ref: cleanRef,
        subdir: cleanSubdir,
      })
      lastMessage.value = `已建立绑定：${created.ref}${created.subdir ? ` / ${created.subdir}` : ''}`
      if (created.bindingId) selectedBindingId.value = created.bindingId
      await loadBindings()
      return { ok: true }
    } catch (err) {
      error.value = platformErrorInfo(err)
      return { ok: false, error: error.value.message }
    } finally {
      busy.value = false
    }
  }

  async function disableBinding(bindingId: string): Promise<{ ok: boolean; error?: string }> {
    if (!bindingId) return { ok: false, error: '缺少绑定 ID' }
    busy.value = true
    error.value = null
    try {
      await syncApi.disableBinding(bindingId)
      lastMessage.value = '已禁用绑定；该绑定的 plan/apply/ack 将被服务端拒绝'
      await loadBindings()
      return { ok: true }
    } catch (err) {
      error.value = platformErrorInfo(err)
      return { ok: false, error: error.value.message }
    } finally {
      busy.value = false
    }
  }

  function selectBinding(bindingId: string): Promise<void> {
    if (busy.value || hasPendingRun.value || bindingId === selectedBindingId.value) return Promise.resolve()
    resetPlanState()
    step.value = 'idle'
    ours.value = null
    run.value = null
    selectedBindingId.value = bindingId
    return loadBindings()
  }

  /* ---------------- 规划与三方合并 ---------------- */

  async function resolveBaseMap(
    binding: SyncBinding,
  ): Promise<{ ok: true; base: BaseSnapshot } | { ok: false; errors: string[] }> {
    const errors: string[] = []
    const verify = (map: ObjectMap, expectedRoot: string, label: string): boolean => {
      for (const [id, obj] of Object.entries(map)) {
        if (!isFlatObject(obj) || obj.id !== id) {
          errors.push(`${label}对象 ${id} 格式非法`)
          return false
        }
        if (objectDigest(obj) !== undefined && !isHexDigest(objectDigest(obj))) {
          errors.push(`${label}对象 ${id} 摘要非法`)
          return false
        }
      }
      if (rootDigest(map) !== expectedRoot) {
        errors.push(`${label}根摘要与绑定基线不一致（期望 ${shortDigest(expectedRoot)}）`)
        return false
      }
      return true
    }

    if (base.value && base.value.rev === binding.baseRev && base.value.root === binding.baseRoot) {
      if (verify(base.value.objects, binding.baseRoot, '缓存基线')) {
        return { ok: true, base: base.value }
      }
      errors.length = 0
    }

    const persisted = readPersisted(binding)
    const wsRes = await readWorkspaceSnapshot(workspaceScopeId(binding))
    const candidates: BaseSnapshot[] = []
    if (
      persisted?.base &&
      persisted.base.rev === binding.baseRev &&
      persisted.base.root === binding.baseRoot
    ) {
      candidates.push(persisted.base)
    }
    if (
      wsRes.entry &&
      wsRes.entry.baseRev === binding.baseRev &&
      wsRes.entry.baseRoot === binding.baseRoot
    ) {
      candidates.push({
        rev: wsRes.entry.baseRev,
        root: wsRes.entry.baseRoot,
        head: wsRes.entry.baseHead ?? null,
        objects: cloneObjectMap(wsRes.entry.baseObjects),
      })
    }
    for (const candidate of candidates) {
      if (verify(candidate.objects, binding.baseRoot, '本地基线快照')) {
        return { ok: true, base: candidate }
      }
      errors.length = 0
    }

    if (binding.baseRev === 0) {
      if (binding.baseRoot !== EMPTY_ROOT_DIGEST) {
        return {
          ok: false,
          errors: [`绑定基线为 0 但基线根摘要不是空根（${shortDigest(binding.baseRoot)}），拒绝继续`],
        }
      }
      return {
        ok: true,
        base: { rev: 0, root: EMPTY_ROOT_DIGEST, head: binding.baseHead, objects: {} },
      }
    }

    try {
      const snap = await platformApi.snapshot(projectId.value, lineId.value, binding.baseRev)
      if (snap.rev !== binding.baseRev || snap.rootHash !== binding.baseRoot) {
        return {
          ok: false,
          errors: [
            `服务端基线快照与绑定不一致（绑定 r${binding.baseRev}/${shortDigest(binding.baseRoot)}，快照 r${snap.rev}/${shortDigest(snap.rootHash)}）；请重新绑定或重新 plan`,
          ],
        }
      }
      const map: ObjectMap = {}
      for (const item of snap.objects ?? []) {
        const obj = item.object
        if (!isFlatObject(obj)) {
          errors.push(`基线快照对象 ${String(item.digest).slice(0, 8)} 不是合法扁平 IR 对象`)
          continue
        }
        if (!isHexDigest(item.digest) || objectDigest(obj) !== item.digest.toLowerCase()) {
          errors.push(`基线快照对象 ${String(obj.id)} 摘要校验失败`)
          continue
        }
        map[obj.id as string] = cloneJson(obj)
      }
      if (errors.length) return { ok: false, errors }
      if (rootDigest(map) !== binding.baseRoot) {
        return {
          ok: false,
          errors: [
            `基线快照根摘要校验失败（期望 ${shortDigest(binding.baseRoot)}，计算 ${shortDigest(rootDigest(map))}）`,
          ],
        }
      }
      return {
        ok: true,
        base: { rev: binding.baseRev, root: binding.baseRoot, head: binding.baseHead, objects: map },
      }
    } catch (err) {
      return {
        ok: false,
        errors: [`读取服务端基线快照 r${binding.baseRev} 失败：${platformErrorInfo(err).detail}`],
      }
    }
  }

  function fail(code: string, message: string): { ok: false; error: string } {
    error.value = makeLocalError(code, message)
    storageError.value = storageError.value || ''
    return { ok: false, error: message }
  }

  function validateMerged(mergedMap: ObjectMap): string[] {
    const errs: string[] = []
    for (const [id, obj] of Object.entries(mergedMap)) {
      if (!isFlatObject(obj)) {
        errs.push(`合并结果包含非扁平 IR 对象：${id}`)
        continue
      }
      if (obj.id !== id) errs.push(`合并结果对象 id 与键不一致：${id}`)
    }
    return errs
  }

  function finalizeMerged(mergedMap: ObjectMap, theirsMap: ObjectMap): { ok: boolean; errors: string[] } {
    const errs = validateMerged(mergedMap)
    if (errs.length) return { ok: false, errors: errs }
    const diff = diffToRemote(mergedMap, theirsMap) as SyncChangeItem[]
    merged.value = cloneObjectMap(mergedMap)
    changes.value = diff as unknown as ChangeItem[]
    resultRoot.value = rootDigest(mergedMap)
    step.value = 'ready'
    return { ok: true, errors: [] }
  }

  async function preparePlan(): Promise<{ ok: boolean; conflictCount?: number; error?: string }> {
    if (busy.value) return { ok: false, error: '同步操作正在进行中' }
    const p = platform()
    if (!p.isOnline || !projectId.value || !lineId.value) {
      return fail('NO_CONTEXT', '请先登录并选择项目与协作线')
    }
    const binding = selectedBinding.value
    if (!binding || !binding.bindingId) {
      return fail('NO_BINDING', '当前协作线尚未建立同步绑定，请先在上方建立或选择绑定')
    }
    if (hasPendingRun.value) {
      return fail('PENDING_RUN', '存在未完成同步 run，请先「核对并继续」或放弃该 run 后再生成新计划')
    }
    const ws = workspace()
    if (ws.conflict?.open) {
      return fail('WORKSPACE_CONFLICT', '本地工作区存在未解决冲突，请先处理后再生成同步计划')
    }
    busy.value = true
    error.value = null
    baseExpired.value = false
    lastMessage.value = ''
    step.value = 'planning'
    const token = epoch
    try {
      const baseRes = await resolveBaseMap(binding)
      if (!baseRes.ok) {
        step.value = 'failed'
        return fail('BASE_VERIFY_FAILED', `基线还原失败：${baseRes.errors.join('；')}`)
      }
      const baseObj = baseRes.base

      const wsRes = await readWorkspaceSnapshot(workspaceScopeId(binding))
      let oursMap: ObjectMap
      if (wsRes.entry?.objects) {
        oursMap = cloneObjectMap(wsRes.entry.objects)
      } else if (ours.value && loadedBindingKey === (binding.bindingId ?? '')) {
        oursMap = cloneObjectMap(ours.value)
      } else {
        const persistedForBinding = readPersisted(binding)
        oursMap = persistedForBinding?.ours
          ? cloneObjectMap(persistedForBinding.ours)
          : cloneObjectMap(baseObj.objects)
      }
      loadedBindingKey = binding.bindingId ?? ''

      const remotePlan = await syncApi.plan(projectId.value, lineId.value, binding.bindingId)
      if (token !== epoch) return { ok: false, error: '上下文已切换' }
      if (
        remotePlan.bindingId !== binding.bindingId ||
        remotePlan.baseRev !== binding.baseRev ||
        remotePlan.baseRoot !== binding.baseRoot ||
        remotePlan.generation !== binding.generation
      ) {
        step.value = 'failed'
        await loadBindings()
        return fail('PLAN_STALE', '绑定基线或代次已变化，已刷新绑定，请重新生成计划')
      }
      if (!isHexDigest(remotePlan.planToken) || !isHexDigest(remotePlan.remoteRoot)) {
        step.value = 'failed'
        return fail('PLAN_INVALID', '服务端计划缺少合法 planToken 或 remoteRoot')
      }
      const appliedTheirs = applyPlanChanges(baseObj.objects, remotePlan.changes ?? [])
      if (!appliedTheirs.ok) {
        step.value = 'failed'
        return fail('PLAN_INVALID', `同步计划内容校验失败：${appliedTheirs.errors.slice(0, 3).join('；')}`)
      }
      const computedRemoteRoot = rootDigest(appliedTheirs.map)
      if (computedRemoteRoot !== remotePlan.remoteRoot) {
        step.value = 'failed'
        return fail(
          'REMOTE_ROOT_MISMATCH',
          `远端计划摘要校验失败（服务端 ${shortDigest(remotePlan.remoteRoot)}，本地计算 ${shortDigest(computedRemoteRoot)}）：基线或计划内容不一致，已停止`,
        )
      }

      const mergeOutcome = mergeObjectMaps(baseObj.objects, oursMap, appliedTheirs.map)
      base.value = baseObj
      plan.value = remotePlan
      ours.value = oursMap
      theirs.value = appliedTheirs.map
      preliminaryMerged.value = mergeOutcome.merged
      merged.value = cloneObjectMap(mergeOutcome.merged)
      conflicts.value = mergeOutcome.conflicts
      resolutions.value = {}
      changes.value = null
      resultRoot.value = null
      error.value = null

      if (mergeOutcome.conflicts.length > 0) {
        step.value = 'merge-conflict'
        lastMessage.value = `生成计划：r${remotePlan.baseRev} → r${remotePlan.remoteRev}，发现 ${mergeOutcome.conflicts.length} 项冲突待解决`
      } else {
        const fin = finalizeMerged(mergeOutcome.merged, appliedTheirs.map)
        if (!fin.ok) {
          step.value = 'failed'
          return fail('MERGED_INVALID', fin.errors.join('；'))
        }
        const uploadCount = (changes.value as ChangeItem[] | null)?.length ?? 0
        lastMessage.value = `生成计划：r${remotePlan.baseRev} → r${remotePlan.remoteRev}，变更 ${remotePlan.changes.length} 项，上下行 ${uploadCount} 项`
      }
      if (!persistCurrent()) {
        step.value = 'failed'
        return fail('PERSIST_FAILED', storageError.value || '无法持久化同步状态')
      }
      return { ok: true, conflictCount: mergeOutcome.conflicts.length }
    } catch (err) {
      if (isBaseExpiredError(err)) {
        await handlePlanBaseExpired(err)
        const info = error.value as PlatformErrorInfo | null
        return { ok: false, error: info?.message || '基线已过期，请重新生成计划' }
      }
      step.value = 'failed'
      error.value = platformErrorInfo(err)
      persistCurrent()
      return { ok: false, error: error.value.message }
    } finally {
      busy.value = false
    }
  }

  async function handlePlanBaseExpired(err: unknown): Promise<void> {
    baseExpired.value = true
    step.value = 'base-expired'
    run.value = null
    plan.value = null
    theirs.value = null
    preliminaryMerged.value = null
    merged.value = null
    conflicts.value = []
    resolutions.value = {}
    changes.value = null
    resultRoot.value = null
    error.value = platformErrorInfo(err)
    // 保留本地快照 ours / workspace，引导重新 plan 或重新绑定
    lastMessage.value =
      '同步基线已过期或版本已变化（BASE_EXPIRED）：请确认绑定未被禁用后重新生成计划；本地同步快照与改动已保留'
    persistCurrent()
    await refreshBindingsOnly()
  }

  /* ---------------- 冲突解决 ---------------- */

  function setConflictResolution(key: string, draft: ConflictResolutionDraft | null): void {
    const next = { ...resolutions.value }
    if (draft) next[key] = draft
    else delete next[key]
    resolutions.value = next
  }

  function setAllConflictResolutions(resolution: Exclude<ConflictResolution, 'manual'>): void {
    const next: ConflictResolutionMap = {}
    for (const conflict of conflicts.value) {
      next[conflict.key] = { resolution }
    }
    resolutions.value = next
  }

  function confirmConflictResolutions(): { ok: boolean; errors: string[] } {
    if (!preliminaryMerged.value || !theirs.value) {
      return { ok: false, errors: ['当前没有待解决的冲突上下文，请重新生成计划'] }
    }
    const resolved = resolveMergeConflicts(preliminaryMerged.value, conflicts.value, resolutions.value)
    if (!resolved.ok) {
      return { ok: false, errors: resolved.errors }
    }
    const fin = finalizeMerged(resolved.merged, theirs.value)
    if (!fin.ok) return { ok: false, errors: fin.errors }
    error.value = null
    lastMessage.value = `已解决 ${conflicts.value.length} 项冲突，待上传变更 ${changes.value?.length ?? 0} 项`
    if (!persistCurrent()) {
      return { ok: false, errors: [storageError.value || '无法持久化同步状态'] }
    }
    return { ok: true, errors: [] }
  }

  /* ---------------- 应用、本地落盘、Git 快进、ACK ---------------- */

  class LocalSyncError extends Error {
    code: string
    constructor(code: string, message: string) {
      super(message)
      this.code = code
    }
  }

  function setStepError(stepValue: SyncStep, code: string, message: string): void {
    step.value = stepValue
    error.value = makeLocalError(code, message)
    persistCurrent()
  }

  async function tryGetRun(
    runId: string,
  ): Promise<{ run?: SyncRun; notFound?: boolean; error?: PlatformErrorInfo }> {
    try {
      const remote = await syncApi.run(runId)
      if (remote.runId !== runId || !remote.bindingId || remote.bindingId !== selectedBinding.value?.bindingId) {
        return { error: makeLocalError('BINDING_MISMATCH', '运行记录与当前绑定不一致') }
      }
      return { run: remote }
    } catch (err) {
      if (isApiError(err) && err.status === 404) return { notFound: true }
      return { error: platformErrorInfo(err) }
    }
  }

  async function refreshBindingsOnly(): Promise<void> {
    if (!platform().isOnline || !projectId.value || !lineId.value) return
    try {
      const list = await syncApi.listBindings(projectId.value, lineId.value)
      bindings.value = list
      const enabled = list.filter((b) => !b.disabled)
      if (!enabled.some((b) => b.bindingId === selectedBindingId.value)) {
        selectedBindingId.value = enabled[0]?.bindingId ?? list[0]?.bindingId ?? ''
      }
    } catch (err) {
      bindingsError.value = platformErrorInfo(err)
    }
  }

  async function ensureLocalApplied(serverResult: {
    rev: number
    rootHash: string
  }): Promise<{ ok: boolean; error?: string; resultHead?: string }> {
    const binding = selectedBinding.value
    const cur = run.value
    if (!binding || !cur || !merged.value || !resultRoot.value) {
      const msg = '缺少待落盘的合并结果或绑定上下文，无法完成本地写入'
      error.value = makeLocalError('STATE_LOST', msg)
      return { ok: false, error: msg }
    }
    if (!isHexDigest(serverResult.rootHash) || serverResult.rootHash.toLowerCase() !== resultRoot.value.toLowerCase()) {
      const msg = `服务端结果摘要 ${shortDigest(serverResult.rootHash)} 与本地合并摘要 ${shortDigest(resultRoot.value)} 不一致，已停止本地写入与 ACK`
      setStepError('failed', 'ROOT_MISMATCH', msg)
      return { ok: false, error: msg }
    }
    const ws = workspace()
    if (!ws.root || ws.status !== 'valid') {
      const msg = '服务端已提交，但当前未打开有效的本地工作区：请先打开工作区后点击「核对并继续」（不会重复 apply）'
      setStepError('db-applied', 'NO_WORKSPACE', msg)
      return { ok: false, error: msg }
    }
    if (ws.conflict?.open) {
      const msg = '服务端已提交，但本地工作区存在未解决冲突：请先处理工作区冲突后点击「核对并继续」'
      setStepError('db-applied', 'WORKSPACE_CONFLICT', msg)
      return { ok: false, error: msg }
    }
    if (step.value === 'applying' || step.value === 'apply-unknown') {
      step.value = 'db-applied'
    }

    const scope = workspaceScopeId(binding)
    const localBase = base.value ?? {
      rev: binding.baseRev,
      root: binding.baseRoot,
      head: binding.baseHead,
      objects: {},
    }
    const expectedRoot = resultRoot.value.toLowerCase()
    const snapshotEntry = (baseRev: number, baseRoot: string, baseHead: string | null): WorkspaceSnapshotEntry => ({
      bindingId: binding.bindingId ?? '',
      projectId: projectId.value,
      lineId: lineId.value,
      baseRev,
      baseRoot,
      baseHead,
      updatedAt: new Date().toISOString(),
      baseObjects: cloneObjectMap(base.value?.objects ?? localBase.objects),
      objects: cloneObjectMap(merged.value as ObjectMap),
    })

    const verifyWorkspace = async (): Promise<{ ok: boolean; error?: string }> => {
      const readback = await readWorkspaceSnapshot(scope)
      if (!readback.entry) {
        return { ok: false, error: readback.error || '本地工作区同步快照不存在' }
      }
      const actual = rootDigest(readback.entry.objects)
      if (actual !== expectedRoot) {
        return {
          ok: false,
          error: `本地工作区回读校验失败（期望根摘要 ${shortDigest(expectedRoot)}，实际 ${shortDigest(actual)}）`,
        }
      }
      return { ok: true }
    }

    const written = !!run.value?.localWritten
    if (!written) {
      let verified = await verifyWorkspace()
      if (!verified.ok) {
        const res = await writeWorkspaceSnapshot(
          scope,
          snapshotEntry(localBase.rev, localBase.root, localBase.head),
        )
        if (!res.ok) {
          const msg = `服务端已落库，但写入本地工作区失败：${res.error || '未知错误'}；修正后可点击「核对并继续」（不会重复 apply）`
          setStepError('db-applied', 'LOCAL_WRITE_FAILED', msg)
          return { ok: false, error: msg }
        }
        verified = await verifyWorkspace()
        if (!verified.ok) {
          const msg = `${verified.error || '本地工作区写入后回读校验失败'}；已停止 ACK`
          setStepError('db-applied', 'LOCAL_VERIFY_FAILED', msg)
          return { ok: false, error: msg }
        }
      }
      ours.value = cloneObjectMap(merged.value)
      run.value = { ...(run.value as PersistedRun), localWritten: true }
      step.value = 'local-written'
      if (!persistCurrent()) {
        const msg = storageError.value || '无法持久化同步状态'
        error.value = makeLocalError('PERSIST_FAILED', msg)
        return { ok: false, error: msg }
      }
    } else {
      let verified = await verifyWorkspace()
      if (!verified.ok) {
        // 已标记写入过但工作区快照不一致（可能被外部改动）：重写一次并复核，不假定成功
        const res = await writeWorkspaceSnapshot(
          scope,
          snapshotEntry(localBase.rev, localBase.root, localBase.head),
        )
        if (!res.ok) {
          const msg = `本地工作区同步快照校验失败且重写失败：${res.error || '未知错误'}`
          setStepError('db-applied', 'LOCAL_WRITE_FAILED', msg)
          return { ok: false, error: msg }
        }
        verified = await verifyWorkspace()
        if (!verified.ok) {
          const msg = `${verified.error || '本地工作区同步快照校验失败'}；已停止 ACK`
          setStepError('db-applied', 'LOCAL_VERIFY_FAILED', msg)
          return { ok: false, error: msg }
        }
      }
    }

    // Git 快进：仅 --ff-only，禁止 merge 提交与历史重写
    if (!run.value?.gitDone) {
      const probe = await refreshGitInfo()
      if (!probe.available || !probe.repoReady) {
        const msg = `本地工作区已写入，但 Git 不可用或仓库未就绪：${probe.error || '未知错误'}；修正后点击「核对并继续」（不会重复 apply）`
        setStepError('local-written', 'GIT_REPO_NOT_READY', msg)
        return { ok: false, error: msg }
      }
      const mergeRes = await runGit(['merge', '--ff-only', binding.ref], 60000)
      if (!mergeRes.ok) {
        const detail = (mergeRes.stderr || mergeRes.error || mergeRes.stdout || '').trim().slice(0, 400)
        const msg = `本地工作区已写入，但 git merge --ff-only ${binding.ref} 失败：${detail || '未知错误'}；请调整工作树或引用后点击「核对并继续」（不会重复 apply）`
        setStepError('local-written', 'GIT_FF_FAILED', msg)
        return { ok: false, error: msg }
      }
      const headRes = await runGit(['rev-parse', '--verify', '--quiet', 'HEAD'], 10000)
      const resultHead = headRes.ok ? headRes.stdout.trim() : ''
      if (!/^[0-9a-f]{40,64}$/i.test(resultHead)) {
        const msg = `git merge --ff-only 已返回成功，但无法读取有效 HEAD：${(headRes.stderr || headRes.error || '').trim().slice(0, 200) || '未知错误'}；已停止 ACK`
        setStepError('local-written', 'GIT_HEAD_INVALID', msg)
        return { ok: false, error: msg }
      }
      run.value = { ...(run.value as PersistedRun), gitDone: true, resultHead }
      step.value = 'git-done'
      if (!persistCurrent()) {
        const msg = storageError.value || '无法持久化同步状态'
        error.value = makeLocalError('PERSIST_FAILED', msg)
        return { ok: false, error: msg }
      }
    }

    // Git 快进后再次校验本地内容根摘要；若快进更新了集合文件导致扩展字段丢失，重写一次并复核
    let finalVerify = await verifyWorkspace()
    if (!finalVerify.ok) {
      const rewrite = await writeWorkspaceSnapshot(
        scope,
        snapshotEntry(localBase.rev, localBase.root, localBase.head),
      )
      if (rewrite.ok) finalVerify = await verifyWorkspace()
    }
    if (!finalVerify.ok) {
      const msg = `${finalVerify.error || 'Git 快进后本地快照校验失败'}；已停止 ACK`
      setStepError('git-done', 'FINAL_VERIFY_FAILED', msg)
      return { ok: false, error: msg }
    }
    return { ok: true, resultHead: run.value?.resultHead }
  }

  async function finalizeAckSuccess(
    bindingAck: SyncBinding | null,
    serverResult: { rev: number; rootHash: string },
    resultHead: string,
  ): Promise<{ ok: boolean; error?: string }> {
    const binding = selectedBinding.value
    const mergedMap = merged.value ? cloneObjectMap(merged.value) : null
    if (!mergedMap) {
      const msg = '缺少本地合并结果，无法推进基线状态'
      error.value = makeLocalError('STATE_LOST', msg)
      return { ok: false, error: msg }
    }
    const newRev = typeof bindingAck?.baseRev === 'number' ? bindingAck.baseRev : serverResult.rev
    const newRoot = bindingAck?.baseRoot || serverResult.rootHash
    const newHead = bindingAck?.baseHead ?? resultHead
    base.value = { rev: newRev, root: newRoot, head: newHead, objects: cloneObjectMap(mergedMap) }
    ours.value = mergedMap
    merged.value = cloneObjectMap(mergedMap)
    run.value = null
    plan.value = null
    theirs.value = null
    preliminaryMerged.value = null
    conflicts.value = []
    resolutions.value = {}
    changes.value = null
    resultRoot.value = null
    baseExpired.value = false
    error.value = null
    step.value = 'acked'
    lastMessage.value = `同步完成：服务端版本 r${newRev}（${shortDigest(newRoot)}），本地 Git HEAD ${
      resultHead ? `${resultHead.slice(0, 12)}…` : '—'
    }`
    if (binding) {
      const wsRes = await writeWorkspaceSnapshot(workspaceScopeId(binding), {
        bindingId: binding.bindingId ?? '',
        projectId: projectId.value,
        lineId: lineId.value,
        baseRev: newRev,
        baseRoot: newRoot,
        baseHead: newHead,
        updatedAt: new Date().toISOString(),
        baseObjects: cloneObjectMap(mergedMap),
        objects: cloneObjectMap(mergedMap),
      })
      if (!wsRes.ok) {
        lastMessage.value += `（更新工作区快照基线字段提示：${wsRes.error || '失败'}；本机快照已保留）`
      }
    }
    persistCurrent()
    await refreshBindingsOnly()
    try {
      await platform().refreshLines()
    } catch {
      /* 水位刷新失败不影响已完成 ACK 的结论 */
    }
    return { ok: true }
  }

  async function finishFromAcked(view: SyncRun): Promise<{ ok: boolean; error?: string }> {
    if (typeof view.resultRev !== 'number' || !isHexDigest(view.resultRoot)) {
      return fail('RUN_INVALID', '服务端 run 已 ACK，但缺少合法结果 rev/rootHash，无法核对')
    }
    const sr = { rev: view.resultRev, rootHash: view.resultRoot.toLowerCase(), replay: true }
    if (!resultRoot.value) {
      return fail('STATE_LOST', '本地缺少合并结果摘要，无法核对已 ACK 的结果')
    }
    if (resultRoot.value.toLowerCase() !== sr.rootHash) {
      return fail(
        'ROOT_MISMATCH',
        `服务端 run 已 ACK 的结果摘要 ${shortDigest(sr.rootHash)} 与本地合并摘要 ${shortDigest(resultRoot.value)} 不一致，拒绝继续`,
      )
    }
    if (run.value) {
      run.value = { ...run.value, serverResult: sr, remoteState: 'ACKED' }
    }
    const applied = await ensureLocalApplied(sr)
    if (!applied.ok) return { ok: false, error: applied.error }
    const head = view.resultHead || run.value?.resultHead || applied.resultHead || ''
    return finalizeAckSuccess(null, sr, head)
  }

  async function completeLocalAndAck(): Promise<{ ok: boolean; error?: string }> {
    const cur = run.value
    if (!cur?.serverResult) {
      return fail('NO_RUN', '没有待确认的服务端提交结果，无法继续本地生效与 ACK')
    }
    const bindingId = cur.request.bindingId
    if (!bindingId || bindingId !== selectedBinding.value?.bindingId) {
      return fail('BINDING_MISMATCH', '同步记录与当前绑定不一致，请核对绑定后再确认')
    }
    const applied = await ensureLocalApplied(cur.serverResult)
    if (!applied.ok) return { ok: false, error: applied.error }
    const resultHead = applied.resultHead || run.value?.resultHead || ''
    if (!/^[0-9a-f]{40,64}$/i.test(resultHead)) {
      return fail('GIT_HEAD_INVALID', '缺少有效本地 Git HEAD，拒绝伪造提交号 ACK')
    }
    if (run.value) {
      run.value = {
        ...run.value,
        ackRequest: {
          bindingId,
          projectId: projectId.value,
          lineId: lineId.value,
          runId: run.value.runId,
          resultHead,
          rev: cur.serverResult.rev,
          rootHash: cur.serverResult.rootHash,
        },
      }
      persistCurrent()
    }
    const ackReq: SyncAckRequest = {
      bindingId,
      projectId: projectId.value,
      lineId: lineId.value,
      runId: cur.runId,
      resultHead,
      rev: cur.serverResult.rev,
      rootHash: cur.serverResult.rootHash,
    }
    try {
      const bindingAck = await syncApi.ack(ackReq)
      if (bindingAck.bindingId !== bindingId || selectedBinding.value?.bindingId !== bindingId) {
        return fail('BINDING_MISMATCH', '服务端确认结果与当前绑定不一致')
      }
      return await finalizeAckSuccess(bindingAck, cur.serverResult, resultHead)
    } catch (err) {
      if (isApiError(err) && (err.network || err.timeout || err.status === 0)) {
        const msg =
          'ACK 请求结果未知（服务端可能已确认）：请点击「核对并继续」查询服务端 run；已 ACK 不会重复确认，DB_APPLIED 会以相同参数幂等重试'
        step.value = 'ack-unknown'
        error.value = platformErrorInfo(err)
        lastMessage.value = msg
        persistCurrent()
        return { ok: false, error: msg }
      }
      const check = await tryGetRun(cur.runId)
      if (check.run?.state === 'ACKED') {
        return finishFromAcked(check.run)
      }
      const info = platformErrorInfo(err)
      const msg = `ACK 被拒绝（${info.code}）：服务端结果已落库但基线未推进；请核对错误后放弃本次 run 并重新生成计划（已落库版本不会撤销）`
      step.value = 'failed'
      error.value = info
      lastMessage.value = msg
      persistCurrent()
      return { ok: false, error: msg }
    }
  }

  async function handleApplySuccess(
    response: { bindingId: string; rev: number; rootHash: string; replay?: boolean },
    req: SyncApplyRequest,
  ): Promise<{ ok: boolean; error?: string }> {
    if (!response || typeof response.rev !== 'number' || !isHexDigest(response.rootHash)) {
      step.value = 'failed'
      return fail('INVALID_APPLY_RESPONSE', '服务端 apply 响应缺少合法 rev/rootHash，已停止')
    }
    if (!req.bindingId || response.bindingId !== req.bindingId || selectedBinding.value?.bindingId !== req.bindingId) {
      return fail('BINDING_MISMATCH', '服务端应用结果与当前绑定不一致')
    }
    const rootHash = response.rootHash.toLowerCase()
    if (rootHash !== req.resultRoot.toLowerCase()) {
      if (run.value) {
        run.value = {
          ...run.value,
          serverResult: { rev: response.rev, rootHash, replay: !!response.replay },
          remoteState: 'DB_APPLIED',
        }
      }
      const msg = `服务端返回根摘要 ${shortDigest(rootHash)} 与本地合并结果 ${shortDigest(req.resultRoot)} 不一致：已停止本地写入与 ACK，请放弃本次 run 后重新生成计划`
      step.value = 'failed'
      error.value = makeLocalError('ROOT_MISMATCH', msg)
      lastMessage.value = msg
      persistCurrent()
      return { ok: false, error: msg }
    }
    if (run.value) {
      run.value = {
        ...run.value,
        serverResult: { rev: response.rev, rootHash, replay: !!response.replay },
        remoteState: 'DB_APPLIED',
      }
    }
    step.value = 'db-applied'
    if (!persistCurrent()) {
      const msg = storageError.value || '无法持久化同步状态'
      error.value = makeLocalError('PERSIST_FAILED', msg)
      return { ok: false, error: msg }
    }
    return completeLocalAndAck()
  }

  async function handleApplyError(err: unknown): Promise<{ ok: boolean; error?: string }> {
    const cur = run.value
    const networkLike = isApiError(err) && (err.network || err.timeout || err.status === 0)
    if (!networkLike && cur) {
      const check = await tryGetRun(cur.runId)
      const view = check.run
      if (view && (view.state === 'ACKED' || view.state === 'DB_APPLIED')) {
        if (view.state === 'ACKED') return finishFromAcked(view)
        if (typeof view.resultRev === 'number' && isHexDigest(view.resultRoot)) {
          const sr = { rev: view.resultRev, rootHash: view.resultRoot.toLowerCase(), replay: true }
          if (run.value) run.value = { ...run.value, serverResult: sr, remoteState: 'DB_APPLIED' }
          return handleApplySuccess({ ...sr, bindingId: view.bindingId }, cur.request)
        }
      }
    }
    if (networkLike) {
      const info = platformErrorInfo(err)
      const msg =
        'apply 请求结果未知（服务端可能已提交）：请点击「核对并继续」先查询服务端 run 状态，再决定是否重试；不会重复写入，也不会伪造 ACK'
      step.value = 'apply-unknown'
      error.value = info
      lastMessage.value = msg
      persistCurrent()
      return { ok: false, error: msg }
    }
    if (isBaseExpiredError(err) || (isApiError(err) && err.status === 409)) {
      await handlePlanBaseExpired(err)
      return { ok: false, error: error.value?.message || '同步基线/版本已变化，请重新生成计划' }
    }
    const info = platformErrorInfo(err)
    const msg = `apply 被服务端拒绝（${info.code}）：本次未提交，请修正后重新生成计划`
    step.value = 'failed'
    run.value = null
    error.value = info
    lastMessage.value = msg
    persistCurrent()
    return { ok: false, error: msg }
  }

  async function applyAndComplete(): Promise<{ ok: boolean; error?: string }> {
    if (busy.value) return { ok: false, error: '同步操作正在进行中' }
    const p = platform()
    if (!p.isOnline || !projectId.value || !lineId.value) {
      return fail('NO_CONTEXT', '请先登录并选择项目与协作线')
    }
    const binding = selectedBinding.value
    if (!binding || !binding.bindingId) {
      return fail('NO_BINDING', '当前协作线尚未建立同步绑定')
    }
    if (hasPendingRun.value) {
      return fail('PENDING_RUN', '存在未完成同步 run，请先「核对并继续」或放弃该 run')
    }
    if (unresolvedCount.value > 0) {
      return fail('UNRESOLVED_CONFLICTS', `仍有 ${unresolvedCount.value} 项冲突未解决`)
    }
    if (!applyReady.value || !plan.value || !merged.value || !resultRoot.value) {
      return fail('NOT_READY', '请先生成同步计划并完成冲突解决')
    }
    const ws = workspace()
    if (!ws.root || ws.status !== 'valid') {
      return fail('NO_WORKSPACE', '请先打开本地工作区（Git 同步仅写入已授权工作区）')
    }
    if (ws.conflict?.open) {
      return fail('WORKSPACE_CONFLICT', '本地工作区存在未解决冲突，请先处理后再同步')
    }
    const bridge = desktopSyncBridge()
    if (!bridge) {
      return fail('GIT_BRIDGE_UNAVAILABLE', '桌面端未注入 sync 桥接（window.specferry.sync），无法执行 Git 快进与校验')
    }
    busy.value = true
    error.value = null
    storageError.value = ''
    try {
      const probe = await refreshGitInfo()
      if (!probe.available) throw new LocalSyncError('GIT_UNAVAILABLE', probe.error || 'Git 不可用')
      if (!probe.repoReady) {
        throw new LocalSyncError('GIT_REPO_NOT_READY', probe.error || '本地工作区不是 Git 仓库或尚无提交')
      }
      if (probe.dirty) {
        throw new LocalSyncError(
          'GIT_DIRTY',
          `本地 Git 工作树有未提交修改，请先提交或清理后再应用（当前可继续预览）：${
            probe.statusText.split('\n').slice(0, 5).join('；') || '有改动'
          }`,
        )
      }
      const headRes = await runGit(['rev-parse', '--verify', '--quiet', 'HEAD'], 10000)
      const localHead = headRes.ok ? headRes.stdout.trim() : ''
      if (!/^[0-9a-f]{40,64}$/i.test(localHead)) {
        throw new LocalSyncError(
          'GIT_HEAD_MISSING',
          `无法读取本地 Git HEAD：${(headRes.stderr || headRes.error || '').trim().slice(0, 200) || '未知错误'}`,
        )
      }
      const refCheck = await runGit(['rev-parse', '--verify', '--quiet', binding.ref], 10000)
      if (!refCheck.ok || !refCheck.stdout.trim()) {
        throw new LocalSyncError(
          'GIT_REF_MISSING',
          `本地 Git 仓库中不存在绑定引用 ${binding.ref}：请先 fetch/checkout 或修正绑定后重试`,
        )
      }
      const rootNow = rootDigest(merged.value)
      if (rootNow !== resultRoot.value) {
        throw new LocalSyncError('RESULT_ROOT_STALE', '合并结果已变化，请重新生成计划')
      }
      const serverConflicts: SyncConflictItem[] = toServerConflicts(
        conflicts.value,
        resolutions.value,
        p.user?.username || undefined,
      )
      if (plan.value.bindingId !== binding.bindingId || selectedBinding.value?.bindingId !== binding.bindingId) {
        return fail('PLAN_STALE', '绑定已变化，请重新生成同步计划')
      }
      const req: SyncApplyRequest = {
        bindingId: binding.bindingId,
        projectId: projectId.value,
        lineId: lineId.value,
        runId: makeUuid(),
        baseRev: plan.value.baseRev,
        expectedRev: plan.value.remoteRev,
        planToken: plan.value.planToken,
        generation: plan.value.generation,
        localHead,
        resultRoot: resultRoot.value,
        changes: changesToUpload.value,
        conflicts: serverConflicts,
      }
      run.value = { runId: req.runId, request: req }
      step.value = 'applying'
      if (!persistCurrent()) {
        run.value = null
        throw new LocalSyncError('PERSIST_FAILED', storageError.value || '无法持久化同步状态，已中止 apply')
      }
      let response: { bindingId: string; rev: number; rootHash: string; replay?: boolean }
      try {
        response = await syncApi.apply(req)
      } catch (err) {
        return await handleApplyError(err)
      }
      return await handleApplySuccess(response, req)
    } catch (err) {
      if (err instanceof LocalSyncError) {
        step.value = 'failed'
        error.value = makeLocalError(err.code, err.message)
        persistCurrent()
        return { ok: false, error: err.message }
      }
      step.value = 'failed'
      error.value = platformErrorInfo(err)
      persistCurrent()
      return { ok: false, error: error.value.message }
    } finally {
      busy.value = false
    }
  }

  /* ---------------- 恢复与放弃 ---------------- */

  async function reconcilePendingRun(): Promise<{ ok: boolean; state?: string; error?: string }> {
    const cur = run.value
    if (!cur?.runId) return { ok: false, error: '没有待核对的同步 run' }
    if (!platform().isOnline) return { ok: false, error: '请先连接团队服务再核对 run 状态' }
    const res = await tryGetRun(cur.runId)
    if (res.error) {
      error.value = res.error
      return { ok: false, error: res.error.message }
    }
    if (res.notFound) {
      if ((step.value === 'applying' || step.value === 'apply-unknown') && cur.request) {
        const msg =
          '服务端尚未找到该 run（可能上次请求未送达或服务端数据已回滚）：可点击「核对并继续」以相同输入重试 apply；若服务端数据已被回滚请放弃并重新生成计划'
        error.value = makeLocalError('RUN_NOT_FOUND', msg)
        lastMessage.value = msg
        persistCurrent()
        return { ok: false, error: msg }
      }
      const msg = '服务端不存在该 run（可能服务已从旧备份恢复）：无法继续确认，请放弃本次并重新生成计划'
      step.value = 'failed'
      run.value = null
      error.value = makeLocalError('RUN_NOT_FOUND', msg)
      lastMessage.value = msg
      persistCurrent()
      return { ok: false, error: msg }
    }
    const view = res.run as SyncRun
    const next: PersistedRun = { ...cur, remoteState: view.state }
    if (
      typeof view.resultRev === 'number' &&
      isHexDigest(view.resultRoot) &&
      view.state !== 'PLANNED'
    ) {
      next.serverResult = {
        rev: view.resultRev,
        rootHash: view.resultRoot.toLowerCase(),
        replay: true,
      }
    }
    run.value = next
    if (view.state === 'ABANDONED' || view.state === 'FAILED') {
      const msg = `服务端 run 已处于 ${view.state} 状态：${view.error || view.message || '无法继续确认'}；请重新生成计划`
      step.value = 'failed'
      run.value = null
      error.value = makeLocalError(`RUN_${view.state}`, msg)
      lastMessage.value = msg
      persistCurrent()
      return { ok: false, error: msg }
    }
    if (
      view.state === 'DB_APPLIED' &&
      (step.value === 'applying' || step.value === 'apply-unknown')
    ) {
      step.value = 'db-applied'
    }
    if (view.state === 'ACKED') {
      lastMessage.value = '服务端已确认该 run（ACKED）：点击「核对并继续」完成本地收尾（不会重复 ACK）'
    } else if (view.state === 'DB_APPLIED') {
      lastMessage.value =
        '服务端已落库（DB_APPLIED）但尚未确认：点击「核对并继续」完成本地写入 / Git 快进 / ACK（不会重复 apply）'
    } else if (view.state === 'PLANNED') {
      lastMessage.value = '服务端仅受理未落库（PLANNED）：点击「核对并继续」以相同输入重试 apply'
    }
    error.value = null
    persistCurrent()
    return { ok: true, state: view.state }
  }

  async function resumePendingRun(): Promise<{ ok: boolean; error?: string }> {
    if (busy.value) return { ok: false, error: '同步操作正在进行中' }
    const cur0 = run.value
    if (!cur0?.runId) return fail('NO_RUN', '没有待恢复的同步 run')
    if (!platform().isOnline) return fail('NOT_ONLINE', '请先连接团队服务后再恢复同步 run')
    busy.value = true
    error.value = null
    storageError.value = ''
    try {
      const res = await tryGetRun(cur0.runId)
      if (res.error) {
        error.value = res.error
        persistCurrent()
        return { ok: false, error: res.error.message }
      }
      if (res.notFound) {
        if ((step.value === 'applying' || step.value === 'apply-unknown') && cur0.request) {
          // 服务端没有该 run：若原请求未送达/服务端数据回滚，以相同 runId 与输入重试 apply
          step.value = 'applying'
          if (!persistCurrent()) {
            return fail('PERSIST_FAILED', storageError.value || '无法持久化同步状态')
          }
          try {
            const response = await syncApi.apply(cur0.request)
            return await handleApplySuccess(response, cur0.request)
          } catch (err) {
            return await handleApplyError(err)
          }
        }
        const msg = '服务端不存在该 run（可能服务已从旧备份恢复）：无法继续确认，请放弃本次并重新生成计划'
        step.value = 'failed'
        run.value = null
        error.value = makeLocalError('RUN_NOT_FOUND', msg)
        lastMessage.value = msg
        persistCurrent()
        return { ok: false, error: msg }
      }
      const view = res.run as SyncRun
      if (view.state === 'ABANDONED' || view.state === 'FAILED') {
        const msg = `服务端 run 已处于 ${view.state} 状态：${view.error || view.message || '无法继续确认'}；请重新生成计划`
        step.value = 'failed'
        run.value = null
        error.value = makeLocalError(`RUN_${view.state}`, msg)
        lastMessage.value = msg
        persistCurrent()
        return { ok: false, error: msg }
      }
      if (view.state === 'ACKED') {
        return await finishFromAcked(view)
      }
      if (view.state === 'DB_APPLIED') {
        if (typeof view.resultRev !== 'number' || !isHexDigest(view.resultRoot)) {
          step.value = 'failed'
          return fail('RUN_INVALID', '服务端 run 处于 DB_APPLIED 但缺少合法结果 rev/rootHash，无法继续')
        }
        const sr = { rev: view.resultRev, rootHash: view.resultRoot.toLowerCase(), replay: true }
        if (!resultRoot.value || resultRoot.value.toLowerCase() !== sr.rootHash) {
          step.value = 'failed'
          return fail(
            'ROOT_MISMATCH',
            `服务端已落库结果摘要 ${shortDigest(sr.rootHash)} 与本地合并摘要 ${shortDigest(resultRoot.value)} 不一致，拒绝继续（请放弃 run 后重新计划）`,
          )
        }
        run.value = { ...(run.value as PersistedRun), serverResult: sr, remoteState: 'DB_APPLIED' }
        step.value = 'db-applied'
        persistCurrent()
        return await completeLocalAndAck()
      }
      if (view.state === 'PLANNED') {
        const req = run.value?.request
        if (!req) {
          step.value = 'failed'
          return fail('STATE_LOST', '缺少原 apply 请求内容，无法原样重试；请放弃 run 后重新生成计划')
        }
        step.value = 'applying'
        if (!persistCurrent()) {
          return fail('PERSIST_FAILED', storageError.value || '无法持久化同步状态')
        }
        try {
          const response = await syncApi.apply(req)
          return await handleApplySuccess(response, req)
        } catch (err) {
          return await handleApplyError(err)
        }
      }
      step.value = 'failed'
      return fail('RUN_STATE_UNKNOWN', `服务端返回未知 run 状态：${String(view.state)}`)
    } catch (err) {
      if (err instanceof LocalSyncError) {
        step.value = 'failed'
        error.value = makeLocalError(err.code, err.message)
        persistCurrent()
        return { ok: false, error: err.message }
      }
      error.value = platformErrorInfo(err)
      persistCurrent()
      return { ok: false, error: error.value.message }
    } finally {
      busy.value = false
    }
  }

  async function abandonRun(): Promise<{ ok: boolean; error?: string }> {
    if (busy.value) return { ok: false, error: '同步操作正在进行中' }
    const binding = selectedBinding.value
    const cur = run.value
    const p = platform()
    if (!p.isOnline) return fail('NOT_ONLINE', '请先连接团队服务后再放弃 run')
    if (!binding) return fail('NO_BINDING', '当前没有选中的同步绑定')
    busy.value = true
    error.value = null
    try {
      const stepBefore = step.value
      if (cur?.runId) {
        await syncApi.abandonRun(cur.runId)
      }
      if (stepBefore === 'ack-unknown' || cur?.gitDone || cur?.localWritten) {
        // 先保留本地快照，仅清理待确认 run 与计划
      }
      const hadRun = !!cur?.runId
      const localTouched = !!cur?.localWritten || stepBefore === 'local-written' || stepBefore === 'git-done' || stepBefore === 'ack-unknown'
      const runId = cur?.runId
      clearRunState(true)
      step.value = 'idle'
      lastMessage.value = hadRun
        ? `已放弃 run（${runId}）：仅终止本次待确认同步，不会撤销服务端已落库版本${
            localTouched ? '，也不会回滚本机已写入的工作区快照/改动' : ''
          }；绑定基线未推进，请重新生成计划`
        : '已放弃本次待应用的同步计划（尚未向服务端提交，也未写入本地工作区）'
      if (!persistCurrent()) {
        lastMessage.value += `；警告：${storageError.value}`
      }
      await refreshBindingsOnly()
      return { ok: true }
    } catch (err) {
      const info = platformErrorInfo(err)
      error.value = info
      lastMessage.value = `放弃 run 失败：${info.detail}（${info.message}）；可先「核对并继续」确认服务端状态`
      persistCurrent()
      return { ok: false, error: info.message }
    } finally {
      busy.value = false
    }
  }

  function reset(): void {
    epoch++
    initialized.value = false
    initializedUserId.value = ''
    loadedBindingKey = ''
    projectId.value = ''
    lineId.value = ''
    bindings.value = []
    selectedBindingId.value = ''
    bindingsError.value = null
    bindingsLoading.value = false
    resetPlanState()
    run.value = null
    ours.value = null
    step.value = 'idle'
    error.value = null
    baseExpired.value = false
    lastMessage.value = ''
    storageError.value = ''
    busy.value = false
  }

  return {
    // 状态
    initialized,
    projectId,
    lineId,
    bindings,
    enabledBindings,
    disabledBindings,
    bindingsLoading,
    bindingsError,
    selectedBindingId,
    selectedBinding,
    step,
    plan,
    base,
    ours,
    theirs,
    preliminaryMerged,
    merged,
    conflicts,
    resolutions,
    unresolvedConflicts,
    unresolvedCount,
    resolvedConflictCount,
    changes,
    changesToUpload,
    localChangeCount,
    resultRoot,
    run,
    error,
    baseExpired,
    lastMessage,
    storageError,
    busy,
    gitInfo,
    applyReady,
    hasPendingRun,
    // 状态辅助
    workspaceScopeId,
    stateStorageKey,
    // 生命周期 / 绑定
    initialize,
    loadBindings,
    refreshGitInfo,
    createBinding,
    disableBinding,
    selectBinding,
    // 计划 / 合并 / 冲突
    preparePlan,
    setConflictResolution,
    setAllConflictResolutions,
    confirmConflictResolutions,
    // 应用 / 恢复 / 放弃
    applyAndComplete,
    reconcilePendingRun,
    resumePendingRun,
    abandonRun,
    reset,
  }
})
