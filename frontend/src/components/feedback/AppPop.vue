<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import { useUi, type PopItem } from '@/stores/ui'
import { useSession } from '@/stores/session'
import { useActions } from '@/composables/useActions'

const ui = useUi()
const session = useSession()
const { run } = useActions()

const popEl = ref<HTMLElement | null>(null)
const pos = ref({ left: '0px', top: '0px' })

// 原型 pop()：渲染前按 permitted 过滤，全部被滤掉则不展示
const items = computed<PopItem[]>(() =>
  (ui.pop?.items ?? []).filter((it) => session.permitted(it.action)),
)

// 原型 pop()/fitPop() 的防溢出定位：渲染后按自身宽高微调，必要时向上翻转
watch(
  () => ui.pop,
  async (current, prior) => {
    if (!current && prior?.keyboardTrigger && popEl.value?.contains(document.activeElement))
      prior.keyboardTrigger.focus({ preventScroll: true })
    await nextTick()
    const el = popEl.value
    const state = ui.pop
    if (!el || !state) return
    if (state.keyboardTrigger) el.querySelector('button')?.focus({ preventScroll: true })
    const w = el.offsetWidth
    const h = el.offsetHeight
    const anchorTop = state.anchorTop ?? state.y
    pos.value = {
      left: Math.max(6, Math.min(state.x, window.innerWidth - w - 8)) + 'px',
      top:
        state.y + h > window.innerHeight - 9
          ? Math.max(6, anchorTop - h - 5) + 'px'
          : state.y + 5 + 'px',
    }
  },
  { immediate: true },
)

function pick(it: PopItem) {
  const handler = ui.pop?.onAction
  ui.closePop() // 原型：点击带 data-act 的按钮先清空 #pop 再分发
  if (handler) handler(it.action)
  else run(it.action)
}

// 点击层外关闭（捕获阶段先于元素处理器，保证「先关旧再开新」的同原型顺序）
function onDocClick(e: MouseEvent) {
  if (!ui.pop) return
  if (e.target instanceof Node && popEl.value && popEl.value.contains(e.target)) return
  ui.closePop()
}

onMounted(() => document.addEventListener('click', onDocClick, true))
onBeforeUnmount(() => document.removeEventListener('click', onDocClick, true))
</script>

<template>
  <div
    v-if="ui.pop && items.length"
    id="pop"
    :class="{ createMenu: ui.pop.layout === 'create' }"
    ref="popEl"
    :style="pos"
    @click.stop
  >
    <template v-for="(it, i) in items" :key="it.action + ':' + i">
      <div v-if="it.heading" class="menuHeading">{{ it.heading }}</div>
      <!-- 纯分组标题项（label 为空）只渲染标题，不出按钮 -->
      <button
        v-if="it.label"
        class="choice"
        :class="{ active: it.active, danger: it.danger }"
        @click="pick(it)"
      >
        <span
          v-if="ui.pop.layout === 'create' && it.icon"
          class="menuIcon"
          :class="{ colored: it.iconColor }"
          :style="{ backgroundColor: it.iconColor }"
        >
          <AppIcon :name="it.icon" :size="15" />
        </span>
        <AppIcon v-else-if="it.icon" :name="it.icon" :size="16" />
        <span class="popText"
          >{{ it.label
          }}<small v-if="it.sub && !ui.pop.layout" class="mute">{{ it.sub }}</small></span
        >
        <kbd v-if="ui.pop.layout && it.sub">{{ it.sub }}</kbd>
        <AppIcon v-if="it.active" name="check" :size="15" />
      </button>
    </template>
  </div>
</template>

<style scoped>
#pop .choice.danger {
  color: var(--red);
  border-top: 1px solid var(--line);
  margin-top: 4px;
}
/* 双行菜单项（环境切换等带 URL 次级文案），仅补原型 span 结构的小缺口 */
.popText {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  text-align: left;
  line-height: 1.7;
}

#pop.createMenu {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  width: min(368px, calc(100vw - 16px));
  padding: 9px;
  column-gap: 4px;
}
.createMenu .menuHeading {
  grid-column: 1 / -1;
  margin: 7px 8px 4px;
  padding-top: 10px;
  border-top: 1px solid var(--line);
  font-size: 12px;
}
.createMenu .menuHeading:first-child {
  border: none;
  margin-top: 0;
  padding-top: 3px;
}
.createMenu .choice {
  align-items: center;
  padding: 7px 8px;
  min-height: 36px;
}
.createMenu .choice:has(kbd) {
  grid-column: 1 / -1;
}
.createMenu .choice:is(:hover, :focus-visible) {
  background: var(--light);
  color: var(--accent);
}
.menuIcon {
  flex: none;
  display: grid;
  place-items: center;
  width: 21px;
  height: 21px;
  color: var(--muted);
  border-radius: 6px;
  background: var(--soft);
}
.menuIcon.colored {
  color: white;
}
.createMenu kbd {
  margin-left: auto;
  font: inherit;
  font-size: 12px;
  color: var(--muted);
}
</style>
