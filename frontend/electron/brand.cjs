// Optional local assets. Only the display name and image are sent to the renderer.
const fs = require('node:fs')
const path = require('node:path')
const dir = path.resolve(__dirname, '../branding.local')
const file = path.join(dir, 'brand.json')
let brand = null
if (fs.existsSync(dir)) {
  const { name, appId } = JSON.parse(fs.readFileSync(file, 'utf8'))
  if (typeof name !== 'string' || typeof appId !== 'string' ||
      !/^[\p{L}\p{N}][\p{L}\p{N} ._-]{0,39}$/u.test(name ?? '') ||
      !/^[a-z][a-z0-9-]*(\.[a-z][a-z0-9-]*)+$/i.test(appId ?? '')) {
    throw new Error('Invalid branding.local/brand.json name or appId')
  }
  const logo = 'data:image/svg+xml;base64,' + fs.readFileSync(path.join(dir, 'logo.svg'), 'base64')
  const icon = path.join(dir, 'icon.ico')
  fs.accessSync(icon)
  brand = { name, appId, logo, icon }
}
module.exports = brand
