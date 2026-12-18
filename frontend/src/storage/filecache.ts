/**
 * 浏览器端文件上传的内存缓存（仅会话内）。
 * 桌面端 multipart / binary 直接记录本机文件路径（主进程读取），
 * 网页端用 FileReader 读成 base64 暂存在这里，发送时由执行器解码成 Blob/FormData。
 * key = `${itemId}:${fieldName}`
 */
export interface CachedFile {
  name: string
  mime: string
  base64: string
  size: number
}

const cache = new Map<string, CachedFile>()

export function fileKey(itemId: string, fieldName: string): string {
  return `${itemId}:${fieldName}`
}

export function setCachedFile(key: string, file: CachedFile): void {
  cache.set(key, file)
}

export function getCachedFile(key: string): CachedFile | undefined {
  return cache.get(key)
}

export function deleteCachedFile(key: string): void {
  cache.delete(key)
}

/** 读取 File 为 base64（不含 data: 前缀） */
export function readFileBase64(file: File): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => {
      const result = String(reader.result ?? '')
      const comma = result.indexOf(',')
      resolve(comma >= 0 ? result.slice(comma + 1) : result)
    }
    reader.onerror = () => reject(reader.error ?? new Error('读取文件失败'))
    reader.readAsDataURL(file)
  })
}

/** base64 → Uint8Array */
export function base64ToBytes(base64: string): Uint8Array {
  const binary = atob(base64)
  const bytes = new Uint8Array(binary.length)
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i)
  return bytes
}

/** Uint8Array → base64（分块避免栈溢出） */
export function bytesToBase64(bytes: Uint8Array): string {
  let binary = ''
  const chunk = 0x8000
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunk))
  }
  return btoa(binary)
}
