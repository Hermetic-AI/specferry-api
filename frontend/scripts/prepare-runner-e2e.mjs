// Only for a newly bootstrapped disposable service with its own empty web database.
import { randomUUID } from 'node:crypto'
import { request } from '@playwright/test'

const baseURL = new URL(process.env.E2E_PLATFORM_URL)
if (
  baseURL.protocol !== 'http:' ||
  baseURL.hostname !== '127.0.0.1' ||
  !baseURL.port ||
  process.env.SF_MANAGEMENT_IT !== '1' ||
  !process.env.SPECFERRY_SEED_ADMIN_PASSWORD ||
  !process.env.SPECFERRY_SEED_MEMBER_PASSWORD
) {
  throw new Error('Requires a disposable loopback server, explicit IT opt-in and test accounts')
}
const client = await request.newContext({ baseURL: baseURL.origin, maxRedirects: 0 })
async function post(path, data) {
  await client.get('/api/v1/meta')
  const token = (await client.storageState()).cookies.find((c) => c.name === 'XSRF-TOKEN')
  const res = await client.post('/api/v1' + path, {
    data,
    headers: { 'X-XSRF-TOKEN': token?.value || '', 'Idempotency-Key': randomUUID() },
  })
  if (!res.ok()) throw Error(path + ' HTTP ' + res.status())
}
try {
  await post('/auth/login', {
    username: 'admin',
    password: process.env.SPECFERRY_SEED_ADMIN_PASSWORD,
  })
  const projects = await client.get('/api/v1/projects')
  if (!projects.ok() || (await projects.json()).length !== 0)
    throw Error('Requires empty project list')
  await post('/projects', { slug: 'echo', displayName: '回显测试' })
  await post('/auth/logout', {})
  await post('/auth/register', {
    username: 'member',
    password: process.env.SPECFERRY_SEED_MEMBER_PASSWORD,
  })
} finally {
  await client.dispose()
}
