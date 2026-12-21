import { useUi } from '@/stores/ui'
import { downloadBundle, planDocumentSpec, type DocFormat, type Entry } from '@/utils/docBundle'
import BundleChoices from './BundleChoices.vue'

export function exportDocuments(title: string, entries: Entry[], format: DocFormat, stillValid: () => boolean) {
  const ui = useUi()
  function confirm(selected: Entry[]) {
    if (!stillValid()) return ui.toast('项目、选集或权限已变化，请重新选择')
    const message = downloadBundle(title, selected, format)
    if (message) ui.toast(message)
  }
  if ((format === 'json' || format === 'yaml') && planDocumentSpec(entries, {}).blocked) {
    ui.openModal('核对 OpenAPI 导出范围', BundleChoices, { entries, confirm })
    return
  }
  confirm(entries)
}
