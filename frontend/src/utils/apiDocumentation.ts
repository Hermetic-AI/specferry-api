import type { ApiItem } from '@/mocks/apis'
import { maskText } from '@/vars/mask'

export interface DocField {
  name: string
  type: string
  depth: number
  required: boolean
  description: string
  example?: string
}

export interface DocSection {
  title: string
  description?: string
  fields: DocField[]
}

export interface PublicDoc {
  name: string
  method: string
  path: string
  description: string
  sections: DocSection[]
}

type Obj = Record<string, unknown>
const record = (v: unknown): Obj =>
  v && typeof v === 'object' && !Array.isArray(v) ? (v as Obj) : {}
const text = (v: unknown) => (typeof v === 'string' ? v : '')
const sensitive =
  /token|password|passwd|pwd|secret|authorization|(?:api|access|private)[-_ ]?key|session[-_ ]?id|cookie|signature|credential|密钥|密码|令牌|口令/i
export const paramNames = {
  path: '路径参数 · Path',
  query: '查询参数 · Query',
  header: '请求头 · Header',
  cookie: 'Cookie 参数',
}

function sample(v: unknown) {
  if (!['string', 'number', 'boolean'].includes(typeof v)) return
  const s = String(v)
  if (s.length <= 160 && !/^\s*(?:Bearer\s|Basic\s|eyJ|sk-|ghp_)|\{\{|<script/i.test(s)) return s
}

/** 从示例推断结构。个人调试值、响应内容都不作为示例发布。 */
function shape(v: unknown, depth = 0): Obj {
  if (depth > 12 || v == null) return {}
  if (Array.isArray(v)) return { type: 'array', items: shape(v[0], depth + 1) }
  if (typeof v === 'object')
    return {
      type: 'object',
      properties: Object.fromEntries(
        Object.entries(v)
          .slice(0, 500)
          .map(([k, value]) => [k, shape(value, depth + 1)]),
      ),
    }
  return { type: Number.isInteger(v) ? 'integer' : typeof v }
}

/** 局部引用和组合类型在导入时展开，避免将整份文档或其他接口写入单个请求。 */
function schemaReader(root: Obj) {
  const cache = new WeakMap<Obj, Obj>()
  function resolve(value: unknown, seen = new Set<string>(), depth = 0): Obj {
    const schema = record(value)
    const cached = cache.get(schema)
    if (cached) return cached
    const ref = text(schema.$ref)
    if (depth > 12) return {}
    if (ref.startsWith('#/') && !seen.has(ref)) {
      let target: unknown = root
      for (const part of ref.slice(2).split('/')) {
        const key = part.replaceAll('~1', '/').replaceAll('~0', '~')
        const node = record(target)
        target = Object.hasOwn(node, key) ? node[key] : undefined
      }
      return { ...resolve(target, new Set([...seen, ref]), depth + 1), ...schema }
    }
    const variants = schema.allOf ?? schema.oneOf ?? schema.anyOf
    if (!Array.isArray(variants)) return schema
    const parts = [...variants.slice(0, 30).map((v) => resolve(v, seen, depth + 1)), schema]
    const properties = Object.fromEntries(
      parts.flatMap((p) => Object.entries(record(p.properties))),
    )
    const combined = {
      ...parts[0],
      ...schema,
      properties,
      required: schema.allOf
        ? parts.flatMap((p) => (Array.isArray(p.required) ? p.required : []))
        : schema.required,
    }
    cache.set(schema, combined)
    return combined
  }
  function fields(raw: unknown, required = false, label = '', hideExamples = false): DocField[] {
    const rows: DocField[] = []
    function walk(
      value: unknown,
      name: string,
      depth: number,
      must: boolean,
      hidden: boolean,
      ancestors: Set<string>,
    ) {
      if (depth > 12 || rows.length >= 1000) return
      let s = resolve(value)
      const refs = new Set(ancestors)
      const ref = text(s.$ref)
      const repeated = ref && refs.has(ref)
      if (ref) refs.add(ref)
      if (!s.type && !s.properties && !s.items && s.example !== undefined)
        s = { ...shape(s.example), ...s }
      const typeOf = (node: Obj) =>
        node.format === 'binary'
          ? 'file'
          : Array.isArray(node.type)
            ? node.type.join(' | ')
            : text(node.type) || (node.items ? 'array' : node.properties ? 'object' : 'string')
      const type = typeOf(s)
      const array = !!s.items || type === 'array'
      const child = array ? resolve(s.items) : s
      const children = Object.entries(record(child.properties))
      const redact =
        hidden || sensitive.test(name) || s.format === 'password' || s.writeOnly === true
      const draw = !!name || array || (!children.length && !!Object.keys(s).length)
      if (draw) {
        const example = redact
          ? undefined
          : sample(
              s.example ??
                (Array.isArray(s.examples) ? s.examples[0] : undefined) ??
                (Array.isArray(s.enum) ? s.enum[0] : undefined),
            )
        rows.push({
          name: name || (array ? '[]' : '$'),
          type: array ? typeOf(child) + '[]' : type,
          depth,
          required: must,
          description: text(s.description),
          ...(example !== undefined ? { example } : {}),
        })
      }
      if (repeated || (array && text(child.$ref) && refs.has(text(child.$ref)))) return
      if (array && child.$ref) refs.add(text(child.$ref))
      const requiredKeys = new Set(Array.isArray(child.required) ? child.required : [])
      for (const [key, prop] of children) {
        if (rows.length >= 1000) break
        walk(prop, key, depth + Number(draw), requiredKeys.has(key), redact, refs)
      }
    }
    walk(raw, label, 0, required, hideExamples, new Set())
    return rows
  }
  return { resolve, fields }
}

export function operationSections(root: Obj, op: Obj, parameters: Obj[]): DocSection[] {
  const { resolve, fields } = schemaReader(root)
  const sections: DocSection[] = []
  for (const [where, title] of Object.entries(paramNames)) {
    const rows = parameters
      .filter((p) => p.in === where)
      .flatMap((p) => {
        const s = resolve(p.schema)
        return fields(
          {
            ...s,
            description: text(p.description) || text(s.description),
            example: p.example ?? s.example,
          },
          where === 'path' || p.required === true,
          text(p.name),
          where === 'header' || where === 'cookie',
        )
      })
    if (rows.length) sections.push({ title, fields: rows })
  }
  function addContent(title: string, raw: unknown) {
    const data = resolve(raw)
    const description = text(data.description)
    const media = Object.entries(record(data.content))
    if (!media.length) sections.push({ title, description, fields: [] })
    for (const [mime, entry] of media) {
      const spec = record(entry)
      const s = resolve(spec.schema ?? shape(spec.example))
      sections.push({
        title: title + ' · ' + mime,
        description: description || text(s.description),
        fields: fields(s, data.required === true),
      })
    }
  }
  if (op.requestBody) addContent('请求体', op.requestBody)
  for (const [status, response] of Object.entries(record(op.responses))) {
    if (/^([1-5][0-9X]{2}|default)$/i.test(status)) addContent('响应 ' + status, response)
  }
  return sections
}

export function shapeFromExample(source: string) {
  const value = JSON.parse(source)
  if (typeof value !== 'object' || !value) throw Error()
  const schema = shape(value)
  return schema
}

function fromRequest(item: ApiItem): DocSection[] {
  // 请求中同名 Query 可以多次出现，文档只声明一个字段。
  const seenQuery = new Set<string>()
  const parameters = [...item.params, ...item.headers]
    .filter(([name, , where, , off]) => {
      if (!name || off) return false
      if (where !== 'Query') return true
      if (seenQuery.has(name)) return false
      seenQuery.add(name)
      return true
    })
    .map(([name, , where, description]) => ({ name, in: where.toLowerCase(), description }))
  const sections = operationSections({}, {}, parameters)
  const { fields } = schemaReader({})
  function fromJson(body: string) {
    try {
      return fields(shape(JSON.parse(body)))
    } catch {
      return fields({ type: 'string' })
    }
  }
  if (item.m === 'GET' || item.m === 'HEAD') {
    // The debug executor never sends a body for these methods.
  } else if (item.bodyType === 'multipart' || item.bodyType === 'form-urlencoded') {
    const rows = (item.bodyFields ?? [])
      .filter((r) => r[0] && !r[4])
      .map(([name, , type, description]) => ({
        name,
        type: type === 'file' ? 'file' : 'string',
        depth: 0,
        required: false,
        description,
      }))
    sections.push({ title: '请求体 · ' + item.bodyType, fields: rows })
  } else if (item.bodyType !== 'none' && item.body.trim()) {
    sections.push({ title: '请求体 · ' + (item.bodyType || 'json'), fields: fromJson(item.body) })
  }
  const codes = new Set<number>()
  for (const e of item.examples ?? []) {
    if (!/^[1-5]\d\d$/.test(String(e.status)) || codes.has(e.status)) continue
    codes.add(e.status)
    sections.push({ title: '响应 ' + e.status, fields: e.body ? fromJson(e.body) : [] })
  }
  return sections
}

/** 本地调试表允许直接增删参数，按名称合并导入时的类型、约束和子字段。 */
function sectionsFor(item: ApiItem): DocSection[] {
  if (!item.docSections) return fromRequest(item)
  if (item.docEndpoint) return item.docSections
  const isParam = (s: DocSection) => Object.values(paramNames).includes(s.title)
  const defined = item.docSections.filter((s) => !isParam(s))
  const hasBody = defined.some((s) => s.title.startsWith('请求体'))
  const derived = fromRequest({
    ...item,
    bodyType: hasBody ? 'none' : item.bodyType,
    examples: defined.some((s) => s.title.startsWith('响应 ')) ? [] : item.examples,
  })
  for (const section of derived.filter(isParam)) {
    const schema = item.docSections.find((s) => s.title === section.title)
    if (!schema) continue
    const groups = new Map<string, DocField[]>()
    let group: DocField[] = []
    for (const field of schema.fields) {
      if (!field.depth) {
        group = []
        groups.set(field.name, group)
      }
      group.push(field)
    }
    section.fields = section.fields.flatMap((field) => {
      const [original, ...children] = groups.get(field.name) ?? []
      return original
        ? [{ ...original, description: field.description || original.description }, ...children]
        : [field]
    })
  }
  const sections = [...derived.filter(isParam), ...defined, ...derived.filter((s) => !isParam(s))]
  return sections.sort(
    (a, b) => Number(a.title.startsWith('响应 ')) - Number(b.title.startsWith('响应 ')),
  )
}

/** 按分组和完整父子路径定位，重排字段不会把人工说明套到相邻字段上。 */
export function fieldKeys(section: DocSection) {
  const path: string[] = []
  return section.fields.map((f) => {
    path.length = f.depth
    path.push(f.name)
    return JSON.stringify([section.title, ...path])
  })
}

/** 调试页同步采用手工说明，不改参数值和启用状态。 */
export function syncFieldDescriptions(item: ApiItem) {
  if (!item.fieldDescriptions) return
  for (const row of [...item.params, ...item.headers]) {
    const title = paramNames[row[2].toLowerCase() as keyof typeof paramNames]
    const note = item.fieldDescriptions[JSON.stringify([title, row[0]])]
    if (typeof note === 'string') row[3] = note
  }
  const form =
    item.bodyType === 'multipart' ? 'multipart/form-data' : 'application/x-www-form-urlencoded'
  for (const row of item.bodyFields ?? []) {
    const title = '请求体 · ' + (item.docSections ? form : item.bodyType)
    const note = item.fieldDescriptions[JSON.stringify([title, row[0]])]
    if (typeof note === 'string') row[3] = note
  }
}

export function documentationPath(url: string) {
  const path = url
    .trim()
    .split(/[?#]/, 1)[0]!
    .replace(/^(?:[a-z][a-z\d+.-]*:)?\/\/[^/]*/i, '')
    .replace(/^\{\{[^{}]+\}\}(?=\/|$)/, '')
    .replaceAll(/\{\{([^{}]+)\}\}/g, '{$1}')
  return path.startsWith('/') ? path : '/' + path
}

/** 对外只按白名单构建全新对象。调试参数、密钥、请求头实值和脚本不进入结果。 */
export function makeDocumentation(item: ApiItem): PublicDoc {
  const auth = item.authConfig ?? {}
  const secrets = [
    item.token,
    auth.password,
    auth.apiKeyValue,
    auth.jwtToken,
    auth.jwtSecret,
    auth.oauth2Token,
    item.config?.token,
    ...item.headers.filter((r) => !/^(content-type|accept)$/i.test(r[0])).map((r) => r[1]),
    ...item.params.filter((r) => sensitive.test(r[0]) || r[2] === 'Cookie').map((r) => r[1]),
  ].filter((v): v is string => !!v)
  const clean = (v: unknown) =>
    maskText(text(v), secrets)
      .replace(/<script\b[^>]*>[\s\S]*?<\/script>/gi, '')
      .replace(/\b(Bearer|Basic)\s+[\w.+/=-]+/gi, '$1 ********')
      .replace(/\b(?:sk|ghp|gho|ghs|xoxb)[-_][\w-]{8,}/gi, '********')
      .replace(
        /((?:token|password|secret|api[-_]?key)\s*["']?\s*[:=]\s*["']?)[^\s"',;&}]+/gi,
        '$1********',
      )
  const path = clean(documentationPath(item.docEndpoint?.path ?? item.url))
  const sections = sectionsFor(item).map((section) => {
    const keys = fieldKeys(section)
    const headers = /header|cookie|请求头/i.test(section.title)
    let hiddenDepth = Infinity
    const fields = section.fields.map((f, i) => {
      if (f.depth <= hiddenDepth) hiddenDepth = sensitive.test(f.name) ? f.depth : Infinity
      const example = headers || hiddenDepth !== Infinity ? undefined : sample(f.example)
      return {
        name: clean(f.name),
        type: clean(f.type),
        depth: f.depth,
        required: f.required,
        description: clean(item.fieldDescriptions?.[keys[i]!] ?? f.description),
        ...(example !== undefined ? { example: clean(example) } : {}),
      }
    })
    return { title: clean(section.title), description: clean(section.description), fields }
  })
  const name = clean(item.url ? item.name.replace(item.url, path) : item.name).replace(
    /(?:[a-z]+:)?\/\/[^\s/]+[^\s]*/gi,
    documentationPath,
  )
  return {
    name,
    method: item.docEndpoint?.method ?? item.m,
    path,
    description: text(item.description).split(/(data:image\/(?:png|jpeg|webp|gif);base64,[a-zA-Z0-9+/]+=*)/g)
      .map((part, i) => i % 2 ? part : clean(part)).join(''),
    sections,
  }
}
