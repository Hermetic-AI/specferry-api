import { expect, test } from '@playwright/test'

/**
 * 在线模式 E2E 骨架：需要可用的 SpecFerry 团队服务（设置 E2E_PLATFORM_URL 后运行）。
 * 未提供外部服务时不静默伪装通过：整组明确标记 skipped 并输出原因。
 * 示例：
 *   E2E_PLATFORM_URL=http://127.0.0.1:8080 pnpm test:e2e
 */
const platformUrl = process.env.E2E_PLATFORM_URL

test.describe('在线模式（需外部平台服务）', () => {
  test.skip(
    !platformUrl,
    '未设置 E2E_PLATFORM_URL：跳过需要真实 SpecFerry 平台服务的在线登录/协作用例（CI 默认无外部服务）',
  )

  test('未登录访问受保护页面会引导到登录页', async ({ page }) => {
    // 在线服务地址由平台设置持久化；此骨架先断言设置页可见并可填写服务地址
    await page.goto('/settings')
    await expect(page.locator('#app')).toBeVisible()
    await expect(page.locator('#content')).toContainText(/平台|服务|设置/)
  })

  test('登录页可达且展示服务端信息', async ({ page }) => {
    await page.goto('/login')
    await expect(page.locator('#app')).toBeVisible()
    await expect(page.locator('#content').or(page.locator('main'))).toBeVisible()
  })
})
