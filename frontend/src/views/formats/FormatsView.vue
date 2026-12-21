<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch, watchEffect } from 'vue'
import SourceScan from '@/views/models/SourceScan.vue'
import { useRoute, useRouter } from 'vue-router'
import { getApiBase, isApiError } from '@/api/http'
import { platformApi } from '@/api/platform'
import type { ImportOpenApiResponse } from '@/api/types'
import { usePlatform, type PlatformErrorInfo } from '@/stores/platform'
import PlatformErrorBox from '@/components/feedback/PlatformErrorBox.vue'
import { useApis, type ImportChoice, type ImportPlan, type ImportPreviewRow } from '@/stores/apis'
import { useProject } from '@/stores/project'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import AppIcon from '@/components/icons/AppIcon.vue'
import JsonViewer from '@/components/domain/JsonViewer.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import STable from '@/components/data/STable.vue'
import { parseJsonLoose } from '@/utils/json'
import { pickExample, examplePayload } from '@/utils/examples'
import { collectSecretValues, maskText, SECRET_MASK } from '@/vars/mask'
import {
  SHARE_SECRET_PLACEHOLDER,
  detectShareRisks,
  sanitizeApiForShare,
  sanitizeApisForShare,
  type MaskedField,
} from '@/vars/sanitize'
import { methodLabel, HTTP_DESC, SPECIAL_DESC } from '@/mocks/project'
import { groups, type ApiItem, type ResponseExample } from '@/mocks/apis'
import { exportSpecFerry, parseSpecFerry } from '@/formats/specferry'
import { prepareOnlineImport,convertYapi } from '@/formats/yapi'
import { exportOpenApi, parseOpenApi } from '@/formats/openapi'
import { planOpenApiExport } from '@/formats/openapiPlan'
import { useModels } from '@/stores/models'
import OpenApiChoices from './OpenApiChoices.vue'
import OnlineOpenApiExport from './OnlineOpenApiExport.vue'
import { exportPostman, parsePostman, looksLikePostman } from '@/formats/postman'
import { parseCurl, CURL_LOSS_NOTES } from '@/formats/curl'
import { parseHar, looksLikeHar } from '@/formats/har'
import {
  CODE_LANGS,
  buildCodeRequestFromApi,
  generateCode,
  codegenLossNotes,
  type CodeLang,
  type CodeRequest,
} from '@/formats/codegen'
import { apiMarkdown, collectionMarkdown, type MarkdownExample } from '@/formats/markdown'
import type { ConversionResult, ImportPreview } from '@/formats/types'

/**
 * 导入与导出页（真实格式转换）：
 * 导出（当前接口 / 整个集合 → SpecFerry JSON / OpenAPI 3.1 / Postman / cURL / Markdown，
 * 真实预览 + 复制 + 下载）；导入（文件或粘贴 → 解析预览 → 确认写入集合；本地导入为首个主区块）；
 */
const apis = useApis()
const project = useProject()
const session = useSession()
const ui = useUi()
const route = useRoute()
const router = useRouter()
import { useDataSource } from '@/stores/dataSource'
import { onlineActions } from '@/composables/onlineActions'
import { useApiNavigation } from '@/composables/useApiNavigation'
import { useWorkspace } from '@/stores/workspace'
const workspace = useWorkspace()
const dataSource = useDataSource()
const platform = usePlatform()

/* ---------------- 写入服务端（在线联调：D3；与本地集合转换相互独立） ---------------- */
type SrvContentType = 'application/json' | 'application/yaml'
interface OnlineImportOp {
  key: string
  bytes: Uint8Array
  contentType: SrvContentType
  signature: string
  projectId: string
  lineId: string
  fileName?: string
  size?: number
  digest?: string
  createdAt?: string
  /** 来自刷新前未确认记录，已完成同文件摘要校验 */
  restored?: boolean
}

const IMPORT_OP_KEY = 'specferry.import.op.v1'
interface PersistedImportOp {
  v: 1
  apiBase: string
  origin: string
  userId: string
  projectId: string
  lineId: string
  contentType: SrvContentType
  key: string
  createdAt: string
  fileName: string
  size: number
  digest: string
}
const IMPORT_ORIGIN = typeof location !== 'undefined' ? location.origin : ''

function readPersistedImportOp(): PersistedImportOp | null {
  try {
    const raw = localStorage.getItem(IMPORT_OP_KEY)
    if (!raw) return null
    const o = JSON.parse(raw) as Record<string, unknown>
    if (!o || typeof o !== 'object') return null
    if (
      typeof o.key !== 'string' ||
      typeof o.projectId !== 'string' ||
      typeof o.lineId !== 'string' ||
      typeof o.digest !== 'string' ||
      typeof o.size !== 'number' ||
      (o.contentType !== 'application/json' && o.contentType !== 'application/yaml')
    )
      return null
    return {
      v: 1,
      apiBase: typeof o.apiBase === 'string' ? o.apiBase : '',
      origin: typeof o.origin === 'string' ? o.origin : '',
      userId: typeof o.userId === 'string' ? o.userId : '',
      projectId: o.projectId,
      lineId: o.lineId,
      contentType: o.contentType,
      key: o.key,
      createdAt: typeof o.createdAt === 'string' ? o.createdAt : '',
      fileName: typeof o.fileName === 'string' ? o.fileName : '',
      size: o.size,
      digest: o.digest,
    }
  } catch {
    return null
  }
}

function persistImportOp(op: PersistedImportOp): void {
  try {
    localStorage.setItem(IMPORT_OP_KEY, JSON.stringify(op))
  } catch {
    /* 配额 / 无痕模式忽略 */
  }
}

function clearPersistedImportOp(): void {
  try {
    localStorage.removeItem(IMPORT_OP_KEY)
  } catch {
    /* ignore */
  }
}

/** 字节摘要：优先 SHA-256，非安全上下文回退 FNV 十六进制（仍与长度共同校验） */
async function digestBytes(bytes: Uint8Array): Promise<string> {
  try {
    if (typeof crypto !== 'undefined' && crypto.subtle && bytes.length) {
      const copy = bytes.slice()
      const buf = copy.buffer.slice(copy.byteOffset, copy.byteOffset + copy.byteLength) as ArrayBuffer
      const hash = await crypto.subtle.digest('SHA-256', buf)
      return Array.from(new Uint8Array(hash), (b) => b.toString(16).padStart(2, '0')).join('')
    }
  } catch {
    /* 回退 */
  }
  let h = 2166136261
  for (let i = 0; i < bytes.length; i++) {
    h ^= bytes[i] ?? 0
    h = Math.imul(h, 16777619)
  }
  return `fnv:${bytes.length}:${(h >>> 0).toString(16)}`
}

const srvOnline = computed(() => platform.isOnline)
const srvCanWrite = computed(() => platform.isOnline && platform.can('contract.write'))

const srvImportContentType = ref<SrvContentType>('application/json')
const srvImportBytes = ref<Uint8Array | null>(null)
const srvImportFileName = ref('')
const srvImportText = ref('')
const srvImportDigest = ref('')
const srvImportOp = ref<OnlineImportOp | null>(null)
const srvRestoredOp = ref<PersistedImportOp | null>(readPersistedImportOp())
const srvImportForceConfirm = ref(false)
const srvImporting = ref(false)
const srvImportResult = ref<ImportOpenApiResponse | null>(null)
const srvImportError = ref<PlatformErrorInfo | null>(null)
const direction = ref(route.query.anchor === 'export' ? 'export' : 'import')
const locationMode = computed(() => dataSource.mode.value === 'online' ? 'server' : 'local')
watch(() => route.query.anchor, (anchor) => {
  direction.value = anchor === 'export' ? 'export' : 'import'
})

function restoredContextMatches(r: PersistedImportOp): boolean {
  return (
    r.apiBase === getApiBase() &&
    r.origin === IMPORT_ORIGIN &&
    r.userId === (platform.user?.userId ?? '') &&
    r.projectId === platform.projectId &&
    r.lineId === platform.lineId
  )
}

const srvRestoredContextMatches = computed(() =>
  srvRestoredOp.value ? restoredContextMatches(srvRestoredOp.value) : true,
)

function restoredMismatchReason(r: PersistedImportOp): string {
  const bits: string[] = []
  if (r.apiBase !== getApiBase() || r.origin !== IMPORT_ORIGIN) bits.push('服务实例/API base 不同')
  if (r.userId !== (platform.user?.userId ?? '')) bits.push('账号不同')
  if (r.projectId !== platform.projectId) bits.push('项目不同')
  if (r.lineId !== platform.lineId) bits.push('协作线不同')
  return bits.join('、') || '上下文不一致'
}

const prepared = computed(() => prepareOnlineImport(srvImportBytes.value ?? new TextEncoder().encode(srvImportText.value)))
const srvSourceBytes = computed(() => prepared.value.bytes)
const srvHasSource = computed(() => !prepared.value.error && (srvImportBytes.value ? srvImportBytes.value.length > 0 : srvImportText.value.trim().length > 0))
const sourceType = computed<SrvContentType>(()=>prepared.value.yapi?'application/json':srvImportContentType.value)

/** 当前源签名（项目/协作线/类型/字节长度/内容摘要）：变化视为新的导入操作。 */
const srvImportSignature = computed(() => {
  const bytes = srvSourceBytes.value
  if (!bytes.length) return ''
  let h = 2166136261
  for (let i = 0; i < bytes.length; i++) {
    h ^= bytes[i] ?? 0
    h = Math.imul(h, 16777619)
  }
  return [
    platform.projectId,
    platform.lineId,
    sourceType.value,
    bytes.length,
    (h >>> 0).toString(16),
  ].join('|')
})

/** 已有幂等操作与当前输入不一致：切新键前必须由用户确认新操作。 */
const srvImportOpChanged = computed(() => {
  const op = srvImportOp.value
  if (!op) return false
  return (
    op.signature !== srvImportSignature.value ||
    op.projectId !== platform.projectId ||
    op.lineId !== platform.lineId
  )
})

const srvImportButtonText = computed(() => {
  if (srvImporting.value) return '导入中…'
  const op = srvImportOp.value
  if (op?.restored && !srvImportOpChanged.value && !srvImportForceConfirm.value)
    return '核对上次结果 / 同键重试'
  if (srvRestoredOp.value && !op) return '导入到服务端（需确认新操作）'
  if (op && !srvImportOpChanged.value && !srvImportForceConfirm.value) {
    return srvImportError.value ? '重试（同幂等键）' : '同键重放校验'
  }
  return op ? '导入到服务端（需确认新操作）' : '确认按计划导入'
})

function newIdempotencyKey(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  const b = new Uint8Array(16)
  crypto.getRandomValues(b)
  b[6] = ((b[6] ?? 0) & 0x0f) | 0x40
  b[8] = ((b[8] ?? 0) & 0x3f) | 0x80
  const hex = Array.from(b, (x) => x.toString(16).padStart(2, '0')).join('')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}

function onPickSrvLine(e: Event): void {
  platform.selectLine((e.target as HTMLSelectElement).value)
}

let fileSeq = 0
async function onSrvFile(e: Event): Promise<void> {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  const seq = ++fileSeq
  preview.value = null
  previewSeq++
  previewing.value = false
  try {
    if (file.size > 20_000_000) throw new Error('文件超过 20 MB（请拆分文档）')
    const buf = await file.arrayBuffer()
    if (seq !== fileSeq) return
    srvImportBytes.value = new Uint8Array(buf)
    const bytes = srvSourceBytes.value
    srvImportFileName.value = file.name
    srvImportError.value = null
    const lower = file.name.toLowerCase()
    if (lower.endsWith('.yaml') || lower.endsWith('.yml')) srvImportContentType.value = 'application/yaml'
    else if (lower.endsWith('.json')) srvImportContentType.value = 'application/json'
    if (prepared.value.error) return
    const digest = await digestBytes(bytes)
    if (seq !== fileSeq) return
    srvImportDigest.value = digest
    const restored = srvRestoredOp.value
    if (restored) {
      const sizeOk = restored.size === bytes.length
      const digestOk = restored.digest === digest
      const typeOk = restored.contentType === sourceType.value
      const ctxOk = restoredContextMatches(restored)
      if (sizeOk && digestOk && typeOk && ctxOk) {
        srvImportOp.value = {
          key: restored.key,
          bytes: bytes.slice(),
          contentType: restored.contentType,
          signature: srvImportSignature.value,
          projectId: restored.projectId,
          lineId: restored.lineId,
          fileName: file.name,
          size: bytes.length,
          digest,
          createdAt: restored.createdAt,
          restored: true,
        }
        srvRestoredOp.value = null
        srvImportForceConfirm.value = false
        ui.toast('文件长度与 SHA-256 摘要一致：已恢复原幂等键，可点击「核对上次结果 / 同键重试」')
      } else {
        if (srvImportOp.value?.key === restored.key) srvImportOp.value = null
        const reason = !ctxOk
          ? restoredMismatchReason(restored)
          : !sizeOk
            ? `字节长度不同（上次 ${restored.size}，本次 ${bytes.length}）`
            : !digestOk
              ? '文件内容摘要不同'
              : '内容类型不同'
        ui.toast(`所选文件与未确认操作不一致（${reason}）：不会复用原幂等键，提交时需确认另起新操作`)
      }
    } else {
      ui.toast(
        `已读取 ${file.name}（${(file.size / 1024).toFixed(1)} KB）；请先预览服务端变更`,
      )
    }
  } catch (err) {
    ui.toast('读取失败：' + (err instanceof Error ? err.message : '未知错误'))
  } finally {
    input.value = ''
  }
}

function onSrvClearFile(): void {
  fileSeq++
  srvImportBytes.value = null
  srvImportFileName.value = ''
  srvImportDigest.value = ''
}

function discardRestoredOp(): void {
  const r = srvRestoredOp.value
  if (!r) return
  ui.openModal({
    title: '放弃本地导入记录',
    component: ConfirmDialog,
    props: {
      message:
        '仅删除本机保存的未确认导入操作记录与幂等键，不会撤销服务器已提交的内容。若上次请求已写入服务端，对应版本与对象仍会保留。',
      details: [
        `幂等键：${r.key}`,
        `文件：${r.fileName || '未记录'} · ${r.size} 字节`,
        '如需确认服务端是否已写入，请另起新操作前先核对当前版本 / 导出内容。',
      ],
      confirmText: '放弃本地记录',
      danger: true,
      onConfirm: () => {
        clearPersistedImportOp()
        if (srvImportOp.value?.key === r.key) srvImportOp.value = null
        srvRestoredOp.value = null
        srvImportForceConfirm.value = false
        ui.toast('已放弃本地导入记录（不会撤销服务器已提交内容）')
      },
    },
  })
}

type Preview = Awaited<ReturnType<typeof platformApi.previewOpenApi>>
const preview = ref<Preview | null>(null)
const previewing = ref(false)
const changeGroups = { add: '新增', update: '更新', keep: '保留' } as const
const fieldChangeLabels = { removed: '将删除', incompatible: '可能不兼容', retained: '保留现值', updated: '更新' }
const blocked = computed(() => !!preview.value?.losses.some(l => l.severity.toLowerCase() === 'blocked'))
let previewSeq = 0
let reviewedInstance = ''
const reviewNotice = ref('')
watch([direction, locationMode, srvSourceBytes, srvImportContentType, () => platform.projectId,
  () => platform.lineId, () => platform.user?.userId, srvOnline, srvCanWrite], () => {
  reviewNotice.value = ''
  previewSeq++
  srvImportDigest.value = ''
  preview.value = null
  previewing.value = false
  srvImportError.value = null
  srvImportResult.value = null
}, { flush: 'sync' })

watch(() => platform.currentLine?.rev, () => {
  if (srvImporting.value || (!preview.value && !previewing.value)) return
  previewSeq++
  preview.value = null
  previewing.value = false
  reviewNotice.value = '协作线版本已变化，请重新预览'
}, {flush:'sync'})
async function previewImport() {
  const pid = platform.projectId
  const lid = platform.lineId
  if (!pid || !lid || !srvCanWrite.value || !srvHasSource.value) return
  const seq = ++previewSeq
  reviewedInstance = getApiBase()
  reviewNotice.value = ''
  previewing.value = true
  preview.value = null
  srvImportResult.value = null
  srvImportError.value = null
  try {
    const result = await platformApi.previewOpenApi(pid, lid, srvSourceBytes.value, sourceType.value)
    if (seq !== previewSeq) return
    if (!result?.planToken?.trim() || !Number.isSafeInteger(result.baseRev)
      || !Array.isArray(result.changes) || !Array.isArray(result.conflicts) || !Array.isArray(result.losses)
      || result.changes.some(c => !Object.hasOwn(changeGroups, c.action))) {
      ui.toast('服务端未返回有效的版本与计划，无法确认导入')
      return
    }
    preview.value = result
  } catch (err) {
    if (seq === previewSeq) {
      const info = platform.remindError(err)
      reviewNotice.value = info.network || info.timeout ? '暂时无法连接服务，请稍后重试。' :
        info.status===403?'需要项目编辑权限才能导入。':'预览未通过，请核对文件格式和下方说明。'
      srvImportError.value = info
    }
  } finally {
    if (seq === previewSeq) previewing.value = false
  }
}

async function runSrvImport(fresh: boolean, confirmed: Preview | null): Promise<void> {
  if (!confirmed || confirmed !== preview.value || blocked.value || confirmed.conflicts.length) return
  if (srvImporting.value) return
  if (!srvOnline.value || !srvCanWrite.value) {
    ui.toast('当前账号无 contract.write 权限，不能写入服务端')
    return
  }
  const pid = platform.projectId
  const lid = platform.lineId
  if (!pid || !lid) {
    ui.toast('请先在项目设置选择项目与协作线')
    return
  }
  const bytes = srvSourceBytes.value
  if (!bytes.length) {
    ui.toast('请先选择 OpenAPI 或 YApi 文件或粘贴 JSON / YAML')
    return
  }
  const sig = srvImportSignature.value
  const prev = srvImportOp.value
  const same =
    !!prev && prev.signature === sig && prev.projectId === pid && prev.lineId === lid &&
    prev.bytes.length===bytes.length && prev.bytes.every((value,index)=>value===bytes[index])
  const contentType = sourceType.value
  const digest = srvImportDigest.value || (await digestBytes(bytes))
  if (confirmed !== preview.value || srvImporting.value) return
  if (reviewedInstance !== getApiBase()) {
    preview.value = null
    reviewNotice.value = '服务地址已变更，请重新预览'
    return
  }
  srvImportDigest.value = digest
  const op: OnlineImportOp =
    fresh || !same || !prev
      ? {
          key: newIdempotencyKey(),
          bytes: bytes.slice(),
          contentType,
          signature: sig,
          projectId: pid,
          lineId: lid,
          fileName: srvImportFileName.value || (srvImportBytes.value ? '' : '（粘贴内容）'),
          size: bytes.length,
          digest,
          createdAt: new Date().toISOString(),
          restored: false,
        }
      : { ...prev, digest: prev.digest ?? digest, size: prev.size ?? bytes.length }
  srvImportOp.value = op
  srvImportForceConfirm.value = false
  // 上传前持久化操作元数据（不保存文件内容），刷新后可校验同一文件恢复同键
  persistImportOp({
    v: 1,
    apiBase: getApiBase(),
    origin: IMPORT_ORIGIN,
    userId: platform.user?.userId ?? '',
    projectId: op.projectId,
    lineId: op.lineId,
    contentType: op.contentType,
    key: op.key,
    createdAt: op.createdAt ?? new Date().toISOString(),
    fileName: op.fileName ?? '',
    size: op.size ?? op.bytes.length,
    digest: op.digest ?? digest,
  })
  srvImporting.value = true
  srvImportError.value = null
  const release = platform.beginPending()
  try {
    const res = await platformApi.importOpenApi(
      op.projectId,
      op.lineId,
      op.bytes,
      op.key,
      op.contentType,
      confirmed,
    )
    if (confirmed !== preview.value) return
    srvImportOp.value = null
    srvImportResult.value = res
    preview.value = null
    // 已确认成功（含重放命中）：清理持久化记录，避免刷新后误提示未确认
    clearPersistedImportOp()
    srvRestoredOp.value = null
    op.restored = false
    await platform.refreshLines()
    if (pid === platform.projectId && lid === platform.lineId) void dataSource.refreshOnline()
    ui.toast(res.losses.length?'请核对未能完整导入的内容':res.replay?'上次导入已完成':res.noop?'项目已是最新，无需重复导入':'已更新项目')
  } catch (err) {
    if (confirmed !== preview.value) return
    preview.value = null
    srvImportResult.value = null
    srvImportError.value = platform.remindError(err)
    if (isApiError(err) && err.status === 409) reviewNotice.value = '版本或计划已变化，请重新预览并再次确认。'
    if (isApiError(err) && err.code === 'EXPECTED_REV_MISMATCH') {
      srvImportOp.value = null
      if (readPersistedImportOp()?.key === op.key) clearPersistedImportOp()
      await previewImport()
      ui.toast('服务端版本已变化，请核对最新差异并重新确认导入')
    } else if (isApiError(err) && err.code === 'IDEM_KEY_CONFLICT') {
      srvImportForceConfirm.value = true
    }
  } finally {
    srvImporting.value = false
    release()
  }
}

/** 提交导入：更换文件/格式/协作线或幂等键冲突后，先确认开始新操作（新键）。 */
function onSrvImport(): void {
  const confirmed = preview.value
  if (!srvOnline.value || !srvCanWrite.value) {
    ui.toast('当前账号无 contract.write 权限，不能写入服务端')
    return
  }
  if (!platform.projectId || !platform.lineId) {
    ui.toast('请先在项目设置选择项目与协作线')
    return
  }
  if (!srvHasSource.value) {
    ui.toast('请先选择 OpenAPI 或 YApi 文件或粘贴 JSON / YAML')
    return
  }
  const restored = srvRestoredOp.value
  if (restored) {
    const ctxOk = restoredContextMatches(restored)
    const reason = ctxOk
      ? '所选文件的字节长度 / 摘要 / 类型与未确认记录不一致'
      : restoredMismatchReason(restored)
    ui.openModal({
      title: '无法复用上次导入的幂等键',
      component: ConfirmDialog,
      props: {
        message: `${reason}：不会复用原幂等键。确认后将放弃本地未确认记录并作为新操作提交（生成新幂等键）。`,
        details: [
          `上次未确认幂等键：${restored.key}`,
          `上次文件：${restored.fileName || '未记录'} · ${restored.size} 字节`,
          '放弃本地记录不会撤销服务器已提交内容；如上次可能已写入，请先核对当前 rev 与导出内容。',
        ],
        confirmText: '另起新操作并导入',
        danger: true,
        onConfirm: () => {
          clearPersistedImportOp()
          srvRestoredOp.value = null
          void runSrvImport(true, confirmed)
        },
      },
    })
    return
  }
  const prev = srvImportOp.value
  if ((prev && srvImportOpChanged.value) || srvImportForceConfirm.value) {
    ui.openModal({
      title: '开始新的导入操作',
      component: ConfirmDialog,
      props: {
        message:
          '文件、内容、类型或目标协作线已变更，将使用新的幂等键提交新一次导入。本次将按已核对的计划新增或更新对象。',
        details: [
          prev ? `旧幂等键：${prev.key}` : '旧幂等键：无（此前的同键请求发生冲突）',
          '旧操作若已写入，仍会保留在服务端；请先核对当前 rev 与导出内容。',
        ],
        confirmText: '确认新操作并导入',
        danger: true,
        onConfirm: () => {
          void runSrvImport(true, confirmed)
        },
      },
    })
    return
  }
  void runSrvImport(false, confirmed)
}

// 切换项目/协作线或登出：清掉当前上下文的结果与错误；幂等键仅在登出时清空，切换目标需确认新操作
watch(
  () => [platform.isOnline, platform.projectId, platform.lineId] as const,
  ([online]) => {
    srvImportResult.value = null
    srvImportError.value = null
    if (!online) {
      srvImportOp.value = null
      srvImportForceConfirm.value = false
    }
  },
)


/* ---------------- /import、/export 直达锚点（D03：Ctrl+I / Ctrl+E / 菜单定位到对应区） ---------------- */
onMounted(() => {
  const anchor = String(route.query.anchor ?? '')
  // 「新建」菜单 / Ctrl+I 深链：?import=<formatId> 预选导入格式
  const impQ = String(route.query.import ?? '')
  if (['specferry', 'openapi', 'postman', 'har', 'curl'].includes(impQ))
    impFormat.value = impQ as (typeof IMPORT_FORMATS)[number]['id']
  // P1·06：外部传参预定位 ?anchor=import&format=har（全局搜索等入口约定），format 参数优先级更高
  const fmtQ = String(route.query.format ?? '')
  if (['specferry', 'openapi', 'postman', 'har', 'curl'].includes(fmtQ))
    impFormat.value = fmtQ as (typeof IMPORT_FORMATS)[number]['id']
  if (anchor !== 'import' && anchor !== 'export') return
  void nextTick(() => {
    document.getElementById(anchor + 'Panel')?.scrollIntoView({ block: 'start' })
    if (anchor === 'import') {
      // 聚焦导入区第一个可操作控件（文件选择框）
      ;(document.querySelector<HTMLInputElement>('input[type="file"]') ?? null)?.focus()
    }
  })
})

/* ---------------- 导出 ---------------- */
type ExportFormatId =
  'specferry' | 'openapi-json' | 'openapi-yaml' | 'postman' | 'curl' | 'markdown'

const EXPORT_FORMATS: { id: ExportFormatId; label: string; ext: string }[] = [
  { id: 'specferry', label: 'SpecFerry JSON（无损往返）', ext: 'json' },
  { id: 'openapi-json', label: 'OpenAPI 3.1 · JSON', ext: 'json' },
  { id: 'openapi-yaml', label: 'OpenAPI 3.1 · YAML', ext: 'yaml' },
  { id: 'postman', label: 'Postman Collection v2.1', ext: 'json' },
  { id: 'curl', label: 'cURL（当前接口命令）', ext: 'sh' },
  { id: 'markdown', label: 'Markdown 文档', ext: 'md' },
]

const expScope = ref<'current' | 'collection'>('current')
const expFormat = ref<ExportFormatId>('specferry')
const expResult = ref<(ConversionResult & { filename: string }) | null>(null)
/** 导出模式：分享副本默认脱敏；完整备份仅 SpecFerry JSON 且须勾选 + 二次确认 */
const expMode = ref<'share' | 'backup'>('share')
const expBackupAck = ref(false)
function setExpMode(m: 'share' | 'backup'): void {
  if (m === 'backup' && expFormat.value !== 'specferry') {
    ui.toast('仅 SpecFerry JSON 支持完整备份；其他格式固定为分享脱敏副本')
    return
  }
  expMode.value = m
  if (m === 'share') expBackupAck.value = false
}
/** Markdown 单接口示例范围：默认示例（defaultExampleId 优先）或全部已保存示例 */
const expExampleMode = ref<'default' | 'all'>('default')
/** 生成时的配置签名：配置 / 数据变化后旧预览失效，需重新生成 */
const expSig = ref<string | null>(null)
/** 预览截断阈值：超出只展示前 N 字符，复制/下载仍为完整内容 */
const PREVIEW_LIMIT = 4000
/** 导入预览列表展示上限（大集合防 DOM 爆量；确认导入仍为全量） */
const PREVIEW_ROWS = 200

const current = computed(() => apis.item())
const localModels = useModels()
const expChoices = ref<Record<string, string>>({})
const openApiSource = computed(() => {
  if (locationMode.value !== 'local' || direction.value !== 'export' || !expFormat.value.startsWith('openapi')) return undefined
  const list = expScope.value === 'collection' ? apis.items : [current.value]
  return sanitizeApisForShare(list).apis as ApiItem[]
})
watch(openApiSource, () => { expChoices.value = {} })
const openApiPlan = computed(() => openApiSource.value && planOpenApiExport(openApiSource.value, {
  keep: Object.values(expChoices.value),
  models: localModels.models,
}))
/** 是否有可脱敏的 secret 变量 */
const exportHasSecrets = ref(false)
/** 当前预览是否已对 secret 脱敏 */
const expMasked = ref(false)
/** JSON 类导出预览（未截断且可解析时使用结构化 JsonViewer） */
const expJson = computed<{ ok: true; value: unknown } | null>(() => {
  const r = expResult.value
  if (!r?.text || r.text.length > PREVIEW_LIMIT) return null
  if (!['specferry', 'openapi-json', 'postman'].includes(expFormat.value)) return null
  const parsed = parseJsonLoose(r.text)
  return parsed.ok ? { ok: true, value: parsed.value } : null
})
/** cURL 只能表达 HTTP / SSE；WS / MCP / A2A 禁用该格式选项 */
const curlBlocked = computed(() => ['WS', 'MCP', 'A2A'].includes(current.value.m))
const canExport = computed(() => session.permitted('export'))

const baseUrl = computed(() => apis.maskRequestUrl(project.envVar('baseUrl'), apis.current))
/** 文件名 slug：集合用 collection，接口用名字的 ASCII 摘要 */
const expSlug = computed(() => {
  if (expScope.value === 'collection') return 'collection'
  const s = current.value.name
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, '-')
    .replace(/^-+|-+$/g, '')
    .slice(0, 32)
  return s || 'current'
})
const today = (): string => new Date().toISOString().slice(0, 10).replaceAll('-', '')

/** 当前导出配置 + 相关数据快照（用于判断旧预览是否失效） */
const exportSignature = computed(() =>
  JSON.stringify({
    scope: expScope.value,
    format: expFormat.value,
    choices: expChoices.value,
    models: openApiSource.value ? localModels.models : undefined,
    mode: expMode.value,
    exampleMode: expExampleMode.value,
    current: expScope.value === 'current' ? current.value : null,
    items: expScope.value === 'collection' ? apis.items : null,
    envs: expScope.value === 'collection' ? project.envs : null,
    envIndex: project.envIndex,
    globalVars: project.globalVars,
    notes:
      expScope.value === 'collection' ? project.notes : project.noteOf(current.value.id, apis.current),
  }),
)
/** 导出预览是否已过期（配置 / 数据在生成后发生变化） */
const expStale = computed(() => !!expResult.value && expSig.value !== exportSignature.value)

// cURL 是单接口命令：无论从哪一侧改，只要组合出现"集合 × cURL"就把作用域拉回当前接口
watchEffect(() => {
  if (expFormat.value === 'curl' && expScope.value === 'collection') expScope.value = 'current'
  if (expFormat.value !== 'specferry' && expMode.value === 'backup') {
    expMode.value = 'share'
    expBackupAck.value = false
  }
})

/** 收集项目内全部 secret 变量值（导出 / 代码片段默认脱敏） */
function allSecretValues(): string[] {
  const out: string[] = []
  collectSecretValues(project.envs, out)
  collectSecretValues(project.globalVars, out)
  collectSecretValues(apis.collection, out)
  return out
}

/** 集合级 Markdown 的说明回退（与 project.summary() 同族，但不依赖当前接口下标） */
const summaryOf = (x: ApiItem, i: number): string =>
  project.noteOf(x.id, i) || SPECIAL_DESC[x.m] || HTTP_DESC[i] || '查看此接口的参数定义和调用示例。'

/** 接口已保存示例 → Markdown 示例块 */
function markdownExamplesOf(x: ApiItem): MarkdownExample[] {
  return (x.examples ?? []).map((e: ResponseExample) => ({
    payload: examplePayload(e),
    meta: { name: e.name, status: e.status, statusText: e.statusText },
  }))
}

/** 分享模式预览：将被脱敏字段 + 无法自动识别、需人工确认的疑似风险项 */
const expShareAudit = computed<{ masked: MaskedField[]; risks: MaskedField[] }>(() => {
  const masked: MaskedField[] = []
  const risks: MaskedField[] = []
  if (expMode.value !== 'share') return { masked, risks }
  const list = expScope.value === 'collection' ? apis.items : [current.value]
  list.forEach((api, i) => {
    const prefix = expScope.value === 'collection' ? `#${i + 1} ${api.name} · ` : ''
    for (const f of detectShareRisks(api)) {
      const item = { ...f, path: prefix + f.path }
      if (f.literal === false) risks.push(item)
      else masked.push(item)
    }
  })
  const secretCount = allSecretValues().length
  if (secretCount > 0) {
    masked.push({
      path: 'variables',
      label: `已标记 secret 变量（${secretCount} 个值）将隐藏为掩码 / 占位符`,
      kind: 'variable',
    })
  }
  return { masked, risks }
})

/** 真实转换：按 作用域 × 格式 分发；分享模式统一从脱敏后的接口模型生成 */
function onGenerate(mode: 'share' | 'backup'): void {
  if (!project.guard('export')) return
  const rawList =
    expScope.value === 'collection'
      ? apis.exportPayload()
      : [JSON.parse(JSON.stringify(current.value))]
  const title = expScope.value === 'collection' ? 'SpecFerry 集合' : current.value.name
  const fmt = EXPORT_FORMATS.find((f) => f.id === expFormat.value)
  const backup = mode === 'backup' && expFormat.value === 'specferry'
  const { apis: safeList } = sanitizeApisForShare(rawList)
  let result: ConversionResult
  if (expFormat.value === 'specferry') {
    result = {
      text: exportSpecFerry(
        rawList,
        expScope.value === 'collection' ? project.envs : undefined,
        backup ? { mode: 'backup', includeSecrets: true } : { mode: 'share' },
      ),
      warnings: [],
      skipped: [],
    }
  } else if (expFormat.value.startsWith('openapi')) {
    result = exportOpenApi(safeList as ApiItem[], {
      format: expFormat.value === 'openapi-yaml' ? 'yaml' : 'json',
      keep: Object.values(expChoices.value),
      models: localModels.models,
      title,
      baseUrl: baseUrl.value,
    })
    if (!result.text) {
      expResult.value = null
      ui.toast(result.warnings[0] ?? '请先核对冲突与损失清单')
      return
    }
  } else if (expFormat.value === 'postman') {
    result = exportPostman(safeList as ApiItem[], { title, baseUrl: baseUrl.value })
  } else if (expFormat.value === 'curl') {
    const template = apis.curlTemplate()
    if (!template) {
      expResult.value = null
      return
    }
    const warnings = [...CURL_LOSS_NOTES, '请自行填写凭据占位符']
    if (template.file) warnings.push('未包含原始文件，请将 {{FILE}} 替换为自己的文件路径')
    result = { text: template.command, warnings, skipped: [] }
  } else {
    // Markdown：仅使用已保存的响应示例（默认示例优先或导出全部），无示例明确留空
    if (expScope.value === 'current') {
      const x = sanitizeApiForShare(current.value).api as ApiItem
      const opts: {
        summary: string
        example?: unknown
        exampleMeta?: { name?: string; status?: number; statusText?: string }
        examples?: MarkdownExample[]
      } = { summary: project.summary() }
      if (expExampleMode.value === 'all' && (x.examples?.length ?? 0) > 0) {
        opts.examples = markdownExamplesOf(x)
      } else {
        const ex = pickExample(x)
        if (ex) {
          opts.example = examplePayload(ex)
          opts.exampleMeta = { name: ex.name, status: ex.status, statusText: ex.statusText }
        }
      }
      result = { text: apiMarkdown(x, opts), warnings: [], skipped: [] }
    } else {
      result = {
        text: collectionMarkdown(safeList as ApiItem[], {
          title: title + ' · 接口文档',
          summaryOf,
          exampleOf: (x) => {
            const ex = pickExample(x)
            return ex ? examplePayload(ex) : undefined
          },
        }),
        warnings: ['集合级 Markdown 使用各接口保存的默认示例，无示例的接口留空'],
        skipped: [],
      }
    }
  }
  const secrets = allSecretValues()
  exportHasSecrets.value = secrets.length > 0
  // 分享模式（及所有非 SpecFerry 格式）一律隐藏已标记 secret 值；完整备份保留原值
  const masked = !backup && secrets.length > 0
  expMasked.value = masked
  const finalText = masked ? maskText(result.text ?? '', secrets) : result.text
  const filename = `specferry-${expSlug.value}-${today()}.${fmt?.ext ?? 'txt'}`
  expResult.value = { ...result, text: finalText, filename }
  expSig.value = exportSignature.value
  const skippedNote = result.skipped.length ? `，跳过 ${result.skipped.length} 个接口` : ''
  ui.toast(`已生成${backup ? '完整备份（含明文凭据，请仅保存本机）' : '分享副本'}：${fmt?.label ?? ''}${skippedNote}`)
}

/** 生成前确认：分享模式展示脱敏清单与风险项；完整备份需勾选 + 二次确认 */
function requestGenerate(): void {
  if (expMode.value === 'backup') {
    if (expFormat.value !== 'specferry') {
      ui.toast('仅 SpecFerry JSON 支持完整备份；其他格式固定为分享脱敏副本')
      return
    }
    if (!expBackupAck.value) {
      ui.toast('请先勾选确认：完整备份将包含明文凭据，仅保存于本机')
      return
    }
    ui.openModal({
      title: '完整备份（含明文凭据，仅本机）',
      component: ConfirmDialog,
      props: {
        message:
          '完整备份会在导出的 SpecFerry JSON 中保留接口认证、敏感请求头 / Cookie、请求体及环境变量中的明文凭据。请仅保存于本机，不要分享给他人或同步到公开位置。',
        details: [
          `分享副本默认脱敏为 ${SHARE_SECRET_PLACEHOLDER} / ${SECRET_MASK} 占位符`,
          '完整备份恢复后可直接使用原密钥（仍仅在本机）',
          `本次范围：${expScope.value === 'collection' ? '整个集合' : '当前接口'}${expScope.value === 'collection' ? ' + 环境' : ''}`,
        ],
        confirmText: '二次确认：包含明文并导出',
        danger: true,
        onConfirm: () => onGenerate('backup'),
      },
    })
    return
  }
  const audit = expShareAudit.value
  if (audit.masked.length || audit.risks.length) {
    const details: string[] = []
    for (const f of audit.masked.slice(0, 12)) details.push(`已自动脱敏：${f.path} · ${f.label}`)
    if (audit.masked.length > 12) details.push(`…另有 ${audit.masked.length - 12} 项字段将自动脱敏`)
    for (const f of audit.risks.slice(0, 8)) details.push(`需人工确认（未自动改写）：${f.path} · ${f.label}`)
    if (audit.risks.length > 8) details.push(`…另有 ${audit.risks.length - 8} 项风险提示`)
    ui.openModal({
      title: '确认分享脱敏清单',
      component: ConfirmDialog,
      props: {
        message: audit.risks.length
          ? `分享副本将自动脱敏 ${audit.masked.length} 项，另有 ${audit.risks.length} 项疑似敏感内容无法可靠识别（脚本 / 示例正文 / 自定义头等），请核对后再分享。`
          : `分享副本将自动脱敏 ${audit.masked.length} 项凭据字段（替换为 ${SHARE_SECRET_PLACEHOLDER} / ${SECRET_MASK} 占位符）。`,
        details,
        confirmText: audit.risks.length ? '已核对，生成分享副本' : '确认脱敏并生成',
        danger: audit.risks.length > 0,
        onConfirm: () => onGenerate('share'),
      },
    })
    return
  }
  onGenerate('share')
}

/** 切导出格式（"集合 × cURL"的联动由上方 watchEffect 兜底） */
function onExpFormat(e: Event): void {
  expFormat.value = (e.target as HTMLSelectElement).value as ExportFormatId
}

async function onCopyExp(): Promise<void> {
  if (!expResult.value?.text) return
  if (expStale.value) {
    ui.toast('导出配置或数据已变更，请重新生成后再复制')
    return
  }
  const ok = await project.copyText(expResult.value.text)
  if (!ok) ui.toast('复制失败，请在预览中手动选择文本')
}

function onDownloadExp(): void {
  if (!expResult.value?.text) return
  if (expStale.value) {
    ui.toast('导出配置或数据已变更，请重新生成后再下载')
    return
  }
  project.downloadFile(expResult.value.filename, expResult.value.text)
}

/* ---------------- 导入 ---------------- */
type ImportFormatId = 'yapi' | 'specferry' | 'openapi' | 'curl' | 'postman' | 'har'

const IMPORT_FORMATS: { id: ImportFormatId; label: string }[] = [
  { id: 'specferry', label: 'SpecFerry JSON（集合文件）' },
  { id: 'openapi', label: 'OpenAPI 3 JSON / YAML' },
  { id: 'yapi', label: 'YApi JSON' },
  { id: 'postman', label: 'Postman Collection v2.x' },
  { id: 'har', label: 'HAR 1.2（浏览器抓包）' },
  { id: 'curl', label: 'cURL 命令' },
]

const impFormat = ref<ImportFormatId>('specferry')
const impText = ref('')
const impPreview = ref<ImportPreview | null>(null)
/** 逐条导入计划（新增/更新/冲突/跳过 + 每条处理方式） */
const impPlan = ref<ImportPlan | null>(null)
const impMode = ref<'merge' | 'replace'>('merge')
/** 替换模式的二次确认：第一次点击只武装按钮 */
const replaceArmed = ref(false)
const canImport = computed(() => session.permitted('convert'))

const IMP_STATUS_LABEL: Record<string, string> = {
  add: '新增',
  update: '更新',
  conflict: '冲突',
  skip: '跳过',
}

/* P1·06 预览信息补全与完成交付：目标目录 / 命名规则；目录归档用 store 现有 moveItem，不改 store */
/** 目录去向：new=新建目录（默认「本次导入」）/ existing=导入现有目录 / keep=保持解析结果 */
const impFolderMode = ref<'new' | 'existing' | 'keep'>('new')
const impNewFolder = ref('本次导入')
const impFolderTarget = ref('')
/** 条目命名规则：parsed=解析名称（HAR 为「方法 + 路径」）/ path=URL 路径末段 */
const impNameRule = ref<'parsed' | 'path'>('parsed')

/** 导入完成反馈行：index 为条目最终下标（供「打开并调试」定位） */
interface ImportDoneRow {
  name: string
  method: string
  index: number
  isNew: boolean
}
const impResult = ref<{
  mode: 'replace' | 'merge'
  counts: { added: number; updated: number; copied: number; skipped: number }
  rows: ImportDoneRow[]
  skippedRows: { name: string; method: string; reason: string }[]
  folderNote: string
  envNote: string
} | null>(null)
const impSkipOpen = ref(false)

/** URL → 路径末段名称（「路径命名」规则用；与 HAR 解析一致截断 60 字符） */
function pathNameOf(url: string): string {
  const path = (url.split('?')[0] ?? '')
    .replace(/^https?:\/\/[^/]+/i, '')
    .replace(/^\{\{baseUrl\}\}/i, '')
  const segs = path.split('/').filter(Boolean)
  const last = segs[segs.length - 1] ?? ''
  return (last || path || url).slice(0, 60)
}

/** folderPaths 键（g/path）→ 展示名（分组名 / 子路径） */
function folderLabel(p: string): string {
  const [gStr, ...rest] = p.split('/')
  return (groups[Number(gStr)] ?? '分组') + (rest.length ? ' / ' + rest.join('/') : '')
}

/** 预览行展示名：路径命名规则只作用于将作为新条目写入的行（更新 / 保留本地的行不改名） */
function rowDisplayName(row: ImportPreviewRow): string {
  const asNew = impMode.value === 'replace' || row.status === 'add' || row.choice === 'copy'
  return impNameRule.value === 'path' && asNew ? pathNameOf(row.incoming.url) : row.name
}

/** 清掉旧预览与导入计划，避免跨格式 / 修改文本后的陈旧结果 */
let fileGeneration = 0
function clearImport(): void {
  fileGeneration++
  impPreview.value = null
  impPlan.value = null
  replaceArmed.value = false
  impSkipOpen.value = false
  impResult.value = null
}

watch(
  [direction, locationMode, impFormat, impText, dataSource.mode, () => platform.user?.userId,
    () => platform.projectId, () => platform.lineId, () => workspace.root,
    () => workspace.activeCollectionId, () => workspace.status],
  clearImport,
  { flush: 'sync' },
)
watch([impFolderMode, impFolderTarget, impNameRule], () => { replaceArmed.value = false })

/** 根据解析结果与当前模式重建逐条导入计划（不写入任何数据） */
function buildImportPlan(): void {
  const p = impPreview.value
  if (!p || !p.apis.length) {
    impPlan.value = null
    return
  }
  impPlan.value = apis.previewImport(JSON.parse(JSON.stringify(p.apis)), impMode.value)
}

/** 切导入格式：清掉旧预览，避免跨格式的陈旧结果 */
function onImpFormat(e: Event): void {
  impFormat.value = (e.target as HTMLSelectElement).value as ImportFormatId
  clearImport()
}

/** 切导入模式（合并 / 替换）：重建计划与确认状态 */
function setImpMode(m: 'merge' | 'replace'): void {
  if (impMode.value === m) return
  impMode.value = m
  replaceArmed.value = false
  buildImportPlan()
}

/** 可选处理方式（按行状态） */
function choiceOptions(row: ImportPreviewRow): { value: ImportChoice; label: string }[] {
  if (row.status === 'add')
    return [
      { value: 'merge', label: '写入' },
      { value: 'skip', label: '跳过' },
    ]
  if (row.status === 'update')
    return [
      { value: 'merge', label: '合并（保留本地未提供内容）' },
      { value: 'overwrite', label: '覆盖' },
      { value: 'skip', label: '跳过' },
    ]
  if (row.status === 'conflict')
    return [
      { value: 'keepLocal', label: '保留本地' },
      { value: 'copy', label: '另存副本' },
      { value: 'overwrite', label: '覆盖' },
      { value: 'skip', label: '跳过' },
    ]
  return []
}

function setRowChoice(row: ImportPreviewRow, e: Event): void {
  row.choice = (e.target as HTMLSelectElement).value as ImportChoice
}

/** 解析预览：只解析不写入，结果列表给用户过目 */
function onPreview(): void {
  clearImport()
  const text = impText.value.trim()
  if (!text) {
    ui.toast('请先选择文件或粘贴内容')
    return
  }
  let yapi
  try { yapi=convertYapi(text) } catch(err) {
    impPreview.value={apis:[],warnings:[err instanceof Error?err.message:'无法解析 YApi 文件']}
    return
  }
  if (yapi) impFormat.value = 'yapi'
  impPreview.value = yapi ? parseOpenApi(yapi.json) :
    impFormat.value==='yapi' ? {apis:[],warnings:['请选择 YApi 导出的 JSON 分组文件']} :
    impFormat.value === 'specferry'
      ? parseSpecFerry(text)
      : impFormat.value === 'openapi'
        ? parseOpenApi(text)
        : impFormat.value === 'postman'
          ? parsePostman(text)
          : impFormat.value === 'har'
            ? parseHar(text)
            : parseCurl(text)
  // 用户选了具体格式但内容明显是别的格式：给出诚实提示（仍按所选格式结果展示）
  const mismatch =
    (impFormat.value === 'postman' && !looksLikePostman(text) && !impPreview.value.apis.length) ||
    (impFormat.value === 'har' && !looksLikeHar(text) && !impPreview.value.apis.length)
  if (mismatch) impPreview.value.warnings.unshift('内容看起来不是所选格式，请检查粘贴内容或切换文件格式')
  const p = impPreview.value
  if(yapi)p.warnings.unshift(...yapi.warnings)
  buildImportPlan()
  const plan = impPlan.value
  ui.toast(
    p.apis.length && plan
      ? `解析出 ${p.apis.length} 个接口：新增 ${plan.counts.add} · 更新 ${plan.counts.update} · 冲突 ${plan.counts.conflict} · 跳过 ${plan.counts.skip}`
      : '没有可导入的接口，详见解析说明',
  )
}

/** 文件选择：读取文本进粘贴框（统一走同一条解析链路）。上限 20MB：Postman/OpenAPI 大集合常见数 MB */
async function onImpFile(e: Event): Promise<void> {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  clearImport()
  input.value = ''
  impText.value = ''
  const ticket = fileGeneration
  try {
    if (file.size > 20_000_000) throw new Error('文件超过 20 MB（如确需导入请拆分集合）')
    const text = await file.text()
    if (ticket !== fileGeneration) return
    impText.value = text
    clearImport()
    ui.toast(`已读取 ${file.name}（${(file.size / 1024 / 1024).toFixed(1)} MB），点击「解析预览」查看`)
  } catch (err) {
    if (ticket === fileGeneration) ui.toast('读取失败：' + (err instanceof Error ? err.message : '未知错误'))
  }
}

/** 取消导入：丢弃预览，不修改任何数据 */
function onCancelImport(): void {
  clearImport()
  ui.toast('已取消导入，现有集合未改动')
}

/** 确认导入：替换模式需二次点击确认；写入走 apis.applyImport(plan)，逐条按用户选择处理 */
function onConfirm(): void {
  const p = impPreview.value
  const plan = impPlan.value
  if (!p || !p.apis.length || !plan) return
  if (!project.guard('convert')) return
  if (impMode.value === 'replace' && !replaceArmed.value) {
    replaceArmed.value = true
    ui.toast('替换将清空现有集合，请再次点击确认')
    return
  }
  if (impFolderMode.value === 'existing' && !impFolderTarget.value) {
    ui.toast('请先选择现有目录，或将目标目录切换为新建 / 保持解析结果')
    return
  }
  // 命名规则（仅作用于将作为新条目写入的行；匹配已完成，此时改名不影响合并结果）
  if (impNameRule.value === 'path') {
    for (const row of plan.rows) {
      if (row.status === 'skip' || row.choice === 'skip' || row.choice === 'keepLocal') continue
      if (plan.mode === 'replace' || row.status === 'add' || row.choice === 'copy')
        row.incoming.name = pathNameOf(row.incoming.url)
    }
  }
  const len0 = apis.items.length
  const res = apis.applyImport(plan)
  let envNote = ''
  if (p.envs?.length) {
    if (impMode.value === 'replace') {
      project.restoreEnvs(p.envs)
      envNote = ` · 写入 ${p.envs.length} 个环境`
    } else {
      // 合并模式：同名环境跳过，异名追加
      const existing = new Set(project.envs.map((e) => e.name))
      const add = p.envs.filter((e) => !existing.has(e.name))
      if (add.length) {
        project.restoreEnvs([...project.snapshotEnvs().envs, ...add], project.envIndex)
        envNote = ` · 追加 ${add.length} 个环境`
      }
    }
  }
  // 写入条目定位：按 applyImport 的写入顺序模拟最终下标（merge 追加在尾部；replace 重写为 0..n）
  const doneRows: ImportDoneRow[] = []
  if (plan.mode === 'replace') {
    for (const row of plan.rows) {
      if (row.status === 'skip' || row.choice === 'skip' || row.choice === 'keepLocal') continue
      doneRows.push({
        name: row.incoming.name,
        method: row.incoming.m,
        index: doneRows.length,
        isNew: true,
      })
    }
  } else {
    let next = len0
    for (const row of plan.rows) {
      if (row.status === 'skip' || row.choice === 'skip' || row.choice === 'keepLocal') continue
      if (row.choice === 'copy') {
        doneRows.push({
          name: row.incoming.name + ' 副本',
          method: row.incoming.m,
          index: next++,
          isNew: true,
        })
      } else if (row.matchIndex < 0 || row.status === 'add') {
        doneRows.push({
          name: row.incoming.name,
          method: row.incoming.m,
          index: next++,
          isNew: true,
        })
      } else {
        // 更新已有条目：下标不变，名称已被导入内容覆盖（mergeIntoLocal / overwrite）
        doneRows.push({
          name: row.incoming.name,
          method: row.incoming.m,
          index: row.matchIndex,
          isNew: false,
        })
      }
    }
  }
  const skippedRows = plan.rows
    .filter((r) => r.status === 'skip' || r.choice === 'skip' || r.choice === 'keepLocal')
    .map((r) => ({ name: r.name, method: r.method, reason: r.reason }))
  // 目录归档：新建 / 现有目录仅移动本次新增条目（更新条目保持原位置，不挪动既有接口）
  let folderNote = '目录保持解析结果'
  if (impFolderMode.value !== 'keep') {
    if (!apis.canAct('design')) {
      folderNote = '当前角色无目录编辑权限，新增条目保留在解析默认分组'
    } else if (impFolderMode.value === 'existing') {
      const [gStr, ...rest] = impFolderTarget.value.split('/')
      const g = Number(gStr) || 0
      const folder = rest.join('/')
      for (const w of doneRows) if (w.isNew) apis.moveItem(w.index, g, folder)
      folderNote = `新增条目已移入 ${folderLabel(impFolderTarget.value)}`
    } else {
      const target = impNewFolder.value.trim() || '本次导入'
      for (const w of doneRows) if (w.isNew) apis.moveItem(w.index, 0, target)
      folderNote = `新增条目已移入 ${groups[0] ?? '默认分组'} / ${target}`
    }
  }
  ui.toast(
    `已${impMode.value === 'replace' ? '替换' : '合并'}导入：新增 ${res.added} · 更新 ${res.updated}${
      res.copied ? ` · 副本 ${res.copied}` : ''
    } · 跳过 ${res.skipped}${envNote}`,
  )
  // 本地存储配额约 5MB 字符：超限时持久化静默降级为会话内数据，如实提醒用户导出备份
  const approxChars = JSON.stringify(apis.items).length
  if (approxChars > 4_000_000)
    ui.toast('集合较大，超出浏览器本地存储容量：刷新后将丢失，请尽快导出 SpecFerry JSON 备份')
  clearImport()
  impText.value = ''
  impResult.value = {
    mode: plan.mode,
    counts: { added: res.added, updated: res.updated, copied: res.copied, skipped: res.skipped },
    rows: doneRows,
    skippedRows,
    folderNote,
    envNote,
  }
}

/** 导入完成 → 直接进入接口页调试该条目（jump 先使其成为当前项，与协议中心 open 同路径） */
function onOpenImported(idx: number): void {
  useApiNavigation().openLocal(idx)
}

/* ---------------- 代码生成（Bruno 风格 Code Generation） ---------------- */
const codeLang = ref<CodeLang>('curl')
const codeBlocked = computed(() => ['WS', 'MCP', 'A2A'].includes(current.value.m))
/** 构造代码生成请求：从同一份脱敏后的接口模型生成（占位符 / 原变量表达式保留，不解析真实密钥） */
const codeReq = computed<CodeRequest | null>(() => {
  if (codeBlocked.value) return null
  const req = buildCodeRequestFromApi(current.value, { share: true })
  if (!req) return null
  const headers = [...(req.headers ?? [])]
  if (current.value.m === 'SSE' && !headers.some(([k]) => k.toLowerCase() === 'accept'))
    headers.push(['Accept', 'text/event-stream'])
  return { ...req, headers }
})
/** 当前接口作用域内的 secret 值（代码片段默认脱敏） */
const codeSecrets = computed(() => apis.secretValuesAt(apis.current))
const codeSnippet = computed(() => {
  const req = codeReq.value
  if (!req) return ''
  return maskText(generateCode(req, codeLang.value), codeSecrets.value)
})
const codeMasked = computed(
  () =>
    codeSnippet.value.includes(SECRET_MASK) ||
    codeSnippet.value.includes(SHARE_SECRET_PLACEHOLDER) ||
    /\{\{[^{}]+\}\}/.test(codeSnippet.value),
)
/** 当前语言的丢失内容 / 校验提示 */
const codeLossNotes = computed<string[]>(() =>
  codeReq.value ? codegenLossNotes(codeReq.value, codeLang.value) : [],
)
function onCopyCode(): void {
  if (!codeSnippet.value) return
  void project.copyText(codeSnippet.value).then((ok) => {
    if (!ok) ui.toast('复制失败，请手动选择代码')
  })
}
function onDownloadCode(): void {
  if (!codeSnippet.value) return
  const ext =
    codeLang.value === 'python'
      ? 'py'
      : codeLang.value === 'go'
        ? 'go'
        : codeLang.value === 'java'
          ? 'java'
          : codeLang.value === 'php'
            ? 'php'
            : codeLang.value === 'http'
              ? 'http'
              : codeLang.value === 'curl'
                ? 'sh'
                : 'js'
  project.downloadFile(`specferry-${expSlug.value}.${ext}`, codeSnippet.value)
}

// 本地格式跟随表单选项。两种 OpenAPI 文件在提示中合并显示。
const formatNames = {
  specferry: 'SpecFerry JSON',
  openapi: 'OpenAPI 3',
  'openapi-json': 'OpenAPI 3.1',
  'openapi-yaml': 'OpenAPI 3.1',
  yapi: 'YApi JSON',
  postman: 'Postman',
  har: 'HAR',
  curl: 'cURL',
  markdown: 'Markdown',
}
const formatHelp = computed(() => {
  if (locationMode.value === 'server') {
    return direction.value === 'import'
      ? {
          formats: 'OpenAPI 3（JSON / YAML）、YApi JSON、cURL',
          note: 'YApi 导入会保留接口分组，忽略请求头的实际值。提交前可以预览变更。',
        }
      : {
          formats: 'OpenAPI 3.1（JSON / YAML）',
          note: '先检查当前分支的冲突和损失，再按已核对的版本下载。保留项目声明的 OpenAPI 3.x 版本，未声明时使用 3.0.3。',
        }
  }
  if (direction.value === 'import') {
    const notes: Record<ImportFormatId, string> = {
      specferry: '请选择 SpecFerry 导出的集合文件。导入前可预览新增和重复的接口。',
      openapi: '请求体示例根据字段定义生成。请在预览中核对认证方式。',
      yapi: '接口会放入所选目录，不导入请求头的实际值。',
      postman: '支持 Postman Collection v2.x。脚本和环境变量不会随集合导入。',
      har: '只导入普通 HTTP 请求，不保存抓包中的响应示例。',
      curl: '可直接粘贴命令。代理和证书设置不会导入。',
    }
    return {
      formats: IMPORT_FORMATS.map(f => formatNames[f.id]).join('、'),
      note: formatNames[impFormat.value] + ' · ' + notes[impFormat.value],
    }
  }
  const notes: Record<ExportFormatId, string> = {
    specferry: '分享副本会隐藏敏感值。需要保留原值时，请选择完整备份并妥善保存文件。',
    'openapi-json': '导出 OpenAPI 3.1 文件，不包含脚本、断言和 Mock 配置。',
    'openapi-yaml': '导出 OpenAPI 3.1 文件，不包含脚本、断言和 Mock 配置。',
    postman: '导出 Postman Collection v2.1 文件。密钥会替换为占位符。',
    curl: '每次只能导出当前接口的请求命令，不包含脚本和断言。',
    markdown: '生成只读文档，仅包含已保存的响应示例。',
  }
  const available = EXPORT_FORMATS.filter(f => f.id !== 'curl' || !curlBlocked.value)
  return {
    formats: [...new Set(available.map(f => formatNames[f.id]))].join('、'),
    note: formatNames[expFormat.value] + ' · ' + notes[expFormat.value],
  }
})
</script>

<template>
  <SourceScan v-if="route.query.source==='code' && locationMode==='server' && srvCanWrite" :key="dataSource.onlineContextKey.value"
    @imported="router.replace(route.query.from==='models'?'/models':'/api')" />
  <article v-else class="page">
    <div class="spread">
      <div>
        <h1>导入与导出</h1>
        <button v-if="locationMode==='server'&&srvCanWrite" class="btn" style="margin:10px 0" :disabled="srvImporting" @click="router.push('/formats?target=online&source=code')">
          <AppIcon name="code"/>源码导入 · Java / Python
        </button>
        <details :key="locationMode + direction" class="format-help">
          <summary>
            <span>支持{{ direction === 'import' ? '导入' : '导出' }} {{ formatHelp.formats }}</span>
            <span class="help-toggle">格式说明 <AppIcon name="chevron-down" :size="13" /></span>
          </summary>
          <p>{{ formatHelp.note }}</p>
        </details>
      </div>
    </div>

    <!-- 导入（本地集合转换）：首个主区块（P1·06 导入优先），支持 ?anchor=import&format=<id> 预定位 -->
    <div class="flow-choice">
      <label>操作<select v-model="direction" class="field" :disabled="srvImporting">
        <option value="import">导入</option><option value="export">导出</option>
      </select></label>
      <label>{{ direction === 'import' ? '写入位置' : '导出来源' }}
        <span class="field">{{ locationMode === 'server' ? platform.currentProject?.displayName || '在线项目' : dataSource.contextLabel.value }}</span>
      </label>
    </div>
    <div v-if="direction === 'import' && locationMode === 'local'" id="importPanel"  class="panel">
      <h3>导入到{{ workspace.status==='valid' ? workspace.root : '本地集合' }}</h3>
      <label>
        文件格式
        <select class="field" :value="impFormat" @change="onImpFormat">
          <option v-for="f in IMPORT_FORMATS" :key="f.id" :value="f.id">{{ f.label }}</option>
        </select>
      </label>
      <!-- 两栏各自 340px 起步：主区放不下自动换行堆叠，任何宽度都不会横向溢出 -->
      <div class="row" style="align-items: flex-start; flex-wrap: wrap; gap: 14px">
        <label style="flex: 1 1 340px; min-width: 0">
          从文件读取（.json / .yaml / .yml / .txt，≤ 20 MB）
          <input
            type="file"
            class="field"
            accept=".json,.yaml,.yml,.txt"
            :disabled="!canImport"
            @change="onImpFile"
          />
        </label>
        <label style="flex: 1 1 340px; min-width: 0">
          或粘贴内容
          <textarea
            v-model="impText"
            class="editor"
            rows="8"
            spellcheck="false"
            placeholder="粘贴 SpecFerry 集合 JSON、OpenAPI 3 文档、Postman Collection、HAR 或 cURL 命令…"
            :disabled="!canImport"
            @input="clearImport"
          ></textarea>
        </label>
      </div>
      <div class="actions" style="justify-content: flex-start">
        <button class="btn" :disabled="!canImport" @click="onPreview">
          <AppIcon name="search" :size="15" />解析预览
        </button>
      </div>

      <template v-if="impPreview">
        <!-- P1·06 预览信息补全：目标集合 / 目标目录 / 条目命名规则 -->
        <div class="row" style="flex-wrap: wrap; gap: 12px; margin-top: 10px">
          <label style="flex: 1 1 200px; max-width: 260px">
            目标集合
            <input class="field" :value="apis.collection.name || '未命名集合'" disabled />
          </label>
          <label style="flex: 1 1 220px; max-width: 300px">
            目标目录
            <select v-model="impFolderMode" class="field">
              <option value="new">新建目录「{{ impNewFolder || '本次导入' }}」（推荐）</option>
              <option value="existing">导入到现有目录</option>
              <option value="keep">保持解析结果（默认分组）</option>
            </select>
          </label>
          <label v-if="impFolderMode === 'new'" style="flex: 1 1 160px; max-width: 220px">
            新目录名
            <input v-model="impNewFolder" class="field" placeholder="本次导入" />
          </label>
          <label v-if="impFolderMode === 'existing'" style="flex: 1 1 220px; max-width: 320px">
            现有目录
            <select v-model="impFolderTarget" class="field">
              <option value="">请选择目录…</option>
              <option v-for="fp in apis.folderPaths" :key="fp" :value="fp">
                {{ folderLabel(fp) }}
              </option>
            </select>
          </label>
          <label style="flex: 1 1 240px; max-width: 340px">
            条目命名规则
            <select v-model="impNameRule" class="field">
              <option value="parsed">解析名称（HAR 为「方法 + 路径」）</option>
              <option value="path">URL 路径末段命名</option>
            </select>
          </label>
        </div>
        <p class="sub" style="margin: 4px 0 0">
          新增条目按所选目录归档（更新 / 保留本地的条目位置不变）；命名规则仅作用于新增条目。
        </p>
        <div v-if="impPreview.warnings.length" class="notice" style="margin-top: 8px">
          <b>解析说明</b>
          <div v-for="w in impPreview.warnings" :key="w" class="mute">{{ w }}</div>
        </div>
        <div v-if="impPreview.envsHint" class="notice ok">{{ impPreview.envsHint }}</div>

        <template v-if="impPreview.apis.length && impPlan">
          <p class="sub" style="margin: 10px 0 6px">
            共 {{ impPlan.counts.total }} 条：新增 {{ impPlan.counts.add }} · 更新
            {{ impPlan.counts.update }} · 冲突 {{ impPlan.counts.conflict }} · 跳过
            {{ impPlan.counts.skip }}
          </p>
          <!-- 大集合只列前 200 条，导入仍为全量 -->
          <STable :heads="['状态', '处理方式', '方法', '名称', '路径', '说明']">
            <tr v-for="row in impPlan.rows.slice(0, PREVIEW_ROWS)" :key="row.index">
              <td>
                <span :class="row.status === 'add' || row.status === 'update' ? 'badge' : 'tag'">
                  {{ IMP_STATUS_LABEL[row.status] }}
                </span>
              </td>
              <td>
                <select
                  v-if="choiceOptions(row).length"
                  class="field"
                  :value="row.choice"
                  @change="setRowChoice(row, $event)"
                >
                  <option v-for="o in choiceOptions(row)" :key="o.value" :value="o.value">
                    {{ o.label }}
                  </option>
                </select>
                <span v-else class="mute">—</span>
              </td>
              <td>
                <span class="method" :class="row.method">{{ methodLabel(row.method) }}</span>
              </td>
              <td class="cut" style="max-width: 200px">{{ rowDisplayName(row) }}</td>
              <td class="cut mono" style="max-width: 300px">{{ row.incoming.url }}</td>
              <td class="sub" style="white-space: normal; max-width: 280px">{{ row.reason }}</td>
            </tr>
          </STable>
          <p v-if="impPlan.rows.length > PREVIEW_ROWS" class="sub" style="margin: 8px 0 0">
            仅预览前 {{ PREVIEW_ROWS }} 个，确认导入仍为全量 {{ impPlan.rows.length }} 个接口。
          </p>
          <div class="row" style="margin-top: 14px; flex-wrap: wrap">
            <div class="segment" role="tablist" aria-label="导入模式">
              <button :class="{ active: impMode === 'merge' }" @click="setImpMode('merge')">
                合并（按目录 + 同名同方法同地址匹配）
              </button>
              <button :class="{ active: impMode === 'replace' }" @click="setImpMode('replace')">
                替换整个集合
              </button>
            </div>
            <span class="grow"></span>
            <button class="btn" :disabled="!canImport" @click="onCancelImport">取消导入</button>
            <button class="btn primary" :disabled="!canImport" @click="onConfirm">
              <AppIcon name="check" :size="15" />
              {{
                impMode === 'replace' && replaceArmed
                  ? '再次点击确认替换'
                  : `确认导入 ${impPlan.counts.total} 条`
              }}
            </button>
          </div>
        </template>
      </template>

      <!-- P1·06 导入完成交付：直接打开调试 / 核对本次清单 / 查看跳过原因 -->
      <template v-if="impResult">
        <div class="notice ok" style="margin-top: 12px">
          <b>导入完成</b>
          <div class="sub" style="white-space: normal">
            {{ impResult.mode === 'replace' ? '已替换整个集合' : '已合并导入' }}：新增
            {{ impResult.counts.added }} · 更新 {{ impResult.counts.updated
            }}{{ impResult.counts.copied ? ` · 副本 ${impResult.counts.copied}` : '' }} · 跳过
            {{ impResult.counts.skipped }}{{ impResult.envNote }}
            <template v-if="impResult.folderNote"> · {{ impResult.folderNote }}</template>
          </div>
          <div class="actions" style="justify-content: flex-start; margin-top: 8px">
            <button
              v-if="impResult.rows.length === 1"
              class="btn primary"
              @click="onOpenImported(impResult.rows[0]?.index ?? 0)"
            >
              <AppIcon name="play" :size="15" />打开并调试
            </button>
            <button
              v-else-if="impResult.rows.length > 1"
              class="btn primary"
              @click="onOpenImported(impResult.rows[0]?.index ?? 0)"
            >
              <AppIcon name="check" :size="15" />只看本次导入
            </button>
            <button
              v-if="impResult.skippedRows.length"
              class="btn"
              @click="impSkipOpen = !impSkipOpen"
            >
              {{
                impSkipOpen
                  ? '收起跳过明细'
                  : `查看跳过原因（${impResult.skippedRows.length} 条）`
              }}
            </button>
          </div>
          <div v-if="impResult.rows.length > 1" class="sub" style="margin-top: 6px">
            <b>本次导入 {{ impResult.rows.length }} 条（接口页暂不支持按导入过滤，请按此清单核对）：</b>
            <ul style="margin: 4px 0 0; padding-left: 18px; max-height: 180px; overflow: auto">
              <li v-for="(w, i) in impResult.rows" :key="i" style="margin: 2px 0">
                <span class="method" :class="w.method">{{ methodLabel(w.method) }}</span>
                {{ w.name }}<span v-if="!w.isNew" class="mute">（更新已有条目）</span>
              </li>
            </ul>
          </div>
          <div
            v-if="impSkipOpen && impResult.skippedRows.length"
            class="sub"
            style="margin-top: 6px"
          >
            <b>跳过明细：</b>
            <div
              v-for="(s, i) in impResult.skippedRows"
              :key="'s' + i"
              class="mute"
              style="white-space: normal"
            >
              <span class="tag">{{ methodLabel(s.method) }}</span>
              {{ s.name || '（未命名）' }} — {{ s.reason }}
            </div>
          </div>
        </div>
      </template>
    </div>

    <!-- 写入服务端（在线联调：与本地集合转换相互独立，不自动上传本地集合） -->
    <div v-if="locationMode === 'server'" id="serverPanel"  class="panel">
      <div class="spread">
        <h3>在线项目</h3>
        <div class="row">
          <button v-if="direction === 'import'" class="btn" :disabled="!srvCanWrite || srvImporting"
            @click="onlineActions().edit(undefined, '', 'HTTP', true)">
            <AppIcon name="terminal" :size="15" />导入 cURL
          </button>
          <button class="btn" @click="router.push('/api')">返回调试台</button>
        </div>
      </div>
      <p v-if="!srvOnline" class="notice">
        尚未登录平台服务端。
        <button type="button" class="link" @click="router.push('/login')">去登录</button>
        请重新登录后再导入或下载。
      </p>

      <template v-else>
        <p class="sub">
          项目：<b>{{
            platform.currentProject?.displayName || platform.currentProject?.slug || '未选择'
          }}</b>
        </p>
        <div class="row" style="flex-wrap: wrap; gap: 8px; align-items: flex-end">
          <label v-if="platform.lines.length>1" class="grow" style="min-width: 220px">
            项目分支
            <select
              class="field"
              :value="platform.lineId"
              :disabled="!platform.lines.length || srvImporting"
              @change="onPickSrvLine"
            >
              <option v-if="!platform.lines.length" value="">暂无协作线</option>
              <option v-for="l in platform.lines" :key="l.lineId" :value="l.lineId">
                {{ l.name }}
              </option>
            </select>
          </label>
        </div>

        <template v-if="direction === 'import'">
        <div class="row" style="align-items: flex-start; flex-wrap: wrap; gap: 14px">
          <label style="flex: 1 1 300px; min-width: 0">
            选择文件（.json / .yaml / .yml，最大 20 MB）
            <input
              type="file"
              class="field"
              accept=".json,.yaml,.yml"
              :disabled="!srvCanWrite || srvImporting"
              @change="onSrvFile"
            />
          </label>
          <label v-if="!prepared.yapi" style="flex: 0 1 180px; min-width: 0">
            文件类型
            <select
              v-model="srvImportContentType"
              class="field"
              :disabled="!srvCanWrite || srvImporting"
            >
              <option value="application/json">JSON</option>
              <option value="application/yaml">YAML</option>
            </select>
          </label>
        </div>
        <p v-if="srvImportFileName" class="sub">
          已选文件：<code>{{ srvImportFileName }}</code>（{{ srvImportBytes?.length ?? 0 }} 字节）
          <button type="button" class="link" :disabled="srvImporting" @click="onSrvClearFile">
            移除文件
          </button>
        </p>
        <label>
          或粘贴 JSON / YAML 内容（已选文件时优先使用文件）
          <textarea
            v-model="srvImportText"
            class="editor"
            rows="5"
            spellcheck="false"
            placeholder="粘贴 YApi JSON 或 OpenAPI 3 JSON / YAML…"
            :disabled="!srvCanWrite || srvImporting || !!srvImportBytes"
          ></textarea>
        </label>

        <p v-if="prepared.error" class="notice" role="alert">{{ prepared.error }}</p>
        <div v-if="prepared.yapi" class="notice" role="status">
          <strong>已识别 YApi · {{ prepared.yapi.folders }} 个目录 · {{ prepared.yapi.count }} 个接口</strong>
          <p>已在本机转换为 OpenAPI 3。预览时会发送转换后的文档，确认后才写入项目。请求头仅保留字段定义。</p>
          <details v-if="prepared.yapi.warnings.length"><summary>查看 {{prepared.yapi.warnings.length}} 条转换说明</summary>
            <p v-for="(warning,i) in prepared.yapi.warnings" :key="i">{{warning}}</p>
          </details>
        </div>
        <div v-if="srvRestoredOp" class="notice">
          <b>检测到未确认的导入操作</b>
          <div class="sub" style="white-space: normal">
            幂等键 <code>{{ srvRestoredOp.key }}</code> · 文件
            <code>{{ srvRestoredOp.fileName || '未记录' }}</code> · {{ srvRestoredOp.size }} 字节 · SHA-256
            <code>{{ srvRestoredOp.digest.slice(0, 16) }}…</code>
            <template v-if="srvRestoredOp.createdAt"> · {{ srvRestoredOp.createdAt }}</template>
          </div>
          <div class="sub" style="white-space: normal">
            目标：项目 {{ srvRestoredOp.projectId }} · 协作线 {{ srvRestoredOp.lineId }} · 账号
            {{ srvRestoredOp.userId || '未知' }}
          </div>
          <div v-if="!srvRestoredContextMatches" class="mute" style="white-space: normal">
            当前账号 / 项目 / 协作线 / 服务实例与该记录不一致：不能复用原幂等键，只可另起新操作（需确认）或放弃本地记录。
          </div>
          <div v-else class="mute" style="white-space: normal">
            请重新选择同一文件（校验字节长度与 SHA-256 摘要一致），之后才可使用「核对上次结果 / 同键重试」；摘要或类型不一致时不会复用原幂等键。
          </div>
          <button type="button" class="link" @click="discardRestoredOp">放弃本地记录</button>
        </div>
        <p v-if="srvImportOp && srvImportOpChanged" class="notice">
          文档、类型或协作线已变化：之前操作的幂等键为
          <code>{{ srvImportOp.key }}</code>，点击导入会先确认开始新的导入操作（生成新键）。
        </p>
        <p v-else-if="srvImportOp" class="sub">
          当前幂等键 <code>{{ srvImportOp.key }}</code>（{{ srvImportOp.contentType }}，{{
            srvImportOp.bytes.length
          }}
          字节{{
            srvImportOp.digest ? ` · 摘要 ${srvImportOp.digest.slice(0, 12)}…` : ''
          }}）。{{
            srvImportOp.restored
              ? '已校验为刷新前同一文件：可核对上次结果 / 同键重试（replay=true 不新增版本，结果未知时同键补提交）。'
              : srvImportError?.timeout || srvImportError?.network
                ? '上次提交结果未知：重试将复用同一幂等键与原始字节。'
                : '再次提交复用同键，可核对重放（replay=true 不新增版本）。'
          }}
        </p>
        <p v-if="srvImportForceConfirm" class="notice">
          该幂等键已发生冲突（同键不同内容）。下一次导入需确认生成新幂等键。
        </p>
        <button class="btn" :disabled="previewing || !srvCanWrite || srvImporting || !platform.lineId || !srvHasSource" @click="previewImport">
          {{ previewing ? '正在核对…' : '预览服务端变更' }}
        </button>
        <section v-if="preview" class="review-plan">
          <div class="review-target">
            <strong>{{ platform.currentProject?.displayName || platform.projectId }} / {{ platform.currentLine?.name || platform.lineId }} · 第 {{ preview.baseRev }} 版</strong>

          </div>
          <div class="flow-choice">
            <div v-for="(label, action) in changeGroups" :key="action">
              <strong>{{ label }} {{ preview.changes.filter(c=>c.action===action).length }}</strong>
              <p v-for="c in preview.changes.filter(c=>c.action===action)" :key="c.objectId">
                {{ c.kind==='operation' ? c.identity : c.kind==='settings' ? '文档设置' : (c.kind==='folder'?'目录':'数据模型')+' · '+c.identity }}
                <span v-for="field in c.fieldChanges" :key="field.path" class="review-field">
                  {{ fieldChangeLabels[field.reason] ?? '待核对' }} {{ field.path }}
                </span>
              </p>
            </div>
            <div><strong>冲突 {{ preview.conflicts.length }}</strong><p v-for="(c,i) in preview.conflicts" :key="i">{{ c.message || c.reason }}</p></div>
          </div>
          <p v-if="preview.warning" class="notice">{{ preview.warning }}</p>
          <p v-for="(loss,i) in preview.losses" :key="i" class="sub">{{ loss.severity }} · {{ loss.pointer }} {{ loss.reason }} {{ loss.fallback }}</p>
          <p v-if="preview.changes.some(c => !c.fieldChanges)" class="notice">服务端未提供字段明细，请先核对执行配置、目录和排序是否会被覆盖。</p>
          <p v-else>已有对象保留执行配置、手写说明、示例、测试、目录和排序。请先核对字段变化并解决冲突。</p>
          <button class="link" :disabled="srvImporting" @click="preview=null">取消预览</button>
        </section>
        <p v-if="!srvCanWrite" class="notice">
          你可以下载项目内容。导入需要项目编辑权限。
        </p>

        <div class="actions" style="justify-content: flex-start">
          <button
            class="btn primary"
            v-if="preview" :disabled="blocked || !!preview.conflicts.length || !srvCanWrite || srvImporting || !platform.lineId || !srvHasSource"
            @click="onSrvImport"
          >
            <AppIcon name="upload" :size="15" />{{ srvImportButtonText }}
          </button>
          <span v-if="srvImporting" class="sub">提交中…（写操作进行中）</span>
        </div>
        <p v-if="reviewNotice" class="notice">{{ reviewNotice }}</p>
        <PlatformErrorBox :info="srvImportError" />

        <template v-if="srvImportResult">
          <div
            class="notice"
            :class="{
              ok:
                !srvImportResult.replay &&
                !srvImportResult.warning &&
                !srvImportResult.losses.length,
            }"
          >
            <div class="spread" style="flex-wrap: wrap; gap: 6px">
              <b>
                {{ srvImportResult.replay ? '上次导入已完成，没有重复写入' : srvImportResult.noop ? '项目内容没有变化，无需重复导入' : '项目已更新' }}
              </b>
              <button class="btn small" @click="router.push('/api')">查看项目接口</button>
            </div>
            <p class="sub">文件包含 {{ srvImportResult.counts.operations }} 个接口、{{ srvImportResult.counts.schemas }} 个模型、{{ srvImportResult.counts.folders }} 个目录</p>
            <div
              v-if="srvImportResult.warning"
              class="mute"
              style="margin-top: 4px; white-space: normal"
            >
              服务端提示：{{ srvImportResult.warning }}
            </div>
          </div>
          <div v-if="srvImportResult.losses.length" class="notice">
            <b>
              导入损失明细（{{ srvImportResult.losses.length }} 条；blocked
              级也可能已经写库成功，以实际 rev 与下列损失为准）
            </b>
            <STable :heads="['级别', '对象 / 指针', '原因', '回退']">
              <tr v-for="(loss, i) in srvImportResult.losses.slice(0, 50)" :key="i">
                <td><span class="tag">{{ loss.severity }}</span></td>
                <td class="mono" style="white-space: normal; max-width: 220px">
                  {{ loss.objectId ?? '—' }} · {{ loss.pointer }}
                </td>
                <td style="white-space: normal; max-width: 240px">{{ loss.reason }}</td>
                <td style="white-space: normal; max-width: 180px">{{ loss.fallback }}</td>
              </tr>
            </STable>
            <p v-if="srvImportResult.losses.length > 50" class="sub" style="margin: 8px 0 0">
              仅展示前 50 条，共 {{ srvImportResult.losses.length }} 条损失。
            </p>
          </div>
        </template>

        </template>
        <OnlineOpenApiExport v-else />
      </template>
    </div>

    <!-- 导出（本地集合转换） -->
    <div v-if="direction === 'export' && locationMode === 'local'" id="exportPanel"  class="panel">
      <h3>导出（本地集合转换）</h3>
      <div class="row" style="flex-wrap: wrap">
        <div class="segment" role="tablist" aria-label="导出作用域">
          <button :class="{ active: expScope === 'current' }" @click="expScope = 'current'">
            当前接口
          </button>
          <button :class="{ active: expScope === 'collection' }" @click="expScope = 'collection'">
            整个集合
          </button>
        </div>
        <label class="grow">
          格式
          <select class="field" :value="expFormat" @change="onExpFormat">
            <option
              v-for="f in EXPORT_FORMATS"
              :key="f.id"
              :value="f.id"
              :disabled="f.id === 'curl' && curlBlocked"
            >
              {{ f.label }}{{ f.id === 'curl' && curlBlocked ? '（WS/MCP/A2A 接口不可用）' : '' }}
            </option>
          </select>
        </label>
      </div>
      <div class="row" style="flex-wrap: wrap; gap: 12px; margin-top: 8px">
        <div class="segment" role="tablist" aria-label="导出模式">
          <button type="button" :class="{ active: expMode === 'share' }" @click="setExpMode('share')">
            分享副本（默认脱敏）
          </button>
          <button
            type="button"
            :class="{ active: expMode === 'backup' }"
            :disabled="expFormat !== 'specferry'"
            :title="expFormat !== 'specferry' ? '仅 SpecFerry JSON 支持完整备份' : '仅保存于本机的完整备份'"
            @click="setExpMode('backup')"
          >
            完整备份（仅本机明文）
          </button>
        </div>
        <label v-if="expFormat === 'markdown' && expScope === 'current' && (current.examples?.length ?? 0) > 0">
          返回示例
          <select v-model="expExampleMode" class="field">
            <option value="default">默认示例</option>
            <option value="all">全部已保存示例（{{ current.examples?.length }} 份）</option>
          </select>
        </label>
      </div>
      <label v-if="expMode === 'backup' && expFormat === 'specferry'" class="row" style="gap: 6px; margin-top: 8px">
        <input v-model="expBackupAck" type="checkbox" />
        <span>我确认这是仅保存于本机的完整备份：文件将包含明文凭据，不分享给他人或同步到公开位置</span>
      </label>
      <p class="sub">
        当前接口　<span class="method" :class="current.m">{{ methodLabel(current.m) }}</span> 　{{
          current.name
        }}
        <template v-if="expScope === 'collection'"
          >　·　作用域为整个集合（{{ apis.items.length }} 个接口）</template
        >
      </p>
      <p class="sub">
        分享副本默认脱敏：Bearer / Basic / API Key / Cookie / 敏感头 / 敏感请求体字段替换为
        <code>{{ SHARE_SECRET_PLACEHOLDER }}</code>，已标记 secret 变量替换为掩码占位；完整备份仅在明确选择并二次确认后保留原值（仅保存于本机）。
      </p>
      <template v-if="openApiPlan">
        <OpenApiChoices v-model="expChoices" :conflicts="openApiPlan.conflicts" />
        <div v-if="openApiPlan.skipped.length || openApiPlan.blocked.length || openApiPlan.warnings.length" class="notice" role="status">
          <strong>损失清单</strong>
          <p v-for="(line, i) in openApiPlan.blocked" :key="'b'+i">待解决 · {{ line }}</p>
          <p v-for="(line, i) in openApiPlan.skipped" :key="'s'+i">不导出 · {{ line }}</p>
          <p v-for="(line, i) in openApiPlan.warnings" :key="'w'+i">{{ line }}</p>
        </div>
      </template>
      <div v-if="expMode === 'share' && (expShareAudit.masked.length || expShareAudit.risks.length)" class="notice">
        <b>分享脱敏清单（生成前将再次确认）</b>
        <div class="sub" style="white-space: normal">
          将自动脱敏 {{ expShareAudit.masked.length }} 项；需人工确认的疑似风险
          {{ expShareAudit.risks.length }} 项（脚本 / 示例正文 / 自定义头等无法可靠识别，不会自动改写）。
        </div>
        <ul class="sub" style="margin: 6px 0 0; padding-left: 18px; max-height: 160px; overflow: auto">
          <li v-for="f in expShareAudit.masked.slice(0, 20)" :key="'m-' + f.path + f.kind">
            已脱敏：<code>{{ f.path }}</code> · {{ f.label }}
          </li>
          <li v-if="expShareAudit.masked.length > 20">
            …另有 {{ expShareAudit.masked.length - 20 }} 项已脱敏字段
          </li>
          <li v-for="f in expShareAudit.risks.slice(0, 12)" :key="'r-' + f.path + f.kind">
            需人工确认：<code>{{ f.path }}</code> · {{ f.label }}
          </li>
          <li v-if="expShareAudit.risks.length > 12">
            …另有 {{ expShareAudit.risks.length - 12 }} 项风险提示
          </li>
        </ul>
      </div>
      <div v-if="expMode === 'backup' && expFormat === 'specferry'" class="notice">
        <b>完整备份将保留明文凭据</b>
        仅适用于本机离线备份；导出前需勾选上方确认并再次确认风险。分享请切回「分享副本」。
      </div>
      <div class="actions" style="justify-content: flex-start">
        <button class="btn primary" :disabled="!canExport || !!openApiPlan?.blocked.length" title="生成转换预览" @click="requestGenerate">
          <AppIcon name="file-search" :size="15" />生成
        </button>
        <template v-if="expResult?.text">
          <button class="btn" :disabled="!canExport || expStale" @click="onCopyExp">
            <AppIcon name="copy" :size="15" />复制
          </button>
          <button class="btn" :disabled="!canExport || expStale" @click="onDownloadExp">
            <AppIcon name="download" :size="15" />下载 {{ expResult.filename }}
          </button>
        </template>
      </div>

      <template v-if="expResult">
        <div v-if="expStale" class="notice">
          <b>预览已过期</b>
          导出配置、环境或请求内容在生成后发生变化，旧内容不可复制或下载，请重新点击「生成」。
        </div>
        <p v-if="expMasked" class="sub">
          已隐藏 secret 变量值（分享副本使用 <code>{{ SHARE_SECRET_PLACEHOLDER }}</code> /
          {{ SECRET_MASK }} 占位符；仅本地完整备份可显式导出明文）。
        </p>
        <div v-if="expResult.skipped.length" class="notice">
          <b>损失清单 · 跳过 {{ expResult.skipped.length }} 个接口</b>
          <div v-for="s in expResult.skipped" :key="s" class="mute">{{ s }}</div>
        </div>
        <ul v-if="expResult.warnings.length" class="sub" style="margin: 10px 0; padding-left: 18px">
          <li v-for="w in expResult.warnings" :key="w">{{ w }}</li>
        </ul>
        <div v-if="(expResult.text?.length ?? 0) > PREVIEW_LIMIT" class="notice">
          内容共 {{ expResult.text?.length }} 字符，预览已截断；复制与下载为完整内容。
        </div>
        <div class="codebox">
          <JsonViewer v-if="expJson" :value="expJson?.value" />
          <pre v-else>{{ expResult.text?.slice(0, PREVIEW_LIMIT) }}</pre>
        </div>
      </template>
    </div>

    <!-- 代码生成 -->
    <div v-if="locationMode === 'local'" class="panel">
      <h3>代码生成</h3>
      <p class="sub">
        基于当前接口的分享脱敏请求模型生成代码片段（含请求头 / 认证 / 请求体；凭据与未解析变量保留占位符，不嵌入真实密钥）。
      </p>
      <div class="row" style="flex-wrap: wrap">
        <label class="grow">
          目标语言 / 工具
          <select v-model="codeLang" class="field">
            <option v-for="l in CODE_LANGS" :key="l.id" :value="l.id">{{ l.label }}</option>
          </select>
        </label>
        <div class="actions" style="justify-content: flex-start; margin-top: 18px">
          <button class="btn" :disabled="!codeSnippet" @click="onCopyCode">
            <AppIcon name="copy" :size="15" />复制代码
          </button>
          <button class="btn" :disabled="!codeSnippet" @click="onDownloadCode">
            <AppIcon name="download" :size="15" />下载
          </button>
        </div>
      </div>
      <p v-if="codeBlocked" class="notice">
        {{ current.m }} 协议暂不支持代码生成（仅 HTTP 方法可生成），请改用 cURL 或协议专用调试。
      </p>
      <template v-else>
        <ul v-if="codeLossNotes.length" class="sub" style="margin: 10px 0; padding-left: 18px">
          <li v-for="n in codeLossNotes" :key="n">{{ n }}</li>
        </ul>
        <p v-if="codeMasked" class="notice">
          代码片段基于脱敏后的请求模型生成：凭据为 <code>{{ SHARE_SECRET_PLACEHOLDER }}</code> /
          {{ SECRET_MASK }} 占位符，未解析的变量保持双花括号占位形式；直接运行前请替换为真实值。
        </p>
        <div class="codebox">
          <pre>{{ codeSnippet.slice(0, PREVIEW_LIMIT) }}</pre>
        </div>
      </template>
    </div>

  </article>
</template>

<style scoped>
.format-help {
  margin-top: 6px;
  font-size: 13px;
  line-height: 1.6;
  color: var(--muted);
}
.format-help summary {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 12px;
  list-style: none;
  cursor: pointer;
}
.format-help summary::-webkit-details-marker { display: none }
.help-toggle {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  white-space: nowrap;
  color: var(--accent);
}
.format-help[open] .help-toggle :deep(svg) { transform: rotate(180deg) }
.format-help p { margin: 6px 0 0 }

.flow-choice { display:grid; grid-template-columns: repeat(auto-fit,minmax(min(100%, 150px),1fr)); gap:12px; margin-block:12px }
.flow-choice > * { min-width:0; overflow-wrap:anywhere }
.review-plan { margin-block:12px; overflow-wrap:anywhere }
.review-field { display:block; margin-top:4px; font-size:12px; overflow-wrap:anywhere }
.review-target { position:sticky; top:0; z-index:1; padding:10px 12px; background:var(--light); border-left:3px solid var(--accent); }
.review-plan .flow-choice { max-height: 36vh; overflow:auto; padding:12px; border:1px solid var(--line); border-radius:8px }
</style>
