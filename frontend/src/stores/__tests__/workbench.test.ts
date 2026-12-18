import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { nextTick } from 'vue'
import { useApis } from '@/stores/apis'
import { useUi } from '@/stores/ui'
import { flush } from '@/storage/persist'
import type { Workbench } from '@/storage/collectionSnapshot'

const key = 'specferry.workbench.v1'
const disk = (): Workbench => JSON.parse(localStorage.getItem(key)!)
beforeEach(() => {
  localStorage.clear()
  setActivePinia(createPinia())
})
afterEach(() => vi.unstubAllGlobals())

function denyWrites() {
  const storage = localStorage
  vi.stubGlobal('localStorage', {
    getItem: (k: string) => storage.getItem(k),
    setItem: () => {
      throw new DOMException('full', 'QuotaExceededError')
    },
  })
}

it('首次及刷新后立即保存，防抖刷盘不产生自冲突', async () => {
  for (const name of ['首次', '再次']) {
    setActivePinia(createPinia())
    const a = useApis()
    a.item().name = name
    a.edit()
    await a.save()
    await nextTick()
    flush()
    await vi.waitFor(() => expect(disk().items[0]).toMatchObject({ name, dirty: false }))
    expect(a.item().dirty).toBe(false)
    expect(useUi().modal).toBeNull()
  }
})

it('storage 事件送达之前，手动保存合并不同项、相同终值不冲突', async () => {
  const a = useApis()
  a.save()
  await vi.waitFor(() => expect(localStorage.getItem(key)).toBeTruthy())
  const b = useApis(createPinia())
  a.items[1]!.name = '另页'
  b.item().name = '当前页'
  b.edit()
  a.save()
  b.save()
  await vi.waitFor(() =>
    expect(
      disk()
        .items.slice(0, 2)
        .map((x) => x.name),
    ).toEqual(['当前页', '另页']),
  )
  a.item().name = '当前页'
  a.save()
  await nextTick()
  flush()
  expect(a.unresolved).toBe(false)
})

it('冲突副本写入失败后仍可重试，磁盘未被覆盖', async () => {
  const a = useApis()
  a.save()
  await vi.waitFor(() => expect(localStorage.getItem(key)).toBeTruthy())
  const other = disk()
  other.items[0]!.name = '对方'
  localStorage.setItem(key, JSON.stringify(other))
  a.item().name = '我的'
  a.edit()
  a.save()
  const ui = useUi()
  await vi.waitFor(() => expect(ui.modal).not.toBeNull())
  expect(disk().items[0]!.name).toBe('对方')
  const choose = ui.modal!.props!.onChoose as (value: string) => void
  denyWrites()
  choose('copy')
  await vi.waitFor(() => expect(a.persistenceIssue).toBe('写入失败'))
  expect(a.item().dirty).toBe(true)
  expect(ui.modal).not.toBeNull()
  vi.unstubAllGlobals()
  choose('copy')
  await vi.waitFor(() => expect(disk().items.at(-1)?.name).toBe('我的 副本'))
  expect(disk().items[0]!.name).toBe('对方')
})

it('临时请求不会挤偏标签、收藏或历史，配额失败不转正', async () => {
  const a = useApis()
  a.addQuick()
  const temp = a.current
  const extra = { ...a.items[0]!, id: 'official' }
  a.items.push(extra)
  a.opened = [temp, temp + 1]
  a.stars.add(temp + 1)
  a.historyList = [
    [temp, 't', 1, 0],
    [temp + 1, 't', 1, 0],
  ]
  const snap = a.exportSnapshot()
  expect(snap.current).toBe(temp)
  expect(snap.items[temp]?.id).toBe('official')
  expect(snap.opened).toEqual([temp])
  expect(snap.stars).toContain(temp)
  expect(snap.history).toEqual([[temp, 't', 1, 0]])
  a.edit()
  denyWrites()
  a.save()
  await vi.waitFor(() => expect(a.persistenceIssue).toBe('写入失败'))
  expect(a.item()).toMatchObject({ scratch: true, dirty: true })
  expect(useUi().message).not.toMatch(/^已保存/)
  vi.unstubAllGlobals()
  a.save()
  await vi.waitFor(() => expect(a.item().scratch).toBe(false))
  expect(disk().items.filter((x) => x.id === a.item().id)).toHaveLength(1)
})
