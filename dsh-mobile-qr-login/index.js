import http from 'node:http'
import net from 'node:net'
import nodePath from 'node:path'
import { execFileSync } from 'node:child_process'
import { createMailGate } from './mail-gate.js'
import { createTunnelManager } from './tunnel-manager.js'

export const name = 'mobile-qr-login'
export const inject = ['webServer', 'fs']

const ROUTE_PATH = '/api/mobile-qr/token'
const DOWNLOAD_ROUTE_PATH = '/api/mobile-qr/download'
const GATE_CONFIG_ROUTE = '/api/mobile-qr/gate-config'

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

/**
 * Determine the external protocol of the client-facing request.
 * Behind Cloudflare Tunnel / reverse proxy, local hop is plain HTTP while the public hop is HTTPS,
 * signaled by X-Forwarded-Proto or CF-Visitor.
 */
function isLoopbackSocketAddress(addr) {
  if (typeof addr !== 'string') return false
  const a = addr.toLowerCase()
  return a === '127.0.0.1' || a === '::1' || a === '::ffff:127.0.0.1'
}

function getExternalProtocol(req) {
  const peerLoopback = isLoopbackSocketAddress(req && req.socket && req.socket.remoteAddress)
  // Only trust forwarded-protocol headers from a local reverse proxy such as cloudflared (loopback peer).
  // Direct clients on non-loopback interfaces (e.g. Tailscale peers) cannot spoof HTTPS state via headers.
  if (peerLoopback) {
    const xfp = req && req.headers && req.headers['x-forwarded-proto']
    if (typeof xfp === 'string' && xfp.trim()) {
      const first = xfp.split(',')[0].trim().toLowerCase()
      if (first === 'https' || first === 'http') return first
    }
    const cfv = req && req.headers && req.headers['cf-visitor']
    if (typeof cfv === 'string') {
      try {
        const scheme = JSON.parse(cfv)?.scheme
        if (scheme === 'https' || scheme === 'http') return scheme
      } catch {
        // Ignore malformed header; fall back below.
      }
    }
  }
  return req && req.socket && req.socket.encrypted ? 'https' : 'http'
}

/**
 * Strip Domain attribute (host-only cookie); enforce Secure on public HTTPS, strip on plain HTTP.
 */
function cleanSetCookie(cookieHeaders, externalIsHttps) {
  const list = Array.isArray(cookieHeaders) ? cookieHeaders : [cookieHeaders]
  return list.filter(Boolean).map((value) => {
    let out = String(value).replace(/;\s*Domain=[^;]+/gi, '')
    if (externalIsHttps) {
      if (!/;\s*Secure\b/i.test(out)) out += '; Secure'
    } else {
      out = out.replace(/;\s*Secure\b/gi, '')
    }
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

/**
 * Pairing block for the reverse proxy: local PC GUI talks directly to DSH's loopback listener,
 * so the reverse proxy itself never serves anonymous pairing endpoints. Never decided by client Host header.
 * Checks raw, multi-decoded, slash-collapsed and backslash-normalized path forms.
 */
function normalizeSegments(pathPart) {
  // Pure string segment normalization — never pass //... to WHATWG URL (which treats it as a hostname).
  const parts = pathPart.replace(/\\/g, '/').split('/')
  const stack = []
  for (const seg of parts) {
    if (seg === '' || seg === '.') continue
    if (seg === '..') { stack.pop(); continue }
    stack.push(seg)
  }
  return ('/' + stack.join('/')).toLowerCase()
}

function extractUpstreamPathname(urlText) {
  // Match upstream WebServer's WHATWG URL resolution (handles absolute-form and //host/path request-targets).
  const s = String(urlText || '/')
  try {
    return new URL(s, 'http://proxy.invalid').pathname
  } catch {
    return s.split('?')[0].split('#')[0]
  }
}

function isPairingPath(urlText) {
  const raw = String(urlText || '').split('?')[0].split('#')[0]
  const seeds = [raw, extractUpstreamPathname(urlText)]
  const candidates = []
  for (const seed of seeds) {
    candidates.push(seed)
    let cur = seed
    for (let i = 0; i < 3; i++) {
      try {
        cur = decodeURIComponent(cur)
        candidates.push(cur)
      } catch {
        break
      }
    }
  }
  for (const c of candidates) {
    const lower = normalizeSegments(c)
    const firstSeg = lower.split('/')[1] || ''
    if (firstSeg === 'pairing' || firstSeg.startsWith('pairing;') || firstSeg.startsWith('pairing%')) return true
    if (lower === '/pairing' || lower.startsWith('/pairing/')) return true
  }
  return false
}

export function apply(ctx, config = {}) {
  const cfg = config && typeof config === 'object' ? config : {}
  const proxyEnabled = cfg.proxy !== false
  const configuredHost = typeof cfg.listenHost === 'string' ? cfg.listenHost.trim() : ''
  const tailscaleIp = detectTailscaleIpv4()
  // Default: bind loopback (for Cloudflare Tunnel on 127.0.0.1) AND Tailscale IP (for tailnet peers).
  // Never bind 0.0.0.0 by default so the machine's public NIC stays unexposed.
  const listenHosts = configuredHost
    ? [configuredHost]
    : Array.from(new Set(['127.0.0.1', ...(tailscaleIp ? [tailscaleIp] : [])]))
  const parsedPort = Number(cfg.listenPort)
  const listenPort = Number.isInteger(parsedPort) && parsedPort >= 0 && parsedPort <= 65535
    ? parsedPort
    : DEFAULT_PROXY_PORT

  // Fixed loopback authority written into the upstream Host/Origin headers so DSH's
  // cookie name & authority claim stay identical across restarts with random listen ports
  // and across public entrance domains (Cookie migration).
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
    host: listenHosts[0] || '127.0.0.1',
    port: listenPort,
    error: null,
  }
  const boundHosts = []

  // Audit #7: lightweight rate limiting keyed by Cloudflare's CF-Connecting-IP (socket IP is always 127.0.0.1 via proxy).
  const failMap = new Map()
  const FAIL_WINDOW_MS = 60000
  const MAX_FAILS = Number.isInteger(Number(cfg.maxAuthFailsPerMin)) ? Number(cfg.maxAuthFailsPerMin) : 15
  const BAN_MS = 60 * 1000
  // Uniform in-flight HTTP concurrency cap applied to ALL requests (no cookie-header heuristic bypass),
  // plus a per-client-IP sub-cap and request-body receive timeout so partial-body sockets cannot stall the pool.
  const MAX_INFLIGHT = Number.isInteger(Number(cfg.maxInflight)) ? Number(cfg.maxInflight) : 160
  const MAX_INFLIGHT_PER_IP = Number.isInteger(Number(cfg.maxInflightPerIp)) ? Number(cfg.maxInflightPerIp) : 32
  const BODY_TIMEOUT_MS = Number.isInteger(Number(cfg.bodyTimeoutMs)) ? Number(cfg.bodyTimeoutMs) : 15000
  let inflightRequests = 0
  const perIpInflight = new Map()
  const wsHits = new Map()
  const MAX_WS_PER_MIN = 60

  function clientIpKey(req) {
    // Only trust CF-Connecting-IP when the TCP peer is loopback (cloudflared local process).
    // Direct tailnet or non-loopback peers cannot spoof another IP to bypass limits or ban a victim.
    const peerAddr = req && req.socket && req.socket.remoteAddress
    if (isLoopbackSocketAddress(peerAddr)) {
      const cfip = req.headers['cf-connecting-ip']
      if (typeof cfip === 'string' && /^[0-9a-fA-F.:]{3,64}$/.test(cfip.trim())) return cfip.trim()
    }
    return peerAddr || 'unknown'
  }

  function isBanned(key) {
    const entry = failMap.get(key)
    if (!entry || !entry.bannedUntil) return false
    if (Date.now() >= entry.bannedUntil) {
      failMap.delete(key)
      return false
    }
    return true
  }

  function recordAuthFail(key) {
    const now = Date.now()
    let entry = failMap.get(key)
    if (!entry) {
      if (failMap.size >= 5000) {
        // Evict oldest NON-banned entries only — never evict an active ban record to free space.
        const nowTs = Date.now()
        let removed = 0
        for (const [oldKey, oldVal] of failMap) {
          if (oldVal.bannedUntil && nowTs < oldVal.bannedUntil) continue
          failMap.delete(oldKey)
          if (++removed >= 500) break
        }
      }
      entry = { times: [], bannedUntil: 0 }
      failMap.set(key, entry)
    }
    entry.times = entry.times.filter((ts) => now - ts < FAIL_WINDOW_MS)
    entry.times.push(now)
    if (entry.times.length >= MAX_FAILS) {
      entry.bannedUntil = now + BAN_MS
      entry.times = []
    }
  }

  function pruneTimer() {
    const now = Date.now()
    for (const [key, entry] of failMap) {
      if (entry.bannedUntil && now >= entry.bannedUntil) { failMap.delete(key); continue }
      entry.times = entry.times.filter((ts) => now - ts < FAIL_WINDOW_MS)
      if (!entry.bannedUntil && entry.times.length === 0) failMap.delete(key)
    }
    for (const [key, arr] of wsHits) {
      const kept = arr.filter((ts) => now - ts < 60000)
      if (kept.length) wsHits.set(key, kept)
      else wsHits.delete(key)
    }
  }

  function allowWsAttempt(key) {
    const now = Date.now()
    const arr = (wsHits.get(key) || []).filter((ts) => now - ts < 60000)
    if (!wsHits.has(key) && wsHits.size >= 5000) {
      const oldest = wsHits.keys().next().value
      if (oldest !== undefined) wsHits.delete(oldest)
    }
    if (arr.length >= MAX_WS_PER_MIN) {
      wsHits.set(key, arr)
      return false
    }
    arr.push(now)
    wsHits.set(key, arr)
    return true
  }
  const sweepInterval = setInterval(pruneTimer, 60000)
  if (typeof sweepInterval.unref === 'function') sweepInterval.unref()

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
    if (boundHosts.includes(tailscaleIp) && tailscaleIp) {
      return `http://${formatHostForUrl(tailscaleIp)}:${listenPort}`
    }
    if (proxyState.running) {
      return `http://${formatHostForUrl(proxyState.host)}:${proxyState.port}`
    }
    const host = req && req.headers && typeof req.headers.host === 'string' ? req.headers.host.trim() : ''
    if (host) return `${getExternalProtocol(req)}://${host}`
    return ''
  }

  /**
   * Audit #2: verify Origin / Sec-Fetch-Site BEFORE adapting headers for upstream trust fence.
   * Never launder a cross-site request into a same-origin one.
   */
  function verifyBrowserRequest(req, externalProto, isUpgrade = false) {
    const host = typeof req.headers.host === 'string' ? req.headers.host.trim() : ''
    let expectedOrigin
    try {
      expectedOrigin = new URL(`${externalProto}://${host}`).origin
      if (!host || /[\s/\\?#@]/u.test(host) || expectedOrigin === 'null') throw new Error('bad host')
    } catch {
      return { ok: false, status: 400, error: 'Invalid Host header' }
    }

    const sfsRaw = req.headers['sec-fetch-site']
    const sfs = typeof sfsRaw === 'string' ? sfsRaw.toLowerCase() : ''
    if (sfs === 'cross-site') {
      return { ok: false, status: 403, error: 'Cross-site request forbidden' }
    }

    const originRaw = req.headers.origin
    const origin = typeof originRaw === 'string' ? originRaw.trim() : ''
    if (origin) {
      if (origin.toLowerCase() === 'null') {
        return { ok: false, status: 403, error: 'Opaque Origin forbidden' }
      }
      let parsedOrigin
      try {
        parsedOrigin = new URL(origin).origin
      } catch {
        return { ok: false, status: 403, error: 'Invalid Origin header' }
      }
      if (parsedOrigin !== expectedOrigin) {
        return { ok: false, status: 403, error: 'Origin mismatch' }
      }
    } else {
      const method = String(req.method || 'GET').toUpperCase()
      const stateChanging = isUpgrade || !['GET', 'HEAD', 'OPTIONS'].includes(method)
      if (stateChanging && sfs && sfs !== 'same-origin' && sfs !== 'none') {
        return { ok: false, status: 403, error: 'Non-same-origin fetch metadata forbidden' }
      }
    }
    return { ok: true, expectedOrigin }
  }

  function writeJsonError(res, status, message, extraHeaders = {}) {
    if (!res.headersSent) {
      res.writeHead(status, {
        'Content-Type': 'application/json; charset=utf-8',
        'Cache-Control': 'no-store',
        'Connection': 'close',
        ...extraHeaders,
      })
    }
    res.end(JSON.stringify({ error: message }))
  }

  const mailGate = createMailGate({
    config: cfg.mailGate,
    logger: ctx.logger || { warn: () => {} },
    verifyBrowserRequest,
    clientIpKey,
    externalIsHttps: (req) => getExternalProtocol(req) === 'https',
  })

  // Startup verification email coordinator: at most ONE successful startup verification email per DSH run
  // (tunnel reconnects do NOT re-send; transient SMTP failures retry up to 4 times spaced 30s apart).
  let startupMailSent = false
  let startupMailInFlight = false
  let startupMailAttempts = 0
  let startupMailTimer = null
  let startupMailFallbackTimer = null
  let startupMailUrl = ''
  let startupStopped = false

  function sendStartupMailOnce(url) {
    if (!mailGate.enabled || startupMailSent || startupStopped) return Promise.resolve({ ok: true, skipped: true })
    startupMailUrl = String(url || startupMailUrl || '')
    if (startupMailInFlight || startupMailAttempts >= 4) return Promise.resolve({ ok: true })
    startupMailInFlight = true
    startupMailAttempts++
    return mailGate.sendStartupVerificationEmail(startupMailUrl)
      .then((res) => {
        if (res && res.ok) {
          startupMailSent = true
          if (startupMailFallbackTimer) { clearTimeout(startupMailFallbackTimer); startupMailFallbackTimer = null }
          return { ok: true }
        }
        if (!startupStopped && startupMailAttempts < 4) {
          startupMailTimer = setTimeout(() => { startupMailTimer = null; sendStartupMailOnce(startupMailUrl) }, 30000)
          if (typeof startupMailTimer.unref === 'function') startupMailTimer.unref()
        }
        return { ok: true } // handled internally; tell tunnel manager not to schedule its own duplicate retry
      })
      .catch(() => ({ ok: true }))
      .finally(() => { startupMailInFlight = false })
  }

  const tunnelManager = createTunnelManager({
    logger: ctx.logger || { warn: () => {} },
    getOriginUrl: () => (proxyState.port ? `http://127.0.0.1:${proxyState.port}` : ''),
    getSettings: () => mailGate.getRuntimeTunnelConfig(),
    sendDomainEmail: (url) => sendStartupMailOnce(url),
  })

  function syncTunnel() {
    const st = mailGate.getPublicSettings()
    if (proxyEnabled && proxyState.running && (st.autoTunnel || st.domain)) {
      tunnelManager.start()
    } else {
      tunnelManager.stop()
    }
  }

  function handleProxyRequest(req, res) {
    if (mailGate.enabled && mailGate.handleRequest(req, res)) return
    const externalProto = getExternalProtocol(req)
    const externalIsHttps = externalProto === 'https'
    const ipKey = clientIpKey(req)

    // Rate limit: block banned IPs and cap concurrent unauthenticated in-flight requests.
    if (isBanned(ipKey)) {
      writeJsonError(res, 429, 'Too many authentication failures, try later', { 'Retry-After': '60' })
      req.resume()
      return
    }
    if (inflightRequests >= MAX_INFLIGHT || (perIpInflight.get(ipKey) || 0) >= MAX_INFLIGHT_PER_IP) {
      writeJsonError(res, 429, 'Too many concurrent in-flight requests', { 'Retry-After': '5' })
      req.resume()
      return
    }
    inflightRequests++
    perIpInflight.set(ipKey, (perIpInflight.get(ipKey) || 0) + 1)
    let released = false
    const release = () => {
      if (released) return
      released = true
      inflightRequests--
      const next = (perIpInflight.get(ipKey) || 1) - 1
      if (next <= 0) perIpInflight.delete(ipKey)
      else perIpInflight.set(ipKey, next)
    }
    res.on('close', release)
    res.on('finish', release)

    // Audit #3: anonymous pairing endpoints are NEVER served through this reverse proxy,
    // regardless of spoofed Host header, path encoding, double slashes or dot segments.
    if (isPairingPath(req.url)) {
      writeJsonError(res, 404, 'Not found')
      req.resume()
      return
    }

    // Audit #2: verify BEFORE header adaptation.
    const verdict = verifyBrowserRequest(req, externalProto, false)
    if (!verdict.ok) {
      writeJsonError(res, verdict.status, verdict.error)
      req.resume()
      return
    }

    let upstream
    try {
      upstream = getUpstream()
    } catch (err) {
      writeJsonError(res, 503, 'Upstream webserver not ready')
      return
    }
    let proxyResRef = null
    let closedBeforeComplete = false
    let bodyTimer = null

    const rawHost = String(req.headers.host || `${formatHostForUrl(proxyState.host)}:${listenPort}`).trim()
    const publicOrigin = `${externalProto}://${rawHost}`
    const authorityOrigin = authorityOriginOf(upstream.protocol)
    const headers = { ...req.headers }
    headers.host = authorityHostHeader
    if (typeof headers.origin === 'string' && headers.origin) headers.origin = authorityOrigin
    if (typeof headers['sec-fetch-site'] === 'string' && headers['sec-fetch-site'] !== 'none') {
      headers['sec-fetch-site'] = 'same-origin'
    }
    delete headers.connection
    delete headers['keep-alive']
    delete headers['proxy-connection']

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
        proxyResRef = proxyRes
        if (closedBeforeComplete) {
          proxyRes.destroy()
          proxyReq.destroy()
          return
        }
        if (proxyRes.statusCode === 401) recordAuthFail(ipKey)
        const outHeaders = { ...proxyRes.headers }
        delete outHeaders.connection
        delete outHeaders['keep-alive']
        delete outHeaders['transfer-encoding']
        if (outHeaders.location) {
          let loc = rewriteLocation(rewriteLocation(outHeaders.location, upstream.origin, publicOrigin), authorityOrigin, publicOrigin)
          if (externalIsHttps && loc.startsWith(`http://${rawHost}`)) {
            loc = `https://${loc.slice(`http://${rawHost}`.length)}`
          }
          outHeaders.location = loc
        }
        if (outHeaders['set-cookie']) {
          outHeaders['set-cookie'] = cleanSetCookie(outHeaders['set-cookie'], externalIsHttps)
        }
        // Clickjacking protection on HTML documents (append frame-ancestors, never overwrite existing script-src CSP).
        const ct = String(outHeaders['content-type'] || '')
        if (ct.toLowerCase().includes('text/html')) {
          outHeaders['x-frame-options'] = 'DENY'
          const existingCsp = outHeaders['content-security-policy']
          if (Array.isArray(existingCsp)) {
            outHeaders['content-security-policy'] = existingCsp.map((v) => (/frame-ancestors/i.test(v) ? v : `${v}; frame-ancestors 'none'`))
          } else if (typeof existingCsp === 'string' && existingCsp.trim()) {
            if (!/frame-ancestors/i.test(existingCsp)) outHeaders['content-security-policy'] = `${existingCsp}; frame-ancestors 'none'`
          } else {
            outHeaders['content-security-policy'] = "frame-ancestors 'none'"
          }
        }
        proxyRes.on('error', () => { try { res.destroy() } catch {} })
        res.writeHead(proxyRes.statusCode || 502, outHeaders)
        proxyRes.pipe(res)
      },
    )

    proxyReq.on('error', (err) => {
      if (res.destroyed || res.writableEnded) return
      if (!res.headersSent) {
        res.writeHead(502, { 'Content-Type': 'application/json; charset=utf-8' })
      }
      try {
        res.end(JSON.stringify({ error: 'Bad Gateway: upstream unreachable', detail: String(err && err.message || err) }))
      } catch {}
    })

    // Abort both directions whenever the downstream closes before the response finished (prevents upstream socket/buffer leaks).
    res.on('close', () => {
      if (!res.writableEnded) {
        closedBeforeComplete = true
        try { proxyReq.destroy() } catch {}
        if (proxyResRef) { try { proxyResRef.destroy() } catch {} }
      }
    })
    req.on('aborted', () => { closedBeforeComplete = true; proxyReq.destroy() })
    req.on('close', () => {
      if (!req.complete) { closedBeforeComplete = true; proxyReq.destroy() }
      if (bodyTimer) clearTimeout(bodyTimer)
    })
    req.on('end', () => { if (bodyTimer) clearTimeout(bodyTimer) })
    // Cap how long a client may drip-feed (or withhold) the request body.
    bodyTimer = setTimeout(() => {
      if (!req.complete) {
        closedBeforeComplete = true
        try { proxyReq.destroy() } catch {}
        try { writeJsonError(res, 408, 'Request body timeout') } catch {}
        try { req.destroy() } catch {}
      }
    }, BODY_TIMEOUT_MS)
    if (typeof bodyTimer.unref === 'function') bodyTimer.unref()
    req.pipe(proxyReq)
  }

  // Track upgraded TCP sockets explicitly: http.Server.closeAllConnections() does NOT close WebSocket sockets,
  // so we must destroy both ends on plugin dispose to leave zero residual connections.
  const activeUpgradeSockets = new Set()
  let disposed = false

  // WebSocket / arbitrary Upgrade: verify Origin/Sec-Fetch-Site first, then rewrite handshake and pipe TCP.
  function handleProxyUpgrade(req, clientSocket, head) {
    if (disposed) {
      try { clientSocket.destroy() } catch {}
      return
    }
    const externalProto = getExternalProtocol(req)
    const rejectUpgrade = (status, statusText) => {
      try { clientSocket.end(`HTTP/1.1 ${status} ${statusText}\r\nConnection: close\r\nContent-Length: 0\r\n\r\n`) } catch {}
      clientSocket.destroy()
    }

    if (isPairingPath(req.url)) {
      rejectUpgrade(404, 'Not Found')
      return
    }
    if (!mailGate.allowUpgrade(req)) {
      rejectUpgrade(401, 'Unauthorized')
      return
    }
    const wsKey = clientIpKey(req)
    const verdict = verifyBrowserRequest(req, externalProto, true)
    if (!verdict.ok) {
      rejectUpgrade(verdict.status, 'Forbidden')
      return
    }
    if (isBanned(wsKey) || !allowWsAttempt(wsKey) || activeUpgradeSockets.size >= 400) {
      rejectUpgrade(429, 'Too Many Requests')
      return
    }

    let upstream
    try {
      upstream = getUpstream()
    } catch {
      rejectUpgrade(503, 'Service Unavailable')
      return
    }

    const upstreamSocket = net.connect({ host: upstream.hostname, port: Number(upstream.port) })
    activeUpgradeSockets.add(clientSocket)
    activeUpgradeSockets.add(upstreamSocket)
    const dropFromSet = (s) => activeUpgradeSockets.delete(s)
    clientSocket.on('close', () => dropFromSet(clientSocket))
    upstreamSocket.on('close', () => dropFromSet(upstreamSocket))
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
        else if (lower === 'sec-fetch-site' && value !== 'none') value = 'same-origin'
        lines.push(`${key}: ${value}`)
      }
      const requestLine = `${req.method} ${req.url} HTTP/${req.httpVersionMajor}.${req.httpVersionMinor}\r\n`
      upstreamSocket.write(requestLine + lines.join('\r\n') + '\r\n\r\n')
      if (head && head.length > 0) upstreamSocket.write(head)
      clientSocket.pipe(upstreamSocket)
      upstreamSocket.pipe(clientSocket)
    })
  }

  function startProxyServers() {
    const created = []
    if (!proxyEnabled) return created
    for (const host of listenHosts) {
      const server = http.createServer(handleProxyRequest)
      server.headersTimeout = Math.min(BODY_TIMEOUT_MS, 10000)
      server.requestTimeout = BODY_TIMEOUT_MS + 10000
      server.on('upgrade', handleProxyUpgrade)
      server.on('listening', () => {
        proxyState.running = true
        proxyState.error = null
        const addr = server.address()
        const actualHost = typeof addr === 'object' && addr ? addr.address : host
        if (!boundHosts.includes(actualHost)) boundHosts.push(actualHost)
        proxyState.host = boundHosts.includes('127.0.0.1') ? '127.0.0.1' : (boundHosts[0] || actualHost)
        proxyState.port = typeof addr === 'object' && addr ? addr.port : listenPort
        syncTunnel()
        if (mailGate.enabled && !startupMailSent) {
          const fallbackUrl = mailGate.getPublicSettings().domain
            ? `https://${mailGate.getPublicSettings().domain}/`
            : `http://127.0.0.1:${proxyState.port}/`
          startupMailFallbackTimer = setTimeout(() => {
            startupMailFallbackTimer = null
            sendStartupMailOnce(fallbackUrl)
          }, 20000)
          if (typeof startupMailFallbackTimer.unref === 'function') startupMailFallbackTimer.unref()
        }
      })
      server.on('error', (err) => {
        const msg = String((err && (err.code || err.message)) || err)
        try { ctx.logger?.warn?.(`dsh-mobile-qr-login: reverse proxy error on ${host}: ${msg}`) } catch {}
        if (created.every((s) => !s.listening)) {
          proxyState.error = msg
          if (boundHosts.length === 0) proxyState.running = false
        }
      })
      try {
        server.listen(listenPort, host)
        created.push(server)
      } catch (err) {
        proxyState.error = String((err && (err.code || err.message)) || err)
      }
    }
    return created
  }

  const proxyServers = startProxyServers()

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

      const primaryUrl = proxyState.running
        ? (boundHosts.includes(tailscaleIp) && tailscaleIp
            ? `http://${formatHostForUrl(tailscaleIp)}:${listenPort}/`
            : `http://${formatHostForUrl(proxyState.host)}:${listenPort}/`)
        : null
      const allProxyUrls = proxyState.running
        ? boundHosts.map((h) => `http://${formatHostForUrl(h)}:${listenPort}/`)
        : []
      const tokenValue = new URL(tokenUrl).searchParams.get('token') || ''

      res.writeHead(200, headers)
      res.end(JSON.stringify({
        url: target.href,
        token: tokenValue,
        proxyUrl: primaryUrl,
        proxyUrls: allProxyUrls,
        mailGateEnabled: mailGate.enabled,
        tunnel: tunnelManager.getStatus(),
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

  const gateConfigHandler = (req, res) => {
    const headers = { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' }
    const method = String(req.method || 'GET').toUpperCase()
    try {
      if (method === 'GET') {
        res.writeHead(200, headers)
        res.end(JSON.stringify({ ...mailGate.getPublicSettings(), tunnel: tunnelManager.getStatus() }))
        return
      }
      if (method !== 'POST') {
        res.writeHead(405, headers)
        res.end(JSON.stringify({ error: 'Method Not Allowed' }))
        return
      }
      const host = String(req.headers.host || '').trim()
      const origin = String(req.headers.origin || '').trim()
      const sfs = String(req.headers['sec-fetch-site'] || '').toLowerCase()
      let originMismatch = false
      if (origin) {
        try { originMismatch = new URL(origin).host !== host } catch { originMismatch = true }
      }
      if (sfs === 'cross-site' || originMismatch) {
        res.writeHead(403, headers)
        res.end(JSON.stringify({ error: 'Cross-origin settings update forbidden' }))
        return
      }
      let body = ''
      let finished = false
      const timer = setTimeout(() => {
        if (!finished) { finished = true; try { req.destroy() } catch {} }
      }, 10000)
      req.on('data', (c) => {
        body += c.toString('utf8')
        if (body.length > 16384 && !finished) { finished = true; clearTimeout(timer); res.writeHead(413, headers); res.end(JSON.stringify({ error: 'Payload too large' })); req.destroy() }
      })
      req.on('error', () => { if (!finished) { finished = true; clearTimeout(timer) } })
      req.on('end', () => {
        if (finished) return
        finished = true
        clearTimeout(timer)
        let parsed = {}
        try { parsed = body ? JSON.parse(body) : {} } catch {
          res.writeHead(400, headers); res.end(JSON.stringify({ error: 'Invalid JSON body' })); return
        }
        const emailRe = /^[^\s@]{1,64}@[^\s@]{1,190}$/
        if (parsed.sender !== undefined && parsed.sender !== '' && !emailRe.test(String(parsed.sender).trim())) {
          res.writeHead(400, headers); res.end(JSON.stringify({ error: 'sender 发件邮箱格式不正确' })); return
        }
        if (parsed.receiver !== undefined && parsed.receiver !== '' && !emailRe.test(String(parsed.receiver).trim())) {
          res.writeHead(400, headers); res.end(JSON.stringify({ error: 'receiver 收件邮箱格式不正确' })); return
        }
        if (parsed.domain !== undefined && String(parsed.domain).trim() !== '') {
          const hostOnly = String(parsed.domain).trim().toLowerCase().replace(/^https?:\/\//, '').split('/')[0].replace(/:\d+$/, '')
          if (!/^(?=.{1,253}$)([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)*[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/.test(hostOnly)) {
            res.writeHead(400, headers); res.end(JSON.stringify({ error: 'domain 域名格式不正确（例如 dsh.example.com）' })); return
          }
        }
        if (parsed.email !== undefined && String(parsed.email).trim() !== '' && !emailRe.test(String(parsed.email).trim())) {
          res.writeHead(400, headers); res.end(JSON.stringify({ error: 'email 邮箱格式不正确' })); return
        }
        const prev = mailGate.getPublicSettings()
        const wantEnabled = typeof parsed.enabled === 'boolean' ? parsed.enabled : prev.enabled
        const senderNow = typeof parsed.sender === 'string' ? parsed.sender.trim() : prev.sender
        const receiverNow = typeof parsed.receiver === 'string' ? parsed.receiver.trim() : prev.receiver
        const passReady = (typeof parsed.smtpPass === 'string' && parsed.smtpPass.trim().length > 0) || prev.hasSmtpPass
        if (wantEnabled) {
          if (!senderNow || !receiverNow || !passReady) {
            res.writeHead(400, headers)
            res.end(JSON.stringify({ error: '开启邮箱门需先完整填写 sender、receiver 和 SMTP 授权码（或已保存过授权码）' }))
            return
          }
        }
        const prevInfo = mailGate.getPublicSettings()
        const prevPath = prevInfo.cloudflaredPath || ''
        const prevDomain = prevInfo.domain || ''
        const out = mailGate.updateSettings(parsed)
        const pathChanged = typeof parsed.cloudflaredPath === 'string' && parsed.cloudflaredPath.trim() !== prevPath
        const domainChanged = typeof parsed.domain === 'string' && (out.domain || '') !== prevDomain
        if ((pathChanged || domainChanged) && (out.autoTunnel || out.domain)) tunnelManager.restart()
        else syncTunnel()
        res.writeHead(200, headers)
        res.end(JSON.stringify({ ...out, tunnel: tunnelManager.getStatus() }))
      })
    } catch (err) {
      if (!res.headersSent) { res.writeHead(500, headers); res.end(JSON.stringify({ error: String(err && err.message || err) })) }
    }
  }

  ctx.effect(
    () => ctx.webServer.register({ kind: 'exact', path: ROUTE_PATH, auth: 'required', handler }),
    'mobile-qr-login: /api/mobile-qr/token',
  )
  ctx.effect(
    () => ctx.webServer.register({ kind: 'exact', path: GATE_CONFIG_ROUTE, auth: 'required', handler: gateConfigHandler }),
    'mobile-qr-login: /api/mobile-qr/gate-config',
  )

  ctx.effect(
    () => ctx.webServer.register({ kind: 'exact', path: DOWNLOAD_ROUTE_PATH, handler: createDownloadHandler(ctx) }),
    'mobile-qr-login: /api/mobile-qr/download',
  )

  ctx.effect(() => {
    return () => {
      disposed = true
      startupStopped = true
      if (startupMailTimer) clearTimeout(startupMailTimer)
      if (startupMailFallbackTimer) clearTimeout(startupMailFallbackTimer)
      tunnelManager.stop()
      mailGate.close()
      clearInterval(sweepInterval)
      failMap.clear()
      wsHits.clear()
      for (const s of activeUpgradeSockets) {
        try { s.destroy() } catch {}
      }
      activeUpgradeSockets.clear()
      for (const s of proxyServers) {
        try {
          s.close()
          s.closeAllConnections?.()
        } catch {
          // Already closed.
        }
      }
    }
  }, 'mobile-qr-login: built-in reverse proxy')
}
