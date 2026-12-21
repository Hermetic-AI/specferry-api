<script setup lang="ts">
/**
 * 「添加成员」弹窗（用户与权限 › 空间与成员）：共享的 SpaceMemberDialog 字段 +
 * 提交到 /workspaces/{id}/members（两字段）。空间已由外层面板选定。
 */
import { computed, onMounted, ref } from 'vue'
import { management } from '@/api/management'
import { platformErrorInfo } from '@/stores/platform'
import { useUi } from '@/stores/ui'
import SpaceMemberDialog from '@/components/domain/members/SpaceMemberDialog.vue'
import type { RoleOption } from '@/components/domain/members/memberView'

const props = defineProps<{ workspaceId: string; spaceName: string }>()

const ui = useUi()
const username = ref('')
const spaceRole = ref('')
const projectRole = ref('')
const spaceRoleOptions = ref<RoleOption[]>([])
const projectRoleOptions = ref<RoleOption[]>([])
const error = ref('')
const busy = ref(false)

onMounted(async () => {
  try {
    const roles = await management.roles(props.workspaceId)
    spaceRoleOptions.value = roles
      .filter((r) => r.kind === 'SPACE')
      .map((r) => ({ code: r.code, label: r.displayName }))
    projectRoleOptions.value = roles
      .filter((r) => r.kind === 'PROJECT' && !r.projectId)
      .map((r) => ({ code: r.code, label: r.displayName }))
    if (!projectRole.value) projectRole.value = projectRoleOptions.value[0]?.code ?? ''
  } catch {
    /* 角色清单不可用时下拉为空 */
  }
})

const canSubmit = computed(() => !!username.value.trim() && !busy.value)

async function submit(): Promise<void> {
  error.value = ''
  if (!username.value.trim()) {
    error.value = '请填写平台用户名'
    return
  }
  busy.value = true
  try {
    await management.addMember(props.workspaceId, {
      username: username.value.trim(),
      spaceRole: spaceRole.value || null,
      projectRole: projectRole.value || null,
    })
    ui.closeModal()
    ui.toast('已添加成员。调整角色后对方需重新登录。')
  } catch (err) {
    const info = platformErrorInfo(err)
    error.value = info.errors?.map((e) => e.message).join('；') || info.message
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <form @submit.prevent="submit">
    <p class="sub">加入「{{ spaceName }}」· 只能添加已存在的平台账号</p>
    <SpaceMemberDialog
      v-model:username="username"
      v-model:space-role="spaceRole"
      v-model:project-role="projectRole"
      mode="add"
      :space-role-options="spaceRoleOptions"
      :project-role-options="projectRoleOptions"
    />
    <p v-if="error" class="dangerText" role="alert">{{ error }}</p>
    <div class="actions">
      <button type="button" class="btn" :disabled="busy" @click="ui.closeModal()">取消</button>
      <button type="submit" class="btn primary" :disabled="!canSubmit">
        {{ busy ? '提交中…' : '添加成员' }}
      </button>
    </div>
  </form>
</template>
<style scoped lang="less">
.sub {
  color: var(--muted);
  margin: 0 0 4px;
}
.dangerText {
  color: var(--danger, #ce4040);
  margin-top: 8px;
}
.actions {
  margin-top: 20px;
  display: flex;
  justify-content: flex-end;
  gap: 12px;
}
</style>
