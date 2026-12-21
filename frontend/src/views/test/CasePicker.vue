<script setup lang="ts">
/**
 * CasePicker —— 自动化测试页的接口目录（方案 P0·01）
 * 按分组折叠展示可运行接口，替代旧的平铺勾选列表。
 * 勾选状态以 selected prop 为准，变更通过 update:selected 交回父层写回 store。
 */
import { computed, ref, watch } from 'vue'
import type { ApiItem } from '@/mocks/apis'

/** 可运行方法白名单（与旧版 TestView 的 runnable 过滤保持一致） */
const RUN_METHODS = ['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'HEAD', 'OPTIONS', 'SSE'] as const
/** 只读方法（筛选 chip 用） */
const RO_METHODS = ['GET', 'HEAD', 'OPTIONS'] as const

/** apis prop：store 实例（pinia 已解包）；runnerSelected 不读，以 selected prop 为准 */
interface ApisProp {
  items: ApiItem[]
  searchGroups: string[]
  runnerSelected: Set<number>
}

const props = defineProps<{
  apis: ApisProp
  running: boolean
  selected: Set<number>
  /** 接口 → 已保存用例名（P1·21；接口详情「测试用例」） */
  caseNames?: Record<string, string[]>
  /** 步骤用例绑定：接口 id → 用例名 */
  bindings?: Record<string, string>
}>()

const emit = defineEmits<{
  (e: 'update:selected', next: Set<number>): void
  (e: 'open', idx: number): void
  (e: 'bind', apiId: string, name: string | null): void
}>()

/** 可运行接口（保留原 items 下标） */
const runnable = computed(() =>
  props.apis.items
    .map((x, i) => ({ x, i }))
    .filter(({ x }) => (RUN_METHODS as readonly string[]).includes(x.m)),
)

/** 搜索关键字与筛选 chip */
const kw = ref('')
const filter = ref<'all' | 'sel' | 'ro' | 'assert' | 'cases'>('all')
const FILTERS = [
  { k: 'all', label: '全部' },
  { k: 'sel', label: '已选' },
  { k: 'ro', label: '只读' },
  { k: 'assert', label: '含断言' },
  { k: 'cases', label: '有用例' },
] as const

/** 搜索 + 筛选后的可见行 */
const visible = computed(() => {
  const q = kw.value.trim().toLowerCase()
  return runnable.value.filter(({ x, i }) => {
    if (q && ![x.name, x.m, x.url].some((s) => s.toLowerCase().includes(q))) return false
    if (filter.value === 'sel' && !props.selected.has(i)) return false
    if (filter.value === 'ro' && !(RO_METHODS as readonly string[]).includes(x.m)) return false
    if (filter.value === 'assert' && !x.assertRules?.length) return false
    if (filter.value === 'cases' && !(props.caseNames?.[x.id ?? '']?.length)) return false
    return true
  })
})

/** 用例绑定弹层的展开行（接口 id；再次点击收起） */
const openCaseId = ref('')

function toggleCaseMenu(apiId: string) {
  openCaseId.value = openCaseId.value === apiId ? '' : apiId
}

/** 按 g 分组；组名取 searchGroups[g]，缺省「分组 n」 */
const groups = computed(() => {
  const map = new Map<number, typeof visible.value>()
  for (const row of visible.value) {
    const arr = map.get(row.x.g)
    if (arr) arr.push(row)
    else map.set(row.x.g, [row])
  }
  return [...map.entries()].map(([g, rows]) => ({
    g,
    name: props.apis.searchGroups[g] ?? '分组 ' + (g + 1),
    rows,
    sel: rows.filter((r) => props.selected.has(r.i)).length,
  }))
})

/** 全部分组 ID（与筛选 / 搜索无关，用于默认展开） */
const allGroupIds = computed(() => [...new Set(runnable.value.map((r) => r.x.g))])

/** 展开状态：默认展开全部分组（与旧版平铺列表一致），用户可收起；集合切换时重置 */
const expanded = ref(new Set<number>())
watch(
  () => props.apis.items,
  () => {
    expanded.value = new Set(allGroupIds.value)
  },
  { immediate: true },
)

/** 搜索时匹配组自动展开 */
watch(kw, (v) => {
  if (v.trim()) for (const grp of groups.value) expanded.value.add(grp.g)
})

function toggleExpand(g: number) {
  if (expanded.value.has(g)) expanded.value.delete(g)
  else expanded.value.add(g)
}

/** 勾选单个：复制 selected 后修改，交由父层写回 */
function toggle(i: number) {
  const next = new Set(props.selected)
  if (next.has(i)) next.delete(i)
  else next.add(i)
  emit('update:selected', next)
}

/** 全选 / 清空当前可见（搜索 + 筛选后）的接口 */
function selectAll() {
  const next = new Set(props.selected)
  for (const grp of groups.value) for (const r of grp.rows) next.add(r.i)
  emit('update:selected', next)
}
function clearAll() {
  const next = new Set(props.selected)
  for (const grp of groups.value) for (const r of grp.rows) next.delete(r.i)
  emit('update:selected', next)
}

/** 组级三态勾选：全选组 / 清空组 */
function toggleGroupSel(grp: (typeof groups.value)[number]) {
  const next = new Set(props.selected)
  const full = grp.sel === grp.rows.length
  for (const r of grp.rows) {
    if (full) next.delete(r.i)
    else next.add(r.i)
  }
  emit('update:selected', next)
}

/** 已选计数（相对全部可运行接口） */
const selCount = computed(
  () => runnable.value.reduce((n, r) => n + (props.selected.has(r.i) ? 1 : 0), 0),
)
</script>

<template>
  <div class="casePicker">
    <!-- 顶部：搜索 + 筛选 chips + 全选/清空 + 计数 -->
    <div class="pickerBar">
      <input v-model="kw" type="search" class="field pickerSearch" placeholder="搜索接口名称或路径" />
      <span class="chips">
        <button
          v-for="f in FILTERS"
          :key="f.k"
          type="button"
          class="btn small"
          :class="{ on: filter === f.k }"
          @click="filter = f.k"
        >
          {{ f.label }}
        </button>
      </span>
      <span class="row pickerOps">
        <button type="button" class="link" :disabled="running" @click="selectAll">全选</button>
        <button type="button" class="link" :disabled="running" @click="clearAll">清空</button>
        <span class="mute">已选 {{ selCount }} / {{ runnable.length }}</span>
      </span>
    </div>

    <!-- 空态 -->
    <div v-if="!runnable.length" class="notice">当前集合没有可运行的 HTTP / SSE 接口</div>
    <div v-else-if="!groups.length" class="notice">没有匹配的接口</div>

    <!-- 分组树 -->
    <div v-for="grp in groups" :key="grp.g" class="groupBlock">
      <div class="groupHead" @click="toggleExpand(grp.g)">
        <span class="arrow">{{ expanded.has(grp.g) ? '▾' : '▸' }}</span>
        <strong class="grow">{{ grp.name }}</strong>
        <span class="mute">{{ grp.sel }}/{{ grp.rows.length }}</span>
        <input
          type="checkbox"
          :checked="grp.sel === grp.rows.length"
          :indeterminate="grp.sel > 0 && grp.sel < grp.rows.length"
          :disabled="running"
          @click.stop
          @change="toggleGroupSel(grp)"
        />
      </div>
      <template v-if="expanded.has(grp.g)">
        <div v-for="{ x, i } in grp.rows" :key="i" class="caseRow">
          <div class="runItem">
            <input type="checkbox" :checked="selected.has(i)" :disabled="running" @change="toggle(i)" />
            <span class="method" :class="x.m">{{ x.m }}</span>
            <button type="button" class="link" @click="emit('open', i)">{{ x.name }}</button>
            <span class="grow"></span>
            <span v-if="x.examples?.length" class="tag">示例 {{ x.examples.length }}</span>
            <span v-if="x.assertRules?.length" class="tag">规则 {{ x.assertRules.length }}</span>
            <span v-if="(x.pre || x.post || x.assert)?.trim()" class="tag">脚本</span>
            <button
              v-if="props.caseNames?.[x.id ?? '']?.length"
              type="button"
              class="link caseBtn"
              :class="{ bound: props.bindings?.[x.id ?? ''] }"
              :title="props.bindings?.[x.id ?? ''] ? '已绑定用例，点击管理' : '该接口有用例，可指定后运行'"
              @click="toggleCaseMenu(x.id ?? '')"
            >
              用例 {{ props.caseNames[x.id ?? '']!.length }}<template v-if="props.bindings?.[x.id ?? '']"> · {{ props.bindings[x.id ?? ''] }}</template>
            </button>
          </div>
          <!-- 用例绑定弹层：选一个用例作为该步骤的运行配置；再点一次取消绑定 -->
          <div v-if="openCaseId && openCaseId === x.id" class="caseMenu">
            <button
              v-for="name in props.caseNames?.[x.id ?? ''] ?? []"
              :key="name"
              type="button"
              class="mi"
              :class="{ on: props.bindings?.[x.id ?? ''] === name }"
              @click="emit('bind', x.id ?? '', props.bindings?.[x.id ?? ''] === name ? null : name); openCaseId = ''"
            >
              {{ name }}
              <small>{{ props.bindings?.[x.id ?? ''] === name ? '点击取消绑定' : '绑定到此步骤' }}</small>
            </button>
          </div>
        </div>
      </template>
    </div>
  </div>
</template>

<style scoped>
/* 顶部工具条 */
.pickerBar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding-bottom: 8px;
}
.pickerSearch {
  flex: 1 1 180px;
  min-width: 160px;
}
.chips {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
}
.chips .btn.on {
  border-color: var(--accent, #2563eb);
  color: var(--accent, #2563eb);
}
.pickerOps {
  margin-left: auto;
  gap: 10px;
}

/* 组头行 */
.groupHead {
  display: flex;
  align-items: center;
  gap: 8px;
  height: 32px;
  padding: 0 4px;
  font-weight: 600;
  cursor: pointer;
  user-select: none;
  border-bottom: 1px solid var(--edge);
}
.groupHead:hover {
  background: var(--hover);
}
.arrow {
  width: 14px;
  text-align: center;
  font-weight: 400;
}

/* 叶子行（保留旧版 runItem 结构，e2e 依赖 .runItem 统计） */
.runItem {
  display: flex;
  align-items: center;
  gap: 8px;
  height: 32px;
  padding-left: 30px;
  border-bottom: 1px solid var(--edge);
}
.runItem:hover {
  background: var(--hover);
}
.runItem > button.link {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 用例行与绑定弹层（P1·21） */
.caseRow { position: relative; }
.caseBtn.bound { color: var(--accent); font-weight: 600; }
.caseMenu {
  position: absolute; right: 8px; top: 100%; min-width: 200px; z-index: 20;
  background: var(--bg); border: 1px solid var(--edge); border-radius: 8px;
  box-shadow: 0 8px 24px rgba(0, 0, 0, 0.18); padding: 4px;
}
.caseMenu .mi {
  display: flex; align-items: center; gap: 6px; width: 100%; min-height: 28px;
  padding: 0 8px; border-radius: 6px; font-size: 12px; text-align: left;
}
.caseMenu .mi:hover { background: var(--hover); }
.caseMenu .mi.on { background: var(--light); color: var(--accent); font-weight: 600; }
.caseMenu .mi small { margin-left: auto; color: var(--faint); font-size: 10px; }
</style>
