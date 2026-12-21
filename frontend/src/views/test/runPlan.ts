import type { Binding } from '@/utils/flow'
import {
  rowDigestOf,
  runRowIdentity,
  type DataRow,
  type RunReport,
  type RunRow,
} from '@/utils/runContext'
import { groupTargets, type RequestTarget } from '@/utils/request-targets'

export interface PlanStep {
  bindings?: Binding[]
  key: string
  stepNo: number
  stepIndex: number
  idx: number
  apiId: string
  name: string
  method: string
  label: string
  wireMethod: string
  /** 套件成员名（P1·19；仅套件计划的步骤携带，用于结果分组展示） */
  groupLabel?: string
}

export interface RunUnit {
  iteration: number
  drIndex: number
  dataRowId?: string
  sharedRun: Record<string, string>
  dataDigest?: string
  steps: PlanStep[]
  origins: Map<string, string>
}

export interface Retry {
  parent?: RunReport
  rowIds?: Set<string>
  failed?: RunRow[]
}

export function targetOrigin(url: string, protocol?: string) {
  try {
    if (protocol && ['TCP', 'DUBBO', 'GRPC'].includes(protocol)) {
      const address = url.trim().replace(/^[a-z]+:\/\//i, '').replace(/\/+$/, '')
      if (!/^(?:\[[a-f\d:]+\]|[a-z\d.-]+):\d+$/i.test(address)) return ''
      return protocol.toLowerCase() + '://' + address
    }
    const u = new URL(url)
    if (!u.host || /[{}]/.test(u.host) || u.origin === 'null') return ''
    return u.origin
  } catch {
    return ''
  }
}

export function wireMethod(method: string, transport?: string) {
  if (method === 'SSE') return transport?.toUpperCase() === 'POST' ? 'POST' : 'GET'
  if (method === 'WS') return 'GET'
  if (['MCP', 'A2A', 'SIO', 'TCP', 'DUBBO', 'GRPC'].includes(method)) return 'POST'
  return method
}

export function writes(step: PlanStep) {
  return ['POST', 'PUT', 'PATCH', 'DELETE'].includes(step.wireMethod)
}

export function identityOf(iteration: number, dataRowId: string | undefined, step: PlanStep) {
  return runRowIdentity({
    iteration,
    dataRowId,
    stepId: step.key,
    apiId: step.apiId,
    stepIndex: step.stepIndex,
  })
}

// A retry is a subset of the old scope. Never map a missing ID to a new row or step at that index.
export function planUnits(
  steps: PlanStep[],
  data: DataRow[],
  selection: Set<number>,
  iterations: number,
  resolve: (step: PlanStep, vars: Record<string, string>) => { url: string; fixed: boolean },
  retry?: Retry,
) {
  const targets: RequestTarget[] = []
  const units: RunUnit[] = []
  const failed = retry?.failed && new Set(retry.failed.map(runRowIdentity))
  const selectedIds = new Set<string>()
  const indices = data.length
    ? data
        .map((_, i) => i)
        .filter((i) => {
          if (failed) return true
          return retry?.rowIds ? retry.rowIds.has(data[i]!.id) : selection.has(i)
        })
    : [0]
  for (let iteration = 0; iteration < iterations; iteration++) {
    for (const drIndex of indices) {
      const row = data[drIndex]
      const scoped = failed
        ? steps.filter((s) => failed.has(identityOf(iteration, row?.id, s)))
        : steps
      if (!scoped.length) continue
      if (row) selectedIds.add(row.id)
      const sharedRun = { ...row?.values }
      const origins = new Map<string, string>()
      for (const step of scoped) {
        const { url, fixed } = resolve(step, sharedRun)
        const origin = targetOrigin(url, step.method)
        origins.set(step.key, origin)
        targets.push({
          id: step.key,
          name: step.label || step.name,
          method: step.wireMethod,
          methodIsWrite: writes(step),
          source: !origin ? 'unresolved' : fixed ? 'fixed' : 'env',
          targetHost: origin ? new URL(origin).host : '待解析',
          targetOrigin: origin || '待解析',
        })
      }
      units.push({
        iteration,
        drIndex,
        dataRowId: row?.id,
        sharedRun,
        dataDigest: row ? rowDigestOf(row.id, row.values) : undefined,
        steps: scoped,
        origins,
      })
    }
  }
  if (retry?.rowIds && selectedIds.size !== retry.rowIds.size) return
  if (
    failed &&
    (targets.length !== failed.size ||
      retry?.failed?.some((r) => !r.stepId || (r.dataRow !== undefined && !r.dataRowId)))
  )
    return
  if (!targets.length) return
  return { units, rowIds: [...selectedIds], groups: groupTargets(targets), total: targets.length }
}
