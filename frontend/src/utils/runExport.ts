import type { RunReport, RunRow } from '@/utils/runContext'

/**
 * 运行报告导出（W06）：
 * - JSON：固化运行条件、来源 runId、父/关联运行与每行来源字段；
 *   模拟结果保留 simulated 状态与执行方式，不记为真实通过；数据行原文 / 敏感值不写入。
 * - JUnit XML：条件 / 来源写入 suite 属性与用例名；模拟结果记为 skipped，不记为真实通过。
 */

function xmlEscape(s: string): string {
  return s
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&apos;')
}

/** 行归属标签：数据行 / 轮次 / 场景步骤 / 脚本备注 / 重试次数 */
export function rowDataTagOf(r: RunRow, rep?: RunReport | null): string {
  const parts: string[] = []
  if (r.dataRow !== undefined) parts.push(`数据行 ${r.dataRow + 1}`)
  if (r.dataRowId) parts.push(`行ID ${r.dataRowId}`)
  if ((rep?.iterations ?? 1) > 1) parts.push(`第 ${r.iteration + 1} 轮`)
  if (rep?.scenarioName) parts.push(`步骤 ${r.stepIndex + 1}`)
  if (r.stepLabel) parts.push(r.stepLabel)
  if (r.attempt > 1) parts.push(`尝试 ${r.attempt}`)
  return parts.join(' · ')
}

export function exportRunJson(
  rep: RunReport,
  download: (name: string, content: string) => void,
): void {
  const payload = {
    kind: 'specferry.run-report',
    schemaVersion: 2,
    collection: rep.projectName,
    revision: rep.revision,
    stepIds: rep.stepIds,
    selectedRowIds: rep.selectedRowIds,
    targetSummary: rep.targetSummary,
    reportId: rep.id,
    runId: rep.runId,
    originRunId: rep.originRunId,
    sourceRunIds: rep.sourceRunIds,
    parentRunId: rep.parentRunId,
    linkedRunId: rep.linkedRunId,
    linkedReportId: rep.linkedReportId,
    conditions: {
      configVersion: rep.configVersion,
      apiVersions: rep.apiVersions,
      interfaceVersion: rep.interfaceVersion,
      planDigest: rep.planDigest,
      dataDigest: rep.dataDigest,
      dataRowCount: rep.dataRowCount,
      envId: rep.envId,
      envName: rep.envName,
      mode: rep.mode,
      modeLabel: rep.modeLabel,
      executor: rep.executor,
      iterations: rep.iterations,
      scenarioId: rep.scenarioId,
      scenarioName: rep.scenarioName,
    },
    conditionKey: rep.conditionKey,
    startedAt: rep.startedAt,
    finishedAt: rep.finishedAt,
    mode: rep.mode,
    modeLabel: rep.modeLabel,
    executor: rep.executor,
    envId: rep.envId,
    envName: rep.envName,
    scenarioName: rep.scenarioName,
    iterations: rep.iterations,
    dataRowCount: rep.dataRowCount,
    dataDigest: rep.dataDigest,
    apiVersions: rep.apiVersions,
    interfaceVersion: rep.interfaceVersion,
    planDigest: rep.planDigest,
    total: rep.total,
    executed: rep.executed,
    passed: rep.passed,
    failed: rep.failed,
    errors: rep.errors,
    skipped: rep.skipped,
    cancelled: rep.cancelled,
    notRun: rep.notRun,
    simulated: rep.simulated,
    stopped: rep.stopped,
    haltedBy: rep.haltedBy,
    selected: rep.selected,
    assertStop: rep.assertStop,
    results: rep.rows,
  }
  download(
    `specferry-run-${new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-')}.json`,
    JSON.stringify(payload, null, 2),
  )
}

export function exportRunJunit(
  rep: RunReport,
  download: (name: string, content: string) => void,
): void {
  const totalMs = rep.rows.reduce((a, r) => a + r.elapsed, 0)
  const clsBase = xmlEscape(
    [rep.projectName || 'SpecFerry', rep.modeLabel, rep.envName || '未选择', rep.executor].join(' · '),
  )
  const cases = rep.rows
    .map((r) => {
      const tag = rowDataTagOf(r, rep)
      const name = xmlEscape(
        `${r.method} ${r.name}${tag ? ' [' + tag + ']' : ''} · 来源 ${r.runId} · 数据行 ${r.dataRowId ?? '—'} · 尝试 ${r.attempt} · 环境 ${r.envName || '—'} · ${r.modeLabel}/${r.executor}`,
      )
      const time = (r.elapsed / 1000).toFixed(3)
      if (r.outcome === 'passed') {
        return `    <testcase classname="${clsBase}" name="${name}" time="${time}" />`
      }
      if (r.outcome === 'simulated') {
        return `    <testcase classname="${clsBase}" name="${name}" time="${time}">\n      <skipped message="模拟执行（非真实通过）· 执行方式 ${xmlEscape(r.modeLabel)} / ${xmlEscape(r.executor)}" />\n    </testcase>`
      }
      if (r.outcome === 'skipped' || r.outcome === 'cancelled' || r.outcome === 'notRun') {
        const reason =
          r.outcome === 'skipped'
            ? '跳过'
            : r.outcome === 'cancelled'
              ? '已取消（未执行）'
              : '未执行（提前结束）'
        return `    <testcase classname="${clsBase}" name="${name}" time="${time}">\n      <skipped message="${xmlEscape(reason + (r.error ? ' · ' + r.error : ''))}" />\n    </testcase>`
      }
      const prefix = r.outcome === 'error' ? '[错误] ' : r.simulated ? '[模拟执行] ' : ''
      const msg = xmlEscape(prefix + (r.error || r.scriptError || `status ${r.status} · 断言失败`))
      const details = xmlEscape(
        r.assertions
          .map((a) => `${a.pass ? 'PASS' : 'FAIL'} ${a.name}${a.detail ? ' — ' + a.detail : ''}`)
          .join('\n'),
      )
      const tagName = r.outcome === 'error' ? 'error' : 'failure'
      return `    <testcase classname="${clsBase}" name="${name}" time="${time}">\n      <${tagName} message="${msg}">${details}</${tagName}>\n    </testcase>`
    })
    .join('\n')
  const suiteName = xmlEscape(
    `${rep.modeLabel}${rep.envName ? ' · ' + rep.envName : ''} · ${rep.executor} · ${rep.id}`,
  )
  const skippedTotal = rep.skipped + rep.cancelled + rep.notRun + rep.simulated
  const suiteProps: Array<[string, string]> = [
    ['runId', rep.runId],
    ['originRunId', rep.originRunId],
    ['sourceRunIds', rep.sourceRunIds.join(',')],
    ['parentRunId', rep.parentRunId ?? ''],
    ['linkedRunId', rep.linkedRunId ?? ''],
    ['linkedReportId', rep.linkedReportId ?? ''],
    ['conditionKey', rep.conditionKey],
    ['configVersion', rep.configVersion || 'unknown'],
    ['mode', rep.mode],
    ['modeLabel', rep.modeLabel],
    ['executor', rep.executor],
    ['envId', rep.envId],
    ['envName', rep.envName],
    ['scenarioId', rep.scenarioId ?? ''],
    ['scenarioName', rep.scenarioName ?? ''],
    ['iterations', String(rep.iterations)],
    ['dataRowCount', String(rep.dataRowCount)],
    ['dataDigest', rep.dataDigest],
    ['interfaceVersion', rep.interfaceVersion],
    ['planDigest', rep.planDigest],
    ['apiVersions', JSON.stringify(rep.apiVersions)],
    ['selected', String(rep.selected)],
    ['executed', String(rep.executed)],
    ['passed', String(rep.passed)],
    ['failed', String(rep.failed)],
    ['errors', String(rep.errors)],
    ['skipped', String(rep.skipped)],
    ['cancelled', String(rep.cancelled)],
    ['notRun', String(rep.notRun)],
    ['simulated', String(rep.simulated)],
    ['haltedBy', rep.haltedBy ?? ''],
  ]
  const propsXml = suiteProps
    .map((entry) => {
      const key = entry[0]
      const value = entry[1]
      return `      <property name="${xmlEscape(key)}" value="${xmlEscape(value)}" />`
    })
    .join('\n')
  const xml = `<?xml version="1.0" encoding="UTF-8"?>\n<testsuites tests="${rep.total}" failures="${rep.failed}" errors="${rep.errors}" skipped="${skippedTotal}" time="${(totalMs / 1000).toFixed(3)}">\n  <testsuite name="${suiteName}" tests="${rep.total}" failures="${rep.failed}" errors="${rep.errors}" skipped="${skippedTotal}" time="${(totalMs / 1000).toFixed(3)}">\n    <properties>\n${propsXml}\n    </properties>\n${cases}\n  </testsuite>\n</testsuites>\n`
  download(
    `specferry-junit-${new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-')}.xml`,
    xml,
  )
}

function csvCell(v: string | number | undefined): string {
  const s = String(v ?? '')
  return /[",\n]/.test(s) ? '"' + s.replace(/"/g, '""') + '"' : s
}

/** 导出 CSV 结果表（P1·14）：一行一个请求；地址与错误沿用报告中的脱敏文本 */
export function exportRunCsv(
  rep: RunReport,
  download: (name: string, content: string) => void,
): void {
  const head = ['结果', '方法', '接口', '状态码', '耗时ms', '轮次', '数据行', '尝试', '断言通过', '断言总数', '错误', '地址']
  const lines = [head.join(',')]
  for (const r of rep.rows) {
    const assertPass = r.assertions.filter((a) => a.pass).length
    lines.push([
      csvCell(r.outcome),
      csvCell(r.method),
      csvCell(r.name),
      r.status || '',
      r.elapsed || 0,
      r.iteration + 1,
      r.dataRow !== undefined ? r.dataRow + 1 : '',
      r.attempt,
      assertPass,
      r.assertions.length,
      csvCell(r.error || r.scriptError || ''),
      csvCell(r.url || ''),
    ].join(','))
  }
  download(
    `specferry-results-${new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-')}.csv`,
    '\uFEFF' + lines.join('\r\n'),
  )
}

const OUTCOME_ZH: Record<string, string> = {
  passed: '通过', failed: '失败', error: '错误', skipped: '跳过', cancelled: '已取消', notRun: '未执行', simulated: '模拟通过',
}

/** 导出自包含 HTML 报告（P1·14）：可直接发送给他人；数据取自报告（已脱敏，不含响应正文与密钥） */
export function exportRunHtml(
  rep: RunReport,
  download: (name: string, content: string) => void,
): void {
  const esc = (v: string | number | undefined): string =>
    String(v ?? '').replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[c] ?? c)
  const bad = rep.failed + rep.errors
  const rate = rep.total ? Math.round(((rep.passed + rep.simulated) / rep.total) * 100) : 0
  const rows = rep.rows
    .map((r) => {
      const assertPass = r.assertions.filter((a) => a.pass).length
      const cls = r.outcome === 'passed' ? '#16a34a' : r.outcome === 'simulated' ? '#2563eb' : bad && (r.outcome === 'failed' || r.outcome === 'error') ? '#dc2626' : '#64748b'
      const detail = r.error || r.scriptError
        ? `<div class="err">${esc(r.error || r.scriptError)}</div>`
        : ''
      const asserts = r.assertions.length
        ? `<div class="as">${r.assertions.map((a) => `${a.pass ? '✓' : '✗'} ${esc(a.name)}${a.detail ? ' — ' + esc(a.detail) : ''}`).join('<br>')}</div>`
        : ''
      return `<tr class="r-${esc(r.outcome)}"><td style="color:${cls}">${esc(OUTCOME_ZH[r.outcome] ?? r.outcome)}</td><td>${esc(r.method)}</td><td>${esc(r.name)}</td><td>${r.status || '—'}</td><td>${r.elapsed} ms</td><td>${assertPass}/${r.assertions.length}</td><td>${esc(r.dataRowId ?? '')}</td><td>${r.attempt}</td><td>${detail}${asserts}</td></tr>`
    })
    .join('')
  const html = `<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8">
<title>运行报告 · ${esc(rep.scenarioName || rep.projectName)} · ${esc(rep.finishedAt.slice(0, 19).replace('T', ' '))}</title>
<style>
body{font:14px/1.6 -apple-system,'Segoe UI','Microsoft YaHei',sans-serif;color:#161d32;margin:24px auto;max-width:1080px;padding:0 16px}
h1{font-size:20px} h2{font-size:16px;margin-top:28px}
.kpi{display:flex;gap:18px;flex-wrap:wrap;margin:12px 0;color:#343e57}
.kpi b{font-size:20px;margin-right:4px}
table{border-collapse:collapse;width:100%;font-size:12px}
th,td{border-bottom:1px solid #e4e8f1;padding:6px 8px;text-align:left;vertical-align:top}
th{background:#f7f8fc;color:#626e86;font-weight:500;white-space:nowrap}
td.r-passed{font-weight:600}
.err{color:#dc2626;white-space:pre-wrap}
.as{color:#626e86;white-space:pre-wrap}
.meta{color:#626e86;font-size:12px;margin:6px 0}
</style></head><body>
<h1>SpecFerry 运行报告 · ${esc(rep.scenarioName || rep.projectName)}</h1>
<p class="meta">${esc(rep.startedAt.slice(0, 19).replace('T', ' '))} → ${esc(rep.finishedAt.slice(0, 19).replace('T', ' '))} · 环境 ${esc(rep.envName || '—')} · ${esc(rep.modeLabel)} / ${esc(rep.executor)}${rep.scenarioName ? ' · 场景 ' + esc(rep.scenarioName) : ''}${rep.haltedBy ? ' · 提前结束：' + esc(rep.haltedBy) : ''}${rep.stopped ? ' · 手动停止' : ''}</p>
<div class="kpi"><span><b>${rate}%</b>通过率</span><span><b>${rep.total}</b>请求</span><span><b style="color:#16a34a">${rep.passed}</b>通过</span><span><b style="color:#dc2626">${rep.failed}</b>失败</span><span><b style="color:#d97706">${rep.errors}</b>错误</span>${rep.simulated ? `<span><b>${rep.simulated}</b>模拟通过</span>` : ''}${rep.notRun ? `<span><b>${rep.notRun}</b>未执行</span>` : ''}</div>
<p class="meta">模拟执行结果标注为模拟通过，不计为真实通过；本文件不含响应正文与密钥，地址与错误信息均已脱敏。</p>
<h2>全部结果（${rep.rows.length}）</h2>
<table><thead><tr><th>结果</th><th>方法</th><th>接口</th><th>状态码</th><th>耗时</th><th>断言</th><th>数据行</th><th>尝试</th><th>明细</th></tr></thead><tbody>${rows}</tbody></table>
</body></html>`
  download(
    `specferry-report-${new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-')}.html`,
    html,
  )
}
