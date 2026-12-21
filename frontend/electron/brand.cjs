// Optional local assets. Only the renderer object is sent to the page.
const fs = require('node:fs')
const path = require('node:path')
const dir = process.env.SPECFERRY_BRAND_DIR || path.resolve(__dirname, '../branding.local')
const file = path.join(dir, 'brand.json')
const LABEL = /^[\p{L}\p{N}][\p{L}\p{N} ._-]{0,39}$/u
const COLOR = /^#[0-9a-f]{6}$/i
const MIME = { svg: 'svg+xml', png: 'png', webp: 'webp', jpg: 'jpeg', jpeg: 'jpeg' }
// 展示文案：单行、无控制字符与尖括号（渲染走 Vue 文本节点，不解析 HTML）
const TEXT = (value) =>
  typeof value === 'string' && value.length <= 60 && !/[<>]/.test(value) && !/\p{Cc}/u.test(value)
let brand = null

// hex -> [h(0-360), s(0-1), l(0-1)]
function hsl(hex) {
  const [r, g, b] = [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16) / 255)
  const max = Math.max(r, g, b)
  const min = Math.min(r, g, b)
  const d = max - min
  const l = (max + min) / 2
  const s = d === 0 ? 0 : d / (1 - Math.abs(2 * l - 1))
  const h = d === 0 ? 0 : max === r ? ((g - b) / d + 6) % 6 : max === g ? (b - r) / d + 2 : (r - g) / d + 4
  return [h * 60, s, l]
}

function css(h, s, l) {
  const c = (1 - Math.abs(2 * l - 1)) * s
  const x = c * (1 - Math.abs(((h / 60) % 2) - 1))
  const m = l - c / 2
  const [r, g, b] =
    h < 60 ? [c, x, 0] : h < 120 ? [x, c, 0] : h < 180 ? [0, c, x] : h < 240 ? [0, x, c] : h < 300 ? [x, 0, c] : [c, 0, x]
  return '#' + [r, g, b].map((v) => Math.round((v + m) * 255).toString(16).padStart(2, '0')).join('')
}

// WCAG relative luminance
function luminance(hex) {
  const [r, g, b] = [1, 3, 5]
    .map((i) => parseInt(hex.slice(i, i + 2), 16) / 255)
    .map((c) => (c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4))
  return 0.2126 * r + 0.7152 * g + 0.0722 * b
}

// Derive the light and dark theme variables from one primary color. tokens.less falls back to them.
function palette(primary, accent) {
  const [h, s, l] = hsl(primary)
  // Solid and accent carry white text: take the lightest shade up to max that keeps contrast about 4:1.
  const shade = (max) => {
    let hex = css(h, s, max)
    for (let v = 0.3; v <= max; v += 0.02) {
      const next = css(h, s, v)
      if (luminance(next) > 0.22) break
      hex = next
    }
    return hex
  }
  const vars = {
    '--brand-solid': shade(l),
    '--brand-accent': shade(l),
    '--brand-light': css(h, s, 0.93),
    '--brand-rail': css(h, s * 0.7, 0.1),
    '--brand-dark-solid': shade(l + 0.16),
    '--brand-dark-accent': css(h, s, Math.min(l + 0.4, 0.74)),
    '--brand-dark-light': css(h, s, 0.2),
    '--brand-dark-rail': css(h, s * 0.7, 0.06),
  }
  if (accent) vars['--brand-mark'] = accent
  return vars
}

if (fs.existsSync(dir)) {
  const { name, fullName, appId, theme, slogan, sloganNote, copyright } = JSON.parse(fs.readFileSync(file, 'utf8'))
  if (typeof name !== 'string' || typeof appId !== 'string' ||
      !LABEL.test(name ?? '') ||
      !/^[a-z][a-z0-9-]*(\.[a-z][a-z0-9-]*)+$/i.test(appId ?? '')) {
    throw new Error('Invalid branding.local/brand.json name or appId')
  }
  if ((fullName !== undefined && !LABEL.test(fullName)) ||
      (theme !== undefined && !COLOR.test(theme?.primary ?? '')) ||
      (theme?.accent !== undefined && !COLOR.test(theme.accent)) ||
      (slogan !== undefined && !TEXT(slogan)) ||
      (sloganNote !== undefined && !TEXT(sloganNote)) ||
      (copyright !== undefined && !TEXT(copyright))) {
    throw new Error('Invalid branding.local/brand.json fullName, slogan or theme color')
  }
  // Each image slot takes the first matching file and is inlined as a data URL.
  const image = (slot) => {
    const found = Object.keys(MIME).map((ext) => path.join(dir, slot + '.' + ext)).find(fs.existsSync)
    return found && 'data:image/' + MIME[found.slice(found.lastIndexOf('.') + 1)] + ';base64,' +
      fs.readFileSync(found).toString('base64')
  }
  const logo = image('logo')
  const lockup = image('logo-lockup')
  const icon = path.join(dir, 'icon.ico')
  if (!logo) throw new Error('Missing branding.local/logo.svg')
  fs.accessSync(icon)
  brand = {
    name,
    appId,
    icon,
    renderer: {
      name,
      fullName,
      slogan,
      sloganNote,
      copyright,
      logo,
      logoLight: image('logo-light') || logo,
      lockup,
      lockupLight: image('logo-lockup-light') || lockup,
      scene: image('login'),
      theme: theme && palette(theme.primary, theme.accent),
    },
  }
}
module.exports = brand
