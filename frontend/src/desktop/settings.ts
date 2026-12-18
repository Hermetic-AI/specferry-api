/**
 * 桌面端网络 / Mock 设置（本地持久化，模块级单例 reactive）。
 * 网页端不生效；桌面执行器 native.ts 从这里读取代理 / TLS / 证书配置。
 *
 * F02 / D04：
 * - `pfxPassword` 不再随 `desktop.net.v1` 写 localStorage；运行时值保留在内存。
 * - 旧版本地存储中的明文 pfxPassword 启动时立即从 localStorage 清除，
 *   尝试迁入系统 safeStorage（桌面可用时）；不可用则仅本次会话内存使用（sessionOnly）。
 * - 绝不把 pfxPassword 写回 localStorage；resetDesktopSettings 同时清理内存与 safeStorage。
 */
import { reactive, watch } from 'vue'
import { loadLocal, saveState } from '@/storage/persist'
import { desktopApi } from '@/desktop'
import {
  getCachedSecret,
  initSecrets,
  refreshSecretsAvailability,
  removeSecret,
  secretsAvailable,
  storeSecret,
} from '@/secrets'

export interface DesktopNetSettings {
  /** 代理地址，如 http://127.0.0.1:7890 */
  proxyUrl: string
  /** 校验 TLS 证书（关闭 = 仅调试用，界面会给出警示） */
  rejectUnauthorized: boolean
  /** 默认超时（毫秒） */
  timeoutMs: number
  /** 自定义 CA PEM 文件路径（桌面端读取） */
  caPath: string
  /** 客户端证书 PEM/PFX 路径（mTLS） */
  certPath: string
  /** 客户端私钥 PEM 路径 */
  keyPath: string
  /** PFX 路径 */
  pfxPath: string
  /** PFX 密码（运行时内存值；落盘只走系统安全密钥存储，绝不写 localStorage） */
  pfxPassword: string
  /** 本地 Mock 服务端口与默认延迟 */
  mockPort: number
  /** 最近打开的工作区路径 */
  recentWorkspaces: string[]
}

export interface PfxSecretState {
  /** safeStorage 是否可用（null = 尚未探测） */
  available: boolean | null
  /** 密码是否已持久化到系统安全密钥存储 */
  persisted: boolean
  /** 是否仅为本次会话内存保存（未持久化 / 降级） */
  sessionOnly: boolean
}

export const PFX_PASSWORD_SECRET_KEY = 'desktop.net.pfxPassword'

const DEFAULTS: DesktopNetSettings = {
  proxyUrl: '',
  rejectUnauthorized: true,
  timeoutMs: 60_000,
  caPath: '',
  certPath: '',
  keyPath: '',
  pfxPath: '',
  pfxPassword: '',
  mockPort: 4010,
  recentWorkspaces: [],
}

const SETTINGS_KEY = 'desktop.net.v1'

const stored = loadLocal<Partial<DesktopNetSettings>>(SETTINGS_KEY, () => ({}))
const legacyPfx =
  typeof (stored as Record<string, unknown>).pfxPassword === 'string'
    ? String((stored as Record<string, unknown>).pfxPassword)
    : ''
const hadStoredPfxField = Object.prototype.hasOwnProperty.call(stored, 'pfxPassword')

/** 构造初始状态：忽略旧持久化中的 pfxPassword（改由内存 + safeStorage 承载） */
function buildInitial(): DesktopNetSettings {
  const init: DesktopNetSettings = { ...DEFAULTS }
  const src = stored as Record<string, unknown>
  for (const key of Object.keys(DEFAULTS) as (keyof DesktopNetSettings)[]) {
    if (key === 'pfxPassword') continue
    const v = src[key]
    if (v === undefined) continue
    ;(init as unknown as Record<string, unknown>)[key] = v
  }
  init.pfxPassword = legacyPfx
  if (Array.isArray(src.recentWorkspaces)) {
    init.recentWorkspaces = (src.recentWorkspaces as unknown[]).filter(
      (x): x is string => typeof x === 'string',
    )
  }
  return init
}

export const desktopSettings = reactive<DesktopNetSettings>(buildInitial())

export const pfxSecretState = reactive<PfxSecretState>({
  available: null,
  persisted: false,
  sessionOnly: !!legacyPfx,
})

/** 序列化安全字段：显式剔除 pfxPassword（绝不落 localStorage） */
function serializeDesktopSettings(): Omit<DesktopNetSettings, 'pfxPassword'> {
  return {
    proxyUrl: desktopSettings.proxyUrl,
    rejectUnauthorized: desktopSettings.rejectUnauthorized,
    timeoutMs: desktopSettings.timeoutMs,
    caPath: desktopSettings.caPath,
    certPath: desktopSettings.certPath,
    keyPath: desktopSettings.keyPath,
    pfxPath: desktopSettings.pfxPath,
    mockPort: desktopSettings.mockPort,
    recentWorkspaces: [...desktopSettings.recentWorkspaces],
  }
}

function persistSanitized(): void {
  saveState(SETTINGS_KEY, serializeDesktopSettings())
}

// 启动即清除旧 localStorage 中的明文 pfxPassword（值保留在运行时内存，随后尝试迁入 safeStorage）
if (legacyPfx || hadStoredPfxField) persistSanitized()

// 其余字段变化自动持久化（序列化始终排除 pfxPassword）
watch(
  desktopSettings,
  () => {
    persistSanitized()
  },
  { deep: true },
)

let initPromise: Promise<void> | null = null

/** 初始化 PFX 密钥状态：探测 safeStorage、迁移旧明文、读取已保存密码到内存 */
function initPfxSecrets(): Promise<void> {
  if (initPromise) return initPromise
  initPromise = (async () => {
    const d = desktopApi()
    if (!d) {
      pfxSecretState.available = false
      if (legacyPfx) {
        pfxSecretState.sessionOnly = true
        pfxSecretState.persisted = false
        persistSanitized()
      }
      return
    }
    let available = false
    try {
      available = await secretsAvailable()
    } catch {
      available = false
    }
    pfxSecretState.available = available

    if (legacyPfx) {
      if (available) {
        let ok = false
        try {
          ok = await storeSecret(PFX_PASSWORD_SECRET_KEY, legacyPfx)
        } catch {
          ok = false
        }
        if (ok) {
          persistSanitized()
          pfxSecretState.persisted = true
          pfxSecretState.sessionOnly = false
          return
        }
      }
      // safeStorage 不可用或写入失败：明文不落盘，仅本次会话内存
      persistSanitized()
      pfxSecretState.persisted = false
      pfxSecretState.sessionOnly = true
      return
    }

    if (available) {
      try {
        await initSecrets([PFX_PASSWORD_SECRET_KEY])
      } catch {
        /* 容错 */
      }
      const cached = getCachedSecret(PFX_PASSWORD_SECRET_KEY)
      if (typeof cached === 'string' && cached) {
        desktopSettings.pfxPassword = cached
        pfxSecretState.persisted = true
        pfxSecretState.sessionOnly = false
      }
    }
    if (hadStoredPfxField) persistSanitized()
  })()
  return initPromise
}

// 模块加载即启动探测 / 迁移（与设置页渲染并行）
void initPfxSecrets()

/** 从 safeStorage 读取 PFX 密码（兼容旧明文迁移）；不可用时返回本次会话内存值 */
export async function loadPfxPassword(): Promise<string> {
  await initPfxSecrets()
  const d = desktopApi()
  if (d) {
    let available = false
    try {
      available = await secretsAvailable()
    } catch {
      available = false
    }
    pfxSecretState.available = available
    if (available) {
      try {
        await initSecrets([PFX_PASSWORD_SECRET_KEY])
      } catch {
        /* 容错 */
      }
      const cached = getCachedSecret(PFX_PASSWORD_SECRET_KEY)
      if (typeof cached === 'string') {
        if (cached) {
          desktopSettings.pfxPassword = cached
          pfxSecretState.persisted = true
          pfxSecretState.sessionOnly = false
        }
        return cached
      }
    }
  }
  if (desktopSettings.pfxPassword) {
    pfxSecretState.persisted = false
    pfxSecretState.sessionOnly = true
  }
  return desktopSettings.pfxPassword || ''
}

/**
 * 设置 PFX 密码：
 * - 始终只更新运行时内存；绝不写 localStorage
 * - persist=true（默认）且 safeStorage 可用时写入并返回 persisted:true
 * - 不可用时仅本次会话内存（persisted:false，sessionOnly:true）；请求持久化时 ok:false + error
 */
export async function setPfxPassword(
  value: string,
  opts?: { persist?: boolean },
): Promise<{ ok: boolean; persisted: boolean; error?: string }> {
  const persist = opts?.persist !== false
  const val = typeof value === 'string' ? value : ''
  desktopSettings.pfxPassword = val
  persistSanitized()

  if (!val) {
    await removeSecret(PFX_PASSWORD_SECRET_KEY)
    pfxSecretState.persisted = false
    pfxSecretState.sessionOnly = false
    return { ok: true, persisted: false }
  }

  if (!persist) {
    pfxSecretState.persisted = false
    pfxSecretState.sessionOnly = true
    return { ok: true, persisted: false }
  }

  let available = false
  if (desktopApi()) {
    try {
      available = await refreshSecretsAvailability()
    } catch {
      available = false
    }
  }
  pfxSecretState.available = available
  if (!available) {
    pfxSecretState.persisted = false
    pfxSecretState.sessionOnly = true
    return {
      ok: false,
      persisted: false,
      error: '系统安全密钥存储不可用，PFX 密码仅在本次会话内存中使用（未写入本地存储）',
    }
  }

  let ok = false
  try {
    ok = await storeSecret(PFX_PASSWORD_SECRET_KEY, val)
  } catch {
    ok = false
  }
  pfxSecretState.persisted = ok
  pfxSecretState.sessionOnly = !ok
  if (!ok) {
    return {
      ok: false,
      persisted: false,
      error: '写入系统安全密钥存储失败，PFX 密码仅在本次会话内存中使用（未写入本地存储）',
    }
  }
  return { ok: true, persisted: true }
}

/** 恢复默认设置：同时清空运行时 pfxPassword 与 safeStorage 中的密码 */
export function resetDesktopSettings(): void {
  Object.assign(desktopSettings, DEFAULTS)
  pfxSecretState.persisted = false
  pfxSecretState.sessionOnly = false
  void removeSecret(PFX_PASSWORD_SECRET_KEY)
  persistSanitized()
}
