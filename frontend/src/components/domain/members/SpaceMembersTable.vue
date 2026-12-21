<script setup lang="ts">
/**
 * 空间成员表（成员、空间角色、空间内项目角色与操作列）。
 * 「空间与项目」弹窗 › 空间成员页签与「用户与权限 › 空间与成员」共用同一份 UI：
 * 同一张表、同一套下拉。角色选项由宿主传入（来自 /workspaces/{id}/roles 角色清单），
 * 这里只负责展示并回抛 添加成员 / changeRoles(member, {spaceRole, projectRole}) / 移除 操作。
 * 类名沿用宿主原有 .bar / .results / .record（scoped 隔离，不与宿主冲突），
 * 行元素同时是 e2e（management-live）的定位目标，勿改名。
 * 界面只显示角色中文名（label），编码仅作下拉的内部 value。
 */
import { reactive, watch } from 'vue'
import type { SpaceMember } from '@/api/management'
import type { RoleOption } from './memberView'

const props = withDefaults(
  defineProps<{
    members: SpaceMember[]
    /** 当前登录用户 ID：用于「（我）」标注，并隐藏对自己的修改/移除操作 */
    currentUserId?: string
    /** 空间角色选项（不含「普通成员」空选项，由组件内置） */
    spaceRoleOptions?: RoleOption[]
    /** 空间内项目角色选项（继承到全部项目；不含「不授予」空选项） */
    projectRoleOptions?: RoleOption[]
  }>(),
  { spaceRoleOptions: () => [], projectRoleOptions: () => [] },
)

const emit = defineEmits<{
  add: []
  changeRoles: [member: SpaceMember, roles: { spaceRole: string | null; projectRole: string | null }]
  remove: [member: SpaceMember]
}>()

/** 行内两个下拉的草稿值（'' 表示清除：普通成员 / 不授予）；成员列表刷新后重置。 */
const drafts = reactive<Record<string, { spaceRole: string; projectRole: string }>>({})

watch(
  () => props.members,
  (members) => {
    for (const key of Object.keys(drafts)) delete drafts[key]
    for (const m of members)
      drafts[m.userId] = { spaceRole: m.spaceRole ?? '', projectRole: m.projectRole ?? '' }
  },
  { immediate: true, deep: true },
)

function optionLabel(options: RoleOption[], code: string | null): string {
  if (!code) return ''
  return options.find((o) => o.code === code)?.label ?? code
}

function onChange(m: SpaceMember): void {
  const draft = drafts[m.userId]
  if (!draft) return
  emit('changeRoles', m, { spaceRole: draft.spaceRole || null, projectRole: draft.projectRole || null })
}
</script>
<template>
  <div class="spaceMembers">
    <div class="bar">
      <span>{{ members.length }} 位成员</span
      ><button class="btn primary" @click="emit('add')">＋ 添加成员</button>
    </div>
    <div class="results">
      <div v-for="m in members" :key="m.userId" class="record">
        <div>
          <strong>{{ m.displayName }}</strong> {{ m.userId === currentUserId ? '（我）' : ''
          }}<small
            >{{ m.username || m.displayName }} ·
            {{ m.spaceRole ? optionLabel(spaceRoleOptions, m.spaceRole) : '普通成员'
            }}<template v-if="m.projectRole">
              · 项目角色 {{ optionLabel(projectRoleOptions, m.projectRole) }}</template
            ></small
          >
        </div>
        <template v-if="m.userId !== currentUserId">
          <label class="cellSelect"
            >空间角色
            <select v-model="drafts[m.userId]!.spaceRole" aria-label="空间角色" @change="onChange(m)">
              <option value="">普通成员</option>
              <option v-for="o in spaceRoleOptions" :key="o.code" :value="o.code">
                {{ o.label }}
              </option>
            </select>
          </label>
          <label class="cellSelect"
            >空间内项目角色
            <select
              v-model="drafts[m.userId]!.projectRole"
              aria-label="空间内项目角色"
              @change="onChange(m)"
            >
              <option value="">不授予</option>
              <option v-for="o in projectRoleOptions" :key="o.code" :value="o.code">
                {{ o.label }}
              </option>
            </select>
          </label>
          <button class="dangerText" @click="emit('remove', m)">移除</button>
        </template>
      </div>
    </div>
  </div>
</template>
<style scoped lang="less">
.spaceMembers button {
  white-space: nowrap;
}
.spaceMembers button:disabled {
  opacity: 0.55;
  cursor: wait;
}
.bar,
.record {
  display: flex;
  gap: 12px;
  align-items: center;
  justify-content: space-between;
}
.record > div {
  flex: 1;
  min-width: 0;
}
.results {
  max-height: 42dvh;
  overflow: auto;
  margin-top: 10px;
}
.record {
  padding: 14px 2px;
  border-bottom: 1px solid var(--line);
  overflow-wrap: anywhere;
}
.record:last-child {
  border: 0;
}
.record strong {
  color: var(--ink);
}
.record button:not(.btn) {
  padding: 7px 3px;
}
.spaceMembers small {
  display: block;
  color: var(--muted);
  margin: 5px 0;
  overflow-wrap: anywhere;
}
.spaceMembers .dangerText {
  color: var(--danger, #ce4040);
}
.cellSelect {
  display: grid;
  gap: 3px;
  font-size: 12px;
  color: var(--muted);
  flex: none;
}
.cellSelect select {
  height: 32px;
  min-width: 128px;
  padding: 4px 8px;
  border: 1px solid var(--line);
  background: var(--bg);
  color: var(--ink);
  border-radius: 7px;
  font: inherit;
}
@media (max-width: 520px) {
  .bar,
  .record {
    flex-wrap: wrap;
    gap: 7px;
  }
  .record > div {
    flex-basis: 100%;
  }
}
</style>
