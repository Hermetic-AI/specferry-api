/**
 * 接口文档 Markdown 生成（纯函数）。
 * 单接口版与 stores/project.markdown()（原型 md()）同构：标题 + 方法地址 + 说明 +
 * 参数表 + 返回示例；另提供集合级版（按分组输出全部接口）。
 * Markdown 是只读文档：没有对应的导入路径（支持矩阵标"仅导出"）。
 */
import { groups } from '@/mocks/apis'
import type { ApiItem } from '@/mocks/apis'

/** 单份返回示例块（用于导出全部示例） */
export interface MarkdownExample {
  payload: unknown
  meta?: { name?: string; status?: number; statusText?: string }
}

/** 单接口 Markdown：summary 为接口说明，example 为返回示例（仅来自已保存示例），
 *  exampleMeta 为示例名称 / 状态码；examples 提供了多份示例时优先输出多份；无示例时明确留空。 */
export function apiMarkdown(
  x: ApiItem,
  opts: {
    summary?: string
    example?: unknown
    exampleMeta?: { name?: string; status?: number; statusText?: string }
    examples?: MarkdownExample[]
  },
): string {
  const lines: string[] = ['# ' + x.name, '', '`' + x.m + ' ' + x.url + '`', '']
  const summary = opts.summary?.trim()
  if (summary) lines.push(summary, '')
  const params = x.params.filter((r) => !r[4])
  if (params.length) {
    lines.push('|参数|位置|说明|', '|---|---|---|')
    for (const [name, , at, note] of params) lines.push(`|${name}|${at}|${note || ''}|`)
    lines.push('')
  } else {
    lines.push('无请求参数。', '')
  }
  const blocks: MarkdownExample[] =
    opts.examples && opts.examples.length
      ? opts.examples
      : opts.example !== undefined
        ? [{ payload: opts.example, meta: opts.exampleMeta }]
        : []
  if (blocks.length) {
    for (const b of blocks) {
      const meta = b.meta
      const parts: string[] = []
      if (meta?.status) parts.push(String(meta.status) + (meta.statusText ? ' ' + meta.statusText : ''))
      if (meta?.name) parts.push(meta.name)
      const heading = parts.length ? `## 返回示例（${parts.join(' · ')}）` : '## 返回示例'
      lines.push(heading, '', '```json', JSON.stringify(b.payload, null, 2), '```', '')
    }
    if (lines[lines.length - 1] === '') lines.pop()
  } else {
    lines.push('## 返回示例', '', '暂无保存的响应示例')
  }
  return lines.join('\n')
}

/**
 * 集合级 Markdown：按分组输出全部接口。
 * summaryOf / exampleOf 由调用方注入（保持本模块无 store 依赖）。
 */
export function collectionMarkdown(
  apis: ApiItem[],
  opts: {
    title: string
    summaryOf?: (x: ApiItem, i: number) => string
    exampleOf?: (x: ApiItem, i: number) => unknown
  },
): string {
  const head = [
    `# ${opts.title}`,
    '',
    `共 ${apis.length} 个接口 · 导出时间 ${new Date().toLocaleString()}`,
    '',
  ]
  const body: string[] = []
  for (let g = 0; g < groups.length; g++) {
    const inGroup = apis.map((x, i) => ({ x, i })).filter(({ x }) => x.g === g)
    if (!inGroup.length) continue
    body.push(`## ${groups[g] ?? '未分组'}`, '')
    for (const { x, i } of inGroup) {
      body.push(
        apiMarkdown(x, { summary: opts.summaryOf?.(x, i), example: opts.exampleOf?.(x, i) }),
      )
      body.push('', '---', '')
    }
  }
  return [...head, ...body].join('\n').trimEnd() + '\n'
}
