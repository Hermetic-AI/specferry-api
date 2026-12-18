import { expect, it } from 'vitest'
import { compareHandoff } from '@/utils/handoff'

it('分别识别不同服务、项目、协作线及版本', () => {
  const current = {
    instance: 'https://example.test/api',
    projectId: 'a',
    lineId: 'main',
    rev: 7,
    rootHash: 'a',
  }
  const check = (data: Partial<typeof current>) =>
    compareHandoff(JSON.stringify({ ...current, ...data }), current)
  expect(check({})).toContain('版本一致')
  expect(check({ instance: 'https://two.test/api' })).toContain('地址不同')
  expect(check({ projectId: 'b' })).toContain('切换项目')
  expect(check({ lineId: 'feature' })).toContain('切换协作线')
  expect(check({ rev: 6 })).toContain('版本不同')
  expect(check({ rootHash: 'b' })).toContain('版本不同')
  expect(compareHandoff('null', current)).toContain('格式有误')
})
