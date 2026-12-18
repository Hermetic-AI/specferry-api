<script setup lang="ts">
/**
 * 轻量下拉菜单（原型 pop() 的组件化替代）
 * 触发器由插槽提供（保留原型按钮类名）；菜单体传送 body、按视口自动定位。
 * 菜单项的权限过滤由调用方完成（对应原型 pop() 内部 permitted 过滤约定）。
 */
import { nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'

defineProps<{
  /** 菜单项：键 / 文本 / 是否选中（选中项带 check 图标 + active 类） */
  items: { key: string; label: string; checked?: boolean }[]
}>()

const emit = defineEmits<{ select: [key: string] }>()

const wrap = ref<HTMLElement | null>(null)
const menu = ref<HTMLElement | null>(null)
const open = ref(false)
const pos = ref<{ left: string; top: string }>({ left: '0', top: '0' })

async function toggle(): Promise<void> {
  open.value = !open.value
  if (!open.value) return
  await nextTick()
  const el = menu.value
  const w = wrap.value
  if (!el || !w) return
  const r = w.getBoundingClientRect()
  // 定位规则与原型 pop() 一致：水平贴齐触发器并夹紧视口，垂直空间不足时上翻
  pos.value = {
    left: Math.max(6, Math.min(r.left, window.innerWidth - el.offsetWidth - 8)) + 'px',
    top:
      (r.bottom + el.offsetHeight > window.innerHeight - 9
        ? Math.max(6, r.top - el.offsetHeight - 5)
        : r.bottom + 5) + 'px',
  }
}

function pick(key: string): void {
  open.value = false
  emit('select', key)
}

function onDocClick(e: MouseEvent): void {
  if (!open.value) return
  const t = e.target as Node
  if (wrap.value?.contains(t) || menu.value?.contains(t)) return
  open.value = false
}

function onKey(e: KeyboardEvent): void {
  if (e.key !== 'Escape' || !open.value || e.defaultPrevented || e.isComposing) return
  e.preventDefault()
  open.value = false
  wrap.value?.querySelector('button')?.focus()
}

onMounted(() => {
  document.addEventListener('click', onDocClick)
  document.addEventListener('keydown', onKey)
})
onBeforeUnmount(() => {
  document.removeEventListener('click', onDocClick)
  document.removeEventListener('keydown', onKey)
})
</script>

<template>
  <span ref="wrap" class="popwrap" @click.capture="toggle">
    <slot></slot>
    <Teleport to="body">
      <div v-if="open" ref="menu" class="popmenu" :style="pos" role="menu" @click.stop>
        <button
          v-for="it in items"
          :key="it.key"
          type="button"
          class="choice"
          :class="{ active: it.checked }"
          role="menuitem"
          @click="pick(it.key)"
        >
          {{ it.label }}
          <AppIcon v-if="it.checked" name="check" :size="15" />
        </button>
      </div>
    </Teleport>
  </span>
</template>

<!-- 样式缺口：全局样式只有 #pop 的定位，这里补传送菜单体的外观 -->
<style scoped>
.popwrap {
  display: inline-flex;
}
.popmenu {
  position: fixed;
  z-index: 90;
  display: flex;
  flex-direction: column;
  align-items: stretch;
  min-width: 148px;
  padding: 4px;
  gap: 2px;
  background: var(--bg-panel, #fff);
  border: 1px solid var(--border-subtle, #e3e6ee);
  border-radius: 10px;
  box-shadow: 0 8px 24px rgba(15, 23, 42, 0.14);
}
.popmenu .choice {
  display: flex;
  align-items: center;
  justify-content: flex-start;
  gap: 6px;
  width: 100%;
  padding: 7px 10px;
  border: 0;
  border-radius: 7px;
  background: none;
  font: inherit;
  color: inherit;
  text-align: left;
  cursor: pointer;
  white-space: nowrap;
}
.popmenu .choice:hover {
  background: var(--bg-hover, rgba(80, 106, 194, 0.08));
}
.popmenu .choice.active {
  color: var(--accent, #3868eb);
  font-weight: 600;
}
</style>
