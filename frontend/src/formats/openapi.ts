/**
 * OpenAPI 3.1 导出与导入（纯函数）。
 * 导出：集合 → paths/operations，参数 / 请求头 / 请求体 JSON Schema 化；
 *       SSE 以 text/event-stream 响应表达；WS / MCP / A2A 非 HTTP 协议不含在
 *       OpenAPI 内（数量写入 skipped，即损失清单）。
 * 导入：openapi 3.0.x / 3.1.x 的 JSON 与 YAML → 接口列表；parameters / requestBody
 *       摘要进 params / body；operationId → name 兜底；servers[0] → 环境提示。
 * YAML 解析 / 序列化使用 js-yaml（本项目唯一新增依赖）。
 */
import { dump as yamlDump, load as yamlLoad } from 'js-yaml'
import { defaults, groups } from '@/mocks/apis'
import type { ApiItem, AuthConfig, HttpMethod, ParamRow } from '@/mocks/apis'
import type { ConversionResult, ImportPreview } from './types'
import { operationSections } from '@/utils/apiDocumentation'
import { planOpenApiExport, type OpenApiSelection } from './openapiPlan'
import { schema as responseSchema } from '@/utils/docSchema'

/** OpenAPI operation 上的合法 method 键 */
const OAPI_METHODS = ['get', 'post', 'put', 'patch', 'delete', 'options', 'head', 'trace'] as const
type OapiMethod = (typeof OAPI_METHODS)[number]

/** 导出统计：认证方案图 */
interface SchemeCollector {
  schemes: Record<string, Record<string, unknown>>
  bearer: boolean
  basic: boolean
  apiKey: boolean
  unsupported: string[]
}

/** 导出单接口认证 → security 要求 + 方案登记 */
function exportAuthSecurity(
  x: ApiItem,
  collector: SchemeCollector,
): Record<string, unknown>[] | undefined {
  switch (x.auth) {
    case '无需认证':
      return []
    case 'Bearer Token':
      collector.bearer = true
      collector.schemes.bearerAuth = { type: 'http', scheme: 'bearer' }
      return [{ bearerAuth: [] }]
    case 'Basic Auth':
      collector.basic = true
      collector.schemes.basicAuth = { type: 'http', scheme: 'basic' }
      return [{ basicAuth: [] }]
    case 'API Key': {
      const cfg = x.authConfig ?? {}
      const inWhere = cfg.apiKeyIn === 'query' ? 'query' : 'header'
      const name = (cfg.apiKeyName || 'X-API-Key').trim()
      const key = `apiKey_${inWhere}_${name.replace(/[^A-Za-z0-9_]/g, '_')}`
      collector.apiKey = true
      collector.schemes[key] = { type: 'apiKey', in: inWhere, name }
      return [{ [key]: [] }]
    }
    default:
      // 继承集合：不写 security（由集合级决定）
      return undefined
  }
}

/* ------------------------------------------------------------------ */
/* JSON Schema 推断（导出侧：示例值 → schema；导入侧：schema → 示例）   */
/* ------------------------------------------------------------------ */

/** 由请求体示例值推断一个宽松的 JSON Schema（深度截断防爆炸） */
function inferSchema(value: unknown, depth = 0): Record<string, unknown> {
  if (value === null) return { type: 'string', nullable: true }
  if (Array.isArray(value))
    return { type: 'array', items: depth > 5 ? {} : inferSchema(value[0] ?? null, depth + 1) }
  if (typeof value === 'object') {
    const properties: Record<string, unknown> = {}
    for (const [k, v] of Object.entries(value as Record<string, unknown>).slice(0, 30))
      properties[k] = inferSchema(v, depth + 1)
    return { type: 'object', properties, required: Object.keys(properties) }
  }
  if (typeof value === 'number')
    return Number.isInteger(value) ? { type: 'integer' } : { type: 'number' }
  if (typeof value === 'boolean') return { type: 'boolean' }
  return { type: 'string' }
}

/** 递归把 schema 转成可读示例值（$ref 就地展开一次，深度截断） */
function schemaToSample(
  schema: unknown,
  root: Record<string, unknown>,
  depth = 0,
  seen = new Set<string>(),
): unknown {
  if (!schema || typeof schema !== 'object' || depth > 6) return null
  const s = schema as Record<string, unknown>
  if (typeof s.$ref === 'string') {
    const ref = s.$ref
    if (seen.has(ref) || !ref.startsWith('#/')) return null
    seen.add(ref)
    let node: unknown = root
    for (const seg of ref.slice(2).split('/')) {
      const key = seg.replaceAll('~1', '/').replaceAll('~0', '~')
      node = node && typeof node === 'object' ? (node as Record<string, unknown>)[key] : undefined
    }
    return schemaToSample(node, root, depth + 1, seen)
  }
  if (s.example !== undefined) return s.example
  if (s.default !== undefined) return s.default
  if (Array.isArray(s.enum) && s.enum.length) return s.enum[0]
  const type = Array.isArray(s.type) ? s.type.find((t) => t !== 'null') : s.type
  if (type === 'object' || s.properties) {
    const out: Record<string, unknown> = {}
    const props = (s.properties ?? {}) as Record<string, unknown>
    for (const [k, v] of Object.entries(props).slice(0, 20))
      out[k] = schemaToSample(v, root, depth + 1)
    return out
  }
  if (type === 'array') return [schemaToSample(s.items, root, depth + 1, seen)]
  if (type === 'number' || type === 'integer') return 0
  if (type === 'boolean') return false
  if (type === 'string') {
    const fmt = String(s.format ?? '')
    if (fmt.startsWith('date')) return '2026-12-16'
    if (fmt === 'email') return 'user@specferry.test'
    if (fmt === 'uri') return 'https://api.specferry.test'
    return ''
  }
  return null
}

/** 文档内 $ref 解析（components/parameters、requestBody 复用定义） */
function resolveRef(root: Record<string, unknown>, node: unknown, warnings?: string[]): unknown {
  const seen = new Set<string>()
  while (node && typeof node === 'object') {
    const ref = (node as Record<string, unknown>).$ref
    if (typeof ref !== 'string') break
    if (!ref.startsWith('#/')) {
      warnings?.push('未解析文档外引用，请在导入前内联定义')
      return undefined
    }
    if (seen.has(ref) || seen.size >= 64) {
      warnings?.push(`无法展开引用 ${ref}，请在导入前内联定义`)
      return undefined
    }
    seen.add(ref)
    node = root
    for (const seg of ref.slice(2).split('/')) {
      const key = seg.replaceAll('~1', '/').replaceAll('~0', '~')
      node = node && typeof node === 'object' && Object.hasOwn(node, key)
        ? (node as Record<string, unknown>)[key] : undefined
    }
    if (!node) warnings?.push(`缺少引用 ${ref}，请在导入前补齐`)
  }
  return node
}

/** 在字段展开、示例推断之前检查嵌套引用。示例值中的 $ref 是数据，不作为契约读取。 */
function checkReferences(root: Record<string, unknown>, warnings: string[]) {
  const seen = new WeakSet<object>()
  const pending: unknown[] = [root.paths, root.components]
  while (pending.length > 0) {
    const node = pending.pop()
    if (!node || typeof node !== 'object' || seen.has(node)) continue
    seen.add(node)
    if (Object.hasOwn(node, '$ref')) resolveRef(root, node, warnings)
    for (const [key, value] of Object.entries(node)) {
      if (!['example', 'examples', 'default', 'enum'].includes(key)) pending.push(value)
    }
  }
}

/* ------------------------------------------------------------------ */
/* 导出                                                               */
/* ------------------------------------------------------------------ */

/** 导出选项：format 决定产物文本；baseUrl 作为 servers[0]；title 进 info.title */
export interface OpenApiExportOptions extends OpenApiSelection {
  format: 'json' | 'yaml'
  title?: string
  baseUrl?: string
}

/** 参数行 → OpenAPI parameter（跳过禁用行由调用方统计） */
function toOapiParam(rows: ParamRow[], where: 'path' | 'query' | 'header'): unknown[] {
  return rows
    .filter((r) => !r[4] && r[0])
    .map(([name, value, , note]) => ({
      name,
      in: where,
      required: where === 'path' ? true : undefined,
      description: note || undefined,
      schema: { type: 'string', default: where === 'path' ? undefined : value || undefined },
    }))
}

/** 导出集合（或单接口数组）为 OpenAPI 3.1 文档 */
export function exportOpenApi(apis: ApiItem[], opts: OpenApiExportOptions): ConversionResult {
  const { selected, warnings, skipped, blocked, schemas, refs } = planOpenApiExport(apis, opts)
  if (blocked.length) return { warnings: [...blocked, ...warnings], skipped }
  const paths: Record<string, Record<string, unknown>> = {}
  let disabledRows = 0
  const collector: SchemeCollector = {
    schemes: {},
    bearer: false,
    basic: false,
    apiKey: false,
    unsupported: [],
  }

  for (const { api: x, method: verb, path } of selected) {
    const isSse = x.m === 'SSE'
    const method = verb.toLowerCase()
    const slot = (paths[path] ??= {})

    const parameters = [
      ...toOapiParam(
        x.params.filter((r) => r[2] === 'Path'),
        'path',
      ),
      ...toOapiParam(
        x.params.filter((r) => r[2] === 'Query'),
        'query',
      ),
      ...(isSse
        ? []
        : toOapiParam(
            x.headers.filter((r) => !['Content-Type', 'Accept'].includes(r[0])),
            'header',
          )),
    ]
    disabledRows += [...x.params, ...x.headers].filter((r) => r[4]).length

    const responses: Record<string, {description: string; content?: Record<string, unknown>}> = {}
    for (const section of x.docSections ?? []) {
      const match = /^响应 ([1-5][0-9X]{2}|default)(?: · (.+))?$/i.exec(section.title)
      if (!match) continue
      const response = (responses[match[1]!] ??= { description: section.description || '响应' })
      if (match[2]) {
        response.content ??= {}
        response.content[match[2]] = { schema: responseSchema(section.fields, false) }
      }
    }
    for (const [status, id] of Object.entries(x.modelRefs?.responses ?? {})) {
      if (!refs.has(id) || !/^([1-5][0-9X]{2}|default)$/i.test(status)) continue
      responses[status] = { description: '响应', content: { 'application/json': { schema: refs.get(id) } } }
    }
    const op: Record<string, unknown> = {
      operationId: x.operationId || undefined,
      tags: [groups[x.g] ?? '未分组'],
      summary: x.name,
      description: x.description || (isSse ? 'SSE 事件流：订阅服务端推送事件（text/event-stream）。' : undefined),
      parameters: parameters.length ? parameters : undefined,
      responses: Object.keys(responses).length ? responses : {
        '200': {
          description: isSse ? '事件流' : '成功响应',
          content: isSse
            ? { 'text/event-stream': { schema: { type: 'string' } } }
            : { 'application/json': { schema: { type: 'object' } } },
        },
      },
    }
    // 请求体：有 body 的写方法（含 POST SSE）才携带（JSON Schema 化；非 JSON 降级 text/plain）
    if (x.modelRefs?.request) {
      op.requestBody = { content: { 'application/json': { schema: refs.get(x.modelRefs.request) } } }
    } else if (!['GET', 'HEAD', 'DELETE'].includes(x.m) && x.body.trim()) {
      let schema: unknown
      try {
        schema = inferSchema(JSON.parse(x.body))
      } catch {
        schema = { type: 'string' }
        warnings.push(`「${x.name}」请求体不是 JSON，按 text/plain 导出`)
      }
      op.requestBody = {
        required: true,
        content:
          schema instanceof Object && (schema as Record<string, unknown>).type === 'string'
            ? { 'text/plain': { schema } }
            : { 'application/json': { schema } },
      }
    }
    // 认证 → security 要求 + securitySchemes
    const security = exportAuthSecurity(x, collector)
    if (security !== undefined) op.security = security
    slot[method] = op
  }
  if (collector.bearer) warnings.push('Bearer Token 认证已导出为 bearerAuth 安全方案')
  if (collector.basic) warnings.push('Basic Auth 认证已导出为 basicAuth 安全方案')
  if (collector.apiKey) warnings.push('API Key 认证已导出为 apiKey 安全方案')
  if (disabledRows) warnings.push(`${disabledRows} 行被禁用的参数/请求头未导出`)
  if (skipped.length)
    warnings.push(
      `${skipped.length} 个接口未导出，详见损失清单`,
    )

  const hasSchemes = Object.keys(collector.schemes).length > 0
  const doc: Record<string, unknown> = {
    openapi: '3.1.0',
    info: { title: opts.title ?? 'SpecFerry 集合', version: '1.0.0' },
    servers: opts.baseUrl ? [{ url: opts.baseUrl }] : undefined,
    paths,
    components: hasSchemes || Object.keys(schemas).length
      ? { securitySchemes: hasSchemes ? collector.schemes : undefined,
          schemas: Object.keys(schemas).length ? schemas : undefined } : undefined,
  }
  // 清理 undefined 字段（JSON.stringify 会自动丢，YAML dump 需要显式）
  const clean = JSON.parse(JSON.stringify(doc)) as Record<string, unknown>
  const text =
    opts.format === 'yaml' ? yamlDump(clean, { lineWidth: 100 }) : JSON.stringify(clean, null, 2)
  return { text, data: clean, warnings, skipped }
}

/* ------------------------------------------------------------------ */
/* 导入                                                               */
/* ------------------------------------------------------------------ */

/** 文档对象的方法键枚举（含所在 path item，供合并路径级参数） */
function eachOperation(
  doc: Record<string, unknown>,
): {
  path: string
  method: OapiMethod
  op: Record<string, unknown>
  pathItem: Record<string, unknown>
}[] {
  const out: {
    path: string
    method: OapiMethod
    op: Record<string, unknown>
    pathItem: Record<string, unknown>
  }[] = []
  const paths = (doc.paths ?? {}) as Record<string, Record<string, unknown>>
  for (const [path, item] of Object.entries(paths)) {
    if (!item || typeof item !== 'object') continue
    for (const m of OAPI_METHODS) {
      const op = item[m]
      if (op && typeof op === 'object')
        out.push({ path, method: m, op: op as Record<string, unknown>, pathItem: item })
    }
  }
  return out
}

/** OpenAPI security 要求 → SpecFerry 认证（无法映射的方案列入 warnings） */
function mapOpenApiSecurity(
  root: Record<string, unknown>,
  op: Record<string, unknown>,
  warnings: string[],
): { auth: string; token: string; authConfig: AuthConfig } {
  const sec = op.security !== undefined ? op.security : root.security
  if (sec === undefined) return { auth: '无需认证', token: '', authConfig: {} }
  if (!Array.isArray(sec) || sec.length === 0) return { auth: '无需认证', token: '', authConfig: {} }
  const components = (root.components ?? {}) as Record<string, unknown>
  const schemes = (components.securitySchemes ?? {}) as Record<string, unknown>
  for (const req of sec) {
    if (!req || typeof req !== 'object') continue
    for (const name of Object.keys(req as Record<string, unknown>)) {
      const rawScheme = schemes[name]
      const resolved = rawScheme ? resolveRef(root, rawScheme) : null
      const s =
        resolved && typeof resolved === 'object'
          ? (resolved as Record<string, unknown>)
          : null
      if (!s) {
        warnings.push(`安全方案「${name}」未在 components.securitySchemes 中定义，已设为“无需认证”`)
        continue
      }
      const type = String(s.type ?? '')
      if (type === 'http') {
        const scheme = String(s.scheme ?? '').toLowerCase()
        if (scheme === 'bearer')
          return { auth: 'Bearer Token', token: '{{accessToken}}', authConfig: {} }
        if (scheme === 'basic')
          return {
            auth: 'Basic Auth',
            token: '',
            authConfig: { username: '{{username}}', password: '{{password}}' },
          }
        warnings.push(`安全方案「${name}」（http/${scheme || '未知'}）暂不支持映射，已设为“无需认证”`)
        continue
      }
      if (type === 'apiKey') {
        return {
          auth: 'API Key',
          token: '',
          authConfig: {
            apiKeyName: String(s.name ?? ''),
            apiKeyValue: '{{apiKey}}',
            apiKeyIn: s.in === 'query' ? 'query' : 'header',
          },
        }
      }
      warnings.push(`安全方案「${name}」（${type || '未知类型'}）暂不支持映射，已设为“无需认证”`)
    }
  }
  return { auth: '无需认证', token: '', authConfig: {} }
}

/** OpenAPI 文档 → ImportPreview（JSON 与 YAML 都吃；3.0.x / 3.1.x 都支持） */
export function parseOpenApi(text: string): ImportPreview {
  let doc: unknown
  try {
    doc = JSON.parse(text)
  } catch {
    try {
      doc = yamlLoad(text)
    } catch (e) {
      return {
        apis: [],
        warnings: ['既不是合法 JSON，也不是合法 YAML：' + (e instanceof Error ? e.message : '')],
      }
    }
  }
  if (!doc || typeof doc !== 'object' || Array.isArray(doc))
    return { apis: [], warnings: ['文档根节点应为对象'] }
  return parseOpenApiDocument(doc as Record<string, unknown>)
}

export function parseOpenApiDocument(root: Record<string, unknown>): ImportPreview {
  const warnings: string[] = []
  const version = String(root.openapi ?? '')
  if (!/^3\.\d+\.\d+$/.test(version))
    return {
      apis: [],
      warnings: [`openapi 字段为「${version || '缺失'}」，仅支持 OpenAPI 3.0.x / 3.1.x`],
    }
  if (version.startsWith('3.0'))
    warnings.push('OpenAPI 3.0.x 文档按 3.1 规则解析，nullable 写法可能与 3.1 有差异')

  const servers = Array.isArray(root.servers) ? (root.servers as Record<string, unknown>[]) : []
  const s0 = servers[0]
  const serverUrl = typeof s0?.url === 'string' ? s0.url : undefined
  const envsHint = serverUrl
    ? `文档声明的服务器地址 ${serverUrl} 可用作 {{baseUrl}} 环境变量`
    : undefined

  // 分组映射：tag 命中现有分组用其下标，否则归入第 0 组并提示
  const unknownTags = new Set<string>()
  const groupOf = (op: Record<string, unknown>): number => {
    const tags = Array.isArray(op.tags) ? op.tags.map(String) : []
    for (const t of tags) {
      const idx = groups.indexOf(t)
      if (idx >= 0) return idx
      unknownTags.add(t)
    }
    return 0
  }
  const apis: ApiItem[] = []
  checkReferences(root, warnings)
  for (const { path, method, op, pathItem } of eachOperation(root)) {
    if (!['get', 'post', 'put', 'patch', 'delete', 'head', 'options'].includes(method)) {
      warnings.push(`跳过 ${method.toUpperCase()} ${path}（SpecFerry 暂不支持该 HTTP 方法）`)
      continue
    }
    // SSE 识别：任一响应含 text/event-stream
    const responses = (op.responses ?? {}) as Record<string, Record<string, unknown>>
    const isSse = Object.values(responses).some((raw) => {
      const r = resolveRef(root, raw) as Record<string, unknown> | undefined
      return !!r?.content && typeof r.content === 'object' && 'text/event-stream' in r.content
    })
    const params: ParamRow[] = []
    const headers: ParamRow[] = []
    // 合并路径级和操作级参数：同位置同名时操作级优先
    const rawParams: unknown[] = [
      ...(Array.isArray(pathItem.parameters) ? pathItem.parameters : []),
      ...(Array.isArray(op.parameters) ? op.parameters : []),
    ]
    const paramMap = new Map<string, Record<string, unknown>>()
    for (const raw of rawParams) {
      const p = resolveRef(root, raw) as Record<string, unknown> | null
      if (!p || typeof p !== 'object' || typeof p.name !== 'string') continue
      const where = String(p.in ?? 'query')
      if (!['path', 'query', 'header', 'cookie'].includes(where)) continue
      paramMap.set(p.name + '|' + where, p)
    }
    const pathParamNames = new Set<string>()
    for (const p of paramMap.values()) {
      const note = typeof p.description === 'string' ? p.description : ''
      const pname = String(p.name)
      const where = String(p.in ?? 'query')
      const sample = String(p.example ?? schemaToSample(p.schema, root) ?? '')
      if (where === 'path') {
        pathParamNames.add(pname)
        params.push([pname, sample || '{{' + pname + '}}', 'Path', note])
      } else if (where === 'query') params.push([pname, sample, 'Query', note])
      else if (where === 'header') headers.push([pname, sample, 'Header', note])
      else if (where === 'cookie') params.push([pname, sample, 'Cookie', note])
    }
    // 路径中声明但未定义参数的占位符：补默认 Path 行（值为 {{name}}）
    for (const m of path.matchAll(/\{([A-Za-z_]\w*)\}/g)) {
      const nm = m[1]!
      if (!pathParamNames.has(nm)) {
        pathParamNames.add(nm)
        params.push([nm, '{{' + nm + '}}', 'Path', ''])
        paramMap.set(nm + '|path', { name: nm, in: 'path' })
      }
    }
    // requestBody → JSON 示例进 body
    let body = ''
    let bodyType: 'json' | 'text' | 'multipart' | 'form-urlencoded' = 'json'
    const bodyFields: NonNullable<ApiItem['bodyFields']> = []
    const rb = resolveRef(root, op.requestBody) as Record<string, unknown> | null
    const rbObj =
      rb && typeof rb === 'object' ? ((rb.content ?? {}) as Record<string, unknown>) : {}
    const jsonSchema =
      (rbObj['application/json'] as Record<string, unknown> | undefined) ??
      (rbObj['text/plain'] as Record<string, unknown> | undefined)
    if (jsonSchema && (jsonSchema.schema !== undefined || jsonSchema.example !== undefined)) {
      const sample = jsonSchema.example ?? schemaToSample(jsonSchema.schema, root)
      body = sample === null ? '' : JSON.stringify(sample, null, 2)
      if (rbObj['text/plain'] && !rbObj['application/json']) {
        bodyType = 'text'
        body = typeof sample === 'string' ? sample : body
      }
    }
    const form = rbObj['multipart/form-data'] ?? rbObj['application/x-www-form-urlencoded']
    if(!jsonSchema && form && typeof form==='object'){
      bodyType=rbObj['multipart/form-data']?'multipart':'form-urlencoded'
      const schema=resolveRef(root,(form as Record<string,unknown>).schema) as Record<string,unknown>|null
      for(const [key,value] of Object.entries(schema?.properties??{})){
        const field=value as Record<string,unknown>|null
        bodyFields.push([key,'',field?.format==='binary'?'file':'text',String(field?.description??'')])
      }
    }
    const name =
      (typeof op.summary === 'string' && op.summary) ||
      (typeof op.operationId === 'string' && op.operationId) ||
      `${method.toUpperCase()} ${path}`
    const security = mapOpenApiSecurity(root, op, warnings)
    const urlPath = path.replace(/(?<!\{)\{([A-Za-z_]\w*)\}(?!\})/g, '{{$1}}')
    const isSsePost = isSse && method === 'post'
    apis.push({
      g: groupOf(op),
      operationId: typeof op.operationId === 'string' ? op.operationId : undefined,
      description: typeof op.description === 'string' ? op.description : '',
      docSections: operationSections(root, op, [...paramMap.values()]),
      m: isSse ? 'SSE' : (method.toUpperCase() as HttpMethod),
      name,
      url: '{{baseUrl}}' + (urlPath.startsWith('/') ? urlPath : '/' + urlPath),
      params,
      headers,
      body,
      bodyType,
      bodyFields,
      auth: security.auth,
      token: security.token,
      authConfig: security.authConfig,
      pre: '',
      post: '',
      assert: '',
      config: isSsePost ? { ...defaults.SSE, transport: 'POST' } : null,
    })
  }
  for (const t of unknownTags) warnings.push(`分组「${t}」在当前集合中不存在，接口已归入第 0 组`)
  if (!apis.length) warnings.push('文档中没有可导入的 operation')
  return { apis, envsHint, warnings: [...new Set(warnings)] }
}

/** 导入格式能力说明（矩阵页复用） */
export const OPENAPI_LOSS_NOTES = [
  'WS / MCP / A2A 非 HTTP 协议不含在 OpenAPI 内，导出时跳过并计数',
  'SSE 以响应 text/event-stream 表达；POST 事件流保留方法与正文，事件名 / 重连间隔不保留',
  '合并路径级与操作级参数（同位置同名以操作级为准）；URL 中 {var} 转为 {{var}} 并生成 Path 参数',
  '认证映射：security: [] → 无需认证；bearer / basic / apiKey 可映射，oauth2 / openIdConnect 等方案在预览中列出并设为无需认证',
  '导出不含前后脚本、断言、Mock 配置；导入时 requestBody 由 schema 生成近似示例',
  '导入的 HEAD / OPTIONS 作为普通 HTTP 方法导入（浏览器自动 CORS 预检不会写入集合）',
]
