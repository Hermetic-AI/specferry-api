import type { Environment, EnvVar } from '@/mocks/project'
import { isSecretRef } from '@/secrets'

// 与 resolveVars 的覆盖顺序保持一致。全部禁用时仍允许定位并重新启用该行。
export function baseUrlRow(rows: EnvVar[]) {
  const matches = rows.filter((row) => row.key === 'baseUrl')
  return matches.filter((row) => row.enabled !== false).at(-1) ?? matches.at(-1)
}

export function environmentHost(env: Environment) {
  const row = baseUrlRow(env.vars)
  if (row?.enabled === false) return 'baseUrl 已禁用'
  if (!row?.value) return '未配置 baseUrl'
  if (row.secret || isSecretRef(String(row.value))) return '已掩码'
  if (row.value.includes('{{')) return '引用变量'
  try {
    return new URL(row.value).host || '查看前置 URL'
  } catch {
    return '查看前置 URL'
  }
}
