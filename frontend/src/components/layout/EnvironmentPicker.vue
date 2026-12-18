<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import AppIcon from '@/components/icons/AppIcon.vue'
import { useActions } from '@/composables/useActions'
import { useProject } from '@/stores/project'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import { environmentHost } from '@/vars/baseUrl'

const project = useProject()
const session = useSession()
const ui = useUi()
const route = useRoute()
const { run } = useActions()
const anchor = ref<HTMLElement>()
const panel = ref<HTMLElement>()
const search = ref<HTMLInputElement>()
const query = ref('')
const current = computed(() => project.activeEnv()?.name || '选择环境')
const canManage = computed(() => session.canOpen('envs'))
const options = computed(() =>
  project.envs
    .map((env, index) => ({ env, index }))
    .filter(({ env }) => env.name.toLowerCase().includes(query.value.trim().toLowerCase())),
)

function position() {
  if (!anchor.value || !panel.value) return
  const rect = anchor.value.getBoundingClientRect()
  panel.value.style.setProperty('--top-edge', rect.bottom + 6 + 'px')
  panel.value.style.right =
    Math.max(8, Math.min(window.innerWidth - rect.right, window.innerWidth - 288)) + 'px'
}

function toggle(event: Event) {
  if ((event as ToggleEvent).newState === 'open') {
    ui.closePop()
    query.value = ''
    window.addEventListener('resize', position)
    void nextTick(() => {
      search.value?.focus()
      panel.value?.querySelector('[aria-pressed="true"]')?.scrollIntoView({ block: 'nearest' })
    })
  } else {
    window.removeEventListener('resize', position)
  }
}
onBeforeUnmount(() => window.removeEventListener('resize', position))
function close() {
  if (panel.value?.matches(':popover-open')) panel.value.hidePopover()
}
watch(
  () => route.name,
  (_, previous) => {
    if (previous) close()
  },
)
watch(() => ui.modal, close)

function select(index: number) {
  close()
  if (index !== project.envIndex) run('setenv:' + index)
}
function manage() {
  close()
  run('go:envs')
}
function navigate(event: KeyboardEvent) {
  if (event.isComposing) return
  if (event.key === 'Enter' && event.target === search.value) {
    const first = options.value[0]
    if (first && query.value.trim()) select(first.index)
    return
  }
  if (event.key !== 'ArrowDown' && event.key !== 'ArrowUp') return
  event.preventDefault()
  const items = [...panel.value!.querySelectorAll<HTMLElement>('input,button')]
  const index = items.indexOf(event.target as HTMLElement)
  items[(index + (event.key === 'ArrowDown' ? 1 : -1) + items.length) % items.length]?.focus()
}
</script>

<template>
  <div
    ref="anchor"
    class="environmentPicker"
    :class="{ production: /生产|正式|\bprod(uction)?\b/i.test(current) }"
  >
    <button
      class="switch"
      aria-label="切换环境"
      :title="'切换环境 · ' + current"
      popovertarget="environment-panel"
    >
      <AppIcon name="layers" :size="15" /><span class="cut">{{ current }}</span>
      <AppIcon name="chevron-down" :size="14" />
    </button>
    <button
      v-if="canManage"
      class="manage"
      aria-label="管理环境"
      title="管理环境 · 配置前置 URL 和变量"
      @click="manage"
    >
      <AppIcon name="settings" :size="16" />
    </button>
    <div
      ref="panel"
      id="environment-panel"
      popover="auto"
      role="group"
      aria-label="环境选择"
      @beforetoggle="position"
      @toggle="toggle"
      @keydown.esc.stop
      @keydown="navigate"
    >
      <label class="filterEnv">
        <AppIcon name="search" :size="16" />
        <input
          ref="search"
          v-model="query"
          aria-label="搜索环境"
          placeholder="搜索环境"
          autocomplete="off"
        />
      </label>
      <div class="options">
        <button
          v-for="{ env, index } in options"
          :key="env.id"
          :aria-pressed="index === project.envIndex"
          :aria-label="env.name"
          @click="select(index)"
        >
          <span class="initial">{{ env.name.slice(0, 1) }}</span>
          <span class="cut"
            >{{ env.name }}<small class="cut">{{ environmentHost(env) }}</small></span
          >
          <AppIcon v-if="index === project.envIndex" name="check" :size="16" />
        </button>
        <p v-if="!options.length" class="sub">没有匹配的环境</p>
      </div>
      <button v-if="canManage" class="footer" @click="manage">
        <AppIcon name="settings" :size="16" />管理环境<span>配置 baseUrl 和变量</span>
      </button>
      <p v-else class="sub">当前角色无环境管理权限</p>
    </div>
  </div>
</template>

<style scoped>
.environmentPicker {
  display: flex;
  flex: none;
  align-items: center;
  border: 1px solid color-mix(in srgb, var(--accent) 28%, var(--line));
  border-radius: 8px;
  background: var(--light);
  color: var(--accent);
  max-width: clamp(150px, 18vw, 210px);
}
.production {
  color: var(--red);
  background: color-mix(in srgb, var(--red) 7%, var(--bg));
  border-color: color-mix(in srgb, var(--red) 32%, var(--line));
}
.switch,
.manage {
  height: 32px;
  gap: 6px;
  border-radius: 7px;
}
.switch {
  padding-inline: 10px 8px;
  font-weight: 600;
}
.manage {
  width: 34px;
  flex: none;
  border-left: 1px solid color-mix(in srgb, currentColor 20%, transparent);
  border-radius: 0 7px 7px 0;
}
.switch:hover,
.manage:hover,
.environmentPicker:has(:popover-open) .switch {
  color: inherit;
  background: color-mix(in srgb, currentColor 8%, transparent);
}
#environment-panel {
  position: fixed;
  inset: var(--top-edge) 8px auto auto;
  width: min(280px, calc(100vw - 16px));
  max-height: calc(100dvh - var(--top-edge) - 8px);
  margin: 0;
  padding: 0;
  color: var(--text);
  background: var(--bg);
  border: 1px solid var(--line);
  border-radius: 12px;
  box-shadow: 0 12px 40px #14234b26;
}
#environment-panel:popover-open {
  display: flex;
  flex-direction: column;
}
.filterEnv {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 11px 14px;
  border-bottom: 1px solid var(--line);
  color: var(--muted);
}
.filterEnv:focus-within {
  border-color: var(--accent);
}
.filterEnv input:focus-visible {
  outline: none;
}
.filterEnv input {
  flex: 1;
  color: var(--ink);
}
.options {
  overflow: auto;
  max-height: 320px;
  padding: 5px;
}
.options button,
.footer {
  width: 100%;
  justify-content: flex-start;
  padding: 8px 10px;
  gap: 10px;
  text-align: left;
  border-radius: 7px;
}
.options button:hover,
.footer:hover {
  background: var(--hover);
}
.options button[aria-pressed='true'] {
  background: var(--light);
  color: var(--accent);
  font-weight: 600;
}
.initial {
  display: grid;
  place-items: center;
  background: var(--soft);
  border: 1px solid var(--line);
  border-radius: 6px;
  flex: none;
  width: 28px;
  height: 28px;
}
.options button > .cut {
  flex: 1;
}
.options small {
  display: block;
  color: var(--muted);
  font-weight: 400;
  margin-top: 3px;
}
.footer {
  padding: 12px 15px;
  color: var(--accent);
  border-top: 1px solid var(--line);
  border-radius: 0;
}
.footer span {
  margin-left: auto;
  color: var(--muted);
  font-size: 12px;
}
.sub {
  padding: 12px;
  text-align: center;
}
@media (max-width: 760px) {
  .environmentPicker {
    max-width: min(36vw, 154px);
  }
  .switch {
    gap: 3px;
    font-size: 12px;
    padding-inline: 6px;
  }
  .manage {
    width: 30px;
  }
}
@media (max-width: 410px) {
  .switch :deep(svg:first-child) {
    display: none;
  }
}
</style>
