interface Handoff {
  instance: string
  projectId: string
  lineId: string
  rev: number
  rootHash: string
}

// 交接文本只用于比较，永远不作为同步指令或请求地址。
export function compareHandoff(text: string, current: Handoff): string {
  const invalid = '交接摘要不完整或格式有误，请重新复制'
  let input: Partial<Handoff> | null
  try {
    input = JSON.parse(text)
  } catch {
    return invalid
  }
  if (
    !input ||
    typeof input.instance !== 'string' ||
    !input.projectId ||
    !input.lineId ||
    !Number.isSafeInteger(input.rev) ||
    !input.rootHash
  )
    return invalid
  if (input.instance !== current.instance) return '服务地址不同，请核对实例或代理地址'
  if (input.projectId !== current.projectId) return '项目不同，请先切换项目'
  if (input.lineId !== current.lineId) return '协作线不同，请先切换协作线'
  if (input.rev !== current.rev || input.rootHash !== current.rootHash)
    return '版本不同，请重新获取网页端摘要'
  return '实例、项目、协作线和版本一致。请继续核对本地工作区与同步计划。'
}
