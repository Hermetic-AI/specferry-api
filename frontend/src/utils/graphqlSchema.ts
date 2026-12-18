/**
 * GraphQL 本地 Schema 解析（离线，无网络依赖）：
 * - 支持 SDL 文本（type / input / interface / enum / scalar / union）与 introspection JSON
 * - 提供类型 / 字段 / 参数检索与查询字段校验（未知字段提示）
 */

export interface GqlArg {
  name: string
  type: string
}

export interface GqlField {
  name: string
  args: GqlArg[]
  type: string
  description?: string
}

export interface GqlType {
  name: string
  kind: 'type' | 'input' | 'enum' | 'interface' | 'scalar' | 'union'
  fields: GqlField[]
  values?: string[]
  description?: string
}

export interface GqlSchema {
  types: GqlType[]
  byName: Record<string, GqlType>
  source: 'sdl' | 'introspection'
}

/** 去掉类型外层的 NonNull / List 包装，取基础类型名 */
export function baseTypeName(type: string): string {
  return String(type ?? '')
    .replace(/[[\]!\s]/g, '')
    .trim()
}

function stripDescriptions(sdl: string): string {
  return sdl
    .replace(/"""[\s\S]*?"""/g, '')
    .replace(/"(?:\\.|[^"\\])*"/g, '""')
    .replace(/#[^\n]*/g, '')
}

/** 从 start（指向 {）开始找到匹配的右花括号（考虑嵌套与字符串） */
function matchBrace(src: string, start: number): number {
  let depth = 0
  for (let i = start; i < src.length; i++) {
    const c = src[i]
    if (c === '{') depth++
    else if (c === '}') {
      depth--
      if (depth === 0) return i
    }
  }
  return -1
}

function splitTopLevel(src: string, sep: string): string[] {
  const out: string[] = []
  let depth = 0
  let cur = ''
  for (const c of src) {
    if (c === '(' || c === '[' || c === '{') depth++
    else if (c === ')' || c === ']' || c === '}') depth--
    if (c === sep && depth === 0) {
      out.push(cur)
      cur = ''
    } else cur += c
  }
  if (cur.trim()) out.push(cur)
  return out
}

function parseArgs(raw: string): GqlArg[] {
  return splitTopLevel(raw, ',')
    .map((s) => s.trim())
    .filter(Boolean)
    .map((s) => {
      const m = s.match(/^(\w+)\s*:\s*(.+)$/)
      if (!m) return { name: s.split(/[:\s]/)[0] ?? s, type: '' }
      return { name: m[1]!, type: m[2]!.replace(/\s*=\s*[\s\S]*$/, '').trim() }
    })
}

function parseFieldLine(line: string): GqlField | null {
  const t = line.trim()
  if (!t || t.startsWith('@')) return null
  const m = t.match(/^(\w+)\s*(?:\(([\s\S]*)\))?\s*:\s*(.+)$/)
  if (!m) return null
  return {
    name: m[1]!,
    args: m[2] ? parseArgs(m[2]) : [],
    type: m[3]!.replace(/@\w+[\s\S]*$/, '').trim(),
  }
}

function parseSdl(text: string): GqlSchema {
  const src = stripDescriptions(text)
  const types: GqlType[] = []
  const re = /\b(type|input|interface|enum|scalar|union)\s+([A-Za-z_]\w*)/g
  let m: RegExpExecArray | null
  while ((m = re.exec(src))) {
    const kw = m[1] as 'type' | 'input' | 'interface' | 'enum' | 'scalar' | 'union'
    const name = m[2]!
    const kind: GqlType['kind'] =
      kw === 'input' ? 'input' : kw === 'interface' ? 'interface' : kw === 'enum' ? 'enum' : kw === 'scalar' ? 'scalar' : kw === 'union' ? 'union' : 'type'
    if (kw === 'scalar') {
      types.push({ name, kind, fields: [] })
      continue
    }
    if (kw === 'union') {
      const lineEnd = src.indexOf('\n', re.lastIndex)
      const seg = src.slice(re.lastIndex, lineEnd < 0 ? src.length : lineEnd)
      const members = seg
        .split('=')
        .slice(1)
        .join('=')
        .split('|')
        .map((s) => s.trim())
        .filter(Boolean)
      types.push({ name, kind, fields: members.map((n) => ({ name: n, args: [], type: n })) })
      continue
    }
    const braceStart = src.indexOf('{', re.lastIndex)
    if (braceStart < 0) continue
    // 防止跨到下一条定义：中间出现另一个定义关键字则说明本条没有块体
    const between = src.slice(re.lastIndex, braceStart)
    if (/\b(type|input|interface|enum|scalar|union)\s+[A-Za-z_]/.test(between)) continue
    const braceEnd = matchBrace(src, braceStart)
    if (braceEnd < 0) continue
    const body = src.slice(braceStart + 1, braceEnd)
    re.lastIndex = braceEnd + 1
    if (kind === 'enum') {
      const values = body
        .split(/[\s,]+/)
        .map((s) => s.trim())
        .filter((s) => s && !s.startsWith('@'))
      types.push({ name, kind, fields: [], values })
      continue
    }
    // 把参数括号里的换行折叠，按行解析字段
    const lines: string[] = []
    let cur = ''
    let depth = 0
    for (const ch of body) {
      if (ch === '(') depth++
      else if (ch === ')') depth = Math.max(0, depth - 1)
      if (ch === '\n' && depth === 0) {
        if (cur.trim()) lines.push(cur)
        cur = ''
      } else cur += ch
    }
    if (cur.trim()) lines.push(cur)
    const fields: GqlField[] = []
    for (const line of lines) {
      const f = parseFieldLine(line)
      if (f) fields.push(f)
    }
    types.push({ name, kind, fields })
  }
  const byName: Record<string, GqlType> = {}
  for (const t of types) byName[t.name] = t
  return { types, byName, source: 'sdl' }
}

function introspectionTypeName(t: unknown): string {
  if (!t || typeof t !== 'object') return ''
  const o = t as Record<string, unknown>
  if (o.kind === 'NON_NULL') return introspectionTypeName(o.ofType) + '!'
  if (o.kind === 'LIST') return '[' + introspectionTypeName(o.ofType) + ']'
  return typeof o.name === 'string' ? o.name : ''
}

function parseIntrospection(root: Record<string, unknown>): GqlSchema {
  const schema = (root.__schema ?? (root.data as Record<string, unknown> | undefined)?.__schema) as
    | Record<string, unknown>
    | undefined
  const rawTypes = Array.isArray(schema?.types) ? (schema!.types as Record<string, unknown>[]) : []
  const types: GqlType[] = []
  for (const t of rawTypes) {
    const name = typeof t.name === 'string' ? t.name : ''
    if (!name || name.startsWith('__')) continue
    const k = String(t.kind ?? 'OBJECT')
    const kind: GqlType['kind'] =
      k === 'INPUT_OBJECT' ? 'input' : k === 'INTERFACE' ? 'interface' : k === 'ENUM' ? 'enum' : k === 'SCALAR' ? 'scalar' : k === 'UNION' ? 'union' : 'type'
    const fields: GqlField[] = []
    if (Array.isArray(t.fields))
      for (const f of t.fields as Record<string, unknown>[]) {
        fields.push({
          name: String(f.name ?? ''),
          type: introspectionTypeName(f.type),
          args: Array.isArray(f.args)
            ? (f.args as Record<string, unknown>[]).map((a) => ({
                name: String(a.name ?? ''),
                type: introspectionTypeName(a.type),
              }))
            : [],
          description: typeof f.description === 'string' ? f.description : undefined,
        })
      }
    const values = Array.isArray(t.enumValues)
      ? (t.enumValues as Record<string, unknown>[]).map((v) => String(v.name ?? ''))
      : undefined
    types.push({
      name,
      kind,
      fields,
      values,
      description: typeof t.description === 'string' ? t.description : undefined,
    })
  }
  const byName: Record<string, GqlType> = {}
  for (const t of types) byName[t.name] = t
  return { types, byName, source: 'introspection' }
}

/** 解析本地 Schema（SDL 或 introspection JSON） */
export function parseGraphqlSchema(text: string): { schema?: GqlSchema; error?: string } {
  const raw = String(text ?? '').trim()
  if (!raw) return { error: 'Schema 内容为空' }
  if (raw.startsWith('{') || raw.startsWith('[')) {
    try {
      const json = JSON.parse(raw) as unknown
      if (!json || typeof json !== 'object') return { error: 'introspection JSON 根节点应为对象' }
      const schema = parseIntrospection(json as Record<string, unknown>)
      if (!schema.types.length) return { error: 'introspection JSON 中没有可用类型' }
      return { schema }
    } catch (e) {
      return { error: 'introspection JSON 解析失败：' + (e instanceof Error ? e.message : String(e)) }
    }
  }
  const schema = parseSdl(raw)
  if (!schema.types.length) return { error: '未识别到 GraphQL 类型定义（需 type / input / enum 等 SDL 语法）' }
  return { schema }
}

export interface SchemaHit {
  typeName: string
  kind: GqlType['kind']
  field?: GqlField
}

/** 按类型 / 字段 / 参数名检索（不区分大小写） */
export function searchSchema(schema: GqlSchema | null, query: string): SchemaHit[] {
  if (!schema) return []
  const q = query.trim().toLowerCase()
  const hits: SchemaHit[] = []
  for (const t of schema.types) {
    if (!q || t.name.toLowerCase().includes(q)) hits.push({ typeName: t.name, kind: t.kind })
    if (t.fields.length) {
      for (const f of t.fields) {
        const inField =
          !q ||
          f.name.toLowerCase().includes(q) ||
          f.type.toLowerCase().includes(q) ||
          f.args.some((a) => a.name.toLowerCase().includes(q))
        if (inField && (q || t.kind !== 'type' || t.name === 'Query' || t.name === 'Mutation'))
          hits.push({ typeName: t.name, kind: t.kind, field: f })
      }
    }
  }
  return hits.slice(0, 200)
}

/** 查询根类型名推断：query/mutation/subscription，无关键字默认 query */
function rootTypeName(query: string): string {
  const m = query.match(/\b(mutation|subscription|query)\b/)
  if (!m) return 'Query'
  return m[1]!.charAt(0).toUpperCase() + m[1]!.slice(1)
}

/** 校验 GraphQL 查询中的字段名（按 schema 提示未知字段路径） */
export function validateGqlQuery(schema: GqlSchema | null, query: string): string[] {
  if (!schema) return []
  const errors: string[] = []
  const src = stripDescriptions(query)
  let i = 0
  const skipWs = (): void => {
    while (i < src.length && /[\s,]/.test(src[i]!)) i++
  }
  const ident = (): string => {
    let s = ''
    while (i < src.length && /[A-Za-z0-9_$]/.test(src[i]!)) s += src[i++]
    return s
  }
  const skipParens = (): void => {
    if (src[i] !== '(') return
    let depth = 0
    while (i < src.length) {
      if (src[i] === '(') depth++
      else if (src[i] === ')') {
        depth--
        if (depth === 0) {
          i++
          return
        }
      }
      i++
    }
  }
  const parseSelection = (typeName: string | null, path: string): void => {
    if (i >= src.length) return
    if (src[i] !== '{') return
    i++
    while (i < src.length) {
      skipWs()
      if (i >= src.length) break
      if (src[i] === '}') {
        i++
        return
      }
      if (src[i] === '.') {
        // fragment 展开（...F / ... on Type）：跳过展开名，与 fragment 定义同语义不校验内部字段；
        // 内联片段按声明类型校验其选择集（类型未知时不校验，避免级联误报）。
        while (i < src.length && src[i] === '.') i++
        skipWs()
        const fragName = ident()
        skipParens()
        if (fragName === 'on') {
          skipWs()
          const onType = ident()
          skipWs()
          if (src[i] === '{') parseSelection(schema.byName[onType] ? onType : null, path)
        }
        continue
      }
      if (src[i] === '@') {
        i++
        ident()
        skipParens()
        continue
      }
      const name = ident()
      if (!name) {
        i++
        continue
      }
      skipParens()
      if (src[i] === ':') {
        // 别名
        i++
        skipWs()
        const real = ident()
        skipParens()
        const field = typeName ? schema.byName[typeName]?.fields.find((f) => f.name === real) : undefined
        if (typeName && !field) errors.push(`${path}${real}`)
        skipWs()
        if (src[i] === '{') parseSelection(field ? baseTypeName(field.type) : null, `${path}${real}.`)
        continue
      }
      const field = typeName ? schema.byName[typeName]?.fields.find((f) => f.name === name) : undefined
      if (typeName && !field) errors.push(`${path}${name}`)
      skipWs()
      if (src[i] === '{') parseSelection(field ? baseTypeName(field.type) : null, `${path}${name}.`)
    }
  }
  while (i < src.length) {
    skipWs()
    if (i >= src.length) break
    if (src[i] === '{') {
      parseSelection(rootTypeName(src), '')
      continue
    }
    const word = ident()
    if (!word) {
      i++
      continue
    }
    if (word === 'fragment') {
      // 跳过 fragment 定义体（简化：不校验 fragment 内部字段）
      skipWs()
      ident()
      skipWs()
      if (ident() === 'on') {
        skipWs()
        ident()
      }
      skipParens()
      skipWs()
      if (src[i] === '{') {
        let depth = 0
        while (i < src.length) {
          if (src[i] === '{') depth++
          else if (src[i] === '}') {
            depth--
            if (depth === 0) {
              i++
              break
            }
          }
          i++
        }
      }
      continue
    }
    if (word === 'query' || word === 'mutation' || word === 'subscription') {
      skipWs()
      ident()
      skipWs()
      skipParens()
      continue
    }
  }
  return [...new Set(errors)]
}
