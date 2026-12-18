import { describe, expect, it, vi } from 'vitest'
import { ApiError, http } from '@/api/http'
import { platformApi } from '@/api/platform'
import { syncApi } from '@/api/sync'
import { objectDigest, rootDigest } from '@/utils/merge3'

const context = { projectId: 'project', lineId: 'line' }

describe('版本与绑定契约', () => {
  it('预览令牌、基准和幂等键随原文一起提交', async () => {
    const raw = vi.spyOn(http, 'postRaw').mockResolvedValue({})
    const bytes = new Uint8Array([1, 2])
    await platformApi.importOpenApi('project', 'line', bytes, 'idem', 'application/json', {
      baseRev: 7, planToken: 'token',
    })
    expect(raw).toHaveBeenCalledWith(
      '/v1/projects/project/lines/line/import/openapi?expectedRev=7&planToken=token',
      bytes, expect.objectContaining({ headers: { 'Idempotency-Key': 'idem' } }),
    )
  })

  it('计划、应用与确认都使用选中绑定', async () => {
    const selected = { ...context, bindingId: 'binding-b' }
    const post = vi.spyOn(http, 'post').mockResolvedValue(selected)
    const plan = await syncApi.plan(context.projectId, context.lineId, selected.bindingId)
    const result = await syncApi.apply({
      ...selected, runId: 'run', generation: 1, baseRev: 0, expectedRev: 1, planToken: 'token',
      localHead: 'local', resultRoot: 'root', changes: [],
    })
    const ack = await syncApi.ack({ ...selected, runId: 'run', resultHead: 'head', rev: 1, rootHash: 'root' })
    expect([plan.bindingId, result.bindingId, ack.bindingId]).toEqual(Array(3).fill(selected.bindingId))
    expect(post.mock.calls).toHaveLength(3)
    for (const [, body] of post.mock.calls) expect(body).toMatchObject(selected)
  })

  it('首屏固定版本，后续页组装后校验根摘要', async () => {
    const objects = Array.from({ length: 501 }, (_, n) => {
      const object = { id: String(n), orderKey: 'a' }
      return { object, digest: objectDigest(object) }
    })
    const rootHash = rootDigest(Object.fromEntries(objects.map(({ object }) => [object.id, object])))
    const page = { ...context, rootHash, rev: 12 }
    const get = vi.spyOn(http, 'get')
      .mockResolvedValueOnce({ ...page, objects: objects.slice(0, 500) })
      .mockResolvedValueOnce({ ...page, objects: objects.slice(500) })
    expect((await platformApi.snapshot('project', 'line')).objects).toEqual(objects)
    expect(get.mock.calls[1]?.[0]).toContain('offset=500&limit=500&rev=12')
  })

  it('按配置缩小单页，拒绝摘要不匹配或对象重复的快照', async () => {
    const object = { id: 'a' }
    const item = { object, digest: objectDigest(object) }
    const page = { ...context, rev: 2, rootHash: 'wrong', objects: [item] }
    const get = vi.spyOn(http, 'get')
      .mockRejectedValueOnce(new ApiError({
        code: 'SNAPSHOT_TOO_LARGE', status: 422, method: 'GET', path: '', message: 'limit',
      }))
      .mockResolvedValueOnce(page)
      .mockResolvedValueOnce({ ...page, objects: [item, item] })
    await expect(platformApi.snapshot('project', 'line')).rejects.toThrow('根摘要')
    expect(get.mock.calls[1]?.[0]).toContain('limit=250')
    await expect(platformApi.snapshot('project', 'line')).rejects.toThrow('重复')
  })
})
