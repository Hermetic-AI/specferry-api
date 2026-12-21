<script setup lang="ts">
import { onlineActions } from '@/composables/onlineActions'
import { usePlatform } from '@/stores/platform'
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useSession } from '@/stores/session'
import { useUi } from '@/stores/ui'
import { useApis, useOnlineApis } from '@/stores/apis'
import { useDataSource } from '@/stores/dataSource'
import { useApiNavigation } from '@/composables/useApiNavigation'
import { useActions } from '@/composables/useActions'

const router = useRouter()
const session = useSession()
const ui = useUi()
const online = useDataSource().mode.value === 'online'
const platform = usePlatform()
const apis = online ? useOnlineApis() : useApis()
const { openDetail } = useApiNavigation()
const { run } = useActions()

const q = ref('')
const active = ref(0)
const fieldEl = ref<HTMLInputElement | null>(null)

onMounted(() => fieldEl.value?.focus())

interface Entry {
  action: string
  name: string
  chip: string
  url: string
  /** 任务别名小标签（如「任务」），普通条目无（P2·10） */
  tag?: string
  /** 别名执行体：存在时点击 / 回车直接执行（P2·10） */
  alias?: Alias
}

/** 任务别名（P2·10）：高频任务直达入口，与普通搜索结果合并展示（按目标页去重） */
interface Alias {
  id: string
  /** 触发关键词（与输入统一小写比较） */
  keys: string[]
  title: string
  /** 目标页 key（destinations），用于权限过滤与结果去重 */
  target: string
  go: () => void
}

const aliases: Alias[] = [
  {
    id: 'curl-import',
    keys: ['curl', '粘贴命令'],
    title: '导入 cURL',
    target: 'formats',
    go: () => {
      ui.closeModal()
      if (online) onlineActions().edit(undefined, '', 'HTTP', true)
      else void router.push('/formats?anchor=import&import=curl')
    },
  },
  {
    id: 'har-import',
    keys: ['har', '抓包'],
    title: '导入 HAR',
    target: 'formats',
    go: () => {
      ui.closeModal()
      void router.push({ path: '/formats', query: { anchor: 'import', format: 'har' } })
    },
  },
  {
    id: 'import-export',
    keys: ['导入', '导入导出'],
    title: '打开导入与导出',
    target: 'formats',
    go: () => {
      ui.closeModal()
      void router.push({ path: '/formats', query: { anchor: 'import' } })
    },
  },
  {
    id: 'configure-env',
    keys: ['管理环境', '环境管理', '环境变量', 'baseurl', '前置 url', '前置地址'],
    title: '管理环境 · 配置 baseUrl 和变量',
    target: 'envs',
    go: () => {
      ui.closeModal()
      run('go:envs')
    },
  },
  {
    id: 'switch-env',
    keys: ['切换环境'],
    title: '切换环境',
    target: 'envs',
    // 优先复用现有环境选择器弹层（useActions 'env'）；锚点是搜索框，须在弹层卸载前打开
    go: () => {
      run('env', fieldEl.value)
      ui.closeModal()
    },
  },
  {
    id: 'proto-center',
    keys: ['协议', 'grpc'],
    title: '打开协议中心',
    target: 'catalog',
    go: () => {
      ui.closeModal()
      void router.push('/catalog')
    },
  },
  {
    id: 'open-docs',
    keys: ['文档'],
    title: '打开文档管理',
    target: 'docs',
    // 跨页上下文（P2·12）：带当前已选接口稳定 ID，文档页据此定位（接收端由文档页实现）
    go: () => {
      ui.closeModal()
      const id = apis.item()?.id
      void router.push(id ? { path: '/docs', query: { focus: id } } : '/docs')
    },
  },
]

// 原型 query()：接口集合 + 角色可见页面
const entries = computed<Entry[]>(() => [
  ...apis.items.map((x, i) => ({
    action: 'open:' + i,
    name: x.name,
    chip: x.m,
    url: apis.maskRequestUrl(x.url, i),
  })),
  ...session.pagesForRole().map((d) => ({
    action: 'go:' + d.key,
    name: d.name,
    chip: '',
    url: '',
  })),
])

/** 关键词命中的任务别名（按当前角色权限过滤；空关键词不参与合并，保持默认视图不变） */
function available(alias: Alias) {
  if (alias.id === 'har-import' && online) return false
  if (alias.id === 'curl-import' && online) return !ui.paletteAboveModal && platform.can('contract.write')
  return session.canOpen(alias.target)
}
const aliasHits = computed<Alias[]>(() => {
  const kw = q.value.trim().toLowerCase()
  if (!kw) return []
  return aliases.filter(
    (a) => available(a) && a.keys.some((k) => kw.includes(k) || k.includes(kw)),
  )
})

const results = computed<Entry[]>(() => {
  const kw = q.value.trim().toLowerCase()
  // 别名条目排前，带「任务」小标签
  const aliasEntries: Entry[] = aliasHits.value.map((a) => ({
    action: 'alias:' + a.id,
    name: a.title,
    chip: '',
    url: '',
    tag: '任务',
    alias: a,
  }))
  // 去重：别名已覆盖的目标页不再重复展示普通页面项
  const covered = new Set(aliasHits.value.map((a) => a.target))
  const pageEntries = entries.value
    .filter((r) => !(r.action.startsWith('go:') && covered.has(r.action.slice(3))))
    .filter((r) => (kw ? (r.name + r.url + r.chip).toLowerCase().includes(kw) : true))
  return [...aliasEntries, ...pageEntries]
})

/** 无结果推荐（P2·10）：高频任务 chips，点击直达 */
const recoIds = [online ? 'curl-import' : 'har-import', 'switch-env', 'proto-center'] as const
const recos = computed<Entry[]>(() =>
  recoIds
    .map((id) => aliases.find((a) => a.id === id))
    .filter((a): a is Alias => !!a && available(a))
    .map((a) => ({ action: 'reco:' + a.id, name: a.title, chip: '', url: '', alias: a })),
)

// 结果变化时回到首项
watch(results, () => {
  active.value = 0
})

watch(
  [active, results],
  () => {
    document.getElementById('result-' + active.value)?.scrollIntoView({ block: 'nearest' })
  },
  { flush: 'post' },
)

function exec(e: Entry) {
  // 别名任务自带执行体（环境选择器须在弹层卸载前开 pop，故先于 closeModal）
  if (e.alias) {
    e.alias.go()
    return
  }
  ui.closeModal()
  if (e.action.startsWith('open:')) {
    openDetail(Number(e.action.slice(5)))
    return
  }
  void router.push('/' + e.action.slice(3))
}

function onKeydown(e: KeyboardEvent) {
  if (e.isComposing || e.keyCode === 229) return
  const max = Math.max(results.value.length - 1, 0)
  if (e.key === 'ArrowDown') {
    e.preventDefault()
    active.value = Math.min(active.value + 1, max)
  } else if (e.key === 'ArrowUp') {
    e.preventDefault()
    active.value = Math.max(active.value - 1, 0)
  } else if (e.key === 'Enter') {
    const r = results.value[active.value]
    if (r) exec(r)
  }
}
</script>

<template>
  <input
    id="query"
    ref="fieldEl"
    data-initial-focus
    role="combobox"
    aria-label="搜索接口或功能"
    aria-controls="results"
    aria-expanded="true"
    aria-autocomplete="list"
    :aria-activedescendant="results.length ? 'result-' + active : undefined"
    v-model="q"
    class="field"
    autocomplete="off"
    placeholder="输入接口名称、路径或功能…"
    @keydown="onKeydown"
  />
  <div
    id="results"
    role="listbox"
    aria-label="搜索结果"
    style="max-height: 50vh; overflow: auto; margin-top: 9px"
  >
    <button
      v-for="(r, i) in results"
      :key="r.action"
      class="choice"
      role="option"
      :id="'result-' + i"
      :aria-selected="active === i"
      tabindex="-1"
      :class="{ sel: i === active }"
      @click="exec(r)"
      @mousemove="active = i"
    >
      <span v-if="r.chip" class="method" :class="r.chip">{{
        r.chip === 'DELETE' ? 'DEL' : r.chip
      }}</span>
      <span v-if="r.tag" class="taskTag">{{ r.tag }}</span>
      {{ r.name }}<small v-if="r.url" class="cut mute">{{ r.url }}</small>
    </button>
  </div>
  <div v-if="!results.length" role="status">
    <div class="notice mute">没有匹配结果</div>
    <div v-if="!results.length && recos.length" class="recRow">
      <span class="mute recLabel">试试：</span>
      <button v-for="r in recos" :key="r.action" class="recChip" @click="exec(r)">
        {{ r.name }}
      </button>
    </div>
  </div>
</template>

<style scoped>
/* 键盘选择高亮（原型无 ↑↓，补的小缺口） */
.choice.sel {
  background: var(--light);
  box-shadow: inset 3px 0 var(--accent);
  color: var(--ink);
}
/* P2·10：任务别名小标签 */
.taskTag {
  font-size: 11px;
  line-height: 16px;
  color: var(--accent);
  border: 1px solid var(--accent);
  border-radius: 5px;
  padding: 0 5px;
  margin-right: 2px;
  display: inline-block;
  vertical-align: 1px;
}
/* P2·10：无结果推荐 chips */
.recRow {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 7px;
  margin-top: 9px;
}
.recLabel {
  font-size: 13px;
}
.recChip {
  font-size: 13px;
  padding: 5px 11px;
  background: var(--bg);
  border: 1px solid var(--edge);
  border-radius: 7px;
  cursor: pointer;
}
.recChip:hover {
  border-color: var(--accent);
  color: var(--accent);
}
</style>
