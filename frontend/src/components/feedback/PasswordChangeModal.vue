<script setup lang="ts">
/**
 * 首登强制改密弹窗（不可关闭）：
 * /auth/me 返回 mustChangePassword=true 时覆盖界面，提交 PUT /auth/password；
 * 改密期间服务端对其余请求返回 403 PASSWORD_CHANGE_REQUIRED。成功后刷新 me 并自动消失。
 */
import { computed, ref } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import { usePlatform } from '@/stores/platform'
import { useUi } from '@/stores/ui'

const platform = usePlatform()
const ui = useUi()

const currentPassword = ref('')
const newPassword = ref('')
const confirmPassword = ref('')
const visible = ref(false)
const error = ref('')
const busy = ref(false)
const done = ref(false)

const shown = computed(
  () => platform.isOnline && platform.user?.mustChangePassword === true && !done.value,
)

async function submit(): Promise<void> {
  error.value = ''
  if (!currentPassword.value || !newPassword.value) {
    error.value = '请填写当前密码与新密码'
    return
  }
  if (newPassword.value !== confirmPassword.value) {
    error.value = '两次输入的新密码不一致'
    return
  }
  busy.value = true
  try {
    await platform.changePassword(currentPassword.value, newPassword.value)
    done.value = true
    currentPassword.value = newPassword.value = confirmPassword.value = ''
    ui.toast('密码已修改，请妥善保管')
  } catch (err) {
    const info = platformErrorText(err)
    error.value = info
  } finally {
    busy.value = false
  }
}

function platformErrorText(err: unknown): string {
  // ApiError 已带可读 message；其余按 Error 处理
  const e = err as { message?: string; errors?: { message: string }[] }
  return e?.errors?.length ? e.errors.map((x) => x.message).join('；') : e?.message || '修改密码失败，请稍后重试'
}
</script>

<template>
  <div v-if="shown" class="pcmLayer" role="dialog" aria-modal="true" aria-label="修改临时密码">
    <form class="pcm" @submit.prevent="submit">
      <div class="head">
        <AppIcon name="lock-keyhole" :size="18" />
        <h2>请先修改临时密码</h2>
      </div>
      <p class="sub">
        当前账号还在使用管理员下发的临时密码。修改前，除修改密码外的操作都会被暂缓；修改后即可正常使用平台。
      </p>
      <label
        >当前密码（临时密码）
        <input
          v-model="currentPassword"
          type="password"
          required
          autocomplete="current-password"
        />
      </label>
      <label
        >新密码
        <div class="inputRow">
          <input
            v-model="newPassword"
            :type="visible ? 'text' : 'password'"
            required
            minlength="8"
            autocomplete="new-password"
            placeholder="至少 8 位"
          />
          <button type="button" class="reveal" :aria-label="visible ? '隐藏新密码' : '显示新密码'" @click="visible = !visible">
            <AppIcon :name="visible ? 'view' : 'lock-keyhole'" :size="15" />
          </button>
        </div>
      </label>
      <label
        >确认新密码
        <input v-model="confirmPassword" :type="visible ? 'text' : 'password'" required autocomplete="new-password" />
      </label>
      <p v-if="error" class="dangerText" role="alert">{{ error }}</p>
      <button class="btn primary" type="submit" :disabled="busy">
        {{ busy ? '提交中…' : '修改密码并继续' }}
      </button>
    </form>
  </div>
</template>

<style scoped lang="less">
.pcmLayer {
  position: fixed;
  inset: 0;
  z-index: 120; /* 高于 #overlay(50) / #pop(80)，只让 #toast(100+) 的提示可见 */
  display: grid;
  place-items: center;
  padding: 24px;
  background: #0f1729cc;
}
.pcm {
  width: min(430px, 100%);
  background: var(--bg);
  border: 1px solid var(--line);
  border-radius: 14px;
  box-shadow: 0 24px 70px #17265340;
  padding: 24px;
}
.head {
  display: flex;
  align-items: center;
  gap: 9px;
  color: var(--accent);
}
.head h2 {
  font-size: 18px;
  color: var(--ink);
}
.sub {
  color: var(--muted);
  margin: 10px 0 4px;
  line-height: 1.6;
}
label {
  display: grid;
  gap: 5px;
  margin-top: 13px;
  color: var(--ink);
  font-weight: 600;
}
.inputRow {
  position: relative;
}
.reveal {
  position: absolute;
  right: 4px;
  top: 50%;
  transform: translateY(-50%);
  width: 32px;
  height: 32px;
  display: grid;
  place-items: center;
  color: var(--muted);
}
input {
  width: 100%;
  height: 40px;
  padding: 6px 12px;
  border: 1px solid var(--line);
  background: var(--bg);
  color: var(--ink);
  border-radius: 8px;
  font: inherit;
}
.dangerText {
  color: var(--danger, #ce4040);
  margin-top: 10px;
}
.btn.primary {
  margin-top: 18px;
  width: 100%;
  height: 42px;
  font-weight: 600;
}
</style>
