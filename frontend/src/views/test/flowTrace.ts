import type { RunRow } from '@/utils/runContext'
import type { Input } from '@/utils/flow'

export interface FlowTrace {
  id: string
  row: RunRow
  label: string
  request: string[]
  response: string[]
  variables: string[]
}
// Debugging only needs selectable field paths. Never retain payload values or request headers.
export function jsonFields(body?: string) {
  const fields: string[] = []
  if (!body || body.length > 1024 * 1024) return fields
  let budget = 500
  function visit(value: unknown, path: string, depth: number) {
    if (--budget < 0 || depth > 12 || fields.length >= 150) return
    if (value === null) return
    if (Array.isArray(value)) {
      if (value.length) visit(value[0], path + '[0]', depth + 1)
    } else if (typeof value === 'object') {
      for (const key of Object.keys(value)) {
        if (budget <= 0 || fields.length >= 150) break
        if (
          !/^[a-zA-Z_][\w-]{0,63}$/.test(key) ||
          ['__proto__', 'prototype', 'constructor'].includes(key)
        )
          continue
        const next = key.includes('-') ? '["' + key + '"]' : '.' + key
        visit((value as Record<string, unknown>)[key], path + next, depth + 1)
      }
    } else fields.push(path)
  }
  try {
    visit(JSON.parse(body), '$', 0)
  } catch {
    /* Binary and non-JSON bodies have no selectable paths. */
  }
  return fields
}
export function traceFields(
  request: string | undefined,
  response: string | undefined,
  inputs: Input[],
  vars: Record<string, unknown>,
) {
  return {
    request: jsonFields(request),
    response: jsonFields(response),
    variables: [
      ...inputs.map(
        (b) => b.path + ' → ' + b.target + ' · ' + b.key + '  (' + typeof b.value + ')',
      ),
      ...Object.keys(vars)
        .slice(0, 80)
        .map((k) => k + '  ·  已隐藏'),
    ],
  }
}
