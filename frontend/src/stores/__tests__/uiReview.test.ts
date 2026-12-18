import { beforeEach, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useApis, type HistoryRow } from '@/stores/apis'
import { useUi } from '@/stores/ui'
import { useProject } from '@/stores/project'
import { usePlatform } from '@/stores/platform'
import { usePlatformDocs } from '@/stores/platformDocs'
import { useSiteVersion } from '@/composables/useSiteVersion'
import { mergeSnapshots } from '@/storage/collectionSnapshot'

beforeEach(() => {
  localStorage.clear()
  setActivePinia(createPinia())
})

it('旧下标不可执行，重排按稳定 ID 核对，确认前删除目标不切换或发送', () => {
  const apis = useApis()
  const ui = useUi()
  apis.setExecMode('sim')
  const first = apis.item().id
  const target = apis.items[1]!
  const row: HistoryRow = [0, '13:40', 5, 0, { requestId: 'legacy' }]
  apis.historyList = [row]
  apis.sendWithCurrentSettings(0)
  apis.retryWithOriginal('legacy')
  expect(apis.sending).toBe(false)
  expect(ui.modal).toBeNull()
  row[4]!.apiId = target.id
  apis.items.splice(1, 1)
  apis.items.push(target)
  apis.sendWithCurrentSettings(0)
  expect(ui.modal?.props?.target).toMatchObject({ name: target.name, method: 'POST' })
  const confirm = ui.modal!.props!.onConfirm as () => void
  apis.items.pop()
  confirm()
  apis.sendWithCurrentSettings(0)
  expect(apis.item().id).toBe(first)
  expect(apis.sending).toBe(false)
  expect(apis.historyList).toHaveLength(1)
  expect(ui.modal).toBeNull()
})

it('预览后环境改变需要再次核对，双击只触发一次，重发不能停止其他请求', async () => {
  const apis = useApis()
  const ui = useUi()
  const project = useProject()
  apis.setExecMode('sim')
  apis.historyList = [[0, '13:40', 5, 0, { apiId: apis.item().id }]]
  apis.sendWithCurrentSettings(0)
  const previous = ui.modal!.props!.onConfirm as () => void
  project.setEnvIndex(1)
  previous()
  expect(apis.sending).toBe(false)
  apis.sendWithCurrentSettings(0)
  const confirm = ui.modal!.props!.onConfirm as () => void
  confirm()
  confirm()
  expect(apis.sending).toBe(true)
  apis.sendWithCurrentSettings(0)
  apis.retryWithOriginal('anything')
  expect(apis.sending).toBe(true)
  expect(ui.modal).toBeNull()
  await vi.waitFor(() => expect(apis.sending).toBe(false), { timeout: 3000 })
  expect(apis.historyList).toHaveLength(2)
  expect(apis.liveRow?.envName).toBe(project.envs[1]!.name)
})

it('手动和自动保存相同字段终值时，保存标志不产生冲突', () => {
  const base = useApis().exportSnapshot()
  const local = JSON.parse(JSON.stringify(base)) as typeof base
  const external = JSON.parse(JSON.stringify(base)) as typeof base
  local.items[0]!.name = external.items[0]!.name = '一致'
  local.items[0]!.dirty = false
  external.items[0]!.dirty = true
  const { conflicts, merged } = mergeSnapshots(base, local, external)
  expect(conflicts).toHaveLength(0)
  expect(merged.items[0]?.dirty).toBe(false)
  expect(external.items[0]?.dirty).toBe(true)
})

it('离线或没有发布回执不推断站点版本，回滚独立于协作线', () => {
  const platform = usePlatform()
  const docs = usePlatformDocs()
  const { siteStatus, release } = useSiteVersion()
  expect(siteStatus.value).toContain('未获取')
  platform.user = { userId: '1', username: 'demo', displayName: '演示' }
  platform.projectId = 'p'
  platform.lineId = 'line'
  platform.lines = [{ lineId: 'line', name: '主线', rev: 10, rootHash: 'hash' }]
  expect(release.value).toBeFalsy()
  docs.selectedSiteId = 'member'
  docs.details.member = {
    site: {
      projectId: 'p',
      siteId: 'member',
      audience: 'MEMBERS',
      slug: 'example',
      lockVersion: 2,
      currentReleaseId: null,
    },
    releases: [7, 8, 9].map((rev) => ({
      projectId: 'p',
      siteId: 'member',
      lineId: 'line',
      audience: 'MEMBERS',
      themeVersion: '1',
      rev,
      releaseId: 'r' + rev,
      state: rev === 9 ? 'BUILDING' : 'READY',
      creator: 'demo',
      manifestHash: null,
      error: null,
    })),
  }
  const site = docs.details.member.site
  expect(siteStatus.value).toContain('未上线')
  site.currentReleaseId = 'r9'
  expect(release.value).toBeFalsy()
  site.currentReleaseId = 'r8'
  expect(siteStatus.value).toContain('已上线 r8')
  site.currentReleaseId = 'r7'
  expect(siteStatus.value).toContain('已上线 r7')
  expect(platform.currentLine?.rev).toBe(10)
})

it('预览和历史同步掩码自定义查询认证、用户信息与敏感参数', () => {
  const apis = useApis()
  const api = apis.item()
  api.url = 'https://sample:private@example.test/items?token=hidden'
  api.auth = 'API Key'
  api.authConfig = { apiKeyIn: 'query', apiKeyName: 'custom.id', apiKeyValue: 'a b' }
  const url = apis.maskedUrlAt(apis.current)
  expect(url).toContain('custom.id=')
  expect(url).not.toMatch(/private|hidden|a%20b/)
  expect(apis.maskRequestUrl(url, apis.current)).toBe(url)
})
