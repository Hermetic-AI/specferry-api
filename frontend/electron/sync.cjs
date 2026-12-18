// Git 同步所需的受控 Git 执行通道（主进程）。
// 只注册 `sync:gitVersion` / `sync:git` 两个 IPC 处理器；由 main.cjs 在启动时 require 加载。
// 安全约束：
// - 调用方传入的 cwd 必须经 main.cjs 注入的 global.__specferryAuthorizedRoot(cwd) === true 校验；
// - 仅允许白名单子命令，拒绝危险参数（-c / --upload-pack / --exec 等配置与钩子注入）；
// - 使用 execFile 无 shell 执行，输出上限与超时受控；
// - merge 子命令强制 --ff-only（禁止产生合并提交或非快进覆盖本地历史）。
'use strict'

const { execFile } = require('node:child_process')

let ipcMain = null
try {
  ipcMain = require('electron').ipcMain
} catch {
  ipcMain = null
}

const ALLOWED_SUBCOMMANDS = new Set([
  'status',
  'fetch',
  'merge',
  'rev-parse',
  'log',
  'rev-list',
  'checkout',
  'diff',
  'apply',
  'cat-file',
  'show',
  'branch',
  'remote',
])

const MAX_ARGS = 64
const MAX_BUFFER = 16 * 1024 * 1024
const DEFAULT_TIMEOUT_MS = 60000
const MIN_TIMEOUT_MS = 1000
const MAX_TIMEOUT_MS = 300000

// 危险参数：配置注入、远端命令执行、外部 diff/textconv、仓库指针覆盖等。
const DANGEROUS_FLAG_PATTERNS = [
  /^-c$/,
  /^-c.+/,
  /^--config(=|$)/,
  /^--config-env(=|$)/,
  /^--upload-pack(=|$)/,
  /^--receive-pack(=|$)/,
  /^--exec(=|$)/,
  /^--exec-path(=|$)/,
  /^--git-dir(=|$)/,
  /^--work-tree(=|$)/,
  /^--namespace(=|$)/,
  /^--super-prefix(=|$)/,
  /^--ext-diff$/,
  /^--textconv$/,
  /^--filters$/,
  /^--no-index$/,
]

function reject(message) {
  return { ok: false, code: -1, stdout: '', stderr: '', error: message }
}

function sanitizeArgs(args) {
  if (!Array.isArray(args) || args.length === 0) return 'args 必须是非空字符串数组'
  if (args.length > MAX_ARGS) return `参数数量超过上限（${MAX_ARGS}）`
  for (let i = 0; i < args.length; i++) {
    const arg = args[i]
    if (typeof arg !== 'string') return `参数 #${i} 必须是字符串`
    if (arg.includes('\u0000')) return `参数 #${i} 含非法空字符`
    if (arg.length > 4096) return `参数 #${i} 过长`
  }
  const sub = args[0]
  if (!ALLOWED_SUBCOMMANDS.has(sub)) return `不允许的 Git 子命令：${sub || '(空)'}`
  for (let i = 1; i < args.length; i++) {
    const arg = args[i]
    if (DANGEROUS_FLAG_PATTERNS.some((re) => re.test(arg))) {
      return `拒绝危险参数：${arg}`
    }
  }
  if (sub === 'merge') {
    const rest = args.slice(1)
    if (!rest.includes('--ff-only')) return 'merge 仅允许 --ff-only 快进模式'
    const bad = rest.filter((a) => a.startsWith('-') && a !== '--ff-only')
    if (bad.length) return `merge 不允许参数：${bad.join(' ')}`
    const targets = rest.filter((a) => !a.startsWith('-'))
    if (targets.length !== 1) return 'merge 需要且仅需要一个目标引用'
  }
  return null
}

function resolveAuthorizedCwd(opts) {
  const cwd = opts && typeof opts.cwd === 'string' ? opts.cwd.trim() : ''
  if (!cwd) return { error: '缺少 cwd（必须为已授权工作区目录）' }
  let authorized = false
  try {
    const check = global.__specferryAuthorizedRoot
    authorized = typeof check === 'function' && check(cwd) === true
  } catch {
    authorized = false
  }
  if (!authorized) return { error: 'cwd 未授权：仅允许在已打开的本地工作区内执行 Git' }
  return { cwd }
}

function clampTimeout(value) {
  const n = Number(value)
  if (!Number.isFinite(n) || n <= 0) return DEFAULT_TIMEOUT_MS
  return Math.min(MAX_TIMEOUT_MS, Math.max(MIN_TIMEOUT_MS, Math.floor(n)))
}

function execGit(args, options) {
  return new Promise((resolve) => {
    let settled = false
    const done = (result) => {
      if (settled) return
      settled = true
      resolve(result)
    }
    let child
    try {
      child = execFile(
        'git',
        args,
        {
          cwd: options.cwd,
          timeout: options.timeout,
          maxBuffer: MAX_BUFFER,
          windowsHide: true,
          shell: false,
          env: {
            ...process.env,
            GIT_TERMINAL_PROMPT: '0',
          },
        },
        (err, stdout, stderr) => {
          const out = typeof stdout === 'string' ? stdout : String(stdout ?? '')
          const errText = typeof stderr === 'string' ? stderr : String(stderr ?? '')
          if (err) {
            const rawCode = err.code
            const code = typeof rawCode === 'number' ? rawCode : rawCode === 'ENOENT' ? -1 : 1
            const message =
              rawCode === 'ENOENT'
                ? '未找到 git 可执行文件，请先安装 Git 并加入 PATH'
                : err.killed && err.signal
                  ? `Git 执行超时或被终止（${err.signal}）`
                  : errText.trim() || err.message || String(err)
            done({
              ok: false,
              code,
              stdout: out,
              stderr: errText,
              error: message,
            })
          } else {
            done({ ok: true, code: 0, stdout: out, stderr: errText })
          }
        },
      )
    } catch (err) {
      done({
        ok: false,
        code: -1,
        stdout: '',
        stderr: '',
        error: err instanceof Error ? err.message : String(err),
      })
      return
    }
    if (child && child.stdin) {
      try {
        child.stdin.end()
      } catch {
        /* ignore */
      }
    }
  })
}

async function handleGitVersion() {
  const result = await execGit(['--version'], {
    cwd: process.cwd(),
    timeout: 5000,
  })
  if (!result.ok) {
    return { ok: false, version: '', error: result.error || result.stderr || '无法执行 git --version' }
  }
  const match = /git version\s+(\S+)/i.exec(result.stdout)
  return { ok: true, version: match?.[1] || result.stdout.trim() }
}

async function handleGit(args, opts) {
  const argError = sanitizeArgs(args)
  if (argError) return reject(argError)
  const cwdInfo = resolveAuthorizedCwd(opts)
  if ('error' in cwdInfo && cwdInfo.error) return reject(cwdInfo.error)
  const timeout = clampTimeout(opts && opts.timeoutMs)
  return execGit(args, { cwd: cwdInfo.cwd, timeout })
}

if (ipcMain && typeof ipcMain.handle === 'function') {
  const channels = {
    'sync:gitVersion': () => handleGitVersion(),
    'sync:git': (_event, args, opts) => handleGit(args, opts),
  }
  for (const [channel, handler] of Object.entries(channels)) {
    try {
      if (typeof ipcMain.removeHandler === 'function') ipcMain.removeHandler(channel)
    } catch {
      /* ignore */
    }
    ipcMain.handle(channel, async (_event, ...rest) => {
      try {
        return await handler(_event, ...rest)
      } catch (err) {
        if (channel === 'sync:gitVersion') {
          return { ok: false, version: '', error: err instanceof Error ? err.message : String(err) }
        }
        return reject(err instanceof Error ? err.message : String(err))
      }
    })
  }
}

module.exports = {
  ALLOWED_SUBCOMMANDS,
  sanitizeArgs,
  handleGit,
  handleGitVersion,
}
