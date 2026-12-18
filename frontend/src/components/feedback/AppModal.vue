<script setup lang="ts">
import { nextTick, onBeforeUnmount, ref, watch } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import { useUi } from '@/stores/ui'

// #overlay 语义：点击遮罩空白处或右上角 x 关闭（原型 hide()）
const ui = useUi()

// V04：焦点管理——打开时聚焦首个可操作项，Tab 循环限制在弹窗内，关闭后归还触发按钮
const dialogEl = ref<HTMLElement | null>(null)
let lastTrigger: Element | null = null

const FOCUSABLE =
  'a[href], button:not([disabled]), input:not([disabled]):not([type="hidden"]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])'

watch(
  () => ui.modal,
  async (m, prev) => {
    if (m) {
      if (!prev)
        lastTrigger = document.activeElement instanceof Element ? document.activeElement : null
      await nextTick()
      const root = dialogEl.value
      if (!root) return
      const first =
        root.querySelector<HTMLElement>('[data-initial-focus]') ??
        root.querySelector<HTMLElement>(FOCUSABLE)
      first?.focus()
    }
    if (!m && prev) {
      // 关闭后焦点归还触发按钮（元素可能已被移除，如列表项打开的弹窗）
      const t = lastTrigger as HTMLElement | null
      lastTrigger = null
      if (t && t.isConnected) t.focus()
    }
  },
)

/** Tab 焦点圈定：首尾循环，不出弹窗；Shift+Tab 反向 */
function onKeydown(e: KeyboardEvent): void {
  if (e.key !== 'Tab' || !dialogEl.value) return
  const items = [...dialogEl.value.querySelectorAll<HTMLElement>(FOCUSABLE)].filter(
    (el) => el.offsetParent !== null || el === document.activeElement,
  )
  if (!items.length) return
  const first = items[0]
  const last = items[items.length - 1]
  if (!first || !last) return
  const active = document.activeElement as HTMLElement | null
  if (e.shiftKey) {
    if (active === first || !dialogEl.value.contains(active)) {
      e.preventDefault()
      last.focus()
    }
  } else if (active === last || !dialogEl.value.contains(active)) {
    e.preventDefault()
    first.focus()
  }
}

onBeforeUnmount(() => {
  lastTrigger = null
})
</script>

<template>
  <div v-if="ui.modal" id="overlay" @click.self="ui.closeModal()">
    <div
      ref="dialogEl"
      class="dialog"
      role="dialog"
      aria-modal="true"
      :aria-label="ui.modal.title"
      @keydown="onKeydown"
    >
      <div class="spread">
        <h2>{{ ui.modal.title }}</h2>
        <button class="icon" title="关闭" aria-label="关闭" @click="ui.closeModal()">
          <AppIcon name="x" :size="16" />
        </button>
      </div>
      <!-- 动态弹窗内容：标题与关闭壳由 AppModal 负责，业务由注入组件自持 -->
      <component :is="ui.modal.component" v-bind="ui.modal.props" />
    </div>
  </div>
</template>
