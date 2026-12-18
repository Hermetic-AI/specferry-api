/**
 * 在线编辑纯逻辑工具（D8–D10）：JSON 深比较、语义签名、字段差异、冲突合并与对象构造。
 * 只操作内存中的普通 JSON 对象，不读写本地集合或网络。
 */

export type JsonObject = Record<string, unknown>

export function isPlainObject(v: unknown): v is JsonObject {
  return !!v && typeof v === 'object' && !Array.isArray(v)
}

export function asObject(v: unknown): JsonObject | null {
  return isPlainObject(v) ? v : null
}

export function cloneJson<T>(v: T): T {
  return JSON.parse(JSON.stringify(v)) as T
}

export function deepEqual(a: unknown, b: unknown): boolean {
  if (a === b) return true
  if (typeof a !== typeof b) return false
  if (a === null || b === null) return false
  if (Array.isArray(a) || Array.isArray(b)) {
    if (!Array.isArray(a) || !Array.isArray(b) || a.length !== b.length) return false
    return a.every((item, index) => deepEqual(item, b[index]))
  }
  if (typeof a === 'object' && typeof b === 'object') {
    const ao = a as JsonObject
    const bo = b as JsonObject
    const ak = Object.keys(ao)
    const bk = Object.keys(bo)
    if (ak.length !== bk.length) return false
    return ak.every((key) => Object.prototype.hasOwnProperty.call(bo, key) && deepEqual(ao[key], bo[key]))
  }
  return false
}

/** 稳定 JSON 序列化：对象键排序，保证同一语义请求得到同一签名。 */
export function canonicalStringify(value: unknown): string {
  if (value === null) return 'null'
  if (Array.isArray(value)) return `[${value.map((v) => canonicalStringify(v)).join(',')}]`
  if (typeof value === 'object') {
    const obj = value as JsonObject
    const keys = Object.keys(obj)
      .filter((k) => obj[k] !== undefined)
      .sort()
    return `{${keys.map((k) => `${JSON.stringify(k)}:${canonicalStringify(obj[k])}`).join(',')}}`
  }
  return JSON.stringify(value) ?? 'null'
}

/** 轻量双 FNV-1a 摘要（仅用于本地判断请求体是否变化，不替代服务端 SHA-256）。 */
export function signatureOf(value: unknown): string {
  const text = canonicalStringify(value)
  let h1 = 0x811c9dc5
  let h2 = 0x9e3779b9
  for (let i = 0; i < text.length; i++) {
    const code = text.charCodeAt(i)
    h1 ^= code
    h1 = Math.imul(h1, 0x01000193)
    h2 = Math.imul(h2 ^ code, 0x85ebca6b)
  }
  return `${(h1 >>> 0).toString(16).padStart(8, '0')}${(h2 >>> 0).toString(16).padStart(8, '0')}:${text.length}`
}

export function uuidV4(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  const bytes = new Uint8Array(16)
  crypto.getRandomValues(bytes)
  bytes[6] = ((bytes[6] ?? 0) & 0x0f) | 0x40
  bytes[8] = ((bytes[8] ?? 0) & 0x3f) | 0x80
  const hex = Array.from(bytes, (x) => x.toString(16).padStart(2, '0')).join('')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}

export interface LeafDiff {
  path: string
  kind: 'added' | 'removed' | 'changed'
  before: unknown
  after: unknown
}

/** 扁平对象字段差异（数组按整体比较，避免索引噪音）。 */
export function diffFlat(
  before: unknown,
  after: unknown,
  prefix = '',
  out: LeafDiff[] = [],
): LeafDiff[] {
  if (deepEqual(before, after)) return out
  const beforeObj = isPlainObject(before) ? before : null
  const afterObj = isPlainObject(after) ? after : null
  if (beforeObj && afterObj) {
    const keys = Array.from(new Set([...Object.keys(beforeObj), ...Object.keys(afterObj)])).sort()
    for (const key of keys) {
      const path = prefix ? `${prefix}.${key}` : key
      const hasBefore = Object.prototype.hasOwnProperty.call(beforeObj, key)
      const hasAfter = Object.prototype.hasOwnProperty.call(afterObj, key)
      if (hasBefore && hasAfter) {
        diffFlat(beforeObj[key], afterObj[key], path, out)
      } else if (hasAfter) {
        out.push({ path, kind: 'added', before: undefined, after: afterObj[key] })
      } else {
        out.push({ path, kind: 'removed', before: beforeObj[key], after: undefined })
      }
    }
    return out
  }
  out.push({ path: prefix || '(对象)', kind: 'changed', before, after })
  return out
}

export function formatValue(v: unknown, max = 48): string {
  if (v === undefined) return '（无）'
  if (typeof v === 'string') {
    const quoted = JSON.stringify(v)
    return quoted.length > max ? quoted.slice(0, max) + '…"' : quoted
  }
  let text: string
  try {
    text = JSON.stringify(v) ?? 'null'
  } catch {
    text = String(v)
  }
  return text.length > max ? text.slice(0, max) + '…' : text
}

export function describeLeafDiff(diff: LeafDiff): string {
  if (diff.kind === 'added') return `${diff.path} = ${formatValue(diff.after)}`
  if (diff.kind === 'removed') return `${diff.path}（原 ${formatValue(diff.before)}）`
  return `${diff.path}: ${formatValue(diff.before)} → ${formatValue(diff.after)}`
}

export function summarizeDiff(before: unknown, after: unknown, max = 3): string {
  const diffs = diffFlat(before, after)
  if (!diffs.length) return '无字段变化'
  const parts = diffs.slice(0, max).map(describeLeafDiff)
  return diffs.length > max ? `${parts.join('；')} 等 ${diffs.length} 项` : parts.join('；')
}

/**
 * 冲突重定位：把「基于旧版本 base 的本地修改」合并到服务端最新对象 server 上。
 * 仅本地未改动的字段采用服务端值；本地改动过的字段保留本地值；双方都改同一字段时
 * 以本地为准（调用方必须在用户明确选择「保留我的修改」后才使用本函数）。
 */
export function mergeLocalOntoServer(
  base: JsonObject | null,
  local: JsonObject,
  server: JsonObject | null,
): JsonObject {
  if (!base || !server) return cloneJson(local)
  const result = cloneJson(server)
  const keys = Array.from(new Set([...Object.keys(base), ...Object.keys(local)]))
  for (const key of keys) {
    const hasBase = Object.prototype.hasOwnProperty.call(base, key)
    const hasLocal = Object.prototype.hasOwnProperty.call(local, key)
    if (!hasLocal) {
      if (hasBase) delete result[key]
      continue
    }
    const localValue = local[key]
    const locallyChanged = !hasBase || !deepEqual(localValue, base[key])
    if (!locallyChanged) {
      // 本地未改动该字段：以服务端最新值为准（服务端删除则保持删除）
      if (!Object.prototype.hasOwnProperty.call(server, key)) delete result[key]
      else result[key] = cloneJson(server[key])
      continue
    }
    const baseObj = hasBase && isPlainObject(base[key]) ? (base[key] as JsonObject) : null
    const serverObj = isPlainObject(server[key]) ? (server[key] as JsonObject) : null
    if (isPlainObject(localValue) && baseObj && serverObj) {
      result[key] = mergeLocalOntoServer(baseObj, localValue, serverObj)
    } else {
      result[key] = cloneJson(localValue)
    }
  }
  return result
}

/* ---------------- HTTP operation / folder 表单 ---------------- */

export const HTTP_METHODS = ['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'HEAD', 'OPTIONS'] as const

export interface OperationForm {
  method: string
  path: string
  summary: string
  description: string
  parentId: string
}

export interface FolderForm {
  name: string
  parentId: string
}

export function operationFormFrom(obj: JsonObject): OperationForm {
  const contract = asObject(obj['contract']) ?? {}
  const manual = asObject(obj['manual']) ?? {}
  const method = typeof contract['method'] === 'string' ? contract['method'].toUpperCase() : 'GET'
  const path = typeof contract['path'] === 'string' ? contract['path'] : ''
  const summary = typeof manual['summary'] === 'string' ? manual['summary'] : ''
  const description = typeof manual['description'] === 'string' ? manual['description'] : ''
  const parentId = typeof obj['parentId'] === 'string' ? obj['parentId'] : ''
  return { method, path, summary, description, parentId }
}

export function folderFormFrom(obj: JsonObject): FolderForm {
  return {
    name: typeof obj['name'] === 'string' ? obj['name'] : '',
    parentId: typeof obj['parentId'] === 'string' ? obj['parentId'] : '',
  }
}

/** 基于完整扁平对象应用 operation 编辑，保留 contract / manual 中的未知字段。 */
export function applyOperationForm(base: JsonObject, form: OperationForm): JsonObject {
  const next = cloneJson(base)
  const contract = { ...asObject(next['contract']) }
  contract['method'] = form.method.trim().toUpperCase()
  contract['path'] = form.path.trim()
  next['contract'] = contract

  const manual = { ...asObject(next['manual']) }
  if (form.summary.trim()) manual['summary'] = form.summary
  else delete manual['summary']
  if (form.description.trim()) manual['description'] = form.description
  else delete manual['description']
  if (Object.keys(manual).length) next['manual'] = manual
  else delete next['manual']

  next['parentId'] = form.parentId || null
  return next
}

export function applyFolderForm(base: JsonObject, form: FolderForm): JsonObject {
  const next = cloneJson(base)
  next['name'] = form.name.trim()
  next['parentId'] = form.parentId || null
  return next
}

export function validateOperationForm(form: OperationForm): string {
  if (!form.method.trim()) return '请求方法不能为空'
  const path = form.path.trim()
  if (!path) return '路径不能为空'
  if (!path.startsWith('/')) return '路径必须以 / 开头'
  if (/\s/.test(path)) return '路径不能包含空白字符'
  return ''
}

export function validateFolderForm(form: FolderForm, parentIsSelfOrDescendant?: (parentId: string) => boolean): string {
  if (!form.name.trim()) return '目录名称不能为空'
  if (form.parentId && parentIsSelfOrDescendant?.(form.parentId)) return '目录不能移动到自身或其子目录下'
  return ''
}

export function createOperationObject(params: {
  id: string
  parentId: string
  orderKey?: string
  form: OperationForm
  allowManual: boolean
}): JsonObject {
  const { id, parentId, form, allowManual } = params
  const method = form.method.trim().toUpperCase()
  const path = form.path.trim()
  const obj: JsonObject = {
    irVersion: 1,
    id,
    kind: 'operation',
    parentId: parentId || null,
    orderKey: params.orderKey || nextOrderKey(),
    protocol: 'http',
    contract: {
      method,
      path,
      responses: { '200': { description: 'OK' } },
    },
  }
  if (allowManual) {
    const manual: JsonObject = {}
    if (form.summary.trim()) manual['summary'] = form.summary
    if (form.description.trim()) manual['description'] = form.description
    if (Object.keys(manual).length) obj['manual'] = manual
  }
  return obj
}

export function createFolderObject(params: {
  id: string
  parentId: string
  orderKey?: string
  name: string
}): JsonObject {
  return {
    irVersion: 1,
    id: params.id,
    kind: 'folder',
    parentId: params.parentId || null,
    orderKey: params.orderKey || nextOrderKey(),
    name: params.name.trim(),
  }
}

let orderSeq = 0
export function nextOrderKey(): string {
  orderSeq += 1
  return `${Date.now().toString(36)}-${orderSeq.toString(36)}`
}

/** 提取契约路径，不解析本机变量，也不带入主机、凭据、查询值或片段。 */
export function contractPath(url: string): string {
  const path = url.trim().split(/[?#]/, 1)[0]!
    .replace(/^https?:\/\/[^/]+/i, '')
    .replace(/^\{\{[^{}]+\}\}(?=\/)/, '')
  return path.startsWith('/') && !path.startsWith('//')
    ? path.replace(/\{\{([\w.-]+)\}\}/g, '{$1}') : ''
}
