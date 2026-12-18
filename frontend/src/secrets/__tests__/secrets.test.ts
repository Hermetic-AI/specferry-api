/**
 * 密钥引用（SecretRef）与迁移辅助：引用格式稳定、内存解析、递归收集/缺失扫描、
 * api 字段转引用与还原、Web 端不产生持久引用（store 返回 false）。
 */
import { afterEach, describe, expect, it } from 'vitest'
import {
  SECRET_REF_PREFIX,
  apiSecretFieldsToRefs,
  collectRefKeys,
  collectRefs,
  getCachedSecret,
  hydrateApisSecrets,
  isSecretRef,
  makeSecretRef,
  removeSecret,
  resolveRef,
  scanMissingRefs,
  secretKeyFor,
  secretKeyFromRef,
  setCachedSecret,
  storeSecret,
} from '@/secrets'

const touchedKeys: string[] = []

function setTempSecret(key: string, value: string): void {
  touchedKeys.push(key)
  setCachedSecret(key, value)
}

afterEach(async () => {
  for (const key of touchedKeys.splice(0)) await removeSecret(key)
})

describe('SecretRef 基础 API', () => {
  it('makeSecretRef / isSecretRef / secretKeyFromRef 往返稳定', () => {
    expect(makeSecretRef('api:a:token')).toBe(`${SECRET_REF_PREFIX}api:a:token`)
    expect(isSecretRef(`${SECRET_REF_PREFIX}api:a:token`)).toBe(true)
    expect(isSecretRef('plain-token')).toBe(false)
    expect(isSecretRef(`${SECRET_REF_PREFIX}`)).toBe(false)
    expect(secretKeyFromRef(`${SECRET_REF_PREFIX}k1`)).toBe('k1')
    expect(secretKeyFromRef('not-ref')).toBe('')
    // 重复前缀被归一，避免 sfsecret:sfsecret:x
    expect(makeSecretRef('sfsecret:k1')).toBe(`${SECRET_REF_PREFIX}k1`)
  })

  it('secretKeyFor 清理冒号与空白，丢弃空段', () => {
    expect(secretKeyFor(['api', ' a:b ', '', 'token'])).toBe('api:a_b:token')
  })

  it('resolveRef：普通值原样返回，引用缺失返回空串（不回落占位符）', async () => {
    setTempSecret('cache:k1', 'real-value')
    expect(resolveRef('plain')).toBe('plain')
    expect(resolveRef(makeSecretRef('cache:k1'))).toBe('real-value')
    expect(resolveRef(makeSecretRef('cache:missing'))).toBe('')
    expect(getCachedSecret('cache:k1')).toBe('real-value')
  })

  it('collectRefs / collectRefKeys / scanMissingRefs 递归并去重', () => {
    const obj = {
      a: makeSecretRef('one'),
      b: [makeSecretRef('two'), { c: makeSecretRef('one') }],
      plain: 'x',
    }
    expect(collectRefs(obj).sort()).toEqual([makeSecretRef('one'), makeSecretRef('two')].sort())
    expect(collectRefKeys(obj).sort()).toEqual(['one', 'two'])
    setTempSecret('one', 'v1')
    expect(scanMissingRefs(obj)).toEqual(['two'])
  })
})

describe('key 保护与还原（迁移辅助）', () => {
  it('apiSecretFieldsToRefs 不修改入参，将 token / authConfig.password / 敏感头替换为引用', () => {
    const store = new Map<string, string>()
    const input = [
      {
        id: 'api-1',
        token: 'tok-abc',
        authConfig: { password: 'pw-xyz', username: 'alice' },
        headers: [
          ['Authorization', 'Bearer tok-abc', 'Header', ''],
          ['X-Normal', 'keep-me', 'Header', ''],
        ] as [string, string, string, string][],
        params: [['Cookie', 'sid=1; token=2', 'Header', '']],
      },
    ]
    const before = JSON.stringify(input)
    const { apis, protectedCount } = apiSecretFieldsToRefs(input, {
      store: (key, value) => {
        store.set(key, value)
        return true
      },
    })
    expect(JSON.stringify(input)).toBe(before)
    expect(protectedCount).toBeGreaterThan(0)
    const out = apis[0] as Record<string, unknown>
    expect(isSecretRef(out.token)).toBe(true)
    const authConfig = out.authConfig as Record<string, string>
    expect(isSecretRef(authConfig.password)).toBe(true)
    expect(authConfig.username).toBe('alice')
    const headers = out.headers as [string, string, string, string][]
    expect(isSecretRef(headers[0]?.[1])).toBe(true)
    expect(headers[1]?.[1]).toBe('keep-me')
    // 存入的值是明文，引用可由缓存还原（tryProtect 同步写内存缓存）
    expect(resolveRef(out.token as string)).toBe('tok-abc')
    const storeValues = [...store.values()]
    expect(storeValues).toContain('tok-abc')
    expect(storeValues).toContain('pw-xyz')

    const restored = hydrateApisSecrets(apis) as typeof input
    expect(restored[0]?.token).toBe('tok-abc')
    expect(restored[0]?.authConfig.password).toBe('pw-xyz')
    expect(restored[0]?.headers[0]?.[1]).toBe('Bearer tok-abc')
  })

  it('变量表达式与占位符不被转为引用（留待运行时解析/人工补填）', () => {
    const { apis, protectedCount } = apiSecretFieldsToRefs(
      [{ id: 'api-2', token: '{{accessToken}}', headers: [['X-API-Key', '{{SECRET}}', 'Header', '']] }],
      { store: () => true },
    )
    expect(protectedCount).toBe(0)
    const out = apis[0] as { token: string; headers: [string, string][] }
    expect(out.token).toBe('{{accessToken}}')
    expect(out.headers[0]?.[1]).toBe('{{SECRET}}')
  })

  it('hydrateApisSecrets 缺失的引用置空并记录 missing，不把 ref 字符串发给目标', () => {
    const missing: string[] = []
    const out = hydrateApisSecrets(
      [{ token: makeSecretRef('not-cached-key'), keep: 'text' }],
      { missing },
    ) as { token: string; keep: string }[]
    expect(out[0]?.token).toBe('')
    expect(out[0]?.keep).toBe('text')
    expect(missing).toEqual(['not-cached-key'])
  })

  it('Web / 无桌面桥：storeSecret 返回 false 且不产生持久引用（仅内存缓存）', async () => {
    const ok = await storeSecret('web:temp', 'plain-secret')
    touchKeyCleanup('web:temp')
    expect(ok).toBe(false)
    expect(resolveRef(makeSecretRef('web:temp'))).toBe('plain-secret')
    await removeSecret('web:temp')
  })
})

function touchKeyCleanup(key: string): void {
  touchedKeys.push(key)
}
