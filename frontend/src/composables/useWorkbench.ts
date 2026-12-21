import { nextTick, ref, watch } from 'vue'
import { useMediaQuery, onKeyStroke, useEventListener } from '@vueuse/core'
import '@/styles/workbench.less'

export function useWorkbench() {
  const narrow = useMediaQuery('(max-width: 960px)')
  const phone = useMediaQuery('(max-width: 760px)')
  const openLibrary = ref(false)
  const searchInput = ref<HTMLInputElement>()
  const menu = ref('')
  const toggle = (name: string) => {
    menu.value = name === menu.value ? '' : name
  }
  watch(narrow, () => {
    openLibrary.value = false
  })
  useEventListener(window, 'click', () => {
    menu.value = ''
  })
  onKeyStroke('Escape', () => {
    menu.value = ''
    openLibrary.value = false
  })
  onKeyStroke('/', async (event) => {
    if (
      event.ctrlKey ||
      event.metaKey ||
      event.altKey ||
      document.querySelector('[role="dialog"]') ||
      (event.target as HTMLElement)?.closest('input,select,textarea,[contenteditable]')
    )
      return
    event.preventDefault()
    openLibrary.value = true
    await nextTick()
    searchInput.value?.focus()
  })
  return { narrow, phone, openLibrary, searchInput, menu, toggle }
}
