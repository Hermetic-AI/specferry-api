import type { ExecResult } from '@/exec/types'
import type { DocField } from '@/utils/apiDocumentation'

export interface EndpointCase {
  id: string
  name: string
  group: string
  status: number
  contains: string
  variables: string
}
export interface EndpointMock {
  status: number
  body: string
}
export interface Checks {
  cases: EndpointCase[]
  mock?: EndpointMock
}

export function readChecks(key: string): Checks {
  try {
    const data = JSON.parse(localStorage.getItem(key) ?? 'null')
    if (Array.isArray(data?.cases)) return data
  } catch {
    /* private browsing or invalid storage */
  }
  return { cases: [] }
}

export function mockResult(mock: EndpointMock): ExecResult {
  const body = [204, 304].includes(mock.status) ? '' : mock.body
  return {
    ok: mock.status >= 200 && mock.status < 300,
    status: mock.status,
    statusText: 'Mock',
    headers: [
      ['Content-Type', 'application/json'],
      ['X-Simulator', 'SpecFerry Mock'],
    ],
    body,
    bodySize: new TextEncoder().encode(body).length,
    events: [],
    timing: { total: 0, dns: null, tcp: null, tls: null, wait: null, download: null },
  }
}

// Convert the flattened documentation tree back to a sample, preserving arrays and sibling order.
export function generateSample(fields: DocField[]): string {
  let i = 0
  const branch = (depth: number): unknown => {
    const obj: Record<string, unknown> = Object.create(null)
    while (i < fields.length && fields[i]!.depth === depth) {
      const f = fields[i++]!
      const t = f.type.replace(/\[\]$/, '')
      const value =
        (fields[i]?.depth ?? -1) > depth
          ? branch(fields[i]!.depth)
          : t === 'integer' || t === 'number'
            ? Number(f.example) || 0
            : t === 'boolean'
              ? f.example === 'true'
              : t === 'object'
                ? {}
                : (f.example ?? '')
      const v = f.type.endsWith('[]') ? [value] : value
      if (depth === 0 && (f.name === '[]' || f.name === '$')) return v
      obj[f.name] = v
    }
    return obj
  }
  return JSON.stringify(branch(0), null, 2)
}

export function caseVars(text: string): Record<string, string> {
  if (!text.trim()) return {}
  const data = JSON.parse(text)
  if (
    !data ||
    typeof data !== 'object' ||
    Array.isArray(data) ||
    Object.entries(data).some(
      ([k, v]) =>
        ['__proto__', 'constructor', 'prototype'].includes(k) ||
        !['string', 'number', 'boolean'].includes(typeof v),
    )
  )
    throw new Error('用例变量需要是简单的 JSON 对象')
  return Object.fromEntries(Object.entries(data).map(([k, v]) => [k, String(v)]))
}
