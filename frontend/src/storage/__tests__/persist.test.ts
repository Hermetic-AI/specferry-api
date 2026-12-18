/**
 * F-04 多标签防护：按 id 三路合并与字段级选择的纯函数断言。
 */
import { describe, expect, it } from 'vitest'
import { mergeById, pickField } from '@/storage/persist'

interface Item {
  id: string
  v: number
}
const a: Item = { id: 'a', v: 1 }
const b: Item = { id: 'b', v: 1 }
const c: Item = { id: 'c', v: 1 }

describe('mergeById 三路合并（F-04）', () => {
  it('双方改不同条目：同时保留', () => {
    const { merged, conflicts } = mergeById([a, b], [{ id: 'a', v: 2 }, b], [a, { id: 'b', v: 3 }])
    expect(conflicts).toHaveLength(0)
    expect(merged.find((x) => x.id === 'a')?.v).toBe(2)
    expect(merged.find((x) => x.id === 'b')?.v).toBe(3)
  })

  it('同条目双方都改：记冲突并采用外部版本', () => {
    const { merged, conflicts } = mergeById([a], [{ id: 'a', v: 2 }], [{ id: 'a', v: 3 }])
    expect(conflicts.map((x) => x.id)).toEqual(['a'])
    expect(merged[0]?.v).toBe(3)
  })

  it('本地新增 + 外部新增：都保留', () => {
    const { merged } = mergeById([a], [a, b], [a, c])
    expect(merged.map((x) => x.id).sort()).toEqual(['a', 'b', 'c'])
  })

  it('本地删除未被他方改动：删除生效', () => {
    const { merged, conflicts } = mergeById([a, b], [a], [a, b])
    expect(conflicts).toHaveLength(0)
    expect(merged.map((x) => x.id)).toEqual(['a'])
  })

  it('本地删除但外部修改：冲突，保留外部版本', () => {
    const { merged, conflicts } = mergeById([a, b], [a], [a, { id: 'b', v: 9 }])
    expect(conflicts.map((x) => x.id)).toEqual(['b'])
    expect(merged.find((x) => x.id === 'b')?.v).toBe(9)
  })

  it('基线缺失（首次写入被另一标签抢先）：外部为基准并入本地新增', () => {
    const { merged } = mergeById([], [b], [a])
    expect(merged.map((x) => x.id).sort()).toEqual(['a', 'b'])
  })
})

describe('pickField 字段级选择（F-04）', () => {
  it('仅本地改：取本地', () => {
    expect(pickField(1, 2, 1)).toEqual({ value: 2, conflict: false })
  })
  it('仅外部改：取外部', () => {
    expect(pickField(1, 1, 3)).toEqual({ value: 3, conflict: false })
  })
  it('双方都改：冲突取外部', () => {
    expect(pickField(1, 2, 3)).toEqual({ value: 3, conflict: true })
  })
  it('双方改成同值：无冲突', () => {
    expect(pickField(1, 2, 2)).toEqual({ value: 2, conflict: false })
  })
  it('本地删除（undefined）且外部未改：删除生效', () => {
    expect(pickField(1, undefined, 1)).toEqual({ value: undefined, conflict: false })
  })
})