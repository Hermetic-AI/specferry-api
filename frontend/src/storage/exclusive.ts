// Web Locks 在同源标签间排队。旧浏览器至少串行化同一页面的异步调用。
const queues = new Map<string, Promise<void>>()

export async function exclusive<T>(key: string, run: () => Promise<T>): Promise<T> {
  if (navigator.locks?.request) return navigator.locks.request(key, run)
  const previous = queues.get(key)
  let release!: () => void
  const current = new Promise<void>((resolve) => {
    release = resolve
  })
  queues.set(key, current)
  await previous
  try {
    return await run()
  } finally {
    release()
    if (queues.get(key) === current) queues.delete(key)
  }
}
