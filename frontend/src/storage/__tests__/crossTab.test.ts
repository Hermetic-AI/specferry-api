/**
 * F-04 跨标签集成测试：真实 models store + persistWatch 监听器全路径。
 * 单窗口内模拟「另一标签写 localStorage + storage 事件 / 先写后防抖落盘」两条生产路径；
 * vi.resetModules() 隔离模块级基线（lastRaw），每个用例独立种子。
 * 浏览器原生跨标签事件分发为平台保证，此处覆盖应用侧全部接线。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'

const KEY = 'specferry.models.v1'

interface ProbeModel {
  id: string
  name: string
  description?: string
  fields: unknown[]
}

async function freshStore(seed?: ProbeModel[]) {
  vi.resetModules()
  localStorage.clear()
  if (seed) localStorage.setItem(KEY, JSON.stringify(seed))
  const { createPinia, setActivePinia } = await import('pinia')
  setActivePinia(createPinia())
  const { useModels } = await import('@/stores/models')
  const { useUi } = await import('@/stores/ui')
  return { store: useModels(), ui: useUi() }
}

function externalWrite(models: ProbeModel[]): string {
  const raw = JSON.stringify(models)
  localStorage.setItem(KEY, raw)
  return raw
}

function fireStorage(newValue: string, oldValue: string | null): void {
  window.dispatchEvent(
    new StorageEvent('storage', { key: KEY, newValue, oldValue, storageArea: localStorage }),
  )
}

const tick = (ms: number) => new Promise((r) => setTimeout(r, ms))
const clone = (v: unknown): ProbeModel[] => JSON.parse(JSON.stringify(v)) as ProbeModel[]

let seed: ProbeModel[]

beforeEach(async () => {
  const { store } = await freshStore()
  seed = clone(store.models)
})

describe('跨标签 storage 事件接收路径', () => {
  it('另一标签新增模型 → 本标签无冲突采用并落盘', async () => {
    const { store, ui } = await freshStore(seed)
    const external = [...clone(seed), { id: 'probe-x', name: '跨标签探针', fields: [] }]
    const raw = externalWrite(external)
    fireStorage(raw, JSON.stringify(seed))
    expect(store.models.some((m) => m.id === 'probe-x')).toBe(true)
    expect(store.models).toHaveLength(seed.length + 1)
    expect(ui.message).toBe('')
    expect(localStorage.getItem(KEY)).toContain('probe-x')
  })

  it('双方同改一个模型 → 冲突采用另一标签版本并明确提示', async () => {
    const { store, ui } = await freshStore(seed)
    // 同步块内完成本地修改 + 外部写入 + 事件，确保防抖 watch 尚未改写基线
    store.models[0]!.name = '本地改名'
    const external = clone(seed)
    external[0]!.name = '远端改名'
    const raw = externalWrite(external)
    fireStorage(raw, JSON.stringify(seed))
    expect(store.models[0]!.name).toBe('远端改名')
    expect(ui.message).toContain('冲突')
    expect(ui.message).toContain('另一标签页')
    expect(store.models).toHaveLength(seed.length)
  })

  it('另一标签删除模型 → 本标签同步删除', async () => {
    const { store } = await freshStore(seed)
    const removed = seed[seed.length - 1]!
    const external = clone(seed).filter((m) => m.id !== removed.id)
    fireStorage(externalWrite(external), JSON.stringify(seed))
    expect(store.models.some((m) => m.id === removed.id)).toBe(false)
  })

  it('事件值与已知基线相同（自身写入回声）→ 不触发合并', async () => {
    const { store, ui } = await freshStore(seed)
    store.models[0]!.name = '本标签写入'
    await tick(400)
    const ownRaw = localStorage.getItem(KEY)!
    const before = clone(store.models)
    fireStorage(ownRaw, JSON.stringify(seed))
    expect(clone(store.models)).toEqual(before)
    expect(ui.message).toBe('')
  })
})

describe('防抖落盘时的外部变更检测（doWrite 路径）', () => {
  it('另一标签先写、本标签后写不同模型 → 双方改动同时保留', async () => {
    const { store, ui } = await freshStore(seed)
    const external = clone(seed)
    external[1]!.name = '远端改 Payment'
    externalWrite(external)
    store.models[0]!.name = '本地改 Order'
    await tick(450)
    const names = Object.fromEntries(store.models.map((m) => [m.id, m.name]))
    expect(names[seed[0]!.id]).toBe('本地改 Order')
    expect(names[seed[1]!.id]).toBe('远端改 Payment')
    expect(ui.message).toBe('')
  })

  it('另一标签先写、本标签后写同一模型 → 冲突提示且采用外部版本', async () => {
    const { store, ui } = await freshStore(seed)
    const external = clone(seed)
    external[0]!.name = '远端抢先'
    externalWrite(external)
    store.models[0]!.name = '本地随后'
    await tick(450)
    expect(store.models[0]!.name).toBe('远端抢先')
    expect(ui.message).toContain('冲突')
  })
})