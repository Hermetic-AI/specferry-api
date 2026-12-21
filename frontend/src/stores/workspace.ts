/**
 * 桌面端本地工作区（Bruno 式文件夹工作区）：
 * - 打开目录先区分 空 / 有效 / 损坏 / 不支持 / 超限 / 不可读，异常时不自动写盘（D01）
 * - 立即写入 / 另存 / 放弃 / 取消；按目录维护编辑序号与落盘序号（D02 / F03）
 * - 外部变化按摘要比较：无本地修改快进，有本地修改弹冲突对话框（F03）
 * - 每个工作区独立 workspaceId，按工作区+集合隔离 UI 状态与环境/历史/收藏（D08 / F05）
 * - 多集合 manifest v2（F06 / F19）：
 *   <root>/specferry.workspace.json
 *   <root>/collections/<id>.json
 *   <root>/environments/<collectionId>.json
 *   <root>/environments/global.json
 *   兼容旧 <root>/environments.json
 * - D10：仅处理受管文件；内容未变化不触发同步 / 不更新 updatedAt
 */
import { computed, nextTick, ref, watch } from 'vue'
import { defineStore } from 'pinia'
import { desktopApi } from '@/desktop'
import type {
  DesktopApi,
  DesktopSyncPayload,
  DesktopWorkspaceFile,
  DesktopWorkspaceLoad,
  DesktopWorkspaceManifest,
} from '@/desktop/types'
import { useApis, type CollectionSnapshot } from '@/stores/apis'
import { useProject } from '@/stores/project'
import { useUi } from '@/stores/ui'
import { useModels } from '@/stores/models'
import { useScenarios } from '@/stores/scenarios'
import type { CollectionConfig } from '@/mocks/apis'
import { createCollectionConfig } from '@/mocks/apis'
import { normalizeCollectionConfig } from '@/utils/collectionConfig'
import type { Environment, EnvVar } from '@/mocks/project'
import {
  collectRefKeys,
  collectionSecretsToRefs,
  hydrateCollectionSecrets,
  initSecrets,
  isSecretRef,
  makeSecretRef,
  secretKeyFor,
  storeSecretSync,
} from '@/secrets'
import { isPlaceholderSecretValue } from '@/vars/mask'
import {
  sanitizeApisForShare, sanitizeCollectionConfigSeg, sanitizeEnvsForShare, sanitizeVariableRows,
} from '@/vars/sanitize'
import WorkspaceConflictDialog from '@/components/domain/WorkspaceConflictDialog.vue'

const MANIFEST_FILE = 'specferry.workspace.json'
const LEGACY_ENV_FILE = 'environments.json'
const GLOBAL_ENV_FILE = 'environments/global.json'
const SUPPORTED_VERSION = 2
const ROOT_KEY = 'specferry.workspace.root'
const UI_STATE_KEY = 'specferry.workspace.ui.v1'
const MANAGED_RE =
  /^(specferry\.workspace\.json|collections\/[^/]+\.json|environments\/[^/]+\.json|environments\.json)$/

export type WorkspaceStatus =
  | 'valid'
  | 'empty'
  | 'corrupt'
  | 'unsupported'
  | 'too-large'
  | 'unreadable'
  | ''

export interface WorkspaceCollectionMeta {
  id: string
  name: string
  description?: string
}

export interface WorkspaceConflictFileDiff {
  file: string
  localOnly: string[]
  diskOnly: string[]
  changed: string[]
}

export interface WorkspaceConflictState {
  open: boolean
  root: string
  localChangedFiles: string[]
  diskChangedFiles: string[]
  fileDiffs: WorkspaceConflictFileDiff[]
  fieldDiffs: { file: string; path: string; local: string; disk: string }[]
  diskDigests: Record<string, string>
}

export interface WorkspaceEnvInfo {
  file: string
  exists: boolean
  envCount: number
  varCount: number
  corrupt: boolean
}

type LoadExt = DesktopWorkspaceLoad

interface SyncResultExt {
  ok?: boolean
  written?: number
  removed?: number
  unchanged?: number
  failed?: string[]
  error?: string
  backup?: string
}

type WorkspaceApiExt = DesktopApi['workspace'] & {
  authorize?: (root: string) => Promise<{ ok: boolean; normalized?: string; error?: string }>
}

interface ParsedWorkspace {
  manifest: DesktopWorkspaceManifest
  collections: WorkspaceCollectionMeta[]
  activeId: string
  collectionPath: string
  envPath: string
  envFile: string
  collection: CollectionConfig
  items: unknown[]
  envs: Environment[]
  envIndex: number
  globalVars: EnvVar[]
  envSource: 'collection' | 'legacy' | 'global' | 'none'
}

type ParseResult =
  | { ok: true; data: ParsedWorkspace }
  | { ok: false; status: Exclude<WorkspaceStatus, '' | 'valid' | 'empty'>; errors: string[] }

interface UiStateRecord {
  itemIds?: string[]
  current?: number
  opened?: number[]
  closed?: number[]
  stars?: number[]
  history?: unknown[]
}

/* ---------------- 纯函数工具 ---------------- */

function normalizeRootPath(root: string): string {
  return String(root ?? '')
    .trim()
    .replace(/\\/g, '/')
    .replace(/\/+$/, '')
    .toLowerCase()
}

function hashString(s: string): string {
  let h1 = 0x811c9dc5
  let h2 = 0x01000193
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i)
    h1 ^= c
    h1 = Math.imul(h1, 0x01000193) >>> 0
    h2 = (Math.imul(h2 ^ c, 0x85ebca6b) + i) >>> 0
  }
  return h1.toString(16).padStart(8, '0') + h2.toString(16).padStart(8, '0')
}

function workspaceIdForRoot(root: string): string {
  const norm = normalizeRootPath(root)
  return norm ? 'ws-' + hashString(norm) : ''
}

function slugId(name: string): string {
  const base = String(name ?? '')
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9\u4e00-\u9fa5]+/g, '-')
    .replace(/^-+|-+$/g, '')
  return base || 'collection'
}

function parseJson(raw: string | undefined): { ok: true; value: unknown } | { ok: false } {
  if (typeof raw !== 'string') return { ok: false }
  try {
    return { ok: true, value: JSON.parse(raw) }
  } catch {
    return { ok: false }
  }
}

function isObject(v: unknown): v is Record<string, unknown> {
  return !!v && typeof v === 'object' && !Array.isArray(v)
}

function cloneJson<T>(v: T): T {
  try {
    return JSON.parse(JSON.stringify(v)) as T
  } catch {
    return v
  }
}

function canonicalJson(v: unknown): string {
  if (Array.isArray(v)) return '[' + v.map(canonicalJson).join(',') + ']'
  if (v && typeof v === 'object') {
    const o = v as Record<string, unknown>
    return (
      '{' +
      Object.keys(o)
        .sort()
        .map((k) => JSON.stringify(k) + ':' + canonicalJson(o[k]))
        .join(',') +
      '}'
    )
  }
  return JSON.stringify(v)
}

/** 语义比较两份 JSON 内容（忽略格式与 key 顺序）；用于 D10 避免无变化写盘 */
function sameJsonContent(a: string | undefined, b: string): boolean {
  if (a === undefined) return false
  if (a === b) return true
  try {
    return canonicalJson(JSON.parse(a)) === canonicalJson(JSON.parse(b))
  } catch {
    return false
  }
}

function shortVal(v: unknown): string {
  if (v === undefined) return '(无)'
  if (typeof v === 'string') return v.length > 60 ? v.slice(0, 60) + '…' : v
  try {
    const s = JSON.stringify(v)
    return s.length > 60 ? s.slice(0, 60) + '…' : s
  } catch {
    return String(v)
  }
}

/** 字段级差异摘要（限制条数，避免大集合阻塞 UI） */
function diffJsonPaths(
  local: unknown,
  disk: unknown,
  prefix: string,
  out: { path: string; local: string; disk: string }[],
  limit = 30,
): void {
  if (out.length >= limit) return
  if (local === disk) return
  if (
    local === null ||
    disk === null ||
    typeof local !== 'object' ||
    typeof disk !== 'object' ||
    Array.isArray(local) !== Array.isArray(disk)
  ) {
    out.push({ path: prefix || '(root)', local: shortVal(local), disk: shortVal(disk) })
    return
  }
  if (Array.isArray(local) && Array.isArray(disk)) {
    const n = Math.max(local.length, disk.length)
    for (let i = 0; i < n && out.length < limit; i++) {
      diffJsonPaths(local[i], disk[i], `${prefix}[${i}]`, out, limit)
    }
    return
  }
  const lo = local as Record<string, unknown>
  const doObj = disk as Record<string, unknown>
  const keys = new Set([...Object.keys(lo), ...Object.keys(doObj)])
  for (const k of keys) {
    if (out.length >= limit) break
    diffJsonPaths(lo[k], doObj[k], prefix ? `${prefix}.${k}` : k, out, limit)
  }
}

function managedMapFromLoad(load: LoadExt): Map<string, string> {
  const map = new Map<string, string>()
  for (const f of load.files ?? []) {
    if (!f || typeof f.path !== 'string' || typeof f.content !== 'string') continue
    if (!MANAGED_RE.test(f.path)) continue
    map.set(f.path, f.content)
  }
  if (!map.has(MANIFEST_FILE) && load.manifest && isObject(load.manifest)) {
    try {
      map.set(MANIFEST_FILE, JSON.stringify(load.manifest, null, 2))
    } catch {
      /* ignore */
    }
  }
  return map
}

function inferLoadStatus(load: LoadExt): WorkspaceStatus {
  const raw = String(load.status ?? '')
  if (
    raw === 'valid' ||
    raw === 'empty' ||
    raw === 'corrupt' ||
    raw === 'unsupported' ||
    raw === 'too-large' ||
    raw === 'unreadable'
  )
    return raw
  const managed = managedMapFromLoad(load)
  if (load.manifest && isObject(load.manifest)) return 'valid'
  if (managed.size === 0 && (!load.files || load.files.length === 0)) return 'empty'
  if (managed.size === 0) return 'empty'
  return 'corrupt'
}

function parseWorkspaceLoad(load: LoadExt, targetCollectionId?: string): ParseResult {
  const files = managedMapFromLoad(load)
  const manifestRaw = load.manifest
  if (!manifestRaw || typeof manifestRaw !== 'object' || Array.isArray(manifestRaw)) {
    return { ok: false, status: 'corrupt', errors: [`缺少有效的工作区清单 ${MANIFEST_FILE}`] }
  }
  const manifest = manifestRaw as DesktopWorkspaceManifest
  if (typeof manifest.schema === 'string' && manifest.schema !== 'specferry.workspace') {
    return {
      ok: false,
      status: 'unsupported',
      errors: [`工作区清单 schema 不受支持：${manifest.schema}`],
    }
  }
  const version = typeof manifest.version === 'number' ? manifest.version : 1
  if (!Number.isFinite(version) || version < 1) {
    return { ok: false, status: 'corrupt', errors: [`工作区清单版本非法：${String(manifest.version)}`] }
  }
  if (version > SUPPORTED_VERSION) {
    return {
      ok: false,
      status: 'unsupported',
      errors: [`工作区清单版本 ${version} 高于当前支持的版本 ${SUPPORTED_VERSION}`],
    }
  }

  let collections: WorkspaceCollectionMeta[] = []
  if (Array.isArray(manifest.collections)) {
    collections = manifest.collections
      .filter((c) => isObject(c) && typeof c.id === 'string' && c.id.trim())
      .map((c) => ({
        id: String(c.id).trim(),
        name: typeof c.name === 'string' && c.name ? c.name : String(c.id),
        description: typeof c.description === 'string' ? c.description : '',
      }))
  }
  if (!collections.length && version === 1 && files.has('collections/default.json')) {
    collections = [{ id: 'default', name: '默认集合', description: '' }]
  }
  if (!collections.length) {
    return { ok: false, status: 'corrupt', errors: ['工作区清单未列出任何集合'] }
  }
  const ids = new Set(collections.map((c) => c.id))
  let activeId = ''
  if (targetCollectionId) {
    if (!ids.has(targetCollectionId)) {
      return { ok: false, status: 'corrupt', errors: [`集合 ${targetCollectionId} 未在清单中声明`] }
    }
    activeId = targetCollectionId
  } else if (typeof manifest.activeCollectionId === 'string' && manifest.activeCollectionId) {
    if (!ids.has(manifest.activeCollectionId)) {
      return {
        ok: false,
        status: 'corrupt',
        errors: [`清单 activeCollectionId 指向不存在的集合：${manifest.activeCollectionId}`],
      }
    }
    activeId = manifest.activeCollectionId
  } else {
    activeId = collections[0]!.id
  }

  const collectionPath = `collections/${activeId}.json`
  const colRaw = files.get(collectionPath)
  if (colRaw === undefined) {
    return { ok: false, status: 'corrupt', errors: [`缺少集合文件 ${collectionPath}`] }
  }
  const colParsed = parseJson(colRaw)
  if (!colParsed.ok || !isObject(colParsed.value)) {
    return { ok: false, status: 'corrupt', errors: [`集合文件 ${collectionPath} 不是合法 JSON 对象`] }
  }
  const colObj = colParsed.value as Record<string, unknown>
  if (!Array.isArray(colObj.apis)) {
    return { ok: false, status: 'corrupt', errors: [`集合文件 ${collectionPath} 缺少 apis 数组`] }
  }
  const collection = normalizeCollectionConfig(
    isObject(colObj.collection) ? (colObj.collection as Partial<CollectionConfig>) : undefined,
  )
  if (
    (!colObj.collection || !isObject(colObj.collection) || !(colObj.collection as { name?: string }).name) &&
    typeof colObj.name === 'string' &&
    colObj.name
  ) {
    collection.name = colObj.name
  }

  let envs: Environment[] = []
  let envIndex = 0
  let globalVars: EnvVar[] = []
  let envSource: ParsedWorkspace['envSource'] = 'none'
  let envPath = ''
  const colEnvPath = `environments/${activeId}.json`
  const globalRaw = files.get(GLOBAL_ENV_FILE)
  if (globalRaw !== undefined) {
    const gp = parseJson(globalRaw)
    if (!gp.ok || !isObject(gp.value)) {
      return { ok: false, status: 'corrupt', errors: [`环境文件 ${GLOBAL_ENV_FILE} 不是合法 JSON 对象`] }
    }
    const gv = (gp.value as { globalVars?: unknown }).globalVars
    if (gv !== undefined && !Array.isArray(gv)) {
      return { ok: false, status: 'corrupt', errors: [`环境文件 ${GLOBAL_ENV_FILE} 的 globalVars 不是数组`] }
    }
    globalVars = Array.isArray(gv)
      ? (gv.filter((v): v is EnvVar => !!v && typeof v === 'object' && typeof (v as EnvVar).key === 'string') as EnvVar[]).map(
          (v) => ({ ...v }),
        )
      : []
  }
  const colEnvRaw = files.get(colEnvPath)
  if (colEnvRaw !== undefined) {
    const ep = parseJson(colEnvRaw)
    if (!ep.ok || !isObject(ep.value)) {
      return { ok: false, status: 'corrupt', errors: [`环境文件 ${colEnvPath} 不是合法 JSON 对象`] }
    }
    const eo = ep.value as { envs?: unknown; envIndex?: unknown }
    if (!Array.isArray(eo.envs)) {
      return { ok: false, status: 'corrupt', errors: [`环境文件 ${colEnvPath} 缺少 envs 数组`] }
    }
    envs = eo.envs as Environment[]
    envIndex = typeof eo.envIndex === 'number' ? eo.envIndex : 0
    envSource = 'collection'
    envPath = colEnvPath
  } else if (files.has(LEGACY_ENV_FILE)) {
    const lp = parseJson(files.get(LEGACY_ENV_FILE))
    if (!lp.ok || !isObject(lp.value)) {
      return { ok: false, status: 'corrupt', errors: [`旧环境文件 ${LEGACY_ENV_FILE} 不是合法 JSON 对象`] }
    }
    const lo = lp.value as { envs?: unknown; envIndex?: unknown; globalVars?: unknown }
    if (!Array.isArray(lo.envs)) {
      return { ok: false, status: 'corrupt', errors: [`旧环境文件 ${LEGACY_ENV_FILE} 缺少 envs 数组`] }
    }
    envs = lo.envs as Environment[]
    envIndex = typeof lo.envIndex === 'number' ? lo.envIndex : 0
    if (Array.isArray(lo.globalVars)) globalVars = lo.globalVars as EnvVar[]
    envSource = 'legacy'
    envPath = LEGACY_ENV_FILE
  } else {
    envs = []
    envIndex = 0
    envSource = globalRaw !== undefined ? 'global' : 'none'
    envPath = globalRaw !== undefined ? GLOBAL_ENV_FILE : ''
  }

  return {
    ok: true,
    data: {
      manifest,
      collections,
      activeId,
      collectionPath,
      envPath,
      envFile: envPath,
      collection,
      items: colObj.apis,
      envs,
      envIndex,
      globalVars,
      envSource,
    },
  }
}

/* ---------------- Store ---------------- */

import { flush } from '@/storage/persist'

export const useWorkspace = defineStore('workspace', () => {
  const apis = () => useApis()
  const project = () => useProject()
  const ui = () => useUi()
  const api = () => desktopApi()

  /* —— 对外状态 —— */
  const root = ref<string | null>(null)
  const name = ref('')
  const recent = ref<string[]>([])
  const syncing = ref(false)
  const lastSyncAt = ref('')
  const lastSyncError = ref('')
  const lastBackup = ref('')
  const dirty = ref(false)
  const ready = computed(() => !!root.value)
  const status = ref<WorkspaceStatus>('')
  const errors = ref<string[]>([])
  const needsInit = ref(false)
  const readOnlyPreview = ref(false)
  const collections = ref<WorkspaceCollectionMeta[]>([])
  const activeCollectionId = ref('')
  const conflict = ref<WorkspaceConflictState | null>(null)
  const pendingFlush = computed(() => dirty.value || syncing.value)
  const workspaceId = ref('')
  const previewTarget = ref<{ root: string; status: WorkspaceStatus; errors: string[] } | null>(null)
  const envFile = ref('')
  const envInfo = ref<WorkspaceEnvInfo>({
    file: '',
    exists: false,
    envCount: 0,
    varCount: 0,
    corrupt: false,
  })
  const envSource = ref<'collection' | 'legacy' | 'global' | 'none' | ''>('')
  const previousEnvSnapshot = ref<{
    envs: Environment[]
    envIndex: number
    globalVars: EnvVar[]
  } | null>(null)
  const hasPreviousEnv = computed(() => !!previousEnvSnapshot.value)
  const initializing = ref(false)
  const collectionMissingRefs = ref<string[]>([])

  /* —— 内部序号 / 基线 —— */
  let applyingRemote = false
  let editSeq = 0
  let persistedSeq = 0
  let writeTimer: ReturnType<typeof setTimeout> | undefined
  let reloadTimer: ReturnType<typeof setTimeout> | undefined
  let offChanged: (() => void) | undefined
  let bootstrapped = false
  let syncPromise: Promise<boolean> | null = null
  let pendingSyncAfter = false
  let lastContentByPath = new Map<string, string>()
  let lastWrittenContentByPath = new Map<string, string>()
  let lastRemovedPaths = new Set<string>()
  let baseDigests: Record<string, string> = {}
  let diskManagedPaths = new Set<string>()
  let manifestUpdatedAt = ''
  const watchStoppers: (() => void)[] = []
  let beforeUnloadBound = false

  /* ---------------- UI 状态隔离（按 workspaceId + collectionId） ---------------- */

  function readUiStore(): Record<string, UiStateRecord> {
    try {
      const raw = localStorage.getItem(UI_STATE_KEY)
      if (!raw) return {}
      const parsed = JSON.parse(raw) as unknown
      return isObject(parsed) ? (parsed as Record<string, UiStateRecord>) : {}
    } catch {
      return {}
    }
  }

  function writeUiState(): void {
    const wsId = workspaceId.value
    const cid = activeCollectionId.value
    if (!wsId || !cid) return
    try {
      const map = readUiStore()
      const { items, current, opened, closed, stars, history } = apis().exportSnapshot()
      const itemIds = items.map((x) => x.id ?? '')
      map[`${wsId}:${cid}`] = { itemIds, current, opened, closed, stars, history }
      localStorage.setItem(UI_STATE_KEY, JSON.stringify(map))
    } catch {
      /* 隐私模式 / 配额忽略：仅影响视图记忆 */
    }
  }

  function loadUiState(wsId: string, cid: string): UiStateRecord | null {
    if (!wsId || !cid) return null
    const map = readUiStore()
    const rec = map[`${wsId}:${cid}`]
    return rec && typeof rec === 'object' ? rec : null
  }

  function buildSnapshotFor(
    col: CollectionConfig,
    items: unknown[],
    wsId: string,
    cid: string,
  ): CollectionSnapshot {
    const uiState = loadUiState(wsId, cid)
    const list = Array.isArray(items) ? items : []
    const positions = new Map((list as CollectionSnapshot['items']).map((x, i) => [x.id, i]))
    const index = (i: number): number => {
      const id = uiState?.itemIds?.[i]
      return id ? (positions.get(id) ?? -1) : Number.isInteger(i) && list[i] ? i : -1
    }
    const savedCurrent = Math.max(0, index(uiState?.current ?? 0))
    const filterIdx = (arr: unknown): number[] =>
      Array.isArray(arr) ? arr.map(index).filter((i) => i >= 0) : []
    const opened = filterIdx(uiState?.opened)
    const finalOpened = opened.length ? opened : list.length ? [savedCurrent] : []
    if (list.length && !finalOpened.includes(savedCurrent)) finalOpened.push(savedCurrent)
    const history = Array.isArray(uiState?.history)
      ? (cloneJson(uiState!.history) as CollectionSnapshot['history'])
      : []
    for (const row of history) {
      const id = row[4]?.apiId
      row[0] = id ? (positions.get(id) ?? -1) : index(row[0])
    }
    return {
      collection: col,
      items: list as CollectionSnapshot['items'],
      current: savedCurrent,
      opened: finalOpened,
      closed: uiState?.closed?.filter(Number.isInteger) ?? [],
      stars: filterIdx(uiState?.stars),
      history,
    }
  }

  function recordPreviousEnv(): void {
    try {
      const p = project()
      previousEnvSnapshot.value = {
        envs: cloneJson(p.envs),
        envIndex: p.envIndex,
        globalVars: cloneJson(p.globalVars),
      }
    } catch {
      /* ignore */
    }
  }

  function resetSeq(): void {
    editSeq = 0
    persistedSeq = 0
    dirty.value = false
  }

  function markEdited(): void {
    editSeq += 1
    dirty.value = true
  }

  let lastManifestMetaKey = ''
  let forceNextSync = false

  /* ---------------- 序列化 / 基线 ---------------- */

  function metaKeyFor(
    wsName: string,
    cols: WorkspaceCollectionMeta[],
    activeId: string,
  ): string {
    return JSON.stringify({
      name: wsName,
      activeCollectionId: activeId,
      collections: cols.map((c) => ({ id: c.id, name: c.name, description: c.description || '' })),
    })
  }

  function displayWorkspaceName(dir: string): string {
    return dir.split(/[\\/]/).filter(Boolean).pop() || '工作区'
  }

  function collectionDisplayName(cid: string): string {
    const meta = collections.value.find((c) => c.id === cid)
    if (meta?.name) return meta.name
    try {
      return apis().collection.name || cid
    } catch {
      return cid
    }
  }

  function buildPayload(opts?: { forceAll?: boolean }): {
    payload: DesktopSyncPayload
    desiredPaths: Set<string>
  } {
    const forceAll = opts?.forceAll === true
    const a = apis()
    const p = project()
    const collId = activeCollectionId.value || 'default'
    const snap = a.exportSnapshot(savingRequest)
    const envSnap = p.snapshotEnvs()
    const collName = snap.collection.name || collectionDisplayName(collId) || '默认集合'
    const protectedCol = collectionSecretsToRefs(snap.collection, { scope: collId })
    const colPath = `collections/${collId}.json`
    const envPath = `environments/${collId}.json`

    const colContent = JSON.stringify(
      {
        kind: 'specferry.collection',
        version: 2,
        id: collId,
        name: collName,
        collection: protectedCol,
        apis: snap.items,
      },
      null,
      2,
    )
    const envContent = JSON.stringify(
      {
        kind: 'specferry.environments',
        version: 2,
        collectionId: collId,
        envs: envSnap.envs,
        envIndex: envSnap.envIndex,
      },
      null,
      2,
    )
    const globalContent = JSON.stringify(
      { kind: 'specferry.globals', version: 1, globalVars: envSnap.globalVars },
      null,
      2,
    )

    const desiredContents = new Map<string, string>([
      [colPath, colContent],
      [envPath, envContent],
      [GLOBAL_ENV_FILE, globalContent],
    ])
    let businessChanged = forceAll
    for (const [path, content] of desiredContents) {
      if (!sameJsonContent(lastContentByPath.get(path), content)) {
        businessChanged = true
        break
      }
    }

    const wsName = name.value || snap.collection.name || displayWorkspaceName(root.value || '') || '工作区'
    const cols = collections.value.length
      ? collections.value
      : [{ id: collId, name: collName, description: '' }]
    const nextMetaKey = metaKeyFor(wsName, cols, collId)
    const manifestChanged = forceAll || nextMetaKey !== lastManifestMetaKey
    const updatedAt =
      businessChanged || manifestChanged ? new Date().toISOString() : manifestUpdatedAt
    const manifestBase: DesktopWorkspaceManifest = {
      schema: 'specferry.workspace',
      version: 2,
      name: wsName,
      activeCollectionId: collId,
      collections: cols.map((c) => ({
        id: c.id,
        name: c.name,
        description: c.description || '',
      })),
    }
    const manifest: DesktopWorkspaceManifest = updatedAt
      ? { ...manifestBase, updatedAt }
      : manifestBase
    const manifestContent = JSON.stringify(manifest, null, 2)
    const manifestNeedsWrite =
      forceAll ||
      manifestChanged ||
      businessChanged ||
      !sameJsonContent(lastContentByPath.get(MANIFEST_FILE), manifestContent)

    const files: DesktopWorkspaceFile[] = []
    if (manifestNeedsWrite) files.push({ path: MANIFEST_FILE, content: manifestContent })
    for (const [path, content] of desiredContents) {
      if (forceAll || !sameJsonContent(lastContentByPath.get(path), content))
        files.push({ path, content })
    }

    // 保留集合：manifest + 所有已声明集合的文件（非活动集合保持磁盘原样）
    const keepPaths = new Set<string>([MANIFEST_FILE, GLOBAL_ENV_FILE])
    for (const c of cols) {
      keepPaths.add(`collections/${c.id}.json`)
      keepPaths.add(`environments/${c.id}.json`)
    }
    for (const desired of desiredContents.keys()) keepPaths.add(desired)

    const removeSet = new Set<string>()
    for (const path of [...lastContentByPath.keys(), ...diskManagedPaths]) {
      if (!MANAGED_RE.test(path)) continue
      if (keepPaths.has(path)) continue
      if (path === LEGACY_ENV_FILE) {
        // 已写新布局：移除旧 environments.json，避免明文旧密钥残留
        if (lastContentByPath.has(path) || diskManagedPaths.has(path)) removeSet.add(path)
        continue
      }
      if (lastContentByPath.has(path)) removeSet.add(path)
    }

    const remove = [...removeSet]
    return {
      payload: {
        manifest,
        files,
        ...(remove.length ? { remove } : {}),
      },
      desiredPaths: keepPaths,
    }
  }

  function applyLoadBaseline(load: LoadExt, data: ParsedWorkspace): void {
    const map = managedMapFromLoad(load)
    lastContentByPath = map
    diskManagedPaths = new Set(map.keys())
    baseDigests = { ...load.digests }
    lastWrittenContentByPath = new Map()
    lastRemovedPaths = new Set()
    manifestUpdatedAt = data.manifest.updatedAt || ''
    lastManifestMetaKey = metaKeyFor(
      name.value || data.manifest.name || '',
      data.collections,
      typeof data.manifest.activeCollectionId === 'string' && data.manifest.activeCollectionId
        ? data.manifest.activeCollectionId
        : data.activeId,
    )
  }

  function updateEnvInfo(data: ParsedWorkspace): void {
    envFile.value = data.envFile
    envSource.value = data.envSource
    const varCount = data.envs.reduce((n, e) => n + (Array.isArray(e.vars) ? e.vars.length : 0), 0)
    envInfo.value = {
      file: data.envFile,
      exists: data.envSource === 'collection' || data.envSource === 'legacy',
      envCount: data.envs.length,
      varCount,
      corrupt: false,
    }
  }

  /** 应用已解析的工作区内容（集合 + 环境 + 全局变量），并按工作区隔离 UI 状态 */
  let savingRequest: string | undefined
  async function saveRequest(id: string): Promise<boolean> {
    if (savingRequest || conflict.value || status.value !== 'valid') return false
    savingRequest = id
    markEdited()
    try {
      return await flushPending()
    } finally {
      savingRequest = undefined
    }
  }

  let localCopy: CollectionSnapshot | undefined
  function isolateLocal() {
    if (localCopy) return
    flush()
    localCopy = apis().exportSession()
    project().isolateEnvironment(true)
    apis().setFolderWriter(saveRequest)
  }

  async function applyParsed(data: ParsedWorkspace): Promise<void> {
    const a = apis()
    const p = project()
    isolateLocal()
    const wsId = workspaceId.value
    const refs = collectRefKeys({
      collection: data.collection,
      envs: data.envs,
      globalVars: data.globalVars,
    })
    if (refs.length) {
      try {
        await initSecrets(refs)
      } catch {
        /* 缺失引用按空值处理 */
      }
    }
    const missing: string[] = []
    const hydratedCollection = hydrateCollectionSecrets(data.collection, { missing })
    collectionMissingRefs.value = missing
    applyingRemote = true
    try {
      const snap = buildSnapshotFor(hydratedCollection, data.items, wsId, data.activeId)
      a.restoreSnapshot(snap)
      p.restoreEnvs(data.envs, data.envIndex)
      p.setGlobalVars(data.globalVars)
      await p.hydrateSecrets()
      await nextTick()
    } finally {
      applyingRemote = false
    }
    collections.value = data.collections.map((c) => ({ ...c }))
    activeCollectionId.value = data.activeId
    updateEnvInfo(data)
    resetSeq()
  }

  function saveRootMemory(dir: string): void {
    try {
      localStorage.setItem(ROOT_KEY, dir)
    } catch {
      /* ignore */
    }
    try {
      localStorage.setItem(
        'specferry.workspace.ids.v1',
        JSON.stringify({
          ...(JSON.parse(localStorage.getItem('specferry.workspace.ids.v1') || '{}') as Record<
            string,
            string
          >),
          [normalizeRootPath(dir)]: workspaceIdForRoot(dir),
        }),
      )
    } catch {
      /* ignore */
    }
  }

  function bindChangedWatcher(): void {
    const d = api()
    if (!d) return
    offChanged?.()
    offChanged = d.workspace.onChanged((paths) => {
      if (!root.value) return
      if (Array.isArray(paths) && paths.length) {
        const managed = paths.filter((p) => MANAGED_RE.test(String(p).replace(/\\/g, '/')))
        if (!managed.length) return // D10：只处理受管路径（README 等无关文件变化忽略）
      }
      if (reloadTimer) clearTimeout(reloadTimer)
      reloadTimer = setTimeout(() => {
        reloadTimer = undefined
        void reloadFromDisk(true)
      }, 200)
    })
  }

  async function stopWatcher(): Promise<void> {
    if (reloadTimer) {
      clearTimeout(reloadTimer)
      reloadTimer = undefined
    }
    offChanged?.()
    offChanged = undefined
    const d = api()
    if (d) {
      try {
        await d.workspace.unwatch()
      } catch {
        /* ignore */
      }
    }
  }

  function clearWorkspaceMemoryState(): void {
    collections.value = []
    activeCollectionId.value = ''
    envFile.value = ''
    envSource.value = ''
    envInfo.value = { file: '', exists: false, envCount: 0, varCount: 0, corrupt: false }
    conflict.value = null
    errors.value = []
    needsInit.value = false
    readOnlyPreview.value = false
    previewTarget.value = null
    collectionMissingRefs.value = []
    lastSyncError.value = ''
    lastBackup.value = ''
    editSeq = 0
    persistedSeq = 0
    dirty.value = false
  }

  /* ---------------- 打开 / 初始化 / 关闭 ---------------- */

  async function authorizeTarget(target: string, opts?: { authorize?: boolean }): Promise<{
    ok: boolean
    root: string
    error?: string
  }> {
    const d = api()
    if (!d) return { ok: false, root: target, error: '打开本地工作区需要桌面客户端' }
    const wsApi = d.workspace as WorkspaceApiExt
    const explicit = opts?.authorize !== false
    if (explicit && typeof wsApi.authorize === 'function') {
      try {
        const r = await wsApi.authorize(target)
        if (!r || !r.ok) {
          return { ok: false, root: target, error: r?.error || '目录未获得授权' }
        }
        return { ok: true, root: r.normalized || target }
      } catch (err) {
        return {
          ok: false,
          root: target,
          error: err instanceof Error ? err.message : '目录授权失败',
        }
      }
    }
    return { ok: true, root: target }
  }

  function failOpenTarget(target: string, loadStatus: WorkspaceStatus, errs: string[]): boolean {
    // D01：异常工作区保留原连接，不写盘、零 sync；允许错误预览与另存副本
    const list = errs.length ? errs : [`无法打开工作区：${target}（${loadStatus}）`]
    errors.value = list
    previewTarget.value = { root: target, status: loadStatus, errors: list }
    readOnlyPreview.value = true
    // 没有已打开的原工作区时，让状态反映失败原因（有原工作区时保持原连接与状态）
    if (!root.value) {
      status.value = loadStatus
      name.value = displayWorkspaceName(target)
    }
    ui().toast('打开工作区失败：' + list[0])
    return false
  }

  let switching = false
  async function switchSource(action: () => Promise<boolean>) {
    if (switching || initializing.value || applyingRemote) {
      ui().toast('工作区仍在切换，请稍后重试')
      return false
    }
    switching = true
    try {
      return await action()
    } finally {
      switching = false
    }
  }

  function open(dir?: string, opts?: { authorize?: boolean }) {
    return switchSource(() => openTarget(dir, opts))
  }

  async function openTarget(
    dir?: string,
    opts?: { authorize?: boolean },
  ): Promise<boolean> {
    const d = api()
    if (!d) {
      ui().toast('打开本地工作区需要桌面客户端')
      return false
    }
    let target = dir
    if (!target) {
      try {
        target = (await d.workspace.openDirectory()) ?? undefined
      } catch (err) {
        ui().toast('选择目录失败：' + (err instanceof Error ? err.message : '未知错误'))
        return false
      }
    }
    if (!target) return false

    const auth = await authorizeTarget(target, { authorize: dir ? (opts?.authorize ?? true) : opts?.authorize })
    if (!auth.ok) {
      return failOpenTarget(target, 'unreadable', [auth.error || '目录未获得授权'])
    }
    target = auth.root

    // 切换到其他目录前先写入当前工作区（失败则保留当前工作区并阻止切换）
    const sameRoot =
      !!root.value && normalizeRootPath(root.value) === normalizeRootPath(target)
    if (root.value && status.value === 'valid') {
      const flushed = await flushPending()
      if (!flushed) {
        ui().toast('当前工作区有改动写入失败，已取消切换以免丢失编辑')
        return false
      }
      writeUiState()
    }

    let load: LoadExt
    try {
      load = (await d.workspace.load(target)) as LoadExt
    } catch (err) {
      return failOpenTarget(target, 'unreadable', [
        '读取目录失败：' + (err instanceof Error ? err.message : '未知错误'),
      ])
    }

    if (status.value === 'valid' && !(await flushPending())) return false
    if (sameRoot && status.value === 'valid' && load.root === root.value) {
      await handleDiskLoad(load, true)
      return !conflict.value
    }
    const loadStatus = inferLoadStatus(load)
    if (loadStatus === 'empty') {
      // 空目录：等待用户在 WorkspacePanel 显式选择 新建空集合 / 复制当前集合；不自动写盘
      const prevRoot = root.value
      if (prevRoot && !sameRoot) await stopWatcher()
      root.value = load.root || target
      name.value = displayWorkspaceName(root.value)
      workspaceId.value = workspaceIdForRoot(root.value)
      status.value = 'empty'
      restoreLocal()
      try { localStorage.removeItem(ROOT_KEY) } catch { /* 无持久化权限 */ }
      needsInit.value = true
      readOnlyPreview.value = false
      errors.value = []
      previewTarget.value = null
      dirty.value = false
      conflict.value = null
      collections.value = []
      activeCollectionId.value = ''
      editSeq = 0
      persistedSeq = 0
      manifestUpdatedAt = ''
      lastContentByPath = new Map()
      diskManagedPaths = new Set()
      baseDigests = {}
      lastWrittenContentByPath = new Map()
      lastManifestMetaKey = ''
      envFile.value = ''
      envSource.value = 'none'
      envInfo.value = { file: '', exists: false, envCount: 0, varCount: 0, corrupt: false }
      ui().toast(`目录为空：请确认新建空集合或复制当前集合到 ${root.value}`)
      return true
    }
    if (loadStatus !== 'valid') {
      return failOpenTarget(target, loadStatus, load.errors || [])
    }

    const parsed = parseWorkspaceLoad(load)
    if (!parsed.ok) {
      return failOpenTarget(target, parsed.status, parsed.errors)
    }

    // 切换前保存旧工作区 UI 状态与环境复用快照
    if (root.value) {
      writeUiState()
    }
    recordPreviousEnv()
    if (root.value && !sameRoot) {
      await stopWatcher()
    }

    root.value = load.root || target
    workspaceId.value = workspaceIdForRoot(root.value)
    name.value = parsed.data.manifest.name || displayWorkspaceName(root.value)
    status.value = 'valid'
    needsInit.value = false
    readOnlyPreview.value = false
    errors.value = []
    previewTarget.value = null
    conflict.value = null
    await applyParsed(parsed.data)
    applyLoadBaseline(load, parsed.data)
    saveRootMemory(root.value)
    try {
      recent.value = await d.workspace.addRecent(root.value)
    } catch {
      /* 最近列表失败不影响打开 */
    }
    try {
      await d.workspace.watch(root.value)
    } catch (err) {
      errors.value = ['监听工作区失败：' + (err instanceof Error ? err.message : '未知错误')]
    }
    bindChangedWatcher()
    ui().toast(`已打开工作区 · ${root.value}`)
    return true
  }

  async function initializeEmpty(mode: 'empty' | 'copy'): Promise<boolean> {
    const d = api()
    if (!d || !root.value) return false
    if (status.value !== 'empty' || !needsInit.value) {
      ui().toast('当前目录不是待初始化的空工作区')
      return false
    }
    if (initializing.value || switching) return false
    initializing.value = true
    try {
      const a = apis()
      const p = project()
      const collId = 'default'
      const targetRoot = root.value
      const folderName = displayWorkspaceName(targetRoot)
      let col: CollectionConfig
      let items: unknown[]
      let envs: Environment[]
      let envIndex: number
      let globalVars: EnvVar[]
      if (mode === 'copy') {
        const snap = a.exportSnapshot()
        col = snap.collection
        items = snap.items
        const envSnap = p.snapshotEnvs()
        envs = envSnap.envs
        envIndex = envSnap.envIndex
        globalVars = envSnap.globalVars
      } else {
        col = createCollectionConfig()
        col.name = folderName
        col.description = ''
        items = []
        envs = []
        envIndex = 0
        globalVars = []
      }
      const collName = col.name || folderName || '默认集合'
      const wsName = folderName || collName || '工作区'
      const nowIso = new Date().toISOString()
      const manifest: DesktopWorkspaceManifest = {
        schema: 'specferry.workspace',
        version: 2,
        name: wsName,
        activeCollectionId: collId,
        collections: [{ id: collId, name: collName, description: col.description || '' }],
        updatedAt: nowIso,
      }
      const files: DesktopWorkspaceFile[] = [
        { path: MANIFEST_FILE, content: JSON.stringify(manifest, null, 2) },
        {
          path: `collections/${collId}.json`,
          content: JSON.stringify(
            {
              kind: 'specferry.collection',
              version: 2,
              id: collId,
              name: collName,
              collection: collectionSecretsToRefs(col, { scope: collId }),
              apis: items,
            },
            null,
            2,
          ),
        },
        {
          path: `environments/${collId}.json`,
          content: JSON.stringify(
            {
              kind: 'specferry.environments',
              version: 2,
              collectionId: collId,
              envs,
              envIndex,
            },
            null,
            2,
          ),
        },
        {
          path: GLOBAL_ENV_FILE,
          content: JSON.stringify({ kind: 'specferry.globals', version: 1, globalVars }, null, 2),
        },
      ]
      let res: SyncResultExt
      try {
        res = (await d.workspace.sync(targetRoot, { manifest, files })) as SyncResultExt
      } catch (err) {
        const msg = err instanceof Error ? err.message : '未知错误'
        errors.value = ['初始化工作区失败：' + msg]
        ui().toast('初始化工作区失败：' + msg)
        return false
      }
      const ok = res?.ok !== false && !(Array.isArray(res?.failed) && res.failed.length > 0)
      if (!ok) {
        const msg = res?.error || (res?.failed || []).join('；') || '写入失败'
        errors.value = ['初始化工作区失败：' + msg]
        ui().toast('初始化工作区失败：' + msg)
        return false
      }

      isolateLocal()
      // 写盘成功后才切换状态并加入最近 / 监听
      status.value = 'valid'
      needsInit.value = false
      name.value = wsName
      workspaceId.value = workspaceIdForRoot(targetRoot)
      collections.value = [{ id: collId, name: collName, description: col.description || '' }]
      activeCollectionId.value = collId
      manifestUpdatedAt = nowIso
      lastManifestMetaKey = metaKeyFor(wsName, collections.value, collId)
      lastContentByPath = new Map(files.map((f) => [f.path, f.content]))
      diskManagedPaths = new Set(files.map((f) => f.path))
      lastWrittenContentByPath = new Map(files.map((f) => [f.path, f.content]))
      lastRemovedPaths = new Set()
      baseDigests = {}
      envFile.value = `environments/${collId}.json`
      envSource.value = 'collection'
      envInfo.value = {
        file: envFile.value,
        exists: true,
        envCount: envs.length,
        varCount: envs.reduce((n, e) => n + (Array.isArray(e.vars) ? e.vars.length : 0), 0),
        corrupt: false,
      }
      if (mode === 'empty') {
        await applyParsed({
          manifest,
          collections: collections.value,
          activeId: collId,
          collectionPath: `collections/${collId}.json`,
          envPath: envFile.value,
          envFile: envFile.value,
          collection: col,
          items,
          envs,
          envIndex,
          globalVars,
          envSource: 'collection',
        })
      } else {
        resetSeq()
      }
      saveRootMemory(targetRoot)
      try {
        recent.value = await d.workspace.addRecent(targetRoot)
      } catch {
        /* ignore */
      }
      try {
        await d.workspace.watch(targetRoot)
      } catch {
        /* ignore */
      }
      bindChangedWatcher()
      ui().toast(mode === 'copy' ? `已将当前集合复制到 ${targetRoot}` : `已在 ${targetRoot} 新建空集合`)
      return true
    } finally {
      initializing.value = false
    }
  }

  function close(silent = false) {
    return switchSource(() => closeTarget(silent))
  }

  function restoreLocal() {
    if (!localCopy) return
    apis().setFolderWriter(null)
    apis().restoreSnapshot(localCopy, true)
    project().isolateEnvironment(false)
    localCopy = undefined
  }

  async function closeTarget(silent: boolean): Promise<boolean> {
    if (root.value && status.value === 'valid') {
      const flushed = await flushPending()
      if (!flushed) {
        ui().toast('写入工作区失败：已保留工作区与未保存改动，请处理后再关闭')
        return false
      }
      writeUiState()
    }
    clearTimeout(writeTimer)
    writeTimer = undefined
    await stopWatcher()
    if (status.value === 'valid' && !(await flushPending())) {
      bindChangedWatcher()
      if (root.value) await api()?.workspace.watch(root.value)
      return false
    }
    const had = !!root.value
    root.value = null
    name.value = ''
    workspaceId.value = ''
    status.value = ''
    clearWorkspaceMemoryState()
    restoreLocal()
    try {
      localStorage.removeItem(ROOT_KEY)
    } catch {
      /* ignore */
    }
    if (had && !silent) ui().toast('已关闭工作区')
    return true
  }

  async function reveal(): Promise<void> {
    const d = api()
    if (d && root.value) await d.workspace.reveal(root.value)
  }

  /* ---------------- 冲突 / 差异 ---------------- */

  let pendingConflictLoad: LoadExt | null = null

  function managedChangedPaths(load: LoadExt, diskMap: Map<string, string>): string[] {
    const changed = new Set<string>()
    const nextDigests = load.digests ?? {}
    if (Object.keys(baseDigests).length || Object.keys(nextDigests).length) {
      for (const p of new Set([...Object.keys(baseDigests), ...Object.keys(nextDigests)])) {
        if (!MANAGED_RE.test(p)) continue
        if ((baseDigests[p] ?? '') !== (nextDigests[p] ?? '')) changed.add(p)
      }
    }
    for (const [p, c] of diskMap) {
      if (lastContentByPath.get(p) !== c) changed.add(p)
    }
    for (const p of lastContentByPath.keys()) {
      if (!diskMap.has(p)) changed.add(p)
    }
    return [...changed]
  }

  function isOwnWriteDiskChange(changed: string[], diskMap: Map<string, string>): boolean {
    if (!changed.length) return false
    if (!lastWrittenContentByPath.size && !lastRemovedPaths.size) return false
    return changed.every((p) => {
      if (diskMap.has(p)) return lastWrittenContentByPath.get(p) === diskMap.get(p)
      return lastRemovedPaths.has(p)
    })
  }

  function buildConflictState(load: LoadExt, diskMap: Map<string, string>, diskChanged: string[]): WorkspaceConflictState {
    const { payload } = buildPayload()
    const localMap = new Map(lastContentByPath)
    for (const f of payload.files) localMap.set(f.path, f.content)
    for (const p of payload.remove ?? []) localMap.delete(p)
    const localFiles = new Set<string>([...payload.files.map((f) => f.path), ...(payload.remove ?? [])])
    const allPaths = new Set<string>([...localFiles, ...diskChanged, ...diskMap.keys(), ...lastContentByPath.keys()])
    const localChangedFiles: string[] = []
    const diskChangedFiles: string[] = []
    const fileDiffs: WorkspaceConflictFileDiff[] = []
    const fieldDiffs: { file: string; path: string; local: string; disk: string }[] = []
    for (const path of [...allPaths].sort()) {
      const localContent = localMap.get(path)
      const diskContent = diskMap.get(path)
      const differs = localContent !== diskContent
      const isLocal = localFiles.has(path) && differs
      const isDisk = diskChanged.includes(path) || differs
      if (isLocal) localChangedFiles.push(path)
      if (isDisk && differs) diskChangedFiles.push(path)
      if (!differs) continue
      const localOnly: string[] = []
      const diskOnly: string[] = []
      const changedFields: string[] = []
      const lp = localContent !== undefined ? parseJson(localContent) : { ok: false as const }
      const dp = diskContent !== undefined ? parseJson(diskContent) : { ok: false as const }
      if (lp.ok || dp.ok) {
        const diffs: { path: string; local: string; disk: string }[] = []
        diffJsonPaths(lp.ok ? lp.value : undefined, dp.ok ? dp.value : undefined, '', diffs, 12)
        for (const d of diffs) {
          if (fieldDiffs.length < 30) fieldDiffs.push({ file: path, ...d })
          changedFields.push(d.path)
          if (dp.ok && !lp.ok) diskOnly.push(d.path)
          else if (lp.ok && !dp.ok) localOnly.push(d.path)
        }
      }
      fileDiffs.push({ file: path, localOnly, diskOnly, changed: changedFields })
    }
    return {
      open: true,
      root: root.value || '',
      localChangedFiles,
      diskChangedFiles,
      fileDiffs,
      fieldDiffs,
      diskDigests: { ...load.digests },
    }
  }

  function cancelConflict(): void {
    if (!conflict.value) return
    conflict.value = { ...conflict.value, open: false }
    ui().closeModal()
    ui().toast('冲突尚未解决：自动保存已暂停，可在工作区面板继续处理')
  }

  function showConflictDialog(): void {
    if (!conflict.value) return
    conflict.value = { ...conflict.value, open: true }
    ui().openModal({
      title: '工作区文件冲突',
      component: WorkspaceConflictDialog,
      props: {
        conflict: conflict.value,
        onKeepLocal: () => void resolveConflict('keep-local'),
        onAdoptDisk: () => void resolveConflict('adopt-disk'),
        onSaveCopy: () => void resolveConflict('save-copy'),
        onCancel: () => cancelConflict(),
      },
    })
  }

  async function resolveConflict(choice: 'keep-local' | 'adopt-disk' | 'save-copy' | 'cancel'): Promise<boolean> {
    const cur = conflict.value
    if (!cur) return false
    if (choice === 'cancel') {
      cancelConflict()
      return false
    }
    if (choice === 'save-copy') {
      const saved = await saveCopy()
      if (!saved) return false
      // 另存副本成功后采用磁盘版本以解除冲突
      choice = 'adopt-disk'
    }
    ui().closeModal()
    if (choice === 'keep-local') {
      conflict.value = null
      pendingConflictLoad = null
      errors.value = []
      dirty.value = true
      forceNextSync = true
      const ok = await syncNow(true)
      if (ok) {
        forceNextSync = false
        ui().toast('已保留本地内容并覆盖磁盘文件')
      }
      return ok
    }
    // adopt-disk
    const load = pendingConflictLoad
    conflict.value = null
    pendingConflictLoad = null
    if (!load) {
      errors.value = ['缺少磁盘版本数据，无法采用磁盘内容']
      return false
    }
    const parsed = parseWorkspaceLoad(load)
    if (!parsed.ok) {
      errors.value = parsed.errors
      ui().toast('采用磁盘版本失败：' + parsed.errors.join('；'))
      pendingConflictLoad = load
      return false
    }
    writeUiState()
    await applyParsed(parsed.data)
    applyLoadBaseline(load, parsed.data)
    errors.value = []
    resetSeq()
    ui().toast('已采用磁盘版本')
    return true
  }

  /* ---------------- 写回 / 刷新 ---------------- */

  function scheduleSyncTimer(delay = 900): void {
    if (!root.value) return
    if (writeTimer) clearTimeout(writeTimer)
    writeTimer = setTimeout(() => {
      writeTimer = undefined
      void syncNow(false)
    }, delay)
  }

  function scheduleSync(): void {
    if (!root.value || status.value !== 'valid' || needsInit.value) return
    if (conflict.value) return
    markEdited()
    scheduleSyncTimer(900)
  }

  async function runSync(showError: boolean): Promise<boolean> {
    const d = api()
    const syncRoot = root.value
    const wsId = workspaceId.value
    const collId = activeCollectionId.value
    if (!d || !syncRoot || status.value !== 'valid') return false
    if (writeTimer) {
      clearTimeout(writeTimer)
      writeTimer = undefined
    }
    const seqAtStart = editSeq
    const { payload } = buildPayload({ forceAll: forceNextSync })
    const hasWork = payload.files.length > 0 || !!(payload.remove && payload.remove.length)
    if (!hasWork) {
      if (editSeq === seqAtStart && root.value === syncRoot && workspaceId.value === wsId) {
        persistedSeq = editSeq
        dirty.value = false
      }
      return true
    }
    syncing.value = true
    try {
      let res: SyncResultExt
      try {
        res = (await d.workspace.sync(syncRoot, payload)) as SyncResultExt
      } catch (err) {
        const msg = err instanceof Error ? err.message : '未知错误'
        // 旧目录 / 旧工作区回执不得改变新目录状态
        if (root.value === syncRoot && workspaceId.value === wsId) {
          lastSyncError.value = '写入工作区失败：' + msg
          if (showError) ui().toast(lastSyncError.value)
        }
        return false
      }
      if (root.value !== syncRoot || workspaceId.value !== wsId) return false
      const ok = res?.ok !== false && !(Array.isArray(res?.failed) && res.failed.length > 0)
      if (!ok) {
        const msg = res?.error || (res?.failed && res.failed.length ? res.failed.join('；') : '写入失败')
        lastSyncError.value = '写入工作区失败：' + msg
        if (res?.backup) lastBackup.value = res.backup
        if (showError) {
          ui().toast(
            lastSyncError.value + (res?.backup ? `（已保留备份：${res.backup}）` : ''),
          )
        }
        return false
      }
      for (const f of payload.files) {
        lastContentByPath.set(f.path, f.content)
        lastWrittenContentByPath.set(f.path, f.content)
        diskManagedPaths.add(f.path)
        lastRemovedPaths.delete(f.path)
      }
      for (const p of payload.remove ?? []) {
        lastContentByPath.delete(p)
        diskManagedPaths.delete(p)
        lastWrittenContentByPath.delete(p)
        lastRemovedPaths.add(p)
      }
      manifestUpdatedAt = payload.manifest.updatedAt || manifestUpdatedAt
      lastManifestMetaKey = metaKeyFor(name.value, collections.value, activeCollectionId.value)
      lastSyncAt.value = new Date().toLocaleTimeString()
      lastSyncError.value = ''
      forceNextSync = false
      if (res?.backup) lastBackup.value = res.backup
      if (editSeq === seqAtStart && activeCollectionId.value === collId) {
        persistedSeq = seqAtStart
        dirty.value = false
      } else {
        dirty.value = editSeq > persistedSeq
        if (dirty.value) scheduleSyncTimer(50)
      }
      return true
    } finally {
      syncing.value = false
    }
  }

  async function syncNow(showError = true): Promise<boolean> {
    const d = api()
    if (!d || !root.value) return false
    if (status.value !== 'valid' || needsInit.value) return false
    if (conflict.value) {
      if (showError) ui().toast('存在未解决的工作区文件冲突，请先处理冲突')
      return false
    }
    if (syncPromise) {
      pendingSyncAfter = true
      if (showError) ui().toast('正在写入工作区，完成后会自动继续保存')
      return false
    }
    syncPromise = runSync(showError).finally(() => {
      syncPromise = null
    })
    const ok = await syncPromise
    if (pendingSyncAfter) {
      pendingSyncAfter = false
      if (root.value && status.value === 'valid' && !conflict.value && editSeq > persistedSeq) {
        scheduleSyncTimer(0)
      }
    }
    return ok
  }

  async function flushPending(): Promise<boolean> {
    await nextTick()
    if (writeTimer) {
      clearTimeout(writeTimer)
      writeTimer = undefined
    }
    if (!root.value || status.value !== 'valid') return true
    if (conflict.value) return false
    let guard = 0
    while (guard++ < 4) {
      if (syncPromise) await syncPromise.catch(() => false)
      if (!dirty.value && editSeq <= persistedSeq && !syncPromise) return true
      if (syncPromise) continue
      const ok = await syncNow(false)
      if (!ok) {
        if (!dirty.value && editSeq <= persistedSeq) return true
        return false
      }
    }
    return !dirty.value && editSeq <= persistedSeq && !syncPromise
  }

  async function handleDiskLoad(load: LoadExt, notify: boolean): Promise<void> {
    if (!root.value || status.value !== 'valid') return
    const loadStatus = inferLoadStatus(load)
    if (loadStatus !== 'valid') {
      const list = load.errors?.length ? load.errors : [`工作区文件状态异常：${loadStatus}`]
      errors.value = list
      ui().toast('工作区文件异常，已保留当前内存内容：' + list[0])
      return
    }
    const diskMap = managedMapFromLoad(load)
    const changed = managedChangedPaths(load, diskMap)
    if (!changed.length) {
      if (load.digests) baseDigests = { ...load.digests }
      return
    }
    const parsed = parseWorkspaceLoad(load)
    if (!parsed.ok) {
      errors.value = parsed.errors
      if (notify) ui().toast('工作区文件损坏，已保留内存内容（可另存副本）：' + parsed.errors[0])
      return
    }
    // 自身写入回执：按 digest / 内容判断，而非盲目 500ms 忽略
    if (isOwnWriteDiskChange(changed, diskMap)) {
      for (const p of changed) {
        lastWrittenContentByPath.delete(p)
        lastRemovedPaths.delete(p)
      }
      lastContentByPath = diskMap
      diskManagedPaths = new Set(diskMap.keys())
      baseDigests = { ...load.digests }
      manifestUpdatedAt = parsed.data.manifest.updatedAt || manifestUpdatedAt
      errors.value = []
      if (editSeq > persistedSeq && !conflict.value) scheduleSyncTimer(50)
      return
    }
    const localDirty = editSeq > persistedSeq || dirty.value
    if (localDirty) {
      pendingConflictLoad = load
      conflict.value = buildConflictState(load, diskMap, changed)
      showConflictDialog()
      ui().toast('检测到外部文件变更且本地有未保存修改，请选择保留本地 / 采用磁盘 / 另存副本')
      return
    }
    // 无本地修改：快进采用磁盘内容
    writeUiState()
    name.value = parsed.data.manifest.name || name.value
    await applyParsed(parsed.data)
    applyLoadBaseline(load, parsed.data)
    errors.value = []
    resetSeq()
    if (notify) ui().toast('检测到工作区文件变更，已重新加载')
  }

  async function reloadFromDisk(notify = true): Promise<void> {
    const d = api()
    if (!d || !root.value || status.value !== 'valid') return
    if (syncPromise) {
      await syncPromise.catch(() => false)
      if (!root.value || status.value !== 'valid') return
    }
    let load: LoadExt
    try {
      const source = root.value
      load = (await d.workspace.load(source)) as LoadExt
      if (root.value !== source) return
    } catch (err) {
      errors.value = ['读取工作区外部变更失败：' + (err instanceof Error ? err.message : '未知错误')]
      return
    }
    if (!root.value) return
    await handleDiskLoad(load, notify)
  }

  /* ---------------- 多集合（F06 / F19） ---------------- */

  function uniqueCollectionId(baseName: string): string {
    const base = slugId(baseName)
    let id = base
    let n = 2
    while (collections.value.some((c) => c.id === id)) id = `${base}-${n++}`
    return id
  }

  function protectEnvListForWorkspace(list: Environment[]): Environment[] {
    return (Array.isArray(list) ? list : []).map((e, idx) => ({
      ...e,
      vars: Array.isArray(e.vars)
        ? e.vars.map((v) => {
            if (!v.secret || !v.value || isSecretRef(v.value) || isPlaceholderSecretValue(v.value))
              return { ...v }
            const key = secretKeyFor(['env', e.id || `idx-${idx}`, v.key])
            const ok = storeSecretSync(key, v.value)
            return { ...v, value: ok ? makeSecretRef(key) : v.value }
          })
        : [],
    }))
  }

  async function writeMultiCollectionFiles(
    files: DesktopWorkspaceFile[],
    remove: string[] | undefined,
    manifest: DesktopWorkspaceManifest,
  ): Promise<{ ok: boolean; error?: string }> {
    const d = api()
    if (!d || !root.value) return { ok: false, error: '未打开工作区' }
    let res: SyncResultExt
    try {
      res = (await d.workspace.sync(root.value, {
        // 目录条目来自深层 ref，Electron IPC 只接收可结构化克隆的普通对象。
        manifest: cloneJson(manifest),
        files,
        ...(remove && remove.length ? { remove } : {}),
      })) as SyncResultExt
    } catch (err) {
      return { ok: false, error: err instanceof Error ? err.message : '未知错误' }
    }
    const ok = res?.ok !== false && !(Array.isArray(res?.failed) && res.failed.length > 0)
    if (!ok) {
      return {
        ok: false,
        error: res?.error || (res?.failed && res.failed.length ? res.failed.join('；') : '写入失败'),
      }
    }
    for (const f of files) {
      lastContentByPath.set(f.path, f.content)
      lastWrittenContentByPath.set(f.path, f.content)
      diskManagedPaths.add(f.path)
    }
    for (const p of remove ?? []) {
      lastContentByPath.delete(p)
      diskManagedPaths.delete(p)
      lastWrittenContentByPath.delete(p)
      lastRemovedPaths.add(p)
    }
    manifestUpdatedAt = manifest.updatedAt || manifestUpdatedAt
    lastManifestMetaKey = metaKeyFor(name.value, collections.value, activeCollectionId.value)
    return { ok: true, error: res?.error }
  }

  async function switchCollection(id: string): Promise<boolean> {
    const d = api()
    if (!d || !root.value || status.value !== 'valid') return false
    if (!collections.value.some((c) => c.id === id)) {
      ui().toast('集合不存在：' + id)
      return false
    }
    if (id === activeCollectionId.value) return true
    if (conflict.value) {
      ui().toast('存在未解决的文件冲突，请先处理后再切换集合')
      return false
    }
    const flushed = await flushPending()
    if (!flushed) {
      ui().toast('当前集合有改动写入失败，已取消切换')
      return false
    }
    writeUiState()
    let load: LoadExt
    try {
      load = (await d.workspace.load(root.value)) as LoadExt
    } catch (err) {
      ui().toast('读取工作区失败：' + (err instanceof Error ? err.message : '未知错误'))
      return false
    }
    if (inferLoadStatus(load) !== 'valid') {
      errors.value = ['工作区当前状态异常，无法切换集合']
      ui().toast('无法切换集合：工作区文件异常')
      return false
    }
    const parsed = parseWorkspaceLoad(load, id)
    if (!parsed.ok) {
      errors.value = parsed.errors
      envInfo.value = {
        ...envInfo.value,
        corrupt: parsed.errors.some((e) => e.includes('环境')),
      }
      ui().toast(`无法切换到集合 ${id}：${parsed.errors.join('；')}`)
      return false
    }
    recordPreviousEnv()
    errors.value = []
    await applyParsed(parsed.data)
    applyLoadBaseline(load, parsed.data)
    ui().toast('已切换到集合 · ' + collectionDisplayName(id))
    // 把 activeCollectionId 写回清单（仅 manifest 发生变化）
    await syncNow(false)
    return true
  }

  async function createCollection(colName: string): Promise<string | null> {
    const d = api()
    if (!d || !root.value || status.value !== 'valid') {
      ui().toast('请先打开有效的工作区')
      return null
    }
    const trimmed = String(colName ?? '').trim()
    if (!trimmed) {
      ui().toast('请输入集合名称')
      return null
    }
    if (conflict.value) {
      ui().toast('存在未解决的文件冲突，请先处理')
      return null
    }
    const flushed = await flushPending()
    if (!flushed) {
      ui().toast('当前集合有改动写入失败，已取消新建')
      return null
    }
    writeUiState()
    const id = uniqueCollectionId(trimmed)
    const col = createCollectionConfig()
    col.name = trimmed
    col.description = ''
    const nowIso = new Date().toISOString()
    const cols = [...collections.value, { id, name: trimmed, description: '' }]
    const manifest: DesktopWorkspaceManifest = {
      schema: 'specferry.workspace',
      version: 2,
      name: name.value || displayWorkspaceName(root.value),
      activeCollectionId: id,
      collections: cols,
      updatedAt: nowIso,
    }
    const files: DesktopWorkspaceFile[] = [
      { path: MANIFEST_FILE, content: JSON.stringify(manifest, null, 2) },
      {
        path: `collections/${id}.json`,
        content: JSON.stringify(
          {
            kind: 'specferry.collection',
            version: 2,
            id,
            name: trimmed,
            collection: collectionSecretsToRefs(col, { scope: id }),
            apis: [],
          },
          null,
          2,
        ),
      },
      {
        path: `environments/${id}.json`,
        content: JSON.stringify(
          {
            kind: 'specferry.environments',
            version: 2,
            collectionId: id,
            envs: [],
            envIndex: 0,
          },
          null,
          2,
        ),
      },
    ]
    const globalVarsRuntime = cloneJson(project().globalVars)
    if (!lastContentByPath.has(GLOBAL_ENV_FILE)) {
      const envSnap = project().snapshotEnvs()
      files.push({
        path: GLOBAL_ENV_FILE,
        content: JSON.stringify(
          { kind: 'specferry.globals', version: 1, globalVars: envSnap.globalVars },
          null,
          2,
        ),
      })
    }
    const res = await writeMultiCollectionFiles(files, undefined, manifest)
    if (!res.ok) {
      ui().toast('新建集合失败：' + (res.error || '写入失败'))
      return null
    }
    recordPreviousEnv()
    collections.value = cols
    activeCollectionId.value = id
    name.value = manifest.name
    await applyParsed({
      manifest,
      collections: cols,
      activeId: id,
      collectionPath: `collections/${id}.json`,
      envPath: `environments/${id}.json`,
      envFile: `environments/${id}.json`,
      collection: col,
      items: [],
      envs: [],
      envIndex: 0,
      globalVars: globalVarsRuntime,
      envSource: 'collection',
    })
    lastManifestMetaKey = metaKeyFor(name.value, collections.value, activeCollectionId.value)
    ui().toast('已新建集合 · ' + trimmed)
    return id
  }

  async function renameCollection(id: string, newName: string): Promise<boolean> {
    const d = api()
    const trimmed = String(newName ?? '').trim()
    if (!trimmed) {
      ui().toast('集合名称不能为空')
      return false
    }
    const meta = collections.value.find((c) => c.id === id)
    if (!meta) {
      ui().toast('集合不存在')
      return false
    }
    if (meta.name === trimmed) return true
    if (!d || !root.value || status.value !== 'valid') {
      ui().toast('请先打开有效的工作区')
      return false
    }
    if (conflict.value) {
      ui().toast('存在未解决的文件冲突，请先处理')
      return false
    }
    if (id === activeCollectionId.value) {
      const flushed = await flushPending()
      if (!flushed) return false
      meta.name = trimmed
      apis().collection.name = trimmed
      markEdited()
      const ok = await syncNow(true)
      if (ok) ui().toast('已重命名集合 · ' + trimmed)
      return ok
    }
    // 非活动集合：直接修改该集合文件与清单（先确保本地改动已写入，避免并发写）
    const flushed = await flushPending()
    if (!flushed) {
      ui().toast('当前集合有改动写入失败，已取消重命名')
      return false
    }
    const cols = collections.value.map((c) => (c.id === id ? { ...c, name: trimmed } : { ...c }))
    const nowIso = new Date().toISOString()
    const manifest: DesktopWorkspaceManifest = {
      schema: 'specferry.workspace',
      version: 2,
      name: name.value || displayWorkspaceName(root.value),
      activeCollectionId: activeCollectionId.value,
      collections: cols,
      updatedAt: nowIso,
    }
    const files: DesktopWorkspaceFile[] = [
      { path: MANIFEST_FILE, content: JSON.stringify(manifest, null, 2) },
    ]
    const colPath = `collections/${id}.json`
    const oldRaw = lastContentByPath.get(colPath)
    if (oldRaw) {
      const parsedRaw = parseJson(oldRaw)
      if (parsedRaw.ok && isObject(parsedRaw.value)) {
        // spread 不继承 Record 索引签名，显式声明以保留 collection 等动态键
        const obj: Record<string, unknown> = { ...parsedRaw.value, name: trimmed }
        if (isObject(obj.collection)) obj.collection = { ...obj.collection, name: trimmed }
        files.push({ path: colPath, content: JSON.stringify(obj, null, 2) })
      }
    }
    const res = await writeMultiCollectionFiles(files, undefined, manifest)
    if (!res.ok) {
      ui().toast('重命名集合失败：' + (res.error || '写入失败'))
      return false
    }
    collections.value = cols
    lastManifestMetaKey = metaKeyFor(name.value, collections.value, activeCollectionId.value)
    ui().toast('已重命名集合 · ' + trimmed)
    return true
  }

  async function deleteCollection(id: string): Promise<boolean> {
    const d = api()
    if (!d || !root.value || status.value !== 'valid') return false
    if (collections.value.length <= 1) {
      ui().toast('至少保留一个集合')
      return false
    }
    if (!collections.value.some((c) => c.id === id)) return false
    if (conflict.value) {
      ui().toast('存在未解决的文件冲突，请先处理')
      return false
    }
    if (id === activeCollectionId.value) {
      const target = collections.value.find((c) => c.id !== id)
      if (!target) return false
      const ok = await switchCollection(target.id)
      if (!ok) return false
    } else {
      const flushed = await flushPending()
      if (!flushed) return false
    }
    const cols = collections.value.filter((c) => c.id !== id)
    const nowIso = new Date().toISOString()
    const manifest: DesktopWorkspaceManifest = {
      schema: 'specferry.workspace',
      version: 2,
      name: name.value || displayWorkspaceName(root.value),
      activeCollectionId: activeCollectionId.value,
      collections: cols,
      updatedAt: nowIso,
    }
    const files: DesktopWorkspaceFile[] = [
      { path: MANIFEST_FILE, content: JSON.stringify(manifest, null, 2) },
    ]
    const remove = [`collections/${id}.json`, `environments/${id}.json`]
    const res = await writeMultiCollectionFiles(files, remove, manifest)
    if (!res.ok) {
      ui().toast('删除集合失败：' + (res.error || '写入失败'))
      return false
    }
    collections.value = cols
    lastManifestMetaKey = metaKeyFor(name.value, collections.value, activeCollectionId.value)
    ui().toast('已删除集合')
    return true
  }

  function exportCollectionJson(id: string): Promise<string> {
    return collectionBundle(id, false)
  }

  // Only the dedicated local recovery flow preserves unsaved credentials.
  async function collectionBundle(id: string, recovery: boolean): Promise<string> {
    const targetId = id || activeCollectionId.value
    if (!targetId) return ''
    try {
      if (targetId === activeCollectionId.value) {
        const a = apis()
        const p = project()
        const snap = a.exportSnapshot()
        const envSnap = p.snapshotEnvs()
        const meta = collections.value.find((c) => c.id === targetId)
        return JSON.stringify(
          {
            kind: 'specferry.collection.bundle',
            version: 1,
            exportedAt: new Date().toISOString(),
            id: targetId,
            name: meta?.name || snap.collection.name || targetId,
            description: meta?.description || snap.collection.description || '',
            redacted: !recovery,
            collection: recovery ? collectionSecretsToRefs(snap.collection, { scope: targetId })
              : sanitizeCollectionConfigSeg(snap.collection, 'collection'),
            apis: recovery ? snap.items : sanitizeApisForShare(snap.items).apis,
            environments: {
              envs: recovery ? envSnap.envs : sanitizeEnvsForShare(envSnap.envs),
              envIndex: envSnap.envIndex,
            },
            globalVars: recovery ? envSnap.globalVars : sanitizeVariableRows(envSnap.globalVars),
          },
          null,
          2,
        )
      }
      const d = api()
      if (d && root.value) {
        const load = (await d.workspace.load(root.value)) as LoadExt
        const parsed = parseWorkspaceLoad(load, targetId)
        if (parsed.ok) {
          return JSON.stringify(
            {
              kind: 'specferry.collection.bundle',
              version: 1,
              exportedAt: new Date().toISOString(),
              id: targetId,
              name: parsed.data.collection.name || targetId,
              description: parsed.data.collection.description || '',
              redacted: true,
              collection: sanitizeCollectionConfigSeg(parsed.data.collection, 'collection'),
              apis: sanitizeApisForShare(parsed.data.items).apis,
              environments: { envs: sanitizeEnvsForShare(parsed.data.envs), envIndex: parsed.data.envIndex },
              globalVars: sanitizeVariableRows(parsed.data.globalVars),
            },
            null,
            2,
          )
        }
        ui().toast('导出集合失败：' + parsed.errors.join('；'))
        return ''
      }
    } catch (err) {
      ui().toast('导出集合失败：' + (err instanceof Error ? err.message : '未知错误'))
    }
    return ''
  }

  async function importCollectionJson(json: string): Promise<{ ok: boolean; id?: string; error?: string }> {
    const d = api()
    if (!d || !root.value || status.value !== 'valid') {
      const error = '请先打开有效的工作区'
      ui().toast(error)
      return { ok: false, error }
    }
    if (conflict.value) {
      const error = '存在未解决的文件冲突，请先处理'
      ui().toast(error)
      return { ok: false, error }
    }
    let obj: Record<string, unknown>
    try {
      const parsed = JSON.parse(String(json ?? ''))
      if (!isObject(parsed)) throw new Error('根节点应为对象')
      obj = parsed
    } catch (err) {
      const error = '集合 JSON 解析失败：' + (err instanceof Error ? err.message : '格式错误')
      ui().toast(error)
      return { ok: false, error }
    }
    const apisRaw = Array.isArray(obj.apis)
      ? obj.apis
      : isObject(obj.collection) && Array.isArray((obj.collection as { apis?: unknown }).apis)
        ? (obj.collection as { apis: unknown[] }).apis
        : null
    if (!apisRaw) {
      const error = '文件中缺少 apis 数组'
      ui().toast(error)
      return { ok: false, error }
    }
    const envWrap = isObject(obj.environments) ? (obj.environments as Record<string, unknown>) : null
    const envsRaw = envWrap && Array.isArray(envWrap.envs)
      ? envWrap.envs
      : Array.isArray(obj.envs)
        ? obj.envs
        : []
    const envIndexRaw = envWrap && typeof envWrap.envIndex === 'number'
      ? envWrap.envIndex
      : typeof obj.envIndex === 'number'
        ? obj.envIndex
        : 0
    const baseName =
      (typeof obj.name === 'string' && obj.name.trim()) ||
      (isObject(obj.collection) && typeof obj.collection.name === 'string' && obj.collection.name) ||
      '导入集合'
    const colCfg = normalizeCollectionConfig(
      isObject(obj.collection)
        ? ({ ...(obj.collection as Record<string, unknown>), apis: undefined } as unknown as Partial<CollectionConfig>)
        : undefined,
    )
    colCfg.name = baseName
    const id = uniqueCollectionId(baseName)
    const flushed = await flushPending()
    if (!flushed) {
      const error = '当前集合有改动写入失败，已取消导入'
      ui().toast(error)
      return { ok: false, error }
    }
    const protectedApis = cloneJson(apisRaw)
    const cols = [...collections.value, { id, name: baseName, description: colCfg.description || '' }]
    const nowIso = new Date().toISOString()
    const manifest: DesktopWorkspaceManifest = {
      schema: 'specferry.workspace',
      version: 2,
      name: name.value || displayWorkspaceName(root.value),
      activeCollectionId: activeCollectionId.value,
      collections: cols,
      updatedAt: nowIso,
    }
    const envs = protectEnvListForWorkspace(envsRaw as Environment[])
    const files: DesktopWorkspaceFile[] = [
      { path: MANIFEST_FILE, content: JSON.stringify(manifest, null, 2) },
      {
        path: `collections/${id}.json`,
        content: JSON.stringify(
          {
            kind: 'specferry.collection',
            version: 2,
            id,
            name: baseName,
            collection: collectionSecretsToRefs(colCfg, { scope: id }),
            apis: protectedApis,
          },
          null,
          2,
        ),
      },
      {
        path: `environments/${id}.json`,
        content: JSON.stringify(
          {
            kind: 'specferry.environments',
            version: 2,
            collectionId: id,
            envs,
            envIndex: envIndexRaw,
          },
          null,
          2,
        ),
      },
    ]
    const res = await writeMultiCollectionFiles(files, undefined, manifest)
    if (!res.ok) {
      const error = res.error || '写入失败'
      ui().toast('导入集合失败：' + error)
      return { ok: false, error }
    }
    collections.value = cols
    lastManifestMetaKey = metaKeyFor(name.value, collections.value, activeCollectionId.value)
    ui().toast('已导入集合 · ' + baseName)
    return { ok: true, id }
  }

  async function checkCrossCollectionRefs(): Promise<string[]> {
    const d = api()
    if (!d || !root.value) return []
    const warnings: string[] = []
    try {
      const load = (await d.workspace.load(root.value)) as LoadExt
      const files = managedMapFromLoad(load)
      const modelsStore = useModels()
      const modelIds = new Set(modelsStore.models.map((m) => m.id))
      const apiIdsByCollection = new Map<string, Set<string>>()
      const exampleOwner = new Map<string, string[]>()
      const allApiIds = new Set<string>()
      const inspectCollection = (cid: string, cname: string, items: unknown[]): void => {
        const ids = new Set<string>()
        for (const raw of items) {
          if (!isObject(raw)) continue
          const it = raw as Record<string, unknown>
          const apiName = typeof it.name === 'string' ? it.name : '未命名接口'
          if (typeof it.id === 'string' && it.id) ids.add(it.id)
          const refs = it.modelRefs
          if (isObject(refs)) {
            const list: string[] = []
            if (typeof refs.request === 'string' && refs.request) list.push(refs.request)
            if (isObject(refs.responses)) {
              for (const v of Object.values(refs.responses)) if (typeof v === 'string' && v) list.push(v)
            }
            for (const m of list) {
              if (!modelIds.has(m)) {
                warnings.push(`集合「${cname}」接口「${apiName}」引用了不存在的模型：${m}`)
              }
            }
          }
          const exs = it.examples
          if (Array.isArray(exs)) {
            const idsHere = new Set<string>()
            for (const ex of exs) {
              if (isObject(ex) && typeof ex.id === 'string' && ex.id) {
                const owners = exampleOwner.get(ex.id) || []
                if (!owners.includes(cname)) owners.push(cname)
                exampleOwner.set(ex.id, owners)
                idsHere.add(ex.id)
              }
            }
            if (typeof it.defaultExampleId === 'string' && it.defaultExampleId && !idsHere.has(it.defaultExampleId)) {
              warnings.push(`集合「${cname}」接口「${apiName}」的默认示例不存在：${it.defaultExampleId}`)
            }
          }
        }
        apiIdsByCollection.set(cid, ids)
        for (const x of ids) allApiIds.add(x)
      }
      for (const c of collections.value) {
        if (c.id === activeCollectionId.value) {
          const snap = apis().exportSnapshot()
          inspectCollection(c.id, c.name, snap.items)
          continue
        }
        const raw = files.get(`collections/${c.id}.json`)
        if (!raw) continue
        const p = parseJson(raw)
        if (p.ok && isObject(p.value) && Array.isArray((p.value as { apis?: unknown }).apis)) {
          inspectCollection(c.id, c.name, (p.value as { apis: unknown[] }).apis)
        }
      }
      for (const [exId, owners] of exampleOwner) {
        if (owners.length > 1) {
          warnings.push(`示例 ID「${exId}」在多个集合中重复：${owners.join('、')}`)
        }
      }
      try {
        const sc = useScenarios()
        for (const scenario of sc.scenarios) {
          for (const step of scenario.steps) {
            if (step.apiId && !allApiIds.has(step.apiId)) {
              warnings.push(`场景「${scenario.name}」引用的接口在当前集合工作区中不存在：${step.apiId}`)
            }
          }
        }
      } catch {
        /* ignore */
      }
    } catch {
      /* ignore */
    }
    return [...new Set(warnings)]
  }

  /* ---------------- 环境复用 / 另存副本 ---------------- */

  async function reusePreviousEnv(): Promise<boolean> {
    const snap = previousEnvSnapshot.value
    if (!snap) {
      ui().toast('没有可复用的上一环境配置')
      return false
    }
    const p = project()
    p.restoreEnvs(cloneJson(snap.envs), snap.envIndex)
    p.setGlobalVars(cloneJson(snap.globalVars))
    await p.hydrateSecrets()
    previousEnvSnapshot.value = null
    if (root.value && status.value === 'valid') {
      markEdited()
      const ok = await flushPending()
      ui().toast(ok ? '已复用切换前的环境配置并写入工作区' : '已复用切换前的环境配置（写入失败，已保留改动）')
      return ok
    }
    ui().toast('已复用切换前的环境配置')
    return true
  }

  async function saveCopy(): Promise<boolean> {
    const content = await collectionBundle(activeCollectionId.value, true)
    if (!content) return false
    const base = slugId(collectionDisplayName(activeCollectionId.value) || 'collection')
    const defaultName = `${base}-copy-${new Date().toISOString().slice(0, 10)}.json`
    const d = api()
    try {
      if (d) {
        const path = await d.fs.saveAs(defaultName, content)
        if (!path) return false
        ui().toast('已另存副本 · ' + path)
        return true
      }
      project().downloadFile(defaultName, content)
      ui().toast('已另存副本')
      return true
    } catch (err) {
      ui().toast('另存副本失败：' + (err instanceof Error ? err.message : '未知错误'))
      return false
    }
  }

  /* ---------------- 修复 / 清理错误预览 ---------------- */

  function clearPreviewError(): void {
    readOnlyPreview.value = false
    previewTarget.value = null
    errors.value = []
  }

  /* ---------------- 初始化 / 自动同步 ---------------- */

  let autoSyncStarted = false

  async function init(): Promise<void> {
    if (bootstrapped) return
    bootstrapped = true
    const d = api()
    if (!d) return
    try {
      recent.value = await d.workspace.recent()
    } catch {
      recent.value = []
    }
    let last: string | null = null
    try {
      last = localStorage.getItem(ROOT_KEY)
    } catch {
      last = null
    }
    if (last && !root.value && recent.value.includes(last)) {
      await open(last, { authorize: true })
    }
  }

  function startAutoSync(): void {
    if (autoSyncStarted) return
    autoSyncStarted = true
    const a = apis()
    const p = project()
    const stop1 = watch(
      [() => a.items, () => a.collection, () => p.envs, () => p.envIndex, () => p.globalVars],
      () => {
        if (applyingRemote) return
        if (!root.value || status.value !== 'valid' || needsInit.value) return
        if (conflict.value) return
        scheduleSync()
      },
      { deep: true },
    )
    const stop2 = watch(
      [
        () => a.current,
        () => a.opened,
        () => a.closed,
        () => a.stars,
        () => a.historyList,
        () => a.items.map((x) => (x.scratch ? null : x.id)),
      ],
      () => {
        if (applyingRemote || !root.value || status.value !== 'valid' || !activeCollectionId.value)
          return
        writeUiState()
      },
      { deep: true },
    )
    watchStoppers.push(stop1, stop2)
    const desktop = api()
    const offClose = desktop?.workspace.onCloseRequest?.(async (action, start) => {
      document.body.inert = action !== 'cancel'
      await nextTick()
      const scope = () => JSON.stringify([root.value, workspaceId.value, activeCollectionId.value])
      const workspace = scope()
      const seq = editSeq
      start({ workspace, seq })
      let ok = false
      if (action === 'copy' && root.value) {
        const { payload } = buildPayload({ forceAll: true })
        const path = await desktop.fs.saveAs(
          'specferry-recovery.json',
          JSON.stringify(payload, null, 2),
        )
        ok = !!path && editSeq === seq
      } else if (action === 'flush') {
        // 手动保存的成功回调可能刚刚转正快捷请求，再等 Vue 调度并排空新批次。
        for (let round = 0; round < 4 && workspace === scope(); round++) {
          if (!(await flushPending())) break
          await nextTick()
          ok = !dirty.value && !syncing.value && !conflict.value && editSeq <= persistedSeq
          if (ok) break
        }
      }
      return {
        ok: ok && workspace === scope(),
        workspace,
        seq: editSeq,
        persisted: action === 'copy' ? seq : persistedSeq,
      }
    })
    if (offClose) watchStoppers.push(offClose)
    if (!offClose && !beforeUnloadBound && typeof window !== 'undefined') {
      beforeUnloadBound = true
      const onUnload = (): void => {
        if (root.value && status.value === 'valid' && (dirty.value || editSeq > persistedSeq)) {
          void flushPending()
        }
      }
      window.addEventListener('beforeunload', onUnload)
      window.addEventListener('pagehide', onUnload)
      watchStoppers.push(() => {
        window.removeEventListener('beforeunload', onUnload)
        window.removeEventListener('pagehide', onUnload)
      })
    }
  }

  return {
    // 状态
    root,
    name,
    recent,
    syncing,
    lastSyncAt,
    lastSyncError,
    lastBackup,
    dirty,
    ready,
    status,
    errors,
    needsInit,
    readOnlyPreview,
    collections,
    activeCollectionId,
    conflict,
    pendingFlush,
    workspaceId,
    previewTarget,
    envFile,
    envInfo,
    envSource,
    previousEnvSnapshot,
    hasPreviousEnv,
    initializing,
    collectionMissingRefs,
    // 生命周期
    init,
    startAutoSync,
    open,
    initializeEmpty,
    close,
    reveal,
    syncNow,
    flushPending,
    reloadFromDisk,
    // 冲突
    resolveConflict,
    showConflictDialog,
    cancelConflict,
    // 多集合
    switchCollection,
    createCollection,
    renameCollection,
    deleteCollection,
    exportCollectionJson,
    importCollectionJson,
    checkCrossCollectionRefs,
    // 其他
    reusePreviousEnv,
    saveCopy,
    clearPreviewError,
  }
})

export default useWorkspace
