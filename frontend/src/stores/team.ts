/**
 * 在线团队管理 store：项目成员、角色调整/移除、审计分页过滤。
 *
 * - 仅在线模式调用服务端；非在线演示数据由 TeamView 走 project store 的演示状态（明确标注演示）。
 * - 写操作前按 platform capabilities 判定（member.manage / audit.read），无权限不发请求；
 * - 服务端 404/405/501 时标记 unsupported，UI 明确显示「服务端尚未提供该接口」，不回退演示数据；
 * - 改角色/邀请/移除后调用 platform.refreshContext() 刷新上下文与 capabilities，
 *   当前账号权限变化时按钮与路由可达性随之更新（platform store 无细粒度 capabilities 刷新 API，见报告）；
 * - 审计导出由前端在本机生成当前页 CSV/JSON（服务端当前未提供导出端点），仍受 audit.read 权限约束。
 */
import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { isApiError } from '@/api/http'
import {
  BUILTIN_ROLE_CODES,
  isEndpointUnavailable,
  roleLabel,
  teamApi,
  type AuditEventView,
  type AuditQuery,
  type EffectivePermissionsResponse,
  type MemberGrantRequest,
  type MemberUpdateRequest,
  type ProjectMemberView,
} from '@/api/team'
import {
  makeLocalError,
  platformErrorInfo,
  usePlatform,
  type PlatformErrorInfo,
} from '@/stores/platform'

export interface AuditFilterState {
  /** current=当前项目；all=不限定项目（空间级，需空间 audit.read） */
  projectScope: 'current' | 'all'
  actorId: string
  action: string
  from: string
  to: string
}

export const DEFAULT_AUDIT_FILTER: AuditFilterState = {
  projectScope: 'current',
  actorId: '',
  action: '',
  from: '',
  to: '',
}

const KNOWN_AUDIT_ACTIONS = [
  'auth.login',
  'auth.bootstrap',
  'project.create',
  'project.update',
  'project.archive',
  'line.create',
  'member.grant',
  'member.update',
  'member.remove',
  'project.sync',
  'contract.read',
  'contract.write',
  'manual.write',
  'test.write',
  'docs.publish',
  'audit.read',
]

const AUDIT_PAGE_SIZES = [20, 50, 100] as const

export const useTeam = defineStore('team', () => {
  const platform = () => usePlatform()

  let membersToken = 0
  let auditToken = 0
  let ownToken = 0

  const members = ref<ProjectMemberView[]>([])
  const membersProjectId = ref('')
  const membersLoading = ref(false)
  const membersError = ref<PlatformErrorInfo | null>(null)
  const membersUnsupported = ref(false)
  const membersForbidden = ref(false)

  const ownPermissions = ref<EffectivePermissionsResponse | null>(null)
  const ownPermissionsLoading = ref(false)
  const ownPermissionsError = ref<PlatformErrorInfo | null>(null)
  const ownPermissionsUnsupported = ref(false)

  const auditItems = ref<AuditEventView[]>([])
  const auditTotal = ref(0)
  const auditPage = ref(0)
  const auditSize = ref<number>(20)
  const auditLoading = ref(false)
  const auditError = ref<PlatformErrorInfo | null>(null)
  const auditUnsupported = ref(false)
  const auditForbidden = ref(false)
  const auditLoaded = ref(false)
  const auditFilter = ref<AuditFilterState>({ ...DEFAULT_AUDIT_FILTER })
  const auditObservedActions = ref<string[]>([])

  const mutationBusy = ref(false)
  const actionError = ref<PlatformErrorInfo | null>(null)
  const contextRefreshMessage = ref('')
  const actionNotice = ref('')

  const canManageMembers = computed(() => {
    const p = platform()
    return p.isOnline && p.can('member.manage')
  })

  const canReadAudit = computed(() => {
    const p = platform()
    return p.isOnline && p.can('audit.read')
  })

  const roleCodes = computed<string[]>(() => {
    const set = new Set<string>(BUILTIN_ROLE_CODES)
    for (const member of members.value) {
      for (const role of member.roles ?? []) {
        if (role.roleCode) set.add(role.roleCode)
      }
    }
    return [...set]
  })

  const auditActionSuggestions = computed<string[]>(() => {
    const set = new Set<string>([...KNOWN_AUDIT_ACTIONS, ...auditObservedActions.value])
    for (const item of auditItems.value) {
      if (item.action) set.add(item.action)
    }
    return [...set].sort()
  })

  const auditPageCount = computed(() => {
    if (auditTotal.value <= 0) return 1
    return Math.max(1, Math.ceil(auditTotal.value / Math.max(1, auditSize.value)))
  })

  function reset(): void {
    membersToken++
    auditToken++
    ownToken++
    members.value = []
    membersProjectId.value = ''
    membersLoading.value = false
    membersError.value = null
    membersUnsupported.value = false
    membersForbidden.value = false
    ownPermissions.value = null
    ownPermissionsLoading.value = false
    ownPermissionsError.value = null
    ownPermissionsUnsupported.value = false
    auditItems.value = []
    auditTotal.value = 0
    auditPage.value = 0
    auditSize.value = 20
    auditLoading.value = false
    auditError.value = null
    auditUnsupported.value = false
    auditForbidden.value = false
    auditLoaded.value = false
    auditFilter.value = { ...DEFAULT_AUDIT_FILTER }
    auditObservedActions.value = []
    mutationBusy.value = false
    actionError.value = null
    contextRefreshMessage.value = ''
    actionNotice.value = ''
  }

  function clearActionError(): void {
    actionError.value = null
  }

  /** 在线成员列表：需 member.manage；未授权不发请求。 */
  async function loadMembers(force = false): Promise<void> {
    const p = platform()
    const pid = p.projectId
    actionError.value = null
    if (!p.isOnline || !pid) {
      members.value = []
      membersProjectId.value = ''
      membersError.value = null
      membersUnsupported.value = false
      membersForbidden.value = false
      return
    }
    if (!p.can('member.manage')) {
      members.value = []
      membersError.value = null
      membersUnsupported.value = false
      membersForbidden.value = true
      membersProjectId.value = pid
      return
    }
    if (!force && membersProjectId.value === pid && members.value.length > 0) return
    const token = ++membersToken
    membersLoading.value = true
    membersError.value = null
    membersUnsupported.value = false
    membersForbidden.value = false
    try {
      const list = await teamApi.listMembers(pid)
      if (token !== membersToken) return
      members.value = Array.isArray(list) ? list : []
      membersProjectId.value = pid
    } catch (err) {
      if (token !== membersToken) return
      members.value = []
      membersError.value = platformErrorInfo(err)
      membersUnsupported.value = isEndpointUnavailable(err)
      membersForbidden.value = isApiError(err) && err.status === 403
    } finally {
      if (token === membersToken) membersLoading.value = false
    }
  }

  /** 查看本人有效权限（只读成员无 member.manage 时也能看自己的来源与动作）。 */
  async function loadOwnPermissions(): Promise<void> {
    const p = platform()
    const pid = p.projectId
    const userId = p.user?.userId
    const token = ++ownToken
    ownPermissionsError.value = null
    ownPermissionsUnsupported.value = false
    if (!p.isOnline || !pid || !userId) {
      ownPermissions.value = null
      return
    }
    ownPermissionsLoading.value = true
    try {
      const res = await teamApi.effectivePermissions(pid, userId)
      if (token !== ownToken) return
      ownPermissions.value = res
    } catch (err) {
      if (token !== ownToken) return
      ownPermissions.value = null
      ownPermissionsError.value = platformErrorInfo(err)
      ownPermissionsUnsupported.value = isEndpointUnavailable(err)
    } finally {
      if (token === ownToken) ownPermissionsLoading.value = false
    }
  }

  async function refreshPlatformAfterMutation(): Promise<void> {
    contextRefreshMessage.value = ''
    try {
      const res = await platform().refreshContext()
      if (!res.ok) {
        contextRefreshMessage.value = `服务端操作已成功，但上下文/权限刷新失败：${res.message}`
      }
    } catch (err) {
      contextRefreshMessage.value = `服务端操作已成功，但上下文/权限刷新失败：${
        err instanceof Error ? err.message : String(err)
      }`
    }
  }

  async function inviteMember(
    request: MemberGrantRequest,
  ): Promise<{ ok: boolean; error?: string; member?: ProjectMemberView }> {
    const p = platform()
    const pid = p.projectId
    actionError.value = null
    contextRefreshMessage.value = ''
    actionNotice.value = ''
    if (!p.isOnline || !pid) {
      actionError.value = makeLocalError('NO_CONTEXT', '请先登录并选择项目')
      return { ok: false, error: actionError.value.message }
    }
    if (!p.can('member.manage')) {
      actionError.value = makeLocalError('FORBIDDEN', '当前账号无成员管理权限（需要 member.manage）')
      return { ok: false, error: actionError.value.message }
    }
    const username = request.username.trim()
    const roleCode = request.roleCode.trim()
    if (!username) {
      actionError.value = makeLocalError('VALIDATION_FAILED', '请填写目标用户登录名')
      return { ok: false, error: actionError.value.message }
    }
    if (!roleCode) {
      actionError.value = makeLocalError('VALIDATION_FAILED', '请选择或填写角色编码')
      return { ok: false, error: actionError.value.message }
    }
    mutationBusy.value = true
    try {
      const member = await teamApi.grantMember(pid, {
        username,
        roleCode,
        expiresAt: request.expiresAt ?? null,
      })
      actionNotice.value = `已授予 ${member.username || username} 角色 ${roleLabel(roleCode)}`
      await refreshPlatformAfterMutation()
      await loadMembers(true)
      await loadOwnPermissions()
      return { ok: true, member }
    } catch (err) {
      actionError.value = platformErrorInfo(err)
      return { ok: false, error: actionError.value.message }
    } finally {
      mutationBusy.value = false
    }
  }

  async function updateMemberRole(
    userId: string,
    request: MemberUpdateRequest,
  ): Promise<{ ok: boolean; error?: string; member?: ProjectMemberView }> {
    const p = platform()
    const pid = p.projectId
    actionError.value = null
    contextRefreshMessage.value = ''
    actionNotice.value = ''
    if (!p.isOnline || !pid) {
      actionError.value = makeLocalError('NO_CONTEXT', '请先登录并选择项目')
      return { ok: false, error: actionError.value.message }
    }
    if (!p.can('member.manage')) {
      actionError.value = makeLocalError('FORBIDDEN', '当前账号无成员管理权限（需要 member.manage）')
      return { ok: false, error: actionError.value.message }
    }
    const roleCode = request.roleCode.trim()
    if (!userId) {
      actionError.value = makeLocalError('VALIDATION_FAILED', '缺少成员用户 ID')
      return { ok: false, error: actionError.value.message }
    }
    if (!roleCode) {
      actionError.value = makeLocalError('VALIDATION_FAILED', '请选择或填写角色编码')
      return { ok: false, error: actionError.value.message }
    }
    mutationBusy.value = true
    try {
      const member = await teamApi.updateMember(pid, userId, {
        roleCode,
        expiresAt: request.expiresAt ?? null,
      })
      // 立即用响应替换列表项，同时刷新上下文（当前账号能力可能变化）与完整列表
      const idx = members.value.findIndex((m) => m.userId === userId)
      if (idx >= 0) {
        const next = [...members.value]
        next[idx] = member
        members.value = next
      }
      actionNotice.value = `已将 ${member.username || userId} 的角色调整为 ${roleLabel(roleCode)}`
      await refreshPlatformAfterMutation()
      await loadMembers(true)
      await loadOwnPermissions()
      return { ok: true, member }
    } catch (err) {
      actionError.value = platformErrorInfo(err)
      return { ok: false, error: actionError.value.message }
    } finally {
      mutationBusy.value = false
    }
  }

  async function removeMember(userId: string): Promise<{ ok: boolean; error?: string; removed?: boolean }> {
    const p = platform()
    const pid = p.projectId
    actionError.value = null
    contextRefreshMessage.value = ''
    actionNotice.value = ''
    if (!p.isOnline || !pid) {
      actionError.value = makeLocalError('NO_CONTEXT', '请先登录并选择项目')
      return { ok: false, error: actionError.value.message }
    }
    if (!p.can('member.manage')) {
      actionError.value = makeLocalError('FORBIDDEN', '当前账号无成员管理权限（需要 member.manage）')
      return { ok: false, error: actionError.value.message }
    }
    if (!userId) {
      actionError.value = makeLocalError('VALIDATION_FAILED', '缺少成员用户 ID')
      return { ok: false, error: actionError.value.message }
    }
    mutationBusy.value = true
    try {
      const res = await teamApi.removeMember(pid, userId)
      actionNotice.value = res.removed
        ? '已移除成员的项目角色绑定'
        : '该成员仅有空间级角色绑定，未删除项目绑定（服务端返回 removed=false）'
      await refreshPlatformAfterMutation()
      await loadMembers(true)
      await loadOwnPermissions()
      return { ok: true, removed: res.removed }
    } catch (err) {
      actionError.value = platformErrorInfo(err)
      return { ok: false, error: actionError.value.message }
    } finally {
      mutationBusy.value = false
    }
  }

  /** 审计分页查询：需 audit.read；filters 为空时沿用上次筛选。 */
  async function loadAudits(
    filters?: Partial<AuditFilterState>,
    page?: number,
  ): Promise<{ ok: boolean; error?: string }> {
    const p = platform()
    actionError.value = null
    auditError.value = null
    auditUnsupported.value = false
    auditForbidden.value = false
    if (filters) {
      auditFilter.value = { ...auditFilter.value, ...filters }
    }
    if (!p.isOnline) {
      auditItems.value = []
      auditTotal.value = 0
      auditLoaded.value = false
      return { ok: false, error: '请先登录团队服务' }
    }
    if (!p.can('audit.read')) {
      auditForbidden.value = true
      auditItems.value = []
      auditTotal.value = 0
      auditLoaded.value = false
      return { ok: false, error: '当前账号无审计查看权限（需要 audit.read）' }
    }
    const filter = auditFilter.value
    if (filter.from && filter.to && new Date(filter.from).getTime() > new Date(filter.to).getTime()) {
      auditError.value = makeLocalError('VALIDATION_FAILED', '开始时间不能晚于结束时间')
      return { ok: false, error: auditError.value.message }
    }
    const targetPage = typeof page === 'number' && page >= 0 ? page : auditPage.value
    const query: AuditQuery = {
      page: targetPage,
      size: auditSize.value,
    }
    if (filter.projectScope === 'current' && p.projectId) query.projectId = p.projectId
    if (filter.actorId.trim()) query.actorId = filter.actorId.trim()
    if (filter.action.trim()) query.action = filter.action.trim()
    if (filter.from) query.from = filter.from
    if (filter.to) query.to = filter.to
    const token = ++auditToken
    auditLoading.value = true
    try {
      const res = await teamApi.listAudits(query)
      if (token !== auditToken) return { ok: false, error: '上下文已切换，结果已丢弃' }
      auditItems.value = Array.isArray(res.items) ? res.items : []
      auditTotal.value = typeof res.total === 'number' ? res.total : 0
      auditPage.value = typeof res.page === 'number' ? res.page : targetPage
      auditSize.value = typeof res.size === 'number' && res.size > 0 ? res.size : auditSize.value
      auditLoaded.value = true
      const seen = new Set(auditObservedActions.value)
      for (const item of auditItems.value) if (item.action) seen.add(item.action)
      auditObservedActions.value = [...seen]
      return { ok: true }
    } catch (err) {
      if (token !== auditToken) return { ok: false, error: '上下文已切换，结果已丢弃' }
      auditItems.value = []
      auditTotal.value = 0
      auditLoaded.value = false
      auditError.value = platformErrorInfo(err)
      auditUnsupported.value = isEndpointUnavailable(err)
      auditForbidden.value = isApiError(err) && err.status === 403
      return { ok: false, error: auditError.value.message }
    } finally {
      if (token === auditToken) auditLoading.value = false
    }
  }

  function setAuditSize(size: number): void {
    auditSize.value = AUDIT_PAGE_SIZES.includes(size as (typeof AUDIT_PAGE_SIZES)[number])
      ? size
      : 20
  }

  function auditNextPage(): Promise<{ ok: boolean; error?: string }> {
    if (auditPage.value + 1 >= auditPageCount.value) return Promise.resolve({ ok: true })
    return loadAudits(undefined, auditPage.value + 1)
  }

  function auditPrevPage(): Promise<{ ok: boolean; error?: string }> {
    if (auditPage.value <= 0) return Promise.resolve({ ok: true })
    return loadAudits(undefined, auditPage.value - 1)
  }

  /**
   * 导出当前页审计事件（本机生成 CSV / JSON，非服务端导出接口）。
   * 需 audit.read 权限且已有查询结果。
   */
  function exportAuditPage(
    format: 'csv' | 'json',
  ): { ok: boolean; filename?: string; content?: string; mime?: string; error?: string } {
    if (!canReadAudit.value) {
      return { ok: false, error: '当前账号无审计查看权限（需要 audit.read），不能导出' }
    }
    if (!auditLoaded.value) {
      return { ok: false, error: '请先查询审计日志再导出当前页' }
    }
    const stamp = new Date().toISOString().replace(/[:.]/g, '-')
    const base = `audit-p${auditPage.value + 1}-${stamp}`
    if (format === 'json') {
      return {
        ok: true,
        filename: `${base}.json`,
        mime: 'application/json',
        content: JSON.stringify(
          {
            exportedAt: new Date().toISOString(),
            note: '本机导出当前页（非服务端导出接口）',
            filter: auditFilter.value,
            page: auditPage.value,
            size: auditSize.value,
            total: auditTotal.value,
            items: auditItems.value,
          },
          null,
          2,
        ),
      }
    }
    const headers = [
      'createdAt',
      'actorId',
      'action',
      'decision',
      'reasonCode',
      'projectId',
      'resourceType',
      'resourceId',
      'traceId',
      'eventId',
    ]
    const escape = (value: unknown): string => {
      const text = value === null || value === undefined ? '' : String(value)
      return /[",\r\n]/.test(text) ? `"${text.replace(/"/g, '""')}"` : text
    }
    const lines = [headers.join(',')]
    for (const item of auditItems.value) {
      lines.push(
        [
          item.createdAt,
          item.actorId,
          item.action,
          item.decision,
          item.reasonCode,
          item.projectId ?? '',
          item.resourceType ?? '',
          item.resourceId ?? '',
          item.traceId ?? '',
          item.eventId,
        ]
          .map(escape)
          .join(','),
      )
    }
    return {
      ok: true,
      filename: `${base}.csv`,
      mime: 'text/csv;charset=utf-8',
      content: '\uFEFF' + lines.join('\r\n'),
    }
  }

  return {
    // state
    members,
    membersProjectId,
    membersLoading,
    membersError,
    membersUnsupported,
    membersForbidden,
    ownPermissions,
    ownPermissionsLoading,
    ownPermissionsError,
    ownPermissionsUnsupported,
    auditItems,
    auditTotal,
    auditPage,
    auditSize,
    auditLoading,
    auditError,
    auditUnsupported,
    auditForbidden,
    auditLoaded,
    auditFilter,
    auditActionSuggestions,
    auditPageCount,
    mutationBusy,
    actionError,
    contextRefreshMessage,
    actionNotice,
    // getters
    canManageMembers,
    canReadAudit,
    roleCodes,
    // actions
    reset,
    clearActionError,
    loadMembers,
    loadOwnPermissions,
    inviteMember,
    updateMemberRole,
    removeMember,
    loadAudits,
    setAuditSize,
    auditNextPage,
    auditPrevPage,
    exportAuditPage,
  }
})
