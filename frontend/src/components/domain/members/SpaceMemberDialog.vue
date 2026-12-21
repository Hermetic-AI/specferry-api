<script setup lang="ts">
/**
 * 空间成员表单字段（「添加成员」「修改角色」共用）。
 * 添加成员时额外要求平台用户名；两种模式都选择「空间角色」与「空间内项目角色」（不授予=空），
 * 并在选择管理员时给出影响提示。角色选项由宿主传入（来自 /workspaces/{id}/roles 角色清单），
 * 表单外壳（标题、提示语、取消/确认按钮）由宿主提供，这里只承载成员相关字段，
 * 供「空间与项目」弹窗、「用户与权限 › 空间与成员」等入口复用同一份交互。
 */
import { computed } from 'vue'
import type { RoleOption } from './memberView'

const username = defineModel<string>('username', { required: true })
const spaceRole = defineModel<string>('spaceRole', { required: true })
const projectRole = defineModel<string>('projectRole', { required: true })

const props = withDefaults(
  defineProps<{
    mode?: 'add' | 'change'
    spaceRoleOptions?: RoleOption[]
    projectRoleOptions?: RoleOption[]
  }>(),
  { mode: 'change', spaceRoleOptions: () => [], projectRoleOptions: () => [] },
)

/** 管理类空间角色影响提示：按选项中文名判断（旧内置 admin 编码一并覆盖）。 */
const adminWarning = computed(() => {
  if (!spaceRole.value) return false
  if (spaceRole.value === 'admin') return true
  return (
    props.spaceRoleOptions.find((o) => o.code === spaceRole.value)?.label.includes('管理员') ?? false
  )
})
</script>
<template>
  <label v-if="mode === 'add'"
    >平台用户名<input v-model="username" required maxlength="160" autocomplete="off"
  /></label>
  <label
    >空间角色<select v-model="spaceRole">
      <option value="">普通成员</option>
      <option v-for="o in spaceRoleOptions" :key="o.code" :value="o.code">{{ o.label }}</option>
    </select></label
  >
  <label
    >空间内项目角色<select v-model="projectRole">
      <option value="">不授予</option>
      <option v-for="o in projectRoleOptions" :key="o.code" :value="o.code">{{ o.label }}</option>
    </select>
    <small>授予后对这个空间里的全部项目生效（继承），之后可在「项目与成员」里单独调整。</small>
  </label>
  <p v-if="adminWarning" class="dangerText">该空间角色可管理空间、成员和全部项目。</p>
</template>
<style scoped lang="less">
label {
  display: grid;
  gap: 5px;
  margin-top: 13px;
}
input,
select {
  width: 100%;
  height: 36px;
  padding: 6px 10px;
  border: 1px solid var(--line);
  background: var(--bg);
  color: var(--ink);
  border-radius: 7px;
  font: inherit;
}
small,
p {
  display: block;
  color: var(--muted);
  margin: 5px 0;
  overflow-wrap: anywhere;
}
.dangerText {
  color: var(--danger, #ce4040);
}
</style>
