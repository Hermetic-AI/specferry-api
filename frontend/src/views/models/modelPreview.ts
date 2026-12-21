import type { ModelSchema } from '@/mocks/models'
type Schema = Record<string, unknown>

export function asObject(value: unknown): Schema {
  return value && typeof value === 'object' && !Array.isArray(value) ? (value as Schema) : {}
}

export function localSchema(model: ModelSchema) {
  return {
    type: 'object',
    description: model.description,
    properties: Object.fromEntries(
      model.fields.map(([name, type, description]) => [
        name,
        { ...(type === 'date' ? { type: 'string', format: 'date' } : { type }), description },
      ]),
    ),
    required: model.fields.filter((f) => f[3]).map((f) => f[0]),
  }
}
export interface PreviewField {
  name: string
  uid: string
  type: string
  desc: string
  req: boolean
  depth: number
  last: boolean
  children: PreviewField[]
  value: unknown
}

// 独立跟踪每条路径，允许兄弟字段重复引用同一模型，同时限制递归和超大展开。
export function previewTree(schema: unknown, library: Map<string, unknown>, variant = 0) {
  let remaining = 1500
  let truncated = false
  function build(
    input: unknown,
    name: string,
    uid: string,
    depth: number,
    ancestors: Set<unknown>,
    req: boolean,
    last: boolean,
  ): PreviewField {
    const raw = asObject(input)
    const node: PreviewField = {
      name,
      uid,
      type: 'any',
      desc: String(raw.description ?? ''),
      req,
      depth,
      last,
      children: [],
      value: null,
    }
    const visited = new Set(ancestors)
    let current = raw
    while (typeof current.$ref === 'string' && current.$ref.startsWith('#/components/schemas/')) {
      const key = current.$ref
        .slice('#/components/schemas/'.length)
        .replaceAll('~1', '/')
        .replaceAll('~0', '~')
      if (!library.has(key) || visited.has(key)) {
        node.type = 'object'
        node.desc ||= key
        return node
      }
      visited.add(key)
      current = asObject(library.get(key))
    }
    const options = [current.oneOf, current.anyOf].find(Array.isArray)
    if (options?.length && depth < 8) {
      const option = build(
        options[variant % options.length],
        name,
        uid,
        depth + 1,
        visited,
        req,
        last,
      )
      return { ...option, depth, desc: node.desc || option.desc }
    }
    const values = Array.isArray(current.enum) ? current.enum : []
    const examples = Array.isArray(current.examples) ? current.examples : []
    const type = Array.isArray(current.type) ? current.type.find((t) => t !== 'null') : current.type
    node.type = values.length
      ? 'enum'
      : String(type ?? (current.properties ? 'object' : current.items ? 'array' : 'any'))
    node.desc ||= String(
      current.description ?? current.title ?? (values.length ? values.join('、') : ''),
    )
    if (depth >= 8 || --remaining < 0) {
      truncated = true
      return node
    }
    if (node.type === 'array') {
      if (current.items) {
        const item = build(current.items, name, uid, depth + 1, visited, false, true)
        node.children = item.children
        node.value = [item.value]
      } else node.value = []
    } else if (current.properties || node.type === 'object') {
      const required = new Set(Array.isArray(current.required) ? current.required : [])
      const entries = Object.entries(asObject(current.properties))
      for (const [i, [key, part]] of entries.entries()) {
        if (remaining <= 0) break
        node.children.push(
          build(
            part,
            key,
            uid + '/' + key.replaceAll('~', '~0').replaceAll('/', '~1'),
            depth + 1,
            visited,
            required.has(key),
            i === entries.length - 1,
          ),
        )
      }
      node.value = Object.fromEntries(node.children.map((f) => [f.name, f.value]))
    } else if (node.type === 'number' || node.type === 'integer') node.value = variant
    else if (node.type === 'boolean') node.value = variant === 0
    else if (node.type === 'string') {
      const date = new Date(Date.now() + variant * 86400000).toISOString()
      node.value =
        current.format === 'date'
          ? date.slice(0, 10)
          : current.format === 'date-time'
            ? date
            : current.format === 'email'
              ? 'user@example.com'
              : variant
                ? name
                : 'string'
    }
    if (raw.example !== undefined) node.value = raw.example
    else if (current.example !== undefined) node.value = current.example
    else if (examples.length) node.value = examples[variant % examples.length]
    else if (current.default !== undefined) node.value = current.default
    else if (values.length) node.value = values[variant % values.length]
    else if (current.const !== undefined) node.value = current.const
    return node
  }
  const root = build(schema, '$', '', 0, new Set(), false, true)
  return { root, truncated: truncated || remaining <= 0 }
}

// 高亮只生成文本片段，Schema 和样例内容始终由 Vue 转义。
export function highlightJson(text: string) {
  const path: string[] = []
  return text.split('\n').map((line) => {
    const tokens: { text: string; style?: string }[] = []
    let pos = 0,
      uid = ''
    const indent = (line.match(/^ */)?.[0].length ?? 0) / 2
    for (const m of line.matchAll(
      /"(?:\\.|[^"\\])*"|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?|true|false|null/g,
    )) {
      if (pos < m.index!) tokens.push({ text: line.slice(pos, m.index) })
      pos = m.index! + m[0].length
      const style =
        line[pos] === ':' ? 'key' : m[0][0] === '"' ? 'str' : /^-?\d/.test(m[0]) ? 'num' : 'lit'
      if (style === 'key') {
        path.length = Math.max(0, indent - 1)
        path.push((JSON.parse(m[0]) as string).replaceAll('~', '~0').replaceAll('/', '~1'))
        uid = '/' + path.filter((k) => k !== undefined).join('/')
      }
      tokens.push({ text: m[0], style })
    }
    if (pos < line.length) tokens.push({ text: line.slice(pos) })
    return { uid, tokens }
  })
}
