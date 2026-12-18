/**
 * P0·02 / P1·05 / P1·08 数据层纯函数：断言摘要统一口径、规则分组推断、文案映射、
 * 历史行还原与示例元数据回退。全部为模块级纯函数，不依赖 store 状态。
 */
import { describe, expect, it } from 'vitest'
import {
  assertSummaryOf,
  assertStatsOf,
  businessAssertionsOf,
  exampleMetaOf,
  execModeLabel,
  historyRowAssertInfo,
  inferRuleGroup,
  operatorLabel,
  ruleTypeLabel,
  type HistoryRow,
} from '@/stores/apis'

function assertion(partial: {
  name?: string
  pass?: boolean
  detail?: string
  source?: 'rule' | 'script' | 'pre'
  group?: 'basic' | 'business'
}) {
  return {
    name: partial.name ?? '规则',
    pass: partial.pass ?? true,
    detail: partial.detail,
    source: partial.source ?? ('rule' as const),
    group: partial.group,
  }
}

describe('文案映射（P0·02：内部值转中文显示）', () => {
  it('执行方式：sim / browser / proxy / agent', () => {
    expect(execModeLabel('sim')).toBe('模拟执行')
    expect(execModeLabel('browser')).toBe('浏览器直连')
    expect(execModeLabel('proxy')).toBe('开发代理')
    expect(execModeLabel('agent')).toBe('本地 Agent')
  })

  it('运算符与规则类型中文化', () => {
    expect(operatorLabel('eq')).toBe('等于')
    expect(ruleTypeLabel('status')).toBe('状态码')
  })
})

describe('inferRuleGroup（P1·05：旧数据分组推断）', () => {
  it('默认三项基础检查形态 → basic', () => {
    expect(inferRuleGroup({ type: 'status', op: 'eq', expected: '200' })).toBe('basic')
    expect(inferRuleGroup({ type: 'status', op: 'eq', expected: '' })).toBe('basic')
    expect(inferRuleGroup({ type: 'time', op: 'lt', expected: '500' })).toBe('basic')
    expect(inferRuleGroup({ type: 'time', op: 'lt', expected: '' })).toBe('basic')
  })

  it('业务形态 → business（含 exists 等非默认形态不误判）', () => {
    expect(inferRuleGroup({ type: 'json', expr: '$.apiVersion', op: 'eq', expected: 'v1' })).toBe('business')
    expect(inferRuleGroup({ type: 'status', op: 'eq', expected: '404' })).toBe('business')
    expect(inferRuleGroup({ type: 'body', op: 'exists', expected: '' })).toBe('business')
  })

  it('显式 group 优先于形态推断', () => {
    expect(inferRuleGroup({ group: 'business', type: 'status', op: 'eq', expected: '200' })).toBe('business')
    expect(inferRuleGroup({ group: 'basic', type: 'json', op: 'eq', expected: 'x' })).toBe('basic')
  })
})

describe('assertSummaryOf / assertStatsOf（P0·02：统一成功口径）', () => {
  it('null / 未发送 → 不伪装断言结论', () => {
    expect(assertSummaryOf(null)).toBe('未发送')
    expect(assertSummaryOf({ notSent: true })).toBe('未发送 · 未执行断言')
    expect(assertStatsOf({ notSent: true }).kind).toBe('unchecked')
  })

  it('连接失败 → 未收到响应', () => {
    expect(assertSummaryOf({ status: 0, error: '请求超时' })).toBe('未收到响应 · 请求超时')
    expect(assertStatsOf({ status: 0 }).kind).toBe('net-fail')
  })

  it('HTTP 200 未配置业务断言 → unchecked（基础检查不计入）', () => {
    const input = { status: 200, assertions: [assertion({ group: 'basic', pass: true })] }
    expect(assertSummaryOf(input)).toBe('未配置业务断言')
    expect(assertStatsOf(input)).toMatchObject({ kind: 'unchecked', pass: 0, total: 0 })
  })

  it('HTTP 200 全部通过 → 断言 N/N 通过', () => {
    const input = {
      status: 200,
      assertions: [
        assertion({ name: '版本', pass: true, group: 'business' }),
        assertion({ name: '脚本检查', pass: true, source: 'script' }),
      ],
    }
    expect(assertSummaryOf(input)).toBe('断言 2/2 通过')
    expect(assertStatsOf(input)).toMatchObject({ kind: 'pass', pass: 2, total: 2, failed: [] })
  })

  it('HTTP 200 有失败 → 断言 1 项失败，失败明细含表达式与期望', () => {
    const input = {
      status: 200,
      assertions: [
        assertion({ name: '版本', pass: false, detail: '实际 v1，期望 v2', group: 'business' }),
        assertion({ name: '列表非空', pass: true, group: 'business' }),
      ],
    }
    expect(assertSummaryOf(input)).toBe('断言 1 项失败')
    expect(assertStatsOf(input)).toMatchObject({ kind: 'assert-fail', pass: 1, total: 2 })
    expect(assertStatsOf(input).failed).toEqual(['版本 · 实际 v1，期望 v2'])
  })

  it('模拟执行 → sim 分类（有断言给出计数，无断言明确说明）', () => {
    expect(assertSummaryOf({ status: 200, sim: true, assertions: [assertion({ pass: true })] })).toBe(
      '模拟 · 断言 1/1 通过',
    )
    expect(assertSummaryOf({ status: 200, sim: true })).toBe('模拟 · 未配置业务断言')
    expect(assertStatsOf({ status: 200, sim: true }).kind).toBe('sim')
  })

  it('脚本 / 前置断言计入业务断言（不受 basic 分组影响）', () => {
    const input = {
      status: 200,
      assertions: [
        assertion({ source: 'pre', pass: true }),
        assertion({ group: 'basic', pass: false }),
      ],
    }
    expect(businessAssertionsOf(input).length).toBe(1)
    expect(assertStatsOf(input).kind).toBe('pass')
  })
})

describe('historyRowAssertInfo（P0·02：历史行还原与旧记录回退）', () => {
  it('旧记录（无第 6 位）→ legacy=true，「200 · 成功」式回退文本', () => {
    const row = [0, '10:00:00', 100, 0] as HistoryRow
    expect(historyRowAssertInfo(row)).toMatchObject({ legacy: true, kind: 'unchecked', summary: '—' })
  })

  it('旧记录带快照 → 按快照推断状态与文本', () => {
    const okRow = [0, '10:00:00', 100, 0, { ok: true, status: 200 }] as HistoryRow
    expect(historyRowAssertInfo(okRow)).toMatchObject({
      legacy: true,
      summary: '200 · 成功',
      statusCode: 200,
    })
    const failRow = [0, '10:00:00', 100, 0, { ok: false, status: 0, phase: 'request' }] as HistoryRow
    expect(historyRowAssertInfo(failRow).kind).toBe('net-fail')
  })

  it('新记录（第 6 位 meta）→ 按元数据还原，legacy=false', () => {
    const row = [0, '10:00:00', 100, 0, undefined, { statusCode: 200, kind: 'assert-fail', assertPass: 1, assertTotal: 2 }] as HistoryRow
    expect(historyRowAssertInfo(row)).toMatchObject({
      legacy: false,
      kind: 'assert-fail',
      summary: '断言 1 项失败',
      assertPass: 1,
      assertTotal: 2,
      statusCode: 200,
    })
  })
})

describe('exampleMetaOf（P1·08：示例元数据归一与旧数据回退）', () => {
  const base = {
    id: 'ex-1',
    name: '示例 1',
    status: 200,
    statusText: 'OK',
    headers: [],
    body: '{}',
    sizeBytes: 2,
    elapsed: 12,
    savedAt: '2026-12-17T10:00:00.000Z',
  }

  it('旧示例（无元数据）→ 回退 source real / capturedAt 用 savedAt', () => {
    const meta = exampleMetaOf({ ...base })
    expect(meta.source).toBe('real')
    expect(meta.capturedAt).toBe('2026-12-17T10:00:00.000Z')
    expect(meta.isDefault).toBe(false)
    expect(meta.envName).toBeUndefined()
  })

  it('模拟来源与默认标记按字段还原', () => {
    const meta = exampleMetaOf({ ...base, source: 'simulated', capturedAt: '2026-12-17T11:00:00.000Z' })
    expect(meta.source).toBe('simulated')
    expect(meta.capturedAt).toBe('2026-12-17T11:00:00.000Z')
  })

  it('defaultId 提供时以 ID 匹配判定默认（权威值在 ApiItem.defaultExampleId）', () => {
    expect(exampleMetaOf({ ...base }, 'ex-1').isDefault).toBe(true)
    expect(exampleMetaOf({ ...base }, 'ex-2').isDefault).toBe(false)
  })
})
