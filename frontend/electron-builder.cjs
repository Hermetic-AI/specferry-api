const base = require('./package.json').build
const brand = require('./electron/brand.cjs')
const artifactName = '${productName}-${version}-setup.${ext}'

module.exports = brand ? {
  ...base,
  appId: brand.appId,
  productName: brand.name,
  extraMetadata: { productName: brand.name },
  files: [...base.files, 'branding.local/{brand.json,logo.svg,icon.ico}'],
  win: { ...base.win, icon: brand.icon, artifactName },
  nsis: { ...base.nsis, shortcutName: brand.name, artifactName },
} : base
