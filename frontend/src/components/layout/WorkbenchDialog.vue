<script setup lang="ts">
import { onMounted, onBeforeUnmount, ref } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
defineProps<{ title: string; inline?: boolean; wide?: boolean }>()
const emit = defineEmits<{ close: [] }>()
const panel = ref<HTMLDivElement>()
const previous = document.activeElement
onMounted(() => panel.value?.focus())
onBeforeUnmount(() => {
  if (panel.value && previous instanceof HTMLElement) previous.focus({ preventScroll: true })
})
function containFocus(e: KeyboardEvent) {
  const controls = panel.value?.querySelectorAll<HTMLElement>(
    'button:not([disabled]),input:not([disabled]),select:not([disabled]),textarea:not([disabled]),a[href],summary,[tabindex="0"]',
  )
  const visible = Array.from(controls ?? []).filter((el) => el.getClientRects().length)
  const end = e.shiftKey ? visible[0] : visible.at(-1)
  if (document.activeElement === end || (document.activeElement === panel.value && e.shiftKey)) {
    e.preventDefault()
    ;(e.shiftKey ? visible.at(-1) : visible[0])?.focus()
  }
}
</script>
<template>
  <slot v-if="inline" />
  <div v-else class="benchBackdrop" @click.self="emit('close')">
    <div
      class="benchPanel"
      :class="{ wide }"
      role="dialog"
      aria-modal="true"
      :aria-label="title"
      tabindex="-1"
      ref="panel"
      @keydown.esc.stop="emit('close')"
      @keydown.tab="containFocus"
    >
      <header class="spread">
        <h2>{{ title }}</h2>
        <button type="button" class="icon" aria-label="关闭" @click="emit('close')">
          <AppIcon name="x" />
        </button>
      </header>
      <div class="benchBody"><slot /></div>
    </div>
  </div>
</template>
<style scoped>
.benchBackdrop {
  position: fixed;
  inset: 0;
  z-index: 34;
  background: #16243d4d;
  display: grid;
  place-items: center;
  padding: 14px;
}
.benchPanel {
  outline: none;
  display: flex;
  flex-direction: column;
  background: var(--bg);
  border: 1px solid var(--line);
  border-radius: 16px;
  box-shadow: 0 14px 64px #1c30472b;
  width: min(720px, calc(100vw - 28px));
  max-height: 92dvh;
  overflow: hidden;
}
.benchPanel.wide {
  width: min(1140px, calc(100vw - 28px));
}
header {
  border-bottom: 1px solid var(--line);
  padding: 14px 20px;
}
h2 {
  font-size: 17px;
  margin: 0;
}
.benchBody {
  padding: 20px;
  overflow: auto;
  min-height: 0;
  overscroll-behavior: contain;
}
@media (max-width: 600px) {
  .benchBody {
    padding: 12px;
  }
}
</style>
