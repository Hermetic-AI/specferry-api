/**
 * 认证相关同步加密工具（纯函数、无依赖）：
 * - MD5（Digest Auth）
 * - SHA-256 / HMAC-SHA256（JWT Bearer HS256 签名）
 * - UTF-8 / Base64URL 编解码
 */

const utf8 = new TextEncoder()

function toHex(bytes: Uint8Array): string {
  let out = ''
  for (const b of bytes) out += b.toString(16).padStart(2, '0')
  return out
}

function base64Url(bytes: Uint8Array): string {
  let bin = ''
  for (const b of bytes) bin += String.fromCharCode(b)
  return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
}

/* ---------------- MD5 ---------------- */
const MD5_S = [
  7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14,
  20, 5, 9, 14, 20, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 6, 10, 15, 21, 6,
  10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21,
]
const MD5_K = new Uint32Array(64)
for (let i = 0; i < 64; i++) MD5_K[i] = Math.floor(Math.abs(Math.sin(i + 1)) * 2 ** 32) >>> 0

export function md5Hex(input: string): string {
  const msg = utf8.encode(input)
  const bitLen = msg.length * 8
  const withPad = new Uint8Array((((msg.length + 8) >> 6) + 1) * 64)
  withPad.set(msg)
  withPad[msg.length] = 0x80
  const view = new DataView(withPad.buffer)
  view.setUint32(withPad.length - 8, bitLen >>> 0, true)
  view.setUint32(withPad.length - 4, Math.floor(bitLen / 2 ** 32), true)
  let a0 = 0x67452301
  let b0 = 0xefcdab89
  let c0 = 0x98badcfe
  let d0 = 0x10325476
  const M = new Uint32Array(16)
  for (let off = 0; off < withPad.length; off += 64) {
    for (let i = 0; i < 16; i++) M[i] = view.getUint32(off + i * 4, true)
    let A = a0
    let B = b0
    let C = c0
    let D = d0
    for (let i = 0; i < 64; i++) {
      let F = 0
      let g = 0
      if (i < 16) {
        F = (B & C) | (~B & D)
        g = i
      } else if (i < 32) {
        F = (D & B) | (~D & C)
        g = (5 * i + 1) % 16
      } else if (i < 48) {
        F = B ^ C ^ D
        g = (3 * i + 5) % 16
      } else {
        F = C ^ (B | ~D)
        g = (7 * i) % 16
      }
      const tmp = D
      D = C
      C = B
      const sum = (A + F + MD5_K[i]! + M[g]!) >>> 0
      const s = MD5_S[i]!
      B = (B + ((sum << s) | (sum >>> (32 - s)))) >>> 0
      A = tmp
    }
    a0 = (a0 + A) >>> 0
    b0 = (b0 + B) >>> 0
    c0 = (c0 + C) >>> 0
    d0 = (d0 + D) >>> 0
  }
  const out = new Uint8Array(16)
  const ov = new DataView(out.buffer)
  ov.setUint32(0, a0, true)
  ov.setUint32(4, b0, true)
  ov.setUint32(8, c0, true)
  ov.setUint32(12, d0, true)
  return toHex(out)
}

/* ---------------- SHA-256 ---------------- */
const SHA_K = new Uint32Array([
  0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
  0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
  0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
  0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
  0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
  0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
  0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
  0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
])

export function sha256Bytes(bytes: Uint8Array): Uint8Array {
  const bitLen = bytes.length * 8
  const padded = new Uint8Array((((bytes.length + 8) >> 6) + 1) * 64)
  padded.set(bytes)
  padded[bytes.length] = 0x80
  const dv = new DataView(padded.buffer)
  dv.setUint32(padded.length - 8, Math.floor(bitLen / 2 ** 32), false)
  dv.setUint32(padded.length - 4, bitLen >>> 0, false)
  const H = new Uint32Array([
    0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
  ])
  const W = new Uint32Array(64)
  for (let off = 0; off < padded.length; off += 64) {
    for (let i = 0; i < 16; i++) W[i] = dv.getUint32(off + i * 4, false)
    for (let i = 16; i < 64; i++) {
      const w15 = W[i - 15]!
      const w2 = W[i - 2]!
      const s0 = ((w15 >>> 7) | (w15 << 25)) ^ ((w15 >>> 18) | (w15 << 14)) ^ (w15 >>> 3)
      const s1 = ((w2 >>> 17) | (w2 << 15)) ^ ((w2 >>> 19) | (w2 << 13)) ^ (w2 >>> 10)
      W[i] = (W[i - 16]! + s0 + W[i - 7]! + s1) >>> 0
    }
    let a = H[0]!
    let b = H[1]!
    let c = H[2]!
    let d = H[3]!
    let e = H[4]!
    let f = H[5]!
    let g = H[6]!
    let h = H[7]!
    for (let i = 0; i < 64; i++) {
      const S1 = ((e >>> 6) | (e << 26)) ^ ((e >>> 11) | (e << 21)) ^ ((e >>> 25) | (e << 7))
      const ch = (e & f) ^ (~e & g)
      const temp1 = (h + S1 + ch + SHA_K[i]! + W[i]!) >>> 0
      const S0 = ((a >>> 2) | (a << 30)) ^ ((a >>> 13) | (a << 19)) ^ ((a >>> 22) | (a << 10))
      const maj = (a & b) ^ (a & c) ^ (b & c)
      const temp2 = (S0 + maj) >>> 0
      h = g
      g = f
      f = e
      e = (d + temp1) >>> 0
      d = c
      c = b
      b = a
      a = (temp1 + temp2) >>> 0
    }
    H[0] = (H[0]! + a) >>> 0
    H[1] = (H[1]! + b) >>> 0
    H[2] = (H[2]! + c) >>> 0
    H[3] = (H[3]! + d) >>> 0
    H[4] = (H[4]! + e) >>> 0
    H[5] = (H[5]! + f) >>> 0
    H[6] = (H[6]! + g) >>> 0
    H[7] = (H[7]! + h) >>> 0
  }
  const out = new Uint8Array(32)
  const ov = new DataView(out.buffer)
  for (let i = 0; i < 8; i++) ov.setUint32(i * 4, H[i]!, false)
  return out
}

export function hmacSha256(key: Uint8Array, data: Uint8Array): Uint8Array {
  const block = 64
  let k = key
  if (k.length > block) k = sha256Bytes(k)
  const ipad = new Uint8Array(block)
  const opad = new Uint8Array(block)
  for (let i = 0; i < block; i++) {
    const kb = i < k.length ? k[i]! : 0
    ipad[i] = kb ^ 0x36
    opad[i] = kb ^ 0x5c
  }
  const inner = new Uint8Array(block + data.length)
  inner.set(ipad)
  inner.set(data, block)
  const innerHash = sha256Bytes(inner)
  const outer = new Uint8Array(block + innerHash.length)
  outer.set(opad)
  outer.set(innerHash, block)
  return sha256Bytes(outer)
}

export function utf8Bytes(s: string): Uint8Array {
  return utf8.encode(s)
}

/** HS256 签名 JWT：payload 必须是 JSON 对象 */
export function signJwtHs256(payloadText: string, secret: string): { token?: string; error?: string } {
  const trimmed = String(payloadText ?? '').trim()
  if (!trimmed) return { error: 'JWT Payload 不能为空' }
  let payload: unknown
  try {
    payload = JSON.parse(trimmed)
  } catch (err) {
    return { error: 'JWT Payload JSON 格式错误：' + (err instanceof Error ? err.message : String(err)) }
  }
  if (!payload || typeof payload !== 'object' || Array.isArray(payload))
    return { error: 'JWT Payload 必须是 JSON 对象' }
  if (!secret) return { error: 'JWT Secret 不能为空' }
  const header = base64Url(utf8.encode(JSON.stringify({ alg: 'HS256', typ: 'JWT' })))
  const body = base64Url(utf8.encode(JSON.stringify(payload)))
  const data = `${header}.${body}`
  const sig = base64Url(hmacSha256(utf8.encode(secret), utf8.encode(data)))
  return { token: `${data}.${sig}` }
}

/** 解析 WWW-Authenticate: Digest 质询字段 */
export function parseDigestChallenge(header: string): Record<string, string> {
  const out: Record<string, string> = {}
  const src = String(header ?? '').replace(/^Digest\s+/i, '')
  const re = /([a-zA-Z0-9_-]+)\s*=\s*(?:"([^"]*)"|([^,\s]*))/g
  let m: RegExpExecArray | null
  while ((m = re.exec(src))) {
    out[m[1]!.toLowerCase()] = m[2] !== undefined ? m[2]! : (m[3] ?? '')
  }
  return out
}

/** 构造 Digest Auth Authorization 头（qop=auth 或兼容无 qop） */
export function buildDigestAuth(input: {
  username: string
  password: string
  method: string
  uri: string
  realm: string
  nonce: string
  opaque?: string
  qop?: string
  algorithm?: string
}): string {
  const algorithm = (input.algorithm || 'MD5').toUpperCase()
  const ha1 = md5Hex(`${input.username}:${input.realm}:${input.password}`)
  const ha2 = md5Hex(`${input.method.toUpperCase()}:${input.uri}`)
  const nc = '00000001'
  const cnonce = Math.random().toString(36).slice(2, 18).padEnd(16, '0')
  const qop = input.qop ?? ''
  const response = qop
    ? md5Hex(`${ha1}:${input.nonce}:${nc}:${cnonce}:${qop}:${ha2}`)
    : md5Hex(`${ha1}:${input.nonce}:${ha2}`)
  const parts = [
    `username="${input.username}"`,
    `realm="${input.realm}"`,
    `nonce="${input.nonce}"`,
    `uri="${input.uri}"`,
    `response="${response}"`,
  ]
  if (qop) parts.push(`qop=${qop}`, `nc=${nc}`, `cnonce="${cnonce}"`)
  if (input.opaque) parts.push(`opaque="${input.opaque}"`)
  if (algorithm) parts.push(`algorithm=${algorithm}`)
  return 'Digest ' + parts.join(', ')
}
