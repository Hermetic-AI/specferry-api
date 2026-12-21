<!--
  RunDetailDrawer（P0·09）：单条运行结果详情抽屉（teleport 到 body）
  - 右侧 460px 抽屉 + 半透明遮罩（点击遮罩关闭）
  - 区块：请求 / 结果（状态码·耗时·error·scriptError）/ 断言列表 / 脚本日志 / 响应正文
  - 底部操作：打开接口定义 / 重跑
-->
<template>
  <Teleport to="body">
    <template v-if="open && row">
      <div class="drawerMask" @click="emit('close')" />
      <aside class="runDrawer" role="dialog" aria-label="运行结果详情">
        <header class="drawerHead">
          <span v-if="row.method" class="method" :class="row.method">{{ row.method }}</span>
          <strong class="drawerName">{{ row.name }}</strong>
          <span class="badge" :class="badgeClass(row)">{{ outcomeLabel(row) }}</span>
          <button type="button" class="closeBtn" aria-label="关闭" @click="emit('close')">×</button>
        </header>

        <div class="drawerBody">
          <section>
            <h4>请求</h4>
            <code class="mono reqUrl">{{ row.url || '—' }}</code>
            <div class="tagLine">
              <span class="tag">{{ row.modeLabel }} / {{ row.executor }}</span>
              <span class="tag">环境 {{ row.envName || '—' }}</span>
            </div>
          </section>

          <section>
            <h4>结果</h4>
            <div class="kv">
              <span>状态码 {{ row.status || '—' }} {{ row.statusText }}</span>
              <span>耗时 {{ row.elapsed }} ms</span>
            </div>
            <div v-if="row.error" class="notice drawerFail">{{ row.error }}</div>
            <div v-if="row.scriptError" class="notice drawerFail">
              脚本错误：{{ row.scriptError }}
            </div>
          </section>

          <section>
            <h4>断言（{{ row.assertions.length }}）</h4>
            <ul v-if="row.assertions.length" class="assertList">
              <li v-for="(a, ai) in row.assertions" :key="ai" :class="a.pass ? 'aPass' : 'aFail'">
                <span class="mark">{{ a.pass ? '✓' : '✗' }}</span>
                <span>{{ a.name }}</span>
                <span v-if="a.detail" class="sub aDetail">{{ a.detail }}</span>
              </li>
            </ul>
            <p v-else class="mute">无断言</p>
          </section>

          <section>
            <h4>脚本日志（{{ row.logs.length }}）</h4>
            <div v-if="row.logs.length" class="logBox">
              <pre v-for="(l, li) in row.logs" :key="li" class="mono logLine">{{ l }}</pre>
            </div>
            <p v-else class="mute">无脚本日志</p>
          </section>

          <section>
            <h4>
              响应正文
              <span v-if="row.responseBody && row.responseBodyTruncated" class="tag">已截断</span>
            </h4>
            <pre v-if="row.responseBody" class="mono respBody">{{ row.responseBody }}</pre>
            <p v-else class="mute">未保留响应正文（可在运行栏开启保留响应正文）</p>
          </section>
        </div>

        <footer class="drawerFoot">
          <button type="button" class="btn" @click="emit('open-api', row)">打开接口定义</button>
          <button type="button" class="btn primary" @click="emit('rerun', row)">重跑</button>
        </footer>
      </aside>
    </template>
  </Teleport>
</template>

<script setup lang="ts">
import type { RunRow } from '@/utils/runContext'

defineProps<{
  open: boolean
  row: RunRow | null
}>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'rerun', row: RunRow): void
  (e: 'open-api', row: RunRow): void
}>()

const OUTCOME_LABEL: Record<string, string> = {
  passed: '通过',
  failed: '失败',
  error: '错误',
  simulated: '模拟通过',
  skipped: '跳过',
  cancelled: '已取消',
  notRun: '未执行',
}

function outcomeLabel(row: RunRow): string {
  return OUTCOME_LABEL[row.outcome] ?? row.outcome
}

function badgeClass(row: RunRow): string {
  if (row.outcome === 'passed') return 'badgeOk'
  if (row.outcome === 'failed') return 'badgeFail'
  if (row.outcome === 'error') return 'badgeError'
  if (row.outcome === 'simulated') return 'badgeSim'
  return 'badgeOther'
}
</script>

<style scoped>
.drawerMask {
  position: fixed;
  inset: 0;
  background: rgba(0, 0, 0, 0.45);
  z-index: 90;
}
.runDrawer {
  position: fixed;
  top: 0;
  right: 0;
  bottom: 0;
  width: 460px;
  max-width: 100vw;
  background: var(--bg);
  border-left: 1px solid var(--line);
  box-shadow: -16px 0 36px rgba(0, 0, 0, 0.22);
  display: flex;
  flex-direction: column;
  z-index: 91;
}

.drawerHead {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 12px 16px;
  border-bottom: 1px solid var(--line);
}
.drawerName {
  flex: 1;
  min-width: 0;
  overflow-wrap: anywhere;
  font-size: 14px;
}
.closeBtn {
  border: 0;
  background: transparent;
  padding: 2px 8px;
  font-size: 18px;
  line-height: 1;
  color: var(--muted);
  cursor: pointer;
}
.closeBtn:hover {
  color: var(--red, #d53754);
}

/* 状态徽标语义色 */
.badgeOk {
  color: var(--green, #16a34a);
  background: color-mix(in srgb, var(--green, #16a34a) 12%, transparent);
}
.badgeFail {
  color: var(--red, #d53754);
  background: color-mix(in srgb, var(--red, #d53754) 12%, transparent);
}
.badgeError {
  color: var(--orange, #b66309);
  background: color-mix(in srgb, var(--orange, #b66309) 12%, transparent);
}
.badgeSim {
  color: var(--blue, #1c6ea5);
  background: color-mix(in srgb, var(--blue, #1c6ea5) 12%, transparent);
}
.badgeOther {
  color: var(--muted);
  background: var(--soft);
}

.drawerBody {
  flex: 1;
  overflow: auto;
  padding: 14px 16px;
}
.drawerBody section + section {
  margin-top: 18px;
}
.drawerBody h4 {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 0 0 8px;
  font-size: 13px;
  font-weight: 600;
  color: var(--muted);
}
.reqUrl {
  display: block;
  margin-bottom: 8px;
  font-size: 12px;
  overflow-wrap: anywhere;
}
.tagLine {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}
.kv {
  display: flex;
  flex-wrap: wrap;
  gap: 14px;
  font-size: 13px;
}
.drawerFail {
  margin: 8px 0 0;
  color: var(--red, #d53754);
}

.assertList {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: 13px;
}
.assertList li {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 8px;
}
.assertList .mark {
  flex: none;
}
.aPass .mark {
  color: var(--green, #16a34a);
}
.aFail .mark {
  color: var(--red, #d53754);
}
.aDetail {
  overflow-wrap: anywhere;
}

.logBox {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.logLine {
  margin: 0;
  padding: 6px 10px;
  border-radius: 6px;
  background: var(--soft);
  font-size: 12px;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.respBody {
  margin: 0;
  padding: 10px 12px;
  border-radius: 6px;
  background: var(--soft);
  font-size: 12px;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  max-height: 320px;
  overflow: auto;
}

.drawerFoot {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  padding: 12px 16px;
  border-top: 1px solid var(--line);
}
</style>
