<script setup lang="ts">
import { watch } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'

const props = defineProps<{
  panel: string
  label: string
  tabs: { label: string; icon?: string }[]
  active: number
}>()
const emit = defineEmits<{ select: [index: number] }>()

watch(
  () => [props.active, props.tabs.length],
  () => {
    if (!props.tabs[props.active]) emit('select', 0)
  },
  { immediate: true },
)

function navigate(e: KeyboardEvent) {
  const n = props.tabs.length
  const index = {
    ArrowRight: (props.active + 1) % n,
    ArrowLeft: (props.active + n - 1) % n,
    Home: 0,
    End: n - 1,
  }[e.key]
  if (index === undefined || e.isComposing) return
  e.preventDefault()
  emit('select', index)
  document.getElementById(props.panel + '-tab-' + index)?.focus()
}
</script>

<template>
  <div role="tablist" :aria-label="label" @keydown="navigate">
    <button
      v-for="(tab, i) in tabs"
      :id="panel + '-tab-' + i"
      :key="i"
      type="button"
      role="tab"
      :aria-controls="panel"
      :aria-selected="active === i"
      :tabindex="active === i ? 0 : -1"
      :class="{ active: active === i }"
      @click="emit('select', i)"
    >
      {{ tab.label }}<AppIcon v-if="tab.icon" :name="tab.icon" :size="12" />
    </button>
  </div>
</template>

<style scoped>
[role='tablist'] {
  display: flex;
  height: 100%;
  gap: inherit;
  flex: none;
}
button:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: -2px;
}
</style>
