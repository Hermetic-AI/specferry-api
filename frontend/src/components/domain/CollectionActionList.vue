<script setup lang="ts">
/**
 * 前置 / 后置操作块列表（Apifox 式可编排操作）。
 * 支持脚本 / 等待 / 设置变量（前置）与断言 / 提取变量 / 脚本 / 等待（后置），
 * 可启用停用、上下移动排序、删除。
 */
import { computed } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import CodeEditor from '@/components/domain/LazyCodeEditor.vue'
import type { ActionBlock, ActionType } from '@/mocks/apis'

const props = withDefaults(
  defineProps<{
    actions: ActionBlock[]
    phase: 'pre' | 'post'
    disabled?: boolean
  }>(),
  { disabled: false },
)

const emit = defineEmits<{
  add: [type: ActionType]
  update: [index: number, patch: Partial<ActionBlock>]
  remove: [index: number]
  move: [index: number, delta: number]
}>()

const addOptions = computed<{ type: ActionType; label: string }[]>(() =>
  props.phase === 'pre'
    ? [
        { type: 'script', label: '脚本' },
        { type: 'wait', label: '等待时间' },
        { type: 'setVar', label: '设置变量' },
      ]
    : [
        { type: 'assert', label: '断言' },
        { type: 'extract', label: '提取变量' },
        { type: 'script', label: '脚本' },
        { type: 'wait', label: '等待时间' },
      ],
)

const ruleTypes = [
  { value: 'status', label: '状态码' },
  { value: 'statusText', label: '状态文本' },
  { value: 'time', label: '耗时(ms)' },
  { value: 'header', label: '响应头' },
  { value: 'jsonPath', label: 'JSONPath' },
  { value: 'bodyContains', label: '正文包含' },
  { value: 'bodyRegex', label: '正文正则' },
] as const

const ruleOps = [
  { value: 'eq', label: '等于' },
  { value: 'neq', label: '不等于' },
  { value: 'lt', label: '小于' },
  { value: 'gt', label: '大于' },
  { value: 'contains', label: '包含' },
  { value: 'notContains', label: '不包含' },
  { value: 'matches', label: '匹配正则' },
  { value: 'exists', label: '存在' },
  { value: 'notExists', label: '不存在' },
] as const

function typeLabel(type: ActionType): string {
  return (
    {
      script: '脚本',
      wait: '等待时间',
      setVar: '设置变量',
      assert: '断言',
      extract: '提取变量',
    } as const
  )[type]
}

function onAdd(e: Event): void {
  const sel = e.target as HTMLSelectElement
  if (!sel.value) return
  emit('add', sel.value as ActionType)
  sel.value = ''
}

function patch(i: number, p: Partial<ActionBlock>): void {
  emit('update', i, p)
}

function patchRule(i: number, p: Partial<NonNullable<ActionBlock['rule']>>): void {
  const cur = props.actions[i]?.rule
  if (!cur) return
  emit('update', i, { rule: { ...cur, ...p } })
}
</script>

<template>
  <div class="actionList">
    <div v-for="(a, i) in props.actions" :key="a.id" class="actionCard" :class="{ off: a.enabled === false }">
      <div class="actionHead">
        <input
          type="checkbox"
          :checked="a.enabled !== false"
          :disabled="props.disabled"
          :aria-label="`启用操作 ${typeLabel(a.type)}`"
          @change="patch(i, { enabled: ($event.target as HTMLInputElement).checked })"
        />
        <span class="typeTag">{{ typeLabel(a.type) }}</span>
        <input
          class="field nameInput"
          :value="a.name ?? ''"
          :disabled="props.disabled"
          placeholder="操作名称（可选）"
          @input="patch(i, { name: ($event.target as HTMLInputElement).value })"
        />
        <span class="grow"></span>
        <button
          type="button"
          class="mini"
          :disabled="props.disabled || i === 0"
          title="上移"
          aria-label="上移"
          @click="emit('move', i, -1)"
        >
          ↑
        </button>
        <button
          type="button"
          class="mini"
          :disabled="props.disabled || i === props.actions.length - 1"
          title="下移"
          aria-label="下移"
          @click="emit('move', i, 1)"
        >
          ↓
        </button>
        <button
          v-if="!props.disabled"
          type="button"
          class="icon"
          title="删除操作"
          aria-label="删除操作"
          @click="emit('remove', i)"
        >
          <AppIcon name="trash-2" :size="13" />
        </button>
      </div>

      <!-- 脚本 -->
      <CodeEditor
        v-if="a.type === 'script'"
        :model-value="a.script ?? ''"
        language="javascript"
        :readonly="props.disabled"
        :min-height="96"
        :aria-label="`${typeLabel(a.type)}内容`"
        @update:model-value="(v) => patch(i, { script: v })"
      />

      <!-- 等待 -->
      <div v-else-if="a.type === 'wait'" class="row">
        <label class="inlineLabel">
          等待时长
          <input
            class="field"
            type="number"
            min="0"
            max="60000"
            step="100"
            style="width: 130px"
            :disabled="props.disabled"
            :value="a.ms ?? 500"
            @input="patch(i, { ms: Number(($event.target as HTMLInputElement).value) })"
          />
        </label>
        <span class="mute">毫秒（0 - 60000）</span>
      </div>

      <!-- 设置变量 -->
      <div v-else-if="a.type === 'setVar'" class="actionGrid">
        <label>
          变量名
          <input
            class="field mono"
            placeholder="如 traceId"
            :disabled="props.disabled"
            :value="a.key ?? ''"
            @input="patch(i, { key: ($event.target as HTMLInputElement).value })"
          />
        </label>
        <label>
          变量值
          <input
            class="field mono"
            placeholder="支持 {{变量}}"
            :disabled="props.disabled"
            :value="a.value ?? ''"
            @input="patch(i, { value: ($event.target as HTMLInputElement).value })"
          />
        </label>
        <label>
          写入目标
          <select
            class="field"
            :disabled="props.disabled"
            :value="a.target ?? 'run'"
            @change="
              patch(i, { target: ($event.target as HTMLSelectElement).value as 'run' | 'env' })
            "
          >
            <option value="run">运行变量</option>
            <option value="env">环境变量（当前环境）</option>
          </select>
        </label>
      </div>

      <!-- 断言 -->
      <div v-else-if="a.type === 'assert' && a.rule" class="actionGrid">
        <label>
          断言类型
          <select
            class="field"
            :disabled="props.disabled"
            :value="a.rule.type"
            @change="
              patchRule(i, {
                type: ($event.target as HTMLSelectElement).value as NonNullable<
                  ActionBlock['rule']
                >['type'],
              })
            "
          >
            <option v-for="t in ruleTypes" :key="t.value" :value="t.value">{{ t.label }}</option>
          </select>
        </label>
        <label>
          表达式 / 名称
          <input
            class="field mono"
            placeholder="如 $.data.orderId / X-Trace-Id"
            :disabled="props.disabled || a.rule.type === 'status' || a.rule.type === 'time'"
            :value="a.rule.expr"
            @input="patchRule(i, { expr: ($event.target as HTMLInputElement).value })"
          />
        </label>
        <label>
          运算符
          <select
            class="field"
            :disabled="props.disabled"
            :value="a.rule.op"
            @change="
              patchRule(i, {
                op: ($event.target as HTMLSelectElement).value as NonNullable<
                  ActionBlock['rule']
                >['op'],
              })
            "
          >
            <option v-for="o in ruleOps" :key="o.value" :value="o.value">{{ o.label }}</option>
          </select>
        </label>
        <label>
          期望值
          <input
            class="field mono"
            :disabled="props.disabled || a.rule.op === 'exists' || a.rule.op === 'notExists'"
            :value="a.rule.expected"
            @input="patchRule(i, { expected: ($event.target as HTMLInputElement).value })"
          />
        </label>
      </div>

      <!-- 提取变量 -->
      <template v-else-if="a.type === 'extract'">
        <div class="actionGrid">
          <label>
            变量名
            <input
              class="field mono"
              placeholder="如 orderId"
              :disabled="props.disabled"
              :value="a.key ?? ''"
              @input="patch(i, { key: ($event.target as HTMLInputElement).value })"
            />
          </label>
          <label>
            写入目标
            <select
              class="field"
              :disabled="props.disabled"
              :value="a.target ?? 'run'"
              @change="
                patch(i, { target: ($event.target as HTMLSelectElement).value as 'run' | 'env' })
              "
            >
              <option value="run">运行变量</option>
              <option value="env">环境变量（当前环境）</option>
            </select>
          </label>
          <label>
            提取来源
            <select
              class="field"
              :disabled="props.disabled"
              :value="a.extractSource ?? 'json'"
              @change="
                patch(i, {
                  extractSource: ($event.target as HTMLSelectElement).value as NonNullable<
                    ActionBlock['extractSource']
                  >,
                })
              "
            >
              <option value="json">Response JSON</option>
              <option value="header">Response Header</option>
              <option value="status">状态码</option>
              <option value="body">Response 正文</option>
            </select>
          </label>
          <label v-if="a.extractSource === 'json' || a.extractSource === 'body'">
            提取方式
            <select
              class="field"
              :disabled="props.disabled"
              :value="a.extractMode ?? 'jsonPath'"
              @change="
                patch(i, {
                  extractMode: ($event.target as HTMLSelectElement).value as NonNullable<
                    ActionBlock['extractMode']
                  >,
                })
              "
            >
              <option v-if="a.extractSource === 'json'" value="jsonPath">JSONPath</option>
              <option value="regex">正则表达式</option>
              <option value="whole">整个内容</option>
            </select>
          </label>
        </div>
        <label
          v-if="
            a.extractSource !== 'status' &&
            !(
              a.extractSource !== 'header' &&
              a.extractMode === 'whole'
            )
          "
          class="fullLabel"
        >
          {{
            a.extractSource === 'header'
              ? 'Header 名称'
              : a.extractMode === 'regex'
                ? '正则表达式'
                : 'JSONPath'
          }}
          <input
            class="field mono"
            :placeholder="
              a.extractSource === 'header'
                ? '如 X-Trace-Id'
                : a.extractMode === 'regex'
                  ? '如 orderId=(\\w+)'
                  : '如 $.data.orderId'
            "
            :disabled="props.disabled"
            :value="a.extractExpr ?? ''"
            @input="patch(i, { extractExpr: ($event.target as HTMLInputElement).value })"
          />
        </label>
        <label v-if="a.extractSource === 'json'" class="checkLine">
          <input
            type="checkbox"
            :checked="a.unpack === true"
            :disabled="props.disabled || !String(a.extractExpr ?? '').trim()"
            @change="patch(i, { unpack: ($event.target as HTMLInputElement).checked })"
          />
          数组解包（取结果数组第一项）
        </label>
      </template>
    </div>

    <div class="addRow">
      <select
        class="field addSelect"
        :disabled="props.disabled"
        aria-label="添加操作"
        @change="onAdd"
      >
        <option value="">＋ 添加{{ props.phase === 'pre' ? '前置' : '后置' }}操作…</option>
        <option v-for="o in addOptions" :key="o.type" :value="o.type">{{ o.label }}</option>
      </select>
      <span v-if="!props.actions.length" class="mute">
        暂无{{ props.phase === 'pre' ? '前置' : '后置' }}操作，按执行顺序从上到下运行
      </span>
    </div>
  </div>
</template>

<style scoped>
.actionList {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.actionCard {
  border: 1px solid var(--line);
  border-radius: var(--r);
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  background: var(--bg);
}
.actionCard.off {
  opacity: 0.55;
}
.actionHead {
  display: flex;
  align-items: center;
  gap: 8px;
}
.typeTag {
  font-size: 12px;
  font-weight: 600;
  color: var(--accent);
  white-space: nowrap;
}
.nameInput {
  max-width: 240px;
  height: 28px;
  padding: 2px 8px;
  font-size: 12.5px;
}
.mini {
  border: 1px solid var(--edge);
  background: var(--bg);
  color: var(--muted);
  border-radius: 5px;
  width: 24px;
  height: 24px;
  font-size: 12px;
  line-height: 1;
  padding: 0;
  cursor: pointer;
}
.mini:disabled {
  opacity: 0.35;
  cursor: default;
}
.actionGrid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: 10px;
}
.actionGrid label,
.fullLabel {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--muted);
}
.actionGrid .field,
.fullLabel .field {
  margin: 0;
}
.row {
  gap: 8px;
  align-items: center;
}
.inlineLabel {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  color: var(--muted);
  white-space: nowrap;
}
.checkLine {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--muted);
}
.addRow {
  display: flex;
  align-items: center;
  gap: 10px;
}
.addSelect {
  max-width: 260px;
  border-style: dashed;
  color: var(--accent);
}
</style>
