/**
 * 用户与权限（平台管理员）store：账号管理、三层权限清单、安全设置、第三方登录方式。
 *
 * - 接口一律要求平台管理员；403 按 platformErrorInfo 交给页面展示「无权限」视角。
 * - 界面只显示中文名：权限 label / 角色显示名由接口返回，编码仅在本 store 内部作 key。
 * - 临时密码只在创建/重置响应里出现一次，由调用方弹「只显示一次」弹窗，不落任何本地存储。
 * - 写法参照 stores/team.ts：读操作带 token 防竞态，写操作置 mutationBusy，错误收敛为 PlatformErrorInfo。
 */
import { ref } from 'vue'
import { defineStore } from 'pinia'
import { isApiError } from '@/api/http'
import { adminApi } from '@/api/admin'
import type {
  AccessCheckResponse,
  AdminOverview,
  AdminSettings,
  AdminUser,
  AdminUserCreateBody,
  AdminUserCreateResponse,
  AdminUserPatchBody,
  AdminUserQuery,
  AdminUserPage,
  LoginProvider,
  LoginProviderSaveBody,
  PermGroups,
  ProviderTestRequest,
  ProviderTestResponse,
  UserAccessView,
} from '@/api/admin'
import { makeLocalError, platformErrorInfo, usePlatform, type PlatformErrorInfo } from '@/stores/platform'

/** 用户页筛选（对应样稿的筛选 chips） */
export type UserFilter = 'all' | 'active' | 'disabled' | 'must' | 'ia'

export const USER_PAGE_SIZE = 20

export const useAdmin = defineStore('admin', () => {
  const platform = () => usePlatform()

  let overviewToken = 0
  let usersToken = 0
  let permsToken = 0
  let settingsToken = 0
  let providersToken = 0
  let accessToken = 0

  /* ---------------- 概览 ---------------- */
  const overview = ref<AdminOverview | null>(null)
  const overviewLoading = ref(false)
  const overviewError = ref<PlatformErrorInfo | null>(null)

  /* ---------------- 用户列表 ---------------- */
  const users = ref<AdminUser[]>([])
  const usersTotal = ref(0)
  const usersPage = ref(0)
  const usersSize = ref(USER_PAGE_SIZE)
  const usersLoading = ref(false)
  const usersError = ref<PlatformErrorInfo | null>(null)
  const usersQuery = ref('')
  const usersFilter = ref<UserFilter>('all')

  /* ---------------- 权限清单 / 设置 / 登录方式 ---------------- */
  const permissions = ref<PermGroups | null>(null)
  const permissionsLoading = ref(false)
  const permissionsError = ref<PlatformErrorInfo | null>(null)

  const settings = ref<AdminSettings | null>(null)
  const settingsLoading = ref(false)

  const providers = ref<LoginProvider[]>([])
  const providersLoading = ref(false)

  /* ---------------- 用户访问概览（抽屉） ---------------- */
  const accessCache = ref<Record<string, UserAccessView>>({})
  const accessLoading = ref(false)

  const mutationBusy = ref(false)
  const actionError = ref<PlatformErrorInfo | null>(null)

  const forbidden = ref(false)

  function markForbidden(err: unknown): void {
    forbidden.value = isApiError(err) && err.status === 403
  }

  function clearActionError(): void {
    actionError.value = null
  }

  function reset(): void {
    overviewToken++
    usersToken++
    permsToken++
    settingsToken++
    providersToken++
    accessToken++
    overview.value = null
    overviewLoading.value = false
    overviewError.value = null
    users.value = []
    usersTotal.value = 0
    usersPage.value = 0
    usersLoading.value = false
    usersError.value = null
    usersQuery.value = ''
    usersFilter.value = 'all'
    permissions.value = null
    permissionsLoading.value = false
    permissionsError.value = null
    settings.value = null
    settingsLoading.value = false
    providers.value = []
    providersLoading.value = false
    accessCache.value = {}
    accessLoading.value = false
    mutationBusy.value = false
    actionError.value = null
    forbidden.value = false
  }

  async function loadOverview(force = false): Promise<void> {
    if (overviewLoading.value) return
    if (!force && overview.value) return
    const token = ++overviewToken
    overviewLoading.value = true
    overviewError.value = null
    try {
      const res = await adminApi.overview()
      if (token !== overviewToken) return
      overview.value = res
    } catch (err) {
      if (token !== overviewToken) return
      overview.value = null
      overviewError.value = platformErrorInfo(err)
      markForbidden(err)
    } finally {
      if (token === overviewToken) overviewLoading.value = false
    }
  }

  /**
   * 用户列表。mustChangePassword 没有服务端筛选参数，本页取回后在前端过滤；
   * 其余筛选映射到 query/state/instanceAdmin 参数。
   */
  async function loadUsers(
    opts: { query?: string; filter?: UserFilter; page?: number; size?: number; force?: boolean } = {},
  ): Promise<void> {
    if (opts.query !== undefined) usersQuery.value = opts.query
    if (opts.filter !== undefined) usersFilter.value = opts.filter
    if (opts.size !== undefined) usersSize.value = opts.size
    const targetPage = opts.page ?? usersPage.value
    const filter = usersFilter.value
    const query: AdminUserQuery = {
      page: targetPage,
      size: usersSize.value,
    }
    if (usersQuery.value.trim()) query.query = usersQuery.value.trim()
    if (filter === 'active') query.state = 'ACTIVE'
    else if (filter === 'disabled') query.state = 'DISABLED'
    else if (filter === 'ia') query.instanceAdmin = true
    const token = ++usersToken
    usersLoading.value = true
    usersError.value = null
    try {
      const res: AdminUserPage = await adminApi.listUsers(query)
      if (token !== usersToken) return
      users.value = filter === 'must' ? res.users.filter((u) => u.mustChangePassword) : res.users
      usersTotal.value = filter === 'must' ? users.value.length : (res.total ?? 0)
      usersPage.value = res.page ?? targetPage
    } catch (err) {
      if (token !== usersToken) return
      users.value = []
      usersTotal.value = 0
      usersError.value = platformErrorInfo(err)
      markForbidden(err)
    } finally {
      if (token === usersToken) usersLoading.value = false
    }
  }

  async function createUser(body: AdminUserCreateBody): Promise<AdminUserCreateResponse> {
    actionError.value = null
    mutationBusy.value = true
    try {
      return await adminApi.createUser(body)
    } finally {
      mutationBusy.value = false
    }
  }

  async function updateUser(userId: string, body: AdminUserPatchBody): Promise<AdminUser> {
    actionError.value = null
    mutationBusy.value = true
    try {
      const saved = await adminApi.updateUser(userId, body)
      const idx = users.value.findIndex((u) => u.userId === userId)
      if (idx >= 0) {
        const next = [...users.value]
        next[idx] = saved
        users.value = next
      }
      return saved
    } finally {
      mutationBusy.value = false
    }
  }

  async function setUserState(userId: string, state: 'ACTIVE' | 'DISABLED'): Promise<void> {
    actionError.value = null
    mutationBusy.value = true
    try {
      await adminApi.setState(userId, state)
      const idx = users.value.findIndex((u) => u.userId === userId)
      if (idx >= 0) {
        const next = [...users.value]
        next[idx] = { ...next[idx]!, state }
        users.value = next
      }
      void loadOverview(true)
    } finally {
      mutationBusy.value = false
    }
  }

  async function resetPassword(userId: string): Promise<string> {
    actionError.value = null
    mutationBusy.value = true
    try {
      const res = await adminApi.resetPassword(userId)
      const idx = users.value.findIndex((u) => u.userId === userId)
      if (idx >= 0) {
        const next = [...users.value]
        next[idx] = { ...next[idx]!, mustChangePassword: true }
        users.value = next
      }
      return res.temporaryPassword
    } finally {
      mutationBusy.value = false
    }
  }

  async function revokeSessions(userId: string): Promise<boolean> {
    actionError.value = null
    mutationBusy.value = true
    try {
      const res = await adminApi.revokeSessions(userId)
      return !!res.revoked
    } finally {
      mutationBusy.value = false
    }
  }

  /** 授予 / 取消平台管理员。服务端保护：对自己 409、最后一个启用管理员 409。 */
  async function setInstanceAdmin(userId: string, want: boolean): Promise<void> {
    actionError.value = null
    mutationBusy.value = true
    try {
      if (want) await adminApi.grantInstanceAdmin(userId)
      else await adminApi.revokeInstanceAdmin(userId)
      const idx = users.value.findIndex((u) => u.userId === userId)
      if (idx >= 0) {
        const next = [...users.value]
        next[idx] = { ...next[idx]!, instanceAdmin: want }
        users.value = next
      }
      void loadOverview(true)
    } finally {
      mutationBusy.value = false
    }
  }

  async function loadPermissions(force = false): Promise<void> {
    if (permissionsLoading.value) return
    if (!force && permissions.value) return
    const token = ++permsToken
    permissionsLoading.value = true
    permissionsError.value = null
    try {
      const res = await adminApi.permissions()
      if (token !== permsToken) return
      permissions.value = res
    } catch (err) {
      if (token !== permsToken) return
      permissions.value = null
      permissionsError.value = platformErrorInfo(err)
      markForbidden(err)
    } finally {
      if (token === permsToken) permissionsLoading.value = false
    }
  }

  async function loadSettings(force = false): Promise<AdminSettings | null> {
    if (settingsLoading.value) return settings.value
    if (!force && settings.value) return settings.value
    const token = ++settingsToken
    settingsLoading.value = true
    try {
      const res = await adminApi.getSettings()
      if (token !== settingsToken) return settings.value
      settings.value = res
      return res
    } catch (err) {
      if (token === settingsToken) markForbidden(err)
      return settings.value
    } finally {
      if (token === settingsToken) settingsLoading.value = false
    }
  }

  async function saveSettings(allowRegister: boolean): Promise<AdminSettings> {
    actionError.value = null
    mutationBusy.value = true
    try {
      const res = await adminApi.putSettings({ allowRegister })
      settings.value = res
      return res
    } finally {
      mutationBusy.value = false
    }
  }

  async function loadProviders(force = false): Promise<void> {
    if (providersLoading.value) return
    if (!force && providers.value.length) return
    const token = ++providersToken
    providersLoading.value = true
    try {
      const list = await adminApi.listProviders()
      if (token !== providersToken) return
      providers.value = Array.isArray(list) ? list : []
    } catch (err) {
      if (token !== providersToken) return
      providers.value = []
      markForbidden(err)
    } finally {
      if (token === providersToken) providersLoading.value = false
    }
  }

  async function saveProvider(
    body: LoginProviderSaveBody,
    editId?: string,
  ): Promise<LoginProvider> {
    actionError.value = null
    mutationBusy.value = true
    try {
      const saved = editId
        ? await adminApi.updateProvider(editId, body)
        : await adminApi.createProvider(body)
      await loadProviders(true)
      return saved
    } finally {
      mutationBusy.value = false
    }
  }

  async function setProviderState(id: string, enabled: boolean): Promise<void> {
    actionError.value = null
    mutationBusy.value = true
    try {
      await adminApi.setProviderState(id, enabled)
      const idx = providers.value.findIndex((p) => p.id === id)
      if (idx >= 0) {
        const next = [...providers.value]
        next[idx] = { ...next[idx]!, enabled }
        providers.value = next
      }
    } finally {
      mutationBusy.value = false
    }
  }

  async function deleteProvider(id: string): Promise<void> {
    actionError.value = null
    mutationBusy.value = true
    try {
      await adminApi.deleteProvider(id)
      providers.value = providers.value.filter((p) => p.id !== id)
    } finally {
      mutationBusy.value = false
    }
  }

  async function testProvider(body: ProviderTestRequest): Promise<ProviderTestResponse> {
    actionError.value = null
    mutationBusy.value = true
    try {
      return await adminApi.testProvider(body)
    } finally {
      mutationBusy.value = false
    }
  }

  /** 用户访问概览（三层角色）；同一抽屉会话内缓存，写入角色后 force 刷新。 */
  async function loadAccess(userId: string, force = false): Promise<UserAccessView | null> {
    if (accessLoading.value) return accessCache.value[userId] ?? null
    if (!force && accessCache.value[userId]) return accessCache.value[userId]!
    const token = ++accessToken
    accessLoading.value = true
    try {
      const res = await adminApi.access(userId)
      if (token !== accessToken) return accessCache.value[userId] ?? null
      accessCache.value = { ...accessCache.value, [userId]: res }
      return res
    } catch (err) {
      if (token === accessToken) markForbidden(err)
      return accessCache.value[userId] ?? null
    } finally {
      if (token === accessToken) accessLoading.value = false
    }
  }

  /** 权限检查（选一个项目 → 平台/空间/项目三块）。 */
  async function accessCheck(userId: string, projectId: string): Promise<AccessCheckResponse> {
    return adminApi.accessCheck(userId, projectId)
  }

  /** 写操作失败后的统一错误翻译（页面直接展示 message）。 */
  function errorInfo(err: unknown): PlatformErrorInfo {
    return platformErrorInfo(err)
  }

  function requireOnline(): PlatformErrorInfo | null {
    const p = platform()
    if (!p.isOnline) {
      return makeLocalError('SESSION_NOT_ESTABLISHED', '请先登录平台服务')
    }
    if (!p.user?.instanceAdmin) {
      return makeLocalError('FORBIDDEN', '需要平台管理员权限')
    }
    return null
  }

  return {
    // state
    overview,
    overviewLoading,
    overviewError,
    users,
    usersTotal,
    usersPage,
    usersSize,
    usersLoading,
    usersError,
    usersQuery,
    usersFilter,
    permissions,
    permissionsLoading,
    permissionsError,
    settings,
    settingsLoading,
    providers,
    providersLoading,
    accessCache,
    accessLoading,
    mutationBusy,
    actionError,
    forbidden,
    // actions
    reset,
    clearActionError,
    loadOverview,
    loadUsers,
    createUser,
    updateUser,
    setUserState,
    resetPassword,
    revokeSessions,
    setInstanceAdmin,
    loadPermissions,
    loadSettings,
    saveSettings,
    loadProviders,
    saveProvider,
    setProviderState,
    deleteProvider,
    testProvider,
    loadAccess,
    accessCheck,
    errorInfo,
    requireOnline,
  }
})
