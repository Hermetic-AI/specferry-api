<script lang="ts">
/**
 * 测试数据草稿类型（P1·20，对照 Apifox 的命名数据集）。
 * 单独导出供父层（自动化测试页）import 复用，仅类型无运行时代码。
 */
export interface TestDatasetDraft {
  id: string
  name: string
  /** 列 = 变量名 */
  variables: string[]
  /** 与 variables 对齐；敏感列输入框用密码型，导出留空 */
  secret?: boolean[]
  /** 默认数据（每行与 variables 对齐） */
  rows: string[][]
  /** 某个环境单独一份；其他环境用 rows */
  byEnv?: Record<string, string[][]>
}
</script>

<script setup lang="ts">
/**
 * TestDataEditor —— 自动化测试页的「测试数据」编辑器（P1·20）
 * 由父层 ui.openModal({ title, component, props }) 打开（modal 卡片约 760px 宽）。
 * 约束：所有操作只改组件内部草稿（深拷贝 props.draft 初始化），点「完成」才 emit save 交回父层。
 * - 工具行：名称 / 添加行 / 添加列 / 批量生成 / 批量编辑（后两者为折叠面板）
 * - 分环境配置：勾选后编辑 byEnv[当前环境] ?? rows；首次编辑才为该环境深拷贝一份；可「恢复为默认数据」
 * - 敏感列：输入框密码型，不写入报告和导出
 */
import { computed, ref, watch } from 'vue'

const props = defineProps<{
  draft: TestDatasetDraft
  envOptions: { id: string; name: string }[]
}>()

const emit = defineEmits<{
  (e: 'save', patch: TestDatasetDraft): void
  (e: 'close'): void
}>()

/** 纯 JSON 数据深拷贝（草稿仅含字符串/布尔/数组/对象） */
function clone<T>(v: T): T {
  return JSON.parse(JSON.stringify(v)) as T
}

/** 0 ~ n-1 随机整数 */
function randInt(n: number): number {
  return Math.floor(Math.random() * Math.max(1, n))
}

/** 宽松转数字（输入框可能给空串） */
function intVal(v: number | string, fallback = 0): number {
  const n = typeof v === 'number' ? v : parseInt(v, 10)
  return Number.isFinite(n) ? n : fallback
}

/* —— 内部草稿：深拷贝初始化，并把 secret / byEnv 归一化为可安全索引的结构 —— */
function initDraft(src: TestDatasetDraft): TestDatasetDraft & { secret: boolean[] } {
  const d = clone(src)
  d.name = d.name ?? ''
  d.variables = Array.isArray(d.variables) ? d.variables : []
  d.secret = d.variables.map((_, i) => !!d.secret?.[i])
  d.rows = Array.isArray(d.rows) ? d.rows : []
  d.byEnv = d.byEnv && typeof d.byEnv === 'object' ? d.byEnv : {}
  return d as TestDatasetDraft & { secret: boolean[] }
}
const cur = ref<TestDatasetDraft & { secret: boolean[] }>(initDraft(props.draft))

/* —— 分环境配置 —— */
const envOn = ref(Object.keys(cur.value.byEnv ?? {}).length > 0)
const curEnv = ref(props.envOptions[0]?.id ?? '')
watch(envOn, (on) => {
  if (on && !curEnv.value) curEnv.value = props.envOptions[0]?.id ?? ''
})

/** 当前环境是否已建立独立副本（决定提示与「恢复为默认数据」链接） */
const envCopied = computed(() => !!cur.value.byEnv?.[curEnv.value])
const curEnvName = computed(
  () => props.envOptions.find((e) => e.id === curEnv.value)?.name ?? curEnv.value,
)

/** 当前视图行：分环境且有副本 → 环境副本；否则默认 rows */
const rows = computed<string[][]>(() => {
  if (envOn.value) {
    const arr = cur.value.byEnv?.[curEnv.value]
    if (arr) return arr
  }
  return cur.value.rows
})

/**
 * 取「可写入」的行数组（结构 / 单元格编辑统一入口）。
 * 分环境且尚无副本时，首次编辑即深拷贝默认 rows 为该环境单独一份。
 */
function currentRows(): string[][] {
  if (!envOn.value) return cur.value.rows
  const id = curEnv.value
  if (!id) return cur.value.rows
  const map = cur.value.byEnv ?? (cur.value.byEnv = {})
  let arr = map[id]
  if (!arr) {
    arr = clone(cur.value.rows)
    map[id] = arr
  }
  return arr
}

/** 恢复为默认数据：删除该环境副本（之后回落显示默认 rows） */
function resetEnv(): void {
  if (cur.value.byEnv) delete cur.value.byEnv[curEnv.value]
}

/* —— 行 / 列 / 单元格 / 敏感列 —— */
function addRow(): void {
  currentRows().push(cur.value.variables.map(() => ''))
}
function removeRow(r: number): void {
  currentRows().splice(r, 1)
}
function setCell(r: number, c: number, ev: Event): void {
  const target = currentRows()
  const row = target[r]
  if (!row) return
  while (row.length < cur.value.variables.length) row.push('')
  row[c] = (ev.target as HTMLInputElement).value
}

/** 添加列：变量名全局共用，默认 rows 与所有环境副本同步补空，保持对齐 */
function addColumn(): void {
  const names = cur.value.variables
  let n = names.length + 1
  while (names.includes('变量' + n)) n++
  names.push('变量' + n)
  cur.value.secret.push(false)
  cur.value.rows.forEach((r) => r.push(''))
  for (const list of Object.values(cur.value.byEnv ?? {})) for (const r of list) r.push('')
}

/** 敏感列切换：全局属性，不随环境拆分 */
function toggleSecret(c: number): void {
  cur.value.secret[c] = !cur.value.secret[c]
}

/* —— 批量生成面板 —— */
type GenRule = 'fixed' | 'seq' | 'int' | 'phone' | 'email' | 'list'
const GEN_RULES: { k: GenRule; label: string }[] = [
  { k: 'fixed', label: '固定值' },
  { k: 'seq', label: '递增序号' },
  { k: 'int', label: '随机整数（范围）' },
  { k: 'phone', label: '随机手机号' },
  { k: 'email', label: '随机邮箱（前缀）' },
  { k: 'list', label: '从列表随机' },
]
const showGen = ref(false)
const genCol = ref(0)
const genRule = ref<GenRule>('fixed')
const genFixed = ref('')
const genStart = ref(1)
const genA = ref(1)
const genB = ref(100)
const genPrefix = ref('')
const genList = ref('')
const genCount = ref(0)

/** 按规则算第 i 行的值（i 为填充后全表的行下标） */
function genValue(i: number): string {
  switch (genRule.value) {
    case 'fixed':
      return genFixed.value
    case 'seq':
      return String(intVal(genStart.value, 1) + i)
    case 'int': {
      let a = intVal(genA.value)
      let b = intVal(genB.value)
      if (a > b) [a, b] = [b, a]
      return String(a + randInt(b - a + 1))
    }
    case 'phone':
      // 1 + [3-9] + 9 位随机数字
      return '1' + '3456789'.charAt(randInt(7)) + Array.from({ length: 9 }, () => randInt(10)).join('')
    case 'email': {
      const p = genPrefix.value.trim().replace(/[^\w.-]+/g, '') || 'user'
      return p + randInt(100000) + '@test.com'
    }
    case 'list': {
      const cands = genList.value.split(/[,，]/).map((s) => s.trim()).filter(Boolean)
      return cands.length ? (cands[randInt(cands.length)] ?? '') : ''
    }
  }
}

/** 生成：先按追加行数补行（0 = 只填充已有行），再填充所选列 */
function generate(): void {
  const vars = cur.value.variables
  if (!vars.length) return
  const c = Math.min(Math.max(genCol.value, 0), vars.length - 1)
  const target = currentRows()
  const extra = Math.max(0, intVal(genCount.value))
  for (let i = 0; i < extra; i++) target.push(vars.map(() => ''))
  target.forEach((row, i) => {
    while (row.length < vars.length) row.push('')
    row[c] = genValue(i)
  })
}

/* —— 批量编辑面板 —— */
const showBulk = ref(false)
const bulkText = ref('')
const bulkMode = ref<string>('append')

/** 应用：每行一条数据，逗号 / Tab 分列；首行与变量名一致时识别为表头跳过 */
function applyBulk(): void {
  const lines = bulkText.value
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter(Boolean)
  if (!lines.length) return
  let parsed = lines.map((l) => l.split(/\t|,|，/).map((s) => s.trim()))
  const vars = cur.value.variables
  const head = parsed[0]
  if (head && vars.length) {
    const isHeader =
      head.length === vars.length &&
      head.every((h, i) => h.toLowerCase() === (vars[i] ?? '').trim().toLowerCase())
    if (isHeader) parsed = parsed.slice(1)
  }
  // 变量尚未定义时，按首条数据的列数自动建列
  if (!vars.length && parsed.length) {
    const w = Math.max(...parsed.map((r) => r.length))
    cur.value.variables = Array.from({ length: w }, (_, i) => '变量' + (i + 1))
    cur.value.secret = Array.from({ length: w }, () => false)
  }
  const w = cur.value.variables.length
  // 补齐 / 截断到与变量对齐
  const norm = parsed.map((r) => {
    const row = r.slice(0, w)
    while (row.length < w) row.push('')
    return row
  })
  const target = currentRows()
  if (bulkMode.value === 'overwrite') target.splice(0, target.length, ...norm)
  else target.push(...norm)
}

/* —— 完成：交回整份草稿（名称空则「未命名数据」；行宽对齐；未启用分环境时丢弃 byEnv） —— */
function finish(): void {
  const out = clone(cur.value)
  out.name = out.name.trim() || '未命名数据'
  const w = out.variables.length
  out.secret = out.variables.map((_, i) => !!out.secret?.[i])
  const pad = (list: string[][]): string[][] =>
    list.map((r) => {
      const row = r.slice(0, w)
      while (row.length < w) row.push('')
      return row
    })
  out.rows = pad(out.rows)
  if (envOn.value) {
    const be: Record<string, string[][]> = {}
    for (const [k, list] of Object.entries(out.byEnv ?? {})) {
      const p = pad(list)
      if (p.length) be[k] = p
    }
    out.byEnv = Object.keys(be).length ? be : undefined
  } else {
    out.byEnv = undefined
  }
  emit('save', out)
}
</script>

<template>
  <div class="tde">
    <!-- 工具行：名称 + 行数 tag + 行列操作 + 折叠面板开关 -->
    <div class="spread">
      <input v-model="cur.name" class="field nameField" placeholder="数据集名称" aria-label="数据集名称" />
      <div class="row">
        <span class="tag">{{ rows.length }} 行<template v-if="envOn"> · {{ curEnvName }}</template></span>
        <button type="button" class="btn small" @click="addRow">添加行</button>
        <button type="button" class="btn small" @click="addColumn">添加列</button>
        <button type="button" class="btn small" :class="{ on: showGen }" @click="showGen = !showGen">批量生成</button>
        <button type="button" class="btn small" :class="{ on: showBulk }" @click="showBulk = !showBulk">批量编辑</button>
      </div>
    </div>

    <!-- 分环境配置：勾选后出现环境下拉；已建副本时提供恢复链接 -->
    <div v-if="envOptions.length" class="row envRow">
      <label class="chk"><input v-model="envOn" type="checkbox" /> 分环境配置</label>
      <template v-if="envOn">
        <select v-model="curEnv" class="field compactField" aria-label="数据集环境">
          <option v-for="e in envOptions" :key="e.id" :value="e.id">{{ e.name }}</option>
        </select>
        <button v-if="envCopied" type="button" class="link" @click="resetEnv">恢复为默认数据</button>
      </template>
    </div>
    <p v-if="envOn && !envCopied" class="hint mute">
      {{ curEnvName }} 当前与默认数据一致，改任意单元格后才会为这个环境单独建一份
    </p>

    <!-- 批量生成：按规则填充所选列，追加行数 0 = 只填充已有行 -->
    <div v-if="showGen" class="panel">
      <div class="row wrapRow">
        <label class="lab">列
          <select v-model.number="genCol" class="field compactField" aria-label="生成列">
            <option v-for="(v, c) in cur.variables" :key="c" :value="c">{{ v || '变量' + (c + 1) }}</option>
          </select>
        </label>
        <label class="lab">规则
          <select v-model="genRule" class="field compactField" aria-label="生成规则">
            <option v-for="r in GEN_RULES" :key="r.k" :value="r.k">{{ r.label }}</option>
          </select>
        </label>
        <label v-if="genRule === 'fixed'" class="lab">固定值
          <input v-model="genFixed" class="field compactField" placeholder="填入的值" aria-label="生成参数" />
        </label>
        <label v-if="genRule === 'seq'" class="lab">起始
          <input v-model.number="genStart" type="number" class="field compactField wNum" aria-label="生成参数" />
        </label>
        <template v-if="genRule === 'int'">
          <label class="lab">范围
            <input v-model.number="genA" type="number" class="field compactField wNum" aria-label="生成参数" />
            -
            <input v-model.number="genB" type="number" class="field compactField wNum" aria-label="生成参数" />
          </label>
        </template>
        <label v-if="genRule === 'email'" class="lab">前缀
          <input v-model="genPrefix" class="field compactField" placeholder="如 tester" aria-label="生成参数" />
        </label>
        <label v-if="genRule === 'list'" class="lab">候选
          <input v-model="genList" class="field compactField wList" placeholder="候选1,候选2,候选3" aria-label="生成参数" />
        </label>
        <label class="lab">追加行数
          <input v-model.number="genCount" type="number" min="0" class="field compactField wNum" aria-label="追加行数" />
        </label>
        <button type="button" class="btn small primary" @click="generate">生成</button>
      </div>
    </div>

    <!-- 批量编辑：粘贴表格文本，覆盖 / 追加 -->
    <div v-if="showBulk" class="panel">
      <textarea
        v-model="bulkText"
        class="field bulkText"
        rows="5"
        aria-label="批量编辑数据"
        placeholder="每行一条数据，逗号或 Tab 分列；首行与变量名一致时自动识别为表头跳过&#10;如：name,phone&#10;张三,13800000001"
      ></textarea>
      <div class="row">
        <label class="chk"><input v-model="bulkMode" type="radio" value="overwrite" /> 覆盖</label>
        <label class="chk"><input v-model="bulkMode" type="radio" value="append" /> 追加</label>
        <span class="grow"></span>
        <button type="button" class="btn small primary" @click="applyBulk">应用</button>
      </div>
    </div>

    <!-- 数据表：首列行号；表头可改名 + 敏感切换；单元格内联编辑；行尾删除 -->
    <div class="tablebox grid">
      <table class="dataGrid">
        <thead>
          <tr>
            <th class="idx">#</th>
            <th v-for="(v, c) in cur.variables" :key="c">
              <div class="headWrap">
                <input
                  v-model="cur.variables[c]"
                  class="headInput"
                  :placeholder="'变量' + (c + 1)"
                  title="变量名（各环境共用）"
                />
                <button
                  type="button"
                  class="secBtn"
                  :class="{ on: cur.secret[c] }"
                  title="敏感列：不写入报告和导出"
                  @click="toggleSecret(c)"
                >敏感</button>
              </div>
            </th>
            <th class="opTh"></th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(row, r) in rows" :key="r">
            <td class="idx mute">{{ r + 1 }}</td>
            <td v-for="(v, c) in cur.variables" :key="c" class="cellTd">
              <input
                class="cellInput"
                :type="cur.secret[c] ? 'password' : 'text'"
                autocomplete="off"
                spellcheck="false"
                :value="row[c] ?? ''"
                @input="setCell(r, c, $event)"
              />
            </td>
            <td class="opTd"><button type="button" class="btn small delBtn" title="删除此行" @click="removeRow(r)">删除</button></td>
          </tr>
          <tr v-if="!rows.length">
            <td class="emptyTd mute" :colspan="cur.variables.length + 2">还没有数据，点「添加行」或用批量生成</td>
          </tr>
        </tbody>
      </table>
    </div>

    <!-- 底部：变量优先级说明 + 取消 / 完成 -->
    <div class="spread foot">
      <span class="note mute">变量优先级：临时变量 > 测试数据 > 环境变量 > 全局变量 · 敏感列不写入报告和导出</span>
      <div class="row">
        <button type="button" class="btn" @click="emit('close')">取消</button>
        <button type="button" class="btn primary" @click="finish">完成</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.tde {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.nameField {
  flex: 1;
  width: auto;
  min-width: 140px;
}
.btn.small.on {
  border-color: var(--accent);
  color: var(--accent);
}
.chk {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  white-space: nowrap;
}
.hint {
  font-size: 12.5px;
  margin: 0;
}
.panel {
  border: 1px solid var(--line);
  border-radius: 8px;
  padding: 10px 12px;
  background: var(--soft);
}
.wrapRow {
  flex-wrap: wrap;
}
.lab {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--muted);
  white-space: nowrap;
}
.wNum {
  width: 72px;
}
.wList {
  width: 200px;
}
.bulkText {
  font: 12.5px/1.6 var(--mono);
  min-height: 96px;
  resize: vertical;
}
/* 数据表：紧凑行高，单元格 input 无边框、聚焦高亮 */
.grid {
  max-height: 44vh;
}
.dataGrid th {
  height: 32px;
  padding: 3px 6px;
}
.dataGrid td {
  height: 34px;
  padding: 2px 6px;
}
.dataGrid .idx {
  width: 44px;
  text-align: right;
  font-size: 12px;
}
.headWrap {
  display: flex;
  align-items: center;
  gap: 6px;
}
.headInput {
  flex: 1;
  width: auto;
  min-width: 0;
  padding: 3px 6px;
  font-size: 12px;
  font-weight: 600;
  color: var(--ink);
  background: transparent;
  border: 1px solid transparent;
  border-radius: 5px;
}
.headInput:hover {
  border-color: var(--control-line);
}
.headInput:focus {
  outline: none;
  border-color: var(--accent);
  background: var(--bg);
  box-shadow: var(--control-ring);
}
.secBtn {
  flex-shrink: 0;
  font-size: 11px;
  line-height: 1;
  padding: 3px 6px;
  border: 1px solid var(--edge);
  border-radius: 5px;
  color: var(--muted);
  background: var(--bg);
  cursor: pointer;
}
.secBtn.on {
  border-color: var(--amber);
  color: var(--amber);
  background: color-mix(in srgb, var(--amber) 12%, transparent);
}
.cellInput {
  display: block;
  width: 100%;
  min-width: 90px;
  padding: 4px 6px;
  font-size: 12.5px;
  color: var(--ink);
  background: transparent;
  border: 0;
  border-radius: 5px;
}
.cellInput:hover {
  background: var(--soft);
}
.cellInput:focus {
  outline: none;
  background: var(--soft);
  box-shadow: inset 0 0 0 1px var(--accent);
}
.opTh,
.opTd {
  width: 56px;
  text-align: right;
}
.delBtn {
  color: var(--red);
}
.emptyTd {
  text-align: center;
  padding: 26px 0;
  font-size: 12.5px;
}
.foot {
  flex-wrap: wrap;
  gap: 10px;
  border-top: 1px solid var(--line);
  padding-top: 12px;
}
.note {
  font-size: 12px;
}
</style>
