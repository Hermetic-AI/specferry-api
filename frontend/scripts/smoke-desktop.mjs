#!/usr/bin/env node
/**
 * 桌面发行静态冒烟（F21）：
 * 1. `node --check` 校验 Electron 主进程 / preload 语法
 * 2. 检查关键源码与构建产物存在（electron/*.cjs、dist/index.html、dist/assets/*.js）
 * 3. 检查 electron-builder 配置（asar、nsis、publish: null 未实现自动更新）
 * 4. 检查本地 gRPC 运行时依赖 protobufjs 可解析
 * 5. 检查未混入假自动更新入口（electron 主进程不引用 autoUpdater）
 * 不启动 Electron 窗口（CI 无显示环境）；打包后可用 `electron-builder --dir` 另行验证。
 */
import { existsSync, readFileSync, readdirSync, statSync } from 'node:fs'
import { spawnSync } from 'node:child_process'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { createRequire } from 'node:module'

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const require = createRequire(join(root, 'package.json'))

const failures = []
const notes = []

function ok(msg) {
  console.log(`  ✓ ${msg}`)
}

function fail(msg) {
  failures.push(msg)
  console.error(`  ✗ ${msg}`)
}

function checkFile(rel, { minBytes = 1 } = {}) {
  const abs = join(root, rel)
  if (!existsSync(abs)) {
    fail(`缺少关键文件：${rel}`)
    return false
  }
  const size = statSync(abs).size
  if (size < minBytes) {
    fail(`关键文件过小（${size} B）：${rel}`)
    return false
  }
  ok(`${rel}（${size} B）`)
  return true
}

console.log('[1/5] Electron 脚本语法检查 (node --check)')
for (const rel of ['electron/main.cjs', 'electron/preload.cjs', 'electron/sync.cjs', 'electron/workspace-ipc.cjs', 'electron/workspace-close.cjs']) {
  const abs = join(root, rel)
  if (!existsSync(abs)) {
    fail(`缺少 ${rel}`)
    continue
  }
  const res = spawnSync(process.execPath, ['--check', abs], { encoding: 'utf8' })
  if (res.status === 0) ok(`${rel} 语法有效`)
  else fail(`${rel} 语法错误：${(res.stderr || res.stdout || '').trim()}`)
}

console.log('[2/5] 关键文件与构建产物')
checkFile('package.json')
checkFile('electron/main.cjs', { minBytes: 100 })
checkFile('electron/preload.cjs', { minBytes: 100 })
checkFile('dist/index.html', { minBytes: 50 })
const assetsDir = join(root, 'dist/assets')
if (!existsSync(assetsDir)) {
  fail('缺少构建产物目录 dist/assets（请先运行 pnpm build）')
} else {
  const assets = readdirSync(assetsDir)
  const js = assets.filter((f) => f.endsWith('.js'))
  const css = assets.filter((f) => f.endsWith('.css'))
  if (js.length === 0) fail('dist/assets 中没有 JS 构建产物')
  else ok(`dist/assets 含 ${js.length} 个 JS、${css.length} 个 CSS 产物`)
}

console.log('[3/5] electron-builder 发行配置')
const pkg = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8'))
const build = pkg.build ?? {}
if (build.appId) ok(`appId=${build.appId}`)
else fail('electron-builder 缺少 appId')
if (build.asar === true) ok('asar=true')
else fail('electron-builder 应启用 asar')
if ('publish' in build && build.publish === null) ok('publish=null（未实现自动更新，不配置发布通道）')
else fail('electron-builder 应显式 publish: null（未实现自动更新时不得配置发布通道）')
const winTargets = Array.isArray(build.win?.target)
  ? build.win.target.map((t) => (typeof t === 'string' ? t : t.target))
  : [build.win?.target]
if (winTargets.includes('nsis')) ok('win.target 包含 nsis')
else fail(`win.target 缺少 nsis（当前：${JSON.stringify(build.win?.target)}）`)
if (build.nsis && typeof build.nsis === 'object') ok('nsis 安装器配置存在')
else fail('缺少 nsis 安装器配置')
if (Array.isArray(build.files) && build.files.some((f) => String(f).startsWith('dist/'))) ok('files 包含 dist 产物')
else fail('electron-builder files 应包含 dist 产物')
if (Array.isArray(build.files) && build.files.some((f) => String(f).startsWith('electron/'))) ok('files 包含 electron 脚本')
else fail('electron-builder files 应包含 electron 脚本')

console.log('[4/5] 运行时依赖（gRPC / protobufjs）')
try {
  const resolved = require.resolve('protobufjs')
  ok(`protobufjs 可解析：${resolved}`)
} catch {
  fail('protobufjs 无法解析（Electron 主进程 gRPC 修复需要该运行时依赖）')
}
for (const dep of ['@grpc/grpc-js', '@grpc/proto-loader']) {
  try {
    require.resolve(dep)
    ok(`${dep} 可解析`)
  } catch {
    fail(`${dep} 无法解析（gRPC 执行器依赖）`)
  }
}

console.log('[5/5] 自动更新假入口检查')
const mainSrc = existsSync(join(root, 'electron/main.cjs'))
  ? readFileSync(join(root, 'electron/main.cjs'), 'utf8')
  : ''
if (/autoUpdater|electron-updater/.test(mainSrc)) {
  fail('electron/main.cjs 引用了 autoUpdater / electron-updater，但发行配置 publish=null 且未实现自动更新')
} else {
  ok('electron 主进程未接入未实现的自动更新入口')
}
const srcDir = join(root, 'src')
let updateHits = []
function walk(dir) {
  for (const name of readdirSync(dir)) {
    const p = join(dir, name)
    const st = statSync(p)
    if (st.isDirectory()) {
      if (name === '__tests__' || name === 'node_modules') continue
      walk(p)
    } else if (/\.(vue|ts|tsx)$/.test(name)) {
      const text = readFileSync(p, 'utf8')
      if (/检查更新|下载更新|最新版本已安装|已是最新版本/.test(text)) {
        updateHits.push(p.slice(root.length + 1))
      }
    }
  }
}
if (existsSync(srcDir)) walk(srcDir)
if (updateHits.length > 0) {
  notes.push(`发现含更新文案的源码（请人工确认非桌面应用自动更新假入口）：${updateHits.join(', ')}`)
} else {
  ok('前端未发现桌面自动更新假入口文案')
}

for (const n of notes) console.warn(`  ! ${n}`)

if (failures.length > 0) {
  console.error(`\n桌面冒烟失败：${failures.length} 项`)
  for (const f of failures) console.error(` - ${f}`)
  process.exit(1)
}
console.log('\n桌面冒烟通过。')
