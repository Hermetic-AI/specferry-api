/**
 * 手写加密实现的已知答案锁定（RFC / 标准向量）：
 * MD5（RFC 1321）、SHA-256（FIPS 180-4）、HMAC-SHA256（RFC 4231）、
 * HS256 JWT（jwt.io 参考向量）、Digest Auth（RFC 2617 §3.5 示例）。
 * 这些是认证正确性的根基，任何实现改动必须通过这些向量。
 */
import { describe, expect, it } from 'vitest'
import {
  buildDigestAuth,
  hmacSha256,
  md5Hex,
  parseDigestChallenge,
  sha256Bytes,
  signJwtHs256,
  utf8Bytes,
} from '@/utils/authCrypto'

const hex = (b: Uint8Array): string => Array.from(b, (x) => x.toString(16).padStart(2, '0')).join('')

describe('md5Hex（RFC 1321 向量）', () => {
  it.each([
    ['', 'd41d8cd98f00b204e9800998ecf8427e'],
    ['abc', '900150983cd24fb0d6963f7d28e17f72'],
    ['message digest', 'f96b697d7cb7938d525a2f31aaf161d0'],
    ['The quick brown fox jumps over the lazy dog', '9e107d9d372bb6826bd81d3542a419d6'],
  ])('md5(%j) = %s', (input, expected) => {
    expect(md5Hex(input)).toBe(expected)
  })
})

describe('sha256Bytes（FIPS 180-4 向量）', () => {
  it('abc', () => {
    expect(hex(sha256Bytes(utf8Bytes('abc')))).toBe(
      'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad',
    )
  })
  it('空串', () => {
    expect(hex(sha256Bytes(utf8Bytes('')))).toBe(
      'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855',
    )
  })
})

describe('hmacSha256（RFC 4231 向量）', () => {
  it('case 2：短密钥 Jefe', () => {
    expect(hex(hmacSha256(utf8Bytes('Jefe'), utf8Bytes('what do ya want for nothing?')))).toBe(
      '5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843',
    )
  })
  it('case 6：超块长密钥先哈希', () => {
    const key = new Uint8Array(131).fill(0xaa)
    expect(hex(hmacSha256(key, utf8Bytes('Test Using Larger Than Block-Size Key - Hash Key First')))).toBe(
      '60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54',
    )
  })
})

describe('signJwtHs256', () => {
  it('jwt.io 参考向量（your-256-bit-secret）', () => {
    const r = signJwtHs256(
      '{"sub":"1234567890","name":"John Doe","iat":1516239022}',
      'your-256-bit-secret',
    )
    expect(r.token).toBe(
      'eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4gRG9lIiwiaWF0IjoxNTE2MjM5MDIyfQ.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c',
    )
  })
  it('空 payload / 非法 JSON / 数组 / 空 secret 分别报错', () => {
    expect(signJwtHs256('  ', 's').error).toContain('不能为空')
    expect(signJwtHs256('{bad', 's').error).toContain('JSON 格式错误')
    expect(signJwtHs256('[1,2]', 's').error).toContain('必须是 JSON 对象')
    expect(signJwtHs256('{"a":1}', '').error).toContain('Secret 不能为空')
  })
})

describe('Digest Auth（RFC 2617）', () => {
  it('parseDigestChallenge：引号 / 非引号值，键小写，去 Digest 前缀', () => {
    const c = parseDigestChallenge(
      'Digest realm="testrealm@host.com", qop="auth,auth-int", nonce="dcd98b7102dd2f0e8b11d0f600bfb0c093", opaque="5ccc069c403ebaf9f0171e9517f40e41", algorithm=MD5',
    )
    expect(c.realm).toBe('testrealm@host.com')
    expect(c.qop).toBe('auth,auth-int')
    expect(c.nonce).toBe('dcd98b7102dd2f0e8b11d0f600bfb0c093')
    expect(c.opaque).toBe('5ccc069c403ebaf9f0171e9517f40e41')
    expect(c.algorithm).toBe('MD5')
  })
  it('buildDigestAuth 无 qop：RFC 2617 §3.5 示例 response 精确匹配', () => {
    const header = buildDigestAuth({
      username: 'Mufasa',
      password: 'Circle Of Life',
      method: 'GET',
      uri: '/dir/index.html',
      realm: 'testrealm@host.com',
      nonce: 'dcd98b7102dd2f0e8b11d0f600bfb0c093',
      opaque: '5ccc069c403ebaf9f0171e9517f40e41',
    })
    expect(header).toContain('response="670fd8c2df070c60b045671b8b24ff02"')
    expect(header).toContain('username="Mufasa"')
    expect(header).toContain('uri="/dir/index.html"')
    expect(header).toContain('opaque="5ccc069c403ebaf9f0171e9517f40e41"')
    expect(header).toContain('algorithm=MD5')
    expect(header).not.toContain('qop=')
    expect(header).not.toContain('cnonce=')
  })
  it('buildDigestAuth 有 qop：携带 qop / nc / 16 位 cnonce', () => {
    const header = buildDigestAuth({
      username: 'Mufasa',
      password: 'Circle Of Life',
      method: 'GET',
      uri: '/dir/index.html',
      realm: 'testrealm@host.com',
      nonce: 'dcd98b7102dd2f0e8b11d0f600bfb0c093',
      qop: 'auth',
    })
    expect(header).toContain('qop=auth')
    expect(header).toContain('nc=00000001')
    expect(header).toMatch(/cnonce="[a-z0-9]{16}"/)
  })
})