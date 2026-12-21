import { preview } from 'vite'
import { existsSync } from 'node:fs'
import { resolve } from 'node:path'

// Only proxy a built SPA to the dedicated loopback test service.
const api = new URL(process.env.E2E_PLATFORM_URL)
const web = new URL(process.env.E2E_BASE_URL)
for (const u of [api, web]) {
  if (u.protocol !== 'http:' || u.hostname !== '127.0.0.1' || !u.port || u.username || u.password)
    throw Error('Use explicit loopback ports for the E2E runner')
}
const outDir = resolve(process.argv[2] || 'dist')
if (!existsSync(resolve(outDir, 'index.html'))) throw Error('Build the SPA before running E2E')
process.env.SPECFERRY_DEV_SERVER = api.origin
const server = await preview({
  build: { outDir },
  preview: {
    host: web.hostname,
    port: Number(web.port),
    strictPort: true,
    proxy: {
      '/api/v1': { target: api.origin, changeOrigin: true },
      '/dev-api': {
        target: api.origin,
        changeOrigin: true,
        rewrite: (path) => path.replace(/^\/dev-api/, '/api'),
      },
    },
  },
})
server.printUrls()
