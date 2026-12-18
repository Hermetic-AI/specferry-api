/**
 * 受限脚本解释器（无 eval / 无 new Function，纯 AST 解释执行）。
 * 支持 Bruno 风格的常用前后置脚本子集：
 *   let x = ...; if (...) { ... } else { ... }
 *   表达式、成员/下标、调用、模板字符串、数组/对象字面量
 * 内置 API（由调用方注入上下文）：
 *   前置：setRun(k,v) setEnv(k,v) unsetRun(k) getEnv(k) $uuid $timestamp ...
 *   后置：status() statusText() header(name) headers() body() json() jsonPath(path, fallback?)
 *         duration() size() 以及断言 assert/assertEq/assertContains/assertMatch/expect(...)
 * 限制：单脚本最多执行 20000 步，防止死循环；不提供任何宿主 I/O。
 */
import { getByJsonPath } from '@/vars/jsonpath'

export type ScriptPhase = 'pre' | 'post'

export interface ScriptAssertion {
  name: string
  pass: boolean
  detail?: string
}

export interface ScriptContext {
  phase: ScriptPhase
  vars: Record<string, string>
  /** 脚本 setRun/setEnv 写入集合（由调用方决定如何落盘） */
  setRun: (key: string, value: unknown) => void
  setEnv?: (key: string, value: unknown) => void
  status?: () => number
  statusText?: () => string
  header?: (name: string) => string | undefined
  headers?: () => Record<string, string>
  body?: () => string
  json?: () => unknown
  duration?: () => number
  size?: () => number
  dynamic?: (name: string) => string | null
  /** 日志 / 断言明细脱敏（隐藏 secret 原值） */
  mask?: (text: string) => string
}

export interface ScriptRunResult {
  ok: boolean
  error?: string
  assertions: ScriptAssertion[]
  logs: string[]
  /** 脚本声明的变量（runVars） */
  runs: Record<string, string>
  /** 脚本声明的环境变量修改 */
  envs: Record<string, string>
  /** 通过 expect/assert 失败中的第一条消息 */
  failures: string[]
}

/* ------------------------------------------------------------------ */
/* 词法分析                                                             */
/* ------------------------------------------------------------------ */

type TokType =
  | 'num'
  | 'str'
  | 'tpl'
  | 'ident'
  | 'punct'
  | 'eof'

interface Token {
  type: TokType
  value: string
  pos: number
  /** 模板字符串分段：strings 与 exprs 交替（仅在 type='tpl'） */
  tplStrings?: string[]
  tplExprs?: string[]
}

const PUNCT = [
  '===',
  '!==',
  '==',
  '!=',
  '<=',
  '>=',
  '&&',
  '||',
  '??',
  '=>',
  '**',
  '?.',
  '++',
  '--',
  '+=',
  '-=',
  '...',
  '=',
  '+',
  '-',
  '*',
  '/',
  '%',
  '<',
  '>',
  '!',
  '?',
  ':',
  '.',
  ',',
  ';',
  '(',
  ')',
  '{',
  '}',
  '[',
  ']',
]

class ScriptError extends Error {
  constructor(
    message: string,
    public readonly line = 0,
  ) {
    super(line ? `第 ${line} 行：${message}` : message)
  }
}

function lineOf(src: string, pos: number): number {
  let line = 1
  for (let i = 0; i < pos && i < src.length; i++) if (src[i] === '\n') line++
  return line
}

function tokenize(src: string): Token[] {
  const out: Token[] = []
  let i = 0
  const n = src.length
  while (i < n) {
    const ch = src[i]!
    if (/\s/.test(ch)) {
      i++
      continue
    }
    // 注释
    if (ch === '/' && src[i + 1] === '/') {
      while (i < n && src[i] !== '\n') i++
      continue
    }
    if (ch === '/' && src[i + 1] === '*') {
      i += 2
      while (i < n && !(src[i] === '*' && src[i + 1] === '/')) i++
      i += 2
      continue
    }
    // 数字
    if (/[0-9]/.test(ch)) {
      const start = i
      while (i < n && /[0-9._]/.test(src[i]!)) i++
      if (src[i] === 'e' || src[i] === 'E') {
        i++
        if (src[i] === '+' || src[i] === '-') i++
        while (i < n && /[0-9]/.test(src[i]!)) i++
      }
      out.push({ type: 'num', value: src.slice(start, i).replaceAll('_', ''), pos: start })
      continue
    }
    // 字符串
    if (ch === '"' || ch === "'") {
      const quote = ch
      const start = i
      i++
      let val = ''
      while (i < n && src[i] !== quote) {
        if (src[i] === '\\') {
          const nx = src[i + 1]
          i += 2
          if (nx === 'n') val += '\n'
          else if (nx === 't') val += '\t'
          else if (nx === 'r') val += '\r'
          else if (nx === 'u') {
            const hex = src.slice(i, i + 4)
            val += String.fromCharCode(parseInt(hex, 16) || 0)
            i += 4
          } else val += nx ?? ''
        } else {
          val += src[i]
          i++
        }
      }
      if (src[i] !== quote) throw new ScriptError('字符串缺少结束引号', lineOf(src, start))
      i++
      out.push({ type: 'str', value: val, pos: start })
      continue
    }
    // 模板字符串（支持 ${expr}）
    if (ch === '`') {
      const start = i
      i++
      const strings: string[] = []
      const exprs: string[] = []
      let cur = ''
      while (i < n && src[i] !== '`') {
        if (src[i] === '\\') {
          const nx = src[i + 1]
          i += 2
          if (nx === 'n') cur += '\n'
          else if (nx === 't') cur += '\t'
          else cur += nx ?? ''
          continue
        }
        if (src[i] === '$' && src[i + 1] === '{') {
          strings.push(cur)
          cur = ''
          i += 2
          let depth = 1
          let expr = ''
          while (i < n && depth > 0) {
            if (src[i] === '{') depth++
            else if (src[i] === '}') {
              depth--
              if (depth === 0) {
                i++
                break
              }
            }
            expr += src[i]
            i++
          }
          exprs.push(expr)
          continue
        }
        cur += src[i]
        i++
      }
      if (src[i] !== '`') throw new ScriptError('模板字符串缺少结束反引号', lineOf(src, start))
      i++
      strings.push(cur)
      out.push({ type: 'tpl', value: '', pos: start, tplStrings: strings, tplExprs: exprs })
      continue
    }
    // 标识符 / 关键字（允许 $ 与 _ 开头，支持中文）
    if (/[$_A-Za-z\u4e00-\u9fa5]/.test(ch)) {
      const start = i
      while (i < n && /[$_A-Za-z0-9\u4e00-\u9fa5]/.test(src[i]!)) i++
      out.push({ type: 'ident', value: src.slice(start, i), pos: start })
      continue
    }
    // 运算符 / 标点
    let matched = ''
    for (const p of PUNCT) {
      if (src.startsWith(p, i)) {
        matched = p
        break
      }
    }
    if (matched) {
      out.push({ type: 'punct', value: matched, pos: i })
      i += matched.length
      continue
    }
    throw new ScriptError(`无法识别的字符「${ch}」`, lineOf(src, i))
  }
  out.push({ type: 'eof', value: '', pos: n })
  return out
}

/* ------------------------------------------------------------------ */
/* 语法分析                                                             */
/* ------------------------------------------------------------------ */

type Node =
  | { type: 'lit'; value: unknown }
  | { type: 'ident'; name: string }
  | { type: 'array'; items: Node[] }
  | { type: 'object'; props: { key: string; value: Node }[] }
  | { type: 'unary'; op: string; arg: Node }
  | { type: 'binary'; op: string; left: Node; right: Node }
  | { type: 'logical'; op: string; left: Node; right: Node }
  | { type: 'cond'; test: Node; cons: Node; alt: Node }
  | { type: 'member'; obj: Node; prop: Node; computed: boolean; optional?: boolean }
  | { type: 'call'; callee: Node; args: Node[]; optional?: boolean }
  | { type: 'assign'; target: Node; op: string; value: Node }
  | { type: 'update'; target: Node; op: string; prefix: boolean }
  | { type: 'template'; strings: string[]; exprs: Node[] }
  | { type: 'decl'; kind: 'let' | 'const' | 'var'; name: string; init: Node | null }
  | { type: 'exprStmt'; expr: Node }
  | { type: 'block'; body: Node[] }
  | { type: 'if'; test: Node; cons: Node; alt: Node | null }
  | { type: 'return'; value: Node | null }

class Parser {
  private idx = 0
  constructor(private readonly tokens: Token[]) {}

  private peek(): Token {
    return this.tokens[this.idx] ?? { type: 'eof', value: '', pos: 0 }
  }
  private next(): Token {
    const t = this.peek()
    if (this.idx < this.tokens.length - 1) this.idx++
    return t
  }
  private isPunct(v: string): boolean {
    const t = this.peek()
    return t.type === 'punct' && t.value === v
  }
  private isIdent(v: string): boolean {
    const t = this.peek()
    return t.type === 'ident' && t.value === v
  }
  private eatPunct(v: string): boolean {
    if (this.isPunct(v)) {
      this.next()
      return true
    }
    return false
  }
  private expectPunct(v: string): void {
    if (!this.eatPunct(v)) throw new ScriptError(`期望「${v}」，实际为「${this.peek().value}」`)
  }

  parseProgram(): Node[] {
    const out: Node[] = []
    while (this.peek().type !== 'eof') {
      const stmt = this.parseStatement()
      if (stmt) out.push(stmt)
      while (this.eatPunct(';')) {
        /* 分隔符 */
      }
    }
    return out
  }

  private parseStatement(): Node | null {
    if (this.eatPunct(';')) return null
    if (this.eatPunct('{')) {
      const body: Node[] = []
      while (!this.isPunct('}') && this.peek().type !== 'eof') {
        const s = this.parseStatement()
        if (s) body.push(s)
        while (this.eatPunct(';')) {
          /* 分隔符 */
        }
      }
      this.expectPunct('}')
      return { type: 'block', body }
    }
    const t = this.peek()
    if (t.type === 'ident' && (t.value === 'let' || t.value === 'const' || t.value === 'var')) {
      this.next()
      const nameTok = this.next()
      if (nameTok.type !== 'ident') throw new ScriptError('变量声明缺少名称')
      let init: Node | null = null
      if (this.eatPunct('=')) init = this.parseExpression()
      return { type: 'decl', kind: t.value, name: nameTok.value, init }
    }
    if (this.isIdent('if')) {
      this.next()
      this.expectPunct('(')
      const test = this.parseExpression()
      this.expectPunct(')')
      const cons = this.parseStatement() ?? { type: 'block', body: [] }
      let alt: Node | null = null
      if (this.isIdent('else')) {
        this.next()
        alt = this.parseStatement()
      }
      return { type: 'if', test, cons, alt }
    }
    if (this.isIdent('return')) {
      this.next()
      if (this.isPunct(';') || this.isPunct('}') || this.peek().type === 'eof')
        return { type: 'return', value: null }
      return { type: 'return', value: this.parseExpression() }
    }
    const expr = this.parseExpression()
    return { type: 'exprStmt', expr }
  }

  private parseExpression(): Node {
    return this.parseAssignment()
  }

  private parseAssignment(): Node {
    const left = this.parseConditional()
    const t = this.peek()
    if (t.type === 'punct' && ['=', '+=', '-=', '*=', '/='].includes(t.value)) {
      this.next()
      const value = this.parseAssignment()
      return { type: 'assign', target: left, op: t.value, value }
    }
    return left
  }

  private parseConditional(): Node {
    const test = this.parseNullish()
    if (this.eatPunct('?')) {
      const cons = this.parseAssignment()
      this.expectPunct(':')
      const alt = this.parseAssignment()
      return { type: 'cond', test, cons, alt }
    }
    return test
  }

  private parseNullish(): Node {
    let left = this.parseLogicalOr()
    while (this.eatPunct('??')) {
      left = { type: 'logical', op: '??', left, right: this.parseLogicalOr() }
    }
    return left
  }
  private parseLogicalOr(): Node {
    let left = this.parseLogicalAnd()
    while (this.eatPunct('||')) {
      left = { type: 'logical', op: '||', left, right: this.parseLogicalAnd() }
    }
    return left
  }
  private parseLogicalAnd(): Node {
    let left = this.parseEquality()
    while (this.eatPunct('&&')) {
      left = { type: 'logical', op: '&&', left, right: this.parseEquality() }
    }
    return left
  }
  private parseEquality(): Node {
    let left = this.parseRelational()
    for (;;) {
      const t = this.peek()
      if (t.type === 'punct' && ['==', '!=', '===', '!=='].includes(t.value)) {
        this.next()
        left = { type: 'binary', op: t.value, left, right: this.parseRelational() }
      } else break
    }
    return left
  }
  private parseRelational(): Node {
    let left = this.parseAdditive()
    for (;;) {
      const t = this.peek()
      if (t.type === 'punct' && ['<', '>', '<=', '>='].includes(t.value)) {
        this.next()
        left = { type: 'binary', op: t.value, left, right: this.parseAdditive() }
      } else break
    }
    return left
  }
  private parseAdditive(): Node {
    let left = this.parseMultiplicative()
    for (;;) {
      const t = this.peek()
      if (t.type === 'punct' && (t.value === '+' || t.value === '-')) {
        this.next()
        left = { type: 'binary', op: t.value, left, right: this.parseMultiplicative() }
      } else break
    }
    return left
  }
  private parseMultiplicative(): Node {
    let left = this.parseUnary()
    for (;;) {
      const t = this.peek()
      if (t.type === 'punct' && (t.value === '*' || t.value === '/' || t.value === '%')) {
        this.next()
        left = { type: 'binary', op: t.value, left, right: this.parseUnary() }
      } else break
    }
    return left
  }
  private parseUnary(): Node {
    const t = this.peek()
    if (t.type === 'punct' && (t.value === '!' || t.value === '-' || t.value === '+')) {
      this.next()
      return { type: 'unary', op: t.value, arg: this.parseUnary() }
    }
    if (t.type === 'ident' && t.value === 'typeof') {
      this.next()
      return { type: 'unary', op: 'typeof', arg: this.parseUnary() }
    }
    if (t.type === 'punct' && (t.value === '++' || t.value === '--')) {
      this.next()
      return { type: 'update', target: this.parseUnary(), op: t.value, prefix: true }
    }
    return this.parsePostfix()
  }
  private parsePostfix(): Node {
    let node = this.parsePrimary()
    for (;;) {
      if (this.eatPunct('.')) {
        const nameTok = this.next()
        if (nameTok.type !== 'ident') throw new ScriptError('属性访问缺少名称')
        node = { type: 'member', obj: node, prop: { type: 'lit', value: nameTok.value }, computed: false }
      } else if (this.eatPunct('?.')) {
        if (this.eatPunct('[')) {
          const prop = this.parseExpression()
          this.expectPunct(']')
          node = { type: 'member', obj: node, prop, computed: true, optional: true }
        } else if (this.isPunct('(')) {
          const args = this.parseArgs()
          node = { type: 'call', callee: node, args, optional: true }
        } else {
          const nameTok = this.next()
          if (nameTok.type !== 'ident') throw new ScriptError('属性访问缺少名称')
          node = {
            type: 'member',
            obj: node,
            prop: { type: 'lit', value: nameTok.value },
            computed: false,
            optional: true,
          }
        }
      } else if (this.eatPunct('[')) {
        const prop = this.parseExpression()
        this.expectPunct(']')
        node = { type: 'member', obj: node, prop, computed: true }
      } else if (this.isPunct('(')) {
        const args = this.parseArgs()
        node = { type: 'call', callee: node, args }
      } else if (this.isPunct('++') || this.isPunct('--')) {
        const op = this.next().value
        node = { type: 'update', target: node, op, prefix: false }
      } else break
    }
    return node
  }
  private parseArgs(): Node[] {
    this.expectPunct('(')
    const args: Node[] = []
    if (!this.isPunct(')')) {
      do {
        args.push(this.parseExpression())
      } while (this.eatPunct(','))
    }
    this.expectPunct(')')
    return args
  }
  private parsePrimary(): Node {
    const t = this.peek()
    if (t.type === 'num') {
      this.next()
      return { type: 'lit', value: Number(t.value) }
    }
    if (t.type === 'str') {
      this.next()
      return { type: 'lit', value: t.value }
    }
    if (t.type === 'tpl') {
      this.next()
      const exprs = (t.tplExprs ?? []).map((raw) => {
        const p = new Parser(tokenize(raw))
        const nodes = p.parseProgram()
        return nodes.length === 1 && nodes[0]!.type === 'exprStmt'
          ? (nodes[0] as { expr: Node }).expr
          : ({ type: 'block', body: nodes } as Node)
      })
      return { type: 'template', strings: t.tplStrings ?? [''], exprs }
    }
    if (t.type === 'ident') {
      this.next()
      if (t.value === 'true') return { type: 'lit', value: true }
      if (t.value === 'false') return { type: 'lit', value: false }
      if (t.value === 'null') return { type: 'lit', value: null }
      if (t.value === 'undefined') return { type: 'lit', value: undefined }
      return { type: 'ident', name: t.value }
    }
    if (this.eatPunct('(')) {
      const e = this.parseExpression()
      this.expectPunct(')')
      return e
    }
    if (this.eatPunct('[')) {
      const items: Node[] = []
      if (!this.isPunct(']')) {
        do {
          if (this.isPunct(']')) break
          items.push(this.parseExpression())
        } while (this.eatPunct(','))
      }
      this.expectPunct(']')
      return { type: 'array', items }
    }
    if (this.eatPunct('{')) {
      const props: { key: string; value: Node }[] = []
      if (!this.isPunct('}')) {
        do {
          if (this.isPunct('}')) break
          const kt = this.next()
          let key: string
          if (kt.type === 'ident' || kt.type === 'str' || kt.type === 'num') key = kt.value
          else throw new ScriptError('对象字面量的键无效')
          if (this.eatPunct(':')) props.push({ key, value: this.parseExpression() })
          else props.push({ key, value: { type: 'ident', name: key } })
        } while (this.eatPunct(','))
      }
      this.expectPunct('}')
      return { type: 'object', props }
    }
    throw new ScriptError(`无法解析的表达式起始「${t.value || t.type}」`)
  }
}

/* ------------------------------------------------------------------ */
/* 求值器                                                               */
/* ------------------------------------------------------------------ */

interface Scope {
  parent: Scope | null
  vars: Map<string, { value: unknown; constant: boolean }>
}

function makeScope(parent: Scope | null = null): Scope {
  return { parent, vars: new Map() }
}
function scopeGet(scope: Scope, name: string): { value: unknown; constant: boolean } | null {
  let cur: Scope | null = scope
  while (cur) {
    const hit = cur.vars.get(name)
    if (hit) return hit
    cur = cur.parent
  }
  return null
}

function simpleJsonPath(data: unknown, path: string): unknown {
  return getByJsonPath(data, path)
}

function typeName(v: unknown): string {
  if (v === null) return 'null'
  if (Array.isArray(v)) return 'array'
  return typeof v
}

function deepEqual(a: unknown, b: unknown): boolean {
  if (Object.is(a, b)) return true
  if (typeof a !== typeof b) return false
  if (a && b && typeof a === 'object') {
    try {
      return JSON.stringify(a) === JSON.stringify(b)
    } catch {
      return false
    }
  }
  return false
}

function stringify(v: unknown): string {
  if (typeof v === 'string') return v
  if (v === undefined) return 'undefined'
  if (v === null) return 'null'
  if (typeof v === 'object') {
    try {
      return JSON.stringify(v)
    } catch {
      return String(v)
    }
  }
  return String(v)
}

function isBuiltinNamespace(obj: unknown): obj is Record<string, unknown> {
  if (!obj || typeof obj !== 'object' || Array.isArray(obj)) return false
  const tag = (obj as { __builtin?: unknown }).__builtin
  return tag === true
}

/** 成员方法（仅暴露安全白名单，不允许原型链污染访问） */
function callMethod(obj: unknown, prop: string, args: unknown[]): unknown {
  if (prop === '__proto__' || prop === 'prototype' || prop === 'constructor')
    throw new ScriptError('禁止访问原型属性')
  if (isBuiltinNamespace(obj)) {
    if (!Object.prototype.hasOwnProperty.call(obj, prop)) {
      throw new ScriptError(`内置对象不支持方法 ${prop}()`)
    }
    const fn = obj[prop]
    if (typeof fn === 'function') return (fn as (...a: unknown[]) => unknown)(...args)
    throw new ScriptError(`内置属性 ${prop} 不是方法`)
  }
  if (typeof obj === 'string') {
    switch (prop) {
      case 'toLowerCase':
        return obj.toLowerCase()
      case 'toUpperCase':
        return obj.toUpperCase()
      case 'trim':
        return obj.trim()
      case 'includes':
        return obj.includes(String(args[0] ?? ''))
      case 'startsWith':
        return obj.startsWith(String(args[0] ?? ''))
      case 'endsWith':
        return obj.endsWith(String(args[0] ?? ''))
      case 'split':
        return obj.split(String(args[0] ?? ''))
      case 'slice':
        return obj.slice(Number(args[0] ?? 0), args[1] === undefined ? undefined : Number(args[1]))
      case 'replace':
        return obj.replace(String(args[0] ?? ''), String(args[1] ?? ''))
      case 'replaceAll':
        return obj.replaceAll(String(args[0] ?? ''), String(args[1] ?? ''))
      case 'indexOf':
        return obj.indexOf(String(args[0] ?? ''))
      case 'substring':
        return obj.substring(Number(args[0] ?? 0), args[1] === undefined ? undefined : Number(args[1]))
      case 'toString':
        return obj
      default:
        throw new ScriptError(`字符串不支持方法 ${prop}()`)
    }
  }
  if (Array.isArray(obj)) {
    switch (prop) {
      case 'includes':
        return obj.includes(args[0])
      case 'join':
        return obj.join(String(args[0] ?? ','))
      case 'slice':
        return obj.slice(Number(args[0] ?? 0), args[1] === undefined ? undefined : Number(args[1]))
      case 'push':
        obj.push(...args)
        return obj.length
      case 'indexOf':
        return obj.indexOf(args[0])
      case 'filter':
      case 'map':
        throw new ScriptError('脚本沙箱不支持数组回调函数')
      default:
        throw new ScriptError(`数组不支持方法 ${prop}()`)
    }
  }
  if (typeof obj === 'number' && prop === 'toFixed')
    return obj.toFixed(Number(args[0] ?? 0))
  if (typeof obj === 'number' && prop === 'toString') return String(obj)
  throw new ScriptError(`值类型 ${typeName(obj)} 不支持方法 ${prop}()`)
}

/** 主入口：执行脚本，返回断言 / 变量改动 / 日志 / 错误 */
export function runScript(source: string, ctx: ScriptContext): ScriptRunResult {
  const result: ScriptRunResult = {
    ok: true,
    assertions: [],
    logs: [],
    runs: {},
    envs: {},
    failures: [],
  }
  const code = (source ?? '').trim()
  if (!code) return result

  let program: Node[]
  try {
    program = new Parser(tokenize(code)).parseProgram()
  } catch (err) {
    result.ok = false
    result.error = err instanceof Error ? err.message : String(err)
    return result
  }

  let steps = 0
  const step = (): void => {
    if (++steps > 20000) throw new ScriptError('脚本执行超过步数上限（20000），已中止')
  }

  const root = makeScope()
  const builtins = new Map<string, unknown>()
  const mask = ctx.mask ?? ((s: string): string => s)
  const pushLog = (line: string): void => {
    result.logs.push(mask(line))
  }

  const expectChain = (actual: unknown, negated: boolean): unknown => {
    const check = (pass: boolean, message: string, detail?: string): void => {
      const finalPass = negated ? !pass : pass
      result.assertions.push({
        name: mask(message),
        pass: finalPass,
        detail: mask(detail ?? `${stringify(actual)}${pass ? '' : ' 不满足期望'}`),
      })
      if (!finalPass) result.failures.push(message)
    }
    const api: Record<string, unknown> = {
      __builtin: true,
      toBe: (expected: unknown) => check(Object.is(actual, expected), `期望值严格等于 ${stringify(expected)}`, `${stringify(actual)} ${Object.is(actual, expected) ? '===' : '!=='} ${stringify(expected)}`),
      toEqual: (expected: unknown) => check(deepEqual(actual, expected), `期望值等于 ${stringify(expected)}`, `${stringify(actual)} 与 ${stringify(expected)}`),
      toContain: (expected: unknown) => {
        const ok = Array.isArray(actual)
          ? actual.includes(expected)
          : String(actual ?? '').includes(String(expected ?? ''))
        check(ok, `期望包含 ${stringify(expected)}`, `实际值包含情况：${ok ? '包含' : '不包含'}`)
      },
      toMatch: (pattern: unknown) => {
        let ok = false
        try {
          ok = new RegExp(String(pattern)).test(String(actual ?? ''))
        } catch {
          ok = false
        }
        check(ok, `期望匹配 /${String(pattern)}/`, `实际值 ${stringify(actual).slice(0, 120)}`)
      },
      toHaveLength: (expected: unknown) => {
        const len = Array.isArray(actual)
          ? actual.length
          : typeof actual === 'string'
            ? actual.length
            : typeof actual === 'object' && actual
              ? Object.keys(actual).length
              : 0
        check(len === Number(expected), `期望长度 ${String(expected)}`, `实际长度 ${len}`)
      },
      toBeGreaterThan: (expected: unknown) => check(Number(actual) > Number(expected), `期望大于 ${String(expected)}`, `实际值 ${stringify(actual)}`),
      toBeLessThan: (expected: unknown) => check(Number(actual) < Number(expected), `期望小于 ${String(expected)}`, `实际值 ${stringify(actual)}`),
      toBeTruthy: () => check(!!actual, '期望为真值', `实际值 ${stringify(actual)}`),
      toBeFalsy: () => check(!actual, '期望为假值', `实际值 ${stringify(actual)}`),
      toBeNull: () => check(actual === null, '期望为 null', `实际值 ${stringify(actual)}`),
      toBeDefined: () => check(actual !== undefined, '期望已定义', `实际值 ${stringify(actual)}`),
    }
    return negated
      ? api
      : Object.assign(api, {
          get not() {
            return expectChain(actual, true)
          },
        })
  }

  const addAssertion = (name: string, pass: boolean, detail?: string): void => {
    result.assertions.push({ name: mask(name), pass, detail: detail === undefined ? undefined : mask(detail) })
    if (!pass) result.failures.push(name)
  }

  const register = (name: string, fn: (...args: unknown[]) => unknown): void => {
    builtins.set(name, fn)
  }

  register('setRun', (k, v) => {
    if (k === undefined || k === null) return
    const key = String(k)
    const val = stringify(v ?? '')
    result.runs[key] = val
    ctx.setRun(key, val)
  })
  register('setEnv', (k, v) => {
    if (k === undefined || k === null) return
    const key = String(k)
    const val = stringify(v ?? '')
    result.envs[key] = val
    ctx.setEnv?.(key, val)
  })
  register('unsetRun', (k) => {
    if (k === undefined) return
    delete result.runs[String(k)]
    ctx.setRun(String(k), '')
  })
  register('getEnv', (k) => ctx.vars[String(k ?? '')] ?? '')
  register('log', (...args) => {
    pushLog(args.map(stringify).join(' '))
  })
  register('assert', (cond, msg) => {
    addAssertion(String(msg ?? 'assert'), !!cond, `计算结果：${stringify(cond)}`)
  })
  register('assertEq', (actual, expected, msg) => {
    const pass = deepEqual(actual, expected) || String(actual) === String(expected)
    addAssertion(
      String(msg ?? `期望 ${stringify(actual)} 等于 ${stringify(expected)}`),
      pass,
      `实际 ${stringify(actual)} · 期望 ${stringify(expected)}`,
    )
  })
  register('assertNotEq', (actual, expected, msg) => {
    const pass = !(deepEqual(actual, expected) || String(actual) === String(expected))
    addAssertion(
      String(msg ?? `期望 ${stringify(actual)} 不等于 ${stringify(expected)}`),
      pass,
      `实际 ${stringify(actual)} · 期望不等于 ${stringify(expected)}`,
    )
  })
  register('assertContains', (haystack, needle, msg) => {
    const pass = String(haystack ?? '').includes(String(needle ?? ''))
    addAssertion(
      String(msg ?? `期望包含 ${stringify(needle)}`),
      pass,
      `实际值${pass ? '包含' : '不包含'} ${stringify(needle)}`,
    )
  })
  register('assertMatch', (value, pattern, msg) => {
    let pass = false
    try {
      pass = new RegExp(String(pattern)).test(String(value ?? ''))
    } catch {
      pass = false
    }
    addAssertion(
      String(msg ?? `期望匹配 /${String(pattern)}/`),
      pass,
      `实际值 ${stringify(value).slice(0, 120)}`,
    )
  })
  register('expect', (actual) => expectChain(actual, false))

  register('status', () => ctx.status?.() ?? 0)
  register('statusText', () => ctx.statusText?.() ?? '')
  register('header', (name) => ctx.header?.(String(name ?? '')) ?? '')
  register('headers', () => ctx.headers?.() ?? {})
  register('body', () => ctx.body?.() ?? '')
  register('text', () => ctx.body?.() ?? '')
  register('json', () => {
    try {
      return ctx.json ? ctx.json() : JSON.parse(ctx.body?.() ?? 'null')
    } catch {
      return null
    }
  })
  register('jsonPath', (a, b, c) => {
    let data: unknown
    try {
      data = ctx.json ? ctx.json() : JSON.parse(ctx.body?.() ?? 'null')
    } catch {
      data = null
    }
    // 兼容两种签名：jsonPath(path, fallback?) 与 jsonPath(data, path, fallback?)
    let path: string
    let fallback: unknown
    if (typeof a === 'string' && !(typeof b === 'string' && (b.startsWith('$') || b.startsWith('.') || b.startsWith('[')))) {
      path = a
      fallback = b
    } else if (typeof b === 'string') {
      data = a
      path = b
      fallback = c
    } else if (typeof a === 'string') {
      path = a
      fallback = b
    } else {
      path = ''
      fallback = b
    }
    const val = simpleJsonPath(data, path)
    return val === undefined ? fallback : val
  })
  register('duration', () => ctx.duration?.() ?? 0)
  register('size', () => ctx.size?.() ?? 0)
  register('parseInt', (v) => parseInt(String(v), 10))
  register('parseFloat', (v) => parseFloat(String(v)))
  register('Number', (v) => Number(v))
  register('String', (v) => stringify(v))
  register('Boolean', (v) => !!v)
  builtins.set('JSON', {
    __builtin: true,
    parse: (v: unknown) => {
      try {
        return JSON.parse(String(v))
      } catch {
        throw new ScriptError('JSON.parse 失败')
      }
    },
    stringify: (v: unknown) => stringify(v),
  })
  builtins.set('Math', {
    __builtin: true,
    floor: (v: unknown) => Math.floor(Number(v)),
    ceil: (v: unknown) => Math.ceil(Number(v)),
    round: (v: unknown) => Math.round(Number(v)),
    random: () => Math.random(),
    max: (...a: unknown[]) => Math.max(...a.map(Number)),
    min: (...a: unknown[]) => Math.min(...a.map(Number)),
  })
  builtins.set('console', {
    __builtin: true,
    log: (...args: unknown[]) => pushLog(args.map(stringify).join(' ')),
    error: (...args: unknown[]) => pushLog(args.map(stringify).join(' ')),
  })

  for (const [k, v] of Object.entries(ctx.vars)) {
    if (!root.vars.has(k)) root.vars.set(k, { value: v, constant: true })
  }

  const lookup = (name: string): unknown => {
    const hit = scopeGet(root, name)
    if (hit) return hit.value
    if (builtins.has(name)) return builtins.get(name)
    if (name.startsWith('$')) {
      const dyn = ctx.dynamic?.(name)
      if (dyn !== null && dyn !== undefined) return dyn
      if (name === '$uuid') return '00000000-0000-4000-8000-000000000000'
      if (name === '$timestamp') return String(Math.floor(Date.now() / 1000))
      if (name === '$isoTimestamp') return new Date().toISOString()
    }
    throw new ScriptError(`未定义的标识符 ${name}`)
  }

  const evalNode = (node: Node, scope: Scope): unknown => {
    step()
    switch (node.type) {
      case 'lit':
        return node.value
      case 'ident':
        return lookup(node.name)
      case 'array':
        return node.items.map((x) => evalNode(x, scope))
      case 'object': {
        const o: Record<string, unknown> = {}
        for (const p of node.props) o[p.key] = evalNode(p.value, scope)
        return o
      }
      case 'template': {
        let out = node.strings[0] ?? ''
        node.exprs.forEach((e, i) => {
          out += stringify(evalNode(e, scope)) + (node.strings[i + 1] ?? '')
        })
        return out
      }
      case 'unary': {
        const v = evalNode(node.arg, scope)
        if (node.op === '!') return !v
        if (node.op === '-') return -Number(v)
        if (node.op === '+') return Number(v)
        if (node.op === 'typeof') return typeName(v)
        return v
      }
      case 'binary': {
        const l = evalNode(node.left, scope)
        const r = evalNode(node.right, scope)
        switch (node.op) {
          case '+':
            return typeof l === 'string' || typeof r === 'string'
              ? stringify(l) + stringify(r)
              : Number(l) + Number(r)
          case '-':
            return Number(l) - Number(r)
          case '*':
            return Number(l) * Number(r)
          case '/':
            return Number(l) / Number(r)
          case '%':
            return Number(l) % Number(r)
          case '==':
            return l == r
          case '!=':
            return l != r
          case '===':
            return l === r
          case '!==':
            return l !== r
          case '<':
            return Number(l) < Number(r)
          case '>':
            return Number(l) > Number(r)
          case '<=':
            return Number(l) <= Number(r)
          case '>=':
            return Number(l) >= Number(r)
          default:
            throw new ScriptError(`不支持的运算符 ${node.op}`)
        }
      }
      case 'logical': {
        if (node.op === '&&') {
          const l = evalNode(node.left, scope)
          return l ? evalNode(node.right, scope) : l
        }
        if (node.op === '||') {
          const l = evalNode(node.left, scope)
          return l ? l : evalNode(node.right, scope)
        }
        const l = evalNode(node.left, scope)
        return l !== null && l !== undefined ? l : evalNode(node.right, scope)
      }
      case 'cond':
        return evalNode(node.test, scope)
          ? evalNode(node.cons, scope)
          : evalNode(node.alt, scope)
      case 'member': {
        const obj = evalNode(node.obj, scope)
        if (obj === null || obj === undefined) {
          if (node.optional) return undefined
          throw new ScriptError(`无法读取空值的属性 ${stringify(node.prop)}`)
        }
        const prop = node.computed
          ? stringify(evalNode(node.prop, scope))
          : String((node.prop as { value: unknown }).value)
        if (prop === '__proto__' || prop === 'prototype' || prop === 'constructor')
          throw new ScriptError('禁止访问原型属性')
        if (typeof obj === 'string' || Array.isArray(obj)) {
          if (prop === 'length') return obj.length
        }
        return (obj as Record<string, unknown>)[prop]
      }
      case 'call': {
        const args = node.args.map((a) => evalNode(a, scope))
        if (node.callee.type === 'member') {
          const mem = node.callee
          const obj = evalNode(mem.obj, scope)
          if ((obj === null || obj === undefined) && mem.optional) return undefined
          const prop = mem.computed
            ? stringify(evalNode(mem.prop, scope))
            : String((mem.prop as { value: unknown }).value)
          if (typeof obj === 'function') {
            if (prop === 'call') return (obj as (...a: unknown[]) => unknown)(...args.slice(1))
            throw new ScriptError(`函数不支持方法 ${prop}()`)
          }
          return callMethod(obj, prop, args)
        }
        let callee: unknown
        try {
          callee = evalNode(node.callee, scope)
        } catch (err) {
          if (node.optional) return undefined
          throw err
        }
        if (typeof callee !== 'function') {
          if (node.optional) return undefined
          throw new ScriptError('尝试调用非函数值')
        }
        return (callee as (...a: unknown[]) => unknown)(...args)
      }
      case 'assign': {
        const value = evalNode(node.value, scope)
        if (node.target.type === 'ident') {
          const existing = scopeGet(scope, node.target.name)
          if (existing?.constant) throw new ScriptError(`不能修改常量 ${node.target.name}`)
          let next = value
          if (node.op !== '=') {
            const cur = evalNode(node.target, scope)
            if (node.op === '+=') next = typeof cur === 'string' ? stringify(cur) + stringify(value) : Number(cur) + Number(value)
            else if (node.op === '-=') next = Number(cur) - Number(value)
            else if (node.op === '*=') next = Number(cur) * Number(value)
            else if (node.op === '/=') next = Number(cur) / Number(value)
          }
          if (existing) existing.value = next
          else scope.vars.set(node.target.name, { value: next, constant: false })
          return next
        }
        if (node.target.type === 'member') {
          const obj = evalNode(node.target.obj, scope)
          const prop = node.target.computed
            ? stringify(evalNode(node.target.prop, scope))
            : String((node.target.prop as { value: unknown }).value)
          if (obj && typeof obj === 'object') {
            let next = value
            if (node.op !== '=') {
              const cur = (obj as Record<string, unknown>)[prop]
              if (node.op === '+=') next = typeof cur === 'string' ? stringify(cur) + stringify(value) : Number(cur) + Number(value)
              else if (node.op === '-=') next = Number(cur) - Number(value)
              else if (node.op === '*=') next = Number(cur) * Number(value)
              else if (node.op === '/=') next = Number(cur) / Number(value)
            }
            ;(obj as Record<string, unknown>)[prop] = next
            return next
          }
        }
        throw new ScriptError('无效的赋值目标')
      }
      case 'update': {
        const cur = Number(evalNode(node.target, scope))
        const next = node.op === '++' ? cur + 1 : cur - 1
        if (node.target.type === 'ident') {
          const hit = scopeGet(scope, node.target.name)
          if (hit) hit.value = next
        } else if (node.target.type === 'member') {
          const obj = evalNode(node.target.obj, scope)
          const prop = node.target.computed
            ? stringify(evalNode(node.target.prop, scope))
            : String((node.target.prop as { value: unknown }).value)
          if (obj && typeof obj === 'object') (obj as Record<string, unknown>)[prop] = next
        }
        return node.prefix ? next : cur
      }
      case 'decl': {
        const val = node.init ? evalNode(node.init, scope) : undefined
        scope.vars.set(node.name, { value: val, constant: node.kind === 'const' })
        return val
      }
      case 'exprStmt':
        return evalNode(node.expr, scope)
      case 'block': {
        const inner = makeScope(scope)
        for (const s of node.body) {
          if (s.type === 'return') return evalNode(s, inner)
          evalNode(s, inner)
        }
        return undefined
      }
      case 'if': {
        const test = evalNode(node.test, scope)
        if (test) return evalNode(node.cons, scope)
        if (node.alt) return evalNode(node.alt, scope)
        return undefined
      }
      case 'return':
        return node.value ? evalNode(node.value, scope) : undefined
      default:
        return undefined
    }
  }

  try {
    for (const stmt of program) evalNode(stmt, root)
  } catch (err) {
    result.ok = false
    result.error = err instanceof Error ? err.message : String(err)
  }
  return result
}
