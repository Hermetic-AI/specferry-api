import {bindPath,bindRequest} from '@/utils/flow'
import { mockResult, readChecks } from '@/utils/endpointChecks'
import { usePlatform } from './platform'
import { useDataSource } from './dataSource'
import { changedFields, sharedSnapshot, mergeSnapshots, reindex, type Workbench } from '@/storage/collectionSnapshot'
import { sameJson } from '@/storage/merge'
/**
 * 接口域全局状态（UI-SPEC stores 规划之一）
 * 移植原型全局状态 + edit/save/send/desktopClick 中接口页相关 action 的语义。
 * 本地优先（参考 Bruno）：接口集合 / 历史 / 收藏持久化在 localStorage，mocks 仅作首次种子。
 * 发送：全部协议走真实执行引擎（@/exec，docs/02）——执行端显式选择（浏览器直连/模拟执行/
 * 本地 Agent 禁用），失败标注阶段（CORS/超时/网络…），禁止静默切换网络路径。
 * 依赖契约：@/stores/session（权限）、@/stores/ui（toast/弹层）、@/stores/project（环境变量，只读）。
 */
import { computed, reactive, ref, toRaw } from 'vue'
import { defineStore } from 'pinia'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import { useProject } from '@/stores/project'
import {
  configureSimulator,
  downloadResponseFull,
  execute,
  execModeSupport,
  resolveExecutor,
  PHASE_LABEL,
  suggestDownloadName,
  type ExecDownloadResult,
  type ExecEvent,
  type ExecKind,
  type ExecMode,
  type ExecPhase,
  type ExecRedirectHop,
  type ExecRequest,
  type ExecResult,
  type ExecTiming,
  type ExecutorKind,
  type WsSession,
} from '@/exec'
import * as Secrets from '@/secrets'
import { loadLocal, nowStamp, persistWatch, readRaw, writeRaw, isPageLeaving } from '@/storage/persist'
import { SseFrameParser, sseFrameEvent } from '@/exec/sse'
import { getCachedFile, fileKey, base64ToBytes } from '@/storage/filecache'
import { queryLayers, requestDynamics, type Dynamics } from '@/vars/requestScope'
import { shallowReactive } from 'vue'
import { resolveVars, dynamicValue, type VarEntry, type VarLayer } from '@/vars/resolve'
import { isSensitiveParamName } from '@/vars/sanitize'
import { requestPrivacy, shareCurl } from '@/vars/requestPrivacy'
import { maskText } from '@/vars/mask'
import { getByJsonPath } from '@/vars/jsonpath'
import { runScript } from '@/scripts/interpreter'
import {
  createAction,
  normalizeCollectionConfig,
  normalizeVariableRows,
  configIssues,
} from '@/utils/collectionConfig'
import {
  buildDigestAuth,
  parseDigestChallenge,
  signJwtHs256,
} from '@/utils/authCrypto'
import { desktopAvailable } from '@/exec/native'
import { desktopApi } from '@/desktop'
import { desktopSettings } from '@/desktop/settings'
import { compileMockRoutes, webhookRouteId } from '@/utils/runContext'
import type { DesktopGrpcService, DesktopMockStatus } from '@/desktop/types'
import ApiCreateDialog from '@/components/domain/ApiCreateDialog.vue'
import BatchEditDialog from '@/components/domain/BatchEditDialog.vue'
import BatchConfirmDialog from '@/components/domain/BatchConfirmDialog.vue'
import RenameDialog from '@/components/domain/RenameDialog.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import HistoryPreviewDialog from '@/components/domain/HistoryPreviewDialog.vue'
import PersistConflictDialog from '@/components/domain/PersistConflictDialog.vue'
import { useScenarios } from '@/stores/scenarios'
import {
  createApi,
  createApis,
  createCollectionConfig,
  defaults,
  groups,
  httpMethods,
  methods,
  protoOf,
  protoOrder,
  protocolName,
  snippetsForTool,
  specialTabs,
  toolInfo,
  tools,
  type ActionBlock,
  type ActionType,
  type ApiItem,
  type AssertRule,
  type AuthConfig,
  type BodyFieldRow,
  type RequestDefaults,
  type VariableRow,
  type BodyType,
  type CollectionConfig,
  type FolderConfig,
  type HttpMethod,
  type ParamRow,
  type ProtoConfig,
  type ProtoKind,
  type ResponseExample,
} from '@/mocks/apis'

/** 发送时快照（历史记录只读展示用；不保存请求正文与密钥原值） */
export interface HistorySnapshot {
  /** 稳定接口 ID（原接口删除后用于判断已删） */
  apiId?: string
  name?: string
  method?: string
  /** 脱敏后的请求地址 */
  url?: string
  /** 脱敏后的请求地址（与 url 同值，W07 执行上下文字段） */
  maskedUrl?: string
  envName?: string
  envId?: string
  status?: number
  ok?: boolean
  mode?: string
  /** 执行模式（W07 上下文，供按原条件重试） */
  execMode?: ExecMode
  /** 实际执行器：browser / proxy / agent / native / sim */
  executor?: ExecutorKind
  /** 协议种类（W07 重试时恢复） */
  kind?: ExecKind
  /** 单请求唯一 ID（W07 迟到响应归档 / 按原上下文重试） */
  requestId?: string
  /** 接口版本指纹（发送时冻结的接口内容 hash） */
  apiVersion?: string
  /** 批次迭代序号（批量运行器，0 起） */
  iteration?: number
  /** 数据行稳定 ID（批量运行器，数据驱动；不存数据原文） */
  dataRowId?: string
  /** 数据摘要（数据行 / 数据集摘要，不存原文） */
  dataDigest?: string
  /** 发送时捕获时间 ISO */
  capturedAt?: string
  /** 上下文冻结时间 ISO（与 capturedAt 同值，W07 共用执行上下文） */
  startedAt?: string
  /** 跟随重定向后的最终地址 */
  finalUrl?: string
  /** 重定向中间跳转链（F07/D09：与最终响应区分） */
  redirects?: ExecRedirectHop[]
  phase?: string
  /** 发送时间 ISO 字符串 */
  at?: string
  /** YYYY-MM-DD */
  date?: string
  /** 前置/请求体校验失败，未发送 */
  preFailed?: boolean
}

/**
 * 断言结果分类（P0·02：统一调试 / 历史 / 测试的成功口径）。
 * - pass：拿到响应且业务断言全部通过
 * - assert-fail：拿到响应但有业务断言失败
 * - unchecked：未配置业务断言 / 未发送（无可判定结果）
 * - net-fail：网络层失败，未收到 HTTP 响应
 * - sim：模拟执行（断言结果同样给出，但标注模拟口径）
 */
export type AssertKind = 'pass' | 'assert-fail' | 'unchecked' | 'net-fail' | 'sim'

/** 历史第 6 位元数据（P0·02：发送时写入，向后兼容——旧记录无该位，视图回退快照文本） */
export interface HistoryMeta {
  /** HTTP 状态码（网络层失败 / 未发送时缺省） */
  statusCode?: number
  /** 成功分类（断言口径，见 AssertKind） */
  kind: AssertKind
  /** 业务断言通过数 / 总数（0/0 = 未配置业务断言） */
  assertPass: number
  assertTotal: number
  /** 失败规则明细（表达式 + 期望 + 实际；不含完整响应正文） */
  failDetail?: string[]
}

/** 历史行：[接口下标(-1=已删除), 时间, 耗时 ms, 环境下标, 发送时快照?, 断言元数据?] */
export type HistoryRow = [
  api: number,
  time: string,
  elapsed: number,
  env: number,
  snap?: HistorySnapshot,
  meta?: HistoryMeta,
]

/** 本机历史保留条数（docs/02：历史默认仅本机保存元数据） */
const MAX_HISTORY = 200
/** 流式帧环形上限（docs/02 §2.2：最多 2000 帧） */
const MAX_STREAM_FRAMES = 2000
/** 内存保留的响应快照数（正文预览最大 1 MiB/条，防无界增长；不落盘） */
const MAX_LIVE_ROWS = 40

/** 断言规则分组（P1·05：basic=默认基础检查[状态码/耗时/非空]，business=业务断言） */
export type AssertRuleGroup = 'basic' | 'business'

/**
 * 断言规则扩展字段（P1·05；随规则对象持久化，不改动 @/mocks/apis 的 AssertRule 契约）。
 * 旧数据无 group 时按规则形态推断（见 inferRuleGroup）。
 */
export interface AssertRuleExt {
  /** 分组：basic=基础检查，business=业务断言；缺省按形态推断 */
  group?: AssertRuleGroup
  /** 名称由系统自动生成（表达式变化时自动同步）；手工命名后为 false 不再覆盖 */
  autoNamed?: boolean
}

/** 带扩展字段的断言规则（读写 group / autoNamed 时使用） */
export type AssertRuleWithExt = AssertRule & AssertRuleExt

/** 断言结果明细（结构化规则 / 脚本 / 内置断言统一形态） */
export interface AssertionDetail {
  name: string
  pass: boolean
  detail?: string
  source: 'rule' | 'script' | 'pre'
  /** 命中的结构化规则 ID（脚本 / 前置断言无；规则修改后标 stale 用） */
  ruleId?: string
  /** 分组（P1·05）：basic=基础检查不计入业务断言统计，business=业务断言 */
  group?: AssertRuleGroup
  /** 规则修改后未重新执行（P1·05：视图显示「基于上次规则」） */
  stale?: boolean
}

/** 结构化流式帧（SSE / WS / A2A 实时追加，供 StreamViewer 展示） */
export interface StreamFrame {
  /** 帧序号（从 1 递增；环形裁剪后仍连续） */
  seq: number
  /** 到达时刻 HH:MM:SS.mmm */
  time: string
  /** 到达时间戳（ms，用于计算帧间隔） */
  t: number
  /** 与上一帧的间隔（ms） */
  deltaMs?: number
  /** SSE 事件名（缺省 message）/ WS 方向 / A2A 事件名 */
  event: string
  /** SSE lastEventId */
  id: string
  /** SSE retry（ms） */
  retryMs?: number
  /** data 载荷文本 */
  data: string
  /** 该帧 SSE 原文（event/data/id/retry 字段行）；非 SSE 协议为消息原文 */
  raw: string
}

/** 一次真实执行的响应快照（内存态；响应正文不进 localStorage） */
export interface LiveResponse {
  ok: boolean
  status: number
  statusText: string
  headers: [string, string][]
  bodyText: string
  /** 二进制响应（图片等）base64；为空表示纯文本响应 */
  bodyBase64?: string
  truncated: boolean
  sizeBytes: number
  elapsed: number
  timing: ExecTiming | null
  events: string[]
  eventTimes: string[]
  /** 结构化流式帧（SSE / WS / A2A 实时追加） */
  frames: StreamFrame[]
  /** 响应是否为 SSE 事件流（SSE 协议，或 HTTP 响应 Content-Type 为 text/event-stream） */
  sse?: boolean
  /** 帧序号计数器 */
  frameSeq?: number
  /** 上一帧到达时间戳（ms） */
  frameLastAt?: number
  error?: string
  /** 失败阶段（docs/02 §1：失败必须标注阶段；中文标签见 PHASE_LABEL） */
  errorPhase?: ExecPhase
  /** 本次执行的断言明细 */
  assertions?: AssertionDetail[]
  /** 脚本错误（解释器语法/运行错误） */
  scriptError?: string
  /** 脚本日志 */
  logs?: string[]
  /** 完成时间 HH:MM:SS */
  at: string
  /** 来自「查看示例」而非真实执行（A08：示例响应须单独标记，不与真实结果混淆） */
  fromExample?: boolean
  /** 前置脚本失败或请求体校验失败，未发送 */
  notSent?: boolean
  /** W07：本次执行的冻结上下文（迟到响应 / 完整下载归属） */
  requestId?: string
  execMode?: ExecMode
  executor?: ExecutorKind
  envId?: string
  envName?: string
  kind?: ExecKind
  /** 重定向中间跳转链与最终地址（F07/D09） */
  redirects?: ExecRedirectHop[]
  finalUrl?: string
  /** 本次执行是否为模拟执行（断言口径 / 历史筛选，P0·02） */
  sim?: boolean
}

/** W07：单请求执行上下文（点击发送时冻结，响应回来不再读取当前响应式设置） */
export interface RequestExecContext {
  requestId: string
  apiId?: string
  apiName?: string
  apiMethod?: string
  apiIndex: number
  envId?: string
  envName?: string
  envIdx: number
  mode: ExecMode
  executor: ExecutorKind
  kind: ExecKind
  maskedUrl: string
  apiVersion?: string
  /** 批次迭代序号（批量运行器，0 起） */
  iteration?: number
  /** 数据行稳定 ID（批量运行器） */
  dataRowId?: string
  /** 数据摘要（数据行 / 数据集摘要，不存原文） */
  dataDigest?: string
  capturedAt: string
  /** 上下文冻结时间 ISO（与 capturedAt 同值） */
  startedAt: string
}

/** W07 / F20：不可变执行上下文构造入参（单请求与批量运行共用） */
export interface CreateExecContextInput {
  requestId?: string
  apiId?: string
  apiName?: string
  apiMethod?: string
  apiIndex?: number
  envId?: string
  envName?: string
  envIdx?: number
  mode: ExecMode
  executor?: ExecutorKind
  kind: ExecKind
  maskedUrl: string
  apiVersion?: string
  iteration?: number
  dataRowId?: string
  dataDigest?: string
  capturedAt?: string
  startedAt?: string
}

let execRequestSeq = 0
/** 生成单请求 / 批量行请求 ID（与 store 内 newRequestId 共用计数器） */
export function newExecRequestId(): string {
  execRequestSeq += 1
  return `req-${Date.now().toString(36)}-${execRequestSeq.toString(36)}-${Math.random().toString(36).slice(2, 6)}`
}

/**
 * 不可变执行上下文构造器（W07 / F20）：
 * 点击发送 / 批量调度时冻结请求 ID、接口 ID、环境标识、模式与实际执行器、脱敏地址、
 * 迭代序号、数据行 ID / 数据摘要与开始时间；后续切换模式 / 环境 / 数据不改变本次上下文。
 */
export function createExecContext(input: CreateExecContextInput): Readonly<RequestExecContext> {
  const startedAt = input.startedAt ?? input.capturedAt ?? new Date().toISOString()
  const ctx: RequestExecContext = {
    requestId: input.requestId ?? newExecRequestId(),
    apiId: input.apiId,
    apiName: input.apiName,
    apiMethod: input.apiMethod,
    apiIndex: input.apiIndex ?? -1,
    envId: input.envId,
    envName: input.envName,
    envIdx: input.envIdx ?? 0,
    mode: input.mode,
    executor: input.executor ?? resolveExecutor(input.mode, input.kind),
    kind: input.kind,
    maskedUrl: input.maskedUrl,
    apiVersion: input.apiVersion,
    ...(input.iteration !== undefined ? { iteration: input.iteration } : {}),
    ...(input.dataRowId !== undefined ? { dataRowId: input.dataRowId } : {}),
    ...(input.dataDigest !== undefined ? { dataDigest: input.dataDigest } : {}),
    capturedAt: input.capturedAt ?? startedAt,
    startedAt,
  }
  return Object.freeze(ctx)
}

/** 接口内容指纹（W07 接口版本标识，不落盘原文；F20 报告条件固化共用） */
export function apiFingerprint(x: ApiItem): string {
  const raw = JSON.stringify(x)
  let h = 5381
  for (let i = 0; i < raw.length; i += 1) h = ((h << 5) + h + raw.charCodeAt(i)) | 0
  return (h >>> 0).toString(36) + '-' + raw.length.toString(36)
}

/** 接口版本标识（保存 / 已修改状态 + 内容指纹；接口缺失返回 missing） */
export function apiVersionOf(x: ApiItem | undefined): string {
  if (!x) return 'missing'
  return `${x.dirty ? 'modified' : 'saved'}:${apiFingerprint(x)}`
}

/** F14：完整下载状态（独立通道，不进入响应快照 / 历史） */
export interface FullDownloadState {
  status: 'idle' | 'running' | 'done' | 'error' | 'cancelled'
  message: string
  path?: string
  name?: string
  size?: number
  sha256?: string
  rowIndex?: number
  requestId?: string
}

/** workbench 持久化结构（键 specferry.workbench.v1） */
interface ApisPersisted {
  items?: ApiItem[]
  opened?: number[]
  current?: number
  closed?: number[]
  stars?: number[]
  history?: HistoryRow[]
  /** 历史被用户显式清空（F03：空数组也尊重，不再补样例） */
  historyCleared?: boolean
  collection?: Partial<CollectionConfig>
}

/** 持久化结构校验：不符即丢弃重置（任务口径"结构不符就丢弃重置"） */
function isValidPersisted(v: ApisPersisted): boolean {
  if (!Array.isArray(v.items)) return false
  if (!Array.isArray(v.opened) || !Array.isArray(v.closed) || !Array.isArray(v.stars)) return false
  if (!Array.isArray(v.history)) return false
  // 历史行必须是 [number, string, number, number] 形状（HistoryView 按下标读取）
  return v.history.every((r) => {
    if (!Array.isArray(r) || r.length < 4) return false
    return typeof r[0] === 'number' && typeof r[1] === 'string'
  })
}

/** 清理旧数据里 {{baseUrl}} 与绝对地址被拼在一起的错误前缀（如 {{baseUrl}}http://...） */
function normalizeUrl(u: string): string {
  return u.replace(/^\{\{\s*baseUrl\s*\}\}(?=[a-z][a-z0-9+.-]*:\/\/)/i, '')
}

function escapeRegex(s: string): string {
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
}

/** 按 MIME 给下载文件名选扩展名 */
function extForMime(mime: string): string {
  const m = mime.split(';')[0]!.trim().toLowerCase()
  const map: Record<string, string> = {
    'image/png': 'png',
    'image/jpeg': 'jpg',
    'image/gif': 'gif',
    'image/webp': 'webp',
    'image/svg+xml': 'svg',
    'image/bmp': 'bmp',
    'application/pdf': 'pdf',
    'application/json': 'json',
    'application/xml': 'xml',
    'text/xml': 'xml',
    'text/csv': 'csv',
    'text/html': 'html',
    'text/plain': 'txt',
    'application/zip': 'zip',
    'application/octet-stream': 'bin',
  }
  if (map[m]) return map[m]!
  if (m.startsWith('text/')) return 'txt'
  if (m.startsWith('image/')) return m.slice('image/'.length).split('+')[0] || 'img'
  return 'bin'
}

/* ================================================================================================
 * 统一成功口径与文案映射（P0·02 / P1·05 / P1·08 模块级纯函数；视图可直接 import 使用）
 * 成功定义：拿到响应（status>0）后看业务断言——全过=pass、有败=assert-fail、
 * 未配置=unchecked；未拿到响应=net-fail；模拟执行=sim（计数照给，口径标注「模拟」）。
 * ================================================================================================ */

/** 执行端中文文案（P0·02：sim→模拟执行、browser→浏览器直连等；覆盖全部 ExecMode） */
export function execModeLabel(mode: ExecMode): string {
  const map: Record<ExecMode, string> = {
    browser: '浏览器直连',
    proxy: '开发代理',
    sim: '模拟执行',
    agent: '本地 Agent',
  }
  return map[mode] ?? mode
}

/** 断言比较符中文文案（eq→等于、contains→包含等；覆盖全部比较符） */
export function operatorLabel(op: string): string {
  const map: Record<string, string> = {
    eq: '等于',
    neq: '不等于',
    lt: '小于',
    gt: '大于',
    contains: '包含',
    notContains: '不包含',
    matches: '正则匹配',
    exists: '存在',
    notExists: '不存在',
  }
  return map[op] ?? op
}

/** 断言规则类型中文文案（status→状态码、jsonPath→JSON Path 等；覆盖全部类型） */
export function ruleTypeLabel(type: string): string {
  const map: Record<string, string> = {
    status: '状态码',
    statusText: '状态文本',
    time: '响应时间',
    header: '响应头',
    jsonPath: 'JSON Path',
    bodyContains: '正文包含',
    bodyRegex: '正文正则',
  }
  return map[type] ?? type
}

/** 断言分组中文文案（basic→基础检查、business→业务断言） */
export function assertGroupLabel(group: AssertRuleGroup): string {
  return group === 'basic' ? '基础检查' : '业务断言'
}

/** 断言分类中文文案（pass→通过、assert-fail→断言失败等；历史筛选下拉用） */
export function assertKindLabel(kind: AssertKind): string {
  const map: Record<AssertKind, string> = {
    pass: '通过',
    'assert-fail': '断言失败',
    unchecked: '未配置业务断言',
    'net-fail': '未收到响应',
    sim: '模拟',
  }
  return map[kind] ?? kind
}

/** 示例来源中文文案（real→真实响应、simulated→模拟响应） */
export function exampleSourceLabel(source: ExampleSource): string {
  return source === 'simulated' ? '模拟响应' : '真实响应'
}

/** 规则展示名：手工命名（note 非空）优先，否则按「类型 表达式 比较符 期望」自动摘要 */
export function ruleDisplayName(rule: Partial<AssertRule>): string {
  const note = (rule.note ?? '').trim()
  if (note) return note
  return ruleLabel(rule)
}

/** 规则自动名称（P1·05：autoNamed 规则的表达式摘要，表达式变化时同步更新） */
export function ruleLabel(rule: Partial<AssertRule>): string {
  const type = ruleTypeLabel(rule.type ?? 'status')
  const expr = rule.expr ? ` ${rule.expr}` : ''
  const op = operatorLabel(rule.op ?? 'eq')
  const expected = rule.expected ? ` ${rule.expected}` : ''
  return `${type}${expr} ${op}${expected}`.trim()
}

/**
 * 规则分组推断（P1·05：旧数据无 group 字段时按「现有默认三项」推断为 basic）。
 * 默认三项基础检查 = 状态码(=200) / 耗时(<500)；「非空」由内置基础检查承担（非规则形态），
 * 其余规则（含 exists / notExists 等业务形态）一律推断为 business，避免误把业务规则当基础检查停用。
 */
export function inferRuleGroup(rule: Partial<AssertRuleWithExt>): AssertRuleGroup {
  const g = rule.group
  if (g === 'basic' || g === 'business') return g
  const type = rule.type ?? 'status'
  const op = rule.op ?? 'eq'
  const expected = (rule.expected ?? '').trim()
  if (type === 'status' && op === 'eq' && (expected === '' || expected === '200')) return 'basic'
  if (type === 'time' && op === 'lt' && (expected === '' || expected === '500')) return 'basic'
  return 'business'
}

/** 断言摘要输入形态（LiveResponse / RequestOutcome 均可结构化赋值） */
export interface AssertSummaryInput {
  ok?: boolean
  status?: number
  statusText?: string
  error?: string
  errorPhase?: ExecPhase
  /** 未发送（前置失败 / 请求体校验失败） */
  notSent?: boolean
  /** 模拟执行 */
  sim?: boolean
  /** 本次执行的断言明细 */
  assertions?: AssertionDetail[] | null
}

/** 断言统计（P0·02 统一口径的单一事实来源） */
export interface AssertStats {
  kind: AssertKind
  /** 业务断言通过数 */
  pass: number
  /** 业务断言总数（0 = 未配置业务断言） */
  total: number
  /** 失败明细文本（表达式+期望+实际；不含完整响应正文） */
  failed: string[]
}

/** 业务断言子集：脚本 / 前置断言 + 分组为 business 的规则断言（基础检查不计入） */
export function businessAssertionsOf(input: AssertSummaryInput): AssertionDetail[] {
  const list = input.assertions ?? []
  return list.filter((a) => {
    if (a.source === 'script' || a.source === 'pre') return true
    return a.group !== 'basic'
  })
}

/** 断言统计与分类（P0·02：调试 / 历史 / 测试共用的成功判定单一来源） */
export function assertStatsOf(input: AssertSummaryInput | null | undefined): AssertStats {
  if (!input) return { kind: 'unchecked', pass: 0, total: 0, failed: [] }
  const notSent = input.notSent === true
  const hasResponse = !notSent && (input.status ?? 0) > 0
  if (!hasResponse) {
    // 未发送 / 网络层失败：无可判定断言结果
    return { kind: notSent ? 'unchecked' : 'net-fail', pass: 0, total: 0, failed: [] }
  }
  const biz = businessAssertionsOf(input)
  const pass = biz.filter((a) => a.pass).length
  const total = biz.length
  const failed = biz
    .filter((a) => !a.pass)
    .map((a) => (a.detail ? `${a.name} · ${a.detail}` : a.name))
  if (input.sim) return { kind: 'sim', pass, total, failed }
  if (!total) return { kind: 'unchecked', pass, total, failed }
  return pass === total
    ? { kind: 'pass', pass, total, failed }
    : { kind: 'assert-fail', pass, total, failed }
}

/** 断言分类（assertStatsOf 的 kind 捷径） */
export function assertKindOf(input: AssertSummaryInput | null | undefined): AssertKind {
  return assertStatsOf(input).kind
}

/** 断言试算用响应输入（P1·05：传 LiveResponse 或 ExecResult 均可，正文取 bodyText / body） */
export interface DryRunResponseInput {
  ok?: boolean
  status?: number
  statusText?: string
  headers?: [string, string][]
  body?: string
  bodyText?: string
  elapsed?: number
  timing?: ExecTiming | null
}

/** 断言试算结果（与真实断言同构；dryRun=true 供视图区分展示，不写历史 / 不改 liveRow） */
export interface DryRunAssertionOutcome {
  dryRun: true
  /** 实际参与试算的接口下标 */
  itemId: number
  /** 与真实断言同构的结果数组（含 ruleId / group） */
  results: AssertionDetail[]
  pass: number
  total: number
  /** 全部通过（无规则时为 false，用 warning 判断是否真的试算了） */
  allPass: boolean
  /** 无法试算的原因（空 = 正常出结果） */
  warning?: string
}

/** 断言中文摘要（P0·02：视图直接展示） */
export function assertSummaryOf(input: AssertSummaryInput | null | undefined): string {
  if (!input) return '未发送'
  if (input.notSent === true) return '未发送 · 未执行断言'
  if ((input.status ?? 0) <= 0) {
    const phase = input.errorPhase ? (PHASE_LABEL[input.errorPhase] ?? '') : ''
    return '未收到响应 · ' + (phase || input.error || '连接失败')
  }
  const s = assertStatsOf(input)
  if (s.kind === 'sim') return s.total ? `模拟 · 断言 ${s.pass}/${s.total} 通过` : '模拟 · 未配置业务断言'
  if (s.kind === 'unchecked') return '未配置业务断言'
  if (s.kind === 'pass') return `断言 ${s.pass}/${s.total} 通过`
  const fails = s.total - s.pass
  return fails === 1 ? '断言 1 项失败' : `断言 ${fails} 项失败`
}

/** 历史行断言信息（含旧记录推断；视图筛选下拉 / 徽标数据源） */
export interface HistoryAssertInfo {
  kind: AssertKind
  /** 中文摘要（旧记录回退「200 · 成功」式文本） */
  summary: string
  assertPass: number
  assertTotal: number
  statusCode?: number
  /** 旧记录（无第 6 位元数据）：视图回退现有展示口径 */
  legacy: boolean
}

/**
 * 历史行断言信息：有第 6 位元数据（P0·02 新记录）按元数据还原；
 * 旧记录（无第 6 位）从发送快照推断 kind 与「200 · 成功」式文本。
 */
export function historyRowAssertInfo(r: HistoryRow): HistoryAssertInfo {
  const meta = r[5]
  const snap = r[4]
  if (meta) {
    let summary: string
    switch (meta.kind) {
      case 'sim':
        summary = meta.assertTotal
          ? `模拟 · 断言 ${meta.assertPass}/${meta.assertTotal} 通过`
          : '模拟 · 未配置业务断言'
        break
      case 'pass':
        summary = `断言 ${meta.assertPass}/${meta.assertTotal} 通过`
        break
      case 'assert-fail': {
        const fails = Math.max(0, meta.assertTotal - meta.assertPass)
        summary = fails === 1 ? '断言 1 项失败' : `断言 ${fails} 项失败`
        break
      }
      case 'net-fail': {
        const phase = snap?.phase ? (PHASE_LABEL[snap.phase as ExecPhase] ?? '') : ''
        summary = '未收到响应 · ' + (phase || '请求失败')
        break
      }
      default:
        summary = snap?.preFailed ? '未发送 · 未执行断言' : '未配置业务断言'
    }
    return {
      kind: meta.kind,
      summary,
      assertPass: meta.assertPass,
      assertTotal: meta.assertTotal,
      statusCode: meta.statusCode,
      legacy: false,
    }
  }
  if (!snap) return { kind: 'unchecked', summary: '—', assertPass: 0, assertTotal: 0, legacy: true }
  if (snap.preFailed)
    return { kind: 'unchecked', summary: '未发送', assertPass: 0, assertTotal: 0, legacy: true }
  if (!snap.ok && !snap.status) {
    const phase = snap.phase ? (PHASE_LABEL[snap.phase as ExecPhase] ?? '') : ''
    return {
      kind: 'net-fail',
      summary: '未收到响应 · ' + (phase || '请求失败'),
      assertPass: 0,
      assertTotal: 0,
      legacy: true,
    }
  }
  return {
    kind: 'unchecked',
    summary: `${snap.status ?? 0} · ${snap.ok ? '成功' : '失败'}`,
    assertPass: 0,
    assertTotal: 0,
    statusCode: snap.status,
    legacy: true,
  }
}

/* —— P1·08：响应示例元数据 —— */

export type ExampleSource = 'real' | 'simulated'

/**
 * 示例元数据（P1·08；附加在 ResponseExample 上的可选字段，随示例持久化）。
 * name / statusCode 已由 ResponseExample.name / status 承担；旧示例缺省回退 source 'real'、自动名。
 */
export interface ExampleMeta {
  /** 来源：real=真实执行保存，simulated=模拟执行保存 */
  source?: ExampleSource
  /** 保存时所属环境名 */
  envName?: string
  /** 保存时间 ISO（缺省回退 savedAt） */
  capturedAt?: string
  /** 是否默认示例（冗余标记；权威值是 ApiItem.defaultExampleId） */
  isDefault?: boolean
}

/** 带元数据的响应示例（视图读取 source / envName / capturedAt / isDefault 用） */
export type SavedExample = ResponseExample & ExampleMeta

/** 归一示例元数据（旧数据回退 source 'real'、capturedAt 用 savedAt） */
export function exampleMetaOf(ex: ResponseExample, defaultId?: string): Required<Omit<ExampleMeta, 'envName'>> & Pick<ExampleMeta, 'envName'> {
  const ext = ex as SavedExample
  return {
    source: ext.source === 'simulated' ? 'simulated' : 'real',
    capturedAt: ext.capturedAt ?? ex.savedAt,
    isDefault: defaultId ? ex.id === defaultId : ext.isDefault === true,
    envName: ext.envName,
  }
}

let seqCounter = 0
function newLocalId(prefix: string): string {
  seqCounter += 1
  return `${prefix}-${Date.now().toString(36)}-${seqCounter.toString(36)}-${Math.random().toString(36).slice(2, 6)}`
}

function makeUniqueId(prefix: string, used: Set<string>): string {
  let id = newLocalId(prefix)
  while (used.has(id)) id = newLocalId(prefix)
  used.add(id)
  return id
}

function newFieldId(): string {
  return newLocalId('fld')
}

/** 请求体行归一：补齐稳定 fieldId，非法行剔除 */
function normalizeBodyFields(raw: unknown): BodyFieldRow[] {
  if (!Array.isArray(raw)) return []
  const out: BodyFieldRow[] = []
  const seen = new Set<string>()
  for (const r of raw) {
    if (!Array.isArray(r)) continue
    const name = typeof r[0] === 'string' ? r[0] : ''
    const value = typeof r[1] === 'string' ? r[1] : ''
    const kind: 'text' | 'file' = r[2] === 'file' ? 'file' : 'text'
    const note = typeof r[3] === 'string' ? r[3] : ''
    const off = r[4] === true ? true : undefined
    let fid = typeof r[5] === 'string' && r[5] ? r[5] : ''
    if (!fid || seen.has(fid)) fid = newFieldId()
    seen.add(fid)
    out.push([name, value, kind, note, off, fid])
  }
  return out
}

/** 恢复数据 / 外部导入的防御性归一：数组字段缺失时补空，避免视图崩 */
function normalizeApi(x: ApiItem, used?: Set<string>): ApiItem {
  const id =
    typeof x.id === 'string' && x.id && (!used || !used.has(x.id))
      ? (used?.add(x.id), x.id)
      : used
        ? makeUniqueId('req', used)
        : x.id || newLocalId('req')
  const examples = Array.isArray(x.examples) ? x.examples : []
  let defaultExampleId =
    typeof x.defaultExampleId === 'string' && x.defaultExampleId ? x.defaultExampleId : undefined
  if (defaultExampleId && !examples.some((e) => e.id === defaultExampleId)) defaultExampleId = undefined
  return {
    ...x,
    id,
    url: normalizeUrl(typeof x.url === 'string' ? x.url : ''),
    folder: typeof x.folder === 'string' ? x.folder : '',
    params: Array.isArray(x.params) ? x.params : [],
    headers: Array.isArray(x.headers) ? x.headers : [],
    body: x.body ?? '',
    bodyType: x.bodyType ?? 'json',
    bodyFields: normalizeBodyFields(x.bodyFields),
    graphqlQuery: x.graphqlQuery ?? '',
    graphqlVars: x.graphqlVars ?? '{}',
    graphqlSchema: typeof x.graphqlSchema === 'string' ? x.graphqlSchema : undefined,
    auth: typeof x.auth === 'string' && x.auth ? x.auth : '无需认证',
    authConfig: x.authConfig && typeof x.authConfig === 'object' ? x.authConfig : {},
    token: x.token ?? '',
    pre: x.pre ?? '',
    post: x.post ?? '',
    assert: x.assert ?? '',
    assertRules: Array.isArray(x.assertRules) ? x.assertRules : [],
    examples,
    defaultExampleId,
    modelRefs:
      x.modelRefs && typeof x.modelRefs === 'object'
        ? {
            request: x.modelRefs.request,
            responses: x.modelRefs.responses ? { ...x.modelRefs.responses } : undefined,
          }
        : undefined,
    timeoutMs: typeof x.timeoutMs === 'number' && x.timeoutMs > 0 ? x.timeoutMs : 60_000,
    followRedirects: x.followRedirects !== false,
    description: x.description ?? '',
    // 快捷请求（Apifox 风格）：仅存在于会话标签页，不写入集合 / 不持久化
    scratch: !!x.scratch,
  }
}

/** 列表级归一：保证 ID、bodyField fieldId 全局唯一 */
function normalizeApiList(list: ApiItem[]): ApiItem[] {
  const seen = new Set<string>()
  // normalizeApi 在接收合法 ID 后自行登记；提前登记会让每个 ID 都被判为重复。
  return list.map(x => normalizeApi(x, seen))
}

/* ---------------- F02：SecretRef 持久化适配（桌面安全存储可用时替换敏感字段） ---------------- */
type SecretsKit = {
  SECRET_REF_PREFIX?: string
  isSecretRef?: (v: unknown) => boolean
  secretsAvailable?: () => unknown
  secretsUsableSync?: () => boolean
  initSecrets?: (keys: string[]) => unknown
  getCachedSecret?: (key: string) => unknown
  resolveRef?: (ref: string) => unknown
  collectRefs?: (obj: unknown) => unknown
  collectRefKeys?: (obj: unknown) => unknown
  secretKeyFromRef?: (ref: string) => string
  apiSecretFieldsToRefs?: (input: unknown) => unknown
  hydrateApisSecrets?: (input: unknown) => unknown
}
const SecretKit = Secrets as unknown as SecretsKit
let secretsUsableSync = false

function secretKitAvailableSync(): boolean {
  try {
    if (typeof SecretKit.secretsUsableSync === 'function') {
      secretsUsableSync = !!SecretKit.secretsUsableSync()
      return secretsUsableSync
    }
    const r = SecretKit.secretsAvailable?.()
    // thenable 时不能同步判定：等待异步初始化完成后再置位
    if (r && typeof (r as Promise<unknown>).then === 'function') return secretsUsableSync
    secretsUsableSync = !!r
    return secretsUsableSync
  } catch {
    secretsUsableSync = false
    return false
  }
}

function secretKeyOfRef(ref: string): string {
  try {
    if (typeof SecretKit.secretKeyFromRef === 'function') return SecretKit.secretKeyFromRef(ref)
    const prefix = SecretKit.SECRET_REF_PREFIX
    return typeof prefix === 'string' && ref.startsWith(prefix) ? ref.slice(prefix.length) : ref
  } catch {
    return ref
  }
}

function isSecretRefValue(v: unknown): boolean {
  if (typeof v !== 'string' || !v) return false
  try {
    if (typeof SecretKit.isSecretRef === 'function') return !!SecretKit.isSecretRef(v)
    const prefix = SecretKit.SECRET_REF_PREFIX
    return typeof prefix === 'string' && prefix !== '' && v.startsWith(prefix)
  } catch {
    return false
  }
}

function readSecretRef(ref: string): string | undefined {
  try {
    if (typeof SecretKit.resolveRef === 'function') {
      const r = SecretKit.resolveRef(ref)
      // resolveRef 对缺失引用返回空串：必须视为缺失，不能当真实密钥发送
      if (typeof r === 'string' && r !== '') return r
    }
    if (typeof SecretKit.getCachedSecret === 'function') {
      const c = SecretKit.getCachedSecret(secretKeyOfRef(ref))
      if (typeof c === 'string' && c !== '') return c
    }
  } catch {
    /* 安全存储读取失败按缺失处理 */
  }
  return undefined
}

/** 递归把仍为 SecretRef 的字符串同步解析为缓存值；缺失引用置空并计数（绝不把 ref 当密钥发送） */
function resolveRefsSyncDeep<T>(value: T): { value: T; missing: number } {
  let missing = 0
  const hasRef = (v: unknown): boolean => {
    if (typeof v === 'string') return isSecretRefValue(v)
    if (Array.isArray(v)) return v.some(hasRef)
    if (v && typeof v === 'object') return Object.values(v as Record<string, unknown>).some(hasRef)
    return false
  }
  const walk = (v: unknown): unknown => {
    if (typeof v === 'string') {
      if (!isSecretRefValue(v)) return v
      const resolved = readSecretRef(v)
      if (resolved !== undefined) return resolved
      missing += 1
      return ''
    }
    if (Array.isArray(v)) {
      for (let i = 0; i < v.length; i += 1) v[i] = walk(v[i])
      return v
    }
    if (v && typeof v === 'object') {
      const o = v as Record<string, unknown>
      for (const k of Object.keys(o)) o[k] = walk(o[k])
      return o
    }
    return v
  }
  if (!hasRef(value)) return { value, missing: 0 }
  return { value: walk(value) as T, missing }
}

function countSecretRefs(value: unknown): number {
  if (typeof value === 'string') return isSecretRefValue(value) ? 1 : 0
  if (Array.isArray(value)) return value.reduce((n: number, v) => n + countSecretRefs(v), 0)
  if (value && typeof value === 'object')
    return Object.values(value as Record<string, unknown>).reduce((n: number, v) => n + countSecretRefs(v), 0)
  return 0
}

function collectSecretKeys(value: unknown): string[] {
  try {
    if (typeof SecretKit.collectRefKeys === 'function') {
      const keys = SecretKit.collectRefKeys(value)
      if (Array.isArray(keys)) return [...new Set(keys.filter((k): k is string => typeof k === 'string'))]
    }
    if (typeof SecretKit.collectRefs === 'function') {
      const refs = SecretKit.collectRefs(value)
      if (Array.isArray(refs)) {
        const out: string[] = []
        for (const r of refs) {
          if (typeof r === 'string') out.push(secretKeyOfRef(r))
          else if (r && typeof r === 'object') {
            const o = r as Record<string, unknown>
            for (const k of ['key', 'ref', 'secretKey']) if (typeof o[k] === 'string') out.push(o[k] as string)
          }
        }
        if (out.length) return [...new Set(out)]
      }
    }
  } catch {
    /* collectRefs 失败回退本地扫描 */
  }
  const found: string[] = []
  const scan = (v: unknown): void => {
    if (typeof v === 'string') {
      if (isSecretRefValue(v)) found.push(secretKeyOfRef(v))
      return
    }
    if (Array.isArray(v)) v.forEach(scan)
    else if (v && typeof v === 'object') Object.values(v as Record<string, unknown>).forEach(scan)
  }
  scan(value)
  return [...new Set(found)]
}

/** 持久化前：安全存储可用时用 apiSecretFieldsToRefs 把接口认证敏感字段替换为 SecretRef */
function apiItemsToRefs(list: ApiItem[]): ApiItem[] {
  if (!secretKitAvailableSync()) return list
  try {
    const copy = JSON.parse(JSON.stringify(list)) as ApiItem[]
    const fn = SecretKit.apiSecretFieldsToRefs
    if (typeof fn !== 'function') return copy
    const res = fn(copy)
    if (Array.isArray(res)) return res as ApiItem[]
    if (res && typeof res === 'object') {
      const o = res as Record<string, unknown>
      if (Array.isArray(o.items)) return o.items as ApiItem[]
      if (Array.isArray(o.apis)) return o.apis as ApiItem[]
    }
    return copy
  } catch {
    return list
  }
}

/** 对比原始引用集合与 hydrate 结果，收集 ref → 明文 映射（适配就地修改或返回新数组两种实现） */
function collectHydratedMap(orig: unknown, hydrated: unknown, map: Map<string, string>): void {
  if (typeof orig === 'string' && typeof hydrated === 'string') {
    if (orig !== hydrated && isSecretRefValue(orig)) map.set(orig, hydrated)
    return
  }
  if (Array.isArray(orig) && Array.isArray(hydrated)) {
    const n = Math.min(orig.length, hydrated.length)
    for (let i = 0; i < n; i += 1) collectHydratedMap(orig[i], hydrated[i], map)
    return
  }
  if (orig && hydrated && typeof orig === 'object' && typeof hydrated === 'object') {
    const a = orig as Record<string, unknown>
    const b = hydrated as Record<string, unknown>
    for (const k of Object.keys(a)) if (k in b) collectHydratedMap(a[k], b[k], map)
  }
}

/** 空集合时的占位条目（仅用于视图安全渲染，不会被写入 items） */
function emptyApi(): ApiItem {
  return normalizeApi({
    g: 0,
    m: 'GET',
    name: '暂无接口',
    url: '',
    params: [],
    headers: [],
    body: '',
    auth: '无需认证',
    token: '',
    pre: '',
    post: '',
    assert: '',
    bodyType: 'none',
    bodyFields: [],
    examples: [],
    assertRules: [],
    id: '',
  } as ApiItem)
}

/** 集合快照（工作区文件读写 / 多集合切换用） */
export interface CollectionSnapshot {
  collection: CollectionConfig
  items: ApiItem[]
  current: number
  opened: number[]
  closed: number[]
  stars: number[]
  history: HistoryRow[]
}

/** Webhook 入站记录（会话级，本地 Mock Server 命中回传） */
export interface WebhookHit {
  time: string
  method: string
  path: string
  headers: [string, string][]
  body: string
}

/** 导入预览行状态 */
export type ImportRowStatus = 'add' | 'update' | 'conflict' | 'skip'/** 导入时单条处理方式：merge 按字段合并并保留本地未提供项 / overwrite 整条覆盖 / copy 另存副本 / keepLocal 保留本地 / skip 跳过 */
export type ImportChoice = 'merge' | 'overwrite' | 'copy' | 'keepLocal' | 'skip'

export interface ImportPreviewRow {
  index: number
  name: string
  method: string
  folder: string
  status: ImportRowStatus
  reason: string
  /** 命中的本地条目下标（-1 = 新增） */
  matchIndex: number
  existingName?: string
  incoming: ApiItem
  choice: ImportChoice
  /** 本地有而导入未提供、将默认保留的字段标签 */
  preserved: string[]
}

export interface ImportPlan {
  mode: 'replace' | 'merge'
  rows: ImportPreviewRow[]
  counts: { add: number; update: number; conflict: number; skip: number; total: number }
}

export interface ImportApplyResult {
  added: number
  updated: number
  copied: number
  skipped: number
}

/** 创建 / 编辑表单负载（对话框 → store 回调） */
export interface CreatePayload {  kind: ProtoKind
  name: string
  endpoint: string
  verb: HttpMethod
  group: number
  auth: string
  config: ProtoConfig
  /** 导入模式额外携带：cURL/HAR/Postman/OpenAPI 解析出的 headers / body / params / token 等 */
  imported?: Partial<ApiItem>
}

/** 环境行兜底（仅当 project store 尚未就绪时使用，取原型 envs[0]） */
const fallbackEnv: [string, string, string] = [
  '开发环境',
  'https://dev.api.specferry.test',
  'ORD-20261216-001',
]

/** 耗时分段名与配色（原型 chart()） */
const timingNames = ['DNS 解析', 'TCP 连接', 'TLS 握手', '等待响应', '内容下载']
const timingColors = ['#a58aef', '#788bfc', '#55b5f6', '#365fea', '#f7ae59']

export const useApis = defineStore('apis', () => createApiStore(false))
// 在线试调复用相同请求引擎，使用独立会话，不读取或持久化本地集合。
export const useOnlineApis = defineStore('onlineApis', () => createApiStore(true))

function createApiStore(transient: boolean) {
  const session = useSession()
  const ui = useUi()
  const project = useProject()

  function checksKey(x: ApiItem) {
    const p = usePlatform()
    const ds = useDataSource()
    const scope = transient ? ['online', p.user?.userId, p.projectId, p.lineId]
      : ['local', ds.workspaceRoot.value, ds.workspaceActiveCollectionId.value]
    return 'specferry.endpoint.v1.' + JSON.stringify([...scope, x.id])
  }

  /* ---------------- 状态（原型全局 let 的对应物；集合从 localStorage 恢复） ---------------- */
  // 持久化键 specferry.workbench.v1；结构不符丢弃重置；兼容迁移旧键 specferry.apis.workbench
  const LEGACY_KEY = 'apis.workbench'
  let baseline = transient ? null : readRaw('workbench.v1')
  let saved: ApisPersisted = {}
  try {
    if (baseline) saved = JSON.parse(baseline) ?? {}
  } catch { /* 损坏的数据走旧版迁移或种子恢复 */ }
  let migrated = false
  if (!transient && !isValidPersisted(saved)) {
    // 主键缺失/损坏：尝试迁移旧键（首轮灰度数据），迁移源也不合法则整份丢弃回种子
    const legacy = loadLocal<ApisPersisted>(LEGACY_KEY, () => ({}))
    migrated = isValidPersisted(legacy)
    saved = migrated ? legacy : {}
  }
  /** F02：密钥引用提示（缺失引用 / Web 端读取到桌面加密引用等） */
  const secretRefNotice = ref('')
  const initialItems = normalizeApiList(transient ? [] : Array.isArray(saved.items) ? saved.items : createApis().map((x,i) => ({...x,id:'req-seed-'+i})))
  const initialResolved = resolveRefsSyncDeep(initialItems)
  if (initialResolved.missing > 0)
    secretRefNotice.value = `检测到 ${initialResolved.missing} 个密钥引用（SecretRef），当前环境暂无法读取对应安全存储值：请在桌面客户端补齐密钥后再发送请求（引用不会被当作明文密钥发送）。`
  const items = ref<ApiItem[]>(initialResolved.value)
  const current = ref(
    Number.isInteger(saved.current) && items.value[saved.current!] ? saved.current! : 0,
  )
  const opened = ref<number[]>(
    items.value.length
      ? saved.opened?.filter((i) => items.value[i]).length
        ? saved.opened.filter((i) => items.value[i])
        : [current.value]
      : [],
  )
  if (items.value.length && !opened.value.includes(current.value)) opened.value.push(current.value)
  const reqTab = ref(0)
  const resTab = ref(0)
  const scriptTab = ref(0)
  const tool = ref(0)
  const treeFilter = ref('')
  const fav = ref(false)
  /** 协议筛选：'all' 或 ProtoKind（目录树 + 协议中心共用） */
  const filterBy = ref<ProtoKind | 'all'>('all')
  const centerQ = ref('')
  /** 折叠的分组下标集合（初始折叠 商品管理 / 实时消息，原型 closed=new Set([2,4])） */
  const closed = ref(new Set<number>(saved.closed ?? [2, 4]))
  /** 收藏的接口下标集合 */
  const stars = ref(new Set<number>(saved.stars ?? []))
  /** 集合级配置（认证 / 公共请求头与查询 / 集合变量 / 前后置操作；持久化） */
  const collection = reactive<CollectionConfig>(normalizeCollectionConfig(saved.collection))
  /** 运行变量（脚本 setRun / 响应提取；会话内跨请求共享，供 {{traceId}} 等引用） */
  const runVars = reactive<Record<string, string>>({})
  const timing = ref(false)
  const pretty = ref(true)
  /** 正在执行的请求所属接口下标（A11：loading 按标签归属，不再全标签共享） */
  const loadingIdx = ref<number | null>(null)
  const pending = shallowReactive(new Map<string, { abort: AbortController; timer: number; kind: ExecKind }>())
  const loading = computed(() => loadingIdx.value === current.value ||
    pending.has(liveRow.value?.requestId ?? ''))
  const sendBlocked = computed(() => loadingIdx.value !== null ||
    (pending.size > 0 && (execKind.value !== 'http' || [...pending.values()].some(p => p.kind !== 'http'))))
  /** 同步域已接受扫描提案（project.applyScan 写回；sample 据此追加 deliveryDate） */
  const applied = ref(false)
  const elapsed = computed(() => liveRow.value?.elapsed ?? 0)
  /** 流式已到达帧数（发送时从 0 推进到 6） */
  const frames = ref(6)
  /** 响应区展开（对应原型 #content.full，壳层可读取后给容器加类） */
  const full = ref(false)
  /**
   * 执行端（docs/02 §1：显式选择，禁止静默切换网络路径）。
   * 会话内记忆即可（不落盘——网络位置是运行时决策，不应跨会话固化）。
   * 开发态默认走 Vite 开发代理（绕过浏览器 CORS）；生产/构建态默认浏览器直连。
   */
  /**
   * 执行端默认：桌面壳拥有原生网络栈，默认走本地 Agent；网页开发态默认开发代理
   * （绕过浏览器 CORS）；网页生产态默认浏览器直连。
   */
  const execMode = ref<ExecMode>(
    desktopAvailable() ? 'agent' : import.meta.env.DEV ? 'proxy' : 'browser',
  )
  const setExecMode = (m: ExecMode): void => {
    const prev = execMode.value
    execMode.value = m
    // D03：切到模拟执行时断开已建立的长连接 / 取消进行中的真实请求，禁止继续写入真实网络
    if (m === 'sim' && prev !== 'sim') {
      if (socket || sending.value) {
        stopSendSilent()
        ui.toast('已断开现有长连接 / 取消进行中的请求：模拟执行不会建立或写入真实网络连接')
      }
    }
  }
  /** 当前接口协议种类（D03：UI 执行位置选择器 / 发送按钮共用支持表） */
  const execKind = computed<ExecKind>(() => kindOf(items.value[current.value]?.m ?? 'GET'))
  /** 集合运行器勾选项（接口下标集合；自动化测试页与场景侧栏共享，A07/F05） */
  const runnerSelected = ref<Set<number>>(new Set())
  /**
   * 批量运行级认证覆盖（测试页运行栏「认证」临时指定，P0·08）：
   * 仅在批量运行期间生效；接口自带凭据的显式配置优先，其余接口临时套用。
   * 值不落盘、不写入报告 / 导出；运行结束后由运行器清除。
   */
  const runAuthOverride = ref<{ type: string; token?: string; cfg?: AuthConfig } | null>(null)
  function setRunAuthOverride(v: { type: string; token?: string; cfg?: AuthConfig } | null): void {
    runAuthOverride.value = v
  }
  function clearRunAuthOverride(): void {
    runAuthOverride.value = null
  }
  /**
   * 认证步骤（测试页「运行前先取 token」，P1·16）：运行时先单独调用该接口，
   * 按路径提取字段存入运行变量并自动以 Bearer 注入后续请求；运行结束清除。
   */
  const runAuthStep = ref<{ apiId: string; path: string; varName: string } | null>(null)
  function setRunAuthStep(v: { apiId: string; path: string; varName: string } | null): void {
    runAuthStep.value = v
  }
  function clearRunAuthStep(): void {
    runAuthStep.value = null
  }
  const historyList = ref<HistoryRow[]>(
    transient ? [] : saved.history?.length
      ? saved.history
      : saved.historyCleared
        ? [] // F03：用户显式清空过历史，刷新后不再补样例
        : [
            [0, '14:26:08', 128, 0],
            [1, '14:21:55', 167, 0],
            [10, '14:19:23', 304, 0],
          ],
  )
  /** 历史被显式清空（持久化标记；防止初始化补种子，F03） */
  const historyCleared = ref(saved.historyCleared === true)
  /** 真实执行响应快照（接口下标 → 响应；内存态不落盘） */
  const live = ref<Record<number, LiveResponse>>({})
  /** P1·05：规则修改后未重新执行的规则 ID 集（断言结果行标 stale「基于上次规则」；重新执行后清空） */
  const staleByResponse = new WeakMap<LiveResponse, Set<string>>()
  function staleIds(row: LiveResponse) {
    if (!staleByResponse.has(row)) staleByResponse.set(row, reactive(new Set<string>()))
    return staleByResponse.get(row)!
  }
  /**
   * W07：冻结的请求上下文与原始请求（仅内存，不落盘）。
   * - frozenRequests：requestId → 点击发送时冻结的上下文 + 请求快照（供迟到响应归档 / 按原上下文重试）
   * - downloadIds：仅对成功保存实际请求快照的截断响应开放复核，不延长响应正文的生命周期。
   */
  const frozenRequests = new Map<
    string,
    { context: RequestExecContext; request: ExecRequest; itemIndex: number; dynamic: Dynamics }
  >()
  // 按请求保存最近响应。切换数据源时一并清理，历史持久化仍只包含元数据。
  const responses = shallowReactive(new Map<string, LiveResponse>())
  const downloadIds = new WeakMap<LiveResponse, string>()
  let requestEpoch = 0
  function newRequestId(): string {
    return newExecRequestId()
  }
  /** F14：完整下载独立通道状态（不写入响应快照 / 历史） */
  const fullDownload = ref<FullDownloadState>({ status: 'idle', message: '' })
  /** 真实执行句柄：统一取消信号 + WS 会话（连接建立后常驻收发） */
  let socket: WsSession | undefined
  /** WS 会话所属的响应快照与接口下标（会话帧继续写入对应行） */
  let wsRow: LiveResponse | undefined
  let wsIdx = -1
  /** WS 已建连且属于当前接口（响应式视图态；A10：连接中 / 发消息 / 断开三态） */
  const wsOpen = ref(false)
  /** MCP 真实发现结果（null = 尚未发现，视图回退内置工具名） */
  const mcpDiscovered = ref<string[] | null>(null)
  const discovering = ref(false)
  /** A2A Agent Card（真实拉取文本；空 = 未拉取） */
  const agentCardText = ref('')
  const cardLoading = ref(false)

  function finishPending(id: string, abort = false) {
    const task = pending.get(id)
    if (!task) return
    window.clearInterval(task.timer)
    pending.delete(id)
    if (abort) task.abort.abort()
  }

  function resetRequests() {
    requestEpoch++
    stopSendSilent()
    frozenRequests.clear()
    responses.clear()
    live.value = {}
  }

  /* ---------------- 本地持久化（Bruno 式 local-first：改动即落盘） ---------------- */
  function sessionSnapshot(): Workbench {
    return { items: items.value, current: current.value, opened: opened.value,
      closed: [...closed.value], stars: [...stars.value], history: historyList.value,
      historyCleared: historyCleared.value, collection }
  }

  function snapshot(saveId?: string): Workbench {
    const data = sharedSnapshot(sessionSnapshot(), saveId)
    data.items = apiItemsToRefs(data.items)
    data.history = data.history.slice(0, MAX_HISTORY)
    return JSON.parse(JSON.stringify(data)) as Workbench
  }

  /** 用持久化集合配置覆盖响应式 collection（兼容旧数据并归一） */
  const applyCollectionFrom = (src?: Partial<CollectionConfig>): void => {
    Object.assign(collection, normalizeCollectionConfig(src))
  }

  /** 应用一份持久化快照到响应式状态（跨标签合并 / 冲突解决 / 采用远端版本） */
  const applyPersisted = (p: Workbench): void => {
    // 另一页合并不应关闭本页尚未保存的临时标签。
    const session = sessionSnapshot()
    const scratch = session.items.filter(x => x.scratch && !p.items.some(y => y.id === x.id))
    if (scratch.length) {
      const all = [...p.items, ...scratch]
      const local = reindex(session, all)
      const remote = reindex(p, all)
      p = { ...remote, opened: [...new Set([...remote.opened, ...local.opened.filter(i => all[i]?.scratch)])],
        current: session.items[session.current]?.scratch ? local.current : remote.current,
        history: [...local.history.filter(row => all[row[0]]?.scratch), ...remote.history] }
    }
    const rawItems = normalizeApiList(Array.isArray(p.items) ? p.items : [])
    const hydrated = resolveRefsSyncDeep(rawItems)
    if (hydrated.missing > 0)
      secretRefNotice.value = `检测到 ${hydrated.missing} 个密钥引用（SecretRef）暂时无法读取：请在桌面客户端补齐对应密钥后再发送请求。`
    const nextItems = hydrated.value
    items.value = nextItems
    const nextCurrent = Number.isInteger(p.current) && nextItems[p.current!] ? p.current! : 0
    current.value = nextCurrent
    const open = Array.isArray(p.opened) ? [...new Set(p.opened.filter((i) => nextItems[i]))] : []
    opened.value = open.length ? open : nextItems.length ? [nextCurrent] : []
    if (nextItems.length && !opened.value.includes(nextCurrent)) opened.value.push(nextCurrent)
    closed.value = new Set(Array.isArray(p.closed) ? p.closed : [])
    stars.value = new Set(Array.isArray(p.stars) ? p.stars.filter((i) => nextItems[i]) : [])
    if (Array.isArray(p.history)) historyList.value = p.history
    historyCleared.value = p.historyCleared === true
    applyCollectionFrom(p.collection)
    live.value = {}
  }

  /** F02：桌面安全存储异步初始化 + 补齐密钥引用（hydrateApisSecrets）；缺失引用给出提示 */
  async function initSecretsStorage(): Promise<void> {
    let available = false
    try {
      available = !!(await Promise.resolve(SecretKit.secretsAvailable?.()))
    } catch {
      available = false
    }
    secretsUsableSync = available
    const rawSaved = JSON.parse(JSON.stringify(saved)) as ApisPersisted
    const refCount = countSecretRefs(rawSaved)
    if (!available) {
      if (refCount > 0 && !secretRefNotice.value)
        secretRefNotice.value = `检测到 ${refCount} 个密钥引用（SecretRef），但当前环境不支持系统安全存储：请在桌面客户端打开并补齐密钥后再发送请求。`
      return
    }
    if (!refCount) return
    const keys = collectSecretKeys(rawSaved)
    try {
      if (typeof SecretKit.initSecrets === 'function' && keys.length)
        await Promise.resolve(SecretKit.initSecrets(keys))
    } catch {
      /* 初始化失败继续尝试缓存解析 */
    }
    const origItems = Array.isArray(rawSaved.items) ? rawSaved.items : []
    if (!origItems.length) return
    const hydratedClone = JSON.parse(JSON.stringify(origItems)) as ApiItem[]
    let result: unknown
    try {
      if (typeof SecretKit.hydrateApisSecrets === 'function')
        result = await Promise.resolve(SecretKit.hydrateApisSecrets(hydratedClone))
    } catch {
      result = undefined
    }
    let resolvedItems: ApiItem[] = hydratedClone
    if (Array.isArray(result)) resolvedItems = result as ApiItem[]
    else if (result && typeof result === 'object') {
      const o = result as Record<string, unknown>
      if (Array.isArray(o.items)) resolvedItems = o.items as ApiItem[]
      else if (Array.isArray(o.apis)) resolvedItems = o.apis as ApiItem[]
    }
    // 原始引用结构 vs hydrate 结果，收集 ref → 明文 映射
    const map = new Map<string, string>()
    collectHydratedMap(origItems, resolvedItems, map)
    let missing = 0
    for (let i = 0; i < origItems.length; i += 1) {
      const oi = origItems[i]
      const hi = resolvedItems[i]
      if (!oi || !hi || oi.id !== hi.id) continue
      const ci = items.value.find((x) => x.id === oi.id)
      if (!ci) continue
      const walk = (ov: unknown, hv: unknown, cv: unknown): unknown => {
        if (typeof ov === 'string' && isSecretRefValue(ov)) {
          const val = map.get(ov) ?? readSecretRef(ov)
          if (val !== undefined) return val
          missing += 1
          return cv
        }
        if (Array.isArray(ov) && Array.isArray(hv) && Array.isArray(cv)) {
          for (let j = 0; j < ov.length; j += 1) cv[j] = walk(ov[j], hv[j], cv[j])
          return cv
        }
        if (
          ov &&
          hv &&
          cv &&
          typeof ov === 'object' &&
          typeof hv === 'object' &&
          typeof cv === 'object'
        ) {
          const oo = ov as Record<string, unknown>
          const ho = hv as Record<string, unknown>
          const co = cv as Record<string, unknown>
          for (const k of Object.keys(oo)) {
            if (k in ho && k in co) co[k] = walk(oo[k], ho[k], co[k])
          }
          return cv
        }
        return cv
      }
      walk(oi, hi, ci)
    }
    if (missing > 0)
      secretRefNotice.value = `有 ${missing} 个密钥引用（SecretRef）在系统安全存储中缺失：请在设置中补填对应密钥后再发送请求（缺失引用不会以明文占位符发送）。`
    else if (secretRefNotice.value) secretRefNotice.value = ''
  }

  type Choice = 'local' | 'remote' | 'copy'
  const persistenceIssue = ref('')
  let lastSaveMessage = ''
  function saveFeedback(message: string) {
    lastSaveMessage = message
    ui.toast(message)
  }
  const unresolved = ref(false)
  let conflict: { raw: string; saveId?: string; local: Workbench } | undefined
  function reopenConflict() {
    if (conflict) scheduleCommit(conflict.saveId, undefined, true)
  }
  let base = snapshot()

  let saveFolder: ((id: string) => Promise<boolean>) | null = null
  function setFolderWriter(writer: typeof saveFolder) {
    saveFolder = writer
  }

  function commit(saveId?: string, choice?: Choice, reopen = false): void {
    if (transient) return
    if (saveFolder) return
    try {
      const raw = localStorage.getItem('specferry.workbench.v1')
      if (conflict && !choice && !saveId && raw === conflict.raw && !reopen) return
      const local = snapshot(saveId)
      if (choice && (conflict?.raw !== raw || !sameJson(conflict.local.items, local.items))) {
        choice = undefined
        reopen = true
      }
      let target = local
      if (raw !== null && raw !== baseline) {
        const external = JSON.parse(raw) as Workbench
        if (!isValidPersisted(external)) throw new Error('无效的集合')
        const { merged, conflicts } = mergeSnapshots(base, local, external)
        target = merged
        if (conflicts.length && !choice) {
          const notify =
            !conflict || reopen || !!saveId || ui.modal?.component === PersistConflictDialog
          persistenceIssue.value = '保存冲突'
          unresolved.value = true
          conflict = { raw, saveId, local }
          if (ui.message === lastSaveMessage) ui.toast('')
          if (notify && (!ui.modal || ui.modal.component === PersistConflictDialog)) {
            ui.openModal({
              title: '处理保存冲突',
              component: PersistConflictDialog,
              props: {
                conflicts: conflicts.map(({ id, name }) => {
                  const original = base.items.find((x) => x.id === id)
                  return {
                    id,
                    name,
                    local: changedFields(
                      original,
                      local.items.find((x) => x.id === id),
                    ),
                    remote: changedFields(
                      original,
                      external.items.find((x) => x.id === id),
                    ),
                  }
                }),
                onChoose: (action: Choice) => scheduleCommit(saveId, action),
              },
            })
          }
          return
        }
        // 默认合并在冲突项采用已存版本。对调两方只改变冲突项的取舍。
        if (choice === 'local')
          target = reindex(merged, mergeSnapshots(base, external, local).merged.items)
        if (choice === 'copy') {
          const used = new Set(merged.items.map((x) => x.id ?? ''))
          for (const entry of conflicts) {
            const src = local.items.find((x) => x.id === entry.id)
            if (!src) continue
            const clone = structuredClone(src)
            clone.id = makeUniqueId('req', used)
            clone.name += ' 副本'
            clone.bodyFields = (clone.bodyFields ?? []).map(
              (r) => [r[0], r[1], r[2], r[3], r[4], newFieldId()] as BodyFieldRow,
            )
            clone.dirty = false
            clone.examples = (clone.examples ?? []).map((ex) => ({ ...ex, id: newLocalId('ex') }))
            clone.defaultExampleId = clone.examples[0]?.id
            merged.items.push(clone)
          }
        }
      }
      const next = JSON.stringify(target)
      if (raw !== next && !writeRaw('workbench.v1', next)) throw new Error('写入失败')
      baseline = next
      base = JSON.parse(next) as Workbench
      const savedItem = saveId && items.value.find((x) => x.id === saveId)
      const wasScratch = savedItem && savedItem.scratch
      if (target !== local && !sameJson(target, local)) applyPersisted(target)
      else if (savedItem) {
        savedItem.dirty = false
        if (wasScratch) savedItem.scratch = false
      }
      if (conflict && ui.modal?.component === PersistConflictDialog) ui.closeModal()
      conflict = undefined
      unresolved.value = false
      persistenceIssue.value = ''
      if (choice)
        saveFeedback(
          {
            local: '已保留我的版本',
            remote: '已采用已存版本',
            copy: '冲突项已另存为副本，其余改动已合并',
          }[choice],
        )
      else if (saveId)
        saveFeedback(wasScratch ? '已保存 · 快捷请求已转正为集合接口' : '已保存到本地')
    } catch {
      persistenceIssue.value = '写入失败'
      if (ui.message === lastSaveMessage) ui.toast('')
    }
  }

  function scheduleCommit(saveId?: string, choice?: Choice, reopen = false): void {
    const run = () => commit(saveId, choice, reopen)
    if (navigator.locks?.request && !isPageLeaving()) {
      void navigator.locks.request('specferry.workbench.v1', run).catch(() => {
        persistenceIssue.value = '写入失败'
        ui.toast('保存失败，请重试')
      })
    } else run()
  }

  if (!transient) persistWatch(
    'workbench.v1',
    [
      items,
      current,
      opened,
      closed,
      stars,
      historyList,
      historyCleared,
      () => JSON.stringify(collection),
    ],
    snapshot,
    { enabled: () => !saveFolder, commit: () => scheduleCommit() },
  )
  if (migrated) {
    commit()
    try {
      if (baseline && isValidPersisted(JSON.parse(baseline)))
        localStorage.removeItem('specferry.' + LEGACY_KEY)
    } catch {
      /* 写入失败或存储受限时保留旧数据 */
    }
  }

  /** 清除本机持久化并重置为种子数据（设置页"恢复初始状态"入口） */
  const resetLocal = (): void => {
    try {
      localStorage.removeItem('specferry.workbench.v1')
      localStorage.removeItem('specferry.apis.workbench')
    } catch {
      /* 忽略 */
    }
    items.value = normalizeApiList(createApis())
    current.value = 0
    opened.value = [0]
    closed.value = new Set([2, 4])
    stars.value = new Set()
    historyList.value = [
      [0, '14:26:08', 128, 0],
      [1, '14:21:55', 167, 0],
      [10, '14:19:23', 304, 0],
    ]
    historyCleared.value = false
    applyCollectionFrom(createCollectionConfig())
    runnerSelected.value = new Set()
    undoState = null
    lastDeleted.value = null
    resetRequests()
    Object.keys(runVars).forEach((k) => delete runVars[k])
    ui.toast('已恢复初始接口集合')
  }

  /* 模拟执行器数据源注入（sample/allEvents 仅模拟执行使用） */
  configureSimulator({ sample: () => sample(), events: () => allEvents() })

  /* ---------------- 计算与工具 ---------------- */
  /** 空集合占位条目（稳定引用，仅用于视图安全渲染，不会被写入 items） */
  const emptyItem = emptyApi()

  /** 当前接口条目（原型 item()；空集合时返回占位条目） */
  const item = (): ApiItem => items.value[current.value] ?? items.value[0] ?? emptyItem

  /** 是否流式协议（原型 stream()；TCP / Socket.IO / Webhook 入站同为帧流） */
  const stream = computed(() => ['A2A', 'WS', 'SSE', 'SIO', 'TCP', 'WEBHOOK'].includes(item().m))

  /** 指定接口的协议配置（按目标接口取，不读取当前标签的 cfg()） */
  const cfgAt = (idx: number): ProtoConfig => {
    const x = items.value[idx]
    if (!x) return {}
    return x.config || defaults[x.m as keyof typeof defaults] || {}
  }

  /** 当前协议配置（原型 cfg()：item.config 缺省回退 defaults） */
  const cfg = (): ProtoConfig => cfgAt(current.value)

  /** 当前接口的协议种类 */
  const proto = computed(() => protoOf(item().m))

  /** 环境行：[名称, baseUrl, 示例 orderId]（兼容旧视图；真源是 v2 任意变量环境） */
  const envRow = computed<[string, string, string]>(() => {
    const e = project.envs?.[project.envIndex] ?? project.envs?.[0]
    if (!e) return fallbackEnv
    const val = (key: string): string => e.vars.find((v) => v.key === key && v.enabled !== false)?.value ?? ''
    return [e.name, val('baseUrl'), val('orderId')]
  })

  /** 目录配置祖先链（远 → 近；不含请求自身；键为 `g/path`） */
  function folderConfigChainAt(idx: number): { path: string; cfg: FolderConfig }[] {
    const x = items.value[idx]
    if (!x || !x.folder) return []
    const segs = x.folder.split('/').filter(Boolean)
    const out: { path: string; cfg: FolderConfig }[] = []
    const map = collection.folderConfigs ?? {}
    for (let i = 1; i <= segs.length; i++) {
      const path = x.g + '/' + segs.slice(0, i).join('/')
      const fc = map[path]
      if (fc && typeof fc === 'object') out.push({ path, cfg: fc })
    }
    return out
  }

  /** 组装变量作用域层（低 → 高：全局 → 集合 → 目录(远→近) → 环境 → 运行变量） */
  function layersFor(
    idx = current.value,
    extraRun?: Record<string, string>,
    envIdx?: number,
  ): VarLayer[] {
    const toVar = (r: VariableRow): VarEntry => ({
      key: r.key,
      value: r.value,
      enabled: r.enabled !== false,
      secret: r.secret === true || r.type === 'secret',
    })
    const collectionVars = normalizeVariableRows(collection.variables).map(toVar)
    const folderLayers: VarLayer[] = folderConfigChainAt(idx)
      .filter((f) => Array.isArray(f.cfg.variables) && f.cfg.variables!.length > 0)
      .map((f) => ({
        label: '目录·' + f.path.split('/').slice(1).join('/'),
        vars: normalizeVariableRows(f.cfg.variables).map(toVar),
      }))
    const ei = envIdx === undefined ? (project.envIndex ?? 0) : envIdx
    const env = project.envs?.[ei] ?? (envIdx === undefined ? project.envs?.[0] : undefined)
    return [
      { label: '全局变量', vars: project.globalVars ?? [] },
      { label: '集合·' + (collection.name || '未命名集合'), vars: collectionVars },
      ...folderLayers,
      { label: '环境·' + (env?.name ?? '未选择'), vars: env?.vars ?? [] },
      { label: '运行变量', vars: { ...runVars, ...extraRun } },
    ]
  }

  // 预览与第一次发送共享取值。后续每次新发替换该接口的求值器，异步执行继续持有原作用域。
  const previews = shallowReactive(new WeakMap<ApiItem, Dynamics>())
  const usedPreviews = new WeakSet<Dynamics>()
  const requestScopes = new WeakMap<Record<string, string>, Dynamics>()
  function previewAt(idx: number) {
    const api = items.value[idx]
    if (!api) return dynamicValue
    if (!previews.has(api)) previews.set(api, requestDynamics())
    return previews.get(api)!
  }
  function scopeFor(vars: Record<string, string>, dynamic: Dynamics) {
    // 代理仅提供独立的键。setRun 仍写回调用方提供的对象。
    const scope = new Proxy(vars, {})
    requestScopes.set(scope, dynamic)
    return scope
  }
  /** 变量解析（指定接口下标） */
  const resolveAt = (
    s: string,
    idx: number,
    extraRun?: Record<string, string>,
    envIdx?: number,
  ): string => resolveVars(s, layersFor(idx, extraRun, envIdx),
    (extraRun && requestScopes.get(extraRun)) ?? previewAt(idx)).text

  /** 变量解析（当前接口；兼容旧调用） */
  const resolve = (s: string): string => resolveAt(s, current.value)

  /** 变量解析明细（调试面板展示来源链 / 未解析变量） */
  const resolveDetail = (s: string, idx = current.value, envIdx?: number) =>
    resolveVars(s, layersFor(idx, undefined, envIdx), previewAt(idx))

  /** 认证来源：显式认证 > 最近目录配置（含显式“无需认证”） > 集合配置 */
  function authSourceAt(idx: number): {
    auth: string
    token: string
    cfg: AuthConfig
    source: string
  } {
    const x = items.value[idx]
    if (!x) return { auth: '无需认证', token: '', cfg: {}, source: '系统默认' }
    const rawAuth = (x.auth ?? '').trim()
    if (rawAuth && rawAuth !== '继承集合') {
      return { auth: rawAuth, token: x.token ?? '', cfg: x.authConfig ?? {}, source: '本接口显式配置' }
    }
    const chain = folderConfigChainAt(idx)
    for (let i = chain.length - 1; i >= 0; i--) {
      const fc = chain[i]!.cfg
      const fa = (fc.auth ?? '').trim()
      if (fa) {
        const label = chain[i]!.path.split('/').slice(1).join('/')
        return {
          auth: fa,
          token: fc.token ?? '',
          cfg: fc.authConfig ?? {},
          source: `目录「${label}」配置`,
        }
      }
    }
    const ca = (collection.auth || '无需认证').trim()
    return {
      auth: ca,
      token: collection.token ?? '',
      cfg: collection.authConfig ?? {},
      source: ca && ca !== '无需认证' ? '集合配置' : '集合默认（无需认证）',
    }
  }

  /** 生效认证（仅“继承集合”时回落到目录 / 集合级配置；显式“无需认证”始终关闭） */
  function effectiveAuthAt(
    idx: number,
    extraRun?: Record<string, string>,
    envIdx?: number,
  ): {
    type: string
    token: string
    cfg: AuthConfig
    source: string
  } {
    const x = items.value[idx]
    if (!x) return { type: '无需认证', token: '', cfg: {}, source: '系统默认' }
    const src = authSourceAt(idx)
    const R = (s?: string): string => (s ? resolveAt(s, idx, extraRun, envIdx) : '')
    // 运行级覆盖（P0·08）：接口自带凭据（Bearer / Basic / API Key…）优先；
    // 「无需认证」（含导入默认）视为未单独配置，让位给本次运行的临时认证
    const ov = runAuthOverride.value
    const hasOwnCredential = src.source === '本接口显式配置' && src.auth !== '无需认证'
    if (ov && !hasOwnCredential) {
      return {
        type: ov.type || '无需认证',
        token: R(ov.token ?? ''),
        source: '本次运行临时指定',
        cfg: {
          username: R(ov.cfg?.username ?? ''),
          password: R(ov.cfg?.password ?? ''),
          apiKeyName: R(ov.cfg?.apiKeyName ?? ''),
          apiKeyValue: R(ov.cfg?.apiKeyValue ?? ''),
          apiKeyIn: ov.cfg?.apiKeyIn ?? 'header',
          jwtToken: R(ov.cfg?.jwtToken ?? ''),
          jwtSecret: R(ov.cfg?.jwtSecret ?? ''),
          jwtPayload: R(ov.cfg?.jwtPayload ?? ''),
          oauth2Token: R(ov.cfg?.oauth2Token ?? ''),
          oauth2TokenType: R(ov.cfg?.oauth2TokenType ?? '') || 'Bearer',
        },
      }
    }
    let type = src.auth || '无需认证'
    if (type === '继承集合') type = '无需认证'
    const cfg = src.cfg ?? {}
    return {
      type,
      token: R(src.token),
      source: src.source,
      cfg: {
        username: R(cfg.username),
        password: R(cfg.password),
        apiKeyName: R(cfg.apiKeyName),
        apiKeyValue: R(cfg.apiKeyValue),
        apiKeyIn: cfg.apiKeyIn ?? 'header',
        jwtToken: R(cfg.jwtToken),
        jwtSecret: R(cfg.jwtSecret),
        jwtPayload: R(cfg.jwtPayload),
        oauth2Token: R(cfg.oauth2Token),
        oauth2TokenType: R(cfg.oauth2TokenType) || 'Bearer',
      },
    }
  }

  /** Basic 认证头编码（支持中文） */
  function basicAuth(username: string, password: string): string {
    const raw = `${username}:${password}`
    try {
      return 'Basic ' + btoa(String.fromCharCode(...new TextEncoder().encode(raw)))
    } catch {
      return 'Basic ' + btoa(raw)
    }
  }

  /** 认证产生的请求头、查询参数与 Cookie（Basic 仅在用户名 / 密码非空时注入；API Key 需名称） */
  function authPartsAt(
    idx: number,
    extraRun?: Record<string, string>,
    envIdx?: number,
  ): { headers: [string, string][]; query: [string, string][]; cookies: [string, string][] } {
    const a = effectiveAuthAt(idx, extraRun, envIdx)
    const headers: [string, string][] = []
    const query: [string, string][] = []
    const cookies: [string, string][] = []
    if (a.type === 'Bearer Token' && a.token) headers.push(['Authorization', 'Bearer ' + a.token])
    else if (a.type === 'Basic Auth') {
      const u = a.cfg.username ?? ''
      const p = a.cfg.password ?? ''
      if (u || p) headers.push(['Authorization', basicAuth(u, p)])
    } else if (a.type === 'API Key' && a.cfg.apiKeyName) {
      const entry: [string, string] = [a.cfg.apiKeyName, a.cfg.apiKeyValue ?? '']
      if (a.cfg.apiKeyIn === 'query') query.push(entry)
      else if (a.cfg.apiKeyIn === 'cookie') cookies.push(entry)
      else headers.push(entry)
    } else if (a.type === 'JWT Bearer') {
      let token = a.cfg.jwtToken ?? ''
      if (!token) {
        const signed = signJwtHs256(a.cfg.jwtPayload ?? '', a.cfg.jwtSecret ?? '')
        if (signed.token) token = signed.token
      }
      if (token) headers.push(['Authorization', 'Bearer ' + token])
    } else if (a.type === 'OAuth 2.0') {
      const token = a.cfg.oauth2Token ?? ''
      if (token) headers.push(['Authorization', `${a.cfg.oauth2TokenType || 'Bearer'} ${token}`])
    }
    // Digest Auth 需要先收到 401 质询，由执行层在响应后补发 Authorization
    return { headers, query, cookies }
  }

  function effectiveQueryRowsAt(
    idx: number,
    extraRun?: Record<string, string>,
    envIdx?: number,
    address?: string,
  ) {
    const resolve = (s: string) => resolveAt(s, idx, extraRun, envIdx)
    const layers = queryLayers()
    layers.add(collection.query, '集合', resolve)
    for (const f of folderConfigChainAt(idx))
      layers.add(f.cfg.query, '目录·' + f.path.split('/').slice(1).join('/'), resolve)
    const x = items.value[idx]
    const url = (address ?? resolve(x?.url ?? '')).split('#')[0]!
    const inline = new URLSearchParams(url.includes('?') ? url.slice(url.indexOf('?') + 1) : '')
    layers.add(x?.params.filter(r => !r[2] || r[2] === 'Query'), '本接口', resolve, inline)
    return layers.rows()
  }

  /** 生效请求默认配置（请求显式非默认值 > 目录远到近 > 集合 > 系统默认） */
  function effectiveRequestDefaultsAt(
    idx: number,
    extraRun?: Record<string, string>,
    envIdx?: number,
  ): RequestDefaults & { timeoutMs: number; followRedirects: boolean; sources: string[] } {
    const merged: RequestDefaults = {}
    const sources: string[] = []
    const apply = (d: RequestDefaults | undefined, label: string): void => {
      if (!d) return
      let touched = false
      if (typeof d.timeoutMs === 'number' && d.timeoutMs > 0) {
        merged.timeoutMs = d.timeoutMs
        touched = true
      }
      if (typeof d.followRedirects === 'boolean') {
        merged.followRedirects = d.followRedirects
        touched = true
      }
      if (typeof d.maxRedirects === 'number' && d.maxRedirects >= 0) {
        merged.maxRedirects = d.maxRedirects
        touched = true
      }
      if (typeof d.encodeUrl === 'boolean') {
        merged.encodeUrl = d.encodeUrl
        touched = true
      }
      if (d.defaultContentType) {
        merged.defaultContentType = d.defaultContentType
        touched = true
      }
      if (touched) sources.push(label)
    }
    apply(collection.requestDefaults, '集合')
    for (const f of folderConfigChainAt(idx))
      apply(f.cfg.requestDefaults, '目录·' + f.path.split('/').slice(1).join('/'))
    const x = items.value[idx]
    // 请求级仅在显式偏离系统默认值时覆盖（60s / 跟随重定向为默认值）
    if (x && typeof x.timeoutMs === 'number' && x.timeoutMs > 0 && x.timeoutMs !== 60_000) {
      merged.timeoutMs = x.timeoutMs
      sources.push('本接口')
    }
    if (x && x.followRedirects === false) {
      merged.followRedirects = false
      sources.push('本接口')
    }
    return {
      timeoutMs: merged.timeoutMs ?? 60_000,
      followRedirects: merged.followRedirects ?? true,
      maxRedirects: merged.maxRedirects,
      encodeUrl: merged.encodeUrl,
      defaultContentType: merged.defaultContentType
        ? resolveAt(merged.defaultContentType, idx, extraRun, envIdx)
        : undefined,
      sources,
    }
  }

  /** 生效前置 / 后置操作块（集合 → 目录远到近；请求级 legacy 脚本由执行层追加） */
  function effectiveActionsAt(
    idx: number,
    phase: 'pre' | 'post',
  ): { block: ActionBlock; source: string }[] {
    const out: { block: ActionBlock; source: string }[] = []
    const coll = phase === 'pre' ? collection.preActions : collection.postActions
    for (const block of coll ?? []) out.push({ block, source: '集合' })
    for (const f of folderConfigChainAt(idx)) {
      const list = phase === 'pre' ? f.cfg.preActions : f.cfg.postActions
      const label = '目录·' + f.path.split('/').slice(1).join('/')
      for (const block of list ?? []) out.push({ block, source: label })
    }
    return out
  }

  /** 生效配置明细（供请求页 / 集合设置预览与来源展示；不改变落盘数据） */
  function effectiveConfigAt(idx = current.value): {
    headers: { name: string; value: string; source: string }[]
    query: { name: string; value: string; source: string }[]
    variables: { key: string; value: string; source: string; secret: boolean }[]
    auth: { type: string; source: string; headerPreview: string }
    defaults: RequestDefaults & { timeoutMs: number; followRedirects: boolean; sources: string[] }
    preActions: { block: ActionBlock; source: string }[]
    postActions: { block: ActionBlock; source: string }[]
    assertRules: { rule: AssertRule; source: string }[]
    issues: string[]
  } {
    const x = items.value[idx]
    const headerMap = new Map<string, { name: string; value: string; source: string }>()
    const putH = (row: ParamRow, source: string): void => {
      if (row[4] || !row[0]) return
      headerMap.set(row[0].toLowerCase(), { name: row[0], value: row[1], source })
    }
    for (const r of collection.headers ?? []) putH(r, '集合')
    for (const f of folderConfigChainAt(idx)) {
      const label = '目录·' + f.path.split('/').slice(1).join('/')
      for (const r of f.cfg.headers ?? []) putH(r, label)
    }
    for (const r of x?.headers ?? []) putH(r, '本接口')
    const vars: { key: string; value: string; source: string; secret: boolean }[] = []
    for (const layer of layersFor(idx)) {
      if (Array.isArray(layer.vars)) {
        for (const row of layer.vars) {
          if (!row || !row.key || row.enabled === false) continue
          vars.push({
            key: row.key,
            value: String(row.value ?? ''),
            source: layer.label,
            secret: !!row.secret,
          })
        }
      } else {
        for (const [k, v] of Object.entries(layer.vars))
          vars.push({ key: k, value: String(v ?? ''), source: layer.label, secret: false })
      }
    }
    const auth = effectiveAuthAt(idx)
    const parts = authPartsAt(idx)
    const preview = [
      ...parts.headers.map(([k, v]) => `${k}: ${v}`),
      ...parts.query.map(([k, v]) => `${k}=${v} (Query)`),
      ...parts.cookies.map(([k, v]) => `${k}=${v} (Cookie)`),
    ].join('\n')
    const preActions = effectiveActionsAt(idx, 'pre')
    if (x?.pre?.trim())
      preActions.push({
        block: createAction('script', 'pre', { name: '请求前置脚本', script: x.pre }),
        source: '本接口',
      })
    const postActions = effectiveActionsAt(idx, 'post')
    if (x?.post?.trim())
      postActions.push({
        block: createAction('script', 'post', { name: '请求后置脚本', script: x.post }),
        source: '本接口',
      })
    if (x?.assert?.trim())
      postActions.push({
        block: createAction('script', 'post', { name: '请求断言脚本', script: x.assert }),
        source: '本接口',
      })
    const assertRules: { rule: AssertRule; source: string }[] = [
      ...(collection.assertRules ?? []).map((rule) => ({ rule, source: '集合' })),
      ...(x?.assertRules ?? []).map((rule) => ({ rule, source: '本接口' })),
    ]
    const issues = configIssues(collection)
    return {
      headers: [...headerMap.values()],
      query: effectiveQueryRowsAt(idx).map((r) => ({ name: r.name, value: r.value, source: r.source })),
      variables: vars,
      auth: { type: auth.type, source: auth.source, headerPreview: preview },
      defaults: effectiveRequestDefaultsAt(idx),
      preActions,
      postActions,
      assertRules,
      issues,
    }
  }

  /** 目录视角的生效配置明细（集合 → 目录链远到近），用于目录设置页继承预览 */
  function effectiveFolderConfigAt(pathKey: string): {
    headers: { name: string; value: string; source: string }[]
    query: { name: string; value: string; source: string }[]
    variables: { key: string; value: string; source: string; secret: boolean }[]
    auth: { type: string; source: string }
    defaults: RequestDefaults & { timeoutMs: number; followRedirects: boolean; sources: string[] }
    preActions: { block: ActionBlock; source: string }[]
    postActions: { block: ActionBlock; source: string }[]
    issues: string[]
  } {
    const [gStr, ...rest] = pathKey.split('/')
    const chain: { label: string; cfg: Partial<CollectionConfig> | FolderConfig }[] = [
      { label: '集合', cfg: collection },
    ]
    for (let i = 1; i <= rest.length; i++) {
      const key = gStr + '/' + rest.slice(0, i).join('/')
      const fc = collection.folderConfigs?.[key]
      if (fc) chain.push({ label: '目录·' + rest.slice(0, i).join('/'), cfg: fc })
    }
    const headerMap = new Map<string, { name: string; value: string; source: string }>()
    const query = queryLayers()
    const vars: { key: string; value: string; source: string; secret: boolean }[] = []
    const defaults: RequestDefaults = {}
    const defaultSources: string[] = []
    const preActions: { block: ActionBlock; source: string }[] = []
    const postActions: { block: ActionBlock; source: string }[] = []
    const issues: string[] = []
    let authType = '无需认证'
    let authSource = '集合'
    for (const layer of chain) {
      const cfg = layer.cfg as Partial<CollectionConfig> & Partial<FolderConfig>
      for (const r of cfg.headers ?? [])
        if (!r[4] && r[0]) headerMap.set(r[0].toLowerCase(), { name: r[0], value: r[1], source: layer.label })
      query.add(cfg.query, layer.label)
      // 集合集合变量在顶层由下方单独读取，避免把集合 cfg 当作 FolderConfig 处理
      if (layer.label !== '集合') {
        for (const r of normalizeVariableRows(cfg.variables))
          if (r.enabled !== false && r.key)
            vars.push({
              key: r.key,
              value: r.value,
              source: layer.label,
              secret: r.secret === true || r.type === 'secret',
            })
      }
      if (typeof (cfg as FolderConfig).auth === 'string' && (cfg as FolderConfig).auth!.trim()) {
        authType = (cfg as FolderConfig).auth!.trim()
        authSource = layer.label
      }
      const d = cfg.requestDefaults
      if (d) {
        if (typeof d.timeoutMs === 'number' && d.timeoutMs > 0) defaults.timeoutMs = d.timeoutMs
        if (typeof d.followRedirects === 'boolean') defaults.followRedirects = d.followRedirects
        if (typeof d.maxRedirects === 'number' && d.maxRedirects >= 0) defaults.maxRedirects = d.maxRedirects
        if (typeof d.encodeUrl === 'boolean') defaults.encodeUrl = d.encodeUrl
        if (d.defaultContentType) defaults.defaultContentType = d.defaultContentType
        defaultSources.push(layer.label)
      }
      for (const block of cfg.preActions ?? []) preActions.push({ block, source: layer.label })
      for (const block of cfg.postActions ?? []) postActions.push({ block, source: layer.label })
      if (layer.label !== '集合') issues.push(...configIssues(cfg))
    }
    for (const r of normalizeVariableRows(collection.variables))
      if (r.enabled !== false && r.key)
        vars.unshift({
          key: r.key,
          value: r.value,
          source: '集合',
          secret: r.secret === true || r.type === 'secret',
        })
    issues.unshift(...configIssues(collection))
    if (authType === '继承集合') authType = '无需认证'
    return {
      headers: [...headerMap.values()],
      query: query.rows(),
      variables: vars,
      auth: { type: authType, source: authSource },
      defaults: {
        ...defaults,
        timeoutMs: defaults.timeoutMs ?? 60_000,
        followRedirects: defaults.followRedirects ?? true,
        sources: defaultSources,
      },
      preActions,
      postActions,
      issues: [...new Set(issues)],
    }
  }

  /** 地址高亮：转义 + {{var}} 包 <mark>（原型 highlight()，供 v-html） */
  const highlight = (s: string): string =>
    s
      .replaceAll('&', '&amp;')
      .replaceAll('<', '&lt;')
      .replaceAll('>', '&gt;')
      .replaceAll('"', '&quot;')
      .replaceAll("'", '&#39;')
      .replace(/\{\{[^{}]+\}\}/g, (m) => '<mark>' + m + '</mark>')

  /** 完整请求地址（指定接口）：Path 参数先替换（{{k}} / {k}，只编码一次），再解析变量 +
   *  启用 Query 参数 + API Key 查询参数；地址已带查询串时用 & 续接，保留 # 片段（A13）。 */
  const buildUrlAt = (idx: number, extraRun?: Record<string, string>, envIdx?: number, mappedPath?:string): string => {
    const x = items.value[idx]
    if (!x) return ''
    let u = mappedPath??x.url
    for (const [k, v, t, , off] of x.params) {
      if (off || !k || t !== 'Path') continue
      const rawVal = resolveAt(v, idx, extraRun, envIdx)
      // 自引用占位符且未能解析：保留原样交由后续解析 / 未解析提示，不把 {{k}} 编码进地址
      if (rawVal === '{{' + k + '}}' || rawVal === '{' + k + '}') continue
      const enc = encodeURIComponent(rawVal)
      u = u.replaceAll('{{' + k + '}}', enc)
      if (k.includes('{') || k.includes('}')) continue
      u = u.replace(new RegExp('\\{' + escapeRegex(k) + '\\}', 'g'), enc)
    }
    // Query：集合公共参数 → 目录公共参数（远→近）→ 请求级参数，同名请求级覆盖
    const resolved = resolveAt(u, idx, extraRun, envIdx)
    const realQs = effectiveQueryRowsAt(idx, extraRun, envIdx, resolved).map(
      (r) => encodeURIComponent(r.name) + '=' + encodeURIComponent(r.value),
    )
    const auth = authPartsAt(idx, extraRun, envIdx)
    for (const [k, v] of auth.query)
      realQs.push(encodeURIComponent(k) + '=' + encodeURIComponent(v))
    // 已有查询串 / 片段时正确续接（A13）：/items?a=1 + 参数 b=2 → /items?a=1&b=2
    const hashIdx = resolved.indexOf('#')
    const main = hashIdx >= 0 ? resolved.slice(0, hashIdx) : resolved
    const frag = hashIdx >= 0 ? resolved.slice(hashIdx) : ''
    const joiner = main.includes('?') ? (/[?&]$/.test(main) ? '' : '&') : '?'
    return main + (realQs.length ? joiner + realQs.join('&') : '') + frag
  }

  /** 完整请求地址（当前接口；兼容旧调用） */
  const buildUrl = (): string => buildUrlAt(current.value)

  /** 树搜索匹配（原型 matches(x, q)） */
  const searchGroups = ref<string[]>([])
  const matches = (x: ApiItem, q: string): boolean =>
    [transient ? searchGroups.value[x.g] : groups[x.g], x.folder, x.name, x.url, x.m, protocolName(protoOf(x.m)), x.config?.transport]
      .join(' ')
      .toLowerCase()
      .includes(q.trim().toLowerCase())

  /** 树可见性：快捷请求不进树（仅标签页）+ 协议筛选 + 仅收藏 + 搜索（原型 available(x, i)） */
  const available = (i: number): boolean => {
    const x = items.value[i]
    return (
      !!x &&
      !x.scratch &&
      (filterBy.value === 'all' || protoOf(x.m) === filterBy.value) &&
      (!fav.value || stars.value.has(i)) &&
      matches(x, treeFilter.value)
    )
  }

  /** 启用行数（原型 cnt()） */
  const enabledCount = (rows: ParamRow[]): number => rows.filter((r) => !r[4]).length

  /** 请求页签定义：特殊协议有专属页签，否则 6 标准页签（原型 desktopRender tabs） */
  const reqTabDefs = computed<{ label: string; icon?: string }[]>(() => {
    const x = item()
    const sp = specialTabs[x.m]
    if (sp) return sp.map((label) => ({ label }))
    return [
      { label: '请求参数 ' + enabledCount(x.params) },
      { label: '请求头 ' + enabledCount(x.headers) },
      { label: '认证', icon: 'lock-keyhole' },
      { label: '请求体' },
      { label: '脚本' },
      { label: '断言' },
    ]
  })

  /** 请求页签右侧附加：特殊协议显示配置 tag，普通协议前两页显示批量编辑按钮 */
  const reqTabExtra = computed<{ tag?: string; batch?: boolean }>(() => {
    const x = item()
    if (specialTabs[x.m]) {
      const raw = {
        MCP: cfg().version,
        SSE: cfg().event,
        WS: cfg().channel,
        A2A: 'A2A ' + cfg().version,
        SIO: cfg().path,
        WEBHOOK: 'ANY',
        TCP: cfg().encoding === 'hex' ? 'HEX' : undefined,
        GRPC: cfg().service?.split('.').pop(),
        DUBBO: cfg().rpc,
      }[x.m as 'MCP' | 'SSE' | 'WS' | 'A2A' | 'SIO' | 'WEBHOOK' | 'TCP' | 'GRPC' | 'DUBBO']
      return { tag: raw ? String(raw) : undefined }
    }
    return { batch: reqTab.value < 2 }
  })

  /** 响应页签定义（头计数随真实响应变化；新增 Cookies 页签） */
  const resTabDefs = computed<{ label: string }[]>(() => {
    const rows = responseHeaders.value
    const cookies = responseCookies.value.length
    return [
      { label: streamResponse.value ? '事件流' : '响应体' },
      { label: '响应头 ' + rows.length },
      { label: 'Cookies ' + cookies },
      { label: '断言结果' },
      { label: '原始' },
    ]
  })

  /** 编辑器字段取值（原型 editor(k, v)：字段缺省时给模板默认值） */
  const editorValue = (key: string): string => {
    const x = item()
    if (key === 'message')
      return (
        x.message ??
        (x.m === 'WS'
          ? JSON.stringify({ subscribe: cfg().channel })
          : `${cfg().skill} · {{orderId}}`)
      )
    if (key.startsWith('args:')) {
      const [, t, tl] = key.split(':')
      const draft = x.argsDraft?.[`${t}_${tl}`]
      if (draft !== undefined) return draft
      return argsTemplate(Number(t), Number(tl))
    }

    return (x as unknown as Record<string, string>)[key] ?? ''
  }

  /** MCP 当前页签的工具默认参数（pretty JSON，原型 request() 的 args 编辑器初值） */
  const argsTemplate = (tab: number, tl: number): string => {
    // 真实发现的工具名与内置演示模板不一致时，不套用演示参数，给空对象
    const name = (tab === 0 && mcpDiscovered.value ? mcpDiscovered.value[tl] : tools[tab]?.[tl]) ?? ''
    const builtin = toolInfo[tab]?.[tl]
    if (builtin && name && builtin[0] !== name) return '{}'
    return JSON.stringify(JSON.parse(snippetsForTool(tab, tl)), null, 2)
  }

  /** 模拟响应体（原型 sample()；applied 分支由同步域写回）。仅模拟执行 / 未发送时的回退展示使用 */
  const sample = (idx = current.value): unknown => {
    const x = (items.value[idx] ?? item())
    const v: Record<string, string> = {}
    for (const r of x.params) if (!r[4]) v[r[0]] = r[1]
    const order: Record<string, unknown> = {
      orderId: resolveAt(v.orderId || '{{orderId}}', idx),
      status: 'PAID',
      amount: 299,
      currency: 'CNY',
      createdAt: '2026-12-16T14:25:08+08:00',
      items: [{ sku: 'SF-KB-01', name: '无线机械键盘', quantity: 1, price: 299 }],
      payment: { method: 'alipay', paid: true },
    }
    if (idx === 0 && !(v.include || '').includes('items')) delete order.items
    if (idx === 0 && !(v.include || '').includes('payment')) delete order.payment
    if (applied.value) order.deliveryDate = '2026-12-17'
    let out: unknown
    if (x.g === 1) out = { userId: 'U-10086', nickname: '林舟', role: 'Developer' }
    else if (x.g === 2) out = order.items
    else if (x.m === 'DELETE') out = { deleted: true }
    else if (idx === 2) out = { total: 1, page: Number(v.page) || 1, list: [order] }
    else out = order
    if (idx >= 14) out = { method: x.m, url: buildUrlAt(idx) }
    if (x.m === 'MCP')
      return [
        {
          jsonrpc: '2.0',
          id: 17,
          result: {
            content: [
              { type: 'text', text: tool.value ? '共 8 笔订单' : '订单已支付，预计明天送达' },
            ],
            isError: false,
          },
        },
        {
          jsonrpc: '2.0',
          id: 17,
          result: {
            contents: [
              {
                uri: tools[1]![tool.value] ?? '',
                text: tool.value ? 'Order schema' : '8 recent orders',
              },
            ],
          },
        },
        {
          jsonrpc: '2.0',
          id: 17,
          result: {
            messages: [
              {
                role: 'user',
                content: { type: 'text', text: tool.value ? '查看预计配送时间' : '总结订单状态' },
              },
            ],
          },
        },
      ][reqTab.value]
    return { code: 200, message: 'success', data: out }
  }

  /** 流式事件全集（原型 events() 的事件名列表）。仅模拟执行 / 未发送时的回退展示使用 */
  const allEvents = (idx = current.value): string[] => {
    const m = (items.value[idx] ?? item()).m
    if (m === 'A2A')
      return [
        '已读取 Agent Card',
        'Task 已提交',
        'WORKING · ' + cfgAt(idx).skill,
        'WORKING · 处理消息',
        'Artifact · 生成处理结果',
        'COMPLETED · 任务完成',
      ]
    if (m === 'WS')
      return [
        '101 Switching Protocols',
        '已发送 · ' + ((items.value[idx] ?? item()).message || cfgAt(idx).channel),
        '已订阅订单状态',
        '订单已支付',
        '订单正在打包',
        '订单已发货',
      ]
    return [
      'event: connected',
      'order.created',
      cfgAt(idx).event || 'order.paid',
      'order.confirmed',
      'order.packing',
      'order.shipped',
    ]
  }

  /* ---------------- 真实响应（live 快照优先，未发送回退模拟示例） ---------------- */
  /** 当前接口最近一次真实执行结果 */
  const liveRow = computed<LiveResponse | null>(() => live.value[current.value] ?? null)
  const liveError = computed(() => liveRow.value?.error ?? '')
  /** 失败阶段中文标签（docs/02 §1：失败必须标注阶段；无失败为空串） */
  const liveErrorPhase = computed(() => {
    const p = liveRow.value?.errorPhase
    return p ? (PHASE_LABEL[p] ?? p) : ''
  })

  /** 记录响应快照，超上限时淘汰最早条目（当前条目除外） */
  function rememberLive(idx: number, row: LiveResponse): void {
    live.value[idx] = row
    if (row.requestId) {
      responses.set(row.requestId, row)
      if (responses.size > MAX_LIVE_ROWS) {
        const oldest = responses.keys().next().value
        if (oldest) responses.delete(oldest)
      }
    }
    const keys = Object.keys(live.value)
    if (keys.length > MAX_LIVE_ROWS)
      for (const k of keys.slice(0, keys.length - MAX_LIVE_ROWS)) {
        const n = Number(k)
        if (n !== current.value) delete live.value[n]
      }
  }

  /** 状态徽标文本：未发送如实显示「未发送」；真实响应优先（网络层失败显示阶段）（A08） */
  const statusBadge = computed(() => {
    const l = liveRow.value
    if (!l) return '未发送'
    if (l.fromExample) return `示例 · ${l.status || '无状态'}`
    if (!l.ok) {
      const phase = l.errorPhase ? (PHASE_LABEL[l.errorPhase] ?? '') : ''
      if (!l.status) return phase || '请求失败'
      return `${l.status} ${l.statusText}`.trim() + (phase ? ' · ' + phase : '')
    }
    if (l.sim) return String(l.status) + (l.statusText ? ' ' + l.statusText.replace(/\s*\(simulated\)$/i, '') : '')
    if (item().m === 'WS') return '101 WS'
    return `${l.status}${l.statusText ? ' ' + l.statusText : ''}`
  })

  /** 响应大小徽标：未发送无真实数据，显示 —（不再伪造 1.24 KB）（A08） */
  const sizeLabel = computed(() => {
    const l = liveRow.value
    if (!l) return '—'
    const kb = l.sizeBytes / 1024
    const text =
      kb >= 1024
        ? (kb / 1024).toFixed(1) + ' MB'
        : kb >= 1
          ? kb.toFixed(1) + ' KB'
          : l.sizeBytes + ' B'
    return l.truncated ? text + ' · 已截断' : text
  })

  // 原始响应供断言与下载，展示和复制使用该次执行自己的凭据集合。
  const maskedBodies = shallowReactive(new WeakMap<LiveResponse, string>())
  const maskedHeaders = shallowReactive(new WeakMap<LiveResponse, [string,string][]>())
  function displayBody(row: LiveResponse) { return maskedBodies.get(row) ?? row.bodyText }
  const responseMasked = computed(() => !!liveRow.value && maskedBodies.has(liveRow.value))

  /** 响应体对象（JsonViewer 用）：真实响应尝试 JSON 解析，失败显示原文 */
  const responseBody = computed<unknown>(() => {
    const l = liveRow.value
    if (!l) return sample()
    try {
      return JSON.parse(displayBody(l)) as unknown
    } catch {
      return displayBody(l)
    }
  })

  /** raw 视图文本：真实响应取原文，模拟回退 JSON 化示例 */
  const responseRaw = computed(() => {
    const l = liveRow.value
    if (!l) return JSON.stringify(sample())
    if (!stream.value) {
      // HTTP 接口自动识别的 SSE 响应：优先展示实际收到的原始事件流
      if (l.sse) return l.bodyText || framesRawText(l.frames, '\n\n')
      return displayBody(l)
    }
    // A2A 的响应是完整 JSON-RPC 报文：「原始」页签展示服务端原报文；其余流式协议展示事件流
    if (item().m === 'A2A' && l.bodyText) return l.bodyText
    if (l.sse) return l.bodyText || framesRawText(l.frames, '\n\n')
    return framesRawText(l.frames, '\n', l.events)
  })

  /** 流式帧原文拼接（SSE 帧之间空行分隔；帧为空回退旧事件行） */
  function framesRawText(frames: StreamFrame[], sep: string, fallback?: string[]): string {
    if (frames.length) return frames.map((f) => f.raw).join(sep)
    return (fallback ?? []).join('\n')
  }

  /** 当前应显示的事件：真实流优先；未发送不伪造演示事件，显示空态（A08） */
  const visibleEvents = computed(() => {
    const l = liveRow.value
    return l ? l.events : []
  })

  /** 结构化流式帧（SSE / WS / A2A 实时追加） */
  const streamFrames = computed<StreamFrame[]>(() => liveRow.value?.frames ?? [])

  /**
   * 响应区是否按流式渲染：
   * - 流式协议（SSE / WS / A2A）
   * - 或 HTTP 接口收到 text/event-stream 响应（执行器实时解析 SSE 帧）
   */
  const streamResponse = computed(
    () =>
      stream.value ||
      liveRow.value?.sse === true ||
      (liveRow.value?.frames.length ?? 0) > 0,
  )

  /** 事件到达时间（真实流才有；供时间线显示真实时刻） */
  const eventTimes = computed<string[] | undefined>(() => liveRow.value?.eventTimes)

  /** 耗时分段：真实执行用 Resource Timing；未发送无分段数据（A08：收起空耗时图） */
  const timingSegments = computed(() => {
    const t = liveRow.value?.timing
    if (!t) return []
    const vals = [t.dns, t.tcp, t.tls, t.wait, t.download]
    return vals.map((v, i) => ({ name: timingNames[i]!, color: timingColors[i]!, ms: v }))
  })

  /** 响应头行（真实响应优先；未发送无真实头，显示空表 A08） */
  const responseHeaders = computed<[string, string][]>(() => {
    const l = liveRow.value
    return l ? maskedHeaders.get(l) ?? l.headers : []
  })

  /** 响应 Content-Type（小写；无则空串） */
  const responseContentType = computed<string>(() => {
    const l = liveRow.value
    if (!l) return 'application/json; charset=utf-8'
    return l.headers.find(([k]) => k.toLowerCase() === 'content-type')?.[1] ?? ''
  })

  /** 响应 Cookies（解析 Set-Cookie 头） */
  const responseCookies = computed<{ name: string; value: string; attrs: string }[]>(() => {
    const l = liveRow.value
    if (!l) return []
    const out: { name: string; value: string; attrs: string }[] = []
    for (const [k, v] of l.headers) {
      if (k.toLowerCase() !== 'set-cookie') continue
      const parts = v.split(';')
      const first = parts[0] ?? ''
      const eq = first.indexOf('=')
      if (eq < 0) continue
      out.push({
        name: first.slice(0, eq).trim(),
        value: first.slice(eq + 1).trim(),
        attrs: parts.slice(1).map((s) => s.trim()).filter(Boolean).join('; '),
      })
    }
    return out
  })

  /** 断言结果明细：未发送不显示任何断言（避免「还没请求就全部通过」，A08）；真实执行回退内置检查 */
  const assertionDetails = computed<AssertionDetail[]>(() => {
    const l = liveRow.value
    if (!l) return []
    if (l.fromExample) return []
    if (l.assertions && l.assertions.length)
      // P1·05：规则修改后未重新执行的行标 stale（视图显示「基于上次规则」）
      return l.assertions.map((a) =>
        a.ruleId && staleIds(l).has(a.ruleId) && a.stale !== true
          ? { ...a, stale: true }
          : a,
      )
    // P1·05：基础检查停用后结果区不再显示内置三项
    if (basicChecksDisabled.value) return []
    const fallback: AssertionDetail[] = [
      {
        name: '状态码 == 200',
        pass: l.ok && l.status === 200,
        detail: `实际状态 ${l.status}`,
        source: 'rule',
        group: 'basic',
      },
      {
        name: '响应时间 < 500 ms',
        pass: l.elapsed < 500,
        detail: `实际耗时 ${l.elapsed} ms`,
        source: 'rule',
        group: 'basic',
      },
      {
        name: '返回内容非空',
        pass: l.bodyText.length > 0 || l.events.length > 0,
        detail: '检查响应正文或事件流是否为空',
        source: 'rule',
        group: 'basic',
      },
    ]
    return fallback
  })

  /** 当前 live 响应 → 断言摘要输入（sim 取显式标记或冻结上下文 execMode） */
  const liveAssertInput = computed<AssertSummaryInput | null>(() => {
    const l = liveRow.value
    if (!l) return null
    return { ...l, sim: l.sim === true || l.execMode === 'sim' }
  })

  /** 断言统计与分类（P0·02：统一调试 / 历史 / 测试的成功口径，基于当前 live 响应） */
  const assertStats = computed<AssertStats>(() => assertStatsOf(liveAssertInput.value))
  /** 断言分类（pass / assert-fail / unchecked / net-fail / sim；历史筛选同口径） */
  const assertKind = computed<AssertKind>(() => assertStats.value.kind)
  /** 断言中文摘要（「断言 3/3 通过」「未收到响应 · 请求超时」「模拟 · 断言 N/M 通过」等） */
  const assertSummary = computed(() => assertSummaryOf(liveAssertInput.value))

  /**
   * 历史筛选数据源（P0·02：按断言口径过滤的扁平行；视图用它做筛选下拉 / 列表徽标）。
   * 每行含 index（对应 historyList 下标）+ kind / summary / pass / total / legacy。
   */
  const historyFilterableRows = computed(() =>
    historyList.value.map((r, index) => ({ index, ...historyRowAssertInfo(r) })),
  )

  /** 断言结果行（旧视图兼容：通过 / 未通过） */
  const assertionRows = computed<[string, string][]>(() =>
    assertionDetails.value.map((a) => [a.name, a.pass ? '通过' : '未通过']),
  )

  /** 复制/下载用的响应文本（原型 resp() 的等价物；A16：先按当前页签分发，流式协议在头 / Cookie / 断言页签不再误出事件列表） */
  const responseText = (): string => {
    if (resTab.value === 1) return responseHeaders.value.map(([k, v]) => `${k}\t${v}`).join('\n')
    if (resTab.value === 2)
      return responseCookies.value.map((c) => `${c.name}\t${c.value}`).join('\n')
    if (resTab.value === 3) return assertionRows.value.map(([k, v]) => `${k}\t${v}`).join('\n')
    const l = liveRow.value
    if (l) {
      // 流式协议的正文页签展示事件流；SSE 复制/下载输出完整 SSE 原文
      if (l.sse || stream.value) return responseRaw.value
      return displayBody(l)
    }
    // 未发送（A08）：无真实数据可复制；示例数据仅在正文 / 原始页签提供
    if (stream.value) return ''
    const obj = sample()
    if (resTab.value === 4 || !pretty.value) return JSON.stringify(obj)
    return JSON.stringify(obj, null, 2)
  }

  /* ---------------- 权限 ---------------- */
  /** 原型 B() 的显隐判定：透传 session.permitted */
  const canAct = (action: string): boolean => session.permitted(action)

  /** 原型 denied() 语义 */
  const deny = (): void => ui.toast('当前角色无此权限 · ' + session.actingRole)

  /* ---------------- Actions ---------------- */
  /** 标记未保存（原型 edit()） */
  const edit = (): void => {
    item().dirty = true
  }

  /** 打开接口标签（原型 originalOpen(i) 的接口域部分；目标被筛选隐藏时先清筛选） */
  const jump = (i: number): void => {
    if (!items.value[i]) i = 0
    if (!available(i)) resetFilters()
    current.value = i
    if (!opened.value.includes(i)) opened.value.push(i)
    closed.value.delete(item().g)
    reqTab.value = ['POST', 'PUT', 'PATCH'].includes(item().m) ? 3 : 0
    tool.value = 0
    resTab.value = 0
    pretty.value = true
    frames.value = 6
    // 协议发现缓存按当前接口隔离：切接口后旧工具列表 / Agent Card 不再沿用
    mcpDiscovered.value = null
    agentCardText.value = ''
    cardLoading.value = false
  }

  const openItem = jump

  /** 关闭标签（原型 close） */
  const closeTab = (i: number): void => {
    opened.value = opened.value.filter((j) => j !== i)
    if (!opened.value.length) {
      opened.value = [current.value]
      ui.toast('保留最后一个请求标签')
    } else if (current.value === i) {
      jump(opened.value[opened.value.length - 1]!)
    }
  }

  /** 新建接口：弹创建对话框（原型 launcher + newForm 的弹层化合并） */
  const addItem = (kind?: ProtoKind): void => {
    if (!canAct('add')) return deny()
    ui.openModal({
      title: kind ? '新建 ' + protocolName(kind) : '新建',
      component: ApiCreateDialog,
      props: { kind, onSubmit: (p: CreatePayload) => commitCreate(p) },
    })
  }

  function blankRequest(group: number, method: HttpMethod, name: string, url: string): ApiItem {
    return { ...createApi([group, method, name, url, []]), auth: '无需认证', token: '',
      headers: [], body: '', pre: '', post: '', assert: '', graphqlQuery: '' }
  }

  /** 快捷请求（Apifox 风格）：直接开一个会话级临时标签页，不写集合；保存后转正 */
  const addQuick = (): void => {
    if (!canAct('add')) return deny()
    const x = blankRequest(0, 'GET', '快捷请求', '{{baseUrl}}/')
    x.scratch = true
    x.draft = true
    items.value.push(x)
    jump(items.value.length - 1)
    ui.toast('已新建快捷请求 · 仅存在于当前会话，保存后写入集合')
  }

  /** 编辑协议配置（原型 configure → newForm(m, true)） */
  const configure = (): void => {
    if (!canAct('configure')) return deny()
    const x = item()
    ui.openModal({
      title: '编辑协议配置',
      component: ApiCreateDialog,
      props: {
        kind: protoOf(x.m),
        editing: true,
        initial: {
          name: x.name,
          endpoint: x.url,
          verb: x.m,
          group: x.g,
          auth: x.auth,
          config: { ...x.config },
        },
        onSubmit: (p: CreatePayload) => commitUpdate(p),
      },
    })
  }

  /* ---------------- 导入 / 导出（formats 域调用） ---------------- */
  /** 合并匹配键：分组 + 目录 + 方法 + 地址 + 名称（跨目录同名请求可分别保留） */
  const importKey = (x: ApiItem): string =>
    `${x.g}|${x.folder ?? ''}|${x.m}|${x.url}|${x.name}`

  const PROTECTED_FIELDS: {
    key: 'pre' | 'post' | 'assert' | 'assertRules' | 'examples' | 'modelRefs' | 'description'
    label: string
  }[] = [
    { key: 'pre', label: '前置脚本' },
    { key: 'post', label: '后置脚本' },
    { key: 'assert', label: '断言脚本' },
    { key: 'assertRules', label: '断言规则' },
    { key: 'examples', label: '响应示例' },
    { key: 'modelRefs', label: '模型绑定' },
    { key: 'description', label: '接口说明' },
  ]

  function protectedProvided(x: ApiItem, key: (typeof PROTECTED_FIELDS)[number]['key']): boolean {
    if (key === 'pre' || key === 'post' || key === 'assert' || key === 'description')
      return !!(x[key] ?? '').trim()
    if (key === 'assertRules') return (x.assertRules ?? []).length > 0
    if (key === 'examples') return (x.examples ?? []).length > 0
    if (key === 'modelRefs')
      return !!(
        x.modelRefs &&
        (x.modelRefs.request || Object.keys(x.modelRefs.responses ?? {}).length)
      )
    return false
  }

  function localProtectedLabels(x: ApiItem): string[] {
    return PROTECTED_FIELDS.filter((f) => protectedProvided(x, f.key)).map((f) => f.label)
  }

  /** 导入提供了与本地不同的受保护字段（可能覆盖本地修改） */
  function protectedConflicts(local: ApiItem, incoming: ApiItem): string[] {
    const out: string[] = []
    for (const f of PROTECTED_FIELDS) {
      if (!protectedProvided(incoming, f.key)) continue
      if (protectedProvided(local, f.key) && !sameJson(local[f.key], incoming[f.key]))
        out.push(f.label)
    }
    return out
  }

  /** 生成带唯一 ID / fieldId / 示例 ID 的追加副本 */
  function freshClone(incoming: ApiItem, usedIds: Set<string>, nameSuffix = ''): ApiItem {
    const x = normalizeApi(structuredClone(toRaw(incoming)))
    x.id = makeUniqueId('req', usedIds)
    x.name = incoming.name + nameSuffix
    x.bodyFields = normalizeBodyFields(x.bodyFields).map(
      (r) => [r[0], r[1], r[2], r[3], r[4], newFieldId()] as BodyFieldRow,
    )
    const oldExamples = incoming.examples ?? []
    const oldDefaultIdx = x.defaultExampleId
      ? oldExamples.findIndex((e) => e.id === x.defaultExampleId)
      : -1
    x.examples = (x.examples ?? []).map((ex) => ({ ...ex, id: newLocalId('ex') }))
    x.defaultExampleId =
      oldDefaultIdx >= 0 ? x.examples[oldDefaultIdx]?.id : x.examples[0]?.id
    x.dirty = false
    return x
  }

  /** 合并导入到已有条目：保留本地 ID；未提供的本地脚本 / 断言 / 示例 / 说明 / 模型绑定保留 */
  function mergeIntoLocal(local: ApiItem, incoming: ApiItem): void {
    const inc = normalizeApi(structuredClone(toRaw(incoming)))
    if (inc.docSections) {
      local.docSections = inc.docSections
      local.operationId = inc.operationId
    }
    if (inc.fieldDescriptions) local.fieldDescriptions = inc.fieldDescriptions
    local.g = inc.g
    local.m = inc.m
    local.name = inc.name
    local.url = inc.url
    local.folder = inc.folder
    local.params = inc.params
    local.headers = inc.headers
    local.body = inc.body
    local.bodyType = inc.bodyType
    local.bodyFields = normalizeBodyFields(inc.bodyFields).map(
      (r) => [r[0], r[1], r[2], r[3], r[4], newFieldId()] as BodyFieldRow,
    )
    local.graphqlQuery = inc.graphqlQuery
    local.graphqlVars = inc.graphqlVars
    local.graphqlSchema = inc.graphqlSchema
    local.auth = inc.auth
    local.authConfig = inc.authConfig
    local.token = inc.token
    local.config = inc.config
    local.timeoutMs = inc.timeoutMs
    local.followRedirects = inc.followRedirects
    if (protectedProvided(inc, 'pre')) local.pre = inc.pre
    if (protectedProvided(inc, 'post')) local.post = inc.post
    if (protectedProvided(inc, 'assert')) local.assert = inc.assert
    if (protectedProvided(inc, 'assertRules')) local.assertRules = inc.assertRules
    if (protectedProvided(inc, 'examples')) {
      local.examples = inc.examples
      if (inc.defaultExampleId) local.defaultExampleId = inc.defaultExampleId
    }
    if (protectedProvided(inc, 'modelRefs')) local.modelRefs = inc.modelRefs
    if (protectedProvided(inc, 'description')) local.description = inc.description
    local.dirty = false
  }

  /**
   * 导入预览：逐条给出新增 / 更新 / 冲突 / 跳过与原因，不修改现有数据。
   * mode='replace' 整集合替换（全部作为新条目）；mode='merge' 按键匹配已有条目。
   */
  const previewImport = (
    list: ApiItem[],
    mode: 'replace' | 'merge' = 'merge',
  ): ImportPlan => {
    const rows: ImportPreviewRow[] = []
    const seen = new Set<string>()
    list.forEach((inc, i) => {
      const base = {
        index: i,
        name: inc.name ?? '',
        method: inc.m ?? '',
        folder: inc.folder ?? '',
        incoming: inc,
      }
      if (mode === 'replace') {
        rows.push({
          ...base,
          status: 'add',
          reason: '整集合替换：作为新条目写入',
          matchIndex: -1,
          choice: 'merge',
          preserved: [],
        })
        return
      }
      const key = importKey(inc)
      if (seen.has(key)) {
        rows.push({
          ...base,
          status: 'skip',
          reason: '导入列表内重复（同目录 / 同名 / 同方法 / 同地址）',
          matchIndex: -1,
          choice: 'skip',
          preserved: [],
        })
        return
      }
      seen.add(key)
      const matchIndex = items.value.findIndex((a) => importKey(a) === key)
      if (matchIndex < 0) {
        rows.push({
          ...base,
          status: 'add',
          reason: '新增接口',
          matchIndex: -1,
          choice: 'merge',
          preserved: [],
        })
        return
      }
      const local = items.value[matchIndex]!
      const preserved = localProtectedLabels(local).filter((label) => {
        const f = PROTECTED_FIELDS.find((p) => p.label === label)
        return f ? !protectedProvided(inc, f.key) : false
      })
      const diff = protectedConflicts(local, inc)
      const reasons: string[] = []
      if (diff.length) reasons.push('导入内容与本地' + diff.join('、') + '不同')
      if (local.dirty) reasons.push('本地有未保存修改')
      if (reasons.length) {
        rows.push({
          ...base,
          status: 'conflict',
          reason: reasons.join('；'),
          matchIndex,
          existingName: local.name,
          choice: 'keepLocal',
          preserved,
        })
      } else {
        rows.push({
          ...base,
          status: 'update',
          reason: preserved.length
            ? '更新已有接口（保留本地' + preserved.join('、') + '）'
            : '更新已有接口（保留本地 ID 与关联）',
          matchIndex,
          existingName: local.name,
          choice: 'merge',
          preserved,
        })
      }
    })
    const counts = {
      add: rows.filter((r) => r.status === 'add').length,
      update: rows.filter((r) => r.status === 'update').length,
      conflict: rows.filter((r) => r.status === 'conflict').length,
      skip: rows.filter((r) => r.status === 'skip').length,
      total: rows.length,
    }
    return { mode, rows, counts }
  }

  /** 应用导入计划（读取每行 choice，可先由调用方修改；取消导入 = 不调用本函数） */
  const applyImport = (plan: ImportPlan): ImportApplyResult => {
    const res: ImportApplyResult = { added: 0, updated: 0, copied: 0, skipped: 0 }
    if (plan.mode === 'replace') {
      const usedIds = new Set<string>()
      const list: ApiItem[] = []
      for (const row of plan.rows) {
        if (row.status === 'skip' || row.choice === 'skip' || row.choice === 'keepLocal') {
          res.skipped++
          continue
        }
        list.push(freshClone(row.incoming, usedIds))
      }
      items.value = list
      current.value = 0
      opened.value = list.length ? [0] : []
      closed.value = new Set()
      stars.value = new Set()
      historyList.value = []
      historyCleared.value = false
      live.value = {}
      Object.keys(runVars).forEach((k) => delete runVars[k])
      mcpDiscovered.value = null
      agentCardText.value = ''
      res.added = list.length
      return res
    }
    const usedIds = new Set(items.value.map((x) => x.id ?? ''))
    for (const row of plan.rows) {
      if (row.status === 'skip' || row.choice === 'skip' || row.choice === 'keepLocal') {
        res.skipped++
        continue
      }
      if (row.choice === 'copy') {
        items.value.push(freshClone(row.incoming, usedIds, ' 副本'))
        res.copied++
        continue
      }
      if (row.matchIndex < 0 || row.status === 'add') {
        items.value.push(freshClone(row.incoming, usedIds))
        res.added++
        continue
      }
      const local = items.value[row.matchIndex]
      if (!local) {
        items.value.push(freshClone(row.incoming, usedIds))
        res.added++
        continue
      }
      if (row.choice === 'overwrite') {
        const inc = normalizeApi(structuredClone(toRaw(row.incoming)))
        inc.id = local.id
        inc.bodyFields = normalizeBodyFields(inc.bodyFields).map(
          (r) => [r[0], r[1], r[2], r[3], r[4], newFieldId()] as BodyFieldRow,
        )
        inc.dirty = false
        items.value[row.matchIndex] = inc
        res.updated++
        continue
      }
      mergeIntoLocal(local, row.incoming)
      res.updated++
    }
    return res
  }

  /**
   * 批量导入接口（导入导出域 / 创建弹层写入入口）。
   * mode='replace' 整集合替换（F02：同时清空按下标关联的运行状态 / 收藏 / 历史）；
   * mode='merge' 按键匹配：已有则合并（保留本地 ID 与导入未提供的脚本 / 断言 / 示例），否则追加。
   * 返回写入数量。需要逐条预览时使用 previewImport + applyImport。
   */
  const importItems = (list: ApiItem[], mode: 'replace' | 'merge' = 'merge'): number => {
    if (!list.length) return 0
    const plan = previewImport(list, mode)
    if (mode === 'merge')
      for (const row of plan.rows)
        if (row.status !== 'skip' && row.choice === 'keepLocal') row.choice = 'merge'
    const applied = applyImport(plan)
    return applied.added + applied.updated + applied.copied
  }

  /** 导出载荷：集合的纯数据快照（深拷贝，剥离响应式与运行时字段） */
  const exportPayload = (): ApiItem[] => JSON.parse(JSON.stringify(items.value)) as ApiItem[]

  /** 更新当前接口（原型 commitForm(true)） */
  const commitUpdate = (p: CreatePayload): void => {
    const x = item()
    x.g = p.group
    x.name = p.name
    x.url = p.endpoint
    x.auth = p.auth
    x.config = p.kind === 'HTTP' ? null : p.config
    edit()
    jump(current.value)
    ui.closeModal()
    ui.toast('配置已更新')
  }

  /** 创建新接口（原型 commitForm(false)：相对路径补 {{baseUrl}}，{{var}} 转 Path 参数；导入模式额外合并解析出的 headers/body/params） */
  const commitCreate = (p: CreatePayload): void => {
    const x = p.kind === 'HTTP' ? blankRequest(p.group, p.verb, p.name, p.endpoint)
      : createApi([p.group, p.verb, p.name, p.endpoint])
    x.draft = true // F08：新建条目显式标记为草稿，发布状态不再按下标推断
    x.auth = p.auth
    x.config = p.kind === 'HTTP' ? null : p.config
    // 导入模式：合并 cURL/HAR/Postman/OpenAPI 解析出的额外字段
    if (p.imported) {
      const imp = p.imported
      if (imp.url && imp.url !== p.endpoint) x.url = imp.url
      if (imp.params?.length) x.params = imp.params
      if (imp.headers?.length) x.headers = imp.headers
      if (imp.body !== undefined && imp.body !== '') x.body = imp.body
      if (imp.bodyType) x.bodyType = imp.bodyType
      if (imp.bodyFields?.length) x.bodyFields = imp.bodyFields
      if (imp.graphqlQuery) x.graphqlQuery = imp.graphqlQuery
      if (imp.graphqlVars) x.graphqlVars = imp.graphqlVars
      if (imp.graphqlSchema) x.graphqlSchema = imp.graphqlSchema
      if (imp.auth) x.auth = imp.auth
      if (imp.token) x.token = imp.token
      if (imp.authConfig) x.authConfig = imp.authConfig
      if (imp.examples?.length) x.examples = imp.examples
    }
    if (p.kind === 'HTTP' && x.url.startsWith('/')) x.url = '{{baseUrl}}' + x.url
    if (p.kind === 'HTTP')
      for (const key of x.url.matchAll(/\{\{(\w+)\}\}/g)) {
        const nm = key[1]
        if (nm && nm !== 'baseUrl' && !x.params.some((r) => r[0] === nm))
          x.params.push([nm, '{{' + nm + '}}', 'Path', ''])
      }
    items.value.push(x)
    jump(items.value.length - 1)
    ui.closeModal()
    ui.toast('已创建 ' + protocolName(p.kind) + ' · 已存入本地')
  }

  /** 关闭新建弹层（契约 closeAdd） */
  const closeAdd = (): void => ui.closeModal()

  /** 打开重命名弹层（原型 rename；对话框提交后自行 closeModal） */
  const promptRename = (): void => {
    if (!canAct('rename')) return deny()
    ui.openModal({
      title: '重命名',
      component: RenameDialog,
      props: {
        value: item().name,
        onSubmit: (v: string) => {
          item().name = v.trim() || item().name
        },
      },
    })
  }

  /** 复制接口（原型 duplicate）：新唯一 ID / 新 fieldId / 新示例 ID，文件缓存互不串用 */
  const duplicate = (): void => {
    if (!canAct('duplicate')) return deny()
    const used = new Set(items.value.map((x) => x.id ?? ''))
    const clone = freshClone(item(), used, ' 副本')
    items.value.push(clone)
    jump(items.value.length - 1)
    ui.toast('已创建副本 · ' + clone.name)
  }

  /* ---------------- 删除单个接口 + 撤销 ---------------- */
  const lastDeleted = ref<{ name: string; idx: number } | null>(null)
  let undoState: {
    item: ApiItem
    idx: number
    current: number
    opened: number[]
    stars: number[]
    closed: number[]
    live: Record<number, LiveResponse>
    runnerSelected: number[]
    historyList: HistoryRow[]
    historyCleared: boolean
  } | null = null

  function remapAfterDelete(idx: number): void {
    const mappedOpened = [
      ...new Set(opened.value.filter((i) => i !== idx).map((i) => (i > idx ? i - 1 : i))),
    ]
    opened.value = mappedOpened
    if (items.value.length) {
      if (!opened.value.includes(current.value)) opened.value.push(current.value)
    } else {
      opened.value = []
      current.value = 0
    }
    stars.value = new Set(
      [...stars.value].filter((i) => i !== idx).map((i) => (i > idx ? i - 1 : i)),
    )
    const nextLive: Record<number, LiveResponse> = {}
    for (const [k, v] of Object.entries(live.value)) {
      const n = Number(k)
      if (n === idx) continue
      nextLive[n > idx ? n - 1 : n] = v
    }
    live.value = nextLive
    runnerSelected.value = new Set(
      [...runnerSelected.value].filter((i) => i !== idx).map((i) => (i > idx ? i - 1 : i)),
    )
    historyList.value = historyList.value.map((r) => {
      const ni = r[0] > idx ? r[0] - 1 : r[0] === idx ? -1 : r[0]
      return [ni, r[1], r[2], r[3], r[4], r[5]] as HistoryRow
    })
  }

  function performDelete(idx: number): void {
    const target = items.value[idx]
    if (!target) return
    undoState = {
      item: structuredClone(toRaw(target)),
      idx,
      current: current.value,
      opened: [...opened.value],
      stars: [...stars.value],
      closed: [...closed.value],
      live: { ...live.value },
      runnerSelected: [...runnerSelected.value],
      historyList: historyList.value.map((r) => [...r] as HistoryRow),
      historyCleared: historyCleared.value,
    }
    const wasCurrent = current.value === idx
    items.value.splice(idx, 1)
    if (!items.value.length) {
      current.value = 0
    } else if (wasCurrent) {
      current.value = Math.min(idx, items.value.length - 1)
    } else if (current.value > idx) {
      current.value -= 1
    }
    remapAfterDelete(idx)
    lastDeleted.value = { name: target.name, idx }
    ui.toast('已删除接口「' + target.name + '」')
  }

  function discardScratch(id: string) {
    const idx = items.value.findIndex(entry => entry.id === id && entry.scratch)
    if (!transient && idx >= 0 && session.can('design')) performDelete(idx)
  }

  /** 删除指定接口（先确认，提示受影响场景与文档说明；支持撤销） */
  const deleteItem = (idx = current.value): void => {
    if (!session.can('design')) return deny()
    const target = items.value[idx]
    if (!target) return
    const scenarioNames: string[] = []
    try {
      const scenarios = useScenarios()
      for (const s of scenarios.scenarios)
        if (s.steps.some((st) => st.apiId === target.id)) scenarioNames.push(s.name)
    } catch {
      /* 场景 store 未就绪时忽略 */
    }
    const hasDoc = !!((project.notes as Record<string, string>)[target.id ?? ''] ?? '').trim()
    const details = [
      '受影响的场景：' + (scenarioNames.length ? scenarioNames.join('、') : '无'),
      '受影响的文档说明：' + (hasDoc ? target.name : '无'),
    ]
    ui.openModal({
      title: '删除接口',
      component: ConfirmDialog,
      props: {
        message: `确定删除接口「${target.name}」吗？删除后可在提示中撤销。`,
        details,
        confirmText: '删除',
        danger: true,
        onConfirm: () => performDelete(idx),
      },
    })
  }

  /** 撤销最近一次删除（恢复原位置并重映射标签 / 收藏 / 历史等关联） */
  const undoDelete = (): void => {
    const u = undoState
    if (!u) return
    undoState = null
    lastDeleted.value = null
    const at = Math.max(0, Math.min(u.idx, items.value.length))
    items.value.splice(at, 0, u.item)
    current.value = items.value[u.current] ? u.current : at
    opened.value = u.opened.filter((i) => !!items.value[i])
    if (!opened.value.includes(current.value) && items.value.length) opened.value.push(current.value)
    stars.value = new Set(u.stars.filter((i) => !!items.value[i]))
    closed.value = new Set(u.closed)
    live.value = { ...u.live }
    runnerSelected.value = new Set(u.runnerSelected.filter((i) => !!items.value[i]))
    // 逆映射历史下标：删除后 -1 且属于本接口的行恢复原下标；其余 >= at 的行 +1
    historyList.value = historyList.value.map((r) => {
      const isTarget = r[0] === -1 && (!r[4]?.apiId || r[4]?.apiId === u.item.id)
      const ni = isTarget ? at : r[0] >= at && r[0] !== -1 ? r[0] + 1 : r[0]
      return [ni, r[1], r[2], r[3], r[4], r[5]] as HistoryRow
    })
    ui.toast('已撤销删除「' + u.item.name + '」')
  }

  /** 保存（原型 save()）：立即同步落盘；写入失败保留未保存标记并如实提示（F04） */
  const save = (): void => {
    if (transient) {
      ui.toast('当前修改仅用于试调，未更新团队接口')
      return
    }
    if (!session.can('design')) return deny()
    if (saveFolder) {
      const writer = saveFolder
      const target = item()
      if (!target.id) return
      const before = JSON.stringify(target)
      void writer(target.id)
        .catch(() => false)
        .then((ok) => {
          if (saveFolder !== writer) return
          if (ok) {
            if (JSON.stringify(target) === before) target.dirty = false
            if (target.scratch) target.scratch = false
          }
          ui.toast(ok ? '已保存到工作区文件夹' : '工作区写入未完成，请检查冲突或文件权限')
        })
      return
    }
    scheduleCommit(item().id)
  }

  /**
   * 存为示例（仅真实执行的响应可保存；未发送 / 无 HTTP 状态的网络失败一律拒绝，A09）。
   * P1·08：可选参数 { name?, isDefault? }；响应来自模拟执行时自动 source='simulated'
   * （先读 liveRow.sim / liveRow.execMode，缺省回退最近一次发送快照的 mode），并记录环境名与保存时间。
   */
  const markSaved = (opts?: { name?: string; isDefault?: boolean }): void => {
    const x = item()
    const l = liveRow.value
    if (!l || l.fromExample) {
      ui.toast('还没有真实响应，不能把演示数据存为示例')
      return
    }
    if (!l.status) {
      ui.toast('本次执行没有 HTTP 响应（网络层失败），不能存为成功示例')
      return
    }
    // P1·08 模拟来源判定：liveRow 显式标记 → 冻结上下文 execMode → 最近一次发送快照 mode
    const lastSnapMode = x.id
      ? historyList.value.find((r) => r[4]?.apiId === x.id)?.[4]?.mode
      : undefined
    const simulated =
      l.sim === true || (l.execMode ?? lastSnapMode) === 'sim'
    const body = displayBody(l) || l.events.join('\n')
    const examples = x.examples ?? []
    const name = opts?.name?.trim() || `示例 ${examples.length + 1} · ${l.status}`
    const ex: SavedExample = {
      id: 'ex-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 6),
      name,
      status: l.status,
      statusText: l.statusText,
      headers: JSON.parse(JSON.stringify(maskedHeaders.get(l) ?? l.headers)) as [string, string][],
      body,
      sizeBytes: l.sizeBytes || body.length,
      elapsed: l.elapsed,
      savedAt: new Date().toLocaleString(),
      source: simulated ? 'simulated' : 'real',
      envName: l.envName,
      capturedAt: new Date().toISOString(),
    }
    if (!Array.isArray(x.examples)) x.examples = []
    x.examples.push(ex)
    x.saved = true
    if (opts?.isDefault) x.defaultExampleId = ex.id
    edit()
    ui.toast(
      '已保存示例：' + ex.name + (simulated ? '（模拟响应 · 建议用真实响应重新保存）' : ''),
    )
  }

  /** 删除保存的示例 */
  const removeExample = (id: string): void => {
    const x = item()
    if (!Array.isArray(x.examples)) return
    x.examples = x.examples.filter((e) => e.id !== id)
    if (!x.examples.length) {
      x.saved = false
      x.defaultExampleId = undefined
    } else if (x.defaultExampleId === id) {
      x.defaultExampleId = x.examples[0]?.id
    }
  }

  /**
   * 列出接口的响应示例（P1·08：带归一元数据；旧示例回退 source 'real'、自动名）。
   * 未发送真实响应时文档行为保持现状：文档 / Markdown / 导出仍使用这些示例渲染，
   * 文档编辑不依赖真实响应（无示例也可正常编辑，见 DocsView 与 responseBody 的 sample() 回退）。
   */
  const listExamples = (itemId = current.value): SavedExample[] => {
    const x = items.value[itemId] ?? item()
    return ((x.examples ?? []) as SavedExample[]).map((e) => ({
      ...e,
      ...exampleMetaOf(e, x.defaultExampleId),
    }))
  }

  /** 指定默认返回示例（文档 / Markdown / 导出示例优先使用） */
  const setDefaultExample = (id: string): void => {
    if (!session.can('design')) return deny()
    const x = item()
    const hit = (x.examples ?? []).find((e) => e.id === id)
    if (!hit) return
    x.defaultExampleId = id
    edit()
    ui.toast('已设为默认示例：' + hit.name)
  }

  /** 用示例内容填充响应查看（不发送请求；fromExample 标记确保示例不与真实结果混淆，A08） */
  const previewExample = (id: string): void => {
    const x = item()
    const ex = (x.examples ?? []).find((e) => e.id === id)
    if (!ex) return
    const row = reactive(newLiveRow())
    row.ok = true
    row.status = ex.status
    row.statusText = ex.statusText
    row.headers = ex.headers
    row.bodyText = ex.body
    row.sizeBytes = ex.sizeBytes
    row.elapsed = ex.elapsed
    row.fromExample = true
    row.at = nowStamp()
    if (looksLikeSseBody(ex.body)) hydrateSseFrames(row, ex.body)
    rememberLive(current.value, row)
  }

  /** 收藏切换（原型 star） */
  const star = (i = current.value): void => {
    if (stars.value.has(i)) stars.value.delete(i)
    else stars.value.add(i)
  }

  /** 目录搜索过滤（原型 #filter input） */
  const setFilter = (v: string): void => {
    treeFilter.value = v
  }

  /** 仅收藏切换（原型 favorite） */
  const toggleFav = (): void => {
    fav.value = !fav.value
  }

  /** 分组折叠切换（原型 fold:g） */
  const toggleFold = (g: number): void => {
    if (closed.value.has(g)) closed.value.delete(g)
    else closed.value.add(g)
  }

  /** 全部展开/折叠（原型 collapse） */
  const toggleAllFold = (): void => {
    closed.value =
      closed.value.size === groups.length ? new Set() : new Set(groups.map((_, j) => j))
  }

  /** 清除全部筛选（原型 resetFilters） */
  const resetFilters = (): void => {
    treeFilter.value = ''
    fav.value = false
    filterBy.value = 'all'
    centerQ.value = ''
    closed.value = new Set()
  }

  /** 协议筛选（原型 scope:k / setFilter(k)：清空分组折叠） */
  const setScope = (k: ProtoKind | 'all'): void => {
    filterBy.value = k
    closed.value = new Set()
  }

  /** 协议中心搜索（原型 #centerQ） */
  const setCenterQ = (v: string): void => {
    centerQ.value = v
  }

  const setReqTab = (i: number): void => {
    reqTab.value = i
    tool.value = 0
  }
  const setResTab = (i: number): void => {
    resTab.value = i
  }
  const setScriptTab = (i: number): void => {
    scriptTab.value = i
  }
  const setTool = (i: number): void => {
    tool.value = i
  }
  const toggleTiming = (): void => {
    timing.value = !timing.value
  }
  /** 响应格式菜单（原型 pretty：JSON→true / Text→false） */
  const setPretty = (v: boolean): void => {
    pretty.value = v
  }
  const toggleExpand = (): void => {
    full.value = !full.value
  }

  /** 方法切换（原型 setmethod；特殊协议由视图转发到 configure） */
  const setMethod = (m: HttpMethod): void => {
    item().m = m
    edit()
    jump(current.value)
  }

  /** 地址编辑（原型 input .address：innerText.trim → x.url + edit()） */
  const updateUrl = (v: string): void => {
    item().url = v.trim()
    edit()
    // 目标地址变更后旧的发现结果 / Agent Card 已失效，需重新拉取
    mcpDiscovered.value = null
    agentCardText.value = ''
  }

  /** 当前请求页对应的行（参数 / 请求头） */
  const currentRows = (): ParamRow[] => (reqTab.value === 0 ? item().params : item().headers)

  /** 单元格编辑（原型 input [data-cell]，需 design 权限） */
  const updateCell = (i: number, j: number, v: string): void => {
    if (!session.can('design')) return
    const row = currentRows()[i]
    if (row) row[j] = v
    edit()
  }

  /** 启用勾选（原型 change [data-check]；index -1 表示全部） */
  const toggleRows = (index: number, checked: boolean): void => {
    if (!session.can('design')) return
    currentRows().forEach((r, i) => {
      if (i === index || index === -1) r[4] = !checked
    })
    edit()
  }

  /** 添加一行（原型 addrow） */
  const addRow = (): void => {
    if (!canAct('addrow')) return deny()
    currentRows().push(['', '', reqTab.value ? 'Header' : 'Query', ''])
    edit()
  }

  /** 删除一行（原型 delrow） */
  const delRow = (i: number): void => {
    if (!canAct('delrow')) return deny()
    currentRows().splice(i, 1)
    edit()
  }

  /**
   * 编辑器字段写入（原型 input [data-edit]：can('run') 才写值；can('design') 才标脏）
   * key：body / pre / post / assert / auth / token / message / args:<tab>:<tool>（草稿存 `${tab}_${tool}`）
   */
  const updateEditor = (key: string, v: string): void => {
    if (!session.can('run')) return
    const x = item()
    if (key.startsWith('args:')) {
      const [t, tl] = key.slice(5).split(':')
      x.argsDraft = x.argsDraft || {}
      x.argsDraft[`${t}_${tl}`] = v
    } else {
      ;(x as unknown as Record<string, unknown>)[key] = v
    }
    if (session.can('design')) edit()
  }

  /* ---------------- 请求体 / 认证 / 断言规则 / 组织 / 集合 扩展动作 ---------------- */

  /** 切换请求体类型 */
  const setBodyType = (type: BodyType): void => {
    if (!session.can('design')) return deny()
    const x = item()
    x.bodyType = type
    if (!Array.isArray(x.bodyFields)) x.bodyFields = []
    if ((type === 'multipart' || type === 'form-urlencoded') && !x.bodyFields.length)
      x.bodyFields.push(['', '', 'text', ''])
    if (type === 'binary' && !x.bodyFields.length) x.bodyFields.push(['file', '', 'file', ''])
    edit()
  }

  /** 更新 GraphQL 查询 / 变量（走 updateEditor 的通用路径也可，这里显式命名） */
  const updateGraphql = (patch: { query?: string; vars?: string; schema?: string }): void => {
    if (!session.can('run')) return
    const x = item()
    if (patch.query !== undefined) x.graphqlQuery = patch.query
    if (patch.vars !== undefined) x.graphqlVars = patch.vars
    if (patch.schema !== undefined) x.graphqlSchema = patch.schema || undefined
    if (session.can('design')) edit()
  }

  /** 请求体行（表单 / multipart / binary）操作 */
  const addBodyField = (): void => {
    if (!canAct('addrow')) return deny()
    const x = item()
    if (!Array.isArray(x.bodyFields)) x.bodyFields = []
    x.bodyFields.push(['', '', x.bodyType === 'binary' ? 'file' : 'text', ''])
    edit()
  }
  const updateBodyField = (i: number, j: number, v: string): void => {
    if (!session.can('design')) return
    const x = item()
    const row = x.bodyFields?.[i]
    if (row) (row as unknown as string[])[j] = v
    edit()
  }
  const toggleBodyField = (i: number, enabled: boolean): void => {
    if (!session.can('design')) return
    const x = item()
    if (i === -1) x.bodyFields?.forEach((r) => (r[4] = !enabled))
    else if (x.bodyFields?.[i]) x.bodyFields[i]![4] = !enabled
    edit()
  }
  const delBodyField = (i: number): void => {
    if (!canAct('delrow')) return deny()
    item().bodyFields?.splice(i, 1)
    edit()
  }

  /** 更新认证配置（Basic / API Key 字段；Bearer 仍用 token） */
  const updateAuthConfig = (patch: Partial<AuthConfig>): void => {
    if (!session.can('run')) return
    const x = item()
    x.authConfig = { ...x.authConfig, ...patch }
    if (session.can('design')) edit()
  }

  /** 断言规则增删改（请求级；P1·05：返回变更说明 { added / stopped / kept }，供视图 toast / 预览） */
  const addAssertRule = (rule?: Partial<AssertRule>): AssertChangeSummary => {
    if (!canAct('design')) {
      deny()
      return { added: [], stopped: [], kept: [] }
    }
    const x = item()
    if (!Array.isArray(x.assertRules)) x.assertRules = []
    const merged: AssertRule = {
      id: 'rule-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 5),
      type: 'status',
      expr: '',
      op: 'eq',
      expected: '200',
      enabled: true,
      note: '',
      ...rule,
    }
    const ext = merged as AssertRuleWithExt
    ext.group =
      (rule as Partial<AssertRuleWithExt>)?.group ?? inferRuleGroup(merged)
    // P1·05 自动命名：note 非空 = 手工命名（autoNamed=false 不再覆盖）；否则自动生成表达式摘要名
    if ((merged.note ?? '').trim()) ext.autoNamed = false
    else {
      ext.autoNamed = true
      merged.note = ruleLabel(merged)
    }
    x.assertRules.push(merged)
    edit()
    if (ext.group === 'business') return registerBusinessRule(x, [ruleDisplayName(merged)])
    return { added: [ruleDisplayName(merged)], stopped: [], kept: [] }
  }
  const updateAssertRule = (i: number, patch: Partial<AssertRule>): void => {
    if (!session.can('design')) return
    const rule = item().assertRules?.[i] as AssertRuleWithExt | undefined
    if (!rule) return
    // P1·05：语义字段（类型/表达式/比较符/期望）变化 → 既有结果标 stale（「基于上次规则」）
    const semanticKeys: (keyof AssertRule)[] = ['type', 'expr', 'op', 'expected']
    const semanticChanged = semanticKeys.some(
      (k) => patch[k] !== undefined && patch[k] !== rule[k],
    )
    Object.assign(rule, patch)
    if (rule.autoNamed !== false) rule.note = ruleLabel(rule)
    if (rule.group === undefined) rule.group = inferRuleGroup(rule)
    if (semanticChanged && rule.id && liveRow.value) staleIds(liveRow.value).add(rule.id)
    edit()
  }
  const delAssertRule = (i: number): void => {
    if (!canAct('design')) return deny()
    item().assertRules?.splice(i, 1)
    edit()
  }

  /* —— P1·05：基础检查停用 / 回退 与 业务断言生成 —— */

  /** 生成 / 新增业务断言返回的变更说明（中文名称列表；视图 toast「将停用基础检查：状态码、耗时、非空」） */
  interface AssertChangeSummary {
    /** 新增的业务断言名 */
    added: string[]
    /** 自动停用的基础检查名（停用而非删除，可用 restoreBasicChecks 回退） */
    stopped: string[]
    /** 保留未动的既有业务断言名 */
    kept: string[]
  }

  /** ApiItem 断言扩展字段（随条目 JSON 持久化；normalizeApi 的展开保留未知字段） */
  interface ApiItemAssertExt {
    /** 生成业务断言后停用三项基础检查（状态码/耗时/非空；结果区不再显示） */
    basicChecksDisabled?: boolean
    /** 自动停用的基础规则 ID（回退 restoreBasicChecks 时重新启用） */
    basicChecksStoppedIds?: string[]
  }
  const extOf = (x: ApiItem): ApiItemAssertExt => x as ApiItemAssertExt

  /** 当前接口是否已停用基础检查（生成首条业务断言时自动置 true） */
  const basicChecksDisabled = computed(() => extOf(item()).basicChecksDisabled === true)

  /**
   * 停用当前接口的基础检查（P1·05：停用而非删除）：
   * 形态匹配默认三项的既有规则置 enabled=false 并记录 ID 供回退；
   * 无显式基础规则时仅置 basicChecksDisabled（隐藏内置三项）。
   */
  function stopBasicChecksFor(x: ApiItem): string[] {
    const stopped: string[] = []
    const ids: string[] = []
    for (const r of (x.assertRules ?? []) as AssertRuleWithExt[]) {
      if (r.enabled !== false && inferRuleGroup(r) === 'basic') {
        r.enabled = false
        ids.push(r.id)
        stopped.push(ruleDisplayName(r))
      }
    }
    for (const r of collection.assertRules as AssertRuleWithExt[]) {
      if (r.enabled !== false && inferRuleGroup(r) === 'basic') {
        r.enabled = false
        ids.push(r.id)
        stopped.push(ruleDisplayName(r) + '（集合）')
      }
    }
    const ext = extOf(x)
    ext.basicChecksDisabled = true
    ext.basicChecksStoppedIds = ids
    return stopped.length ? stopped : ['状态码', '耗时', '非空']
  }

  /** 登记业务断言（新增 / 生成共用）：首条业务断言自动停用基础检查 */
  function registerBusinessRule(x: ApiItem, addedNames: string[]): AssertChangeSummary {
    const ext = extOf(x)
    const stopped = ext.basicChecksDisabled ? [] : stopBasicChecksFor(x)
    const addedSet = new Set(addedNames)
    const kept = [...(x.assertRules ?? []) as AssertRuleWithExt[], ...collection.assertRules]
      .filter(
        (r) =>
          r.enabled !== false && inferRuleGroup(r) === 'business' && !addedSet.has(ruleDisplayName(r)),
      )
      .map(ruleDisplayName)
    return { added: addedNames, stopped, kept }
  }

  /** 回退基础检查（P1·05：重新启用自动停用的规则并复位标记） */
  const restoreBasicChecks = (idx = current.value): void => {
    const x = items.value[idx] ?? item()
    const ext = extOf(x)
    const stoppedIds = new Set(ext.basicChecksStoppedIds ?? [])
    for (const r of (x.assertRules ?? []) as AssertRuleWithExt[])
      if (stoppedIds.has(r.id)) r.enabled = true
    for (const r of collection.assertRules as AssertRuleWithExt[])
      if (stoppedIds.has(r.id)) r.enabled = true
    ext.basicChecksDisabled = false
    ext.basicChecksStoppedIds = undefined
    edit()
    ui.toast('已恢复基础检查（状态码 / 耗时 / 非空）')
  }

  /** 从最近一次真实响应推导业务断言建议（JSON 顶层字段，最多 5 条；无响应回空） */
  function suggestBusinessRules(idx: number): Partial<AssertRule>[] {
    const l = live.value[idx]
    const body = l?.bodyText ?? ''
    if (!body.trim()) return []
    let obj: unknown
    try {
      obj = JSON.parse(body) as unknown
    } catch {
      return [{ type: 'bodyContains', expr: '', op: 'contains', expected: body.slice(0, 40) }]
    }
    if (Array.isArray(obj))
      return [{ type: 'jsonPath', expr: '$[0]', op: 'exists', expected: '' }]
    if (!obj || typeof obj !== 'object') return []
    const out: Partial<AssertRule>[] = []
    for (const [k, v] of Object.entries(obj as Record<string, unknown>).slice(0, 5)) {
      if (v !== null && typeof v === 'object')
        out.push({ type: 'jsonPath', expr: `$.${k}`, op: 'exists', expected: '' })
      else out.push({ type: 'jsonPath', expr: `$.${k}`, op: 'eq', expected: String(v) })
    }
    return out
  }

  /**
   * 生成业务断言（P1·05）：把给定规则（缺省从最近一次响应 JSON 推导）加入接口；
   * 首条业务断言自动停用基础检查（停用而非删除，restoreBasicChecks 可回退）。
   * 返回 { added / stopped / kept } 中文名称列表，供视图 toast / 预览。
   */
  const addBusinessAssertions = (
    rules?: Partial<AssertRule>[],
    itemId = current.value,
  ): AssertChangeSummary => {
    if (!canAct('design')) {
      deny()
      return { added: [], stopped: [], kept: [] }
    }
    const idx = items.value[itemId] ? itemId : current.value
    const x = items.value[idx] ?? item()
    if (!Array.isArray(x.assertRules)) x.assertRules = []
    const added: string[] = []
    for (const r of rules?.length ? rules : suggestBusinessRules(idx)) {
      const merged: AssertRule = {
        id: 'rule-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 5),
        type: 'jsonPath',
        expr: '',
        op: 'eq',
        expected: '',
        enabled: true,
        note: '',
        ...r,
      }
      const ext = merged as AssertRuleWithExt
      ext.group = 'business'
      if ((merged.note ?? '').trim()) ext.autoNamed = false
      else {
        ext.autoNamed = true
        merged.note = ruleLabel(merged)
      }
      x.assertRules.push(merged)
      added.push(ruleDisplayName(merged))
    }
    edit()
    if (!added.length) return { added: [], stopped: [], kept: [] }
    return registerBusinessRule(x, added)
  }

  /** 请求级选项（超时 / 重定向） */
  const updateRequestOption = (patch: { timeoutMs?: number; followRedirects?: boolean }): void => {
    if (!session.can('design')) return deny()
    const x = item()
    if (patch.timeoutMs !== undefined)
      x.timeoutMs = Math.max(100, Math.min(600_000, Math.round(patch.timeoutMs) || 60_000))
    if (patch.followRedirects !== undefined) x.followRedirects = patch.followRedirects
    edit()
  }

  /** 模型绑定：请求体（kind='request'）或指定状态码响应（kind='response'）绑定模型稳定 ID；空值解除 */
  const setModelRef = (kind: 'request' | 'response', status: string, modelId: string): void => {
    if (!session.can('design')) return deny()
    const x = item()
    const refs: { request?: string; responses: Record<string, string> } = {
      request: x.modelRefs?.request,
      responses: { ...x.modelRefs?.responses },
    }
    if (kind === 'request') {
      if (modelId) refs.request = modelId
      else delete refs.request
    } else {
      const key = String(status || '').trim()
      if (key) {
        if (modelId) refs.responses[key] = modelId
        else delete refs.responses[key]
      }
    }
    const hasResponses = Object.keys(refs.responses).length > 0
    if (refs.request || hasResponses) {
      x.modelRefs = {
        ...(refs.request ? { request: refs.request } : {}),
        ...(hasResponses ? { responses: refs.responses } : {}),
      }
    } else {
      delete x.modelRefs
    }
    edit()
  }

  /** 删除模型时清理接口中指向该模型的绑定（按稳定 ID 或旧名称匹配） */
  const clearModelReferences = (modelId: string, modelName?: string): void => {
    if (!session.can('design')) return deny()
    const names = new Set<string>([modelId, modelName ?? ''].filter(Boolean))
    let changed = false
    for (const x of items.value) {
      const refs = x.modelRefs
      if (!refs) continue
      if (refs.request && names.has(refs.request)) {
        delete refs.request
        changed = true
      }
      if (refs.responses) {
        for (const k of Object.keys(refs.responses)) {
          if (names.has(refs.responses[k]!)) {
            delete refs.responses[k]
            changed = true
          }
        }
        if (!Object.keys(refs.responses).length) delete refs.responses
      }
      if (!refs.request && !refs.responses) delete x.modelRefs
    }
    if (changed) edit()
  }

  /** 嵌套文件夹：在指定一级分组下创建（path 支持 '订单/查询' 多级） */
  const addFolder = (g: number, path: string): void => {
    if (!canAct('design')) return deny()
    const clean = path
      .split('/')
      .map((s) => s.trim())
      .filter(Boolean)
      .join('/')
    if (!clean) return ui.toast('文件夹名称不能为空')
    // 文件夹以“存在挂在其路径下的请求”为实体；仅建空目录时记录到 collection 空文件夹列表
    const emptyFolders = collectionEmptyFolders()
    const key = `${g}/${clean}`
    if (!emptyFolders.includes(key)) emptyFolders.push(key)
    saveEmptyFolders(emptyFolders)
    toggleFold(g) // 确保分组展开
    closed.value.delete(g)
    ui.toast('已创建文件夹 · ' + clean)
  }
  /** 空文件夹路径（存在 collection.variables 之外的隐藏字段会污染导出，改用模块级 + 持久化到 items? 简化：记录在 collection 扩展上） */
  function collectionEmptyFolders(): string[] {
    const holder = collection as unknown as { folders?: string[] }
    if (!Array.isArray(holder.folders)) holder.folders = []
    return holder.folders
  }
  function saveEmptyFolders(list: string[]): void {
    ;(collection as unknown as { folders?: string[] }).folders = list
  }
  /** 全部文件夹路径列表（含由请求推导出的目录 + 空目录） */
  const folderPaths = computed<string[]>(() => {
    const out = new Set<string>()
    for (const x of items.value) if (x.folder) {
      const segs = x.folder.split('/').filter(Boolean)
      for (let i = 1; i <= segs.length; i++) out.add(x.g + '/' + segs.slice(0, i).join('/'))
    }
    for (const p of collectionEmptyFolders()) out.add(p)
    return [...out]
  })
  /** 重命名文件夹（含其下所有请求的路径前缀） */
  const renameFolder = (fullPath: string, newName: string): void => {
    if (!canAct('design')) return deny()
    const [gStr, ...rest] = fullPath.split('/')
    const g = Number(gStr)
    const oldPath = rest.join('/')
    const trimmed = newName.trim()
    if (!oldPath || !trimmed) return
    const parent = oldPath.split('/').slice(0, -1).join('/')
    const nextPath = parent ? parent + '/' + trimmed : trimmed
    for (const x of items.value) {
      if (x.g !== g || !x.folder) continue
      if (x.folder === oldPath) x.folder = nextPath
      else if (x.folder.startsWith(oldPath + '/')) x.folder = nextPath + x.folder.slice(oldPath.length)
    }
    const empties = collectionEmptyFolders().map((k) => {
      const [kg, ...kr] = k.split('/')
      if (Number(kg) !== g) return k
      const kp = kr.join('/')
      if (kp === oldPath) return g + '/' + nextPath
      if (kp.startsWith(oldPath + '/')) return g + '/' + nextPath + kp.slice(oldPath.length)
      return k
    })
    saveEmptyFolders(empties)
    // 目录级配置键同步迁移（g/oldPath → g/nextPath）
    const fcs = collection.folderConfigs ?? {}
    const nextFc: Record<string, FolderConfig> = {}
    for (const [k, v] of Object.entries(fcs)) {
      const [kg, ...kr] = k.split('/')
      if (Number(kg) !== g) {
        nextFc[k] = v
        continue
      }
      const kp = kr.join('/')
      if (kp === oldPath) nextFc[g + '/' + nextPath] = v
      else if (kp.startsWith(oldPath + '/'))
        nextFc[g + '/' + nextPath + kp.slice(oldPath.length)] = v
      else nextFc[k] = v
    }
    collection.folderConfigs = nextFc
    edit()
    ui.toast('已重命名文件夹')
  }
  /** 删除文件夹（其中请求移回父级，不删除请求） */
  const deleteFolder = (fullPath: string): void => {
    if (!canAct('design')) return deny()
    const [gStr, ...rest] = fullPath.split('/')
    const g = Number(gStr)
    const oldPath = rest.join('/')
    const parent = oldPath.split('/').slice(0, -1).join('/')
    for (const x of items.value) {
      if (x.g !== g || !x.folder) continue
      if (x.folder === oldPath) x.folder = parent
      else if (x.folder.startsWith(oldPath + '/'))
        x.folder = (parent ? parent + '/' : '') + x.folder.slice(oldPath.length + 1)
    }
    saveEmptyFolders(
      collectionEmptyFolders().filter((k) => {
        const [kg, ...kr] = k.split('/')
        if (Number(kg) !== g) return true
        const kp = kr.join('/')
        if (kp === oldPath) return false
        if (kp.startsWith(oldPath + '/')) return false
        return true
      }),
    )
    // 删除的目录配置一并清理
    const fcs = collection.folderConfigs ?? {}
    for (const k of Object.keys(fcs)) {
      const [kg, ...kr] = k.split('/')
      if (Number(kg) !== g) continue
      const kp = kr.join('/')
      if (kp === oldPath || kp.startsWith(oldPath + '/')) delete fcs[k]
    }
    edit()
    ui.toast('已删除文件夹（其中接口移至上一级）')
  }
  /** 移动接口到目标分组 / 文件夹（folder 为空 = 分组根；支持嵌套路径） */
  const moveItem = (idx: number, g: number, folder = ''): void => {
    if (!canAct('design')) return
    const x = items.value[idx]
    if (!x) return
    x.g = g
    x.folder = folder
      .split('/')
      .map((s) => s.trim())
      .filter(Boolean)
      .join('/')
    // 确保目录被标记存在（即使无请求）
    const segs = x.folder.split('/').filter(Boolean)
    if (segs.length) {
      const empties = collectionEmptyFolders()
      for (let i = 1; i <= segs.length; i++) {
        const p = g + '/' + segs.slice(0, i).join('/')
        if (!empties.includes(p)) empties.push(p)
      }
      saveEmptyFolders(empties)
    }
    edit()
    // 已打开标签下标不变，当前下标不变（仅位置变化）
  }

  /** 集合级配置更新（认证 / 公共头 / 变量 / 脚本 / 断言；目录配置合并保留） */
  const updateCollection = (patch: Partial<CollectionConfig>): void => {
    if (!canAct('design')) return deny()
    const prevFolders = collection.folderConfigs ?? {}
    Object.assign(collection, patch)
    if (patch.folderConfigs && typeof patch.folderConfigs === 'object' && !Array.isArray(patch.folderConfigs)) {
      collection.folderConfigs = { ...prevFolders, ...patch.folderConfigs }
    } else {
      collection.folderConfigs = prevFolders
    }
  }
  /** 目录级配置读取（键为 `g/path`） */
  const folderConfigAt = (pathKey: string): FolderConfig =>
    collection.folderConfigs?.[pathKey] ?? {}
  /** 目录级配置更新（公共头 / 查询 / 变量 / 认证 / 操作块；未设置 auth 表示继续向父级 / 集合继承） */
  const updateFolderConfig = (pathKey: string, patch: Partial<FolderConfig>): void => {
    if (!canAct('design')) return deny()
    if (!collection.folderConfigs || typeof collection.folderConfigs !== 'object')
      collection.folderConfigs = {}
    const cur = collection.folderConfigs[pathKey] ?? {}
    const next: FolderConfig = { ...cur, ...patch }
    if (patch.authConfig) next.authConfig = { ...cur.authConfig, ...patch.authConfig }
    if (patch.requestDefaults)
      next.requestDefaults = { ...cur.requestDefaults, ...patch.requestDefaults }
    collection.folderConfigs[pathKey] = next
  }
  /** 清除目录级配置 */
  const removeFolderConfig = (pathKey: string): void => {
    if (!canAct('design')) return deny()
    if (collection.folderConfigs) delete collection.folderConfigs[pathKey]
  }

  /** 公共 Header / Query 行操作（folderKey 为空 = 集合级） */
  const addCommonParam = (kind: 'header' | 'query', folderKey = ''): void => {
    if (!canAct('design')) return deny()
    const row: ParamRow = ['', '', kind === 'header' ? 'Header' : 'Query', '']
    if (folderKey) {
      const fc = folderConfigAt(folderKey)
      const key = kind === 'header' ? 'headers' : 'query'
      const rows = Array.isArray(fc[key]) ? [...(fc[key] ?? [])] : []
      rows.push(row)
      updateFolderConfig(folderKey, { [key]: rows })
    } else {
      if (kind === 'header') collection.headers.push(row)
      else collection.query.push(row)
    }
  }
  const updateCommonParam = (
    kind: 'header' | 'query',
    i: number,
    j: number,
    v: string,
    folderKey = '',
  ): void => {
    if (!session.can('design')) return
    const key = kind === 'header' ? 'headers' : 'query'
    if (folderKey) {
      const fc = folderConfigAt(folderKey)
      const rows = (fc[key] ?? []).map((r) => [...r] as ParamRow)
      const row = rows[i]
      if (!row) return
      ;(row as unknown as string[])[j] = v
      updateFolderConfig(folderKey, { [key]: rows })
    } else {
      const row = (kind === 'header' ? collection.headers : collection.query)[i]
      if (row) (row as unknown as string[])[j] = v
    }
  }
  const delCommonParam = (kind: 'header' | 'query', i: number, folderKey = ''): void => {
    if (!canAct('design')) return deny()
    const key = kind === 'header' ? 'headers' : 'query'
    if (folderKey) {
      const rows = [...(folderConfigAt(folderKey)[key] ?? [])]
      rows.splice(i, 1)
      updateFolderConfig(folderKey, { [key]: rows })
    } else {
      if (kind === 'header') collection.headers.splice(i, 1)
      else collection.query.splice(i, 1)
    }
  }
  /** 兼容旧函数名 */
  const addFolderHeader = (pathKey: string): void => addCommonParam('header', pathKey)
  const updateFolderHeader = (pathKey: string, i: number, j: number, v: string): void =>
    updateCommonParam('header', i, j, v, pathKey)
  const delFolderHeader = (pathKey: string, i: number): void => delCommonParam('header', i, pathKey)
  const addCollectionHeader = (): void => addCommonParam('header')
  const updateCollectionHeader = (i: number, j: number, v: string): void =>
    updateCommonParam('header', i, j, v)
  const delCollectionHeader = (i: number): void => delCommonParam('header', i)
  const addCollectionQuery = (): void => addCommonParam('query')
  const updateCollectionQuery = (i: number, j: number, v: string): void =>
    updateCommonParam('query', i, j, v)
  const delCollectionQuery = (i: number): void => delCommonParam('query', i)

  /** 变量行操作（folderKey 为空 = 集合级） */
  const addVar = (folderKey = ''): void => {
    if (!canAct('design')) return deny()
    const row: VariableRow = {
      id: 'var-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 6),
      key: '',
      value: '',
      type: 'string',
      secret: false,
      enabled: true,
      note: '',
    }
    if (folderKey) {
      const rows = [...normalizeVariableRows(folderConfigAt(folderKey).variables), row]
      updateFolderConfig(folderKey, { variables: rows })
    } else collection.variables.push(row)
  }
  const updateVar = (i: number, patch: Partial<VariableRow>, folderKey = ''): void => {
    if (!session.can('design')) return
    if (folderKey) {
      const rows = normalizeVariableRows(folderConfigAt(folderKey).variables).map((r, idx) =>
        idx === i ? { ...r, ...patch } : r,
      )
      updateFolderConfig(folderKey, { variables: rows })
    } else {
      const row = collection.variables[i]
      if (!row) return
      Object.assign(row, patch)
      if (patch.type === 'secret') row.secret = true
    }
  }
  const delVar = (i: number, folderKey = ''): void => {
    if (!canAct('design')) return deny()
    if (folderKey) {
      const rows = normalizeVariableRows(folderConfigAt(folderKey).variables)
      rows.splice(i, 1)
      updateFolderConfig(folderKey, { variables: rows })
    } else collection.variables.splice(i, 1)
  }
  const addFolderVar = (pathKey: string): void => addVar(pathKey)
  const updateFolderVar = (pathKey: string, i: number, patch: Partial<VariableRow>): void =>
    updateVar(i, patch, pathKey)
  const delFolderVar = (pathKey: string, i: number): void => delVar(i, pathKey)
  const addCollectionVar = (): void => addVar()
  const updateCollectionVar = (i: number, patch: Partial<VariableRow>): void => updateVar(i, patch)
  const delCollectionVar = (i: number): void => delVar(i)

  /** 集合 / 目录请求默认值更新 */
  const updateRequestDefaults = (patch: Partial<RequestDefaults>, folderKey = ''): void => {
    if (!canAct('design')) return deny()
    if (folderKey) {
      const cur = folderConfigAt(folderKey).requestDefaults ?? {}
      const next = { ...cur, ...patch }
      for (const k of Object.keys(next) as (keyof RequestDefaults)[])
        if (next[k] === undefined) delete next[k]
      updateFolderConfig(folderKey, { requestDefaults: next })
    } else {
      const next = { ...collection.requestDefaults, ...patch }
      for (const k of Object.keys(next) as (keyof RequestDefaults)[])
        if (next[k] === undefined) delete next[k]
      collection.requestDefaults = next
    }
  }

  /** 前置 / 后置操作块列表（scope 为空 = 集合） */
  const actionsAt = (phase: 'pre' | 'post', folderKey = ''): ActionBlock[] => {
    if (folderKey) {
      const fc = folderConfigAt(folderKey)
      return (phase === 'pre' ? fc.preActions : fc.postActions) ?? []
    }
    return (phase === 'pre' ? collection.preActions : collection.postActions) ?? []
  }
  const setActions = (phase: 'pre' | 'post', list: ActionBlock[], folderKey = ''): void => {
    if (folderKey) updateFolderConfig(folderKey, phase === 'pre' ? { preActions: list } : { postActions: list })
    else if (phase === 'pre') collection.preActions = list
    else collection.postActions = list
  }
  const addActionBlock = (phase: 'pre' | 'post', type: ActionType, folderKey = ''): void => {
    if (!canAct('design')) return deny()
    setActions(phase, [...actionsAt(phase, folderKey), createAction(type, phase)], folderKey)
  }
  const updateActionBlock = (
    phase: 'pre' | 'post',
    i: number,
    patch: Partial<ActionBlock>,
    folderKey = '',
  ): void => {
    if (!session.can('design')) return
    const list = [...actionsAt(phase, folderKey)]
    const block = list[i]
    if (!block) return
    if (patch.rule && block.rule) patch.rule = { ...block.rule, ...patch.rule }
    list[i] = { ...block, ...patch }
    setActions(phase, list, folderKey)
  }
  const delActionBlock = (phase: 'pre' | 'post', i: number, folderKey = ''): void => {
    if (!canAct('design')) return deny()
    const list = [...actionsAt(phase, folderKey)]
    list.splice(i, 1)
    setActions(phase, list, folderKey)
  }
  const moveActionBlock = (
    phase: 'pre' | 'post',
    i: number,
    delta: number,
    folderKey = '',
  ): void => {
    if (!session.can('design')) return
    const list = [...actionsAt(phase, folderKey)]
    const j = i + delta
    if (j < 0 || j >= list.length) return
    const [item] = list.splice(i, 1)
    if (item) list.splice(j, 0, item)
    setActions(phase, list, folderKey)
  }
  /** 集合级断言规则增删改（P1·05：带分组与自动命名；集合规则作用于全部请求，不自动停用单接口基础检查） */
  const addCollectionRule = (): AssertChangeSummary => {
    if (!canAct('design')) {
      deny()
      return { added: [], stopped: [], kept: [] }
    }
    const merged: AssertRule = {
      id: 'crule-' + Date.now().toString(36),
      type: 'status',
      expr: '',
      op: 'eq',
      expected: '200',
      enabled: true,
      note: '',
    }
    const ext = merged as AssertRuleWithExt
    ext.group = 'basic'
    ext.autoNamed = true
    merged.note = ruleLabel(merged)
    collection.assertRules.push(merged)
    return { added: [ruleDisplayName(merged)], stopped: [], kept: [] }
  }
  const updateCollectionRule = (i: number, patch: Partial<AssertRule>): void => {
    if (!session.can('design')) return
    const rule = collection.assertRules[i] as AssertRuleWithExt | undefined
    if (!rule) return
    const semanticKeys: (keyof AssertRule)[] = ['type', 'expr', 'op', 'expected']
    const semanticChanged = semanticKeys.some(
      (k) => patch[k] !== undefined && patch[k] !== rule[k],
    )
    Object.assign(rule, patch)
    if (rule.autoNamed !== false) rule.note = ruleLabel(rule)
    if (rule.group === undefined) rule.group = inferRuleGroup(rule)
    if (semanticChanged && rule.id && liveRow.value) staleIds(liveRow.value).add(rule.id)
  }
  const delCollectionRule = (i: number): void => {
    if (!canAct('design')) return deny()
    collection.assertRules.splice(i, 1)
  }

  /** 集合快照（工作区 / 多集合切换用） */
  function exportSession(): CollectionSnapshot {
    return JSON.parse(JSON.stringify(sessionSnapshot())) as CollectionSnapshot
  }

  function exportSnapshot(saveId?: string): CollectionSnapshot {
    return JSON.parse(
      JSON.stringify(sharedSnapshot(sessionSnapshot(), saveId)),
    ) as CollectionSnapshot
  }

  /** 恢复集合快照（切换集合 / 打开工作区） */
  function restoreSnapshot(snap: CollectionSnapshot, fromSession = false, sameContext = false): void {
    if (!snap) return
    const responses = new Map(items.value.map((item, i) => [item.id, live.value[i]]))
    const legacy = snap.items?.filter((x) => x.scratch) ?? []
    if (
      !fromSession &&
      legacy.length &&
      window.confirm(
        '发现 ' +
          legacy.length +
          ' 条旧版快捷请求。确定将其转为正式接口？取消将仅恢复为临时标签，下次同步会从集合移除，关闭前请手动保存需要的请求。',
      )
    ) {
      snap = {
        ...snap,
        items: snap.items.map((x) => (x.scratch ? { ...x, scratch: false, dirty: false } : x)),
      }
    }
    applyCollectionFrom(snap.collection)
    items.value = normalizeApiList(Array.isArray(snap.items) ? snap.items : createApis())
    current.value = Number.isInteger(snap.current) && items.value[snap.current] ? snap.current : 0
    const open = snap.opened?.filter((i) => items.value[i]) ?? []
    opened.value = open.length ? open : items.value.length ? [current.value] : []
    if (items.value.length && !opened.value.includes(current.value))
      opened.value.push(current.value)
    closed.value = new Set(snap.closed ?? [])
    stars.value = new Set((snap.stars ?? []).filter((i) => items.value[i]))
    if (Array.isArray(snap.history)) historyList.value = snap.history
    historyCleared.value = (snap as Workbench).historyCleared === true
    if (sameContext) {
      live.value = {}
      items.value.forEach((item, i) => {
        const response = responses.get(item.id)
        if (response) rememberLive(i, response)
      })
    } else {
      resetRequests()
      Object.keys(runVars).forEach((k) => delete runVars[k])
    }
  }

  /** 批量编辑解析结果 */
  interface BatchParseResult {
    rows: ParamRow[]
    lossy: boolean
    changes: { line: string; kind: 'add' | 'remove' | 'change' }[]
    before: string
    after: string
  }

  /**
   * 解析批量编辑文本（每行 `名称=值`，值保留等号；空值保留）。
   * 按位置 / 键名复用原行的类型、说明与禁用位：原样提交逐行完全一致；
   * 无法保留原行说明 / 类型 / 禁用状态时标记 lossy，由调用方先展示变化确认。
   */
  function parseBatchText(text: string): BatchParseResult {
    const oldRows = currentRows().slice()
    const defaultType = reqTab.value === 0 ? 'Query' : 'Header'
    const lines = text
      .split(/\r?\n/)
      .filter((l) => l.trim() !== '')
    const usedOld = new Set<number>()
    const rows: ParamRow[] = []
    const addedLines: string[] = []
    for (const line of lines) {
      const eq = line.indexOf('=')
      const k = (eq >= 0 ? line.slice(0, eq) : line).trim()
      const v = eq >= 0 ? line.slice(eq + 1) : ''
      let baseIdx = -1
      const posIdx = rows.length
      if (
        posIdx < oldRows.length &&
        !usedOld.has(posIdx) &&
        oldRows[posIdx]![0] === k &&
        (v !== oldRows[posIdx]![1] || !usedOld.has(posIdx))
      ) {
        baseIdx = posIdx
      }
      if (baseIdx < 0)
        baseIdx = oldRows.findIndex((r, i) => !usedOld.has(i) && r[0] === k)
      const base = baseIdx >= 0 ? oldRows[baseIdx] : undefined
      if (baseIdx >= 0) usedOld.add(baseIdx)
      else addedLines.push(line)
      rows.push([
        k,
        v,
        base?.[2] || defaultType,
        base?.[3] || '',
        base?.[4] ? true : undefined,
      ])
    }
    const lostLines: string[] = []
    const changes: { line: string; kind: 'add' | 'remove' | 'change' }[] = []
    oldRows.forEach((r, i) => {
      if (usedOld.has(i)) return
      const hasMeta = !!(r[4] || (r[3] ?? '').trim() || (r[2] && r[2] !== defaultType))
      if (hasMeta) {
        lostLines.push(`${r[0]}=${r[1]}`)
        changes.push({
          line: `${r[0]}=${r[1]}（${r[2] || defaultType}${r[4] ? ' · 已禁用' : ''}${
            r[3] ? ' · ' + r[3] : ''
          }）`,
          kind: 'remove',
        })
      }
    })
    for (const l of addedLines) changes.push({ line: l, kind: 'add' })
    const lossy = lostLines.length > 0
    if (!lossy && rows.length !== oldRows.length) {
      // 仅增删行（无元数据丢失）也记录变化，供提示
      const beforeSet = oldRows.map((r) => `${r[0]}=${r[1]}`)
      const afterSet = rows.map((r) => `${r[0]}=${r[1]}`)
      for (const l of beforeSet) if (!afterSet.includes(l)) changes.push({ line: l, kind: 'remove' })
      for (const l of afterSet) if (!beforeSet.includes(l)) changes.push({ line: l, kind: 'add' })
    }
    return {
      rows,
      lossy,
      changes,
      before: oldRows.map((r) => `${r[0]}=${r[1]}`).join('\n'),
      after: rows.map((r) => `${r[0]}=${r[1]}`).join('\n'),
    }
  }

  /** 批量编辑应用（原型 dobatch；保留启用状态、位置、说明、重复键与等号） */
  const batchApply = (text: string, force = false): void => {
    const parsed = parseBatchText(text)
    const commit = (): void => {
      if (reqTab.value === 0) item().params = parsed.rows
      else item().headers = parsed.rows
      edit()
      ui.closeModal()
      ui.toast('已应用批量编辑')
    }
    if (parsed.lossy && !force) {
      ui.openModal({
        title: '批量编辑确认',
        component: BatchConfirmDialog,
        props: {
          title: '以下行包含无法保留的说明、类型或禁用状态，确认按新内容应用？',
          before: parsed.before,
          after: parsed.after,
          changes: parsed.changes,
          onConfirm: commit,
        },
      })
      return
    }
    commit()
  }

  /** 打开批量编辑弹层（原型 batch） */
  const promptBatch = (): void => {
    if (!canAct('batch')) return deny()
    ui.openModal({
      title: '批量编辑',
      component: BatchEditDialog,
      props: {
        mode: reqTab.value === 0 ? 'params' : 'headers',
        initialText: currentRows()
          .map((r) => r[0] + '=' + r[1])
          .join('\n'),
        onSubmit: (t: string) => batchApply(t),
      },
    })
  }

  /** 剪贴板（原型 copy()） */
  const copyText = async (s: string, okMsg = '已复制到剪贴板'): Promise<void> => {
    try {
      await navigator.clipboard.writeText(s)
      ui.toast(okMsg)
    } catch {
      ui.toast('复制失败，请手动复制')
    }
  }

  /** 复制最终地址：默认对密钥值脱敏 */
  const copyUrl = (): void => {
    const idx = current.value
    const raw = buildUrlAt(idx)
    const masked = maskRequestUrl(raw, idx)
    void copyText(masked, masked !== raw ? '已复制地址（密钥已脱敏）' : '已复制到剪贴板')
  }
  /**
   * 复制 cURL（A15）：与真实执行同一构造链（buildRequestAt），含解析后的请求头、
   * 认证注入与请求体；默认对密钥值脱敏。
   */
  function curlTemplate() {
    const kind = kindOf(item().m)
    // cURL 只能表达 HTTP 语义（SSE 以 GET/POST + 事件流头近似）
    if (kind !== 'http' && kind !== 'sse') {
      ui.toast(protocolName(proto.value) + ' 协议不支持生成 cURL，请使用协议专用调试')
      return
    }
    const req = buildRequest(kind)
    const { cfg } = effectiveAuthAt(current.value)
    const { command, file } = shareCurl(req, secretValuesAt(current.value), cfg.apiKeyName, kind === 'sse')
    if (req.bodyError && !file) {
      ui.toast('请求体无效，请检查后再生成 cURL')
      return
    }
    return { command, file }
  }
  const copyCurl = (): void => {
    const template = curlTemplate()
    if (!template) return
    void copyText(template.command, template.file
      ? '已复制 cURL 模板，文件内容未包含，请替换 {{FILE}} 并补填凭据'
      : '已复制 cURL，凭据占位符需自行填写')
  }
  const copyResponse = (): void => void copyText(responseText())

  /** 普通下载只读本地快照。截断时始终保存正文预览，不受当前页签影响。 */
  const downloadResponse = (): void => {
    const l = liveRow.value
    const base = l?.truncated ? 'response.partial' : 'response'
    if (l?.bodyBase64) {
      try {
        const bytes = base64ToBytes(l.bodyBase64)
        const mime =
          (responseContentType.value || 'application/octet-stream').split(';')[0]!.trim() ||
          'application/octet-stream'
        const a = document.createElement('a')
        a.href = URL.createObjectURL(new Blob([new Uint8Array(bytes)], { type: mime }))
        a.download = base + '.' + extForMime(mime)
        a.click()
        setTimeout(() => URL.revokeObjectURL(a.href), 1200)
      } catch {
        ui.toast('二进制响应解码失败')
      }
      return
    }
    const a = document.createElement('a')
    const text = l && (l.truncated || (resTab.value === 0 && !l.sse && !stream.value)) ? l.bodyText : responseText()
    a.href = URL.createObjectURL(new Blob([text], { type: 'text/plain;charset=utf-8' }))
    a.download = base + '.txt'
    a.click()
    setTimeout(() => URL.revokeObjectURL(a.href), 1200)
  }

  function reviewDownload() {
    const row = liveRow.value
    const frozen = row?.requestId && frozenRequests.get(row.requestId)
    if (!session.can('run')) return { reason: '当前角色无执行权限。' }
    if (
      !row?.truncated || row.fromExample || row.notSent || !frozen ||
      downloadIds.get(row) !== row.requestId ||
      !frozen.context.apiId || frozen.context.apiId !== items.value[current.value]?.id ||
      frozen.context.mode !== row.execMode || frozen.context.envId !== row.envId ||
      !frozen.context.maskedUrl || frozen.request.bodyError
    ) {
      return { reason: '无法核对原请求。请检查接口与环境后手动发送。' }
    }
    const { mode, kind } = frozen.context
    if (mode === 'sim' || mode !== execMode.value || (kind !== 'http' && kind !== 'sse'))
      return { reason: '当前执行位置或协议不支持重新请求。请核对后手动发送。' }
    const method = frozen.request.method
    if (!['GET', 'HEAD'].includes(method))
      return { reason: method + ' 可能重复写入，已禁止重新请求。请检查风险后手动发送。' }
    return { frozen }
  }
  const downloadBlockReason = computed(() => reviewDownload().reason)

  /** 用户切换环境后仍展示并使用原请求，不从表单重建。 */
  function downloadFullResponseAction(): void {
    if (fullDownload.value.status === 'running') return ui.toast('已有完整下载任务正在进行')
    const { frozen, reason } = reviewDownload()
    if (!frozen) {
      fullDownload.value = { status: 'error', message: reason, requestId: liveRow.value?.requestId }
      return ui.toast(reason)
    }
    const { context, request } = frozen
    const currentEnv = project.envs[project.envIndex]?.name || '未选择环境'
    let confirmed = false
    fullDownload.value = { status: 'idle', message: '' }
    ui.openModal({
      title: '重新请求完整内容',
      component: ConfirmDialog,
      props: {
        message: '这会携带原请求凭据再次访问服务，可能产生费用或其他副作用。新响应可能与原内容不同。',
        details: [
          request.method + ' ' + context.maskedUrl,
          '原环境 · ' + (context.envName || '未选择环境') + '（当前 · ' + currentEnv + '）',
          '原请求 · ' + new Date(context.startedAt).toLocaleString() + ' · ' + execModeLabel(context.mode),
        ],
        confirmText: '确认重新请求并保存',
        danger: true,
        onConfirm: () => {
          if (confirmed || fullDownload.value.status === 'running') return
          confirmed = true
          if (reviewDownload().frozen !== frozen) return ui.toast('原请求已变更，请重新核对')
          return fetchFullResponse(context, request)
        },
      },
    })
  }

  async function fetchFullResponse(ctx: RequestExecContext, req: ExecRequest): Promise<void> {
    const { kind, mode, requestId } = ctx
    const defaultName = suggestDownloadName(ctx.maskedUrl, responseContentType.value || '')
    fullDownload.value = {
      status: 'running',
      message: '正在重新请求完整内容，不自动重试',
      requestId,
    }
    let r: ExecDownloadResult
    try {
      r = await downloadResponseFull(kind, mode, req, { defaultName })
    } catch (err) {
      r = { ok: false, error: err instanceof Error ? err.message : String(err) }
    }
    if (r.cancelled) {
      fullDownload.value = {
        status: 'cancelled',
        message: r.error ?? '已取消完整下载',
        requestId,
      }
    } else if (!r.ok) {
      fullDownload.value = {
        status: 'error',
        message: r.error ?? '完整下载失败',
        requestId,
      }
      ui.toast('完整下载失败 · ' + (r.error ?? '未知错误'))
    } else {
      const size = r.size ?? 0
      const parts = ['完整下载完成']
      if (r.path) parts.push(r.path)
      else if (r.name) parts.push(r.name)
      if (size) parts.push(`${size} 字节`)
      if (r.sha256) parts.push('SHA-256 ' + r.sha256.slice(0, 16) + '…')
      fullDownload.value = {
        status: 'done',
        message: parts.join(' · '),
        path: r.path,
        name: r.name,
        size: r.size,
        sha256: r.sha256,
        requestId,
      }
      ui.toast('完整响应已下载')
    }
  }

  /* ---------------- 执行（docs/02：执行端显式选择，失败标注阶段，不静默换路） ---------------- */
  /** 协议种类 → 执行引擎 kind */
  function kindOf(m: HttpMethod): ExecKind {
    const p = protoOf(m)
    return p === 'HTTP' ? 'http' : (p.toLowerCase() as ExecKind)
  }

  /** 新建响应快照行 */
  function newLiveRow(): LiveResponse {
    return {
      ok: true,
      status: 0,
      statusText: '',
      headers: [],
      bodyText: '',
      truncated: false,
      sizeBytes: 0,
      elapsed: 0,
      timing: null,
      events: [],
      eventTimes: [],
      frames: [],
      frameSeq: 0,
      frameLastAt: 0,
      assertions: [],
      logs: [],
      at: '',
    }
  }

  /** 合并后的请求作用域变量扁平表（脚本 getEnv / 变量参考用） */
  function flatVarsAt(
    idx: number,
    extraRun?: Record<string, string>,
    envIdx?: number,
  ): Record<string, string> {
    const out: Record<string, string> = {}
    for (const layer of layersFor(idx, extraRun, envIdx)) {
      if (Array.isArray(layer.vars)) {
        for (const row of layer.vars)
          if (row && row.key && row.enabled !== false) out[row.key] = String(row.value ?? '')
      } else {
        for (const [k, v] of Object.entries(layer.vars)) out[k] = String(v ?? '')
      }
    }
    return out
  }

  /** 收集指定接口当前作用域内的密钥值（用于日志 / 预览 / 复制 / 历史脱敏） */
  function secretValuesAt(
    idx: number,
    extraRun?: Record<string, string>,
    envIdx?: number,
  ): string[] {
    const { cfg, token } = effectiveAuthAt(idx, extraRun, envIdx)
    // A Basic username can also be a public hostname. Mask it in authentication and diagnostics only.
    const out = [token, cfg.password, cfg.apiKeyValue, cfg.jwtToken, cfg.jwtSecret, cfg.oauth2Token]
    const add = (value: string) => {
      if (value) out.push(resolveAt(value, idx, extraRun, envIdx))
    }
    for (const { vars } of layersFor(idx, extraRun, envIdx)) {
      if (Array.isArray(vars)) {
        for (const row of vars)
          if (row.secret || isSensitiveParamName(row.key)) add(row.value)
      } else {
        for (const [key, value] of Object.entries(vars))
          if (isSensitiveParamName(key)) add(value)
      }
    }
    return [...new Set(out.filter((v): v is string => !!v))]
  }

  /** 脱敏后的最终请求地址（预览 / 复制 / 历史 / 报告默认使用） */
  function maskedUrlAt(idx: number, extraRun?: Record<string, string>, envIdx?: number): string {
    return maskRequestUrl(buildUrlAt(idx, extraRun, envIdx), idx, extraRun, envIdx)
  }

  function maskRequestUrl(url: string, idx: number, extraRun?: Record<string, string>, envIdx?: number) {
    if (!url) return ''
    const { cfg } = effectiveAuthAt(idx, extraRun, envIdx)
    const secrets = secretValuesAt(idx, extraRun, envIdx)
    return requestPrivacy(undefined, secrets, cfg.apiKeyName).urlOf(url)
  }

  /** 由指定接口构造执行请求（解析变量 / 合并集合·目录头 / 注入认证 / 结构化请求体） */
  function buildRequestAt(
    idx: number,
    kind: ExecKind,
    extraRun?: Record<string, string>,
    envIdx?: number,
    opts?: { op?: 'card' | 'send' | 'list'; mappedPath?:string },
  ): ExecRequest {
    const x = items.value[idx] ?? item()
    const R = (s: string): string => resolveAt(s, idx, extraRun, envIdx)
    const protoCfg = cfgAt(idx)
    // 1) 请求头：集合头（低） → 目录头（远→近，近覆盖远） → 请求头（高，同名覆盖）；Cookie 并入 Cookie 头
    const headerMap = new Map<string, [string, string]>()
    const putHeader = (name: string, value: string, override = true): void => {
      if (!name) return
      const key = name.toLowerCase()
      if (!override && headerMap.has(key)) return
      headerMap.set(key, [name, value])
    }
    for (const r of collection.headers ?? [])
      if (!r[4] && r[0]) putHeader(R(r[0]), R(r[1]), false)
    for (const fc of folderConfigChainAt(idx))
      for (const r of fc.cfg.headers ?? [])
        if (!r[4] && r[0]) putHeader(R(r[0]), R(r[1]), true)
    for (const r of x.headers) if (!r[4] && r[0]) putHeader(R(r[0]), R(r[1]), true)
    const cookies: string[] = []
    for (const [k, v, at, , off] of x.params) {
      if (off || at !== 'Cookie' || !k) continue
      cookies.push(`${R(k)}=${R(v)}`)
    }
    // 2) 认证注入（已有同名头时不覆盖）；API Key Cookie 与 Cookie 参数合并
    const auth = authPartsAt(idx, extraRun, envIdx)
    for (const [k, v] of auth.headers) putHeader(k, v, false)
    for (const [k, v] of auth.cookies) cookies.push(`${k}=${v}`)
    if (cookies.length) {
      const old = headerMap.get('cookie')?.[1]
      putHeader('Cookie', old ? old + '; ' + cookies.join('; ') : cookies.join('; '))
    }
    const defaults = effectiveRequestDefaultsAt(idx, extraRun, envIdx)
    if (defaults.defaultContentType) putHeader('Content-Type', defaults.defaultContentType, false)
    const headers = [...headerMap.values()]
    const hasHeader = (name: string): boolean => headerMap.has(name.toLowerCase())
    const url = buildUrlAt(idx, extraRun, envIdx,opts?.mappedPath)
    const timeoutMs = defaults.timeoutMs
    const followRedirects = defaults.followRedirects
    const base = {
      headers,
      url,
      version: protoCfg.version,
      timeoutMs,
      followRedirects,
      proxied: false,
    }
    const contentTypeFor = (t: BodyType): string =>
      ({
        json: 'application/json',
        text: 'text/plain; charset=utf-8',
        xml: 'application/xml; charset=utf-8',
        'form-urlencoded': 'application/x-www-form-urlencoded',
        graphql: 'application/json',
        multipart: '',
        binary: 'application/octet-stream',
        none: '',
      })[t] ?? ''

    switch (kind) {
      case 'sse': {
        // SSE 条目的 m 不是 HTTP 方法：实际方法按目标接口配置传输归一（GET/POST）
        const t = (protoCfg.transport ?? 'GET').toUpperCase()
        const method = t === 'POST' ? 'POST' : 'GET'
        let body: string | undefined
        let bodyError: string | undefined
        if (method === 'POST') {
          const built = buildHttpBodyAt(idx, extraRun, envIdx, hasHeader, putHeader)
          body = built.body
          bodyError = built.bodyError
        }
        return { ...base, method, body, bodyError, headers: [...headerMap.values()] }
      }
      case 'ws':
        // WS 首条消息取编辑区草稿（建连成功后自动发送）
        return { ...base, method: 'GET', body: editorValueAt(idx, 'message') || undefined }
      case 'mcp':
        // tools/call：编辑区参数 JSON + 当前工具名（__tool 约定，引擎侧剥离）；参数中的 {{var}} 解析后再发送
        return {
          ...base,
          method: 'POST',
          body: R(withToolAt(idx, argsKey())),
          op: 'call',
          timeoutMs: 60_000,
        }
      case 'a2a':
        // 仅显式 op='card' 时拉取 Agent Card；其余均走 message/send
        return opts?.op === 'card'
          ? { ...base, method: 'GET', op: 'card', timeoutMs: 60_000 }
          : {
              ...base,
              method: 'POST',
              body: R(editorValueAt(idx, 'message')),
              op: 'send',
              timeoutMs: 60_000,
            }
      case 'sio':
        // Socket.IO：首条消息建连后按配置事件 emit；path / transports / 事件名来自协议配置
        return {
          ...base,
          method: 'POST',
          body: editorValueAt(idx, 'message') || undefined,
          event: protoCfg.event || 'message',
          socketPath: protoCfg.path || '/socket.io',
          transports: protoCfg.transport || 'websocket',
        }
      case 'tcp':
        // 原始 TCP：地址为 host:port；首条消息按编码（text/hex）发送
        return {
          ...base,
          method: 'POST',
          body: editorValueAt(idx, 'message') || undefined,
          encoding: protoCfg.encoding === 'hex' ? 'hex' : 'text',
        }
      case 'grpc':
        // gRPC：地址 host:port；消息 JSON + 服务 / 方法 / metadata 来自协议配置
        return {
          ...base,
          method: 'POST',
          body: R(editorValueAt(idx, 'message') || '{}'),
          proto: protoCfg.proto,
          service: protoCfg.service,
          rpc: protoCfg.rpc,
          metadata: protoCfg.metadata,
          timeoutMs: 60_000,
        }
      case 'dubbo':
        // Dubbo 泛化：Telnet 命令由引擎组装；实参 JSON（数组）取消息编辑器草稿，缺省回退配置 args
        return {
          ...base,
          method: 'POST',
          body: R(editorValueAt(idx, 'message') || protoCfg.args || '[]'),
          service: protoCfg.service,
          rpc: protoCfg.rpc,
          paramTypes: protoCfg.paramTypes,
          dubboVersion: protoCfg.version,
          op: opts?.op === 'list' ? 'list' : 'send',
          timeoutMs: 15_000,
        }
      case 'webhook':
        // Webhook：入站协议，store 层拦截（webhookSend），此处兜底
        return { ...base, method: 'POST' }
      default: {
        if (['GET', 'HEAD'].includes(x.m.toUpperCase())) return { ...base, method: x.m }
        const built = buildHttpBodyAt(idx, extraRun, envIdx, hasHeader, putHeader)
        if (built.body !== undefined && !hasHeader('content-type')) {
          const ct = contentTypeFor(built.bodyType ?? x.bodyType ?? 'json')
          if (ct) putHeader('Content-Type', ct)
        }
        return {
          ...base,
          method: x.m,
          body: built.body,
          bodyError: built.bodyError,
          bodyType: built.bodyType,
          bodyFields: built.bodyFields,
          binaryFilePath: built.binaryFilePath,
          binaryFileName: built.binaryFileName,
          binaryMime: built.binaryMime,
          binaryBase64: built.binaryBase64,
          headers: [...headerMap.values()],
        }
      }
    }
  }

  /** 解析 JSON.parse 报错位置（优先 line/column，其次 position 偏移） */
  function jsonErrorLocation(
    message: string,
    text: string,
  ): { line: number; col: number } | null {
    const lm = message.match(/line\s+(\d+)\s+column\s+(\d+)/i)
    if (lm) return { line: Number(lm[1]), col: Number(lm[2]) }
    const pm = message.match(/position\s+(\d+)/i)
    if (!pm) return null
    const pos = Math.max(0, Number(pm[1]))
    let line = 1
    let col = 1
    for (let i = 0; i < pos && i < text.length; i++) {
      if (text[i] === '\n') {
        line++
        col = 1
      } else col++
    }
    return { line, col }
  }

  /** 构造 HTTP 请求体（按 bodyType 分发；multipart / binary 输出结构化字段供执行器组装） */
  function buildHttpBodyAt(
    idx: number,
    extraRun: Record<string, string> | undefined,
    envIdx: number | undefined,
    hasHeader: (name: string) => boolean,
    putHeader: (name: string, value: string, override?: boolean) => void,
  ): Partial<ExecRequest> & { bodyType?: BodyType; bodyError?: string } {
    const x = items.value[idx] ?? item()
    const R = (s: string): string => resolveAt(s, idx, extraRun, envIdx)
    const type: BodyType = x.bodyType ?? 'json'
    if (type === 'none') return { bodyType: type }
    if (type === 'form-urlencoded') {
      const pairs: string[] = []
      for (const [k, v, kind, , off] of x.bodyFields ?? []) {
        if (off || !k || kind === 'file') continue
        pairs.push(encodeURIComponent(R(k)) + '=' + encodeURIComponent(R(v)))
      }
      if (!hasHeader('content-type'))
        putHeader('Content-Type', 'application/x-www-form-urlencoded')
      return { bodyType: type, body: pairs.join('&') }
    }
    if (type === 'multipart') {
      const missingNames: string[] = []
      const fields = (x.bodyFields ?? [])
        .filter(([k, , , , off]) => !off && k)
        .map(([k, v, , , , fid]) => {
          const name = R(k)
          if (v && v.startsWith('file:')) {
            const raw = v.slice(5)
            // 文件缓存按接口 ID + 行稳定 fieldId 隔离（原件 / 副本 / 同名字段互不串文件）
            const cacheName = fid || k
            const cached = getCachedFile(fileKey(x.id ?? 'item', cacheName))
            if (cached)
              return {
                name,
                kind: 'file' as const,
                fileName: cached.name,
                mime: cached.mime,
                fileBase64: cached.base64,
              }
            missingNames.push(k)
            return {
              name,
              kind: 'file' as const,
              fileName: raw.split(/[\\/]/).pop() || raw || k,
              missing: true,
            }
          }
          return { name, kind: 'text' as const, value: R(v) }
        })
      return {
        bodyType: type,
        bodyFields: fields,
        ...(missingNames.length
          ? {
              bodyError:
                '文件缺失，请重新选择文件：' + missingNames.join('、'),
            }
          : {}),
      }
    }
    if (type === 'binary') {
      const row = (x.bodyFields ?? []).find(([k, , , , off]) => !off && k) ?? x.bodyFields?.[0]
      const value = row?.[1] ?? ''
      if (value.startsWith('file:')) {
        const raw = value.slice(5)
        const cacheName = row?.[5] || row?.[0] || 'file'
        const cached = getCachedFile(fileKey(x.id ?? 'item', cacheName))
        if (cached)
          return {
            bodyType: type,
            binaryBase64: cached.base64,
            binaryFileName: cached.name,
            binaryMime: cached.mime,
          }
        return {
          bodyType: type,
          bodyError: '文件缺失，请重新选择文件：' + (row?.[0] || raw || 'file'),
        }
      }
      if (value) {
        return {
          bodyType: type,
          binaryFilePath: value,
          binaryFileName: value.split(/[\\/]/).pop(),
        }
      }
      return { bodyType: type }
    }
    if (type === 'graphql') {
      const varsRaw = R(x.graphqlVars ?? '{}').trim() || '{}'
      let variables: unknown = {}
      try {
        variables = JSON.parse(varsRaw) as unknown
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err)
        const loc = jsonErrorLocation(msg, varsRaw)
        return {
          bodyType: 'json',
          bodyError:
            'GraphQL 变量 JSON 格式错误' +
            (loc ? `（第 ${loc.line} 行第 ${loc.col} 列）` : '') +
            '：' +
            msg,
        }
      }
      if (variables === null || typeof variables !== 'object' || Array.isArray(variables)) {
        return {
          bodyType: 'json',
          bodyError: 'GraphQL 变量必须是 JSON 对象（例如 {}）',
        }
      }
      const payload = JSON.stringify({ query: R(x.graphqlQuery ?? ''), variables })
      return { bodyType: 'json', body: payload }
    }
    // json / text / xml
    const raw = R(x.body ?? '')
    if (!raw.trim()) return { bodyType: type }
    return { bodyType: type, body: raw }
  }

  /** 兼容旧调用：由当前接口构造执行请求 */
  function buildRequest(kind: ExecKind, opts?: { op?: 'card' | 'send' }): ExecRequest {
    return buildRequestAt(current.value, kind, undefined, undefined, opts)
  }

  /** 指定接口的编辑器字段取值（按目标接口取配置，避免 runner 串数据） */
  function editorValueAt(idx: number, key: string): string {
    const x = items.value[idx] ?? item()
    const c = cfgAt(idx)
    if (key === 'message')
      return (
        x.message ??
        (x.m === 'WS' ? JSON.stringify({ subscribe: c.channel }) : `${c.skill} · {{orderId}}`)
      )
    if (key.startsWith('args:')) {
      const [, t, tl] = key.split(':')
      const draft = x.argsDraft?.[`${t}_${tl}`]
      if (draft !== undefined) return draft
      return argsTemplate(Number(t), Number(tl))
    }
    return (x as unknown as Record<string, string>)[key] ?? ''
  }

  /** 指定接口的 MCP 参数附带工具名 */
  function withToolAt(idx: number, argsKeyStr: string): string {
    const raw = editorValueAt(idx, argsKeyStr)
    const name =
      (reqTab.value === 0 ? mcpDiscovered.value?.[tool.value] : undefined) ??
      tools[reqTab.value]?.[tool.value] ??
      ''
    try {
      const parsed = JSON.parse(raw) as unknown
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed))
        return JSON.stringify({ __tool: name, ...(parsed as Record<string, unknown>) })
    } catch {
      /* 非法 JSON 由引擎如实报错 */
    }
    return raw
  }

  /** 结构化断言规则求值（状态码 / 耗时 / 响应头 / JSONPath / 正文包含 / 正则） */
  function evaluateRules(
    rules: AssertRule[],
    r: ExecResult,
    ctx: { idx?: number; envIdx?: number; extraRun?: Record<string, string> } = {},
  ): AssertionDetail[] {
    const out: AssertionDetail[] = []
    const body = r.body ?? ''
    const assertIdx = ctx.idx ?? current.value
    const R = (s: string): string => resolveAt(s, assertIdx, ctx.extraRun, ctx.envIdx)
    const isMissing = (v: unknown): boolean => v === undefined || v === null || v === ''
    const findHeader = (name: string): string | undefined => {
      const key = name.toLowerCase()
      return r.headers.find(([k]) => k.toLowerCase() === key)?.[1]
    }
    let parsed: unknown
    let parsedOk = false
    const getJson = (): unknown => {
      if (!parsedOk) {
        parsedOk = true
        try {
          parsed = JSON.parse(body) as unknown
        } catch {
          parsed = null
        }
      }
      return parsed
    }
    for (const rule of rules) {
      if (!rule || rule.enabled === false) continue
      const expected = rule.expected ?? ''
      const label = `${rule.type}${rule.expr ? ' ' + rule.expr : ''} ${rule.op}${
        expected ? ' ' + expected : ''
      }`
      let actual: unknown
      let pass = false
      try {
        switch (rule.type) {
          case 'status':
            actual = r.status ?? 0
            pass = compare(actual, rule.op, expected)
            break
          case 'statusText':
            actual = r.statusText ?? ''
            pass = compare(actual, rule.op, expected)
            break
          case 'time':
            actual = r.timing.total
            pass = compare(actual, rule.op, expected)
            break
          case 'header': {
            actual = findHeader(rule.expr)
            if (rule.op === 'exists') pass = !isMissing(actual)
            else if (rule.op === 'notExists') pass = isMissing(actual)
            else pass = compare(actual ?? '', rule.op, expected)
            break
          }
          case 'jsonPath': {
            const val = getByJsonPath(getJson(), rule.expr)
            actual = val
            if (rule.op === 'exists') pass = !isMissing(val)
            else if (rule.op === 'notExists') pass = isMissing(val)
            else pass = compare(val, rule.op, expected)
            break
          }
          case 'bodyContains': {
            actual = body.slice(0, 200)
            const want = expected.includes('{{') ? R(expected) : expected
            if (rule.op === 'notContains') pass = !body.includes(want)
            else if (rule.op === 'notExists') pass = !body.includes(want)
            else pass = body.includes(want)
            break
          }
          case 'bodyRegex':
            try {
              pass = new RegExp(rule.expr).test(body)
            } catch {
              pass = false
            }
            actual = '正则匹配'
            break
        }
      } catch {
        pass = false
      }
      out.push({
        name: rule.note || label,
        pass,
        detail:
          rule.type === 'bodyContains' || rule.type === 'bodyRegex'
            ? `期望${rule.op} ${rule.expr || expected}`.trim()
            : `实际 ${typeof actual === 'object' ? JSON.stringify(actual) : String(actual ?? '')} · 期望 ${rule.op} ${expected}`,
        source: 'rule',
        // P1·05：命中规则 ID（stale 标记用）+ 分组（业务断言统计口径；旧数据按形态推断）
        ruleId: rule.id,
        group: inferRuleGroup(rule),
      })
    }
    return out
  }

  /* —— P1·05：断言试算（不发送请求 / 不写历史 / 不修改 liveRow） —— */

  /**
   * 断言试算：用最近一次 live 响应（或传入响应对象）对当前启用规则逐条求值，
   * 返回与真实断言同构的结果数组 + dryRun 标记。纯计算：不发送请求、不写历史、不修改 liveRow。
   */
  const dryRunAssertions = (
    itemId = current.value,
    response?: DryRunResponseInput,
  ): DryRunAssertionOutcome => {
    const idx = items.value[itemId] ? itemId : current.value
    const x = items.value[idx] ?? item()
    const src = response ?? live.value[idx] ?? null
    if (!src) {
      return {
        dryRun: true,
        itemId: idx,
        results: [],
        pass: 0,
        total: 0,
        allPass: false,
        warning: '暂无可用响应：请先发送一次，或传入响应对象再试算',
      }
    }
    const bodyText = (src as DryRunResponseInput).body ?? src.bodyText ?? ''
    const fake: ExecResult = {
      ok: src.ok ?? true,
      status: src.status,
      statusText: src.statusText ?? '',
      headers: src.headers ?? [],
      body: bodyText,
      bodySize: bodyText.length,
      timing:
        src.timing ?? {
          total: src.elapsed ?? 0,
          dns: null,
          tcp: null,
          tls: null,
          wait: null,
          download: null,
        },
      events: [],
    }
    // 集合级 + 请求级启用规则（evaluateRules 内部跳过 enabled=false，已停用的基础检查自动跳过）
    const rules = [...(collection.assertRules ?? []), ...((x.assertRules ?? []) as AssertRule[])]
    const results = evaluateRules(rules, fake, {
      idx,
      envIdx: project.envIndex ?? 0,
      extraRun: runVars,
    })
    const pass = results.filter((r) => r.pass).length
    return {
      dryRun: true,
      itemId: idx,
      results,
      pass,
      total: results.length,
      allPass: results.length > 0 && pass === results.length,
    }
  }

  function compare(actual: unknown, op: string, expected: string): boolean {
    switch (op) {
      case 'eq':
        return String(actual ?? '') === String(expected) || Number(actual) === Number(expected)
      case 'neq':
        return !(String(actual ?? '') === String(expected) || Number(actual) === Number(expected))
      case 'lt':
        return Number(actual) < Number(expected)
      case 'gt':
        return Number(actual) > Number(expected)
      case 'contains':
        return String(actual ?? '').includes(String(expected))
      case 'notContains':
        return !String(actual ?? '').includes(String(expected))
      case 'matches':
        try {
          return new RegExp(String(expected)).test(String(actual ?? ''))
        } catch {
          return false
        }
      case 'exists':
        return actual !== undefined && actual !== null && actual !== ''
      case 'notExists':
        return actual === undefined || actual === null || actual === ''
      default:
        return false
    }
  }

  /** 单次请求执行结果（含脚本断言 / 变量提取 / 错误） */
  interface RequestOutcome {
    result: ExecResult
    request: ExecRequest
    maskedUrl?: string
    assertions: AssertionDetail[]
    scriptError?: string
    logs: string[]
    /** 前置脚本失败（未发送） */
    preFailed?: boolean
    /** 前置失败或请求体校验失败，执行器未被调用 */
    notSent?: boolean
  }

  // Retain the original masking rules only as long as an in-memory replay is possible.
  type Privacy = ReturnType<typeof requestPrivacy>
  const replayPrivacy = new WeakMap<RequestExecContext, Privacy>()

  function protectOutcome(outcome: RequestOutcome, privacy: Privacy): RequestOutcome {
    const { result } = outcome
    const { text, urlOf } = privacy
    // Keep the live response body and headers intact for assertions, extraction and downloads.
    return {
      ...outcome,
      maskedUrl: privacy.url,
      result: {
        ...result,
        statusText: result.statusText && text(result.statusText),
        error: result.error && { ...result.error, message: text(result.error.message) },
        finalUrl: result.finalUrl && urlOf(result.finalUrl),
        redirects: result.redirects?.map(hop => ({
          method: hop.method, status: hop.status, removedHeaders: hop.removedHeaders,
          url: urlOf(hop.url), location: hop.location && urlOf(hop.location),
        })),
      },
      assertions: outcome.assertions.map(a => ({ ...a, name: text(a.name), detail: a.detail && text(a.detail) })),
      logs: outcome.logs.map(text),
      scriptError: outcome.scriptError && text(outcome.scriptError),
    }
  }

  /**
   * 执行指定接口（发送按钮 / 集合运行器 / 场景编排共用）：
   * 1) 运行前置脚本（集合 pre + 请求 pre；setRun 写入运行变量，setEnv 写环境变量）
   *   前置脚本语法 / 运行错误时立即停止，不调用执行器，不执行后置脚本
   * 2) 解析变量构造请求（认证 / 集合·目录头 / 结构化请求体；请求体校验失败同样不发送）
   * 3) 按执行端调用引擎（浏览器直连 / 开发代理 / 模拟 / 桌面原生）
   * 4) 运行后置脚本 + 断言脚本 + 结构化断言规则，写出提取变量
   * 环境在调用时固定（envIdx），运行中切换顶部环境只影响下一轮
   */
  async function executeItemAt(
    idx: number,
    opts: {
      mode?: ExecMode
      kind?: ExecKind
      /** 固定执行环境下标（缺省取调用时的当前环境） */
      envIdx?: number
      /** A2A 子操作（显式 op='card' 时拉取 Agent Card）/ Dubbo op='list' 发 ls */
      op?: 'card' | 'send' | 'list'
      dynamics?: Dynamics
      prepared?: (request: ExecRequest, privacy: Privacy) => void
      /** 共享运行变量表（集合运行器跨步骤传递；缺省使用 store runVars） */
      sharedRun?: Record<string, string>
      flowInputs?: import('@/utils/flow').Input[]
      /** 集合执行在脚本、映射和变量解析后核对实际目标，失败时不得进入执行器。 */
      checkPlan?: (request: ExecRequest) => string | undefined
      onFrame?: (e: ExecEvent) => void
      signal?: AbortSignal
      skipScripts?: boolean
      skipPost?: boolean
    } = {},
  ): Promise<RequestOutcome> {
    const x = items.value[idx] ?? item()
    const kind = opts.kind ?? kindOf(x.m)
    const mode = opts.mode ?? execMode.value
    const envIdx = opts.envIdx ?? project.envIndex ?? 0
    const version = opts.prepared ? apiVersionOf(x) : undefined
    const dynamic = opts.dynamics ?? requestDynamics()
    const sharedRun = scopeFor(opts.sharedRun ?? runVars, dynamic)
    const assertions: AssertionDetail[] = []
    const logs: string[] = []
    let scriptError: string | undefined
    const secrets = [...secretValuesAt(idx, sharedRun, envIdx),...(opts.flowInputs??[]).map(i=>String(i.value))]
    const notSentResult = (message: string): ExecResult => ({
      ok: false,
      headers: [],
      bodySize: 0,
      timing: { total: 0, dns: null, tcp: null, tls: null, wait: null, download: null },
      events: [],
      error: { phase: 'protocol', message },
    })
    // D03：执行前先校验「模式 × 协议」支持表；不支持直接失败，绝不进入真实网络或模拟伪造
    const modeSupport = execModeSupport(kind, mode)
    if (!modeSupport.supported) {
      const req = buildRequestAt(
        idx,
        kind,
        sharedRun,
        envIdx,
        opts.op ? { op: opts.op } : undefined,
      )
      return {
        result: notSentResult(modeSupport.reason ?? '当前执行位置不支持该协议'),
        request: req,
        assertions,
        logs,
        notSent: true,
      }
    }
    if (!opts.skipScripts) {
      const failPre = (label: string, errText: string): RequestOutcome => {
        const err = maskText(errText, secrets)
        scriptError = `${label}：` + err
        const req = buildRequestAt(
          idx,
          kind,
          sharedRun,
          envIdx,
          opts.op ? { op: opts.op } : undefined,
        )
        return {
          result: notSentResult('前置失败，未发送：' + err),
          request: req,
          assertions,
          scriptError,
          logs,
          preFailed: true,
          notSent: true,
        }
      }
      const runPreScript = (source: string, label: string): RequestOutcome | null => {
        const pre = runScript(source, {
          phase: 'pre',
          vars: flatVarsAt(idx, sharedRun, envIdx),
          setRun: (k, v) => {
            sharedRun[k] = String(v ?? '')
          },
          setEnv: (k, v) => project.setEnvVar(k, String(v ?? ''), envIdx),
          dynamic,
        })
        for (const a of pre.assertions)
          assertions.push({
            ...a,
            name: maskText(a.name, secrets),
            detail: a.detail ? maskText(a.detail, secrets) : a.detail,
            source: 'pre',
          })
        for (const l of pre.logs) logs.push('[pre] ' + maskText(l, secrets))
        if (!pre.ok && pre.error) return failPre(label, pre.error)
        return null
      }
      // 前置操作块（集合 → 目录远到近）：脚本 / 等待 / 设置变量，按顺序执行
      for (const { block, source } of effectiveActionsAt(idx, 'pre')) {
        if (block.enabled === false) continue
        if (block.type === 'wait') {
          const ms = Math.max(0, Math.min(60_000, Number(block.ms) || 0))
          if (ms) await new Promise((resolve) => setTimeout(resolve, ms))
          if (opts.signal?.aborted || items.value[idx] !== x || (version && apiVersionOf(x) !== version)) {
            const result = notSentResult('已取消')
            result.error = { phase: 'abort', message: '已取消' }
            return { result, request: { method: x.m, url: '', headers: [] }, assertions, logs, notSent: true }
          }
          logs.push(`[pre] 等待 ${ms}ms（${source}）`)
        } else if (block.type === 'setVar') {
          const key = resolveAt(block.key ?? '', idx, sharedRun, envIdx).trim()
          if (!key) continue
          const val = resolveAt(block.value ?? '', idx, sharedRun, envIdx)
          if (block.target === 'env') project.setEnvVar(key, val, envIdx)
          else {
            sharedRun[key] = val
          }
          logs.push(`[pre] 设置变量 ${key}（${source}）`)
        } else if (block.type === 'script' && block.script?.trim()) {
          const failed = runPreScript(block.script, '前置脚本')
          if (failed) return failed
        }
      }
      // 请求级前置脚本（兼容旧版）
      if (x.pre && x.pre.trim()) {
        const failed = runPreScript(x.pre, '前置脚本')
        if (failed) return failed
      }
    }
    let req:ExecRequest
    try {
      const inputs=opts.flowInputs??[]
      if(inputs.length&&kind!=='http')throw Error('HTTP only')
      const mappedPath=inputs.length?bindPath(x.url,inputs):undefined
      req=buildRequestAt(idx,kind,sharedRun,envIdx,{op:opts.op,mappedPath})
      if(inputs.length)req=bindRequest(req,inputs)
    } catch {
      return {request:{method:x.m,url:'',headers:[]},result:notSentResult('参数映射失败，请检查路径占位符、请求头与 JSON 请求体'),assertions,logs,preFailed:true,notSent:true}
    }
    if (req.bodyError) {
      const msg = maskText(req.bodyError, secrets)
      scriptError = (scriptError ? scriptError + '；' : '') + '请求体校验失败：' + msg
      return {
        result: notSentResult('请求体校验失败，未发送：' + msg),
        request: req,
        assertions,
        scriptError,
        logs,
        notSent: true,
      }
    }
    let result: ExecResult
    // A confirmed batch step authorizes one transfer to the reviewed origin.
    if (opts.checkPlan && (kind === 'http' || kind === 'sse')) req.followRedirects = false
    const blocked = opts.checkPlan?.(req)
    if (blocked) {
      return { request: req, result: notSentResult(blocked), assertions, logs, notSent: true, preFailed: true }
    }
    const { apiKeyName } = effectiveAuthAt(idx, sharedRun, envIdx).cfg
    secrets.push(...secretValuesAt(idx, sharedRun, envIdx))
    opts.prepared?.(req, requestPrivacy(req, secrets, apiKeyName))
    const custom = mode === 'sim' && kind === 'http' ? readChecks(checksKey(x)).mock : undefined
    const runExecute = async (): Promise<ExecResult> => {
      if (custom) return mockResult(custom)
      if (mode === 'sim') configureSimulator({ sample: () => sample(idx), events: () => allEvents(idx) }, req)
      try {
        return await execute(mode, kind, req, { onFrame: opts.onFrame, signal: opts.signal })
      } catch (err) {
        return {
          ok: false,
          headers: [],
          bodySize: 0,
          timing: { total: 0, dns: null, tcp: null, tls: null, wait: null, download: null },
          events: [],
          error: { phase: 'network', message: err instanceof Error ? err.message : String(err) },
        }
      }
    }
    const interrupted = () => opts.signal?.aborted || items.value[idx] !== x
    const finish = () => protectOutcome(
      { result, request: req, assertions, scriptError, logs },
      requestPrivacy(req, secrets, apiKeyName, result),
    )
    result = await runExecute()
    if (interrupted()) return finish()
    // Digest Auth：首次 401 收到质询后计算 Authorization 并重试一次
    if (!opts.checkPlan && result.status === 401 && (kind === 'http' || kind === 'sse')) {
      const effAuth = effectiveAuthAt(idx, sharedRun, envIdx)
      const www = result.headers.find(([k]) => k.toLowerCase() === 'www-authenticate')?.[1] ?? ''
      if (effAuth.type === 'Digest Auth' && /^digest\s/i.test(www)) {
        const ch = parseDigestChallenge(www)
        if (ch.realm && ch.nonce) {
          let uri = req.url
          try {
            const u = new URL(req.url)
            uri = u.pathname + u.search
          } catch {
            /* 非法 URL 用原值 */
          }
          const authHeader = buildDigestAuth({
            username: effAuth.cfg.username ?? '',
            password: effAuth.cfg.password ?? '',
            method: req.method,
            uri,
            realm: ch.realm,
            nonce: ch.nonce,
            opaque: ch.opaque,
            qop: ch.qop?.split(',')[0]?.trim() || undefined,
            algorithm: ch.algorithm ?? 'MD5',
          })
          req = {
            ...req,
            headers: [
              ...req.headers.filter(([k]) => k.toLowerCase() !== 'authorization'),
              ['Authorization', authHeader],
            ],
          }
          logs.push('[auth] 已按 Digest 质询补发 Authorization')
          result = await runExecute()
        }
      }
    }
    if (interrupted() || (opts.prepared && kind === 'http' && !result.status)) return finish()
    if (!opts.skipScripts && !opts.skipPost && kind !== 'ws') {
      const bodyText =
        result.body ??
        (result.events.length
          ? result.events
              .filter((e) => e.kind === 'message' || e.kind === 'data')
              .map((e) => (typeof e.data === 'string' ? e.data : JSON.stringify(e.data ?? '')))
              .join('\n')
          : '')
      const headerObj: Record<string, string> = {}
      for (const [k, v] of result.headers) headerObj[k.toLowerCase()] = v
      let jsonCache: unknown
      let jsonReady = false
      const getJson = (): unknown => {
        if (!jsonReady) {
          jsonReady = true
          try {
            jsonCache = JSON.parse(bodyText) as unknown
          } catch {
            jsonCache = null
          }
        }
        return jsonCache
      }
      const runPostScript = (source: string, label: string): void => {
        const post = runScript(source, {
          phase: 'post',
          vars: flatVarsAt(idx, sharedRun, envIdx),
          status: () => result.status ?? 0,
          statusText: () => result.statusText ?? '',
          header: (name) => headerObj[String(name).toLowerCase()],
          headers: () => headerObj,
          body: () => bodyText,
          json: getJson,
          duration: () => result.timing.total,
          size: () => result.bodySize ?? bodyText.length,
          setRun: (k, v) => {
            sharedRun[k] = String(v ?? '')
          },
          setEnv: (k, v) => project.setEnvVar(k, String(v ?? ''), envIdx),
          dynamic,
        })
        for (const a of post.assertions)
          assertions.push({
            ...a,
            name: maskText(a.name, secrets),
            detail: a.detail ? maskText(a.detail, secrets) : a.detail,
            source: 'script',
          })
        for (const l of post.logs) logs.push('[post] ' + maskText(l, secrets))
        if (!post.ok && post.error) {
          const err = maskText(post.error, secrets)
          scriptError = (scriptError ? scriptError + '；' : '') + label + '：' + err
        }
      }
      const writeExtracted = (key: string, value: string, target: 'run' | 'env' | undefined): void => {
        if (target === 'env') project.setEnvVar(key, value, envIdx)
        else {
          sharedRun[key] = value
        }
      }
      // 后置操作块（集合 → 目录远到近）：断言 / 提取变量 / 脚本 / 等待，按顺序执行
      for (const { block, source } of effectiveActionsAt(idx, 'post')) {
        if (block.enabled === false) continue
        if (block.type === 'wait') {
          const ms = Math.max(0, Math.min(60_000, Number(block.ms) || 0))
          if (ms) await new Promise((resolve) => setTimeout(resolve, ms))
          if (interrupted()) return finish()
          logs.push(`[post] 等待 ${ms}ms（${source}）`)
        } else if (block.type === 'assert') {
          if (block.rule) {
            const out = evaluateRules([{ ...block.rule, enabled: block.rule.enabled !== false }], result, {
              idx,
              envIdx,
              extraRun: sharedRun,
            })
            assertions.push(
              ...out.map((a) => ({
                ...a,
                name: `${block.name || a.name}`,
                detail: `${a.detail ?? ''}${source !== '集合' ? ` · 来源 ${source}` : ''}`,
                source: 'rule' as const,
              })),
            )
          }
        } else if (block.type === 'extract') {
          const expr = resolveAt(block.extractExpr ?? '', idx, sharedRun, envIdx).trim()
          let val: unknown
          const src = block.extractSource ?? 'json'
          try {
            if (src === 'header') {
              val = expr ? headerObj[expr.toLowerCase()] : undefined
            } else if (src === 'status') {
              val = result.status ?? 0
            } else if (src === 'body') {
              if (block.extractMode === 'regex' && expr) {
                const m = new RegExp(expr).exec(bodyText)
                val = m ? (m[1] ?? m[0]) : undefined
              } else val = bodyText
            } else if (block.extractMode === 'whole') {
              val = getJson()
            } else if (block.extractMode === 'regex') {
              const m = expr ? new RegExp(expr).exec(bodyText) : null
              val = m ? (m[1] ?? m[0]) : undefined
            } else {
              val = getByJsonPath(getJson(), expr)
            }
          } catch {
            val = undefined
          }
          if (block.unpack && Array.isArray(val)) val = val[0]
          const key = resolveAt(block.key ?? '', idx, sharedRun, envIdx).trim()
          if (!key) continue
          if (val === undefined) {
            logs.push(`[post] 提取变量 ${key} 未命中（${source}）`)
            continue
          }
          const str =
            typeof val === 'string' ? val : val === null ? 'null' : JSON.stringify(val)
          writeExtracted(key, str, block.target)
          logs.push(`[post] 提取变量 ${key} = ${maskText(str, secrets)}（${source}）`)
        } else if (block.type === 'script' && block.script?.trim()) {
          runPostScript(block.script, '后置脚本')
        }
      }
      // 请求级后置 / 断言脚本（兼容旧版，保持原有顺序）
      const postSource = [x.post, x.assert].filter((s) => s && s.trim()).join('\n')
      if (postSource.trim()) runPostScript(postSource, '后置脚本')
      // 结构化断言规则（集合级 + 请求级）
      const rules = [...(collection.assertRules ?? []), ...(x.assertRules ?? [])]
      assertions.push(...evaluateRules(rules, result, { idx, envIdx, extraRun: sharedRun }))
    }
    return finish()
  }

  /** 导出可执行函数供运行器 / 集合调试面板复用 */
  async function runOnce(
    idx: number,
    opts: Parameters<typeof executeItemAt>[1] = {},
  ): Promise<RequestOutcome> {
    return executeItemAt(idx, opts)
  }

  /** W07：按冻结的原始请求上下文重放（原模式 / 原环境变量已解析结果 / 原接口版本），不读当前响应式设置 */
  async function executeFrozenRequest(
    frozen: { context: RequestExecContext; request: ExecRequest },
    opts: {
      onFrame?: (e: ExecEvent) => void
      signal?: AbortSignal
    } = {},
  ): Promise<RequestOutcome> {
    const support = execModeSupport(frozen.context.kind, frozen.context.mode)
    const req = JSON.parse(JSON.stringify(frozen.request)) as ExecRequest
    if (!support.supported) {
      return {
        result: {
          ok: false,
          headers: [],
          bodySize: 0,
          timing: { total: 0, dns: null, tcp: null, tls: null, wait: null, download: null },
          events: [],
          error: { phase: 'protocol', message: support.reason ?? '当前执行位置不支持该协议' },
        },
        request: req,
        assertions: [],
        logs: [],
        notSent: true,
      }
    }
    try {
      if (frozen.context.mode === 'sim') {
        const idx = current.value
        configureSimulator({ sample: () => sample(idx), events: () => allEvents(idx) }, req)
      }
      const result = await execute(frozen.context.mode, frozen.context.kind, req, {
        onFrame: opts.onFrame,
        signal: opts.signal,
      })
      const privacy = replayPrivacy.get(frozen.context) ?? requestPrivacy(req)
      return protectOutcome({ result, request: req, assertions: [], logs: [] }, privacy)
    } catch (err) {
      return {
        result: {
          ok: false,
          headers: [],
          bodySize: 0,
          timing: { total: 0, dns: null, tcp: null, tls: null, wait: null, download: null },
          events: [],
          error: { phase: 'network', message: err instanceof Error ? err.message : String(err) },
        },
        request: req,
        assertions: [],
        logs: [],
      }
    }
  }

  /** 时间线单行文本（方向/事件名 · 单行化数据，超长截断） */
  function frameLine(e: ExecEvent): string {
    const data =
      typeof e.data === 'string' ? e.data : e.data === undefined ? '' : JSON.stringify(e.data)
    const label =
      e.name === 'send'
        ? '已发送 · '
        : e.name === 'recv'
          ? '收到 · '
          : e.name && e.name !== 'message' && e.name !== 'frame'
            ? e.name + ' · '
            : ''
    const text = (label + data).replaceAll('\n', ' ⏎ ')
    return text.length > 240 ? text.slice(0, 240) + '…' : text
  }

  /** 帧写入响应行（结构化帧 + 旧事件行双写；环形上限 MAX_STREAM_FRAMES） */
  function pushStreamFrame(row: LiveResponse, e: ExecEvent): void {
    const now = Date.now()
    const isSseFrame = e.sse === true || row.sse === true
    const data =
      typeof e.data === 'string' ? e.data : e.data === undefined ? '' : JSON.stringify(e.data)
    const eventName = e.name && e.name !== 'frame' ? e.name : isSseFrame ? 'message' : ''
    const raw = typeof e.raw === 'string' && e.raw ? e.raw : data
    const seq = (row.frameSeq ?? 0) + 1
    row.frameSeq = seq
    const prev = row.frameLastAt ?? 0
    const time = nowStamp()
    row.frames.push({
      seq,
      time,
      t: now,
      deltaMs: prev > 0 ? now - prev : undefined,
      event: eventName || 'message',
      id: e.id ?? '',
      retryMs: e.retryMs,
      data,
      raw,
    })
    row.frameLastAt = now
    row.events.push(frameLine(e))
    row.eventTimes.push(time)
    if (row.frames.length > MAX_STREAM_FRAMES) {
      const drop = row.frames.length - MAX_STREAM_FRAMES
      row.frames.splice(0, drop)
      row.events.splice(0, Math.max(0, row.events.length - MAX_STREAM_FRAMES))
      row.eventTimes.splice(0, Math.max(0, row.eventTimes.length - MAX_STREAM_FRAMES))
    }
    if (isSseFrame) row.sizeBytes += raw.length
    frames.value = row.frames.length
  }

  /** 流式帧 → 响应行：status/headers 帧写元信息，message 帧进结构化帧列表 */
  function frameSink(row: LiveResponse, e: ExecEvent): void {
    if (e.kind === 'status') {
      const code = typeof e.data === 'number' ? e.data : 0
      if (code > 0) {
        row.status = code
        row.statusText = e.name ?? ''
        if (!row.at) row.at = nowStamp()
      }
      return
    }
    if (e.kind === 'headers' && Array.isArray(e.data)) {
      const headerRows = e.data as [string, string][]
      row.headers = headerRows
      // HTTP 接口收到 text/event-stream：实时切换为 SSE 事件流渲染
      const ct =
        headerRows.find(([k]) => k.toLowerCase() === 'content-type')?.[1]?.toLowerCase() ?? ''
      if (ct.includes('text/event-stream')) row.sse = true
      return
    }
    if (e.kind === 'close') {
      // WS 连接关闭（含服务端主动关闭）：写时间线并复位会话句柄，下次发送重新建连
      if (socket && wsRow === row) {
        pushStreamFrame(row, {
          t: Date.now(),
          kind: 'message',
          name: 'close',
          data: typeof e.data === 'string' ? e.data : '连接关闭',
          raw: typeof e.data === 'string' ? e.data : '连接关闭',
        })
        socket = undefined
        wsRow = undefined
        wsIdx = -1
        wsOpen.value = false
      }
      return
    }
    if (e.kind === 'message' || e.kind === 'data') {
      if (e.sse) row.sse = true
      pushStreamFrame(row, e)
    }
  }

  /** HTTP 响应正文看起来是 SSE 报文（服务端未给 text/event-stream 时的兼容解析） */
  function looksLikeSseBody(text: string): boolean {
    return /^(?:event|data|id|retry):/m.test(text) && /\r?\n\r?\n/.test(text)
  }

  /** 把完整 SSE 文本解析为结构化帧（用于非流式 HTTP / 示例回放等延迟场景） */
  function hydrateSseFrames(row: LiveResponse, text: string): void {
    if (row.frames.length) return
    const prevSize = row.sizeBytes
    row.sse = true
    const parser = new SseFrameParser((f) => pushStreamFrame(row, sseFrameEvent(f)))
    parser.feed(text)
    parser.end()
    row.sizeBytes = prevSize
  }

  /** 流式协议种类（响应行按事件流渲染） */
  function isStreamKind(kind: ExecKind | undefined): boolean {
    return (
      kind === 'a2a' ||
      kind === 'ws' ||
      kind === 'sse' ||
      kind === 'sio' ||
      kind === 'tcp' ||
      kind === 'webhook'
    )
  }

  /** 执行结果 → 响应行终态（帧已推进的部分不覆盖；W07 只使用冻结上下文，不读当前响应式设置） */
  function applyResult(row: LiveResponse, r: ExecResult, ctx?: RequestExecContext): void {
    row.ok = r.ok
    if (r.status && r.status > 0) {
      row.status = r.status
      if (r.statusText) row.statusText = r.statusText
    }
    if (r.headers.length) row.headers = r.headers
    if (r.body !== undefined) row.bodyText = r.body
    if (r.bodyBase64) row.bodyBase64 = r.bodyBase64
    if (r.stream === 'sse') row.sse = true
    row.truncated = !!r.bodyTruncated
    row.sizeBytes = r.bodySize ?? 0
    row.elapsed = r.timing.total
    row.timing = r.timing
    if (r.error) {
      row.error = r.error.message
      row.errorPhase = r.error.phase
    }
    if (r.redirects?.length) row.redirects = r.redirects
    if (r.finalUrl) row.finalUrl = r.finalUrl
    if (ctx) {
      row.requestId = ctx.requestId
      row.execMode = ctx.mode
      row.executor = ctx.executor
      row.envId = ctx.envId
      row.envName = ctx.envName
      row.kind = ctx.kind
      row.sim = ctx.mode === 'sim'
    }
    if (!row.at) row.at = nowStamp()
    // 迟到响应只更新自己的快照行，不覆盖当前接口的计时显示
    // 兼容：HTTP 响应未声明 text/event-stream 但正文是 SSE 报文时补做结构化解析
    const streaming = ctx ? isStreamKind(ctx.kind) : stream.value
    if (!streaming && !row.sse && r.ok && typeof r.body === 'string' && looksLikeSseBody(r.body)) {
      hydrateSseFrames(row, r.body)
    }
  }

  /** 静默清理（离开接口域）：取消执行、关闭 WS 会话并复位 loading，不弹提示 */
  function stopSendSilent(): void {
    for (const id of pending.keys()) finishPending(id, true)
    if (socket) {
      socket.close()
      socket = undefined
    }
    wsRow = undefined
    wsIdx = -1
    wsOpen.value = false
    loadingIdx.value = null
  }

  /** 断开 WS 连接（A10：连接成功后的显式断开操作） */
  const disconnectWs = (): void => {
    if (!socket) return
    socket.close()
    socket = undefined
    wsRow = undefined
    wsIdx = -1
    wsOpen.value = false
    ui.toast('已断开连接')
  }

  /** 停止发送（loading 中再点发送 / 手动停止）：取消 HTTP/SSE/MCP/A2A、关闭 WS */
  const stopSend = (): void => {
    const id = liveRow.value?.requestId
    if (id && pending.has(id)) finishPending(id, true)
    else stopSendSilent()
    ui.toast('已停止请求')
  }

  /** 执行结果 + 脚本断言写入响应行（W07：使用冻结上下文） */
  function applyOutcome(row: LiveResponse, outcome: RequestOutcome, ctx?: RequestExecContext): void {
    applyResult(row, outcome.result, ctx)
    row.assertions = outcome.assertions
    row.scriptError = outcome.scriptError
    row.logs = outcome.logs
    row.notSent = outcome.notSent === true
    row.fromExample = false
    // P1·05：重新执行完成 → 清空 stale 标记（结果已基于最新规则生成）
    staleByResponse.delete(row)
  }

  /** 生成历史快照（地址脱敏；不保存请求正文与密钥原值；W07 全部取自冻结上下文） */
  function historySnap(ctx: RequestExecContext, outcome: RequestOutcome): HistorySnapshot {
    const r = outcome.result
    const now = new Date()
    const pad = (n: number): string => String(n).padStart(2, '0')
    return {
      apiId: ctx.apiId,
      name: ctx.apiName,
      method: ctx.apiMethod,
      url: ctx.maskedUrl,
      maskedUrl: ctx.maskedUrl,
      envName: ctx.envName,
      envId: ctx.envId,
      status: r.status ?? 0,
      ok: r.ok,
      mode: ctx.mode,
      execMode: ctx.mode,
      executor: ctx.executor,
      kind: ctx.kind,
      requestId: ctx.requestId,
      apiVersion: ctx.apiVersion,
      iteration: ctx.iteration,
      dataRowId: ctx.dataRowId,
      dataDigest: ctx.dataDigest,
      capturedAt: ctx.capturedAt,
      startedAt: ctx.startedAt,
      finalUrl: r.finalUrl,
      redirects: r.redirects?.length ? JSON.parse(JSON.stringify(r.redirects)) : undefined,
      phase: r.error?.phase,
      at: now.toISOString(),
      date: `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())}`,
      preFailed: outcome.preFailed === true || undefined,
    }
  }

  /**
   * 断言元数据（P0·02：历史第 6 位；统一成功口径见 assertStatsOf）。
   * failDetail 只放失败规则的表达式+期望+实际文本（单条 240 字符、最多 10 条），不存完整响应正文。
   */
  function assertMetaFromOutcome(outcome: RequestOutcome, mode: ExecMode): HistoryMeta {
    const r = outcome.result
    const stats = assertStatsOf({
      ok: r.ok,
      status: r.status,
      error: r.error?.message,
      errorPhase: r.error?.phase,
      notSent: outcome.notSent === true || outcome.preFailed === true,
      sim: mode === 'sim',
      assertions: outcome.assertions,
    })
    return {
      statusCode: r.status,
      kind: stats.kind,
      assertPass: stats.pass,
      assertTotal: stats.total,
      ...(stats.failed.length
        ? {
            failDetail: stats.failed
              .slice(0, 10)
              .map((s) => (s.length > 240 ? s.slice(0, 240) + '…' : s)),
          }
        : {}),
    }
  }

  /**
   * 发送：按当前执行端与协议走真实引擎（@/exec）。
   * - 请求中再次点发送 = 取消（AbortController / WS 关闭）
   * - 当前接口的 WS 已建连时再次发送 = 发送编辑区新消息（A10：连接归属所属标签；
   *   其他标签不受已有连接影响，可正常发送，发送前不再要求先停止）
   * - 本地 Agent = 桌面壳原生网络栈（网页端显式提示，不静默降级）
   */
  /** 点击发送时冻结执行上下文（之后切换模式 / 环境 / 标签都不影响本次执行与归档） */
  function captureContext(
    idx: number,
    kind: ExecKind,
    mode: ExecMode,
    envIdx: number,
  ): RequestExecContext {
    const x = items.value[idx] ?? item()
    const env = project.envs?.[envIdx]
    return createExecContext({
      requestId: newRequestId(),
      apiId: x.id,
      apiName: x.name,
      apiMethod: x.m,
      apiIndex: idx,
      envIdx,
      envId: env?.id,
      envName: env?.name ?? '',
      mode,
      executor: resolveExecutor(mode, kind),
      kind,
      maskedUrl: maskedUrlAt(idx, runVars, envIdx),
      apiVersion: apiVersionOf(x),
      startedAt: new Date().toISOString(),
    })
  }

  /** 迟到响应归档到原接口（按冻结 apiId 解析；原接口已删除则 -1，不误写到别的下标） */
  function resolveHistoryIdx(ctx: RequestExecContext): number {
    if (ctx.apiId) return items.value.findIndex((a) => a.id === ctx.apiId)
    return items.value[ctx.apiIndex] ? ctx.apiIndex : -1
  }

  interface StartSendOpts {
    idx?: number
    mode?: ExecMode
    envIdx?: number
    kind?: ExecKind
    /** W07 按原上下文重试：复用当时冻结的请求与模式 / 环境 */
    dynamics?: Dynamics
    frozen?: { context: RequestExecContext; request: ExecRequest; dynamic: Dynamics }
  }

  /** 统一发送入口（当前设置发送 / 按原上下文重试共用）：先冻结上下文，再异步执行并归档 */
  function startSend(ov: StartSendOpts = {}): void {
    const idx = ov.idx ?? current.value
    const x = items.value[idx] ?? item()
    const kind = ov.kind ?? ov.frozen?.context.kind ?? kindOf(x.m)
    const mode = ov.mode ?? ov.frozen?.context.mode ?? execMode.value
    const envIdx = ov.envIdx ?? ov.frozen?.context.envIdx ?? project.envIndex ?? 0
    if (!x.url.trim()) {
      ui.toast('请先输入请求地址')
      return
    }
    if (!ov.frozen && cfgAt(idx).transport === 'stdio') {
      ui.toast('stdio 传输需要本地 Agent（桌面客户端）或进程宿主，当前版本仅支持 Streamable HTTP')
      return
    }
    // D03：执行前重申支持表，防止 UI 绕过（模拟模式绝不进入真实网络）
    const support = execModeSupport(kind, mode)
    if (!support.supported) {
      ui.toast(support.reason ?? '当前执行位置不支持该协议')
      return
    }
    // W07：冻结不可变执行上下文（原接口 / 原环境 / 原模式 / 原执行器）
    const startedNow = new Date().toISOString()
    const preview = previewAt(idx)
    const dynamic = ov.frozen?.dynamic ?? ov.dynamics ?? (usedPreviews.has(preview) ? requestDynamics() : preview)
    previews.set(x, dynamic)
    usedPreviews.add(dynamic)
    let ctx: RequestExecContext = ov.frozen
      ? createExecContext({
          ...ov.frozen.context,
          requestId: newRequestId(),
          apiIndex: idx,
          capturedAt: startedNow,
          startedAt: startedNow,
        })
      : captureContext(idx, kind, mode, envIdx)
    // 只冻结实际执行的请求。前置脚本结束前不保留可重试的占位请求。
    function prepared(request: ExecRequest, privacy: Privacy) {
      ctx = createExecContext({ ...ctx, maskedUrl: privacy.url })
      replayPrivacy.set(ctx, privacy)
      frozenRequests.set(ctx.requestId, {
        context: ctx, request: JSON.parse(JSON.stringify(request)) as ExecRequest, itemIndex: idx, dynamic,
      })
      while (frozenRequests.size > MAX_HISTORY) {
        const oldest = frozenRequests.keys().next().value
        if (typeof oldest === 'string') frozenRequests.delete(oldest)
        else break
      }
    }
    if (ov.frozen) prepared(ov.frozen.request, replayPrivacy.get(ov.frozen.context) ?? requestPrivacy(ov.frozen.request))
    const epoch = requestEpoch
    frames.value = 0
    resTab.value = 0
    // reactive 包装：执行器回调 / applyResult 持有 row 引用做增量写，必须走代理才能触发视图更新
    const row = reactive(newLiveRow())
    row.requestId = ctx.requestId
    row.execMode = ctx.mode
    row.executor = ctx.executor
    row.envId = ctx.envId
    row.envName = ctx.envName
    row.kind = kind
    row.sim = ctx.mode === 'sim'
    row.sse = kind === 'sse'
    rememberLive(idx, row)
    const abort = new AbortController()
    const start = performance.now()
    const timer = window.setInterval(() => { row.elapsed = Math.round(performance.now() - start) }, 100)
    pending.set(ctx.requestId, { abort, timer, kind })
    const hooks = { onFrame: (e: ExecEvent) => frameSink(row, e) }
    const isSession = kind === 'ws' || kind === 'sio' || kind === 'tcp'
    const work = ov.frozen
      ? executeFrozenRequest(ov.frozen, { signal: abort.signal, onFrame: hooks.onFrame })
      : executeItemAt(idx, {
          kind,
          mode: ctx.mode,
          dynamics: dynamic,
          prepared,
          envIdx: ctx.envIdx,
          signal: abort.signal,
          skipPost: isSession,
          onFrame: hooks.onFrame,
        })
    void work.catch((): RequestOutcome => ({
      result: { ok: false, headers: [], events: [], bodySize: 0,
        timing: { total: Math.round(performance.now() - start), dns: null, tcp: null, tls: null, wait: null, download: null },
        error: { phase: 'protocol', message: '执行中断，请核对请求和脚本后重试' } },
      request: { method: ctx.apiMethod ?? '', url: '', headers: [] }, assertions: [], logs: [],
    })).then((outcome) => {
      const r = outcome.result
      const isLatest = pending.has(ctx.requestId)
      finishPending(ctx.requestId)
      if (epoch !== requestEpoch) {
        r.session?.close()
        return
      }
      // 更新冻结请求为实际发送版本（含前置脚本 / Digest 补发后的头）
      const fz = frozenRequests.get(ctx.requestId)
      if (fz && outcome.request) {
        try {
          fz.request = JSON.parse(JSON.stringify(outcome.request)) as ExecRequest
          if (r.bodyTruncated) downloadIds.set(row, ctx.requestId)
        } catch {
          /* 无法核对最终请求时，不将响应绑定到下载通道。 */
        }
      }
      const privacy = replayPrivacy.get(ctx)
      if (privacy && kind === 'http') {
        const responsePrivacy = requestPrivacy(undefined, [], undefined, r)
        const mask = (s: string) => responsePrivacy.mask(privacy.mask(s))
        if (r.body) {
          const body = mask(r.body)
          if (body !== r.body) maskedBodies.set(row, body)
        }
        maskedHeaders.set(row, r.headers.map(([k, v]) => [k, mask(v)]))
      }
      applyOutcome(row, outcome, ctx)
      // 历史记录失败也写、耗时照写；迟到响应按 requestId 归档到原条目（即使期间切换模式/标签/环境）
      // 第 6 位写入断言元数据（P0·02：kind / assertPass / assertTotal / failDetail，统一成功口径）
      pushHistory(
        r.timing.total,
        resolveHistoryIdx(ctx),
        ctx.envIdx,
        historySnap(ctx, outcome),
        assertMetaFromOutcome(outcome, ctx.mode),
      )
      if (!isLatest) return
      if (outcome.notSent) {
        if (outcome.scriptError) ui.toast(outcome.scriptError)
      } else if (isSession) {
        // 会话型协议：建连（WS 101 / SIO·TCP 200）即返回并保留会话句柄；后续收发帧继续经 frameSink 推进
        if (r.ok && r.session) {
          socket = r.session
          wsRow = row
          wsIdx = idx
          wsOpen.value = true
        } else {
          socket = undefined
          wsRow = undefined
          wsIdx = -1
          wsOpen.value = false
          if (r.error && r.error.phase !== 'abort') ui.toast('连接失败 · ' + r.error.message)
        }
      } else if (!r.ok && r.error && r.error.phase !== 'abort') {
        ui.toast('执行失败 · ' + r.error.message)
      }
    })
  }

  const send = (): void => {
    if (!session.can('run')) return deny()
    if (loading.value) return stopSend()
    if (sendBlocked.value) return ui.toast('其他请求正在运行，请先停止或等待完成')
    // A10：仅当已有连接属于当前会话型接口（WS / Socket.IO / TCP）时，发送 = 发消息；其余标签照常执行
    if (socket && wsIdx === current.value && ['WS', 'SIO', 'TCP'].includes(protoOf(item().m)))
      return wsSendMore()
    // Webhook 是入站协议：发送 = 启动 / 确认本地 Mock Server 监听（模拟执行不启动监听）
    if (protoOf(item().m) === 'WEBHOOK') {
      if (execMode.value === 'sim') {
        ui.toast('模拟执行不会启动本地 Mock Server：请切换「本地 Agent」（桌面端）后启动监听')
        return
      }
      return void webhookSend(current.value)
    }
    const x = item()
    if (!x.url.trim()) return ui.toast('请先输入请求地址')
    if (cfg().transport === 'stdio')
      return ui.toast('stdio 传输需要本地 Agent（桌面客户端）或进程宿主，当前版本仅支持 Streamable HTTP')
    startSend()
  }

  const sending = computed(() => loadingIdx.value !== null || pending.size > 0)

  // 历史下标只用于展示顺序。重发必须重新核对稳定 ID、环境、执行位置和内存快照。
  function historyTarget(row: HistoryRow, scope = runVars) {
    const snap = row[4]
    if (!snap?.apiId) return
    const idx = items.value.findIndex(x => x.id === snap.apiId)
    const x = items.value[idx]
    if (!x) return
    const env = project.envs[project.envIndex]
    const mode = execMode.value
    const rawUrl = buildUrlAt(idx, scope, project.envIndex)
    const url = maskRequestUrl(rawUrl, idx, runVars, project.envIndex)
    const version = apiVersionOf(x)
    const frozen = snap.requestId ? frozenRequests.get(snap.requestId) : undefined
    const ctx = frozen?.context
    const priorScope = frozen && scopeFor(runVars, frozen.dynamic)
    const priorUrl = priorScope && buildUrlAt(idx, priorScope, project.envIndex)
    const original = !!(idx === current.value && ctx && ctx.apiId === x.id &&
      snap.method === x.m && snap.name === x.name && snap.apiVersion === version &&
      snap.envId && snap.envId === env?.id && snap.envName === env.name &&
      snap.execMode === mode && snap.executor === resolveExecutor(mode, kindOf(x.m)) &&
      snap.maskedUrl && snap.maskedUrl === ctx.maskedUrl &&
      frozen.request.url === priorUrl &&
      ctx.apiVersion === version && ctx.envId === env.id && ctx.mode === mode &&
      ctx.executor === snap.executor && ctx.kind === kindOf(x.m) && !snap.preFailed)
    return { idx, original, id: x.id, name: x.name, method: x.m, url, mode, version,
      envId: env?.id, envName: env?.name || '未选择环境', position: execModeLabel(mode) }
  }

  function hasStoredResponse(id?: string) {
    return !!id && responses.has(id) && historyList.value.some(r =>
      r[4]?.requestId === id && r[4]?.apiId === item().id)
  }

  function viewStoredResponse(id: string) {
    const response = responses.get(id)
    if (!response || !hasStoredResponse(id) || loading.value || wsOpen.value) return
    rememberLive(current.value, response)
    resTab.value = 0
  }

  const retryWithOriginal = (id: string): void => {
    if (!session.can('run')) return deny()
    if (sending.value || !id) return
    const row = historyList.value.find(r => r[4]?.requestId === id)
    const frozen = frozenRequests.get(id)
    const target = row && historyTarget(row)
    if (!target?.original || !frozen) return ui.toast('无法核对原请求，请重新查看历史记录')
    startSend({ idx: target.idx, kind: frozen.context.kind, mode: frozen.context.mode,
      envIdx: project.envIndex, frozen })
  }

  const sendWithCurrentSettings = (rowIndex: number): void => {
    if (!session.can('run')) return deny()
    if (sending.value) return
    const row = historyList.value[rowIndex]
    const snap = row?.[4]
    const dynamics = requestDynamics()
    const scope = scopeFor(runVars, dynamics)
    const target = row && historyTarget(row, scope)
    if (!target || !snap) return ui.toast('无法确认原目标，仅支持查看记录')
    const previewUrl = buildUrlAt(target.idx, scope, project.envIndex)
    const oldMode = snap.execMode ?? snap.mode
    const support = execModeSupport(kindOf(target.method), target.mode)
    const blocked = !support.supported ? support.reason || '当前执行位置不可用'
      : !target.url.trim() ? '请先补充请求地址' : ''
    let confirmed = false
    ui.openModal({
      title: '预览本次发送',
      component: HistoryPreviewDialog,
      props: {
        before: { method: snap.method, name: snap.name, url: maskRequestUrl(snap.maskedUrl || snap.url || '', target.idx),
          envName: snap.envName, position: oldMode && execModeLabel(oldMode as ExecMode) },
        target, blocked,
        onConfirm: () => {
          if (confirmed || blocked || sending.value || !session.can('run')) return
          confirmed = true
          ui.closeModal()
          if (!historyList.value.includes(row) || !sameJson(target, historyTarget(row, scope)) ||
              previewUrl !== buildUrlAt(target.idx, scope, project.envIndex)) {
            ui.toast('记录或发送条件已变更，请重新预览')
            return
          }
          if (current.value !== target.idx) openItem(target.idx)
          previews.set(items.value[target.idx]!, dynamics)
          send()
        },
      },
    })
  }

  /** WS 已建连：发送编辑区新消息（帧由会话句柄经 frameSink 写回原响应行） */
  function wsSendMore(): void {
    // D03：模拟模式禁止向真实长连接写入（切到模拟时已断开；此处兜底）
    if (execMode.value === 'sim') {
      ui.toast('模拟执行不会向真实长连接写入数据：请切换执行位置或先断开连接')
      return
    }
    const msg = editorValue('message')
    if (!msg?.trim()) return ui.toast('消息内容为空')
    socket?.send(msg)
  }

  /* ---------------- Webhook 入站监听（Apifox「Webhook」：本地 Mock Server 记录入站请求） ---------------- */

  const webhookHits = ref<Record<string, WebhookHit[]>>({})

  // 桌面端订阅 Mock Server 命中：只留 Webhook 路由（routeId 以 webhook- 开头）的入站记录（会话级，最多 50 条）
  if (desktopAvailable()) {
    desktopApi()?.mock.onRequest((hit) => {
      if (!hit.routeId?.startsWith('webhook-')) return
      const prev = webhookHits.value[hit.routeId] ?? []
      webhookHits.value = {
        ...webhookHits.value,
        [hit.routeId]: [
          ...prev,
          {
            time: hit.time,
            method: hit.method,
            path: hit.path,
            headers: (hit.reqHeaders ?? []) as [string, string][],
            body: hit.reqBody ?? '',
          },
        ].slice(-50),
      }
    })
  }

  /**
   * Webhook「发送」= 启动 / 更新本地 Mock Server 对全部 Webhook 与 HTTP Mock 路由的监听（D07）：
   * - 与测试页共用同一份统一路由表（稳定接口 ID、HTTP → Webhook 顺序、默认示例优先、冲突检测）
   * - 端口统一取桌面端设置（不再固定 4010）
   * - 服务已运行时合并更新路由（不再只提示「已注册」）；失败由主进程保留旧服务
   * - 仅当路由表包含该 Webhook 路由且状态确认运行后才提示监听地址
   */
  async function webhookSend(idx: number): Promise<void> {
    const api = desktopApi()
    if (!desktopAvailable() || !api) {
      ui.toast('Webhook 监听需要桌面客户端（本地 Mock Server）；网页端无法接收外部入站请求')
      return
    }
    const x = items.value[idx] ?? item()
    const table = compileMockRoutes(items.value, desktopSettings.mockPort || 4010)
    const targetId = webhookRouteId(x, idx)
    const targetRoute = table.routes.find((r) => r.id === targetId)
    if (!targetRoute) {
      const conflict = table.conflicts.find((c) => c.kind === 'duplicate' && c.id === targetId)
      ui.toast(
        conflict
          ? `Webhook 路由未注册：${conflict.message}`
          : '当前接口未生成 Webhook 路由（可能已删除、为快捷请求或非 Webhook 协议）',
      )
      return
    }
    try {
      const st = (await api.mock.start({
        port: table.port,
        routes: table.routes,
      })) as DesktopMockStatus & { conflicts?: string[] }
      const fresh = await api.mock.status()
      const st2 = fresh.running ? fresh : st
      if (!st2.running) {
        ui.toast('Mock Server 未处于运行状态，无法确认 Webhook 监听地址')
        return
      }
      // 路由表确认包含该路由后才提示监听地址（监听地址来自主进程实际端口）
      const registered = table.routes.some((r) => r.id === targetRoute.id)
      if (!registered) {
        ui.toast('Webhook 路由未包含在已注册路由表中，未提示监听地址')
        return
      }
      const conflictCount = table.conflicts.length + (st.conflicts?.length ?? 0)
      const note = conflictCount ? ` · ${conflictCount} 条路由冲突（见测试页 Mock 列表）` : ''
      ui.toast(
        `监听地址：任意方法 ${st2.url}${targetRoute.path} · 已合并更新 ${table.routes.length} 条路由（HTTP + Webhook）${note}`,
      )
    } catch (err) {
      ui.toast('Mock Server 操作失败：' + (err instanceof Error ? err.message : String(err)))
    }
  }

  /** 清空 Webhook 入站记录（单条目 / 全部） */
  function clearWebhookHits(id?: string): void {
    if (id) {
      const next = { ...webhookHits.value }
      delete next['webhook-' + id]
      webhookHits.value = next
    } else webhookHits.value = {}
  }

  /* ---------------- gRPC / Dubbo 协议配置与支撑 ---------------- */

  /** 修改当前接口协议配置（SIO 连接参数 / GRPC 服务方法与 Proto / DUBBO 泛化参数） */
  function patchProtoConfig(patch: Partial<ProtoConfig>): void {
    const x = item()
    const seed = x.config || defaults[x.m as keyof typeof defaults] || {}
    x.config = { ...seed, ...patch }
    x.dirty = true
  }

  /** gRPC Proto 解析出的服务列表（会话级；服务 / 方法下拉数据源） */
  const grpcServices = ref<DesktopGrpcService[]>([])

  /** 解析当前接口的 Proto 定义 → 服务与方法列表（主进程 @grpc/proto-loader） */
  async function grpcListServices(): Promise<void> {
    const api = desktopApi()
    if (!desktopAvailable() || !api) {
      ui.toast('Proto 解析需要桌面客户端（本地 @grpc/proto-loader）')
      return
    }
    const proto = cfg().proto ?? ''
    if (!proto.trim()) {
      ui.toast('请先在「Proto 定义」页签粘贴 .proto 内容或选择文件')
      return
    }
    const r = await api.net.grpcServices(proto)
    if (!r.ok || !r.services) {
      ui.toast('Proto 解析失败：' + (r.error ?? '未知错误'))
      return
    }
    grpcServices.value = r.services
    // 当前配置的服务不在列表里时自动选第一个服务，方法随之取第一个
    if (!r.services.some((s) => s.service === cfg().service)) {
      const first = r.services[0]
      patchProtoConfig({ service: first?.service, rpc: first?.methods[0]?.name })
    } else if (!r.services.find((s) => s.service === cfg().service)?.methods.some((m) => m.name === cfg().rpc)) {
      const svc = r.services.find((s) => s.service === cfg().service)
      patchProtoConfig({ rpc: svc?.methods[0]?.name })
    }
    ui.toast(`解析出 ${r.services.length} 个服务 · ${r.services.reduce((n, s) => n + s.methods.length, 0)} 个方法`)
  }

  /** Dubbo 服务列表：向 Telnet 端口发送 ls，结果写入响应区 */
  async function dubboList(): Promise<void> {
    if (!session.can('run')) return deny()
    const idx = current.value
    if (!desktopAvailable()) {
      ui.toast('Dubbo 调试需要桌面客户端（Telnet 泛化走本地原生 TCP）')
      return
    }
    loadingIdx.value = idx
    const row = reactive(newLiveRow())
    rememberLive(idx, row)
    const outcome = await executeItemAt(idx, {
      kind: 'dubbo',
      mode: 'agent',
      op: 'list',
      skipPost: true,
      skipScripts: true,
    })
    applyOutcome(row, outcome)
    loadingIdx.value = null
    if (outcome.result.ok) ui.toast('已执行 ls（服务列表见响应区）')
    else ui.toast('ls 失败 · ' + (outcome.result.error?.message ?? ''))
  }

  /** 追加本机历史（docs/02：历史默认仅本机保存元数据；A11：记录发送时的接口与环境，不用完成时的） */
  const pushHistory = (
    ms: number,
    idx = current.value,
    env = project.envIndex ?? 0,
    snap?: HistorySnapshot,
    meta?: HistoryMeta,
  ): void => {
    const time = new Date().toTimeString().slice(0, 8)
    // 元组形状 [idx,time,ms,env,snap?,meta?] 兼容旧数据（第 5/6 位可选，缺省不写 undefined 占位）
    const row: HistoryRow = [idx, time, ms, env]
    if (snap) row[4] = JSON.parse(JSON.stringify(snap)) as HistorySnapshot
    if (meta) row[5] = JSON.parse(JSON.stringify(meta)) as HistoryMeta
    historyList.value.unshift(row)
    if (historyList.value.length > MAX_HISTORY) historyList.value.length = MAX_HISTORY
  }

  /** 删除单条本机历史记录 */
  const removeHistoryRow = (index: number): void => {
    if (index < 0 || index >= historyList.value.length) return
    const next = [...historyList.value]
    const id = next[index]?.[4]?.requestId
    if (id) responses.delete(id)
    next.splice(index, 1)
    historyList.value = next
    ui.toast('已删除该条历史记录')
  }

  /** 清空本机请求历史（F03：真清空持久化记录；重进 / 刷新后仍为空，不再补样例） */
  const clearHistory = (): void => {
    responses.clear()
    historyList.value = []
    historyCleared.value = true
    ui.toast('已清空请求历史（本机记录）')
  }

  /** MCP 工具刷新（原型 discover）：真实 tools/list；模拟执行回演示工具集 */
  const discover = (): void => {
    if (!canAct('discover')) return deny()
    if (discovering.value) return
    if (cfg().transport === 'stdio')
      return ui.toast('stdio 传输需要本地 Agent（桌面客户端），网页端不可用')
    if (execMode.value === 'agent' && !desktopAvailable())
      return ui.toast('本地 Agent 需要桌面客户端：网页端请用浏览器直连 / 开发代理 / 模拟执行')
    if (execMode.value === 'sim') {
      // 模拟执行：原型演示工具集
      mcpDiscovered.value = ['find_order', 'list_orders']
      ui.toast('已刷新 · 发现 2 项（模拟）')
      return
    }
    discovering.value = true
    mcpDiscovered.value = null
    const req = buildRequest('mcp')
    req.op = 'list'
    // 与发送一致：显式按当前执行位置（浏览器直连 / 开发代理 / 本地 Agent）发起，不静默偏离
    void execute(execMode.value, 'mcp', req).then((r) => {
      discovering.value = false
      const names = r.ok && r.body ? toolsFromBody(r.body) : null
      if (names) {
        mcpDiscovered.value = names
        ui.toast('已刷新 · 发现 ' + names.length + ' 项')
      } else {
        ui.toast('发现失败 · ' + (r.error?.message ?? '响应无 tools 列表'))
      }
    })
  }

  /** 从 tools/list 响应提取工具名（result.tools[].name；分页 cursor 场景取首页） */
  function toolsFromBody(body: string): string[] | null {
    try {
      const parsed = JSON.parse(body) as { result?: { tools?: { name?: unknown }[] } }
      const list = parsed?.result?.tools
      if (!Array.isArray(list)) return null
      const names = list.map((t) => (t && typeof t.name === 'string' ? t.name : '')).filter(Boolean)
      return names.length ? names : null
    } catch {
      return null
    }
  }

  /** A2A Agent Card 拉取（真实 GET /.well-known/agent-card.json；模拟执行回演示卡片） */
  const fetchCard = (force = false): void => {
    if (cardLoading.value) return
    if (agentCardText.value && !force) return
    if (execMode.value === 'agent' && !desktopAvailable())
      return ui.toast('本地 Agent 需要桌面客户端：网页端请用浏览器直连 / 开发代理 / 模拟执行')
    if (execMode.value === 'sim') {
      agentCardText.value = JSON.stringify(
        {
          name: item().name,
          protocolVersion: '1.0',
          version: cfg().version,
          capabilities: { streaming: !!cfg().streaming },
          skills: [{ id: cfg().skill, description: '模拟数据 · 仅演示' }],
          url: buildUrl(),
        },
        null,
        2,
      )
      return
    }
    if (!item().url.trim()) return ui.toast('请先输入请求地址')
    cardLoading.value = true
    const req = buildRequest('a2a')
    req.op = 'card'
    // 与发送一致：显式按当前执行位置拉取（开发代理可绕过目标未开 CORS 的限制）
    void execute(execMode.value, 'a2a', req).then((r) => {
      cardLoading.value = false
      if (r.ok && r.body) {
        try {
          agentCardText.value = JSON.stringify(JSON.parse(r.body), null, 2)
        } catch {
          agentCardText.value = r.body
        }
      } else {
        agentCardText.value = ''
        if (r.error && r.error.phase !== 'abort')
          ui.toast('Agent Card 拉取失败 · ' + r.error.message)
      }
    })
  }

  /** 离开接口域时清理（原型 go() 的 loading 复位；ApiView 卸载时调用） */
  const leave = (): void => {
    stopSendSilent()
    full.value = false
  }

  /* ---------------- 供壳层 / 其他域只读使用 ---------------- */
  /** 方法下拉选项（5 种 HTTP，原型 method 菜单） */
  const methodOptions = httpMethods
  /** 全部方法（创建对话框 HTTP verb 用） */
  const allMethods = methods
  /** MCP 参数编辑键：args:<tab>:<tool>（草稿键为 `${tab}_${tool}`，同原型） */
  const argsKey = (tab = reqTab.value, tl = tool.value): string => `args:${tab}:${tl}`
  /** 协议中心排序（原型 inventory：MCP/A2A/SSE/WS/HTTP） */
  const sortForCatalog = (a: ApiItem, b: ApiItem): number =>
    protoOrder.indexOf(protoOf(a.m)) - protoOrder.indexOf(protoOf(b.m))
  /** 协议中心可见性（原型 inventory 过滤） */
  const availableInCatalog = (x: ApiItem): boolean =>
    (filterBy.value === 'all' || protoOf(x.m) === filterBy.value) && matches(x, centerQ.value)

  // F02：桌面安全存储就绪后补齐密钥引用（异步，不阻塞首屏）
  if (!transient) void initSecretsStorage()

  return {
    // 状态
    searchGroups,
    items,
    current,
    opened,
    collection,
    runVars,
    reqTab,
    resTab,
    scriptTab,
    tool,
    treeFilter,
    fav,
    filterBy,
    centerQ,
    closed,
    stars,
    timing,
    pretty,
    loading,
    applied,
    elapsed,
    frames,
    full,
    historyList,
    /** 执行端（浏览器直连/模拟执行/本地 Agent 禁用；docs/02 §1 显式选择） */
    execMode,
    execKind,
    setExecMode,
    /** F02：密钥引用缺失 / 不可用提示 */
    secretRefNotice,
    /** 集合运行器勾选项（测试页 / 场景侧栏共享） */
    runnerSelected,
    /** 批量运行级认证覆盖（测试页「认证」临时指定；运行结束清除，P0·08） */
    runAuthOverride,
    setRunAuthOverride,
    clearRunAuthOverride,
    /** 认证步骤（运行前先取 token；运行结束清除，P1·16） */
    runAuthStep,
    setRunAuthStep,
    clearRunAuthStep,
    /** WS 连接状态与显式断开（A10） */
    wsOpen,
    disconnectWs,
    /** 清空本机请求历史（F03） */
    clearHistory,
    removeHistoryRow,
    /** MCP 真实发现结果 / 发现中 / A2A Agent Card 文本 / 拉取中 */
    mcpDiscovered,
    discovering,
    agentCardText,
    cardLoading,
    // 计算 / 工具
    stream,
    proto,
    envRow,
    reqTabDefs,
    reqTabExtra,
    resTabDefs,
    responseHeaders,
    responseCookies,
    responseContentType,
    assertionDetails,
    assertionRows,
    // P0·02：统一成功口径（调试 / 历史 / 测试共用；断言分类与中文摘要）
    assertStats,
    assertKind,
    assertSummary,
    // P0·02：历史筛选数据源（按 kind / 断言结果过滤；旧记录 legacy=true 回退现有文本）
    historyFilterableRows,
    visibleEvents,
    streamFrames,
    streamResponse,
    timingSegments,
    // 真实响应（live 快照；未发送时为 null 回退模拟示例）
    liveRow,
    liveError,
    liveErrorPhase,
    statusBadge,
    sizeLabel,
    responseBody,
    responseMasked,
    responseRaw,
    eventTimes,
    cfg,
    cfgAt,
    item,
    resolve,
    resolveAt,
    resolveDetail,
    highlight,
    buildUrl,
    buildUrlAt,
    buildRequestAt,
    effectiveAuthAt,
    authPartsAt,
    effectiveQueryRowsAt,
    effectiveRequestDefaultsAt,
    effectiveActionsAt,
    effectiveConfigAt,
    effectiveFolderConfigAt,
    layersFor,
    flatVarsAt,
    secretValuesAt,
    maskedUrlAt,
    maskRequestUrl,
    folderPaths,
    available,
    matches,
    enabledCount,
    editorValue,
    argsTemplate,
    responseText,
    canAct,
    methodOptions,
    allMethods,
    sortForCatalog,
    availableInCatalog,
    argsKey,
    sample,
    allEvents,
    importItems,
    previewImport,
    applyImport,
    exportPayload,
    // actions
    edit,
    jump,
    openItem,
    closeTab,
    addItem,
    addQuick,
    configure,
    commitCreate,
    commitUpdate,
    closeAdd,
    promptRename,
    duplicate,
    deleteItem,
    discardScratch,
    undoDelete,
    lastDeleted,
    save,
    markSaved,
    removeExample,
    setDefaultExample,
    // P1·08：示例元数据（列表带 source / envName / capturedAt / isDefault；旧示例回退 real）
    listExamples,
    previewExample,
    setBodyType,
    updateGraphql,
    addBodyField,
    updateBodyField,
    toggleBodyField,
    delBodyField,
    updateAuthConfig,
    addAssertRule,
    updateAssertRule,
    delAssertRule,
    // P1·05：业务断言生成（返回 added / stopped / kept 变更说明）+ 基础检查停用状态与回退
    addBusinessAssertions,
    restoreBasicChecks,
    basicChecksDisabled,
    // P1·05：断言试算（不发送请求 / 不写历史 / 不改 liveRow）
    dryRunAssertions,
    updateRequestOption,
    setModelRef,
    clearModelReferences,
    addFolder,
    renameFolder,
    deleteFolder,
    moveItem,
    updateCollection,
    folderConfigAt,
    updateFolderConfig,
    removeFolderConfig,
    addCommonParam,
    updateCommonParam,
    delCommonParam,
    addFolderHeader,
    updateFolderHeader,
    delFolderHeader,
    addFolderVar,
    updateFolderVar,
    delFolderVar,
    addCollectionHeader,
    updateCollectionHeader,
    delCollectionHeader,
    addCollectionQuery,
    updateCollectionQuery,
    delCollectionQuery,
    addVar,
    updateVar,
    delVar,
    addCollectionVar,
    updateCollectionVar,
    delCollectionVar,
    updateRequestDefaults,
    addActionBlock,
    updateActionBlock,
    delActionBlock,
    moveActionBlock,
    addCollectionRule,
    updateCollectionRule,
    delCollectionRule,
    setFolderWriter,
    exportSession,
    exportSnapshot,
    restoreSnapshot,
    executeItemAt,
    checksKey,
    runOnce,
    star,
    setFilter,
    toggleFav,
    toggleFold,
    toggleAllFold,
    resetFilters,
    setScope,
    setCenterQ,
    setReqTab,
    setResTab,
    setScriptTab,
    setTool,
    toggleTiming,
    setPretty,
    toggleExpand,
    setMethod,
    updateUrl,
    updateCell,
    toggleRows,
    addRow,
    delRow,
    updateEditor,
    batchApply,
    promptBatch,
    discover,
    fetchCard,
    copyUrl,
    curlTemplate,
    copyCurl,
    copyResponse,
    downloadResponse,
    /** F14：完整下载独立通道状态与动作 */
    fullDownload,
    downloadBlockReason,
    downloadFullResponse: downloadFullResponseAction,
    send,
    /** W07：按原上下文重试 / 用当前设置发送历史条目 */
    sending,
    sendBlocked,
    persistenceIssue,
    unresolved,
    reopenConflict,
    historyTarget,
    hasStoredResponse,
    viewStoredResponse,
    retryWithOriginal,
    sendWithCurrentSettings,
    stopSend,
    resetLocal,
    leave,
    patchProtoConfig,
    grpcServices,
    grpcListServices,
    dubboList,
    webhookHits,
    clearWebhookHits,
    // —— P0·02 / P1·05 / P1·08 模块级纯函数（经 store 暴露便于视图直接调用；亦可从本模块 import） ——
    execModeLabel,
    operatorLabel,
    ruleTypeLabel,
    assertGroupLabel,
    assertKindLabel,
    exampleSourceLabel,
    ruleLabel,
    ruleDisplayName,
    inferRuleGroup,
    assertStatsOf,
    assertKindOf,
    assertSummaryOf,
    historyRowAssertInfo,
    exampleMetaOf,
  }
}
