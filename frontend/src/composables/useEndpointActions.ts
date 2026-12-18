import { protoOf } from '@/mocks/apis'
import { computed } from 'vue'
import type { ApiItem } from '@/mocks/apis'
import { useApis, useOnlineApis } from '@/stores/apis'
import { usePlatform } from '@/stores/platform'
import { useSession } from '@/stores/session'
import { useUi, type PopItem } from '@/stores/ui'
import { makeDocumentation } from '@/utils/apiDocumentation'
import { downloadMarkdown } from '@/utils/docExport'
import { onlineActions } from './onlineActions'
import { useApiNavigation } from './useApiNavigation'
import { useShell } from './useShell'

export function useEndpointActions() {
  const { isOnline, openDetail } = useApiNavigation()
  const { closeSide } = useShell()
  const local = useApis()
  const online = useOnlineApis()
  const platform = usePlatform()
  const session = useSession()
  const ui = useUi()
  const canModify = computed(() =>
    isOnline.value ? platform.can('contract.write') : session.can('design'),
  )
  const canExportMarkdown = computed(() =>
    isOnline.value ? platform.can('project.export') : session.can('export'),
  )
  const hasEndpointActions = computed(() => canModify.value || canExportMarkdown.value)

  function exportMarkdown(item: ApiItem) {
    if (canExportMarkdown.value) downloadMarkdown(makeDocumentation(item))
  }

  function openEndpointMenu(event: MouseEvent, index: number) {
    const store = isOnline.value ? online : local
    const target = store.items[index]
    if (!target || !hasEndpointActions.value) return
    const items: PopItem[] = []
    if (canModify.value) items.push({ action: 'edit', label: '修改接口', icon: 'pencil' })
    if (canExportMarkdown.value)
      items.push({ action: 'md', label: '导出 Markdown', icon: 'download' })
    if (canModify.value)
      items.push({ action: 'delete', label: '删除接口', icon: 'trash-2', danger: true })

    const trigger = event.currentTarget as HTMLButtonElement
    ui.openPop(items, trigger, {
      keyboardTrigger: event.detail === 0 ? trigger : undefined,
      onAction(action) {
        // 目录刷新、切换项目或重新排序后，不能按原下标操作另一条接口。
        const current = store.items.indexOf(target)
        if (store !== (isOnline.value ? online : local) || current < 0)
          return ui.toast('接口列表已更新，请重新选择接口')
        if (action === 'md') return exportMarkdown(target)
        if (!canModify.value) return
        if (action === 'edit') {
          closeSide()
          if (isOnline.value && (protoOf(target.m) !== 'HTTP' || !platform.can('manual.write'))) onlineActions().edit(target.id)
          else openDetail(current, 'edit')
        } else if (action === 'delete') {
          if (isOnline.value) onlineActions().removeItem(target.id!)
          else local.deleteItem(current)
        }
      },
    })
  }

  return { hasEndpointActions, openEndpointMenu, canExportMarkdown, exportMarkdown }
}
