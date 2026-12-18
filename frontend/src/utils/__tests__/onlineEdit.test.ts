/**
 * 在线编辑纯逻辑不变量：语义签名稳定性、字段差异、冲突重定位合并语义、
 * operation 表单应用保留未知字段、路径校验。
 */
import { describe, expect, it } from 'vitest'
import {
  applyOperationForm,
  canonicalStringify,
  createOperationObject,
  deepEqual,
  diffFlat,
  mergeLocalOntoServer,
  signatureOf,
  validateOperationForm,
  type JsonObject,
  type OperationForm,
} from '@/utils/onlineEdit'

describe('canonicalStringify / signatureOf', () => {
  it('键序无关：同语义不同键序得到同一签名', () => {
    const a = { method: 'GET', path: '/orders', q: { page: 1, size: 10 } }
    const b = { path: '/orders', q: { size: 10, page: 1 }, method: 'GET' }
    expect(canonicalStringify(a)).toBe(canonicalStringify(b))
    expect(signatureOf(a)).toBe(signatureOf(b))
  })
  it('undefined 字段不参与签名', () => {
    expect(signatureOf({ a: 1, b: undefined })).toBe(signatureOf({ a: 1 }))
  })
  it('内容变化签名必变', () => {
    expect(signatureOf({ a: 1 })).not.toBe(signatureOf({ a: 2 }))
  })
})

describe('deepEqual / diffFlat', () => {
  it('deepEqual：嵌套 / 数组 / null 语义', () => {
    expect(deepEqual({ a: [1, { b: 2 }] }, { a: [1, { b: 2 }] })).toBe(true)
    expect(deepEqual({ a: [1, 2] }, { a: [2, 1] })).toBe(false)
    expect(deepEqual(null, undefined)).toBe(false)
    expect(deepEqual(null, null)).toBe(true)
  })
  it('diffFlat：added / removed / changed 路径正确', () => {
    const diffs = diffFlat({ a: 1, b: 1, n: { x: 1 } }, { a: 2, c: 3, n: { x: 1 } })
    const byPath = Object.fromEntries(diffs.map((d) => [d.path, d.kind]))
    expect(byPath).toEqual({ a: 'changed', b: 'removed', c: 'added' })
  })
  it('diffFlat：数组按整体比较，不产生索引噪音', () => {
    const diffs = diffFlat({ tags: ['a', 'b'] }, { tags: ['a', 'c'] })
    expect(diffs).toHaveLength(1)
    expect(diffs[0]?.path).toBe('tags')
    expect(diffs[0]?.kind).toBe('changed')
  })
  it('无变化返回空差异', () => {
    expect(diffFlat({ a: 1 }, { a: 1 })).toEqual([])
  })
})

describe('mergeLocalOntoServer 冲突重定位', () => {
  const base: JsonObject = { a: 1, b: 1, c: 1 }
  it('本地未改字段采用服务端值，本地改过字段保留本地，服务端新增保留', () => {
    const local: JsonObject = { a: 2, b: 1, c: 1 }
    const server: JsonObject = { a: 9, b: 5, c: 1, d: 4 }
    expect(mergeLocalOntoServer(base, local, server)).toEqual({ a: 2, b: 5, c: 1, d: 4 })
  })
  it('本地删除的字段在结果中删除', () => {
    const local: JsonObject = { a: 1 }
    const server: JsonObject = { a: 5, b: 1 }
    expect(mergeLocalOntoServer(base, local, server)).toEqual({ a: 5 })
  })
  it('服务端删除且本地未改的字段保持删除', () => {
    const local: JsonObject = { a: 1, b: 1, c: 1 }
    const server: JsonObject = { a: 5, c: 1 }
    expect(mergeLocalOntoServer(base, local, server)).toEqual({ a: 5, c: 1 })
  })
  it('嵌套对象递归合并：双方各改不同子字段同时保留', () => {
    const b: JsonObject = { n: { x: 1, y: 1 } }
    const l: JsonObject = { n: { x: 2, y: 1 } }
    const s: JsonObject = { n: { x: 9, y: 5 } }
    expect(mergeLocalOntoServer(b, l, s)).toEqual({ n: { x: 2, y: 5 } })
  })
  it('双方都改同一字段以本地为准（调用方已获用户确认）', () => {
    const l: JsonObject = { a: 2, b: 1, c: 1 }
    const s: JsonObject = { a: 9, b: 1, c: 1 }
    expect(mergeLocalOntoServer(base, l, s).a).toBe(2)
  })
  it('base / server 缺失时返回本地副本', () => {
    const l: JsonObject = { a: 2 }
    expect(mergeLocalOntoServer(null, l, { a: 9 })).toEqual({ a: 2 })
    expect(mergeLocalOntoServer(base, l, null)).toEqual({ a: 2 })
  })
})

describe('operation 表单应用与校验', () => {
  const form: OperationForm = {
    method: ' post ',
    path: ' /orders ',
    summary: '创建订单',
    description: '',
    parentId: 'folder-1',
  }
  it('applyOperationForm 保留 contract 未知字段并规范化方法/路径', () => {
    const base: JsonObject = {
      id: 'op-1',
      kind: 'operation',
      contract: { method: 'get', path: '/old', tags: ['order'] },
      manual: { summary: '旧说明', note: '保留' },
    }
    const next = applyOperationForm(base, form)
    const contract = next.contract as JsonObject
    expect(contract.method).toBe('POST')
    expect(contract.path).toBe('/orders')
    expect(contract.tags).toEqual(['order'])
    const manual = next.manual as JsonObject
    expect(manual.summary).toBe('创建订单')
    expect(manual.note).toBe('保留')
    expect(next.parentId).toBe('folder-1')
  })
  it('空 summary / description 删除对应键', () => {
    const base: JsonObject = { contract: {}, manual: { summary: '旧', description: '旧描述' } }
    const next = applyOperationForm(base, { ...form, summary: ' ', description: '' })
    expect(next.manual).toBeUndefined()
  })
  it('validateOperationForm：空路径 / 非 / 开头 / 含空白拒绝', () => {
    expect(validateOperationForm({ ...form, path: '' })).not.toBe('')
    expect(validateOperationForm({ ...form, path: 'orders' })).not.toBe('')
    expect(validateOperationForm({ ...form, path: '/or ders' })).not.toBe('')
    expect(validateOperationForm(form)).toBe('')
  })
  it('createOperationObject：IR 外层与默认 200 响应；allowManual=false 不带 manual', () => {
    const obj = createOperationObject({ id: 'op-2', parentId: '', form, allowManual: false })
    expect(obj.irVersion).toBe(1)
    expect(obj.kind).toBe('operation')
    expect(obj.protocol).toBe('http')
    expect(obj.parentId).toBeNull()
    expect((obj.contract as JsonObject).responses).toEqual({ '200': { description: 'OK' } })
    expect(obj.manual).toBeUndefined()
    const withManual = createOperationObject({ id: 'op-3', parentId: 'f', form, allowManual: true })
    expect((withManual.manual as JsonObject).summary).toBe('创建订单')
  })
})
import { contractPath } from '@/utils/onlineEdit'
it('只交付路径模板，不解析变量或带入主机和查询参数', () => {
  expect(contractPath('{{baseUrl}}/orders/{{id}}?key={{secret}}')).toBe('/orders/{id}')
  expect(contractPath('https://user:pass@example.org/orders#flag')).toBe('/orders')
  expect(contractPath('mailto:user@example.org')).toBe('')
})
