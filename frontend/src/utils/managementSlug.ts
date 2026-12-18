export function fallbackSlug(kind: 'space' | 'project') {
  const bytes = crypto.getRandomValues(new Uint8Array(5))
  return kind + '-' + Array.from(bytes, (n) => n.toString(16).padStart(2, '0')).join('')
}

export function nameSlug(name: string, fallback: string) {
  return (
    name
      .toLowerCase()
      .replace(/[^a-z0-9]+/g, '-')
      .slice(0, 160)
      .replace(/^-+|-+$/g, '') || fallback
  )
}
