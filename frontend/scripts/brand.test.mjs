import { test } from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

const svg = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1 1"/>'
const base64 = (text) => Buffer.from(text).toString('base64')
const base = { name: 'Example', appId: 'org.example.workbench' }
const assets = { 'logo.svg': svg, 'icon.ico': 'ico' }

/** 把一份品牌配置放进临时目录，用子进程加载 brand.cjs（它在 require 时读取目录） */
function load(files = {}, dir = mkdtempSync(join(tmpdir(), 'sf-brand-'))) {
  for (const [name, content] of Object.entries(files)) writeFileSync(join(dir, name), content)
  try {
    return JSON.parse(
      execFileSync(process.execPath, ['-e', "console.log(JSON.stringify(require('./electron/brand.cjs') || null))"], {
        cwd: join(import.meta.dirname, '..'),
        env: { ...process.env, SPECFERRY_BRAND_DIR: dir },
      }),
    )
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
}

test('完整配置：全名、标语、主色推导出的明暗主题、标志变体和登录背景', () => {
  const brand = load({
    ...assets,
    'brand.json': JSON.stringify({
      ...base,
      fullName: '示例接口平台',
      slogan: '欢迎使用示例接口平台',
      sloganNote: '一站式接口管理平台',
      copyright: '示例科技有限公司',
      theme: { primary: '#18316d', accent: '#e7211a' },
    }),
    'logo-light.svg': '<svg light/>',
    'logo-lockup.svg': '<svg lockup/>',
    'login.png': 'png-bytes',
  })
  assert.equal(brand.name, 'Example')
  assert.equal(brand.appId, 'org.example.workbench')
  assert.ok(brand.icon.endsWith('icon.ico'))
  assert.deepEqual(brand.renderer, {
    name: 'Example',
    fullName: '示例接口平台',
    slogan: '欢迎使用示例接口平台',
    sloganNote: '一站式接口管理平台',
    copyright: '示例科技有限公司',
    logo: 'data:image/svg+xml;base64,' + base64(svg),
    logoLight: 'data:image/svg+xml;base64,' + base64('<svg light/>'),
    lockup: 'data:image/svg+xml;base64,' + base64('<svg lockup/>'),
    lockupLight: 'data:image/svg+xml;base64,' + base64('<svg lockup/>'),
    scene: 'data:image/png;base64,' + base64('png-bytes'),
    theme: {
      '--brand-solid': '#18316d',
      '--brand-accent': '#18316d',
      '--brand-light': '#e2e8f9',
      '--brand-rail': '#0e1525',
      '--brand-dark-solid': '#274fb0',
      '--brand-dark-accent': '#7192e0',
      '--brand-dark-light': '#122654',
      '--brand-dark-rail': '#080c16',
      '--brand-mark': '#e7211a',
    },
  })
})

test('只给名称和应用 ID 的配置：没有主题，浅色标志复用主标志', () => {
  const { renderer } = load({ ...assets, 'brand.json': JSON.stringify(base) })
  assert.equal(renderer.logoLight, renderer.logo)
  assert.equal(renderer.theme, undefined)
  assert.equal(renderer.lockup, undefined)
  assert.equal(renderer.scene, undefined)
})

test('过浅的主色会被压暗，保证主色实底上的白字可读', () => {
  const { renderer } = load({ ...assets, 'brand.json': JSON.stringify({ ...base, theme: { primary: '#59c1ff' } }) })
  assert.equal(renderer.theme['--brand-solid'], '#0086d6')
  assert.equal(renderer.theme['--brand-accent'], '#0086d6')
  assert.equal(renderer.theme['--brand-dark-solid'], '#0086d6')
})

test('非法的全名、主题色、标语或缺少标志时直接报错', () => {
  const json = (extra) => JSON.stringify({ ...base, ...extra })
  assert.throws(() => load({ ...assets, 'brand.json': json({ fullName: '<script>' }) }), /Invalid branding\.local\/brand\.json/)
  assert.throws(() => load({ ...assets, 'brand.json': json({ theme: { primary: 'blue' } }) }), /Invalid branding\.local\/brand\.json/)
  assert.throws(
    () => load({ ...assets, 'brand.json': json({ theme: { primary: '#18316d', accent: '#fff' } }) }),
    /Invalid branding\.local\/brand\.json/,
  )
  assert.throws(() => load({ ...assets, 'brand.json': json({ slogan: 123 }) }), /Invalid branding\.local\/brand\.json/)
  assert.throws(() => load({ ...assets, 'brand.json': json({ sloganNote: '<img>' }) }), /Invalid branding\.local\/brand\.json/)
  assert.throws(() => load({ ...assets, 'brand.json': json({ copyright: 'x'.repeat(61) }) }), /Invalid branding\.local\/brand\.json/)
  assert.throws(() => load({ 'icon.ico': 'ico', 'brand.json': json({}) }), /Missing branding\.local\/logo\.svg/)
})

test('没有品牌目录时返回 null', () => {
  assert.equal(load({}, join(tmpdir(), 'sf-brand-missing')), null)
})
