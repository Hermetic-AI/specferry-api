/**
 * 浏览器 / 开发代理路径的请求体构造（结构化请求体：multipart / 二进制文件）。
 * 返回 BodyInit + 建议 Content-Type；multipart 交给 FormData 自动生成 boundary。
 */
import type { ExecRequest } from './types'
import { base64ToBytes } from '@/storage/filecache'

export interface FetchBodyResult {
  body?: BodyInit
  contentType?: string
  isFormData?: boolean
  error?: string
}

export function buildFetchBody(req: ExecRequest): FetchBodyResult {
  if (req.bodyError) return { error: req.bodyError }
  const type = req.bodyType ?? (req.bodyFields?.length ? 'multipart' : 'text')
  if (type === 'multipart' || (req.bodyFields && req.bodyFields.length)) {
    const fd = new FormData()
    for (const f of req.bodyFields ?? []) {
      if (!f.name) continue
      if (f.kind === 'file') {
        if (f.missing) {
          return { error: `文件字段「${f.name}」需要重新选择文件（页面刷新后缓存失效）` }
        }
        if (f.fileBase64) {
          try {
            const bytes = new Uint8Array(base64ToBytes(f.fileBase64))
            const blob = new Blob([bytes], { type: f.mime || 'application/octet-stream' })
            fd.append(f.name, blob, f.fileName || 'file.bin')
          } catch {
            return { error: `无法解码文件字段「${f.name}」` }
          }
        } else if (f.filePath) {
          return {
            error: `浏览器无法读取本机文件路径（${f.filePath}），请在网页端重新选择文件，或使用桌面客户端发送`,
          }
        } else {
          return { error: `文件字段「${f.name}」尚未选择文件` }
        }
      } else {
        fd.append(f.name, f.value ?? '')
      }
    }
    return { body: fd, isFormData: true }
  }
  if (type === 'binary') {
    if (req.binaryBase64) {
      try {
        const bytes = new Uint8Array(base64ToBytes(req.binaryBase64))
        return {
          body: new Blob([bytes], { type: req.binaryMime || 'application/octet-stream' }),
          contentType: req.binaryMime || 'application/octet-stream',
        }
      } catch {
        return { error: '二进制请求体 base64 解码失败' }
      }
    }
    if (req.binaryFilePath)
      return {
        error: `浏览器无法读取本机文件路径（${req.binaryFilePath}），请重新选择文件或使用桌面客户端`,
      }
    return { error: '二进制请求体尚未选择文件（页面刷新后需重新选择）' }
  }
  if (req.body !== undefined && req.body !== '') {
    return { body: req.body }
  }
  return {}
}
