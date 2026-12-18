/**
 * 数据模型域全局状态：模型 / 字段行内编辑 + localStorage 持久化（键 specferry.models.v1）。
 * 本地优先（同接口集合）：改动即落盘，mocks 仅作首次种子。
 * 编辑动作走 design 权限位（与集合编辑一致）；无权限只提示不写入。
 * 依赖契约：@/stores/session（权限）、@/stores/ui（提示）。
 */
import { ref } from 'vue'
import { defineStore } from 'pinia'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import { loadLocal, mergeById, persistWatch } from '@/storage/persist'
import { MODEL_SEED, type ModelField, type ModelSchema } from '@/mocks/models'

/** 持久化键（persistWatch 统一加 specferry. 前缀 → specferry.models.v1） */
const MODELS_KEY = 'models.v1'

function slug(s: string): string {
  return (
    s
      .toLowerCase()
      .replace(/[^a-z0-9\u4e00-\u9fa5]+/g, '-')
      .replace(/^-+|-+$/g, '') || 'model'
  )
}

function seedModels(): ModelSchema[] {
  return MODEL_SEED.map((m) => ({
    ...m,
    fields: m.fields.map((f) => [...f] as ModelField),
  }))
}

/** 兼容旧版持久化数据：补齐稳定 ID、规范化字段与必填标记 */
function normalizeModel(raw: unknown, idx: number): ModelSchema | null {
  if (!raw || typeof raw !== 'object') return null
  const o = raw as { id?: unknown; name?: unknown; description?: unknown; fields?: unknown }
  if (typeof o.name !== 'string' || !o.name.trim()) return null
  const fields: ModelField[] = Array.isArray(o.fields)
    ? o.fields
        .filter((f) => Array.isArray(f))
        .map((f) => {
          const arr = f as unknown[]
          const row: ModelField = [
            String(arr[0] ?? '').trim(),
            String(arr[1] ?? 'string'),
            String(arr[2] ?? ''),
          ]
          if (arr[3] === true) row[3] = true
          return row
        })
        .filter((f) => f[0])
    : []
  const id =
    typeof o.id === 'string' && o.id.trim()
      ? o.id.trim()
      : `model-${slug(o.name)}-${idx}`
  return {
    id,
    name: o.name.trim(),
    description: typeof o.description === 'string' ? o.description : '',
    fields,
  }
}

export const useModels = defineStore('models', () => {
  const session = useSession()
  const ui = useUi()

  /* —— 状态（localStorage 恢复，损坏回退种子） —— */
  const raw = loadLocal<unknown>(MODELS_KEY, () => seedModels())
  const restored = Array.isArray(raw)
    ? raw.map(normalizeModel).filter((m): m is ModelSchema => !!m)
    : []
  const seenIds = new Set<string>()
  for (const m of restored) {
    let id = m.id
    let n = 2
    while (seenIds.has(id)) id = `${m.id}-${n++}`
    m.id = id
    seenIds.add(id)
  }
  const models = ref<ModelSchema[]>(restored.length ? restored : seedModels())

  /* —— 持久化（防抖 watch；pagehide 兜底 flush 由 persist 工具绑定） —— */
  // F-04：跨标签按模型 id 三路合并，冲突模型采用另一标签版本并提示
  persistWatch(MODELS_KEY, [models], () => JSON.parse(JSON.stringify(models.value)), {
    reconcile: ({ externalRaw, baseRaw, localValue }) => {
      try {
        const external = JSON.parse(externalRaw) as ModelSchema[]
        const local = localValue as ModelSchema[]
        const base = baseRaw ? (JSON.parse(baseRaw) as ModelSchema[]) : []
        if (!Array.isArray(external) || !Array.isArray(local)) return { value: localValue }
        const { merged, conflicts } = mergeById(Array.isArray(base) ? base : [], local, external)
        models.value = merged
        if (conflicts.length) {
          ui.toast('数据模型在另一标签页同时被修改，冲突模型已采用另一标签页版本')
        }
        return { value: merged }
      } catch {
        return { value: localValue }
      }
    },
  })

  /* —— 权限（与 apis store 的 deny 同语义） —— */
  function editable(): boolean {
    if (session.can('design')) return true
    ui.toast('当前角色无此权限 · ' + session.actingRole)
    return false
  }

  function newModelId(): string {
    return `model-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`
  }

  /* ---------------- 模型级 actions ---------------- */

  /** 新增模型（空字段表；返回下标便于视图跳转） */
  function addModel(name: string): number {
    if (!editable()) return -1
    const clean = name.trim() || `Model${models.value.length + 1}`
    models.value.push({ id: newModelId(), name: clean, description: '', fields: [] })
    ui.toast('已新增模型 ' + clean)
    return models.value.length - 1
  }

  /** 删除模型 */
  function removeModel(mi: number): void {
    if (!editable()) return
    if (models.value.length <= 1) {
      ui.toast('至少保留一个模型')
      return
    }
    const [gone] = models.value.splice(mi, 1)
    ui.toast(`已删除模型 ${gone?.name ?? ''}`)
  }

  /** 重命名模型（行内编辑用；稳定 ID 不变，接口引用不失效） */
  function renameModel(mi: number, name: string): void {
    if (!editable()) return
    const m = models.value[mi]
    if (m && name.trim()) m.name = name.trim()
  }

  /** 整体替换模型列表（迭代分支切换 / 恢复快照用；归一补齐稳定 ID） */
  function replaceModels(list: ModelSchema[]): boolean {
    if (!editable()) return false
    const seen = new Set<string>()
    const next = (Array.isArray(list) ? list : [])
      .map((m, i) => {
        const id0 = typeof m?.id === 'string' && m.id.trim() ? m.id.trim() : `model-${i}`
        let id = id0
        let n = 2
        while (seen.has(id)) id = `${id0}-${n++}`
        seen.add(id)
        return { ...m, id, fields: (m.fields ?? []).map((f) => [...f] as ModelField) }
      })
    models.value = next
    return true
  }

  /* ---------------- 字段级 actions ---------------- */

  /** 添加字段行（默认占位 string 字段） */
  function addField(mi: number, field?: ModelField): void {
    if (!editable()) return
    models.value[mi]?.fields.push(field ?? ['newField', 'string', ''])
  }

  /** 删除字段行 */
  function removeField(mi: number, fi: number): void {
    if (!editable()) return
    models.value[mi]?.fields.splice(fi, 1)
  }

  /**
   * 更新字段单元格：col 0 名称 / 1 类型 / 2 说明（行内编辑）。
   * 名称清空时回退占位名，避免出现无名行。
   */
  function updateField(mi: number, fi: number, col: 0 | 1 | 2, value: string): void {
    if (!editable()) return
    const row = models.value[mi]?.fields[fi]
    if (!row) return
    row[col] = col === 0 && !value.trim() ? 'newField' : value
  }

  /** 设置字段是否必填（样例校验缺失必填字段路径） */
  function toggleFieldRequired(mi: number, fi: number, required: boolean): void {
    if (!editable()) return
    const row = models.value[mi]?.fields[fi]
    if (!row) return
    row[3] = required
  }

  /**
   * 代码扫描提案落地（同步域 applyScan 批准后由视图调用；幂等）。
   * 审批权限已在 project.guard('applyscan') 校验过，这里不重复拦。
   */
  function ensureScanField(mi: number, field: ModelField): void {
    const m = models.value[mi]
    if (!m || m.fields.some((f) => f[0] === field[0])) return
    m.fields.push([...field] as ModelField)
    ui.toast(`已更新 ${m.name} 模型 · 新增 ${field[0]}`)
  }

  return {
    models,
    addModel,
    removeModel,
    renameModel,
    replaceModels,
    addField,
    removeField,
    updateField,
    toggleFieldRequired,
    ensureScanField,
  }
})
