<script setup lang="ts">
/**
 * 登录方式「测试连接」弹窗：填测试账号密码 → POST /admin/login-providers/test →
 * 展示每一步耗时与读到的账号信息。测试账号只用于这一次请求，不落库。
 */
import { ref } from 'vue'
import type { ProviderTestResponse } from '@/api/admin'
import { useAdmin } from '@/stores/admin'
import { useUi } from '@/stores/ui'

const props = defineProps<{
  providerName: string
  /** 已保存的方式按 providerId 测试；未保存的按请求体里的 config 测试 */
  providerId?: string
  config?: Record<string, unknown> | null
}>()

const admin = useAdmin()
const ui = useUi()

const username = ref('')
const password = ref('')
const result = ref<ProviderTestResponse | null>(null)
const error = ref('')
const busy = ref(false)

async function run(): Promise<void> {
  error.value = ''
  result.value = null
  if (!username.value || !password.value) {
    error.value = '请填写测试账号与密码'
    return
  }
  busy.value = true
  try {
    result.value = await admin.testProvider({
      providerId: props.providerId,
      config: props.config ?? undefined,
      username: username.value,
      password: password.value,
    })
  } catch (err) {
    error.value = admin.errorInfo(err).message
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <div>
    <p class="sub">
      用一个测试账号现场测一次「{{ providerName }}」，不会修改已保存的配置；账号密码只用于这一次请求。
    </p>
    <label
      >测试账号
      <input v-model="username" autocomplete="off" />
    </label>
    <label
      >测试密码
      <input v-model="password" type="password" autocomplete="off" />
    </label>
    <button class="btn primary" :disabled="busy" @click="run">
      {{ busy ? '测试中…' : '开始测试' }}
    </button>
    <p v-if="error" class="dangerText" role="alert">{{ error }}</p>
    <div v-if="result" class="testResult" :class="{ ok: result.ok }">
      <b>{{ result.ok ? '测试通过' : '测试未通过' }}</b>
      <div v-for="(s, i) in result.steps" :key="i" class="tStep">
        <span>{{ s.label }}</span>
        <span v-if="s.status" class="sub">{{ s.status }}</span>
        <span v-if="s.ms !== undefined" class="ms">{{ s.ms }} ms</span>
      </div>
      <div v-if="result.ok" class="sub">
        读到账号标识 {{ result.subject || '—' }}
        <template v-if="result.displayName"> · 显示名 {{ result.displayName }}</template>
        <template v-if="result.email"> · 邮箱 {{ result.email }}</template>
      </div>
      <div v-else-if="result.msg" class="sub">{{ result.msg }}</div>
    </div>
    <div class="actions">
      <button class="btn" type="button" @click="ui.closeModal()">关闭</button>
    </div>
  </div>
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
.testResult {
  border: 1px solid var(--line);
  border-radius: 9px;
  padding: 10px 12px;
  background: var(--soft, var(--hover));
  font-size: 13px;
  margin-top: 12px;
}
.testResult.ok {
  border-color: #0f8a6355;
}
.tStep {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 3px 0;
}
.tStep .ms {
  margin-left: auto;
  color: var(--muted);
  font-size: 12px;
}
.dangerText {
  color: var(--danger, #ce4040);
  margin-top: 8px;
}
.actions {
  margin-top: 16px;
  display: flex;
  justify-content: flex-end;
}
</style>
