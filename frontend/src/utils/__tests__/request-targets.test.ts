/**
 * 请求目标解析（P0·01）：运行确认框按实际主机分组的数据源。
 * 覆盖 fixed / env / unresolved 三种来源、变量查找、写读计数与分组聚合。
 */
import { describe, expect, it } from 'vitest'
import { groupTargets, resolveRequestTargets } from '@/utils/request-targets'
import type { TargetEnvVar, TargetInputItem } from '@/utils/request-targets'

const ENVS: TargetEnvVar[] = [
  { key: 'baseUrl', value: 'https://dev.api.specferry.test/' },
  { key: 'apiHost', value: 'http://api.local:9000' },
  { key: 'disabledVar', value: 'http://ignored.example', enabled: false },
]

function item(partial: Partial<TargetInputItem> & { url: string }): TargetInputItem {
  return { id: 'it-1', name: '接口', method: 'GET', ...partial }
}

describe('resolveRequestTargets（P0·01）', () => {
  it('绝对地址 → fixed，主机取 URL 本体', () => {
    const [t] = resolveRequestTargets([item({ url: 'http://localhost:5173/dev-api/v1/meta' })], ENVS)
    expect(t.source).toBe('fixed')
    expect(t.targetHost).toBe('localhost:5173')
    expect(t.targetOrigin).toBe('http://localhost:5173')
  })

  it('{{baseUrl}} 前缀 → env，用环境值拼接后取主机', () => {
    const [t] = resolveRequestTargets([item({ url: '{{baseUrl}}/v1/orders' })], ENVS)
    expect(t.source).toBe('env')
    expect(t.targetHost).toBe('dev.api.specferry.test')
  })

  it('{{baseUrl}} 缺环境值 → unresolved，主机显示原始模板', () => {
    const [t] = resolveRequestTargets([item({ url: '{{baseUrl}}/v1/orders' })], [])
    expect(t.source).toBe('unresolved')
    expect(t.targetHost).toBe('{{baseUrl}}/v1/orders')
  })

  it('主机来自其他变量（{{apiHost}}）→ env', () => {
    const [t] = resolveRequestTargets([item({ url: '{{apiHost}}/ping' })], ENVS)
    expect(t.source).toBe('env')
    expect(t.targetHost).toBe('api.local:9000')
  })

  it('变量被禁用（enabled=false）→ 不参与解析，unresolved', () => {
    const [t] = resolveRequestTargets([item({ url: '{{disabledVar}}/ping' })], ENVS)
    expect(t.source).toBe('unresolved')
  })

  it('协议后主机仍是占位符（http://{{host}}/x）→ unresolved', () => {
    const [t] = resolveRequestTargets([item({ url: 'http://{{host}}/x' })], ENVS)
    expect(t.source).toBe('unresolved')
    expect(t.targetHost).toBe('http://{{host}}/x')
  })

  it('无协议无占位符的裸路径 → unresolved（运行前复核）', () => {
    const [t] = resolveRequestTargets([item({ url: '/api/v1/orders' })], ENVS)
    expect(t.source).toBe('unresolved')
  })

  it('空 URL → unresolved 占位文本', () => {
    const [t] = resolveRequestTargets([item({ url: '  ' })], ENVS)
    expect(t.source).toBe('unresolved')
    expect(t.targetHost).toBe('（未填写 URL）')
  })

  it('方法大写化；POST/PUT/PATCH/DELETE 计为写操作', () => {
    const targets = resolveRequestTargets(
      [
        item({ url: '{{baseUrl}}/a', method: 'post' }),
        item({ url: '{{baseUrl}}/b', method: 'delete' }),
        item({ url: '{{baseUrl}}/c', method: 'get' }),
      ],
      ENVS,
    )
    expect(targets.map((t) => t.method)).toEqual(['POST', 'DELETE', 'GET'])
    expect(targets.filter((t) => t.methodIsWrite).length).toBe(2)
  })

  it('路径里的占位符不影响主机判定（避免误报未解析）', () => {
    const [t] = resolveRequestTargets([item({ url: '{{baseUrl}}/v1/{{orderId}}/detail' })], ENVS)
    expect(t.source).toBe('env')
    expect(t.targetHost).toBe('dev.api.specferry.test')
  })
})

describe('groupTargets（P0·01）', () => {
  const targets = resolveRequestTargets(
    [
      item({ id: 'a', name: '列表', url: '{{baseUrl}}/list', method: 'GET' }),
      item({ id: 'b', name: '创建', url: '{{baseUrl}}/create', method: 'POST' }),
      item({ id: 'c', name: '本机调试', url: 'http://localhost:5173/meta', method: 'GET' }),
    ],
    ENVS,
  )

  it('按 origin 分组且保持首次出现顺序', () => {
    const groups = groupTargets(targets)
    expect(groups.length).toBe(2)
    expect(groups[0].host).toBe('dev.api.specferry.test')
    expect(groups[1].host).toBe('localhost:5173')
  })

  it('组内读写计数与去重方法列表正确', () => {
    const [envGroup] = groupTargets(targets)
    expect(envGroup.total).toBe(2)
    expect(envGroup.writes).toBe(1)
    expect(envGroup.reads).toBe(1)
    expect(envGroup.methods).toEqual(['GET', 'POST'])
    expect(envGroup.items.length).toBe(2)
  })
})
