/**
 * 项目成员、角色与审计查询客户端（对齐后端 MemberController / AuditController 真实契约）。
 *
 * 路由（相对 /api 基址）：
 * - GET    /v1/projects/{projectId}/members
 * - POST   /v1/projects/{projectId}/members
 * - PATCH  /v1/projects/{projectId}/members/{userId}
 * - DELETE /v1/projects/{projectId}/members/{userId}
 * - GET    /v1/projects/{projectId}/members/{userId}/effective-permissions?action=
 * - GET    /v1/audits?projectId=&actorId=&action=&resourceType=&resourceId=&traceId=&from=&to=&page=&size=
 *
 * 说明：后端当前未提供「角色定义列表」与「审计服务端导出」接口；
 * 角色选项由成员当前生效角色与内置默认角色汇总而成，导出在本机生成当前页文件。
 */
import { http, isApiError } from '@/api/http'

export interface MemberRoleAssignment {
  roleCode: string
  scope: 'workspace' | 'project' | string
  scopeId: string
  expiresAt: string | null
}

export interface ProjectMemberView {
  userId: string
  username: string
  displayName: string
  state: string
  roles: MemberRoleAssignment[]
  permissions: string[]
}

export interface MemberGrantRequest {
  username: string
  roleCode: string
  expiresAt?: string | null
}

export interface MemberUpdateRequest {
  roleCode: string
  expiresAt?: string | null
}

export interface MemberRemovalResponse {
  projectId: string
  userId: string
  removed: boolean
}

export interface PermissionGrant {
  action: string
  roleCode: string
  roleId: string
  scopeType: string
  scopeId: string
  expiresAt: string | null
}

export interface EffectivePermissionsResponse {
  projectId: string
  userId: string
  username: string
  displayName: string
  state: string
  actions: string[]
  grants: PermissionGrant[]
}

export interface AuditEventView {
  eventId: string
  workspaceId: string
  projectId: string | null
  actorId: string
  action: string
  resourceType: string | null
  resourceId: string | null
  decision: string
  reasonCode: string
  traceId: string | null
  createdAt: string
}

export interface AuditPageResponse {
  items: AuditEventView[]
  total: number
  page: number
  size: number
}

export interface AuditQuery {
  projectId?: string
  workspaceId?: string
  actorId?: string
  action?: string
  resourceType?: string
  resourceId?: string
  traceId?: string
  /** ISO-8601 Instant 文本 */
  from?: string
  /** ISO-8601 Instant 文本 */
  to?: string
  page?: number
  size?: number
}

const enc = encodeURIComponent

export interface GrantableRole {
  code: string
  actions: string[]
}

export const teamApi = {
  listRoles: (projectId: string) =>
    http.get<GrantableRole[]>(`/v1/projects/${enc(projectId)}/members/roles`, {timeoutMs:10000}),
  listMembers(projectId: string, signal?: AbortSignal) {
    return http.get<ProjectMemberView[]>(`/v1/projects/${enc(projectId)}/members`, {
      signal,
      timeoutMs: 10000,
    })
  },

  grantMember(projectId: string, body: MemberGrantRequest, signal?: AbortSignal) {
    return http.post<ProjectMemberView>(`/v1/projects/${enc(projectId)}/members`, body, {
      signal,
      timeoutMs: 15000,
    })
  },

  updateMember(projectId: string, userId: string, body: MemberUpdateRequest, signal?: AbortSignal) {
    return http.patch<ProjectMemberView>(
      `/v1/projects/${enc(projectId)}/members/${enc(userId)}`,
      body,
      { signal, timeoutMs: 15000 },
    )
  },

  removeMember(projectId: string, userId: string, signal?: AbortSignal) {
    return http.delete<MemberRemovalResponse>(
      `/v1/projects/${enc(projectId)}/members/${enc(userId)}`,
      { signal, timeoutMs: 15000 },
    )
  },

  effectivePermissions(
    projectId: string,
    userId: string,
    action?: string,
    signal?: AbortSignal,
  ) {
    const query = action ? `?action=${enc(action)}` : ''
    return http.get<EffectivePermissionsResponse>(
      `/v1/projects/${enc(projectId)}/members/${enc(userId)}/effective-permissions${query}`,
      { signal, timeoutMs: 10000 },
    )
  },

  listAudits(query: AuditQuery, signal?: AbortSignal) {
    const params = new URLSearchParams()
    const keys: (keyof AuditQuery)[] = [
      'projectId',
      'workspaceId',
      'actorId',
      'action',
      'resourceType',
      'resourceId',
      'traceId',
      'from',
      'to',
      'page',
      'size',
    ]
    for (const key of keys) {
      const value = query[key]
      if (value !== undefined && value !== '') params.set(key, String(value))
    }
    const qs = params.toString()
    return http.get<AuditPageResponse>(`/v1/audits${qs ? `?${qs}` : ''}`, {
      signal,
      timeoutMs: 15000,
    })
  },
}

/** 路由未部署/服务端尚未提供该接口（旧版本服务端或未实现）：404/405/501。 */
export function isEndpointUnavailable(err: unknown): boolean {
  if (!isApiError(err)) return false
  if (err.status === 405 || err.status === 501) return true
  return err.status === 404 && (err.code === 'NOT_FOUND' || err.code === 'HTTP_404')
}

export const BUILTIN_ROLE_CODES = ['admin', 'developer'] as const

export function roleLabel(code: string): string {
  switch (code) {
    case 'admin':
      return '管理员'
    case 'developer':
      return '开发者'
    case 'readonly':
    case 'read_only':
    case 'viewer':
      return '只读成员'
    default:
      return code
  }
}

/** 审计动作中文名（账号与角色管理类事件）；权限类动作回落到 permissionLabel。 */
const AUDIT_ACTION_LABELS: Record<string, string> = {
  'auth.login': '登录',
  'auth.logout': '退出登录',
  'auth.bootstrap': '初始化引导',
  'auth.password_change': '修改自己的密码',
  'user.create': '新建账号',
  'user.update': '编辑资料',
  'user.disable': '停用账号',
  'user.enable': '启用账号',
  'user.auto_provision': '第三方登录自动建号',
  'user.password_reset': '重置密码',
  'user.sessions_revoke': '强制下线',
  'instance_admin.grant': '授予平台管理员',
  'instance_admin.revoke': '取消平台管理员',
  'setting.update': '修改安全设置',
  'workspace.member_add': '添加空间成员',
  'workspace.member_update': '调整空间角色',
  'workspace.inherit': '调整空间内项目角色',
  'workspace.member_remove': '移除空间成员',
  'workspace.role_update': '修改空间角色权限',
  'workspace.update': '修改空间设置',
  'project.role_create': '新建项目角色',
  'project.role_update': '修改项目角色权限',
  'member.grant': '项目专属授权',
  'member.role_change': '调整项目专属角色',
  'member.remove': '移除项目专属角色',
  'project.create': '新建项目',
  'project.update': '编辑项目',
  'project.archive': '归档项目',
  'project.restore': '恢复项目',
  'line.create': '新建协作线',
  'docs.publish': '发布文档站',
  'docs.share': '创建外链',
}

/** 审计动作显示文本：已知动作显示中文，权限类动作显示权限中文名，编码不上屏。 */
export function auditActionLabel(action: string): string {
  const known = AUDIT_ACTION_LABELS[action]
  if (known) return known
  if (action.startsWith('login_provider.')) return '登录方式维护'
  if (action in PROJECT_ACTION_LABELS) return PROJECT_ACTION_LABELS[action] ?? action
  return action
}

/**
 * 项目权限码 → 中文名的权威映射（18 项）。
 * 成员页面拿不到 /admin/permissions 时用它兜底，编码不出现在可见文本里。
 */
export const PROJECT_ACTION_LABELS: Record<string, string> = {
  'contract.read': '读取接口与文档',
  'contract.write': '编辑接口结构',
  'manual.write': '修改人工说明',
  'test.write': '编辑样例与测试',
  'request.run': '普通环境运行',
  'environment.use': '使用环境',
  'environment.manage': '管理环境配置',
  'production.run': '生产环境运行',
  'secret.use': '使用密钥',
  'secret.rotate': '轮换密钥',
  'project.export': '导出项目',
  'project.sync': 'Git 同步',
  'docs.publish': '发布文档站',
  'docs.share': '创建外链',
  'proposal.create': '提交变更提案',
  'proposal.approve': '批准变更',
  'member.manage': '管理项目',
  'audit.read': '查看项目审计',
}

/** 权限动作中文名：映射表未收录时返回「未知权限」。 */
export function permissionLabel(code: string): string {
  return PROJECT_ACTION_LABELS[code] ?? '未知权限'
}

/** 把权限编码清单渲染成中文顿串（有效权限列 / 弹窗说明共用）。 */
export function permissionListText(codes: string[] | undefined | null): string {
  if (!codes?.length) return ''
  return codes.map(permissionLabel).join('、')
}
