import { desktop, workbench } from './runtime'
import { enterDebug } from './enterDebug'
import { expect, test } from '@playwright/test'

for (const shell of ['web', 'desk']) {
  test(shell + ' 环境变量与全局变量使用相同的编辑和掩码操作', async ({ page }) => {
    await workbench(page, shell)
    await page.goto('/envs?shell=' + shell)
    const local = page.getByRole('table', { name: '环境变量' })
    await expect(local.getByRole('checkbox', { name: '启用 baseUrl' })).toBeChecked()

    for (const global of [false, true]) {
      const table = global ? page.getByRole('table', { name: '全局变量' }) : local
      const rows = table.locator('tbody tr')
      const count = await rows.count()
      await page.getByRole('button', { name: global ? '新增全局变量' : '新增变量' }).click()
      await expect(rows).toHaveCount(count + 1)
      const row = rows.last()
      const key = row.getByLabel('变量名', { exact: true })
      await expect(key).toBeFocused()
      await key.fill('testKey')
      await key.press('Tab')
      const value = row.getByLabel('testKey的值')
      await expect(value).toBeFocused()
      await value.fill('demo')
      const mask = row.getByRole('button', { name: 'testKey的密钥掩码' })
      await mask.click()
      await expect(mask).toHaveAttribute('aria-pressed', 'true')
      await expect(value).toHaveAttribute('type', 'password')
      await mask.click()
      await expect(value).toHaveAttribute('type', 'text')
      await expect(value).toHaveValue('demo')
      const enabled = row.getByRole('checkbox')
      await enabled.press('Space')
      await expect(enabled).not.toBeChecked()
      await row.getByRole('button', { name: '删除变量 testKey' }).click()
      await expect(rows).toHaveCount(count)
    }
  })

  test(shell + ' 深色主题窄屏下的变量控件保持在内容区内', async ({ page }) => {
    await workbench(page, shell)
    await page.goto('/envs?shell=' + shell)
    await page.getByRole('button', { name: '切换主题' }).click()
    await expect(page.locator('body')).toHaveClass(/dark/)
    const table = page.getByRole('table', { name: '环境变量' })
    await expect(table).toBeVisible()
    for (const width of [1440, 1024, 768, 390, 320]) {
      await page.setViewportSize({ width, height: 800 })
      const overflow = await page
        .locator('#content, .envPage, .variableSection, .variableGrid')
        .evaluateAll((nodes) =>
          nodes.filter((el) => el.scrollWidth > el.clientWidth + 1).map((el) => el.className),
        )
      expect(overflow, '视口宽度 ' + width).toEqual([])
      await expect(table.getByLabel('baseUrl的值')).toBeVisible()
    }
  })
}

test('执行位置的长选项不挤占请求地址编辑区', async ({ page }) => {
  await desktop(page)
  await page.goto('/api')
  await enterDebug(page)
  const address = page.locator('.urlrow .address')
  await expect(address).toBeVisible()
  for (const width of [1440, 1280, 1024]) {
    await page.setViewportSize({ width, height: 800 })
    expect(await address.evaluate((el) => el.clientWidth)).toBeGreaterThan(180)
  }
})
