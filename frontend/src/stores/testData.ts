import { ref, watch } from 'vue'

/**
 * 测试数据（P1·20）：命名保存的数据集，列即变量名，行即每轮运行的数据。
 * 保存在本机 localStorage，按作用域（在线项目 / 本地工作区集合）区分；
 * 可分环境配置（byEnv：某个环境单独一份，其他环境用默认 rows）。
 * 敏感列只影响编辑展示与导出；数据原文不写入报告（与临时数据文件同一口径）。
 */

export interface TestDataset {
  id: string
  name: string
  /** 列名 = 变量名 */
  variables: string[]
  /** 与 variables 对齐；敏感列在编辑器用密码型输入、导出留空 */
  secret?: boolean[]
  /** 默认数据行（与 variables 对齐） */
  rows: string[][]
  /** 某个环境单独一份（键为环境 id）；没有的环境用 rows */
  byEnv?: Record<string, string[][]>
  updatedAt: string
}

interface TestDatasetsPersisted {
  datasets: TestDataset[]
}

const KEY_PREFIX = 'specferry.testData.v1:'

function storageKey(scopeKey: string): string {
  return KEY_PREFIX + (scopeKey || 'local')
}

function load(scopeKey: string): TestDataset[] {
  try {
    const raw = localStorage.getItem(storageKey(scopeKey))
    if (!raw) return []
    const saved = JSON.parse(raw) as TestDatasetsPersisted
    return Array.isArray(saved.datasets)
      ? saved.datasets.filter((d) => d && d.id && d.name && Array.isArray(d.variables))
      : []
  } catch {
    return []
  }
}

function persist(scopeKey: string, datasets: TestDataset[]): void {
  try {
    localStorage.setItem(storageKey(scopeKey), JSON.stringify({ datasets }))
  } catch {
    /* 存储不可用（隐私模式）不影响主流程 */
  }
}

export function createTestData(initialScopeKey: string) {
  let scopeKey = initialScopeKey
  const datasets = ref<TestDataset[]>(load(scopeKey))
  watch(datasets, (v) => persist(scopeKey, v), { deep: true })

  /** 作用域变化（切换项目 / 集合）时重新加载 */
  function reload(nextKey: string): void {
    if (nextKey === scopeKey) return
    scopeKey = nextKey
    datasets.value = load(scopeKey)
  }

  function upsert(ds: TestDataset): void {
    const i = datasets.value.findIndex((d) => d.id === ds.id)
    ds.updatedAt = new Date().toISOString()
    if (i >= 0) datasets.value.splice(i, 1, ds)
    else datasets.value.push(ds)
  }

  function remove(id: string): void {
    const i = datasets.value.findIndex((d) => d.id === id)
    if (i >= 0) datasets.value.splice(i, 1)
  }

  function get(id: string): TestDataset | undefined {
    return datasets.value.find((d) => d.id === id)
  }

  return { datasets, upsert, remove, get, reload }
}

export function newTestDataId(): string {
  return 'td-' + Math.random().toString(36).slice(2, 10)
}

/** 当前环境应使用的数据行（分环境优先，其次默认） */
export function datasetRowsFor(d: TestDataset, envId?: string): string[][] {
  if (envId && d.byEnv && Array.isArray(d.byEnv[envId])) return d.byEnv[envId]!
  return d.rows
}
