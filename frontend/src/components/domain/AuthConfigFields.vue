<script setup lang="ts">
/**
 * 集合 / 目录 / 请求共用的认证字段表单。
 * 父组件负责把 auth / token / authConfig 持久化到对应配置层。
 */
import type { AuthConfig } from '@/mocks/apis'

const props = withDefaults(
  defineProps<{
    auth: string
    token: string
    config: AuthConfig
    disabled?: boolean
  }>(),
  { disabled: false },
)

const emit = defineEmits<{
  'update:auth': [value: string]
  'update:token': [value: string]
  'update:config': [patch: Partial<AuthConfig>]
}>()

function setCfg(patch: Partial<AuthConfig>): void {
  emit('update:config', patch)
}
</script>

<template>
  <div class="authFields">
    <div v-if="props.auth === '无需认证'" class="hint">不注入任何认证信息。</div>
    <div v-else-if="props.auth === '继承集合'" class="hint">
      使用最近目录配置的认证；未配置时继承集合认证。显式「无需认证」会阻断继承。
    </div>

    <template v-else-if="props.auth === 'Bearer Token'">
      <input
        class="field mono"
        aria-label="Bearer Token"
        placeholder="Token 或 {{accessToken}}"
        :value="props.token"
        :disabled="props.disabled"
        @input="emit('update:token', ($event.target as HTMLInputElement).value)"
      />
    </template>

    <div v-else-if="props.auth === 'Basic Auth'" class="row">
      <input
        class="field mono"
        aria-label="用户名"
        placeholder="用户名或 {{user}}"
        :value="props.config.username ?? ''"
        :disabled="props.disabled"
        @input="setCfg({ username: ($event.target as HTMLInputElement).value })"
      />
      <input
        class="field mono"
        aria-label="密码"
        type="password"
        placeholder="密码或 {{secret:password}}"
        :value="props.config.password ?? ''"
        :disabled="props.disabled"
        @input="setCfg({ password: ($event.target as HTMLInputElement).value })"
      />
    </div>

    <template v-else-if="props.auth === 'API Key'">
      <div class="row">
        <input
          class="field mono"
          aria-label="API Key 名称"
          placeholder="名称，如 X-API-Key"
          :value="props.config.apiKeyName ?? ''"
          :disabled="props.disabled"
          @input="setCfg({ apiKeyName: ($event.target as HTMLInputElement).value })"
        />
        <input
          class="field mono"
          aria-label="API Key 值"
          placeholder="值或 {{apiKey}}"
          :value="props.config.apiKeyValue ?? ''"
          :disabled="props.disabled"
          @input="setCfg({ apiKeyValue: ($event.target as HTMLInputElement).value })"
        />
        <select
          class="field"
          style="width: 120px"
          aria-label="API Key 位置"
          :disabled="props.disabled"
          :value="props.config.apiKeyIn ?? 'header'"
          @change="
            setCfg({
              apiKeyIn: ($event.target as HTMLSelectElement).value as 'header' | 'query' | 'cookie',
            })
          "
        >
          <option value="header">Header</option>
          <option value="query">Query</option>
          <option value="cookie">Cookie</option>
        </select>
      </div>
      <div class="hint">位置支持 Header / Query / Cookie；Cookie 会自动合并进 Cookie 请求头。</div>
    </template>

    <template v-else-if="props.auth === 'JWT Bearer'">
      <input
        class="field mono"
        aria-label="JWT Token"
        placeholder="已签发的 JWT（留空则用下方 HS256 自动签名）"
        :value="props.config.jwtToken ?? ''"
        :disabled="props.disabled"
        @input="setCfg({ jwtToken: ($event.target as HTMLInputElement).value })"
      />
      <div class="subLabel">或 HS256 自动签名</div>
      <div class="row" style="align-items: flex-start">
        <textarea
          class="field mono"
          rows="3"
          aria-label="JWT Payload"
          placeholder='Payload JSON，例如 {"sub":"user-1","exp":1893456000}'
          :value="props.config.jwtPayload ?? ''"
          :disabled="props.disabled"
          @input="setCfg({ jwtPayload: ($event.target as HTMLTextAreaElement).value })"
        ></textarea>
        <input
          class="field mono"
          aria-label="JWT Secret"
          type="password"
          placeholder="HS256 Secret 或 {{secret:jwtSecret}}"
          :value="props.config.jwtSecret ?? ''"
          :disabled="props.disabled"
          @input="setCfg({ jwtSecret: ($event.target as HTMLInputElement).value })"
        />
      </div>
      <div class="hint">填写 JWT 时直接发送；未填写且配置 Payload + Secret 时按 HS256 本地签名。</div>
    </template>

    <template v-else-if="props.auth === 'OAuth 2.0'">
      <div class="row">
        <input
          class="field mono"
          aria-label="OAuth 2.0 Access Token"
          placeholder="Access Token 或 {{accessToken}}"
          :value="props.config.oauth2Token ?? ''"
          :disabled="props.disabled"
          @input="setCfg({ oauth2Token: ($event.target as HTMLInputElement).value })"
        />
        <input
          class="field mono"
          style="width: 130px"
          aria-label="Token 类型"
          placeholder="Bearer"
          :value="props.config.oauth2TokenType ?? 'Bearer'"
          :disabled="props.disabled"
          @input="setCfg({ oauth2TokenType: ($event.target as HTMLInputElement).value })"
        />
      </div>
      <div class="hint">填写已获取的 Access Token，自动按 `Authorization: &lt;Token 类型&gt; &lt;Token&gt;` 注入。</div>
    </template>

    <template v-else-if="props.auth === 'Digest Auth'">
      <div class="row">
        <input
          class="field mono"
          aria-label="Digest 用户名"
          placeholder="用户名或 {{user}}"
          :value="props.config.username ?? ''"
          :disabled="props.disabled"
          @input="setCfg({ username: ($event.target as HTMLInputElement).value })"
        />
        <input
          class="field mono"
          aria-label="Digest 密码"
          type="password"
          placeholder="密码或 {{secret:password}}"
          :value="props.config.password ?? ''"
          :disabled="props.disabled"
          @input="setCfg({ password: ($event.target as HTMLInputElement).value })"
        />
      </div>
      <div class="hint">首次请求收到 401 + WWW-Authenticate: Digest 质询后，自动计算摘要并重试一次。</div>
    </template>
  </div>
</template>

<style scoped>
.authFields {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.authFields .row {
  gap: 8px;
  align-items: center;
}
.hint {
  font-size: 12px;
  color: var(--muted);
  line-height: 1.6;
}
</style>
