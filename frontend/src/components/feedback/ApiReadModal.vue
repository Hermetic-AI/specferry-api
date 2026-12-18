<script setup lang="ts">
/**
 * 接口/服务阅读详情（A01）：接口文档按钮、SSE 订阅详情等入口打开的只读弹层。
 * 只读展示当前条目的方法、地址、参数、请求头、认证与请求体配置；
 * 弹层关闭即回到原调试上下文（调试状态不被此弹层改动）。
 */
import { computed } from 'vue'
import MethodBadge from '@/components/domain/MethodBadge.vue'
import { useApis } from '@/stores/apis'
import { useProject } from '@/stores/project'
import { protocolName, protoOf } from '@/mocks/apis'
import { useUi } from '@/stores/ui'

const props = defineProps<{ idx: number }>()

const apis = useApis()
const project = useProject()
const ui = useUi()

const x = computed(() => apis.items[props.idx] ?? apis.items[0]!)
const proto = computed(() => protoOf(x.value.m))
const protoLabel = computed(() => protocolName(proto.value))
const summary = computed(
  () => x.value.description || project.summary(),
)
const enabledParams = computed(() => x.value.params.filter((r) => !r[4]))
const enabledHeaders = computed(() => x.value.headers.filter((r) => !r[4]))
const bodyType = computed(() => x.value.bodyType ?? 'json')
const hasBody = computed(() => ['POST', 'PUT', 'PATCH'].includes(x.value.m))
const examples = computed(() => x.value.examples ?? [])

function backToDebug(): void {
  ui.closeModal()
}
</script>

<template>
  <div class="readDoc">
    <p class="row meta">
      <MethodBadge :m="x.m" />
      <span class="badge">{{ protoLabel }}</span>
      <code class="mono url">{{ x.url }}</code>
    </p>
    <p class="sub">{{ summary }}</p>

    <h4>参数（{{ enabledParams.length }}）</h4>
    <div v-if="enabledParams.length" class="tablebox">
      <table>
        <thead>
          <tr><th>名称</th><th>值</th><th>位置</th><th>说明</th></tr>
        </thead>
        <tbody>
          <tr v-for="(r, i) in enabledParams" :key="i">
            <td class="mono">{{ r[0] }}</td>
            <td class="mono">{{ r[1] }}</td>
            <td>{{ r[2] }}</td>
            <td class="mute">{{ r[3] }}</td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-else class="mute">无参数。</p>

    <h4>请求头（{{ enabledHeaders.length }}）</h4>
    <div v-if="enabledHeaders.length" class="tablebox">
      <table>
        <thead>
          <tr><th>名称</th><th>值</th><th>说明</th></tr>
        </thead>
        <tbody>
          <tr v-for="(r, i) in enabledHeaders" :key="i">
            <td class="mono">{{ r[0] }}</td>
            <td class="mono">{{ r[1] }}</td>
            <td class="mute">{{ r[3] }}</td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-else class="mute">无自定义请求头。</p>

    <h4>认证与请求体</h4>
    <p class="sub">
      认证：{{ x.auth || '继承集合' }}
      <template v-if="hasBody"> · 请求体类型：{{ bodyType }}</template>
      <template v-else> · 无请求体</template>
    </p>

    <template v-if="examples.length">
      <h4>返回示例（{{ examples.length }}）</h4>
      <p v-for="ex in examples" :key="ex.id" class="sub">
        {{ ex.name }} · {{ ex.status }} {{ ex.statusText }}
      </p>
    </template>

    <div class="actions" style="justify-content: flex-end">
      <button type="button" class="btn primary" @click="backToDebug">返回调试</button>
    </div>
  </div>
</template>

<style scoped>
.readDoc h4 {
  margin: 14px 0 6px;
  font-size: 13px;
}
.readDoc .meta {
  gap: 8px;
  flex-wrap: wrap;
}
.readDoc .url {
  word-break: break-all;
}
</style>
