import { parser as java } from '@lezer/java'
import { parser as python } from '@lezer/python'
import type { SyntaxNode } from '@lezer/common'
type Obj = Record<string, unknown>
export function scan(files: { name: string; text: string }[]) {
  const models = new Map<string, Obj>(),
    apis: { method: string; path: string; summary: string; contract: Obj }[] = [],
    warnings: string[] = []
  const refs = new Set<string>()
  function type(t: string): Obj {
    t = t.trim()
    const list = t.match(/^(List|list|Set|ResponseEntity)[<[](.+)[>\]]$/)
    if (list)
      return list[1] === 'ResponseEntity'
        ? type(list[2]!)
        : { type: 'array', items: type(list[2]!) }
    if (/^(String|str|UUID|LocalDate|LocalDateTime)$/.test(t)) return { type: 'string' }
    if (/^(int|Integer|long|Long|short)$/.test(t)) return { type: 'integer' }
    if (/^(double|Double|float|BigDecimal)$/.test(t)) return { type: 'number' }
    if (/^(bool|boolean|Boolean)$/.test(t)) return { type: 'boolean' }
    if (/^[A-Z]\w*$/.test(t)) {
      refs.add(t)
      return { $ref: '#/components/schemas/' + t }
    }
    warnings.push('未知类型 ' + t)
    return {}
  }
  function media(t: string) {
    return { 'application/json': { schema: type(t) } }
  }
  for (const { name, text } of files) {
    const py = name.endsWith('.py')
    const tree = (py ? python : java).parse(text)
    function read(n?: SyntaxNode | null) {
      return n ? text.slice(n.from, n.to) : ''
    }
    function comment(n: SyntaxNode) {
      return /Comment/.test(n.prevSibling?.name ?? '')
        ? read(n.prevSibling)
            .replace(/^[#/*\s]+|[*/\s]+$/g, '')
            .trim()
        : ''
    }
    tree.iterate({
      enter(cursor) {
        const n = cursor.node
        if (n.type.isError) {
          warnings.push(name + ' 存在语法问题')
          return false
        }
        if (
          n.name !== (py ? 'ClassDefinition' : 'ClassDeclaration') &&
          n.name !== 'DecoratedStatement'
        )
          return
        const cls = read(n.getChild(py ? 'VariableName' : 'Definition'))
        const body = n.getChild(py ? 'Body' : 'ClassBody')
        const head = text.slice(n.from, body?.from ?? n.to)
        if (body && (!py || head.includes('BaseModel')) && !head.includes('Controller')) {
          const fields: Obj = Object.create(null)
          for (const field of body.getChildren(py ? 'AssignStatement' : 'FieldDeclaration')) {
            const key = read(
              py
                ? field.getChild('VariableName')
                : field.getChild('VariableDeclarator')?.getChild('Definition'),
            )
            const t = py
              ? read(field.getChild('TypeDef')).replace(/^:/, '')
              : read(
                  field.getChild('GenericType') ??
                    field.getChild('TypeName') ??
                    field.getChild('PrimitiveType') ??
                    field.getChild('IntegralType'),
                )
            if (!key || !t || /\bstatic\b/.test(read(field))) {
              warnings.push(name + ' 跳过字段 ' + key)
              continue
            }
            fields[key] = {
              ...type(t),
              description:
                read(field).match(/description\s*=\s*["']([^"']+)/)?.[1] || comment(field),
            }
          }
          if (Object.keys(fields).length) {
            if (models.has(cls)) throw Error('模型重名 ' + cls)
            models.set(cls, { type: 'object', properties: fields, description: comment(n) })
          }
        }
        const prefix =
          head.match(/@RequestMapping\s*\(\s*(?:value\s*=\s*|path\s*=\s*)?"([^"]*)"/)?.[1] ?? ''
        for (const m of py ? [n] : (body?.getChildren('MethodDeclaration') ?? [])) {
          const fn = py ? m.getChild('FunctionDefinition') : m
          if (!fn) continue
          const code = read(py ? n.getChild('Decorator') : m.getChild('Modifiers'))
          const route = py
            ? code.match(/@\w+\.(get|post|put|patch|delete)\s*\(\s*['"]([^'"]+)['"]/)
            : code.match(
                /@(Get|Post|Put|Patch|Delete)Mapping\b(?:\s*\(\s*(?:(?:value|path)\s*=\s*)?"([^"]*)")?/,
              )
          if (!route) continue
          if (!py && route[2] === undefined && /Mapping\s*\(/.test(code)) {
            warnings.push(name + ' 跳过动态路径')
            continue
          }
          const path = ('/' + prefix + '/' + (route[2] ?? '')).replace(/\/+/g, '/'),
            method = route[1]!.toUpperCase()
          const result = py
            ? (code.match(/response_model\s*=\s*([\w[\]]+)/)?.[1] ??
              read(fn.getChild('TypeDef')).replace(/^->/, ''))
            : read(fn.getChild('GenericType') ?? fn.getChild('TypeName'))
          const params = read(fn.getChild(py ? 'ParamList' : 'FormalParameters'))
          const input = (
            py ? params.match(/\w+\s*:\s*([A-Z]\w*)/) : params.match(/@RequestBody\s+([\w<>]+)/)
          )?.[1]
          const summary =
            code.match(/summary\s*=\s*["']([^"']+)/)?.[1] ||
            comment(m) ||
            (py ? read(fn.getChild('Body')).match(/^:\s*"""([\s\S]+?)"""/)?.[1] : '') ||
            read(fn.getChild(py ? 'VariableName' : 'Definition'))
          const parameters = Array.from(path.matchAll(/\{(\w+)\}/g), (v) => ({
            name: v[1],
            in: 'path',
            required: true,
            schema: { type: 'string' },
          }))
          apis.push({
            method,
            path,
            summary,
            contract: {
              method,
              path,
              parameters,
              ...(input ? { requestBody: { content: media(input) } } : {}),
              responses: {
                '200': { description: 'OK', ...(result ? { content: media(result) } : {}) },
              },
            },
          })
        }
      },
    })
  }
  return { models, apis, warnings: [...new Set(warnings)], refs }
}
