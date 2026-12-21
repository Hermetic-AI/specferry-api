/**
 * 平台管理接口客户端（/api/v1/admin，要求平台管理员；403 走 platformErrorInfo 处理）。
 *
 * 契约要点：
 * - 界面只显示中文名：权限显示 label、角色显示 roleLabel / displayName，编码仅作内部 key。
 * - /admin/permissions 返回三层权限清单；/admin/users/{id}/access 与 /admin/access/check
 *   已带中文名字段（spaceRoleLabel / roleLabel 等），直接渲染。
 * - 第三方登录方式：config 内容前端透传不解析；密钥只回 secretSet。
 */
import { http } from '@/api/http'

/* ---------------- 概览与账号 ---------------- */

export interface AdminOverview {
  users: number
  active: number
  disabled: number
  instanceAdmins: number
  mustChangePassword: number
  spaces: number
}

export interface AdminUserSpaceSummary {
  workspaceId: string
  name: string
  slug: string
  personal: boolean
  /** 空间角色编码清单（编码仅内部用，界面显示需经角色清单映射） */
  spaceRoles: string[]
}

export interface AdminUserProjectRole {
  projectId: string
  name: string
  workspaceId: string
  role: string
}

export interface AdminUser {
  userId: string
  username: string
  displayName: string
  state: 'ACTIVE' | 'DISABLED'
  contactEmail: string | null
  instanceAdmin: boolean
  mustChangePassword: boolean
  lastLoginAt: string | null
  spaces: AdminUserSpaceSummary[]
  projectRoles: AdminUserProjectRole[]
}

export interface AdminUserQuery {
  query?: string
  state?: 'ACTIVE' | 'DISABLED'
  instanceAdmin?: boolean
  page?: number
  size?: number
}

export interface AdminUserPage {
  users: AdminUser[]
  total: number
  page: number
  size: number
}

export interface AdminUserCreateBody {
  username: string
  displayName?: string
  contactEmail?: string
  /** 不传时服务端生成临时密码，响应返回 temporaryPassword */
  password?: string
  instanceAdmin?: boolean
  workspaceId?: string
  spaceRole?: string | null
  projectRole?: string | null
}

export interface AdminUserCreateResponse {
  user: AdminUser
  /** 只在不传 password 时返回；仅显示一次 */
  temporaryPassword?: string
}

export interface AdminUserPatchBody {
  displayName?: string
  contactEmail?: string | null
}

/* ---------------- 三层访问与权限检查 ---------------- */

export interface UserAccessSpace {
  workspaceId: string
  name: string
  slug: string
  spaceRole: string | null
  spaceRoleLabel: string
  inheritProjectRole: string | null
  inheritProjectRoleLabel: string
}

export interface UserAccessProjectRole {
  projectId: string
  name: string
  workspaceId: string
  role: string
  roleLabel: string
  expiresAt: string | null
}

export interface UserAccessView {
  instanceAdmin: boolean
  spaces: UserAccessSpace[]
  projectRoles: UserAccessProjectRole[]
}

export interface AccessCheckSource {
  role: string
  roleLabel: string
  scope: 'inherit' | 'project' | 'space' | string
}

export interface AccessCheckItem {
  code: string
  label: string
  group: string
  allow: boolean
  sources: AccessCheckSource[]
}

export interface AccessCheckResponse {
  userId: string
  projectId: string
  instanceAdmin: boolean
  space: { note: string; items: AccessCheckItem[] }
  project: { note: string; items: AccessCheckItem[] }
}

/* ---------------- 权限清单与设置 ---------------- */

export interface Perm {
  code: string
  label: string
  group: string
  description?: string
  tier: 'platform' | 'space' | 'project' | string
}

export interface PermGroups {
  platform: Perm[]
  space: Perm[]
  project: Perm[]
}

export interface AdminSettings {
  allowRegister: boolean
}

/* ---------------- 第三方登录方式 ---------------- */

export type ProviderKind = 'CUSTOM_HTTP' | 'OIDC'

export interface ProviderProvision {
  autoCreate: boolean
  /** 默认加入的空间标识/ID */
  joinSpace?: string | null
  spaceRole?: string | null
  projectRole?: string | null
  syncProfile: boolean
}

export interface LoginProvider {
  id: string
  code: string
  kind: ProviderKind
  displayName: string
  enabled: boolean
  /** PAGE 页面维护；FILE 由部署配置预置，只能停用不能编辑删除 */
  managedBy: 'PAGE' | 'FILE'
  provision: ProviderProvision
  users?: number
  lastLoginAt?: string | null
  secretSet?: boolean
}

export interface LoginProviderSaveBody {
  code: string
  kind: ProviderKind
  displayName: string
  enabled?: boolean
  /** 类型相关的配置 JSON，前端透传不解析 */
  config: Record<string, unknown>
  /** 不传表示保持已有密钥不变 */
  secret?: string
  provision: ProviderProvision
}

export interface ProviderTestStep {
  label: string
  ms?: number
  status?: string
}

export interface ProviderTestRequest {
  config?: Record<string, unknown>
  providerId?: string
  username: string
  password: string
}

export interface ProviderTestResponse {
  ok: boolean
  steps: ProviderTestStep[]
  subject?: string
  displayName?: string
  email?: string
  msg?: string
}

const enc = encodeURIComponent
const users = '/v1/admin/users'
const user = (id: string) => users + '/' + enc(id)
const providers = '/v1/admin/login-providers'

export const adminApi = {
  overview: () => http.get<AdminOverview>('/v1/admin/overview'),

  listUsers: (query: AdminUserQuery = {}) => {
    const params = new URLSearchParams()
    if (query.query) params.set('query', query.query)
    if (query.state) params.set('state', query.state)
    if (query.instanceAdmin !== undefined) params.set('instanceAdmin', String(query.instanceAdmin))
    if (query.page !== undefined) params.set('page', String(query.page))
    if (query.size !== undefined) params.set('size', String(query.size))
    const qs = params.toString()
    return http.get<AdminUserPage>(users + (qs ? '?' + qs : ''))
  },

  createUser: (body: AdminUserCreateBody) => http.post<AdminUserCreateResponse>(users, body),

  updateUser: (userId: string, body: AdminUserPatchBody) => http.patch<AdminUser>(user(userId), body),

  setState: (userId: string, state: 'ACTIVE' | 'DISABLED') =>
    http.post<{ state: 'ACTIVE' | 'DISABLED' }>(user(userId) + '/state', { state }),

  resetPassword: (userId: string) =>
    http.post<{ temporaryPassword: string }>(user(userId) + '/password-reset'),

  revokeSessions: (userId: string) =>
    http.post<{ revoked: boolean }>(user(userId) + '/sessions/revoke'),

  grantInstanceAdmin: (userId: string) =>
    http.put<{ instanceAdmin: boolean }>(user(userId) + '/instance-admin'),

  revokeInstanceAdmin: (userId: string) =>
    http.delete<{ instanceAdmin: boolean }>(user(userId) + '/instance-admin'),

  getSettings: () => http.get<AdminSettings>('/v1/admin/settings'),

  putSettings: (body: AdminSettings) => http.put<AdminSettings>('/v1/admin/settings', body),

  permissions: () => http.get<PermGroups>('/v1/admin/permissions'),

  access: (userId: string) => http.get<UserAccessView>(user(userId) + '/access'),

  accessCheck: (userId: string, projectId: string) =>
    http.get<AccessCheckResponse>(
      `/v1/admin/access/check?userId=${enc(userId)}&projectId=${enc(projectId)}`,
    ),

  /* -- 第三方登录方式 -- */

  listProviders: () => http.get<LoginProvider[]>(providers),

  createProvider: (body: LoginProviderSaveBody) => http.post<LoginProvider>(providers, body),

  updateProvider: (id: string, body: LoginProviderSaveBody) =>
    http.put<LoginProvider>(providers + '/' + enc(id), body),

  setProviderState: (id: string, enabled: boolean) =>
    http.put<{ enabled: boolean }>(providers + '/' + enc(id) + '/state', { enabled }),

  deleteProvider: (id: string) => http.delete<void>(providers + '/' + enc(id)),

  testProvider: (body: ProviderTestRequest) => http.post<ProviderTestResponse>(providers + '/test', body),
}
