/**
 * 宽松 JSON 解析（展示层共用）：
 * - 支持对象/数组文本，也支持被二次编码的 JSON 字符串（如 SSE data 或接口返回的 JSON 字符串）；
 * - 非结构化文本（含 `[DONE]`、普通文本）返回 ok:false，由调用方回退纯文本展示。
 */
export interface JsonParseResult {
  ok: boolean
  value?: unknown
}

export function parseJsonLoose(input: unknown, maxDepth = 2): JsonParseResult {
  if (typeof input !== 'string') {
    return input === undefined ? { ok: false } : { ok: true, value: input }
  }
  let value: unknown = input.trim()
  let parsed = false
  for (let depth = 0; depth < maxDepth; depth++) {
    if (typeof value !== 'string') break
    const text = value.trim()
    if (!text) return { ok: false }
    const first = text[0]
    // 仅对看起来是结构化 JSON 的文本尝试解析；数字/布尔/裸文本按原文展示
    if (first !== '{' && first !== '[' && first !== '"') {
      return parsed ? { ok: true, value } : { ok: false }
    }
    try {
      value = JSON.parse(text) as unknown
      parsed = true
    } catch {
      return parsed ? { ok: true, value } : { ok: false }
    }
  }
  return parsed ? { ok: true, value } : { ok: false }
}

/** 值的一行摘要（帧列表 / 预览用） */
export function compactPreview(value: unknown, max = 160): string {
  let text: string
  try {
    text = typeof value === 'string' ? value : (JSON.stringify(value) ?? String(value))
  } catch {
    text = String(value)
  }
  text = text.replace(/\s+/g, ' ').trim()
  return text.length > max ? text.slice(0, max) + '…' : text
}

/** 混合文本片段：纯文本 或 可解析的 JSON 值（用于脚本日志等行内 JSON 展示） */
export interface JsonTextPart {
  text?: string
  json?: unknown
}

function findJsonStart(text: string, from: number): number {
  for (let i = from; i < text.length; i++) {
    const c = text[i]
    if (c === '{' || c === '[') return i
  }
  return -1
}

/** 从 start 处的 { / [ 起做括号配对（忽略字符串内的括号），返回闭合位置；失败返回 -1 */
function matchJsonEnd(text: string, start: number): number {
  const stack: string[] = []
  let inString = false
  let escaped = false
  for (let i = start; i < text.length; i++) {
    const c = text[i]
    if (inString) {
      if (escaped) escaped = false
      else if (c === '\\') escaped = true
      else if (c === '"') inString = false
      continue
    }
    if (c === '"') {
      inString = true
      continue
    }
    if (c === '{' || c === '[') stack.push(c === '{' ? '}' : ']')
    else if (c === '}' || c === ']') {
      if (stack.pop() !== c) return -1
      if (!stack.length) return i
    }
  }
  return -1
}

/**
 * 把混合文本拆成「纯文本 + JSON 片段」：
 * 逐段定位可成功解析的 {} / [] 片段；无 JSON 片段时返回 null（调用方回退纯文本）。
 */
export function splitJsonParts(input: string, maxJsonParts = 8): JsonTextPart[] | null {
  const whole = parseJsonLoose(input)
  if (whole.ok) return [{ json: whole.value }]
  const parts: JsonTextPart[] = []
  let cursor = 0
  let search = 0
  let jsonCount = 0
  while (search < input.length && jsonCount < maxJsonParts) {
    const start = findJsonStart(input, search)
    if (start < 0) break
    const end = matchJsonEnd(input, start)
    if (end < 0) {
      search = start + 1
      continue
    }
    const parsed = parseJsonLoose(input.slice(start, end + 1))
    if (!parsed.ok) {
      search = start + 1
      continue
    }
    if (start > cursor) parts.push({ text: input.slice(cursor, start) })
    parts.push({ json: parsed.value })
    jsonCount++
    cursor = end + 1
    search = cursor
  }
  if (!jsonCount) return null
  if (cursor < input.length) parts.push({ text: input.slice(cursor) })
  return parts
}
