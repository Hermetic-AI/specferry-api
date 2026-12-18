import MarkdownIt from 'markdown-it'

const md = new MarkdownIt({ html: false, breaks: true })
const embedded = /^data:image\/(?:png|jpeg|webp|gif);base64,[a-z0-9+/]+=*$/i
md.validateLink = (url) => embedded.test(url) || /^https?:\/\//i.test(url) || url.startsWith('#')
// 导入或公开文档中的外部图片不自动发起网络请求。
md.renderer.rules.image = (tokens, i) => {
  const src = String(tokens[i]!.attrGet('src') ?? '')
  const alt = md.utils.escapeHtml(tokens[i]!.content || '查看图片')
  if (embedded.test(src)) return '<img loading="lazy" alt="' + alt + '" src="' + src + '">'
  return '<a rel="noreferrer" href="' + md.utils.escapeHtml(src) + '">' + alt + '</a>'
}
export function renderDescription(source: string) {
  return md.render(source)
}
