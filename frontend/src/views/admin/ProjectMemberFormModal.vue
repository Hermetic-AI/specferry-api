<script setup lang="ts">
/**
 * 项目成员弹窗（授予 / 调整角色共用）：角色下拉来自角色清单（label 渲染），
 * 有效期可选（永久 / 7 / 30 / 90 天，也可自定义日期时间）。提交到 /projects/{id}/members。
 */
import { computed, onMounted, ref } from 'vue'
import { teamApi, type ProjectMemberView } from '@/api/team'
import { platformErrorInfo } from '@/stores/platform'
import { useUi } from '@/stores/ui'
import type { RoleOption } from '@/components/domain/members/memberView'

const props = defineProps<{
  projectId: string
  mode: 'grant' | 'role'
  member?: ProjectMemberView
  roleOptions: RoleOption[]
}>()

const ui = useUi()
const username = ref('')
const roleCode = ref(props.member?.roles?.[0]?.roleCode ?? props.roleOptions[0]?.code ?? '')
const expiresLocal = ref('')

const error = ref('')

onMounted(() => {
  if (props.mode === 'role' && props.member?.roles?.[0]?.expiresAt) {
    const d = new Date(props.member.roles[0]!.expiresAt)
    if (Number.isFinite(d.getTime())) {
      const pad = (n: number) => String(n).padStart(2, '0')
      expiresLocal.value = `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`
    }
  }
})

const busy = ref(false)
const canSubmit = computed(() =>
  props.mode === 'grant' ? !!username.value.trim() && !!roleCode.value && !busy.value : !!roleCode.value && !busy.value,
)

function toExpiresIso(): { ok: true; value: string | null } | { ok: false; message: string } {
  const raw = expiresLocal.value.trim()
  if (!raw) return { ok: true, value: null }
  const time = new Date(raw).getTime()
  if (!Number.isFinite(time)) return { ok: false, message: '有效期格式非法' }
  return { ok: true, value: new Date(time).toISOString() }
}

async function submit(): Promise<void> {
  error.value = ''
  const expires = toExpiresIso()
  if (!expires.ok) {
    error.value = expires.message
    return
  }
  busy.value = true
  try {
    if (props.mode === 'grant') {
      await teamApi.grantMember(props.projectId, {
        username: username.value.trim(),
        roleCode: roleCode.value,
        expiresAt: expires.value,
      })
    } else if (props.member) {
      await teamApi.updateMember(props.projectId, props.member.userId, {
        roleCode: roleCode.value,
        expiresAt: expires.value,
      })
    }
    ui.closeModal()
    ui.toast(props.mode === 'grant' ? '已授予项目专属角色' : '项目专属角色已调整')
  } catch (err) {
    error.value = platformErrorInfo(err).message
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <form @submit.prevent="submit">
    <label v-if="mode === 'grant'"
      >平台用户名
      <input v-model="username" required maxlength="160" autocomplete="off" placeholder="登录名" />
      <small>还不是空间成员的账号会先加入空间成为普通成员。</small>
    </label>
    <p v-else-if="member" class="sub">
      正在调整：<strong>{{ member.displayName || member.username }}</strong>
    </p>
    <label
      >项目专属角色
      <select v-model="roleCode" class="field">
        <option value="" disabled>请选择角色</option>
        <option v-for="o in roleOptions" :key="o.code" :value="o.code">{{ o.label }}</option>
      </select>
      <small>项目专属角色只对当前项目生效，与继承的角色取并集。</small>
    </label>
    <label
      >有效期
      <input v-model="expiresLocal" class="field" type="datetime-local" />
      <small>留空表示长期有效。</small>
    </label>
    <p v-if="error" class="dangerText" role="alert">{{ error }}</p>
    <div class="actions">
      <button type="button" class="btn" :disabled="busy" @click="ui.closeModal()">取消</button>
      <button type="submit" class="btn primary" :disabled="!canSubmit">
        {{ busy ? '提交中…' : mode === 'grant' ? '添加项目成员' : '保存角色' }}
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
