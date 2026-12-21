import { getApiBase } from '@/api/http'
import { computed, shallowReactive } from 'vue'
import { defineStore } from 'pinia'
import { useDataSource } from './dataSource'
import { usePlatform } from './platform'
import { useUi } from './ui'
import LeaveDraftDialog from '@/components/domain/LeaveDraftDialog.vue'
import type { DocumentationDraft } from '@/utils/documentationEdit'

export interface EditState {
  draft: DocumentationDraft
  notes: string[][]
  target: string
  code: string
  sample: string
}
export function definitionScope(
  mode: string,
  user?: string,
  project?: string | null,
  line?: string | null,
) {
  return JSON.stringify([mode, user, project, line])
}

// 示例输入和未发布定义只留在当前窗口，不进入持久化、导出和同步。
export const useDefinitionDrafts = defineStore('definitionDrafts', () => {
  const source = useDataSource()
  const platform = usePlatform()
  const ui = useUi()
  const scope = computed(() =>
    source.mode.value === 'online'
      ? definitionScope(
          'online:' + getApiBase(),
          platform.user?.userId,
          platform.projectId,
          platform.lineId,
        )
      : definitionScope(
          source.mode.value,
          platform.user?.userId,
          source.workspaceRoot.value,
          source.workspaceActiveCollectionId.value,
        ),
  )
  const entries = shallowReactive(
    new Map<
      string,
      { scope: string; id: string; state: EditState; base: string; digest?: string; error: string }
    >(),
  )
  function key(id?: string) {
    return JSON.stringify([scope.value, id])
  }
  const current = computed(() => [...entries.values()].filter((e) => e.scope === scope.value))
  function guard(ids: string[], action: string, proceed: () => void, edit: (id: string) => void) {
    const context = scope.value
    const first = ids[0]
    if (!first) return proceed()
    ui.openModal({
      component: LeaveDraftDialog,
      title: '接口定义尚未保存',
      props: {
        count: ids.length,
        action,
        onChoose: (choice: 'edit' | 'keep' | 'discard') => {
          ui.closeModal()
          if (scope.value !== context) return
          if (choice === 'edit') return edit(first)
          if (choice === 'discard') for (const id of ids) entries.delete(key(id))
          proceed()
        },
      },
    })
  }
  return { entries, key, current, scope, guard }
})
