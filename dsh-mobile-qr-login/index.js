import http from 'node:http'
import net from 'node:net'
import nodePath from 'node:path'
import { execFileSync } from 'node:child_process'

export const name = 'mobile-qr-login'
export const inject = ['webServer', 'fs']

const ROUTE_PATH = '/api/mobile-qr/token'
const DOWNLOAD_ROUTE_PATH = '/api/mobile-qr/download'

const DOWNLOAD_MIME = {
  '.apk': 'application/vnd.android.package-archive',
  '.deb': 'application/vnd.debian.binary-package',
  '.rpm': 'application/x-rpm',
  '.appimage': 'application/x-executable',
  '.exe': 'application/vnd.microsoft.portable-executable',
  '.msi': 'application/x-msi',
  '.dmg': 'application/x-apple-diskimage',
  '.zip': 'application/zip',
  '.7z': 'application/x-7z-compressed',
  '.rar': 'application/x-rar-compressed',
  '.tar': 'application/x-tar',
  '.gz': 'application/gzip',
  '.tgz': 'application/gzip',
  '.bz2': 'application/x-bzip2',
  '.xz': 'application/x-xz',
  '.pdf': 'application/pdf',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.gif': 'image/gif',
  '.webp': 'image/webp',
  '.svg': 'image/svg+xml',
  '.bmp': 'image/bmp',
  '.avif': 'image/avif',
  '.mp4': 'video/mp4',
  '.mkv': 'video/x-matroska',
  '.webm': 'video/webm',
  '.mov': 'video/quicktime',
  '.mp3': 'audio/mpeg',
  '.wav': 'audio/wav',
  '.flac': 'audio/flac',
  '.ogg': 'audio/ogg',
  '.m4a': 'audio/mp4',
  '.json': 'application/json',
  '.csv': 'text/csv; charset=utf-8',
  '.txt': 'text/plain; charset=utf-8',
  '.log': 'text/plain; charset=utf-8',
  '.md': 'text/plain; charset=utf-8',
  '.html': 'text/html; charset=utf-8',
  '.htm': 'text/html; charset=utf-8',
  '.xml': 'application/xml',
  '.yaml': 'text/yaml; charset=utf-8',
  '.yml': 'text/yaml; charset=utf-8',
  '.doc': 'application/msword',
  '.docx': 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
  '.xls': 'application/vnd.ms-excel',
  '.xlsx': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
  '.ppt': 'application/vnd.ms-powerpoint',
  '.pptx': 'application/vnd.openxmlformats-officedocument.presentationml.presentation',
  '.sqlite': 'application/vnd.sqlite3',
  '.db': 'application/octet-stream',
  '.iso': 'application/x-iso9660-image',
}

function buildContentDisposition(filename) {
  const asciiFallback = filename.replace(/[^\x20-\x7e]/g, '_').replace(/["\\]/g, '_') || 'download'
  const encoded = encodeURIComponent(filename).replace(/['()*]/g, (ch) => `%${ch.charCodeAt(0).toString(16).toUpperCase()}`)
  return `attachment; filename="${asciiFallback}"; filename*=UTF-8''${encoded}`
}

function mapFsErrorStatus(error) {
  const code = error && error.code
  if (code === 'FS_NOT_FOUND') return 404
  if (code === 'FS_PERMISSION_DENIED' || code === 'FS_SANDBOX_DENIED' || code === 'FS_NOT_REGULAR_FILE') return 403
  if (code === 'FS_TOO_LARGE') return 413
  return 500
}

function toNodeBuffer(bytes) {
  return Buffer.isBuffer(bytes) ? bytes : Buffer.from(bytes.buffer, bytes.byteOffset, bytes.byteLength)
}

function createDownloadHandler(ctx) {
  return async (req, res) => {
    const jsonHeaders = { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' }
    try {
      const parsed = new URL(req.url || '/', 'http://localhost')
      const filePath = parsed.searchParams.get('path') || ''
      const nameHint = (parsed.searchParams.get('filename') || '').trim()
      if (!filePath || filePath.includes('\0') || !nodePath.isAbsolute(filePath)) {
        res.writeHead(400, jsonHeaders)
        res.end(JSON.stringify({ error: '需要绝对文件路径' }))
        return
      }
      const fsSvc = ctx.fs
      if (!fsSvc || typeof fsSvc.resolve !== 'function') {
        res.writeHead(500, jsonHeaders)
        res.end(JSON.stringify({ error: 'ctx.fs service unavailable' }))
        return
      }

      const target = await fsSvc.resolve(filePath)
      const info = await fsSvc.stat(target)
      if (info === undefined) {
        res.writeHead(404, jsonHeaders)
        res.end(JSON.stringify({ error: 'FS_NOT_FOUND', path: filePath }))
        return
      }
      if (info.type !== 'file') {
        res.writeHead(403, jsonHeaders)
        res.end(JSON.stringify({ error: 'FS_NOT_REGULAR_FILE' }))
        return
      }

      const rawSize = typeof info.size === 'number' && Number.isFinite(info.size) && info.size >= 0 ? info.size : undefined
      const baseName = nodePath.basename(filePath) || 'download'
      const safeHint = nameHint && !nameHint.includes('/') && !nameHint.includes('\\') ? nameHint : baseName
      const filename = baseName.includes('.') || !safeHint.includes('.') ? baseName : safeHint
      const mime = DOWNLOAD_MIME[nodePath.extname(filename).toLowerCase()] || 'application/octet-stream'
      // no-transform disables DSH's compression(gzip) middleware on binary downloads.
      // Otherwise its buffering stalls our chunked writes and clients hang until read timeout.
      const headers = {
        'Content-Type': mime,
        'Content-Disposition': buildContentDisposition(filename),
        'Cache-Control': 'no-store, no-transform',
        'Accept-Ranges': 'none',
      }
      if (rawSize !== undefined) headers['Content-Length'] = String(rawSize)

      res.writeHead(200, headers)
      if (req.method === 'HEAD' || rawSize === 0) {
        res.end()
        return
      }

      let aborted = false
      req.on('aborted', () => { aborted = true })
      res.on('close', () => { if (!res.writableEnded) aborted = true })

      if (typeof fsSvc.readByteRange === 'function') {
        const CHUNK = 1024 * 1024
        const limit = rawSize !== undefined ? rawSize : 2 * 1024 * 1024 * 1024
        for (let offset = 0; offset < limit && !aborted; offset += CHUNK) {
          const length = Math.min(CHUNK, limit - offset)
          const windowBytes = await fsSvc.readByteRange(target, { offset, length })
          const buf = toNodeBuffer(windowBytes)
          if (buf.length === 0) break
          if (!aborted && !res.destroyed) {
            await new Promise((resolve, reject) => {
              res.write(buf, (err) => (err ? reject(err) : resolve()))
            })
          }
          if (sizeDone(rawSize, offset + buf.length, buf.length, length)) break
        }
        if (!aborted && !res.writableEnded) res.end()
        return
      }

      const bytes = await fsSvc.readBytes(target, undefined, rawSize !== undefined ? rawSize : 512 * 1024 * 1024)
      res.end(toNodeBuffer(bytes))
    } catch (error) {
      if (!res.headersSent) {
        res.writeHead(mapFsErrorStatus(error), jsonHeaders)
        res.end(JSON.stringify({ error: (error && error.code) || String((error && error.message) || error) }))
      } else if (!res.destroyed) {
        res.destroy()
      }
    }
  }
}

function sizeDone(rawSize, written, lastBufLen, requestedLen) {
  if (rawSize !== undefined) return written >= rawSize
  return lastBufLen < requestedLen
}

const DEFAULT_PROXY_PORT = 3081

/** 自动探测本机 Tailscale IPv4（探测失败返回空字符串，不抛错）。 */
function detectTailscaleIpv4() {
  const candidates = [
    'tailscale',
    '/usr/bin/tailscale',
    '/usr/local/bin/tailscale',
    '/Applications/Tailscale.app/Contents/MacOS/Tailscale',
    'C:\\Program Files\\Tailscale\\tailscale.exe',
  ]
  for (const bin of candidates) {
    try {
      const out = execFileSync(bin, ['ip', '-4'], {
        timeout: 3000,
        stdio: ['ignore', 'pipe', 'ignore'],
        encoding: 'utf8',
      })
      const line = String(out || '').split(/\r?\n/).map((s) => s.trim()).find((s) => s.startsWith('100.'))
      if (line) return line
    } catch {
      // Try next candidate path.
    }
  }
  return ''
}

function isWildcardHost(host) {
  return host === '0.0.0.0' || host === '::' || host === ''
}

function formatHostForUrl(host) {
  if (host.includes(':') && !host.startsWith('[')) return `[${host}]`
  return host
}

function cleanSetCookie(cookieHeaders, isPlainHttp) {
  const list = Array.isArray(cookieHeaders) ? cookieHeaders : [cookieHeaders]
  return list.filter(Boolean).map((value) => {
    let out = String(value).replace(/;\s*Domain=[^;]+/gi, '')
    if (isPlainHttp) out = out.replace(/;\s*Secure\b/gi, '')
    return out
  })
}

function rewriteLocation(location, targetOrigin, publicOrigin) {
  if (typeof location !== 'string') return location
  if (targetOrigin && location.startsWith(targetOrigin)) {
    return publicOrigin + location.slice(targetOrigin.length)
  }
  return location
}

export function apply(ctx, config = {}) {
  const cfg = config && typeof config === 'object' ? config : {}
  const proxyEnabled = cfg.proxy !== false
  const configuredHost = typeof cfg.listenHost === 'string' ? cfg.listenHost.trim() : ''
  const tailscaleIp = detectTailscaleIpv4()
  const listenHost = configuredHost || tailscaleIp || '127.0.0.1'
  const parsedPort = Number(cfg.listenPort)
  const listenPort = Number.isInteger(parsedPort) && parsedPort >= 0 && parsedPort <= 65535
    ? parsedPort
    : DEFAULT_PROXY_PORT

  // Fixed loopback authority written into the upstream Host/Origin headers so DSH's
  // cookie name & authority claim stay identical across restarts with random listen ports.
  // Must stay a loopback host (Host fence only checks loopback, not the port value).
  const parsedAuthorityPort = Number(cfg.authorityPort)
  const authorityPort = Number.isInteger(parsedAuthorityPort) && parsedAuthorityPort >= 1 && parsedAuthorityPort <= 65535
    ? parsedAuthorityPort
    : DEFAULT_PROXY_PORT
  const configuredAuthorityHost = typeof cfg.authorityHost === 'string' && cfg.authorityHost.trim()
    ? cfg.authorityHost.trim()
    : '127.0.0.1'
  const authorityHostHeader = `${formatHostForUrl(configuredAuthorityHost)}:${authorityPort}`
  const authorityOriginOf = (protocol) => `${protocol === 'https:' ? 'https:' : 'http:'}//${authorityHostHeader}`

  const proxyState = {
    running: false,
    host: listenHost,
    port: listenPort,
    error: null,
  }

  function getUpstream() {
    const originStr = ctx.webServer.getOrigin()
    const u = new URL(originStr)
    return {
      protocol: u.protocol,
      hostname: u.hostname.replace(/^\[|\]$/g, ''),
      port: u.port || (u.protocol === 'https:' ? '443' : '80'),
      origin: u.origin,
      hostHeader: u.host,
    }
  }

  function getPublicBaseUrl(req) {
    if (typeof cfg.baseUrl === 'string' && cfg.baseUrl.trim()) {
      return cfg.baseUrl.trim().replace(/\/+$/, '')
    }
    if (proxyState.running) {
      const boundHost = proxyState.host
      let displayHost = boundHost
      if (isWildcardHost(boundHost)) {
        displayHost = tailscaleIp || (req && req.headers && req.headers.host ? req.headers.host.split(':')[0] : '127.0.0.1')
      }
      return `http://${formatHostForUrl(displayHost)}:${proxyState.port}`
    }
    // 反代未启动时的降级行为：使用当前请求 Host（向后兼容纯二维码模式）。
    const host = req && req.headers && typeof req.headers.host === 'string' ? req.headers.host.trim() : ''
    if (host) {
      const proto = String(req.headers['x-forwarded-proto'] || (req.socket && req.socket.encrypted ? 'https' : 'http')).split(',')[0].trim()
      return `${proto}://${host}`
    }
    return ''
  }

  function startProxyServer() {
    if (!proxyEnabled) return null

    const server = http.createServer((req, res) => {
      let upstream
      try {
        upstream = getUpstream()
      } catch (err) {
        res.writeHead(503, { 'Content-Type': 'application/json; charset=utf-8' })
        res.end(JSON.stringify({ error: 'Upstream webserver not ready', detail: String(err && err.message || err) }))
        return
      }

      const publicOrigin = `${req.socket.encrypted ? 'https' : 'http'}://${req.headers.host || `${formatHostForUrl(proxyState.host)}:${proxyState.port}`}`
      const authorityOrigin = authorityOriginOf(upstream.protocol)
      const headers = { ...req.headers }
      headers.host = authorityHostHeader
      if (headers.origin) headers.origin = authorityOrigin
      if (headers['sec-fetch-site'] === 'cross-site') headers['sec-fetch-site'] = 'same-origin'
      delete headers.connection
      delete headers['keep-alive']

      const proxyReq = http.request(
        {
          protocol: upstream.protocol,
          hostname: upstream.hostname,
          port: upstream.port,
          method: req.method,
          path: req.url,
          headers,
        },
        (proxyRes) => {
          const outHeaders = { ...proxyRes.headers }
          delete outHeaders.connection
          delete outHeaders['keep-alive']
          delete outHeaders['transfer-encoding']
          if (outHeaders.location) {
            outHeaders.location = rewriteLocation(rewriteLocation(outHeaders.location, upstream.origin, publicOrigin), authorityOrigin, publicOrigin)
          }
          if (outHeaders['set-cookie']) {
            outHeaders['set-cookie'] = cleanSetCookie(outHeaders['set-cookie'], !req.socket.encrypted)
          }
          res.writeHead(proxyRes.statusCode || 502, outHeaders)
          proxyRes.pipe(res)
        },
      )

      proxyReq.on('error', (err) => {
        if (!res.headersSent) {
          res.writeHead(502, { 'Content-Type': 'application/json; charset=utf-8' })
        }
        res.end(JSON.stringify({ error: 'Bad Gateway: upstream unreachable', detail: String(err && err.message || err) }))
      })

      req.on('aborted', () => proxyReq.destroy())
      req.pipe(proxyReq)
    })

    // WebSocket / 任意 Upgrade 连接：改写握手头中的 Host 与 Origin 后做纯 TCP 双向透传。
    server.on('upgrade', (req, clientSocket, head) => {
      let upstream
      try {
        upstream = getUpstream()
      } catch {
        clientSocket.end('HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\n\r\n')
        return
      }

      const upstreamSocket = net.connect({ host: upstream.hostname, port: Number(upstream.port) })
      const destroyBoth = () => {
        clientSocket.destroy()
        upstreamSocket.destroy()
      }
      clientSocket.on('error', () => upstreamSocket.destroy())
      upstreamSocket.on('error', () => clientSocket.destroy())
      clientSocket.on('close', () => upstreamSocket.destroy())
      upstreamSocket.on('close', () => clientSocket.destroy())
      clientSocket.setTimeout(0)
      upstreamSocket.setTimeout(0)

      upstreamSocket.on('connect', () => {
        const lines = []
        for (let i = 0; i < req.rawHeaders.length; i += 2) {
          const key = req.rawHeaders[i]
          let value = req.rawHeaders[i + 1]
          const lower = key.toLowerCase()
          if (lower === 'host') value = authorityHostHeader
          else if (lower === 'origin') value = authorityOriginOf(upstream.protocol)
          else if (lower === 'sec-fetch-site' && value === 'cross-site') value = 'same-origin'
          lines.push(`${key}: ${value}`)
        }
        const requestLine = `${req.method} ${req.url} HTTP/${req.httpVersionMajor}.${req.httpVersionMinor}\r\n`
        upstreamSocket.write(requestLine + lines.join('\r\n') + '\r\n\r\n')
        if (head && head.length > 0) upstreamSocket.write(head)
        clientSocket.pipe(upstreamSocket)
        upstreamSocket.pipe(clientSocket)
      })

      void destroyBoth
    })

    server.on('listening', () => {
      const addr = server.address()
      proxyState.running = true
      proxyState.error = null
      proxyState.host = typeof addr === 'object' && addr ? addr.address : listenHost
      proxyState.port = typeof addr === 'object' && addr ? addr.port : listenPort
    })

    server.on('error', (err) => {
      proxyState.running = false
      proxyState.error = String((err && (err.code || err.message)) || err)
      try {
        ctx.logger?.warn?.('dsh-mobile-qr-login: reverse proxy error:', proxyState.error)
      } catch {
        // Ignore logger failures.
      }
    })

    try {
      server.listen(listenPort, listenHost)
    } catch (err) {
      proxyState.error = String((err && (err.code || err.message)) || err)
    }
    return server
  }

  const proxyServer = startProxyServer()

  const handler = async (req, res) => {
    const headers = {
      'Content-Type': 'application/json; charset=utf-8',
      'Cache-Control': 'no-store',
    }
    try {
      const baseUrl = getPublicBaseUrl(req)
      if (!baseUrl) {
        res.writeHead(400, headers)
        res.end(JSON.stringify({ error: '无法确定访问地址，请配置插件的 baseUrl' }))
        return
      }
      const entries = []
      ctx.emit('webserver/entry-url', `${baseUrl}/`, entries)
      let tokenUrl = entries.find((entry) => entry && typeof entry.url === 'string' && entry.url.includes('token='))?.url

      if (!tokenUrl) {
        try {
          const origin = ctx.webServer.getOrigin()
          const fallbackEntries = []
          ctx.emit('webserver/entry-url', `${origin}/`, fallbackEntries)
          tokenUrl = fallbackEntries.find((entry) => entry && typeof entry.url === 'string' && entry.url.includes('token='))?.url
        } catch {
          // getOrigin() can throw if called before listen; handled by the 500 below.
        }
      }

      if (!tokenUrl) {
        res.writeHead(500, headers)
        res.end(JSON.stringify({ error: '未获取到有效的 token 登录链接，请确认认证插件已启用' }))
        return
      }

      const target = new URL(tokenUrl)
      const base = new URL(`${baseUrl}/`)
      target.protocol = base.protocol
      target.host = base.host
      if (base.pathname !== '/') {
        target.pathname = base.pathname.replace(/\/$/, '') + (target.pathname === '/' ? '/' : target.pathname)
      }

      const proxyUrl = proxyState.running
        ? `http://${formatHostForUrl(isWildcardHost(proxyState.host) ? (tailscaleIp || '127.0.0.1') : proxyState.host)}:${proxyState.port}/`
        : null

      res.writeHead(200, headers)
      res.end(JSON.stringify({
        url: target.href,
        proxyUrl,
        proxyRunning: proxyState.running,
        proxyError: proxyState.error,
        listenHost: proxyState.host,
        listenPort: proxyState.port,
      }))
    } catch (error) {
      res.writeHead(500, headers)
      res.end(JSON.stringify({ error: String((error && error.message) || error) }))
    }
  }

  ctx.effect(
    () => ctx.webServer.register({ kind: 'exact', path: ROUTE_PATH, handler }),
    'mobile-qr-login: /api/mobile-qr/token',
  )

  ctx.effect(
    () => ctx.webServer.register({ kind: 'exact', path: DOWNLOAD_ROUTE_PATH, handler: createDownloadHandler(ctx) }),
    'mobile-qr-login: /api/mobile-qr/download',
  )

  ctx.effect(() => {
    return () => {
      if (!proxyServer) return
      try {
        proxyServer.close()
        proxyServer.closeAllConnections?.()
      } catch {
        // Already closed.
      }
    }
  }, 'mobile-qr-login: built-in reverse proxy')
}
