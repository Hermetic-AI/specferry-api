/**
 * 本地持久化 / 迁移 / 备份边界（mock localStorage 行为，不依赖真实浏览器）：
 * 损坏数据回退、写入失败、导出脱敏与 desktop.net 敏感字段剔除、导入校验与失败回滚、
 * 旧三元组环境迁移。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  exportAll,
  importAll,
  loadLocal,
  readRaw,
  readState,
  removeState,
  writeRaw,
  writeState,
} from '@/storage/persist'
import { envFromTuple } from '@/mocks/project'

const SECRET = 'plain-secret-value-123'

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  localStorage.clear()
})

/** 可注入失败的内存 Storage（happy-dom 的 localStorage 方法不经过可 spy 的原型） */
function createMemoryStorage(opts: {
  initial?: Record<string, string>
  failWhen?: (key: string, writeIndex: number) => boolean
} = {}): { storage: Storage; writeCount: () => number } {
  const data = new Map(Object.entries(opts.initial ?? {}))
  let writes = 0
  const storage = {
    get length(): number {
      return data.size
    },
    clear: () => data.clear(),
    getItem: (k: string) => (data.has(k) ? data.get(k)! : null),
    key: (i: number) => [...data.keys()][i] ?? null,
    removeItem: (k: string) => {
      data.delete(k)
    },
    setItem: (k: string, v: string) => {
      writes += 1
      if (opts.failWhen?.(k, writes)) throw new Error('QuotaExceededError')
      data.set(k, String(v))
    },
  } as unknown as Storage
  return { storage, writeCount: () => writes }
}

describe('本地读写与损坏回退', () => {
  it('缺失或损坏 JSON 时 loadLocal 回退种子；readState 校验失败返回 null', () => {
    const seed = (): { ok: boolean } => ({ ok: true })
    expect(loadLocal('missing.key', seed)).toEqual({ ok: true })
    localStorage.setItem('specferry.broken', '{not-json')
    expect(loadLocal('broken', seed)).toEqual({ ok: true })
    expect(readState('broken')).toBeNull()

    expect(writeState('typed', { count: 2 })).toBe(true)
    const isCount = (v: unknown): v is { count: number } =>
      !!v && typeof v === 'object' && typeof (v as { count?: unknown }).count === 'number'
    expect(readState('typed', isCount)).toEqual({ count: 2 })
    expect(readState('typed', ((v: unknown) => Array.isArray(v)) as never)).toBeNull()
  })

  it('配额不足 / setItem 抛错时 writeRaw 返回 false 且不抛异常', () => {
    const { storage } = createMemoryStorage({ failWhen: () => true })
    vi.stubGlobal('localStorage', storage)
    expect(writeRaw('k', '{}')).toBe(false)
    expect(writeState('k', { a: 1 })).toBe(false)
  })

  it('readRaw / removeState 读写与清理', () => {
    expect(writeRaw('raw.k', '{"x":1}')).toBe(true)
    expect(readRaw('raw.k')).toBe('{"x":1}')
    removeState('raw.k')
    expect(readRaw('raw.k')).toBeNull()
  })
})

describe('导出备份：默认脱敏与 desktop.net 敏感字段剔除', () => {
  it('默认导出脱敏业务密钥；desktop.net 始终剔除 pfxPassword / 本机路径 / 最近目录', () => {
    localStorage.setItem(
      'specferry.workbench.v1',
      JSON.stringify({
        items: [
          {
            g: 0,
            m: 'GET',
            name: '查询',
            url: '{{baseUrl}}/orders',
            params: [],
            headers: [['Authorization', `Bearer ${SECRET}`, 'Header', '']],
            body: '',
            auth: 'Bearer Token',
            token: SECRET,
            pre: '',
            post: '',
            assert: '',
          },
        ],
        opened: [],
        closed: [],
        stars: [],
        history: [],
      }),
    )
    localStorage.setItem(
      'specferry.desktop.net.v1',
      JSON.stringify({
        proxyUrl: 'http://127.0.0.1:7890',
        rejectUnauthorized: true,
        timeoutMs: 30000,
        mockPort: 4010,
        pfxPassword: 'pfx-password-secret',
        caPath: 'C:\\Users\\me\\ca.pem',
        recent: ['C:\\work\\a'],
      }),
    )

    const masked = exportAll()
    expect(masked).not.toContain(SECRET)
    expect(masked).not.toContain('pfx-password-secret')
    expect(masked).not.toContain('C:\\\\Users\\\\me\\\\ca.pem')
    const maskedObj = JSON.parse(masked) as Record<string, Record<string, unknown>>
    expect(maskedObj['desktop.net.v1']).toEqual({
      proxyUrl: 'http://127.0.0.1:7890',
      rejectUnauthorized: true,
      timeoutMs: 30000,
      mockPort: 4010,
    })

    const full = exportAll({ includeSecrets: true })
    expect(full).toContain(SECRET)
    // desktop.net 即使在含明文备份中也不落 PFX 密码与本机路径
    expect(full).not.toContain('pfx-password-secret')
    expect(full).not.toContain('caPath')
  })
})

describe('导入备份校验、旧格式迁移与失败回滚', () => {
  it('旧三元组环境 [名称, baseUrl, 示例订单号] 校验通过并迁移为 v2 结构', () => {
    const backup = {
      $schema: 'specferry.local.v1',
      exportedAt: '2026-12-17T00:00:00Z',
      'project.v2': {
        envs: [['开发', 'https://dev.example.test', 'SO-1']],
      },
    }
    const report = { ok: false }
    expect(importAll(JSON.stringify(backup), report)).toBe(true)
    expect(report.ok).toBe(true)
    const stored = JSON.parse(readRaw('project.v2') ?? '{}') as {
      envs: unknown[][]
    }
    expect(stored.envs[0]).toEqual(['开发', 'https://dev.example.test', 'SO-1'])
    const env = envFromTuple(stored.envs[0] as [string, string, string], 0)
    expect(env.name).toBe('开发')
    expect(env.vars.find((v) => v.key === 'baseUrl')?.value).toBe('https://dev.example.test')
    expect(env.vars.find((v) => v.key === 'accessToken')?.secret).toBe(true)
  })

  it('desktop.net.v1 导入时只保留安全字段（丢弃旧备份中的 pfxPassword / 证书路径）', () => {
    const backup = {
      $schema: 'specferry.local.v1',
      'desktop.net.v1': {
        proxyUrl: '',
        rejectUnauthorized: false,
        timeoutMs: 60000,
        mockPort: 4010,
        pfxPassword: 'should-be-dropped',
        caPath: 'C:\\secret\\ca.pem',
      },
    }
    expect(importAll(JSON.stringify(backup))).toBe(true)
    const stored = JSON.parse(readRaw('desktop.net.v1') ?? '{}') as Record<string, unknown>
    expect(stored).toEqual({
      proxyUrl: '',
      rejectUnauthorized: false,
      timeoutMs: 60000,
      mockPort: 4010,
    })
  })

  it('拒绝 $schema 不符 / 数据域非法 / 空备份，且不修改已有数据', () => {
    writeState('project.v2', { envs: [{ id: 'old', name: '旧', vars: [] }] })
    const report = { ok: false }
    expect(importAll(JSON.stringify({ $schema: 'other' }), report)).toBe(false)
    expect(report.error).toContain('$schema')
    expect(importAll(JSON.stringify({ $schema: 'specferry.local.v1' }), report)).toBe(false)
    expect(
      importAll(
        JSON.stringify({
          $schema: 'specferry.local.v1',
          'workbench.v1': { items: [{ name: 'x' }] },
        }),
        report,
      ),
    ).toBe(false)
    expect(report.failedKey).toBe('workbench.v1')
    const kept = JSON.parse(readRaw('project.v2') ?? '{}') as { envs: { name: string }[] }
    expect(kept.envs[0]?.name).toBe('旧')
  })

  it('写入中途失败时回滚已写入键位（保留旧状态）', () => {
    const oldProject = JSON.stringify({ envs: [{ id: 'old', name: '旧', vars: [] }] })
    // 第 2 次写入（models.v1）失败；回滚写入不计入触发失败
    const { storage } = createMemoryStorage({
      initial: { 'specferry.project.v2': oldProject },
      failWhen: (_key, writeIndex) => writeIndex === 2,
    })
    vi.stubGlobal('localStorage', storage)
    const backup = {
      $schema: 'specferry.local.v1',
      'project.v2': { envs: [{ id: 'new', name: '新', vars: [] }] },
      'models.v1': [],
    }
    const report = { ok: false }
    expect(importAll(JSON.stringify(backup), report)).toBe(false)
    expect(report.failedKey).toBe('models.v1')
    // 回滚后 project.v2 仍为旧值
    expect(storage.getItem('specferry.project.v2')).toBe(oldProject)
  })
})
