import { scan } from './scan'

const pathOf = (f: File) => f.webkitRelativePath || f.name
export async function resolveSources(seeds: File[], directory: File[], existing: Set<string>) {
  const index = new Map<string, File[]>()
  for (const file of directory) {
    const key = file.name.replace(/\.java$/i, '')
    const bucket = index.get(key) ?? []
    bucket.push(file)
    index.set(key, bucket)
  }
  const warnings: string[] = []
  let roots = seeds
  if (!roots.length) {
    roots = directory.filter((f) => /Controller\.java$/i.test(f.name))
    if (!roots.length) roots = directory
    else
      warnings.push('项目扫描以 Controller.java 结尾的文件为入口。其他入口可通过「补充文件」添加。')
  }
  const sources = new Map<File, { name: string; text: string }>()
  let bytes = 0
  const defined = new Set(existing)
  let batch = roots
  while (batch.length) {
    bytes += batch.reduce((n, f) => n + f.size, 0)
    if (sources.size + batch.length > 300 || bytes > 5000000)
      throw Error(
        '解析范围超过 300 个文件或 5 MB。请先选择需要的接口文件，再用「自动查找依赖」选择整个项目。',
      )
    const loaded = await Promise.all(
      batch.map(async (f) => ({ name: pathOf(f), text: await f.text() })),
    )
    const result = scan(loaded)
    for (const name of result.models.keys()) defined.add(name)
    batch.forEach((f, i) => sources.set(f, loaded[i]!))
    const next = new Set<File>()
    for (const name of result.refs) {
      if (defined.has(name)) continue
      const choices = index.get(name)?.filter((f) => /\.java$/i.test(f.name)) ?? []
      if (!choices.length) continue
      const imports = loaded.flatMap((s) =>
        Array.from(s.text.matchAll(/^\s*import\s+([\w.]+)\s*;/gm), (m) => m[1]!).filter((p) =>
          p.endsWith('.' + name),
        ),
      )
      const matches = imports.length
        ? choices.filter((f) =>
            imports.every(
              (p) =>
                ('/' + pathOf(f)).endsWith('/' + p.replaceAll('.', '/') + '.java') ||
                ('/' + p.replaceAll('.', '/') + '.java').endsWith('/' + pathOf(f)),
            ),
          )
        : choices
      const match = matches[0]
      if (matches.length !== 1 || !match)
        warnings.push(name + ' 包路径不匹配或存在同名文件，请手动补充。')
      else if (!sources.has(match)) next.add(match)
    }
    batch = [...next]
  }
  const result = scan([...sources.values()])
  result.warnings.push(...new Set(warnings))
  return { result, files: [...sources.keys()] }
}
