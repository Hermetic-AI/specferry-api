import { expect, test, type Page } from '@playwright/test'

/**
 * 用户与权限独立页（/admin）与第三方登录的端到端冒烟：全程 mock /v1/**。
 * 断言口径：界面只出现中文名（权限 label / 角色显示名），不出现权限码与角色编码。
 * 不依赖真实后端；`pnpm build` 后 `pnpm test:e2e` 可跑。
 */

const adminAccount = {
  userId: 'u-admin',
  username: 'admin',
  displayName: '管理员',
  email: null,
  instanceAdmin: true,
  mustChangePassword: false,
}

const memberAccount = {
  userId: 'u-lily',
  username: 'lily',
  displayName: '陈莉',
  email: null,
  instanceAdmin: false,
  mustChangePassword: false,
}

const adminUsers = [
  {
    userId: 'u-admin',
    username: 'admin',
    displayName: '管理员',
    state: 'ACTIVE',
    contactEmail: null,
    instanceAdmin: true,
    mustChangePassword: false,
    lastLoginAt: '2026-12-21T01:02:00Z',
    spaces: [],
    projectRoles: [],
  },
  {
    userId: 'u-zhang',
    username: 'zhangwei',
    displayName: '张伟',
    state: 'ACTIVE',
    contactEmail: 'zhangwei@example.com',
    instanceAdmin: false,
    mustChangePassword: false,
    lastLoginAt: '2026-12-21T00:47:00Z',
    spaces: [
      {
        workspaceId: 'w1',
        name: '订单平台',
        slug: 'order',
        personal: false,
        spaceRoles: ['space_admin'],
      },
    ],
    projectRoles: [{ projectId: 'p1', name: '订单服务', workspaceId: 'w1', role: 'developer' }],
  },
]

const permGroups = {
  platform: [
    { code: 'user.manage', label: '账号管理', group: '平台', tier: 'platform' },
    { code: 'instance_admin.manage', label: '平台管理员', group: '平台', tier: 'platform' },
  ],
  space: [
    { code: 'workspace.member.manage', label: '管理空间成员', group: '空间', tier: 'space' },
    { code: 'workspace.role.manage', label: '管理空间角色', group: '空间', tier: 'space' },
    { code: 'project.create', label: '新建项目', group: '空间', tier: 'space' },
  ],
  project: [
    { code: 'contract.read', label: '读取接口与文档', group: '接口契约', tier: 'project' },
    { code: 'contract.write', label: '编辑接口结构', group: '接口契约', tier: 'project' },
  ],
}

const workspaceRoles = [
  {
    id: 'r-space-admin',
    code: 'space_admin',
    displayName: '空间管理员',
    description: null,
    builtin: true,
    kind: 'SPACE',
    projectId: null,
    actions: ['workspace.member.manage'],
    usage: 1,
  },
  {
    id: 'r-dev',
    code: 'developer',
    displayName: '开发者',
    description: null,
    builtin: true,
    kind: 'PROJECT',
    projectId: null,
    actions: ['contract.read'],
    usage: 2,
  },
]

const accessView = {
  instanceAdmin: false,
  spaces: [
    {
      workspaceId: 'w1',
      name: '订单平台',
      slug: 'order',
      spaceRole: 'space_admin',
      spaceRoleLabel: '空间管理员',
      inheritProjectRole: 'developer',
      inheritProjectRoleLabel: '开发者',
    },
  ],
  projectRoles: [
    {
      projectId: 'p1',
      name: '订单服务',
      workspaceId: 'w1',
      role: 'admin',
      roleLabel: '项目管理员',
      expiresAt: null,
    },
  ],
}

const accessCheck = {
  userId: 'u-zhang',
  projectId: 'p1',
  instanceAdmin: false,
  space: {
    note: '',
    items: [
      {
        code: 'workspace.member.manage',
        label: '管理空间成员',
        group: '空间',
        allow: true,
        sources: [{ role: 'space_admin', roleLabel: '空间管理员', scope: 'space' }],
      },
      { code: 'project.create', label: '新建项目', group: '空间', allow: false, sources: [] },
    ],
  },
  project: {
    note: '',
    items: [
      {
        code: 'contract.read',
        label: '读取接口与文档',
        group: '接口契约',
        allow: true,
        sources: [{ role: 'developer', roleLabel: '开发者', scope: 'inherit' }],
      },
    ],
  },
}

const providers = [
  {
    id: 'lp1',
    code: 'corp',
    kind: 'CUSTOM_HTTP',
    displayName: '企业账号',
    enabled: true,
    managedBy: 'PAGE',
    provision: { autoCreate: true, joinSpace: 'w1', spaceRole: null, projectRole: 'developer', syncProfile: true },
    users: 2,
    lastLoginAt: null,
    secretSet: true,
  },
]

const baseMeta = {
  name: 'SpecFerry',
  version: 'test',
  apiVersion: 'v1',
  allowRegister: true,
  loginProviders: [{ code: 'corp', kind: 'CUSTOM_HTTP', displayName: '企业账号' }],
}

async function mockSession(
  page: Page,
  account: typeof adminAccount,
  opts: { allowRegister?: boolean } = {},
) {
  const state = { authenticated: false, granted: 0 }
  await page.route('**/v1/**', async (route) => {
    const path = new URL(route.request().url()).pathname.split('/v1/')[1]!
    const json = (body: unknown, status = 200) =>
      route.fulfill({ status, json: body as Record<string, unknown> })
    if (path === 'meta')
      return json({ ...baseMeta, allowRegister: opts.allowRegister ?? baseMeta.allowRegister })
    if (path === 'auth/login') {
      state.authenticated = true
      return json(account)
    }
    if (path === 'auth/me')
      return state.authenticated ? json(account) : json({ code: 'UNAUTHENTICATED', message: '需要登录' }, 401)
    if (path === 'auth/logout') {
      state.authenticated = false
      return json({ ok: true })
    }
    if (path === 'projects' || path === 'workspaces') return json([])
    if (path === 'admin/overview')
      return json({ users: 18, active: 16, disabled: 2, instanceAdmins: 1, mustChangePassword: 1, spaces: 4 })
    if (path === 'admin/settings') return json({ allowRegister: opts.allowRegister ?? true })
    if (path === 'admin/permissions') return json(permGroups)
    if (path === 'admin/login-providers') return json(providers)
    if (path === 'admin/users') {
      if (route.request().method() === 'POST')
        return json({
          user: { ...adminUsers[1]!, username: 'new.user', displayName: '新用户', userId: 'u-new' },
          temporaryPassword: 'Sf-temp123456',
        })
      return json({ users: adminUsers, total: adminUsers.length, page: 0, size: 20 })
    }
    if (path.startsWith('admin/users/u-zhang/access')) return json(accessView)
    if (path.startsWith('admin/access/check')) return json(accessCheck)
    if (path === 'workspaces/management')
      return json([{ workspaceId: 'w1', displayName: '订单平台', slug: 'order', state: 'ACTIVE', canManage: true }])
    if (path === 'workspaces/w1/management')
      return json([{ workspaceId: 'w1', displayName: '订单平台', slug: 'order', state: 'ACTIVE', canManage: true }])
    if (path === 'workspaces/w1/members')
      return json([
        { userId: 'u-admin', username: 'admin', displayName: '管理员', spaceRole: null, projectRole: null },
        { userId: 'u-zhang', username: 'zhangwei', displayName: '张伟', spaceRole: 'space_admin', projectRole: 'developer' },
      ])
    if (path === 'workspaces/w1/roles') return json(workspaceRoles)
    if (path === 'workspaces/w1/projects')
      return json([
        {
          projectId: 'p1',
          workspaceId: 'w1',
          slug: 'order-svc',
          displayName: '订单服务',
          state: 'ACTIVE',
          canManage: true,
          canRead: true,
        },
      ])
    if (path === 'projects/p1/members')
      return json([
        {
          userId: 'u-zhang',
          username: 'zhangwei',
          displayName: '张伟',
          state: 'ACTIVE',
          roles: [{ roleCode: 'admin', scope: 'project', scopeId: 'p1', expiresAt: null }],
          permissions: ['contract.read'],
        },
      ])
    if (path === 'audits')
      return json({
        items: [
          {
            eventId: 'e1',
            workspaceId: 'w1',
            projectId: null,
            actorId: 'u-admin',
            action: 'user.create',
            resourceType: 'user',
            resourceId: 'u-zhang',
            decision: 'ALLOW',
            reasonCode: 'USER_CREATED',
            traceId: '7f3a9c2e1b4d',
            createdAt: '2026-12-21T01:08:00Z',
          },
        ],
        total: 1,
        page: 0,
        size: 50,
      })
    return json([])
  })
  return state
}

async function login(page: Page, username: string, password = 'test-only') {
  await page.goto('/login')
  await expect(page.getByRole('heading', { name: '平台登录' })).toBeVisible()
  await page.locator('[autocomplete=username]').first().fill(username)
  await page.locator('[autocomplete=current-password]').fill(password)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  // 项目列表为空时登录后进入「空间与项目」页
  await expect(page.locator('fieldset.management')).toBeVisible()
}

test('普通成员：顶栏无「用户与权限」入口，直达 /admin 显示无权限视角', async ({ page }) => {
  await mockSession(page, memberAccount)
  await login(page, 'lily')
  await expect(page.getByRole('button', { name: '用户与权限' })).toHaveCount(0)
  await page.goto('/admin')
  await expect(page.getByRole('heading', { name: '需要平台管理员权限' })).toBeVisible()
  await expect(page.getByText('返回接口文档')).toBeVisible()
  await expect(page.locator('body')).not.toContainText('contract.read')
  await expect(page.locator('body')).not.toContainText('instance_admin')
})

test('平台管理员：顶栏出现「用户与权限」入口', async ({ page }) => {
  await mockSession(page, adminAccount)
  await login(page, 'admin')
  await expect(page.getByRole('button', { name: '用户与权限' })).toBeVisible()
})

test('用户列表渲染中文名，且全页不出现角色/权限编码', async ({ page }) => {
  await mockSession(page, adminAccount)
  await login(page, 'admin')
  await page.goto('/admin?section=users')
  await expect(page.getByTestId('user-row').filter({ hasText: '张伟' })).toBeVisible()
  await expect(page.locator('body')).toContainText('空间管理员')
  await expect(page.locator('body')).toContainText('开发者')
  await expect(page.locator('body')).not.toContainText('space_admin')
  await expect(page.locator('body')).not.toContainText('developer')
  await expect(page.locator('body')).not.toContainText('contract.read')
})

test('新建用户：临时密码只显示一次', async ({ page }) => {
  await mockSession(page, adminAccount)
  await login(page, 'admin')
  await page.goto('/admin?section=users')
  await page.getByTestId('create-user').click()
  const dialog = page.locator('[role=dialog]')
  await expect(dialog).toBeVisible()
  await dialog.getByLabel('登录名').fill('new.user')
  await dialog.getByLabel('显示名').fill('新用户')
  await dialog.getByRole('button', { name: '创建账号' }).click()
  const tempBox = page.getByTestId('temp-password')
  await expect(tempBox).toBeVisible()
  const password = await tempBox.textContent()
  expect(password!.trim().length).toBeGreaterThan(6)
  await page.getByRole('button', { name: '我已保存' }).click()
  await expect(page.getByTestId('temp-password')).toHaveCount(0)
})

test('平台角色：列表下拉确认后授予；对自己的下拉禁用', async ({ page }) => {
  const state = await mockSession(page, adminAccount)
  await page.route('**/v1/admin/users/u-zhang/instance-admin', async (route) => {
    expect(route.request().method()).toBe('PUT')
    state.granted++
    return route.fulfill({ json: { instanceAdmin: true } })
  })
  await login(page, 'admin')
  await page.goto('/admin?section=users')
  const row = page.getByTestId('user-row').filter({ hasText: '@zhangwei' })
  const select = row.getByRole('combobox', { name: '平台角色 · 张伟' })
  await expect(select).toBeEnabled()
  await select.selectOption('ia')
  const dialog = page.locator('[role=dialog]')
  await expect(dialog).toBeVisible()
  await dialog.getByRole('button', { name: '设为平台管理员' }).click()
  await expect.poll(() => state.granted).toBe(1)
  // 自己那一行的平台角色下拉禁用
  const selfSelect = page
    .getByTestId('user-row')
    .filter({ hasText: '@admin' })
    .getByRole('combobox', { name: /平台角色/ })
  await expect(selfSelect).toBeDisabled()
})

test('三层角色页签渲染：平台 / 空间 / 项目，权限显示中文', async ({ page }) => {
  await mockSession(page, adminAccount)
  await login(page, 'admin')
  await page.goto('/admin?section=roles')
  await expect(page.getByRole('tab', { name: '平台角色' })).toBeVisible()
  await expect(page.getByRole('tab', { name: '空间角色' })).toBeVisible()
  await expect(page.getByRole('tab', { name: '项目角色' })).toBeVisible()
  await expect(page.locator('body')).toContainText('平台管理员')
  await page.getByRole('tab', { name: '空间角色' }).click()
  await expect(page.getByText('管理空间成员')).toBeVisible()
  await page.getByRole('tab', { name: '项目角色' }).click()
  await expect(page.locator('body')).toContainText('空间内全部项目共用')
  await expect(page.locator('body')).not.toContainText('workspace.member.manage')
})

test('用户抽屉：三层角色概览与权限检查调用', async ({ page }) => {
  let checked = 0
  await mockSession(page, adminAccount)
  await page.route('**/v1/admin/access/check*', async (route) => {
    checked++
    return route.fulfill({ json: accessCheck })
  })
  await login(page, 'admin')
  await page.goto('/admin?section=users')
  await page.getByTestId('user-row').filter({ hasText: '@zhangwei' }).getByRole('button', { name: '张伟', exact: true }).click()
  const drawer = page.locator('[role=dialog][aria-label="用户详情"]')
  await expect(drawer).toBeVisible()
  await expect(drawer).toContainText('三层角色')
  await expect(drawer).toContainText('空间管理员')
  await expect(drawer).toContainText('项目管理员')
  // 权限检查：选择项目后调用 check 并渲染中文结果与来源
  await drawer.getByRole('combobox', { name: '权限检查项目' }).selectOption({ label: '订单服务' })
  await expect.poll(() => checked).toBeGreaterThanOrEqual(1)
  await expect(drawer).toContainText('读取接口与文档')
  await expect(drawer).toContainText('继承自空间 · 开发者')
  await expect(drawer).toContainText('空间角色 · 空间管理员')
  await expect(drawer).not.toContainText('contract.read')
})

test('登录方式列表渲染：本地账号内置行 + 第三方登录方式，密钥只显示「已设置」', async ({ page }) => {
  await mockSession(page, adminAccount)
  await login(page, 'admin')
  await page.goto('/admin?section=settings')
  await expect(page.getByTestId('provider-table')).toContainText('本地账号')
  await expect(page.getByTestId('provider-table')).toContainText('企业账号')
  await expect(page.getByTestId('provider-table')).toContainText('自定义登录接口')
  await expect(page.getByTestId('provider-table')).toContainText('已启用')
  await expect(page.getByTestId('provider-table')).toContainText('已设置')
  const body = await page.locator('body').textContent()
  expect(body).not.toContain('clientSecret')
  // 「添加登录方式」打开向导第一步（选类型）
  await page.getByTestId('add-provider').click()
  const dialog = page.locator('[role=dialog]')
  await expect(dialog).toBeVisible()
  await expect(dialog).toContainText('自定义登录接口')
  await expect(dialog).toContainText('OpenID Connect')
})

test('登录页第三方入口：显示「使用企业账号登录」', async ({ page }) => {
  await mockSession(page, adminAccount)
  await page.goto('/login')
  await expect(page.getByRole('heading', { name: '平台登录' })).toBeVisible()
  await expect(page.getByRole('button', { name: '使用企业账号登录' })).toBeVisible()
  await expect(page.getByRole('button', { name: '注册账号' })).toBeVisible()
})

test('allowRegister=false：登录页隐藏「注册账号」入口', async ({ page }) => {
  await mockSession(page, adminAccount, { allowRegister: false })
  await page.goto('/login')
  await expect(page.getByRole('heading', { name: '平台登录' })).toBeVisible()
  await expect(page.getByRole('button', { name: '注册账号' })).toHaveCount(0)
  await expect(page.getByText('请联系平台管理员开通')).toBeVisible()
})

test('空间与成员：成员表显示空间角色中文名与两字段下拉', async ({ page }) => {
  await mockSession(page, adminAccount)
  await login(page, 'admin')
  await page.goto('/admin?section=spaces')
  const panel = page.locator('.spaceMembers')
  await expect(panel).toContainText('张伟')
  await expect(panel).toContainText('空间管理员')
  await expect(panel).toContainText('开发者')
  await expect(panel).not.toContainText('space_admin')
  await expect(panel.getByRole('combobox', { name: '空间角色' }).first()).toBeVisible()
  await expect(panel.getByRole('combobox', { name: '空间内项目角色' }).first()).toBeVisible()
})

test('审计日志：动作显示中文，结论显示通过', async ({ page }) => {
  await mockSession(page, adminAccount)
  await login(page, 'admin')
  await page.goto('/admin?section=audit')
  await expect(page.locator('body')).toContainText('新建账号')
  await expect(page.locator('body')).toContainText('通过')
})
