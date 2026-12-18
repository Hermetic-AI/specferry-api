/**
 * SpecFerry 集合 JSON（本命格式，无损往返）：
 * `{ kind:'specferry.collection', version:1, exportedAt, apis: ApiItem[], envs? }`
 * 导出为集合纯数据快照（含脚本 / 认证 / 协议配置）；导入做 kind / version 校验、
 * 字段补全与非法项剔除（剔除项写入 warnings，不静默丢弃）。
 */
import type { ApiItem, HttpMethod, ParamRow } from '@/mocks/apis'
import { methods } from '@/mocks/apis'
import type { Environment, EnvTuple } from '@/mocks/project'
import { envFromTuple } from '@/mocks/project'
import {
  isShareSecretPlaceholder,
  sanitizeApisForShare,
  sanitizeEnvsForShare,
  stripSharePlaceholdersForImport,
} from '@/vars/sanitize'
import type { ImportPreview } from './types'
import type { DocSection } from '@/utils/apiDocumentation'

/** 集合文件类型标识（kind 不符即拒绝导入，避免把任意 JSON 当集合吞下） */
export const SPEC_COLLECTION_KIND = 'specferry.collection'
/** 当前集合文件版本 */
export const SPEC_COLLECTION_VERSION = 1

/** 集合级导出文件结构 */
export interface SpecCollection {
  kind: typeof SPEC_COLLECTION_KIND
  version: number
  /** ISO 8601 导出时间 */
  exportedAt: string
  apis: ApiItem[]
  /** 可选：环境快照（v2 Environment；兼容旧三元组 [名称, baseUrl, 示例订单号]） */
  envs?: (Environment | EnvTuple)[]
  /** 分享 / 默认导出已脱敏：凭据以 {{SECRET}} 占位，导入时不得当作真实密钥恢复 */
  redacted?: boolean
}

/** 参数 / 请求头行的合法性：前两列为字符串，第三列限定已知位置 */
function isParamRow(v: unknown): v is ParamRow {
  return (
    Array.isArray(v) &&
    typeof v[0] === 'string' &&
    typeof v[1] === 'string' &&
    ['Path', 'Query', 'Header', 'Cookie'].includes(String(v[2]))
  )
}

function isDocSection(v: unknown): v is DocSection {
  if (!v || typeof v !== 'object') return false
  const section = v as Partial<DocSection>
  return (
    typeof section.title === 'string' &&
    Array.isArray(section.fields) &&
    section.fields.every(
      (f) =>
        f &&
        typeof f.name === 'string' &&
        typeof f.type === 'string' &&
        typeof f.description === 'string' &&
        typeof f.required === 'boolean' &&
        Number.isInteger(f.depth) &&
        f.depth >= 0 &&
        f.depth <= 12,
    )
  )
}

/**
 * 单条接口的防御性归一：缺字段补默认值、类型不符的条目整体剔除（返回 null 并记原因）。
 * 与 stores/apis 的 normalizeApi 同族，但多一层"能不能要"的判定。
 * F01：本命格式标为无损往返，必须保留全部可表达字段（bodyType / bodyFields / graphql /
 * authConfig / assertRules / examples / timeoutMs / followRedirects / folder / id / 说明），
 * 只剔除真正非法的行并写入 warnings，不再静默丢弃。
 */
function normalizeOne(raw: unknown, index: number): { item?: ApiItem; problem?: string } {
  if (!raw || typeof raw !== 'object') return { problem: `第 ${index + 1} 项不是对象` }
  const x = raw as Record<string, unknown>
  if (typeof x.name !== 'string' || !x.name.trim())
    return { problem: `第 ${index + 1} 项缺少 name` }
  if (typeof x.url !== 'string' || !x.url.trim()) return { problem: `「${x.name}」缺少 url` }
  if (!methods.includes(x.m as HttpMethod))
    return { problem: `「${x.name}」方法/协议无效（${String(x.m)}）` }
  if (typeof x.g !== 'number' || !Number.isInteger(x.g) || x.g < 0)
    return { problem: `「${x.name}」分组序号无效` }
  const item: ApiItem = {
    g: x.g,
    m: x.m as HttpMethod,
    name: x.name,
    url: x.url,
    params: Array.isArray(x.params) ? x.params.filter(isParamRow) : [],
    headers: Array.isArray(x.headers) ? x.headers.filter(isParamRow) : [],
    body: typeof x.body === 'string' ? x.body : '',
    auth: typeof x.auth === 'string' && x.auth ? x.auth : '无需认证',
    token: typeof x.token === 'string' ? x.token : '',
    pre: typeof x.pre === 'string' ? x.pre : '',
    post: typeof x.post === 'string' ? x.post : '',
    assert: typeof x.assert === 'string' ? x.assert : '',
  }
  // 稳定 ID（保留原值，维持示例 / 文档 / 工作区关联）
  if (typeof x.id === 'string' && x.id) item.id = x.id
  // 可选运行时字段：存在才带（无损往返；缺省条目不强加 config: null）
  if (x.config !== undefined) item.config = x.config as ApiItem['config']
  if (typeof x.message === 'string' && x.message) item.message = x.message
  if (x.argsDraft && typeof x.argsDraft === 'object' && !Array.isArray(x.argsDraft))
    item.argsDraft = x.argsDraft as Record<string, string>
  if (x.dirty === true) item.dirty = true
  if (x.saved === true) item.saved = true
  if (x.draft === true) item.draft = true
  // 目录路径（多级文件夹）
  if (typeof x.folder === 'string' && x.folder) item.folder = x.folder
  // 接口说明
  if (typeof x.description === 'string' && x.description) item.description = x.description
  if (Array.isArray(x.docSections) && x.docSections.every(isDocSection))
    item.docSections = x.docSections
  if (x.fieldDescriptions && typeof x.fieldDescriptions === 'object' && !Array.isArray(x.fieldDescriptions))
    item.fieldDescriptions = Object.fromEntries(
      Object.entries(x.fieldDescriptions).filter((e): e is [string, string] => typeof e[1] === 'string'),
    )
  // 请求体（结构化）
  if (typeof x.bodyType === 'string') item.bodyType = x.bodyType as ApiItem['bodyType']
  if (Array.isArray(x.bodyFields))
    item.bodyFields = (x.bodyFields as unknown[]).filter(
      (r): r is ParamRow =>
        Array.isArray(r) && typeof r[0] === 'string' && typeof r[1] === 'string',
    ) as ApiItem['bodyFields']
  if (typeof x.graphqlQuery === 'string' && x.graphqlQuery) item.graphqlQuery = x.graphqlQuery
  if (typeof x.graphqlVars === 'string' && x.graphqlVars) item.graphqlVars = x.graphqlVars
  if (typeof x.graphqlSchema === 'string' && x.graphqlSchema) item.graphqlSchema = x.graphqlSchema
  // 认证结构化配置
  if (x.authConfig && typeof x.authConfig === 'object' && !Array.isArray(x.authConfig))
    item.authConfig = x.authConfig as ApiItem['authConfig']
  // 断言规则（结构化）
  if (Array.isArray(x.assertRules)) item.assertRules = x.assertRules as ApiItem['assertRules']
  // 保存的响应示例
  if (Array.isArray(x.examples)) item.examples = x.examples as ApiItem['examples']
  if (typeof x.defaultExampleId === 'string' && x.defaultExampleId)
    item.defaultExampleId = x.defaultExampleId
  if (x.modelRefs && typeof x.modelRefs === 'object' && !Array.isArray(x.modelRefs))
    item.modelRefs = x.modelRefs as ApiItem['modelRefs']
  // 请求级选项：超时 / 重定向
  if (typeof x.timeoutMs === 'number' && x.timeoutMs > 0) item.timeoutMs = x.timeoutMs
  if (typeof x.followRedirects === 'boolean') item.followRedirects = x.followRedirects
  return { item }
}

/**
 * 导出集合为 SpecFerry JSON 文本。
 * - mode='share'（默认）：接口与环境统一脱敏（结构化认证、敏感头、Cookie、已标记变量），顶层 redacted=true；
 * - mode='backup' 且 includeSecrets=true：仅完整备份保留明文凭据（须由调用方显式确认）。
 */
export function exportSpecFerry(
  apis: ApiItem[],
  envs?: (Environment | EnvTuple)[],
  opts: { includeSecrets?: boolean; mode?: 'share' | 'backup' } = {},
): string {
  const mode = opts.mode ?? 'share'
  const preserve = mode === 'backup' && opts.includeSecrets === true
  const payload: SpecCollection = {
    kind: SPEC_COLLECTION_KIND,
    version: SPEC_COLLECTION_VERSION,
    exportedAt: new Date().toISOString(),
    apis: [],
  }
  if (preserve) {
    payload.apis = JSON.parse(JSON.stringify(apis)) as ApiItem[]
  } else {
    const { apis: safeApis } = sanitizeApisForShare(apis)
    payload.apis = safeApis as ApiItem[]
    payload.redacted = true
  }
  if (envs?.length) {
    const list = envs.map((e, i) =>
      Array.isArray(e) ? envFromTuple(e, i) : (JSON.parse(JSON.stringify(e)) as Environment),
    )
    payload.envs = preserve ? list : (sanitizeEnvsForShare(list) as (Environment | EnvTuple)[])
  }
  return JSON.stringify(payload, null, 2)
}

/** 导入 SpecFerry 集合 JSON：校验 kind/version，补全字段，剔除非法项并报告 */
export function parseSpecFerry(text: string): ImportPreview {
  const warnings: string[] = []
  let obj: unknown
  try {
    obj = JSON.parse(text)
  } catch {
    return { apis: [], warnings: ['不是合法的 JSON 文本，无法解析'] }
  }
  if (!obj || typeof obj !== 'object' || Array.isArray(obj))
    return { apis: [], warnings: ['根节点应为集合对象'] }
  const root = obj as Record<string, unknown>
  if (root.kind !== SPEC_COLLECTION_KIND)
    return { apis: [], warnings: [`kind 不是 ${SPEC_COLLECTION_KIND}，不是 SpecFerry 集合文件`] }
  if (root.version !== SPEC_COLLECTION_VERSION)
    warnings.push(
      `集合版本为 ${String(root.version)}，当前支持 v${SPEC_COLLECTION_VERSION}，尽力解析`,
    )
  const list = Array.isArray(root.apis) ? root.apis : []
  if (!list.length) warnings.push('集合中没有接口')
  const apis: ApiItem[] = []
  const clearedPaths: string[] = []
  list.forEach((raw, i) => {
    const { item, problem } = normalizeOne(raw, i)
    if (item) {
      const stripped = stripSharePlaceholdersForImport(item)
      for (const c of stripped.cleared) clearedPaths.push(`${item.name}: ${c}`)
      apis.push(stripped.api as ApiItem)
    } else if (problem) warnings.push('已剔除：' + problem)
  })
  // 参数 / 请求头剔除行数统计（normalizeOne 里被过滤掉的行）
  let droppedRows = 0
  for (const raw of list) {
    const r = raw as Record<string, unknown> | null
    if (
      !r ||
      typeof r !== 'object' ||
      typeof r.name !== 'string' ||
      !methods.includes(r.m as HttpMethod)
    )
      continue
    for (const key of ['params', 'headers'] as const) {
      if (Array.isArray(r[key]))
        droppedRows += (r[key] as unknown[]).filter((v) => !isParamRow(v)).length
    }
  }
  if (droppedRows) warnings.push(`已剔除 ${droppedRows} 行格式非法的参数/请求头`)
  const envs: Environment[] = []
  if (Array.isArray(root.envs)) {
    root.envs.forEach((raw, i) => {
      if (Array.isArray(raw) && raw.length === 3 && raw.every((x) => typeof x === 'string')) {
        envs.push(envFromTuple(raw as EnvTuple, i))
      } else if (raw && typeof raw === 'object' && typeof (raw as { name?: unknown }).name === 'string') {
        const o = raw as Environment
        envs.push({
          id: typeof o.id === 'string' && o.id ? o.id : 'env-import-' + i,
          name: o.name,
          vars: Array.isArray(o.vars)
            ? o.vars
                .filter((v) => v && typeof v.key === 'string')
                .map((v) => {
                  let value = typeof v.value === 'string' ? v.value : String(v.value ?? '')
                  if (isShareSecretPlaceholder(value)) {
                    clearedPaths.push(`${o.name}: ${v.key}`)
                    value = ''
                  }
                  return {
                    key: v.key,
                    value,
                    secret: !!v.secret,
                    enabled: v.enabled !== false,
                    note: v.note ?? '',
                  }
                })
            : [],
        })
      }
    })
  }
  if (root.redacted === true || clearedPaths.length) {
    const detail = clearedPaths.length
      ? `（${clearedPaths.length} 处占位符已置空：${clearedPaths.slice(0, 5).join('、')}${clearedPaths.length > 5 ? ' 等' : ''}）`
      : ''
    warnings.push('分享文件中凭据已脱敏，请补填' + detail)
  }
  const envsHint = envs.length
    ? `文件包含 ${envs.length} 个环境定义，导入时可一并写入`
    : undefined
  return { apis, envsHint, envs: envs.length ? envs : undefined, warnings }
}
