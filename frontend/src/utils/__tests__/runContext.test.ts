import { describe, expect, it } from 'vitest'
import type { ApiItem } from '@/mocks/apis'
import {
  classifyOutcome,
  compileMockRoutes,
  conditionKeyOf,
  findMergeTarget,
  isSensitiveColumn,
  maskDataRowValues,
  newDataRowId,
  nextAttemptFor,
  planDigestOf,
  runRowIdentity,
  sameRunConditions,
  sensitiveValuesOfRow,
  summarizeRows,
  dataDigestOf,
  type RunConditions,
  type RunOutcome,
  type RunReport,
} from '@/utils/runContext'

function api(partial: Partial<ApiItem> & { id: string; name: string; m: string; url: string }): ApiItem {
  return {
    g: 0,
    examples: [],
    headers: [],
    params: [],
    body: '',
    ...partial,
  } as unknown as ApiItem
}

function cond(over: Partial<RunConditions> = {}): RunConditions {
  return {
    apiVersions: { a: 'saved:1' },
    interfaceVersion: 'iv-1',
    planDigest: 'plan-1',
    dataDigest: 'data-1',
    dataRowCount: 2,
    envId: 'env-dev',
    envName: '开发环境',
    mode: 'browser',
    modeLabel: '浏览器直连',
    executor: 'browser',
    iterations: 1,
    ...over,
  }
}

describe('runContext 结果分类与计数', () => {
  it('模拟执行通过记为 simulated，不记为真实 passed', () => {
    const out = classifyOutcome({
      mode: 'sim',
      ok: true,
      status: 200,
      notSent: false,
      preFailed: false,
      skipped: false,
      assertions: [{ pass: true }],
    })
    expect(out).toBe('simulated')
    expect(out).not.toBe('passed')
  })

  it('真实执行通过 / 断言失败 / 未发送 / 取消 / 跳过分别归类', () => {
    const base = {
      mode: 'browser' as const,
      ok: true,
      status: 200,
      notSent: false,
      preFailed: false,
      skipped: false,
      assertions: [{ pass: true }],
    }
    expect(classifyOutcome(base)).toBe('passed')
    expect(classifyOutcome({ ...base, assertions: [{ pass: false }] })).toBe('failed')
    expect(classifyOutcome({ ...base, notSent: true })).toBe('error')
    expect(classifyOutcome({ ...base, cancelled: true })).toBe('cancelled')
    expect(classifyOutcome({ ...base, skipped: true })).toBe('skipped')
    expect(classifyOutcome({ ...base, mode: 'sim', assertions: [{ pass: false }] })).toBe('failed')
  })

  it('cancelled / skipped / notRun 分开统计，simulated 不计入 passed', () => {
    const rows: Array<{ outcome: RunOutcome }> = [
      { outcome: 'passed' },
      { outcome: 'simulated' },
      { outcome: 'failed' },
      { outcome: 'error' },
      { outcome: 'skipped' },
      { outcome: 'cancelled' },
      { outcome: 'notRun' },
    ]
    const c = summarizeRows(rows)
    expect(c.total).toBe(7)
    expect(c.executed).toBe(4)
    expect(c.passed).toBe(1)
    expect(c.simulated).toBe(1)
    expect(c.failed).toBe(1)
    expect(c.errors).toBe(1)
    expect(c.skipped).toBe(1)
    expect(c.cancelled).toBe(1)
    expect(c.notRun).toBe(1)
  })
})

describe('W06 运行条件与报告合并', () => {
  it('相同条件（忽略名称 / 场景名）可合并；任一执行条件变更则不可合并', () => {
    const a = cond()
    const b = cond({ envName: '重命名后的开发环境', scenarioName: '另一场景名', modeLabel: '别名' })
    expect(sameRunConditions(a, b)).toBe(true)
    expect(conditionKeyOf(a)).toBe(conditionKeyOf(b))

    expect(sameRunConditions(a, cond({ mode: 'sim', executor: 'sim' }))).toBe(false)
    expect(sameRunConditions(a, cond({ envId: 'env-prod' }))).toBe(false)
    expect(sameRunConditions(a, cond({ dataDigest: 'data-2' }))).toBe(false)
    expect(sameRunConditions(a, cond({ planDigest: 'plan-2' }))).toBe(false)
    expect(sameRunConditions(a, cond({ iterations: 2 }))).toBe(false)
    expect(sameRunConditions(a, cond({ apiVersions: { a: 'modified:2' } }))).toBe(false)
  })

  it('同条件定向重跑合并最近同条件报告；条件不同返回 -1 并关联上次运行', () => {
    const keyA = conditionKeyOf(cond())
    const keyB = conditionKeyOf(cond({ mode: 'sim', executor: 'sim' }))
    const reports: Array<Pick<RunReport, 'id' | 'runId' | 'conditionKey'>> = [
      { id: 'rpt-1', runId: 'run-1', conditionKey: keyA },
      { id: 'rpt-2', runId: 'run-2', conditionKey: keyB },
      { id: 'rpt-3', runId: 'run-3', conditionKey: keyA },
    ]
    expect(findMergeTarget(reports, keyA).index).toBe(2)
    const fresh = findMergeTarget(reports, 'other-key')
    expect(fresh.index).toBe(-1)
    expect(fresh.linkedRunId).toBe('run-3')
    expect(fresh.linkedReportId).toBe('rpt-3')
  })

  it('报告行身份包含迭代 / 数据行 / 步骤 / 接口，重跑递增 attempt', () => {
    const target = { apiId: 'api-1', iteration: 0, dataRowId: 'dr-1', stepIndex: 0 }
    const otherRow = { ...target, dataRowId: 'dr-2', attempt: 1 }
    const row = { ...target, attempt: 2 }
    expect(runRowIdentity(target)).not.toBe(runRowIdentity(otherRow))
    expect(nextAttemptFor([otherRow], target)).toBe(1)
    expect(nextAttemptFor([row, otherRow], target)).toBe(3)
  })

  it('计划摘要随步骤顺序 / 迭代变化', () => {
    const s1 = [
      { apiId: 'a', method: 'GET', stepNo: 1 },
      { apiId: 'b', method: 'POST', stepNo: 2 },
    ]
    const s2 = [
      { apiId: 'b', method: 'POST', stepNo: 1 },
      { apiId: 'a', method: 'GET', stepNo: 2 },
    ]
    expect(planDigestOf(s1, 1)).not.toBe(planDigestOf(s2, 1))
    expect(planDigestOf(s1, 1)).not.toBe(planDigestOf(s1, 2))
    expect(planDigestOf(s1, 1)).toBe(planDigestOf(s1, 1))
  })
})

describe('F20 数据行：稳定 ID / 摘要 / 敏感值', () => {
  it('数据行 ID 唯一且可用新行；摘要随值与行变化', () => {
    const id1 = newDataRowId()
    const id2 = newDataRowId()
    expect(id1).not.toBe(id2)
    const headers = ['id', 'name']
    const rows = [
      { id: 'dr-1', values: { id: '1', name: 'alice' } },
      { id: 'dr-2', values: { id: '2', name: 'bob' } },
    ]
    const d1 = dataDigestOf(headers, rows)
    expect(dataDigestOf(headers, rows)).toBe(d1)
    const edited = [{ ...rows[0]!, values: { id: '1', name: 'alice2' } }, rows[1]!]
    expect(dataDigestOf(headers, edited)).not.toBe(d1)
    // 编辑单元格不改稳定 dataRowId
    expect(edited[0]!.id).toBe('dr-1')
  })

  it('敏感列识别与掩码（敏感值不进入报告展示）', () => {
    expect(isSensitiveColumn('token')).toBe(true)
    expect(isSensitiveColumn('password')).toBe(true)
    expect(isSensitiveColumn('X-Api-Key')).toBe(true)
    expect(isSensitiveColumn('username')).toBe(false)
    const headers = ['username', 'token']
    const values = { username: 'alice', token: 'super-secret' }
    expect(sensitiveValuesOfRow(headers, values)).toEqual(['super-secret'])
    expect(maskDataRowValues(headers, values)).toEqual({ username: 'alice', token: '********' })
  })
})

describe('D07 Mock / Webhook 统一路由表', () => {
  const items = [
    api({
      id: 'api-users',
      name: '用户列表',
      m: 'GET',
      url: '{{baseUrl}}/users',
      examples: [
        { id: 'ex-first', name: '第一个', status: 201, body: '{"first":1}', headers: [] },
        { id: 'ex-default', name: '默认', status: 200, body: '{"default":1}', headers: [] },
        { id: 'ex-last', name: '最后一个', status: 202, body: '{"last":1}', headers: [] },
      ],
      defaultExampleId: 'ex-default',
    }),
    api({
      id: 'api-create',
      name: '创建用户',
      m: 'POST',
      url: '/users',
      examples: [
        { id: 'ex-a', name: 'A', status: 201, body: '{"a":1}', headers: [] },
        { id: 'ex-b', name: 'B', status: 202, body: '{"b":1}', headers: [] },
      ],
    }),
    api({
      id: 'api-dup',
      name: '重复用户列表',
      m: 'GET',
      url: '{{baseUrl}}/users?x=1',
      examples: [{ id: 'ex-d', name: 'D', status: 200, body: '{}', headers: [] }],
    }),
    api({
      id: 'api-hook',
      name: '支付回调',
      m: 'WEBHOOK',
      url: '{{baseUrl}}/hooks/pay',
    }),
    api({
      id: 'api-hook2',
      name: '同路径回调',
      m: 'WEBHOOK',
      url: '/hooks/pay',
    }),
  ]

  it('默认示例优先 defaultExampleId，其次第一个可用示例并明确标记来源', () => {
    const table = compileMockRoutes(items, 4100)
    expect(table.port).toBe(4100)
    const usersRoute = table.routes.find((r) => r.id === 'http-api-users')
    expect(usersRoute).toBeTruthy()
    expect(usersRoute!.body).toBe('{"default":1}')
    expect(usersRoute!.status).toBe(200)
    expect(usersRoute!.source).toBe('defaultExample')
    expect(usersRoute!.exampleName).toBe('默认')

    const createRoute = table.routes.find((r) => r.id === 'http-api-create')
    expect(createRoute!.body).toBe('{"a":1}')
    expect(createRoute!.source).toBe('example')
    expect(createRoute!.exampleName).toBe('A')
  })

  it('稳定接口 ID 路由；HTTP 在前 Webhook 在后；完全重复跳过并记录冲突', () => {
    const table = compileMockRoutes(items, 4010)
    // POST /users 与 GET /users 方法不同不冲突；重复 GET /users 与重复 Webhook 被跳过
    expect(table.routes.map((r) => r.id)).toEqual([
      'http-api-users',
      'http-api-create',
      'webhook-api-hook',
    ])
    expect(table.order.map((o) => o.order)).toEqual([1, 2, 3])
    expect(table.order.map((o) => o.kind)).toEqual(['http', 'http', 'webhook'])
    const dup = table.conflicts.find((c) => c.kind === 'duplicate')
    expect(dup?.id).toBe('http-api-dup')
    expect(dup?.shadowedBy?.id).toBe('http-api-users')
    const hookDup = table.conflicts.find((c) => c.kind === 'duplicate' && c.id === 'webhook-api-hook2')
    expect(hookDup?.shadowedBy?.id).toBe('webhook-api-hook')
  })

  it('路径重叠保留路由但标记遮蔽冲突（HTTP 与 Webhook 同路径时按顺序命中）', () => {
    const overlapItems = [
      api({ id: 'h1', name: 'Webhook', m: 'WEBHOOK', url: '/hooks/pay' }),
      api({
        id: 'g1',
        name: 'GET 回调',
        m: 'GET',
        url: '/hooks/pay',
        examples: [{ id: 'e', name: 'E', status: 200, body: '{}', headers: [] }],
      }),
      api({
        id: 'g2',
        name: '动态用户',
        m: 'GET',
        url: '/users/:id',
        examples: [{ id: 'e2', name: 'E2', status: 200, body: '{}', headers: [] }],
      }),
      api({
        id: 'g3',
        name: '固定 me',
        m: 'GET',
        url: '/users/me',
        examples: [{ id: 'e3', name: 'E3', status: 200, body: '{}', headers: [] }],
      }),
    ]
    const table = compileMockRoutes(overlapItems)
    expect(table.port).toBe(4010)
    // 即使 Webhook 在集合中靠前，也排在 HTTP 之后
    expect(table.routes.map((r) => r.id)).toEqual([
      'http-g1',
      'http-g2',
      'http-g3',
      'webhook-h1',
    ])
    const webhookOverlap = table.conflicts.find((c) => c.id === 'webhook-h1')
    expect(webhookOverlap?.kind).toBe('overlap')
    expect(webhookOverlap?.shadowedBy?.id).toBe('http-g1')
    const dynamicOverlap = table.conflicts.find((c) => c.id === 'http-g3')
    expect(dynamicOverlap?.kind).toBe('overlap')
    expect(dynamicOverlap?.shadowedBy?.id).toBe('http-g2')
  })
})

it('同名环境换配置后定向重跑仅关联旧报告', () => {
  const prior = { id:'reportA', runId:'runA', conditionKey:conditionKeyOf(cond({configVersion:'A'})) }
  expect(findMergeTarget([prior],conditionKeyOf(cond({configVersion:'B'})))).toEqual({
    index:-1, linkedRunId:'runA', linkedReportId:'reportA',
  })
  expect(findMergeTarget([prior],prior.conditionKey).index).toBe(0)
})
