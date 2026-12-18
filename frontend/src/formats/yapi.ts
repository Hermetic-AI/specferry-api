type Obj = Record<string, unknown>
type Result = { json: string; count: number; folders: number; warnings: string[] }
const obj = (v: unknown): v is Obj => !!v && typeof v === 'object' && !Array.isArray(v)
const text = (v: unknown) => (typeof v === 'string' ? v.trim() : '')
const required = (v: unknown) => v === '1' || v === true || v === 1
function fields(v: unknown): Obj[] {
  if (v == null) return []
  if (!Array.isArray(v) || !v.every(obj)) throw new Error('参数列表格式有误')
  return v
}
function schema(raw: unknown, isSchema: unknown): unknown {
  const parsed = typeof raw === 'string' ? JSON.parse(raw) : raw
  if (!required(isSchema) && isSchema !== 'true') return { example: parsed }
  if (!obj(parsed)) throw new Error('JSON Schema 格式有误')
  return parsed
}

// 仅认分组结构。目录、接口身份与顺序仅由输入决定，预览与提交共用同一份结果。
export function convertYapi(source: string): Result | null {
  const s = source.trimStart()
  if (!s.startsWith('[')) return null
  let data: unknown
  try {
    data = JSON.parse(s)
  } catch {
    return null
  }
  if (
    !Array.isArray(data) ||
    !data.some((g) => obj(g) && Array.isArray(g.list) && typeof g.name === 'string')
  )
    return null
  const paths: Record<string, Obj> = Object.create(null)
  const folders = new Set<string>()
  const warnings: string[] = []
  let count = 0
  for (const [gi, g] of data.entries()) {
    if (!obj(g) || !Array.isArray(g.list) || !text(g.name))
      throw new Error('第 ' + (gi + 1) + ' 个分组缺少目录名称或接口列表')
    const folder = text(g.name)
    if (!g.list.length) {
      warnings.push('空目录「' + folder + '」不会导入')
      continue
    }
    folders.add(folder)
    for (const [i, r] of g.list.entries()) {
      const at = '「' + folder + '」第 ' + (i + 1) + ' 个接口'
      if (!obj(r)) throw new Error(at + ' 格式有误')
      const method = text(r.method).toLowerCase()
      const path = text(r.path).replace(/\/:([\w-]+)(?=\/|$)/g, '/{$1}')
      if (
        !['get', 'post', 'put', 'patch', 'delete', 'options', 'head'].includes(method) ||
        !/^\/[^?#\s]*$/.test(path)
      )
        throw new Error(at + ' 的请求方法或路径无效')
      const target = paths[path] ?? (paths[path] = Object.create(null))
      if (target[method]) throw new Error(at + ' 与其他接口的方法、路径重复，请先合并')
      const op: Obj = { tags: [folder], summary: text(r.title) || path }
      target[method] = op
      const description = text(r.markdown) || text(r.desc)
      if (description) op.description = description
      const headers = fields(r.req_headers)
      const mime = text(headers.find((h) => text(h.name).toLowerCase() === 'content-type')?.value)
        .toLowerCase()
        .split(';')[0]
        ?.trim()
      const params: Obj[] = []
      const add = (p: Obj, where: string) => {
        const name = text(p.name)
        if (!name) throw new Error(at + ' 存在未命名参数')
        // 不复制请求头实值（例如 token）和个人调试值。
        params.push({
          name,
          in: where,
          required: where === 'path' || required(p.required),
          description: text(p.desc),
          schema: { type: 'string' },
        })
      }
      const pathParams = fields(r.req_params)
      for (const name of new Set([...path.matchAll(/\{([^{}]+)\}/g)].map((m) => m[1]!)))
        add(pathParams.find((p) => p.name === name) ?? { name }, 'path')
      for (const p of fields(r.req_query)) add(p, 'query')
      for (const h of headers)
        if (!['content-type', 'accept'].includes(text(h.name).toLowerCase())) add(h, 'header')
      if (params.length) op.parameters = params
      const response: Obj = { description: '成功' }
      op.responses = { '200': response }
      try {
        const form = fields(r.req_body_form)
        if (r.req_body_type === 'form') {
          const properties: Obj = Object.create(null)
          const must: string[] = []
          for (const f of form) {
            const name = text(f.name)
            if (!name) throw new Error()
            properties[name] = {
              type: 'string',
              description: text(f.desc),
              ...(f.type === 'file' ? { format: 'binary' } : {}),
            }
            if (required(f.required)) must.push(name)
          }
          const media =
            mime === 'multipart/form-data' || form.some((f) => f.type === 'file')
              ? 'multipart/form-data'
              : 'application/x-www-form-urlencoded'
          op.requestBody = {
            content: {
              [media]: {
                schema: { type: 'object', properties, ...(must.length ? { required: must } : {}) },
              },
            },
          }
        } else if (text(r.req_body_other)) {
          const json = r.req_body_type === 'json'
          const def = json
            ? schema(r.req_body_other, r.req_body_is_json_schema)
            : { type: 'string' }
          op.requestBody = {
            content: { [json ? 'application/json' : 'text/plain']: { schema: def } },
          }
          if (form.length) warnings.push(at + ' 同时包含表单，按指定的 JSON 请求体导入')
        }
        if (text(r.res_body)) {
          response.content =
            r.res_body_type === 'json'
              ? { 'application/json': { schema: schema(r.res_body, r.res_body_is_json_schema) } }
              : {
                  'text/plain': {
                    schema:
                      r.res_body_is_json_schema && text(r.res_body).startsWith('{')
                        ? schema(r.res_body, true)
                        : { type: 'string' },
                  },
                }
        }
      } catch {
        throw new Error(at + ' 的请求体或响应格式有误，请检查 JSON 或表单字段')
      }
      count++
    }
  }
  if (!count) throw new Error('YApi 文件中没有接口')
  const json = JSON.stringify({
    openapi: '3.1.0',
    info: { title: 'YApi', version: '1.0.0' },
    paths,
  })
  return { json, count, folders: folders.size, warnings }
}

export function prepareOnlineImport(raw: Uint8Array) {
  const original = { bytes: raw, yapi: null, error: '' }
  try {
    const text = new TextDecoder().decode(raw)
    const yapi = convertYapi(text)
    if (!yapi) {
      if (text.trimStart().startsWith('['))
        return {
          ...original,
          error: '文件是数组，未识别为 YApi 分组。请选择 YApi JSON 导出文件或 OpenAPI 3 文档。',
        }
      return original
    }
    const bytes = new TextEncoder().encode(yapi.json)
    if (bytes.length > 20_000_000) throw new Error('转换后超过 20 MB，请分批导入')
    return { bytes, yapi, error: '' }
  } catch (e) {
    return { ...original, error: e instanceof Error ? e.message : '无法读取 YApi 文件' }
  }
}
