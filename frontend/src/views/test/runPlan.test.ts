import { expect, it } from 'vitest'
import { planUnits, targetOrigin, wireMethod, writes, type PlanStep } from './runPlan'
import type { RunRow } from '@/utils/runContext'

const step: PlanStep = {
  key: 's1',
  apiId: 'echo',
  method: 'GET',
  wireMethod: 'GET',
  name: '查询',
  label: '',
  stepNo: 1,
  stepIndex: 0,
  idx: 0,
}
const second = { ...step, key: 's2', stepNo: 2, stepIndex: 1 }
const data = ['one', 'two', 'three'].map((id) => ({ id, values: { id } }))
const resolve = () => ({ url: 'http://127.0.0.1:31337/read', fixed: true })

it('重排后按步骤、接口、数据行和轮次恢复唯一失败项，不能误跑同一接口的另一处引用', () => {
  const failed = [
    { iteration: 1, stepIndex: 0, stepId: 's2', apiId: 'echo', dataRow: 0, dataRowId: 'two' },
  ] as RunRow[]
  const plan = planUnits([step, second], data, new Set(), 2, resolve, { failed })!
  expect(plan.total).toBe(1)
  expect(plan.units[0]).toMatchObject({
    iteration: 1,
    drIndex: 1,
    steps: [second],
    sharedRun: { id: 'two' },
  })
  expect(planUnits([step], data, new Set(), 2, resolve, { failed })).toBeUndefined()
  expect(planUnits([second], data.slice(2), new Set(), 2, resolve, { failed })).toBeUndefined()
  expect(
    planUnits([second], data, new Set(), 2, resolve, {
      failed: [{ ...failed[0]!, stepId: undefined }],
    }),
  ).toBeUndefined()
  expect(
    planUnits([step], data, new Set(), 2, resolve, { rowIds: new Set(['two', 'absent']) }),
  ).toBeUndefined()
})

it('无文件为单组，零选为零，独立变量和目标分组使用同一范围', () => {
  expect(planUnits([step], [], new Set(), 1, resolve)?.total).toBe(1)
  expect(planUnits([step], data, new Set(), 1, resolve)).toBeUndefined()
  const result = planUnits([step], data, new Set([1]), 2, resolve)!
  result.units[0]!.sharedRun.id = 'changed'
  expect(result.units[1]!.sharedRun.id).toBe('two')
  expect(data[1]!.values.id).toBe('two')
  expect(result.groups).toMatchObject([{ host: '127.0.0.1:31337', total: 2, writes: 0 }])
})

it('展示目标不携带路径、用户信息或查询，未知主机不允许猜测', () => {
  expect(targetOrigin('http://guest:example@127.0.0.1:31337/path?q=example')).toBe(
    'http://127.0.0.1:31337',
  )
  expect(targetOrigin('http://{{host}}/')).toBe('')
  expect(targetOrigin('/path')).toBe('')
  expect(writes({ ...step, method: 'SSE', wireMethod: wireMethod('SSE', 'post') })).toBe(true)
  expect(wireMethod('SSE')).toBe('GET')
})
