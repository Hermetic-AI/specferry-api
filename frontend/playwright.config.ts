import { chromium, defineConfig, devices } from '@playwright/test'
import { existsSync } from 'node:fs'

/**
 * 浏览器选择：优先使用 Playwright 下载的 Chromium；若本机未安装对应版本但已有 Chrome，
 * 则回退 channel=chrome（可用 PW_CHANNEL 显式覆盖，例如 PW_CHANNEL=msedge）。
 */
const port = existsSync('branding.local/brand.json') ? 4273 : 4173
const previewUrl = 'http://127.0.0.1:' + port
const bundledPath = chromium.executablePath()
const browserChannel = process.env.PW_CHANNEL || (existsSync(bundledPath) ? undefined : 'chrome')

/**
 * E2E 配置：针对 `vite preview`（生产构建产物）做浏览器冒烟。
 * 运行前先 `pnpm build`；CI 中顺序为 type-check → lint → test:unit → build → e2e。
 * 默认使用 Chromium，不依赖真实后端（平台连接失败时应用回退本地模式）。
 */
export default defineConfig({
  testDir: './tests/e2e',
  fullyParallel: false,
  forbidOnly: !!process.env.CI,
  retries: process.env.CI ? 1 : 0,
  workers: process.env.CI ? 1 : undefined,
  reporter: process.env.CI ? [['list'], ['html', { open: 'never' }]] : 'list',
  timeout: 30000,
  expect: { timeout: 8000 },
  use: {
    baseURL: process.env.E2E_BASE_URL || previewUrl,
    channel: browserChannel,
    trace: 'on-first-retry',
    screenshot: 'only-on-failure',
  },
  projects: [
    {
      name: 'chromium',
      use: { ...devices['Desktop Chrome'], viewport: { width: 1440, height: 900 } },
    },
  ],
  webServer: process.env.E2E_BASE_URL
    ? undefined
    : {
        command: `pnpm preview --host 127.0.0.1 --port ${port} --strictPort`,
        url: previewUrl,
        reuseExistingServer: !process.env.CI,
        timeout: 120000,
      },
})
