import { renderDescription } from './docMarkdown'
import type { PublicDoc } from './apiDocumentation'

function esc(value: string | undefined) {
  return (value ?? '')
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;')
    .replaceAll("'", '&#39;')
}

/** Static, self-contained document. Never render Markdown as executable markup. */
export function exportHtml(title: string, docs: PublicDoc[]) {
  const list = docs
    .map((d, i) => '<a href="#api-' + i + '">' + esc(d.method) + ' · ' + esc(d.name) + '</a>')
    .join('')
  const pages = docs
    .map(
      (d, i) => `<article id="api-${i}"><h2>${esc(d.name)}</h2>
    <code>${esc(d.method)} &nbsp;${esc(d.path)}</code><div>${renderDescription(d.description)}</div>
    ${d.sections
      .map(
        (s) => `<h3>${esc(s.title)}</h3><p>${esc(s.description)}</p>
      ${
        s.fields.length
          ? `<table><thead><tr><th>字段</th><th>类型</th><th>必填</th><th>说明</th><th>示例</th></tr></thead>
        <tbody>${s.fields.map((f) => `<tr><td>${'　'.repeat(Math.min(64, Math.max(0, f.depth)))}${esc(f.name)}</td><td>${esc(f.type)}</td><td>${f.required ? '是' : '否'}</td><td>${esc(f.description)}</td><td>${esc(f.example)}</td></tr>`).join('')}</tbody></table>`
          : ''
      }`,
      )
      .join('')}</article>`,
    )
    .join('')
  return `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; img-src data:"><meta name="viewport" content="width=device-width,initial-scale=1"><title>${esc(title)}</title><style>
  img{max-width:100%;height:auto}body{margin:0 auto;max-width:1080px;padding:28px;font:14px/1.7 system-ui;color:#23324d;overflow-wrap:anywhere}a{display:block;color:#3659d0;padding:5px}
  article{border-top:1px solid #dae1ef;padding:18px 0;margin:30px 0}code{color:#3659d0;background:#eef3ff;padding:8px 14px;border-radius:6px}table{width:100%;border-collapse:collapse}td,th{padding:9px;border:1px solid #dce2ed;text-align:left}p,td{white-space:pre-wrap}th{background:#f3f6fa} @media print{article{break-before:page}tr{break-inside:avoid}}
  </style></head><body><h1>${esc(title)}</h1><nav>${list}</nav>${pages}</body></html>`
}

// 说明和示例均作为纯文本，避免竖线、换行、图片或 HTML 破坏表格。
function markdownText(value = '') {
  return value
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replace(/([\\`*|[\]~])/g, '\\$1')
    .replace(/\r\n?|\n/g, '<br>')
}

function inlineCode(text: string) {
  const value = text.replace(/[\r\n]/g, ' ')
  const longest = (value.match(/`+/g) ?? []).reduce((max, run) => Math.max(max, run.length), 0)
  const fence = '`'.repeat(longest + 1)
  const padding = fence.length > 1 ? ' ' : ''
  return fence + padding + value + padding + fence
}

export function exportDocMarkdown(doc: PublicDoc): string {
  const endpoint = inlineCode(doc.method + ' ' + doc.path)
  const lines = ['# ' + markdownText(doc.name || '接口文档'), '', endpoint]
  if (doc.description) lines.push('', doc.description.replaceAll('<', '&lt;'))
  for (const section of doc.sections) {
    lines.push('', '## ' + markdownText(section.title))
    if (section.description) lines.push('', markdownText(section.description))
    if (!section.fields.length) continue
    lines.push('', '| 字段路径 | 类型 | 必填 | 说明 | 示例 |', '| --- | --- | --- | --- | --- |')
    const parents: string[] = []
    for (const field of section.fields) {
      parents.length = field.depth
      const path = [...parents, field.name].join('.')
      parents.push(field.name + (field.type.endsWith('[]') && field.name !== '[]' ? '[]' : ''))
      const cells = [field.type, field.required ? '是' : '否', field.description, field.example]
      const key = inlineCode(path.replaceAll('|', '\\|'))
      lines.push(
        '| ' + key + ' | ' + cells.map((value) => markdownText(value) || '—').join(' | ') + ' |',
      )
    }
  }
  return lines.join('\n') + '\n'
}

export function downloadDocument(title: string, content: string, format: 'html' | 'md' | 'json' | 'yaml') {
  const mime = {md:'text/markdown',html:'text/html',json:'application/json',yaml:'application/yaml'}[format]
  const url = URL.createObjectURL(new Blob([content], { type: mime + ';charset=utf-8' }))
  const link = document.createElement('a')
  link.href = url
  const name = title
    .replace(/[\\/:*?"<>|\p{Cc}]/gu, '-')
    .trim()
    .slice(0, 100)
    .replace(/[. ]+$/, '')
  link.download = (name || '接口文档') + '.' + format
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 60000)
}

export function downloadDocs(title: string, docs: PublicDoc[]) {
  downloadDocument(title, exportHtml(title, docs), 'html')
}

export function downloadMarkdown(doc: PublicDoc) {
  downloadDocument(doc.name, exportDocMarkdown(doc), 'md')
}
