<script setup lang="ts">
import { computed, ref } from 'vue'
const body = defineModel<string>({ required: true })
const key = ref('')
const schema = computed(() => {
  try {
    const s = JSON.parse(body.value)
    if (
      s?.type === 'object' &&
      (!s.required || Array.isArray(s.required)) &&
      (!s.properties || (typeof s.properties === 'object' && !Array.isArray(s.properties)))
    )
      return s
  } catch {
    return null
  }
  return null
})
function update(name: string, action: string, value: string | boolean) {
  const s = JSON.parse(body.value)
  s.properties ??= {}
  const p = s.properties
  if (action === 'add') {
    if (!name || Object.hasOwn(p, name)) return
    s.properties = { ...p, [name]: { type: 'string' } }
    key.value = ''
  } else if (action === 'required' || action === 'remove') {
    if (action === 'remove') delete p[name]
    const required = (s.required ?? []).filter((k: string) => k !== name)
    if (value === true) required.push(name)
    if (required.length) s.required = required
    else delete s.required
  } else if (Object.hasOwn(p, name)) p[name][action] = value
  body.value = JSON.stringify(s, null, 2)
}
</script>
<template>
  <div v-if="schema">
    <div v-for="(field, k) in schema.properties" :key="k" class="row">
      <b>{{ k }}</b>
      <template
        v-if="field && typeof field === 'object' && !field.$ref && typeof field.type === 'string'"
      >
        <select
          class="field"
          :value="field.type"
          @change="update(String(k), 'type', ($event.target as HTMLSelectElement).value)"
        >
          <option
            v-for="t in ['string', 'integer', 'number', 'boolean', 'object', 'array']"
            :key="t"
          >
            {{ t }}
          </option>
        </select>
        <input
          class="field"
          placeholder="字段说明"
          :value="field.description"
          @change="update(String(k), 'description', ($event.target as HTMLInputElement).value)"
        />
      </template>
      <label
        ><input
          type="checkbox"
          :checked="schema.required?.includes(k)"
          @change="update(String(k), 'required', ($event.target as HTMLInputElement).checked)"
        />必填</label
      >
      <button type="button" class="link" @click="update(String(k), 'remove', false)">移除</button>
    </div>
    <div class="row">
      <input
        v-model.trim="key"
        placeholder="新字段名"
        class="field"
        @keydown.enter.prevent="update(key, 'add', true)"
      /><button
        type="button"
        class="btn"
        :disabled="!key || Object.hasOwn(schema.properties ?? {}, key)"
        @click="update(key, 'add', true)"
      >
        添加字段
      </button>
    </div>
  </div>
</template>
<style scoped>
.row {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 8px;
  flex-wrap: wrap;
}
.field {
  width: auto;
  max-width: 200px;
}
b {
  min-width: 120px;
}
</style>
