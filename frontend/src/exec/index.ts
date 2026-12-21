/**
 * 调试执行引擎入口（docs/02 §1）：按"执行端 × 协议"分发。
 * - 执行端显式选择，禁止静默切换网络路径：mode 由 UI 传入，引擎不做任何回退。
 *   浏览器直连失败时只在结果里标注阶段与建议（改用本地 Agent / 模拟执行），绝不自动换路重发。
 * - D03：模拟执行必须在任何协议分支之前判定；无模拟器的协议直接返回明确错误，零网络连接。
 * - 统一导出 execModeSupport / availableExecModes 支持表，UI 与 store 共用；execute() 入口也自查防绕过。
 */
import type {
  ExecDownloadResult,
  ExecEvent,
  ExecHooks,
  ExecKind,
  ExecMode,
  ExecPhase,
  ExecRequest,
  ExecResult,
  ExecutorKind,
} from './types'
import { execHttp, downloadWeb } from './http'
import { execSse } from './sse'
import { execWs } from './ws'
import { simulate } from './simulator'
import { toDevProxyUrl } from './proxy'
import { desktopAvailable, executeNative, nativeDownload } from './native'

export * from './types'
export { configureSimulator } from './simulator'

const EXEC_MODES: ExecMode[] = ['browser', 'proxy', 'sim', 'agent']

export const EXEC_MODE_LABEL: Record<ExecMode, string> = {
  browser: '浏览器直连',
  proxy: '开发代理',
  sim: '模拟执行',
  agent: '本地 Agent',
}

export const EXEC_KIND_LABEL: Record<ExecKind, string> = {
  http: 'HTTP',
  sse: 'SSE',
  ws: 'WebSocket',
  mcp: 'MCP',
  a2a: 'A2A',
  sio: 'Socket.IO',
  tcp: 'TCP',
  grpc: 'gRPC',
  dubbo: 'Dubbo',
  webhook: 'Webhook',
}

/** 各协议实际可用的执行端（与 simulator / 原生 / 代理真实能力逐一对应） */
const MODE_ALLOW_TABLE: Record<ExecKind, ExecMode[]> = {
  http: ['browser', 'proxy', 'sim', 'agent'],
  sse: ['browser', 'proxy', 'sim', 'agent'],
  ws: ['browser', 'sim', 'agent'],
  mcp: ['browser', 'proxy', 'sim', 'agent'],
  a2a: ['browser', 'proxy', 'sim', 'agent'],
  sio: ['browser', 'sim', 'agent'],
  tcp: ['agent'],
  grpc: ['agent'],
  dubbo: ['agent'],
  // Webhook 为入站协议：仅桌面端本地 Mock Server（agent）承载监听
  webhook: ['agent'],
}

function isDevProxyAvailable(): boolean {
  try {
    return !!import.meta.env.DEV
  } catch {
    return false
  }
}

function isDesktopOnlyKind(kind: ExecKind): boolean {
  return kind === 'tcp' || kind === 'grpc' || kind === 'dubbo'
}

/**
 * D03 统一执行模式支持表：供 ApiView/TestView 下拉、单次发送、批量运行与 store 校验共用。
 * 返回 supported=false 时带明确原因（不可用模式在 UI 中禁用并说明）。
 */
export function execModeSupport(
  kind: ExecKind,
  mode: ExecMode,
): { supported: boolean; reason?: string; simulated?: boolean } {
  const allowed = MODE_ALLOW_TABLE[kind] ?? []
  const kindLabel = EXEC_KIND_LABEL[kind] ?? kind
  const modeLabel = EXEC_MODE_LABEL[mode] ?? mode
  if (!allowed.includes(mode)) {
    if (kind === 'webhook')
      return {
        supported: false,
        reason:
          'Webhook 是入站协议：不通过执行端发送；请在「入站请求」页签启动本地 Mock Server 监听，模拟执行不会启动监听。',
      }
    if (isDesktopOnlyKind(kind))
      return {
        supported: false,
        reason: `${kindLabel} 仅支持桌面端「本地 Agent」（原生网络通道），当前执行位置「${modeLabel}」不可用。`,
      }
    if (mode === 'sim')
      return {
        supported: false,
        reason: `${kindLabel} 暂无模拟器：模拟执行不会发起任何网络连接；真实连接请切换「浏览器直连」或「本地 Agent」。`,
      }
    if (mode === 'proxy')
      return {
        supported: false,
        reason: `开发代理仅支持 HTTP / SSE / MCP / A2A（基于 fetch），${kindLabel} 请改用「浏览器直连」或「本地 Agent」。`,
      }
    return {
      supported: false,
      reason: `${kindLabel} 不支持「${modeLabel}」执行位置。`,
    }
  }
  if (mode === 'agent' && !desktopAvailable()) {
    if (isDesktopOnlyKind(kind))
      return {
        supported: false,
        reason: `${kindLabel} 调试需要桌面客户端（本地原生网络通道）：当前为网页端，请使用桌面应用。`,
      }
    return {
      supported: false,
      reason: '本地 Agent 需要桌面客户端：当前为网页端，请改用「浏览器直连」/「开发代理」/「模拟执行」。',
    }
  }
  if (mode === 'proxy' && !isDevProxyAvailable())
    return {
      supported: false,
      reason: '开发代理仅在开发态（Vite dev server）可用；生产构建请改用「浏览器直连」或「本地 Agent」。',
    }
  return { supported: true, simulated: mode === 'sim' ? true : undefined }
}

/** 当前协议可用的执行端列表（按 UI 展示顺序） */
export function availableExecModes(kind: ExecKind): ExecMode[] {
  return EXEC_MODES.filter((m) => execModeSupport(kind, m).supported)
}

/** 解析实际执行器（W07 历史/报告上下文用） */
export function resolveExecutor(mode: ExecMode, kind: ExecKind): ExecutorKind {
  if (mode === 'sim') return 'sim'
  if (mode === 'proxy') return 'proxy'
  if (mode === 'agent') return isDesktopOnlyKind(kind) ? 'native' : 'agent'
  return isDesktopOnlyKind(kind) ? 'native' : 'browser'
}

function failResult(message: string, phase: ExecPhase = 'protocol'): ExecResult {
  return {
    ok: false,
    headers: [],
    bodySize: 0,
    timing: { total: 0, dns: null, tcp: null, tls: null, wait: null, download: null },
    events: [] as ExecEvent[],
    error: { phase, message },
  }
}

export async function execute(
  mode: ExecMode,
  kind: ExecKind,
  req: ExecRequest,
  hooks: ExecHooks = {},
): Promise<ExecResult> {
  const support = execModeSupport(kind, mode)
  // D03：模拟模式必须在任何协议分支之前判定；无模拟器 → 明确错误，绝不进入 executeNative / fetch / ws
  if (mode === 'sim') {
    if (!support.supported)
      return failResult(support.reason ?? `${EXEC_KIND_LABEL[kind] ?? kind} 暂无模拟器`, 'protocol')
    return simulate(req, { ...hooks, kind })
  }
  if (!support.supported) {
    const phase = mode === 'agent' && !desktopAvailable() ? 'network' : 'protocol'
    return failResult(support.reason ?? '当前执行位置不支持该协议', phase)
  }
  // Webhook 是入站协议：没有出站请求可发，由 store 层启动本地 Mock Server 监听
  if (kind === 'webhook')
    return failResult(
      'Webhook 是入站协议：请在「入站请求」页签启动本地 Mock Server 监听，再向监听地址发送请求。',
      'protocol',
    )
  // TCP / gRPC / Dubbo 依赖主进程原生网络栈（支持表已限定仅 agent）
  if (isDesktopOnlyKind(kind)) {
    if (!desktopAvailable())
      return failResult(
        `${EXEC_KIND_LABEL[kind]} 调试需要桌面客户端（本地原生网络通道）：当前为网页端，请使用桌面应用。`,
        'network',
      )
    return executeNative(kind, req, hooks)
  }
  // 本地 Agent：桌面壳原生网络栈（Node http/https/ws，支持代理 / 证书 / Cookie / 任意请求头）
  if (mode === 'agent') {
    if (!desktopAvailable())
      return failResult(
        '本地 Agent 需要桌面客户端：当前为网页端，请使用桌面应用，或改用浏览器直连 / 模拟执行。',
        'network',
      )
    return executeNative(kind, req, hooks)
  }
  // Socket.IO：渲染层 socket.io-client 直连（支持表已排除开发代理）
  if (kind === 'sio') {
    const { execSio } = await import('./sio')
    return execSio(req, hooks)
  }
  // 开发代理（仅开发态）：经 Vite dev server 同源转发，绕过浏览器 CORS
  if (mode === 'proxy') {
    if (kind === 'ws')
      return failResult(
        '开发代理仅支持 HTTP / SSE / MCP / A2A（基于 fetch），WebSocket 请改用浏览器直连。',
        'protocol',
      )
    req = { ...req, url: toDevProxyUrl(req.url), proxied: true }
  }
  switch (kind) {
    case 'sse':
      return execSse(req, hooks)
    case 'ws':
      return execWs(req, hooks)
    case 'mcp': {
      const { execMcp } = await import('./mcp')
      return execMcp(req, hooks)
    }
    case 'a2a': {
      const { execA2a } = await import('./a2a')
      return execA2a(req, hooks)
    }
    default:
      return execHttp(req, hooks)
  }
}

/** 根据 URL / Content-Type 推断默认下载文件名 */
export function suggestDownloadName(url: string, contentType = ''): string {
  let base = ''
  try {
    const p = new URL(url, 'http://localhost').pathname
    const seg = p.split('/').filter(Boolean).pop() ?? ''
    base = decodeURIComponent(seg)
  } catch {
    base = ''
  }
  if (!base || /[\\/:*?"<>|]/.test(base)) base = 'response'
  if (!/\.[a-z0-9]{1,8}$/i.test(base)) {
    const ct = contentType.toLowerCase()
    const ext = ct.includes('pdf')
      ? '.pdf'
      : ct.includes('png')
        ? '.png'
        : ct.includes('jpeg') || ct.includes('jpg')
          ? '.jpg'
          : ct.includes('json')
            ? '.json'
            : ct.includes('xml')
              ? '.xml'
              : ct.includes('html')
                ? '.html'
                : ct.includes('event-stream')
                  ? '.txt'
                  : '.bin'
    base += ext
  }
  return base
}

/**
 * F14 完整下载独立通道（不进入响应快照 / 历史）：
 * - 桌面 agent：主进程流式写用户选择文件（net.download），完整 body 不回传渲染层；
 * - Web / 浏览器：showSaveFilePicker 可写流流式写；不支持时独立 fetch → Blob 触发下载；
 * - 只有确认后的 GET/HEAD 能进入真实网络，失败或取消不自动重试。
 */
export async function downloadResponseFull(
  kind: ExecKind,
  mode: ExecMode,
  req: ExecRequest,
  opts: { defaultName?: string; signal?: AbortSignal } = {},
): Promise<ExecDownloadResult> {
  if (!['GET', 'HEAD'].includes(req.method))
    return { ok: false, error: '重新请求仅支持 GET / HEAD，请手动核对其他方法。' }
  if (kind !== 'http' && kind !== 'sse')
    return { ok: false, error: '当前协议暂不支持独立完整下载（仅 HTTP / SSE 响应可完整下载）' }
  if (mode === 'sim')
    return {
      ok: false,
      error: '模拟执行没有真实网络响应，无法完整下载；请切换真实执行端后重新发送。',
    }
  const support = execModeSupport(kind, mode)
  if (!support.supported) return { ok: false, error: support.reason ?? '当前执行位置不支持该协议' }
  const ct = req.headers.find(([k]) => k.toLowerCase() === 'content-type')?.[1] ?? ''
  const defaultName = opts.defaultName || suggestDownloadName(req.url, ct)
  if (mode === 'agent') return nativeDownload(req, defaultName)
  const targetReq = mode === 'proxy' ? { ...req, url: toDevProxyUrl(req.url), proxied: true } : req
  return downloadWeb(targetReq, defaultName, opts.signal)
}
