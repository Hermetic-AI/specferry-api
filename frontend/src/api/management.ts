import { http } from '@/api/http'
import type { ProjectView } from '@/api/types'

type State = 'ACTIVE' | 'ARCHIVED'
export interface ManagedSpace {
  workspaceId: string
  displayName: string
  slug: string
  state: State
  canManage: boolean
}
export interface ManagedProject extends ProjectView {
  state: State
  canManage: boolean
  canRead: boolean
}
/**
 * 空间成员（两字段）：spaceRole 为空间角色编码（空 = 普通空间成员），
 * projectRole 为「空间内项目角色」编码（空 = 不授予，进不了项目）。
 * 编码只在内部做 key，界面一律显示角色清单接口返回的中文名。
 */
export interface SpaceMember {
  userId: string
  username: string | null
  displayName: string
  spaceRole: string | null
  projectRole: string | null
}
export interface SpaceMemberRolesBody {
  spaceRole?: string | null
  projectRole?: string | null
}
export interface AddSpaceMemberBody extends SpaceMemberRolesBody {
  username: string
}
/** 角色定义（/workspaces/{id}/roles）：actions 是权限编码清单，界面显示要经中文映射。 */
export interface WorkspaceRole {
  id: string
  code: string
  displayName: string
  description: string | null
  builtin: boolean
  kind: 'SPACE' | 'PROJECT' | string
  projectId: string | null
  projectName?: string | null
  actions: string[]
  usage: number
}
export interface WorkspaceRoleSaveBody {
  code: string
  kind: 'SPACE' | 'PROJECT'
  displayName: string
  description?: string | null
  projectId?: string | null
  actions: string[]
}
export interface WorkspaceRoleUpdateBody {
  displayName?: string
  description?: string | null
  actions?: string[]
}
type Details = { displayName: string; slug: string }
type OK = { ok: boolean }

const spaces = '/v1/workspaces'
const space = (id: string) => spaces + '/' + encodeURIComponent(id)
const project = (id: string) => '/v1/projects/' + encodeURIComponent(id)
const member = (id: string, userId: string) => space(id) + '/members/' + encodeURIComponent(userId)
const role = (id: string, roleId: string) => space(id) + '/roles/' + encodeURIComponent(roleId)

export const management = {
  list: () => http.get<ManagedSpace[]>(spaces + '/management'),
  create: (data: Details) => http.post<ManagedSpace>(spaces, data),
  edit: (id: string, data: Details) => http.patch<ManagedSpace>(space(id), data),
  archive: (id: string) => http.post<OK>(space(id) + '/archive'),
  restore: (id: string) => http.post<OK>(space(id) + '/restore'),
  remove: (id: string) => http.delete<OK>(space(id)),
  members: (id: string) => http.get<SpaceMember[]>(space(id) + '/members'),
  addMember: (id: string, body: AddSpaceMemberBody) =>
    http.post<OK>(space(id) + '/members', body),
  changeRole: (id: string, userId: string, body: SpaceMemberRolesBody) =>
    http.patch<OK>(member(id, userId), body),
  removeMember: (id: string, userId: string) => http.delete<OK>(member(id, userId)),
  /** 本空间的角色清单（kind=SPACE 空间角色 / PROJECT 项目角色，可带 projectId 过滤项目专属）。 */
  roles: (id: string, kind?: 'SPACE' | 'PROJECT', projectId?: string) => {
    const params = new URLSearchParams()
    if (kind) params.set('kind', kind)
    if (projectId) params.set('projectId', projectId)
    const qs = params.toString()
    return http.get<WorkspaceRole[]>(space(id) + '/roles' + (qs ? '?' + qs : ''))
  },
  createRole: (id: string, body: WorkspaceRoleSaveBody) => http.post<WorkspaceRole>(space(id) + '/roles', body),
  updateRole: (id: string, roleId: string, body: WorkspaceRoleUpdateBody) =>
    http.put<WorkspaceRole>(role(id, roleId), body),
  deleteRole: (id: string, roleId: string) => http.delete<OK>(role(id, roleId)),
  projects: (id: string) => http.get<ManagedProject[]>(space(id) + '/projects'),
  editProject: (id: string, data: Details) => http.patch<ProjectView>(project(id), data),
  archiveProject: (id: string) =>
    http.post<{ syncBindingCount: number; releaseCount: number }>(project(id) + '/archive'),
  removeProject: (id: string) => http.delete<void>(project(id)),
  restoreProject: (id: string) => http.post<ProjectView>(project(id) + '/restore'),
}
