import { documentSpec } from '@/utils/docBundle'
import { renderDescription } from '@/utils/docMarkdown'
import { describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { exportDocMarkdown } from '@/utils/docExport'
import { fieldKeys, makeDocumentation } from '@/utils/apiDocumentation'
import { projectRequests, useOnlineWorkbench } from '@/composables/useOnlineWorkbench'
import { mapSnapshotObject, useDataSource } from '@/stores/dataSource'
import { onlineActions } from '@/composables/onlineActions'
import { platformApi } from '@/api/platform'
import { usePlatform } from '@/stores/platform'
import { effectScope, nextTick } from 'vue'
import { parseOpenApiDocument } from '@/formats/openapi'
import { exportSpecFerry, parseSpecFerry } from '@/formats/specferry'
import {
  applyOnlineDocumentation,
  draftFrom,
  prepareDraft,
  newParameter,
} from '@/utils/documentationEdit'
import { convertYapi } from '@/formats/yapi'
import { useApis } from '@/stores/apis'
import ApiDocumentation from '@/views/apis/ApiDocumentation.vue'
import DocReader from '@/components/domain/DocReader.vue'
import type { ApiItem } from '@/mocks/apis'

const line = {
  type: 'object',
  required: ['count'],
  properties: {
    count: { type: 'integer', description: '数量', example: 5 },
    password: { type: 'string', example: 'private-password' },
    next: { $ref: '#/components/schemas/Line' },
  },
}
const op = {
  summary: '创建订单',
  description: '提交商品列表',
  parameters: [
    { name: 'page', in: 'query', required: true, schema: { type: 'integer', example: 3 } },
    { name: 'X-Client', in: 'header', schema: { type: 'string', example: 'private-header' } },
  ],
  requestBody: {
    content: {
      'application/json': {
        schema: {
          type: 'object',
          properties: { lines: { type: 'array', items: { $ref: '#/components/schemas/Line' } } },
        },
      },
    },
  },
  responses: {
    '201': {
      description: '创建成功',
      content: { 'application/json': { schema: { $ref: '#/components/schemas/Line' } } },
    },
    '400': { description: '参数错误' },
  },
}

function imported() {
  return parseOpenApiDocument({
    openapi: '3.1.0',
    paths: { '/order/{id}': { post: op } },
    components: { schemas: { Line: line } },
  }).apis[0]!
}
function local(): ApiItem {
  return {
    g: 0,
    m: 'POST',
    name: '本地',
    id: 'private-request',
    url: 'https://private-host.test/a/{{id}}?page=private-value#hash',
    params: [['page', 'private-value', 'Query', '页码']],
    headers: [['X-Device', 'private-header', 'Header', '设备']],
    auth: 'Bearer Token',
    token: 'private-token',
    pre: 'private-script',
    post: 'private-script',
    assert: 'private-test',
    description: '<script>private-script</script>private-token',
    body: '{"account":{"login":"private-body"}}',
    examples: [
      {
        id: 'private-response',
        status: 200,
        body: '{"list":[{"email":"private-example"}]}',
        name: 'private-name',
        headers: [],
        elapsed: 1,
        sizeBytes: 1,
        savedAt: '',
        statusText: 'OK',
      },
    ],
  }
}

describe('接口文档', () => {
  it('文档 OpenAPI 导出可回读整体说明、数组字段注释和必填状态', () => {
    const item = imported()
    item.description = '**创建订单**'
    item.fieldDescriptions = { [fieldKeys(item.docSections![3]!)[1]!]: '商品数量' }
    const {spec, skipped} = documentSpec('订单', [{ doc:makeDocumentation(item),directory:'订单管理' }])
    expect(skipped).toBe(0)
    const result = makeDocumentation(parseOpenApiDocument(spec).apis[0]!)
    expect(result.description).toBe(item.description)
    expect(result.sections.find(s => s.title.startsWith('请求体'))?.fields[1]).toMatchObject({description:'商品数量',required:true})
    expect(JSON.stringify(spec)).not.toContain('private-')
  })
  it('公开文档禁用 HTML 和远程图片自动加载', () => {
    const html = renderDescription('<img src=x> ![外部](https://example.test/a.jpg) [链接](javascript:alert(1))')
    expect(html).not.toContain('<img')
    expect(html).not.toContain('href="javascript:')
  })

  it('单接口 Markdown 保留数组层级、手工说明和全部响应，转义表格内容', () => {
    const item = imported()
    const key = fieldKeys(item.docSections![3]!)[1]!
    item.fieldDescriptions = { [key]: '件数 | 数量\n<img src="x">' }
    const md = exportDocMarkdown(makeDocumentation(item))
    expect(md).toContain('POST /order/{id}')
    expect(md).toContain('## 请求体 · application/json')
    expect(md).toContain('`lines[].count` | integer | 是 | 件数 \\| 数量<br>&lt;img src="x"&gt; | 5 |')
    expect(md).toContain('## 响应 201 · application/json')
    expect(md).toContain('## 响应 400\n\n参数错误')
    expect(md).not.toContain('private-')
  })
  it('单接口 Markdown 不包含调试环境、请求实值、凭据和响应样本', () => {
    const md = exportDocMarkdown(makeDocumentation(local()))
    expect(md).toContain('POST /a/{id}')
    expect(md).toContain('list[].email')
    expect(md).not.toContain('private-')
  })
  it('导入集合时保留响应定义和编辑过的字段说明', () => {
    const item = imported()
    const key = fieldKeys(item.docSections![3]!)[1]!
    item.fieldDescriptions = { [key]: '订购数量' }
    const restored = parseSpecFerry(exportSpecFerry([item])).apis[0]!
    expect(makeDocumentation(restored).sections[3]?.fields[1]?.description).toBe('订购数量')
    expect(restored.docSections).toEqual(item.docSections)
  })
  it('展开递归引用、数组、必填字段与每个响应，保留契约示例', async () => {
    const doc = makeDocumentation(imported())
    expect(doc.path).toBe('/order/{id}')
    expect(doc.description).toBe('提交商品列表')
    expect(doc.sections.map((s) => s.title)).toEqual([
      '路径参数 · Path',
      '查询参数 · Query',
      '请求头 · Header',
      '请求体 · application/json',
      '响应 201 · application/json',
      '响应 400',
    ])
    expect(doc.sections[1]!.fields[0]).toMatchObject({
      type: 'integer',
      example: '3',
      required: true,
    })
    expect(doc.sections[3]!.fields).toHaveLength(4)
    expect(doc.sections[3]!.fields[1]).toMatchObject({
      name: 'count',
      depth: 1,
      type: 'integer',
      required: true,
      description: '数量',
      example: '5',
    })
    expect(JSON.stringify(doc)).not.toContain('private-')
    const wrapper = mount(DocReader, { props: { doc } })
    const toggle = wrapper.get('button[aria-label="收起lines"]')
    await toggle.trigger('click')
    expect(wrapper.findAll('table')[3]!.text()).not.toContain('数量')
    await toggle.trigger('click')
    expect(wrapper.findAll('table')[3]!.text()).toContain('数量')
    wrapper.unmount()
  })
  it('只从调试数据推断结构，不暴露实值、脚本、域名和内部标识', () => {
    const doc = makeDocumentation(local())
    expect(Object.keys(doc).sort()).toEqual(['description', 'method', 'name', 'path', 'sections'])
    expect(doc.path).toBe('/a/{id}')
    expect(doc.sections.flatMap((s) => s.fields.map((f) => f.name))).toContain('email')
    expect(JSON.stringify(doc)).not.toContain('private-')
  })
  it('读取在线 YApi 接口的人工说明，字段路径互不覆盖', () => {
    const yapi = convertYapi(
      JSON.stringify([
        {
          name: '订单',
          list: [
            {
              method: 'GET',
              path: '/orders',
              title: '订单列表',
              markdown: '查询',
              res_body_type: 'json',
              res_body: JSON.stringify({ left: { id: 1 }, right: { id: 2 } }),
            },
          ],
        },
      ]),
    )!
    const parsed = JSON.parse(yapi.json).paths['/orders'].get
    const obj = mapSnapshotObject(
      {
        digest: 'private-digest',
        object: {
          id: 'private-id',
          kind: 'operation',
          manual: { description: parsed.description, summary: parsed.summary },
          contract: { method: 'GET', path: '/orders', responses: parsed.responses },
        },
      },
      0,
      1,
    )
    const first = makeDocumentation(projectRequests([obj]).items[0]!)
    const keys = fieldKeys(first.sections[0]!)
    obj.raw.manual = { description: '更新', fieldDescriptions: { [keys[3]!]: '右侧编号' } }
    const doc = makeDocumentation(projectRequests([obj]).items[0]!)
    expect(doc.description).toBe('更新')
    expect(doc.sections[0]!.fields.map((f) => f.description)).toEqual(['', '', '', '右侧编号'])
    expect(JSON.stringify(doc)).not.toContain('private-')
  })
  it('编辑草稿保存后同步调试表，阅读模式无写入口', async ({ onTestFinished }) => {
    vi.stubGlobal('specferry', { isDesktop: true, mock: { onRequest: vi.fn() } })
    onTestFinished(() => vi.unstubAllGlobals())
    const pinia = createPinia()
    setActivePinia(pinia)
    const apis = useApis()
    apis.items = [local()]
    apis.current = 0
    const save = vi.spyOn(apis, 'save').mockImplementation(() => {})
    const wrapper = mount(ApiDocumentation, {
      props: { item: apis.item(), editing: true },
      global: { plugins: [pinia] },
    })
    await wrapper.get('textarea').setValue('新的描述')
    await wrapper.get('[aria-label="接口名称"]').setValue('更新列表')
    await wrapper.get('[aria-label="请求方法"]').setValue('PATCH')
    await wrapper.get('[aria-label="接口路径"]').setValue('/updated/{id}')
    await wrapper.get('input[aria-label="page 的说明"]').setValue('页号')
    expect(apis.item().params[0]![3]).toBe('页码')
    await wrapper.get('button.primary').trigger('click')
    expect(save).toHaveBeenCalledOnce()
    expect(apis.item().description).toBe('新的描述')
    expect(apis.item().name).toBe('更新列表')
    expect(apis.item().m).toBe('PATCH')
    expect(apis.item().url).toBe('https://private-host.test/updated/{{id}}?page=private-value#hash')
    expect(apis.item().params).toContainEqual(['page', 'private-value', 'Query', '页号'])
    expect(wrapper.emitted('saved')).toHaveLength(1)
    await wrapper.setProps({ readonly: true })
    expect(wrapper.find('input').exists()).toBe(false)
    expect(wrapper.text()).toContain('页号')
    wrapper.unmount()
  })

  it('在线编辑保留嵌套契约和未编辑的请求约束，试调值不进入提交对象', () => {
    const item = imported()
    item.params[1]![1] = 'private-debug'
    const draft = draftFrom(item, makeDocumentation(item))
    const raw = {
      manual: { summary: op.summary },
      contract: { ...op, method: 'POST', path: '/order/{id}' },
    }
    draft.description = '调整说明'
    expect(applyOnlineDocumentation(raw, draft).contract).toEqual(raw.contract)
    draft.method = 'PUT'
    draft.name = '修改订单'
    draft.path = '/order/{orderId}'
    draft.parameters.push({ ...newParameter('query', 'notify'), type: 'boolean', required: true })
    expect(prepareDraft(draft)).toBe('')
    const next = applyOnlineDocumentation(raw, draft)
    expect(next.manual.summary).toBe('修改订单')
    expect(next.contract).toMatchObject({
      method: 'PUT',
      path: '/order/{orderId}',
      responses: op.responses,
      requestBody: op.requestBody,
    })
    expect(next.contract.parameters).toContainEqual(
      expect.objectContaining({ name: 'orderId', in: 'path', required: true }),
    )
    expect(next.contract.parameters).toContainEqual(
      expect.objectContaining({
        name: 'notify',
        in: 'query',
        required: true,
        schema: { type: 'boolean' },
      }),
    )
    expect(JSON.stringify(next)).not.toContain('private-debug')
    expect(raw.contract.method).toBe('POST')
  })

  it('在线说明变更带版本和摘要，刷新保留试调值，旧快照不可二次保存', async () => {
    setActivePinia(createPinia())
    const ds = useDataSource()
    const platform = usePlatform()
    vi.spyOn(platform, 'can').mockReturnValue(true)
    vi.spyOn(platform, 'refreshLines').mockResolvedValue({ ok: true, lines: [] })
    platform.projectId = 'p'
    platform.lineId = 'l'
    const obj = {
      id: 'demo',
      kind: 'operation',
      contract: { method: 'GET', path: '/orders', parameters: op.parameters },
      manual: { summary: '获取订单' },
    }
    function snapshot(rev: number, object: Record<string, unknown>) {
      const row = { object, digest: 'digest-' + rev }
      ds.onlineSnapshot.value = {
        projectId: 'p',
        lineId: 'l',
        rev,
        rootHash: 'hash-' + rev,
        objects: [row],
      }
      ds.onlineObjects.value = [mapSnapshotObject(row, 0, rev)]
      ds.onlineRev.value = rev
    }
    expect(ds.mode.value).toBe('online')
    ds.onlineContextKey.value = 'preview'
    snapshot(1, obj)
    const scope = effectScope()
    const { online } = scope.run(useOnlineWorkbench)!
    await nextTick()
    online.item().params[0]![1] = '42'
    online.item().url = 'https://private-host/private-debug-path'
    expect(makeDocumentation(online.item()).path).toBe('/orders')
    const draft = draftFrom(online.item(), makeDocumentation(online.item()))
    draft.description = '新版接口说明'
    const submit = vi
      .spyOn(platformApi, 'submitChanges')
      .mockResolvedValue({ rev: 2, rootHash: 'hash-2', replay: false })
    vi.spyOn(ds, 'refreshOnline').mockImplementation(async () =>
      snapshot(2, submit.mock.calls[0]![2].changes[0]!.object!),
    )
    const actions = onlineActions()
    expect(await actions.saveDocumentation('demo', draft)).toBe(true)
    expect(submit.mock.calls[0]![2]).toMatchObject({
      expectedRev: 1,
      changes: [{ op: 'upsert', ifDigest: 'digest-1' }],
    })
    expect(online.item().description).toBe('新版接口说明')
    expect(online.item().params[0]![1]).toBe('42')
    await actions.saveDocumentation('demo', draft)
    expect(submit).toHaveBeenCalledOnce()
    scope.stop()
  })
})
