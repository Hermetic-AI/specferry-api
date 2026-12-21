<script setup lang="ts">
import { computed, ref } from 'vue'
import type { AvatarStyle } from '@/api/types'
import AppAvatar from '@/components/base/AppAvatar.vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import { platformErrorInfo, usePlatform } from '@/stores/platform'
import { useUi } from '@/stores/ui'

const platform = usePlatform()
const ui = useUi()
const modal = ui.modal
const account = platform.user
const displayName = ref(platform.accountName)
const email = ref(account?.email ?? '')
const avatar = ref<AvatarStyle>(account?.avatar ?? 'portrait')
const avatars: Record<AvatarStyle, string> = {
  portrait: '默认头像', blue: '蓝色', teal: '青色', violet: '紫色', amber: '橙色', rose: '玫红色',
}
const saving = ref(false)
const error = ref('')
const changed = computed(() =>
  displayName.value.trim() !== account?.displayName ||
  email.value.trim() !== (account?.email ?? '') ||
  avatar.value !== (account?.avatar ?? 'portrait'),
)

async function save() {
  if (!account || saving.value || !changed.value) return
  if (!displayName.value.trim()) {
    error.value = '请填写显示名。'
    return
  }
  saving.value = true
  error.value = ''
  try {
    await platform.updateProfile({
      expectedUserId: account.userId,
      displayName: displayName.value.trim(),
      email: email.value.trim() || null,
      avatar: avatar.value,
    })
    if (ui.modal === modal) ui.closeModal()
    ui.toast('个人信息已保存')
  } catch (e) {
    const info = platformErrorInfo(e)
    error.value = info.status === 404 || info.status === 405
      ? '当前服务版本不支持修改个人信息，请升级服务端。'
      : info.errors?.map(field => field.message).join('；') || info.message || '保存失败，请稍后重试。'
    if (ui.modal !== modal && platform.isOnline) ui.toast(error.value)
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <form v-if="account" class="profileForm" @submit.prevent="save" @input="error = ''">
    <div class="preview">
      <AppAvatar :variant="avatar" :name="displayName.trim() || account.username" />
      <div>
        <strong>{{ displayName.trim() || account.username }}</strong>
        <p class="sub">登录用户名 · {{ account.username }}</p>
      </div>
    </div>
    <fieldset :disabled="saving">
      <legend>选择头像</legend>
      <div class="avatarList">
        <label v-for="(label, key) in avatars" :key="key" :title="label">
          <input v-model="avatar" type="radio" name="avatar" :value="key" :aria-label="label" />
          <AppAvatar :variant="key" :name="displayName.trim() || account.username" />
          <span v-if="avatar === key" class="selected"><AppIcon name="check" :size="11" /></span>
        </label>
      </div>
    </fieldset>
    <label>
      显示名
      <input v-model="displayName" class="field" required maxlength="64" autocomplete="nickname"
        placeholder="团队成员看到的名字" data-initial-focus :disabled="saving" />
    </label>
    <label>
      联系邮箱 <span class="sub">（选填）</span>
      <input v-model="email" class="field" type="email" autocomplete="email" maxlength="254"
        placeholder="name@example.com" :disabled="saving" />
    </label>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <div class="actions">
      <button type="button" class="btn" :disabled="saving" @click="ui.closeModal()">取消</button>
      <button type="submit" class="btn primary" :disabled="saving || !changed">
        {{ saving ? '保存中…' : '保存修改' }}
      </button>
    </div>
  </form>
</template>

<style scoped>
.profileForm {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 19px;
  overflow-wrap: anywhere;
}
.preview {
  display: flex;
  align-items: center;
  gap: 14px;
  background: linear-gradient(110deg, var(--light), var(--soft));
  padding: 18px;
  border-radius: 12px;
}
.preview .avatar {
  width: 54px;
  height: 54px;
  box-shadow: 0 0 0 3px var(--bg);
}
.preview strong { font-size: 17px; }
.preview p { margin-top: 3px; }
fieldset, legend { margin: 0; padding: 0; border: 0; min-width: 0; }
legend, .profileForm > label { color: var(--ink); font-weight: 600; font-size: 14px; }
.avatarList { display: flex; flex-wrap: wrap; gap: clamp(6px, 2vw, 15px); margin-top: 10px; }
.avatarList label {
  display: grid;
  position: relative;
  padding: 4px;
  border-radius: 50%;
  cursor: pointer;
}
.avatarList .avatar { width: 34px; height: 34px; }
.avatarList input {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  margin: 0;
  opacity: 0;
}
.avatarList label:hover { background: var(--hover); }
.avatarList label:has(:checked) { box-shadow: inset 0 0 0 2px var(--accent); }
.avatarList label:has(:focus-visible) { outline: 2px solid var(--accent); outline-offset: 2px; }
.selected {
  position: absolute;
  bottom: -1px;
  right: -1px;
  padding: 2px;
  color: white;
  background: var(--solid);
  border-radius: 50%;
  box-shadow: 0 0 0 2px var(--bg);
  pointer-events: none;
}
.profileForm .field { margin: 8px 0 0; height: 40px; font-size: 14px; }
.sub { font-weight: 400; }
.error { color: var(--red); font-size: 13px; }
.actions { border-top: 1px solid var(--line); margin-top: 3px; padding-top: 16px; }
.actions button { min-width: 76px; }
@media (max-width: 390px) {
  .avatarList { gap: 4px; justify-content: space-between; }
  .avatarList .avatar { width: 28px; height: 28px; }
}
</style>
