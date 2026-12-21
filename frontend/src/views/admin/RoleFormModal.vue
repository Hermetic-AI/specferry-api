<script setup lang="ts">
/**
 * 新建角色弹窗：名称 / 说明。角色编码由前端生成（仅作内部 key，不在界面显示），
 * 权限在创建后于矩阵里勾选保存。
 */
import { computed, ref } from 'vue'
import { management } from '@/api/management'
import { platformErrorInfo } from '@/stores/platform'
import { useUi } from '@/stores/ui'

const props = defineProps<{
  workspaceId: string
  kind: 'SPACE' | 'PROJECT'
  /** 项目专属角色时传项目 ID */
  projectId?: string | null
  scopeName: string
}>()

const ui = useUi()
const displayName = ref('')
const description = ref('')
const error = ref('')
const busy = ref(false)

const canSubmit = computed(() => !!displayName.value.trim() && !busy.value)

async function submit(): Promise<void> {
  error.value = ''
  busy.value = true
  try {
    // 编码仅在接口内部作 key：用随机段生成，保证 [a-z0-9-] 且不含用户输入
    const code = `custom-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`
    await management.createRole(props.workspaceId, {
      code,
      kind: props.kind,
      displayName: displayName.value.trim(),
      description: description.value.trim() || null,
      projectId: props.projectId ?? null,
      actions: [],
    })
    ui.closeModal()
    ui.toast('角色已创建，在矩阵里勾选权限后保存')
  } catch (err) {
    error.value = platformErrorInfo(err).message
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <form @submit.prevent="submit">
    <p class="sub">{{ scopeName }}</p>
    <label
      >角色名称
      <input v-model="displayName" required maxlength="64" placeholder="如：运维" />
    </label>
    <label
      >说明
      <input v-model="description" maxlength="255" placeholder="一句话说明这个角色能做什么" />
    </label>
    <p v-if="error" class="dangerText" role="alert">{{ error }}</p>
    <p class="sub">创建后在矩阵里勾选本层权限。</p>
    <div class="actions">
      <button type="button" class="btn" :disabled="busy" @click="ui.closeModal()">取消</button>
      <button type="submit" class="btn primary" :disabled="!canSubmit">
        {{ busy ? '创建中…' : '创建角色' }}
      </button>
    </div>
  </form>
</template>
<style scoped lang="less">
label {
  display: grid;
  gap: 5px;
  margin-top: 13px;
}
input {
  width: 100%;
  height: 36px;
  padding: 6px 10px;
  border: 1px solid var(--line);
  background: var(--bg);
  color: var(--ink);
  border-radius: 7px;
  font: inherit;
}
.sub {
  color: var(--muted);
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
