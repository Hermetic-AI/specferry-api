/**
 * F-02 守卫时序回归：会话恢复（/auth/me）未完成时守卫必须挂起判定（ready 门），
 * 直达 URL 与 SPA 导航一致；恢复完成后按在线权限复核当前路由。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'

vi.mock('@/api/platform', () => ({
  platformApi: {
    meta: vi.fn(),
    me: vi.fn(),
    listProjects: vi.fn(),
    listLines: vi.fn(),
    capabilities: vi.fn(),
  },
}))

// 守卫测试只验证路由决策，不依赖视图实现（视图层可能有并行开发的在途改动）
vi.mock('@/views/apis/ApiView.vue', () => ({ default: { name: 'ApiViewStub', render: () => null } }))
vi.mock('@/views/test/TestView.vue', () => ({ default: { name: 'TestViewStub', render: () => null } }))
vi.mock('@/views/settings/SettingsView.vue', () => ({ default: { name: 'SettingsViewStub', render: () => null } }))

import { platformApi } from '@/api/platform'
import router from '@/router'

const USER = { userId: 'u-1', displayName: '测试员', username: 'tester' }

describe('router 权限守卫 ready 门（F-02）', () => {
  beforeEach(() => {
    sessionStorage.clear()
    localStorage.clear()
    setActivePinia(createPinia())
    vi.mocked(platformApi.meta).mockResolvedValue({
      name: 'SpecFerry',
      version: '0.1.0',
      apiVersion: 'v1',
    })
    vi.mocked(platformApi.listProjects).mockResolvedValue([
      { projectId: 'p-1', workspaceId: 'w-1', slug: 'demo', displayName: '演示项目' },
    ])
    vi.mocked(platformApi.listLines).mockResolvedValue([
      { lineId: 'l-1', name: 'main', rev: 1, rootHash: 'x' },
    ])
    vi.mocked(platformApi.capabilities).mockResolvedValue({
      projectId: 'p-1',
      actions: ['contract.read'],
    })
  })

  it('会话恢复挂起时直达 /api（缺 contract.read）：等待恢复完成后回落 /settings（无 ready 门会以本地管理员放行）', async () => {
    vi.mocked(platformApi.me).mockImplementation(
      () => new Promise((resolve) => setTimeout(() => resolve(USER), 40)),
    )
    vi.mocked(platformApi.capabilities).mockResolvedValue({ projectId: 'p-1', actions: [] })
    await router.push('/api')
    expect(router.currentRoute.value.name).toBe('settings')
  })

  it('恢复完成后在线模式直达本地能力页 /test 保持可达（F-01 联动）', async () => {
    vi.mocked(platformApi.me).mockResolvedValue(USER)
    await router.push('/test')
    expect(router.currentRoute.value.name).toBe('test')
  })
})