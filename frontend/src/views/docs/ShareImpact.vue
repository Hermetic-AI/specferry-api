<script setup lang="ts">
import { ref, watch } from 'vue'
import { http } from '@/api/http'

const props = defineProps<{ projectId: string }>()
const links = ref<string[]>()
const failed = ref(false)
watch(() => props.projectId, async (id, _, cleanup) => {
  let active = true
  cleanup(() => { active = false })
  failed.value = false
  links.value = undefined
  try {
    const shares = await http.get<{title: string; expiresAt?: string}[]>(
      '/v1/projects/' + encodeURIComponent(id) + '/doc-shares?all=true')
    if (active) links.value = shares
      .filter(s => !s.expiresAt || Date.parse(s.expiresAt) > Date.now()).map(s => s.title)
  } catch {
    if (active) failed.value = true
  }
}, { immediate: true })
</script>
<template>
  <p v-if="failed">无法核对分享数量，请在文档管理中检查项目分享。</p>
  <details v-else-if="links">
    <summary>未到期的对外快照 · {{ links.length }} 份</summary>
    <ol><li v-for="(title, i) in links" :key="i">{{ title }}</li></ol>
  </details>
  <p v-else>正在核对项目分享…</p>
</template>
<style scoped>
details { margin-bottom: 12px; font-size: 13px; }
summary { cursor: pointer; }
ol { max-height: 120px; overflow: auto; overflow-wrap: anywhere; }
</style>
