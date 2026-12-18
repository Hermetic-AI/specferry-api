<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { isApiError } from '@/api/http'
import { platformApi } from '@/api/platform'
import type { ChangeItem, ChangeRequest, SnapshotObject, SnapshotResponse } from '@/api/types'
import {
  platformErrorInfo,
  usePlatform,
  type DraftConflictInfo,
  type DraftEnvelopeRecord,
  type DraftSaveResult,
  type DraftSlotInfo,
  type PlatformErrorInfo,
} from '@/stores/platform'
import { useApis } from '@/stores/apis'
import { usePlatformMapping } from '@/stores/platformMapping'
import { useDataSource } from '@/stores/dataSource'
import { contractPath } from '@/utils/onlineEdit'
import { useProject } from '@/stores/project'
import { useUi } from '@/stores/ui'
import AppIcon from '@/components/icons/AppIcon.vue'
import STable from '@/components/data/STable.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import PlatformErrorBox from '@/components/feedback/PlatformErrorBox.vue'
import {
  HTTP_METHODS,
  applyFolderForm,
  applyOperationForm,
  asObject,
  cloneJson,
  createFolderObject,
  createOperationObject,
  deepEqual,
  folderFormFrom,
  mergeLocalOntoServer,
  operationFormFrom,
  signatureOf,
  summarizeDiff,
  uuidV4,
  validateFolderForm,
  validateOperationForm,
  type FolderForm,
  type JsonObject,
  type OperationForm,
} from '@/utils/onlineEdit'

/**
 * 在线编辑面板（D8–D10）：基于协作线最新快照显式提交 upsert / delete。
 *
 * - 首版只开放可验证往返的 HTTP operation 与 folder 字段；其余对象只读。
 * - 提交带 expectedRev 与 ifDigest；任何写入都需用户显式点击提交，不修改本地集合。
 * - 起草内容与待确认幂等键保存在按服务端/用户/项目/协作线隔离的本地草稿里。
 * - 超时/断网保留“结果未知”待确认状态；同键同体重试，内容变化须确认生成新键。
 * - 409 EXPECTED_REV_MISMATCH / OBJECT_DIGEST_MISMATCH 读取最新快照并展示差异，
 *   保留草稿，由用户逐对象选择保留本地或采用服务端后再基于最新版本重建并显式提交。
 * - replay=true 时重新读取最新快照，区分“提交版本”与“当前最新版本”。
 */
type PendingState = 'unknown' | 'failed'

interface EditRecord {
  id: string
  baseDigest: string | null
  baseObject: JsonObject | null
  object: JsonObject
  deleted: boolean
}

interface PendingSubmit {
  key: string
  signature: string
  body: ChangeRequest
  at: string
  state: PendingState
  errorCode?: string
  traceId?: string
}

interface EditDraft {
  version: 1
  projectId: string
  lineId: string
  baseRev: number
  baseRootHash: string
  baseObjects: SnapshotObject[]
  edits: Record<string, EditRecord>
  pending: PendingSubmit | null
  needsRefresh?: boolean
  savedAt?: string
}

interface LocalChange {
  id: string
  op: 'upsert' | 'delete'
  object?: JsonObject
  ifDigest?: string
  before: JsonObject | null
  after: JsonObject | null
  isNew: boolean
  summary: string
}

interface RowView {
  id: string
  kind: string
  title: string
  hint: string
  digest: string
  editable: boolean
  isNew: boolean
  deleted: boolean
  modified: boolean
  baseItem: SnapshotObject | null
  object: JsonObject
}

interface DiffRow {
  id: string
  kind: string
  title: string
  localText: string
  serverText: string
  overlap: boolean
  resolved: boolean
  localOnly: boolean
}

const DRAFT_KIND = 'online-edit.v1'

const PARAM_LOCATIONS = ['path', 'query', 'header', 'cookie'] as const

interface ParamEditRow {
  in: string
  name: string
  required: boolean
  description: string
  type: string
  example: string
  raw: JsonObject | null
}

interface ResponseEditRow {
  status: string
  description: string
  contentType: string
  schemaText: string
  exampleText: string
  raw: JsonObject | null
}

interface OperationExtForm {
  params: ParamEditRow[]
  otherParams: unknown[]
  bodyEnabled: boolean
  bodyRequired: boolean
  bodyContentType: string
  bodySchemaText: string
  bodyRaw: JsonObject | null
  responses: ResponseEditRow[]
  authRef: string
  /** 加载时的字段组签名，仅当用户改动对应字段组时才写回该组（保留未知字段） */
  origParams: string
  origBody: string
  origResponses: string
  origAuthRef: string
}

const platform = usePlatform()
const project = useProject()
const route = useRoute()
const router = useRouter()
const apis = useApis()
const mapping = usePlatformMapping()
const source = useDataSource()
const submittedObjects = ref<{id:string;rev:number}[]>([])
const ui = useUi()

const canRead = computed(() => platform.isOnline && platform.can('contract.read'))
const canWrite = computed(() => platform.isOnline && platform.can('contract.write'))
const canManual = computed(() => platform.isOnline && platform.can('manual.write'))

/* ---------------- 状态 ---------------- */
const baseRev = ref(0)
const baseRootHash = ref('')
const baseObjects = ref<SnapshotObject[]>([])
const edits = ref<Record<string, EditRecord>>({})
const pending = ref<PendingSubmit | null>(null)
const needsRefresh = ref(false)
const loaded = ref(false)
const loading = ref(false)
const loadError = ref<PlatformErrorInfo | null>(null)
const error = ref<PlatformErrorInfo | null>(null)
const submitting = ref(false)
const resultNotice = ref<{ kind: 'ok' | 'replay' | 'info'; text: string } | null>(null)
const savedAt = ref('')

/* —— 草稿可靠性状态（W02/F22） —— */
const draftRevision = ref(0)
const draftPersistState = ref<'idle' | 'dirty' | 'saving' | 'saved' | 'failed'>('idle')
const draftError = ref('')
const draftConflict = ref<DraftConflictInfo | null>(null)
const draftSlots = ref<DraftSlotInfo[]>([])
const storageWarning = ref('')
const draftStorage = ref<'idb+ls' | 'ls-only' | ''>('')
const slotNotice = ref('')
const draftLoadNotice = ref('')

/* —— W10 路由定位（panel=online&id=<objectId>） —— */
const focusId = ref('')
const focusNotice = ref('')
const focusedAppliedFor = ref('')

/* —— F10 在线编辑扩展字段组（参数/请求体/响应/认证/示例） —— */
const extForm = ref<OperationExtForm>(emptyExtForm())

const latestSnapshot = ref<SnapshotResponse | null>(null)
const conflictMode = ref<'' | 'conflict' | 'stale'>('')
const conflictChoices = ref<Record<string, 'local' | 'server'>>({})
const conflictLoading = ref(false)

const mode = ref<'' | 'edit' | 'new-op' | 'new-folder'>('')
const editingId = ref('')
const opForm = ref<OperationForm>(emptyOpForm())
const folderForm = ref<FolderForm>({ name: '', parentId: '' })

let initToken = 0
let initController: AbortController | null = null
let latestToken = 0
let latestController: AbortController | null = null
let submitController: AbortController | null = null
let submitSeq = 0

const context = computed(() => ({
  userId: platform.user?.userId ?? '',
  projectId: platform.projectId,
  lineId: platform.lineId,
}))

function emptyOpForm(parentId = ''): OperationForm {
  return { method: 'GET', path: '/', summary: '', description: '', parentId }
}

function emptyFolderForm(): FolderForm {
  return { name: '', parentId: '' }
}

function emptyExtForm(): OperationExtForm {
  return {
    params: [],
    otherParams: [],
    bodyEnabled: false,
    bodyRequired: false,
    bodyContentType: 'application/json',
    bodySchemaText: '',
    bodyRaw: null,
    responses: [],
    authRef: '',
    origParams: '',
    origBody: '',
    origResponses: '',
    origAuthRef: '',
  }
}

/* ---------------- F10 扩展字段组：提取 / 校验 / 深合并回写 ---------------- */
function extParamsSnapshot(form: OperationExtForm): string {
  return JSON.stringify({
    params: form.params.map((p) => ({
      in: p.in,
      name: p.name,
      required: p.required,
      description: p.description,
      type: p.type,
      example: p.example,
    })),
    other: form.otherParams,
  })
}

function extBodySnapshot(form: OperationExtForm): string {
  return JSON.stringify({
    enabled: form.bodyEnabled,
    required: form.bodyRequired,
    contentType: form.bodyContentType,
    schemaText: form.bodySchemaText,
  })
}

function extResponsesSnapshot(form: OperationExtForm): string {
  return JSON.stringify(
    form.responses.map((r) => ({
      status: r.status,
      description: r.description,
      contentType: r.contentType,
      schemaText: r.schemaText,
      exampleText: r.exampleText,
    })),
  )
}

function parseExampleText(text: string): { present: boolean; value?: unknown } {
  const trimmed = text.trim()
  if (!trimmed) return { present: false }
  try {
    return { present: true, value: JSON.parse(trimmed) as unknown }
  } catch {
    return { present: true, value: text }
  }
}

function extFormFrom(obj: JsonObject): OperationExtForm {
  const form = emptyExtForm()
  const contract = asObject(obj['contract']) ?? {}
  const rawParams = Array.isArray(contract['parameters']) ? contract['parameters'] : []
  for (const item of rawParams) {
    const rec = asObject(item)
    if (!rec || typeof rec['name'] !== 'string') {
      form.otherParams.push(item)
      continue
    }
    const schema = asObject(rec['schema'])
    form.params.push({
      in: str(rec['in']) || 'query',
      name: str(rec['name']),
      required: rec['required'] === true,
      description: str(rec['description']),
      type: typeof schema?.['type'] === 'string' ? schema['type'] : '',
      example: rec['example'] === undefined ? '' : JSON.stringify(rec['example']),
      raw: cloneJson(rec),
    })
  }
  const rawBody = asObject(contract['requestBody'])
  if (rawBody) {
    form.bodyEnabled = true
    form.bodyRequired = rawBody['required'] === true
    form.bodyRaw = cloneJson(rawBody)
    const content = asObject(rawBody['content'])
    if (content) {
      const keys = Object.keys(content)
      const ct = keys.includes('application/json') ? 'application/json' : (keys[0] ?? 'application/json')
      form.bodyContentType = ct
      const media = asObject(content[ct])
      if (media && media['schema'] !== undefined) {
        form.bodySchemaText = JSON.stringify(media['schema'], null, 2)
      }
    }
  }
  const rawResponses = asObject(contract['responses'])
  if (rawResponses) {
    for (const [status, raw] of Object.entries(rawResponses)) {
      const rec = asObject(raw) ?? {}
      const content = asObject(rec['content'])
      let ct = ''
      let media: JsonObject | null = null
      if (content) {
        const keys = Object.keys(content)
        ct = keys.includes('application/json') ? 'application/json' : (keys[0] ?? '')
        if (ct) media = asObject(content[ct])
      }
      form.responses.push({
        status,
        description: str(rec['description']),
        contentType: ct,
        schemaText: media && media['schema'] !== undefined ? JSON.stringify(media['schema'], null, 2) : '',
        exampleText: media && media['example'] !== undefined ? JSON.stringify(media['example'], null, 2) : '',
        raw: cloneJson(rec),
      })
    }
  }
  const execution = asObject(obj['execution'])
  form.authRef = str(execution?.['authRef'])
  form.origParams = extParamsSnapshot(form)
  form.origBody = extBodySnapshot(form)
  form.origResponses = extResponsesSnapshot(form)
  form.origAuthRef = form.authRef
  return form
}

function addParamRow(): void {
  extForm.value.params.push({
    in: 'query',
    name: '',
    required: false,
    description: '',
    type: 'string',
    example: '',
    raw: null,
  })
}

function removeParamRow(index: number): void {
  extForm.value.params.splice(index, 1)
}

function addResponseRow(): void {
  extForm.value.responses.push({
    status: '200',
    description: '',
    contentType: 'application/json',
    schemaText: '',
    exampleText: '',
    raw: null,
  })
}

function removeResponseRow(index: number): void {
  extForm.value.responses.splice(index, 1)
}

/**
 * 将基础表单与已改动的扩展字段组深合并回原对象：
 * - 未改动的字段组完全不动（contract 参数/响应、provenance、extensions 等未知字段原样保留）；
 * - 改动的字段组在原始子对象副本上仅修改开放字段，保留未知键；
 * - 示例/描述等解析失败明确报错，不静默丢弃。
 */
function applyOperationExtGroups(
  base: JsonObject,
  op: OperationForm,
  ext: OperationExtForm,
): { ok: true; object: JsonObject } | { ok: false; error: string } {
  const next = applyOperationForm(base, op)
  const contract = cloneJson(asObject(next['contract']) ?? {})
  let contractChanged = false

  if (extParamsSnapshot(ext) !== ext.origParams) {
    const seen = new Set<string>()
    const out: unknown[] = []
    const allowed: readonly string[] = PARAM_LOCATIONS
    for (const row of ext.params) {
      const name = row.name.trim()
      if (!name) return { ok: false, error: '参数名称不能为空' }
      const loc = row.in.trim() || 'query'
      if (!allowed.includes(loc)) {
        return { ok: false, error: `参数「${name}」的位置必须是 path / query / header / cookie` }
      }
      const key = `${loc}:${name}`
      if (seen.has(key)) return { ok: false, error: `参数重复：${loc} · ${name}` }
      seen.add(key)
      const item: JsonObject = row.raw ? cloneJson(row.raw) : {}
      item['in'] = loc
      item['name'] = name
      item['required'] = row.required
      const desc = row.description.trim()
      if (desc) item['description'] = desc
      else delete item['description']
      const rawSchema = row.raw ? asObject(row.raw['schema']) : null
      const schema: JsonObject = rawSchema ? cloneJson(rawSchema) : {}
      const type = row.type.trim()
      if (type) schema['type'] = type
      else delete schema['type']
      if (Object.keys(schema).length) item['schema'] = schema
      else delete item['schema']
      const ex = parseExampleText(row.example)
      if (ex.present) item['example'] = ex.value
      else delete item['example']
      out.push(item)
    }
    for (const extra of ext.otherParams) out.push(extra)
    if (out.length) contract['parameters'] = out
    else delete contract['parameters']
    contractChanged = true
  }

  if (extBodySnapshot(ext) !== ext.origBody) {
    if (ext.bodyEnabled) {
      const raw = ext.bodyRaw ? cloneJson(ext.bodyRaw) : {}
      raw['required'] = ext.bodyRequired
      const content = asObject(raw['content']) ? cloneJson(asObject(raw['content']) as JsonObject) : {}
      const ct = ext.bodyContentType.trim() || 'application/json'
      const existingMedia = asObject(content[ct])
      const media: JsonObject = existingMedia ? cloneJson(existingMedia) : {}
      const schemaText = ext.bodySchemaText.trim()
      if (schemaText) {
        let parsed: unknown
        try {
          parsed = JSON.parse(schemaText) as unknown
        } catch (err) {
          return {
            ok: false,
            error: `请求体 schema 不是合法 JSON：${err instanceof Error ? err.message : '解析失败'}`,
          }
        }
        if (!asObject(parsed) && typeof parsed !== 'boolean') {
          return { ok: false, error: '请求体 schema 必须是 JSON 对象或布尔值' }
        }
        media['schema'] = parsed
      } else {
        delete media['schema']
      }
      content[ct] = media
      raw['content'] = content
      contract['requestBody'] = raw
    } else {
      delete contract['requestBody']
    }
    contractChanged = true
  }

  if (extResponsesSnapshot(ext) !== ext.origResponses) {
    const responses: JsonObject = {}
    const seenStatus = new Set<string>()
    for (const row of ext.responses) {
      const status = row.status.trim()
      if (!status) return { ok: false, error: '响应状态码不能为空' }
      if (seenStatus.has(status)) return { ok: false, error: `响应状态码重复：${status}` }
      seenStatus.add(status)
      const item: JsonObject = row.raw ? cloneJson(row.raw) : {}
      const desc = row.description.trim()
      if (desc) item['description'] = desc
      else delete item['description']
      const content = asObject(item['content']) ? cloneJson(asObject(item['content']) as JsonObject) : {}
      const ct = row.contentType.trim()
      if (ct) {
        const existingMedia = asObject(content[ct])
        const media: JsonObject = existingMedia ? cloneJson(existingMedia) : {}
        const schemaText = row.schemaText.trim()
        if (schemaText) {
          let parsed: unknown
          try {
            parsed = JSON.parse(schemaText) as unknown
          } catch (err) {
            return {
              ok: false,
              error: `响应 ${status} 的 schema 不是合法 JSON：${err instanceof Error ? err.message : '解析失败'}`,
            }
          }
          if (!asObject(parsed) && typeof parsed !== 'boolean') {
            return { ok: false, error: `响应 ${status} 的 schema 必须是 JSON 对象或布尔值` }
          }
          media['schema'] = parsed
        } else {
          delete media['schema']
        }
        const ex = parseExampleText(row.exampleText)
        if (ex.present) media['example'] = ex.value
        else delete media['example']
        content[ct] = media
      }
      if (Object.keys(content).length) item['content'] = content
      else delete item['content']
      responses[status] = item
    }
    if (Object.keys(responses).length) contract['responses'] = responses
    else delete contract['responses']
    contractChanged = true
  }

  if (contractChanged) {
    if (Object.keys(contract).length) next['contract'] = contract
    else delete next['contract']
  }

  if (ext.authRef.trim() !== ext.origAuthRef.trim()) {
    const existingExec = asObject(next['execution'])
    const execution: JsonObject = existingExec ? cloneJson(existingExec) : {}
    const auth = ext.authRef.trim()
    if (auth) execution['authRef'] = auth
    else delete execution['authRef']
    if (Object.keys(execution).length) next['execution'] = execution
    else delete next['execution']
  }

  return { ok: true, object: next }
}

function localError(code: string, message: string): PlatformErrorInfo {
  return {
    code,
    message,
    traceId: '',
    status: 0,
    at: new Date().toISOString(),
    detail: message,
    timeout: false,
    network: false,
    aborted: false,
  }
}

function str(v: unknown): string {
  return typeof v === 'string' ? v : ''
}

function idOf(item: SnapshotObject): string {
  return str(asObject(item.object)?.['id'])
}

function kindOf(obj: JsonObject | null | undefined): string {
  return str(obj?.['kind']) || 'unknown'
}

function titleOf(obj: JsonObject | null | undefined): string {
  if (!obj) return '—'
  const kind = kindOf(obj)
  const manual = asObject(obj['manual'])
  const contract = asObject(obj['contract'])
  const name = str(obj['name'])
  const id = str(obj['id'])
  const method = str(contract?.['method'])
  const path = str(contract?.['path'])
  if (kind === 'operation') return str(manual?.['summary']) || [method, path].filter(Boolean).join(' ') || id || '—'
  if (kind === 'folder' || kind === 'schema') return name || id || '—'
  if (kind === 'settings') return str(obj['title']) || '文档设置'
  return str(manual?.['summary']) || name || str(obj['title']) || id || '—'
}

function hintOf(obj: JsonObject | null | undefined): string {
  if (!obj) return ''
  const kind = kindOf(obj)
  const contract = asObject(obj['contract'])
  const manual = asObject(obj['manual'])
  if (kind === 'operation') {
    const method = str(contract?.['method'])
    const path = str(contract?.['path'])
    const bits = [[method, path].filter(Boolean).join(' ')]
    const protocol = str(obj['protocol'])
    if (protocol && protocol !== 'http') bits.push(protocol.toUpperCase())
    if (str(manual?.['description'])) bits.push('含人工说明')
    return bits.filter(Boolean).join(' · ')
  }
  if (kind === 'folder') return '目录'
  if (kind === 'schema') return str(asObject(obj['schema'])?.['type']) || 'schema'
  if (kind === 'settings') {
    const version = str(obj['version'])
    const openapi = str(obj['openapiVersion'])
    return [version && `v${version}`, openapi && `OpenAPI ${openapi}`].filter(Boolean).join(' · ')
  }
  return kind
}

function shortHash(v: string): string {
  return v.length > 12 ? v.slice(0, 12) + '…' : v
}

function shortId(v: string): string {
  return v.length > 8 ? v.slice(0, 8) + '…' : v
}

function isEditableObject(obj: JsonObject): boolean {
  const kind = kindOf(obj)
  if (kind === 'folder') return true
  return kind === 'operation' && str(obj['protocol']) === 'http'
}

function isCurrent(userId: string, projectId: string, lineId: string): boolean {
  return (
    (platform.user?.userId ?? '') === userId &&
    platform.projectId === projectId &&
    platform.lineId === lineId
  )
}

function isConflictCode(code: string): boolean {
  return (
    code === 'EXPECTED_REV_MISMATCH' ||
    code === 'OBJECT_DIGEST_MISMATCH' ||
    code === 'OBJECT_NOT_FOUND'
  )
}

/* ---------------- 派生状态 ---------------- */
const baseMap = computed(() => {
  const map = new Map<string, SnapshotObject>()
  for (const item of baseObjects.value) {
    const id = idOf(item)
    if (id) map.set(id, item)
  }
  return map
})

const localChanges = computed<LocalChange[]>(() => {
  const map = baseMap.value
  const out: LocalChange[] = []
  for (const [id, rec] of Object.entries(edits.value)) {
    const baseItem = map.get(id)
    if (!rec.baseDigest && !baseItem) {
      if (rec.deleted) continue
      out.push({
        id,
        op: 'upsert',
        object: rec.object,
        before: null,
        after: rec.object,
        isNew: true,
        summary: `新增 ${kindOf(rec.object)} · ${titleOf(rec.object)}`,
      })
      continue
    }
    const baseObj = rec.baseObject ?? (baseItem ? asObject(baseItem.object) : null)
    const baseDigest = rec.baseDigest ?? baseItem?.digest
    if (rec.deleted) {
      out.push({
        id,
        op: 'delete',
        ifDigest: baseDigest,
        before: baseObj,
        after: null,
        isNew: false,
        summary: `删除 ${baseObj ? `${kindOf(baseObj)} · ${titleOf(baseObj)}` : id}`,
      })
      continue
    }
    if (baseObj && deepEqual(rec.object, baseObj)) continue
    out.push({
      id,
      op: 'upsert',
      object: rec.object,
      ifDigest: baseDigest,
      before: baseObj,
      after: rec.object,
      isNew: !baseItem,
      summary: baseObj ? summarizeDiff(baseObj, rec.object) : `新增 · ${titleOf(rec.object)}`,
    })
  }
  return out
})

const hasLocalChanges = computed(() => localChanges.value.length > 0)

const requestBody = computed<ChangeRequest>(() => ({
  expectedRev: baseRev.value,
  changes: localChanges.value.map((c): ChangeItem => {
    if (c.op === 'delete') {
      return { op: 'delete', id: c.id, ...(c.ifDigest ? { ifDigest: c.ifDigest } : {}) }
    }
    return { op: 'upsert', object: c.object, ...(c.ifDigest ? { ifDigest: c.ifDigest } : {}) }
  }),
}))

const bodySignature = computed(() =>
  hasLocalChanges.value ? signatureOf(requestBody.value) : '',
)

const pendingMatches = computed(
  () =>
    !!pending.value &&
    hasLocalChanges.value &&
    pending.value.signature === bodySignature.value,
)

const submitLabel = computed(() => {
  if (submitting.value) return '提交中…'
  if (!hasLocalChanges.value) return '提交到服务端'
  const p = pending.value
  if (p && p.signature === bodySignature.value) {
    if (p.state === 'unknown') return '以同键重试提交'
    if (p.errorCode === 'IDEM_KEY_CONFLICT') return '生成新幂等键并提交（需确认）'
    return '以同键重试提交'
  }
  if (p) return '提交到服务端（需确认新操作）'
  return '提交到服务端（显式）'
})

const submitDisabled = computed(
  () =>
    submitting.value ||
    !canWrite.value ||
    !loaded.value ||
    needsRefresh.value ||
    !hasLocalChanges.value ||
    draftPersistState.value === 'failed' ||
    !!draftConflict.value ||
    (!!latestSnapshot.value && !!conflictMode.value),
)

const rows = computed<RowView[]>(() => {
  const list: RowView[] = []
  const seen = new Set<string>()
  for (const item of baseObjects.value) {
    const obj = asObject(item.object) ?? {}
    const id = str(obj['id'])
    if (!id) continue
    seen.add(id)
    const rec = edits.value[id]
    const current = rec ? rec.object : obj
    const deleted = !!rec?.deleted
    const modified = !!rec && !deleted && (rec.baseDigest === null || !deepEqual(rec.object, obj))
    list.push({
      id,
      kind: kindOf(current),
      title: titleOf(current),
      hint: hintOf(current),
      digest: item.digest,
      editable: isEditableObject(current),
      isNew: false,
      deleted,
      modified,
      baseItem: item,
      object: current,
    })
  }
  for (const [id, rec] of Object.entries(edits.value)) {
    if (seen.has(id) || rec.deleted) continue
    list.push({
      id,
      kind: kindOf(rec.object),
      title: titleOf(rec.object),
      hint: hintOf(rec.object),
      digest: '（未提交）',
      editable: isEditableObject(rec.object),
      isNew: true,
      deleted: false,
      modified: true,
      baseItem: null,
      object: rec.object,
    })
  }
  return list
})

const folderNodes = computed(() => {
  const map = new Map<string, { id: string; name: string; parentId: string }>()
  for (const item of baseObjects.value) {
    const obj = asObject(item.object)
    if (!obj || kindOf(obj) !== 'folder') continue
    const id = str(obj['id'])
    if (!id) continue
    const rec = edits.value[id]
    if (rec?.deleted) continue
    const cur = rec ? rec.object : obj
    map.set(id, {
      id,
      name: str(cur['name']) || id,
      parentId: str(cur['parentId']),
    })
  }
  for (const [id, rec] of Object.entries(edits.value)) {
    if (map.has(id) || rec.deleted || kindOf(rec.object) !== 'folder') continue
    map.set(id, {
      id,
      name: str(rec.object['name']) || id,
      parentId: str(rec.object['parentId']),
    })
  }
  return [...map.values()]
})

function isUnder(parentId: string, folderId: string): boolean {
  let cur = parentId
  const seen = new Set<string>()
  while (cur) {
    if (cur === folderId) return true
    if (seen.has(cur)) return false
    seen.add(cur)
    cur = folderNodes.value.find((f) => f.id === cur)?.parentId ?? ''
  }
  return false
}

function parentOptions(excludeFolderId = ''): { id: string; label: string }[] {
  return folderNodes.value
    .filter((f) => !excludeFolderId || (f.id !== excludeFolderId && !isUnder(f.parentId, excludeFolderId)))
    .map((f) => ({ id: f.id, label: f.name }))
}

const editingRow = computed<RowView | null>(
  () => rows.value.find((r) => r.id === editingId.value) ?? null,
)

const conflictRows = computed<DiffRow[]>(() => {
  const latest = latestSnapshot.value
  if (!latest) return []
  const latestMap = new Map<string, SnapshotObject>()
  for (const item of latest.objects) {
    const id = idOf(item)
    if (id) latestMap.set(id, item)
  }
  const changesById = new Map(localChanges.value.map((c) => [c.id, c]))
  const ids = new Set<string>([
    ...baseMap.value.keys(),
    ...latestMap.keys(),
    ...changesById.keys(),
  ])
  const out: DiffRow[] = []
  for (const id of ids) {
    const baseItem = baseMap.value.get(id) ?? null
    const latestItem = latestMap.get(id) ?? null
    const change = changesById.get(id) ?? null
    const baseObj = baseItem ? asObject(baseItem.object) : null
    const latestObj = latestItem ? asObject(latestItem.object) : null
    const serverChanged = (baseItem?.digest ?? '') !== (latestItem?.digest ?? '')
    const localChanged = !!change
    if (!serverChanged && !localChanged) continue

    const localDeleted = change?.op === 'delete'
    const bothDeleted = localChanged && localDeleted && !latestItem
    const alreadyApplied =
      localChanged &&
      !localDeleted &&
      !!latestObj &&
      !!change?.after &&
      deepEqual(change.after, latestObj) &&
      serverChanged
    const resolved = bothDeleted || alreadyApplied
    const overlap = localChanged && serverChanged && !resolved

    const kindSource = latestObj ?? change?.after ?? baseObj
    let localText = ''
    let serverText = ''
    if (change) {
      if (change.op === 'delete') {
        localText = change.before
          ? `删除对象（原 ${kindOf(change.before)} · ${titleOf(change.before)}）`
          : '删除对象'
      } else if (!change.before) {
        localText = `新增 ${kindOf(change.after)} · ${titleOf(change.after)}`
      } else {
        localText = summarizeDiff(change.before, change.after)
      }
    }
    if (serverChanged) {
      if (!baseItem && latestItem) {
        serverText = `服务端新增 ${kindOf(latestObj)} · ${titleOf(latestObj)}`
      } else if (baseItem && !latestItem) {
        serverText = '服务端已删除该对象'
      } else if (baseObj && latestObj) {
        serverText = summarizeDiff(baseObj, latestObj)
      }
    }
    if (bothDeleted) serverText = '双方均已删除该对象'
    if (alreadyApplied) {
      serverText = `${serverText ? serverText + ' · ' : ''}服务端内容已与本地草稿一致（上次提交可能已生效）`
    }
    out.push({
      id,
      kind: kindOf(kindSource),
      title: titleOf(kindSource),
      localText: localText || '—',
      serverText: serverText || '—',
      overlap,
      resolved,
      localOnly: localChanged && !serverChanged,
    })
  }
  return out
})

const unresolvedConflicts = computed(() =>
  conflictRows.value.filter((r) => r.overlap && !conflictChoices.value[r.id]),
)

const canRebaseRebuild = computed(
  () =>
    !!latestSnapshot.value &&
    unresolvedConflicts.value.length === 0 &&
    hasLocalChanges.value &&
    !conflictLoading.value,
)

/** 草稿状态标签：区分 内存已改 / 正在落盘 / 已存浏览器 / 服务器已接收 / 结果待确认 / 落盘失败。 */
const draftStateLabel = computed(() => {
  if (submitting.value) return '正在提交（结果待确认）'
  if (draftPersistState.value === 'saving') return '正在落盘'
  if (draftPersistState.value === 'failed') {
    return `落盘失败（内存编辑保留）${draftError.value ? '：' + draftError.value : ''}`
  }
  if (needsRefresh.value) return '服务器已接收（等待刷新确认）'
  if (pending.value && pending.value.state === 'unknown') return '结果待确认（待核对）'
  if (draftConflict.value) return '另一标签已更新草稿（未覆盖）'
  if (hasLocalChanges.value) {
    return draftPersistState.value === 'dirty' ? '内存已改（尚未落盘）' : '已存浏览器草稿（尚未提交）'
  }
  if (pending.value && pending.value.state === 'failed') return '上次提交被拒（草稿保留）'
  if (
    resultNotice.value &&
    (resultNotice.value.kind === 'ok' || resultNotice.value.kind === 'replay') &&
    draftPersistState.value === 'saved'
  ) {
    return '服务器已接收'
  }
  if (savedAt.value) return '已存浏览器草稿'
  return '与基准一致'
})

/* —— W10 路由定位：panel=online&id=<objectId> —— */
const routeFocusId = computed(() => {
  const q = route.query
  const panel = typeof q.panel === 'string' ? q.panel : ''
  const id = typeof q.id === 'string' ? q.id.trim() : ''
  return panel === 'online' && id ? id : ''
})
const focusRow = computed<RowView | null>(() =>
  focusId.value ? (rows.value.find((r) => r.id === focusId.value) ?? null) : null,
)
const focusLocalChange = computed<LocalChange | null>(() =>
  focusId.value ? (localChanges.value.find((c) => c.id === focusId.value) ?? null) : null,
)

watch(
  () => [routeFocusId.value, loaded.value, rows.value.length] as const,
  () => {
    const id = routeFocusId.value
    if (!id) {
      focusId.value = ''
      focusNotice.value = ''
      focusedAppliedFor.value = ''
      return
    }
    if (focusId.value !== id) {
      focusId.value = id
      focusNotice.value = ''
      focusedAppliedFor.value = ''
    }
    if (!loaded.value || focusedAppliedFor.value === id) return
    const row = rows.value.find((r) => r.id === id) ?? null
    focusedAppliedFor.value = id
    if (!row) {
      focusNotice.value = `未在当前协作线快照中找到对象 ${id}（可能已删除或不在当前项目/协作线）`
      return
    }
    if (row.deleted) {
      focusNotice.value = '该对象在本地草稿中已标记删除。'
    } else if (!row.editable) {
      focusNotice.value = `对象 ${id} 为只读类型（${row.kind}），仅定位展示在线状态与基准 rev。`
    } else if (!canWrite.value) {
      focusNotice.value = `当前缺少 contract.write 权限：仅定位对象 ${id} 并展示状态。`
    } else {
      focusNotice.value = ''
      startEdit(row)
    }
    void nextTick(() => {
      const el = document.getElementById('online-row-' + id)
      if (el && typeof el.scrollIntoView === 'function') {
        el.scrollIntoView({ block: 'center', behavior: 'smooth' })
      }
    })
  },
  { immediate: true },
)

/* ---------------- 草稿持久化（W02/F22） ---------------- */
function parsePending(raw: unknown): PendingSubmit | null {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null
  const p = raw as Record<string, unknown>
  const body = p.body && typeof p.body === 'object' && !Array.isArray(p.body)
    ? (p.body as Record<string, unknown>)
    : null
  if (
    typeof p.key !== 'string' ||
    typeof p.signature !== 'string' ||
    !body ||
    !Array.isArray(body.changes)
  ) {
    return null
  }
  return {
    key: p.key,
    signature: p.signature,
    body: {
      expectedRev: Number(body.expectedRev),
      changes: body.changes as ChangeItem[],
    },
    at: typeof p.at === 'string' ? p.at : '',
    state: p.state === 'failed' ? 'failed' : 'unknown',
    errorCode: typeof p.errorCode === 'string' ? p.errorCode : undefined,
    traceId: typeof p.traceId === 'string' ? p.traceId : undefined,
  }
}

function parseEdits(raw: unknown): Record<string, EditRecord> {
  const editMap: Record<string, EditRecord> = {}
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return editMap
  for (const [id, rawRec] of Object.entries(raw as Record<string, unknown>)) {
    if (!rawRec || typeof rawRec !== 'object' || Array.isArray(rawRec)) continue
    const rec = rawRec as Record<string, unknown>
    const obj = asObject(rec.object)
    if (typeof rec.id !== 'string' || rec.id !== id || !obj) continue
    editMap[id] = {
      id,
      baseDigest: typeof rec.baseDigest === 'string' ? rec.baseDigest : null,
      baseObject: asObject(rec.baseObject),
      object: obj,
      deleted: rec.deleted === true,
    }
  }
  return editMap
}

function buildEditDraft(args: {
  projectId: string
  lineId: string
  baseRev: number
  baseRootHash: string
  baseObjects: SnapshotObject[]
  editsRaw: unknown
  pendingRaw: unknown
  needsRefresh: boolean
  savedAt: string
}): EditDraft | null {
  if (args.projectId !== platform.projectId || args.lineId !== platform.lineId) return null
  if (!Number.isInteger(args.baseRev) || args.baseRev < 0) return null
  if (typeof args.baseRootHash !== 'string' || !Array.isArray(args.baseObjects)) return null
  return {
    version: 1,
    projectId: args.projectId,
    lineId: args.lineId,
    baseRev: args.baseRev,
    baseRootHash: args.baseRootHash,
    baseObjects: args.baseObjects,
    edits: parseEdits(args.editsRaw),
    pending: parsePending(args.pendingRaw),
    needsRefresh: args.needsRefresh === true,
    savedAt: args.savedAt,
  }
}

function buildDraftFromRecord(record: DraftEnvelopeRecord): EditDraft | null {
  const meta = record.meta ?? {}
  const heavy = asObject(record.heavy)
  const baseObjectsRaw = heavy?.['baseObjects']
  if (!Array.isArray(baseObjectsRaw)) return null
  return buildEditDraft({
    projectId: record.projectId,
    lineId: record.lineId,
    baseRev: record.baseRev,
    baseRootHash: typeof meta['baseRootHash'] === 'string' ? meta['baseRootHash'] : '',
    baseObjects: baseObjectsRaw as SnapshotObject[],
    editsRaw: heavy?.['edits'],
    pendingRaw: record.pending,
    needsRefresh: meta['needsRefresh'] === true,
    savedAt: record.savedAt,
  })
}

function applyDraftState(draft: EditDraft): void {
  baseRev.value = draft.baseRev
  baseRootHash.value = draft.baseRootHash
  baseObjects.value = draft.baseObjects
  edits.value = draft.edits
  pending.value = draft.pending
  needsRefresh.value = draft.needsRefresh === true
  savedAt.value = draft.savedAt ?? ''
  loaded.value = true
  draftPersistState.value = 'saved'
  draftError.value = ''
}

/** 落盘草稿：大快照进 IndexedDB，localStorage 存轻量元数据与待确认提交；失败不更新 savedAt。 */
async function persist(): Promise<DraftSaveResult> {
  if (!loaded.value || !canRead.value) {
    return { ok: false, error: '当前未加载在线快照或缺少读取权限' }
  }
  const c = context.value
  if (!c.userId || !c.projectId || !c.lineId) {
    return { ok: false, error: '缺少草稿上下文（会话可能已过期）' }
  }
  const token = initToken
  const key = platform.draftStorageKey(DRAFT_KIND)
  draftPersistState.value = 'saving'
  const res = await platform.saveDraftEnvelope(
    DRAFT_KIND,
    {
      projectId: c.projectId,
      lineId: c.lineId,
      baseRev: baseRev.value,
      meta: {
        version: 1,
        baseRootHash: baseRootHash.value,
        needsRefresh: needsRefresh.value || undefined,
      },
      heavy: {
        baseObjects: baseObjects.value,
        edits: edits.value,
      },
      pending: pending.value,
    },
    { expectedRevision: draftRevision.value },
  )
  if (token !== initToken || key !== platform.draftStorageKey(DRAFT_KIND))
    return { ok: false, error: '草稿上下文已切换' }
  if (res.ok) {
    draftStorage.value = res.storage ?? ''
    storageWarning.value = res.fallback ? {unavailable:'IndexedDB 不可用', quota:'IndexedDB 配额不足', clone:'快照无法克隆', write:'IndexedDB 写入失败'}[res.fallback] : ''
    if (res.revision !== undefined) draftRevision.value = res.revision
    savedAt.value = res.savedAt ?? ''
    draftPersistState.value = 'saved'
    draftError.value = ''
    return res
  }
  draftPersistState.value = 'failed'
  if (res.conflict) {
    draftConflict.value = res.conflict
    draftError.value = '另一标签已更新草稿，本次未覆盖'
  } else {
    draftError.value = res.error || '本地草稿写入失败'
  }
  return res
}

async function persistOrWarn(successMsg: string): Promise<boolean> {
  const res = await persist()
  if (res.ok) {
    ui.toast(successMsg)
    return true
  }
  if (res.conflict) {
    ui.toast('另一标签已更新草稿，未覆盖；请重新加载最新草稿或另存当前草稿副本')
  } else {
    ui.toast(`草稿落盘失败：${res.error || '写入失败'}（内存编辑仍保留，可下载草稿备份）`)
  }
  return false
}

async function retryPersist(): Promise<void> {
  const res = await persist()
  if (res.ok) {
    ui.toast('草稿已保存到本机浏览器')
  } else if (res.conflict) {
    ui.toast('另一标签已更新草稿，未覆盖；请先重新加载或另存副本')
  } else {
    ui.toast(`草稿落盘失败：${res.error || '写入失败'}`)
  }
}

function onDownloadDraft(): void {
  if (!loaded.value) return
  const c = context.value
  const payload = {
    exportedAt: new Date().toISOString(),
    draftKind: DRAFT_KIND,
    userId: c.userId,
    projectId: c.projectId,
    lineId: c.lineId,
    baseRev: baseRev.value,
    baseRootHash: baseRootHash.value,
    revision: draftRevision.value,
    savedAt: savedAt.value,
    needsRefresh: needsRefresh.value,
    baseObjects: baseObjects.value,
    edits: edits.value,
    pending: pending.value,
  }
  const name = `specferry-online-draft-${new Date().toISOString().replace(/[:.]/g, '-')}.json`
  project.downloadFile(name, JSON.stringify(payload, null, 2))
  ui.toast('已下载当前在线草稿 JSON（含基准快照、修改与待确认提交）')
}

async function readSavedDraft(c: { userId:string; projectId: string; lineId: string }): Promise<{
  draft: EditDraft | null
  revision: number
  orphanPending: PendingSubmit | null
  notice: string
  slots: DraftSlotInfo[]
  legacy: boolean
}> {
  const slots = platform.listDraftSlots(DRAFT_KIND)
  const res = await platform.loadDraftEnvelope(DRAFT_KIND)
  if (res.error) {
    return {
      draft: null,
      revision: 0,
      orphanPending: null,
      notice: `读取本地草稿失败：${res.error}`,
      slots,
      legacy: false,
    }
  }
  const record = res.record
  if (record) {
    if (record.projectId && (record.projectId !== c.projectId || record.lineId !== c.lineId)) {
      return { draft: null, revision: 0, orphanPending: null, notice: '', slots, legacy: false }
    }
    if (isCurrent(c.userId,c.projectId,c.lineId)) draftStorage.value = record.storage
    if (record.heavyMissing) {
      return {
        draft: null,
        revision: record.revision,
        orphanPending: parsePending(record.pending),
        notice: '浏览器草稿的大快照（IndexedDB）缺失或不可用；已改为读取服务端最新快照，待确认状态仍保留。',
        slots,
        legacy: false,
      }
    }
    const draft = buildDraftFromRecord(record)
    if (!draft) {
      return {
        draft: null,
        revision: record.revision,
        orphanPending: null,
        notice: '本地草稿格式无效或上下文不匹配，已忽略。',
        slots,
        legacy: false,
      }
    }
    return { draft, revision: record.revision, orphanPending: null, notice: '', slots, legacy: false }
  }
  // 兼容旧版本地草稿（localStorage 整份 JSON）
  const raw = platform.loadDraft(DRAFT_KIND)
  if (raw) {
    try {
      const parsed = JSON.parse(raw) as unknown
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        const o = parsed as Record<string, unknown>
        if (o.version === 1) {
          const draft = buildEditDraft({
            projectId: typeof o.projectId === 'string' ? o.projectId : '',
            lineId: typeof o.lineId === 'string' ? o.lineId : '',
            baseRev: typeof o.baseRev === 'number' ? o.baseRev : -1,
            baseRootHash: typeof o.baseRootHash === 'string' ? o.baseRootHash : '',
            baseObjects: Array.isArray(o.baseObjects) ? (o.baseObjects as SnapshotObject[]) : [],
            editsRaw: o.edits,
            pendingRaw: o.pending,
            needsRefresh: o.needsRefresh === true,
            savedAt: typeof o.savedAt === 'string' ? o.savedAt : '',
          })
          if (draft) {
            draftStorage.value = 'ls-only'
            return {
              draft,
              revision: 0,
              orphanPending: null,
              notice: '已从旧版本地草稿恢复，待迁移到 IndexedDB + 轻量元数据存储。',
              slots,
              legacy: true,
            }
          }
        }
      }
    } catch {
      /* 旧草稿损坏忽略 */
    }
  }
  return { draft: null, revision: 0, orphanPending: null, notice: '', slots, legacy: false }
}

function onStorageEvent(e: StorageEvent): void {
  if (!e.key || e.key !== platform.draftStorageKey(DRAFT_KIND) || !e.newValue) return
  try {
    const parsed = JSON.parse(e.newValue) as Record<string, unknown>
    if (parsed.format !== 'sf-draft-envelope.v2') return
    const revision = typeof parsed.revision === 'number' ? parsed.revision : 0
    if (revision !== draftRevision.value) {
      draftConflict.value = {
        revision,
        savedAt: typeof parsed.savedAt === 'string' ? parsed.savedAt : '',
        writerId: typeof parsed.writerId === 'string' ? parsed.writerId : '',
      }
    }
  } catch {
    /* 忽略非草稿 storage 事件 */
  }
}

async function doReloadLatestDraft(): Promise<void> {
  const c = context.value
  if (!c.projectId || !c.lineId) return
  const loadedRes = await platform.loadDraftEnvelope(DRAFT_KIND)
  if (!isCurrent(c.userId,c.projectId,c.lineId)) return
  const record = loadedRes.record
  if (!record) {
    ui.toast('未能读取最新草稿')
    return
  }
  if (record.heavyMissing) {
    ui.toast('最新草稿的大快照缺失，无法重新加载')
    return
  }
  const draft = buildDraftFromRecord(record)
  if (!draft) {
    ui.toast('最新草稿格式无效或上下文不匹配')
    return
  }
  applyDraftState(draft)
  draftRevision.value = record.revision
  draftStorage.value = record.storage
  draftConflict.value = null
  draftSlots.value = platform.listDraftSlots(DRAFT_KIND)
  slotNotice.value = ''
  resultNotice.value = {
    kind: 'info',
    text: `已重新加载另一标签的最新草稿（revision ${record.revision}，基准 rev ${draft.baseRev}）`,
  }
  cancelForm()
  focusedAppliedFor.value = ''
  ui.toast('已重新加载最新草稿')
}

function onReloadLatestDraft(): void {
  const hasUnsaved =
    hasLocalChanges.value || !!pending.value || draftPersistState.value === 'failed'
  if (!hasUnsaved) {
    void doReloadLatestDraft()
    return
  }
  ui.openModal({
    title: '重新加载最新草稿',
    component: ConfirmDialog,
    props: {
      message:
        '重新加载另一标签的最新草稿将丢弃本标签当前内存中的修改/待确认状态（主草稿以最新版本为准）。',
      details: ['建议先点击「另存当前草稿为副本」备份本标签草稿', '重新加载不会修改服务端数据'],
      confirmText: '重新加载最新草稿',
      danger: true,
      onConfirm: () => {
        void doReloadLatestDraft()
      },
    },
  })
}

async function saveDraftCopy(): Promise<void> {
  const token = initToken
  if (!loaded.value) return
  const c = context.value
  if (!c.userId || !c.projectId || !c.lineId) {
    ui.toast('缺少草稿上下文，无法另存副本')
    return
  }
  const slot = `copy-${new Date().toISOString().replace(/[:.]/g, '-')}`
  const res = await platform.saveDraftEnvelope(
    DRAFT_KIND,
    {
      projectId: c.projectId,
      lineId: c.lineId,
      baseRev: baseRev.value,
      meta: {
        version: 1,
        baseRootHash: baseRootHash.value,
        needsRefresh: needsRefresh.value || undefined,
      },
      heavy: { baseObjects: baseObjects.value, edits: edits.value },
      pending: pending.value,
    },
    { slot, expectedRevision: 0 },
  )
  if (token !== initToken || !isCurrent(c.userId, c.projectId, c.lineId)) return
  if (!res.ok) {
    ui.toast(`另存草稿副本失败：${res.error || '写入失败'}`)
    return
  }
  draftSlots.value = platform.listDraftSlots(DRAFT_KIND)
  slotNotice.value = `已另存当前草稿为副本（${slot}，${res.storage === 'ls-only' ? '仅 localStorage' : 'IndexedDB'}）。主草稿未被覆盖；可重新加载最新草稿，或稍后载入此副本。`
  ui.toast('已另存当前草稿副本（不覆盖主草稿）')
}

async function loadDraftSlot(slot: string): Promise<void> {
  const token = initToken
  const key = platform.draftStorageKey(DRAFT_KIND, slot)
  const expected = platform.draftMeta(DRAFT_KIND)?.revision ?? 0
  const res = await platform.loadDraftEnvelope(DRAFT_KIND, { slot })
  if (token !== initToken || key !== platform.draftStorageKey(DRAFT_KIND, slot)) return
  const record = res.record
  if (!record || record.heavyMissing) {
    ui.toast('草稿副本缺失或无法读取')
    return
  }
  const draft = buildDraftFromRecord(record)
  if (!draft) {
    ui.toast('草稿副本格式无效或上下文不匹配')
    return
  }
  applyDraftState(draft)
  draftRevision.value = expected
  draftConflict.value = null
  draftPersistState.value = 'dirty'
  cancelForm()
  const saved = await persist()
  if (token !== initToken) return
  if (saved.ok) {
    slotNotice.value = `已载入草稿副本 ${slot} 并设为主草稿`
    ui.toast('已载入草稿副本并设为主草稿')
  } else {
    ui.toast(`已载入副本到内存，但落盘失败：${saved.error || '写入失败'}`)
  }
}

function deleteDraftSlot(slot: string): void {
  platform.clearDraft(DRAFT_KIND, { slot })
  draftSlots.value = platform.listDraftSlots(DRAFT_KIND)
  ui.toast('已删除草稿副本')
}

/* ---------------- 快照读取 ---------------- */
function applySnapshotBase(res: SnapshotResponse): void {
  baseRev.value = res.rev
  baseRootHash.value = res.rootHash
  baseObjects.value = res.objects
  needsRefresh.value = false
  loaded.value = true
}

async function loadInitialSnapshot(
  myToken: number,
  controller: AbortController,
  userId: string,
  pid: string,
  lid: string,
): Promise<void> {
  loading.value = true
  loadError.value = null
  try {
    const res = await platformApi.snapshot(pid, lid, undefined, controller.signal)
    if (myToken !== initToken || controller.signal.aborted || !isCurrent(userId, pid, lid)) return
    if (res.projectId !== pid || res.lineId !== lid) {
      loadError.value = localError('SNAPSHOT_CONTEXT_MISMATCH', '服务端返回的快照上下文与当前项目/协作线不一致，已忽略')
      return
    }
    applySnapshotBase(res)
    edits.value = {}
    pending.value = null
    latestSnapshot.value = null
    conflictMode.value = ''
    conflictChoices.value = {}
    await persist()
  } catch (err) {
    if (myToken !== initToken || (isApiError(err) && err.aborted)) return
    loadError.value = platformErrorInfo(err)
  } finally {
    if (myToken === initToken) loading.value = false
  }
}

/** 恢复草稿后静默核对最新快照：无本地修改/待确认时直接采用；否则仅展示差异不覆盖草稿。 */
async function checkLatestSilently(
  myToken: number,
  controller: AbortController,
  userId: string,
  pid: string,
  lid: string,
): Promise<void> {
  try {
    const res = await platformApi.snapshot(pid, lid, undefined, controller.signal)
    if (myToken !== initToken || controller.signal.aborted || !isCurrent(userId, pid, lid)) return
    if (res.projectId !== pid || res.lineId !== lid) return
    if (res.rev === baseRev.value && res.rootHash === baseRootHash.value) return
    if (!hasLocalChanges.value && !pending.value) {
      applySnapshotBase(res)
      edits.value = {}
      latestSnapshot.value = null
      conflictMode.value = ''
      conflictChoices.value = {}
      await persist()
      resultNotice.value = { kind: 'info', text: `草稿已同步到服务端最新快照 rev ${res.rev}` }
      return
    }
    latestSnapshot.value = res
    conflictMode.value = 'stale'
    conflictChoices.value = {}
  } catch (err) {
    if (myToken !== initToken || (isApiError(err) && err.aborted)) return
    error.value = platformErrorInfo(err)
  }
}

function resetUiState(): void {
  submittedObjects.value = []
  initController?.abort()
  latestController?.abort()
  submitController?.abort()
  initController = null
  latestController = null
  submitController = null
  loaded.value = false
  loading.value = false
  loadError.value = null
  error.value = null
  submitting.value = false
  baseRev.value = 0
  baseRootHash.value = ''
  baseObjects.value = []
  edits.value = {}
  pending.value = null
  needsRefresh.value = false
  resultNotice.value = null
  savedAt.value = ''
  latestSnapshot.value = null
  conflictMode.value = ''
  conflictChoices.value = {}
  conflictLoading.value = false
  mode.value = ''
  editingId.value = ''
  opForm.value = emptyOpForm()
  extForm.value = emptyExtForm()
  folderForm.value = emptyFolderForm()
  draftRevision.value = 0
  draftPersistState.value = 'idle'
  draftError.value = ''
  draftConflict.value = null
  draftSlots.value = []
  storageWarning.value = ''
  draftStorage.value = ''
  slotNotice.value = ''
  draftLoadNotice.value = ''
  focusNotice.value = ''
  focusedAppliedFor.value = ''
  submitSeq++
}

async function initForContext(): Promise<void> {
  initToken++
  latestToken++
  resetUiState()
  if (!platform.isOnline || !canRead.value) return
  const c = context.value
  if (!c.userId || !c.projectId || !c.lineId) return
  const my = initToken
  const controller = new AbortController()
  initController = controller
  const saved = await readSavedDraft(c)
  if (my !== initToken || !isCurrent(c.userId, c.projectId, c.lineId)) return
  draftRevision.value = saved.revision
  draftSlots.value = saved.slots
  if (saved.notice) draftLoadNotice.value = saved.notice
  if (saved.draft) {
    applyDraftState(saved.draft)
    if (saved.legacy) {
      const migrated = await persist()
      if (my !== initToken) return
      if (migrated.ok) {
        platform.clearLegacyDraft(DRAFT_KIND)
        draftLoadNotice.value = '旧版草稿已迁移到新版存储。'
      } else if (migrated.conflict) {
        draftConflict.value = migrated.conflict
      }
    }
    if (saved.draft.needsRefresh) {
      await loadInitialSnapshot(my, controller, c.userId, c.projectId, c.lineId)
      return
    }
    if (!saved.draft.pending || saved.draft.pending.state === 'failed') {
      await checkLatestSilently(my, controller, c.userId, c.projectId, c.lineId)
    }
    return
  }
  draftPersistState.value = 'idle'
  await loadInitialSnapshot(my, controller, c.userId, c.projectId, c.lineId)
  // 大快照缺失但待确认提交仍在：不丢失待确认状态（不自动重发），附加到新基准并提示核对
  if (
    saved.orphanPending &&
    my === initToken &&
    isCurrent(c.userId, c.projectId, c.lineId) &&
    loaded.value
  ) {
    pending.value = saved.orphanPending
    const res = await persist()
    if (!res.ok) {
      error.value = localError(
        'DRAFT_SAVE_FAILED',
        `待确认状态落盘失败：${res.error || '写入失败'}（内存仍保留，请下载草稿备份）`,
      )
    }
  }
}

/* ---------------- 刷新与冲突处理 ---------------- */
async function onRefreshLatest(): Promise<void> {
  if (conflictLoading.value || submitting.value) return
  if (!canRead.value) return
  const c = context.value
  if (!c.userId || !c.projectId || !c.lineId) return
  const my = ++latestToken
  latestController?.abort()
  const controller = new AbortController()
  latestController = controller
  conflictLoading.value = true
  try {
    const res = await platformApi.snapshot(c.projectId, c.lineId, undefined, controller.signal)
    if (my !== latestToken || controller.signal.aborted || !isCurrent(c.userId, c.projectId, c.lineId)) return
    if (res.projectId !== c.projectId || res.lineId !== c.lineId) {
      error.value = localError('SNAPSHOT_CONTEXT_MISMATCH', '服务端返回的快照上下文与当前项目/协作线不一致，已忽略')
      return
    }
    if (needsRefresh.value) {
      applySnapshotBase(res)
      edits.value = {}
      pending.value = null
      latestSnapshot.value = null
      conflictMode.value = ''
      conflictChoices.value = {}
      error.value = null
      await persist()
      resultNotice.value = { kind: 'info', text: `已刷新到最新快照 rev ${res.rev}` }
      ui.toast(`已刷新到最新快照 rev ${res.rev}`)
      void platform.refreshLines()
      return
    }
    if (res.rev === baseRev.value && res.rootHash === baseRootHash.value) {
      latestSnapshot.value = null
      conflictMode.value = ''
      conflictChoices.value = {}
      ui.toast(`快照已是最新 rev ${res.rev}，与当前基准一致`)
      return
    }
    if (!hasLocalChanges.value && !pending.value) {
      applySnapshotBase(res)
      latestSnapshot.value = null
      conflictMode.value = ''
      conflictChoices.value = {}
      error.value = null
      await persist()
      resultNotice.value = { kind: 'info', text: `已读取服务端最新快照 rev ${res.rev}` }
      ui.toast(`已刷新到最新快照 rev ${res.rev}`)
      return
    }
    latestSnapshot.value = res
    conflictMode.value = 'stale'
    conflictChoices.value = {}
    ui.toast(`服务端最新 rev ${res.rev} 与本地基准 rev ${baseRev.value} 不同：已展示差异，本地草稿已保留`)
  } catch (err) {
    if (my !== latestToken || (isApiError(err) && err.aborted)) return
    error.value = platformErrorInfo(err)
    ui.toast('读取最新快照失败')
  } finally {
    if (my === latestToken) conflictLoading.value = false
  }
}

function setConflictChoice(id: string, choice: 'local' | 'server'): void {
  conflictChoices.value = { ...conflictChoices.value, [id]: choice }
}

function onRebaseRebuild(): void {
  if (!canRebaseRebuild.value || !latestSnapshot.value) return
  const latest = latestSnapshot.value
  const overlapCount = conflictRows.value.filter((r) => r.overlap).length
  ui.openModal({
    title: '基于最新版本重建草稿',
    component: ConfirmDialog,
    props: {
      message: `将基于服务端最新 rev ${latest.rev} 重建本地草稿；服务端已修改且您选择「保留我的修改」的对象将按最新摘要提交。重建后不会自动提交，请核对后显式点击提交。`,
      details: [
        `原基准 rev ${baseRev.value} → 最新 rev ${latest.rev}`,
        `本地修改 ${localChanges.value.length} 项，其中双方共同修改 ${overlapCount} 项`,
        '本地草稿修改保留；选择「采用服务端」的对象将放弃本地修改',
      ],
      confirmText: '基于最新版本重建草稿',
      onConfirm: () => doRebase(),
    },
  })
}

function doRebase(): void {
  const latest = latestSnapshot.value
  if (!latest) return
  const latestMap = new Map<string, SnapshotObject>()
  for (const item of latest.objects) {
    const id = idOf(item)
    if (id) latestMap.set(id, item)
  }
  const newEdits: Record<string, EditRecord> = {}
  for (const change of localChanges.value) {
    const id = change.id
    const baseItem = baseMap.value.get(id) ?? null
    const latestItem = latestMap.get(id) ?? null
    const latestObj = latestItem ? asObject(latestItem.object) : null
    const latestDigest = latestItem?.digest ?? null
    const serverChanged = (baseItem?.digest ?? '') !== (latestItem?.digest ?? '')
    const bothDeleted = change.op === 'delete' && !latestItem
    const alreadyApplied =
      change.op === 'upsert' &&
      !!latestObj &&
      !!change.after &&
      deepEqual(change.after, latestObj) &&
      serverChanged
    if (bothDeleted || alreadyApplied) continue
    if (serverChanged && conflictChoices.value[id] === 'server') continue
    if (change.op === 'delete') {
      if (!latestItem || !latestObj) continue
      newEdits[id] = {
        id,
        baseDigest: latestDigest,
        baseObject: cloneJson(latestObj),
        object: cloneJson(latestObj),
        deleted: true,
      }
      continue
    }
    const localObj = change.after
    if (!localObj) continue
    if (latestItem && latestObj) {
      const merged = change.before
        ? mergeLocalOntoServer(change.before, localObj, latestObj)
        : cloneJson(localObj)
      if (deepEqual(merged, latestObj)) continue
      newEdits[id] = {
        id,
        baseDigest: latestDigest,
        baseObject: cloneJson(latestObj),
        object: merged,
        deleted: false,
      }
    } else {
      newEdits[id] = {
        id,
        baseDigest: null,
        baseObject: null,
        object: cloneJson(localObj),
        deleted: false,
      }
    }
  }
  applySnapshotBase(latest)
  edits.value = newEdits
  pending.value = null
  latestSnapshot.value = null
  conflictMode.value = ''
  conflictChoices.value = {}
  error.value = null
  mode.value = ''
  editingId.value = ''
  extForm.value = emptyExtForm()
  const count = localChanges.value.length
  resultNotice.value = {
    kind: 'info',
    text: count
      ? `已基于服务端最新 rev ${latest.rev} 重建草稿（${count} 项修改），尚未提交；请核对后显式点击提交。`
      : `已同步到服务端最新 rev ${latest.rev}，没有需要提交的本地修改。`,
  }
  void persistOrWarn(count ? '已基于最新版本重建草稿，尚未提交' : '已同步到最新版本')
  void platform.refreshLines()
}

function onAdoptLatestDiscard(): void {
  const latest = latestSnapshot.value
  if (!latest) return
  ui.openModal({
    title: '采用服务端最新版本',
    component: ConfirmDialog,
    props: {
      message: '采用服务端最新版本并丢弃本地草稿修改？此操作只影响本地草稿，不会修改服务端数据。',
      details: [
        `当前基准 rev ${baseRev.value} → 服务端最新 rev ${latest.rev}`,
        `将丢弃 ${localChanges.value.length} 项本地修改`,
        pending.value ? '待确认的提交状态将一并清除（请先确认服务端结果）' : '',
      ].filter(Boolean),
      confirmText: '采用服务端版本并丢弃草稿',
      danger: true,
      onConfirm: () => {
        applySnapshotBase(latest)
        edits.value = {}
        pending.value = null
        latestSnapshot.value = null
        conflictMode.value = ''
        conflictChoices.value = {}
        error.value = null
        mode.value = ''
        editingId.value = ''
        extForm.value = emptyExtForm()
        resultNotice.value = { kind: 'info', text: `已采用服务端最新快照 rev ${latest.rev}，本地草稿修改已丢弃。` }
        void persistOrWarn(`已采用服务端最新快照 rev ${latest.rev}`)
      },
    },
  })
}

/* ---------------- 编辑草稿 ---------------- */
function startEdit(row: RowView): void {
  if (!canWrite.value) {
    ui.toast('当前账号缺少 contract.write 权限')
    return
  }
  if (!row.editable) {
    ui.toast('首版仅支持在线编辑 HTTP 接口与目录，其他对象只读')
    return
  }
  if (row.deleted) return
  mode.value = 'edit'
  editingId.value = row.id
  if (row.kind === 'operation') {
    opForm.value = operationFormFrom(row.object)
    extForm.value = extFormFrom(row.object)
  } else {
    folderForm.value = folderFormFrom(row.object)
    extForm.value = emptyExtForm()
  }
}

function cancelForm(): void {
  mode.value = ''
  editingId.value = ''
  extForm.value = emptyExtForm()
}

function writeEditRecord(id: string, nextObj: JsonObject): void {
  const existing = edits.value[id]
  const baseItem = baseMap.value.get(id)
  const baseDigest = existing ? existing.baseDigest : (baseItem?.digest ?? null)
  const baseObject = existing
    ? existing.baseObject
    : baseItem
      ? cloneJson(asObject(baseItem.object) ?? {})
      : null
  const next = { ...edits.value }
  if (baseDigest !== null && baseObject && !existing?.deleted && deepEqual(nextObj, baseObject)) {
    delete next[id]
  } else {
    next[id] = { id, baseDigest, baseObject, object: nextObj, deleted: false }
  }
  edits.value = next
}

async function saveEdit(): Promise<void> {
  if (mode.value !== 'edit' || !editingId.value) return
  if (!canWrite.value) return
  const row = editingRow.value
  if (!row) {
    cancelForm()
    return
  }
  const id = row.id
  if (row.kind === 'operation') {
    const message = validateOperationForm(opForm.value)
    if (message) {
      ui.toast(message)
      return
    }
    const extResult = applyOperationExtGroups(row.object, opForm.value, extForm.value)
    if (!extResult.ok) {
      ui.toast(extResult.error)
      return
    }
    writeEditRecord(id, extResult.object)
  } else {
    const message = validateFolderForm(folderForm.value, (pid) => isUnder(pid, id))
    if (message) {
      ui.toast(message)
      return
    }
    writeEditRecord(id, applyFolderForm(row.object, folderForm.value))
  }
  draftPersistState.value = 'dirty'
  mode.value = ''
  editingId.value = ''
  extForm.value = emptyExtForm()
  await persistOrWarn('已保存到本地草稿（尚未提交）')
}

function openNewOp(): void {
  if (!canWrite.value) {
    ui.toast('当前账号缺少 contract.write 权限')
    return
  }
  opForm.value = emptyOpForm()
  mode.value = 'new-op'
  editingId.value = ''
}

function openNewFolder(): void {
  if (!canWrite.value) {
    ui.toast('当前账号缺少 contract.write 权限')
    return
  }
  folderForm.value = emptyFolderForm()
  mode.value = 'new-folder'
  editingId.value = ''
}

async function addNewOp(): Promise<void> {
  if (!canWrite.value) return
  const message = validateOperationForm(opForm.value)
  if (message) {
    ui.toast(message)
    return
  }
  const id = uuidV4()
  const obj = createOperationObject({
    id,
    parentId: opForm.value.parentId,
    form: opForm.value,
    allowManual: canManual.value,
  })
  edits.value = {
    ...edits.value,
    [id]: { id, baseDigest: null, baseObject: null, object: obj, deleted: false },
  }
  draftPersistState.value = 'dirty'
  mode.value = ''
  await persistOrWarn(
    `已加入本地草稿（尚未提交）：${obj['contract'] ? opForm.value.method.toUpperCase() + ' ' + opForm.value.path.trim() : id}`,
  )
}

async function addNewFolder(): Promise<void> {
  if (!canWrite.value) return
  const message = validateFolderForm(folderForm.value)
  if (message) {
    ui.toast(message)
    return
  }
  const id = uuidV4()
  const obj = createFolderObject({
    id,
    parentId: folderForm.value.parentId,
    name: folderForm.value.name,
  })
  edits.value = {
    ...edits.value,
    [id]: { id, baseDigest: null, baseObject: null, object: obj, deleted: false },
  }
  draftPersistState.value = 'dirty'
  mode.value = ''
  await persistOrWarn('已加入本地草稿（尚未提交）：目录 ' + folderForm.value.name.trim())
}

async function markDelete(row: RowView): Promise<void> {
  if (!canWrite.value) {
    ui.toast('当前账号缺少 contract.write 权限')
    return
  }
  if (!row.editable) {
    ui.toast('首版仅支持在线编辑 HTTP 接口与目录，其他对象只读')
    return
  }
  if (row.deleted) return
  if (!row.baseItem) {
    const next = { ...edits.value }
    delete next[row.id]
    edits.value = next
    draftPersistState.value = 'dirty'
    if (editingId.value === row.id) cancelForm()
    await persistOrWarn('已从草稿移除新增对象')
    return
  }
  const existing = edits.value[row.id]
  const baseObject = existing?.baseObject ?? cloneJson(asObject(row.baseItem.object) ?? {})
  edits.value = {
    ...edits.value,
    [row.id]: {
      id: row.id,
      baseDigest: existing?.baseDigest ?? row.baseItem.digest,
      baseObject,
      object: existing?.object ?? cloneJson(baseObject),
      deleted: true,
    },
  }
  draftPersistState.value = 'dirty'
  if (editingId.value === row.id) cancelForm()
  await persistOrWarn('已标记删除（仅本地草稿，提交后才生效）')
}

async function undoDelete(row: RowView): Promise<void> {
  const rec = edits.value[row.id]
  if (!rec) return
  const baseItem = baseMap.value.get(row.id)
  if (!baseItem || !rec.baseObject) {
    const next = { ...edits.value }
    delete next[row.id]
    edits.value = next
  } else if (deepEqual(rec.object, rec.baseObject) && rec.baseDigest === baseItem.digest) {
    const next = { ...edits.value }
    delete next[row.id]
    edits.value = next
  } else {
    edits.value = { ...edits.value, [row.id]: { ...rec, deleted: false } }
  }
  draftPersistState.value = 'dirty'
  await persistOrWarn('已撤销删除标记')
}

async function discardRowEdit(row: RowView): Promise<void> {
  if (!edits.value[row.id]) return
  const next = { ...edits.value }
  delete next[row.id]
  edits.value = next
  draftPersistState.value = 'dirty'
  if (editingId.value === row.id) cancelForm()
  await persistOrWarn(row.baseItem ? '已撤销该对象的本地修改' : '已从草稿移除新增对象')
}

function onClearAllDraft(): void {
  if (!hasLocalChanges.value && !pending.value) return
  ui.openModal({
    title: '放弃全部本地草稿修改',
    component: ConfirmDialog,
    props: {
      message: '放弃全部本地草稿修改？不会修改服务端数据。',
      details: [
        `将丢弃 ${localChanges.value.length} 项本地修改`,
        pending.value ? `待确认幂等键 ${pending.value.key} 将一并清除` : '',
        latestSnapshot.value ? `基准将同步到服务端最新 rev ${latestSnapshot.value.rev}` : '',
      ].filter(Boolean),
      confirmText: '放弃草稿修改',
      danger: true,
      onConfirm: () => {
        const latest = latestSnapshot.value
        if (latest) applySnapshotBase(latest)
        edits.value = {}
        pending.value = null
        latestSnapshot.value = null
        conflictMode.value = ''
        conflictChoices.value = {}
        error.value = null
        mode.value = ''
        editingId.value = ''
        extForm.value = emptyExtForm()
        resultNotice.value = { kind: 'info', text: '已放弃本地草稿修改（未改动服务端）。' }
        void persistOrWarn('已放弃本地草稿修改')
      },
    },
  })
}

/* ---------------- 显式提交 ---------------- */
function confirmNewKey(message: string): void {
  const p = pending.value
  ui.openModal({
    title: '开始新的提交操作',
    component: ConfirmDialog,
    props: {
      message,
      details: p
        ? [
            `旧幂等键：${p.key}`,
            `原状态：${p.state === 'unknown' ? '结果未知（超时/断网）' : `服务端已拒绝（${p.errorCode || '失败'}）`}`,
            '原操作结果不会被自动重复提交',
          ]
        : [],
      confirmText: '确认生成新幂等键并提交',
      cancelText: '取消',
      onConfirm: () => {
        void sendSubmit('new-key')
      },
    },
  })
}

async function onSubmitClick(): Promise<void> {
  if (submitting.value) return
  if (!canWrite.value) {
    ui.toast('当前账号缺少 contract.write 权限')
    return
  }
  if (!loaded.value) return
  if (draftPersistState.value === 'failed' || draftConflict.value) {
    ui.toast('本地草稿尚未可靠保存或被另一标签更新：请先处理草稿提示（重新加载/另存副本/重试落盘）后再提交')
    return
  }
  if (needsRefresh.value) {
    ui.toast('请先刷新最新快照确认提交结果')
    return
  }
  if (!hasLocalChanges.value) {
    ui.toast('没有待提交的修改')
    return
  }
  if (latestSnapshot.value && conflictMode.value) {
    ui.toast('检测到服务端版本变化：请先处理差异（基于最新版本重建草稿或采用服务端版本）')
    return
  }
  const p = pending.value
  const sig = bodySignature.value
  if (p && p.signature === sig) {
    if (p.state === 'failed' && p.errorCode === 'IDEM_KEY_CONFLICT') {
      confirmNewKey(
        '该幂等键已用于不同的请求内容（IDEM_KEY_CONFLICT）。草稿内容未变化；确认后将生成新的幂等键并重新提交。',
      )
      return
    }
    await sendSubmit('same-key')
    return
  }
  if (p && p.signature !== sig) {
    confirmNewKey(
      '草稿内容或基准版本已变化：之前的幂等键将不再复用，本次会生成新的幂等键并作为新操作提交。',
    )
    return
  }
  await sendSubmit('new-key')
}

async function sendSubmit(how: 'same-key' | 'new-key'): Promise<void> {
  if (submitting.value) return
  if (!canWrite.value || !loaded.value || needsRefresh.value) return
  if (!hasLocalChanges.value) return
  if (draftPersistState.value === 'failed' || draftConflict.value) {
    ui.toast('本地草稿尚未可靠保存或被另一标签更新，已中止提交（未发送写请求）')
    return
  }
  if (latestSnapshot.value && conflictMode.value) return
  const c = context.value
  if (!c.userId || !c.projectId || !c.lineId) return
  let key: string
  let body: ChangeRequest
  let signature: string
  if (how === 'same-key') {
    const p = pending.value
    if (!p || p.signature !== bodySignature.value) {
      ui.toast('草稿已变化，不能复用原幂等键')
      return
    }
    key = p.key
    body = p.body
    signature = p.signature
  } else {
    key = uuidV4()
    body = cloneJson(requestBody.value)
    signature = signatureOf(body)
  }
  const attempt: PendingSubmit = {
    key,
    signature,
    body,
    at: new Date().toISOString(),
    state: 'unknown',
  }
  pending.value = attempt
  // 待确认提交与请求签名必须先可靠落盘，落盘失败则中止发送（避免结果未知且无法恢复）
  const pendingSaved = await persist()
  if (!pendingSaved.ok) {
    pending.value = null
    error.value = localError(
      'DRAFT_SAVE_FAILED',
      pendingSaved.conflict
        ? '另一标签已更新草稿，未覆盖；已中止提交（未发送写请求）。请选择重新加载最新草稿或另存当前草稿副本。'
        : `无法保存待确认提交到本机（${pendingSaved.error || '写入失败'}），已中止提交（未发送写请求）以避免结果不可恢复`,
    )
    ui.toast(
      pendingSaved.conflict
        ? '另一标签已更新草稿，已中止提交；请先处理草稿冲突'
        : '无法保存待确认状态到本机，未发送提交请求；可重试落盘或下载草稿备份',
    )
    return
  }
  submitting.value = true
  error.value = null
  resultNotice.value = null
  const release = platform.beginPending()
  const mySeq = ++submitSeq
  const controller = new AbortController()
  submitController = controller
  try {
    const res = await platformApi.submitChanges(c.projectId, c.lineId, body, key, controller.signal)
    if (!isCurrent(c.userId, c.projectId, c.lineId)) return
    await handleSubmitSuccess(c, res, mySeq)
  } catch (err) {
    if (isApiError(err) && err.aborted) return
    if (!isCurrent(c.userId, c.projectId, c.lineId)) return
    const info = platformErrorInfo(err)
    error.value = info
    await handleSubmitError(c, info, attempt)
  } finally {
    release()
    if (submitController === controller) submitController = null
    if (submitSeq === mySeq) submitting.value = false
  }
}

async function handleSubmitSuccess(
  c: { userId: string; projectId: string; lineId: string },
  res: { rev: number; rootHash: string; replay: boolean },
  mySeq: number,
): Promise<void> {
  let latestRes: SnapshotResponse | null = null
  let refreshErr: PlatformErrorInfo | null = null
  try {
    const snap = await platformApi.snapshot(c.projectId, c.lineId)
    if (snap.projectId !== c.projectId || snap.lineId !== c.lineId) {
      refreshErr = localError('SNAPSHOT_CONTEXT_MISMATCH', '服务端返回的快照上下文与当前项目/协作线不一致')
    } else {
      latestRes = snap
    }
  } catch (err) {
    refreshErr = platformErrorInfo(err)
  }
  if (!isCurrent(c.userId, c.projectId, c.lineId) || mySeq !== submitSeq) return
  submittedObjects.value = Object.values(edits.value).filter(e=>!e.deleted).map(e=>({id:e.id,rev:res.rev}))
  if (latestRes) mapping.verifyAgainstSnapshot(latestRes)
  void source.refreshOnline()
  pending.value = null
  edits.value = {}
  needsRefresh.value = false
  latestSnapshot.value = null
  conflictMode.value = ''
  conflictChoices.value = {}
  mode.value = ''
  editingId.value = ''
  if (latestRes) {
    applySnapshotBase(latestRes)
    const saved = await persist()
    const submitText = res.replay
      ? `幂等重放命中：未重复写入，返回原提交 rev ${res.rev}`
      : `已提交 rev ${res.rev}`
    const latestText =
      latestRes.rev === res.rev
        ? `当前最新 rev ${latestRes.rev}`
        : `已重新读取最新快照 rev ${latestRes.rev}（提交版本 rev ${res.rev}，根摘要 ${shortHash(res.rootHash)}）`
    resultNotice.value = {
      kind: res.replay ? 'replay' : 'ok',
      text: `${submitText} · ${latestText}${saved.ok ? '' : `（但本地草稿落盘失败：${saved.error || '写入失败'}，可下载草稿备份）`}`,
    }
    ui.toast(
      res.replay
        ? `幂等重放命中（rev ${res.rev}），已重新读取最新快照 rev ${latestRes.rev}`
        : `已提交 rev ${res.rev}，已刷新快照 rev ${latestRes.rev}`,
    )
  } else {
    baseRev.value = res.rev
    baseRootHash.value = res.rootHash
    needsRefresh.value = true
    const saved = await persist()
    const submitText = res.replay
      ? `幂等重放命中（原提交 rev ${res.rev}）`
      : `已提交 rev ${res.rev}`
    resultNotice.value = {
      kind: res.replay ? 'replay' : 'ok',
      text: `${submitText}，但重新读取最新快照失败：${refreshErr?.code ?? 'ERROR'} ${refreshErr?.message ?? ''}。请点击「刷新最新快照」确认内容后再继续编辑。${saved.ok ? '' : `（本地草稿落盘失败：${saved.error || '写入失败'}）`}`,
    }
    ui.toast('提交已成功，但刷新快照失败：请先刷新最新快照')
  }
  void platform.refreshLines()
}

async function handleSubmitError(
  _c: { userId: string; projectId: string; lineId: string },
  info: PlatformErrorInfo,
  attempt: PendingSubmit,
): Promise<void> {
  if (isConflictCode(info.code)) {
    pending.value = null
    const saved = await persist()
    if (!saved.ok && !saved.conflict) {
      error.value = localError(
        'DRAFT_SAVE_FAILED',
        `${info.code}：${info.message}；同时本地草稿落盘失败（${saved.error || '写入失败'}），可下载草稿备份`,
      )
    }
    void enterConflict()
    return
  }
  if (info.code === 'IDEM_KEY_CONFLICT') {
    pending.value = { ...attempt, state: 'failed', errorCode: info.code, traceId: info.traceId }
    const saved = await persist()
    if (!saved.ok && !saved.conflict) {
      error.value = localError(
        'DRAFT_SAVE_FAILED',
        `${info.code}：${info.message}；同时本地草稿落盘失败（${saved.error || '写入失败'}），可下载草稿备份`,
      )
    }
    return
  }
  const ambiguous =
    info.timeout ||
    info.network ||
    info.status === 0 ||
    info.status >= 500 ||
    info.code === 'INVALID_JSON' ||
    info.code.startsWith('HTTP_')
  pending.value = {
    ...attempt,
    state: ambiguous ? 'unknown' : 'failed',
    errorCode: info.code,
    traceId: info.traceId,
  }
  const saved = await persist()
  if (!saved.ok && !saved.conflict) {
    error.value = localError(
      'DRAFT_SAVE_FAILED',
      `${info.code}：${info.message}；同时待确认状态落盘失败（${saved.error || '写入失败'}），请下载草稿备份`,
    )
  } else if (saved.conflict) {
    error.value = localError(
      'DRAFT_CONFLICT',
      `${info.code}：${info.message}；且另一标签已更新草稿，未覆盖。请先核对草稿后下载备份`,
    )
  }
  if (ambiguous) {
    ui.toast('提交结果未知：已保留待确认状态（不会自动重发），请核对最新快照或同键重试')
  } else {
    ui.toast(`${info.code}：${info.message}`)
  }
}

async function enterConflict(): Promise<void> {
  if (!canRead.value) return
  const c = context.value
  if (!c.userId || !c.projectId || !c.lineId) return
  const my = ++latestToken
  latestController?.abort()
  const controller = new AbortController()
  latestController = controller
  conflictLoading.value = true
  try {
    const res = await platformApi.snapshot(c.projectId, c.lineId, undefined, controller.signal)
    if (my !== latestToken || controller.signal.aborted || !isCurrent(c.userId, c.projectId, c.lineId)) return
    if (res.projectId !== c.projectId || res.lineId !== c.lineId) return
    if (res.rev === baseRev.value && res.rootHash === baseRootHash.value) {
      latestSnapshot.value = null
      conflictMode.value = ''
      ui.toast('提交冲突：服务端版本与基准一致，草稿已保留，请核对后重试')
      return
    }
    latestSnapshot.value = res
    conflictMode.value = 'conflict'
    conflictChoices.value = {}
    ui.toast(`提交冲突：已读取服务端最新 rev ${res.rev}，本地草稿已保留，请查看差异后处理`)
  } catch (err) {
    if (my !== latestToken || (isApiError(err) && err.aborted)) return
    error.value = platformErrorInfo(err)
    ui.toast('提交冲突后读取最新快照失败，本地草稿已保留；请点击「刷新最新快照」重试')
  } finally {
    if (my === latestToken) conflictLoading.value = false
  }
}

function onDismissPending(): void {
  const p = pending.value
  if (!p) return
  ui.openModal({
    title: '放弃待确认的提交状态',
    component: ConfirmDialog,
    props: {
      message: '确认放弃待确认的提交状态？请先核对服务端最新快照，确认上次提交未生效或已另行处理。',
      details: [`幂等键：${p.key}`, `原状态：${p.state === 'unknown' ? '结果未知' : p.errorCode || '失败'}`],
      confirmText: '放弃待确认状态',
      danger: true,
      onConfirm: () => {
        pending.value = null
        void persistOrWarn('已清除待确认状态（服务端数据未被改动）')
      },
    },
  })
}

/* ---------------- 上下文监听 ---------------- */
watch(
  () => [
    platform.isOnline,
    platform.user?.userId ?? '',
    platform.projectId,
    platform.lineId,
    platform.can('contract.read'),
    platform.can('contract.write'),
    platform.can('manual.write'),
  ] as const,
  () => {
    void initForContext()
  },
  { immediate: true },
)

onMounted(() => {
  window.addEventListener('storage', onStorageEvent)
})

onBeforeUnmount(() => {
  window.removeEventListener('storage', onStorageEvent)
  initToken++
  latestToken++
  submitSeq++
  initController?.abort()
  latestController?.abort()
  submitController?.abort()
  initController = null
  latestController = null
  submitController = null
})

// 路由只传递身份，预览从当前本机集合读取，不把请求内容写入地址栏。
const localContract = computed(() => {
  const q = route.query
  if (q.panel !== 'online' || !q.local || q.project !== platform.projectId ||
    q.line !== platform.lineId || q.account !== platform.user?.userId) return undefined
  return apis.items.find(x => x.id === q.local && HTTP_METHODS.some(m=>m===x.m))
})
const transferId = ref('')
const transferTargets = computed(() => rows.value.filter(r=>r.kind==='operation' && !r.deleted && r.editable))
const transferTarget = computed(() => transferTargets.value.find(r=>r.id===transferId.value))
const transferBefore = computed(() => transferTarget.value ? operationFormFrom(transferTarget.value.object) : emptyOpForm())
const transferAfter = computed(() => {
  const local = localContract.value
  if (!local) return emptyOpForm()
  return { ...transferBefore.value, method:local.m, path:contractPath(local.url),
    summary:canManual.value ? local.name : transferBefore.value.summary }
})
const transferIssue = computed(() => {
  if (transferId.value && !transferTarget.value) return '目标对象不存在或无法编辑，请重新选择'
  const owner = mapping.anyEntryOnline(transferId.value)
  if (owner && owner.localId !== localContract.value?.id) return '目标已绑定其他接口，请先核对映射'
  if (transferTarget.value?.modified) return '该对象已有草稿，请先处理原草稿以免覆盖'
  if (transferTargets.value.some(r=>{
    const f = operationFormFrom(r.object)
    return r.id!==transferId.value && f.method===transferAfter.value.method && f.path===transferAfter.value.path
  })) return '存在同方法、同路径的接口，请匹配已有对象'
  return validateOperationForm(transferAfter.value)
})
watch([loaded, canWrite, localContract, () => route.query.create], async () => {
  if (!loaded.value || !canWrite.value || route.query.panel !== 'online') return
  if (localContract.value) {
    transferId.value = mapping.anyEntryLocal(localContract.value.id!)?.onlineId || ''
  } else if (route.query.create === 'http') openNewOp()
  else return
  await nextTick()
  document.getElementById('contract-start')?.scrollIntoView?.({block:'center'})
}, {immediate:true})
async function stageContract() {
  const local = localContract.value
  if (!local?.id || !canWrite.value || transferIssue.value || pending.value || submitting.value || needsRefresh.value) return
  const id = transferId.value || uuidV4()
  const form = transferAfter.value
  const obj = transferTarget.value ? applyOperationForm(transferTarget.value.object, form)
    : createOperationObject({id, parentId:'', form, allowManual:canManual.value})
  writeEditRecord(id, obj)
  mapping.verifyAgainstSnapshot(baseObjects.value)
  mapping.bind(local.id, id, {kind:'operation',label:local.name,assumePending:!transferTarget.value})
  draftPersistState.value = 'dirty'
  const saved = await persistOrWarn(edits.value[id] ? '已加入团队草稿，尚未提交' : '没有字段变化，仅记录绑定')
  if (saved && localContract.value === local) {
    await router.replace({path:'/settings',query:{panel:'online'}})
    await nextTick()
    document.getElementById('team-submit')?.scrollIntoView?.({block:'center'})
  }
}
</script>

<template>
  <div class="panel" style="margin-top: 12px">
    <div class="spread" style="flex-wrap: wrap; gap: 8px">
      <h3>在线编辑（协作线变更）</h3>
      <span class="row" style="gap: 6px; flex-wrap: wrap">
        <span class="tag" :class="{ danger: draftPersistState === 'failed' || !!draftConflict }">{{ draftStateLabel }}</span>
        <button class="btn small" :disabled="!loaded" title="下载当前在线草稿 JSON（含基准快照、修改与待确认提交）" @click="onDownloadDraft">
          下载草稿
        </button>
      </span>
    </div>
    <p class="sub" style="margin-top: 6px">
      基于协作线快照编辑 HTTP 接口与目录（已扩展参数、请求体/schema、响应、认证引用与示例字段组），提交时携带 expectedRev 与
      ifDigest；其他对象只读。草稿大快照存于 IndexedDB，localStorage 仅存版本元数据与待确认提交，并按服务端 / 账号 / 项目 /
      协作线 / 基准 rev 隔离；落盘失败不会提示已保存，可随时下载草稿备份。
    </p>

    <p v-if="!platform.isOnline" class="notice">未登录平台服务端，当前为本地模式。</p>
    <p v-else-if="!canRead" class="notice">当前账号缺少 contract.read 权限，不能读取协作线快照。</p>
    <p v-else-if="!platform.projectId || !platform.lineId" class="notice">
      请先在「平台连接」选择项目与协作线。
    </p>

    <template v-else>
      <div v-if="submittedObjects.length" class="notice">已提交，点击查看当前对象
        <button v-for="o in submittedObjects" :key="o.id" class="link" @click="source.openOnlineDiff('',o.id)">r{{ o.rev }} · {{ o.id }}</button>
      </div>
      <section v-if="loaded && localContract && canWrite" id="contract-start" class="editCard">
        <h3>将本机 HTTP 接口加入团队草稿</h3>
        <p>{{ platform.currentProject?.displayName }} / {{ platform.currentLine?.name }} · 基准 r{{ baseRev }} · 绑定只记录对象身份</p>
        <select v-model="transferId" class="field" aria-label="选择要匹配的契约">
          <option value="">新建 HTTP 契约</option>
          <option v-for="r in transferTargets" :key="r.id" :value="r.id">{{ operationFormFrom(r.object).method }} {{ operationFormFrom(r.object).path }} · {{ r.id }}</option>
        </select>
        <p>方法与路径　{{ transferTarget ? transferBefore.method+' '+transferBefore.path : '新建' }} → {{ transferAfter.method }} {{ transferAfter.path }}</p>
        <p v-if="canManual">摘要　{{ transferBefore.summary || '空' }} → {{ transferAfter.summary }}</p>
        <p class="sub">只带入以上字段。域名、环境变量值、认证、参数、请求体、示例和脚本不会上传。新建默认使用 200 响应，可在草稿中继续编辑。</p>
        <p v-if="transferIssue" class="notice">{{ transferIssue }}</p>
        <button class="btn primary" :disabled="!!transferIssue || !!pending || submitting || needsRefresh" @click="stageContract">确认绑定并加入草稿（未提交）</button>
        <button class="btn" @click="router.back()">取消</button>
      </section>
      <div v-if="focusId" class="notice"  role="status">
        <b>定位对象</b> <code class="mono">{{ focusId }}</code>
        <template v-if="focusRow">
          · 类型 {{ focusRow.kind }} · 基准 rev {{ baseRev }}
          <template v-if="focusRow.digest"> · 服务端摘要 <code :title="focusRow.digest">{{ shortHash(focusRow.digest) }}</code></template>
          <template v-if="focusRow.modified"> · 草稿已修改</template>
        </template>
        <span v-if="focusNotice"> · {{ focusNotice }}</span>
        <div v-if="focusLocalChange" class="mute" style="white-space: normal; margin-top: 4px">
          本地草稿差异：{{ focusLocalChange.op === 'delete' ? '删除' : focusLocalChange.isNew ? '新增' : '更新' }} ·
          {{ focusLocalChange.summary }}
        </div>
      </div>
      <p v-if="draftLoadNotice" class="notice">{{ draftLoadNotice }}</p>
      <div v-if="draftConflict || draftPersistState === 'failed'" class="notice" role="alert">
        <b>{{ draftConflict ? '另一标签已更新草稿，未覆盖' : '草稿落盘失败' }}</b>
        <template v-if="draftConflict">
          ：当前内存编辑已保留但未写入主草稿（已有 revision {{ draftConflict.revision }}
          <template v-if="draftConflict.savedAt"> · {{ new Date(draftConflict.savedAt).toLocaleString('zh-CN', { hour12: false }) }}</template>）。
          请选择「重新加载最新草稿」或「另存当前草稿为副本」。
        </template>
        <template v-else>：{{ draftError || '写入失败' }}；内存编辑仍保留，但未保存到浏览器。请检查隐私模式/存储配额，或下载草稿备份。</template>
        <div class="row" style="flex-wrap: wrap; gap: 8px; margin-top: 6px">
          <template v-if="draftConflict">
            <button class="link" @click="onReloadLatestDraft">重新加载最新草稿</button>
            <button class="link" @click="saveDraftCopy">另存当前草稿为副本</button>
          </template>
          <button v-if="!draftConflict" class="link" @click="retryPersist">重试落盘</button>
          <button class="link" @click="onDownloadDraft">下载草稿</button>
        </div>
      </div>
      <div v-if="draftSlots.length || slotNotice" class="notice">
        <template v-if="slotNotice">{{ slotNotice }}</template>
        <div v-if="draftSlots.length" class="row" style="flex-wrap: wrap; gap: 8px; margin-top: 4px">
          <span>草稿副本：</span>
          <span v-for="s in draftSlots" :key="s.slot">
            {{ new Date(s.savedAt).toLocaleString('zh-CN', { hour12: false }) }}
            <button class="link" @click="loadDraftSlot(s.slot)">载入</button>
            <button class="link" @click="deleteDraftSlot(s.slot)">删除</button>
          </span>
        </div>
      </div>
      <p v-if="!canWrite" class="notice">
        当前账号缺少 contract.write 权限：可查看在线对象，不能修改或提交。
      </p>
      <p v-else-if="!canManual" class="notice">
        当前账号缺少 manual.write 权限：可编辑请求方法、路径、目录与结构字段，人工说明（summary / description）保持只读。
      </p>

      <div
        class="row"
        style="flex-wrap: wrap; gap: 8px; align-items: center; margin-top: 10px"
      >
        <button class="btn small" :disabled="conflictLoading || submitting || loading" @click="onRefreshLatest">
          <AppIcon name="refresh-cw" :size="14" />{{ conflictLoading ? '读取中…' : '刷新最新快照' }}
        </button>
        <template v-if="canWrite">
          <button class="btn small" :disabled="mode === 'new-op'" @click="openNewOp">
            <AppIcon name="plus" :size="14" />新增 HTTP 接口
          </button>
          <button class="btn small" :disabled="mode === 'new-folder'" @click="openNewFolder">
            <AppIcon name="plus" :size="14" />新增目录
          </button>
          <button
            class="btn small"
            :disabled="(!hasLocalChanges && !pending) || submitting"
            @click="onClearAllDraft"
          >
            放弃全部草稿修改
          </button>
        </template>
        <span v-if="loaded" class="sub" style="align-self: center">
          基准快照 rev <b>{{ baseRev }}</b> · rootHash <code :title="baseRootHash">{{ shortHash(baseRootHash) }}</code>
          <template v-if="savedAt && draftPersistState === 'saved'">
            · 本地草稿已保存 {{ new Date(savedAt).toLocaleTimeString('zh-CN', { hour12: false }) }}
            <template v-if="draftStorage">（{{ draftStorage === 'idb+ls' ? 'IndexedDB + 元数据' : '本机存储' }}）</template>
          </template>
          <template v-else-if="draftPersistState === 'failed'"> · 尚未成功落盘</template>
        </span>
      </div>

      <p v-if="loaded && draftStorage === 'ls-only'" class="notice" role="status">
        {{ storageWarning || '此草稿仅保存在 localStorage' }}，浏览器本机存储空间有限。
        <button type="button" class="link" @click="onDownloadDraft">下载草稿备份</button>
      </p>
      <p v-if="needsRefresh" class="notice">
        上次提交已返回成功，但最新快照尚未读取成功：请点击「刷新最新快照」确认服务端内容后再继续编辑。
      </p>

      <!-- 提交结果：区分“已提交 rev N / 幂等重放 / 仅本地草稿” -->
      <div
        v-if="resultNotice"
        class="notice"
        :style="resultNotice.kind === 'ok' || resultNotice.kind === 'replay' ? 'border-left: 3px solid var(--green, #16a34a); padding-left: 8px' : 'padding-left: 8px'"
      >
        {{ resultNotice.text }}
      </div>

      <!-- 待确认提交状态（超时/断网/被拒） -->
      <div v-if="pending" class="notice" style="margin-top: 8px">
        <div class="spread" style="gap: 8px; flex-wrap: wrap">
          <b>
            {{ pending.state === 'unknown' ? '上次提交结果未知（待确认）' : '上次提交被服务端拒绝（草稿已保留）' }}
          </b>
          <span class="row" style="gap: 8px; flex-wrap: wrap">
            <button class="link" :disabled="conflictLoading || submitting" @click="onRefreshLatest">
              核对结果（刷新最新快照）
            </button>
            <button
              v-if="
                pendingMatches &&
                pending.errorCode !== 'IDEM_KEY_CONFLICT' &&
                !(latestSnapshot && conflictMode) &&
                !submitting
              "
              class="link"
              :disabled="submitting || draftPersistState === 'failed' || !!draftConflict"
              @click="sendSubmit('same-key')"
            >
              以同键重试
            </button>
            <button class="link" :disabled="submitting" @click="onDismissPending">放弃待确认状态</button>
          </span>
        </div>
        <div class="mute" style="margin-top: 4px; white-space: normal">
          幂等键 <code>{{ pending.key }}</code>
          <template v-if="pending.errorCode"> · {{ pending.errorCode }}</template>
          <template v-if="pending.traceId"> · traceId {{ pending.traceId }}</template>
          <template v-if="!pendingMatches && hasLocalChanges">
            · 草稿内容已变化：原幂等键仅适用于上次提交内容，新提交需要确认生成新幂等键。
          </template>
          <template v-else-if="!pendingMatches && !hasLocalChanges">
            · 草稿快照缺失或已变化：仅保留待确认状态记录，请先核对服务端最新快照或放弃，不会自动重发。
          </template>
          <div>不会自动重发：请先核对结果、以同键重试或放弃。</div>
        </div>
      </div>

      <PlatformErrorBox :info="loadError" />
      <PlatformErrorBox :info="error" />

      <p v-if="loading && !loaded" class="sub" style="margin-top: 8px">正在读取协作线快照…</p>

      <div v-if="!loaded && !loading" class="row" style="gap: 8px; margin-top: 8px">
        <button class="btn primary small" :disabled="conflictLoading" @click="onRefreshLatest">
          <AppIcon name="refresh-cw" :size="14" />重试读取快照
        </button>
      </div>

      <template v-if="loaded">
        <!-- 冲突 / 服务端版本变化差异 -->
        <div
          v-if="latestSnapshot && conflictMode"
          class="conflictBox"
          style="margin-top: 12px"
        >
          <div class="spread" style="flex-wrap: wrap; gap: 8px">
            <h4 style="margin: 0">
              {{ conflictMode === 'conflict' ? '提交冲突：服务端版本已变化' : '服务端版本已变化' }}
            </h4>
            <span class="tag">基准 rev {{ baseRev }} → 最新 rev {{ latestSnapshot.rev }}</span>
          </div>
          <p class="sub" style="margin-top: 6px">
            本地草稿与基准快照均已保留，不会自动覆盖。请查看每项差异并选择处理方式；重建草稿后仍需显式点击提交。
          </p>
          <STable :heads="['对象', '本地草稿修改', '服务端修改', '处理']">
            <tr v-for="r in conflictRows" :key="r.id">
              <td>
                <span class="tag">{{ r.kind }}</span> {{ r.title }}
                <div class="mute mono">{{ r.id }}</div>
              </td>
              <td style="white-space: normal">{{ r.localText }}</td>
              <td style="white-space: normal">{{ r.serverText }}</td>
              <td>
                <template v-if="r.overlap">
                  <span class="row" style="gap: 8px; flex-wrap: wrap">
                    <button
                      class="link"
                      :style="conflictChoices[r.id] === 'local' ? 'font-weight: 700; text-decoration: underline' : ''"
                      @click="setConflictChoice(r.id, 'local')"
                    >
                      保留我的修改
                    </button>
                    <button
                      class="link"
                      :style="conflictChoices[r.id] === 'server' ? 'font-weight: 700; text-decoration: underline' : ''"
                      @click="setConflictChoice(r.id, 'server')"
                    >
                      采用服务端
                    </button>
                  </span>
                  <div class="mute">
                    {{
                      conflictChoices[r.id] === 'local'
                        ? '已选：保留我的修改'
                        : conflictChoices[r.id] === 'server'
                          ? '已选：采用服务端'
                          : '未选择'
                    }}
                  </div>
                </template>
                <template v-else-if="r.resolved">双方结果一致，无需处理</template>
                <template v-else-if="r.localOnly">仅本地修改（重建后保留）</template>
                <template v-else>仅服务端修改（自动采用服务端）</template>
              </td>
            </tr>
          </STable>
          <p v-if="unresolvedConflicts.length" class="notice" style="margin-top: 8px">
            还有 {{ unresolvedConflicts.length }} 个对象双方均已修改，请先选择「保留我的修改」或「采用服务端」。
          </p>
          <div class="row" style="gap: 8px; flex-wrap: wrap; margin-top: 10px">
            <button
              class="btn primary small"
              :disabled="!canRebaseRebuild"
              @click="onRebaseRebuild"
            >
              <AppIcon name="refresh-cw" :size="14" />基于最新版本重建草稿（不自动提交）
            </button>
            <button class="btn small" :disabled="conflictLoading || submitting" @click="onAdoptLatestDiscard">
              采用服务端最新版本并丢弃草稿
            </button>
            <button class="btn small" :disabled="conflictLoading || submitting" @click="onRefreshLatest">
              重新读取最新快照
            </button>
          </div>
          <p v-if="latestSnapshot && !hasLocalChanges" class="sub" style="margin-top: 6px">
            当前没有本地草稿修改，可直接采用服务端版本或点击「刷新最新快照」。
          </p>
        </div>

        <!-- 新增 / 编辑表单 -->
        <div v-if="canWrite && mode === 'new-op'" id="contract-start" class="editCard" style="margin-top: 12px">
          <div class="spread">
            <strong>新增 HTTP 接口（加入本地草稿，尚未提交）</strong>
            <button class="link" @click="cancelForm">取消</button>
          </div>
          <div class="formGrid">
            <label>
              方法
              <select v-model="opForm.method" class="field">
                <option v-for="m in HTTP_METHODS" :key="m" :value="m">{{ m }}</option>
              </select>
            </label>
            <label>
              路径
              <input v-model="opForm.path" class="field mono" placeholder="/orders/{id}" />
            </label>
            <label>
              所属目录
              <select v-model="opForm.parentId" class="field">
                <option value="">根目录</option>
                <option v-for="f in parentOptions()" :key="f.id" :value="f.id">{{ f.label }}</option>
              </select>
            </label>
            <label>
              摘要 summary<template v-if="!canManual">（只读：缺少 manual.write）</template>
              <input
                v-model="opForm.summary"
                class="field"
                :disabled="!canManual"
                placeholder="查询订单"
              />
            </label>
            <label class="span2">
              说明 description<template v-if="!canManual">（只读：缺少 manual.write）</template>
              <textarea
                v-model="opForm.description"
                class="field"
                rows="2"
                :disabled="!canManual"
                placeholder="可选的人工说明"
              />
            </label>
          </div>
          <div class="row" style="gap: 8px">
            <button class="btn primary small" @click="addNewOp">加入草稿</button>
            <button class="btn small" @click="cancelForm">取消</button>
          </div>
        </div>

        <div v-if="canWrite && mode === 'new-folder'" class="editCard" style="margin-top: 12px">
          <div class="spread">
            <strong>新增目录（加入本地草稿，尚未提交）</strong>
            <button class="link" @click="cancelForm">取消</button>
          </div>
          <div class="formGrid">
            <label>
              目录名称
              <input v-model="folderForm.name" class="field" placeholder="订单管理" />
            </label>
            <label>
              上级目录
              <select v-model="folderForm.parentId" class="field">
                <option value="">根目录</option>
                <option v-for="f in parentOptions()" :key="f.id" :value="f.id">{{ f.label }}</option>
              </select>
            </label>
          </div>
          <div class="row" style="gap: 8px">
            <button class="btn primary small" @click="addNewFolder">加入草稿</button>
            <button class="btn small" @click="cancelForm">取消</button>
          </div>
        </div>

        <div v-if="canWrite && mode === 'edit' && editingRow" class="editCard" style="margin-top: 12px">
          <div class="spread" style="flex-wrap: wrap; gap: 8px">
            <strong>
              编辑 {{ editingRow.kind }} · {{ editingRow.title }}
              <code class="mono">{{ editingRow.id }}</code>
            </strong>
            <button class="link" @click="cancelForm">取消</button>
          </div>
          <p class="sub" style="margin: 4px 0">
            只更新表单字段，对象中的其他字段（contract 参数/响应、provenance、extensions 等）原样保留；移动或改名不会改变对象 ID。
          </p>
          <div v-if="editingRow.kind === 'operation'" class="formGrid">
            <label>
              方法
              <select v-model="opForm.method" class="field">
                <option v-for="m in HTTP_METHODS" :key="m" :value="m">{{ m }}</option>
                <option v-if="!HTTP_METHODS.includes(opForm.method as (typeof HTTP_METHODS)[number])" :value="opForm.method">
                  {{ opForm.method }}
                </option>
              </select>
            </label>
            <label>
              路径
              <input v-model="opForm.path" class="field mono" />
            </label>
            <label>
              所属目录
              <select v-model="opForm.parentId" class="field">
                <option value="">根目录</option>
                <option v-for="f in parentOptions()" :key="f.id" :value="f.id">{{ f.label }}</option>
              </select>
            </label>
            <label>
              摘要 summary<template v-if="!canManual">（只读：缺少 manual.write）</template>
              <input v-model="opForm.summary" class="field" :disabled="!canManual" />
            </label>
            <label class="span2">
              说明 description<template v-if="!canManual">（只读：缺少 manual.write）</template>
              <textarea v-model="opForm.description" class="field" rows="2" :disabled="!canManual" />
            </label>
          </div>
          <div v-else class="formGrid">
            <label>
              目录名称
              <input v-model="folderForm.name" class="field" />
            </label>
            <label>
              上级目录
              <select v-model="folderForm.parentId" class="field">
                <option value="">根目录</option>
                <option v-for="f in parentOptions(editingRow.id)" :key="f.id" :value="f.id">
                  {{ f.label }}
                </option>
              </select>
            </label>
          </div>
          <div v-if="editingRow.kind === 'operation'" class="extGroups">
            <div class="extBlock">
              <div class="spread">
                <strong>参数（path / query / header / cookie）</strong>
                <button class="link" type="button" @click="addParamRow">+ 添加参数</button>
              </div>
              <p class="sub" style="margin: 4px 0">
                逐项修改位置、名称、必填、schema.type、示例与说明；未修改的参数行及未知字段原样保留。
              </p>
              <div v-for="(p, i) in extForm.params" :key="i" class="extRow">
                <select v-model="p.in" class="field" style="max-width: 100px">
                  <option v-for="loc in PARAM_LOCATIONS" :key="loc" :value="loc">{{ loc }}</option>
                  <option
                    v-if="!PARAM_LOCATIONS.includes(p.in as (typeof PARAM_LOCATIONS)[number])"
                    :value="p.in"
                  >
                    {{ p.in }}（未知）
                  </option>
                </select>
                <input v-model="p.name" class="field mono" placeholder="参数名" style="min-width: 120px" />
                <label class="row" style="gap: 4px; font-size: 12px">
                  <input v-model="p.required" type="checkbox" />必填
                </label>
                <input v-model="p.type" class="field mono" placeholder="type（可选）" style="max-width: 120px" />
                <input
                  v-model="p.example"
                  class="field mono"
                  placeholder="example（JSON 或字符串）"
                  style="min-width: 140px"
                />
                <input v-model="p.description" class="field" placeholder="描述" style="min-width: 140px" />
                <button class="link" type="button" @click="removeParamRow(i)">删除</button>
              </div>
              <p v-if="!extForm.params.length" class="mute">无参数行。</p>
            </div>

            <div class="extBlock">
              <div class="spread">
                <strong>请求体 / schema</strong>
                <label class="row" style="gap: 4px; font-size: 12px">
                  <input v-model="extForm.bodyEnabled" type="checkbox" />包含 requestBody
                </label>
              </div>
              <template v-if="extForm.bodyEnabled">
                <div class="row" style="flex-wrap: wrap; gap: 8px; align-items: center; margin-top: 6px">
                  <label class="row" style="gap: 4px; font-size: 12px">
                    <input v-model="extForm.bodyRequired" type="checkbox" />required
                  </label>
                  <input
                    v-model="extForm.bodyContentType"
                    class="field mono"
                    placeholder="application/json"
                    style="max-width: 240px"
                  />
                </div>
                <label style="display: block; margin-top: 6px">
                  请求体 schema（JSON 对象或布尔值）
                  <textarea
                    v-model="extForm.bodySchemaText"
                    class="field mono"
                    rows="4"
                    placeholder='{"type":"object"}'
                  />
                </label>
                <p class="sub">留空表示移除当前媒体类型的 schema；其他媒体类型与未知字段保留。</p>
              </template>
              <p v-else class="mute">未启用 requestBody（取消勾选且已改动时会移除 requestBody）。</p>
            </div>

            <div class="extBlock">
              <div class="spread">
                <strong>响应（状态码 / 描述 / schema / 示例）</strong>
                <button class="link" type="button" @click="addResponseRow">+ 添加响应</button>
              </div>
              <div
                v-for="(r, i) in extForm.responses"
                :key="i"
                class="extBlock"
                style="margin-top: 6px; padding: 6px"
              >
                <div class="row" style="flex-wrap: wrap; gap: 8px; align-items: center">
                  <input v-model="r.status" class="field mono" placeholder="200" style="max-width: 90px" />
                  <input
                    v-model="r.contentType"
                    class="field mono"
                    placeholder="application/json"
                    style="max-width: 200px"
                  />
                  <input
                    v-model="r.description"
                    class="field"
                    placeholder="描述"
                    style="min-width: 160px; flex: 1 1 180px"
                  />
                  <button class="link" type="button" @click="removeResponseRow(i)">删除</button>
                </div>
                <label style="display: block; margin-top: 4px">
                  schema（JSON，可留空）
                  <textarea v-model="r.schemaText" class="field mono" rows="2" placeholder='{"type":"object"}' />
                </label>
                <label style="display: block; margin-top: 4px">
                  example（JSON 或纯字符串，可留空）
                  <textarea v-model="r.exampleText" class="field mono" rows="2" placeholder='{"ok":true}' />
                </label>
              </div>
              <p v-if="!extForm.responses.length" class="mute">暂无响应定义。</p>
            </div>

            <div class="extBlock">
              <strong>认证配置 / 示例引用</strong>
              <label style="display: block; margin-top: 6px">
                执行认证引用 authRef（execution.authRef，仅保存引用名如 secret:xxx，不保存明文密钥）
                <input v-model="extForm.authRef" class="field mono" placeholder="如 secret:order-read（留空移除）" />
              </label>
              <p class="sub">
                参数与响应示例随对应行编辑；提交时仅深合并已改动的字段组并携带 ifDigest，未开放字段不会被整对象覆盖。
              </p>
            </div>
          </div>
          <div class="row" style="gap: 8px">
            <button class="btn primary small" @click="saveEdit">保存到本地草稿</button>
            <button class="btn small" @click="cancelForm">取消</button>
          </div>
        </div>

        <!-- 对象列表 -->
        <STable
          v-if="rows.length"
          :heads="['类型', '名称 / 路径', '对象 ID', '摘要 digest', '状态', '操作']"
          style="margin-top: 10px"
        >
          <tr
            v-for="r in rows"
            :key="r.id"
            :id="'online-row-' + r.id"
            :class="{ focusRow: r.id === focusId }"
            :style="r.deleted ? 'opacity: 0.6' : ''"
          >
            <td><span class="tag">{{ r.kind }}</span></td>
            <td>
              <div>{{ r.title }}</div>
              <div v-if="r.hint" class="mute" style="white-space: normal">{{ r.hint }}</div>
            </td>
            <td class="mono">{{ r.id }}</td>
            <td class="mono" :title="r.digest">{{ shortHash(r.digest) }}</td>
            <td>
              <span class="row" style="gap: 4px; flex-wrap: wrap">
                <span v-if="r.isNew" class="tag">新增（未提交）</span>
                <span v-else-if="r.deleted" class="tag">待删除</span>
                <span v-else-if="r.modified" class="tag">已修改</span>
                <span v-else class="tag">基准</span>
                <span v-if="!r.editable" class="tag">只读</span>
              </span>
            </td>
            <td>
              <span class="row" style="gap: 8px; flex-wrap: wrap">
                <template v-if="r.deleted">
                  <button v-if="canWrite" class="link" @click="undoDelete(r)">撤销删除</button>
                </template>
                <template v-else>
                  <button
                    v-if="canWrite && r.editable"
                    class="link"
                    @click="startEdit(r)"
                  >
                    编辑
                  </button>
                  <button v-if="r.modified && canWrite" class="link" @click="discardRowEdit(r)">
                    {{ r.isNew ? '移除新增' : '撤销修改' }}
                  </button>
                  <button v-if="canWrite && r.editable" class="link" @click="markDelete(r)">
                    {{ r.isNew ? '标记删除' : '删除' }}
                  </button>
                  <span v-if="!r.editable" class="mute">首版只读</span>
                </template>
              </span>
            </td>
          </tr>
        </STable>
        <p v-else class="notice" style="margin-top: 10px">
          该协作线快照为空（尚无对象）。{{ canWrite ? '可点击「新增 HTTP 接口」或「新增目录」起草并显式提交。' : '' }}
        </p>

        <!-- 草稿与显式提交 -->
        <div class="submitBar" style="margin-top: 12px">
          <div class="spread" style="flex-wrap: wrap; gap: 8px">
            <div>
              <strong>
                本地草稿：{{ hasLocalChanges ? `${localChanges.length} 项修改` : '无修改' }}
              </strong>
              <span class="sub">
                · 基准 rev {{ baseRev }}
                <template v-if="pending"> · 待确认幂等键 <code class="mono">{{ shortId(pending.key) }}</code></template>
              </span>
            </div>
            <button
              class="btn primary small"
              :disabled="submitDisabled"
              :title="!canWrite ? '需要 contract.write 权限' : '显式提交草稿到服务端'"
              id="team-submit" @click="onSubmitClick"
            >
              <AppIcon name="cloud" :size="14" />{{ submitLabel }}
            </button>
          </div>
          <p v-if="hasLocalChanges" class="sub" style="margin: 6px 0 0">
            待提交：
            <span v-for="(c, i) in localChanges" :key="c.id" style="margin-right: 8px">
              {{ i + 1 }}. {{ c.op === 'delete' ? '删除' : c.isNew ? '新增' : '更新' }}
              {{ shortId(c.id) }}（{{ c.summary }}）
            </span>
          </p>
          <p class="sub measured" style="margin: 6px 0 0">
            提交成功仅更新本页在线快照与协作线水位，不会写入或覆盖本地接口集合；本地模式与本地持久化保持独立。
          </p>
        </div>
      </template>
    </template>
  </div>
</template>

<style scoped>
.editCard,
.conflictBox {
  padding: 10px;
  border: 1px solid var(--line, #e5e7eb);
  border-radius: 8px;
}
.formGrid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 10px;
  margin: 8px 0 10px;
}
.formGrid label {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--mute);
}
.formGrid .span2 {
  grid-column: 1 / -1;
}
.submitBar {
  padding-top: 8px;
  border-top: 1px solid var(--line, #e5e7eb);
}
.btn.small {
  padding: 3px 8px;
  font-size: 12px;
}
.extGroups {
  display: flex;
  flex-direction: column;
  gap: 10px;
  margin: 8px 0 10px;
}
.extBlock {
  padding: 8px;
  border: 1px dashed var(--line, #e5e7eb);
  border-radius: 6px;
}
.extBlock label {
  font-size: 12px;
  color: var(--mute);
}
.extRow {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  align-items: center;
  margin-top: 6px;
}
.extRow .field {
  min-width: 80px;
}
.focusRow td {
  background: var(--accent-soft, rgba(37, 99, 235, 0.08));
}
</style>
