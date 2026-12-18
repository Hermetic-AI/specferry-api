import { expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { mkdtemp, readFile, writeFile, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { nextTick } from 'vue'
import { useApis } from '@/stores/apis'
import { useProject } from '@/stores/project'
import { useWorkspace } from '@/stores/workspace'
import { useDataSource } from '@/stores/dataSource'
import { flush } from '@/storage/persist'
import type { DesktopSyncPayload } from '@/desktop/types'

it('写入失败阻止切换，关闭后本地修改可恢复且工作区文件字节保持不变', async () => {
  const root = await mkdtemp(join(tmpdir(), 'sf-isolation-'))
  const file = join(root, 'collection.json')
  let fail = true
  const sync = vi.fn(async (_: string, payload: DesktopSyncPayload) => {
    if (fail) return { ok: false, error: 'read only' }
    await writeFile(file, JSON.stringify(payload))
    return { ok: true }
  })
  localStorage.clear()
  setActivePinia(createPinia())
  const apis = useApis()
  const project = useProject()
  const workspace = useWorkspace()
  apis.items[0]!.name = '本地副本'
  project.envs[0]!.name = '本地环境'
  await nextTick()
  flush()
  const api = { ...apis.items[0], name: '工作区接口' }
  vi.stubGlobal('specferry', {
    isDesktop: true,
    mock: { onRequest: vi.fn() },
    workspace: {
      load: async (dir: string) => ({
        root: dir,
        status: 'valid',
        manifest: { version: 1 },
        files: [
          { path: 'collections/default.json', content: JSON.stringify({ apis: [api] }) },
          {
            path: 'environments/default.json',
            content: JSON.stringify({ envs: [{ id: 'a', name: 'A', vars: [] }] }),
          },
        ],
      }),
      watch: vi.fn(),
      unwatch: vi.fn(),
      onChanged: () => () => {},
      addRecent: async () => [root],
      sync,
    },
  })
  try {
    const source = useDataSource()
    workspace.startAutoSync()
    expect(await workspace.open(root)).toBe(true)
    expect(source.mode.value).toBe('workspace')
    expect(apis.item().name).toBe('工作区接口')
    apis.item().name = '未写入'
    project.envs[0]!.name = '工作区环境'
    expect(await workspace.open(root + '-b')).toBe(false)
    expect(await workspace.close()).toBe(false)
    expect(workspace.root).toBe(root)
    expect(apis.item().name).toBe('未写入')
    expect(source.mode.value).toBe('workspace')
    fail = false
    expect(await workspace.close()).toBe(true)
    await nextTick()
    const bytes = await readFile(file, 'utf8')
    expect(bytes).toContain('未写入')
    expect(source.mode.value).toBe('local')
    expect(apis.items[0]!.name).toBe('本地副本')
    expect(project.envs[0]!.name).toBe('本地环境')
    sync.mockClear()
    apis.items[0]!.name = '本地新值'
    project.envs[0]!.name = '本地新环境'
    await nextTick()
    await new Promise((resolve) => setTimeout(resolve, 1150))
    expect(sync).not.toHaveBeenCalled()
    expect(await readFile(file, 'utf8')).toBe(bytes)
    expect(localStorage.getItem('specferry.workspace.root')).toBeNull()
    setActivePinia(createPinia())
    expect(useApis().items[0]!.name).toBe('本地新值')
    expect(useProject().envs[0]!.name).toBe('本地新环境')
  } finally {
    vi.unstubAllGlobals()
    await rm(root, { recursive: true, force: true })
  }
})
