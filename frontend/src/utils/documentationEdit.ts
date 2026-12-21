import { generateSample } from './endpointChecks'
import type { ApiItem, HttpMethod, ParamRow } from '@/mocks/apis'
import { httpMethods } from '@/mocks/apis'
import { asObject, type JsonObject } from '@/utils/onlineEdit'
import {
  paramNames,
  shapeFromExample,
  operationSections,
  type DocField,
  type PublicDoc,
  type DocSection,
} from '@/utils/apiDocumentation'

type Location = keyof typeof paramNames
export const locations = Object.keys(paramNames) as Location[]
export const scalarTypes = ['string', 'integer', 'number', 'boolean']
export type ParameterDraft = {
  name: string
  where: Location
  type: string
  required: boolean
  description: string
  initial?: { name: string; where: Location; type: string; description: string }
  children: DocField[]
  example?: string
}
export interface DocumentationDraft {
  name: string
  method: HttpMethod
  path: string
  description: string
  parameters: ParameterDraft[]
  additions?: { status: string; schema: JsonObject; section: DocSection }[]
  initialParameters: string
  fieldDescriptions: Record<string, string>
}

export function newParameter(where: Location = 'query', name = ''): ParameterDraft {
  return { name, where, type: 'string', required: where === 'path', description: '', children: [] }
}
export function isParameter(s: DocSection) {
  return Object.values(paramNames).includes(s.title)
}

function definition(parameters: ParameterDraft[]) {
  return JSON.stringify(
    parameters.map(({ name, where, type, required, description }) => [
      name,
      where,
      type,
      required,
      description,
    ]),
  )
}

export function draftFrom(item: ApiItem, doc: PublicDoc): DocumentationDraft {
  const parameters: ParameterDraft[] = []
  for (const section of doc.sections) {
    const where = locations.find((k) => paramNames[k] === section.title)
    if (!where) continue
    for (const f of section.fields) {
      if (f.depth > 0) parameters.at(-1)?.children.push(f)
      else
        parameters.push({
          ...newParameter(where),
          ...f,
          initial: { name: f.name, where, type: f.type, description: f.description },
        })
    }
  }
  return {
    name: item.name,
    method: doc.method as HttpMethod,
    path: doc.path,
    description: item.description ?? '',
    parameters,
    initialParameters: definition(parameters),
    fieldDescriptions: { ...item.fieldDescriptions },
  }
}

// Keep notes when temporarily removing a closing brace during path editing.
const pathDrafts = new WeakMap<DocumentationDraft, Map<string, ParameterDraft>>()
export function matchPath(draft: DocumentationDraft) {
  const path = draft.path.trim().replaceAll(/\{\{([^{}]+)\}\}/g, '{$1}')
  const names = new Set([...path.matchAll(/\{([^{}]+)\}/g)].map((m) => m[1]!))
  const params = pathDrafts.get(draft) ?? new Map<string, ParameterDraft>()
  for (const p of draft.parameters) if (p.where === 'path') params.set(p.name, p)
  pathDrafts.set(draft, params)
  draft.parameters = [
    ...[...names].map((name) => params.get(name) ?? newParameter('path', name)),
    ...draft.parameters.filter((p) => p.where !== 'path'),
  ]
}

export function prepareDraft(draft: DocumentationDraft) {
  draft.name = draft.name.trim()
  draft.path = draft.path.trim().replaceAll(/\{\{([^{}]+)\}\}/g, '{$1}')
  if (!draft.name) return '请填写接口名称'
  if (httpMethods.includes(draft.method)) {
    if (!/^\/(?!\/)[^?#\s]*$/.test(draft.path)) return '请输入以 / 开头的路径，查询参数请在下方添加'
    if (/[{}]/.test(draft.path.replaceAll(/\{[\w.-]+\}/g, ''))) return '路径变量请使用 {id} 格式'
    matchPath(draft)
  }
  const used = new Set<string>()
  for (const p of draft.parameters) {
    p.name = p.name.trim()
    if (!p.name || /[\s?&=#]/.test(p.name)) return '请填写有效的参数名'
    if (p.where === 'header' && !/^[\w!#$%&'*+.^|~-]+$/.test(p.name)) return '请求头名称无效'
    const key = p.where + '|' + (p.where === 'header' ? p.name.toLowerCase() : p.name)
    if (used.has(key)) return '同一位置存在重名参数「' + p.name + '」'
    used.add(key)
    if (
      p.initial &&
      (p.name !== p.initial.name ||
        p.where !== p.initial.where ||
        p.description !== p.initial.description)
    )
      delete draft.fieldDescriptions[JSON.stringify([paramNames[p.initial.where], p.initial.name])]
  }
  return ''
}

function sectionsOf(parameters: ParameterDraft[]): DocSection[] {
  return locations.flatMap((where) => {
    const fields = parameters
      .filter((p) => p.where === where)
      .flatMap((p) => [
        {
          name: p.name,
          type: p.type,
          required: p.required,
          depth: 0,
          description: p.description,
          ...(p.example !== undefined && p.initial?.type === p.type ? { example: p.example } : {}),
        },
        ...p.children,
      ])
    return fields.length ? [{ title: paramNames[where], fields }] : []
  })
}

export function appendExample(
  draft: DocumentationDraft,
  doc: PublicDoc,
  status: string,
  source: string,
) {
  if (status !== 'request' && !/^[1-5]\d{2}$/.test(status)) return '请填写有效的响应状态码'
  const prefix = status === 'request' ? '请求体' : '响应 ' + status
  if (
    doc.sections.some((s) => s.title.startsWith(prefix) && s.fields.length) ||
    draft.additions?.some((a) => a.status === status)
  )
    return '已有字段定义，不能覆盖。可直接编辑下方的字段说明。'
  try {
    const schema = shapeFromExample(source)
    const body = { content: { 'application/json': { schema } } }
    const op = status === 'request' ? { requestBody: body } : { responses: { [status]: body } }
    const section = operationSections({}, op, [])[0]
    if (!section?.fields.length) return '示例没有可用字段'
    ;(draft.additions ??= []).push({ status, schema, section })
    return ''
  } catch {
    return '请粘贴有效的 JSON 对象或数组'
  }
}

export function withExamples(sections: DocSection[], draft: DocumentationDraft) {
  const keys = new Set(
    draft.additions?.map((a) => (a.status === 'request' ? '请求体' : '响应 ' + a.status)),
  )
  return [
    ...sections.filter((s) => !keys.has(s.title.split(' · ')[0]!)),
    ...(draft.additions ?? []).map((a) => a.section),
  ]
}

export function applyLocalDocumentation(item: ApiItem, draft: DocumentationDraft, doc: PublicDoc) {
  if (draft.path !== doc.path && httpMethods.includes(draft.method)) {
    const prefix =
      item.url.match(/^(?:(?:[a-z][a-z\d+.-]*:)?\/\/[^/?#]*|\{\{[^{}]+\}\})/i)?.[0] ?? ''
    const suffix = item.url.match(/[?#].*$/)?.[0] ?? ''
    item.url = prefix + draft.path.replaceAll(/\{([\w.-]+)\}/g, '{{$1}}') + suffix
  }
  item.name = draft.name
  item.m = draft.method
  item.description = draft.description
  item.fieldDescriptions = draft.fieldDescriptions
  if (draft.additions?.length) {
    item.docSections = withExamples(item.docSections ?? [], draft)
    const body = draft.additions.find((a) => a.status === 'request')
    if (body) {
      item.bodyType = 'json'
      item.body = generateSample(body.section.fields)
    }
  }
  if (definition(draft.parameters) === draft.initialParameters) return
  const oldRows = [...item.params, ...item.headers]
  const rows = draft.parameters.map((p): ParamRow => {
    const old = oldRows.find(
      (row) => row[0] === p.initial?.name && row[2].toLowerCase() === p.initial.where && !row[4],
    )
    const kind = p.where[0]!.toUpperCase() + p.where.slice(1)
    // 切换位置不可把请求头或 Cookie 中的私有值带入 URL。
    const value =
      old && p.initial?.where === p.where ? old[1] : p.where === 'path' ? '{{' + p.name + '}}' : ''
    return [p.name, value, kind, p.description]
  })
  const keep = (r: ParamRow) => !r[0] || r[4] || !locations.includes(r[2].toLowerCase() as Location)
  // 以原来的试调行作为顺序基准，重命名或改说明时保留多值和禁用状态。
  const updates = new Map(draft.parameters.flatMap((p, i) =>
    p.initial?.where === 'query' && p.where === 'query' ? [[p.initial.name, rows[i]!] as const] : []))
  const existing = new Set<ParamRow>()
  const retained: ParamRow[] = []
  for (const row of item.params) {
    const update = row[2] === 'Query' && row[0] ? updates.get(row[0]) : undefined
    if (update) {
      existing.add(update)
      retained.push([update[0], row[1], row[2], update[3], ...row.slice(4)] as ParamRow)
    } else if (keep(row)) retained.push(row)
  }
  item.params = [
    ...rows.filter(r => r[2] === 'Path'),
    ...retained,
    ...rows.filter(r => r[2] !== 'Header' && r[2] !== 'Path' && !existing.has(r)),
  ]
  item.headers = [...rows.filter((r) => r[2] === 'Header'), ...item.headers.filter(keep)]
  item.docSections = [
    ...sectionsOf(draft.parameters),
    ...(item.docSections ?? []).filter((s) => !isParameter(s)),
  ]
}

/** 仅更新可编辑字段。未知参数、已有约束与共享引用均保留，不序列化调试表单。 */
export function applyOnlineDocumentation(raw: JsonObject, draft: DocumentationDraft) {
  const contract = { ...asObject(raw.contract) }
  if (httpMethods.includes(draft.method)) {
    contract.method = draft.method
    contract.path = draft.path
  }
  const old = Array.isArray(contract.parameters) ? contract.parameters : []
  const byName = new Map(old.map((v) => [String(v?.in) + '|' + v?.name, v]))
  const parameters = draft.parameters.map((p) => {
    const prev = p.initial && asObject(byName.get(p.initial.where + '|' + p.initial.name))
    const param: JsonObject = { ...prev, name: p.name, in: p.where, required: p.required }
    if (!prev || p.description !== p.initial?.description) param.description = p.description
    if (!prev || p.type !== p.initial?.type) {
      param.schema = { type: p.type }
      delete param.example
      delete param.examples
    }
    return param
  })
  const other = old.filter((v) => !v?.name || !locations.includes(v.in))
  if (definition(draft.parameters) !== draft.initialParameters)
    contract.parameters = [...parameters, ...other]
  for (const { status, schema } of draft.additions ?? []) {
    const responses = { ...asObject(contract.responses) }
    const node = { ...asObject(status === 'request' ? contract.requestBody : responses[status]) }
    node.content = { ...asObject(node.content), 'application/json': { schema } }
    if (status === 'request') contract.requestBody = node
    else {
      node.description ??= '响应 ' + status
      responses[status] = node
      contract.responses = responses
    }
  }
  const manual = {
    ...asObject(raw.manual),
    summary: draft.name,
    description: draft.description,
    fieldDescriptions: draft.fieldDescriptions,
  }
  return { ...raw, contract, manual }
}
