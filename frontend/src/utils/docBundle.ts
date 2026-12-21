import { dump } from 'js-yaml'
import { selectOpenApiOperations } from '@/formats/openapiConflicts'
import { paramNames, type PublicDoc } from './apiDocumentation'
import { schema } from './docSchema'
import { downloadDocument, downloadDocs, exportDocMarkdown } from './docExport'

export type DocFormat = 'md' | 'html' | 'json' | 'yaml'
export interface Entry {
  id?: string
  operationId?: string
  doc: PublicDoc
  directory: string
}

export function planDocumentSpec(entries: Entry[], keep: Record<string, string>) {
  return selectOpenApiOperations(entries.map((item) => ({
    method: item.doc.method,
    path: item.doc.path,
    name: item.doc.name,
    id: item.id,
    operationId: item.operationId,
    item,
  })), keep)
}

export function documentSpec(title: string, entries: Entry[]) {
  const paths: Record<string, Record<string, unknown>> = Object.create(null)
  const plan = planDocumentSpec(entries, {})
  if (plan.blocked) throw new Error(plan.errors.join('、'))
  for (const { doc, directory, operationId } of plan.selected) {
    const method = doc.method.toLowerCase()
    const parameters: Record<string, unknown>[] = []
    const responses: Record<string, Record<string, unknown>> = {}
    const op: Record<string, unknown> = {
      summary: doc.name,
      description: doc.description,
      parameters,
      responses,
    }
    if (directory) op.tags = [directory]
    if (operationId) op.operationId = operationId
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
  return { spec: { openapi: '3.1.0', info: { title, version: '1.0.0' }, paths }, skipped: plan.skipped.length }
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
  if (skipped) return '已跳过 ' + skipped + ' 个非 HTTP 接口'
}
