import { expect, test } from '@playwright/test'
import { existsSync, readFileSync } from 'node:fs'
import { desktop } from './runtime'

const file = 'branding.local/brand.json'
const config = existsSync(file) ? JSON.parse(readFileSync(file, 'utf8')) : undefined
const name: string = config?.fullName ?? config?.name ?? 'SpecFerry'
const meta = (page: import('@playwright/test').Page) =>
  page.route('**/v1/**', (route) =>
    route.request().url().endsWith('/meta')
      ? route.fulfill({ json: { name: 'SpecFerry', version: '1', apiVersion: 'v1' } })
      : route.fulfill({ status: 401, json: {} }),
  )

test('登录、分享、主题和应用图标使用当前构建的品牌', async ({ page }) => {
  await meta(page)
  await page.goto('/login')
  await expect(page.locator('.loginShell .identity')).toHaveText(name)
  await expect(page).toHaveTitle((config ? name : '契舟 SpecFerry') + ' · 工作台')
  await expect(page.locator('link[rel=icon]')).toHaveAttribute(
    'href',
    config ? /^data:image\/(svg\+xml|png);base64,/ : /favicon\.ico$/,
  )
  // 标志可能有浅色 / 深色两张，任意时刻只显示当前主题的一张
  const logo = page.locator('.loginHeader img.customLogo')
  await expect(page.locator('.loginHeader img.customLogo:visible')).toHaveCount(config ? 1 : 0)
  await expect(logo).toHaveCount(config ? 1 + Number(existsSync('branding.local/logo-lockup-light.svg')) : 0)
  if (config) await expect(logo.first()).toHaveJSProperty('complete', true)

  // 登录页标语：品牌配置优先，默认保持开源文案
  await expect(page.locator('.intro > p').first()).toHaveText(
    config ? config.slogan ?? '欢迎使用' + name : '让 API 协作更简单',
  )

  if (config?.theme?.primary) {
    // 语义变量 --solid 在浅色 / 深色主题下分别回退到品牌声明的两个主色实底
    const declared = (key: string) =>
      page.evaluate((key) => document.documentElement.style.getPropertyValue(key).trim(), key)
    const resolved = (dark: boolean) =>
      page.evaluate((dark) => {
        document.body.classList.toggle('dark', dark)
        const value = getComputedStyle(document.body).getPropertyValue('--solid').trim()
        document.body.classList.toggle('dark', !dark)
        return value
      }, dark)
    expect(await resolved(false)).toBe(await declared('--brand-solid'))
    expect(await resolved(true)).toBe(await declared('--brand-dark-solid'))
  }

  await page.goto('/share#invalid')
  await expect(page.locator('.publicReader header strong')).toHaveText(name)
  await expect(page).toHaveTitle('只读接口文档 · ' + name)
})

test('桌面端活动栏的标志在两种主题下都可见', async ({ page }) => {
  await meta(page)
  await desktop(page)
  await page.goto('/api')
  await expect(page.locator('#content')).toContainText('获取订单详情')
  // 活动栏底色恒为深色，标志始终用浅色版本，不随主题隐藏
  for (const dark of [false, true]) {
    await page.evaluate((dark) => document.body.classList.toggle('dark', dark), dark)
    const logo = page.locator('#rail .brand img.customLogo:visible')
    await expect(logo).toHaveCount(config ? 1 : 0)
    if (config) await expect(logo).toHaveJSProperty('complete', true)
  }
})
