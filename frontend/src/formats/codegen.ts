/**
 * 代码生成（Bruno 风格 Code Generation）：把已解析的请求（方法 / 地址 / 请求头 / 请求体）
 * 转换为多种语言 / 工具的调用代码。纯函数，无副作用。
 * 诚实边界：
 * - multipart / 二进制请求体：文件字段只用「待选择」占位符表达，不嵌入本机路径、密钥或文件数据；
 * - 暂不支持无损表达的语言 / 形态由 codegenLossNotes 列出丢失内容。
 */
import type { ExecFormField } from '@/exec/types'
import {
  SHARE_SECRET_PLACEHOLDER,
  isShareSecretPlaceholder,
  isVariableExpressionValue,
  sanitizeApiForShare,
  sanitizeRequestForShare,
} from '@/vars/sanitize'

export interface CodeRequest {
  method: string
  url: string
  headers: [string, string][]
  body?: string
  /** 请求体类型：none / json / text / xml / form-urlencoded / multipart / binary / graphql */
  bodyType?: string
  /** multipart / 表单结构化字段 */
  bodyFields?: ExecFormField[]
  /** 请求体构造校验错误（GraphQL 变量非法 / 缺文件等） */
  bodyError?: string
  /** 二进制请求体（生成代码时不嵌入 base64 内容，仅用占位符） */
  binaryBase64?: string
  binaryFileName?: string
  binaryMime?: string
  binaryFilePath?: string
}

export type CodeLang =
  | 'curl'
  | 'http'
  | 'fetch'
  | 'axios'
  | 'node'
  | 'python'
  | 'go'
  | 'java'
  | 'php'

export const CODE_LANGS: { id: CodeLang; label: string }[] = [
  { id: 'curl', label: 'cURL (bash)' },
  { id: 'http', label: 'HTTP 原始报文' },
  { id: 'fetch', label: 'JavaScript · fetch' },
  { id: 'axios', label: 'JavaScript · axios' },
  { id: 'node', label: 'Node.js · fetch' },
  { id: 'python', label: 'Python · requests' },
  { id: 'go', label: 'Go · net/http' },
  { id: 'java', label: 'Java · HttpClient' },
  { id: 'php', label: 'PHP · cURL' },
]

const shellQuote = (s: string): string => "'" + s.replaceAll("'", "'\\''") + "'"
const jsStr = (s: string): string => JSON.stringify(s)
const pyStr = (s: string): string => JSON.stringify(s).replace(/\u2028/g, '\\u2028')
const goStr = (s: string): string => JSON.stringify(s)
const javaStr = (s: string): string =>
  '"' +
  s
    .replace(/\\/g, '\\\\')
    .replace(/"/g, '\\"')
    .replace(/\n/g, '\\n')
    .replace(/\r/g, '\\r')
    .replace(/\t/g, '\\t') +
  '"'
const phpStr = (s: string): string => "'" + s.replace(/\\/g, '\\\\').replace(/'/g, "\\'") + "'"

/** 文件占位符：不嵌入本机真实路径，仅提示用户替换 */
const FILE_PLACEHOLDER = '<选择文件>'

function prettyBody(body?: string): { raw: string; isJson: boolean } {
  if (!body) return { raw: '', isJson: false }
  try {
    return { raw: JSON.stringify(JSON.parse(body), null, 2), isJson: true }
  } catch {
    return { raw: body, isJson: false }
  }
}

function headerLines(headers: [string, string][]): string[] {
  return headers.filter(([k]) => k.trim()).map(([k, v]) => `${k}: ${v}`)
}

function hasHeader(headers: [string, string][], name: string): boolean {
  const n = name.toLowerCase()
  return headers.some(([k]) => k.toLowerCase() === n)
}

type BodyKind = 'none' | 'raw' | 'urlencoded' | 'multipart' | 'binary' | 'graphql'

interface BodyPlan {
  kind: BodyKind
  /** 文本正文（raw / urlencoded 编码串 / graphql JSON） */
  raw: string
  isJson: boolean
  /** 表单文本字段（multipart） */
  fields: { name: string; value: string }[]
  /** 文件字段名（multipart / binary） */
  fileFields: { name: string }[]
  /** binary 建议 MIME */
  mime: string
}

function fieldName(f: ExecFormField): string {
  return String(f?.name ?? '').trim()
}

function buildBodyPlan(req: CodeRequest): BodyPlan {
  const method = req.method.toUpperCase()
  const allow = !['GET', 'HEAD'].includes(method)
  const empty: BodyPlan = { kind: 'none', raw: '', isJson: false, fields: [], fileFields: [], mime: '' }
  if (!allow) return empty
  const bt = req.bodyType
  if (bt === 'multipart' || (Array.isArray(req.bodyFields) && req.bodyFields.length && bt !== 'form-urlencoded')) {
    const fields: { name: string; value: string }[] = []
    const fileFields: { name: string }[] = []
    for (const f of req.bodyFields ?? []) {
      if (!f) continue
      const name = fieldName(f)
      if (!name) continue
      if ((f as unknown as { off?: boolean }).off === true) continue
      if (f.kind === 'file') fileFields.push({ name })
      else fields.push({ name, value: String(f.value ?? '') })
    }
    return {
      kind: 'multipart',
      raw: '',
      isJson: false,
      fields,
      fileFields,
      mime: '',
    }
  }
  if (bt === 'binary') {
    return {
      kind: 'binary',
      raw: '',
      isJson: false,
      fields: [],
      fileFields: [{ name: req.binaryFileName || 'file' }],
      mime: req.binaryMime || 'application/octet-stream',
    }
  }
  if (bt === 'form-urlencoded') {
    let encoded = ''
    if (Array.isArray(req.bodyFields) && req.bodyFields.length) {
      const fields = req.bodyFields
        .filter((f) => f && f.kind !== 'file' && (f as unknown as { off?: boolean }).off !== true)
        .map((f) => ({ name: fieldName(f), value: String(f.value ?? '') }))
        .filter((f) => f.name)
      encoded = fields
        .map((f) => `${encodeURIComponent(f.name)}=${encodeURIComponent(f.value)}`)
        .join('&')
    } else if (req.body) {
      encoded = req.body
    }
    if (!encoded) return empty
    return { kind: 'urlencoded', raw: encoded, isJson: false, fields: [], fileFields: [], mime: '' }
  }
  if (bt === 'graphql' && req.body) {
    const pb = prettyBody(req.body)
    return {
      kind: 'graphql',
      raw: pb.raw,
      isJson: pb.isJson,
      fields: [],
      fileFields: [],
      mime: 'application/json',
    }
  }
  if (!req.body) return empty
  const pb = prettyBody(req.body)
  return { kind: 'raw', raw: pb.raw, isJson: pb.isJson, fields: [], fileFields: [], mime: '' }
}

/** 生成代码使用的有效请求头（multipart 不带 Content-Type 由运行时自动生成 boundary） */
function headersFor(req: CodeRequest, plan: BodyPlan): [string, string][] {
  let hs = req.headers.filter(([k]) => k.trim())
  if (plan.kind === 'multipart') {
    hs = hs.filter(([k]) => k.toLowerCase() !== 'content-type')
  } else if (plan.kind === 'urlencoded') {
    if (!hasHeader(hs, 'content-type'))
      hs = [...hs, ['Content-Type', 'application/x-www-form-urlencoded']]
  } else if (plan.kind === 'binary') {
    if (!hasHeader(hs, 'content-type'))
      hs = [...hs, ['Content-Type', req.binaryMime || 'application/octet-stream']]
  }
  return hs
}

function genCurl(req: CodeRequest): string {
  const plan = buildBodyPlan(req)
  const headers = headersFor(req, plan)
  const parts: string[] = ['curl', '-X', req.method.toUpperCase(), shellQuote(req.url)]
  for (const [k, v] of headers) parts.push('-H', shellQuote(`${k}: ${v}`))
  if (plan.kind === 'raw' && plan.raw) {
    let raw = plan.raw
    if (req.body) {
      try {
        raw = JSON.stringify(JSON.parse(req.body))
      } catch {
        raw = req.body
      }
    }
    parts.push('--data-raw', shellQuote(raw))
  } else if (plan.kind === 'urlencoded' || plan.kind === 'graphql') {
    parts.push('--data-raw', shellQuote(plan.raw))
  } else if (plan.kind === 'multipart') {
    for (const f of plan.fields) parts.push('-F', shellQuote(`${f.name}=${f.value}`))
    for (const f of plan.fileFields) parts.push('-F', shellQuote(`${f.name}=@${FILE_PLACEHOLDER}`))
  } else if (plan.kind === 'binary') {
    parts.push('--data-binary', shellQuote(`@${FILE_PLACEHOLDER}`))
  }
  return parts.join(' \\\n  ')
}

function rawHttpBody(req: CodeRequest, plan: BodyPlan): string {
  if (plan.kind === 'raw') {
    return plan.isJson ? prettyBody(req.body).raw : (req.body ?? '')
  }
  if (plan.kind === 'urlencoded' || plan.kind === 'graphql') return plan.raw
  if (plan.kind === 'multipart') {
    const boundary = '----SpecFerryBoundary'
    const chunks: string[] = []
    for (const f of plan.fields)
      chunks.push(
        `--${boundary}\r\nContent-Disposition: form-data; name="${f.name}"\r\n\r\n${f.value}\r\n`,
      )
    for (const f of plan.fileFields)
      chunks.push(
        `--${boundary}\r\nContent-Disposition: form-data; name="${f.name}"; filename="${f.name}"\r\nContent-Type: ${plan.mime || 'application/octet-stream'}\r\n\r\n<二进制文件内容占位>\r\n`,
      )
    chunks.push(`--${boundary}--\r\n`)
    return chunks.join('')
  }
  if (plan.kind === 'binary') return '<二进制文件内容占位（请替换为实际文件字节）>'
  return ''
}

function genHttp(req: CodeRequest): string {
  const plan = buildBodyPlan(req)
  let headers = headersFor(req, plan)
  const body = rawHttpBody(req, plan)
  if (plan.kind === 'multipart') {
    headers = [
      ...headers,
      ['Content-Type', 'multipart/form-data; boundary=----SpecFerryBoundary'],
    ]
  }
  const lines = [`${req.method.toUpperCase()} ${req.url} HTTP/1.1`]
  for (const [k, v] of headers) lines.push(`${k}: ${v}`)
  if (body && !hasHeader(headers, 'content-length')) {
    const len = new TextEncoder().encode(body).length
    lines.push(`Content-Length: ${len}`)
  }
  if (!hasHeader(headers, 'host')) {
    try {
      lines.push(`Host: ${new URL(req.url).host}`)
    } catch {
      /* 相对路径等无法解析 */
    }
  }
  return lines.join('\r\n') + (body ? '\r\n\r\n' + body : '')
}

function genFetch(req: CodeRequest, withNode = false): string {
  const method = req.method.toUpperCase()
  const plan = buildBodyPlan(req)
  const headerObj = headersFor(req, plan)
  const lines: string[] = []
  if (withNode) lines.push('// Node.js 18+ 内置 fetch')
  if (plan.kind === 'multipart') {
    lines.push('const form = new FormData()')
    for (const f of plan.fields) lines.push(`form.append(${jsStr(f.name)}, ${jsStr(f.value)})`)
    plan.fileFields.forEach((f, i) => {
      lines.push(`// TODO: 选择文件字段 ${f.name}（不嵌入本机路径或文件内容）`)
      lines.push(`const fileInput${i} = document.querySelector('input[type="file"]')`)
      lines.push(`const file${i} = fileInput${i}?.files?.[0]`)
      lines.push(`if (!file${i}) throw new Error(${jsStr('请先选择文件字段 "' + f.name + '"')})`)
      lines.push(`form.append(${jsStr(f.name)}, file${i}, ${jsStr(f.name)})`)
    })
    lines.push('')
  } else if (plan.kind === 'binary') {
    lines.push('// TODO: 选择二进制文件（不嵌入本机路径或文件内容）')
    lines.push(`const binaryInput = document.querySelector('input[type="file"]')`)
    lines.push(`const binaryFile = binaryInput?.files?.[0]`)
    lines.push(`if (!binaryFile) throw new Error('请先选择要上传的二进制文件')`)
    lines.push('')
  }
  lines.push(`const response = await fetch(${jsStr(req.url)}, {`)
  lines.push(`  method: ${jsStr(method)},`)
  if (headerObj.length) {
    lines.push('  headers: {')
    for (const [k, v] of headerObj) lines.push(`    ${jsStr(k)}: ${jsStr(v)},`)
    lines.push('  },')
  }
  if (plan.kind === 'multipart') {
    lines.push('  body: form,')
  } else if (plan.kind === 'binary') {
    lines.push('  body: binaryFile,')
  } else if (plan.kind === 'raw') {
    if (plan.isJson) {
      lines.push(`  body: JSON.stringify(${plan.raw.replace(/\n/g, '\n  ')}),`)
    } else if (req.body) {
      lines.push(`  body: ${jsStr(req.body)},`)
    }
  } else if (plan.kind === 'urlencoded' || plan.kind === 'graphql') {
    lines.push(`  body: ${jsStr(plan.raw)},`)
  }
  lines.push('})')
  lines.push('')
  lines.push('if (!response.ok) throw new Error(`HTTP ${response.status}`)')
  lines.push('const text = await response.text()')
  lines.push('console.log(text)')
  return lines.join('\n')
}

function genAxios(req: CodeRequest): string {
  const method = req.method.toLowerCase()
  const plan = buildBodyPlan(req)
  const headerObj = headersFor(req, plan)
  const lines: string[] = ["import axios from 'axios'", '']
  if (plan.kind === 'multipart') {
    lines.push('const form = new FormData()')
    for (const f of plan.fields) lines.push(`form.append(${jsStr(f.name)}, ${jsStr(f.value)})`)
    plan.fileFields.forEach((f, i) => {
      lines.push(`// TODO: 选择文件字段 ${f.name}（不嵌入本机路径或文件内容）`)
      lines.push(`const fileInput${i} = document.querySelector('input[type="file"]')`)
      lines.push(`const file${i} = fileInput${i}?.files?.[0]`)
      lines.push(`if (!file${i}) throw new Error(${jsStr('请先选择文件字段 "' + f.name + '"')})`)
      lines.push(`form.append(${jsStr(f.name)}, file${i}, ${jsStr(f.name)})`)
    })
    lines.push('')
  } else if (plan.kind === 'binary') {
    lines.push('// TODO: 选择二进制文件（不嵌入本机路径或文件内容）')
    lines.push(`const binaryInput = document.querySelector('input[type="file"]')`)
    lines.push(`const binaryFile = binaryInput?.files?.[0]`)
    lines.push(`if (!binaryFile) throw new Error('请先选择要上传的二进制文件')`)
    lines.push('')
  }
  lines.push('const response = await axios({')
  lines.push(`  method: ${jsStr(method)},`)
  lines.push(`  url: ${jsStr(req.url)},`)
  if (headerObj.length) {
    lines.push('  headers: {')
    for (const [k, v] of headerObj) lines.push(`    ${jsStr(k)}: ${jsStr(v)},`)
    lines.push('  },')
  }
  if (plan.kind === 'multipart') lines.push('  data: form,')
  else if (plan.kind === 'binary') lines.push('  data: binaryFile,')
  else if (plan.kind === 'raw') {
    if (plan.isJson) lines.push(`  data: ${plan.raw.replace(/\n/g, '\n  ')},`)
    else if (req.body) lines.push(`  data: ${jsStr(req.body)},`)
  } else if (plan.kind === 'urlencoded' || plan.kind === 'graphql') {
    lines.push(`  data: ${jsStr(plan.raw)},`)
  }
  lines.push('})')
  lines.push('')
  lines.push('console.log(response.status, response.data)')
  return lines.join('\n')
}

function genPython(req: CodeRequest): string {
  const method = req.method.toUpperCase()
  const plan = buildBodyPlan(req)
  const headers = headersFor(req, plan)
  const lines: string[] = ['import requests', '']
  lines.push(`url = ${pyStr(req.url)}`)
  lines.push('headers = {')
  for (const [k, v] of headers) lines.push(`    ${pyStr(k)}: ${pyStr(v)},`)
  lines.push('}')
  if (plan.kind === 'multipart') {
    lines.push('data = {')
    for (const f of plan.fields) lines.push(`    ${pyStr(f.name)}: ${pyStr(f.value)},`)
    lines.push('}')
    lines.push('files = {')
    for (const f of plan.fileFields)
      lines.push(`    ${pyStr(f.name)}: open(${pyStr(FILE_PLACEHOLDER)}, "rb"),`)
    lines.push('}')
    lines.push('')
    lines.push(
      `response = requests.request(${pyStr(method)}, url, headers=headers, data=data, files=files)`,
    )
  } else if (plan.kind === 'binary') {
    lines.push(`file_path = ${pyStr(FILE_PLACEHOLDER)}`)
    lines.push('with open(file_path, "rb") as f:')
    lines.push('    data = f.read()')
    lines.push('')
    lines.push(`response = requests.request(${pyStr(method)}, url, headers=headers, data=data)`)
  } else if (plan.kind === 'urlencoded' || plan.kind === 'graphql') {
    lines.push(`data = ${pyStr(plan.raw)}`)
    lines.push('')
    lines.push(`response = requests.request(${pyStr(method)}, url, headers=headers, data=data)`)
  } else if (plan.kind === 'raw') {
    if (
      plan.isJson &&
      headers.some(([k, v]) => k.toLowerCase() === 'content-type' && /json/i.test(v))
    ) {
      lines.push(`json_body = ${plan.raw}`)
      lines.push('')
      lines.push(
        `response = requests.request(${pyStr(method)}, url, headers=headers, json=json_body)`,
      )
    } else {
      lines.push(`data = ${pyStr(req.body ?? '')}`)
      lines.push('')
      lines.push(`response = requests.request(${pyStr(method)}, url, headers=headers, data=data)`)
    }
  } else {
    lines.push('')
    lines.push(`response = requests.request(${pyStr(method)}, url, headers=headers)`)
  }
  lines.push('')
  lines.push('print(response.status_code)')
  lines.push('print(response.text)')
  return lines.join('\n')
}

function genGo(req: CodeRequest): string {
  const method = req.method.toUpperCase()
  const plan = buildBodyPlan(req)
  const headers = headersFor(req, plan)
  const imports = ['"fmt"', '"io"', '"net/http"', '"strings"']
  if (plan.kind === 'multipart') imports.push('"bytes"', '"mime/multipart"', '"os"')
  if (plan.kind === 'binary') imports.push('"os"')
  const lines: string[] = [
    'package main',
    '',
    'import (',
    ...imports.map((i) => `\t${i}`),
    ')',
    '',
    'func main() {',
  ]
  if (plan.kind === 'multipart') {
    lines.push('\tvar body bytes.Buffer')
    lines.push('\twriter := multipart.NewWriter(&body)')
    for (const f of plan.fields) {
      lines.push(`\twriter.WriteField(${goStr(f.name)}, ${goStr(f.value)})`)
    }
    plan.fileFields.forEach((f, i) => {
      lines.push(`\t// TODO: 选择文件字段 ${f.name}（不嵌入本机路径或文件内容）`)
      lines.push(`\tfile${i}, err := os.Open(${goStr(FILE_PLACEHOLDER)})`)
      lines.push('\tif err != nil {', '\t\tpanic(err)', '\t}')
      lines.push(`\tdefer file${i}.Close()`)
      lines.push(`\tpart${i}, err := writer.CreateFormFile(${goStr(f.name)}, ${goStr(f.name)})`)
      lines.push('\tif err != nil {', '\t\tpanic(err)', '\t}')
      lines.push(`\tio.Copy(part${i}, file${i})`)
    })
    lines.push('\twriter.Close()')
    lines.push(`\treq, err := http.NewRequest(${goStr(method)}, ${goStr(req.url)}, &body)`)
    lines.push('\tif err != nil {', '\t\tpanic(err)', '\t}')
  } else if (plan.kind === 'binary') {
    lines.push(`\tfile, err := os.Open(${goStr(FILE_PLACEHOLDER)})`)
    lines.push('\tif err != nil {', '\t\tpanic(err)', '\t}')
    lines.push('\tdefer file.Close()')
    lines.push(`\treq, err := http.NewRequest(${goStr(method)}, ${goStr(req.url)}, file)`)
    lines.push('\tif err != nil {', '\t\tpanic(err)', '\t}')
  } else if (plan.kind !== 'none') {
    lines.push(`\tbody := strings.NewReader(${goStr(plan.raw)})`)
    lines.push(`\treq, err := http.NewRequest(${goStr(method)}, ${goStr(req.url)}, body)`)
    lines.push('\tif err != nil {', '\t\tpanic(err)', '\t}')
  } else {
    lines.push(`\treq, err := http.NewRequest(${goStr(method)}, ${goStr(req.url)}, nil)`)
    lines.push('\tif err != nil {', '\t\tpanic(err)', '\t}')
  }
  for (const [k, v] of headers) {
    if (plan.kind === 'multipart' && k.toLowerCase() === 'content-type') continue
    lines.push(`\treq.Header.Set(${goStr(k)}, ${goStr(v)})`)
  }
  if (plan.kind === 'multipart') lines.push('\treq.Header.Set("Content-Type", writer.FormDataContentType())')
  lines.push('\tresp, err := http.DefaultClient.Do(req)')
  lines.push('\tif err != nil {', '\t\tpanic(err)', '\t}')
  lines.push('\tdefer resp.Body.Close()')
  lines.push('\tdata, _ := io.ReadAll(resp.Body)')
  lines.push('\tfmt.Println(resp.StatusCode)')
  lines.push('\tfmt.Println(string(data))')
  lines.push('}')
  return lines.join('\n')
}

function genJava(req: CodeRequest): string {
  const method = req.method.toUpperCase()
  const plan = buildBodyPlan(req)
  const headers = headersFor(req, plan)
  const lines: string[] = ['import java.net.URI;']
  if (plan.kind === 'binary') lines.push('import java.nio.file.Path;')
  lines.push(
    'import java.net.http.HttpClient;',
    'import java.net.http.HttpRequest;',
    'import java.net.http.HttpResponse;',
    '',
    'public class Main {',
    '  public static void main(String[] args) throws Exception {',
    '    HttpClient client = HttpClient.newHttpClient();',
    '    HttpRequest.Builder builder = HttpRequest.newBuilder()',
    `        .uri(URI.create(${javaStr(req.url)}))`,
  )
  for (const [k, v] of headers) {
    if (plan.kind === 'multipart' && k.toLowerCase() === 'content-type') continue
    lines.push(`        .header(${javaStr(k)}, ${javaStr(v)})`)
  }
  if (plan.kind === 'multipart') {
    const fieldsText = [
      ...plan.fields.map((f) => `${f.name}=${f.value}`),
      ...plan.fileFields.map((f) => `${f.name}=@${FILE_PLACEHOLDER}`),
    ].join('; ')
    lines.push(`        // TODO: Java HttpClient 未内置 multipart 编码，请手动构造请求体（字段：${fieldsText}）`)
    lines.push(
      `        .method(${javaStr(method)}, HttpRequest.BodyPublishers.ofString(${javaStr('<multipart 请求体占位：请手动构造 multipart 编码>')}));`,
    )
  } else if (plan.kind === 'binary') {
    lines.push(
      `        .method(${javaStr(method)}, HttpRequest.BodyPublishers.ofFile(Path.of(${javaStr(FILE_PLACEHOLDER)})));`,
    )
  } else if (plan.kind !== 'none') {
    lines.push(
      `        .method(${javaStr(method)}, HttpRequest.BodyPublishers.ofString(${javaStr(plan.raw)}));`,
    )
  } else {
    lines.push(`        .method(${javaStr(method)}, HttpRequest.BodyPublishers.noBody());`)
  }
  lines.push(
    '    HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());',
  )
  lines.push('    System.out.println(response.statusCode());')
  lines.push('    System.out.println(response.body());')
  lines.push('  }')
  lines.push('}')
  return lines.join('\n')
}

function genPhp(req: CodeRequest): string {
  const method = req.method.toUpperCase()
  const plan = buildBodyPlan(req)
  const headers = headersFor(req, plan)
  const lines: string[] = ['<?php', '$ch = curl_init();', '']
  lines.push(`curl_setopt($ch, CURLOPT_URL, ${phpStr(req.url)});`)
  lines.push('curl_setopt($ch, CURLOPT_RETURNTRANSFER, true);')
  lines.push(`curl_setopt($ch, CURLOPT_CUSTOMREQUEST, ${phpStr(method)});`)
  const hdrs = headerLines(
    plan.kind === 'multipart'
      ? headers.filter(([k]) => k.toLowerCase() !== 'content-type')
      : headers,
  )
  if (hdrs.length) {
    lines.push('curl_setopt($ch, CURLOPT_HTTPHEADER, [')
    for (const h of hdrs) lines.push(`    ${phpStr(h)},`)
    lines.push(']);')
  }
  if (plan.kind === 'multipart') {
    lines.push('// TODO: 文件字段使用占位符，运行前请替换为实际文件路径')
    lines.push('$postFields = [')
    for (const f of plan.fields)
      lines.push(`    ${phpStr(f.name)} => ${phpStr(f.value)},`)
    for (const f of plan.fileFields)
      lines.push(`    ${phpStr(f.name)} => new CURLFile(${phpStr(FILE_PLACEHOLDER)}),`)
    lines.push('];')
    lines.push('curl_setopt($ch, CURLOPT_POSTFIELDS, $postFields);')
  } else if (plan.kind === 'binary') {
    lines.push(`$binaryPath = ${phpStr(FILE_PLACEHOLDER)};`)
    lines.push('curl_setopt($ch, CURLOPT_POSTFIELDS, file_get_contents($binaryPath));')
  } else if (plan.kind !== 'none') {
    lines.push(`curl_setopt($ch, CURLOPT_POSTFIELDS, ${phpStr(plan.raw)});`)
  }
  lines.push('$response = curl_exec($ch);')
  lines.push('curl_close($ch);')
  lines.push('echo $response;')
  return lines.join('\n')
}

const AUTH_TYPES_BEARER = new Set(['Bearer Token', 'JWT Bearer', 'OAuth 2.0'])

function basicAuthHeader(user: string, pass: string): string {
  if (
    !user ||
    !pass ||
    isShareSecretPlaceholder(user) ||
    isShareSecretPlaceholder(pass) ||
    isVariableExpressionValue(user) ||
    isVariableExpressionValue(pass)
  )
    return `Basic ${SHARE_SECRET_PLACEHOLDER}`
  try {
    return 'Basic ' + btoa(`${user}:${pass}`)
  } catch {
    return `Basic ${SHARE_SECRET_PLACEHOLDER}`
  }
}

function encodeParamPart(s: string): string {
  return s.includes('{{') || s.includes('${') ? s : encodeURIComponent(s)
}

function str(v: unknown): string {
  return typeof v === 'string' ? v : ''
}

/**
 * 从接口定义构造代码生成请求模型（纯函数）。
 * 默认 share=true：先经 sanitizeApiForShare，认证 / 头 / Cookie / 敏感 body 字段全部为占位符或原变量表达式，
 * 不解析环境变量，避免把已标记 secret 解析进复制代码。
 */
export function buildCodeRequestFromApi(
  api: unknown,
  opts: { share?: boolean } = {},
): CodeRequest | null {
  if (!api || typeof api !== 'object' || Array.isArray(api)) return null
  const share = opts.share !== false
  const source = share ? sanitizeApiForShare(api).api : api
  if (!source || typeof source !== 'object' || Array.isArray(source)) return null
  const x = source as Record<string, unknown>
  const m = (str(x.m) || 'GET').toUpperCase()
  const isSse = m === 'SSE'
  const protoCfg = x.config && typeof x.config === 'object' ? (x.config as Record<string, unknown>) : {}
  const method = isSse ? (str(protoCfg.transport).toUpperCase() === 'POST' ? 'POST' : 'GET') : m
  const headers: [string, string][] = []
  const headerNames = new Set<string>()
  const putHeader = (k: string, v: string): void => {
    if (!k) return
    const key = k.toLowerCase()
    if (headerNames.has(key)) return
    headerNames.add(key)
    headers.push([k, v])
  }
  if (Array.isArray(x.headers)) {
    for (const row of x.headers as unknown[]) {
      if (!Array.isArray(row) || row[4] === true) continue
      const k = str(row[0])
      const v = str(row[1])
      if (k) putHeader(k, v)
    }
  } else if (isSse && !headerNames.has('accept')) {
    putHeader('Accept', 'text/event-stream')
  }
  if (isSse && !headerNames.has('accept')) putHeader('Accept', 'text/event-stream')

  const params = Array.isArray(x.params) ? (x.params as unknown[]) : []
  const cookies: string[] = []
  for (const row of params) {
    if (!Array.isArray(row) || row[4] === true) continue
    const k = str(row[0])
    const v = str(row[1])
    const at = str(row[2])
    if (!k) continue
    if (at === 'Cookie') cookies.push(`${k}=${v}`)
  }

  // 认证注入（已有同名头不覆盖）
  const auth = str(x.auth).trim()
  const cfg =
    x.authConfig && typeof x.authConfig === 'object' && !Array.isArray(x.authConfig)
      ? (x.authConfig as Record<string, unknown>)
      : {}
  const extraQuery: [string, string][] = []
  if (AUTH_TYPES_BEARER.has(auth)) {
    const token =
      str(x.token).trim() ||
      (auth === 'JWT Bearer' ? str(cfg.jwtToken) : '') ||
      (auth === 'OAuth 2.0' ? str(cfg.oauth2Token) : '')
    if (token) putHeader('Authorization', `Bearer ${token}`)
  } else if (auth === 'Basic Auth') {
    const u = str(cfg.username)
    const p = str(cfg.password)
    if (u || p) putHeader('Authorization', basicAuthHeader(u, p))
  } else if (auth === 'API Key') {
    const name = str(cfg.apiKeyName)
    const value = str(cfg.apiKeyValue)
    const where = str(cfg.apiKeyIn) || 'header'
    if (name) {
      if (where === 'query') extraQuery.push([name, value])
      else if (where === 'cookie') cookies.push(`${name}=${value}`)
      else putHeader(name, value)
    }
  }

  // URL：Path 替换 + Query 参数（占位符不编码）
  let url = str(x.url)
  for (const row of params) {
    if (!Array.isArray(row) || row[4] === true) continue
    const k = str(row[0])
    const v = str(row[1])
    const at = str(row[2])
    if (!k || at !== 'Path') continue
    if (v === `{{${k}}}` || v === `{${k}}`) continue
    const enc = encodeParamPart(v)
    url = url.replaceAll(`{{${k}}}`, enc).replaceAll(`{${k}}`, enc)
  }
  const qs: string[] = []
  for (const row of params) {
    if (!Array.isArray(row) || row[4] === true) continue
    const k = str(row[0])
    const v = str(row[1])
    if (!k || str(row[2]) !== 'Query') continue
    qs.push(`${encodeParamPart(k)}=${encodeParamPart(v)}`)
  }
  for (const [k, v] of extraQuery) qs.push(`${encodeParamPart(k)}=${encodeParamPart(v)}`)
  if (qs.length) url += (url.includes('?') ? '&' : '?') + qs.join('&')

  if (cookies.length) {
    const old = headers.find(([k]) => k.toLowerCase() === 'cookie')
    if (old) old[1] = old[1] ? `${old[1]}; ${cookies.join('; ')}` : cookies.join('; ')
    else putHeader('Cookie', cookies.join('; '))
  }

  const bodyType = str(x.bodyType) || (isSse ? 'none' : 'json')
  let body: string | undefined
  if (bodyType === 'graphql') {
    let variables: unknown = {}
    try {
      variables = JSON.parse(str(x.graphqlVars) || '{}')
    } catch {
      variables = {}
    }
    body = JSON.stringify({ query: str(x.graphqlQuery), variables })
  } else if (typeof x.body === 'string') {
    body = x.body
  }
  let bodyFields: ExecFormField[] | undefined
  if (Array.isArray(x.bodyFields)) {
    const fields: ExecFormField[] = []
    for (const row of x.bodyFields as unknown[]) {
      if (!Array.isArray(row)) continue
      const name = str(row[0])
      if (!name) continue
      const kind = row[2] === 'file' ? 'file' : 'text'
      const field: ExecFormField & { off?: boolean } = {
        name,
        value: kind === 'file' ? '' : str(row[1]),
        kind,
      }
      if (row[4] === true) field.off = true
      fields.push(field)
    }
    bodyFields = fields
  }
  const req: CodeRequest = {
    method,
    url,
    headers,
    body,
    bodyType,
    bodyFields,
  }
  if (bodyType === 'binary') {
    req.binaryFileName = str(x.name) || 'file'
    req.binaryMime = 'application/octet-stream'
  }
  return share ? sanitizeRequestForShare(req) : req
}

/** 按目标语言生成调用代码（生成前再次对敏感头 / JSON body / URL 兜底脱敏） */
export function generateCode(req: CodeRequest, lang: CodeLang): string {
  const safeReq = sanitizeRequestForShare(req)
  switch (lang) {
    case 'curl':
      return genCurl(safeReq)
    case 'http':
      return genHttp(safeReq)
    case 'fetch':
      return genFetch(safeReq, false)
    case 'axios':
      return genAxios(safeReq)
    case 'node':
      return genFetch(safeReq, true)
    case 'python':
      return genPython(safeReq)
    case 'go':
      return genGo(safeReq)
    case 'java':
      return genJava(safeReq)
    case 'php':
      return genPhp(safeReq)
    default:
      return ''
  }
}

/**
 * 代码生成损失 / 限制说明：
 * 返回非空表示当前语言无法无损表达请求（界面据此停用「直接运行」提示并展示说明）。
 */
export function codegenLossNotes(req: CodeRequest, lang: CodeLang): string[] {
  const notes: string[] = []
  if (req.bodyError) notes.push('请求体校验失败：' + req.bodyError)
  const plan = buildBodyPlan(req)
  if (plan.kind === 'multipart') {
    if (lang === 'http')
      notes.push('HTTP 原始报文无法携带真实二进制文件：文件字段仅以占位文本表示')
    if (lang === 'java')
      notes.push('Java HttpClient 标准库没有内置 multipart 编码：仅生成占位代码，需手动构造请求体')
  }
  if (plan.kind === 'binary' && lang === 'http')
    notes.push('HTTP 原始报文无法携带真实二进制文件：仅以占位文本表示')
  if (plan.kind === 'multipart' || plan.kind === 'binary') {
    notes.push('文件字段使用待选择占位符（不嵌入本机路径、密钥或文件数据），运行前请替换为实际文件')
  }
  return notes
}
