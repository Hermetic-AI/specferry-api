<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { useProject } from '@/stores/project'
import { useUi } from '@/stores/ui'
import { baseUrlRow } from '@/vars/baseUrl'
import BaseUrlField from './BaseUrlField.vue'
import AppIcon from '@/components/icons/AppIcon.vue'

defineProps<{ hint?: string }>()
const usage = '保存后，该环境下引用 {{baseUrl}} 的请求将使用新地址。'
const project = useProject()
const ui = useUi()
const router = useRouter()
const env = project.activeEnv()
const row = env && baseUrlRow(env.vars)
const draft = ref(row?.value ?? '')
const enable = ref(row?.enabled !== false)
const error = computed(() => {
  const url = draft.value.trim()
  if (!url) return '请填写前置 URL'
  if (url.includes('{{')) return ''
  return URL.canParse(url) && new URL(url).host
    ? ''
    : '请输入带协议和主机名的地址，例如 https://api.example.com'
})
function save() {
  if (error.value || !enable.value) return
  if (!env || env !== project.activeEnv() || row !== baseUrlRow(env.vars)) {
    ui.toast('环境已变化，请重新打开配置')
    return
  }
  if (!project.updateEnv(project.envIndex, { url: draft.value.trim() })) return
  if (row?.enabled === false) row.enabled = true
  ui.closeModal()
  ui.toast(env.name + ' · 前置 URL 已更新')
}
function manage() {
  ui.closeModal()
  void router.push('/envs')
}
</script>

<template>
  <form @submit.prevent="save">
    <div class="activeName"><AppIcon name="layers" :size="16" />{{ env?.name }}</div>
    <BaseUrlField v-model="draft" :row="row" initial-focus />
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <label v-if="row?.enabled === false" class="enable">
      <input v-model="enable" type="checkbox" />同时启用已禁用的 baseUrl
    </label>
    <p class="sub">{{ hint || usage }}</p>
    <div class="actions">
      <button type="button" class="link" @click="manage">管理环境</button>
      <button type="button" class="btn" @click="ui.closeModal()">取消</button>
      <button type="submit" class="btn primary" :disabled="!!error || !enable">保存</button>
    </div>
  </form>
</template>

<style scoped>
.activeName,
.enable {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
}
.activeName {
  margin-bottom: 16px;
  color: var(--accent);
  overflow-wrap: anywhere;
}
.sub,
.enable,
.error {
  margin-top: 10px;
  line-height: 1.6;
}
.error {
  color: var(--red);
  font-size: 13px;
}
.link {
  margin-right: auto;
}
</style>
