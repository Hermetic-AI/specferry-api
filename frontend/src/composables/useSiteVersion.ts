import { computed } from 'vue'
import { usePlatform } from '@/stores/platform'
import { usePlatformDocs } from '@/stores/platformDocs'

export function useSiteVersion() {
  const platform = usePlatform()
  const docs = usePlatformDocs()
  const site = computed(() => {
    const selected = docs.selectedSite
    if (
      !platform.isOnline ||
      docs.selectedDetailError ||
      docs.error ||
      selected?.projectId !== platform.projectId ||
      selected.audience !== 'MEMBERS'
    )
      return null
    return selected
  })
  const release = computed(() => (site.value ? docs.servingRelease : null))
  const siteStatus = computed(() => {
    if (release.value) return '成员站已上线 r' + release.value.rev
    if (site.value?.currentReleaseId === null) return '成员站未上线'
    return '成员站版本未获取'
  })
  return { siteStatus, release }
}
