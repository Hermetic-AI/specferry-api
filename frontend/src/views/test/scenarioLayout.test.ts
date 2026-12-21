import { describe, expect, it } from 'vitest'
import type { ScenarioStep } from '@/stores/scenarios'
import { connections, layoutSteps, positionOf } from './scenarioLayout'
function step(id: string, condition?: string): ScenarioStep {
  return {
    id,
    apiId: id,
    script: id,
    bindings: condition
      ? [{ source: 'check', path: '$.status', target: 'equals', key: condition }]
      : [],
  }
}
describe('场景布局', () => {
  it('同一判断的互斥步骤显示为分支，保留执行顺序和真实条件值', () => {
    const steps = [step('check'), step('book', 'APPROVED'), step('notify', 'DENIED'), step('end')]
    const nodes = layoutSteps(steps, new Map(), {})
    expect(nodes.map((n) => n.id)).toEqual(steps.map((s) => s.id))
    expect(nodes.map((n) => n.lane)).toEqual([0, -1, 1, 0])
    expect(nodes[1]!.y).toBe(nodes[2]!.y)
    const edges = connections(nodes, 'book', 0, 640)
    expect(edges.filter((e) => e.branch).map((e) => e.label)).toEqual(['APPROVED', 'DENIED'])
    expect(edges).toHaveLength(6)
  })
  it('同时满足的条件或相互依赖的步骤不能分支', () => {
    const steps = [step('check'), step('a', 'ok'), step('b', 'ok')]
    expect(layoutSteps(steps, new Map(), {}).every((n) => n.lane === 0)).toBe(true)
    steps[2]!.bindings![0]!.key = 'fail'
    steps[2]!.bindings!.push({ source: 'a', path: '$.id', target: 'path', key: 'id' })
    expect(layoutSteps(steps, new Map(), {}).every((n) => n.lane === 0)).toBe(true)
  })
  it('原画布坐标可往返，映射显示原始字段名', () => {
    const saved = { x: 120, y: 88 }
    const steps = [{ ...step('check'), position: saved }, step('find')]
    steps[1]!.bindings = [{ source: 'check', path: '$.data.user.id', target: 'query', key: 'id' }]
    const nodes = layoutSteps(steps, new Map(), {})
    expect(positionOf(nodes[0]!, nodes[0]!.w)).toEqual(saved)
    expect(connections(nodes, 'check', 0, 350)[1]).toMatchObject({ label: 'id', hot: true })
  })
})
