/**
 * F18 能力矩阵单一真源：覆盖必需能力项、状态标签与按平台汇总。
 */
import { describe, expect, it } from 'vitest'
import {
  CAPABILITIES,
  capabilityLabel,
  capabilitySummary,
  getCapability,
  type CapabilityState,
} from '@/utils/capabilities'

const STATES: CapabilityState[] = ['real', 'sim', 'desktop', 'planned']

describe('能力注册表', () => {
  it('覆盖报告要求的能力项，且每项状态合法', () => {
    const ids = new Set(CAPABILITIES.map((c) => c.id))
    for (const id of [
      'http',
      'sse',
      'ws',
      'tcp',
      'grpc',
      'dubbo',
      'socketio',
      'mcp',
      'a2a',
      'mock',
      'webhook',
      'git-sync',
      'team-audit',
      'online-collab',
      'workspace',
      'secrets',
    ]) {
      expect(ids.has(id), `缺少能力项 ${id}`).toBe(true)
    }
    for (const c of CAPABILITIES) {
      expect(STATES).toContain(c.web)
      expect(STATES).toContain(c.desktop)
      expect(c.label.trim()).not.toBe('')
      expect(c.description.trim()).not.toBe('')
    }
  })

  it('如实反映关键差异：MCP/A2A 双端真实（Web 注 CORS）、TCP/gRPC/Dubbo/Mock/工作区桌面专属、同步/团队/更新未接入', () => {
    expect(getCapability('mcp')).toMatchObject({ web: 'real', desktop: 'real' })
    expect(getCapability('mcp')?.note).toContain('CORS')
    expect(getCapability('a2a')).toMatchObject({ web: 'real', desktop: 'real' })
    expect(getCapability('tcp')).toMatchObject({ web: 'desktop', desktop: 'real' })
    expect(getCapability('grpc')).toMatchObject({ web: 'desktop', desktop: 'real' })
    expect(getCapability('dubbo')).toMatchObject({ web: 'desktop', desktop: 'real' })
    expect(getCapability('mock')).toMatchObject({ web: 'desktop', desktop: 'real' })
    expect(getCapability('webhook')).toMatchObject({ web: 'desktop', desktop: 'real' })
    expect(getCapability('workspace')).toMatchObject({ web: 'desktop', desktop: 'real' })
    expect(getCapability('secrets')).toMatchObject({ web: 'sim', desktop: 'real' })
    expect(getCapability('git-sync')).toMatchObject({ web: 'desktop', desktop: 'real' })
    expect(getCapability('team-audit')).toMatchObject({ web: 'real', desktop: 'real' })
    expect(getCapability('auto-update')).toMatchObject({ web: 'planned', desktop: 'planned' })
    expect(getCapability('online-auth')).toMatchObject({ web: 'real', desktop: 'real' })
  })

  it('capabilityLabel 输出四态中文标签', () => {
    expect(capabilityLabel('real')).toBe('真实')
    expect(capabilityLabel('sim')).toBe('有限/演示')
    expect(capabilityLabel('desktop')).toBe('桌面专属')
    expect(capabilityLabel('planned')).toBe('计划中')
  })

  it('capabilitySummary 支持按平台列出与单项查询', () => {
    const webRows = capabilitySummary('web')
    expect(webRows).toHaveLength(CAPABILITIES.length)
    expect(webRows.find((r) => r.id === 'tcp')).toMatchObject({
      state: 'desktop',
      stateLabel: '桌面专属',
    })
    const desktopRows = capabilitySummary('desktop')
    expect(desktopRows.find((r) => r.id === 'tcp')).toMatchObject({
      state: 'real',
      stateLabel: '真实',
    })
    expect(capabilitySummary('mcp', 'web')).toMatchObject({
      id: 'mcp',
      label: 'MCP',
      state: 'real',
      stateLabel: '真实',
    })
    expect(capabilitySummary('git-sync', 'desktop')?.stateLabel).toBe('真实')
    expect(capabilitySummary('git-sync', 'web')?.stateLabel).toBe('桌面专属')
    expect(capabilitySummary('not-exist', 'web')).toBeNull()
  })
})
