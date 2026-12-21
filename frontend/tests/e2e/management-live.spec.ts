import { expect, test, type Page } from '@playwright/test'

// 仅对显式指定的 seed-dev 隔离实例执行。会写入空间、成员和项目。
test.skip(process.env.SF_MANAGEMENT_IT !== '1' || !process.env.E2E_BASE_URL, '需要隔离联调实例')
test.use({ trace: 'off' })

async function login(page: Page, user: 'admin' | 'member') {
  page.setDefaultTimeout(6500)
  const password =
    process.env[
      user === 'admin' ? 'SPECFERRY_SEED_ADMIN_PASSWORD' : 'SPECFERRY_SEED_MEMBER_PASSWORD'
    ]
  if (!password) throw new Error('需要配置 seed-dev 测试账号')
  await page.goto('/login')
  await page.locator('[autocomplete=username]').first().fill(user)
  await page.locator('[autocomplete=current-password]').fill(password)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await page.waitForURL('**/api')
  await expect(page.locator('[aria-label="当前项目"]')).toBeVisible()
}

async function manage(page: Page) {
  await page.getByRole('button',{name:'空间与项目',exact:true}).click()
  const d = page.locator('fieldset.management')
  await expect(d).toBeEnabled()
  return d
}

test('真实服务 · 空间、项目、成员与归档恢复', async ({ page, browser }) => {
  test.setTimeout(75000)
  page.setDefaultTimeout(5000)
  const id = Date.now().toString(36)
  const label = '联调空间' + id
  await login(page, 'admin')
  const d = await manage(page)
  const click = (name: string) => d.getByRole('button', { name, exact: true }).click()
  const ready = async () => {
    await expect(d).toBeEnabled()
    await expect(d.getByRole('alert')).toHaveCount(0)
  }
  const confirm = async (op: string) => {
    await click('确认' + op)
    await ready()
  }
  await click('新建空间')
  await d.getByLabel('空间名称').fill(label)
  await confirm('新建空间')
  const select=d.locator('.spaces')
  await expect(select.locator('.chosen')).toContainText(label)
  const workspace=await select.locator('.chosen [data-space]').getAttribute('data-space') as string
  expect(workspace).toMatch(/^[0-9a-f-]{36}$/)
  await click('空间设置')
  await click('编辑空间')
  await d.getByLabel('空间名称').fill('研发团队' + id)
  await confirm('编辑空间')
  await expect(d.locator('.record,.projectRow').first()).toContainText('研发团队' + id)
  await click('空间成员')
  await click('＋ 添加成员')
  await d.getByLabel('平台用户名').fill('member')
  // 两字段：空间角色（默认普通成员）+ 空间内项目角色（默认开发者；角色清单不可用时留空）
  const projectRole = d.getByLabel('空间内项目角色')
  if (await projectRole.locator('option[value="developer"]').count()) {
    await projectRole.selectOption('developer')
  }
  await confirm('添加成员')
  await expect(d.locator('.record,.projectRow').filter({ hasText: 'member' })).toContainText(/开发者|普通成员/)
  await click('项目')
  await click('＋ 新建项目')
  await d.getByLabel('项目名称').fill('售后系统')
  await expect(d.getByLabel('项目标识')).toHaveValue(/^project-[0-9a-f]+$/)
  await click('创建并进入')
  await expect(d).toBeHidden()
  await expect(page.locator('[aria-label="当前项目"]')).toContainText('售后系统')
  await expect(page.locator('body')).not.toContainText('有待提交修改')
  await page.reload()
  await expect(page.locator('[aria-label="当前项目"]')).toContainText('售后系统')
  await manage(page)
  await expect(d.getByLabel('管理路径')).toContainText('售后系统')
  await click('项目操作')
  await page.locator('#pop').getByText('编辑项目').click()
  await d.getByLabel('项目名称').fill('售后服务' + id)
  await confirm('编辑项目')
  await expect(d.locator('.record,.projectRow')).toContainText('售后服务' + id)
  const second = await browser.newPage({
    baseURL: process.env.E2E_BASE_URL,
    viewport: { width: 390, height: 844 },
  })
  try {
    await login(second, 'member')
    const other = await manage(second)
    await other.locator('[data-space="'+workspace+'"]').click()
    await expect(other.locator('.record,.projectRow')).toContainText('售后服务' + id)
    await expect(other.getByText('空间设置')).toHaveCount(0)
    await expect(other.getByText('＋ 新建项目')).toHaveCount(0)
    await expect(other.locator('.projectRow .more, .crumbs .more')).toHaveCount(0)
    expect(await other.evaluate((el) => el.scrollWidth <= el.clientWidth + 1)).toBe(true)
    await click('空间成员')
    await click('修改角色')
    // 两字段下拉：空间角色选一个非「普通成员」的角色（旧实例是 admin；新实例取第一个空间角色）
    const spaceRole = d.getByLabel('空间角色')
    if (await spaceRole.locator('option[value="admin"]').count()) {
      await spaceRole.selectOption('admin')
    } else {
      await spaceRole.selectOption({ index: 1 })
    }
    const selectedRole = await spaceRole.evaluate((el) => el.selectedOptions[0]?.textContent?.trim())
    await confirm('修改角色')
    await expect(d.locator('.record,.projectRow').filter({ hasText: 'member' })).toContainText(selectedRole ?? '普通成员')
    await click('移除')
    await confirm('移除成员')
    await expect(d.locator('.record').filter({hasText:'member'})).toHaveCount(0)
    const revoked = second.waitForResponse(r => r.url().includes('/v1/') && r.status() === 401)
    await other.getByRole('button', { name: '刷新' }).click()
    expect((await revoked).status()).toBe(401)
    await expect(other).toBeHidden()
  } finally {
    await second.close()
  }
  await click('空间设置')
  await click('归档空间')
  await click('确认归档空间')
  await expect(d.getByRole('alert')).toContainText('请先归档')
  await click('取消')
  await click('项目')
  await d.locator('.projectRow .more').click()
  await page.locator('#pop').getByText('归档项目').click()
  await confirm('归档项目')
  await click('空间设置')
  await click('归档空间')
  await confirm('归档空间')
  await click('恢复空间')
  await confirm('恢复空间')
  await click('已归档项目')
  await click('恢复项目')
  await confirm('恢复项目')
  await expect(d.locator('.record,.projectRow')).toContainText('售后服务' + id)
  await click('新建空间')
  await d.getByLabel('空间名称').fill('空空间')
  const emptySlug = '空空间'
  await confirm('新建空间')
  await click('空间设置')
  await click('归档空间')
  await confirm('归档空间')
  await click('删除空间')
  await d.getByLabel('确认空间名称').fill(emptySlug)
  await confirm('删除空间')
  await expect(select).not.toContainText(emptySlug)
  await select.locator('[data-space="'+workspace+'"]').click()
  await click('打开项目')
  await expect(d).toBeHidden()
  await page.locator('[aria-label="当前项目"]').click()
  const panel = page.locator('#project-panel')
  await panel.getByRole('searchbox').fill('研发团队' + id)
  await expect(panel.locator('.item').first()).toContainText('售后服务' + id)
  await panel.getByRole('button', { name: '＋ 新建项目', exact: true }).click()
  await expect(panel.locator('#np-space')).toHaveValue(workspace)
  await panel.locator('#np-name').fill('中文快捷项目')
  await expect(panel.locator('.slugBox input')).toHaveValue(/^project-[0-9a-f]+$/)
  await panel.getByRole('button', { name: '创建并进入' }).click()
  await expect(page.locator('[aria-label="当前项目"]')).toContainText('中文快捷项目')
  await expect(page.locator('body')).not.toContainText('有待提交修改')

  // 项目级开发者无权在该空间建项。
  await page.goto('/team')
  await page.getByRole('button', { name: '添加已有账号', exact: true }).click()
  const invite = page.getByRole('dialog', { name: '添加成员' })
  await invite.getByPlaceholder(/zhangsan/).fill('member')
  await invite.locator('select').selectOption('developer')
  await invite.getByRole('button', { name: '添加已有账号' }).click()
  await expect(invite).toBeHidden()
  const developer = await browser.newPage({ baseURL: process.env.E2E_BASE_URL })
  try {
    await login(developer, 'member')
    const work = await manage(developer)
    await work.locator('[data-space="'+workspace+'"]').click()
    await expect(work.locator('.record,.projectRow')).toHaveCount(1)
    await expect(work.locator('.record,.projectRow')).toContainText('中文快捷项目')
    await expect(work.getByRole('button', { name: '＋ 新建项目' })).toHaveCount(0)
    await expect(work.locator('.projectRow .more')).toHaveCount(0)
    await expect(work).not.toContainText('售后服务' + id)
    await expect(work.getByText('空间设置')).toHaveCount(0)
  } finally {
    await developer.close()
  }

  await manage(page)
  const row = d.locator('.projectRow').filter({hasText:'中文快捷项目'})
  await row.locator('.more').click()
  await page.locator('#pop').getByText('归档项目').click()
  await confirm('归档项目')
  await click('已归档项目')
  await row.locator('.more').click()
  await page.locator('#pop').getByText('删除项目').click()
  await expect(d.getByRole('button', {name:'确认删除项目'})).toBeDisabled()
  await d.getByLabel('确认项目名称').fill('中文快捷项目')
  await confirm('删除项目')
  await expect(row).toHaveCount(0)
})
