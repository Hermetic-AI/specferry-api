import type { ChangeItem } from '@/api/types'
import type { ApiItem } from '@/mocks/apis'
import type { OnlineObjectVM } from '@/stores/dataSource'
import { asObject } from '@/utils/onlineEdit'

const prefix = '#/components/schemas/'
const statusPattern = /^(?:[1-5](?:\d\d|XX)|default)$/

// OpenAPI uses names inside one document. Never carry that name across project lines.
export function schemaIndex(objects: OnlineObjectVM[]) {
  const models = new Map<string, OnlineObjectVM | undefined>()
  for (const obj of objects) {
    if (obj.kind === 'schema') models.set(obj.name, models.has(obj.name) ? undefined : obj)
  }
  return models
}

function jsonMime(content: Record<string, unknown>) {
  return (
    Object.keys(content).find((k) => k === 'application/json') ??
    Object.keys(content).find((k) => /\+json(?:;|$)/i.test(k)) ??
    'application/json'
  )
}

export function readBindings(
  contract: unknown,
  index: ReturnType<typeof schemaIndex>,
): ApiItem['modelRefs'] {
  const op = asObject(contract)
  function lookup(body: unknown) {
    const content = asObject(asObject(body)?.content) ?? {}
    const ref = asObject(asObject(content[jsonMime(content)])?.schema)?.$ref
    return typeof ref === 'string' && ref.startsWith(prefix)
      ? index.get(ref.slice(prefix.length))?.id
      : undefined
  }
  const request = lookup(op?.requestBody)
  const responses: Record<string, string> = {}
  for (const [status, body] of Object.entries(asObject(op?.responses) ?? {})) {
    const id = lookup(body)
    if (id && statusPattern.test(status)) responses[status] = id
  }
  if (request || Object.keys(responses).length) return { request, responses }
}

export function bindSchema(
  objects: OnlineObjectVM[],
  apiId: string,
  kind: 'request' | 'response',
  status: string,
  modelId: string,
): ChangeItem {
  const api = objects.find((o) => o.id === apiId && o.kind === 'operation')
  const model = objects.find((o) => o.id === modelId && o.kind === 'schema')
  if (!api || (modelId && (!model || schemaIndex(objects).get(model.name)?.id !== model.id)))
    throw Error('接口或模型不可用，请检查当前分支和模型名称是否唯一')
  const contract = asObject(api.raw.contract)
  if (!contract) throw Error('当前接口没有可编辑的定义')
  const response = kind === 'response'
  if (response && !statusPattern.test(status)) throw Error('请检查响应状态码')
  const responses = asObject(contract.responses) ?? {}
  const section =
    asObject(response ? responses[status] : contract.requestBody) ??
    (response ? { description: status } : {})
  if (section.$ref) throw Error('此位置引用了整个请求或响应，请先编辑原定义')
  const content = asObject(section.content) ?? {}
  const mime = jsonMime(content)
  const media = { ...asObject(content[mime]) }
  if (model) media.schema = { $ref: prefix + model.name }
  else delete media.schema
  const body = { ...section, content: { ...content, [mime]: media } }
  const patch = response ? { responses: { ...responses, [status]: body } } : { requestBody: body }
  return {
    op: 'upsert',
    ifDigest: api.digest,
    object: { ...api.raw, contract: { ...contract, ...patch } },
  }
}

// A lightweight field check only. Leave assertion results and response history untouched.
export function responseCheck(
  item: ApiItem,
  status: number,
  text: string,
  objects: OnlineObjectVM[],
) {
  const id = item.modelRefs?.responses?.[String(status)]
  if (!id) return ''
  const model = objects.find((o) => o.id === id && o.kind === 'schema')
  const schema = asObject(model?.raw.schema)
  const fields = asObject(schema?.properties)
  if (!model || !schema || !fields) return ''
  const label = status + ' · ' + model.name + ' r' + model.rev + ' · 顶层字段'
  let value: unknown
  try {
    value = JSON.parse(text)
  } catch {
    return label + ' · 响应不是 JSON'
  }
  const body = asObject(value)
  if (!body) return label + ' · 预期对象'
  const required = new Set(Array.isArray(schema.required) ? schema.required : [])
  const problems: string[] = []
  for (const [name, field] of Object.entries(fields)) {
    const spec = asObject(field)
    const actual = body[name]
    const type = spec?.type
    if (!Object.hasOwn(body, name)) {
      if (required.has(name)) problems.push('缺少 ' + name)
    } else if (actual !== null || !spec?.nullable) {
      const matches =
        type === 'integer'
          ? Number.isInteger(actual)
          : type === 'array'
            ? Array.isArray(actual)
            : type === 'object'
              ? !!asObject(actual)
              : type === 'string' || type === 'number' || type === 'boolean'
                ? typeof actual === type
                : true
      if (!matches) problems.push(name + ' 应为 ' + type)
    }
    if (problems.length === 5) break
  }
  return label + ' · ' + (problems.join('，') || '未发现必填或基础类型问题')
}
