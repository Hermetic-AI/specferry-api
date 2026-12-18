<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'

/**
 * F17 懒加载失败恢复页（离线 / 发布新版本后旧 chunk 过期）。
 * - 重试：重新导航到失败目标（由 router 重新触发异步组件加载）；
 * - 重新加载：整页刷新获取最新版本资源，仅清理会话级失效路由状态，不动 localStorage 本地草稿；
 * - 不自动刷新 / 不自动重试，避免离线或服务异常时出现无限循环。
 */
export interface LazyLoadErrorState {
  active: boolean
  target: string
  message: string
  attempts: number
}

const props = withDefaults(
  defineProps<{
    state?: LazyLoadErrorState
    onRetry?: () => void | Promise<void>
    onReload?: () => void
  }>(),
  {
    state: () => ({ active: false, target: '', message: '', attempts: 0 }),
  },
)

const retrying = ref(false)
const offline = computed(() => typeof navigator !== 'undefined' && navigator.onLine === false)
const repeated = computed(() => (props.state.attempts ?? 0) >= 2)

watch(
  () => props.state.active,
  (active) => {
    if (!active) retrying.value = false
  },
)

async function retry(): Promise<void> {
  if (retrying.value) return
  retrying.value = true
  try {
    await props.onRetry?.()
  } finally {
    retrying.value = false
  }
}

function reload(): void {
  props.onReload?.()
}
</script>

<template>
  <div
    v-if="state.active"
    class="lazyLoadMask"
    role="alertdialog"
    aria-modal="true"
    aria-labelledby="lazy-load-title"
    aria-describedby="lazy-load-desc"
  >
    <div class="lazyLoadPanel">
      <div class="lazyLoadHead">
        <AppIcon name="unplug" :size="20" />
        <h2 id="lazy-load-title">
          {{ offline ? '网络不可用，页面资源加载失败' : '页面资源加载失败' }}
        </h2>
      </div>
      <p id="lazy-load-desc" class="lazyLoadDesc">
        <template v-if="offline">
          当前处于离线状态，无法下载页面脚本。恢复网络后可重试当前页面，或重新加载应用。
        </template>
        <template v-else>
          这通常是应用刚刚发布了新版本，旧页面引用的资源已被替换；也可能是网络暂时不可用。
        </template>
      </p>
      <p v-if="state.target" class="lazyLoadTarget">
        目标页面：<code class="mono">{{ state.target }}</code>
      </p>
      <p v-if="state.message" class="lazyLoadDetail">{{ state.message }}</p>
      <p v-if="repeated" class="lazyLoadNotice">
        已多次重试仍失败：请点击「重新加载应用」获取最新版本资源；若仍失败，请检查网络或稍后再试。
      </p>
      <p class="lazyLoadSafe">
        本地集合、环境与草稿保存在本机浏览器（localStorage），重新加载不会清除你的编辑内容。
      </p>
      <div class="lazyLoadActions">
        <button type="button" class="btn" :disabled="retrying" @click="retry">
          <AppIcon name="refresh-cw" :size="15" />{{ retrying ? '重试中…' : '重试当前页面' }}
        </button>
        <button type="button" class="btn primary" @click="reload">
          <AppIcon name="refresh-cw" :size="15" />重新加载应用
        </button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.lazyLoadMask {
  position: fixed;
  inset: 0;
  z-index: 9999;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background: rgba(15, 18, 26, 0.55);
  backdrop-filter: blur(2px);
}
.lazyLoadPanel {
  width: min(560px, 100%);
  padding: 20px 22px;
  border: 1px solid var(--border, #2a2f3a);
  border-radius: 12px;
  background: var(--panel, #141821);
  color: var(--text, #e6e9ef);
  box-shadow: 0 18px 48px rgba(0, 0, 0, 0.35);
}
.lazyLoadHead {
  display: flex;
  align-items: center;
  gap: 8px;
}
.lazyLoadHead h2 {
  margin: 0;
  font-size: 16px;
}
.lazyLoadDesc,
.lazyLoadTarget,
.lazyLoadDetail,
.lazyLoadNotice,
.lazyLoadSafe {
  margin: 10px 0 0;
  font-size: 13px;
  line-height: 1.6;
  white-space: normal;
  color: var(--mute, #94a3b8);
}
.lazyLoadNotice {
  color: var(--orange, #d97706);
}
.lazyLoadActions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 18px;
  flex-wrap: wrap;
}
</style>
