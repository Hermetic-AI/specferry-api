#!/usr/bin/env node
/**
 * 从 branding.local/logo.svg（或 logo.png）生成 Windows 图标 branding.local/icon.ico。
 * 用 Electron 离屏渲染把标志栅格化为 16–256 共 7 个尺寸的 PNG 帧，不依赖额外图像库。
 * 用法（frontend 目录，需先放入 logo）：pnpm brand:icon
 */
import electron from 'electron'
import { existsSync, readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'

const { app, BrowserWindow } = electron
const dir = join(import.meta.dirname, '..', 'branding.local')
const sizes = [16, 24, 32, 48, 64, 128, 256]

/** 把标志铺满正方形画布后截取离屏帧 */
async function render(source) {
  const image =
    'data:image/' +
    (source.endsWith('.svg') ? 'svg+xml' : 'png') +
    ';base64,' +
    readFileSync(source).toString('base64')
  const page =
    'data:text/html,' +
    encodeURIComponent(
      `<!doctype html><body style="margin:0;background:transparent">` +
        `<img style="display:block;width:100vw;height:100vh;object-fit:contain" src="${image}">`,
    )
  const win = new BrowserWindow({
    show: false,
    width: 256,
    height: 256,
    backgroundColor: '#00000000',
    webPreferences: { offscreen: true },
  })
  try {
    await win.webContents.loadURL(page)
    await win.webContents.executeJavaScript('document.images[0].decode()')
    // 等待图片绘制进离屏帧后再截取
    await new Promise((resolve) => setTimeout(resolve, 300))
    return await win.webContents.capturePage()
  } finally {
    win.destroy()
  }
}

function ico(frames) {
  const header = Buffer.alloc(6 + 16 * frames.length)
  header.writeUInt16LE(1, 2)
  header.writeUInt16LE(frames.length, 4)
  let offset = header.length
  frames.forEach((png, i) => {
    const entry = 6 + 16 * i
    header[entry] = sizes[i] % 256
    header[entry + 1] = sizes[i] % 256
    header.writeUInt16LE(1, entry + 4)
    header.writeUInt16LE(32, entry + 6)
    header.writeUInt32LE(png.length, entry + 8)
    header.writeUInt32LE(offset, entry + 12)
    offset += png.length
  })
  return Buffer.concat([header, ...frames])
}

const source = ['logo.svg', 'logo.png'].map((name) => join(dir, name)).find(existsSync)
app
  .whenReady()
  .then(async () => {
    if (!source) throw new Error('缺少 branding.local/logo.svg 或 logo.png')
    const shot = await render(source)
    const frames = sizes.map((size) => shot.resize({ width: size, height: size, quality: 'best' }).toPNG())
    const target = join(dir, 'icon.ico')
    writeFileSync(target, ico(frames))
    console.log(`已生成 ${target}（${sizes.join(' / ')} 像素，共 ${frames.length} 帧）`)
    app.exit(0)
  })
  .catch((error) => {
    console.error(error instanceof Error ? error.message : error)
    app.exit(1)
  })
// 渲染环境异常时不要无限等待
setTimeout(() => {
  console.error('标志渲染超时')
  app.exit(1)
}, 20000).unref()
