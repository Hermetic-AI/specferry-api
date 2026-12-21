import type { ApiItem } from '@/mocks/apis'
import type { ModelSchema } from '@/mocks/models'
import { documentationPath } from '@/utils/apiDocumentation'
import { localSchema } from '@/views/models/modelPreview'

import { selectOpenApiOperations } from './openapiConflicts'

export interface OpenApiSelection {
  keep?: string[]
  models?: ModelSchema[]
}

export function planOpenApiExport(apis: ApiItem[], { keep = [], models = [] }: OpenApiSelection) {
  const warnings: string[] = []
  const candidates = apis.map((api) => {
    const method = api.m === 'SSE' ? (api.config?.transport === 'POST' ? 'POST' : 'GET') : api.m
    const path = documentationPath(api.url)
    return {
      method,
      path,
      id: api.id,
      name: api.name,
      operationId: api.operationId,
      item: { api, method, path },
    }
  })
  const {
    conflicts,
    selected,
    skipped,
    errors: blocked,
  } = selectOpenApiOperations(candidates, keep)
  for (const { api, method, path } of selected) {
    const key = method + ' ' + path
    if (api.url.includes('?')) warnings.push(`${key} 仅导出参数表中的查询参数`)
    if (api.docSections?.some((s) => s.title.startsWith('响应 '))) {
      warnings.push(`${key} 按已保存的响应字段还原结构，不保留组件名称、组合约束与示例值`)
    }
  }
  const byId = new Map(models.map((m) => [m.id, m]))
  const schemas: Record<string, unknown> = Object.create(null)
  const refs = new Map<string, { $ref: string }>()
  for (const { api } of selected) {
    const ids = [api.modelRefs?.request, ...Object.values(api.modelRefs?.responses ?? {})]
    for (const id of ids) {
      if (!id || refs.has(id)) continue
      const model = byId.get(id)
      if (!model) {
        blocked.push(`${api.name} 缺少本地模型 ${id}，请补齐后重新导出`)
        continue
      }
      const base = model.name.replace(/[^A-Za-z0-9_.-]/g, '_') || 'Model'
      let key = base
      let n = 2
      while (Object.hasOwn(schemas, key)) key = base + '_' + n++
      if (key !== model.name) warnings.push(`模型 ${model.name}（${id}）导出为 ${key}`)
      schemas[key] = localSchema(model)
      refs.set(id, { $ref: '#/components/schemas/' + key })
    }
  }
  return { conflicts, skipped, blocked, warnings, selected, schemas, refs }
}
