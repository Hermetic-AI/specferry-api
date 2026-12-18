/**
 * IndexedDB 轻量键值存储（F14 / W02：大快照与草稿逐步迁出 localStorage）。
 * - 固定库名 specferry、对象仓库 kv（out-of-line 字符串键）
 * - 隐私模式 / 无 indexedDB / 打开失败时安全降级：available=false，get=null，set=false
 * - 不抛出异常，由调用方决定内存态与落盘失败提示
 */
const DB_NAME = 'specferry'
const DB_VERSION = 1
const STORE_NAME = 'kv'
const OPEN_TIMEOUT_MS = 3000

let dbPromise: Promise<IDBDatabase | null> | null = null

function resetDb(): void {
  dbPromise = null
}

function openDb(): Promise<IDBDatabase | null> {
  if (dbPromise) return dbPromise
  dbPromise = new Promise<IDBDatabase | null>((resolve) => {
    if (typeof indexedDB === 'undefined') {
      resolve(null)
      return
    }
    let settled = false
    const done = (db: IDBDatabase | null): void => {
      if (settled) {
        try {
          db?.close()
        } catch {
          /* ignore */
        }
        return
      }
      settled = true
      if (!db) resetDb()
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
        if (!db.objectStoreNames.contains(STORE_NAME)) db.createObjectStore(STORE_NAME)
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
  return dbPromise
}

/** IndexedDB 是否可用（尝试打开数据库；不可用时返回 false，不抛异常） */
export async function idbAvailable(): Promise<boolean> {
  const db = await openDb()
  return !!db
}

/** 读取键值；不存在 / 不可用 / 出错时返回 null */
export async function idbGet<T = unknown>(key: string): Promise<T | null> {
  if (!key) return null
  const db = await openDb()
  if (!db) return null
  return new Promise<T | null>((resolve) => {
    try {
      const tx = db.transaction(STORE_NAME, 'readonly')
      const req = tx.objectStore(STORE_NAME).get(key)
      req.onsuccess = () => resolve((req.result as T | undefined) ?? null)
      req.onerror = () => resolve(null)
      tx.onabort = () => resolve(null)
    } catch {
      resolve(null)
    }
  })
}

export type StorageFailure = 'unavailable' | 'clone' | 'quota' | 'write'

function failure(error: unknown): StorageFailure {
  const name = (error as DOMException | null)?.name
  if (name === 'QuotaExceededError') return 'quota'
  if (name === 'DataCloneError') return 'clone'
  return 'write'
}

/** 以事务完成为准，保留失败原因供草稿界面提示。 */
export async function idbPut(key: string, value: unknown): Promise<StorageFailure | null> {
  const db = await openDb()
  if (!key || !db) return 'unavailable'
  return new Promise((resolve) => {
    try {
      const tx = db.transaction(STORE_NAME, 'readwrite')
      tx.oncomplete = () => resolve(null)
      tx.onabort = () => resolve(failure(tx.error))
      tx.objectStore(STORE_NAME).put(value, key)
    } catch (error) {
      resolve(failure(error))
    }
  })
}

export async function idbSet(key: string, value: unknown): Promise<boolean> {
  return (await idbPut(key, value)) === null
}

/** 删除键值；不可用 / 出错时静默忽略 */
export async function idbDel(key: string): Promise<void> {
  if (!key) return
  const db = await openDb()
  if (!db) return
  await new Promise<void>((resolve) => {
    try {
      const tx = db.transaction(STORE_NAME, 'readwrite')
      tx.oncomplete = () => resolve()
      tx.onabort = () => resolve()
      tx.onerror = () => resolve()
      tx.objectStore(STORE_NAME).delete(key)
    } catch {
      resolve()
    }
  })
}
