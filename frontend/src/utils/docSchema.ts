import type { DocField } from './apiDocumentation'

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
export function schema(fields: DocField[], includeExamples = true): Schema {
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
    if (includeExamples && f.example !== undefined) node.example = f.example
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
