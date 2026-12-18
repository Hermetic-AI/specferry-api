/**
 * 密钥脱敏不变量（报告"密钥治理领先"能力的回归锁定）：
 * 占位值识别、最长优先掩码、secret 收集、递归脱敏不修改入参、认证凭据字段兜底。
 */
import { describe, expect, it } from 'vitest'
import {
  SECRET_MASK,
  collectSecretValues,
  isPlaceholderSecretValue,
  maskSecretsDeep,
  maskText,
} from '@/vars/mask'

describe('isPlaceholderSecretValue', () => {
  it('常见占位值与纯星号串识别为占位', () => {
    for (const v of [SECRET_MASK, '******', '<secret>', '<masked>', '***', '*****', '  ********  ']) {
      expect(isPlaceholderSecretValue(v)).toBe(true)
    }
  })
  it('真实值 / 空串 / 非字符串不是占位', () => {
    expect(isPlaceholderSecretValue('real-token')).toBe(false)
    expect(isPlaceholderSecretValue('')).toBe(false)
    expect(isPlaceholderSecretValue(null)).toBe(false)
    expect(isPlaceholderSecretValue(123)).toBe(false)
  })
})

describe('maskText', () => {
  it('最长优先：短密钥是长密钥子串时不残留尾部明文', () => {
    const out = maskText('authorization: token123', ['token', 'token123'])
    expect(out).toBe('authorization: ' + SECRET_MASK)
    expect(out).not.toContain('123')
  })
  it('忽略长度不足 2 的密钥并去重', () => {
    expect(maskText('a ab ab', ['a', 'ab', 'ab'])).toBe('a ' + SECRET_MASK + ' ' + SECRET_MASK)
  })
  it('空文本原样返回', () => {
    expect(maskText('', ['x'])).toBe('')
  })
})

describe('collectSecretValues', () => {
  it('递归收集 secret 变量值，跳过占位值与非 secret', () => {
    const data = {
      envs: [
        { key: 'token', value: 'real-1', secret: true },
        { key: 'masked', value: SECRET_MASK, secret: true },
        { key: 'plain', value: 'public', secret: false },
      ],
      nested: { deep: { key: 'k', value: 'real-2', secret: true } },
    }
    expect(collectSecretValues(data).sort()).toEqual(['real-1', 'real-2'])
  })
  it('非对象输入返回空', () => {
    expect(collectSecretValues(null)).toEqual([])
    expect(collectSecretValues('text')).toEqual([])
  })
})

describe('maskSecretsDeep', () => {
  it('secret 变量掩码、空值保持空、非 secret 不变', () => {
    const input = {
      envs: [
        { key: 'token', value: 'real', secret: true },
        { key: 'empty', value: '', secret: true },
        { key: 'base', value: 'https://api.example.com', secret: false },
      ],
    }
    const out = maskSecretsDeep(input)
    expect(out.envs[0]?.value).toBe(SECRET_MASK)
    expect(out.envs[1]?.value).toBe('')
    expect(out.envs[2]?.value).toBe('https://api.example.com')
  })
  it('认证凭据字段即使无 secret 标记也掩码', () => {
    const out = maskSecretsDeep({
      auth: { password: 'p', apiKeyValue: 'k', jwtSecret: 'j', jwtToken: 't', oauth2Token: 'o', token: 'x', username: 'u' },
    })
    const auth = out.auth as Record<string, string>
    for (const f of ['password', 'apiKeyValue', 'jwtSecret', 'jwtToken', 'oauth2Token', 'token']) {
      expect(auth[f]).toBe(SECRET_MASK)
    }
    expect(auth.username).toBe('u')
  })
  it('不修改入参（返回新对象）', () => {
    const input = { key: 'token', value: 'real', secret: true }
    const out = maskSecretsDeep(input)
    expect(input.value).toBe('real')
    expect(out).not.toBe(input)
  })
  it('null / undefined / 原始值原样返回', () => {
    expect(maskSecretsDeep(null)).toBeNull()
    expect(maskSecretsDeep(undefined)).toBeUndefined()
    expect(maskSecretsDeep(42)).toBe(42)
  })
})