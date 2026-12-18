/**
 * 同步对象的三方合并与摘要工具（与服务端 core:model ObjectDigest / CanonicalJson 同口径）。
 *
 * - 对象为「扁平 IR 对象」：外层 irVersion/id/kind/parentId/orderKey 与 payload 平铺；
 * - 对象摘要 = sha256(canonical(对象去掉运行期易变字段 runtime/cursor/gitSha/ui))；
 * - 根摘要 = sha256(canonical(按 id 升序的 [id, digest] 数组))；
 * - 墓碑摘要 = sha256(canonical({"deleted":true}))；空根 = sha256("[]")。
 *
 * 三方合并以稳定对象 ID + 对象摘要为基准，按字段深度合并（保留未知字段）；
 * 双方同时修改同一字段、删除与修改冲突、双方新增同一对象、无稳定键数组冲突等
 * 生成冲突清单，由用户选择 kept_local / kept_remote / manual 后再落地。
 */

export type JsonRecord = Record<string, unknown>
export type ObjectMap = Record<string, JsonRecord>

export type ConflictResolution = 'kept_local' | 'kept_remote' | 'manual'

export type ConflictReason =
  | 'modify-modify'
  | 'delete-modify'
  | 'modify-delete'
  | 'add-add'
  | 'type-conflict'
  | 'array-conflict'

export interface MergeConflict {
  /** 冲突唯一键：`${objectId}#${pointer}` */
  key: string
  objectId: string
  /** JSON Pointer（'' 表示整个对象） */
  pointer: string
  reason: ConflictReason
  /** 缺失（undefined / 属性不存在）表示该侧已删除该字段或对象 */
  baseValue?: unknown
  localValue?: unknown
  remoteValue?: unknown
  baseDigest: string
  localDigest: string
  remoteDigest: string
}

export interface ConflictResolutionDraft {
  resolution: ConflictResolution
  /** 仅 resolution === 'manual' 时有效；对象级冲突必须是 JSON 对象 */
  manualValue?: unknown
}

export type ConflictResolutionMap = Record<string, ConflictResolutionDraft>

export interface MergeOutcome {
  conflicts: MergeConflict[]
  /** 未解决冲突处暂以本地值占位（缺失则不带该字段/对象），由 resolveMergeConflicts 覆盖 */
  merged: ObjectMap
}

export interface ResolveOutcome {
  ok: boolean
  merged: ObjectMap
  errors: string[]
}

export interface PlanChangeLike {
  objectId: string
  kind?: string
  parentId?: string | null
  orderKey?: string | null
  deleted: boolean
  digest: string
  payload?: JsonRecord | null
}

export type ChangeItem =
  | { op: 'upsert'; object: JsonRecord; ifDigest?: string }
  | { op: 'delete'; id: string; ifDigest?: string }

export interface ServerConflictItem {
  objectId: string
  pointer: string
  baseDigest?: string
  localDigest?: string
  remoteDigest?: string
  resolution: ConflictResolution
  resolver?: string
}

/* ---------------- SHA-256（同步纯 JS，浏览器/渲染进程/Node 通用） ---------------- */

const SHA256_K = new Uint32Array([
  0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
  0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
  0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
  0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
  0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
  0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
  0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
  0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
])

function rotr(x: number, n: number): number {
  return (x >>> n) | (x << (32 - n))
}

export function sha256Hex(input: string | Uint8Array): string {
  const data = typeof input === 'string' ? new TextEncoder().encode(input) : input
  const bitLenHi = Math.floor((data.length * 8) / 0x100000000)
  const bitLenLo = (data.length * 8) >>> 0
  const paddedLen = ((data.length + 9 + 63) >> 6) << 6
  const padded = new Uint8Array(paddedLen)
  padded.set(data)
  padded[data.length] = 0x80
  const view = new DataView(padded.buffer)
  view.setUint32(paddedLen - 8, bitLenHi, false)
  view.setUint32(paddedLen - 4, bitLenLo, false)

  const h = new Uint32Array([
    0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
  ])
  const w = new Uint32Array(64)
  for (let off = 0; off < paddedLen; off += 64) {
    for (let i = 0; i < 16; i++) w[i] = view.getUint32(off + i * 4, false)
    for (let i = 16; i < 64; i++) {
      const w15 = w[i - 15]!
      const w2 = w[i - 2]!
      const s0 = rotr(w15, 7) ^ rotr(w15, 18) ^ (w15 >>> 3)
      const s1 = rotr(w2, 17) ^ rotr(w2, 19) ^ (w2 >>> 10)
      w[i] = (w[i - 16]! + s0 + w[i - 7]! + s1) >>> 0
    }
    let a = h[0]!
    let b = h[1]!
    let c = h[2]!
    let d = h[3]!
    let e = h[4]!
    let f = h[5]!
    let g = h[6]!
    let hh = h[7]!
    for (let i = 0; i < 64; i++) {
      const s1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25)
      const ch = (e & f) ^ (~e & g)
      const temp1 = (hh + s1 + ch + SHA256_K[i]! + w[i]!) >>> 0
      const s0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22)
      const maj = (a & b) ^ (a & c) ^ (b & c)
      const temp2 = (s0 + maj) >>> 0
      hh = g
      g = f
      f = e
      e = (d + temp1) >>> 0
      d = c
      c = b
      b = a
      a = (temp1 + temp2) >>> 0
    }
    h[0] = (h[0]! + a) >>> 0
    h[1] = (h[1]! + b) >>> 0
    h[2] = (h[2]! + c) >>> 0
    h[3] = (h[3]! + d) >>> 0
    h[4] = (h[4]! + e) >>> 0
    h[5] = (h[5]! + f) >>> 0
    h[6] = (h[6]! + g) >>> 0
    h[7] = (h[7]! + hh) >>> 0
  }
  let out = ''
  for (let i = 0; i < 8; i++) out += h[i]!.toString(16).padStart(8, '0')
  return out
}

/* ---------------- 规范化 JSON 与摘要 ---------------- */

export function canonicalJson(value: unknown): string {
  if (value === null) return 'null'
  if (value === undefined) return 'null'
  const type = typeof value
  if (type === 'boolean') return value ? 'true' : 'false'
  if (type === 'number') {
    if (!Number.isFinite(value as number)) throw new Error('canonicalJson: 不支持非有限数字')
    return JSON.stringify(value)
  }
  if (type === 'string') return JSON.stringify(value)
  if (Array.isArray(value)) {
    return '[' + value.map((item) => (item === undefined ? 'null' : canonicalJson(item))).join(',') + ']'
  }
  if (type === 'object') {
    const record = value as Record<string, unknown>
    const keys = Object.keys(record)
      .filter((key) => record[key] !== undefined)
      .sort()
    return '{' + keys.map((key) => JSON.stringify(key) + ':' + canonicalJson(record[key])).join(',') + '}'
  }
  throw new Error(`canonicalJson: 不支持的值类型 ${type}`)
}

const VOLATILE_KEYS = ['runtime', 'cursor', 'gitSha', 'ui'] as const

export function objectDigest(obj: JsonRecord): string {
  const node: JsonRecord = {}
  for (const [key, value] of Object.entries(obj)) {
    if ((VOLATILE_KEYS as readonly string[]).includes(key)) continue
    if (value === undefined) continue
    node[key] = value
  }
  return sha256Hex(canonicalJson(node))
}

export const TOMBSTONE_DIGEST = sha256Hex(canonicalJson({ deleted: true }))
export const EMPTY_ROOT_DIGEST = sha256Hex('[]')

export function rootDigest(objects: ObjectMap): string {
  const ids = Object.keys(objects)
    .filter((id) => objects[id] !== undefined)
    .sort()
  const entries = ids.map((id) => [id, objectDigest(objects[id] as JsonRecord)])
  return sha256Hex(canonicalJson(entries))
}

const HEX64 = /^[0-9a-f]{64}$/
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

export function isHexDigest(value: unknown): value is string {
  return typeof value === 'string' && HEX64.test(value.toLowerCase())
}

export function isUuid(value: unknown): value is string {
  return typeof value === 'string' && UUID_RE.test(value)
}

/* ---------------- 通用值工具 ---------------- */

function isPlainObject(value: unknown): value is JsonRecord {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) return false
  const proto = Object.getPrototypeOf(value)
  return proto === Object.prototype || proto === null
}

export function cloneJson<T>(value: T): T {
  if (value === null || typeof value !== 'object') return value
  if (Array.isArray(value)) return value.map((item) => cloneJson(item)) as unknown as T
  const out: Record<string, unknown> = {}
  for (const [key, val] of Object.entries(value as Record<string, unknown>)) {
    if (val === undefined) continue
    out[key] = cloneJson(val)
  }
  return out as T
}

export function cloneObjectMap(map: ObjectMap): ObjectMap {
  const out: ObjectMap = {}
  for (const [id, obj] of Object.entries(map)) {
    if (obj !== undefined) out[id] = cloneJson(obj)
  }
  return out
}

export function deepEqual(a: unknown, b: unknown): boolean {
  if (a === b) return true
  if (a === undefined || b === undefined) return false
  if (a === null || b === null) return false
  if (typeof a !== 'object' || typeof b !== 'object') return false
  if (Array.isArray(a) || Array.isArray(b)) {
    if (!Array.isArray(a) || !Array.isArray(b) || a.length !== b.length) return false
    for (let i = 0; i < a.length; i++) {
      if (!deepEqual(a[i], b[i])) return false
    }
    return true
  }
  const ra = a as Record<string, unknown>
  const rb = b as Record<string, unknown>
  const keysA = Object.keys(ra).filter((k) => ra[k] !== undefined)
  const keysB = Object.keys(rb).filter((k) => rb[k] !== undefined)
  if (keysA.length !== keysB.length) return false
  for (const key of keysA) {
    if (!Object.prototype.hasOwnProperty.call(rb, key)) return false
    if (!deepEqual(ra[key], rb[key])) return false
  }
  return true
}

function presentEqual(a: unknown, b: unknown): boolean {
  if (a === undefined || b === undefined) return a === undefined && b === undefined
  return deepEqual(a, b)
}

export function isFlatObject(value: unknown): value is JsonRecord {
  if (!isPlainObject(value)) return false
  if (value.irVersion !== 1) return false
  if (!isUuid(value.id)) return false
  if (typeof value.kind !== 'string' || !value.kind) return false
  if (typeof value.orderKey !== 'string') return false
  if (value.parentId !== null && value.parentId !== undefined && !isUuid(value.parentId)) return false
  return true
}

/* ---------------- JSON Pointer ---------------- */

function escapePointerToken(token: string): string {
  return token.replace(/~/g, '~0').replace(/\//g, '~1')
}

function unescapePointerToken(token: string): string {
  return token.replace(/~1/g, '/').replace(/~0/g, '~')
}

function parsePointer(pointer: string): string[] {
  if (!pointer) return []
  if (!pointer.startsWith('/')) throw new Error(`非法 JSON Pointer：${pointer}`)
  return pointer
    .slice(1)
    .split('/')
    .map((token) => unescapePointerToken(token))
}

/* ---------------- 计划变更应用（BASE + 差量 = THEIRS） ---------------- */

export interface ApplyPlanResult {
  ok: boolean
  map: ObjectMap
  errors: string[]
}

export function applyPlanChanges(base: ObjectMap, changes: PlanChangeLike[]): ApplyPlanResult {
  const map = cloneObjectMap(base)
  const errors: string[] = []
  for (let i = 0; i < changes.length; i++) {
    const change = changes[i]!
    const label = `changes[${i}] ${change.objectId || '(空 id)'}`
    if (!change || !isUuid(change.objectId)) {
      errors.push(`${label}：对象 ID 非法`)
      continue
    }
    if (!isHexDigest(change.digest)) {
      errors.push(`${label}：摘要不是 64 位十六进制`)
      continue
    }
    const digest = change.digest.toLowerCase()
    if (change.deleted) {
      if (digest !== TOMBSTONE_DIGEST) {
        errors.push(`${label}：删除变更摘要不是墓碑摘要`)
        continue
      }
      delete map[change.objectId]
      continue
    }
    const payload = change.payload
    if (!payload || !isPlainObject(payload)) {
      errors.push(`${label}：非删除变更缺少对象 payload`)
      continue
    }
    if (!isFlatObject(payload)) {
      errors.push(`${label}：payload 不是合法扁平 IR 对象`)
      continue
    }
    if (payload.id !== change.objectId) {
      errors.push(`${label}：payload.id 与 objectId 不一致`)
      continue
    }
    const actual = objectDigest(payload)
    if (actual !== digest) {
      errors.push(`${label}：payload 摘要与计划摘要不一致（期望 ${digest.slice(0, 12)}…，实际 ${actual.slice(0, 12)}…）`)
      continue
    }
    map[change.objectId] = cloneJson(payload)
  }
  return { ok: errors.length === 0, map, errors }
}

/* ---------------- 三方合并 ---------------- */

interface MergeCtx {
  objectId: string
  digests: { base: string; local: string; remote: string }
  conflicts: MergeConflict[]
}

const NO_KEYED_MERGE = Symbol('no-keyed-merge')

function pushConflict(
  ctx: MergeCtx,
  pointer: string,
  reason: ConflictReason,
  baseValue: unknown,
  localValue: unknown,
  remoteValue: unknown,
): void {
  const conflict: MergeConflict = {
    key: `${ctx.objectId}#${pointer}`,
    objectId: ctx.objectId,
    pointer,
    reason,
    baseDigest: ctx.digests.base,
    localDigest: ctx.digests.local,
    remoteDigest: ctx.digests.remote,
  }
  if (baseValue !== undefined) conflict.baseValue = cloneJson(baseValue)
  if (localValue !== undefined) conflict.localValue = cloneJson(localValue)
  if (remoteValue !== undefined) conflict.remoteValue = cloneJson(remoteValue)
  ctx.conflicts.push(conflict)
}

function stableItemKey(item: unknown): string | null {
  if (!isPlainObject(item)) return null
  const id = item.id
  if (typeof id === 'string' && id) return `id:${id}`
  if (typeof id === 'number' && Number.isFinite(id)) return `id:${id}`
  if (typeof item.in === 'string' && typeof item.name === 'string') return `in:${item.in}|name:${item.name}`
  return null
}

function keyedIndexOf(items: unknown[]): { ok: true; keys: string[]; byKey: Map<string, unknown> } | { ok: false } {
  const keys: string[] = []
  const byKey = new Map<string, unknown>()
  for (const item of items) {
    const key = stableItemKey(item)
    if (key === null || byKey.has(key)) return { ok: false }
    keys.push(key)
    byKey.set(key, item)
  }
  return { ok: true, keys, byKey }
}

function relativeOrderEqual(a: string[], b: string[]): boolean {
  const setA = new Set(a)
  const setB = new Set(b)
  const filteredA = a.filter((k) => setB.has(k))
  const filteredB = b.filter((k) => setA.has(k))
  if (filteredA.length !== filteredB.length) return false
  return filteredA.every((k, i) => k === filteredB[i])
}

function tryKeyedArrayMerge(
  base: unknown[],
  local: unknown[],
  remote: unknown[],
  pointer: string,
  ctx: MergeCtx,
): unknown | typeof NO_KEYED_MERGE {
  const bIndex = keyedIndexOf(base)
  const lIndex = keyedIndexOf(local)
  const rIndex = keyedIndexOf(remote)
  if (!bIndex.ok || !lIndex.ok || !rIndex.ok) return NO_KEYED_MERGE

  const allKeys = new Set<string>([...bIndex.keys, ...lIndex.keys, ...rIndex.keys])
  const tempConflicts: MergeConflict[] = []
  const tempCtx: MergeCtx = { ...ctx, conflicts: tempConflicts }
  const mergedByKey = new Map<string, unknown>()
  for (const key of allKeys) {
    const mergedItem = mergeValue(
      bIndex.byKey.get(key),
      lIndex.byKey.get(key),
      rIndex.byKey.get(key),
      `${pointer}/@${escapePointerToken(key)}`,
      tempCtx,
    )
    if (mergedItem !== undefined) mergedByKey.set(key, mergedItem)
  }
  if (tempConflicts.length > 0) return NO_KEYED_MERGE

  let orderKeys: string[]
  if (relativeOrderEqual(lIndex.keys, bIndex.keys)) orderKeys = [...rIndex.keys]
  else if (relativeOrderEqual(rIndex.keys, bIndex.keys)) orderKeys = [...lIndex.keys]
  else if (relativeOrderEqual(lIndex.keys, rIndex.keys)) orderKeys = [...lIndex.keys]
  else return NO_KEYED_MERGE

  const seen = new Set(orderKeys)
  for (const key of [...mergedByKey.keys()].sort()) {
    if (!seen.has(key)) orderKeys.push(key)
  }
  const out: unknown[] = []
  for (const key of orderKeys) {
    if (mergedByKey.has(key)) out.push(mergedByKey.get(key))
  }
  return out
}

function mergeValue(
  baseVal: unknown,
  localVal: unknown,
  remoteVal: unknown,
  pointer: string,
  ctx: MergeCtx,
): unknown {
  if (presentEqual(localVal, baseVal)) return cloneJson(remoteVal)
  if (presentEqual(remoteVal, baseVal)) return cloneJson(localVal)
  if (presentEqual(localVal, remoteVal)) return cloneJson(localVal)

  if (isPlainObject(baseVal) && isPlainObject(localVal) && isPlainObject(remoteVal)) {
    const out: JsonRecord = {}
    const keys: string[] = []
    const seen = new Set<string>()
    for (const source of [localVal, baseVal, remoteVal]) {
      for (const key of Object.keys(source)) {
        if (!seen.has(key)) {
          seen.add(key)
          keys.push(key)
        }
      }
    }
    for (const key of keys) {
      const child = mergeValue(
        baseVal[key],
        localVal[key],
        remoteVal[key],
        `${pointer}/${escapePointerToken(key)}`,
        ctx,
      )
      if (child !== undefined) out[key] = child
    }
    return out
  }

  if (Array.isArray(baseVal) && Array.isArray(localVal) && Array.isArray(remoteVal)) {
    const mergedArray = tryKeyedArrayMerge(baseVal, localVal, remoteVal, pointer, ctx)
    if (mergedArray !== NO_KEYED_MERGE) return mergedArray
    pushConflict(ctx, pointer, 'array-conflict', baseVal, localVal, remoteVal)
    return cloneJson(localVal)
  }

  let reason: ConflictReason = 'modify-modify'
  if (baseVal === undefined && localVal !== undefined && remoteVal !== undefined) reason = 'add-add'
  else if (localVal === undefined || remoteVal === undefined || baseVal === undefined) reason = 'delete-modify'
  else if (typeof baseVal !== typeof localVal || typeof baseVal !== typeof remoteVal) reason = 'type-conflict'
  pushConflict(ctx, pointer, reason, baseVal, localVal, remoteVal)
  return localVal === undefined ? undefined : cloneJson(localVal)
}

export function mergeObjectMaps(base: ObjectMap, local: ObjectMap, remote: ObjectMap): MergeOutcome {
  const conflicts: MergeConflict[] = []
  const merged: ObjectMap = {}
  const ids = new Set<string>([...Object.keys(base), ...Object.keys(local), ...Object.keys(remote)])
  for (const id of [...ids].sort()) {
    const b = base[id]
    const l = local[id]
    const r = remote[id]

    if (presentEqual(l, b)) {
      if (r !== undefined) merged[id] = cloneJson(r)
      continue
    }
    if (presentEqual(r, b)) {
      if (l !== undefined) merged[id] = cloneJson(l)
      continue
    }
    if (presentEqual(l, r)) {
      if (l !== undefined) merged[id] = cloneJson(l)
      continue
    }

    const digests = {
      base: b ? objectDigest(b) : TOMBSTONE_DIGEST,
      local: l ? objectDigest(l) : TOMBSTONE_DIGEST,
      remote: r ? objectDigest(r) : TOMBSTONE_DIGEST,
    }
    if (!b && l && r) {
      const ctx: MergeCtx = { objectId: id, digests, conflicts }
      pushConflict(ctx, '', 'add-add', undefined, l, r)
      merged[id] = cloneJson(l)
      continue
    }
    if (b && !l && r) {
      const ctx: MergeCtx = { objectId: id, digests, conflicts }
      pushConflict(ctx, '', 'delete-modify', b, undefined, r)
      // 占位为缺失：解决为本地/远端时由 resolveMergeConflicts 写回或删除
      continue
    }
    if (b && l && !r) {
      const ctx: MergeCtx = { objectId: id, digests, conflicts }
      pushConflict(ctx, '', 'modify-delete', b, l, undefined)
      merged[id] = cloneJson(l)
      continue
    }
    if (b && l && r) {
      const ctx: MergeCtx = { objectId: id, digests, conflicts }
      const result = mergeValue(b, l, r, '', ctx)
      if (result !== undefined) merged[id] = result as JsonRecord
      continue
    }
    // 其余情况（如 b && !l && !r）已在 presentEqual(l, r) 中处理
  }
  return { conflicts, merged }
}

function setAtPointer(root: JsonRecord, tokens: string[], present: boolean, value: unknown): string | null {
  if (tokens.length === 0) return '空路径'
  let cursor: JsonRecord = root
  for (let i = 0; i < tokens.length - 1; i++) {
    const token = tokens[i]!
    const next = cursor[token]
    if (!isPlainObject(next)) return `路径 ${tokens.slice(0, i + 1).join('/')} 不是对象`
    cursor = next
  }
  const last = tokens[tokens.length - 1]!
  if (present) cursor[last] = cloneJson(value)
  else delete cursor[last]
  return null
}

export function resolveMergeConflicts(
  preliminary: ObjectMap,
  conflicts: MergeConflict[],
  resolutions: ConflictResolutionMap,
): ResolveOutcome {
  const merged = cloneObjectMap(preliminary)
  const errors: string[] = []
  for (const conflict of conflicts) {
    const draft = resolutions[conflict.key]
    const label = `${conflict.objectId}${conflict.pointer ? ` @ ${conflict.pointer}` : '（整个对象）'}`
    if (!draft) {
      errors.push(`存在未解决冲突：${label}`)
      continue
    }
    let present = true
    let chosen: unknown
    if (draft.resolution === 'kept_local') {
      present = conflict.localValue !== undefined
      chosen = conflict.localValue
    } else if (draft.resolution === 'kept_remote') {
      present = conflict.remoteValue !== undefined
      chosen = conflict.remoteValue
    } else if (draft.resolution === 'manual') {
      present = true
      chosen = draft.manualValue
    } else {
      errors.push(`冲突处置非法：${label}`)
      continue
    }

    if (!conflict.pointer) {
      if (!present) {
        delete merged[conflict.objectId]
      } else if (isPlainObject(chosen)) {
        merged[conflict.objectId] = cloneJson(chosen)
      } else {
        errors.push(`对象级冲突的手动值必须是 JSON 对象：${label}`)
      }
      continue
    }

    let target = merged[conflict.objectId]
    if (!target) {
      // 若初步结果缺失该对象（例如对象级删除占位），尝试以远端/本地对象为基底再应用字段级冲突
      target = {}
      merged[conflict.objectId] = target
    }
    let tokens: string[]
    try {
      tokens = parsePointer(conflict.pointer)
    } catch (err) {
      errors.push(`冲突路径非法（${label}）：${err instanceof Error ? err.message : String(err)}`)
      continue
    }
    const setError = setAtPointer(target, tokens, present, chosen)
    if (setError) errors.push(`${label}：${setError}`)
  }
  return { ok: errors.length === 0, merged, errors }
}

export function toServerConflicts(
  conflicts: MergeConflict[],
  resolutions: ConflictResolutionMap,
  resolver?: string,
): ServerConflictItem[] {
  const out: ServerConflictItem[] = []
  for (const conflict of conflicts) {
    const draft = resolutions[conflict.key]
    if (!draft) continue
    const item: ServerConflictItem = {
      objectId: conflict.objectId,
      pointer: conflict.pointer,
      baseDigest: conflict.baseDigest,
      localDigest: conflict.localDigest,
      remoteDigest: conflict.remoteDigest,
      resolution: draft.resolution,
    }
    if (resolver) item.resolver = resolver
    out.push(item)
  }
  return out
}

/* ---------------- 本地合并结果相对远端差量（上传操作） ---------------- */

export function diffToRemote(merged: ObjectMap, remote: ObjectMap): ChangeItem[] {
  const changes: ChangeItem[] = []
  const ids = new Set<string>([...Object.keys(merged), ...Object.keys(remote)])
  for (const id of [...ids].sort()) {
    const m = merged[id]
    const r = remote[id]
    if (m && r) {
      if (objectDigest(m) === objectDigest(r)) continue
      changes.push({ op: 'upsert', object: cloneJson(m), ifDigest: objectDigest(r) })
    } else if (m && !r) {
      // 远端不存在（从未存在或已删除）；ifDigest 传墓碑摘要：服务端若为已删除对象则校验通过，从未存在则跳过校验
      changes.push({ op: 'upsert', object: cloneJson(m), ifDigest: TOMBSTONE_DIGEST })
    } else if (!m && r) {
      changes.push({ op: 'delete', id, ifDigest: objectDigest(r) })
    }
  }
  return changes
}

/* ---------------- 展示辅助 ---------------- */

export function conflictReasonLabel(reason: ConflictReason): string {
  switch (reason) {
    case 'modify-modify':
      return '双方修改同一字段'
    case 'delete-modify':
      return '本地删除 / 远端修改'
    case 'modify-delete':
      return '本地修改 / 远端删除'
    case 'add-add':
      return '双方各自新增同一对象'
    case 'type-conflict':
      return '字段类型冲突'
    case 'array-conflict':
      return '数组顺序或元素冲突（无稳定键）'
    default:
      return reason
  }
}

export function shortDigest(hex: string | null | undefined, len = 12): string {
  if (!hex) return '—'
  return hex.length > len ? `${hex.slice(0, len)}…` : hex
}

export function formatFlowValue(value: unknown): string {
  if (value === undefined) return '（已删除）'
  try {
    return JSON.stringify(value, null, 2)
  } catch {
    return String(value)
  }
}
