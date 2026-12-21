/**
 * 变量解析内核（纯函数，无依赖）。
 * 参考 Bruno / docs/02 §2.1：
 * - 多层作用域由低到高合并：全局 → 集合 → 环境 → 运行变量（脚本 setRun / 提取）
 * - 支持 {{var}}、{{secret:name}}（密钥命名空间独立查询 secret 标记变量，普通变量不遮蔽）
 * - 支持动态变量：{{$uuid}} {{$timestamp}} {{$isoTimestamp}} {{$randomInt}}
 * - 递归替换最多 10 层，检测循环；循环 / 超深 / 未解析均写入 unresolved（含引用链）
 */
export interface VarEntry {
  key: string
  value: string
  secret?: boolean
  enabled?: boolean
}

export interface VarLayer {
  /** 来源标签（用于来源链 / 预览） */
  label: string
  vars: VarEntry[] | Record<string, string>
}

export interface UsedVar {
  name: string
  value: string
  source: string
  secret: boolean
}

export interface UnresolvedVar {
  raw: string
  name: string
  /** 未解析原因：missing 未定义 / cycle 循环引用 / depth 超过最大深度 */
  reason?: 'missing' | 'cycle' | 'depth'
  /** 引用链（如 ['a', 'b', 'a']） */
  chain?: string[]
}

export interface ResolveResult {
  text: string
  unresolved: UnresolvedVar[]
  used: UsedVar[]
}

const MAX_DEPTH = 10
const VAR_RE = /\{\{\s*([^{}]+?)\s*\}\}/g

/** RFC4122 v4（crypto.randomUUID 不可用时回退） */
export function uuidV4(): string {
  try {
    if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function')
      return crypto.randomUUID()
  } catch {
    /* 回退 */
  }
  const rnd = (): number => Math.floor(Math.random() * 256)
  const b = Array.from({ length: 16 }, rnd)
  b[6] = ((b[6] ?? 0) & 0x0f) | 0x40
  b[8] = ((b[8] ?? 0) & 0x3f) | 0x80
  const hex = b.map((x) => x.toString(16).padStart(2, '0'))
  return (
    hex.slice(0, 4).join('') +
    '-' +
    hex.slice(4, 6).join('') +
    '-' +
    hex.slice(6, 8).join('') +
    '-' +
    hex.slice(8, 10).join('') +
    '-' +
    hex.slice(10, 16).join('')
  )
}

/** 动态变量求值（每次调用产生新值；同一请求内由调用方缓存） */
export function dynamicValue(name: string): string | null {
  switch (name) {
    case '$uuid':
      return uuidV4()
    case '$timestamp':
      return String(Math.floor(Date.now() / 1000))
    case '$isoTimestamp':
      return new Date().toISOString()
    case '$randomInt':
      return String(Math.floor(Math.random() * 1000))
    case '$randomString':
      return Math.random().toString(36).slice(2, 10)
    default:
      return null
  }
}

/** 判断是否为动态变量名（$ 前缀） */
export function isDynamicName(name: string): boolean {
  return name.startsWith('$')
}

interface VarRecord {
  value: string
  source: string
  secret: boolean
}

/**
 * 扁平化作用域层：同时维护普通命名空间与密钥命名空间。
 * - normal：所有启用变量（后者覆盖前者，含 secret 变量，供 {{name}} 使用）
 * - secret：仅 secret 标记变量（供 {{secret:name}} 使用，不受普通变量遮蔽）
 */
function buildMaps(layers: VarLayer[]): {
  normal: Map<string, VarRecord>
  secret: Map<string, VarRecord>
} {
  const normal = new Map<string, VarRecord>()
  const secret = new Map<string, VarRecord>()
  for (const layer of layers) {
    if (Array.isArray(layer.vars)) {
      for (const row of layer.vars) {
        if (!row || !row.key || row.enabled === false) continue
        const rec: VarRecord = {
          value: String(row.value ?? ''),
          source: layer.label,
          secret: !!row.secret,
        }
        normal.set(row.key, rec)
        if (rec.secret) secret.set(row.key, rec)
      }
    } else {
      for (const [k, v] of Object.entries(layer.vars)) {
        if (!k) continue
        const rec: VarRecord = { value: String(v ?? ''), source: layer.label, secret: false }
        normal.set(k, rec)
      }
    }
  }
  return { normal, secret }
}

/**
 * 解析字符串中的 {{变量}}。
 * - 密钥语法 {{secret:name}} 只在 secret 命名空间查询，普通变量不会遮蔽
 * - 动态变量 {{$uuid}} 可注入一次执行共用的求值器
 * - 未解析 / 循环 / 超深变量原样保留占位符，并写入 unresolved（含 chain）
 */
export function resolveVars(
  input: string,
  layers: VarLayer[],
  dynamic = dynamicValue,
): ResolveResult {
  if (input === null || input === undefined) {
    return { text: '', unresolved: [], used: [] }
  }
  const text = String(input)
  if (!text.includes('{{')) return { text, unresolved: [], used: [] }
  const maps = buildMaps(layers)
  const unresolved: UnresolvedVar[] = []
  const used: UsedVar[] = []
  const seenUnresolved = new Set<string>()
  const usedSig = new Set<string>()

  const record = (name: string, value: string, source: string, secret: boolean): void => {
    const sig = name + '\u0000' + source + '\u0000' + (secret ? '1' : '0')
    if (usedSig.has(sig)) return
    usedSig.add(sig)
    used.push({ name, value, source, secret })
  }

  const report = (raw: string, name: string, reason: UnresolvedVar['reason'], chain?: string[]): void => {
    const sig = raw + '\u0000' + reason + '\u0000' + (chain?.join('>') ?? '')
    if (seenUnresolved.has(sig)) return
    seenUnresolved.add(sig)
    unresolved.push({ raw, name, reason, chain })
  }

  const resolveOnce = (
    src: string,
    depth: number,
    stack: string[],
  ): string =>
    src.replace(VAR_RE, (raw, rawName: string) => {
      const name = String(rawName).trim()
      if (!name) return raw
      if (isDynamicName(name)) {
        const v = dynamic(name)
        if (v === null) {
          report(raw, name, 'missing')
          return raw
        }
        record(name, v, '动态变量', false)
        return v
      }
      let lookup = name
      let wantSecret = false
      if (name.startsWith('secret:')) {
        lookup = name.slice('secret:'.length).trim()
        wantSecret = true
      }
      const hit = wantSecret ? maps.secret.get(lookup) : maps.normal.get(lookup)
      if (!hit) {
        report(raw, lookup, 'missing')
        return raw
      }
      record(lookup, hit.value, hit.source, hit.secret)
      if (stack.includes(lookup)) {
        // 循环引用：保留占位符并报告引用链
        report(raw, lookup, 'cycle', [...stack, lookup])
        return raw
      }
      if (depth >= MAX_DEPTH) {
        report(raw, lookup, 'depth', [...stack, lookup])
        return raw
      }
      if (!hit.value.includes('{{')) return hit.value
      return resolveOnce(hit.value, depth + 1, [...stack, lookup])
    })

  const out = resolveOnce(text, 0, [])
  return { text: out, unresolved, used }
}

/** 以简单键值映射解析（兼容旧 resolve 调用） */
export function resolveWithMap(
  input: string,
  vars: Record<string, string>,
  label = '变量',
): string {
  return resolveVars(input, [{ label, vars }]).text
}

/** 将环境变量 / 表格式行转换为 VarEntry[] 的便捷方法 */
export function toVarEntries(rows: [string, string, unknown?, unknown?, boolean?][]): VarEntry[] {
  return rows
    .filter((r) => r[0])
    .map((r) => ({ key: r[0], value: r[1] ?? '', enabled: !r[4] }))
}
