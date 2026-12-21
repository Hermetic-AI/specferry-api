<script setup lang="ts">
/**
 * 可编辑的「权限 × 角色」矩阵（用户与权限 › 角色与权限）：
 * 行 = 本层权限（中文名 + 分组），列 = 角色；内置角色只读，自定义角色可勾选保存。
 * 与团队页只读聚合用的 RoleMatrix 区分：这里面向 /workspaces/{id}/roles 的角色定义。
 */
import { computed, ref, watch } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import type { Perm } from '@/api/admin'
import type { WorkspaceRole } from '@/api/management'

const props = defineProps<{
  perms: Perm[]
  roles: WorkspaceRole[]
  /** 提交中禁用勾选与按钮 */
  busy?: boolean
}>()

const emit = defineEmits<{
  save: [roleId: string, actions: string[]]
  'discard': [roleId: string]
  delete: [role: WorkspaceRole]
}>()

/** roleId → 草稿勾选的权限编码清单（内置角色不进草稿） */
const drafts = ref<Record<string, string[]>>({})

const customRoles = computed(() => props.roles.filter((r) => !r.builtin))

function roleActions(role: WorkspaceRole): string[] {
  return drafts.value[role.id] ?? role.actions
}

function isDirty(role: WorkspaceRole): boolean {
  if (role.builtin) return false
  const draft = drafts.value[role.id]
  if (!draft) return false
  if (draft.length !== role.actions.length) return true
  const set = new Set(role.actions)
  return draft.some((code) => !set.has(code))
}

watch(
  () => props.roles,
  () => {
    drafts.value = {}
  },
  { deep: false },
)

function toggle(role: WorkspaceRole, code: string, on: boolean): void {
  if (role.builtin || props.busy) return
  const current = new Set(roleActions(role))
  if (on) current.add(code)
  else current.delete(code)
  drafts.value = { ...drafts.value, [role.id]: [...current] }
}

function save(role: WorkspaceRole): void {
  emit('save', role.id, roleActions(role))
}

function discard(role: WorkspaceRole): void {
  const next = { ...drafts.value }
  delete next[role.id]
  drafts.value = next
  emit('discard', role.id)
}

const groups = computed(() => {
  const map = new Map<string, Perm[]>()
  for (const p of props.perms) {
    const key = p.group || '其他'
    const list = map.get(key) ?? []
    list.push(p)
    map.set(key, list)
  }
  return [...map.entries()].map(([group, items]) => ({ group, items }))
})
</script>

<template>
  <div class="mxWrap">
    <table class="mx">
      <thead>
        <tr>
          <th class="permHead">权限</th>
          <th v-for="r in roles" :key="r.id" class="c">
            <div class="colRole" :class="{ custom: !r.builtin }">
              <span class="cut" :title="r.displayName">{{ r.displayName }}</span>
              <em>{{ r.builtin ? '内置 · 只读' : `自定义 · ${r.usage} 人使用` }}</em>
            </div>
            <div v-if="!r.builtin" class="colOps">
              <template v-if="isDirty(r)">
                <button class="btn small primary" :disabled="busy" @click="save(r)">保存</button>
                <button class="btn small" :disabled="busy" @click="discard(r)">放弃</button>
              </template>
              <template v-else>
                <button
                  class="btn small dangerText"
                  :disabled="busy"
                  :title="r.usage > 0 ? '有成员正在使用这个角色，请先调整成员' : '删除角色'"
                  @click="emit('delete', r)"
                >
                  删除
                </button>
              </template>
            </div>
          </th>
        </tr>
      </thead>
      <tbody>
        <template v-for="g in groups" :key="g.group">
          <tr class="grp">
            <td :colspan="roles.length + 1">{{ g.group }}</td>
          </tr>
          <tr v-for="p in g.items" :key="p.code">
            <td>
              {{ p.label }}
              <span v-if="p.description" class="desc">{{ p.description }}</span>
            </td>
            <td v-for="r in roles" :key="r.id" class="c">
              <label v-if="!r.builtin" class="cbLabel">
                <input
                  type="checkbox"
                  :checked="roleActions(r).includes(p.code)"
                  :disabled="busy"
                  :aria-label="`${r.displayName} · ${p.label}`"
                  @change="toggle(r, p.code, ($event.target as HTMLInputElement).checked)"
                />
              </label>
              <span v-else-if="r.actions.includes(p.code)" class="yes"><AppIcon name="check" :size="15" /></span>
              <span v-else class="no"><AppIcon name="minus" :size="15" /></span>
            </td>
          </tr>
        </template>
        <tr v-if="!perms.length">
          <td :colspan="roles.length + 1">
            <div class="empty">还没有本层权限清单。</div>
          </td>
        </tr>
      </tbody>
    </table>
    <div v-if="perms.length && !roles.length" class="empty">这一层还没有角色，点击「新建角色」创建。</div>
    <p v-if="customRoles.some((r) => isDirty(r))" class="sub" style="margin-top: 8px">
      有未保存的修改。保存后，使用这个角色的成员需要重新登录才会生效。
    </p>
  </div>
</template>

<script lang="ts">
export default { name: 'RoleMatrixEditable' }
</script>

<style scoped lang="less">
.mxWrap {
  border: 1px solid var(--line);
  border-radius: 10px;
  overflow: auto;
  background: var(--bg);
}
.mx {
  width: 100%;
  border-collapse: separate;
  border-spacing: 0;
  font-size: 13.5px;
  min-width: 640px;
}
.mx th {
  text-align: left;
  font-size: 12px;
  color: var(--muted);
  font-weight: 600;
  padding: 8px 12px;
  border-bottom: 1px solid var(--line);
  background: var(--soft, var(--hover));
  white-space: nowrap;
}
.mx td {
  padding: 8px 12px;
  border-bottom: 1px solid var(--line);
  vertical-align: middle;
}
.mx .c {
  text-align: center;
  width: 128px;
}
.mx tr.grp td {
  background: var(--soft, var(--hover));
  font-size: 12px;
  color: var(--muted);
  padding: 4px 12px;
  font-weight: 600;
}
.mx .desc {
  display: block;
  color: var(--muted);
  font-size: 12px;
  margin-top: 1px;
}
.permHead {
  min-width: 220px;
}
.colRole {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 1px;
  padding: 3px 8px;
  border-radius: 6px;
  font-size: 12.5px;
  color: var(--muted);
  font-weight: 600;
}
.colRole em {
  font-style: normal;
  font-size: 11px;
  color: var(--muted);
  font-weight: 500;
}
.colRole.custom {
  color: var(--ink);
}
.colOps {
  display: flex;
  gap: 6px;
  justify-content: center;
  margin-top: 5px;
}
.cbLabel {
  display: inline-grid;
  place-items: center;
}
.cbLabel input {
  width: 16px;
  height: 16px;
  accent-color: var(--accent);
  cursor: pointer;
}
.yes {
  color: var(--accent);
  display: inline-flex;
}
.no {
  color: var(--line);
  display: inline-flex;
}
.cut {
  max-width: 108px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.empty {
  padding: 28px 16px;
  text-align: center;
  color: var(--muted);
}
.dangerText {
  color: var(--danger, #ce4040);
}
</style>
