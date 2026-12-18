<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import { renderDescription } from '@/utils/docMarkdown'
import { useUi } from '@/stores/ui'
const value = defineModel<string>({ required: true })
const ui = useUi()
const preview = ref(false)
const box = ref<HTMLTextAreaElement>()
const picker = ref<HTMLInputElement>()
const busy = defineModel<boolean>('busy', { default: false })
// 用 Markdown 引用隐藏图片编码，删除标记时同步清除未使用的图片。
const refs = /\n\n\[(sf-img-[\w-]+)\]: (data:image\/(?:png|jpeg|webp);base64,[\w+/=]+)/g
const text = computed({
  get: () => value.value.replace(refs, ''),
  set(source: string) {
    const images = [...value.value.matchAll(refs)].filter((m) => source.includes('][' + m[1] + ']'))
    value.value = source + images.map((m) => m[0]).join('')
  },
})
async function insert(prefix: string, placeholder = '', suffix = '') {
  const el = box.value
  if (!el) return
  const a = el.selectionStart,
    b = el.selectionEnd
  const middle = text.value.slice(a, b) || placeholder
  text.value = text.value.slice(0, a) + prefix + middle + suffix + text.value.slice(b)
  await nextTick()
  el.focus()
  el.setSelectionRange(a + prefix.length, a + prefix.length + middle.length)
}
async function addImage(file?: File) {
  if (!file || busy.value) return
  busy.value = true
  try {
    if (!/^image\/(png|jpeg|webp)$/.test(file.type) || file.size > 10000000) throw Error()
    const image = await createImageBitmap(file)
    const canvas = document.createElement('canvas')
    const ratio = Math.min(1, 1440 / Math.max(image.width, image.height))
    canvas.width = Math.max(1, Math.round(image.width * ratio))
    canvas.height = Math.max(1, Math.round(image.height * ratio))
    canvas.getContext('2d')!.drawImage(image, 0, 0, canvas.width, canvas.height)
    image.close()
    const url = canvas.toDataURL('image/webp', 0.84)
    if (url.length + value.value.length > 500000) return ui.toast('图片过大，请裁剪后再插入')
    const id = 'sf-img-' + Date.now()
    const el = box.value
    if (!el) return
    const pos = el.selectionStart
    const mark = '![说明图][' + id + ']'
    const before = text.value
    const tail = value.value.slice(before.length)
    value.value =
      before.slice(0, pos) +
      mark +
      before.slice(el.selectionEnd) +
      tail +
      '\n\n[' +
      id +
      ']: ' +
      url
    await nextTick()
    el.focus()
    el.setSelectionRange(pos + mark.length, pos + mark.length)
  } catch {
    ui.toast('请选择 10 MB 以内的 PNG、JPEG 或 WebP 图片')
  } finally {
    busy.value = false
    if (picker.value) picker.value.value = ''
  }
}
function paste(event: ClipboardEvent) {
  const image = event.clipboardData?.files[0]
  if (image?.type.startsWith('image/')) {
    event.preventDefault()
    void addImage(image)
  }
}
</script>
<template>
  <div class="descriptionEditor">
    <div class="tools">
      <label for="api-description">接口说明</label>
      <template v-if="!preview">
        <button type="button" @click="insert('### ', '小标题')">标题</button>
        <button type="button" @click="insert('**', '重点', '**')"><b>加粗</b></button>
        <button type="button" @click="insert('- ', '列表项')">列表</button>
        <button type="button" :disabled="busy" @click="picker?.click()">
          {{ busy ? '处理中…' : '插入图片' }}
        </button>
      </template>
      <input
        ref="picker"
        hidden
        type="file"
        accept="image/jpeg,image/png,image/webp"
        @change="addImage(picker?.files?.[0])"
      />
      <button type="button" :disabled="busy" @click="preview = !preview">
        {{ preview ? '继续编辑' : '预览' }}
      </button>
    </div>
    <textarea
      v-show="!preview"
      id="api-description"
      ref="box"
      v-model="text"
      rows="5"
      placeholder="说明接口用途、调用条件或注意事项"
      @paste="paste"
    />
    <div v-if="preview" class="docProse" v-html="renderDescription(value || '暂无说明')" />
    <small v-else>支持 Markdown，可直接粘贴图片</small>
  </div>
</template>
<style scoped>
.tools {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}
.tools label {
  margin-right: auto;
  font-weight: 600;
}
.tools button {
  font-size: 12px;
  padding: 5px 8px;
  border-radius: 5px;
  color: var(--muted);
}
.tools button:hover,
.tools button:last-child {
  color: var(--accent);
  background: var(--light);
}
textarea {
  width: 100%;
  resize: vertical;
  line-height: 1.7;
  border: 1px solid var(--line);
  background: var(--bg);
  color: inherit;
  padding: 10px;
  border-radius: 6px;
  font: inherit;
}
textarea:focus {
  outline: 1px solid var(--accent);
}
small {
  color: var(--muted);
}
</style>
