<script setup lang="ts">
import type { EnvVar } from '@/mocks/project'
import { isSecretRef } from '@/secrets'
import AppIcon from '@/components/icons/AppIcon.vue'

defineProps<{ row?: EnvVar; disabled?: boolean; initialFocus?: boolean }>()
const url = defineModel<string>({ required: true })
</script>

<template>
  <label class="baseField">
    <span><AppIcon name="link" :size="16" />前置 URL <code>baseUrl</code></span>
    <input
      v-model="url"
      class="field mono"
      aria-label="前置 URL (baseUrl)"
      :data-initial-focus="initialFocus || undefined"
      :type="row?.secret || isSecretRef(row?.value ?? '') ? 'password' : 'text'"
      :disabled="disabled"
      autocomplete="off"
      autocapitalize="off"
      spellcheck="false"
      placeholder="https://api.example.com"
    />
  </label>
</template>

<style scoped>
.baseField {
  display: block;
  min-width: 0;
}
.baseField span {
  display: flex;
  gap: 8px;
  align-items: center;
  color: var(--ink);
  font-size: 14px;
  font-weight: 600;
}
.baseField code {
  color: var(--accent);
  font-size: 12px;
}
.baseField .field {
  width: 100%;
  height: 40px;
  margin: 9px 0 0;
  padding-inline: 12px;
  background: var(--bg);
}
</style>
