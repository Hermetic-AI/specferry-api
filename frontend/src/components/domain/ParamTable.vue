<script setup lang="ts">
/**
 * 可编辑参数 / 请求头表格（原型 request() reqTab<2 的表格，L369-394）
 * props.rows 为当前页行（启用勾选在行尾 [4]），权限由父组件以 editable 传入。
 */
import { ref } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import type { ParamRow } from '@/mocks/apis'

const props = defineProps<{
  rows: ParamRow[]
  /** params=Query/Path/Cookie 下拉；headers=仅 Header */
  mode: 'params' | 'headers'
  /** 是否可编辑（对应 can('design')；只读时控件禁用、增删按钮隐藏） */
  editable: boolean
}>()

const emit = defineEmits<{
  /** 单元格变更：行号 / 列号（0 名 1 值 2 位置 3 说明）/ 新值 */
  cell: [i: number, j: number, v: string]
  /** 启用勾选：-1 表示表头全选 */
  toggle: [index: number, checked: boolean]
  add: []
  remove: [i: number]
}>()

const expanded = ref<number | null>(null)
function addRow() {
  expanded.value = props.rows.length
  emit('add')
}
const placeholders = ['参数名', '参数值', '', '说明']

/** 表头全选勾选态：行非空且全部启用 */
const allOn = (): boolean => props.rows.length > 0 && props.rows.every((r) => !r[4])
</script>

<template>
  <div class="tablebox paramList">
    <table class="params">
      <thead>
        <tr>
          <th>
            <input
              type="checkbox"
              aria-label="启用参数"
              :checked="allOn()"
              :disabled="!editable"
              @change="emit('toggle', -1, ($event.target as HTMLInputElement).checked)"
            />
          </th>
          <th>参数名</th>
          <th>参数值</th>
          <th>位置</th>
          <th>说明</th>
          <th>
            <button
              v-if="editable"
              type="button"
              class="icon"
              title="添加一行"
              aria-label="添加一行"
              @click="addRow"
            >
              <AppIcon name="plus" :size="16" />
            </button>
          </th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="(r, i) in rows" :key="i" :class="{ editing: expanded === i }">
          <td>
            <input
              type="checkbox"
              aria-label="启用参数"
              :checked="!r[4]"
              :disabled="!editable"
              @change="emit('toggle', i, ($event.target as HTMLInputElement).checked)"
            />
          </td>
          <td class="paramSummary">
            <button
              type="button"
              :aria-expanded="expanded === i"
              @click="expanded = expanded === i ? null : i"
            >
              <span>{{ r[0] || '未命名参数' }}</span><span class="mute"
                >{{ r[2] }} {{ expanded === i ? '收起' : '展开' }}</span
              >
            </button>
          </td>
          <td v-for="j in [0, 1, 2, 3]" :key="j">
            <select
              v-if="j === 2"
              aria-label="参数位置"
              :disabled="!editable"
              :value="String(r[j])"
              @change="emit('cell', i, j, ($event.target as HTMLSelectElement).value)"
            >
              <option
                v-for="o in mode === 'headers' ? ['Header'] : ['Query', 'Path', 'Cookie']"
                :key="o"
                :value="o"
              >
                {{ o }}
              </option>
            </select>
            <input
              v-else
              type="text"
              autocomplete="off"
              :aria-label="placeholders[j]"
              :placeholder="placeholders[j]"
              :class="[
                j !== 3 ? 'mono' : '',
                j === 1 && String(r[j]).includes('{{') ? 'accent' : '',
              ]"
              :value="String(r[j])"
              :disabled="!editable"
              @input="emit('cell', i, j, ($event.target as HTMLInputElement).value)"
            />
          </td>
          <td>
            <button
              v-if="editable"
              type="button"
              class="icon"
              title="删除参数"
              aria-label="删除参数"
              @click="emit('remove', i)"
            >
              <AppIcon name="trash-2" :size="14" />
            </button>
          </td>
        </tr>
      </tbody>
    </table>
  </div>
  <button
    v-if="editable && !rows.length"
    type="button"
    class="plain"
    @click="addRow"
  >
    <AppIcon name="plus" :size="16" />添加参数
  </button>
</template>

<style scoped>
.paramSummary {
  display: none;
}
@container (width < 540px) {
  .paramList table.params,
  .paramList thead,
  .paramList tbody {
    display: block;
    width: 100%;
    min-width: 0;
  }
  .paramList tr {
    display: grid;
    grid-template-columns: 36px minmax(0, 1fr) auto;
    align-items: center;
    border-bottom: 1px solid var(--line);
  }
  .paramList thead th {
    text-align: left;
  }
  .paramList tr > * {
    border: none;
    width: auto;
    height: auto;
    min-width: 0;
  }
  .paramList th:not(:first-child, :nth-child(2), :last-child),
  .paramList tr:not(.editing) td:nth-child(n + 3) {
    display: none;
  }
  .paramSummary {
    display: block;
    grid-column: 2/-1;
  }
  .paramSummary button {
    width: 100%;
    min-height: 40px;
    display: flex;
    justify-content: space-between;
    padding: 6px 10px;
  }
  .paramSummary span:first-child {
    white-space: normal;
    overflow-wrap: anywhere;
    text-align: left;
  }
  .paramSummary .mute {
    flex: none;
  }
  .paramList tr.editing .icon {
    opacity: 1;
    width: 40px;
    height: 36px;
  }
  .paramList tr.editing td:nth-child(n + 3) {
    grid-column: 2/-1;
    padding: 4px;
  }
  .paramList .editing input[type='text'],
  .paramList .editing select {
    border: 1px solid var(--line);
    height: 36px;
    width: 100%;
  }
}
</style>
