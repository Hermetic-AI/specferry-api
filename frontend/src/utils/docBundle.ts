import { dump } from 'js-yaml'
import { httpMethods } from '@/mocks/apis'
import { paramNames, type DocField, type PublicDoc } from './apiDocumentation'
import { downloadDocument, downloadDocs, exportDocMarkdown } from './docExport'

export type DocFormat = 'md' | 'html' | 'json' | 'yaml'
export interface Entry {
  doc: PublicDoc
  directory: string
}
type Schema = {
  type: string
  description?: string
  properties?: Record<string, Schema>
  items?: Schema
  required?: string[]
  example?: unknown
  format?: string
}

// 用文档的字段层级构造独立的 schema，不读取调试请求的值。
function schema(fields: DocField[]): Schema {
  let root: Schema = { type: 'object' }
  const stack: Schema[] = [root]
  for (const f of fields) {
    const array = f.type.endsWith('[]')
    const type = f.type.replace(/\[\]$/, '')
    const leaf: Schema = {
      type: ['integer', 'boolean', 'object', 'number', 'string', 'null'].includes(type)
        ? type
        : 'string',
    }
    if (type === 'file') leaf.format = 'binary'
    const node: Schema = array ? { type: 'array', items: leaf } : leaf
    if (f.description) node.description = f.description
    if (f.example !== undefined) node.example = f.example
    stack[f.depth + 1] = leaf
    if (!f.depth && fields.length && (f.name === '[]' || f.name === '$')) {
      root = node
      continue
    }
    const parent = stack[f.depth]
    if (!parent) continue
    parent.properties ??= Object.create(null) as Record<string, Schema>
    parent.properties[f.name] = node
    if (f.required) (parent.required ??= []).push(f.name)
  }
  return root
}

export function documentSpec(title: string, entries: Entry[]) {
  const paths: Record<string, Record<string, unknown>> = Object.create(null)
  let skipped = 0
  for (const { doc, directory } of entries) {
    const method = doc.method.toLowerCase()
    if (!httpMethods.some((m) => m === doc.method) || paths[doc.path]?.[method]) {
      skipped++
      continue
    }
    const parameters: Record<string, unknown>[] = []
    const responses: Record<string, Record<string, unknown>> = {}
    const op: Record<string, unknown> = {
      summary: doc.name,
      description: doc.description,
      parameters,
      responses,
    }
    if (directory) op.tags = [directory]
    for (const section of doc.sections) {
      const where = Object.entries(paramNames).find(([, label]) => label === section.title)?.[0]
      if (where) {
        let start = 0
        while (start < section.fields.length) {
          const field = section.fields[start]!
          let end = start + 1
          while (end < section.fields.length && section.fields[end]!.depth > 0) end++
          const group = section.fields.slice(start, end)
          group[0] = { ...field, name: '$' }
          parameters.push({
            name: field.name,
            in: where,
            required: where === 'path' || field.required,
            description: field.description,
            schema: schema(group),
          })
          start = end
        }
        continue
      }
      const [name, raw] = section.title.split(' · ')
      const status = name?.match(/^响应 ([1-5][0-9X]{2}|default)$/i)?.[1]
      if (!status && name !== '请求体') continue
      const node = status
        ? (responses[status] ??= { description: section.description || name })
        : ((op.requestBody ??= { description: section.description }) as Record<string, unknown>)
      if (!section.fields.length && !raw) continue
      const mime = raw?.includes('/')
        ? raw
        : raw === 'multipart'
          ? 'multipart/form-data'
          : raw === 'form-urlencoded'
            ? 'application/x-www-form-urlencoded'
            : raw === 'text'
              ? 'text/plain'
              : 'application/json'
      const content = (node.content ??= Object.create(null)) as Record<string, unknown>
      content[mime] = { schema: schema(section.fields) }
    }
    for (const [, key] of doc.path.matchAll(/\{([^{}]+)\}/g)) {
      if (!parameters.some((p) => p.in === 'path' && p.name === key))
        parameters.push({ in: 'path', name: key, required: true, schema: { type: 'string' } })
    }
    if (!Object.keys(responses).length) responses.default = { description: '响应' }
    ;(paths[doc.path] ??= {})[method] = op
  }
  return { spec: { openapi: '3.1.0', info: { title, version: '1.0.0' }, paths }, skipped }
}

export function downloadBundle(title: string, entries: Entry[], format: DocFormat) {
  if (format === 'html')
    return downloadDocs(
      title,
      entries.map((e) => e.doc),
    )
  if (format === 'md') {
    const parts = entries.map(
      ({ doc, directory }) =>
        (directory ? '目录 · ' + directory.replace(/[<>\r\n]/g, ' ') + '\n\n' : '') +
        exportDocMarkdown(doc),
    )
    return downloadDocument(title, parts.join('\n---\n\n'), 'md')
  }
  const { spec, skipped } = documentSpec(title, entries)
  if (skipped === entries.length) return '没有可导出的 HTTP 接口，请选择 Markdown 或 HTML'
  downloadDocument(
    title,
    format === 'json' ? JSON.stringify(spec, null, 2) : dump(spec, { lineWidth: -1 }),
    format,
  )
  if (skipped) return '已跳过 ' + skipped + ' 个非 HTTP 或方法和路径重复的接口'
}
