const crypto = require('node:crypto')
const fs = require('node:fs')
const fsp = fs.promises
const path = require('node:path')

// 所有目录授权仍由主进程统一管理。注入 IPC 与窗口依赖，文件读写可独立测试。
module.exports = function registerWorkspace({
  ipcMain, dialog, shell, getWindow,
  MANIFEST_NAMES, MAX_WORKSPACE_FILE_BYTES, WORKSPACE_BACKUP_DIR,
  assertAuthorizedRoot, authorizeWorkspaceRoot, authorizedRoots, canonicalKey,
  isManagedPath, isPathInside, isTempOrSwapSegment, jsonParseErrorInfo,
  markUserChosenSavePath, readJsonSync, resolveAuthorizedExistingPath,
  resolveManagedFilePath, sendToWindow, sha256Hex, userDataFile, writeJsonSync,
}) {
  const RECENT_FILE = () => userDataFile('recent-workspaces.json')

  ipcMain.handle('workspace:openDirectory', async () => {
    const r = await dialog.showOpenDialog(getWindow(), {
      title: '打开工作区目录',
      properties: ['openDirectory', 'createDirectory'],
    })
    if (r.canceled || !r.filePaths[0]) return null
    try {
      return authorizeWorkspaceRoot(r.filePaths[0])
    } catch {
      return r.filePaths[0]
    }
  })

  ipcMain.handle('workspace:authorize', async (_evt, root) => {
    try {
      const normalized = authorizeWorkspaceRoot(root)
      return { ok: true, normalized }
    } catch (err) {
      return { ok: false, error: (err && err.message) || String(err) }
    }
  })

  ipcMain.handle('workspace:chooseSavePath', async (_evt, defaultName) => {
    const r = await dialog.showSaveDialog(getWindow(), {
      title: '保存文件',
      defaultPath: defaultName || 'specferry.json',
    })
    if (r.canceled || !r.filePath) return null
    markUserChosenSavePath(r.filePath)
    return r.filePath
  })

  async function listManagedRelativePaths(realRoot) {
    const out = []
    for (const m of MANIFEST_NAMES) {
      try {
        const st = await fsp.stat(resolveManagedFilePath(realRoot, m))
        if (st.isFile()) out.push(m)
      } catch {
        /* ignore */
      }
    }
    for (const dir of ['collections', 'environments']) {
      try {
        const ents = await fsp.readdir(path.join(realRoot, dir), { withFileTypes: true })
        for (const e of ents) {
          if (!e.isFile() && !e.isSymbolicLink()) continue
          if (!/\.json$/i.test(e.name)) continue
          const rel = dir + '/' + e.name
          if (isManagedPath(rel)) out.push(rel)
        }
      } catch {
        /* ignore */
      }
    }
    try {
      const ents = await fsp.readdir(realRoot, { withFileTypes: true })
      for (const e of ents) {
        if (!e.isFile() && !e.isSymbolicLink()) continue
        if (!/^environments.*\.json$/i.test(e.name)) continue
        if (isManagedPath(e.name)) out.push(e.name)
      }
    } catch {
      /* ignore */
    }
    return [...new Set(out)].sort()
  }

  async function readManagedWorkspace(realRoot) {
    const files = []
    const errors = []
    const digests = {}
    let manifest = null
    let manifestRel = null
    let unsupported = false
    let corrupt = false
    let tooLarge = false
    let unreadable = false

    let rootEntries
    try {
      rootEntries = await fsp.readdir(realRoot, { withFileTypes: true })
    } catch (err) {
      return {
        root: realRoot,
        manifest: null,
        files: [],
        status: 'unreadable',
        errors: ['无法读取工作区目录：' + ((err && err.message) || String(err))],
        digests: {},
      }
    }

    for (const m of MANIFEST_NAMES) {
      try {
        const full = resolveManagedFilePath(realRoot, m)
        const st = await fsp.stat(full)
        if (st.isFile()) {
          manifestRel = m
          break
        }
      } catch (err) {
        if (err && err.code !== 'ENOENT' && err.code !== 'ENOTDIR') {
          unreadable = true
          errors.push(`无法访问 ${m}：${(err && err.message) || String(err)}`)
          manifestRel = m
          break
        }
      }
    }

    const candidates = []
    if (manifestRel) candidates.push(manifestRel)
    for (const e of rootEntries) {
      if (!e.isFile() && !e.isSymbolicLink()) continue
      if (/^environments[^/]*\.json$/i.test(e.name) && isManagedPath(e.name)) candidates.push(e.name)
    }
    for (const dir of ['collections', 'environments']) {
      if (!rootEntries.some(e => e.name === dir && (e.isDirectory() || e.isSymbolicLink()))) continue
      try {
        const colEntries = await fsp.readdir(path.join(realRoot, dir), { withFileTypes: true })
        for (const e of colEntries) {
          if (!e.isFile() && !e.isSymbolicLink()) continue
          if (!/\.json$/i.test(e.name)) continue
          const rel = dir + '/' + e.name
          if (isManagedPath(rel)) candidates.push(rel)
        }
      } catch (err) {
        unreadable = true
        errors.push('无法读取 ' + dir + ' 目录：' + ((err && err.message) || String(err)))
      }
    }
    const uniqueCandidates = [...new Set(candidates)]

    const readManaged = async (rel) => {
      let full
      try {
        full = resolveManagedFilePath(realRoot, rel)
      } catch (err) {
        unreadable = true
        errors.push(`路径校验失败（${rel}）：${(err && err.message) || String(err)}`)
        return
      }
      let st
      try {
        st = await fsp.stat(full)
      } catch (err) {
        if (err && err.code === 'ENOENT') return
        unreadable = true
        errors.push(`无法读取 ${rel}：${(err && err.message) || String(err)}`)
        return
      }
      if (!st.isFile()) return
      if (st.size > MAX_WORKSPACE_FILE_BYTES) {
        tooLarge = true
        errors.push(`文件超过 2 MiB 上限：${rel}（${st.size} 字节）`)
        return
      }
      let buf
      try {
        buf = await fsp.readFile(full)
      } catch (err) {
        unreadable = true
        errors.push(`无法读取 ${rel}：${(err && err.message) || String(err)}`)
        return
      }
      digests[rel] = sha256Hex(buf)
      files.push({ path: rel, content: buf.toString('utf8') })
    }

    for (const rel of uniqueCandidates) await readManaged(rel)

    // JSON 校验
    for (const f of files) {
      if (!/\.json$/i.test(f.path)) continue
      try {
        JSON.parse(f.content)
      } catch (err) {
        corrupt = true
        errors.push(`${f.path}：JSON 解析失败：${jsonParseErrorInfo(err, f.content)}`)
      }
    }

    // 清单校验
    const manifestFile = manifestRel ? files.find((f) => f.path === manifestRel) : null
    if (manifestFile) {
      try {
        const parsed = JSON.parse(manifestFile.content)
        if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
          manifest = parsed
        } else {
          corrupt = true
          errors.push(`${manifestFile.path}：清单必须是 JSON 对象`)
        }
      } catch {
        /* 已在 JSON 校验阶段记录 */
      }
      if (manifest) {
        const schema = manifest.schema
        const version = manifest.version
        if (schema !== 'specferry.workspace') {
          unsupported = true
          errors.push(`${manifestFile.path}：不支持的清单 schema：${String(schema)}`)
        } else if (version !== 1 && version !== 2) {
          unsupported = true
          errors.push(`${manifestFile.path}：不支持的清单版本：${String(version)}（当前支持版本 1、2）`)
        } else {
          const colFiles = files.filter((f) => /^collections\/[^/]+\.json$/i.test(f.path))
          if (!colFiles.length) {
            corrupt = true
            errors.push('清单存在但缺少 collections/*.json 集合文件')
          } else {
            const ids = []
            if (Array.isArray(manifest.collections)) {
              for (const c of manifest.collections) {
                if (c && typeof c.id === 'string' && c.id) ids.push(c.id)
              }
            }
            if (typeof manifest.activeCollectionId === 'string' && manifest.activeCollectionId) {
              ids.push(manifest.activeCollectionId)
            }
            const missing = [...new Set(ids)].filter(
              (id) => !colFiles.some((f) => f.path.toLowerCase() === `collections/${id}.json`.toLowerCase()),
            )
            if (missing.length) {
              corrupt = true
              errors.push('清单引用的集合文件缺失：' + missing.map((id) => `collections/${id}.json`).join('、'))
            }
          }
        }
      }
    }

    let status
    if (unreadable) status = 'unreadable'
    else if (tooLarge) status = 'too-large'
    else if (unsupported) status = 'unsupported'
    else if (corrupt) status = 'corrupt'
    else if (!files.length) status = 'empty'
    else if (manifest) status = 'valid'
    else if (files.some((f) => /^collections\/[^/]+\.json$/i.test(f.path))) status = 'valid'
    else {
      status = 'corrupt'
      errors.push('工作区缺少清单（specferry.workspace.json）与集合文件（collections/*.json）')
    }

    return {
      root: realRoot,
      manifest,
      files,
      status,
      ...(errors.length ? { errors } : {}),
      digests,
    }
  }

  ipcMain.handle('workspace:load', async (_evt, root) => {
    if (!root) {
      return {
        root: '',
        manifest: null,
        files: [],
        status: 'unreadable',
        errors: ['缺少工作区路径'],
        digests: {},
      }
    }
    const realRoot = assertAuthorizedRoot(root)
    return await readManagedWorkspace(realRoot)
  })

  async function atomicWriteFile(fullPath, buf) {
    const dir = path.dirname(fullPath)
    await fsp.mkdir(dir, { recursive: true })
    const tmp = `${fullPath}.tmp-${process.pid}-${crypto.randomBytes(4).toString('hex')}`
    let fh = null
    try {
      fh = await fsp.open(tmp, 'w', 0o600)
      await fh.writeFile(buf)
      await fh.sync()
      await fh.close()
      fh = null
      await fsp.rename(tmp, fullPath)
    } catch (err) {
      if (fh) {
        try {
          await fh.close()
        } catch {
          /* ignore */
        }
      }
      try {
        await fsp.unlink(tmp)
      } catch {
        /* ignore */
      }
      throw err
    }
  }

  async function prepareWorkspaceBackup(realRoot) {
    const backupRoot = path.join(realRoot, WORKSPACE_BACKUP_DIR)
    await fsp.mkdir(backupRoot, { recursive: true })
    const realBackupRoot = await fsp.realpath(backupRoot)
    if (!isPathInside(realRoot, realBackupRoot)) {
      throw new Error('备份目录不安全（指向工作区外）')
    }
    const stamp = new Date().toISOString().replace(/[:.]/g, '-') + '-' + crypto.randomBytes(3).toString('hex')
    const staging = path.join(realBackupRoot, `.staging-${process.pid}-${Date.now()}`)
    await fsp.mkdir(staging, { recursive: true })
    try {
      const managed = await listManagedRelativePaths(realRoot)
      for (const rel of managed) {
        let full
        try {
          full = resolveManagedFilePath(realRoot, rel)
        } catch {
          continue
        }
        const dest = path.join(staging, ...rel.split('/'))
        await fsp.mkdir(path.dirname(dest), { recursive: true })
        try {
          await fsp.copyFile(full, dest)
        } catch (err) {
          if (!err || err.code !== 'ENOENT') throw err
        }
      }
    } catch (err) {
      try {
        await fsp.rm(staging, { recursive: true, force: true })
      } catch {
        /* ignore */
      }
      throw err
    }
    return { backupRoot: realBackupRoot, staging, stamp }
  }

  async function finalizeWorkspaceBackup(backup, pruneOld) {
    let finalPath = backup.staging
    const target = path.join(backup.backupRoot, backup.stamp)
    try {
      await fsp.rename(backup.staging, target)
      finalPath = target
    } catch {
      /* 保留 staging 作为可用备份 */
    }
    if (pruneOld) {
      try {
        const ents = await fsp.readdir(backup.backupRoot, { withFileTypes: true })
        for (const e of ents) {
          const full = path.join(backup.backupRoot, e.name)
          if (path.resolve(full) === path.resolve(finalPath)) continue
          try {
            await fsp.rm(full, { recursive: true, force: true })
          } catch {
            /* ignore */
          }
        }
      } catch {
        /* ignore */
      }
    }
    return finalPath
  }

  async function writeWorkspaceSync(realRoot, payload) {
    const payloadFiles = Array.isArray(payload && payload.files) ? payload.files : []
    const payloadRemove = Array.isArray(payload && payload.remove) ? payload.remove : []
    const failed = []
    const errors = []

    const writesByRel = new Map()
    for (const f of payloadFiles) {
      const rel = f && f.path
      try {
        if (!f || typeof f.path !== 'string') throw new Error('文件条目缺少 path')
        if (typeof f.content !== 'string') throw new Error('文件内容必须是字符串：' + rel)
        if (writesByRel.has(f.path)) throw new Error('重复写入同一文件：' + f.path)
        const full = resolveManagedFilePath(realRoot, f.path)
        if (/\.json$/i.test(f.path)) {
          try {
            JSON.parse(f.content)
          } catch (err) {
            throw new Error(`${f.path}：写入前 JSON 校验失败：${jsonParseErrorInfo(err, f.content)}`)
          }
        }
        writesByRel.set(f.path, {
          rel: f.path,
          full,
          buf: Buffer.from(f.content, 'utf8'),
          isManifest: MANIFEST_NAMES.includes(f.path),
        })
      } catch (err) {
        failed.push(String(rel || ''))
        errors.push((err && err.message) || String(err))
      }
    }

    const removesByRel = new Map()
    for (const rel of payloadRemove) {
      try {
        if (typeof rel !== 'string') throw new Error('删除条目必须是相对路径字符串')
        if (writesByRel.has(rel)) throw new Error('同一路径同时写入与删除：' + rel)
        if (removesByRel.has(rel)) continue
        const full = resolveManagedFilePath(realRoot, rel)
        removesByRel.set(rel, { rel, full, isManifest: MANIFEST_NAMES.includes(rel) })
      } catch (err) {
        failed.push(String(rel || ''))
        errors.push((err && err.message) || String(err))
      }
    }
    if (failed.length) {
      return { ok: false, written: 0, removed: 0, unchanged: 0, failed, error: errors.join('；') }
    }

    const previous = new Map()
    const outWrites = []
    let unchanged = 0
    for (const w of writesByRel.values()) {
      let oldBuf = null
      try {
        const st = await fsp.stat(w.full)
        if (st.isDirectory()) throw new Error('目标是目录，无法写入：' + w.rel)
        oldBuf = await fsp.readFile(w.full)
      } catch (err) {
        if (!err || err.code !== 'ENOENT') {
          failed.push(w.rel)
          errors.push(`无法读取现有文件 ${w.rel}：${(err && err.message) || String(err)}`)
          continue
        }
        oldBuf = null
      }
      if (oldBuf !== null && oldBuf.equals(w.buf)) {
        unchanged++
        continue
      }
      previous.set(w.rel, oldBuf)
      outWrites.push(w)
    }
    const outRemoves = []
    for (const r of removesByRel.values()) {
      try {
        const st = await fsp.stat(r.full)
        if (st.isDirectory()) throw new Error('目标是目录，无法删除：' + r.rel)
        const oldBuf = await fsp.readFile(r.full)
        previous.set(r.rel, oldBuf)
        outRemoves.push(r)
      } catch (err) {
        if (err && err.code === 'ENOENT') continue
        failed.push(r.rel)
        errors.push(`无法读取待删除文件 ${r.rel}：${(err && err.message) || String(err)}`)
      }
    }
    if (failed.length) {
      return { ok: false, written: 0, removed: 0, unchanged, failed, error: errors.join('；') }
    }
    if (!outWrites.length && !outRemoves.length) {
      if (watchRoot && canonicalKey(watchRoot) === canonicalKey(realRoot)) await refreshWatchDigests(realRoot)
      return { ok: true, written: 0, removed: 0, unchanged }
    }

    let backup
    try {
      backup = await prepareWorkspaceBackup(realRoot)
    } catch (err) {
      return {
        ok: false,
        written: 0,
        removed: 0,
        unchanged,
        error: '创建写入前备份失败：' + ((err && err.message) || String(err)),
      }
    }

    const ops = []
    for (const w of outWrites) if (!w.isManifest) ops.push({ type: 'write', item: w })
    for (const r of outRemoves) if (!r.isManifest) ops.push({ type: 'remove', item: r })
    for (const w of outWrites) if (w.isManifest) ops.push({ type: 'write', item: w })
    for (const r of outRemoves) if (r.isManifest) ops.push({ type: 'remove', item: r })

    let written = 0
    let removed = 0
    const touched = []
    let opError = null
    for (const op of ops) {
      const item = op.item
      touched.push(item.rel)
      try {
        if (op.type === 'write') {
          await atomicWriteFile(item.full, item.buf)
          written++
        } else {
          await fsp.unlink(item.full)
          removed++
        }
      } catch (err) {
        failed.push(item.rel)
        opError = new Error(`${op.type === 'write' ? '写入' : '删除'} ${item.rel} 失败：${(err && err.message) || String(err)}`)
        break
      }
    }

    if (opError) {
      // 尽力回滚到操作前状态
      let rollbackFailed = false
      for (const rel of touched) {
        try {
          const full = resolveManagedFilePath(realRoot, rel)
          const oldBuf = previous.has(rel) ? previous.get(rel) : null
          if (oldBuf === null) {
            try {
              await fsp.unlink(full)
            } catch (err) {
              if (!err || err.code !== 'ENOENT') throw err
            }
          } else {
            await atomicWriteFile(full, oldBuf)
          }
        } catch {
          rollbackFailed = true
        }
      }
      let backupPath
      if (rollbackFailed) {
        backupPath = await finalizeWorkspaceBackup(backup, false)
      } else {
        try {
          await fsp.rm(backup.staging, { recursive: true, force: true })
        } catch {
          /* ignore */
        }
      }
      if (watchRoot && canonicalKey(watchRoot) === canonicalKey(realRoot)) await refreshWatchDigests(realRoot)
      return {
        ok: false,
        written,
        removed,
        unchanged,
        failed,
        error: opError.message + (rollbackFailed ? '（回滚未完全成功，可从备份恢复）' : '（已回滚到操作前状态）'),
        ...(backupPath ? { backup: backupPath } : {}),
      }
    }

    const backupPath = await finalizeWorkspaceBackup(backup, true)
    if (watchRoot && canonicalKey(watchRoot) === canonicalKey(realRoot)) await refreshWatchDigests(realRoot)
    return { ok: true, written, removed, unchanged, backup: backupPath }
  }

  ipcMain.handle('workspace:sync', async (_evt, root, payload) => {
    const realRoot = assertAuthorizedRoot(root)
    try {
      return await writeWorkspaceSync(realRoot, payload || {})
    } catch (err) {
      return {
        ok: false,
        written: 0,
        removed: 0,
        unchanged: 0,
        error: (err && err.message) || String(err),
      }
    }
  })

  /* ---------------- 工作区监听（仅受管文件 + 摘要比较） ---------------- */

  let watchRoot = null
  let watchWatchers = []
  let watchTimer = null
  let watchPending = new Set()
  let watchRescan = false
  let watchDigests = new Map()
  let watchGeneration = 0

  async function digestManagedFile(realRoot, rel) {
    try {
      const full = resolveManagedFilePath(realRoot, rel)
      const st = await fsp.stat(full)
      if (!st.isFile()) return null
      const buf = await fsp.readFile(full)
      return sha256Hex(buf)
    } catch {
      return null
    }
  }

  async function refreshWatchDigests(realRoot) {
    const paths = await listManagedRelativePaths(realRoot)
    const map = new Map()
    for (const rel of paths) {
      const d = await digestManagedFile(realRoot, rel)
      if (d) map.set(rel, d)
    }
    watchDigests = map
  }

  async function stopWatcher() {
    watchGeneration++
    if (watchTimer) {
      clearTimeout(watchTimer)
      watchTimer = null
    }
    watchPending = new Set()
    watchRescan = false
    const list = watchWatchers
    watchWatchers = []
    for (const w of list) {
      try {
        w.close()
      } catch {
        /* ignore */
      }
    }
    watchRoot = null
    watchDigests = new Map()
  }

  function scheduleWatchFlush(gen) {
    if (watchTimer) clearTimeout(watchTimer)
    watchTimer = setTimeout(() => {
      watchTimer = null
      void flushWatchEvents(gen)
    }, 250)
  }

  async function flushWatchEvents(gen) {
    if (gen !== watchGeneration || !watchRoot) return
    const root = watchRoot
    const changed = []
    let candidates
    if (watchRescan) {
      watchRescan = false
      const all = await listManagedRelativePaths(root)
      candidates = new Set([...watchDigests.keys(), ...all, ...watchPending])
      watchPending = new Set()
    } else {
      candidates = new Set(watchPending)
      watchPending = new Set()
    }
    for (const rel of candidates) {
      if (!isManagedPath(rel)) continue
      const digest = await digestManagedFile(root, rel)
      const prev = watchDigests.has(rel) ? watchDigests.get(rel) : null
      if (digest === prev) continue
      if (digest === null) watchDigests.delete(rel)
      else watchDigests.set(rel, digest)
      changed.push(rel)
    }
    if (changed.length) sendToWindow('workspace:changed', changed.sort())
  }

  function handleWatchEvent(gen, _eventType, filename, prefix) {
    if (gen !== watchGeneration || !watchRoot) return
    let rel = ''
    try {
      rel = filename ? String(filename).replace(/\\/g, '/') : ''
    } catch {
      rel = ''
    }
    if (prefix) rel = prefix + rel
    if (rel) {
      const segs = rel.split('/')
      if (
        segs.some(
          (s) =>
            s === WORKSPACE_BACKUP_DIR ||
            s === '.git' ||
            s === 'node_modules' ||
            s === 'dist' ||
            s === 'release' ||
            s.startsWith('.staging-'),
        )
      )
        return
      if (segs[segs.length - 1] && isTempOrSwapSegment(segs[segs.length - 1])) return
      if (isManagedPath(rel)) {
        watchPending.add(rel)
      } else if (['collections', 'collections/', 'environments', 'environments/', '.specferry'].includes(rel)) {
        watchRescan = true
      } else {
        return
      }
    } else {
      watchRescan = true
    }
    scheduleWatchFlush(gen)
  }

  ipcMain.handle('workspace:watch', async (_evt, root) => {
    const realRoot = assertAuthorizedRoot(root)
    await stopWatcher()
    const gen = watchGeneration
    watchRoot = realRoot
    await refreshWatchDigests(realRoot)
    const attach = (dir, recursive, prefix) => {
      const w = fs.watch(dir, { recursive: !!recursive }, (eventType, filename) =>
        handleWatchEvent(gen, eventType, filename, prefix),
      )
      w.on('error', () => {
        /* ignore watcher errors */
      })
      watchWatchers.push(w)
    }
    try {
      attach(realRoot, true, '')
    } catch {
      try {
        attach(realRoot, false, '')
      } catch {
        /* 监听失败时静默 */
      }
      for (const dir of ['collections', 'environments']) {
        const folder = path.join(realRoot, dir)
        try {
          if (fs.existsSync(folder)) attach(folder, false, dir + '/')
        } catch {
          /* 监听失败时静默 */
        }
      }
    }
  })

  ipcMain.handle('workspace:unwatch', async () => {
    if (watchRoot && !authorizedRoots.has(canonicalKey(watchRoot))) {
      await stopWatcher()
      throw new Error('未授权的工作区目录：' + watchRoot)
    }
    await stopWatcher()
  })

  ipcMain.handle('workspace:recent', async () => readJsonSync(RECENT_FILE(), []))
  ipcMain.handle('workspace:addRecent', async (_evt, root) => {
    if (!root) return readJsonSync(RECENT_FILE(), [])
    const list = readJsonSync(RECENT_FILE(), []).filter((p) => p !== root)
    list.unshift(root)
    const trimmed = list.slice(0, 15)
    writeJsonSync(RECENT_FILE(), trimmed)
    return trimmed
  })
  ipcMain.handle('workspace:reveal', async (_evt, p) => {
    if (!p) return
    const target = resolveAuthorizedExistingPath(p)
    shell.showItemInFolder(target)
  })
}
