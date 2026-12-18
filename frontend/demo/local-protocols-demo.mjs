#!/usr/bin/env node
/**
 * SpecFerry 新协议演示服务（TCP / Dubbo Telnet / gRPC / Socket.IO）
 *
 * 启动：
 *   pnpm demo:protocols
 *   BASE_PORT=41001 node demo/local-protocols-demo.mjs
 *
 * 监听（BASE_PORT 起，依次 +1）：
 *   TCP       : 127.0.0.1:41001  原始 TCP 行回显（调试台「TCP（Socket）」条目，text 编码）
 *   Dubbo     : 127.0.0.1:41002  Dubbo 2.x Telnet 仿真（`ls` / `invoke 全限定服务名.方法(JSON参数数组)`）
 *   gRPC      : 127.0.0.1:41003  @grpc/grpc-js 服务（Proto 见同目录 protocols-demo.proto）
 *   Socket.IO : 127.0.0.1:41004  socket.io 服务（websocket 传输；连接即发 welcome，3s 周期 tick）
 *
 * 调试台用法（桌面端「本地 Agent」执行位置）：
 *   TCP       : 新建 TCP → tcp://127.0.0.1:41001 → 消息发任意文本 → 收到 echo 回显
 *   Dubbo     : 新建 Dubbo → dubbo://127.0.0.1:41002 → 「服务列表」发 ls；
 *               消息编辑器填参数数组（如 ["契舟"]）→ invoke com.demo.OrderService.getOrder
 *   gRPC      : 新建 gRPC → 127.0.0.1:41003 → Proto 定义粘贴 demo/protocols-demo.proto
 *               → 服务 specferry.demo.Greeter / 方法 SayHello，消息 {"name":"契舟"}
 *   Socket.IO : 新建 Socket.IO → http://127.0.0.1:41004 → 连接后收 welcome / tick，
 *               消息页发任意文本（事件 message）→ 收到 reply 回显
 *   Webhook   : 入站协议，无需本服务 —— 桌面端「入站请求」页签启动监听后，用
 *               curl -X POST http://127.0.0.1:4010/<监听路径> -d '{"status":"paid"}' 触发命中
 */
import net from 'node:net'
import http from 'node:http'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import grpc from '@grpc/grpc-js'
import protoLoader from '@grpc/proto-loader'
import { Server as SioServer } from 'socket.io'

const HOST = process.env.HOST || '127.0.0.1'
const BASE_PORT = Number(process.env.BASE_PORT || 41001)
const TCP_PORT = Number(process.env.TCP_PORT || BASE_PORT)
const DUBBO_PORT = Number(process.env.DUBBO_PORT || BASE_PORT + 1)
const GRPC_PORT = Number(process.env.GRPC_PORT || BASE_PORT + 2)
const SIO_PORT = Number(process.env.SIO_PORT || BASE_PORT + 3)

const log = (...a) => console.log('[protocols-demo]', ...a)

/* ---------- TCP 行回显 ---------- */
const tcpServer = net.createServer((sock) => {
  log('TCP 连接进入', sock.remoteAddress)
  sock.setEncoding('utf8')
  sock.write('SpecFerry TCP echo 服务已连接（发任意文本即回显）\n')
  sock.on('data', (chunk) => {
    for (const line of String(chunk).split(/\r?\n/)) {
      if (line.trim()) sock.write(`echo: ${line}\n`)
    }
  })
  sock.on('error', () => {})
})

/* ---------- Dubbo 2.x Telnet 仿真 ---------- */
const DUBBO_SERVICES = {
  'com.demo.OrderService': {
    methods: {
      getOrder(args) {
        const id = args?.[0] ?? '0'
        return {
          id,
          status: 'PAID',
          amount: 199.0,
          buyer: '契舟演示用户',
          createdAt: new Date().toISOString(),
        }
      },
      createOrder(args) {
        const name = args?.[0]?.name ?? args?.[0] ?? '未命名'
        return { id: 'SO-' + Math.floor(Math.random() * 9000 + 1000), name, ok: true }
      },
    },
  },
  'com.demo.UserService': {
    methods: {
      getUser(args) {
        const uid = args?.[0] ?? '0'
        return { id: uid, name: '林舟', roles: ['admin', 'tester'] }
      },
    },
  },
}

function dubboHandle(command) {
  const line = command.replace(/\r?\n/g, '').trim()
  if (!line) return null
  if (line === 'ls' || line === 'ls -d') {
    const rows = Object.keys(DUBBO_SERVICES).map(
      (svc) => `Provider\t${svc}\t${Object.keys(DUBBO_SERVICES[svc].methods).join(', ')}`,
    )
    return rows.join('\n') + '\n'
  }
  if (line.startsWith('invoke ')) {
    const m = line.slice(7).match(/^([\w.$]+)\.(\w+)\((.*)\)\s*$/)
    if (!m) return 'Illegal request: 需要形如 invoke com.demo.OrderService.getOrder(["SO-1"])\n'
    const [, svcName, methodName, argText] = m
    const svc = DUBBO_SERVICES[svcName]
    if (!svc) return `Illegal request: 服务不存在 ${svcName}（可用：${Object.keys(DUBBO_SERVICES).join(', ')}）\n`
    const method = svc.methods[methodName]
    if (!method) return `Illegal request: 方法不存在 ${svcName}.${methodName}\n`
    let args = []
    try {
      args = argText.trim() ? JSON.parse(argText) : []
    } catch {
      return `Illegal request: 参数不是合法 JSON：${argText}\n`
    }
    let result
    try {
      result = method(args)
    } catch (err) {
      return `Server error: ${err?.message ?? String(err)}\n`
    }
    return `{"result":${JSON.stringify(result)},"elapsed":${Math.floor(Math.random() * 12 + 3)}}\n`
  }
  return `Unsupported command: ${line.split(/\s+/)[0]}（支持 ls / invoke）\n`
}

const dubboServer = net.createServer((sock) => {
  log('Dubbo Telnet 连接进入', sock.remoteAddress)
  sock.setEncoding('utf8')
  let buf = ''
  sock.on('data', (chunk) => {
    buf += chunk
    // Dubbo telnet 按整行命令处理（\n 结束即执行）
    let idx
    while ((idx = buf.indexOf('\n')) >= 0) {
      const command = buf.slice(0, idx + 1)
      buf = buf.slice(idx + 1)
      const reply = dubboHandle(command)
      if (reply) sock.write(reply)
    }
  })
  sock.on('error', () => {})
})

/* ---------- gRPC（@grpc/grpc-js） ---------- */
function startGrpc() {
  const protoPath = path.join(path.dirname(fileURLToPath(import.meta.url)), 'protocols-demo.proto')
  protoLoader
    .load(protoPath, { keepCase: false, longs: String, defaults: true, oneofs: true })
    .then((def) => {
      const pkg = grpc.loadPackageDefinition(def)
      const Greeter = pkg.specferry?.demo?.Greeter
      if (!Greeter) throw new Error('proto 加载失败：未找到 specferry.demo.Greeter')
      const server = new grpc.Server()
      server.addService(Greeter.service, {
        SayHello(call, cb) {
          const name = call.request.name || 'world'
          cb(null, {
            message: `你好，${name}（lang=${call.request.lang || 'zh'}）· 来自 SpecFerry gRPC 演示`,
            at: Date.now(),
          })
        },
        StreamGreetings(call) {
          const name = call.request.name || 'world'
          let n = 0
          const timer = setInterval(() => {
            n += 1
            call.write({ message: `第 ${n}/3 条问候：你好，${name}`, at: Date.now() })
            if (n >= 3) {
              clearInterval(timer)
              call.end()
            }
          }, 500)
          call.on('cancelled', () => clearInterval(timer))
        },
      })
      server.bindAsync(`${HOST}:${GRPC_PORT}`, grpc.ServerCredentials.createInsecure(), (err) => {
        if (err) {
          log('gRPC 启动失败：', err.message)
          return
        }
        log(`gRPC        listening on ${HOST}:${GRPC_PORT}  (specferry.demo.Greeter: SayHello / StreamGreetings)`)
      })
    })
    .catch((err) => log('gRPC 启动失败：', err?.message ?? String(err)))
}

/* ---------- Socket.IO ---------- */
const sioHttp = http.createServer((req, res) => {
  res.writeHead(200, { 'Content-Type': 'text/plain; charset=utf-8' })
  res.end('SpecFerry Socket.IO demo. Connect with socket.io-client (path /socket.io).')
})
const sio = new SioServer(sioHttp, { path: '/socket.io', cors: { origin: '*' } })
sio.on('connection', (sock) => {
  log('Socket.IO 连接进入', sock.id)
  sock.emit('welcome', { room: 'specferry-demo', hint: '发任意文本（事件 message）会收到 reply 回显' })
  const tick = setInterval(() => sock.emit('tick', { at: Date.now(), seq: Math.random().toString(36).slice(2, 7) }), 3000)
  sock.on('message', (payload) => {
    sock.emit('reply', { echo: payload, at: Date.now() })
  })
  sock.on('disconnect', () => clearInterval(tick))
})

/* ---------- 启动汇总 ---------- */
tcpServer.listen(TCP_PORT, HOST, () => log(`TCP         listening on ${HOST}:${TCP_PORT}  (行回显：发任意文本 → echo)`) )
dubboServer.listen(DUBBO_PORT, HOST, () => log(`Dubbo       listening on ${HOST}:${DUBBO_PORT}  (Telnet：ls / invoke com.demo.*.方法(参数JSON))`))
sioHttp.listen(SIO_PORT, HOST, () => log(`Socket.IO   listening on ${HOST}:${SIO_PORT}  (path /socket.io：welcome / tick / reply)`))
startGrpc()

function bye() {
  tcpServer.close()
  dubboServer.close()
  sio.close()
  sioHttp.close()
  process.exit(0)
}
process.on('SIGINT', bye)
process.on('SIGTERM', bye)
