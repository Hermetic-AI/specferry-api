/**
 * 简单 JSONPath 解析 / 取值 / 路径格式化（纯函数）。
 * 支持：$.a.b、a.b、items[0].price、['a.b']、["a.b"]、转义引号、'*' 跳过段。
 * 不支持：递归 ..、过滤器 [?()]、切片等复杂语法（解析失败返回 null）。
 */
export type JsonPathSegment = string | number

export function parseJsonPath(path: string): JsonPathSegment[] | null {
  const src = String(path ?? '').trim()
  if (!src) return []
  if (src === '$') return []
  let i = 0
  if (src[i] === '$') i++
  const segs: JsonPathSegment[] = []
  while (i < src.length) {
    const ch = src[i]!
    if (ch === '.') {
      i++
      if (i >= src.length) return null
      if (src[i] === '.') return null // 递归下降不支持
      continue
    }
    if (ch === '[') {
      i++
      if (i >= src.length) return null
      const q = src[i]
      if (q === '"' || q === "'") {
        i++
        let key = ''
        let closed = false
        while (i < src.length) {
          const c = src[i]!
          if (c === '\\') {
            const nx = src[i + 1]
            if (nx === undefined) return null
            key += nx === 'n' ? '\n' : nx === 't' ? '\t' : nx
            i += 2
            continue
          }
          if (c === q) {
            i++
            closed = true
            break
          }
          key += c
          i++
        }
        if (!closed || src[i] !== ']') return null
        i++
        segs.push(key)
      } else {
        const start = i
        while (i < src.length && src[i] !== ']') i++
        if (src[i] !== ']') return null
        const raw = src.slice(start, i).trim()
        i++
        if (raw === '*') segs.push('*')
        else if (/^-?\d+$/.test(raw)) segs.push(Number(raw))
        else if (
          (raw.startsWith('"') && raw.endsWith('"')) ||
          (raw.startsWith("'") && raw.endsWith("'"))
        ) {
          const inner = raw.slice(1, -1)
          if (inner === '*') segs.push('*')
          else segs.push(inner)
        } else if (raw) return null
        else return null
      }
      continue
    }
    if (ch === ']') return null
    // 裸键（到 . 或 [ 为止）
    const start = i
    while (i < src.length && src[i] !== '.' && src[i] !== '[') i++
    const key = src.slice(start, i)
    if (key) segs.push(key)
    else if (i < src.length) return null
  }
  return segs
}

export function getByJsonPath(data: unknown, path: string): unknown {
  const segs = parseJsonPath(path)
  if (segs === null) return undefined
  let cur: unknown = data
  for (const seg of segs) {
    if (cur === null || cur === undefined) return undefined
    if (seg === '*') continue
    if (Array.isArray(cur)) {
      const idx = typeof seg === 'number' ? seg : Number(seg)
      if (!Number.isInteger(idx)) {
        cur = (cur as unknown as Record<string, unknown>)[String(seg)]
      } else cur = cur[idx]
    } else if (typeof cur === 'object') {
      cur = (cur as Record<string, unknown>)[String(seg)]
    } else return undefined
  }
  return cur
}

const SAFE_KEY = /^[A-Za-z_$][A-Za-z0-9_$]*$/

/** 将路径段格式化为可再次解析的 JSONPath（含点号 / 引号 / 空格的键用 ['...'] 转义） */
export function formatJsonPath(segs: JsonPathSegment[], withRoot = true): string {
  let out = withRoot ? '$' : ''
  for (const seg of segs) {
    if (typeof seg === 'number') {
      out += `[${seg}]`
    } else if (SAFE_KEY.test(seg)) {
      out += out ? '.' + seg : seg
    } else {
      const escaped = seg.replaceAll('\\', '\\\\').replaceAll("'", "\\'")
      out += `['${escaped}']`
    }
  }
  return out || '$'
}
