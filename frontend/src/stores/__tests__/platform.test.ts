/**
 * platform store：在线草稿按账号/项目/协作线隔离；待提交计数可重复释放。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { usePlatform } from '@/stores/platform'
import type { MeResponse } from '@/api/types'

const USER: MeResponse = { userId: 'u-1', displayName: '测试员', username: 'tester' }

describe('platform 草稿隔离与待提交计数', () => {
  beforeEach(() => {
    localStorage.clear()
    setActivePinia(createPinia())
  })

  it('草稿键按匿名/用户/项目/协作线隔离', () => {
    const p = usePlatform()
    p.saveDraft('edit', 'anon')
    p.user = USER
    p.projectId = 'p-1'
    p.lineId = 'l-1'
    p.saveDraft('edit', 'v1')
    p.lineId = 'l-2'
    p.saveDraft('edit', 'v2')
    p.projectId = 'p-2'
    p.saveDraft('edit', 'v3')
    const keys = Object.keys(localStorage).filter((k) => k.startsWith('specferry-draft.'))
    expect(keys.length).toBe(4)
  })

  it('草稿写读清 roundtrip 且跨协作线互不串扰', () => {
    const p = usePlatform()
    p.user = USER
    p.projectId = 'p-1'
    p.lineId = 'l-1'
    p.saveDraft('edit', 'v1')
    p.lineId = 'l-2'
    expect(p.loadDraft('edit')).toBe('')
    p.saveDraft('edit', 'v2')
    p.lineId = 'l-1'
    expect(p.loadDraft('edit')).toBe('v1')
    p.clearDraft('edit')
    expect(p.loadDraft('edit')).toBe('')
    p.lineId = 'l-2'
    expect(p.loadDraft('edit')).toBe('v2')
  })

  it('beginPending 计数可重复释放不出现负数', () => {
    const p = usePlatform()
    const release = p.beginPending()
    expect(p.pending).toBe(1)
    release()
    release()
    expect(p.pending).toBe(0)
  })
})
describe('在线建项与并发草稿', () => {
  beforeEach(() => {
    localStorage.clear()
    setActivePinia(createPinia())
    const p = usePlatform()
    p.user = USER
    p.projectId = 'a'
    p.lineId = 'main'
  })
  afterEach(() => vi.restoreAllMocks())

  it('建项请求返回前切换到 B，保留新选择并显示新项目', async () => {
    const { platformApi } = await import('@/api/platform')
    const p = usePlatform()
    const b = { projectId: 'b', slug: 'b', displayName: 'B', workspaceId: 'w' }
    const c = { ...b, projectId: 'c', slug: 'c', displayName: 'C' }
    p.projects = [b]
    const result = {
      ...c,
      defaultLineId: 'main',
      defaultLineName: 'main',
      state: 'ACTIVE',
      rev: 1,
      rootHash: 'h',
    }
    let resolve!: (v: typeof result) => void
    const create = vi.spyOn(platformApi, 'createProject').mockImplementation(
      () =>
        new Promise((r) => {
          resolve = r
        }),
    )
    vi.spyOn(platformApi, 'listProjects').mockResolvedValue([b, c])
    vi.spyOn(platformApi, 'listLines').mockResolvedValue([])
    vi.spyOn(platformApi, 'capabilities').mockResolvedValue({ projectId: 'b', actions: [] })
    const request = p.createProject(c)
    await p.selectProject('b')
    resolve(result)
    expect(await request).toMatchObject({ created: true, opened: false, projectId: 'c' })
    expect(p.projectId).toBe('b')
    expect(p.projects.map((x) => x.projectId)).toEqual(['b', 'c'])
    expect(create).toHaveBeenCalledTimes(1)
    expect(p.pending).toBe(0)
    create.mockRejectedValue(new Error('network'))
    await Promise.all([p.createProject(c), p.createProject(c)])
    expect(p.pending).toBe(0)
  })

  it('草稿在 await 前冻结，切换项目不串写，冲突不损坏胜方', async () => {
    const p = usePlatform()
    const input = {
      projectId: 'a',
      lineId: 'main',
      baseRev: 1,
      meta: {},
      heavy: { items: [1] },
      pending: { id: 'x' },
    }
    const write = () => p.saveDraftEnvelope('edit', input, { expectedRevision: 0 })
    const both = Promise.all([write(), write()])
    input.heavy.items.push(2)
    p.projectId = 'b'
    const results = await both
    expect(results.filter((x) => x.ok)).toHaveLength(1)
    expect(results.filter((x) => x.conflict)).toHaveLength(1)
    expect((await p.loadDraftEnvelope('edit')).record).toBeNull()
    p.projectId = 'a'
    expect((await p.loadDraftEnvelope('edit')).record).toMatchObject({
      heavy: { items: [1] },
      pending: { id: 'x' },
      heavyMissing: false,
    })
  })
})
