<script setup lang="ts">
import { nextTick, ref } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import type { EnvVar } from '@/mocks/project'

const props = defineProps<{
  rows: EnvVar[]
  canEdit: boolean
  global?: boolean
}>()
const emit = defineEmits<{
  add: []
  remove: [index: number]
  toggleSecret: [variable: EnvVar]
}>()
const table = ref<HTMLTableElement>()

async function addRow() {
  const count = props.rows.length
  emit('add')
  await nextTick()
  if (props.rows.length > count) {
    table.value?.querySelector<HTMLInputElement>('tbody tr:last-child .keyInput')?.focus()
  }
}
</script>

<template>
  <section class="variableSection">
    <header>
      <h3>
        <AppIcon :name="global ? 'globe' : 'layers'" :size="17" />
        {{ global ? '全局变量' : '环境变量' }}
        <span class="count">{{ rows.length }}</span>
      </h3>
      <slot />
    </header>
    <p v-if="global" class="sub">所有环境共享。重名时按运行变量、环境、集合、全局的顺序取值。</p>
    <table ref="table" class="variableGrid" :aria-label="global ? '全局变量' : '环境变量'">
      <thead>
        <tr>
          <th class="enabled">启用</th>
          <th class="variableName">变量名</th>
          <th>值</th>
          <th class="mask" title="只控制显示和导出，本地仍为明文">掩码</th>
          <th class="note">说明</th>
          <th class="remove" aria-label="操作"></th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="(v, i) in rows" :key="i" :class="{ inactive: v.enabled === false }">
          <td class="enabled">
            <input
              type="checkbox"
              :aria-label="'启用 ' + (v.key || '第 ' + (i + 1) + ' 行')"
              :checked="v.enabled !== false"
              :disabled="!canEdit"
              @change="v.enabled = ($event.target as HTMLInputElement).checked"
            />
          </td>
          <td class="variableName">
            <input
              v-model="v.key"
              class="field mono keyInput"
              placeholder="变量名"
              aria-label="变量名"
              autocomplete="off"
              spellcheck="false"
              :disabled="!canEdit"
            />
          </td>
          <td class="value">
            <input
              v-model="v.value"
              class="field mono"
              :type="v.secret ? 'password' : 'text'"
              placeholder="值"
              :aria-label="(v.key || '变量') + '的值'"
              autocomplete="off"
              spellcheck="false"
              :disabled="!canEdit"
            />
          </td>
          <td class="mask">
            <button
              class="icon"
              :aria-label="(v.key || '变量') + '的密钥掩码'"
              :aria-pressed="!!v.secret"
              :title="v.secret ? '取消密钥掩码' : '标记为密钥并掩码显示'"
              :disabled="!canEdit"
              @click="emit('toggleSecret', v)"
            >
              <AppIcon :name="v.secret ? 'lock-keyhole' : 'key'" :size="15" />
            </button>
          </td>
          <td class="note">
            <input
              v-model="v.note"
              class="field"
              placeholder="添加说明"
              :aria-label="(v.key || '变量') + '的说明'"
              :disabled="!canEdit"
            />
          </td>
          <td class="remove">
            <button
              class="icon"
              title="删除变量"
              :aria-label="'删除变量 ' + (v.key || '第 ' + (i + 1) + ' 行')"
              :disabled="!canEdit"
              @click="emit('remove', i)"
            >
              <AppIcon name="trash-2" :size="15" />
            </button>
          </td>
        </tr>
        <tr v-if="!rows.length">
          <td colspan="6" class="empty">{{ global ? '暂无全局变量' : '当前环境还没有变量' }}</td>
        </tr>
      </tbody>
    </table>
    <footer v-if="canEdit">
      <button class="plain" @click="addRow">
        <AppIcon name="plus" :size="15" />{{ global ? '新增全局变量' : '新增变量' }}
      </button>
    </footer>
  </section>
</template>

<style scoped>
.variableSection {
  container-type: inline-size;
  background: var(--bg);
  border: 1px solid var(--line);
  border-radius: 12px;
  box-shadow: var(--control-shadow);
  margin-block: 16px;
}
header,
h3 {
  display: flex;
  align-items: center;
  gap: 9px;
}
header {
  justify-content: space-between;
  padding: 16px 18px;
  flex-wrap: wrap;
}
.variableSection h3 {
  margin: 0;
  font-size: 15px;
}
h3 .ic {
  color: var(--accent);
}
h3 .count {
  min-width: 21px;
  padding: 2px 6px;
  background: var(--hover);
  color: var(--muted);
  border-radius: 6px;
  text-align: center;
  font: 500 12px/16px var(--mono);
}
.variableSection .sub {
  margin: -8px 18px 14px;
  line-height: 1.6;
}
.variableGrid {
  table-layout: fixed;
  border-top: 1px solid var(--line);
}
th {
  padding: 0 12px;
}
.variableGrid td {
  height: 44px;
  padding: 4px 2px;
  background: transparent;
}
.variableGrid :is(.enabled, .mask, .remove) {
  width: 54px;
  text-align: center;
  padding-inline: 0;
}
.variableName {
  width: 23%;
}
.note {
  width: 27%;
}
.variableGrid .field {
  margin: 0;
  padding: 6px 9px;
  border-radius: 6px;
  text-overflow: ellipsis;
}
.variableGrid .field:focus {
  text-overflow: clip;
}
.keyInput {
  font-weight: 600;
}
.note input,
.inactive input:not(:focus) {
  color: var(--muted);
}
.inactive .keyInput:not(:focus) {
  text-decoration: line-through;
}
.mask button:is([aria-pressed='true'], :enabled:hover),
footer button:hover {
  color: var(--accent);
  background: var(--light);
}
.mask button[aria-pressed='true']:enabled:hover {
  box-shadow: inset 0 0 0 1px var(--control-hover);
}
.remove button:enabled:hover {
  color: var(--red);
  background: color-mix(in srgb, var(--red) 10%, transparent);
}
.variableGrid .empty {
  text-align: center;
  height: 68px;
  color: var(--muted);
}
footer {
  padding: 6px 10px;
  border-top: 1px solid var(--line);
}
footer button {
  color: var(--accent);
  height: 32px;
  padding-inline: 9px;
}

@container (max-width: 640px) {
  .variableGrid,
  tbody {
    display: block;
  }
  thead {
    display: none;
  }
  tbody tr {
    display: grid;
    grid-template-columns: 30px minmax(0, 1fr) 32px 32px;
    padding: 8px;
    align-items: center;
    border-bottom: 1px solid var(--line);
  }
  tbody tr:last-child {
    border: 0;
  }
  .variableGrid td,
  .variableGrid td:is(.enabled, .mask, .remove) {
    height: auto;
    width: auto;
    border: none;
    padding: 2px;
  }
  .value {
    grid-area: 2 / 2 / 3 / -1;
  }
  .note {
    grid-area: 3 / 2 / 4 / -1;
  }
  .variableGrid .empty {
    grid-column: 1 / -1;
    padding: 16px;
  }
  .variableGrid .field:not(:focus) {
    background-color: var(--soft);
  }
}
</style>
