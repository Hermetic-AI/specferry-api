/**
 * 响应示例选择辅助：默认示例（defaultExampleId）优先，否则第一个；无示例返回 undefined。
 * 文档 / Markdown / 导出共用，避免各页面各自回退到演示数据。
 */
import type { ApiItem, ResponseExample } from '@/mocks/apis'

export function pickExample(x: ApiItem | undefined | null): ResponseExample | undefined {
  const list = x?.examples ?? []
  if (!list.length) return undefined
  if (x?.defaultExampleId) {
    const hit = list.find((e) => e.id === x.defaultExampleId)
    if (hit) return hit
  }
  return list[0]
}

/** 示例正文：合法 JSON 解析为对象，否则返回原文字符串 */
export function examplePayload(ex: ResponseExample): unknown {
  const body = ex.body ?? ''
  const trimmed = body.trim()
  if (!trimmed) return ''
  try {
    return JSON.parse(body)
  } catch {
    return body
  }
}
