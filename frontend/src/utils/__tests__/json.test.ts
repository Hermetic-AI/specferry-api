/**
 * 宽松 JSON 解析 / 预览 / 混合文本拆分不变量（SSE 帧与脚本日志展示共用）。
 */
import { describe, expect, it } from 'vitest'
import { compactPreview, parseJsonLoose, splitJsonParts } from '@/utils/json'

describe('parseJsonLoose', () => {
  it('对象 / 数组文本解析为值', () => {
    expect(parseJsonLoose('{"a":1}')).toEqual({ ok: true, value: { a: 1 } })
    expect(parseJsonLoose(' [1,2] ')).toEqual({ ok: true, value: [1, 2] })
  })
  it('二次编码的 JSON 字符串解包（maxDepth=2）', () => {
    const doubleEncoded = JSON.stringify(JSON.stringify({ a: 1 }))
    expect(parseJsonLoose(doubleEncoded)).toEqual({ ok: true, value: { a: 1 } })
  })
  it('maxDepth=1 时只解一层，内层保留字符串', () => {
    const inner = JSON.stringify({ a: 1 })
    const r = parseJsonLoose(JSON.stringify(inner), 1)
    expect(r.ok).toBe(true)
    expect(r.value).toBe(inner)
  })
  it('[DONE] / 裸文本 / 数字文本不视为结构化 JSON', () => {
    expect(parseJsonLoose('[DONE]')).toEqual({ ok: false })
    expect(parseJsonLoose('hello')).toEqual({ ok: false })
    expect(parseJsonLoose('42')).toEqual({ ok: false })
  })
  it('空白 / 损坏 JSON 返回 ok:false', () => {
    expect(parseJsonLoose('   ')).toEqual({ ok: false })
    expect(parseJsonLoose('{bad')).toEqual({ ok: false })
  })
  it('非字符串输入：undefined 失败，其余原样透传', () => {
    expect(parseJsonLoose(undefined)).toEqual({ ok: false })
    expect(parseJsonLoose(null)).toEqual({ ok: true, value: null })
    const obj = { x: 1 }
    expect(parseJsonLoose(obj)).toEqual({ ok: true, value: obj })
  })
})

describe('compactPreview', () => {
  it('空白折叠为单空格', () => {
    expect(compactPreview({ a: 1 })).toBe('{"a":1}')
    expect(compactPreview('a  b\n c')).toBe('a b c')
  })
  it('超长截断加省略号', () => {
    const out = compactPreview('x'.repeat(200), 10)
    expect(out).toBe('x'.repeat(10) + '…')
  })
})

describe('splitJsonParts', () => {
  it('整体即 JSON → 单个 json 片段', () => {
    expect(splitJsonParts('{"a":1}')).toEqual([{ json: { a: 1 } }])
  })
  it('混合文本拆为 文本 + JSON + 文本', () => {
    const parts = splitJsonParts('log: {"a":1} tail')
    expect(parts).toEqual([{ text: 'log: ' }, { json: { a: 1 } }, { text: ' tail' }])
  })
  it('字符串内的括号不干扰配对', () => {
    const parts = splitJsonParts('x {"s":"}"} y')
    expect(parts).toEqual([{ text: 'x ' }, { json: { s: '}' } }, { text: ' y' }])
  })
  it('无 JSON 片段返回 null（调用方回退纯文本）', () => {
    expect(splitJsonParts('plain text only')).toBeNull()
  })
  it('未闭合括号跳过，不产出错误片段', () => {
    expect(splitJsonParts('open { never closed')).toBeNull()
  })
})