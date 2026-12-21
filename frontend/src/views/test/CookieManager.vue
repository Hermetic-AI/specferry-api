<template>
  <div class="cookieMgr">
    <p class="sub">
      桌面端「本地 Agent」执行时自动保存响应里的 Set-Cookie，同一次运行内后续请求自动带上；关闭桌面端后清空。
      值按敏感信息处理，不写入报告和导出。
    </p>
    <p v-if="!usable" class="notice">
      检测到网页端：本地 Cookie 容器仅在桌面客户端可用；网页端请改用 Token 认证。
    </p>
    <template v-else>
      <div v-if="busy" class="sub">正在读取…</div>
      <template v-else>
        <div v-if="!list.length" class="notice">当前没有保存的 Cookie。</div>
        <div v-else class="tablebox">
          <table>
            <thead>
              <tr>
                <th>名称</th>
                <th>值</th>
                <th>域</th>
                <th>过期</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(c, i) in list" :key="i">
                <td class="mono">{{ c.name }}</td>
                <td class="mono mutedValue" :title="c.value">{{ short(c.value) }}</td>
                <td class="mono">{{ c.domain }}</td>
                <td>{{ expiresLabel(c.expires) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <div class="foot">
          <button type="button" class="link" style="color: var(--red)" :disabled="!list.length || busy" @click="clearAll">
            全部清空
          </button>
          <span class="grow"></span>
          <button type="button" class="btn" @click="emit('close')">关闭</button>
        </div>
      </template>
    </template>
  </div>
</template>

<script setup lang="ts">
/**
 * Cookie 管理（P1·22）：查看 / 清空桌面端本地 Cookie 容器。
 * 仅本地 Agent 保存 Cookie；开发代理与浏览器直连不经过该容器。
 */
import { onMounted, ref } from 'vue'
import { desktopApi } from '@/desktop'

const emit = defineEmits<{ (e: 'close'): void }>()

interface CookieRow {
  name: string
  value: string
  domain: string
  expires?: number
}

const usable = !!desktopApi()
const busy = ref(false)
const list = ref<CookieRow[]>([])

function short(v: string): string {
  return v.length > 14 ? v.slice(0, 6) + '…' + v.slice(-4) : v
}

function expiresLabel(sec?: number): string {
  if (!sec) return '会话结束'
  const ms = sec * 1000
  if (ms < Date.now()) return '已过期'
  const d = new Date(ms)
  return `${d.getMonth() + 1}-${d.getDate()} ${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
}

async function reload(): Promise<void> {
  const d = desktopApi()
  if (!d) return
  busy.value = true
  try {
    const rows = await d.net.cookies()
    list.value = Array.isArray(rows) ? rows : []
  } catch {
    list.value = []
  } finally {
    busy.value = false
  }
}

async function clearAll(): Promise<void> {
  const d = desktopApi()
  if (!d) return
  busy.value = true
  try {
    await d.net.clearCookies()
    list.value = []
  } catch {
    /* 清空失败保持现状 */
  } finally {
    busy.value = false
  }
}

onMounted(() => { void reload() })
</script>

<style scoped>
.cookieMgr { display: flex; flex-direction: column; gap: 10px; min-height: 160px; }
.mutedValue { color: var(--muted); }
.foot { display: flex; align-items: center; gap: 8px; }
</style>
