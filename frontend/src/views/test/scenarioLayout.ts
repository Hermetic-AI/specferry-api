import type { RunOutcome } from '@/utils/runContext'
import type { ScenarioStep } from '@/stores/scenarios'
import { isCondition, type Binding } from '@/utils/flow'
export interface StepFeedback {
  outcome: RunOutcome | 'running'
  label: string
  assertions?: number
}
export interface Point {
  x: number
  y: number
}
export interface Endpoint {
  id: string
  name: string
  method: string
  path: string
  group: string
  assertions?: number
}
export interface FlowNode extends Point {
  id: string
  name: string
  method: string
  path: string
  w: number
  lane: number
  rules: Binding[]
  icon: string
  tint: string
  result: string
  assertions: number
  disabled: boolean
  state: string
}
export const nodeH = 84
// 保留原画布的左上角坐标，绘制时改用节点横向中点。
export const center = 233
export const positionOf = (n: Point, w: number) => ({ x: n.x - w / 2 + center, y: n.y })
function styleOf(ep?: Endpoint) {
  const text = ep?.path ?? ''
  if (/employees?\b|users?\b|\/me\b/i.test(text)) return ['user', 'mint'] as const
  if (/notification|message/.test(text)) return ['bell', 'sunset'] as const
  if (/flight/.test(text)) return ['air', ''] as const
  if (ep?.method === 'GET') return ['lookup', 'violet'] as const
  return ['step', ep?.method === 'DELETE' ? 'sunset' : ''] as const
}
// 仅将同一上游字段的互斥条件并排，运行器仍按场景顺序判定。
function exclusive(a: ScenarioStep, b: ScenarioStep, source: string) {
  if (a.enabled === false || b.enabled === false || b.bindings?.some((r) => r.source === a.id))
    return false
  const left = a.bindings?.find(isCondition),
    right = b.bindings?.find(isCondition)
  if (
    !left ||
    !right ||
    left.source !== source ||
    right.source !== source ||
    left.path !== right.path
  )
    return false
  return left.target === right.target
    ? left.target === 'equals' && left.key !== right.key
    : left.key === right.key
}
export function layoutSteps(
  steps: ScenarioStep[],
  endpoints: Map<string, Endpoint>,
  feedback: Record<string, StepFeedback>,
  horizontal = false,
) {
  const nodes: FlowNode[] = []
  let y = 67
  function append(step: ScenarioStep, lane: number) {
    const ep = endpoints.get(step.apiId)
    const [icon, tint] = styleOf(ep)
    const w = lane ? 250 : 286
    const result = feedback[step.id]
    const point =
      step.position && Math.abs(step.position.x) < 1e7 && Math.abs(step.position.y) < 1e7
        ? { x: step.position.x + w / 2 - center, y: step.position.y }
        : horizontal
          ? { x: 215 + (y - 67) * 2.55, y: lane * 74 }
          : { x: 145 * lane, y }
    // Resolve old overlapping positions and reserve room for inserted steps.
    const inLane = nodes.filter((n) =>
      horizontal
        ? Math.abs(n.y - point.y) < nodeH + 8
        : Math.abs(n.x - point.x) < (n.w + w) / 2 + 8,
    )
    if (
      inLane.some((n) =>
        horizontal
          ? Math.abs(n.x - point.x) < (n.w + w) / 2 + 8
          : Math.abs(n.y - point.y) < nodeH + 8,
      )
    ) {
      for (const hit of inLane.sort((a, b) => (horizontal ? a.x - b.x : a.y - b.y))) {
        if (horizontal) {
          if (Math.abs(hit.x - point.x) < (w + hit.w) / 2 + 8)
            point.x = hit.x + (w + hit.w) / 2 + 66
        } else if (Math.abs(hit.y - point.y) < nodeH + 8) point.y = hit.y + 139
      }
    }
    nodes.push({
      id: step.id,
      name: step.script?.trim() || ep?.name || '接口已删除',
      icon,
      tint,
      lane,
      w,
      path: ep?.path ?? '请重新选择接口',
      method: ep?.method ?? '失效',
      rules: step.bindings ?? [],
      disabled: step.enabled === false,
      result: result?.label ?? '',
      state: result?.outcome ?? '',
      ...point,
      assertions: result?.assertions ?? ep?.assertions ?? 0,
    })
  }
  for (let i = 0; i < steps.length; i++) {
    const a = steps[i]!,
      b = steps[i + 1]
    if (b && i > 0 && exclusive(a, b, steps[i - 1]!.id)) {
      y += 19
      append(a, -1)
      append(b, 1)
      i++
    } else append(a, 0)
    y += 139
  }
  return nodes
}
interface Terminal extends Point {
  cap: true
  id?: undefined
  state?: undefined
  rules?: undefined
  lane?: undefined
}
type Anchor = Terminal | (FlowNode & { cap?: false })
export function wirePath(a: Anchor, b: Anchor) {
  const x = a.x,
    x2 = b.x,
    y = a.y + nodeH + (a.cap ? 0 : 4),
    y2 = b.y - (b.cap ? 2 : 7),
    mid = (y + y2) / 2
  const dx = Math.sign(x2 - x),
    r = Math.max(0, Math.min(13, Math.abs(x2 - x) / 2, (y2 - y) / 3))
  let d = 'M ' + x + ' ' + y
  if (x === x2 && y2 > y) d += ' V ' + y2
  else if (y2 - y > 30)
    d +=
      ' V ' +
      (mid - r) +
      ' Q ' +
      x +
      ' ' +
      mid +
      ' ' +
      (x + dx * r) +
      ' ' +
      mid +
      ' H ' +
      (x2 - dx * r) +
      ' Q ' +
      x2 +
      ' ' +
      mid +
      ' ' +
      x2 +
      ' ' +
      (mid + r) +
      ' V ' +
      y2
  else d += ' C ' + x + ' ' + (y + 68) + ' ' + x2 + ' ' + (y2 - 68) + ' ' + x2 + ' ' + y2

  return { d, mid, y2 }
}
export function connections(
  list: FlowNode[],
  picked: string,
  capY: number,
  endY: number,
  horizontal = false,
) {
  function connect(a: Anchor, b: Anchor) {
    const { d, mid, y2 } = wirePath(a, b)
    const left = a.x + (a.cap ? 0 : a.w / 2 + 4),
      right = b.x - (b.cap ? 0 : b.w / 2 + 7)
    const ay = a.y + nodeH / 2,
      by = b.y + nodeH / 2,
      mx = (left + right) / 2
    const bend = Math.max(52, (right - left) / 2)
    const condition = b.rules?.find((r) => isCondition(r) && r.source === a.id)
    const binding = b.rules?.find((r) => !isCondition(r) && r.source === a.id)
    const label = condition
      ? (condition.target === 'different' ? '≠ ' : '') + condition.key
      : (binding?.key ?? '')
    return {
      d: horizontal
        ? ['M', left, ay, 'C', left + bend, ay, right - bend, by, right, by].join(' ')
        : d,
      before: b.id,
      plus: horizontal ? { x: mx, y: (ay + by) / 2 } : { x: (a.x + b.x) / 2, y: mid },
      hot: a.id === picked || b.id === picked,
      pass: b.state === 'passed',
      live: b.state === 'running',
      label,
      branch: !!condition,
      fail: condition?.target === 'different' || b.lane === 1,
      x: horizontal ? mx : condition ? (a.x + b.x) / 2 : b.x + 12,
      y: horizontal
        ? (ay + by) / 2 - 62
        : !condition && Math.abs(b.x - a.x) > 15
          ? (mid + y2) / 2
          : mid,
    }
  }
  let previous: Anchor[] = [
    horizontal ? { x: capY + 82, y: 0, cap: true } : { x: 0, y: capY + 32 - nodeH, cap: true },
  ]
  const result: ReturnType<typeof connect>[] = []
  for (let i = 0; i < list.length; i++) {
    const group = [list[i]!]
    if (list[i]!.lane === -1 && list[i + 1]?.lane === 1) group.push(list[++i]!)
    for (const item of group) for (const source of previous) result.push(connect(source, item))
    previous = group
  }
  for (const n of previous)
    result.push(
      connect(n, horizontal ? { cap: true, x: endY, y: 0 } : { cap: true, x: 0, y: endY }),
    )
  return result
}

export function insertionIndex(nodes: FlowNode[], point: Point, horizontal: boolean) {
  if (!nodes.length) return 0
  const distance = (n: FlowNode) =>
    Math.hypot((n.x - point.x) / n.w, (n.y + nodeH / 2 - point.y) / nodeH)
  const closest = nodes.reduce((a, b) => (distance(a) <= distance(b) ? a : b))
  return (
    nodes.indexOf(closest) +
    Number(horizontal ? point.x > closest.x : point.y > closest.y + nodeH / 2)
  )
}
export function displayName(name: string, path: string, method: string) {
  if (name && name !== path && name !== method + ' ' + path && !/^https?:\/\//i.test(name))
    return name
  const resource =
    path
      .split('/')
      .filter((p) => p && !/^[:{]/.test(p))
      .at(-1) ?? path
  const actions: Record<string, string> = {
    login: '登录',
    logout: '退出登录',
    bootstrap: '初始化',
    me: '当前用户',
    audits: '审计日志',
  }
  const verbs: Record<string, string> = {
    GET: '查询',
    POST: '提交',
    DELETE: '删除',
    PUT: '更新',
    PATCH: '修改',
  }
  return (
    actions[resource] ?? [verbs[method], resource.replace(/[-_]/g, ' ')].filter(Boolean).join(' ')
  )
}
