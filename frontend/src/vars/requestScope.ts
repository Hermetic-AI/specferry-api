import { dynamicValue } from './resolve'
import type { ParamRow } from '@/mocks/apis'

/** 一个请求对应一份缓存，独立于可以跨步骤传递的运行变量。 */
export function requestDynamics() {
  const values = new Map<string, string | null>()
  return (name: string) => {
    if (!values.has(name)) values.set(name, dynamicValue(name))
    return values.get(name) ?? null
  }
}
export type Dynamics = ReturnType<typeof requestDynamics>

type QueryRow = { name: string; value: string; source: string }

export function queryLayers() {
  let rows: QueryRow[] = []
  function add(
    params: ParamRow[] | undefined,
    source: string,
    resolve = (value: string) => value,
    inline?: URLSearchParams,
  ) {
    const enabled = (params ?? [])
      .filter(([key, , , , off]) => key && !off)
      .map(([key, value]) => ({ name: resolve(key), value: resolve(value), source }))
    const names = new Set(enabled.map((row) => row.name))
    // 地址栏原串始终在前，不重新编码。与参数表同层，一起覆盖继承值。
    rows = rows.filter((row) => !names.has(row.name) && !inline?.has(row.name))
    rows.push(...enabled)
  }
  return { add, rows: () => rows }
}
