import { useDataSource } from '@/stores/dataSource'
import { onlineActions } from './onlineActions'
import { nextTick } from 'vue'
import { useUi } from '@/stores/ui'
import { useShell } from '@/composables/useShell'
import { useRouter } from 'vue-router'
import PaletteModal from '@/components/feedback/PaletteModal.vue'

let installed = false

/**
 * 全局快捷键（App.vue 调用一次，模块级防重复绑定）。
 * 覆盖：Ctrl/Cmd+K 搜索跳转、Esc 依序关 pop→modal（并复位抽屉/全屏）、'/' 聚焦目录搜索。
 * 注意：Ctrl+Enter 发送、Ctrl+S 保存等页面内快捷键由业务页（Agent C/D）自行绑定。
 */
export function useShortcuts() {
  if (installed) return
  installed = true

  const ui = useUi()
  const shell = useShell()
  const router = useRouter()

  window.addEventListener('keydown', (e) => {
    if (!router.currentRoute.value.name || router.currentRoute.value.name === 'login') return
    if (document.querySelector('dialog[open], .inlineOverlay')) return
    if (e.defaultPrevented || e.isComposing || e.keyCode === 229) return
    const mod = e.ctrlKey || e.metaKey

    if (e.key === 'Escape') {
      if (ui.pop) ui.closePop()
      else if (ui.modal) ui.closeModal()
      else if (shell.sideOpen.value) shell.closeSide()
      else return
      e.preventDefault()
      return
    }

    if (mod && e.key.toLowerCase() === 'k') {
      e.preventDefault()
      if (ui.modal) {
        if (ui.modal.component !== PaletteModal) ui.paletteAboveModal = true
      } else ui.openModal('搜索或跳转', PaletteModal)
      return
    }

    // Ctrl/Cmd+O 导入、Ctrl/Cmd+I 导入 cURL（Apifox 同款快捷键；弹层打开时忽略）
    if (
      mod &&
      !ui.pop &&
      !ui.modal &&
      (e.key.toLowerCase() === 'o' || e.key.toLowerCase() === 'i')
    ) {
      e.preventDefault()
      if (e.key.toLowerCase() === 'i' && useDataSource().mode.value === 'online') {
        onlineActions().edit(undefined, '', 'HTTP', true)
        return
      }
      void router.push(
        e.key.toLowerCase() === 'o'
          ? '/formats?anchor=import'
          : '/formats?anchor=import&import=curl',
      )
      return
    }

    // 弹窗打开时不处理以下按键（同原型：#overlay 有内容即短路）
    if (ui.modal) return

    // '/' 聚焦目录搜索框；没有目录（或不在库页面）时打开搜索弹窗
    if (
      e.key === '/' &&
      !mod &&
      !e.altKey &&
      !(
        e.target instanceof HTMLElement &&
        e.target.closest('input,textarea,select,[contenteditable],[role=textbox]')
      )
    ) {
      e.preventDefault()
      const filter = document.getElementById('filter') as HTMLInputElement | null
      if (!filter) {
        ui.openModal('搜索或跳转', PaletteModal)
        return
      }
      if (window.innerWidth <= 1020) shell.sideOpen.value = true
      else shell.sideCollapsed.value = false
      void nextTick(() => filter.focus())
    }
  })
}
