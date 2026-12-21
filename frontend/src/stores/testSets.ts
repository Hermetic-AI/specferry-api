import { ref, watch } from 'vue'

/**
 * 测试集（P1·10/18）：命名保存的集合运行计划（步骤为接口稳定 ID，顺序即执行顺序）。
 * 保存在本机 localStorage，按作用域（在线项目 / 本地工作区集合）区分；
 * 计划信息（优先级 / 标签 / 说明）用于左栏筛选与排期（对照 Apifox·P1·18）。
 */

export type TestPriority = 'P0' | 'P1' | 'P2' | 'P3' | ''

export interface TestSetMeta {
  priority?: TestPriority
  tags?: string[]
  description?: string
}

/** 与测试页运行设置一致的子集（环境 / 执行方式随工作区，不随计划保存） */
export interface TestSetSettings {
  iterations: number
  concurrency: number
  assertStop: boolean
  allowWriteOps: boolean
  keepBodies: boolean
}

export interface TestSet {
  id: string
  name: string
  /** 'set' = 测试集（缺省）；'suite' = 套件，members 有序，steps 不用 */
  kind?: 'set' | 'suite'
  /** 接口稳定 ID（items[].id），顺序即执行顺序 */
  steps: string[]
  /** 套件成员（测试集 id），顺序即运行顺序（P1·19） */
  members?: string[]
  /** 步骤用例绑定（P1·21）：apiId → 接口详情「测试用例」里的用例名 */
  cases?: Record<string, string>
  meta?: TestSetMeta
  settings: TestSetSettings
  updatedAt: string
}

export function isSuite(s: TestSet | undefined): boolean {
  return !!s && s.kind === 'suite'
}

interface TestSetsPersisted {
  sets: TestSet[]
}

const KEY_PREFIX = 'specferry.testSets.v1:'

function storageKey(scopeKey: string): string {
  return KEY_PREFIX + (scopeKey || 'local')
}

function load(scopeKey: string): TestSet[] {
  try {
    const raw = localStorage.getItem(storageKey(scopeKey))
    if (!raw) return []
    const saved = JSON.parse(raw) as TestSetsPersisted
    return Array.isArray(saved.sets) ? saved.sets.filter((s) => s && s.id && Array.isArray(s.steps)) : []
  } catch {
    return []
  }
}

function persist(scopeKey: string, sets: TestSet[]): void {
  try {
    localStorage.setItem(storageKey(scopeKey), JSON.stringify({ sets }))
  } catch {
    /* 存储不可用（隐私模式）不影响主流程 */
  }
}

export function createTestSets(initialScopeKey: string) {
  let scopeKey = initialScopeKey
  const sets = ref<TestSet[]>(load(scopeKey))
  watch(sets, (v) => persist(scopeKey, v), { deep: true })

  /** 作用域变化（切换项目 / 集合）时重新加载 */
  function reload(nextKey: string): void {
    if (nextKey === scopeKey) return
    scopeKey = nextKey
    sets.value = load(scopeKey)
  }

  function upsert(set: TestSet): void {
    const i = sets.value.findIndex((s) => s.id === set.id)
    set.updatedAt = new Date().toISOString()
    if (i >= 0) sets.value.splice(i, 1, set)
    else sets.value.push(set)
  }

  function remove(id: string): void {
    const i = sets.value.findIndex((s) => s.id === id)
    if (i >= 0) sets.value.splice(i, 1)
  }

  function get(id: string): TestSet | undefined {
    return sets.value.find((s) => s.id === id)
  }

  return { sets, upsert, remove, get, reload }
}

export function newTestSetId(): string {
  return 'ts-' + Math.random().toString(36).slice(2, 10)
}

/** 测试集导出 / 导入的文件形状（kind 字段便于识别） */
export function testSetExportPayload(set: TestSet): string {
  return JSON.stringify({ kind: 'specferry.test-set', schemaVersion: 1, ...set }, null, 2)
}
