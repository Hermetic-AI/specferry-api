<script setup lang="ts">
import { nextTick, onBeforeUnmount, ref, watch } from 'vue'
import PaletteModal from './PaletteModal.vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import { useUi } from '@/stores/ui'

// #overlay 语义：点击遮罩空白处或右上角 x 关闭（原型 hide()）
const ui = useUi()

// V04：焦点管理——打开时聚焦首个可操作项，Tab 循环限制在弹窗内，关闭后归还触发按钮
const dialogEl = ref<HTMLElement | null>(null)
let returnFocus: (() => void) | undefined

// 地址栏失焦会重新渲染变量高亮，DOM 节点会替换，所以用文本位置还原选区。
function rememberFocus() {
  const el = document.activeElement
  if (!(el instanceof HTMLElement)) return
  const field = el instanceof HTMLInputElement || el instanceof HTMLTextAreaElement ? el : null
  const start = field?.selectionStart
  const end = field?.selectionEnd
  const direction = field?.selectionDirection
  const sel = el.classList.contains('address') && el.isContentEditable ? window.getSelection() : null
  const range = sel?.rangeCount ? sel.getRangeAt(0) : null
  let offsets: [number, number] | undefined
  if (range && el.contains(range.commonAncestorContainer)) {
    const before = document.createRange()
    before.selectNodeContents(el)
    before.setEnd(range.startContainer, range.startOffset)
    offsets = [before.toString().length, range.toString().length]
  }
  return () => {
    if (!el.isConnected) return
    el.focus({ preventScroll: true })
    if (field && start != null && end != null) field.setSelectionRange(start, end, direction ?? undefined)
    if (!sel || !offsets) return
    const [from, size] = offsets
    const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT)
    const restored = document.createRange()
    let offset = 0
    for (let n = walker.nextNode(); n; n = walker.nextNode()) {
      const next = offset + (n.textContent?.length ?? 0)
      if (from >= offset && from <= next) restored.setStart(n, from - offset)
      if (from + size <= next) {
        restored.setEnd(n, from + size - offset)
        sel.removeAllRanges()
        sel.addRange(restored)
        break
      }
      offset = next
    }
  }
}
let restoreInput: (() => void) | undefined
watch(() => ui.paletteAboveModal, async shown => {
  if (shown) {
    restoreInput = rememberFocus()
  } else {
    await nextTick()
    restoreInput?.()
    restoreInput = undefined
  }
})

const FOCUSABLE =
  'a[href], button:not([disabled]), input:not([disabled]):not([type="hidden"]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])'

watch(
  () => ui.modal,
  async (m, prev) => {
    if (m) {
      if (!prev) returnFocus = rememberFocus()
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
      const restore = returnFocus
      returnFocus = undefined
      await nextTick()
      restore?.()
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
  returnFocus = undefined
  restoreInput = undefined
})
</script>

<template>
  <div v-if="ui.modal" id="overlay" @click.self="ui.closeModal()">
    <div
      ref="dialogEl"
      class="dialog"
      role="dialog"
      aria-modal="true"
      :aria-label="ui.paletteAboveModal ? '搜索或跳转' : ui.modal.title"
      @keydown="onKeydown"
    >
      <div class="spread">
        <h2>{{ ui.paletteAboveModal ? '搜索或跳转' : ui.modal.title }}</h2>
        <button class="icon" title="关闭" aria-label="关闭" @click="ui.closeModal()">
          <AppIcon name="x" :size="16" />
        </button>
      </div>
      <!-- 动态弹窗内容：标题与关闭壳由 AppModal 负责，业务由注入组件自持 -->
      <div :class="ui.paletteAboveModal ? 'hiddenForm' : 'modalBody'">
        <component :is="ui.modal.component" v-bind="ui.modal.props" />
      </div>
      <PaletteModal v-if="ui.paletteAboveModal" />
    </div>
  </div>
</template>

<style scoped>
.modalBody {display:contents}
.hiddenForm {display:none}
</style>
