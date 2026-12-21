// Electron 主进程 —— 独立 .cjs 隔离 CommonJS，不影响上层 "type": "module"
// 负责：窗口/菜单/单实例/深链、原生网络栈（HTTP/SSE/WS + 代理 + 证书 + 重定向）、Cookie、
// 本地工作区文件读写与监听、安全密钥存储（safeStorage）、本地 Mock Server。
const {
  app,
  BrowserWindow,
  shell,
  ipcMain,
  dialog,
  Menu,
  session,
  safeStorage,
} = require('electron')
const path = require('path')
const fs = require('fs')
const fsp = fs.promises
const http = require('http')
const https = require('https')
const net = require('net')
const tls = require('tls')
const crypto = require('crypto')
const { URL, fileURLToPath } = require('url')
const { StringDecoder } = require('string_decoder')
const { createRequire } = require('module')

const brand = require('./brand.cjs')
if (brand) {
  app.setName(brand.name)
  if (!app.commandLine.hasSwitch('user-data-dir')) {
    app.setPath('userData', path.join(app.getPath('appData'), brand.appId))
  }
}

const devOrigin = brand ? 'http://localhost:5273' : 'http://localhost:5173'
const isDev = process.env.VITE_DEV === '1'
const MAX_PREVIEW_BYTES = 5 * 1024 * 1024
const MAX_WORKSPACE_FILE_BYTES = 2 * 1024 * 1024
const WORKSPACE_BACKUP_DIR = '.specferry-backup'
const MANIFEST_NAMES = ['specferry.workspace.json', '.specferry/workspace.json']
const KNOWN_DEEP_LINK_ROUTES = new Set([
  'api',
  'catalog',
  'models',
  'test',
  'docs',
  'sync',
  'history',
  'formats',
  'envs',
  'team',
  'settings',
])
const SAFE_EXTERNAL_PROTOCOLS = new Set(['http:', 'https:', 'mailto:'])
const UNSAFE_HTTP_METHODS = new Set(['POST', 'PUT', 'PATCH', 'DELETE'])

let mainWindow = null

/* 已授权的工作区根目录（realpath）、用户通过对话框选择的保存路径 */
const authorizedRoots = new Map()
const chosenSavePaths = new Set()

/* ------------------------------------------------------------------ */
/* 通用工具                                                            */
/* ------------------------------------------------------------------ */

function userDataFile(name) {
  return path.join(app.getPath('userData'), name)
}

function readJsonSync(file, fallback) {
  try {
    return JSON.parse(fs.readFileSync(file, 'utf8'))
  } catch {
    return fallback
  }
}

function writeJsonSync(file, data) {
  try {
    fs.mkdirSync(path.dirname(file), { recursive: true })
    fs.writeFileSync(file, JSON.stringify(data, null, 2), 'utf8')
  } catch {
    /* 忽略持久化失败 */
  }
}

function writeJsonSyncStrict(file, data) {
  fs.mkdirSync(path.dirname(file), { recursive: true })
  fs.writeFileSync(file, JSON.stringify(data, null, 2), 'utf8')
}

/* ---------------- 路径与工作区授权校验 ---------------- */

function canonicalKey(p) {
  const resolved = path.resolve(String(p))
  return process.platform === 'win32' ? resolved.toLowerCase() : resolved
}

function isPathInside(root, target) {
  const r = canonicalKey(root)
  const t = canonicalKey(target)
  return t === r || t.startsWith(r + path.sep)
}

function realpathExisting(p) {
  const resolved = path.resolve(String(p))
  try {
    return fs.realpathSync.native ? fs.realpathSync.native(resolved) : fs.realpathSync(resolved)
  } catch {
    return fs.realpathSync(resolved)
  }
}

function normalizeWorkspaceRoot(root) {
  if (typeof root !== 'string' || !root.trim()) throw new Error('缺少工作区路径')
  if (root.includes('\0')) throw new Error('工作区路径包含非法字符')
  const real = realpathExisting(root)
  const st = fs.statSync(real)
  if (!st.isDirectory()) throw new Error('不是有效的工作区目录：' + real)
  return real
}

function authorizeWorkspaceRoot(root) {
  const real = normalizeWorkspaceRoot(root)
  authorizedRoots.set(canonicalKey(real), real)
  return real
}

function assertAuthorizedRoot(root) {
  let real
  try {
    real = normalizeWorkspaceRoot(root)
  } catch (err) {
    if (err && err.code === 'ENOENT') throw new Error('工作区目录不存在：' + String(root))
    throw err
  }
  if (!authorizedRoots.has(canonicalKey(real))) {
    throw new Error('未授权的工作区目录：' + String(root) + '（请通过目录选择对话框或确认授权后打开）')
  }
  return real
}

function isTempOrSwapSegment(seg) {
  const s = String(seg)
  if (!s) return true
  return (
    s.includes('.tmp-') ||
    s.endsWith('.tmp') ||
    s.startsWith('.#') ||
    s.endsWith('~') ||
    /\.(swp|swo|swx|bak)$/i.test(s) ||
    s === '.DS_Store' ||
    s === 'Thumbs.db' ||
    s === '4913'
  )
}

function managedSegments(rel) {
  if (typeof rel !== 'string' || !rel) return null
  if (rel.includes('\0') || rel.includes('\\')) return null
  if (rel.startsWith('/') || /^[a-zA-Z]:/.test(rel)) return null
  const segs = rel.split('/')
  for (const seg of segs) {
    if (!seg || seg === '.' || seg === '..') return null
    if (seg.includes(':')) return null
    if (isTempOrSwapSegment(seg)) return null
  }
  return segs
}

function isManagedPath(rel) {
  const segs = managedSegments(rel)
  if (!segs) return false
  const norm = segs.join('/')
  if (MANIFEST_NAMES.includes(norm)) return true
  if (segs.length === 2 && ['collections', 'environments'].includes(segs[0]) && /\.json$/i.test(segs[1])) return true
  if (segs.length === 1 && /^environments[^/]*\.json$/i.test(segs[0])) return true
  return false
}

/** 校验相对路径位于受管集合内，并检查符号链接逃逸 */
function resolveManagedFilePath(realRoot, rel) {
  if (typeof rel !== 'string' || !rel) throw new Error('缺少文件相对路径')
  if (rel.includes('\0')) throw new Error('路径包含非法字符：' + rel)
  if (rel.includes('\\')) throw new Error('路径不允许混合斜杠：' + rel)
  if (rel.startsWith('/') || /^[a-zA-Z]:/.test(rel)) throw new Error('不允许绝对路径：' + rel)
  const segs = rel.split('/')
  for (const seg of segs) {
    if (!seg || seg === '.' || seg === '..') throw new Error('路径越界或非法：' + rel)
    if (isTempOrSwapSegment(seg)) throw new Error('路径指向临时/交换文件：' + rel)
  }
  if (!isManagedPath(rel)) throw new Error('路径不在受管工作区文件范围内：' + rel)
  const full = path.resolve(realRoot, ...segs)
  if (!isPathInside(realRoot, full)) throw new Error('路径越界：' + rel)
  const rootReal = realpathExisting(realRoot)
  let probe = full
  for (;;) {
    let exists = true
    try {
      fs.lstatSync(probe)
    } catch (err) {
      if (err && err.code === 'ENOENT') exists = false
    }
    if (exists) break
    const parent = path.dirname(probe)
    if (parent === probe) break
    probe = parent
  }
  let probeReal
  try {
    probeReal = realpathExisting(probe)
  } catch (err) {
    throw new Error('无法校验路径：' + rel + '（' + ((err && err.message) || err) + '）')
  }
  if (!isPathInside(rootReal, probeReal)) throw new Error('路径越界（符号链接指向工作区外）：' + rel)
  return full
}

function resolveAuthorizedExistingPath(p) {
  if (typeof p !== 'string' || !p.trim() || p.includes('\0')) throw new Error('缺少有效的路径')
  const real = realpathExisting(p)
  let allowed = false
  for (const root of authorizedRoots.values()) {
    if (isPathInside(root, real)) {
      allowed = true
      break
    }
  }
  if (!allowed) throw new Error('路径不在已授权的工作区内：' + p)
  return real
}

function markUserChosenSavePath(p) {
  if (typeof p === 'string' && p.trim()) chosenSavePaths.add(canonicalKey(p))
}

function assertUserChosenSavePath(p) {
  if (typeof p !== 'string' || !p.trim() || p.includes('\0')) throw new Error('保存路径无效')
  return chosenSavePaths.has(canonicalKey(p))
}

function sha256Hex(buf) {
  return crypto.createHash('sha256').update(buf).digest('hex')
}

function jsonParseErrorInfo(err, text) {
  const msg = String((err && err.message) || err)
  const m = /position (\d+)/.exec(msg)
  if (m && typeof text === 'string') {
    const pos = Math.min(Number(m[1]), text.length)
    const line = text.slice(0, pos).split(/\r?\n/).length
    return `${msg}（第 ${line} 行）`
  }
  return msg
}

/* ---------------- 深链 / 外链 ---------------- */

function sanitizeDeepLink(raw) {
  if (typeof raw !== 'string' || !raw) return null
  let u
  try {
    u = new URL(raw)
  } catch {
    return null
  }
  if (u.protocol.toLowerCase() !== 'specferry:') return null
  const host = String(u.hostname || '').toLowerCase()
  if (host === 'open') {
    if (u.pathname && u.pathname !== '/') return null
    const rawPath = u.searchParams.get('path')
    if (!rawPath || rawPath.includes('\0') || rawPath.length > 4096) return null
    let abs
    try {
      abs = path.resolve(rawPath)
    } catch {
      return null
    }
    if (!path.isAbsolute(abs)) return null
    return 'specferry://open?path=' + encodeURIComponent(abs)
  }
  if (KNOWN_DEEP_LINK_ROUTES.has(host)) {
    if (u.pathname && u.pathname !== '/') return null
    if (u.search || u.hash) return null
    return 'specferry://' + host
  }
  return null
}

function openExternalSafe(raw) {
  const url = String(raw || '').trim()
  if (!url) return false
  let u
  try {
    u = new URL(url)
  } catch {
    return false
  }
  if (!SAFE_EXTERNAL_PROTOCOLS.has(u.protocol)) return false
  if (u.protocol === 'mailto:' && !u.pathname) return false
  try {
    void shell.openExternal(url).catch(() => {})
  } catch {
    return false
  }
  return true
}

function sendToWindow(channel, payload) {
  if (mainWindow && !mainWindow.isDestroyed()) {
    mainWindow.webContents.send(channel, payload)
  }
}

function phaseOf(err) {
  const code = String((err && (err.code || err.name)) || '').toUpperCase()
  const msg = String((err && err.message) || err || '')
  if (code === 'ENOTFOUND' || code === 'EAI_AGAIN') return 'dns'
  if (
    code === 'ECONNREFUSED' ||
    code === 'ECONNRESET' ||
    code === 'EHOSTUNREACH' ||
    code === 'ENETUNREACH' ||
    code === 'EPIPE'
  )
    return 'connect'
  if (
    code.startsWith('ERR_TLS') ||
    code.includes('CERT') ||
    code.includes('SELF_SIGNED') ||
    code.includes('UNABLE_TO_VERIFY') ||
    code.includes('DEPTH_ZERO') ||
    code.includes('HOSTNAME_MISMATCH') ||
    /certificate|tls|ssl/i.test(msg)
  )
    return 'tls'
  if (code === 'ETIMEDOUT' || code === 'ESOCKETTIMEDOUT' || /timeout/i.test(msg)) return 'timeout'
  if (code === 'ERR_ABORTED' || /abort/i.test(msg)) return 'abort'
  if (code === 'ERR_REDIRECT_DOWNGRADE' || code === 'ERR_REDIRECT_BLOCKED') return 'redirect'
  if (code === 'ERR_INVALID_URL' || code === 'EINVALIDPROTOCOL') return 'protocol'
  return 'network'
}

function tlsOptions(src) {
  const out = {}
  if (!src) return out
  out.rejectUnauthorized = src.rejectUnauthorized !== false
  const readIf = (p) => {
    try {
      return p && fs.existsSync(p) ? fs.readFileSync(p) : undefined
    } catch {
      return undefined
    }
  }
  const ca = readIf(src.caCert)
  const cert = readIf(src.clientCert)
  const key = readIf(src.clientKey)
  const pfx = readIf(src.pfx)
  if (ca) out.ca = ca
  if (cert) out.cert = cert
  if (key) out.key = key
  if (pfx) out.pfx = pfx
  if (src.pfxPassword) out.passphrase = src.pfxPassword
  return out
}

function headersToObject(list) {
  const out = {}
  for (const [k, v] of list || []) {
    const key = String(k)
    if (!key) continue
    if (out[key] !== undefined) out[key] = Array.isArray(out[key]) ? [...out[key], String(v)] : [out[key], String(v)]
    else out[key] = String(v)
  }
  return out
}

function hasHeader(obj, name) {
  const lower = name.toLowerCase()
  return Object.keys(obj).some((k) => k.toLowerCase() === lower)
}

function decodeDataUrlOrBase64(v) {
  if (!v) return Buffer.alloc(0)
  const s = String(v)
  const comma = s.startsWith('data:') ? s.indexOf(',') : -1
  return Buffer.from(comma >= 0 ? s.slice(comma + 1) : s, 'base64')
}

function buildRequestBody(req) {
  const type = req.bodyType || 'text'
  if (type === 'multipart' || (Array.isArray(req.formFields) && req.formFields.length && type !== 'binary')) {
    const boundary = '----SpecFerryFormBoundary' + crypto.randomBytes(10).toString('hex')
    const chunks = []
    for (const f of req.formFields || []) {
      if (!f || !f.name) continue
      chunks.push(Buffer.from(`--${boundary}\r\n`))
      if (f.kind === 'file') {
        let data = Buffer.alloc(0)
        if (f.fileBase64) data = decodeDataUrlOrBase64(f.fileBase64)
        else if (f.filePath) {
          try {
            data = fs.readFileSync(f.filePath)
          } catch (err) {
            throw new Error(`无法读取文件 ${f.filePath}: ${err.message}`)
          }
        }
        const filename = f.fileName || (f.filePath ? path.basename(f.filePath) : 'file.bin')
        const mime = f.mime || 'application/octet-stream'
        chunks.push(
          Buffer.from(
            `Content-Disposition: form-data; name="${String(f.name).replace(/"/g, '\\"')}"; filename="${String(filename).replace(/"/g, '\\"')}"\r\nContent-Type: ${mime}\r\n\r\n`,
          ),
        )
        chunks.push(data)
        chunks.push(Buffer.from('\r\n'))
      } else {
        chunks.push(
          Buffer.from(
            `Content-Disposition: form-data; name="${String(f.name).replace(/"/g, '\\"')}"\r\n\r\n${f.value ?? ''}\r\n`,
          ),
        )
      }
    }
    chunks.push(Buffer.from(`--${boundary}--\r\n`))
    return {
      buffer: Buffer.concat(chunks),
      contentType: `multipart/form-data; boundary=${boundary}`,
    }
  }
  if (type === 'binary' || req.binaryBase64 || req.binaryFilePath) {
    let data = Buffer.alloc(0)
    if (req.binaryBase64) data = decodeDataUrlOrBase64(req.binaryBase64)
    else if (req.binaryFilePath) {
      try {
        data = fs.readFileSync(req.binaryFilePath)
      } catch (err) {
        throw new Error(`无法读取二进制文件 ${req.binaryFilePath}: ${err.message}`)
      }
    }
    return {
      buffer: data,
      contentType: req.binaryMime || 'application/octet-stream',
    }
  }
  if (req.bodyBase64) {
    return { buffer: decodeDataUrlOrBase64(req.bodyBase64) }
  }
  if (req.body !== undefined && req.body !== null && req.body !== '') {
    return { buffer: Buffer.from(String(req.body), 'utf8') }
  }
  return { buffer: null }
}

/* ------------------------------------------------------------------ */
/* HTTP / SSE 原生请求                                                 */
/* ------------------------------------------------------------------ */

/** 建立到目标主机的 socket；带代理时：http 直连代理 / https 走 CONNECT 隧道 */
function connectViaProxy(proxyUrl, targetHost, targetPort, timeoutMs) {
  return new Promise((resolve, reject) => {
    const p = new URL(proxyUrl)
    const proxyPort = Number(p.port) || (p.protocol === 'https:' ? 443 : 80)
    const proxyHost = p.hostname
    const socket = net.connect({ host: proxyHost, port: proxyPort })
    let settled = false
    const timer = setTimeout(() => {
      if (settled) return
      settled = true
      socket.destroy()
      reject(Object.assign(new Error('代理连接超时'), { code: 'ETIMEDOUT' }))
    }, timeoutMs || 15000)
    const done = (err, s) => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      if (err) reject(err)
      else resolve(s || socket)
    }
    socket.once('error', (err) => done(err))
    socket.once('connect', () => {
      const lines = [
        `CONNECT ${targetHost}:${targetPort} HTTP/1.1`,
        `Host: ${targetHost}:${targetPort}`,
      ]
      if (p.username || p.password) {
        const auth = Buffer.from(
          `${decodeURIComponent(p.username)}:${decodeURIComponent(p.password)}`,
        ).toString('base64')
        lines.push(`Proxy-Authorization: Basic ${auth}`)
      }
      socket.write(lines.join('\r\n') + '\r\n\r\n')
      let buf = Buffer.alloc(0)
      const onData = (chunk) => {
        buf = Buffer.concat([buf, chunk])
        const idx = buf.indexOf('\r\n\r\n')
        if (idx < 0) return
        socket.removeListener('data', onData)
        const head = buf.slice(0, idx).toString('latin1')
        const m = /^HTTP\/\d\.\d\s+(\d+)/.exec(head)
        const code = m ? Number(m[1]) : 0
        if (code !== 200) {
          socket.destroy()
          done(new Error(`代理 CONNECT 失败（HTTP ${code || '?'}）`))
          return
        }
        const rest = buf.slice(idx + 4)
        if (rest.length) socket.unshift(rest)
        done(null, socket)
      }
      socket.on('data', onData)
    })
  })
}

function makeRequestOnce(req, urlObj, bodyInfo, method, redirectCount, state) {
  return new Promise((resolve) => {
    if (!state) {
      state = {
        hopHeaders: headersToObject(req.headers),
        redirects: [],
        jar: req.__jar || cookieJar,
      }
    }
    if (!state.redirects) state.redirects = []
    if (!state.jar) state.jar = req.__jar || cookieJar
    const started = Date.now()
    const proxyUrl = req.proxyUrl && String(req.proxyUrl).trim()
    const isHttps = urlObj.protocol === 'https:'
    const port = Number(urlObj.port) || (isHttps ? 443 : 80)
    const headers = { ...state.hopHeaders }
    const hopJar = state.jar
    if (!hasHeader(headers, 'cookie')) {
      const jarCookie = jarHeaderFrom(hopJar, urlObj)
      if (jarCookie) headers.Cookie = jarCookie
    }
    if (!hasHeader(headers, 'host')) headers.Host = urlObj.host
    if (!hasHeader(headers, 'accept')) headers.Accept = '*/*'
    if (!hasHeader(headers, 'user-agent'))
      headers['User-Agent'] = 'SpecFerry/' + app.getVersion() + ' (Electron)'
    if (!hasHeader(headers, 'accept-encoding')) headers['Accept-Encoding'] = 'identity'
    if (!bodyInfo) bodyInfo = { buffer: null }
    const canBody = !['GET', 'HEAD'].includes(method.toUpperCase())
    if (canBody && bodyInfo.buffer) {
      if (!hasHeader(headers, 'content-length'))
        headers['Content-Length'] = String(bodyInfo.buffer.length)
      if (bodyInfo.contentType && !hasHeader(headers, 'content-type'))
        headers['Content-Type'] = bodyInfo.contentType
    }
    const timeoutMs = Math.max(100, Number(req.timeoutMs) || 60000)
    const maxBytes = Number(req.__maxBytes) > 0 ? Number(req.__maxBytes) : MAX_PREVIEW_BYTES
    const redirectsOut = () => (state.redirects && state.redirects.length ? state.redirects.map((h) => ({ ...h })) : undefined)

    let settled = false
    const finish = (result) => {
      if (settled) return
      settled = true
      resolve(result)
    }

    const fail = (err) => {
      const total = Date.now() - started
      finish({
        ok: false,
        status: 0,
        statusText: '',
        headers: [],
        bodyText: '',
        bodySize: 0,
        timing: { total, dns: null, tcp: null, tls: null, wait: null, download: null },
        error: { phase: phaseOf(err), message: err && err.message ? err.message : String(err) },
        redirects: redirectsOut(),
      })
    }

    let reqObj = null
    let finalSocket = null
    let aborted = false
    const active = netRegistry.get(req.id)
    const abortThis = () => {
      aborted = true
      try {
        if (reqObj) reqObj.destroy(Object.assign(new Error('已取消'), { code: 'ERR_ABORTED' }))
        if (finalSocket) finalSocket.destroy()
      } catch {
        /* ignore */
      }
    }
    if (active) active.abort = abortThis
    netRegistry.set(req.id, { abort: abortThis })

    const handleResponse = (res) => {
      const ttfb = Date.now() - started
      const status = res.statusCode || 0
      const statusText = res.statusMessage || ''
      const respHeaders = []
      for (let i = 0; i < res.rawHeaders.length; i += 2)
        respHeaders.push([res.rawHeaders[i], res.rawHeaders[i + 1]])
      if (res.headers['set-cookie']) jarStoreTo(hopJar, urlObj, res.headers['set-cookie'])

      // 重定向处理：逐跳比较来源并重建请求头
      if (
        req.followRedirects !== false &&
        [301, 302, 303, 307, 308].includes(status) &&
        res.headers.location &&
        (redirectCount || 0) < 5
      ) {
        const loc = res.headers.location
        let nextUrl = null
        try {
          nextUrl = new URL(loc, urlObj)
        } catch {
          nextUrl = null
        }
        if (nextUrl) {
          let nextMethod = method
          let nextBody = bodyInfo
          if (status === 303 || ((status === 301 || status === 302) && method.toUpperCase() === 'POST')) {
            nextMethod = 'GET'
            nextBody = { buffer: null }
          }
          const crossOrigin = nextUrl.origin !== urlObj.origin
          const nextHopHeaders = { ...state.hopHeaders }
          const removedHeaders = []
          const removeHeader = (name) => {
            for (const k of Object.keys(nextHopHeaders)) {
              if (k.toLowerCase() === name) {
                delete nextHopHeaders[k]
                if (!removedHeaders.includes(name)) removedHeaders.push(name)
              }
            }
          }
          if (crossOrigin) {
            for (const name of ['authorization', 'proxy-authorization', 'cookie', 'host']) removeHeader(name)
          }
          if (nextMethod.toUpperCase() !== method.toUpperCase() && !nextBody.buffer) {
            for (const name of ['content-length', 'content-type', 'transfer-encoding']) removeHeader(name)
          }
          state.redirects.push({
            url: nextUrl.href,
            method: nextMethod,
            status,
            ...(removedHeaders.length ? { removedHeaders } : {}),
          })
          res.resume()
          if (urlObj.protocol === 'https:' && nextUrl.protocol === 'http:' && req.allowDowngradeRedirect !== true) {
            netRegistry.delete(req.id)
            fail(
              Object.assign(
                new Error(
                  '重定向从 HTTPS 降级到 HTTP 已阻止：' +
                    nextUrl.origin +
                    '（如确需允许，请显式设置 allowDowngradeRedirect=true）',
                ),
                { code: 'ERR_REDIRECT_DOWNGRADE' },
              ),
            )
            return
          }
          makeRequestOnce(req, nextUrl, nextBody, nextMethod, (redirectCount || 0) + 1, {
            ...state,
            hopHeaders: nextHopHeaders,
          }).then(finish)
          return
        }
      }

      async function run() {
        if (state.sink) {
          const sink = state.sink
          if (status < 200 || status >= 300) {
            const buf = await collectLimited(res, 64 * 1024)
            res.destroy()
            netRegistry.delete(req.id)
            const total = Date.now() - started
            finish({
              ok: false,
              status,
              statusText,
              headers: respHeaders,
              bodyText: buf.data.toString('utf8'),
              bodySize: buf.totalBytes,
              timing: {
                total,
                dns: null,
                tcp: null,
                tls: null,
                wait: ttfb,
                download: Math.max(0, total - ttfb),
              },
              error: { phase: 'download', message: `下载失败：服务器返回 HTTP ${status} ${statusText}` },
              redirects: redirectsOut(),
            })
            return
          }
          const tempPath = sink.tempPath
          const out = fs.createWriteStream(tempPath, { flags: 'w', flush: true })
          const hash = crypto.createHash('sha256')
          let size = 0
          try {
            await new Promise((resolveDownload, rejectDownload) => {
              let done = false
              const settle = (err) => {
                if (done) return
                done = true
                if (err) rejectDownload(err)
                else resolveDownload()
              }
              out.on('error', (err) => settle(err))
              res.on('error', (err) => settle(err))
              res.on('aborted', () => settle(Object.assign(new Error('下载连接中断'), { code: 'ECONNRESET' })))
              res.on('data', (chunk) => {
                size += chunk.length
                hash.update(chunk)
                if (!out.write(chunk)) {
                  res.pause()
                  out.once('drain', () => res.resume())
                }
              })
              res.on('end', () => {
                out.end()
              })
              out.on('finish', () => settle(null))
              res.on('close', () => {
                if (!res.complete) settle(Object.assign(new Error('下载连接提前关闭'), { code: 'ECONNRESET' }))
              })
            })
            if (aborted) throw Object.assign(new Error('已取消'), { code: 'ERR_ABORTED' })
            try {
              out.destroy()
            } catch {
              /* ignore */
            }
            await fsp.rename(tempPath, sink.destPath)
            const st = await fsp.stat(sink.destPath)
            netRegistry.delete(req.id)
            const total = Date.now() - started
            finish({
              ok: true,
              status,
              statusText,
              headers: respHeaders,
              bodyText: '',
              bodySize: size,
              timing: {
                total,
                dns: null,
                tcp: null,
                tls: null,
                wait: ttfb,
                download: Math.max(0, total - ttfb),
              },
              redirects: redirectsOut(),
              saved: { path: sink.destPath, size: st.size, sha256: hash.digest('hex') },
            })
          } catch (err) {
            try {
              out.destroy()
            } catch {
              /* ignore */
            }
            try {
              await fsp.unlink(tempPath)
            } catch {
              /* ignore */
            }
            netRegistry.delete(req.id)
            if (aborted || (err && err.code === 'ERR_ABORTED')) fail(Object.assign(new Error('已取消'), { code: 'ERR_ABORTED' }))
            else fail(err)
          }
          return
        }
        if (req.stream) {
          const contentType = String(res.headers['content-type'] || '')
          const isSse = contentType.toLowerCase().includes('text/event-stream')
          sendToWindow('net:event', { id: req.id, type: 'status', status, statusText })
          sendToWindow('net:event', { id: req.id, type: 'headers', headers: respHeaders })
          if (!isSse) {
            // 非流式响应也按普通聚合返回（引擎据 Content-Type 判协议错误）
            const buf = await collectLimited(res, maxBytes)
            res.destroy()
            netRegistry.delete(req.id)
            const ct = contentType.toLowerCase()
            const binary = !/text|json|xml|javascript|x-www-form-urlencoded|event-stream/i.test(ct)
            const total = Date.now() - started
            finish({
              ok: true,
              status,
              statusText,
              headers: respHeaders,
              bodyText: binary ? '' : buf.data.toString('utf8'),
              bodyBase64: binary ? buf.data.toString('base64') : undefined,
              bodySize: buf.totalBytes,
              truncated: buf.truncated,
              timing: {
                total,
                dns: null,
                tcp: null,
                tls: null,
                wait: ttfb,
                download: Math.max(0, total - ttfb),
              },
              redirects: redirectsOut(),
            })
            return
          }
          const decoder = new StringDecoder('utf8')
          let totalBytes = 0
          const onData = (chunk) => {
            totalBytes += chunk.length
            const text = decoder.write(chunk)
            if (text) sendToWindow('net:event', { id: req.id, type: 'chunk', text })
          }
          res.on('data', onData)
          res.on('end', () => {
            const tail = decoder.end()
            if (tail) sendToWindow('net:event', { id: req.id, type: 'chunk', text: tail })
            sendToWindow('net:event', { id: req.id, type: 'close', reason: 'end' })
            netRegistry.delete(req.id)
            const total = Date.now() - started
            finish({
              ok: true,
              status,
              statusText,
              headers: respHeaders,
              bodyText: '',
              bodySize: totalBytes,
              timing: {
                total,
                dns: null,
                tcp: null,
                tls: null,
                wait: ttfb,
                download: Math.max(0, total - ttfb),
              },
              redirects: redirectsOut(),
            })
          })
          res.on('error', (err) => {
            sendToWindow('net:event', { id: req.id, type: 'error', message: err.message })
            netRegistry.delete(req.id)
            if (aborted) fail(Object.assign(new Error('已取消'), { code: 'ERR_ABORTED' }))
            else fail(err)
          })
          if (active) active.res = res
          return
        }
        // 非流式：聚合
        const collected = await collectLimited(res, maxBytes)
        netRegistry.delete(req.id)
        if (aborted) {
          fail(Object.assign(new Error('已取消'), { code: 'ERR_ABORTED' }))
          return
        }
        const contentType = String(res.headers['content-type'] || '').toLowerCase()
        const binary = !/^text\/|json|xml|javascript|ecmascript|x-www-form-urlencoded|svg|html|yaml/i.test(
          contentType || 'text/plain',
        )
        const total = Date.now() - started
        finish({
          ok: true,
          status,
          statusText,
          headers: respHeaders,
          bodyText: binary ? '' : collected.data.toString('utf8'),
          bodyBase64: binary ? collected.data.toString('base64') : undefined,
          bodySize: collected.totalBytes,
          truncated: collected.truncated,
          timing: {
            total,
            dns: null,
            tcp: null,
            tls: null,
            wait: ttfb,
            download: Math.max(0, total - ttfb),
          },
          redirects: redirectsOut(),
          setCookies: respHeaders
            .filter(([k]) => k.toLowerCase() === 'set-cookie')
            .map(([, v]) => v),
        })
      }
      run().catch(fail)
    }

    const onRequestCreated = (r, socket) => {
      reqObj = r
      finalSocket = socket || null
      if (active) active.req = r
      const timer = setTimeout(() => {
        if (settled) return
        try {
          r.destroy(Object.assign(new Error(`请求超时（${timeoutMs} ms）`), { code: 'ETIMEDOUT' }))
        } catch {
          /* ignore */
        }
      }, timeoutMs)
      const clear = () => clearTimeout(timer)
      r.on('response', (res) => {
        clear()
        handleResponse(res)
      })
      r.on('error', (err) => {
        clear()
        netRegistry.delete(req.id)
        if (aborted) fail(Object.assign(new Error('已取消'), { code: 'ERR_ABORTED' }))
        else fail(err)
      })
      r.on('socket', (sock) => {
        finalSocket = sock
        sock.once('secureConnect', clear_secure)
        function clear_secure() {
          /* 预留：TLS 完成时间可在此采集 */
        }
      })
      if (bodyInfo.buffer && canBody) r.end(bodyInfo.buffer)
      else r.end()
    }

    try {
      let opts
      let transport
      if (!proxyUrl) {
        transport = isHttps ? https : http
        opts = {
          method,
          hostname: urlObj.hostname,
          port,
          path: urlObj.pathname + urlObj.search,
          headers,
          ...(isHttps ? tlsOptions(req) : {}),
          ...(isHttps ? { servername: urlObj.hostname } : {}),
        }
        const r = transport.request(opts)
        onRequestCreated(r)
        return
      }
      // 代理模式
      const proxy = new URL(proxyUrl)
      if (!isHttps) {
        // 明文 HTTP 经代理：绝对 URI 形式
        transport = proxy.protocol === 'https:' ? https : http
        opts = {
          method,
          hostname: proxy.hostname,
          port: Number(proxy.port) || (proxy.protocol === 'https:' ? 443 : 80),
          path: urlObj.href,
          headers,
          ...(proxy.protocol === 'https:' ? tlsOptions({ rejectUnauthorized: false }) : {}),
        }
        if (proxy.username || proxy.password) {
          const auth = Buffer.from(
            `${decodeURIComponent(proxy.username)}:${decodeURIComponent(proxy.password)}`,
          ).toString('base64')
          if (!hasHeader(opts.headers, 'proxy-authorization'))
            opts.headers['Proxy-Authorization'] = 'Basic ' + auth
        }
        const r = transport.request(opts)
        onRequestCreated(r)
        return
      }
      // HTTPS 经代理：CONNECT 隧道 + TLS
      connectViaProxy(proxyUrl, urlObj.hostname, port, timeoutMs)
        .then((tunnel) => {
          if (aborted || settled) {
            tunnel.destroy()
            return
          }
          const tlsSock = tls.connect({
            socket: tunnel,
            servername: urlObj.hostname,
            ...tlsOptions(req),
          })
          tlsSock.once('error', (err) => {
            netRegistry.delete(req.id)
            fail(err)
          })
          tlsSock.once('secureConnect', () => {
            if (aborted || settled) {
              tlsSock.destroy()
              return
            }
            const r = https.request({
              method,
              hostname: urlObj.hostname,
              port,
              path: urlObj.pathname + urlObj.search,
              headers,
              createConnection: () => tlsSock,
              agent: false,
            })
            onRequestCreated(r, tlsSock)
          })
        })
        .catch(fail)
    } catch (err) {
      fail(err)
    }
  })
}

function collectLimited(res, limit) {
  return new Promise((resolve, reject) => {
    const chunks = []
    let totalBytes = 0
    let kept = 0
    let truncated = false
    res.on('data', (chunk) => {
      totalBytes += chunk.length
      if (kept < limit) {
        const take = Math.min(chunk.length, limit - kept)
        chunks.push(chunk.subarray(0, take))
        kept += take
        if (take < chunk.length) truncated = true
      } else {
        truncated = true
      }
    })
    res.on('end', () => resolve({ data: Buffer.concat(chunks), totalBytes, truncated }))
    res.on('error', reject)
  })
}

/* 轻量 Cookie Jar：原生请求自动保存 Set-Cookie 并回带（会话内有效） */
const cookieJar = new Map()

function cookieKey(c) {
  return [c.name, c.domain, c.path].join('|')
}

function jarStoreTo(jar, urlObj, setCookieList) {
  if (!setCookieList || !jar) return
  const list = Array.isArray(setCookieList) ? setCookieList : [setCookieList]
  for (const raw of list) {
    if (!raw) continue
    const parts = String(raw).split(';')
    const first = parts[0] || ''
    const eq = first.indexOf('=')
    if (eq <= 0) continue
    const name = first.slice(0, eq).trim()
    const value = first.slice(eq + 1).trim()
    let domain = urlObj.hostname.toLowerCase()
    let cookiePath = '/'
    let expires = null
    let httpOnly = false
    let secure = false
    for (const attr of parts.slice(1)) {
      const p = attr.trim()
      const ai = p.indexOf('=')
      const k = (ai >= 0 ? p.slice(0, ai) : p).trim().toLowerCase()
      const v = ai >= 0 ? p.slice(ai + 1).trim() : ''
      if (k === 'domain' && v) domain = v.replace(/^\./, '').toLowerCase()
      else if (k === 'path' && v) cookiePath = v
      else if (k === 'expires' && v) {
        const t = Date.parse(v)
        if (!Number.isNaN(t)) expires = t
      } else if (k === 'max-age' && v) {
        const sec = Number(v)
        if (!Number.isNaN(sec)) expires = Math.floor(Date.now() / 1000) + sec
      } else if (k === 'httponly') httpOnly = true
      else if (k === 'secure') secure = true
    }
    const entry = { name, value, domain, path: cookiePath, expires, httpOnly, secure }
    if (expires && expires * 1000 < Date.now()) jar.delete(cookieKey(entry))
    else jar.set(cookieKey(entry), entry)
  }
}

function cookieMatches(c, urlObj, now) {
  if (c.expires && c.expires * 1000 < now) return false
  if (c.secure && urlObj.protocol !== 'https:') return false
  const host = urlObj.hostname.toLowerCase()
  if (host !== c.domain && !host.endsWith('.' + c.domain)) return false
  if (!urlObj.pathname.startsWith(c.path)) return false
  return true
}

function jarHeaderFrom(jar, urlObj) {
  if (!jar) return ''
  const now = Date.now()
  const matched = []
  for (const [key, c] of Array.from(jar.entries())) {
    if (c.expires && c.expires * 1000 < now) {
      jar.delete(key)
      continue
    }
    if (!cookieMatches(c, urlObj, now)) continue
    matched.push(c)
  }
  if (!matched.length) return ''
  return matched.map((c) => c.name + '=' + c.value).join('; ')
}

function jarGetCookie(jar, urlObj, name) {
  if (!jar) return null
  const now = Date.now()
  for (const [key, c] of Array.from(jar.entries())) {
    if (c.expires && c.expires * 1000 < now) {
      jar.delete(key)
      continue
    }
    if (c.name !== name) continue
    if (!cookieMatches(c, urlObj, now)) continue
    try {
      return decodeURIComponent(c.value)
    } catch {
      return c.value
    }
  }
  return null
}

const netRegistry = new Map()

ipcMain.handle('net:request', async (_evt, payload) => {
  const req = payload && typeof payload === 'object' ? { ...payload } : {}
  delete req.__jar
  delete req.__maxBytes
  if (!req.url) {
    return {
      ok: false,
      status: 0,
      statusText: '',
      headers: [],
      bodyText: '',
      bodySize: 0,
      timing: { total: 0, dns: null, tcp: null, tls: null, wait: null, download: null },
      error: { phase: 'protocol', message: '请求地址为空' },
    }
  }
  let urlObj
  try {
    urlObj = new URL(req.url)
    if (!['http:', 'https:'].includes(urlObj.protocol)) throw new Error('仅支持 http/https')
  } catch (err) {
    return {
      ok: false,
      status: 0,
      statusText: '',
      headers: [],
      bodyText: '',
      bodySize: 0,
      timing: { total: 0, dns: null, tcp: null, tls: null, wait: null, download: null },
      error: { phase: 'protocol', message: err.message || '无效的 URL' },
    }
  }
  let bodyInfo
  try {
    bodyInfo = buildRequestBody(req)
  } catch (err) {
    return {
      ok: false,
      status: 0,
      statusText: '',
      headers: [],
      bodyText: '',
      bodySize: 0,
      timing: { total: 0, dns: null, tcp: null, tls: null, wait: null, download: null },
      error: { phase: 'protocol', message: err.message || '请求体构造失败' },
    }
  }
  return makeRequestOnce(req, urlObj, bodyInfo, String(req.method || 'GET').toUpperCase(), 0)
})

ipcMain.handle('net:cancel', async (_evt, id) => {
  const item = netRegistry.get(id)
  if (item && typeof item.abort === 'function') item.abort()
  netRegistry.delete(id)
})

ipcMain.handle('net:cookies', async () => {
  const now = Date.now()
  const out = []
  for (const c of cookieJar.values()) {
    if (c.expires && c.expires * 1000 < now) continue
    out.push({
      name: c.name,
      value: c.value,
      domain: c.domain,
      path: c.path,
      expires: c.expires ?? undefined,
      httpOnly: c.httpOnly,
      secure: c.secure,
    })
  }
  return out
})

ipcMain.handle('net:clearCookies', async () => {
  cookieJar.clear()
  await session.defaultSession.clearStorageData({ storages: ['cookies'] })
})

function normalizePairHeaders(list) {
  const out = []
  if (!Array.isArray(list)) return out
  for (const item of list) {
    if (!Array.isArray(item) || item.length < 2) continue
    const k = String(item[0] ?? '').trim()
    if (!k) continue
    out.push([k, String(item[1] ?? '')])
  }
  return out
}

/* F14：大响应流式下载（用户选择路径即授权，不经渲染进程回传完整 body） */
ipcMain.handle('net:download', async (_evt, payload, defaultName) => {
  const req = { ...payload }
  if (!['GET', 'HEAD'].includes(req.method))
    return { ok: false, error: '重新请求仅支持 GET / HEAD' }
  delete req.__jar
  delete req.__maxBytes
  let destPath = null
  try {
    if (req.savePath) {
      if (!assertUserChosenSavePath(req.savePath)) {
        return { ok: false, error: '保存路径未经用户通过对话框选择授权：' + String(req.savePath) }
      }
      destPath = path.resolve(String(req.savePath))
    } else {
      let suggested = defaultName ? String(defaultName) : ''
      if (!suggested) {
        try {
          const u = new URL(String(req.url || ''))
          suggested = path.basename(decodeURIComponent(u.pathname)) || 'download.bin'
        } catch {
          suggested = 'download.bin'
        }
      }
      const r = await dialog.showSaveDialog(mainWindow, {
        title: '保存响应内容',
        defaultPath: suggested,
      })
      if (r.canceled || !r.filePath) return { ok: false, cancelled: true }
      destPath = path.resolve(r.filePath)
      markUserChosenSavePath(destPath)
    }
  } catch (err) {
    return { ok: false, error: (err && err.message) || String(err) }
  }
  if (!req.url) return { ok: false, error: '请求地址为空' }
  let urlObj
  try {
    urlObj = new URL(req.url)
    if (!['http:', 'https:'].includes(urlObj.protocol)) throw new Error('仅支持 http/https')
  } catch (err) {
    return { ok: false, error: (err && err.message) || '无效的 URL' }
  }
  let bodyInfo
  try {
    bodyInfo = buildRequestBody(req)
  } catch (err) {
    return { ok: false, error: (err && err.message) || '请求体构造失败' }
  }
  let st = null
  try {
    st = await fsp.stat(destPath)
    if (st.isDirectory()) return { ok: false, error: '保存路径是目录：' + destPath }
  } catch (err) {
    if (err && err.code !== 'ENOENT') return { ok: false, error: '无法访问保存路径：' + err.message }
  }
  try {
    await fsp.mkdir(path.dirname(destPath), { recursive: true })
  } catch (err) {
    return { ok: false, error: '无法创建保存目录：' + err.message }
  }
  const tempPath = `${destPath}.part-${process.pid}-${crypto.randomBytes(4).toString('hex')}`
  const method = String(req.method || 'GET').toUpperCase()
  const result = await makeRequestOnce(
    { ...req, stream: false, followRedirects: req.followRedirects !== false },
    urlObj,
    bodyInfo,
    method,
    0,
    {
      hopHeaders: headersToObject(req.headers),
      redirects: [],
      jar: req.__jar || cookieJar,
      sink: { destPath, tempPath },
    },
  )
  if (result && result.ok && result.saved) {
    return {
      ok: true,
      path: result.saved.path,
      size: result.saved.size,
      sha256: result.saved.sha256,
    }
  }
  if (result && result.error && result.error.phase === 'abort') {
    return { ok: false, cancelled: true, error: result.error.message || '已取消' }
  }
  return {
    ok: false,
    error: (result && result.error && result.error.message) || '下载失败',
  }
})

/* ------------------------------------------------------------------ */
/* WebSocket 原生客户端（握手支持自定义头 / 代理 / 证书）               */
/* ------------------------------------------------------------------ */

const wsClients = new Map()

function wsFrameEncode(text) {
  const payload = Buffer.from(String(text), 'utf8')
  const len = payload.length
  let header
  const mask = crypto.randomBytes(4)
  if (len < 126) {
    header = Buffer.alloc(2)
    header[0] = 0x81
    header[1] = 0x80 | len
  } else if (len < 65536) {
    header = Buffer.alloc(4)
    header[0] = 0x81
    header[1] = 0x80 | 126
    header.writeUInt16BE(len, 2)
  } else {
    header = Buffer.alloc(10)
    header[0] = 0x81
    header[1] = 0x80 | 127
    header.writeBigUInt64BE(BigInt(len), 2)
  }
  const masked = Buffer.alloc(len)
  for (let i = 0; i < len; i++) masked[i] = payload[i] ^ mask[i % 4]
  return Buffer.concat([header, mask, masked])
}

function wsControlEncode(opcode, payload) {
  const data = Buffer.from(payload || '')
  const mask = crypto.randomBytes(4)
  const header = Buffer.alloc(2)
  header[0] = 0x80 | opcode
  header[1] = 0x80 | (data.length & 0x7f)
  const masked = Buffer.alloc(data.length)
  for (let i = 0; i < data.length; i++) masked[i] = data[i] ^ mask[i % 4]
  return Buffer.concat([header, mask, masked])
}

function wsConnect(payload) {
  return new Promise((resolve) => {
    const id = payload.id
    let urlObj
    try {
      urlObj = new URL(payload.url)
      if (!['ws:', 'wss:'].includes(urlObj.protocol)) throw new Error('仅支持 ws/wss 地址')
    } catch (err) {
      resolve({ ok: false, status: 0, statusText: '', headers: [], error: { phase: 'protocol', message: err.message || '无效的 WebSocket 地址' } })
      return
    }
    const secure = urlObj.protocol === 'wss:'
    const host = urlObj.hostname
    const port = Number(urlObj.port) || (secure ? 443 : 80)
    const key = crypto.randomBytes(16).toString('base64')
    const timeoutMs = Math.max(100, Number(payload.timeoutMs) || 15000)
    let settled = false
    let socket = null
    const done = (result) => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      resolve(result)
    }
    const fail = (err) => {
      const phase = phaseOf(err)
      done({ ok: false, status: 0, statusText: '', headers: [], error: { phase, message: err.message || String(err) } })
      sendToWindow('net:event', { id, type: 'ws-error', message: err.message || String(err) })
    }
    const timer = setTimeout(() => {
      if (settled) return
      try {
        if (socket) socket.destroy()
      } catch {
        /* ignore */
      }
      const err = Object.assign(new Error(`WebSocket 连接超时（${timeoutMs} ms）`), { code: 'ETIMEDOUT' })
      fail(err)
    }, timeoutMs)

    const start = (connectedSocket, absoluteUri = false) => {
      socket = connectedSocket
      const reqTarget = absoluteUri
        ? `${urlObj.protocol}//${urlObj.host}${urlObj.pathname}${urlObj.search || ''}`
        : `${urlObj.pathname}${urlObj.search || '/'}`
      const headerLines = [
        `GET ${reqTarget} HTTP/1.1`,
        `Host: ${urlObj.host}`,
        'Upgrade: websocket',
        'Connection: Upgrade',
        `Sec-WebSocket-Key: ${key}`,
        'Sec-WebSocket-Version: 13',
      ]
      const seen = new Set(['host', 'upgrade', 'connection', 'sec-websocket-key', 'sec-websocket-version'])
      for (const [k, v] of payload.headers || []) {
        if (!k || seen.has(k.toLowerCase())) continue
        seen.add(k.toLowerCase())
        headerLines.push(`${k}: ${v}`)
      }
      socket.write(headerLines.join('\r\n') + '\r\n\r\n')
      let buf = Buffer.alloc(0)
      let handshaken = false
      const onData = (chunk) => {
        buf = Buffer.concat([buf, chunk])
        if (!handshaken) {
          const idx = buf.indexOf('\r\n\r\n')
          if (idx < 0) return
          const head = buf.slice(0, idx).toString('latin1')
          const lines = head.split('\r\n')
          const statusMatch = /^HTTP\/\d\.\d\s+(\d+)\s*(.*)$/.exec(lines[0] || '')
          const status = statusMatch ? Number(statusMatch[1]) : 0
          const statusText = statusMatch ? statusMatch[2] : ''
          const headers = []
          for (const line of lines.slice(1)) {
            const ci = line.indexOf(':')
            if (ci > 0) headers.push([line.slice(0, ci).trim(), line.slice(ci + 1).trim()])
          }
          const accept = headers.find(([k]) => k.toLowerCase() === 'sec-websocket-accept')?.[1]
          const expected = crypto
            .createHash('sha1')
            .update(key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11')
            .digest('base64')
          if (status !== 101 || accept !== expected) {
            socket.destroy()
            const err = Object.assign(new Error(`WebSocket 握手失败（HTTP ${status}）`), { code: 'PROTOCOL' })
            fail(err)
            return
          }
          handshaken = true
          buf = buf.slice(idx + 4)
          wsClients.set(id, { socket, send: (t) => socket.write(wsFrameEncode(t)) })
          done({ ok: true, status, statusText, headers })
          sendToWindow('net:event', { id, type: 'ws-open', status, statusText, headers })
          if (buf.length) parseFrames()
        } else {
          parseFrames()
        }
      }
      let fragChunks = []
      function parseFrames() {
        while (buf.length >= 2) {
          const b0 = buf[0]
          const b1 = buf[1]
          const fin = (b0 & 0x80) !== 0
          const opcode = b0 & 0x0f
          const masked = (b1 & 0x80) !== 0
          let len = b1 & 0x7f
          let offset = 2
          if (len === 126) {
            if (buf.length < 4) return
            len = buf.readUInt16BE(2)
            offset = 4
          } else if (len === 127) {
            if (buf.length < 10) return
            len = Number(buf.readBigUInt64BE(2))
            offset = 10
          }
          let maskKey = null
          if (masked) {
            if (buf.length < offset + 4) return
            maskKey = buf.subarray(offset, offset + 4)
            offset += 4
          }
          if (buf.length < offset + len) return
          let data = buf.subarray(offset, offset + len)
          buf = buf.subarray(offset + len)
          if (maskKey) {
            const unmasked = Buffer.alloc(len)
            for (let i = 0; i < len; i++) unmasked[i] = data[i] ^ maskKey[i % 4]
            data = unmasked
          }
          if (opcode === 0x8) {
            // close
            sendToWindow('net:event', { id, type: 'ws-close', code: data.length >= 2 ? data.readUInt16BE(0) : 1000, reason: data.length > 2 ? data.subarray(2).toString('utf8') : '' })
            wsClients.delete(id)
            socket.end()
            return
          } else if (opcode === 0x9) {
            socket.write(wsControlEncode(0xa, data))
          } else if (opcode === 0xa) {
            // pong ignore
          } else if (opcode === 0x1 || opcode === 0x2 || opcode === 0x0) {
            fragChunks.push(data)
            if (fin) {
              const full = Buffer.concat(fragChunks)
              fragChunks = []
              sendToWindow('net:event', { id, type: 'ws-message', name: 'recv', text: full.toString('utf8') })
            }
          }
        }
      }
      socket.on('data', onData)
      socket.on('close', () => {
        wsClients.delete(id)
        if (handshaken) sendToWindow('net:event', { id, type: 'ws-close', code: 1000, reason: 'closed' })
        else if (!settled) fail(Object.assign(new Error('连接在握手完成前关闭'), { code: 'ECONNRESET' }))
      })
      socket.on('error', (err) => {
        if (!settled) fail(err)
        else sendToWindow('net:event', { id, type: 'ws-error', message: err.message || String(err) })
      })
    }

    const proxyUrl = payload.proxyUrl && String(payload.proxyUrl).trim()
    const connectPlain = () => {
      if (proxyUrl && !secure) {
        const p = new URL(proxyUrl)
        const psock = net.connect({ host: p.hostname, port: Number(p.port) || 80 })
        psock.once('connect', () => start(psock, true))
        psock.once('error', (err) => fail(err))
        return
      }
      if (!secure) {
        const s = net.connect({ host, port })
        s.once('connect', () => start(s))
        s.once('error', (err) => fail(err))
        return
      }
      if (proxyUrl) {
        connectViaProxy(proxyUrl, host, port, timeoutMs)
          .then((tunnel) => {
            const tlsSock = tls.connect({ socket: tunnel, servername: host, ...tlsOptions(payload) })
            tlsSock.once('error', (err) => fail(err))
            tlsSock.once('secureConnect', () => start(tlsSock))
          })
          .catch(fail)
      } else {
        const tlsSock = tls.connect({ host, port, servername: host, ...tlsOptions(payload) })
        tlsSock.once('error', (err) => fail(err))
        tlsSock.once('secureConnect', () => start(tlsSock))
      }
    }
    connectPlain()
  })
}

ipcMain.handle('net:wsConnect', async (_evt, payload) => wsConnect(payload || {}))
ipcMain.handle('net:wsSend', async (_evt, id, text) => {
  const c = wsClients.get(id)
  if (c) c.send(text)
})
ipcMain.handle('net:wsClose', async (_evt, id) => {
  const c = wsClients.get(id)
  if (c) {
    try {
      c.socket.write(wsControlEncode(0x8, Buffer.from([0x03, 0xe8])))
      c.socket.end()
    } catch {
      /* ignore */
    }
    wsClients.delete(id)
  }
})

/* ------------------------------------------------------------------ */
/* 原始 TCP 客户端（net.Socket；TCP(Socket) / Dubbo Telnet 调试用）      */
/* ------------------------------------------------------------------ */

const tcpClients = new Map()

ipcMain.handle('net:tcpConnect', async (_evt, payload) => {
  const id = String(payload.id || 'tcp')
  const host = String(payload.host)
  const port = Number(payload.port)
  const timeoutMs = Number(payload.timeoutMs) || 15000
  if (!host || !port || Number.isNaN(port)) {
    return { ok: false, error: { phase: 'protocol', message: 'TCP 地址无效：需要 host:port' } }
  }
  return new Promise((resolve) => {
    const socket = net.connect({ host, port })
    let settled = false
    const done = (ok, error) => {
      if (settled) return
      settled = true
      resolve(ok ? { ok: true } : { ok: false, error })
    }
    socket.setTimeout(timeoutMs, () => {
      socket.destroy()
      done(false, { phase: 'timeout', message: `TCP 连接超时（${timeoutMs}ms）：${host}:${port}` })
    })
    socket.on('connect', () => {
      socket.setTimeout(0)
      tcpClients.set(id, { socket })
      sendToWindow('net:event', { id, type: 'tcp-open' })
      done(true)
    })
    socket.on('data', (buf) => {
      sendToWindow('net:event', { id, type: 'tcp-data', data: buf.toString('base64') })
    })
    socket.on('close', () => {
      if (tcpClients.get(id) && tcpClients.get(id).socket === socket) tcpClients.delete(id)
      sendToWindow('net:event', { id, type: 'tcp-close' })
    })
    socket.on('error', (err) => {
      const message = err.message || String(err)
      if (!settled) done(false, { phase: 'connect', message })
      else sendToWindow('net:event', { id, type: 'tcp-error', message })
    })
  })
})

ipcMain.handle('net:tcpSend', async (_evt, id, dataBase64) => {
  const c = tcpClients.get(id)
  if (c) c.socket.write(Buffer.from(String(dataBase64 || ''), 'base64'))
})

ipcMain.handle('net:tcpClose', async (_evt, id) => {
  const c = tcpClients.get(id)
  if (c) {
    try {
      c.socket.destroy()
    } catch {
      /* ignore */
    }
    tcpClients.delete(id)
  }
})

/* ------------------------------------------------------------------ */
/* gRPC（主进程 @grpc/grpc-js；proto 文本解析，无需服务端 reflection）    */
/* ------------------------------------------------------------------ */

let grpcLibsCache = null
function grpcLibs() {
  if (grpcLibsCache) return grpcLibsCache
  const grpc = require('@grpc/grpc-js')
  const loader = require('@grpc/proto-loader')
  let protobuf = null
  let pbErr = null
  try {
    const reqFromLoader = createRequire(require.resolve('@grpc/proto-loader'))
    protobuf = reqFromLoader('protobufjs')
  } catch (err) {
    pbErr = err
  }
  if (!protobuf) {
    try {
      protobuf = require('protobufjs')
    } catch (err) {
      pbErr = err || pbErr
    }
  }
  if (!protobuf) throw pbErr || new Error('无法加载 protobufjs')
  grpcLibsCache = { grpc, loader, protobuf }
  return grpcLibsCache
}

function grpcErrorMessage(err) {
  if (err && err.code === 'MODULE_NOT_FOUND') {
    return (
      '桌面端缺少 gRPC 依赖（@grpc/grpc-js / @grpc/proto-loader / protobufjs）：' +
      ((err && err.message) || String(err))
    )
  }
  return (err && err.message) || String(err)
}

const LOADER_OPTIONS = { keepCase: true, longs: String, enums: String, defaults: true, oneofs: true }

function grpcIsMethodDef(v) {
  return (
    !!v &&
    typeof v === 'object' &&
    typeof v.path === 'string' &&
    (typeof v.requestSerialize === 'function' || 'requestStream' in v)
  )
}

function grpcServiceMethods(defObj) {
  if (!defObj || typeof defObj !== 'object') return null
  if (defObj.format === 'ServiceDefinition' && defObj.methods && typeof defObj.methods === 'object')
    return defObj.methods
  if (defObj.methods && typeof defObj.methods === 'object') {
    const vals = Object.values(defObj.methods)
    if (vals.length && vals.every(grpcIsMethodDef)) return defObj.methods
  }
  const entries = Object.entries(defObj)
  if (entries.length && entries.every(([, v]) => grpcIsMethodDef(v))) {
    return Object.fromEntries(entries)
  }
  return null
}

function grpcTypeName(t) {
  if (!t) return ''
  if (t.type && t.type.name) return String(t.type.name)
  if (t.type && t.type.type && t.type.type.name) return String(t.type.type.name)
  if (t.name) return String(t.name)
  if (typeof t.typeName === 'string') return t.typeName
  return ''
}

/** 从 proto-loader 包定义（新版扁平或旧版嵌套）中摘出全部服务与方法 */
function grpcServiceTree(pkgDef) {
  const services = []
  const seen = new Set()
  const addService = (name, defObj) => {
    const key = String(name || '').replace(/^\.+/, '')
    if (!key || seen.has(key)) return
    const methodsObj = grpcServiceMethods(defObj)
    if (!methodsObj) return
    seen.add(key)
    services.push({
      service: key,
      methods: Object.entries(methodsObj).map(([mn, md]) => ({
        name: mn,
        requestStream: !!md.requestStream,
        responseStream: !!md.responseStream,
        requestType: grpcTypeName(md.requestType),
        responseType: grpcTypeName(md.responseType),
      })),
    })
  }
  const walk = (node, prefix) => {
    if (!node || typeof node !== 'object') return
    for (const [k, v] of Object.entries(node)) {
      if (!v || typeof v !== 'object') continue
      const methodsObj = grpcServiceMethods(v)
      if (methodsObj) {
        const name = k.includes('.') ? k : prefix ? prefix + '.' + k : k
        addService(name, v)
      } else if (!v.format) {
        walk(v, k.includes('.') ? k : prefix ? prefix + '.' + k : k)
      }
    }
  }
  walk(pkgDef, '')
  return services
}

/** 在包定义（兼容扁平键与嵌套树）中定位指定服务的单个方法定义 */
function grpcMethodDef(pkgDef, service, method) {
  const svcName = String(service || '').replace(/^\.+/, '')
  const methodName = String(method || '')
  if (!pkgDef || !svcName || !methodName) return null
  const direct = pkgDef[svcName]
  if (direct) {
    const methods = grpcServiceMethods(direct)
    if (methods && methods[methodName]) return methods[methodName]
  }
  const parts = svcName.split('.').filter(Boolean)
  let node = pkgDef
  for (const p of parts) node = node && node[p]
  if (node) {
    const methods = grpcServiceMethods(node)
    if (methods && methods[methodName]) return methods[methodName]
  }
  let found = null
  const walkFind = (n, prefix) => {
    if (found || !n || typeof n !== 'object') return
    for (const [k, v] of Object.entries(n)) {
      if (found || !v || typeof v !== 'object') continue
      const methods = grpcServiceMethods(v)
      if (methods) {
        const key = k.replace(/^\.+/, '')
        const name = key.includes('.') ? key : prefix ? prefix + '.' + key : key
        if (name === svcName && methods[methodName]) {
          found = methods[methodName]
          return
        }
      } else if (!v.format) {
        const key = k.replace(/^\.+/, '')
        walkFind(v, key.includes('.') ? key : prefix ? prefix + '.' + key : key)
      }
    }
  }
  walkFind(pkgDef, '')
  return found
}

/** 解析 proto 文本 → protobufjs ToDescriptor → proto-loader 包定义 */
function parseProtoDefinition(protoText) {
  const { loader, protobuf } = grpcLibs()
  const text = String(protoText || '')
  if (!text.trim()) throw new Error('Proto 内容为空')
  let parsed
  try {
    parsed = protobuf.parse(text, { keepCase: true, alternateCommentMode: true })
  } catch (err) {
    const msg = (err && err.message) || String(err)
    const line = err && err.line ? `（第 ${err.line} 行）` : ''
    const hasLine = line || /\(line \d+\)/i.test(msg)
    throw new Error('Proto 解析失败' + (hasLine ? '' : '') + (line || '') + '：' + msg)
  }
  if (parsed && Array.isArray(parsed.imports) && parsed.imports.length) {
    throw new Error('暂不支持 proto import：' + parsed.imports.join('、'))
  }
  const root = parsed && parsed.root ? parsed.root : parsed
  let descriptor
  try {
    descriptor = root.toDescriptor('proto3')
  } catch (err) {
    throw new Error('Proto 描述生成失败：' + ((err && err.message) || String(err)))
  }
  if (typeof loader.loadFileDescriptorSetFromObject === 'function') {
    return loader.loadFileDescriptorSetFromObject(descriptor, LOADER_OPTIONS)
  }
  if (typeof loader.loadFileDescriptorSetFromBuffer === 'function' && typeof protobuf.Root !== 'undefined') {
    try {
      const pbDescriptor = createRequire(require.resolve('@grpc/proto-loader'))('protobufjs/ext/descriptor')
      const buf = pbDescriptor.FileDescriptorSet.encode(descriptor).finish()
      return loader.loadFileDescriptorSetFromBuffer(Buffer.from(buf), LOADER_OPTIONS)
    } catch {
      /* fallthrough */
    }
  }
  if (typeof loader.fromJSON === 'function') {
    return loader.fromJSON(root.toJSON(), LOADER_OPTIONS)
  }
  throw new Error('当前 @grpc/proto-loader 版本缺少可用解析接口')
}

function buildGrpcMetadata(grpc, raw) {
  const metadata = new grpc.Metadata()
  if (raw === undefined || raw === null || raw === '') return metadata
  if (typeof raw !== 'string') throw new Error('metadata 必须是 JSON 对象文本')
  let parsed
  try {
    parsed = JSON.parse(raw)
  } catch (err) {
    throw new Error('metadata 不是合法 JSON：' + ((err && err.message) || String(err)))
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    throw new Error('metadata 必须是 JSON 对象文本（例如 {"authorization":"Bearer ..."}）')
  }
  for (const [k, v] of Object.entries(parsed)) {
    if (!k || !/^[0-9A-Za-z_.-]+$/.test(k)) throw new Error('metadata 键名非法：' + k)
    if (v === null || v === undefined) continue
    if (typeof v === 'object') throw new Error('metadata 值必须为字符串、数字或布尔：' + k)
    metadata.set(k, String(v))
  }
  return metadata
}

function buildGrpcCredentials(grpc, payload) {
  const useTls =
    payload.useTls === true ||
    payload.creds === 'tls' ||
    payload.creds === 'ssl' ||
    payload.secure === true ||
    !!payload.tls
  if (!useTls) return grpc.credentials.createInsecure()
  const cfg = payload.tls && typeof payload.tls === 'object' ? payload.tls : {}
  const readPem = (p, label) => {
    if (!p) return null
    try {
      return fs.readFileSync(String(p))
    } catch (err) {
      throw new Error(`无法读取 ${label} 文件 ${p}：${(err && err.message) || err}`)
    }
  }
  const ca = readPem(cfg.caCert || payload.caCert, 'CA 证书')
  const key = readPem(cfg.clientKey || payload.clientKey, '客户端私钥')
  const cert = readPem(cfg.clientCert || payload.clientCert, '客户端证书')
  const rejectUnauthorized = cfg.rejectUnauthorized !== false && payload.rejectUnauthorized !== false
  return grpc.credentials.createSsl(ca, key, cert, { rejectUnauthorized })
}

const grpcCalls = new Map()
let grpcSeq = 0

ipcMain.handle('net:grpcServices', async (_evt, proto) => {
  try {
    const def = parseProtoDefinition(proto)
    return { ok: true, services: grpcServiceTree(def) }
  } catch (err) {
    return { ok: false, error: grpcErrorMessage(err) }
  }
})

ipcMain.handle('net:grpcCancel', async (_evt, id) => {
  const entry = grpcCalls.get(String(id || ''))
  if (entry && typeof entry.cancel === 'function') {
    try {
      entry.cancel()
    } catch {
      /* ignore */
    }
  }
})

ipcMain.handle('net:grpcInvoke', async (_evt, payload) => {
  const p = payload || {}
  const emptyFail = (message, phase = 'protocol') => ({
    ok: false,
    status: 0,
    statusText: '',
    headers: [],
    bodySize: 0,
    error: { phase, message },
  })
  try {
    const { grpc } = grpcLibs()
    const protoText = String(p.proto || '')
    const def = parseProtoDefinition(protoText)
    const mdef = grpcMethodDef(def, p.service, p.method)
    if (!mdef) {
      return emptyFail(`未在 Proto 中找到方法 ${p.service}.${p.method}`)
    }
    if (mdef.requestStream) {
      return emptyFail(
        `暂不支持客户端流/双向流 RPC：${p.service}.${p.method}（当前仅支持一元与服务端流）`,
      )
    }
    const pkg = grpc.loadPackageDefinition(def)
    let svc = pkg
    for (const part of String(p.service || '').replace(/^\.+/, '').split('.').filter(Boolean)) {
      svc = svc && svc[part]
    }
    if (typeof svc !== 'function') {
      return emptyFail('未在 Proto 中找到服务 ' + p.service)
    }
    let msg = {}
    try {
      msg = p.message ? JSON.parse(String(p.message)) : {}
    } catch (e) {
      return emptyFail('请求消息不是合法 JSON：' + ((e && e.message) || String(e)))
    }
    let metadata
    try {
      metadata = buildGrpcMetadata(grpc, p.metadata)
    } catch (e) {
      return emptyFail((e && e.message) || String(e))
    }
    let credentials
    try {
      credentials = buildGrpcCredentials(grpc, p)
    } catch (e) {
      return emptyFail((e && e.message) || String(e))
    }
    const timeoutMs = Number(p.timeoutMs) || 60000
    const deadline = new Date(Date.now() + timeoutMs)
    const address = String(p.address || '').replace(/^grpc:\/\//, '').replace(/^\/+/, '')
    if (!address) return emptyFail('缺少 gRPC 服务地址')
    const client = new svc(address, credentials)
    const method = String(p.method)
    if (typeof client[method] !== 'function') {
      try {
        client.close()
      } catch {
        /* ignore */
      }
      return emptyFail(`服务客户端缺少方法：${method}`)
    }
    const callId = p.id !== undefined && p.id !== null && String(p.id) ? String(p.id) : `grpc-${Date.now().toString(36)}-${++grpcSeq}`
    const started = Date.now()

    const grpcError = (err, canceled) => {
      const code = err && err.code ? Number(err.code) : 0
      const phase = canceled || code === 1 ? 'abort' : code === 4 || code === 14 ? 'connect' : 'protocol'
      return {
        ok: false,
        status: code,
        statusText: canceled || code === 1 ? '已取消' : (err && err.details) || 'gRPC error',
        headers: [],
        bodySize: 0,
        error: {
          phase,
          message:
            canceled || code === 1
              ? '已取消'
              : `${err && err.code ? 'code ' + err.code + ' · ' : ''}${(err && err.details) || (err && err.message) || 'gRPC 调用失败'}`,
        },
      }
    }

    if (mdef.responseStream) {
      // server streaming：收集 data 帧直到 end / error / deadline / cancel
      return await new Promise((resolve) => {
        const events = []
        const chunks = []
        let finished = false
        let canceled = false
        const finish = (result) => {
          if (finished) return
          finished = true
          grpcCalls.delete(callId)
          try {
            client.close()
          } catch {
            /* ignore */
          }
          resolve(result)
        }
        let call
        try {
          call = client[method](msg, metadata, { deadline })
        } catch (err) {
          finish(grpcError(err, false))
          return
        }
        grpcCalls.set(callId, {
          cancel: () => {
            canceled = true
            try {
              call.cancel()
            } catch {
              /* ignore */
            }
          },
        })
        call.on('data', (d) => {
          const text = JSON.stringify(d)
          chunks.push(text)
          events.push({ t: Date.now() - started, kind: 'message', name: 'recv', data: text })
        })
        call.on('end', () => {
          if (canceled) {
            const body = chunks.join('\n')
            finish({
              ...grpcError(Object.assign(new Error('已取消'), { code: 1 }), true),
              bodyText: body,
              bodySize: Buffer.byteLength(body),
              events,
            })
            return
          }
          const body = chunks.join('\n')
          finish({
            ok: true,
            status: 200,
            statusText: 'stream ended',
            headers: [],
            bodyText: body,
            bodySize: Buffer.byteLength(body),
            events,
          })
        })
        call.on('error', (err) => {
          if (canceled || (err && Number(err.code) === 1)) {
            const body = chunks.join('\n')
            finish({
              ...grpcError(err, true),
              bodyText: body,
              bodySize: Buffer.byteLength(body),
              events,
            })
          } else if (chunks.length) {
            const body = chunks.join('\n')
            finish({
              ok: true,
              status: 200,
              statusText: 'stream interrupted',
              headers: [],
              bodyText: body,
              bodySize: Buffer.byteLength(body),
              events,
            })
          } else {
            finish(grpcError(err, false))
          }
        })
      })
    }
    // 一元调用
    return await new Promise((resolve) => {
      let finished = false
      let canceled = false
      const finish = (result) => {
        if (finished) return
        finished = true
        grpcCalls.delete(callId)
        try {
          client.close()
        } catch {
          /* ignore */
        }
        resolve(result)
      }
      let call
      try {
        call = client[method](msg, metadata, { deadline }, (err, resp) => {
          if (err) return finish(grpcError(err, canceled))
          const body = JSON.stringify(resp)
          finish({
            ok: true,
            status: 200,
            statusText: 'OK',
            headers: [],
            bodyText: body,
            bodySize: Buffer.byteLength(body),
            events: [{ t: Date.now() - started, kind: 'message', name: 'recv', data: body }],
          })
        })
      } catch (err) {
        finish(grpcError(err, false))
        return
      }
      grpcCalls.set(callId, {
        cancel: () => {
          canceled = true
          try {
            call.cancel()
          } catch {
            /* ignore */
          }
        },
      })
    })
  } catch (err) {
    return {
      ok: false,
      status: 0,
      statusText: '',
      headers: [],
      bodySize: 0,
      error: {
        phase: 'protocol',
        message: grpcErrorMessage(err),
      },
    }
  }
})

/* ------------------------------------------------------------------ */
/* 工作区（本地文件夹）                                                */
/* ------------------------------------------------------------------ */

require('./workspace-ipc.cjs')({
  ipcMain, dialog, shell, getWindow: () => mainWindow,
  MANIFEST_NAMES, MAX_WORKSPACE_FILE_BYTES, WORKSPACE_BACKUP_DIR,
  assertAuthorizedRoot, authorizeWorkspaceRoot, authorizedRoots, canonicalKey,
  isManagedPath, isPathInside, isTempOrSwapSegment, jsonParseErrorInfo,
  markUserChosenSavePath, readJsonSync, resolveAuthorizedExistingPath,
  resolveManagedFilePath, sendToWindow, sha256Hex, userDataFile, writeJsonSync,
})

/* ------------------------------------------------------------------ */
/* 文件读写（仅保留用户选择的一次性能力；通用任意路径 IPC 已移除）      */
/* ------------------------------------------------------------------ */

ipcMain.handle('fs:openFile', async () => {
  const r = await dialog.showOpenDialog(mainWindow, { properties: ['openFile'] })
  if (r.canceled || !r.filePaths[0]) return null
  const p = r.filePaths[0]
  let size = 0
  try {
    size = (await fsp.stat(p)).size
  } catch {
    /* ignore */
  }
  return { path: p, name: path.basename(p), size }
})

ipcMain.handle('fs:saveAs', async (_evt, defaultName, content) => {
  const r = await dialog.showSaveDialog(mainWindow, {
    title: '另存为',
    defaultPath: defaultName || 'specferry.txt',
  })
  if (r.canceled || !r.filePath) return null
  markUserChosenSavePath(r.filePath)
  await fsp.mkdir(path.dirname(r.filePath), { recursive: true })
  await fsp.writeFile(r.filePath, String(content ?? ''), 'utf8')
  return r.filePath
})

/* ------------------------------------------------------------------ */
/* 安全密钥存储（safeStorage）                                         */
/* ------------------------------------------------------------------ */

const SECRETS_FILE = () => userDataFile('secrets.json')

function safeStorageAvailable() {
  try {
    return !!safeStorage.isEncryptionAvailable()
  } catch {
    return false
  }
}

function loadSecrets() {
  const obj = readJsonSync(SECRETS_FILE(), {})
  return obj && typeof obj === 'object' && !Array.isArray(obj) ? obj : {}
}
function saveSecrets(obj) {
  writeJsonSyncStrict(SECRETS_FILE(), obj)
}

ipcMain.handle('secrets:available', async () => safeStorageAvailable())
ipcMain.handle('secrets:mode', async () => ({
  available: safeStorageAvailable(),
  backend: safeStorageAvailable() ? 'safeStorage' : 'none',
}))
ipcMain.handle('secrets:set', async (_evt, key, value) => {
  try {
    if (typeof key !== 'string' || !key) return false
    if (!safeStorageAvailable()) return false
    const store = loadSecrets()
    store[key] = { enc: safeStorage.encryptString(String(value)).toString('base64') }
    saveSecrets(store)
    return true
  } catch {
    return false
  }
})
ipcMain.handle('secrets:get', async (_evt, key) => {
  try {
    if (typeof key !== 'string' || !key) return null
    const store = loadSecrets()
    const item = store[key]
    if (!item) return null
    if (item.enc) {
      if (!safeStorageAvailable()) return null
      return safeStorage.decryptString(Buffer.from(item.enc, 'base64'))
    }
    // 兼容迁移：仅读取历史明文，新写入不再落 plaintext
    return typeof item.plain === 'string' ? item.plain : null
  } catch {
    return null
  }
})
ipcMain.handle('secrets:remove', async (_evt, key) => {
  const store = loadSecrets()
  delete store[key]
  try {
    saveSecrets(store)
  } catch {
    /* ignore */
  }
})

/* ------------------------------------------------------------------ */
/* 本地 Mock Server                                                    */
/* ------------------------------------------------------------------ */

let mockServer = null
let mockConfig = null
const mockState = { running: false, port: 0, url: '', routes: 0, conflicts: [] }

function matchRoutePath(pattern, actual) {
  const p = String(pattern || '/').split('?')[0].split('/').filter(Boolean)
  const a = String(actual || '/').split('?')[0].split('/').filter(Boolean)
  let i = 0
  let j = 0
  while (i < p.length) {
    const seg = p[i]
    if (seg === '*') return true
    if (seg.startsWith(':')) {
      if (j >= a.length) return false
      i++
      j++
      continue
    }
    if (j >= a.length || p[i] !== a[j]) return false
    i++
    j++
  }
  return j === a.length
}

function normalizeMockRoutes(config) {
  const rawList = []
  if (config && Array.isArray(config.routes)) rawList.push(...config.routes)
  if (config && Array.isArray(config.webhooks)) {
    for (const w of config.webhooks) rawList.push({ ...(w && typeof w === 'object' ? w : {}), webhook: true })
  }
  if (config && Array.isArray(config.webhookRoutes)) {
    for (const w of config.webhookRoutes) rawList.push({ ...(w && typeof w === 'object' ? w : {}), webhook: true })
  }
  const routes = []
  for (const raw of rawList) {
    if (!raw || typeof raw !== 'object') continue
    const webhookFlag =
      raw.webhook === true ||
      (raw.webhook && typeof raw.webhook === 'object') ||
      raw.kind === 'webhook' ||
      raw.type === 'webhook' ||
      String(raw.id || '').startsWith('webhook-')
    const rawPath =
      raw.path ||
      (typeof raw.webhook === 'string' ? raw.webhook : raw.webhook && raw.webhook.path) ||
      raw.webhookPath ||
      '/'
    const pathStr = String(rawPath || '/')
    if (!pathStr.startsWith('/')) throw new Error('Mock 路由路径必须以 / 开头：' + pathStr)
    let headers = []
    if (Array.isArray(raw.headers)) {
      headers = raw.headers
        .filter((x) => Array.isArray(x) && x.length >= 2)
        .map(([k, v]) => [String(k), String(v)])
    } else if (raw.headers && typeof raw.headers === 'object') {
      headers = Object.entries(raw.headers).map(([k, v]) => [String(k), String(v)])
    }
    let body = ''
    if (raw.body !== undefined && raw.body !== null) {
      body = typeof raw.body === 'string' ? raw.body : JSON.stringify(raw.body)
    }
    routes.push({
      id: raw.id !== undefined && raw.id !== null ? String(raw.id) : undefined,
      name: raw.name,
      method: String(raw.method || (webhookFlag ? '*' : 'GET')).toUpperCase(),
      path: pathStr,
      status: Number(raw.status) || 200,
      headers,
      body,
      delayMs: Number(raw.delayMs) || 0,
      webhook: !!webhookFlag,
    })
  }
  // HTTP 路由优先于 Webhook（同路径冲突时先命中 HTTP Mock），保持稳定顺序
  routes.sort((a, b) => Number(!!a.webhook) - Number(!!b.webhook))
  return routes
}

/** D07：检测重复 / 重叠路由（同方法或含通配方法 + 同路径），返回可读冲突说明 */
function detectMockRouteConflicts(routes) {
  const conflicts = []
  for (let i = 0; i < routes.length; i += 1) {
    for (let j = i + 1; j < routes.length; j += 1) {
      const a = routes[i]
      const b = routes[j]
      const am = String(a.method || 'GET').toUpperCase()
      const bm = String(b.method || 'GET').toUpperCase()
      const methodOverlap = am === bm || am === '*' || am === 'ANY' || bm === '*' || bm === 'ANY'
      if (!methodOverlap) continue
      if (a.path !== b.path) continue
      conflicts.push(
        `路由冲突：${am} ${a.path}（${a.id || a.name || '路由 ' + (i + 1)}）与 ${bm} ${b.path}（${b.id || b.name || '路由 ' + (j + 1)}）重叠，按顺序先命中前者`,
      )
    }
  }
  return conflicts
}

function mockStatus() {
  return {
    running: mockState.running,
    port: mockState.port,
    url: mockState.url,
    routes: mockState.routes,
    conflicts: Array.isArray(mockState.conflicts) ? mockState.conflicts : [],
  }
}

function createMockServer(routes) {
  return http.createServer((req, res) => {
    const started = Date.now()
    const urlObj = new URL(req.url || '/', 'http://localhost')
    const method = String(req.method || 'GET').toUpperCase()
    let hit = null
    for (const r of routes) {
      const rm = String(r.method || 'GET').toUpperCase()
      if (rm !== method && rm !== '*' && rm !== 'ANY') continue
      if (matchRoutePath(r.path, urlObj.pathname)) {
        hit = r
        break
      }
    }
    // Webhook：缓存入站请求头与请求体（截断 32KB），随命中事件回传渲染层
    const reqChunks = []
    let reqSize = 0
    req.on('data', (c) => {
      if (reqSize < 32768) {
        reqChunks.push(Buffer.from(c))
        reqSize += c.length
      }
    })
    const respond = () => {
      const status = hit ? Number(hit.status) || 200 : 404
      const body = hit
        ? String(hit.body ?? '')
        : JSON.stringify({ error: 'No mock route matched', method, path: urlObj.pathname })
      const headers = { 'content-type': 'application/json; charset=utf-8', 'access-control-allow-origin': '*' }
      const setHeader = (k, v) => {
        for (const existing of Object.keys(headers)) {
          if (existing.toLowerCase() === k.toLowerCase()) delete headers[existing]
        }
        headers[k] = v
      }
      if (hit && Array.isArray(hit.headers)) {
        for (const [k, v] of hit.headers) {
          if (!k) continue
          if (k.toLowerCase() === 'content-length') continue
          setHeader(k, v)
        }
      }
      headers['content-length'] = Buffer.byteLength(body)
      res.writeHead(status, headers)
      res.end(method === 'HEAD' ? undefined : body)
      const reqBody = Buffer.concat(reqChunks).toString('utf8')
      const reqHeaders = Object.entries(req.headers || {}).map(([k, v]) => [k, String(v)])
      sendToWindow('mock:hit', {
        time: new Date().toLocaleTimeString(),
        method,
        path: urlObj.pathname,
        status,
        routeId: hit ? hit.id : undefined,
        durationMs: Date.now() - started,
        reqHeaders,
        reqBody,
      })
    }
    const delay = hit ? Number(hit.delayMs) || 0 : 0
    let fired = false
    const fire = () => {
      if (fired) return
      fired = true
      if (delay > 0) setTimeout(respond, delay)
      else respond()
    }
    req.on('end', fire)
    req.on('aborted', fire)
    req.resume()
  })
}

function mockListenError(err, port) {
  if (err && err.code === 'EADDRINUSE') {
    return new Error(`端口 ${port} 已被占用，无法启动 Mock Server（请更换端口或关闭占用进程）`)
  }
  if (err && err.code === 'EACCES') {
    return new Error(`无权限监听端口 ${port}：${(err && err.message) || err}`)
  }
  return new Error(`Mock Server 启动失败（端口 ${port}）：${(err && err.message) || err}`)
}

function listenMockServer(routes, port) {
  return new Promise((resolve, reject) => {
    const srv = createMockServer(routes)
    const onError = (err) => {
      srv.removeListener('listening', onListening)
      reject(mockListenError(err, port))
    }
    const onListening = () => {
      srv.removeListener('error', onError)
      const addr = srv.address()
      const actualPort = addr && typeof addr === 'object' ? addr.port : port
      resolve({ server: srv, port: actualPort })
    }
    srv.once('error', onError)
    srv.once('listening', onListening)
    srv.listen(port, '127.0.0.1')
  })
}

function closeMockServer(srv) {
  if (!srv) return Promise.resolve()
  return new Promise((resolve) => {
    let done = false
    let timer = null
    const finish = () => {
      if (done) return
      done = true
      if (timer) clearTimeout(timer)
      resolve()
    }
    timer = setTimeout(finish, 1500)
    try {
      srv.close(() => finish())
      if (srv.closeAllConnections) srv.closeAllConnections()
    } catch {
      finish()
    }
  })
}

function setMockRunning(server, config, actualPort) {
  mockServer = server
  mockConfig = config
  mockState.running = true
  mockState.port = actualPort
  mockState.url = `http://127.0.0.1:${actualPort}`
  mockState.routes = config.routes.length
  mockState.conflicts = detectMockRouteConflicts(config.routes)
}

function setMockStopped() {
  mockServer = null
  mockConfig = null
  mockState.running = false
  mockState.url = ''
  mockState.routes = 0
  mockState.conflicts = []
}

ipcMain.handle('mock:status', async () => mockStatus())

ipcMain.handle('mock:stop', async () => {
  const old = mockServer
  mockServer = null
  await closeMockServer(old)
  setMockStopped()
  return mockStatus()
})

ipcMain.handle('mock:start', async (_evt, config) => {
  const rawPort = config && config.port !== undefined && config.port !== null && config.port !== '' ? config.port : 4010
  const port = Number(rawPort)
  if (!Number.isInteger(port) || port < 0 || port > 65535) {
    throw new Error('Mock 端口无效：' + String(rawPort) + '（应为 0-65535 的整数）')
  }
  const routes = normalizeMockRoutes(config)
  const nextConfig = { port, routes }
  const oldServer = mockServer
  const oldConfig = mockConfig
  if (oldServer) {
    const oldPort = mockState.port
    if (port !== 0 && port !== oldPort) {
      // 不同端口：先启动新服务，成功后再替换旧服务；失败保留旧服务
      const started = await listenMockServer(routes, port)
      await closeMockServer(oldServer)
      setMockRunning(started.server, nextConfig, started.port)
      return mockStatus()
    }
    // 同端口（或临时端口）：先关闭旧服务，失败时尽力恢复旧服务
    await closeMockServer(oldServer)
    mockServer = null
    try {
      const started = await listenMockServer(routes, port)
      setMockRunning(started.server, nextConfig, started.port)
      return mockStatus()
    } catch (err) {
      if (oldConfig) {
        try {
          const restored = await listenMockServer(oldConfig.routes, oldConfig.port)
          setMockRunning(restored.server, oldConfig, restored.port)
        } catch {
          setMockStopped()
        }
      } else {
        setMockStopped()
      }
      throw err
    }
  }
  const started = await listenMockServer(routes, port)
  setMockRunning(started.server, nextConfig, started.port)
  return mockStatus()
})

/* ------------------------------------------------------------------ */
/* 平台连接（安装包 · 主进程限定同源会话通道）                           */
/* ------------------------------------------------------------------ */

const PLATFORM_FILE = () => userDataFile('platform.json')
const PLATFORM_COOKIES_FILE = () => userDataFile('platform-cookies.json')
let platformJarCache = null

function loadPlatformConfig() {
  const cfg = readJsonSync(PLATFORM_FILE(), {})
  return { baseUrl: cfg && typeof cfg.baseUrl === 'string' ? cfg.baseUrl : '' }
}

function getPlatformJar() {
  if (!platformJarCache) {
    platformJarCache = new Map()
    const arr = readJsonSync(PLATFORM_COOKIES_FILE(), [])
    if (Array.isArray(arr)) {
      for (const c of arr) {
        if (!c || typeof c.name !== 'string' || typeof c.value !== 'string' || typeof c.domain !== 'string')
          continue
        const entry = {
          name: c.name,
          value: c.value,
          domain: c.domain.toLowerCase(),
          path: typeof c.path === 'string' && c.path ? c.path : '/',
          expires: typeof c.expires === 'number' ? c.expires : null,
          httpOnly: !!c.httpOnly,
          secure: !!c.secure,
        }
        platformJarCache.set(cookieKey(entry), entry)
      }
    }
  }
  return platformJarCache
}

function persistPlatformJar() {
  try {
    writeJsonSync(
      PLATFORM_COOKIES_FILE(),
      Array.from(getPlatformJar().values()).map((c) => ({
        name: c.name,
        value: c.value,
        domain: c.domain,
        path: c.path,
        expires: c.expires ?? null,
        httpOnly: !!c.httpOnly,
        secure: !!c.secure,
      })),
    )
  } catch {
    /* ignore */
  }
}

function normalizePlatformBaseUrl(raw) {
  if (typeof raw !== 'string') return { ok: false, error: '平台地址必须是字符串' }
  const trimmed = raw.trim()
  if (!trimmed) return { ok: false, error: '平台地址不能为空' }
  // oxlint-disable-next-line no-control-regex -- 显式拒绝控制字符
  if (/[\s\u0000-\u001f]/.test(trimmed)) return { ok: false, error: '平台地址包含非法字符' }
  let u
  try {
    u = new URL(trimmed)
  } catch {
    return { ok: false, error: '平台地址不是合法 URL：' + trimmed }
  }
  if (u.protocol !== 'http:' && u.protocol !== 'https:') {
    return { ok: false, error: '平台地址仅支持 http/https：' + trimmed }
  }
  if (!u.hostname) return { ok: false, error: '平台地址缺少主机名：' + trimmed }
  if (u.username || u.password) return { ok: false, error: '平台地址不能包含用户名或密码' }
  if (u.search || u.hash) return { ok: false, error: '平台地址不能包含查询参数或片段' }
  let pathname = u.pathname.replace(/\/+$/, '')
  if (pathname === '/' || pathname === '') pathname = ''
  return { ok: true, baseUrl: u.origin + pathname }
}

function resolvePlatformTarget(baseUrl, reqPath) {
  if (typeof reqPath !== 'string' || !reqPath) throw new Error('平台请求路径为空')
  if (reqPath.includes('\0') || reqPath.includes('\\') || /[\r\n]/.test(reqPath)) {
    throw new Error('平台请求路径包含非法字符')
  }
  if (!reqPath.startsWith('/')) throw new Error('平台请求路径必须以 / 开头：' + reqPath)
  if (reqPath.startsWith('//')) throw new Error('平台请求路径不允许以 // 开头：' + reqPath)
  if (reqPath.includes('#')) throw new Error('平台请求路径不允许包含片段（#）')
  const qIdx = reqPath.indexOf('?')
  const pathOnly = qIdx >= 0 ? reqPath.slice(0, qIdx) : reqPath
  for (const seg of pathOnly.split('/')) {
    let decoded = seg
    try {
      decoded = decodeURIComponent(seg)
    } catch {
      throw new Error('平台请求路径编码非法：' + reqPath)
    }
    if (decoded === '.' || decoded === '..') {
      throw new Error('平台请求路径不允许包含 . 或 ..：' + reqPath)
    }
    if (decoded.includes('/') || decoded.includes('\\')) {
      throw new Error('平台请求路径编码非法：' + reqPath)
    }
  }
  const base = new URL(baseUrl)
  if (base.protocol !== 'http:' && base.protocol !== 'https:') throw new Error('平台地址仅支持 http/https')
  const basePath = base.pathname.replace(/\/+$/, '')
  const target = new URL(base.origin + basePath + reqPath)
  if (target.origin !== base.origin) throw new Error('平台请求仅允许同源路径')
  if (basePath && !(target.pathname === basePath || target.pathname.startsWith(basePath + '/'))) {
    throw new Error('平台请求路径越出 baseUrl 范围：' + reqPath)
  }
  return target
}

function platformErrorResponse(phase, message) {
  const p = phase || 'network'
  return {
    ok: false,
    status: 0,
    statusText: '',
    headers: [],
    error: {
      phase: p,
      message: message || '平台请求失败',
      timeout: p === 'timeout',
      aborted: p === 'abort',
      network: p === 'dns' || p === 'connect' || p === 'tls' || p === 'network',
    },
  }
}

const platformActive = new Map()

function cancelPlatformState(state) {
  state.cancelled = true
  for (const key of state.keys) {
    const item = netRegistry.get(key)
    if (item && typeof item.abort === 'function') {
      try {
        item.abort()
      } catch {
        /* ignore */
      }
    }
    netRegistry.delete(key)
  }
}

async function performPlatformHttp(state, baseUrl, opts) {
  const method = String(opts.method || 'GET').toUpperCase()
  if (!/^[A-Z]+$/.test(method)) throw new Error('非法 HTTP 方法：' + String(opts.method))
  const target = resolvePlatformTarget(baseUrl, opts.path)
  const filtered = normalizePairHeaders(opts.headers).filter(([k]) => {
    const lk = k.toLowerCase()
    return lk !== 'host' && lk !== 'cookie' && lk !== 'content-length' && lk !== 'x-xsrf-token'
  })
  if (opts.contentType && !filtered.some(([k]) => k.toLowerCase() === 'content-type')) {
    filtered.push(['Content-Type', String(opts.contentType)])
  }
  if (UNSAFE_HTTP_METHODS.has(method) && opts.csrf !== false) {
    let token = jarGetCookie(getPlatformJar(), target, 'XSRF-TOKEN')
    if (!token) {
      try {
        const metaTarget = resolvePlatformTarget(baseUrl, '/v1/meta')
        const metaId = `platform:${state.requestId}:${++state.seq}`
        const metaReq = {
          id: metaId,
          method: 'GET',
          url: metaTarget.href,
          headers: [['Accept', 'application/json']],
          timeoutMs: 5000,
          followRedirects: false,
          stream: false,
          rejectUnauthorized: true,
          __jar: getPlatformJar(),
          __maxBytes: 1024 * 1024,
        }
        state.keys.push(metaId)
        await makeRequestOnce(metaReq, metaTarget, { buffer: null }, 'GET', 0)
        persistPlatformJar()
      } catch {
        /* 触发失败时由后续写请求的错误统一呈现 */
      }
      if (state.cancelled) throw Object.assign(new Error('已取消'), { code: 'ERR_ABORTED' })
      token = jarGetCookie(getPlatformJar(), target, 'XSRF-TOKEN')
    }
    if (token) filtered.push(['X-XSRF-TOKEN', token])
  }
  let buffer = null
  if (opts.bodyBase64 !== undefined && opts.bodyBase64 !== null && opts.bodyBase64 !== '') {
    buffer = Buffer.from(String(opts.bodyBase64), 'base64')
  } else if (opts.bodyText !== undefined && opts.bodyText !== null && opts.bodyText !== '') {
    buffer = Buffer.from(String(opts.bodyText), 'utf8')
  }
  const netId = `platform:${state.requestId}:${++state.seq}`
  const netReq = {
    id: netId,
    method,
    url: target.href,
    headers: filtered,
    timeoutMs: Math.max(100, Number(opts.timeoutMs) || 30000),
    followRedirects: false,
    stream: false,
    rejectUnauthorized: true,
    __jar: getPlatformJar(),
    __maxBytes: 32 * 1024 * 1024,
  }
  state.keys.push(netId)
  const result = await makeRequestOnce(netReq, target, { buffer }, method, 0)
  persistPlatformJar()
  return { result, target, method }
}

function toPlatformResponse(result, responseType) {
  const r = result || {}
  const out = {
    ok: !!r.ok,
    status: Number(r.status) || 0,
    statusText: String(r.statusText || ''),
    headers: Array.isArray(r.headers) ? r.headers : [],
  }
  if (!out.ok) {
    const phase = (r.error && r.error.phase) || 'network'
    const message = (r.error && r.error.message) || '平台请求失败'
    out.error = {
      phase,
      message,
      timeout: phase === 'timeout',
      aborted: phase === 'abort',
      network: phase === 'dns' || phase === 'connect' || phase === 'tls' || phase === 'network',
    }
    return out
  }
  if (responseType === 'base64') {
    if (r.bodyBase64 !== undefined) out.bodyBase64 = r.bodyBase64
    else if (typeof r.bodyText === 'string') out.bodyBase64 = Buffer.from(r.bodyText, 'utf8').toString('base64')
  } else if (responseType === 'text') {
    if (typeof r.bodyText === 'string') out.bodyText = r.bodyText
    else if (r.bodyBase64 !== undefined) out.bodyText = Buffer.from(r.bodyBase64, 'base64').toString('utf8')
  } else {
    if (typeof r.bodyText === 'string') out.bodyText = r.bodyText
    if (r.bodyBase64 !== undefined) out.bodyBase64 = r.bodyBase64
  }
  return out
}

ipcMain.handle('platform:info', async () => {
  const cfg = loadPlatformConfig()
  return { configured: !!cfg.baseUrl, baseUrl: cfg.baseUrl || '' }
})

ipcMain.handle('platform:configure', async (_evt, baseUrl) => {
  const norm = normalizePlatformBaseUrl(baseUrl)
  if (!norm.ok) return { ok: false, error: norm.error }
  const prev = loadPlatformConfig().baseUrl
  try {
    writeJsonSyncStrict(PLATFORM_FILE(), { baseUrl: norm.baseUrl })
  } catch (err) {
    return { ok: false, error: '保存平台配置失败：' + ((err && err.message) || String(err)) }
  }
  if (prev !== norm.baseUrl) {
    getPlatformJar().clear()
    persistPlatformJar()
  }
  return { ok: true, baseUrl: norm.baseUrl }
})

ipcMain.handle('platform:request', async (_evt, payload) => {
  const p = payload || {}
  const requestId = p.requestId !== undefined && p.requestId !== null ? String(p.requestId) : ''
  if (!requestId) return platformErrorResponse('protocol', '缺少 requestId')
  const cfg = loadPlatformConfig()
  if (!cfg.baseUrl) return platformErrorResponse('protocol', '尚未配置平台服务地址（baseUrl）')
  if (platformActive.has(requestId)) {
    return platformErrorResponse('protocol', '相同 requestId 的请求正在处理中：' + requestId)
  }
  const state = { requestId, cancelled: false, keys: [], seq: 0 }
  platformActive.set(requestId, state)
  try {
    const responseType = p.responseType === 'base64' || p.responseType === 'text' ? p.responseType : undefined
    const { result } = await performPlatformHttp(state, cfg.baseUrl, {
      method: p.method,
      path: p.path,
      headers: p.headers,
      bodyText: p.bodyText,
      bodyBase64: p.bodyBase64,
      contentType: p.contentType,
      timeoutMs: p.timeoutMs,
      csrf: true,
    })
    return toPlatformResponse(result, responseType)
  } catch (err) {
    const aborted = state.cancelled || (err && err.code === 'ERR_ABORTED')
    return platformErrorResponse(aborted ? 'abort' : 'protocol', (err && err.message) || String(err))
  } finally {
    if (platformActive.get(requestId) === state) platformActive.delete(requestId)
    for (const key of state.keys) netRegistry.delete(key)
  }
})

ipcMain.handle('platform:cancel', async (_evt, requestId) => {
  const state = platformActive.get(String(requestId || ''))
  if (state) cancelPlatformState(state)
})

ipcMain.handle('platform:test', async () => {
  const cfg = loadPlatformConfig()
  const steps = { meta: false, me: false, csrfCookie: false }
  const shape = (ok, error) => ({
    ok: !!ok,
    steps: { ...steps },
    meta: steps.meta,
    me: steps.me,
    csrfCookie: steps.csrfCookie,
    ...(error ? { error } : {}),
  })
  if (!cfg.baseUrl) return shape(false, '尚未配置平台服务地址（baseUrl）')
  const requestId = 'platform-test-' + Date.now().toString(36) + '-' + crypto.randomBytes(3).toString('hex')
  const state = { requestId, cancelled: false, keys: [], seq: 0 }
  platformActive.set(requestId, state)
  try {
    let metaTarget
    try {
      const meta = await performPlatformHttp(state, cfg.baseUrl, {
        method: 'GET',
        path: '/v1/meta',
        headers: [['Accept', 'application/json']],
        timeoutMs: 5000,
        csrf: false,
      })
      metaTarget = meta.target
      if (meta.result && meta.result.ok && meta.result.status >= 200 && meta.result.status < 300) {
        steps.meta = true
      } else {
        const msg =
          meta.result && meta.result.error
            ? meta.result.error.message
            : `HTTP ${meta.result ? meta.result.status : '?'}`
        return shape(false, 'GET /v1/meta 失败：' + msg)
      }
    } catch (err) {
      return shape(false, 'GET /v1/meta 失败：' + ((err && err.message) || String(err)))
    }
    steps.csrfCookie = !!jarGetCookie(getPlatformJar(), metaTarget, 'XSRF-TOKEN')
    let meError = ''
    try {
      const me = await performPlatformHttp(state, cfg.baseUrl, {
        method: 'GET',
        path: '/v1/auth/me',
        headers: [['Accept', 'application/json']],
        timeoutMs: 8000,
        csrf: false,
      })
      if (me.result && me.result.ok) {
        if (me.result.status >= 200 && me.result.status < 300) steps.me = true
        else if (me.result.status === 401 || me.result.status === 403) steps.me = false
        else meError = `GET /v1/auth/me 返回 HTTP ${me.result.status}`
      } else {
        meError = 'GET /v1/auth/me 失败：' + ((me.result && me.result.error && me.result.error.message) || '未知错误')
      }
    } catch (err) {
      meError = 'GET /v1/auth/me 失败：' + ((err && err.message) || String(err))
    }
    return shape(steps.meta, meError || undefined)
  } finally {
    if (platformActive.get(requestId) === state) platformActive.delete(requestId)
    for (const key of state.keys) netRegistry.delete(key)
  }
})

/* ------------------------------------------------------------------ */
/* 应用信息 / 外链                                                     */
/* ------------------------------------------------------------------ */

ipcMain.handle('app:info', async () => ({
  version: app.getVersion(),
  platform: process.platform,
  userData: app.getPath('userData'),
  isPackaged: app.isPackaged,
  safeStorageAvailable: safeStorageAvailable(),
}))
ipcMain.handle('app:openExternal', async (_evt, url) => {
  openExternalSafe(url)
})
ipcMain.handle('app:showItemInFolder', async (_evt, p) => {
  if (p) shell.showItemInFolder(String(p))
})

/* ------------------------------------------------------------------ */
/* 菜单 / 窗口 / 单实例 / 深链                                         */
/* ------------------------------------------------------------------ */

function emitMenu(action) {
  sendToWindow('app:menu', action)
}

function buildMenu() {
  const template = [
    {
      label: '文件(&F)',
      submenu: [
        { label: '打开工作区…', accelerator: 'CmdOrCtrl+O', click: () => emitMenu('workspace:open') },
        { label: '关闭工作区', click: () => emitMenu('workspace:close') },
        { type: 'separator' },
        { label: '新建请求', accelerator: 'CmdOrCtrl+N', click: () => emitMenu('request:new') },
        { label: '导入…', accelerator: 'CmdOrCtrl+I', click: () => emitMenu('go:import') },
        { label: '导出…', accelerator: 'CmdOrCtrl+E', click: () => emitMenu('go:formats') },
        { type: 'separator' },
        { label: '保存', accelerator: 'CmdOrCtrl+S', click: () => emitMenu('request:save') },
        { type: 'separator' },
        process.platform === 'darwin' ? { role: 'close', label: '关闭窗口' } : { role: 'quit', label: '退出' },
      ],
    },
    {
      label: '编辑(&E)',
      submenu: [
        { role: 'undo', label: '撤销' },
        { role: 'redo', label: '重做' },
        { type: 'separator' },
        { role: 'cut', label: '剪切' },
        { role: 'copy', label: '复制' },
        { role: 'paste', label: '粘贴' },
        { role: 'selectAll', label: '全选' },
      ],
    },
    {
      label: '视图(&V)',
      submenu: [
        { label: '接口调试', click: () => emitMenu('go:api') },
        { label: '环境变量', click: () => emitMenu('go:envs') },
        { label: '自动化测试', click: () => emitMenu('go:test') },
        { label: '导入与导出', click: () => emitMenu('go:formats') },
        { label: '设置', click: () => emitMenu('go:settings') },
        { type: 'separator' },
        { role: 'reload', label: '重新加载' },
        { role: 'toggleDevTools', label: '开发者工具' },
        { type: 'separator' },
        { role: 'resetZoom', label: '实际大小' },
        { role: 'zoomIn', label: '放大' },
        { role: 'zoomOut', label: '缩小' },
        { role: 'togglefullscreen', label: '全屏' },
      ],
    },
    {
      label: '帮助(&H)',
      submenu: [
        { label: '关于 ' + (brand ? brand.renderer.fullName ?? brand.name : 'SpecFerry'), click: () => emitMenu('about') },
        {
          label: '项目主页',
          visible: !brand,
          click: () => openExternalSafe('https://specferry.local'),
        },
      ],
    },
  ]
  Menu.setApplicationMenu(Menu.buildFromTemplate(template))
}

function loadWindowState() {
  const state = readJsonSync(userDataFile('window-state.json'), null)
  if (state && Number.isFinite(state.width) && Number.isFinite(state.height)) return state
  return { width: 1440, height: 900 }
}

function saveWindowState(win) {
  if (!win || win.isDestroyed()) return
  try {
    const bounds = win.getNormalBounds ? win.getNormalBounds() : win.getBounds()
    writeJsonSync(userDataFile('window-state.json'), {
      ...bounds,
      maximized: win.isMaximized(),
    })
  } catch {
    /* ignore */
  }
}

let pendingDeepLink = null
function handleDeepLink(url) {
  const safe = sanitizeDeepLink(url)
  if (!safe) return
  if (mainWindow && !mainWindow.isDestroyed()) {
    if (mainWindow.isMinimized()) mainWindow.restore()
    mainWindow.show()
    mainWindow.focus()
    sendToWindow('app:deepLink', safe)
  } else {
    pendingDeepLink = safe
  }
}

function installResponseSecurity() {
  const csp =
    "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self' data:; connect-src 'self' http: https: ws: wss:; object-src 'none'; base-uri 'self'; frame-ancestors 'none'"
  try {
    session.defaultSession.webRequest.onHeadersReceived((details, callback) => {
      const rt = details && details.resourceType
      if (rt !== 'mainFrame' && rt !== 'subFrame') {
        callback({ responseHeaders: details.responseHeaders })
        return
      }
      const headers = { ...details.responseHeaders }
      for (const k of Object.keys(headers)) {
        if (k.toLowerCase() === 'content-security-policy') delete headers[k]
      }
      headers['Content-Security-Policy'] = [csp]
      callback({ responseHeaders: headers })
    })
  } catch {
    /* ignore */
  }
}

function isAllowedAppUrl(rawUrl) {
  try {
    const u = new URL(rawUrl)
    if (isDev) return u.origin === devOrigin
    if (u.protocol !== 'file:') return false
    const p = path.resolve(fileURLToPath(u))
    const distDir = path.resolve(__dirname, '..', 'dist')
    return isPathInside(distDir, p)
  } catch {
    return false
  }
}

function createWindow() {
  const state = loadWindowState()
  mainWindow = new BrowserWindow({
    width: state.width,
    height: state.height,
    x: state.x,
    y: state.y,
    minWidth: 1024,
    minHeight: 640,
    title: brand ? brand.renderer.fullName ?? brand.name : 'SpecFerry · 契舟',
    ...(brand && { icon: brand.icon }),
    webPreferences: {
      preload: path.join(__dirname, 'preload.cjs'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      additionalArguments: ['--specferry-version=' + app.getVersion()],
    },
  })
  if (state.maximized) mainWindow.maximize()

  // 外链仅在系统浏览器打开；拦截窗口内导航与窗口打开
  mainWindow.webContents.setWindowOpenHandler(({ url }) => {
    openExternalSafe(url)
    return { action: 'deny' }
  })
  const guardNavigation = (event, url) => {
    if (isAllowedAppUrl(url)) return
    event.preventDefault()
    openExternalSafe(url)
  }
  mainWindow.webContents.on('will-navigate', guardNavigation)
  mainWindow.webContents.on('will-redirect', guardNavigation)
  mainWindow.webContents.on('will-attach-webview', (event) => event.preventDefault())

  require('./workspace-close.cjs')({ app, win: mainWindow, ipcMain, dialog })
  mainWindow.on('close', () => saveWindowState(mainWindow))
  mainWindow.on('closed', () => {
    mainWindow = null
  })

  mainWindow.webContents.on('did-finish-load', () => {
    if (pendingDeepLink) {
      sendToWindow('app:deepLink', pendingDeepLink)
      pendingDeepLink = null
    }
  })

  if (isDev) {
    mainWindow.loadURL(devOrigin + '/?shell=desk')
    if (process.env.SPECFERRY_DEVTOOLS !== '0') mainWindow.webContents.openDevTools({ mode: 'detach' })
  } else {
    mainWindow.loadFile(path.join(__dirname, '..', 'dist', 'index.html'), {
      query: { shell: 'desk' },
    })
  }
}

const gotLock = app.requestSingleInstanceLock()
if (!gotLock) {
  app.quit()
} else {
  app.on('second-instance', (_event, argv) => {
    const link = (argv || []).find((a) => typeof a === 'string' && /^specferry:\/\//i.test(a))
    if (mainWindow) {
      if (mainWindow.isMinimized()) mainWindow.restore()
      mainWindow.show()
      mainWindow.focus()
    }
    if (link) handleDeepLink(link)
  })

  app.whenReady().then(() => {
    // 隔离冒烟运行不能改动用户系统中的协议关联。
    if (!brand && process.env.SPECFERRY_SMOKE !== '1') {
      if (process.defaultApp) {
        if (process.argv.length >= 2)
          app.setAsDefaultProtocolClient('specferry', process.execPath, [path.resolve(process.argv[1])])
      } else {
        app.setAsDefaultProtocolClient('specferry')
      }
    }
    installResponseSecurity()
    buildMenu()
    createWindow()
    app.on('activate', () => {
      if (BrowserWindow.getAllWindows().length === 0) createWindow()
    })
  })

  app.on('open-url', (event, url) => {
    event.preventDefault()
    handleDeepLink(url)
  })
}

app.on('window-all-closed', () => {
  if (process.platform !== 'darwin') app.quit()
})

app.on('will-quit', () => {
  if (mockServer) {
    try {
      mockServer.close()
    } catch {
      /* ignore */
    }
  }
})

// 供 sync.cjs 校验 Git 操作工作目录必须位于已授权工作区根内
global.__specferryAuthorizedRoot = (root) => {
  try {
    assertAuthorizedRoot(root)
    return true
  } catch {
    return false
  }
}

// 可选：由独立模块自注册 Git/工作区同步相关 IPC（文件不存在时忽略）
try {
  require('./sync.cjs')
} catch (err) {
  if (err && err.code !== 'MODULE_NOT_FOUND') console.warn('[sync]', err)
}
