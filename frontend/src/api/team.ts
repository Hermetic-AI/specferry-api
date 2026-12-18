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
