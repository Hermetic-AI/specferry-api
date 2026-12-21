import type { ExecRequest } from '@/exec/types'
import { parseJsonPath } from '@/vars/jsonpath'
export type Target = 'path' | 'query' | 'header' | 'body' | 'equals' | 'different'
export interface Binding {
  source: string
  path: string
  target: Target
  key: string
  format?: string
  cast?: 'string' | 'number' | 'boolean' | ''
}
export interface Input extends Binding {
  value: string | number | boolean
}
export interface FlowStep {
  id: string
  enabled?: boolean
  bindings?: Binding[]
}
export function normalizeBindings(raw: unknown): Binding[] {
  if (!Array.isArray(raw)) return []
  return raw.map((b) => ({
    source: typeof b?.source === 'string' ? b.source : '',
    path: typeof b?.path === 'string' ? b.path : '',
    key: typeof b?.key === 'string' ? b.key : '',
    target: b?.target,
    ...(typeof b?.format === 'string' && b.format ? { format: b.format } : {}),
    ...(['string', 'number', 'boolean'].includes(b?.cast) ? { cast: b.cast } : {}),
  }))
}
function parts(path: string) {
  const p = parseJsonPath(path)
  if (
    !path.trim() ||
    !p ||
    p.some((k) => ['*', '__proto__', 'prototype', 'constructor'].includes(String(k)))
  )
    throw Error('请填写有效的单值 JSONPath')
  return p
}
function field(value: unknown, keys: (number | string)[]): unknown {
  for (const key of keys) {
    if (!value || typeof value !== 'object' || !Object.hasOwn(value, key)) return undefined
    value = (value as Record<string, unknown>)[key]
  }
  return value
}
export function pathKeys(template: string) {
  const path = template.split(/[?#]/)[0]!.replace(/^(?:(?:https?:)?\/\/[^/]+|\{\{[^}]+\}\})/i, '')
  return path.split('/').flatMap((segment) => {
    const match = /^(?:\{\{([\w.-]+)\}\}|\{([\w.-]+)\}|:([\w.-]+))$/.exec(segment)
    return match ? [match[1] ?? match[2] ?? match[3]!] : []
  })
}
export type DebugRange = 'single' | 'to' | 'from'
export function debugScope(steps: FlowStep[], id: string, mode: DebugRange) {
  const list = steps.filter((s) => s.enabled !== false)
  const at = list.findIndex((s) => s.id === id)
  if (at < 0) return new Set<string>()
  const ids = new Set(
    list
      .filter((_, i) => (mode === 'single' ? i === at : mode === 'to' ? i <= at : i >= at))
      .map((s) => s.id),
  )
  // Only earlier enabled sources can satisfy dependencies. issue() rejects invalid references.
  for (let i = list.length - 1; i >= 0; i--) {
    const step = list[i]!
    if (ids.has(step.id)) for (const b of step.bindings ?? []) ids.add(b.source)
  }
  return ids
}
function formatSlot(b: Binding) {
  const leaf = String(parts(b.path).at(-1) ?? 'value')
  const slots = b.format?.match(/\{\{[^{}]*\}\}/g) ?? []
  if (
    !slots.length ||
    slots.some((s) => s !== '{{value}}' && s !== '{{' + leaf + '}}') ||
    /[{}\r\n]/.test(b.format!.replace(/\{\{[^{}]*\}\}/g, ''))
  )
    throw Error('模板请使用 {{value}} 或当前响应字段名')
  return b.format!
}
function convert(b: Binding, value: Input['value']): Input['value'] {
  if (b.cast === 'string') value = String(value)
  if (b.cast === 'number') {
    if (!String(value).trim() || !Number.isFinite(Number(value))) throw Error('无法转换为数字')
    value = Number(value)
  }
  if (b.cast === 'boolean') {
    if (!/^(true|false|1|0)$/i.test(String(value))) throw Error('无法转换为布尔值')
    value = /^(true|1)$/i.test(String(value))
  }
  return b.format ? formatSlot(b).replace(/\{\{[^{}]*\}\}/g, () => String(value)) : value
}
export function issue<T extends FlowStep>(steps: T[], urlOf?: (step: T) => string | undefined) {
  const seen = new Set<string>()
  for (const [i, s] of steps.entries()) {
    if (s.enabled === false) continue
    const keys = new Set<string>()
    try {
      for (const b of s.bindings ?? []) {
        if (!seen.has(b.source)) throw Error('请选择已启用且排在当前步骤之前的来源')
        parts(b.path)
        if (
          !['path', 'query', 'header', 'body', 'equals', 'different'].includes(b.target) ||
          !b.key.trim()
        )
          throw Error('请填写目标或条件值')
        if (!isCondition(b) && b.format) formatSlot(b)
        if (b.target === 'path' && urlOf && !pathKeys(urlOf(s) ?? '').includes(b.key))
          throw Error('当前接口路径中没有参数 ' + b.key)
        if (b.target === 'body' && !parts(b.key).length) throw Error('请指定请求体字段')
        if (b.target === 'path' && !/^[\w.-]+$/.test(b.key)) throw Error('路径参数名称无效')
        if (
          b.target === 'header' &&
          (!/^[a-zA-Z0-9_-]+$/.test(b.key) ||
            /^(host|content-length|transfer-encoding|connection)$/i.test(b.key))
        )
          throw Error('不支持该请求头')
        if (!['equals', 'different'].includes(b.target)) {
          const key = b.target + ':' + (b.target === 'header' ? b.key.toLowerCase() : b.key)
          if (keys.has(key)) throw Error('目标字段重复')
          keys.add(key)
        }
      }
    } catch (e) {
      return '步骤 ' + (i + 1) + ' · ' + (e as Error).message
    }
    seen.add(s.id)
  }
  return ''
}
export function resolveInputs(
  bindings: Binding[],
  outputs: Map<string, unknown>,
  maskValues?: string[],
): Input[] | null {
  const inputs: Input[] = []
  for (const b of [...bindings].sort((a, b) => Number(isCondition(b)) - Number(isCondition(a)))) {
    const value = field(outputs.get(b.source), parts(b.path))
    if (
      (typeof value !== 'string' && typeof value !== 'number' && typeof value !== 'boolean') ||
      value === ''
    )
      throw Error('上游没有可用的单值字段 ' + b.path)
    if (isCondition(b)) {
      if ((String(value) === b.key) !== (b.target === 'equals')) return null
    } else {
      const converted = convert(b, value)
      if (converted !== value) maskValues?.push(String(value))
      inputs.push({ ...b, value: converted })
    }
  }
  return inputs
}
export function isCondition(b: Binding) {
  return b.target === 'equals' || b.target === 'different'
}

// Only substitute whole path segments after the host. Never bind a scheme, host or port.
export function bindPath(template: string, inputs: Input[]) {
  const end = template.search(/[?#]/)
  const main = end < 0 ? template : template.slice(0, end)
  const base = main.match(/^(?:(?:https?:)?\/\/[^/]+|\{\{[^}]+\}\})/i)?.[0] ?? ''
  const segments = main.slice(base.length).split('/')
  for (const b of inputs.filter((x) => x.target === 'path')) {
    const idx = segments.findIndex(
      (s) => s === '{' + b.key + '}' || s === '{{' + b.key + '}}' || s === ':' + b.key,
    )
    if (idx < 0 || ['.', '..'].includes(String(b.value)))
      throw Error('找不到可绑定的路径参数或值无效')
    segments[idx] = encodeURIComponent(String(b.value))
  }
  return base + segments.join('/') + template.slice(main.length)
}
export function bindRequest(req: ExecRequest, inputs: Input[]): ExecRequest {
  const next = { ...req, headers: [...req.headers] }
  for (const { target, key, value } of inputs) {
    if (target === 'query') {
      const u = new URL(next.url)
      u.searchParams.set(key, String(value))
      next.url = u.toString()
    } else if (target === 'header') {
      if (/[\r\n]/.test(String(value))) throw Error('请求头不能换行')
      next.headers = next.headers.filter((h) => h[0].toLowerCase() !== key.toLowerCase())
      next.headers.push([key, String(value)])
    } else if (target === 'body') {
      if (req.bodyFields?.length || req.binaryFilePath || req.binaryBase64)
        throw Error('只支持 JSON 请求体')
      const payload = JSON.parse(next.body || '{}')
      const keys = parts(key),
        last = keys.pop()
      const parent = field(payload, keys)
      if (
        last === undefined ||
        !parent ||
        typeof parent !== 'object' ||
        (Array.isArray(parent) && (typeof last !== 'number' || last < 0 || last >= parent.length))
      )
        throw Error('找不到请求体字段的父节点')
      ;(parent as Record<string, unknown>)[last] = value
      next.body = JSON.stringify(payload)
      if (!next.headers.some(([name]) => name.toLowerCase() === 'content-type'))
        next.headers.push(['Content-Type', 'application/json'])
    }
  }
  return next
}
