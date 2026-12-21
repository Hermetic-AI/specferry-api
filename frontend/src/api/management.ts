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
export interface SpaceMember {
  userId: string
  username: string | null
  displayName: string
  role: string | null
}
type Details = { displayName: string; slug: string }
type OK = { ok: boolean }

const spaces = '/v1/workspaces'
const space = (id: string) => spaces + '/' + encodeURIComponent(id)
const project = (id: string) => '/v1/projects/' + encodeURIComponent(id)
const member = (id: string, userId: string) => space(id) + '/members/' + encodeURIComponent(userId)

export const management = {
  list: () => http.get<ManagedSpace[]>(spaces + '/management'),
  create: (data: Details) => http.post<ManagedSpace>(spaces, data),
  edit: (id: string, data: Details) => http.patch<ManagedSpace>(space(id), data),
  archive: (id: string) => http.post<OK>(space(id) + '/archive'),
  restore: (id: string) => http.post<OK>(space(id) + '/restore'),
  remove: (id: string) => http.delete<OK>(space(id)),
  members: (id: string) => http.get<SpaceMember[]>(space(id) + '/members'),
  addMember: (id: string, username: string, role: string) =>
    http.post<OK>(space(id) + '/members', { username, role }),
  changeRole: (id: string, userId: string, role: string) =>
    http.patch<OK>(member(id, userId), { role }),
  removeMember: (id: string, userId: string) => http.delete<OK>(member(id, userId)),
  projects: (id: string) => http.get<ManagedProject[]>(space(id) + '/projects'),
  editProject: (id: string, data: Details) => http.patch<ProjectView>(project(id), data),
  archiveProject: (id: string) =>
    http.post<{ syncBindingCount: number; releaseCount: number }>(project(id) + '/archive'),
  removeProject: (id: string) => http.delete<void>(project(id)),
  restoreProject: (id: string) => http.post<ProjectView>(project(id) + '/restore'),
}
