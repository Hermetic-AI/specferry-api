import { expect, test } from '@playwright/test'
import { existsSync, readFileSync } from 'node:fs'

const file = 'branding.local/brand.json'
const custom = existsSync(file)
const name: string = custom ? JSON.parse(readFileSync(file, 'utf8')).name : 'SpecFerry'

test('登录、分享和应用图标使用当前构建的品牌', async ({ page }) => {
  await page.route('**/v1/**', (route) =>
    route.request().url().endsWith('/meta')
      ? route.fulfill({ json: { name: 'SpecFerry', version: '1', apiVersion: 'v1' } })
      : route.fulfill({ status: 401, json: {} }),
  )
  await page.goto('/login')
  await expect(page.locator('.loginShell .identity')).toHaveText(name)
  await expect(page).toHaveTitle((custom ? name : '契舟 SpecFerry') + ' · 工作台')
  await expect(page.locator('link[rel=icon]')).toHaveAttribute(
    'href',
    custom ? /^data:image\/svg\+xml;base64,/ : /favicon\.ico$/,
  )
  const logo = page.locator('.loginHeader img.customLogo')
  await expect(logo).toHaveCount(custom ? 1 : 0)
  if (custom) await expect(logo).toHaveJSProperty('complete', true)

  await page.goto('/share#invalid')
  await expect(page.locator('.publicReader header strong')).toHaveText(name)
  await expect(page).toHaveTitle('只读接口文档 · ' + name)
})
