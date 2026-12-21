<script setup lang="ts">
import { computed, ref } from 'vue'
import { execModeLabel } from '@/stores/apis'
import { useEditorApis } from '@/composables/useOnlineWorkbench'
import type { ExecMode } from '@/exec'

const apis = useEditorApis()
const emit = defineEmits<{ dismiss: [] }>()
const all = ref(false)
function activate(index: number, originalId?: string) {
  if (apis.sending) return
  emit('dismiss')
  if (originalId) apis.retryWithOriginal(originalId)
  else apis.sendWithCurrentSettings(index)
}
const recent = computed(() =>
  apis.historyList
    .map((row, index) => ({ row, index }))
    .filter(({ row }) => all.value || (row[4]?.apiId && row[4].apiId === apis.item().id))
    .slice(0, 30)
    .map(({ row, index }) => {
      const snap = row[4]
      const mode = snap?.execMode ?? snap?.mode
      const target = apis.historyTarget(row)
      return {
        index,
        time: row[1],
        elapsed: row[2],
        snap,
        address: apis.maskRequestUrl(snap?.maskedUrl || snap?.url || '', target?.idx ?? -1),
        target,
        mode: mode ? execModeLabel(mode as ExecMode) : '未记录执行位置',
        reason: !snap?.apiId ? '旧记录，无法确认原目标' : !target ? '原接口已删除' : '',
      }
    }),
)
</script>

<template>
  <section class="histStrip" aria-label="最近请求">
    <header class="spread">
      <select v-model="all" class="field" aria-label="历史范围">
        <option :value="false">当前接口</option>
        <option :value="true">全部接口</option>
      </select>
      <span v-if="apis.sending" role="status">运行中，暂不可重发</span>
      <RouterLink class="link" to="/history">查看全部历史</RouterLink>
    </header>
    <p v-if="!recent.length" class="sub">暂无请求记录</p>
    <div v-for="h in recent" :key="h.snap?.requestId || h.index" class="histItem">
      <time>{{ h.time }}</time>
      <template v-if="h.snap">
        <span>{{ h.snap.method }} {{ h.snap.name || '未记录名称' }}</span>
        <span>{{ h.snap.envName || '未记录环境' }} · {{ h.mode }}</span>
        <span class="tag" :class="{ failed: !h.snap.ok || (h.snap.status ?? 0) >= 400 }">
          {{ h.snap.status || h.snap.phase || '未收到响应' }}
          <template v-if="h.snap.redirects?.length">
            · 重定向 {{ h.snap.redirects.length }} 跳</template
          >
        </span>
        <span>{{ h.elapsed }} ms</span>
        <button v-if="h.snap.requestId && h.snap.requestId !== apis.liveRow?.requestId && apis.hasStoredResponse(h.snap.requestId)"
          type="button" class="link" :disabled="apis.loading || apis.wsOpen"
          @click="apis.viewStoredResponse(h.snap.requestId); emit('dismiss')">查看这次响应</button>
        <code>{{ h.address || '未记录地址' }}</code>
      </template>
      <span v-if="h.reason" class="reason">{{ h.reason }}</span>
      <template v-else-if="h.target && apis.canAct('send')">
        <button v-if="h.target.original" class="link" type="button" :disabled="apis.sending"
          title="复用本次会话的请求快照，不重跑脚本和断言"
          @click="activate(h.index, h.snap?.requestId)">按原条件重试</button>
        <span v-else class="reason">快照不可用或当前条件已变，请核对环境、凭据和文件。</span>
        <button class="link" type="button" :disabled="apis.sending"
          title="按当前设置重新计算变量并发送" @click="activate(h.index)">预览本次发送</button>
      </template>
    </div>
  </section>
</template>

<style scoped>
.histStrip {
  margin-top: 16px;
  font-size: 13px;
  color: var(--ink);
}
header,
.histItem {
  min-height: 30px;
  gap: 4px 12px;
  flex-wrap: wrap;
}
.histItem {
  display: flex;
  align-items: center;
  border-top: 1px solid var(--line);
  overflow-wrap: anywhere;
  padding-block: 14px;
}
time,
code {
  font-family: var(--mono);
  font-size: 12px;
}
header select {
  width: auto;
}
header {
  padding-bottom: 12px;
}
code {
  flex: 1 1 100%;
  white-space: normal;
}
.reason,
time {
  color: var(--muted);
}
.link {
  min-height: 28px;
  padding-inline: 6px;
  font-size: 13px;
}
.link:focus-visible {
  outline: 2px solid var(--accent);
  outline-offset: -2px;
}
.link:disabled {
  color: var(--muted);
  opacity: 1;
  cursor: not-allowed;
}
.failed {
  color: var(--red);
}
@media (pointer: coarse), (max-width: 760px) {
  .link {
    min-height: 42px;
  }

  .histItem {
    padding-block: 6px;
  }
}
</style>
