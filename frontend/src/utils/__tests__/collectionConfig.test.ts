/**
 * 集合 / 目录配置归一与校验不变量：旧元组 / 旧脚本迁移、前置后置能力边界、
 * 请求默认值过滤、轻量校验提示（重复头 / 重复变量 / 缺表达式 / 非法 JSONPath）。
 */
import { describe, expect, it } from 'vitest'
import {
  configIssues,
  createAction,
  normalizeCollectionConfig,
  normalizeParamRows,
  normalizeRequestDefaults,
  normalizeVariableRows,
} from '@/utils/collectionConfig'

describe('normalizeVariableRows', () => {
  it('旧元组 [key,value,at,note,off] 迁移：enabled=!off', () => {
    const rows = normalizeVariableRows([
      ['token', 'abc', 'Header', '令牌', true],
      ['base', 'https://x', 'Query', '', false],
    ])
    expect(rows[0]).toMatchObject({ key: 'token', value: 'abc', enabled: false, secret: false, note: '令牌' })
    expect(rows[1]!.enabled).toBe(true)
  })
  it('对象行保留 id / secret / type；空行跳过；非数组返回空', () => {
    const rows = normalizeVariableRows([
      { id: 'v1', key: 'k', value: 'v', type: 'secret', secret: true, enabled: false },
      ['', '', '', '', false],
    ])
    expect(rows).toHaveLength(1)
    expect(rows[0]).toMatchObject({ id: 'v1', type: 'secret', secret: true, enabled: false })
    expect(normalizeVariableRows(null)).toEqual([])
  })
})

describe('normalizeParamRows', () => {
  it('丢弃非元组脏数据，位置缺省 Header，禁用标记归一', () => {
    const rows = normalizeParamRows([['X-A', '1'], ['X-B', '2', 'Query', 'n', 1], 'dirty', []])
    expect(rows).toHaveLength(2)
    expect(rows[0]).toEqual(['X-A', '1', 'Header', '', undefined])
    expect(rows[1]![4]).toBe(true)
  })
})

describe('normalizeRequestDefaults', () => {
  it('仅保留合法字段：超时正数取整、重定向次数非负、 contentType trim', () => {
    const d = normalizeRequestDefaults({
      timeoutMs: 1500.6,
      followRedirects: false,
      maxRedirects: -1,
      encodeUrl: true,
      defaultContentType: '  application/json  ',
    })
    expect(d.timeoutMs).toBe(1501)
    expect(d.followRedirects).toBe(false)
    expect(d.maxRedirects).toBeUndefined()
    expect(d.encodeUrl).toBe(true)
    expect(d.defaultContentType).toBe('application/json')
  })
  it('非对象返回空配置', () => {
    expect(normalizeRequestDefaults(null)).toEqual({})
  })
})

describe('createAction 默认值', () => {
  it('wait 默认 500ms；extract 默认 $.data jsonPath；assert 默认 status eq 200', () => {
    expect(createAction('wait', 'pre').ms).toBe(500)
    const ex = createAction('extract', 'post')
    expect(ex.extractExpr).toBe('$.data')
    expect(ex.extractMode).toBe('jsonPath')
    expect(ex.extractSource).toBe('json')
    const as = createAction('assert', 'post')
    expect(as.rule).toMatchObject({ type: 'status', op: 'eq', expected: '200' })
  })
  it('seed 覆盖且保留指定 id', () => {
    const a = createAction('script', 'pre', { id: 'act-1', script: 'console.log(1)' })
    expect(a.id).toBe('act-1')
    expect(a.script).toBe('console.log(1)')
  })
})

describe('normalizeCollectionConfig', () => {
  it('缺省值：名称 / 无需认证 / methodPath / shared', () => {
    const c = normalizeCollectionConfig(null)
    expect(c.name).toBe('订单中心')
    expect(c.auth).toBe('无需认证')
    expect(c.matchKey).toBe('methodPath')
    expect(c.visibility).toBe('shared')
  })
  it('旧 pre/post 脚本迁移为操作块并清空旧字段', () => {
    const c = normalizeCollectionConfig({ pre: 'pm.environment.set("a",1)', post: 'console.log(1)' })
    expect(c.preActions).toHaveLength(1)
    expect(c.preActions[0]).toMatchObject({ type: 'script', name: '集合前置脚本' })
    expect(c.postActions[0]).toMatchObject({ type: 'script', name: '集合后置脚本' })
    expect(c.pre).toBe('')
    expect(c.post).toBe('')
  })
  it('前置拒绝 assert/extract，后置接受', () => {
    const c = normalizeCollectionConfig({
      preActions: [{ type: 'assert' }, { type: 'extract' }, { type: 'wait' }],
      postActions: [{ type: 'assert' }, { type: 'extract' }],
    })
    expect(c.preActions.map((a) => a.type)).toEqual(['wait'])
    expect(c.postActions.map((a) => a.type)).toEqual(['assert', 'extract'])
  })
  it('folderConfigs 逐目录归一', () => {
    const c = normalizeCollectionConfig({
      folderConfigs: { f1: { headers: [['X-A', '1']], matchKey: 'operationId' } },
    })
    expect(c.folderConfigs['f1']!.headers).toHaveLength(1)
    expect(c.folderConfigs['f1']!.matchKey).toBe('operationId')
  })
})

describe('configIssues 轻量校验', () => {
  it('重复请求头（大小写不敏感）与缺名提示', () => {
    const issues = configIssues({
      headers: [
        ['X-A', '1', 'Header', ''],
        ['x-a', '2', 'Header', ''],
        ['', 'v', 'Header', ''],
      ],
    })
    expect(issues.some((s) => s.includes('重复'))).toBe(true)
    expect(issues.some((s) => s.includes('缺少名称'))).toBe(true)
  })
  it('重复变量提示；禁用行不参与校验', () => {
    const issues = configIssues({
      variables: [
        { id: '1', key: 'dup', value: 'a', type: 'string', secret: false, enabled: true, note: '' },
        { id: '2', key: 'dup', value: 'b', type: 'string', secret: false, enabled: true, note: '' },
        { id: '3', key: 'dup', value: 'c', type: 'string', secret: false, enabled: false, note: '' },
      ],
    })
    expect(issues.filter((s) => s.includes('dup'))).toHaveLength(1)
  })
  it('提取变量缺 JSONPath / 非法 JSONPath / 断言缺表达式', () => {
    const issues = configIssues({
      postActions: [
        { ...createAction('extract', 'post'), key: 'v1', extractExpr: '' },
        { ...createAction('extract', 'post'), key: 'v2', extractExpr: '$..a' },
        { ...createAction('assert', 'post'), rule: { id: 'r', type: 'jsonPath', expr: '', op: 'eq', expected: '1', enabled: true, note: '' } },
      ],
    })
    expect(issues.some((s) => s.includes('缺少 JSONPath'))).toBe(true)
    expect(issues.some((s) => s.includes('JSONPath 非法'))).toBe(true)
    expect(issues.some((s) => s.includes('缺少表达式'))).toBe(true)
  })
  it('健康配置无提示', () => {
    expect(configIssues({ headers: [['X-A', '1', 'Header', '']] })).toEqual([])
  })
})