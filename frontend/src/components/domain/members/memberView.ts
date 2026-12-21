/**
 * 项目成员行的展示辅助：成员姓名清洗与角色标签文本。
 * 由 ProjectMembersTable（成员列表）与 RoleMatrix（角色聚合）共用，
 * 保证成员搜索过滤与表格展示口径一致。
 *
 * 界面只显示中文名：角色名优先取宿主传入的 labelMap（来自角色清单接口的 displayName），
 * 权限码经 permissionLabel 映射为中文名，编码不出现在可见文本里。
 */
import {
  permissionLabel,
  permissionListText,
  roleLabel,
  type ProjectMemberView,
} from '@/api/team'

/** 角色下拉选项：编码只作内部 key，界面显示 label（来自角色清单接口的 displayName）。 */
export interface RoleOption {
  code: string
  label: string
}

export { permissionLabel, permissionListText }

/** 成员显示名：清洗无效字符后仍为空则回落到登录名。 */
export function memberName(m: ProjectMemberView): string {
  return m.displayName?.replace(/[?？\uFFFD]/g, '').trim() ? m.displayName : m.username
}

/**
 * 成员角色标签：作用域 + 角色名（+ 到期日），无项目角色时给出说明文案。
 * labels 是「角色编码 → 显示名」映射（宿主从角色清单接口取得），未命中时回落到内置角色名。
 */
export function memberRoleTags(
  member: ProjectMemberView,
  labels?: Record<string, string>,
): string[] {
  const roles = member.roles ?? []
  if (!roles.length) return ['无项目角色（可能仅空间级）']
  return roles.map((r) => {
    const scope = r.scope === 'project' ? '项目' : r.scope === 'workspace' ? '空间' : r.scope
    const exp = r.expiresAt ? ` 至 ${new Date(r.expiresAt).toLocaleDateString()}` : ''
    return `${scope}${labels?.[r.roleCode] ?? roleLabel(r.roleCode)}${exp}`
  })
}
