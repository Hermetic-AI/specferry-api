<script setup lang="ts">
/** 授予平台管理员弹窗：从已有账号里选一个人（状态正常、还不是平台管理员）。 */
import { computed, onMounted, ref } from 'vue'
import { adminApi, type AdminUser } from '@/api/admin'
import { useAdmin } from '@/stores/admin'
import { usePlatform } from '@/stores/platform'
import { useUi } from '@/stores/ui'

const admin = useAdmin()
const platform = usePlatform()
const ui = useUi()

const userId = ref('')
const candidates = ref<AdminUser[]>([])
const error = ref('')
const busy = ref(false)

onMounted(async () => {
  try {
    const res = await adminApi.listUsers({ size: 100 })
    candidates.value = res.users.filter(
      (u) => !u.instanceAdmin && u.state === 'ACTIVE' && u.userId !== platform.user?.userId,
    )
  } catch {
    candidates.value = []
  }
})

const canSubmit = computed(() => !!userId.value && !busy.value)

async function submit(): Promise<void> {
  error.value = ''
  busy.value = true
  try {
    await admin.setInstanceAdmin(userId.value, true)
    ui.closeModal()
    ui.toast('已设为平台管理员')
  } catch (err) {
    error.value = admin.errorInfo(err).message
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <form @submit.prevent="submit">
    <label
      >账号
      <select v-model="userId" class="field">
        <option value="">请选择</option>
        <option v-for="u in candidates" :key="u.userId" :value="u.userId">
          {{ u.displayName }}（{{ u.username }}）
        </option>
      </select>
      <small>只能选择状态正常且还不是平台管理员的账号。要授予的人还没有账号时，先到「用户」里创建。</small>
    </label>
    <div class="warnBox">
      <span>
        对方可以管理全部账号、空间与角色，查看全部审计日志。不会因此获得项目内容的读取权限。
      </span>
    </div>
    <p v-if="error" class="dangerText" role="alert">{{ error }}</p>
    <div class="actions">
      <button type="button" class="btn" :disabled="busy" @click="ui.closeModal()">取消</button>
      <button type="submit" class="btn primary" :disabled="!canSubmit">
        {{ busy ? '授予中…' : '授予平台管理员' }}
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
small {
  color: var(--muted);
}
.warnBox {
  display: flex;
  gap: 9px;
  padding: 10px 12px;
  border-radius: 8px;
  background: #b26a0512;
  color: #7a4a04;
  font-size: 13px;
  line-height: 1.55;
  margin-top: 12px;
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
