<script setup lang="ts">
/** 编辑资料弹窗：显示名与联系邮箱。登录名创建后不可修改。 */
import { ref } from 'vue'
import type { AdminUser } from '@/api/admin'
import { useAdmin } from '@/stores/admin'
import { useUi } from '@/stores/ui'
import PlatformErrorBox from '@/components/feedback/PlatformErrorBox.vue'

const props = defineProps<{ user: AdminUser }>()

const admin = useAdmin()
const ui = useUi()

const displayName = ref(props.user.displayName)
const contactEmail = ref(props.user.contactEmail ?? '')
const localError = ref('')

async function submit(): Promise<void> {
  localError.value = ''
  const name = displayName.value.trim()
  if (!name) {
    localError.value = '请填写显示名'
    return
  }
  try {
    await admin.updateUser(props.user.userId, {
      displayName: name,
      contactEmail: contactEmail.value.trim() || null,
    })
    ui.closeModal()
    ui.toast('资料已保存')
  } catch (err) {
    localError.value = admin.errorInfo(err).message
  }
}
</script>
<template>
  <form @submit.prevent="submit">
    <p class="sub">{{ user.username }} · 登录名创建后不可修改</p>
    <label
      >显示名
      <input v-model="displayName" required maxlength="255" />
    </label>
    <label
      >联系邮箱
      <input v-model="contactEmail" type="email" placeholder="name@example.com" />
      <small>只用于展示，不作为登录凭据。</small>
    </label>
    <PlatformErrorBox v-if="admin.actionError" :info="admin.actionError" />
    <p v-if="localError" class="dangerText" role="alert">{{ localError }}</p>
    <div class="actions">
      <button type="button" class="btn" :disabled="admin.mutationBusy" @click="ui.closeModal()">取消</button>
      <button type="submit" class="btn primary" :disabled="admin.mutationBusy">
        {{ admin.mutationBusy ? '保存中…' : '保存' }}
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
small {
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
