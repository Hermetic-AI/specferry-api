/**
 * 成员站在线状态（D4–D5 / W04 / W09 / F15）：项目站点摘要列表、按需站点详情与历史分页、
 * 发布上下文校验与轮询、文档内容预览与 READY 版本回滚。
 *
 * - 列表只调用 listSites 渲染摘要；仅当选中站点时读取该站点详情，避免 N+1 首屏读取。
 * - 按站点隔离错误，单站失败不影响其他站；详情/轮询使用代次控制，旧响应不会覆盖新状态。
 * - 发布/回滚提交前重新读取站点详情，与弹窗捕获的不可变上下文比较；变化或读取失败时中止，
 *   不发送写请求；成功后区分已排队 / 正在构建 / 已构建就绪 / 正在提供服务。
 * - 建站携带客户端幂等键（Idempotency-Key），超时/不确定错误先按 slug 回查列表，避免重复创建。
 */
import { computed, ref, watch } from 'vue'
import { defineStore } from 'pinia'
import { isApiError } from '@/api/http'
import { platformApi } from '@/api/platform'
import type { DocRelease, DocSite, DocSiteDetail } from '@/api/types'
import {
  makeLocalError,
  platformErrorInfo,
  usePlatform,
  type PlatformErrorInfo,
} from '@/stores/platform'
import { useUi } from '@/stores/ui'
import { uuidV4 } from '@/utils/onlineEdit'

const POLL_INTERVAL_MS = 2000
const POLL_TIMEOUT_MS = 60_000
const RELEASE_PAGE_SIZE = 10

export interface PollState {
  siteId: string
  releaseId: string
  projectId: string
  startedAt: number
}

export interface PollNotice {
  siteId: string
  releaseId: string
  kind: 'info' | 'done' | 'timeout' | 'failed'
  text: string
}

/** 发布/回滚弹窗捕获的不可变站点上下文（W04） */
export interface SiteContextSnapshot {
  siteId: string
  projectId: string
  lineId: string
  currentReleaseId: string | null
  lockVersion: number
  targetRev: number
  capturedAt: string
}

/** 发布成功后的准确阶段描述：不把已排队说成已上线 */
export interface ReleaseOutcome {
  state: string
  queued: boolean
  building: boolean
  ready: boolean
  serving: boolean
  label: string
}

export type ReleaseFailReason =
  | 'cancelled'
  | 'read-failed'
  | 'conflict'
  | 'timeout-unknown'
  | 'not-ready'
  | 'no-change'
  | 'no-context'
  | 'no-permission'
  | 'failed'

export type ReleaseActionResult =
  | {
      ok: true
      release?: DocRelease
      outcome?: ReleaseOutcome
      recovered?: boolean
      site?: DocSite
    }
  | {
      ok: false
      reason: 'context-changed'
      previous: SiteContextSnapshot
      current: SiteContextSnapshot
      message: string
    }
  | {
      ok: false
      reason: Exclude<ReleaseFailReason, 'context-changed'>
      error?: PlatformErrorInfo
      message?: string
    }

function isActiveState(state: string): boolean {
  return state === 'QUEUED' || state === 'BUILDING'
}

function isAmbiguousError(info: PlatformErrorInfo): boolean {
  return (
    info.timeout ||
    info.network ||
    info.status === 0 ||
    info.status >= 500 ||
    info.code === 'INVALID_JSON' ||
    info.code.startsWith('HTTP_')
  )
}

function dedupeSites(list: DocSite[]): DocSite[] {
  const seen = new Set<string>()
  const out: DocSite[] = []
  for (const site of list) {
    if (!site || typeof site.siteId !== 'string' || seen.has(site.siteId)) continue
    seen.add(site.siteId)
    out.push(site)
  }
  return out
}

/** 按 releaseId 去重且保持服务端顺序，避免历史分页重复/漏项。 */
function dedupeReleases(list: DocRelease[]): DocRelease[] {
  const seen = new Set<string>()
  const out: DocRelease[] = []
  for (const rel of list ?? []) {
    if (!rel || typeof rel.releaseId !== 'string' || seen.has(rel.releaseId)) continue
    seen.add(rel.releaseId)
    out.push(rel)
  }
  return out
}

export function releaseOutcome(release: DocRelease, site: DocSite | null): ReleaseOutcome {
  const state = String(release.state || '')
  if (state === 'READY') {
    const serving = !!site && site.currentReleaseId === release.releaseId
    return {
      state,
      queued: false,
      building: false,
      ready: true,
      serving,
      label: serving
        ? '已构建就绪，正在提供服务'
        : `已构建就绪，但尚未成为站点当前版本（当前 ${site?.currentReleaseId ?? '无'}）`,
    }
  }
  if (state === 'QUEUED') {
    return { state, queued: true, building: false, ready: false, serving: false, label: '已排队，等待构建' }
  }
  if (state === 'BUILDING') {
    return { state, queued: false, building: true, ready: false, serving: false, label: '正在构建' }
  }
  if (state === 'FAILED') {
    return {
      state,
      queued: false,
      building: false,
      ready: false,
      serving: false,
      label: `构建失败${release.error ? '：' + release.error : ''}`,
    }
  }
  return {
    state,
    queued: false,
    building: false,
    ready: false,
    serving: false,
    label: `状态 ${state || '未知'}`,
  }
}

export const usePlatformDocs = defineStore('platformDocs', () => {
  const platform = usePlatform()
  const ui = useUi()

  const sites = ref<DocSite[]>([])
  const details = ref<Record<string, DocSiteDetail>>({})
  const detailLoading = ref<Record<string, boolean>>({})
  const detailErrors = ref<Record<string, PlatformErrorInfo>>({})
  const loadedProjectId = ref('')
  const loading = ref(false)
  const error = ref<PlatformErrorInfo | null>(null)
  const selectedSiteId = ref('')

  const releasePage = ref(1)

  const polling = ref<PollState | null>(null)
  const pollNotice = ref<PollNotice | null>(null)

  const contents = ref<Record<string, unknown>>({})
  const contentErrors = ref<Record<string, PlatformErrorInfo>>({})
  const contentLoadingSiteId = ref('')

  const creatingSite = ref(false)
  const releasing = ref(false)
  const rollingBack = ref(false)

  let loadSeq = 0
  let projectGen = 0
  let contentSeq = 0
  let pollSeq = 0
  let pollTimer: ReturnType<typeof setTimeout> | undefined
  let listController: AbortController | null = null
  let detailApplySeq = 0
  const detailTokens = new Map<string, number>()
  const pollSiteTokens = new Map<string, number>()
  const latestAppliedSeq = new Map<string, number>()

  const selectedSite = computed<DocSite | null>(() => {
    const sid = selectedSiteId.value
    return details.value[sid]?.site ?? sites.value.find((s) => s.siteId === sid) ?? null
  })
  const selectedDetail = computed<DocSiteDetail | null>(
    () => details.value[selectedSiteId.value] ?? null,
  )
  const selectedDetailLoading = computed(() => !!detailLoading.value[selectedSiteId.value])
  const selectedDetailError = computed<PlatformErrorInfo | null>(
    () => detailErrors.value[selectedSiteId.value] ?? null,
  )
  /** 全部发布记录（按新到旧展示，按 releaseId 去重） */
  const orderedReleases = computed<DocRelease[]>(() => {
    const list = selectedDetail.value?.releases ?? []
    return [...list].reverse()
  })
  const servingRelease = computed(() => {
    const site = selectedSite.value
    if (!site?.currentReleaseId || site.projectId !== platform.projectId || selectedDetailLoading.value ||
        selectedDetailError.value || selectedDetail.value?.site.currentReleaseId !== site.currentReleaseId) return null
    return orderedReleases.value.find(r => r.releaseId === site.currentReleaseId &&
      r.siteId === site.siteId && r.projectId === site.projectId && r.state === 'READY') ?? null
  })
  const releaseTotal = computed(() => orderedReleases.value.length)
  const releasePageCount = computed(() =>
    Math.max(1, Math.ceil(releaseTotal.value / RELEASE_PAGE_SIZE)),
  )
  const safeReleasePage = computed(() =>
    Math.min(Math.max(1, releasePage.value), releasePageCount.value),
  )
  /** 当前页发布记录（稳定页码，去重、不漏项） */
  const pagedReleases = computed<DocRelease[]>(() => {
    const start = (safeReleasePage.value - 1) * RELEASE_PAGE_SIZE
    return orderedReleases.value.slice(start, start + RELEASE_PAGE_SIZE)
  })
  const releasePageSize = RELEASE_PAGE_SIZE
  const selectedContent = computed<unknown>(() => contents.value[selectedSiteId.value])
  const selectedContentError = computed<PlatformErrorInfo | null>(
    () => contentErrors.value[selectedSiteId.value] ?? null,
  )
  const activePolling = computed<PollState | null>(() => polling.value)
  const activeNotice = computed<PollNotice | null>(() => {
    const n = pollNotice.value
    return n && n.siteId === selectedSiteId.value ? n : null
  })

  function applyDetail(detail: DocSiteDetail): void {
    if (detail.site.projectId !== platform.projectId || detail.site.audience !== 'MEMBERS') return
    if (details.value[detail.site.siteId]?.site.currentReleaseId !== detail.site.currentReleaseId)
      clearContent(detail.site.siteId)
    const normalized: DocSiteDetail = {
      site: detail.site,
      releases: dedupeReleases(detail.releases),
    }
    details.value = { ...details.value, [detail.site.siteId]: normalized }
    const idx = sites.value.findIndex((s) => s.siteId === detail.site.siteId)
    if (idx >= 0) {
      const next = sites.value.slice()
      next[idx] = detail.site
      sites.value = next
    } else {
      sites.value = [...sites.value, detail.site]
    }
  }

  function stopPollTimer(): void {
    if (pollTimer !== undefined) {
      clearTimeout(pollTimer)
      pollTimer = undefined
    }
  }

  /** 停止轮询（离开页面/切换项目/关闭弹窗时调用）；保留已产生的提示文案由 reset 清除。 */
  function stopPolling(): void {
    pollSeq++
    stopPollTimer()
    polling.value = null
  }

  function clearContent(siteId: string): void {
    if (Object.hasOwn(contents.value, siteId)) {
      const next = { ...contents.value }
      delete next[siteId]
      contents.value = next
    }
    if (Object.hasOwn(contentErrors.value, siteId)) {
      const next = { ...contentErrors.value }
      delete next[siteId]
      contentErrors.value = next
    }
  }

  function resetDocs(): void {
    loadSeq++
    projectGen++
    detailTokens.clear()
    pollSiteTokens.clear()
    latestAppliedSeq.clear()
    listController?.abort()
    listController = null
    stopPolling()
    pollNotice.value = null
    sites.value = []
    details.value = {}
    detailLoading.value = {}
    detailErrors.value = {}
    loadedProjectId.value = ''
    loading.value = false
    error.value = null
    selectedSiteId.value = ''
    releasePage.value = 1
    contents.value = {}
    contentErrors.value = {}
    contentLoadingSiteId.value = ''
    creatingSite.value = false
    releasing.value = false
    rollingBack.value = false
  }

  // 切换项目 / 账号 / 登出：丢弃旧上下文与迟到读取
  watch(
    () => [platform.projectId, platform.user?.userId] as const,
    () => {
      resetDocs()
    },
  )

  function setReleasePage(page: number): void {
    const next = Math.min(Math.max(1, Math.trunc(page) || 1), releasePageCount.value)
    releasePage.value = next
  }
  function prevReleasePage(): void {
    setReleasePage(safeReleasePage.value - 1)
  }
  function nextReleasePage(): void {
    setReleasePage(safeReleasePage.value + 1)
  }

  function maybeRestorePolling(siteId: string, detail: DocSiteDetail): void {
    if (polling.value) return
    const active = detail.releases.find((r) => isActiveState(r.state))
    if (active) startPolling(siteId, active.releaseId)
  }

  function schedulePoll(
    siteId: string,
    releaseId: string,
    projectId: string,
    startedAt: number,
    seq: number,
    gen: number,
  ): void {
    stopPollTimer()
    pollTimer = setTimeout(() => {
      pollTimer = undefined
      void pollTick(siteId, releaseId, projectId, startedAt, seq, gen)
    }, POLL_INTERVAL_MS)
  }

  async function pollTick(
    siteId: string,
    releaseId: string,
    projectId: string,
    startedAt: number,
    seq: number,
    gen: number,
  ): Promise<void> {
    const current = polling.value
    if (!current || current.releaseId !== releaseId || current.siteId !== siteId) return
    if (seq !== pollSeq || gen !== projectGen) return
    if (!platform.isOnline || platform.projectId !== projectId) {
      stopPolling()
      return
    }
    const tok = (pollSiteTokens.get(siteId) ?? 0) + 1
    pollSiteTokens.set(siteId, tok)
    const applySeq = ++detailApplySeq
    try {
      const detail = await platformApi.siteDetail(siteId)
      if (
        seq !== pollSeq ||
        gen !== projectGen ||
        pollSiteTokens.get(siteId) !== tok ||
        !polling.value ||
        polling.value.releaseId !== releaseId
      ) {
        return
      }
      if (platform.projectId !== projectId) return
      if (applySeq >= (latestAppliedSeq.get(siteId) ?? 0)) {
        latestAppliedSeq.set(siteId, applySeq)
        applyDetail(detail)
      }
      const rel = detail.releases.find((r) => r.releaseId === releaseId)
      if (!rel) {
        stopPolling()
        pollNotice.value = {
          siteId,
          releaseId,
          kind: 'failed',
          text: '站点详情中未找到该发布记录，请手动刷新核对',
        }
        return
      }
      if (rel.state === 'FAILED') {
        stopPolling()
        pollNotice.value = {
          siteId,
          releaseId,
          kind: 'failed',
          text: `发布失败：${rel.error || '未知构建错误'}`,
        }
        return
      }
      if (rel.state === 'READY') {
        stopPolling()
        const outcome = releaseOutcome(rel, detail.site)
        pollNotice.value = {
          siteId,
          releaseId,
          kind: outcome.serving ? 'done' : 'info',
          text: outcome.serving
            ? `发布 ${releaseId} 已构建就绪，正在提供服务（已成为站点当前版本）`
            : `发布 ${releaseId} 已构建就绪，但尚未成为站点当前版本（当前 ${detail.site.currentReleaseId ?? '无'}，可能已回滚或有并发发布）`,
        }
        if (outcome.serving) void loadContent(siteId)
        return
      }
      if (Date.now() - startedAt >= POLL_TIMEOUT_MS) {
        stopPolling()
        const stateLabel = rel.state === 'QUEUED' ? '仍在排队' : '仍在构建'
        pollNotice.value = {
          siteId,
          releaseId,
          kind: 'timeout',
          text: `${stateLabel}，可稍后刷新查看结果（已停止自动轮询）`,
        }
        return
      }
      schedulePoll(siteId, releaseId, projectId, startedAt, seq, gen)
    } catch (err) {
      if (seq !== pollSeq || gen !== projectGen) return
      if (!polling.value || polling.value.releaseId !== releaseId) return
      if (isApiError(err) && err.aborted) return
      error.value = platformErrorInfo(err)
      if (isApiError(err) && [401, 403, 404].includes(err.status)) {
        stopPolling()
        return
      }
      if (Date.now() - startedAt >= POLL_TIMEOUT_MS) {
        stopPolling()
        pollNotice.value = {
          siteId,
          releaseId,
          kind: 'timeout',
          text: '仍在构建或轮询失败，可稍后刷新查看结果',
        }
        return
      }
      schedulePoll(siteId, releaseId, projectId, startedAt, seq, gen)
    }
  }

  function startPolling(siteId: string, releaseId: string): void {
    stopPollTimer()
    pollSeq++
    const seq = pollSeq
    const gen = projectGen
    const projectId = platform.projectId
    const startedAt = Date.now()
    polling.value = { siteId, releaseId, projectId, startedAt }
    schedulePoll(siteId, releaseId, projectId, startedAt, seq, gen)
  }

  /** 加载当前项目的站点摘要列表（不再对每个站点立即请求详情）。 */
  async function loadSites(): Promise<void> {
    const pid = platform.projectId
    if (!platform.isOnline || !pid) return
    const token = ++loadSeq
    projectGen++
    detailTokens.clear()
    pollSiteTokens.clear()
    latestAppliedSeq.clear()
    detailLoading.value = {}
    listController?.abort()
    const controller = new AbortController()
    listController = controller
    if (loadedProjectId.value !== pid) {
      sites.value = []
      details.value = {}
      detailLoading.value = {}
      detailErrors.value = {}
      selectedSiteId.value = ''
      releasePage.value = 1
      contents.value = {}
      contentErrors.value = {}
      pollNotice.value = null
      stopPolling()
    }
    loading.value = true
    error.value = null
    try {
      const list = await platformApi.listSites(pid, controller.signal)
      if (token !== loadSeq || platform.projectId !== pid || !platform.isOnline) return
      const deduped = dedupeSites(list).filter(s => s.projectId === pid && s.audience === 'MEMBERS')
      sites.value = deduped
      // 仅保留仍在列表中的站点详情，避免已删除站点残留
      const keepDetails: Record<string, DocSiteDetail> = {}
      for (const s of deduped) {
        const d = details.value[s.siteId]
        if (d) keepDetails[s.siteId] = d
      }
      details.value = keepDetails
      loadedProjectId.value = pid
      if (!deduped.some((s) => s.siteId === selectedSiteId.value)) {
        selectedSiteId.value = deduped[0]?.siteId ?? ''
        releasePage.value = 1
      }
      if (selectedSiteId.value) void loadSiteDetail(selectedSiteId.value)
    } catch (err) {
      if (token !== loadSeq || (isApiError(err) && err.aborted)) return
      if (platform.projectId !== pid) return
      error.value = platformErrorInfo(err)
    } finally {
      if (token === loadSeq) loading.value = false
    }
  }

  /** 按需读取单个站点详情（含发布历史）；单站错误只记录在 detailErrors[siteId]。 */
  async function loadSiteDetail(siteId: string): Promise<DocSiteDetail | null> {
    if (!platform.isOnline || !siteId) return null
    const gen = projectGen
    const tok = (detailTokens.get(siteId) ?? 0) + 1
    detailTokens.set(siteId, tok)
    const applySeq = ++detailApplySeq
    detailLoading.value = { ...detailLoading.value, [siteId]: true }
    if (Object.hasOwn(detailErrors.value, siteId)) {
      const next = { ...detailErrors.value }
      delete next[siteId]
      detailErrors.value = next
    }
    try {
      const projectId = platform.projectId
      const detail = await platformApi.siteDetail(siteId)
      if (gen !== projectGen || detailTokens.get(siteId) !== tok || !platform.isOnline) return null
      if (projectId && platform.projectId !== projectId) return null
      if (detail.site.projectId && projectId && detail.site.projectId !== projectId) return null
      if (applySeq >= (latestAppliedSeq.get(siteId) ?? 0)) {
        latestAppliedSeq.set(siteId, applySeq)
        applyDetail(detail)
      }
      if (siteId === selectedSiteId.value) maybeRestorePolling(siteId, detail)
      return detail
    } catch (err) {
      if (gen !== projectGen || detailTokens.get(siteId) !== tok) return null
      if (isApiError(err) && err.aborted) return null
      detailErrors.value = { ...detailErrors.value, [siteId]: platformErrorInfo(err) }
      return null
    } finally {
      if (gen === projectGen && detailTokens.get(siteId) === tok) {
        detailLoading.value = { ...detailLoading.value, [siteId]: false }
      }
    }
  }

  /** 选中站点：切换选中并懒加载详情与近期历史。 */
  function selectSite(siteId: string): void {
    if (!siteId) {
      selectedSiteId.value = ''
      return
    }
    if (selectedSiteId.value !== siteId) {
      selectedSiteId.value = siteId
      releasePage.value = 1
      pollNotice.value = null
    }
    if (platform.isOnline) void loadSiteDetail(siteId)
  }

  async function findSiteBySlug(projectId: string, slug: string): Promise<DocSite | null> {
    const list = await platformApi.listSites(projectId)
    return list.find((s) => s.slug === slug) ?? null
  }

  function blockedWrite(): PlatformErrorInfo | null {
    const err = platform.assertWritable()
    if (err) {
      error.value = err
      ui.toast(err.message)
      return err
    }
    return null
  }

  async function createSite(slugInput: string): Promise<DocSite | null> {
    if (!platform.isOnline) return null
    const blocked = blockedWrite()
    if (blocked) return null
    if (!platform.can('docs.publish')) {
      ui.toast('当前账号无 docs.publish 权限，不能创建站点')
      return null
    }
    const projectId = platform.projectId
    if (!projectId) {
      ui.toast('请先选择项目')
      return null
    }
    const slug = slugInput.trim()
    if (!slug) {
      ui.toast('请填写站点 slug')
      return null
    }
    if (creatingSite.value) return null
    creatingSite.value = true
    error.value = null
    const release = platform.beginPending()
    const clientRequestId = uuidV4()
    try {
      let site: DocSite | null = null
      let detectedExisting = false
      try {
        site = await platformApi.createSite(
          projectId,
          { slug, audience: 'MEMBERS' },
          undefined,
          clientRequestId,
        )
      } catch (err) {
        const info = platformErrorInfo(err)
        const conflict = isApiError(err) && err.status === 409
        const ambiguous = isAmbiguousError(info)
        if (!conflict && !ambiguous) throw err
        // 超时/断网/5xx/409：按 slug 回查列表，避免重复创建与 409 困惑
        try {
          const found = await findSiteBySlug(projectId, slug)
          if (found) {
            site = found
            detectedExisting = true
          } else if (ambiguous) {
            error.value = {
              ...info,
              message: `${info.message}（已回查站点列表未发现 slug=${slug} 的站点；未自动重试，请刷新核对后再决定是否重新创建）`,
            }
            return null
          } else {
            error.value = {
              ...info,
              message: `${info.message}（slug 冲突但回查未找到同 slug 站点，请刷新站点列表核对）`,
            }
            return null
          }
        } catch (recheckErr) {
          const recheckInfo = platformErrorInfo(recheckErr)
          error.value = {
            ...info,
            message: `${info.message}；随后按 slug 回查站点列表也失败（${recheckInfo.message}），创建结果未知，请刷新站点列表核对，未自动重试`,
          }
          return null
        }
      }
      if (!site) return null
      ui.toast(
        detectedExisting
          ? `检测到站点已创建：${site.slug}（未重复创建，lockVersion ${site.lockVersion}）`
          : `已创建成员站 ${site.slug}（lockVersion ${site.lockVersion}）`,
      )
      selectedSiteId.value = site.siteId
      releasePage.value = 1
      await loadSites()
      return site
    } catch (err) {
      error.value = platformErrorInfo(err)
      return null
    } finally {
      creatingSite.value = false
      release()
    }
  }

  function contextMismatchMessage(expected: SiteContextSnapshot): string {
    if (platform.projectId !== expected.projectId) {
      return '当前项目已切换，已取消本次操作（未发送写请求）'
    }
    if (platform.lineId && expected.lineId && platform.lineId !== expected.lineId) {
      return '当前协作线已切换，已取消本次操作（未发送写请求）'
    }
    return ''
  }

  /**
   * 基于用户确认过的不可变上下文创建发布。
   * 提交前重新读取站点详情：读取失败或 lockVersion/currentReleaseId 变化时不写请求。
   */
  async function createRelease(
    siteId: string,
    lineId: string,
    rev: number,
    expected?: SiteContextSnapshot,
  ): Promise<ReleaseActionResult> {
    if (!platform.isOnline) return { ok: false, reason: 'no-context', message: '未登录平台服务端' }
    const blocked = blockedWrite()
    if (blocked) return { ok: false, reason: 'failed', error: blocked, message: blocked.message }
    if (!platform.can('docs.publish')) {
      const msg = '当前账号无 docs.publish 权限，不能发布'
      ui.toast(msg)
      error.value = makeLocalError('FORBIDDEN', msg)
      return { ok: false, reason: 'no-permission', error: error.value, message: msg }
    }
    const projectId = expected?.projectId ?? platform.projectId
    if (!projectId) {
      const msg = '请先选择项目'
      ui.toast(msg)
      return { ok: false, reason: 'no-context', message: msg }
    }
    if (releasing.value) return { ok: false, reason: 'cancelled', message: '正在提交发布，请稍候' }
    if (expected) {
      if (expected.siteId !== siteId) {
        return { ok: false, reason: 'cancelled', message: '站点上下文不一致，未提交发布' }
      }
      const mismatch = contextMismatchMessage(expected)
      if (mismatch) return { ok: false, reason: 'cancelled', message: mismatch }
    }
    releasing.value = true
    error.value = null
    const releasePending = platform.beginPending()
    try {
      let before: DocSiteDetail
      try {
        before = await platformApi.siteDetail(siteId)
      } catch (err) {
        const info = platformErrorInfo(err)
        if (isApiError(err) && err.aborted) {
          return { ok: false, reason: 'cancelled', error: info, message: '读取已取消' }
        }
        error.value = {
          ...info,
          message: `${info.message}（读取站点最新状态失败，已中止本次发布，未发送写请求）`,
        }
        return { ok: false, reason: 'read-failed', error: error.value }
      }
      if (platform.projectId !== projectId || platform.lineId !== lineId || before.site.siteId !== siteId) {
        return { ok: false, reason: 'cancelled', message: '当前项目已切换，已取消本次发布（未发送写请求）' }
      }
      applyDetail(before)
      const now = new Date().toISOString()
      const previousCtx: SiteContextSnapshot =
        expected ?? {
          siteId,
          projectId,
          lineId,
          targetRev: rev,
          currentReleaseId: before.site.currentReleaseId,
          lockVersion: before.site.lockVersion,
          capturedAt: now,
        }
      const currentCtx: SiteContextSnapshot = {
        ...previousCtx,
        projectId: before.site.projectId || projectId,
        currentReleaseId: before.site.currentReleaseId,
        lockVersion: before.site.lockVersion,
        capturedAt: now,
      }
      if (
        expected &&
        (before.site.lockVersion !== expected.lockVersion ||
          before.site.currentReleaseId !== expected.currentReleaseId ||
          (before.site.projectId && before.site.projectId !== expected.projectId))
      ) {
        return {
          ok: false,
          reason: 'context-changed',
          previous: expected,
          current: currentCtx,
          message: '站点在确认期间已发生变化，请核对新旧版本后再次确认',
        }
      }
      const knownIds = new Set(before.releases.map((r) => r.releaseId))
      try {
        const created = await platformApi.createRelease(
          siteId,
          {
            projectId: currentCtx.projectId,
            lineId: currentCtx.lineId,
            rev: currentCtx.targetRev,
            expectedSiteVersion: currentCtx.lockVersion,
          },
          undefined,
          uuidV4(),
        )
        pollNotice.value = null
        let siteAfter: DocSite | null = before.site
        try {
          const after = await platformApi.siteDetail(siteId)
          applyDetail(after)
          siteAfter = after.site
        } catch {
          // 创建已成功，详情可稍后刷新；不因此否定已提交的发布
        }
        startPolling(siteId, created.releaseId)
        const outcome = releaseOutcome(created, siteAfter)
        ui.toast(`已提交发布 r${currentCtx.targetRev}（${created.releaseId}）：${outcome.label}`)
        return { ok: true, release: created, outcome, site: siteAfter ?? undefined }
      } catch (err) {
        const info = platformErrorInfo(err)
        if (isApiError(err) && err.aborted) {
          return { ok: false, reason: 'cancelled', error: info, message: '提交已取消，结果未知，请刷新核对' }
        }
        if (isApiError(err) && err.status === 401) {
          error.value = info
          return { ok: false, reason: 'failed', error: info }
        }
        if (isAmbiguousError(info)) {
          error.value = info
          try {
            const detail = await platformApi.siteDetail(siteId)
            applyDetail(detail)
            const suspected = detail.releases.filter(
              (r) =>
                !knownIds.has(r.releaseId) &&
                r.lineId === currentCtx.lineId &&
                r.rev === currentCtx.targetRev,
            )
            const target = suspected[suspected.length - 1]
            if (target) {
              pollNotice.value = {
                siteId,
                releaseId: target.releaseId,
                kind: 'info',
                text: `提交响应结果未知；已在站点详情发现新的发布 ${target.releaseId}（r${currentCtx.targetRev}），正在跟踪，未重复提交`,
              }
              error.value = null
              startPolling(siteId, target.releaseId)
              const outcome = releaseOutcome(target, detail.site)
              return {
                ok: true,
                release: target,
                outcome,
                recovered: true,
                site: detail.site,
              }
            }
            error.value = {
              ...info,
              message: `${info.message}（已刷新站点详情，未发现新的同 rev 发布；请核对后再决定是否重试，未自动重试）`,
            }
          } catch (detailErr) {
            error.value = {
              ...info,
              message: `${info.message}；随后刷新站点详情也失败（${platformErrorInfo(detailErr).message}），发布结果未知，请勿盲目重试`,
            }
          }
          return { ok: false, reason: 'timeout-unknown', error: error.value }
        }
        if (isApiError(err) && err.code === 'DOC_CONFLICT') {
          try {
            applyDetail(await platformApi.siteDetail(siteId))
          } catch {
            // 冲突后刷新失败保留原始错误
          }
          error.value = {
            ...info,
            message: `${info.message}（站点版本已变化，已刷新，请核对最新 lockVersion 后重试）`,
          }
          return { ok: false, reason: 'conflict', error: error.value }
        }
        error.value = info
        return { ok: false, reason: 'failed', error: info }
      }
    } finally {
      releasing.value = false
      releasePending()
    }
  }

  /** 回滚站点当前发布到历史 READY 版本（只切换站点内容，不修改协作线）。 */
  async function rollback(
    siteId: string,
    releaseId: string,
    expected?: SiteContextSnapshot,
  ): Promise<ReleaseActionResult> {
    if (!platform.isOnline) return { ok: false, reason: 'no-context', message: '未登录平台服务端' }
    const blocked = blockedWrite()
    if (blocked) return { ok: false, reason: 'failed', error: blocked, message: blocked.message }
    if (!platform.can('docs.publish')) {
      const msg = '当前账号无 docs.publish 权限，不能回滚'
      ui.toast(msg)
      error.value = makeLocalError('FORBIDDEN', msg)
      return { ok: false, reason: 'no-permission', error: error.value, message: msg }
    }
    if (rollingBack.value) return { ok: false, reason: 'cancelled', message: '正在提交回滚，请稍候' }
    if (expected) {
      if (expected.siteId !== siteId) {
        return { ok: false, reason: 'cancelled', message: '站点上下文不一致，未提交回滚' }
      }
      if (platform.projectId !== expected.projectId) {
        return { ok: false, reason: 'cancelled', message: '当前项目已切换，已取消本次回滚（未发送写请求）' }
      }
    }
    const projectId = expected?.projectId ?? platform.projectId
    rollingBack.value = true
    error.value = null
    const releasePending = platform.beginPending()
    try {
      let before: DocSiteDetail
      try {
        before = await platformApi.siteDetail(siteId)
      } catch (err) {
        const info = platformErrorInfo(err)
        if (isApiError(err) && err.aborted) {
          return { ok: false, reason: 'cancelled', error: info, message: '读取已取消' }
        }
        error.value = {
          ...info,
          message: `${info.message}（读取站点最新状态失败，已中止本次回滚，未发送写请求）`,
        }
        return { ok: false, reason: 'read-failed', error: error.value }
      }
      if (platform.projectId && platform.projectId !== projectId) {
        return { ok: false, reason: 'cancelled', message: '当前项目已切换，已取消本次回滚（未发送写请求）' }
      }
      applyDetail(before)
      const target = before.releases.find((r) => r.releaseId === releaseId)
      const now = new Date().toISOString()
      const previousCtx: SiteContextSnapshot =
        expected ?? {
          siteId,
          projectId: before.site.projectId || projectId || '',
          lineId: target?.lineId ?? platform.lineId,
          targetRev: target?.rev ?? 0,
          currentReleaseId: before.site.currentReleaseId,
          lockVersion: before.site.lockVersion,
          capturedAt: now,
        }
      const currentCtx: SiteContextSnapshot = {
        ...previousCtx,
        projectId: before.site.projectId || projectId || previousCtx.projectId,
        lineId: target?.lineId ?? previousCtx.lineId,
        targetRev: target?.rev ?? previousCtx.targetRev,
        currentReleaseId: before.site.currentReleaseId,
        lockVersion: before.site.lockVersion,
        capturedAt: now,
      }
      if (
        expected &&
        (before.site.lockVersion !== expected.lockVersion ||
          before.site.currentReleaseId !== expected.currentReleaseId ||
          (before.site.projectId && before.site.projectId !== expected.projectId) ||
          (target && (target.lineId !== expected.lineId || target.rev !== expected.targetRev)))
      ) {
        return {
          ok: false,
          reason: 'context-changed',
          previous: expected,
          current: currentCtx,
          message: '站点在确认期间已发生变化，请核对新旧版本后再次确认',
        }
      }
      if (!target || target.state !== 'READY') {
        const msg = '只能回滚到 READY 状态的发布版本'
        ui.toast(msg)
        error.value = {
          code: 'DOC_NOT_READY',
          message: msg,
          traceId: '',
          status: 409,
          at: now,
          detail: msg,
          timeout: false,
          network: false,
          aborted: false,
        }
        return { ok: false, reason: 'not-ready', error: error.value, message: msg }
      }
      if (before.site.currentReleaseId === releaseId) {
        const msg = '该版本已是站点当前版本，无需回滚'
        ui.toast(msg)
        return { ok: false, reason: 'no-change', message: msg }
      }
      try {
        const updated = await platformApi.rollbackSite(siteId, {
          releaseId,
          expectedSiteVersion: currentCtx.lockVersion,
        })
        applyDetail({ site: updated, releases: before.releases })
        let siteAfter = updated
        try {
          const after = await platformApi.siteDetail(siteId)
          applyDetail(after)
          siteAfter = after.site
        } catch {
          // 回滚响应已确认成功，详情由下一次刷新补齐
        }
        clearContent(siteId)
        stopPolling()
        pollNotice.value = null
        ui.toast(`已回滚站点当前版本到 ${releaseId}（正在提供服务）`)
        return { ok: true, site: siteAfter }
      } catch (err) {
        const info = platformErrorInfo(err)
        if (isApiError(err) && err.status === 401) {
          error.value = info
          return { ok: false, reason: 'failed', error: info }
        }
        if (isApiError(err) && err.code === 'DOC_CONFLICT') {
          try {
            applyDetail(await platformApi.siteDetail(siteId))
          } catch {
            // 冲突后刷新失败保留原始错误
          }
          error.value = {
            ...info,
            message: `${info.message}（已刷新站点版本，请核对最新 lockVersion 后再操作）`,
          }
          return { ok: false, reason: 'conflict', error: error.value }
        }
        error.value = info
        return { ok: false, reason: 'failed', error: info }
      }
    } finally {
      rollingBack.value = false
      releasePending()
    }
  }

  /** 读取站点当前发布版本的 DocView（doc.json）。 */
  async function loadContent(siteId: string): Promise<void> {
    if (!platform.isOnline) return
    if (!platform.can('contract.read')) {
      ui.toast('当前账号无 contract.read 权限，不能读取站点内容')
      return
    }
    const seq = ++contentSeq
    const gen = projectGen
    const serving = servingRelease.value
    if (!serving || serving.siteId !== siteId) return
    clearContent(siteId)
    contentLoadingSiteId.value = siteId
    if (Object.hasOwn(contentErrors.value, siteId)) {
      const next = { ...contentErrors.value }
      delete next[siteId]
      contentErrors.value = next
    }
    try {
      const data = await platformApi.siteContent(siteId)
      if (gen !== projectGen || seq !== contentSeq || !platform.can('contract.read')) return
      const detail = await loadSiteDetail(siteId)
      if (gen !== projectGen || seq !== contentSeq || !platform.can('contract.read')) return
      if (detail?.site.currentReleaseId !== serving.releaseId || !data || typeof data !== 'object' ||
        !('sourceRev' in data) || String(data.sourceRev) !== String(serving.rev)) {
        contentErrors.value = { ...contentErrors.value,
          [siteId]: makeLocalError('DOC_CONFLICT', '发布版本已变化或无法核对，请刷新站点后重试') }
        return
      }
      contents.value = { ...contents.value, [siteId]: data }
    } catch (err) {
      if (gen !== projectGen || seq !== contentSeq) return
      contentErrors.value = { ...contentErrors.value, [siteId]: platformErrorInfo(err) }
    } finally {
      if (seq === contentSeq) contentLoadingSiteId.value = ''
    }
  }

  return {
    // state
    sites,
    details,
    detailLoading,
    detailErrors,
    loading,
    error,
    selectedSiteId,
    releasePage,
    polling,
    pollNotice,
    contents,
    contentErrors,
    contentLoadingSiteId,
    creatingSite,
    releasing,
    rollingBack,
    // getters
    selectedSite,
    servingRelease,
    selectedDetail,
    selectedDetailLoading,
    selectedDetailError,
    orderedReleases,
    pagedReleases,
    releaseTotal,
    releasePageCount,
    safeReleasePage,
    releasePageSize,
    selectedContent,
    selectedContentError,
    activePolling,
    activeNotice,
    // actions
    loadSites,
    loadSiteDetail,
    selectSite,
    createSite,
    createRelease,
    rollback,
    loadContent,
    clearContent,
    stopPolling,
    resetDocs,
    setReleasePage,
    prevReleasePage,
    nextReleasePage,
  }
})
