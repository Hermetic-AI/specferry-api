<script setup lang="ts">
/**
 * 「角色与权限」页签的只读聚合展示。
 * 服务端当前没有角色定义清单接口，这里从项目成员当前生效角色 / 有效权限聚合出
 * 「项目角色分布」与「成员有效权限」两张表；结构、文案与原团队页页签保持一致，
 * 便于后续与独立管理页复用同一份展示。
 * 界面只显示中文名：角色列显示 label（宿主可传角色清单的映射），权限显示中文名，编码不上屏。
 */
import { computed } from 'vue'
import STable from '@/components/data/STable.vue'
import type { ProjectMemberView } from '@/api/team'
import { roleLabel } from '@/api/team'
import { memberRoleTags, permissionListText } from './memberView'

const props = withDefaults(
  defineProps<{
    members: ProjectMemberView[]
    /** 无 member.manage 时不展示聚合结果，只提示权限要求 */
    canManage?: boolean
    /** 角色编码 → 显示名（来自角色清单接口）；未命中回落到内置角色中文名。 */
    roleLabels?: Record<string, string>
  }>(),
  { canManage: false, roleLabels: () => ({}) },
)

const labelOf = (code: string): string => props.roleLabels[code] ?? roleLabel(code)

const roleSummaries = computed(() => {
  const map = new Map<string, { roleCode: string; members: string[]; scopes: Set<string> }>()
  for (const member of props.members) {
    for (const role of member.roles ?? []) {
      const code = role.roleCode
      if (!code) continue
      let item = map.get(code)
      if (!item) {
        item = { roleCode: code, members: [], scopes: new Set<string>() }
        map.set(code, item)
      }
      item.members.push(member.displayName || member.username)
      item.scopes.add(role.scope === 'workspace' ? '空间' : role.scope === 'project' ? '项目' : role.scope)
    }
  }
  return [...map.values()]
    .map((x) => ({
      roleCode: x.roleCode,
      label: labelOf(x.roleCode),
      memberCount: x.members.length,
      members: x.members,
      scopes: [...x.scopes],
    }))
    .sort((a, b) => a.label.localeCompare(b.label, 'zh'))
})

const tagsOf = (m: ProjectMemberView): string[] => memberRoleTags(m, props.roleLabels)
const permsOf = (m: ProjectMemberView): string => permissionListText(m.permissions) || '—'
</script>
<template>
  <div class="notice">
    以下角色标签与权限由项目成员当前生效角色 / 有效权限聚合而来，角色与权限以服务端授权结果为准。
  </div>
  <div v-if="!canManage" class="notice">
    需要管理项目权限才能查看项目成员角色汇总；上方展示你的本人有效权限。
  </div>
  <template v-else>
    <h2>项目角色分布</h2>
    <STable v-if="roleSummaries.length" :heads="['角色', '作用域', '成员数', '成员']">
      <tr v-for="r in roleSummaries" :key="r.roleCode">
        <td>{{ r.label }}</td>
        <td>{{ r.scopes.join('、') }}</td>
        <td>{{ r.memberCount }}</td>
        <td>{{ r.members.join('、') }}</td>
      </tr>
    </STable>
    <div v-else class="notice">暂无角色绑定数据（可能成员列表未加载或为空）。</div>
    <h2>成员有效权限</h2>
    <STable v-if="members.length" :heads="['成员', '当前角色', '有效权限']">
      <tr v-for="m in members" :key="m.userId">
        <td>{{ m.displayName || m.username }}</td>
        <td>
          <span v-for="(r, i) in tagsOf(m)" :key="i" class="tag" style="margin-right: 4px">{{ r }}</span>
        </td>
        <td>
          <div class="sub" style="word-break: break-all">
            {{ permsOf(m) }}
          </div>
        </td>
      </tr>
    </STable>
    <div v-else class="notice">暂无成员有效权限数据。</div>
  </template>
</template>
