import { ref, watch } from 'vue'
import type { Scenario } from '@/stores/scenarios'
export function useFlowHistory(active: () => Scenario | null | undefined) {
  const past = ref<string[]>([]),
    future = ref<string[]>([])
  const snapshot = () =>
    JSON.stringify({ steps: active()?.steps ?? [], direction: active()?.direction ?? 'vertical' })
  let previous = snapshot(),
    field: Element | null = null,
    time = 0
  watch(
    () => active()?.id,
    () => {
      past.value = []
      future.value = []
      previous = snapshot()
      field = null
    },
    { flush: 'sync' },
  )
  watch(snapshot, (value) => {
    if (previous === value) return
    const input = document.activeElement instanceof HTMLInputElement ? document.activeElement : null
    const now = Date.now()
    if (!input || input !== field || now - time > 800) {
      past.value.push(previous)
      if (past.value.length > 60) past.value.shift()
    }
    field = input
    time = now
    previous = value
    future.value = []
  })
  function restore(redo = false) {
    const scenario = active()
    if (!scenario) return
    const saved = (redo ? future : past).value.pop()
    if (!saved) return
    const target = redo ? past : future
    target.value.push(snapshot())
    field = null
    previous = saved
    Object.assign(scenario, JSON.parse(saved))
  }
  return { past, future, restore }
}
