import { fileURLToPath, URL } from 'node:url'
import { createRequire } from 'node:module'
import http from 'node:http'
import https from 'node:https'
import type { IncomingMessage, ServerResponse } from 'node:http'

import { defineConfig, loadEnv, type Plugin } from 'vite'
import vue from '@vitejs/plugin-vue'
import vueDevTools from 'vite-plugin-vue-devtools'

const localBrand = createRequire(import.meta.url)('./electron/brand.cjs') as
  | {
      name: string
      renderer: { name: string; fullName?: string; logo: string; theme?: Record<string, string> }
    }
  | null

function branding(): Plugin {
  return {
    name: 'product-brand',
    transformIndexHtml: {
      order: 'pre',
      handler(html) {
        if (!localBrand) return html
        const { renderer } = localBrand
        return html
          .replace('契舟 SpecFerry · 工作台', (renderer.fullName ?? renderer.name) + ' · 工作台')
          .replace('/favicon.ico', renderer.logo)
      },
    },
  }
}

// apps:server 本地联调地址（显式 IPv4 回环，服务端默认只监听 127.0.0.1）
function serverOrigin(mode: string) {
  const env = loadEnv(mode, process.cwd(), 'SPECFERRY_DEV_SERVER')
  return process.env.SPECFERRY_DEV_SERVER || env.SPECFERRY_DEV_SERVER || 'http://127.0.0.1:8080'
}

/** 逐跳头：代理转发时不能原样透传，由本端连接重新生成 */
const HOP_BY_HOP = new Set([
  'connection',
  'keep-alive',
  'proxy-authenticate',
  'proxy-authorization',
  'te',
  'trailer',
  'transfer-encoding',
  'upgrade',
])

/**
 * 开发态调试代理（仅 dev / preview server 挂载，构建产物不包含）。
 * 调试台在浏览器里直连目标接口会被 CORS 拦截；这里由 Vite 同源接收请求
 * （/__dev-proxy?url=目标地址），在 Node 侧转发到真实目标并流式回传响应，
 * 从而在开发环境绕过浏览器跨域限制。生产环境仍遵循 docs/02：显式执行端 + 本地 Agent。
 */
function devProxyPlugin(): Plugin {
  const handler = (req: IncomingMessage, res: ServerResponse): void => {
    const reqUrl = new URL(req.url ?? '/', 'http://localhost')
    const rawTarget = reqUrl.searchParams.get('url')
    let target: URL
    try {
      target = new URL(rawTarget ?? '')
    } catch {
      res.writeHead(400, { 'Content-Type': 'text/plain; charset=utf-8' })
      res.end('开发代理缺少合法的目标地址（url 查询参数）')
      return
    }
    if (target.protocol !== 'http:' && target.protocol !== 'https:') {
      res.writeHead(400, { 'Content-Type': 'text/plain; charset=utf-8' })
      res.end(`开发代理仅支持 http/https 目标，收到 ${target.protocol}`)
      return
    }

    const headers: Record<string, string | string[] | undefined> = {}
    for (const [k, v] of Object.entries(req.headers)) {
      const lk = k.toLowerCase()
      // 去掉浏览器来源与逐跳头，Host 改写成目标主机；去掉 Accept-Encoding 避免压缩流被中间层误解
      if (HOP_BY_HOP.has(lk) || lk === 'host' || lk === 'origin' || lk === 'referer') continue
      if (lk === 'accept-encoding') continue
      headers[k] = v
    }
    headers.host = target.host

    const client = target.protocol === 'https:' ? https : http
    const upstream = client.request(target, { method: req.method, headers }, (upRes) => {
      const outHeaders: http.OutgoingHttpHeaders = {}
      for (const [k, v] of Object.entries(upRes.headers)) {
        if (v === undefined || HOP_BY_HOP.has(k.toLowerCase())) continue
        outHeaders[k] = v
      }
      res.writeHead(upRes.statusCode ?? 502, upRes.statusMessage, outHeaders)
      // SSE / 流式响应：先刷出响应头，后续按块直通
      res.flushHeaders()
      upRes.pipe(res)
      upRes.on('error', () => res.destroy())
    })

    upstream.on('error', (err) => {
      const detail = (err as NodeJS.ErrnoException).code ?? err.message
      const message = `开发代理无法连接目标 ${target.origin}：${detail}（开发代理仅转发请求，不影响目标服务本身）`
      if (res.headersSent) {
        res.destroy()
        return
      }
      res.writeHead(502, {
        'Content-Type': 'text/plain; charset=utf-8',
        'X-Dev-Proxy-Error': '1',
      })
      res.end(message)
    })

    // 浏览器取消请求 / 超时：同步中止上游连接
    res.on('close', () => {
      if (!res.writableEnded) upstream.destroy()
    })
    req.on('aborted', () => upstream.destroy())

    req.pipe(upstream)
  }

  return {
    name: 'specferry-dev-proxy',
    configureServer(server) {
      server.middlewares.use('/__dev-proxy', handler)
    },
    configurePreviewServer(server) {
      server.middlewares.use('/__dev-proxy', handler)
    },
  }
}

/**
 * F16 构建拆包：把体积大且复用面不同的依赖拆到独立 chunk，避免首屏入口与
 * AuthConfigFields 共享 chunk 吞下 CodeMirror / 格式转换 / 协议执行器。
 * - CodeMirror 核心与各语言包独立（语言包后续可由编辑器侧改为动态 import 按需加载）
 * - 认证算法/表单、格式转换、协议执行器、存储、mocks 各自成组
 * - vue/router/pinia 运行时单独缓存
 */
function manualChunks(id: string): string | undefined {
  const norm = id.replace(/\\/g, '/')
  if (norm.includes('/node_modules/')) {
    if (norm.includes('/node_modules/@codemirror/lang-')) {
      const hit = /@codemirror\/lang-([a-z0-9-]+)/.exec(norm)
      return `cm-lang-${hit?.[1] ?? 'misc'}`
    }
    if (
      norm.includes('/node_modules/@codemirror/') ||
      norm.includes('/node_modules/@lezer/') ||
      norm.includes('/node_modules/codemirror/') ||
      norm.includes('/node_modules/style-mod/') ||
      norm.includes('/node_modules/crelt/') ||
      norm.includes('/node_modules/@marijn/')
    )
      return 'codemirror'
    if (
      norm.includes('/node_modules/vue/') ||
      norm.includes('/node_modules/vue-router/') ||
      norm.includes('/node_modules/pinia/') ||
      norm.includes('/node_modules/@vue/') ||
      norm.includes('/node_modules/@vueuse/')
    )
      return 'vue-vendor'
    return 'vendor'
  }
  if (!norm.includes('/src/')) return undefined
  if (norm.includes('/src/formats/')) return 'formats'
  if (
    norm.includes('/src/utils/authCrypto.ts') ||
    norm.includes('/src/components/domain/AuthConfigFields.vue')
  )
    return 'auth'
  if (norm.includes('/src/exec/')) {
    if (norm.endsWith('/src/exec/sio.ts')) return 'exec-sio'
    if (norm.endsWith('/src/exec/mcp.ts')) return 'exec-mcp'
    if (norm.endsWith('/src/exec/a2a.ts')) return 'exec-a2a'
    if (norm.endsWith('/src/exec/ws.ts')) return 'exec-ws'
    if (norm.endsWith('/src/exec/sse.ts')) return 'exec-sse'
    return 'exec'
  }
  if (norm.includes('/src/scripts/')) return 'scripts'
  if (norm.includes('/src/storage/')) return 'storage'
  if (norm.includes('/src/mocks/')) return 'mocks'
  return undefined
}

// https://vite.dev/config/
export default defineConfig(({ mode }) => ({
  // D05：相对路径基址。构建产物需支持双击 index.html（file: 协议）与桌面壳加载，
  // 绝对路径 /assets/... 在这两类场景下都会 404，故统一用 ./ 相对引用。
  base: './',
  define: {
    'import.meta.env.VITE_PRODUCT_BRAND': JSON.stringify(localBrand?.renderer ?? null),
  },
  plugins: [
    branding(),
    vue(),
    vueDevTools(),
    devProxyPlugin(),
  ],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  css: {
    preprocessorOptions: {
      less: {
        javascriptEnabled: true,
      },
    },
  },
  build: {
    rolldownOptions: {
      output: {
        manualChunks,
      },
    },
  },
  preview: { port: localBrand ? 4273 : 4173 },
  server: {
    port: localBrand ? 5273 : 5173,
    proxy: {
      // 开发态代理前缀 /dev-api（.env.development 的 VITE_API_BASE_URL），
      // 与前端 SPA 路由 /api（接口页）区分，避免页面请求被误转发到后端；
      // 转发到服务端 /api 前缀（调用端统一传 /v1/...）。
      '/dev-api': {
        target: serverOrigin(mode),
        changeOrigin: true,
        rewrite: (path) => path.replace(/^\/dev-api(?=\/|$)/, '/api'),
      },
    },
  },
}))
