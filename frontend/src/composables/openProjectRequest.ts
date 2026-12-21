import type { Router } from 'vue-router'
import { useRoute } from 'vue-router'
import { computed } from 'vue'
import { useOnlineApis } from '@/stores/apis'
import { useDataSource } from '@/stores/dataSource'
import { usePlatform } from '@/stores/platform'
import { useSession } from '@/stores/session'
import { useApiNavigation } from './useApiNavigation'

export function useOriginRequest() {
  const route = useRoute()
  const ds = useDataSource()
  const platform = usePlatform()
  return computed(() => {
    const { operation, project, line } = route.query
    if (
      typeof operation !== 'string' ||
      project !== platform.projectId ||
      line !== platform.lineId ||
      !platform.can('contract.read')
    )
      return undefined
    const target = ds.findOnlineById(operation)
    return target?.kind === 'operation' ? target : undefined
  })
}

// Resolve at click time. A list index is valid only within one materialized snapshot.
export function openProjectRequest(router: Router, id: string, mode: 'doc' | 'debug' = 'debug') {
  const ds = useDataSource()
  const snapshot = ds.onlineSnapshot.value
  const platform = usePlatform()
  if (
    ds.mode.value !== 'online' ||
    !snapshot ||
    !platform.can('contract.read') ||
    snapshot.projectId !== platform.projectId ||
    snapshot.lineId !== platform.lineId ||
    ds.findOnlineById(id)?.kind !== 'operation'
  )
    return false
  const index = useOnlineApis().items.findIndex((item) => item.id === id)
  if (index < 0) return false
  useApiNavigation().openDetail(index, mode === 'debug' && !useSession().can('run') ? 'doc' : mode)
  if (router.currentRoute.value.name === 'api' && router.currentRoute.value.query.create)
    void router.replace('/api')
  return true
}
