<script setup lang="ts">
import { useUi } from '@/stores/ui'

interface Destination {
  method?: string
  name?: string
  url?: string
  envName?: string
  position?: string
}
defineProps<{
  before: Destination
  target: Destination & { mode: string }
  blocked: string
  onConfirm: () => void
}>()
const ui = useUi()
</script>

<template>
  <p class="sub">将使用当前接口内容和环境变量发送。请核对地址和执行位置。</p>
  <div class="comparison">
    <section v-for="(entry, i) in [before, target]" :key="i">
      <h3>{{ i ? '本次发送' : '原记录' }}</h3>
      <strong>{{ entry.method }} {{ entry.name || '未记录' }}</strong>
      <code>{{ entry.url || '未记录地址' }}</code>
      <span>{{ entry.envName || '未记录环境' }} · {{ entry.position || '未记录执行位置' }}</span>
    </section>
  </div>
  <p v-if="blocked" class="notice">{{ blocked }}</p>
  <div class="actions">
    <button class="btn" data-initial-focus @click="ui.closeModal()">取消</button>
    <button class="btn primary" :disabled="!!blocked" @click="onConfirm">
      {{ target.mode === 'sim' ? '模拟发送' : '发送' }} {{ target.method }} {{ target.name }}
    </button>
  </div>
</template>

<style scoped>
.comparison {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
  margin-block: 16px;
}
section {
  display: grid;
  align-content: start;
  gap: 8px;
  background: var(--soft);
  padding: 12px;
  border-radius: 8px;
  overflow-wrap: anywhere;
}
code {
  white-space: pre-wrap;
}
.actions {
  justify-content: flex-end;
  flex-wrap: wrap;
}
.actions button {
  min-height: 40px;
  white-space: normal;
  overflow-wrap: anywhere;
}
@media (max-width: 580px) {
  .comparison {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
