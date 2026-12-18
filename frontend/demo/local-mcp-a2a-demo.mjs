#!/usr/bin/env node
/**
 * SpecFerry 本地 MCP + A2A 演示服务（零依赖，仅 Node 内置模块）
 *
 * 启动：
 *   pnpm demo:mcp-a2a        （推荐与 pnpm dev 同时开）
 *   pnpm dev:demo            （一条命令同时启动 Vite 与演示服务）
 *   PORT=4000 node demo/local-mcp-a2a-demo.mjs
 *
 * 默认监听 http://127.0.0.1:39321：
 *   MCP（JSON 响应） : POST /mcp
 *   MCP（SSE 响应）  : POST /mcp-sse
 *   A2A Agent Card   : GET  /.well-known/agent-card.json
 *   A2A JSON-RPC     : POST /a2a
 *
 * 调试台用法：
 *   /api → 订单工具服务（MCP）→ 点「刷新」发现 5 个工具 → 点「调用」
 *   /api → 售后助手（A2A）→ Agent Card 页签拉取卡片；发送消息页签发消息
 *          消息包含「任务」/ task 时返回 Task（任务卡），包含「触发错误」时返回 JSON-RPC 错误
 */
import http from 'node:http'
import { randomUUID } from 'node:crypto'

const HOST = process.env.HOST || '127.0.0.1'
const PORT = Number(process.env.PORT || 39321)
const BASE = `http://${HOST === '0.0.0.0' ? '127.0.0.1' : HOST}:${PORT}`

const CORS = {
  'Access-Control-Allow-Origin': '*',
  'Access-Control-Allow-Methods': 'GET,POST,OPTIONS',
  'Access-Control-Allow-Headers':
    'content-type, accept, authorization, mcp-protocol-version, mcp-session-id, a2a-version, x-request-id',
  'Access-Control-Expose-Headers': 'mcp-session-id, content-type',
}

/** MCP 会话：sessionId → 协商后的 protocolVersion */
const mcpSessions = new Map()

let ticketSeq = 0
let taskSeq = 0
let replySeq = 0

function setCors(res) {
  for (const [k, v] of Object.entries(CORS)) res.setHeader(k, v)
}

function sendJson(res, status, payload, headers = {}) {
  setCors(res)
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', ...headers })
  res.end(JSON.stringify(payload))
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = []
    req.on('data', (c) => chunks.push(c))
    req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')))
    req.on('error', reject)
  })
}

function parseJson(raw) {
  if (!raw) return { ok: true, value: null }
  try {
    return { ok: true, value: JSON.parse(raw) }
  } catch {
    return { ok: false, value: null }
  }
}

/* ============================================================
 * MCP（Streamable HTTP）
 * ============================================================ */

function orderInfo(orderId) {
  const id = String(orderId || 'ORD-20261216-001')
  const seed = [...id].reduce((sum, ch) => sum + ch.charCodeAt(0), 0)
  const list = [
    { status: '待发货', message: '仓库已接单，等待出库' },
    { status: '已发货', message: '包裹已交给承运商' },
    { status: '配送中', message: '预计今天 18:00 前送达' },
    { status: '已完成', message: '订单已签收' },
  ]
  const pick = list[seed % list.length]
  return {
    orderId: id,
    status: pick.status,
    message: pick.message,
    amount: 100 + (seed % 900),
    currency: 'CNY',
    updatedAt: '2026-12-16T10:00:00+08:00',
  }
}

function mcpTools() {
  return [
    {
      name: 'find_order',
      description: '按订单号查询订单详情（本地演示）',
      inputSchema: {
        type: 'object',
        properties: { orderId: { type: 'string', description: '订单编号' } },
        required: ['orderId'],
        additionalProperties: false,
      },
    },
    {
      name: 'list_orders',
      description: '分页检索订单列表（本地演示）',
      inputSchema: {
        type: 'object',
        properties: { page: { type: 'integer', description: '页码，从 1 开始' } },
        required: ['page'],
        additionalProperties: false,
      },
    },
    {
      name: 'get_logistics',
      description: '查询订单物流轨迹（本地演示）',
      inputSchema: {
        type: 'object',
        properties: { orderId: { type: 'string', description: '订单编号' } },
        required: ['orderId'],
        additionalProperties: false,
      },
    },
    {
      name: 'create_ticket',
      description: '为订单创建售后工单（本地演示）',
      inputSchema: {
        type: 'object',
        properties: {
          orderId: { type: 'string', description: '订单编号' },
          reason: { type: 'string', description: '售后原因' },
        },
        required: ['orderId', 'reason'],
        additionalProperties: false,
      },
    },
    {
      name: 'broken_tool',
      description: '总是返回 result.isError = true，用于验证业务失败展示（本地演示）',
      inputSchema: { type: 'object', properties: {}, additionalProperties: false },
    },
  ]
}

function callMcpTool(name, args) {
  if (name === 'broken_tool') {
    return {
      isError: true,
      content: [{ type: 'text', text: '演示工具业务失败（result.isError = true）' }],
    }
  }
  if (name === 'find_order') {
    const info = orderInfo(args?.orderId)
    return { content: [{ type: 'text', text: JSON.stringify(info, null, 2) }] }
  }
  if (name === 'list_orders') {
    const page = Number(args?.page) > 0 ? Number(args.page) : 1
    const items = Array.from({ length: 3 }, (_, i) => {
      const info = orderInfo(`ORD-20261216-00${(page - 1) * 3 + i + 1}`)
      return { orderId: info.orderId, status: info.status, amount: info.amount }
    })
    return {
      content: [
        { type: 'text', text: JSON.stringify({ page, pageSize: 3, total: 12, items }, null, 2) },
      ],
    }
  }
  if (name === 'get_logistics') {
    const id = String(args?.orderId || 'ORD-20261216-001')
    const traces = [
      { time: '2026-12-15 09:10', node: '上海分拨中心', action: '已揽收' },
      { time: '2026-12-15 21:30', node: '苏州转运中心', action: '运输中' },
      { time: '2026-12-16 08:05', node: '本地配送站', action: '派送中' },
    ]
    return {
      content: [{ type: 'text', text: JSON.stringify({ orderId: id, traces }, null, 2) }],
    }
  }
  if (name === 'create_ticket') {
    ticketSeq += 1
    const ticket = {
      ticketId: `TK-${String(ticketSeq).padStart(4, '0')}`,
      orderId: String(args?.orderId || '未知订单'),
      reason: String(args?.reason || '未填写原因'),
      status: '已受理',
      createdAt: new Date().toISOString(),
    }
    return { content: [{ type: 'text', text: JSON.stringify(ticket, null, 2) }] }
  }
  return null
}

async function handleMcp(req, res, path, raw) {
  const isSse = path === '/mcp-sse'
  const body = parseJson(raw)
  if (!body.ok || !body.value || body.value.jsonrpc !== '2.0' || typeof body.value.method !== 'string') {
    return sendJson(res, 400, { error: '非法 MCP 请求：需要 JSON-RPC 2.0 请求体' })
  }
  const { id, method, params } = body.value

  const reply = (payload, extra = {}) => {
    if (!isSse) return sendJson(res, 200, payload, extra)
    setCors(res)
    res.writeHead(200, {
      'Content-Type': 'text/event-stream; charset=utf-8',
      'Cache-Control': 'no-cache',
      Connection: 'keep-alive',
      ...extra,
    })
    // 演示 SSE 响应：注释心跳 + 一条通知 + 本次请求的响应帧
    res.write(': heartbeat\n\n')
    const note = { jsonrpc: '2.0', method: 'notifications/progress', params: { progress: 100 } }
    res.write(`event: message\ndata: ${JSON.stringify(note)}\n\n`)
    res.write(`event: message\ndata: ${JSON.stringify(payload)}\n\n`)
    res.end()
  }

  console.log(`[MCP] ${method}${params?.name ? ' → ' + params.name : ''}`)

  if (method === 'initialize') {
    const requested =
      typeof params?.protocolVersion === 'string' ? params.protocolVersion : '2025-06-18'
    const sessionId = randomUUID()
    mcpSessions.set(sessionId, requested)
    return reply(
      {
        jsonrpc: '2.0',
        id,
        result: {
          protocolVersion: requested,
          capabilities: { tools: { listChanged: false } },
          serverInfo: { name: 'specferry-local-demo-mcp', version: '1.0.0' },
          instructions: 'SpecFerry 本地演示 MCP 服务：提供订单查询、物流轨迹、售后工单等演示工具',
        },
      },
      { 'Mcp-Session-Id': sessionId },
    )
  }

  if (method.startsWith('notifications/')) {
    setCors(res)
    res.writeHead(202)
    res.end()
    return
  }

  // 除 initialize 外，后续请求必须携带有效会话与协商版本（贴近真实 Streamable HTTP）
  const sessionId = req.headers['mcp-session-id']
  const version = req.headers['mcp-protocol-version']
  if (!sessionId || !mcpSessions.has(sessionId)) {
    return sendJson(res, 400, { error: '缺少或无效的 Mcp-Session-Id：请先发送 initialize' })
  }
  const negotiated = mcpSessions.get(sessionId)
  if (version !== negotiated) {
    return sendJson(res, 400, { error: `Mcp-Protocol-Version 应为 ${negotiated}` })
  }

  if (method === 'ping') return reply({ jsonrpc: '2.0', id, result: {} })

  if (method === 'tools/list') {
    return reply({ jsonrpc: '2.0', id, result: { tools: mcpTools() } })
  }

  if (method === 'tools/call') {
    const name = params?.name
    const tool = mcpTools().find((t) => t.name === name)
    if (!tool) {
      return reply({
        jsonrpc: '2.0',
        id,
        error: { code: -32602, message: `未知工具：${String(name)}` },
      })
    }
    const result = callMcpTool(name, params?.arguments ?? {})
    return reply({ jsonrpc: '2.0', id, result })
  }

  return reply({
    jsonrpc: '2.0',
    id,
    error: { code: -32601, message: `Method not found: ${method}` },
  })
}

/* ============================================================
 * A2A（Agent Card + JSON-RPC message/send）
 * ============================================================ */

function agentCard() {
  const iface = { url: `${BASE}/a2a`, protocolBinding: 'JSONRPC', protocolVersion: '1.0' }
  return {
    name: '本地演示售后助手',
    description: 'SpecFerry 本地演示 A2A Agent：回复订单进度；消息含“任务”返回 Task（任务卡）',
    protocolVersion: '1.0',
    version: '1.0.0',
    url: `${BASE}/a2a`,
    supportedInterfaces: [iface],
    provider: { organization: 'SpecFerry Demo', url: BASE },
    capabilities: { streaming: false, pushNotifications: false },
    defaultInputModes: ['text/plain'],
    defaultOutputModes: ['text/plain'],
    skills: [
      {
        id: 'query-progress',
        name: '查询售后进度',
        description: '识别消息中的 ORD-xxx 订单号并返回进度；消息包含“任务”/task 时返回 Task',
        tags: ['after-sales', 'demo'],
        examples: ['查询售后进度 · ORD-20261216-001', '创建一个售后任务'],
      },
      {
        id: 'create-ticket',
        name: '创建售后工单',
        description: '演示技能目录条目（实际处理仍走 message/send）',
        tags: ['after-sales', 'demo'],
        examples: ['为 ORD-20261216-001 创建工单：包装破损'],
      },
    ],
  }
}

async function handleA2a(req, res, raw) {
  const parsed = parseJson(raw)
  const body = parsed.ok ? parsed.value : null
  if (!parsed.ok || !body || body.jsonrpc !== '2.0' || typeof body.method !== 'string') {
    return sendJson(res, 400, { error: '非法 A2A 请求：需要 JSON-RPC 2.0 请求体' })
  }
  const { id = null, method, params } = body
  console.log(`[A2A] ${method}`)

  if (method !== 'message/send') {
    return sendJson(res, 200, {
      jsonrpc: '2.0',
      id,
      error: { code: -32601, message: `未实现的方法：${method}（本地演示仅支持 message/send）` },
    })
  }

  const message = params?.message
  const parts = Array.isArray(message?.parts) ? message.parts : []
  const text = parts
    .filter((p) => p && p.kind === 'text' && typeof p.text === 'string')
    .map((p) => p.text)
    .join('\n')
    .trim()
  if (!text) {
    return sendJson(res, 200, {
      jsonrpc: '2.0',
      id,
      error: { code: -32602, message: 'message.parts 缺少 text 内容' },
    })
  }

  // 演示错误分支：便于验证调试台的协议错误展示
  if (/触发错误/.test(text)) {
    return sendJson(res, 200, {
      jsonrpc: '2.0',
      id,
      error: { code: -32602, message: '演示错误：收到“触发错误”关键词' },
    })
  }

  // 含“任务”/task → 返回 Task（任务卡）
  if (/任务|task/i.test(text)) {
    taskSeq += 1
    return sendJson(res, 200, {
      jsonrpc: '2.0',
      id,
      result: {
        id: `task-${String(taskSeq).padStart(3, '0')}`,
        contextId: typeof message?.contextId === 'string' ? message.contextId : `ctx-${taskSeq}`,
        status: {
          state: 'working',
          timestamp: new Date().toISOString(),
          message: {
            role: 'agent',
            kind: 'message',
            messageId: `task-msg-${taskSeq}`,
            parts: [
              {
                kind: 'text',
                text: '已创建后台任务（本地演示服务不会真正异步推进，状态保持 working）',
              },
            ],
          },
        },
        artifacts: [],
      },
    })
  }

  // 默认返回 Message（即时回复）
  replySeq += 1
  const orderId = text.match(/ORD-[A-Z0-9-]+/i)?.[0]
  const replyText = orderId
    ? `订单 ${orderId} 当前状态：${orderInfo(orderId).status}，${orderInfo(orderId).message}（本地 A2A 演示回复）`
    : `已收到：${text}。这是 SpecFerry 本地 A2A 演示助手的回复；发送包含“任务”的消息可体验 Task 响应。`
  return sendJson(res, 200, {
    jsonrpc: '2.0',
    id,
    result: {
      role: 'agent',
      kind: 'message',
      messageId: `msg-${String(replySeq).padStart(3, '0')}`,
      contextId: typeof message?.contextId === 'string' ? message.contextId : 'ctx-demo',
      parts: [{ kind: 'text', text: replyText }],
    },
  })
}

/* ============================================================
 * HTTP 路由
 * ============================================================ */

function landingPage() {
  return `<!doctype html>
<html lang="zh-CN">
<head><meta charset="utf-8"><title>SpecFerry 本地 MCP + A2A 演示服务</title></head>
<body style="font-family:system-ui,sans-serif;max-width:760px;margin:40px auto;line-height:1.8">
  <h1>SpecFerry 本地 MCP + A2A 演示服务</h1>
  <p>把下面地址填到调试台 <code>/api</code> 的「订单工具服务（MCP）」「售后助手（A2A）」即可直接测试：</p>
  <ul>
    <li>MCP（JSON 响应）：<code>${BASE}/mcp</code></li>
    <li>MCP（SSE 响应）：<code>${BASE}/mcp-sse</code></li>
    <li>A2A Agent Card：<code>${BASE}/.well-known/agent-card.json</code></li>
    <li>A2A JSON-RPC：<code>${BASE}/a2a</code></li>
  </ul>
  <p>MCP 发现 5 个工具；A2A 消息含「任务」/task 返回 Task，含「触发错误」返回 JSON-RPC 错误。</p>
</body>
</html>`
}

const server = http.createServer(async (req, res) => {
  try {
    const url = new URL(req.url ?? '/', 'http://localhost')
    const path = url.pathname
    if (req.method === 'OPTIONS') {
      setCors(res)
      res.writeHead(204)
      res.end()
      return
    }
    if (req.method === 'GET' && path === '/') {
      setCors(res)
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' })
      res.end(landingPage())
      return
    }
    if (req.method === 'GET' && path === '/health') {
      sendJson(res, 200, { ok: true, service: 'specferry-local-mcp-a2a-demo' })
      return
    }
    if (req.method === 'GET' && path === '/.well-known/agent-card.json') {
      sendJson(res, 200, agentCard())
      return
    }
    if (req.method === 'POST' && (path === '/mcp' || path === '/mcp-sse')) {
      return handleMcp(req, res, path, await readBody(req))
    }
    if (req.method === 'POST' && path === '/a2a') {
      return handleA2a(req, res, await readBody(req))
    }
    if (req.method === 'GET' && path === '/a2a') {
      sendJson(res, 405, {
        error: 'A2A RPC 端点需要 POST JSON-RPC message/send；Agent Card 在 /.well-known/agent-card.json',
      })
      return
    }
    sendJson(res, 404, { error: `未找到路由：${req.method} ${path}` })
  } catch (err) {
    sendJson(res, 500, { error: err instanceof Error ? err.message : String(err) })
  }
})

server.on('error', (err) => {
  if (err && err.code === 'EADDRINUSE') {
    console.error(
      `端口 ${PORT} 已被占用：请换一个端口，例如  PORT=4000 pnpm demo:mcp-a2a（并同步修改接口地址）`,
    )
  } else {
    console.error('本地演示服务启动失败：', err)
  }
  process.exit(1)
})

server.listen(PORT, HOST, () => {
  console.log('SpecFerry 本地 MCP + A2A 演示服务已启动')
  console.log(`  首页（用法说明） : ${BASE}/`)
  console.log(`  MCP（JSON 响应） : ${BASE}/mcp`)
  console.log(`  MCP（SSE 响应）  : ${BASE}/mcp-sse`)
  console.log(`  A2A Agent Card   : ${BASE}/.well-known/agent-card.json`)
  console.log(`  A2A JSON-RPC     : ${BASE}/a2a`)
  console.log('')
  console.log('调试台 /api：')
  console.log('  · 订单工具服务（MCP）：点「刷新」发现 5 个工具 → 选工具 → 点「调用」')
  console.log('  · 售后助手（A2A）：Agent Card 页签拉取卡片；发送消息页签发消息')
  console.log('     消息包含「任务」/task 返回 Task（任务卡），包含「触发错误」返回 JSON-RPC 错误')
  console.log('按 Ctrl+C 停止')
})
