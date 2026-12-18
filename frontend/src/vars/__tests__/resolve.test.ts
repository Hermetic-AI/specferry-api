/**
 * 变量解析内核边界：多层覆盖、缺值保留与报告、secret 命名空间、循环 / 超深、
 * 动态变量、值内特殊替换符转义与禁用行。
 */
import { describe, expect, it } from 'vitest'
import {
  dynamicValue,
  isDynamicName,
  resolveVars,
  resolveWithMap,
  toVarEntries,
  uuidV4,
  type VarLayer,
} from '@/vars/resolve'

describe('resolveVars 基础解析', () => {
  it('多层作用域按顺序覆盖，并解析 {{var}}（允许花括号内空白）', () => {
    const layers: VarLayer[] = [
      { label: '全局', vars: { host: 'global.example.test', version: 'v0' } },
      { label: '环境', vars: { host: 'api.example.test', version: 'v1' } },
    ]
    const r = resolveVars('https://{{ host }}/{{version}}/orders', layers)
    expect(r.text).toBe('https://api.example.test/v1/orders')
    expect(r.unresolved).toEqual([])
    expect(r.used.map((u) => `${u.name}:${u.source}`)).toEqual(['host:环境', 'version:环境'])
  })

  it('无 {{ 的文本快速原样返回；null/undefined 归一为空串', () => {
    expect(resolveVars('plain text', [])).toEqual({ text: 'plain text', unresolved: [], used: [] })
    expect(resolveVars(null as unknown as string, [])).toEqual({ text: '', unresolved: [], used: [] })
    expect(resolveVars(undefined as unknown as string, [])).toEqual({ text: '', unresolved: [], used: [] })
  })

  it('同一变量多次出现，used 去重；值本身含 $& / $1 不被 String.replace 解释', () => {
    const layers: VarLayer[] = [
      { label: '环境', vars: { token: '100$&$1$$' } },
    ]
    const r = resolveVars('{{token}}/{{token}}', layers)
    expect(r.text).toBe('100$&$1$$/100$&$1$$')
    expect(r.used).toHaveLength(1)
    expect(r.used[0]?.value).toBe('100$&$1$$')
  })

  it('enabled=false 的变量不参与解析', () => {
    const layers: VarLayer[] = [
      {
        label: '环境',
        vars: [
          { key: 'a', value: 'on', enabled: true },
          { key: 'b', value: 'off', enabled: false },
        ],
      },
    ]
    const r = resolveVars('{{a}}-{{b}}', layers)
    expect(r.text).toBe('on-{{b}}')
    expect(r.unresolved[0]).toMatchObject({ name: 'b', reason: 'missing', raw: '{{b}}' })
  })
})

describe('缺值 / 循环 / 超深 / secret 命名空间', () => {
  it('缺值保留原占位符并记录 missing（不抛异常、不静默清空）', () => {
    const r = resolveVars('x={{missing}}&y={{other}}', [])
    expect(r.text).toBe('x={{missing}}&y={{other}}')
    expect(r.unresolved).toEqual([
      { raw: '{{missing}}', name: 'missing', reason: 'missing', chain: undefined },
      { raw: '{{other}}', name: 'other', reason: 'missing', chain: undefined },
    ])
  })

  it('secret: 前缀只在 secret 命名空间查询，不被普通变量遮蔽', () => {
    const layers: VarLayer[] = [
      { label: '密钥', vars: [{ key: 'apiKey', value: 's3cr3t', secret: true }] },
      { label: '环境', vars: { apiKey: 'visible' } },
    ]
    expect(resolveVars('{{apiKey}}', layers).text).toBe('visible')
    const sec = resolveVars('{{secret:apiKey}}', layers)
    expect(sec.text).toBe('s3cr3t')
    expect(sec.used[0]).toMatchObject({ name: 'apiKey', secret: true, source: '密钥' })
    // 只有普通变量时 {{secret:x}} 不得泄漏普通值
    const noSecret = resolveVars('{{secret:apiKey}}', [{ label: '环境', vars: { apiKey: 'visible' } }])
    expect(noSecret.text).toBe('{{secret:apiKey}}')
    expect(noSecret.unresolved[0]).toMatchObject({ name: 'apiKey', reason: 'missing' })
  })

  it('循环引用保留占位符并报告 cycle 引用链', () => {
    const r = resolveVars('{{a}}', [{ label: '环境', vars: { a: '{{b}}', b: '{{a}}' } }])
    expect(r.text).toBe('{{a}}')
    const cycle = r.unresolved.find((u) => u.reason === 'cycle')
    expect(cycle).toMatchObject({ name: 'a', chain: ['a', 'b', 'a'] })
  })

  it('超过最大递归深度时报告 depth，不无限展开', () => {
    const vars: Record<string, string> = {}
    for (let i = 0; i < 14; i++) vars[`v${i}`] = `{{v${i + 1}}}`
    vars.v14 = 'end'
    const r = resolveVars('{{v0}}', [{ label: '环境', vars }])
    // 超过最大深度时停在边界占位符（v10），不再无限展开，也不丢未解析报告
    expect(r.text).toBe('{{v10}}')
    expect(r.unresolved.some((u) => u.reason === 'depth')).toBe(true)
  })
})

describe('动态变量与便捷函数', () => {
  it('$ 前缀判定与动态变量格式', () => {
    expect(isDynamicName('$uuid')).toBe(true)
    expect(isDynamicName('uuid')).toBe(false)
    expect(dynamicValue('$uuid')).toMatch(/^[0-9a-f-]{36}$/i)
    expect(uuidV4()).toMatch(/^[0-9a-f-]{36}$/i)
    expect(dynamicValue('$timestamp')).toMatch(/^\d+$/)
    expect(dynamicValue('$isoTimestamp')).toMatch(/^\d{4}-\d{2}-\d{2}T/)
    expect(Number(dynamicValue('$randomInt'))).toBeGreaterThanOrEqual(0)
    expect(dynamicValue('$unknown')).toBeNull()
  })

  it('解析动态变量并记录来源；未知动态变量按 missing 报告', () => {
    const r = resolveVars('{{$uuid}}', [])
    expect(r.text).toMatch(/^[0-9a-f-]{36}$/i)
    expect(r.used[0]).toMatchObject({ name: '$uuid', source: '动态变量', secret: false })
    const bad = resolveVars('{{$nope}}', [])
    expect(bad.text).toBe('{{$nope}}')
    expect(bad.unresolved[0]).toMatchObject({ name: '$nope', reason: 'missing' })
  })

  it('resolveWithMap / toVarEntries 兼容旧调用', () => {
    expect(resolveWithMap('{{baseUrl}}/x', { baseUrl: 'https://api.test' })).toBe('https://api.test/x')
    expect(toVarEntries([['a', '1'], ['b', '2', 'Query', '', true], ['', 'x']])).toEqual([
      { key: 'a', value: '1', enabled: true },
      { key: 'b', value: '2', enabled: false },
    ])
  })
})
