<script setup lang="ts">
import { ref } from 'vue'

const emit = defineEmits<{ resize: [number | null] }>()
const key = 'specferry.debug.split'
const bar = ref<HTMLElement>()
let start: number | undefined
const ratio = ref<number | null>(null)
function apply(next: number | null, persist = true) {
  ratio.value = next == null ? null : Math.max(18, Math.min(79, Math.round(next)))
  emit('resize', ratio.value)
  if (persist) {
    try {
      if (ratio.value == null) localStorage.removeItem(key)
      else localStorage.setItem(key, String(ratio.value))
    } catch {
      /* 受限存储仍可调整当前视图 */
    }
  }
}
try {
  const saved = Number(localStorage.getItem(key))
  if (saved >= 18 && saved <= 79) apply(saved, false)
} catch {
  /* 默认按内容分配 */
}

function position(y: number) {
  const rect = bar.value!.parentElement!.getBoundingClientRect()
  return ((y - rect.top) / rect.height) * 100
}
function begin(e: PointerEvent) {
  if (e.button !== 0) return
  start = e.clientY
  bar.value!.setPointerCapture(e.pointerId)
}
function drag(e: PointerEvent) {
  if (start !== undefined && Math.abs(e.clientY - start) > 2) apply(position(e.clientY), false)
}
function end() {
  if (start === undefined) return
  start = undefined
  apply(ratio.value)
}
function adjust(e: KeyboardEvent) {
  if (e.isComposing) return
  if (e.key === 'Enter' || e.key === 'Home') apply(null)
  else if (e.key === 'ArrowUp' || e.key === 'ArrowDown')
    apply(position(bar.value!.getBoundingClientRect().top) + (e.key === 'ArrowDown' ? 5 : -5))
  else return
  e.preventDefault()
}
</script>
<template>
  <div
    ref="bar"
    class="splitBar"
    tabindex="0"
    role="separator"
    aria-label="调整请求与响应高度"
    aria-orientation="horizontal"
    :aria-valuenow="ratio ?? undefined"
    title="拖动或按上下键调整高度，双击或按 Enter 还原"
    @keydown="adjust"
    @dblclick="apply(null)"
    @pointerdown="begin"
    @pointermove="drag"
    @lostpointercapture="end"
  />
</template>
<style scoped>
.splitBar {
  display: grid;
  place-items: center;
  flex: none;
  height: 10px;
  cursor: row-resize;
  touch-action: none;
  user-select: none;
  background: linear-gradient(var(--edge), var(--edge)) center/100% 1px no-repeat;
}
.splitBar::after {
  content: '';
  width: 48px;
  height: 4px;
  border-radius: 4px;
  background: var(--edge);
}
.splitBar:hover::after,
.splitBar:focus-visible::after {
  background: var(--accent);
}
</style>
