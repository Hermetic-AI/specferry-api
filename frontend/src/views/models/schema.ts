export function inferSchema(value: unknown): Record<string, unknown> {
  if (value === null) return {}
  if (Array.isArray(value)) {
    const types = [...new Set(value.map((v) => JSON.stringify(inferSchema(v))))]
    return { type: 'array', items: types.length === 1 ? JSON.parse(types[0]!) : {} }
  }
  if (typeof value === 'object')
    return {
      type: 'object',
      properties: Object.fromEntries(
        Object.entries(value).map(([key, v]) => [key, inferSchema(v)]),
      ),
    }
  return { type: typeof value }
}
