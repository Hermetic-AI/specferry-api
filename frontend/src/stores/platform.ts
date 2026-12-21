/**
 * 平台在线状态：连接、会话、项目/协作线上下文、有效权限与草稿隔离。
 *
 * - 本地集合与本地持久化保持独立；登录不会自动同步或覆盖本地数据。
 * - 会话凭据只存在浏览器 Cookie（HttpOnly）/桌面主进程会话，本 store 不持久化会话/用户信息。
 * - 平台请求 401 统一转为 session-expired：取消旧读取、清空在线对象与 capabilities、
 *   保留按用户隔离的草稿、暂停写操作，同一失效周期只提示一次；403 仅失效当前项目权限并重拉。
 * - 草稿：localStorage 保存轻量信封元数据与待确认提交，IndexedDB 保存大快照（按基准 rev 缓存）；
 *   写入返回可判定结果，失败不更新 savedAt；带 revision 的乐观锁避免双标签静默覆盖。
 * - 切换用户、项目或协作线时取消旧读取并丢弃迟到结果；会话结束后由工作台按运行环境决定去向。
 */
import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import {
  ApiError,
  desktopPlatformBridge,
  getApiBase,
  isApiError,
  setDesktopPlatformBase,
  setForbiddenHandler,
  setUnauthorizedHandler,
  syncDesktopPlatformConfig,
  type ApiFieldError,
  type DesktopPlatformTestResult,
} from '@/api/http'
import { platformApi } from '@/api/platform'
import type {
  LineView,
  MeResponse,
  MetaResponse,
  ProfileUpdate,
  ProjectCreatedResponse,
  ProjectView,
  WorkspaceView,
} from '@/api/types'
import { exclusive } from '@/storage/exclusive'
import { idbDel, idbGet, idbPut, type StorageFailure } from '@/storage/idb'
import { useUi } from '@/stores/ui'

const SELECTION_KEY = 'specferry.platform.selection.v1'
const DRAFT_PREFIX = 'specferry-draft.'
const DRAFT_ENVELOPE_SUFFIX = '.envelope.v2'
const DRAFT_FORMAT = 'sf-draft-envelope.v2' as const
const DRAFT_SLOT_MARK = '.slot.'

export interface PlatformErrorInfo {
  code: string
  message: string
  traceId: string
  status: number
  at: string
  detail: string
  /** 422 等校验错误的字段级明细（field / code / message） */
  errors?: ApiFieldError[]
  timeout: boolean
  network: boolean
  aborted: boolean
}

/** 把任意错误收敛为界面可展示的信息（保留 code/traceId 供复制排查）。 */
export function platformErrorInfo(err: unknown): PlatformErrorInfo {
  if (isApiError(err)) {
    return {
      code: err.code,
      message: err.message,
      traceId: err.traceId,
      status: err.status,
      at: new Date().toISOString(),
      detail: err.detail,
      errors: err.errors,
      timeout: err.timeout,
      network: err.network,
      aborted: err.aborted,
    }
  }
  const message = err instanceof Error ? err.message : String(err)
  return {
    code: 'ERROR',
    message,
    traceId: '',
    status: 0,
    at: new Date().toISOString(),
    detail: message,
    timeout: false,
    network: false,
    aborted: false,
  }
}

export function makeLocalError(code: string, message: string): PlatformErrorInfo {
  return {
    code,
    message,
    traceId: '',
    status: 0,
    at: new Date().toISOString(),
    detail: message,
    timeout: false,
    network: false,
    aborted: false,
  }
}

interface SavedSelection {
  projectId?: string
  lineId?: string
}

/* ---------------- 草稿（W02 / F22） ---------------- */

export interface DraftConflictInfo {
  revision: number
  savedAt: string
  writerId: string
}

export interface DraftSaveResult {
  storage?: DraftEnvelopeRecord['storage']
  fallback?: StorageFailure
  ok: boolean
  error?: string
  savedAt?: string
  revision?: number
  conflict?: DraftConflictInfo
}

export interface DraftEnvelopeInput {
  projectId: string
  lineId: string
  baseRev: number
  /** 轻量草稿元数据（版本、基准 rootHash、needsRefresh 等） */
  meta: Record<string, unknown>
  /** 大体积数据（baseObjects / edits 等），写入 IndexedDB */
  heavy?: unknown
  /** 待确认提交与请求签名（同时写 localStorage 与 IDB 备份） */
  pending?: unknown
}

export interface DraftEnvelopeRecord {
  version: number
  revision: number
  savedAt: string
  writerId: string
  projectId: string
  lineId: string
  baseRev: number
  meta: Record<string, unknown>
  heavy: unknown
  pending: unknown
  storage: 'idb+ls' | 'ls-only'
  heavyMissing: boolean
  slot?: string
}

export interface DraftLoadResult {
  record: DraftEnvelopeRecord | null
  error?: string
}

export interface DraftSlotInfo {
  slot: string
  savedAt: string
  revision: number
  writerId: string
}

interface StoredEnvelopeMeta {
  format: typeof DRAFT_FORMAT
  version: 2
  revision: number
  savedAt: string
  writerId: string
  projectId: string
  lineId: string
  baseRev: number
  meta: Record<string, unknown>
  pending: unknown
  heavyRef: string | null
  heavy?: unknown
  slot?: string
}

export interface DraftWriteOptions {
  /** 期望的现有草稿版本（乐观锁）；未提供时以调用时读取的版本为准 */
  expectedRevision?: number
  /** 另存为独立草稿槽（不覆盖主草稿，独立校验版本） */
  slot?: string
  /** 显式强制覆盖（仅用户确认后使用） */
  force?: boolean
}

export type RefreshContextStatus = 'ok' | 'partial' | 'cancelled' | 'timeout' | 'failed'

export interface RefreshContextResult {
  status: RefreshContextStatus
  ok: boolean
  failures: PlatformErrorInfo[]
  message: string
}

export interface RefreshLinesResult {
  ok: boolean
  lines: LineView[]
  error?: PlatformErrorInfo
}

export interface DesktopPlatformState {
  available: boolean
  configured: boolean
  baseUrl: string
}

let writerSequence = 0
function getWriterId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  writerSequence += 1
  return `writer-${Date.now().toString(36)}-${writerSequence}-${Math.random().toString(36).slice(2, 8)}`
}
const TAB_WRITER_ID = getWriterId()

function newRequestId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  return `req-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`
}

export const usePlatform = defineStore('platform', () => {
  const ui = useUi()

  const meta = ref<MetaResponse | null>(null)
  const serverStatus = ref<'unknown' | 'ok' | 'down'>('unknown')
  const serverError = ref('')
  const authChecked = ref(false)
  const user = ref<MeResponse | null>(null)
  const projects = ref<ProjectView[]>([])
  /** 空间目录（服务端真实数据；读取失败时回退项目聚合，见 workspaces computed）。 */
  const workspaceDir = ref<WorkspaceView[]>([])
  const projectId = ref('')
  const lines = ref<LineView[]>([])
  const lineId = ref('')
  const capabilities = ref<string[]>([])
  const capsProjectId = ref('')
  /** 进行中的写请求/待确认提交计数（用于连接状态提示） */
  const pending = ref(0)
  const lastError = ref<PlatformErrorInfo | null>(null)

  /** 会话状态（W05 / F09）：active 正常、expired 已失效待重新登录、unknown 未确认/未登录 */
  const sessionState = ref<'active' | 'expired' | 'unknown'>('unknown')
  const sessionExpired = computed(() => sessionState.value === 'expired')
  const pausedWrites = computed(() => sessionState.value === 'expired')
  /** 最近一次上下文/权限刷新存在失败项时标记旧权限已过期（避免旧权限与新错误并存） */
  const contextStale = ref(false)

  /** 桌面端平台连接状态（D06） */
  const desktopPlatform = ref<DesktopPlatformState>({
    available: false,
    configured: false,
    baseUrl: '',
  })

  /** 读取代次：每次切换上下文/账号递增，旧响应凭 token 判定丢弃。 */
  let epoch = 0
  let readController: AbortController | null = null
  let expiredNotified = false
  let forbiddenRefreshInFlight = false

  const isOnline = computed(() => !!user.value && sessionState.value !== 'expired')
  const accountName = computed(() => {
    const name = user.value?.displayName?.trim()
    return !name || /^[?？�]+$/u.test(name) ? user.value?.username || '账号' : name
  })

  async function updateProfile(input: ProfileUpdate): Promise<void> {
    const account = user.value
    if (!isOnline.value || !account || account.userId !== input.expectedUserId) {
      throw new Error('当前账号已变更，请重新打开个人信息。')
    }
    const saved = await platformApi.updateProfile(input)
    if (!isOnline.value || user.value !== account || saved.userId !== account.userId) {
      throw new Error('会话已变更，请刷新后确认个人信息。')
    }
    // 保留会话对象，避免资料更新触发工作台的账号切换逻辑。
    account.displayName = saved.displayName
    account.avatar = saved.avatar
    account.email = saved.email
  }
  const connection = computed<'local' | 'online' | 'offline'>(() => {
    if (serverStatus.value === 'down') return 'offline'
    return isOnline.value ? 'online' : 'local'
  })
  const connectionLabel = computed(() => {
    if (sessionState.value === 'expired') return '会话已过期'
    const base = connection.value === 'online' ? '在线' : connection.value === 'offline' ? '断线' : '本地模式'
    return pending.value > 0 ? `${base} · 有待提交修改` : base
  })
  const currentProject = computed(
    () => projects.value.find((p) => p.projectId === projectId.value) ?? null,
  )
  const currentLine = computed(() => lines.value.find((l) => l.lineId === lineId.value) ?? null)
  /** 当前运行形态是否允许登录（桌面端需先配置并连通团队服务） */
  const desktopRuntime = (() => {
    try {
      return typeof window !== 'undefined' && !!desktopApiAvailable()
    } catch {
      return false
    }
  })()
  const loginAvailable = computed(
    () => !desktopRuntime || (desktopPlatform.value.available && desktopPlatform.value.configured),
  )

  function desktopApiAvailable(): boolean {
    return !!desktopPlatformBridge()
  }

  function selectionStorageKey(): string {
    return `${SELECTION_KEY}.${encodeURIComponent(getApiBase())}`
  }

  function readSelection(): SavedSelection {
    try {
      const raw = localStorage.getItem(selectionStorageKey())
      if (!raw) return {}
      const parsed = JSON.parse(raw) as unknown
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {}
      const obj = parsed as Record<string, unknown>
      return {
        projectId: typeof obj.projectId === 'string' ? obj.projectId : undefined,
        lineId: typeof obj.lineId === 'string' ? obj.lineId : undefined,
      }
    } catch {
      return {}
    }
  }

  function resetRead(): { token: number; controller: AbortController } {
    epoch++
    readController?.abort()
    const controller = new AbortController()
    readController = controller
    return { token: epoch, controller }
  }

  function markServerOk(): void {
    serverStatus.value = 'ok'
    serverError.value = ''
  }

  function recordError(err: unknown, opts: { silent?: boolean } = {}): PlatformErrorInfo {
    const info = platformErrorInfo(err)
    if (info.aborted) return info
    if (info.network || info.timeout || info.status === 0) {
      serverStatus.value = 'down'
      serverError.value = info.message
    } else {
      // 收到服务端 HTTP 响应说明可达（含 4xx/5xx 业务或网关错误）
      markServerOk()
    }
    lastError.value = info
    if (!opts.silent) {
      ui.toast(`${info.code}：${info.message}${info.traceId ? ' · traceId ' + info.traceId : ''}`)
    }
    return info
  }

  function saveSelection(): void {
    try {
      localStorage.setItem(
        selectionStorageKey(),
        JSON.stringify({ projectId: projectId.value, lineId: lineId.value }),
      )
    } catch {
      /* 无痕/配额异常忽略，仅内存态生效 */
    }
  }

  function clearSelection(): void {
    try {
      localStorage.removeItem(selectionStorageKey())
    } catch {
      /* ignore */
    }
  }

  function clearContext(): void {
    projects.value = []
    workspaceDir.value = []
    projectId.value = ''
    lines.value = []
    lineId.value = ''
    capabilities.value = []
    capsProjectId.value = ''
  }

  /* ---------------- 会话失效 / 权限刷新 ---------------- */

  /** 平台请求 401：进入过期态（同一周期只提示一次，不自动重发任何写请求）。 */
  function handleUnauthorized(): void {
    if (sessionState.value === 'expired') return
    if (!user.value) return // 未登录（本地模式）不视为会话过期
    sessionState.value = 'expired'
    authChecked.value = true
    resetRead()
    clearContext()
    pending.value = 0
    contextStale.value = false
    markServerOk()
    const info = makeLocalError('SESSION_EXPIRED', '会话已过期，请重新登录')
    lastError.value = info
    if (!expiredNotified) {
      expiredNotified = true
      ui.toast('会话已过期，请重新登录。未提交的草稿仍保留在本机。')
    }
  }

  /** 平台请求 403：仅失效当前项目权限并重新拉取 capabilities，不标记会话失效。 */
  function handleForbidden(): void {
    if (!user.value || sessionState.value === 'expired') return
    capabilities.value = []
    capsProjectId.value = ''
    const pid = projectId.value
    if (!pid || forbiddenRefreshInFlight) return
    forbiddenRefreshInFlight = true
    void (async () => {
      try {
        const res = await platformApi.capabilities(pid)
        if (projectId.value === pid && user.value && sessionState.value !== 'expired') {
          capabilities.value = res.actions
          capsProjectId.value = pid
          markServerOk()
        }
      } catch {
        /* 保持已失效状态；capabilities 端点 403 不再触发处理器，避免循环 */
      } finally {
        forbiddenRefreshInFlight = false
      }
    })()
  }

  setUnauthorizedHandler(() => handleUnauthorized())
  setForbiddenHandler(() => handleForbidden())

  /* ---------------- 上下文加载 ---------------- */

  interface LoadStepResult {
    failures: PlatformErrorInfo[]
    succeeded: number
    cancelled: boolean
  }

  /** 打开项目上下文：先清空旧项目数据，再并行拉协作线列表与权限；返回失败项供调用方汇总。 */
  async function openProject(
    pid: string,
    preferredLineId: string | undefined,
    token: number,
    controller: AbortController,
  ): Promise<LoadStepResult> {
    if (projectId.value !== pid) {
      lines.value = []
      lineId.value = ''
      capabilities.value = []
      capsProjectId.value = ''
    }
    projectId.value = pid
    saveSelection()
    const [linesResult, capsResult] = await Promise.allSettled([
      platformApi.listLines(pid, controller.signal),
      platformApi.capabilities(pid, controller.signal),
    ])
    const sessionExpiredNow = sessionState.value === 'expired'
    if (token !== epoch) {
      return { failures: sessionExpiredNow && lastError.value ? [lastError.value] : [], succeeded: 0, cancelled: !sessionExpiredNow }
    }
    const failures: PlatformErrorInfo[] = []
    let succeeded = 0
    if (linesResult.status === 'fulfilled') {
      lines.value = linesResult.value
      const target =
        lines.value.find((l) => l.lineId === preferredLineId)?.lineId ??
        lines.value[0]?.lineId ??
        ''
      lineId.value = target
      saveSelection()
      touchRecent(pid)
      markServerOk()
      succeeded++
    } else {
      lines.value = []
      lineId.value = ''
      const err = linesResult.reason
      if (!(isApiError(err) && err.aborted)) {
        const info = isApiError(err) && err.status === 401 ? platformErrorInfo(err) : recordError(err, { silent: true })
        if (sessionState.value !== 'expired') failures.push(info)
      }
    }
    if (capsResult.status === 'fulfilled') {
      capabilities.value = capsResult.value.actions
      capsProjectId.value = pid
      markServerOk()
      succeeded++
    } else {
      capabilities.value = []
      capsProjectId.value = ''
      const err = capsResult.reason
      if (!(isApiError(err) && err.aborted)) {
        const info = isApiError(err) && err.status === 401 ? platformErrorInfo(err) : recordError(err, { silent: true })
        if (sessionState.value !== 'expired') failures.push(info)
      }
    }
    if (sessionState.value === 'expired') {
      return { failures: lastError.value ? [lastError.value] : failures, succeeded: 0, cancelled: false }
    }
    if (failures.length) contextStale.value = true
    return { failures, succeeded, cancelled: false }
  }

  async function loadContext(token: number, controller: AbortController): Promise<LoadStepResult> {
    const saved = readSelection()
    let list: ProjectView[]
    try {
      list = await platformApi.listProjects(controller.signal)
    } catch (err) {
      if (sessionState.value === 'expired') {
        return { failures: lastError.value ? [lastError.value] : [platformErrorInfo(err)], succeeded: 0, cancelled: false }
      }
      if (token !== epoch || (isApiError(err) && err.aborted)) {
        return { failures: [], succeeded: 0, cancelled: true }
      }
      const info = recordError(err, { silent: true })
      clearContext()
      contextStale.value = true
      return { failures: [info], succeeded: 0, cancelled: false }
    }
    if (token !== epoch) return { failures: [], succeeded: 0, cancelled: true }
    markServerOk()
    projects.value = list
    // 空间目录非关键路径：失败时保留回退展示，不阻断项目上下文
    void refreshWorkspaces(token, controller.signal)
    const target =
      list.find((p) => p.projectId === saved.projectId)?.projectId ?? list[0]?.projectId ?? ''
    if (!target) {
      projectId.value = ''
      lines.value = []
      lineId.value = ''
      capabilities.value = []
      capsProjectId.value = ''
      contextStale.value = false
      return { failures: [], succeeded: 1, cancelled: false }
    }
    return openProject(target, saved.lineId, token, controller)
  }

  async function checkMeta(token: number, controller: AbortController): Promise<void> {
    try {
      const res = await platformApi.meta(controller.signal)
      if (token !== epoch) return
      if (!res?.name || !res.version || !res.apiVersion) {
        throw new Error('服务地址未返回平台版本信息，请检查 API 地址或代理配置')
      }
      meta.value = res
      markServerOk()
    } catch (err) {
      if (token !== epoch || (isApiError(err) && err.aborted)) return
      const info = platformErrorInfo(err)
      meta.value = null
      serverStatus.value = 'down'
      serverError.value = info.message
      lastError.value = info
    }
  }

  /** 启动：检查 meta 与恢复会话（匿名 401 由路由决定登录入口）。 */
  async function runInit(): Promise<void> {
    const start = epoch
    await refreshDesktopPlatformInfo()
    if (start !== epoch) return
    const { token, controller } = resetRead()
    await checkMeta(token, controller)
    if (token !== epoch) return
    if (serverStatus.value !== 'ok') {
      authChecked.value = true
      return
    }
    try {
      const me = await platformApi.me(controller.signal)
      if (token !== epoch) return
      user.value = me
      sessionState.value = 'active'
      expiredNotified = false
      contextStale.value = false
      markServerOk()
      const res = await loadContext(token, controller)
      if (!res.cancelled && res.failures.length) contextStale.value = true
    } catch (err) {
      if (sessionState.value !== 'expired' && (token !== epoch || (isApiError(err) && err.aborted))) return
      user.value = null
      sessionState.value = 'unknown'
      if (isApiError(err) && err.status === 401) {
        // 服务可用，但用户尚未登录
        markServerOk()
        clearContext()
      } else {
        // 上方已在 L562 重置 sessionState，此处必然非 expired（原条件恒真，化简）
        recordError(err, { silent: true })
        clearContext()
      }
    } finally {
      if (token === epoch) authChecked.value = true
    }
  }

  /** 共享恢复进程（F-02）：路由守卫与 App 启动共用同一次 init，避免重复请求与会话恢复竞态。 */
  let initPromise: Promise<void> | null = null
  function init(): Promise<void> {
    if (!initPromise) initPromise = runInit()
    return initPromise
  }

  // 连接检查不应取消正在进行的登录、会话恢复或项目读取。
  const checkingServer = ref(false)
  async function refreshMeta(): Promise<boolean> {
    if (checkingServer.value) return false
    checkingServer.value = true
    const token = epoch
    try {
      await checkMeta(token, new AbortController())
      return token === epoch && serverStatus.value === 'ok' && !!meta.value
    } finally {
      checkingServer.value = false
    }
  }

  function sessionError(message: string, code = 'SESSION_NOT_ESTABLISHED', traceId = '') {
    return new ApiError({ status: 401, method: 'GET', path: '/v1/auth/me', code, message, traceId })
  }

  async function login(username: string, password: string): Promise<MeResponse> {
    const { token, controller } = resetRead()
    try {
      const account = await platformApi.login({ username: username.trim(), password })
      return await finishLogin(account, token, controller)
    } catch (err) {
      if (token === epoch) {
        authChecked.value = true
        recordError(err, { silent: true })
      }
      throw err
    }
  }

  /**
   * 第三方登录的收尾：服务端 /auth/providers/{code}/login 已建立会话并返回账号，
   * 这里与本地登录共用同一套「回读 me → 确认会话 → 装载上下文」流程。
   */
  async function completeExternalLogin(account: MeResponse): Promise<MeResponse> {
    const { token, controller } = resetRead()
    try {
      return await finishLogin(account, token, controller)
    } catch (err) {
      if (token === epoch) {
        authChecked.value = true
        recordError(err, { silent: true })
      }
      throw err
    }
  }

  /** 登录收尾（本地与第三方共用）：回读当前用户确认会话已保留，再装载项目与权限上下文。 */
  async function finishLogin(
    account: MeResponse,
    token: number,
    controller: AbortController,
  ): Promise<MeResponse> {
    const ensureCurrent = () => {
      if (token !== epoch) {
        throw sessionError('登录期间会话或服务已切换，请确认当前账号后重试', 'LOGIN_INTERRUPTED')
      }
    }
    ensureCurrent()
    // 登录响应只说明密码已通过，回读当前用户才能确认浏览器或桌面端已保留会话。
    let me: MeResponse
    try {
      me = await platformApi.me(controller.signal)
    } catch (err) {
      ensureCurrent()
      if (isApiError(err) && err.status === 401) {
        throw sessionError('账号验证已通过，但会话未生效。请检查站点 Cookie 和代理配置后重试。', 'SESSION_NOT_ESTABLISHED', err.traceId)
      }
      throw err
    }
    ensureCurrent()
    if (!me?.userId || me.userId !== account?.userId) {
      throw sessionError('当前会话与登录账号不一致，请刷新后确认账号。')
    }
    user.value = me
    sessionState.value = 'active'
    authChecked.value = true
    expiredNotified = false
    contextStale.value = false
    lastError.value = null
    markServerOk()
    const res = await loadContext(token, controller)
    ensureCurrent()
    if (res.failures.length) contextStale.value = true
    return me
  }

  /** 本人改密：成功后按响应更新当前账号的强制改密标记（首登拦截随之解除）。 */
  async function changePassword(
    currentPassword: string,
    newPassword: string,
  ): Promise<MeResponse> {
    const account = user.value
    if (!isOnline.value || !account) {
      throw new Error('当前未登录，请重新登录后再修改密码')
    }
    const saved = await platformApi.changePassword({ currentPassword, newPassword })
    if (user.value === account) {
      account.mustChangePassword = saved?.mustChangePassword ?? false
    }
    return saved
  }

  /** 在线状态下刷新项目列表与当前项目上下文；返回结构化结果（成功/部分失败/取消/超时/失败）。 */
  async function refreshContext(): Promise<RefreshContextResult> {
    if (!user.value) {
      return { status: 'cancelled', ok: false, failures: [], message: '当前未登录平台服务端' }
    }
    if (sessionState.value === 'expired') {
      return {
        status: 'failed',
        ok: false,
        failures: lastError.value ? [lastError.value] : [],
        message: '会话已过期，请重新登录后再刷新',
      }
    }
    const { token, controller } = resetRead()
    const prevProject = projectId.value
    const prevLine = lineId.value || undefined
    const saved = prevProject ? { projectId: prevProject, lineId: prevLine } : readSelection()
    let list: ProjectView[]
    try {
      list = await platformApi.listProjects(controller.signal)
    } catch (err) {
      // await 期间 expireSession 可能被并发调用（401 处理），用 computed 判断绕过 TS 对直接比较的过度窄化
      if (sessionExpired.value) {
        const info = lastError.value ?? platformErrorInfo(err)
        return {
          status: 'failed',
          ok: false,
          failures: [info],
          message: '会话已过期，请重新登录',
        }
      }
      if (token !== epoch || (isApiError(err) && err.aborted)) {
        return { status: 'cancelled', ok: false, failures: [], message: '刷新已取消（上下文已切换）' }
      }
      const info = recordError(err, { silent: true })
      clearContext()
      contextStale.value = true
      const status: RefreshContextStatus = info.timeout ? 'timeout' : 'failed'
      return {
        status,
        ok: false,
        failures: [info],
        message: info.timeout ? `刷新项目与权限超时：${info.message}` : `刷新项目与权限失败：${info.message}`,
      }
    }
    // 注意：await 期间 expireSession 可能被并发调用（401 处理），故用 computed 判断而非被窄化的直接比较
    if (sessionExpired.value) {
      const info = lastError.value ?? makeLocalError('SESSION_EXPIRED', '会话已过期，请重新登录')
      return { status: 'failed', ok: false, failures: [info], message: '会话已过期，请重新登录' }
    }
    if (token !== epoch) {
      return { status: 'cancelled', ok: false, failures: [], message: '刷新已取消（上下文已切换）' }
    }
    markServerOk()
    projects.value = list
    pruneRecent()
    await refreshWorkspaces(token, controller.signal)
    if (token !== epoch || sessionExpired.value) {
      return { status: 'cancelled', ok: false, failures: [], message: '刷新已取消' }
    }
    const target =
      list.find((p) => p.projectId === saved.projectId)?.projectId ?? list[0]?.projectId ?? ''
    if (!target) {
      projectId.value = ''
      lines.value = []
      lineId.value = ''
      capabilities.value = []
      capsProjectId.value = ''
      contextStale.value = false
      return { status: 'ok', ok: true, failures: [], message: '已刷新项目与权限' }
    }
    const res = await openProject(target, saved.lineId, token, controller)
    if (sessionExpired.value) {
      const info = lastError.value ?? makeLocalError('SESSION_EXPIRED', '会话已过期，请重新登录')
      return { status: 'failed', ok: false, failures: [info], message: '会话已过期，请重新登录' }
    }
    if (res.cancelled || token !== epoch) {
      return { status: 'cancelled', ok: false, failures: res.failures, message: '刷新已取消（上下文已切换）' }
    }
    if (!res.failures.length) {
      contextStale.value = false
      return { status: 'ok', ok: true, failures: [], message: '已刷新项目与权限' }
    }
    contextStale.value = true
    const timedOut = res.failures.some((f) => f.timeout)
    const status: RefreshContextStatus =
      res.succeeded > 0 ? 'partial' : timedOut ? 'timeout' : 'failed'
    const names = res.failures
      .map((f) => `${f.code}${f.traceId ? ' (traceId ' + f.traceId + ')' : ''}`)
      .join('、')
    const message =
      status === 'partial'
        ? `部分刷新失败：${names}（失败项对应状态已清空或标记过期）`
        : status === 'timeout'
          ? `刷新超时：${names}`
          : `刷新失败：${names}`
    return { status, ok: false, failures: res.failures, message }
  }

  async function selectProject(pid: string): Promise<void> {
    if (!user.value || sessionState.value === 'expired') return
    if (!projects.value.some((p) => p.projectId === pid)) return
    const { token, controller } = resetRead()
    const res = await openProject(pid, undefined, token, controller)
    if (!res.cancelled && !res.failures.length) contextStale.value = false
  }

  function selectLine(lid: string): void {
    if (!lines.value.some((l) => l.lineId === lid)) return
    // 切换协作线：取消旧读取并丢弃迟到结果
    resetRead()
    lineId.value = lid
    saveSelection()
  }

  /* ---------------- 项目中心：最近打开 / 空间目录 / 创建项目（设计 15 第一批） ---------------- */

  interface RecentEntry {
    projectId: string
    at: string
  }
  const RECENT_KEY = 'specferry.platform.recent.v1'
  const RECENT_MAX = 20

  /** 最近记录按实例 + 账号隔离；只保存项目 ID 与打开时间，名称以服务端目录为准。 */
  function recentStorageKey(): string {
    return `${RECENT_KEY}.${encodeURIComponent(getApiBase())}.${encodeURIComponent(user.value?.userId ?? 'anon')}`
  }

  function readRecent(): RecentEntry[] {
    try {
      const raw = localStorage.getItem(recentStorageKey())
      if (!raw) return []
      const parsed = JSON.parse(raw) as unknown
      if (!Array.isArray(parsed)) return []
      return parsed
        .filter(
          (e): e is RecentEntry =>
            !!e &&
            typeof e === 'object' &&
            !Array.isArray(e) &&
            typeof (e as RecentEntry).projectId === 'string' &&
            typeof (e as RecentEntry).at === 'string',
        )
        .slice(0, RECENT_MAX)
    } catch {
      return []
    }
  }

  function saveRecent(list: RecentEntry[]): void {
    try {
      localStorage.setItem(recentStorageKey(), JSON.stringify(list))
    } catch {
      /* 无痕/配额异常忽略，仅内存态生效 */
    }
  }

  function touchRecent(pid: string): void {
    if (!pid) return
    const rest = readRecent().filter((e) => e.projectId !== pid)
    saveRecent([{ projectId: pid, at: new Date().toISOString() }, ...rest].slice(0, RECENT_MAX))
  }

  /** 无权访问 / 已删除的项目自动从最近记录剔除（目录为准）。 */
  function pruneRecent(): void {
    if (!projects.value.length) return
    const visible = new Set(projects.value.map((p) => p.projectId))
    const kept = readRecent().filter((e) => visible.has(e.projectId))
    if (kept.length !== readRecent().length) saveRecent(kept)
  }

  /** 排序后的项目目录：当前项目置顶，其后按最近打开时间，再保持目录顺序。 */
  const orderedProjects = computed<ProjectView[]>(() => {
    const list = projects.value
    if (!list.length) return []
    const rank = new Map(readRecent().map((e, i) => [e.projectId, i]))
    return [...list].sort((a, b) => {
      if (a.projectId === projectId.value) return -1
      if (b.projectId === projectId.value) return 1
      const ra = rank.get(a.projectId)
      const rb = rank.get(b.projectId)
      if (ra !== undefined && rb !== undefined) return ra - rb
      if (ra !== undefined) return -1
      if (rb !== undefined) return 1
      return 0
    })
  })

  /**
   * 空间目录：优先使用服务端 GET /v1/workspaces 返回的真实目录（名称/默认空间/建项权限）；
   * 目录读取失败时回退为从可见项目目录聚合 workspaceId（不编造名称，仅以 ID 标识）。
   */
  const workspaces = computed<
    {
      workspaceId: string
      slug: string
      displayName: string
      isDefault: boolean
      canCreateProject: boolean
      projectCount: number
    }[]
  >(() => {
    const counts = new Map<string, number>()
    for (const p of projects.value) {
      if (!p.workspaceId) continue
      counts.set(p.workspaceId, (counts.get(p.workspaceId) ?? 0) + 1)
    }
    if (workspaceDir.value.length) {
      return workspaceDir.value.map((w) => ({ ...w, projectCount: counts.get(w.workspaceId) ?? 0 }))
    }
    return [...counts.entries()].map(([workspaceId, projectCount]) => ({
      workspaceId,
      slug: '',
      displayName: '',
      isDefault: false,
      canCreateProject: false,
      projectCount,
    }))
  })

  /** 拉取空间目录；失败保留旧目录（界面回退到项目聚合展示），不打断项目上下文加载。 */
  async function refreshWorkspaces(token: number, signal?: AbortSignal): Promise<void> {
    try {
      const dir = await platformApi.listWorkspaces(signal)
      if (token !== epoch || signal?.aborted) return
      workspaceDir.value = dir
    } catch {
      /* 目录读取失败不视为关键路径错误；保留旧目录 */
    }
  }

  interface CreateProjectResult {
    /** 建项请求是否成功（服务端已创建项目与 main 线） */
    created: boolean
    /** 新项目是否已打开为当前上下文 */
    opened: boolean
    projectId?: string
    error?: PlatformErrorInfo
    /** 已创建但下一步未完成时的说明 */
    warning?: string
  }

  /**
   * 创建在线项目：只提交项目资料；成功后刷新目录再选中新项目
   * （selectProject 依赖目录中存在该项目，新项目不能直接交给旧选择器）。
   * 超时/失败不自动重发（后端未声明建项幂等键）。
   */
  async function createProject(input: {
    displayName: string
    slug: string
    workspaceId?: string
  }): Promise<CreateProjectResult> {
    const guard = assertWritable()
    if (guard) return { created: false, opened: false, error: guard }
    const release = beginPending()
    try {
      return await createAndOpen(input)
    } finally {
      release()
    }
  }

  async function createAndOpen(input: {
    displayName: string
    slug: string
    workspaceId?: string
  }): Promise<CreateProjectResult> {
    const owner = user.value?.userId
    const instance = getApiBase()
    const selection = epoch
    const originalProject = projectId.value
    const originalLine = lineId.value
    let created: ProjectCreatedResponse
    try {
      created = await platformApi.createProject({
        slug: input.slug,
        displayName: input.displayName.trim() || input.slug,
        ...(input.workspaceId ? { workspaceId: input.workspaceId } : {}),
      })
    } catch (err) {
      return { created: false, opened: false, error: recordError(err, { silent: true }) }
    }
    if (
      sessionExpired.value ||
      !owner ||
      user.value?.userId !== owner ||
      getApiBase() !== instance
    ) {
      return { created: true, opened: false, warning: '项目已创建，登录状态有变化，请重新加载目录' }
    }
    if (
      selection !== epoch ||
      originalProject !== projectId.value ||
      originalLine !== lineId.value
    ) {
      // 不接管新选择的读取代次；仅补入服务端确认可见的项目。
      try {
        const list = await platformApi.listProjects()
        const row = list.find((p) => p.projectId === created.projectId)
        if (
          row &&
          user.value?.userId === owner &&
          getApiBase() === instance &&
          !sessionExpired.value &&
          !projects.value.some((p) => p.projectId === row.projectId)
        )
          projects.value.push(row)
      } catch {
        /* 目录暂不可用时仍提示创建已完成 */
      }
      return {
        created: true,
        opened: false,
        projectId: created.projectId,
        warning: '项目已创建，已保留当前选择。可在项目菜单打开新项目',
      }
    }
    markServerOk()
    const { token, controller } = resetRead()
    try {
      const list = await platformApi.listProjects(controller.signal)
      if (token !== epoch || sessionExpired.value) {
        return {
          created: true,
          opened: false,
          projectId: created.projectId,
          warning: '项目已创建，上下文刷新未完成，请在项目菜单中重新打开',
        }
      }
      projects.value = list
      pruneRecent()
      markServerOk()
      void refreshWorkspaces(token, controller.signal)
    } catch (err) {
      recordError(err, { silent: true })
      return {
        created: true,
        opened: false,
        projectId: created.projectId,
        warning: '项目已创建，目录刷新失败。请稍后在项目菜单中重试打开',
      }
    }
    if (!projects.value.some((p) => p.projectId === created.projectId)) {
      // 目录里读不到刚建的项目（权限回读延迟等）：保留项目 ID，不由前端自行授予访问
      return {
        created: true,
        opened: false,
        projectId: created.projectId,
        warning: '项目已创建，但暂未出现在项目目录中。请稍后重新加载或联系管理员',
      }
    }
    const res = await openProject(created.projectId, created.defaultLineId, token, controller)
    if (res.cancelled || token !== epoch || sessionExpired.value) {
      return {
        created: true,
        opened: false,
        projectId: created.projectId,
        warning: '项目已创建，上下文切换未完成，请在项目菜单中重新打开',
      }
    }
    if (res.failures.length) {
      contextStale.value = true
      return {
        created: true,
        opened: false,
        projectId: created.projectId,
        warning: '项目已创建，但协作线/权限加载失败。可在项目菜单中重试打开',
      }
    }
    contextStale.value = false
    return { created: true, opened: true, projectId: created.projectId }
  }

  /**
   * 刷新当前项目协作线水位（导入/发布/提交后更新 rev）。
   * 失败时返回 { ok:false, lines:[] }，调用方不得读取缓存 currentLine 声称已确认。
   */
  async function refreshLines(): Promise<RefreshLinesResult> {
    if (!user.value || !projectId.value) {
      return {
        ok: false,
        lines: [],
        error: makeLocalError('NO_CONTEXT', '当前未登录或未选择项目'),
      }
    }
    if (sessionState.value === 'expired') {
      return {
        ok: false,
        lines: [],
        error: makeLocalError('SESSION_EXPIRED', '会话已过期，请重新登录'),
      }
    }
    const pid = projectId.value
    try {
      const res = await platformApi.listLines(pid)
      if (!user.value || projectId.value !== pid || sessionExpired.value) {
        return {
          ok: false,
          lines: [],
          error: makeLocalError('CANCELLED', '上下文已切换，协作线水位未确认'),
        }
      }
      lines.value = res
      if (!res.some((l) => l.lineId === lineId.value)) {
        lineId.value = res[0]?.lineId ?? ''
        saveSelection()
      }
      markServerOk()
      return { ok: true, lines: res }
    } catch (err) {
      const info = platformErrorInfo(err)
      if (!(isApiError(err) && err.aborted) && !(isApiError(err) && err.status === 401)) {
        recordError(err, { silent: true })
      }
      return {
        ok: false,
        lines: [],
        error:
          isApiError(err) && err.status === 401 && lastError.value
            ? lastError.value
            : info,
      }
    }
  }

  async function logout(): Promise<void> {
    if (!user.value) return
    try {
      await platformApi.logout()
    } catch (err) {
      // 会话已失效的 401 视为登出完成；其他错误如实反馈，不伪造成成功
      if (!(isApiError(err) && err.status === 401)) {
        recordError(err)
        throw err
      }
    }
    clearOnlineState()
  }

  function clearOnlineState(): void {
    resetRead()
    user.value = null
    sessionState.value = 'unknown'
    expiredNotified = false
    contextStale.value = false
    clearContext()
    pending.value = 0
    lastError.value = null
    authChecked.value = true
    clearSelection()
  }

  /** 权限判定：仅在线且 capabilities 属于当前项目时生效；未加载视为无权限。 */
  function can(action: string): boolean {
    return (
      !!user.value &&
      sessionState.value !== 'expired' &&
      capsProjectId.value === projectId.value &&
      capabilities.value.includes(action)
    )
  }

  /** 写操作入口守卫（W05）：会话过期时返回明确错误，不发送写请求。 */
  function assertWritable(): PlatformErrorInfo | null {
    if (sessionState.value === 'expired') {
      return makeLocalError('SESSION_EXPIRED', '会话已过期，请重新登录后再操作')
    }
    if (!user.value) {
      return makeLocalError('NOT_AUTHENTICATED', '未登录平台服务端，请先登录')
    }
    return null
  }

  /** 写请求/待确认提交计数（调用方在 finally 中释放，重复调用安全）。 */
  function beginPending(): () => void {
    pending.value++
    let released = false
    return () => {
      if (released) return
      released = true
      pending.value = Math.max(0, pending.value - 1)
    }
  }

  function clearError(): void {
    lastError.value = null
  }

  function remindError(err: unknown): PlatformErrorInfo {
    return recordError(err)
  }

  /* ---------------- 草稿持久化（W02/F22） ---------------- */

  /** 旧版草稿键（兼容旧 localStorage 草稿）；前缀不进入本地备份导出。 */
  function legacyDraftKey(kind: string): string {
    const base = getApiBase()
    return `${DRAFT_PREFIX}${base}|${user.value?.userId ?? 'anon'}|${projectId.value || '-'}|${lineId.value || '-'}|${kind}`
  }

  /** 信封草稿键（可带另存槽）；包含实例/用户/项目/协作线隔离。 */
  function draftStorageKey(kind: string, slot?: string): string {
    const base = `${legacyDraftKey(kind)}${DRAFT_ENVELOPE_SUFFIX}`
    return slot ? `${base}${DRAFT_SLOT_MARK}${encodeURIComponent(slot)}` : base
  }

  function draftIdbKey(
    kind: string,
    baseRev: number,
    suffix: 'heavy' | 'pending',
    slot: string | undefined,
    revision: number,
  ): string {
    const parts = [
      getApiBase(),
      user.value?.userId ?? 'anon',
      projectId.value || '-',
      lineId.value || '-',
      String(baseRev),
      kind,
      slot ?? '-',
      `r${revision}`,
    ].map((p) => encodeURIComponent(p))
    return `sf-draft-${suffix}.v2:${parts.join('|')}`
  }

  function readEnvelopeMeta(key: string): StoredEnvelopeMeta | null {
    try {
      const raw = localStorage.getItem(key)
      if (!raw) return null
      const parsed = JSON.parse(raw) as unknown
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return null
      const o = parsed as Record<string, unknown>
      if (o.format !== DRAFT_FORMAT) return null
      if (typeof o.revision !== 'number' || !Number.isFinite(o.revision)) return null
      return {
        format: DRAFT_FORMAT,
        version: 2,
        revision: o.revision,
        savedAt: typeof o.savedAt === 'string' ? o.savedAt : '',
        writerId: typeof o.writerId === 'string' ? o.writerId : '',
        projectId: typeof o.projectId === 'string' ? o.projectId : '',
        lineId: typeof o.lineId === 'string' ? o.lineId : '',
        baseRev: typeof o.baseRev === 'number' ? o.baseRev : 0,
        meta: o.meta && typeof o.meta === 'object' && !Array.isArray(o.meta) ? (o.meta as Record<string, unknown>) : {},
        pending: o.pending ?? null,
        heavyRef: typeof o.heavyRef === 'string' && o.heavyRef ? o.heavyRef : null,
        ...(Object.prototype.hasOwnProperty.call(o, 'heavy') ? { heavy: o.heavy } : {}),
        ...(typeof o.slot === 'string' ? { slot: o.slot } : {}),
      }
    } catch {
      return null
    }
  }

  /** 同步读取主草稿（或槽位）当前版本号/时间，用于乐观锁与双标签提示。 */
  function draftMeta(kind: string, slot?: string): DraftConflictInfo | null {
    const meta = readEnvelopeMeta(draftStorageKey(kind, slot))
    if (!meta) return null
    return { revision: meta.revision, savedAt: meta.savedAt, writerId: meta.writerId }
  }

  /** 先冻结上下文与 JSON 数据，再进入同源锁。保留 v2 信封和旧 pending 键的读路径。 */
  async function saveDraftEnvelope(
    kind: string,
    input: DraftEnvelopeInput,
    opts: DraftWriteOptions = {},
  ): Promise<DraftSaveResult> {
    if (
      !user.value?.userId ||
      !projectId.value ||
      !lineId.value ||
      input.projectId !== projectId.value ||
      input.lineId !== lineId.value
    ) {
      return { ok: false, error: '草稿上下文缺失或已切换，请重新加载' }
    }
    const { slot, expectedRevision, force } = opts
    const key = draftStorageKey(kind, slot)
    const initial = readEnvelopeMeta(key)
    const expected = expectedRevision ?? initial?.revision ?? 0
    const oldPending =
      initial && draftIdbKey(kind, initial.baseRev, 'pending', slot, initial.revision)
    let data: DraftEnvelopeInput
    try {
      data = JSON.parse(
        JSON.stringify(input, (_, value) => {
          if (
            typeof value === 'function' ||
            typeof value === 'symbol' ||
            (typeof value === 'number' && !Number.isFinite(value)) ||
            value instanceof Map ||
            value instanceof Set
          )
            throw new TypeError()
          return value
        }),
      ) as DraftEnvelopeInput
    } catch {
      return { ok: false, error: '草稿无法转换为 JSON，请检查快照与待确认提交' }
    }
    const bodyKey =
      draftIdbKey(kind, data.baseRev, 'heavy', slot, expected + 1) + ':' + getWriterId()
    const conflictResult = (meta: StoredEnvelopeMeta | null): DraftSaveResult => ({
      ok: false,
      error: '另一标签已更新草稿，未覆盖',
      conflict: {
        revision: meta?.revision ?? 0,
        savedAt: meta?.savedAt ?? '',
        writerId: meta?.writerId ?? '',
      },
    })
    try {
      return await exclusive<DraftSaveResult>(key, async () => {
        const before = localStorage.getItem(key)
        const existing = readEnvelopeMeta(key)
        if (before !== null && !existing) return { ok: false, error: '草稿元数据异常，未覆盖' }
        const current = existing?.revision ?? 0
        if (!force && current !== expected) return conflictResult(existing)
        const revision = current + 1
        const savedAt = new Date().toISOString()
        const pending = data.pending ?? null
        const heavy = data.heavy ?? null
        const fallback = await idbPut(bodyKey, { revision, savedAt, heavy, pending })
        const envelope: StoredEnvelopeMeta = {
          format: DRAFT_FORMAT,
          version: 2,
          revision,
          savedAt,
          writerId: TAB_WRITER_ID,
          projectId: data.projectId,
          lineId: data.lineId,
          baseRev: data.baseRev,
          meta: data.meta ?? {},
          pending,
          heavyRef: fallback ? null : bodyKey,
          ...(fallback ? { heavy } : {}),
          ...(slot ? { slot } : {}),
        }
        try {
          if (localStorage.getItem(key) !== before) {
            if (!fallback) await idbDel(bodyKey)
            return conflictResult(readEnvelopeMeta(key))
          }
          localStorage.setItem(key, JSON.stringify(envelope))
        } catch (error) {
          if (!fallback) await idbDel(bodyKey)
          throw error
        }
        // 每个槽只保留当前版本。发布新指针成功后才回收旧正文与旧版独立备份。
        if (existing?.heavyRef) await idbDel(existing.heavyRef)
        if (oldPending && initial?.revision === current) await idbDel(oldPending)
        return {
          ok: true,
          savedAt,
          revision,
          storage: fallback ? 'ls-only' : 'idb+ls',
          fallback: fallback ?? undefined,
        }
      })
    } catch (error) {
      return {
        ok: false,
        error:
          (error as DOMException)?.name === 'QuotaExceededError'
            ? '本地存储配额不足，请下载草稿备份'
            : '本地存储不可用，请下载草稿备份',
      }
    }
  }

  async function loadDraftEnvelope(
    kind: string,
    opts: { slot?: string } = {},
  ): Promise<DraftLoadResult> {
    const { slot } = opts
    const key = draftStorageKey(kind, slot)
    const initial = readEnvelopeMeta(key)
    const pendingKey =
      initial && draftIdbKey(kind, initial.baseRev, 'pending', slot, initial.revision)
    return exclusive<DraftLoadResult>(key, async () => {
      const meta = readEnvelopeMeta(key)
      if (!meta) return { record: null }
      let pending = meta.pending ?? null
      let combined = false
      let heavy: unknown = null
      let heavyMissing = false
      if (meta.heavyRef) {
        try {
          const stored = await idbGet<{ revision?: number; heavy?: unknown; pending?: unknown }>(
            meta.heavyRef,
          )
          if (
            stored &&
            stored.revision === meta.revision &&
            Object.prototype.hasOwnProperty.call(stored, 'heavy')
          ) {
            combined = 'pending' in stored
            pending ??= stored.pending ?? null
            heavy = stored.heavy
          } else {
            heavyMissing = true
          }
        } catch {
          heavyMissing = true
        }
      } else if (Object.prototype.hasOwnProperty.call(meta, 'heavy')) {
        heavy = meta.heavy
      } else {
        heavyMissing = true
      }
      if (!combined && pending === null && pendingKey && initial?.revision === meta.revision) {
        try {
          const backup = await idbGet<{ pending?: unknown }>(pendingKey)
          if (backup && backup.pending !== null && backup.pending !== undefined)
            pending = backup.pending
        } catch {
          /* ignore */
        }
      }
      return {
        record: {
          version: 2,
          revision: meta.revision,
          savedAt: meta.savedAt,
          writerId: meta.writerId,
          projectId: meta.projectId,
          lineId: meta.lineId,
          baseRev: meta.baseRev,
          meta: meta.meta,
          heavy,
          pending,
          storage: meta.heavyRef ? 'idb+ls' : 'ls-only',
          heavyMissing,
          ...(slot ? { slot } : {}),
        },
      }
    }).catch(() => ({ record: null, error: '无法读取本地草稿，请稍后重试' }))
  }

  /** 列出当前上下文已另存的草稿副本槽位。 */
  function listDraftSlots(kind: string): DraftSlotInfo[] {
    try {
      const prefix = `${draftStorageKey(kind)}${DRAFT_SLOT_MARK}`
      const out: DraftSlotInfo[] = []
      for (let i = 0; i < localStorage.length; i++) {
        const k = localStorage.key(i)
        if (!k || !k.startsWith(prefix)) continue
        const meta = readEnvelopeMeta(k)
        if (!meta) continue
        let slot = k.slice(prefix.length)
        try {
          slot = decodeURIComponent(slot)
        } catch {
          /* keep raw */
        }
        out.push({
          slot,
          savedAt: meta.savedAt,
          revision: meta.revision,
          writerId: meta.writerId,
        })
      }
      return out.sort((a, b) => b.savedAt.localeCompare(a.savedAt))
    } catch {
      return []
    }
  }

  /** 通用字符串草稿保存（旧接口，更新为可判定结果：失败不返回 savedAt）。 */
  function saveDraft(kind: string, text: string): DraftSaveResult {
    const savedAt = new Date().toISOString()
    try {
      localStorage.setItem(legacyDraftKey(kind), text)
      return { ok: true, savedAt }
    } catch (err) {
      const detail = err instanceof Error ? err.message : String(err)
      return { ok: false, error: `本地存储写入失败：${detail || '写入被拒绝'}` }
    }
  }

  function loadDraft(kind: string): string {
    try {
      return localStorage.getItem(legacyDraftKey(kind)) ?? ''
    } catch {
      return ''
    }
  }

  /** 仅清理旧版原始草稿键（迁移到信封后调用，避免误删新信封）。 */
  function clearLegacyDraft(kind: string): void {
    try {
      localStorage.removeItem(legacyDraftKey(kind))
    } catch {
      /* ignore */
    }
  }

  function clearDraft(kind: string, opts: { slot?: string } = {}): void {
    const key = draftStorageKey(kind, opts.slot)
    const meta = readEnvelopeMeta(key)
    try {
      localStorage.removeItem(key)
    } catch {
      return
    }
    if (!opts.slot) {
      try {
        localStorage.removeItem(legacyDraftKey(kind))
      } catch {
        /* ignore */
      }
    }
    if (meta?.heavyRef) void idbDel(meta.heavyRef)
    if (meta) {
      void idbDel(draftIdbKey(kind, meta.baseRev, 'pending', opts.slot, meta.revision))
    }
  }

  /* ---------------- 桌面端平台连接（D06） ---------------- */

  async function refreshDesktopPlatformInfo(): Promise<DesktopPlatformState> {
    const bridge = desktopPlatformBridge()
    if (!bridge) {
      desktopPlatform.value = { available: false, configured: false, baseUrl: '' }
      return desktopPlatform.value
    }
    desktopPlatform.value = { ...desktopPlatform.value, available: true }
    const info = await syncDesktopPlatformConfig()
    if (info) {
      desktopPlatform.value = {
        available: true,
        configured: info.configured,
        baseUrl: info.baseUrl,
      }
    }
    return desktopPlatform.value
  }

  function resetForInstanceSwitch(): void {
    initPromise = null
    resetRead()
    clearOnlineState()
    meta.value = null
    serverStatus.value = 'unknown'
    serverError.value = ''
    authChecked.value = false
    lastError.value = null
    contextStale.value = false
    sessionState.value = 'unknown'
    expiredNotified = false
    pending.value = 0
  }

  /** 配置桌面端团队服务地址；切换实例时清理在线会话/上下文，草稿与映射按键位天然隔离。 */
  async function configureDesktop(
    baseUrl: string,
  ): Promise<{ ok: boolean; baseUrl?: string; error?: string }> {
    const bridge = desktopPlatformBridge()
    if (!bridge) return { ok: false, error: '当前运行环境不支持桌面端平台连接' }
    const url = baseUrl.trim()
    if (!url) return { ok: false, error: '请填写团队服务地址（如 https://team.example.com/api）' }
    try {
      const res = await bridge.configure(url)
      if (!res.ok) return { ok: false, error: res.error || '配置团队服务失败' }
      const effective = (res.baseUrl || url).trim()
      clearSelection()
      setDesktopPlatformBase(effective, true)
      desktopPlatform.value = { available: true, configured: true, baseUrl: effective }
      resetForInstanceSwitch()
      initPromise = null
      await init()
      return { ok: true, baseUrl: effective }
    } catch (err) {
      return { ok: false, error: err instanceof Error ? err.message : String(err) }
    }
  }

  /** 桌面端连接检测：依次验证 meta / me / CSRF。 */
  async function testDesktopConnection(): Promise<DesktopPlatformTestResult> {
    const bridge = desktopPlatformBridge()
    if (!bridge) {
      return {
        ok: false,
        steps: { meta: false, me: false, csrfCookie: false },
        error: '当前运行环境不支持桌面端平台连接',
      }
    }
    try {
      return await bridge.test()
    } catch (err) {
      return {
        ok: false,
        steps: { meta: false, me: false, csrfCookie: false },
        error: err instanceof Error ? err.message : String(err),
      }
    }
  }

  // 供外部生成 requestId 的辅助
  const newRequestKey = newRequestId

  return {
    // state
    meta,
    serverStatus,
    serverError,
    authChecked,
    user,
    projects,
    projectId,
    lines,
    lineId,
    capabilities,
    capsProjectId,
    pending,
    lastError,
    sessionState,
    contextStale,
    desktopPlatform,
    // getters
    isOnline,
    accountName,
    sessionExpired,
    pausedWrites,
    loginAvailable,
    connection,
    connectionLabel,
    currentProject,
    currentLine,
    // actions
    init,
    checkingServer,
    refreshMeta,
    refreshContext,
    login,
    completeExternalLogin,
    changePassword,
    updateProfile,
    logout,
    selectProject,
    selectLine,
    refreshLines,
    // 项目中心：最近打开 / 空间目录 / 创建项目
    orderedProjects,
    workspaces,
    createProject,
    can,
    assertWritable,
    beginPending,
    clearError,
    remindError,
    // drafts
    draftStorageKey,
    draftMeta,
    saveDraftEnvelope,
    loadDraftEnvelope,
    listDraftSlots,
    saveDraft,
    loadDraft,
    clearDraft,
    clearLegacyDraft,
    // desktop platform connection
    refreshDesktopPlatformInfo,
    configureDesktop,
    testDesktopConnection,
    newRequestKey,
  }
})
