<script setup lang="ts">
/**
 * 安全设置（平台层）：账号策略（开放注册开关；密码长度与会话超时只读说明）
 * + 登录方式列表（本地账号内置行 + LoginProvider 列表：启用开关、编辑、测试、删除）。
 * 「添加登录方式」打开三步向导；FILE（部署配置预置）只能停用，不能编辑或删除。
 */
import { onMounted } from 'vue'
import AppIcon from '@/components/icons/AppIcon.vue'
import ConfirmDialog from '@/components/domain/ConfirmDialog.vue'
import LoginProviderWizard from './LoginProviderWizard.vue'
import ProviderTestModal from './ProviderTestModal.vue'
import { useAdmin } from '@/stores/admin'
import { usePlatform } from '@/stores/platform'
import { useUi } from '@/stores/ui'
import type { LoginProvider } from '@/api/admin'

const admin = useAdmin()
const platform = usePlatform()
const ui = useUi()

const KIND_LABEL: Record<string, string> = {
  CUSTOM_HTTP: '自定义登录接口',
  OIDC: 'OpenID Connect',
}

onMounted(() => {
  void admin.loadSettings(true)
  void admin.loadProviders(true)
})

function fail(err: unknown): void {
  ui.toast(admin.errorInfo(err).message)
}

async function toggleRegister(): Promise<void> {
  const next = !(admin.settings?.allowRegister ?? false)
  try {
    await admin.saveSettings(next)
    ui.toast(next ? '已开启开放注册' : '已关闭开放注册：现在只有平台管理员能创建账号')
  } catch (err) {
    fail(err)
  }
}

function provisionSummary(p: LoginProvider): string {
  const parts: string[] = []
  parts.push(p.provision?.autoCreate ? '自动创建账号' : '关闭自动创建')
  if (p.provision?.joinSpace) parts.push('加入空间')
  if (p.provision?.syncProfile) parts.push('同步资料')
  return parts.join(' · ')
}

function openWizard(provider?: LoginProvider): void {
  ui.openModal({
    title: provider ? '编辑登录方式' : '添加登录方式',
    component: LoginProviderWizard,
    props: { provider: provider ?? null },
  })
}

function openTest(p: LoginProvider): void {
  ui.openModal({
    title: '测试连接 · ' + p.displayName,
    component: ProviderTestModal,
    props: { providerName: p.displayName, providerId: p.id },
  })
}

function toggleProvider(p: LoginProvider): void {
  admin
    .setProviderState(p.id, !p.enabled)
    .then(() => {
      ui.toast(p.enabled ? '已停用：不能再这样登录，已登录的账号不受影响' : '已启用：登录页会出现入口')
      void platform.refreshMeta()
    })
    .catch(fail)
}

function confirmDelete(p: LoginProvider): void {
  ui.openModal({
    title: '删除登录方式「' + p.displayName + '」',
    component: ConfirmDialog,
    props: {
      message:
        '已有账号用这种方式登录过时会被拒绝（409），只能停用。删除前请确认没有账号依赖这种方式登录。',
      confirmText: '删除',
      danger: true,
      onConfirm: () => {
        admin
          .deleteProvider(p.id)
          .then(() => {
            ui.toast('登录方式已删除')
            void platform.refreshMeta()
          })
          .catch((err) => {
            const info = admin.errorInfo(err)
            ui.toast(info.status === 409 ? '已有账号用这种方式登录过，暂不能删除' : info.message)
          })
      },
    },
  })
}

</script>

<template>
  <div>
    <div class="panel">
      <h2>账号策略</h2>
      <p class="sub" style="margin-top: 2px">对全部账号生效。</p>
      <div class="setting">
        <div class="grow">
          <b>开放注册</b>
          <div class="sub">关闭后只有平台管理员能创建账号。</div>
        </div>
        <button
          class="sw"
          :class="{ on: admin.settings?.allowRegister }"
          role="switch"
          :aria-checked="admin.settings?.allowRegister"
          aria-label="开放注册"
          :disabled="admin.mutationBusy || admin.settingsLoading"
          data-testid="allow-register"
          @click="toggleRegister"
        ></button>
      </div>
      <div class="setting">
        <div class="grow">
          <b>密码最短长度</b>
          <div class="sub">由服务端配置决定，暂不支持在这里修改。</div>
        </div>
        <span class="tag">配置项</span>
      </div>
      <div class="setting">
        <div class="grow">
          <b>会话超时</b>
          <div class="sub">空闲 30 分钟或登录满 8 小时后需重新登录。</div>
        </div>
        <span class="tag">配置项</span>
      </div>
    </div>

    <div class="panel">
      <div class="spread">
        <h2>登录方式</h2>
        <button class="btn small primary" data-testid="add-provider" @click="openWizard()">
          <AppIcon name="plus" :size="13" />添加登录方式
        </button>
      </div>
      <p class="sub measured" style="margin: 4px 0 10px">
        除了本地账号，还可以接入已有的账号系统：添加一种登录方式，填好对方接口的地址和字段对应关系就能用，不用改代码。第三方账号第一次登录时自动创建一个普通账号。
      </p>
      <div v-if="admin.providersLoading" class="sub" role="status">正在读取登录方式…</div>
      <table v-else class="tbl" data-testid="provider-table">
        <thead>
          <tr>
            <th>登录方式</th>
            <th>类型</th>
            <th>状态</th>
            <th>密钥</th>
            <th>新用户</th>
            <th class="w1"></th>
          </tr>
        </thead>
        <tbody>
          <tr>
            <td><b>本地账号</b> <span class="tag">内置</span></td>
            <td>登录名与密码</td>
            <td><span class="pill"><i></i>始终启用</span></td>
            <td class="sub">—</td>
            <td class="sub">由管理员创建，或开放注册</td>
            <td></td>
          </tr>
          <tr v-for="p in admin.providers" :key="p.id" data-testid="provider-row">
            <td>
              <b>{{ p.displayName }}</b>
              <span v-if="p.managedBy === 'FILE'" class="tag">由部署配置维护</span>
            </td>
            <td>{{ KIND_LABEL[p.kind] ?? '登录方式' }}</td>
            <td>
              <span class="pill" :class="{ off: !p.enabled }"><i></i>{{ p.enabled ? '已启用' : '未启用' }}</span>
            </td>
            <td class="sub">{{ p.secretSet ? '已设置' : '未设置' }}</td>
            <td class="sub">{{ provisionSummary(p) }}</td>
            <td>
              <div class="row">
                <button class="btn small" :disabled="admin.mutationBusy" @click="toggleProvider(p)">
                  {{ p.enabled ? '停用' : '启用' }}
                </button>
                <button
                  class="btn small"
                  :disabled="admin.mutationBusy || p.managedBy === 'FILE'"
                  :title="p.managedBy === 'FILE' ? '由部署配置维护，只能在部署配置里修改' : ''"
                  @click="openWizard(p)"
                >
                  编辑
                </button>
                <button class="btn small" :disabled="admin.mutationBusy" @click="openTest(p)">测试</button>
                <button
                  class="btn small dangerText"
                  :disabled="admin.mutationBusy || p.managedBy === 'FILE'"
                  :title="p.managedBy === 'FILE' ? '由部署配置维护，不能删除' : ''"
                  @click="confirmDelete(p)"
                >
                  删除
                </button>
              </div>
            </td>
          </tr>
          <tr v-if="!admin.providers.length">
            <td colspan="6" class="sub">还没有添加第三方登录方式。</td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
</template>

<script lang="ts">
export default { name: 'SettingsPanel' }
</script>

<style scoped lang="less">
.panel {
  border: 1px solid var(--line);
  border-radius: 10px;
  padding: 14px 16px;
  background: var(--bg);
  margin-bottom: 14px;
}
.panel h2 {
  font-size: 15px;
}
.spread {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.grow {
  flex: 1;
  min-width: 0;
}
.setting {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 11px 0;
  border-bottom: 1px solid var(--line);
}
.setting:last-child {
  border-bottom: 0;
}
.setting b {
  font-size: 13.5px;
}
.sw {
  width: 36px;
  height: 21px;
  border-radius: 11px;
  background: var(--line, #d7ddea);
  position: relative;
  flex: none;
  transition: background 0.15s;
}
.sw::after {
  content: '';
  position: absolute;
  top: 2.5px;
  left: 2.5px;
  width: 16px;
  height: 16px;
  border-radius: 50%;
  background: #fff;
  box-shadow: 0 1px 3px #17265340;
  transition: transform 0.15s;
}
.sw.on {
  background: #0f8a63;
}
.sw.on::after {
  transform: translateX(15px);
}
.tbl {
  width: 100%;
  border-collapse: separate;
  border-spacing: 0;
  font-size: 13.5px;
}
.tbl th {
  text-align: left;
  font-size: 12px;
  color: var(--muted);
  font-weight: 600;
  padding: 8px 12px;
  border-bottom: 1px solid var(--line);
  background: var(--soft, var(--hover));
  white-space: nowrap;
}
.tbl td {
  padding: 10px 12px;
  border-bottom: 1px solid var(--line);
  vertical-align: middle;
}
.row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  white-space: nowrap;
}
.pill i {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #0f8a63;
  flex: none;
}
.pill.off i {
  background: var(--muted);
}
.dangerText {
  color: var(--danger, #ce4040);
}
.measured {
  max-width: 70ch;
  line-height: 1.6;
}
</style>
