/**
 * F-01 双层权限回归：在线模式不得关闭本地调试能力（发送/运行/Mock/环境），
 * 在线资源位（契约写/发布/同步）仍按服务端 capabilities 判定。
 */
import { beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useSession } from '@/stores/session'
import { usePlatform } from '@/stores/platform'
import type { MeResponse } from '@/api/types'

const USER: MeResponse = { userId: 'u-1', displayName: '测试员', username: 'tester' }

function goOnline(capabilities: string[]): void {
  const p = usePlatform()
  p.user = USER
  p.projectId = 'p-1'
  p.capsProjectId = 'p-1'
  p.capabilities = capabilities
}

describe('session 双层权限（F-01）', () => {
  beforeEach(() => {
    sessionStorage.clear()
    setActivePinia(createPinia())
  })

  it('本地模式：管理员可发送/运行/环境', () => {
    const s = useSession()
    expect(s.can('run')).toBe(true)
    expect(s.permitted('send')).toBe(true)
    expect(s.permitted('runtest')).toBe(true)
    expect(s.permitted('saveEnv')).toBe(true)
  })

  it('在线模式：本地能力位保持开放（登录不关闭本地调试）', () => {
    goOnline(['contract.read', 'contract.write'])
    const s = useSession()
    expect(s.can('run')).toBe(true)
    expect(s.can('test')).toBe(true)
    expect(s.can('env')).toBe(true)
    expect(s.permitted('send')).toBe(true)
    expect(s.permitted('runtest')).toBe(true)
    expect(s.permitted('mock')).toBe(true)
    expect(s.permitted('agent')).toBe(true)
    expect(s.permitted('saveEnv')).toBe(true)
  })

  it('在线模式：测试/历史/环境页可达，团队页在线可达（F-12 已落地）', () => {
    goOnline(['contract.read'])
    const s = useSession()
    expect(s.canOpen('test')).toBe(true)
    expect(s.canOpen('history')).toBe(true)
    expect(s.canOpen('envs')).toBe(true)
    // F-12（并行协作线落地）：团队页在线可达；管理操作在页内再按 member.manage / audit.read 门控，
    // 只读成员看到无权限说明与本人有效权限，不展示演示数据。
    expect(s.canOpen('team')).toBe(true)
    expect(s.canOpen('settings')).toBe(true)
  })

  it('在线模式：在线资源位仍按服务端 capabilities 判定', () => {
    goOnline(['contract.read'])
    const s = useSession()
    expect(s.can('design')).toBe(false)
    expect(s.can('publish')).toBe(false)
    expect(s.permitted('published')).toBe(false)
    expect(s.can('sync')).toBe(false)
    goOnline(['contract.read', 'contract.write', 'docs.publish', 'project.sync'])
    expect(s.can('design')).toBe(true)
    expect(s.can('publish')).toBe(true)
    expect(s.permitted('published')).toBe(true)
    expect(s.can('sync')).toBe(true)
  })

  it('在线模式：本地角色矩阵仍约束本地能力位（只读访客不能发送）', () => {
    goOnline(['contract.read', 'contract.write'])
    const s = useSession()
    s.actingRole = '只读访客'
    expect(s.can('run')).toBe(false)
    expect(s.can('test')).toBe(false)
    expect(s.canOpen('test')).toBe(false)
    expect(s.permitted('send')).toBe(false)
    // 在线资源位不受本地预览角色影响
    expect(s.can('design')).toBe(true)
  })

  it('在线模式：capabilities 不属于当前项目时资源位关闭，本地能力位不受影响', () => {
    const p = usePlatform()
    p.user = USER
    p.projectId = 'p-1'
    p.capsProjectId = 'p-other'
    p.capabilities = ['contract.read', 'docs.publish']
    const s = useSession()
    expect(s.can('publish')).toBe(false)
    expect(s.can('run')).toBe(true)
  })
})