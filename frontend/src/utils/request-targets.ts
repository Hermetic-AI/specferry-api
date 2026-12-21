/**
 * 请求目标解析（纯函数，无 store 依赖）：
 * 运行确认框展示「这批请求实际会访问哪些主机」用。解析规则与执行引擎的 URL 语义一致：
 * - url 以协议（http(s)/ws(s) 等 ://）开头 → 固定地址 fixed，不走环境基址
 * - url 以 {{baseUrl}} 开头（创建接口时相对路径会自动补此前缀）→ 用环境值替换后取主机 env
 * - 主机来自其他 {{var}} 且变量可解析 → env；变量缺失或替换后仍不是合法地址 → unresolved
 * - unresolved 时主机显示原始模板（运行时才确定，请运行前复核）
 */

/** 接口项的最小输入形状（兼容 ApiItem：method=m、name、url） */
export interface TargetInputItem {
  id?: string
  name: string
  method: string
  url: string
}

/** 环境变量值（兼容 EnvVar 的最小形状） */
export interface TargetEnvVar {
  key: string
  value: string
  enabled?: boolean
}

/** 目标来源：fixed=固定地址 / env=来自环境变量 / unresolved=变量未解析 */
export type TargetSource = 'fixed' | 'env' | 'unresolved'

/** 单条请求的目标解析结果 */
export interface RequestTarget {
  id: string
  name: string
  method: string
  /** 是否写操作（POST / PUT / PATCH / DELETE） */
  methodIsWrite: boolean
  /** 实际访问主机（含端口；未解析时为原始模板） */
  targetHost: string
  /** 协议+主机+端口（分组键；未解析时同 targetHost） */
  targetOrigin: string
  source: TargetSource
}

const WRITE_METHODS = new Set(['POST', 'PUT', 'PATCH', 'DELETE'])

/** 取 URL 的主机段（含端口）；解析失败返回 null */
function hostOf(url: string): string | null {
  try {
    return new URL(url).host || null
  } catch {
    return null
  }
}

/** 取 URL 的 origin（协议+主机+端口）；解析失败返回 null */
function originOf(url: string): string | null {
  try {
    return new URL(url).origin
  } catch {
    return null
  }
}

/** 基址拼接路径段：基址去尾斜杠，路径保证以 / 起始 */
function joinBase(base: string, rest: string): string {
  return base.replace(/\/+$/, '') + (rest.startsWith('/') || !rest ? rest : '/' + rest)
}

/** 生成启用变量 → 值 的查找表（同名后者覆盖） */
function envLookup(vars: TargetEnvVar[]): Map<string, string> {
  const map = new Map<string, string>()
  for (const v of vars ?? []) {
    if (v && typeof v.key === 'string' && v.key && v.enabled !== false) {
      map.set(v.key.trim(), String(v.value ?? ''))
    }
  }
  return map
}

/** 未解析结果：主机显示原始模板 */
function unresolvedOf(base: Omit<RequestTarget, 'targetHost' | 'targetOrigin' | 'source'>, raw: string): RequestTarget {
  return { ...base, targetHost: raw, targetOrigin: raw, source: 'unresolved' }
}

/** 解析每条请求的实际访问目标（顺序与输入一致，不做去重） */
export function resolveRequestTargets(items: TargetInputItem[], envVars: TargetEnvVar[]): RequestTarget[] {
  const vars = envLookup(envVars)
  return (items ?? []).map((it) => {
    const method = String(it.method ?? '').toUpperCase()
    const base = {
      id: String(it.id ?? ''),
      name: String(it.name ?? ''),
      method,
      methodIsWrite: WRITE_METHODS.has(method),
    }
    const raw = String(it.url ?? '').trim()
    if (!raw) return unresolvedOf(base, '（未填写 URL）')

    // 1) 绝对地址：协议开头 → 固定地址
    if (/^[a-z][a-z0-9+.-]*:\/\//i.test(raw)) {
      // 主机段仍含未解析模板时先按 unresolved 复核：
      // WHATWG URL 会把 {{host}} 中的大括号编码为 %7B/%7D 并成功解析，
      // 直接 new URL 无法识别占位主机，故先检查原始主机段
      const hostPart = raw.slice(raw.indexOf('://') + 3).split(/[/?#]/)[0] ?? ''
      if (hostPart.includes('{{')) return unresolvedOf(base, raw)
      const host = hostOf(raw)
      if (host) return { ...base, targetHost: host, targetOrigin: originOf(raw) ?? raw, source: 'fixed' }
      // 协议后主机段缺失等无法解析形态
      return unresolvedOf(base, raw)
    }

    // 2) {{baseUrl}} 前缀 → 环境基址
    const baseUrlMatch = /^\{\{\s*baseUrl\s*\}\}/i.exec(raw)
    if (baseUrlMatch) {
      const bv = vars.get('baseUrl')
      if (!bv) return unresolvedOf(base, raw)
      const joined = joinBase(bv, raw.slice(baseUrlMatch[0].length))
      const host = hostOf(joined)
      if (host) return { ...base, targetHost: host, targetOrigin: originOf(joined) ?? raw, source: 'env' }
      return unresolvedOf(base, raw)
    }

    // 3) 其他 {{var}} 开头（主机来自其他变量，如 {{apiHost}}）
    const varMatch = /^\{\{\s*([^{}]+?)\s*\}\}/.exec(raw)
    if (varMatch) {
      const vv = vars.get(varMatch[1] ?? '')
      if (vv) {
        const joined = joinBase(vv, raw.slice(varMatch[0].length))
        const host = hostOf(joined)
        if (host) return { ...base, targetHost: host, targetOrigin: originOf(joined) ?? raw, source: 'env' }
      }
      return unresolvedOf(base, raw)
    }

    // 4) 既无协议也无占位符（如裸主机或残留相对路径）：主机无法确定，按未解析复核
    return unresolvedOf(base, raw)
  })
}

/** 按 targetOrigin 分组的展示组（保持首次出现顺序） */
export interface TargetGroup {
  origin: string
  host: string
  source: TargetSource
  /** 组内请求数（同一接口在场景中重复出现会分别计数） */
  total: number
  writes: number
  reads: number
  /** 去重后的方法列表（保持出现顺序） */
  methods: string[]
  /** 组内请求名（含方法，供展开清单） */
  items: { name: string; method: string; write: boolean }[]
}

/** 把解析结果按 origin 分组（纯展示聚合） */
export function groupTargets(targets: RequestTarget[]): TargetGroup[] {
  const groups: TargetGroup[] = []
  const byOrigin = new Map<string, TargetGroup>()
  for (const t of targets) {
    let g = byOrigin.get(t.targetOrigin)
    if (!g) {
      g = {
        origin: t.targetOrigin,
        host: t.targetHost,
        source: t.source,
        total: 0,
        writes: 0,
        reads: 0,
        methods: [],
        items: [],
      }
      byOrigin.set(t.targetOrigin, g)
      groups.push(g)
    }
    g.total += 1
    if (t.methodIsWrite) g.writes += 1
    else g.reads += 1
    if (!g.methods.includes(t.method)) g.methods.push(t.method)
    g.items.push({ name: t.name, method: t.method, write: t.methodIsWrite })
  }
  return groups
}
