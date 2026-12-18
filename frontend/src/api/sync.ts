/**
 * Git 双向同步协议客户端（对齐后端 SyncController 真实契约）。
 *
 * 路由（相对 /api 基址）：
 * - POST   /v1/sync/bindings                    建立绑定（幂等）
 * - GET    /v1/sync/bindings?projectId=&lineId= 查询绑定
 * - DELETE /v1/sync/bindings/{bindingId}        禁用绑定
 * - POST   /v1/sync/plan                        生成冻结水位的差量计划
 * - POST   /v1/sync/apply                       应用合并结果（同一 runId 幂等）
 * - POST   /v1/sync/ack                         确认本地已生效并推进基线
 * - GET    /v1/sync/runs/{runId}                查询 run 状态（崩溃恢复）
 * - POST   /v1/sync/runs/{runId}/abandon        放弃待确认 run
 */
import { http, isApiError, type ApiError } from '@/api/http'

export interface SyncBinding {
  projectId: string
  lineId: string
  ref: string
  subdir: string
  baseRev: number
  baseHead: string | null
  baseRoot: string
  generation: number
  bindingId: string | null
  disabled: boolean
}

export interface SyncBindingRequest {
  projectId: string
  lineId: string
  ref: string
  subdir?: string
}

export interface SyncPlanChange {
  objectId: string
  kind: string
  parentId: string | null
  orderKey: string | null
  deleted: boolean
  digest: string
  payload: Record<string, unknown> | null
}

export interface SyncPlan {
  bindingId: string
  planToken: string
  baseRev: number
  baseRoot: string
  remoteRev: number
  remoteRoot: string
  generation: number
  changes: SyncPlanChange[]
}

export interface SyncChangeItem {
  op: 'upsert' | 'delete'
  object?: Record<string, unknown>
  id?: string
  ifDigest?: string
}

export interface SyncConflictItem {
  objectId: string
  pointer: string
  baseDigest?: string
  localDigest?: string
  remoteDigest?: string
  resolution: 'kept_local' | 'kept_remote' | 'manual'
  resolver?: string
}

export interface SyncApplyRequest {
  bindingId: string
  projectId: string
  lineId: string
  runId: string
  baseRev: number
  expectedRev: number
  planToken: string
  generation: number
  localHead: string
  resultRoot: string
  changes: SyncChangeItem[]
  conflicts?: SyncConflictItem[]
}

export interface ChangeResponse {
  bindingId: string
  rev: number
  rootHash: string
  replay: boolean
  currentRev?: number
  currentRootHash?: string
}

export interface SyncAckRequest {
  bindingId: string
  projectId: string
  lineId: string
  runId: string
  resultHead: string
  rev: number
  rootHash: string
}

export type SyncRunState = 'PLANNED' | 'DB_APPLIED' | 'ACKED' | 'FAILED' | 'ABANDONED' | string

export interface SyncRun {
  bindingId: string
  runId: string
  state: SyncRunState
  expectedRev: number
  localHead: string
  resultRev: number | null
  resultRoot: string | null
  resultHead: string | null
  error: string | null
  message: string | null
}

const enc = encodeURIComponent

export const syncApi = {
  listBindings(projectId: string, lineId?: string, signal?: AbortSignal) {
    const query = `projectId=${enc(projectId)}${lineId ? `&lineId=${enc(lineId)}` : ''}`
    return http.get<SyncBinding[]>(`/v1/sync/bindings?${query}`, { signal, timeoutMs: 10000 })
  },

  createBinding(body: SyncBindingRequest, signal?: AbortSignal) {
    return http.post<SyncBinding>('/v1/sync/bindings', body, { signal, timeoutMs: 10000 })
  },

  disableBinding(bindingId: string, signal?: AbortSignal) {
    return http.delete<SyncBinding>(`/v1/sync/bindings/${enc(bindingId)}`, {
      signal,
      timeoutMs: 10000,
    })
  },

  plan(projectId: string, lineId: string, bindingId: string, signal?: AbortSignal) {
    return http.post<SyncPlan>(
      '/v1/sync/plan',
      { projectId, lineId, bindingId },
      { signal, timeoutMs: 30000 },
    )
  },

  apply(body: SyncApplyRequest, signal?: AbortSignal) {
    return http.post<ChangeResponse>('/v1/sync/apply', body, { signal, timeoutMs: 30000 })
  },

  ack(body: SyncAckRequest, signal?: AbortSignal) {
    return http.post<SyncBinding>('/v1/sync/ack', body, { signal, timeoutMs: 15000 })
  },

  run(runId: string, signal?: AbortSignal) {
    return http.get<SyncRun>(`/v1/sync/runs/${enc(runId)}`, { signal, timeoutMs: 10000 })
  },

  abandonRun(runId: string, signal?: AbortSignal) {
    return http.post<SyncRun>(`/v1/sync/runs/${enc(runId)}/abandon`, undefined, {
      signal,
      timeoutMs: 10000,
    })
  },
}

/** 服务端 409 BASE_EXPIRED：绑定代次/基线/计划令牌失配或绑定被禁用，需要重新 plan。 */
export function isBaseExpiredError(err: unknown): boolean {
  if (!isApiError(err)) return false
  return err.code === 'BASE_EXPIRED' || (err.status === 409 && err.code === 'BASE_EXPIRED')
}

export function isConflictError(err: unknown): err is ApiError {
  return isApiError(err) && err.status === 409 && err.code !== 'BASE_EXPIRED'
}
