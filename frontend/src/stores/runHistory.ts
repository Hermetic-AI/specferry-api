/**
 * 运行历史（P1·11）：自动化测试每次运行落本机，按作用域保留最近 50 次。
 * - 纯函数模块（不用 pinia）：四个入口各自打开 db 连接，互不共享状态
 * - 主后端 IndexedDB：库 specferry / 仓库 runHistory（keyPath id，索引 scopeKey 与 scopeKey,at），
 *   按 scopeKey 只保留最近 50 条（按 at 排序，多余的删）
 * - IndexedDB 不可用（隐私模式 / 打开失败 / 读写异常）时降级 localStorage：
 *   键 specferry.runHistory.v1:<scopeKey>，值为 JSON 数组；两种后端兼容读取
 *   （读的时候 IndexedDB 为空 / 查不到，则再查 localStorage）
 * - 任何异常都不抛出（静默降级，console.warn 一次即可）
 */

export interface RunHistoryRow {
  stepId?: string
  apiId: string
  name: string
  method: string
  outcome: 'passed' | 'failed' | 'error' | 'skipped' | 'cancelled' | 'notRun' | 'simulated'
  status: number
  elapsed: number
  dataRow?: number
  dataRowId?: string
  iteration: number
  attempt: number
  error?: string
  assertPass: number
  assertTotal: number
}

export interface RunHistoryCounts {
  total: number
  executed: number
  passed: number
  failed: number
  errors: number
  skipped: number
  cancelled: number
  notRun: number
  simulated: number
}

export interface RunHistoryEntry {
  /** 报告 id（同 id 重复写入则覆盖） */
  id: string
  /** 作用域（项目/集合） */
  scopeKey: string
  planName: string
  kind: 'collection' | 'scenario'
  /** ISO 完成时间 */
  at: string
  envName: string
  mode: string
  modeLabel: string
  executor: string
  durationMs: number
  stopped: boolean
  haltedBy?: string
  counts: RunHistoryCounts
  rows: RunHistoryRow[]
}

/** 独立数据库，避免与 storage/idb.ts 的 specferry 库版本互相牵制 */
const DB_NAME = 'specferry-history'
const DB_VERSION = 1
const STORE = 'runHistory'
const LS_PREFIX = 'specferry.runHistory.v1:'
const MAX_PER_SCOPE = 50
const OPEN_TIMEOUT_MS = 3000

let warned = false
/** 静默降级只告警一次，避免刷屏 */
function warnOnce(message: string): void {
  if (warned) return
  warned = true
  console.warn('[runHistory] ' + message)
}

/** 按 at（ISO 完成时间）倒序比较；解析失败按 0 处理 */
function byAtDesc(a: RunHistoryEntry, b: RunHistoryEntry): number {
  return (Date.parse(b.at) || 0) - (Date.parse(a.at) || 0)
}

// ---------------------------------------------------------------------------
// IndexedDB（每次调用独立打开连接，失败返回 null 由调用方降级）
// ---------------------------------------------------------------------------

function openDb(): Promise<IDBDatabase | null> {
  return new Promise((resolve) => {
    if (typeof indexedDB === 'undefined') {
      resolve(null)
      return
    }
    let settled = false
    const done = (db: IDBDatabase | null): void => {
      if (settled) {
        // 超时后才 success 的连接直接关闭，避免泄漏
        try {
          db?.close()
        } catch {
          /* ignore */
        }
        return
      }
      settled = true
      resolve(db)
    }
    const timer = setTimeout(() => done(null), OPEN_TIMEOUT_MS)
    let req: IDBOpenDBRequest
    try {
      req = indexedDB.open(DB_NAME, DB_VERSION)
    } catch {
      clearTimeout(timer)
      done(null)
      return
    }
    req.onupgradeneeded = () => {
      try {
        const db = req.result
        if (!db.objectStoreNames.contains(STORE)) {
          const os = db.createObjectStore(STORE, { keyPath: 'id' })
          os.createIndex('scopeKey', 'scopeKey')
          os.createIndex('scopeKey,at', ['scopeKey', 'at'])
        }
      } catch {
        /* ignore */
      }
    }
    req.onsuccess = () => {
      clearTimeout(timer)
      done(req.result)
    }
    req.onerror = () => {
      clearTimeout(timer)
      done(null)
    }
    req.onblocked = () => {
      clearTimeout(timer)
      done(null)
    }
  })
}

/** 写入 + 按 scopeKey 裁剪到最近 50 条；tx 中途失败返回 false（整体回滚，调用方降级） */
function putAndTrim(db: IDBDatabase, entry: RunHistoryEntry): Promise<boolean> {
  return new Promise((resolve) => {
    try {
      const tx = db.transaction(STORE, 'readwrite')
      const os = tx.objectStore(STORE)
      os.put(entry)
      const req = os.index('scopeKey').getAll(IDBKeyRange.only(entry.scopeKey))
      req.onsuccess = () => {
        try {
          const list = ((req.result as RunHistoryEntry[]) ?? []).sort(byAtDesc)
          for (let i = MAX_PER_SCOPE; i < list.length; i++) os.delete(list[i]!.id)
        } catch {
          /* ignore */
        }
      }
      tx.oncomplete = () => resolve(true)
      tx.onabort = () => resolve(false)
      tx.onerror = () => resolve(false)
    } catch {
      resolve(false)
    }
  })
}

function getAllByScope(db: IDBDatabase, scopeKey: string): Promise<RunHistoryEntry[]> {
  return new Promise((resolve, reject) => {
    try {
      const tx = db.transaction(STORE, 'readonly')
      const req = tx.objectStore(STORE).index('scopeKey').getAll(IDBKeyRange.only(scopeKey))
      req.onsuccess = () => resolve((req.result as RunHistoryEntry[]) ?? [])
      req.onerror = () => reject(req.error)
      tx.onabort = () => reject(tx.error)
    } catch (error) {
      reject(error)
    }
  })
}

function getById(db: IDBDatabase, id: string): Promise<RunHistoryEntry | undefined> {
  return new Promise((resolve, reject) => {
    try {
      const tx = db.transaction(STORE, 'readonly')
      const req = tx.objectStore(STORE).get(id)
      req.onsuccess = () => resolve(req.result as RunHistoryEntry | undefined)
      req.onerror = () => reject(req.error)
      tx.onabort = () => reject(tx.error)
    } catch (error) {
      reject(error)
    }
  })
}

function deleteByScope(db: IDBDatabase, scopeKey: string): Promise<void> {
  return new Promise((resolve) => {
    try {
      const tx = db.transaction(STORE, 'readwrite')
      const os = tx.objectStore(STORE)
      const req = os.index('scopeKey').getAll(IDBKeyRange.only(scopeKey))
      req.onsuccess = () => {
        try {
          for (const row of (req.result as RunHistoryEntry[]) ?? []) os.delete(row.id)
        } catch {
          /* ignore */
        }
      }
      tx.oncomplete = () => resolve()
      tx.onabort = () => resolve()
      tx.onerror = () => resolve()
    } catch {
      resolve()
    }
  })
}

// ---------------------------------------------------------------------------
// localStorage 降级（键 specferry.runHistory.v1:<scopeKey>，JSON 数组）
// ---------------------------------------------------------------------------

function lsKey(scopeKey: string): string {
  return LS_PREFIX + scopeKey
}

function lsRead(scopeKey: string): RunHistoryEntry[] {
  try {
    const raw = localStorage.getItem(lsKey(scopeKey))
    if (!raw) return []
    const parsed: unknown = JSON.parse(raw)
    if (!Array.isArray(parsed)) return []
    return parsed.filter(
      (x): x is RunHistoryEntry => !!x && typeof x === 'object' && typeof (x as RunHistoryEntry).id === 'string',
    )
  } catch {
    return []
  }
}

function lsWrite(scopeKey: string, list: RunHistoryEntry[]): boolean {
  try {
    localStorage.setItem(lsKey(scopeKey), JSON.stringify(list))
    return true
  } catch {
    warnOnce('运行历史写入失败：IndexedDB 与 localStorage 均不可用')
    return false
  }
}

/** 跨作用域按 id 查找（getRunHistory 没有 scopeKey，扫前缀键兜底） */
function lsFindById(id: string): RunHistoryEntry | undefined {
  try {
    for (let i = 0; i < localStorage.length; i++) {
      const key = localStorage.key(i)
      if (!key || !key.startsWith(LS_PREFIX)) continue
      const hit = lsRead(key.slice(LS_PREFIX.length)).find((x) => x.id === id)
      if (hit) return hit
    }
  } catch {
    /* ignore */
  }
  return undefined
}

// ---------------------------------------------------------------------------
// 对外入口（全部不抛异常）
// ---------------------------------------------------------------------------

/** 写入一条运行历史（同 id 覆盖），并把该作用域裁剪到最近 50 条 */
export async function appendRunHistory(entry: RunHistoryEntry): Promise<void> {
  try {
    const db = await openDb()
    if (db) {
      const ok = await putAndTrim(db, entry)
      try {
        db.close()
      } catch {
        /* ignore */
      }
      if (ok) return
    }
  } catch {
    /* ignore → 降级 */
  }
  // IndexedDB 不可用 / 写入失败 → localStorage（同样覆盖同 id 并裁剪 50 条）
  warnOnce('IndexedDB 不可用，运行历史已降级保存到 localStorage')
  const list = lsRead(entry.scopeKey)
  const next = [...list.filter((x) => x.id !== entry.id), entry].sort(byAtDesc).slice(0, MAX_PER_SCOPE)
  lsWrite(entry.scopeKey, next)
}

/** 按作用域列出运行历史（at 倒序，默认最多 50 条）；IndexedDB 为空则再查 localStorage */
export async function listRunHistory(scopeKey: string, limit = 50): Promise<RunHistoryEntry[]> {
  try {
    const db = await openDb()
    if (db) {
      const list = await getAllByScope(db, scopeKey)
      try {
        db.close()
      } catch {
        /* ignore */
      }
      if (list.length) return list.sort(byAtDesc).slice(0, Math.max(0, limit))
    }
  } catch {
    /* ignore → 读 localStorage */
  }
  return lsRead(scopeKey)
    .sort(byAtDesc)
    .slice(0, Math.max(0, limit))
}

/** 按报告 id 取单条；IndexedDB 查不到（或不可用）则扫 localStorage 兜底 */
export async function getRunHistory(id: string): Promise<RunHistoryEntry | undefined> {
  try {
    const db = await openDb()
    if (db) {
      const hit = await getById(db, id)
      try {
        db.close()
      } catch {
        /* ignore */
      }
      if (hit) return hit
    }
  } catch {
    /* ignore → 读 localStorage */
  }
  return lsFindById(id)
}

/** 清除该作用域的运行历史（IndexedDB 与 localStorage 两种后端都清） */
export async function clearRunHistory(scopeKey: string): Promise<void> {
  try {
    const db = await openDb()
    if (db) {
      await deleteByScope(db, scopeKey)
      try {
        db.close()
      } catch {
        /* ignore */
      }
    }
  } catch {
    /* ignore */
  }
  try {
    localStorage.removeItem(lsKey(scopeKey))
  } catch {
    /* ignore */
  }
}
