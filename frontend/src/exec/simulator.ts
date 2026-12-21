/**
 * 模拟执行器（ExecMode='sim'）：原型的假发送逻辑（frames 0→6、~500ms 推进）
 * 迁移至此，签名与真实执行器对齐（ExecRequest → Promise<ExecResult> + onFrame）。
 * 用途：演示 / 离线环境 / 目标不允许跨域时的替代路径（docs/02 §1：显式选择，不静默切换）。
 * 演示数据源由 store 注入（configureSimulator）：sample() 响应体 / events() 事件全集，仅模拟执行使用。
 */
import type { ExecEvent, ExecHooks, ExecKind, ExecRequest, ExecResult } from './types'

/** 演示数据源（store 注入；标注：仅模拟执行使用） */
export interface SimSource {
  /** 演示响应体（任意 JSON 可序列化值） */
  sample: () => unknown
  /** 演示事件全集（流式协议的帧文本） */
  events: () => string[]
}

let fallback: SimSource | null = null
const sources = new WeakMap<ExecRequest, SimSource>()

/** store 启动时注入演示数据源（未注入时模拟器回退为回显请求） */
export function configureSimulator(src: SimSource, request?: ExecRequest): void {
  if (request) sources.set(request, src)
  else fallback = src
}

/** 流式协议推进的帧数（原型 frames 0→6）与间隔 */
const SIM_FRAMES = 6
const SIM_STEP_MS = 500

export async function simulate(
  req: ExecRequest,
  opts: ExecHooks & { kind?: ExecKind } = {},
): Promise<ExecResult> {
  const events: ExecEvent[] = []
  const emit = (e: ExecEvent): void => {
    events.push(e)
    opts.onFrame?.(e)
  }
  const aborted = (): boolean => !!opts.signal?.aborted
  const t0 = performance.now()

  // 等待过程中可能切换接口或项目，模拟数据必须在开始时就确定。
  const source = sources.get(req) ?? fallback
  const body = JSON.stringify(
    source ? source.sample() : { method: req.method, url: req.url },
    null,
    2,
  )
  const streamed = opts.kind === 'sse' || opts.kind === 'ws'
  emit({
    t: Date.now(),
    kind: 'status',
    data: opts.kind === 'ws' ? 101 : 200,
    name: opts.kind === 'ws' ? 'Switching Protocols' : 'OK (simulated)',
  })

  // 帧推进：流式协议逐帧回调（原型的 500ms 节奏）；已取消立即终止
  if (streamed) {
    const lines = source ? source.events() : [`→ ${req.method} ${req.url}`]
    for (let i = 0; i < SIM_FRAMES; i++) {
      await sleep(SIM_STEP_MS)
      if (aborted()) return cancelResult()
      const line = lines[i % lines.length] ?? ''
      emit({ t: Date.now(), kind: 'message', name: 'frame', data: line })
    }
  } else {
    await sleep(480)
    if (aborted()) return cancelResult()
  }

  emit({ t: Date.now(), kind: 'close', name: 'done', data: '模拟完成' })
  const total = Math.round(performance.now() - t0)
  return {
    ok: true,
    status: opts.kind === 'ws' ? 101 : 200,
    statusText: opts.kind === 'ws' ? 'Switching Protocols' : 'OK (simulated)',
    headers: [
      ['Content-Type', 'application/json; charset=utf-8'],
      ['X-Simulator', 'specferry-sim'],
      ['X-Request-Id', 'sim_' + Math.random().toString(36).slice(2, 10)],
    ],
    body: streamed ? '' : body,
    bodySize: body.length,
    timing: { total, dns: null, tcp: null, tls: null, wait: null, download: null },
    events,
  }

  function cancelResult(): ExecResult {
    emit({ t: Date.now(), kind: 'close', name: 'cancel' })
    return {
      ok: false,
      headers: [],
      bodySize: 0,
      timing: {
        total: Math.round(performance.now() - t0),
        dns: null,
        tcp: null,
        tls: null,
        wait: null,
        download: null,
      },
      events,
      error: { phase: 'abort', message: '已取消' },
    }
  }
}

function sleep(ms: number): Promise<void> {
  return new Promise((r) => window.setTimeout(r, ms))
}
