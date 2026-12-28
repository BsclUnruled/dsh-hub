import nodeFs from 'node:fs'
import nodeOs from 'node:os'
import nodePath from 'node:path'
import crypto from 'node:crypto'
import nodemailer from 'nodemailer'
import { RateLimiterMemory } from 'rate-limiter-flexible'

const AUTH_COOKIE = 'dsh-gw-auth'
const FLASH_COOKIE = 'dsh-gw-flash'
const NEXT_COOKIE = 'dsh-gw-next'
const DEFAULT_CONFIG_FILE = nodePath.join(nodeOs.homedir(), '.dsh', 'mobile-qr-gate.json')

const FLASH_MESSAGES = {
  sent: { kind: 'ok', text: '验证码已发送到机主邮箱，10 分钟内有效。请查收邮件（手机通知栏也可能直接显示数字）。' },
  sending: { kind: 'info', text: '上一封邮件正在发送中，请稍等几秒，不要重复点击。' },
  badcode: { kind: 'err', text: '验证码不正确，请核对邮件后重新输入。' },
  expired: { kind: 'err', text: '验证码已过期或已使用，请点击上方按钮重新发送。' },
  attempts: { kind: 'err', text: '该验证码已连续输错达到上限，已作废。请重新发送新验证码。' },
  vlock: { kind: 'err', text: '验证码错误次数过多，已临时锁定 15 分钟。请稍后再试。' },
  sendcool: { kind: 'err', text: '发送太频繁了，请至少等待 1 分钟后再点重新发送。' },
  sendglobal: { kind: 'err', text: '最近一段时间发送的验证码过多，为防止骚扰已暂停发送，请 10 分钟后再试。' },
  sendfail: { kind: 'err', text: '邮件发送失败，请稍后重试。如果一直失败，请联系电脑主人检查发信配置。' },
  setup: { kind: 'err', text: '网关发信功能尚未配置完成，请联系电脑主人完成本地邮箱配置后再使用。' },
  badorigin: { kind: 'err', text: '请求来源校验未通过。请刷新页面后重试。' },
}

const CODE_TTL_MS = 10 * 60 * 1000
const MAX_BODY_BYTES = 8192

function normalizeDomainHost(raw) {
  if (typeof raw !== 'string') return ''
  let s = raw.trim().toLowerCase()
  if (!s) return ''
  if (s.includes('://')) {
    try { s = new URL(s).host.toLowerCase() } catch { return '' }
  }
  s = s.split('/')[0].replace(/:\d+$/, '')
  if (!/^(?=.{1,253}$)([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)*[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/.test(s)) return ''
  return s
}

function isValidEmail(v) {
  return typeof v === 'string' && v.length <= 254 && /^[^\s@]{1,64}@[^\s@]{1,190}$/.test(v)
}

function inferSmtpSettings(senderEmail) {
  const domain = String(senderEmail || '').split('@')[1]?.toLowerCase() || ''
  if (domain === 'qq.com' || domain === 'foxmail.com') return { host: 'smtp.qq.com', port: 465, secure: true }
  if (domain === '163.com') return { host: 'smtp.163.com', port: 465, secure: true }
  if (domain === '126.com') return { host: 'smtp.126.com', port: 465, secure: true }
  if (domain === 'gmail.com') return { host: 'smtp.gmail.com', port: 465, secure: true }
  if (domain === 'aliyun.com') return { host: 'smtp.aliyun.com', port: 465, secure: true }
  if (['outlook.com', 'hotmail.com', 'live.com', 'msn.com'].includes(domain)) {
    return { host: 'smtp.office365.com', port: 587, secure: false }
  }
  return { host: domain ? `smtp.${domain}` : 'smtp.qq.com', port: 465, secure: true }
}

function maskEmail(email) {
  if (!isValidEmail(email)) return ''
  const at = email.lastIndexOf('@')
  return `${email.slice(0, 1)}***@${email.slice(at + 1)}`
}

function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]))
}

function parseCookies(header) {
  const list = []
  if (typeof header !== 'string') return list
  for (const part of header.split(';')) {
    const idx = part.indexOf('=')
    if (idx <= 0) continue
    list.push({ name: part.slice(0, idx).trim(), value: part.slice(idx + 1).trim() })
  }
  return list
}

function singleCookie(header, name) {
  const matches = parseCookies(header).filter((c) => c.name === name)
  return matches.length === 1 ? matches[0].value : null
}

function serializeCookie(name, value, { maxAgeSec, secure = false, path = '/' } = {}) {
  const parts = [`${name}=${value}`, `Path=${path}`, 'HttpOnly', 'SameSite=Strict']
  if (Number.isFinite(maxAgeSec)) parts.push(`Max-Age=${Math.floor(maxAgeSec)}`)
  if (secure) parts.push('Secure')
  return parts.join('; ')
}

function hmacB64Url(secret, text) {
  return crypto.createHmac('sha256', secret).update(text).digest('base64url')
}

function safeEqualText(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string' || a.length !== b.length) return false
  const ba = Buffer.from(a, 'utf8')
  const bb = Buffer.from(b, 'utf8')
  if (ba.length !== bb.length) return false
  return crypto.timingSafeEqual(ba, bb)
}

function codeDigest(secret, code, expiresAt) {
  return crypto.createHmac('sha256', secret).update(`email-gate-code|${code}|${expiresAt}`).digest()
}

function safeNextPath(raw) {
  if (typeof raw !== 'string' || raw.length === 0 || raw.length > 1024) return '/'
  if (!raw.startsWith('/') || raw.startsWith('//') || raw.includes('\\') || /[\r\n]/.test(raw)) return '/'
  const pathname = raw.split('?')[0]
  if (pathname === '/__gate' || pathname.startsWith('/__gate/')) return '/'
  return raw
}

function readLimitedBody(req, maxBytes = MAX_BODY_BYTES, timeoutMs = 10000) {
  return new Promise((resolve) => {
    let done = false
    let total = 0
    const chunks = []
    const finish = (val) => {
      if (done) return
      done = true
      clearTimeout(timer)
      resolve(val)
    }
    const timer = setTimeout(() => {
      finish(null)
      try { req.destroy() } catch {}
    }, timeoutMs)
    if (typeof timer.unref === 'function') timer.unref()
    const cl = Number(req.headers['content-length'] || 0)
    if (Number.isFinite(cl) && cl > maxBytes) { finish(null); return }
    req.on('data', (chunk) => {
      if (done) return
      total += chunk.length
      if (total > maxBytes) { finish(null); try { req.destroy() } catch {}; return }
      chunks.push(chunk)
    })
    req.on('end', () => finish(Buffer.concat(chunks).toString('utf8')))
    req.on('error', () => finish(null))
    req.on('aborted', () => finish(null))
    req.on('close', () => { if (!req.complete) finish(null) })
  })
}

function resolveRaw(opts, diskRaw) {
  const cfg = opts.config && typeof opts.config === 'object' ? opts.config : {}
  const base = { ...(diskRaw || {}) }
  // Programmatic overrides (tests / host config) for specific non-secret fields:
  for (const k of ['enabled', 'autoTunnel', 'cloudflaredPath', 'domain', 'namedTunnelUuid', 'namedTunnelCredentialsFile', 'sender', 'receiver', 'recipientEmail', 'cookieSecret', 'cookieEpoch', 'cookieMaxAgeSec', 'fromName']) {
    if (cfg[k] !== undefined) base[k] = cfg[k]
  }
  if (cfg.email !== undefined) base.receiver = cfg.email
  if (cfg.smtp && typeof cfg.smtp === 'object') base.smtp = { ...(base.smtp || {}), ...cfg.smtp }
  if (cfg.transport) base.transport = cfg.transport
  if (base.smtpPass && (!base.smtp || !base.smtp.pass)) {
    base.smtp = { ...(base.smtp || {}), pass: base.smtpPass }
  }
  return base
}

function persistRaw(configFile, raw) {
  const dir = nodePath.dirname(configFile)
  nodeFs.mkdirSync(dir, { recursive: true })
  const clean = { ...raw }
  delete clean.transport // never persist test/mock transport objects
  const tmp = `${configFile}.tmp-${process.pid}`
  nodeFs.writeFileSync(tmp, JSON.stringify(clean, null, 2) + '\n', { mode: 0o600 })
  nodeFs.renameSync(tmp, configFile)
  nodeFs.chmodSync(configFile, 0o600)
}

function buildState(opts, raw) {
  const configFile = (typeof opts.config?.configFile === 'string' && opts.config.configFile.trim())
    ? opts.config.configFile.trim()
    : (raw.__configFile || DEFAULT_CONFIG_FILE)
  const enabled = raw.enabled === true
  const autoTunnel = raw.autoTunnel === true
  const sessionBoundToBoot = raw.sessionBoundToBoot !== false
  const cloudflaredPath = typeof raw.cloudflaredPath === 'string' ? raw.cloudflaredPath.trim().slice(0, 300) : ''
  const domain = normalizeDomainHost(raw.domain || '')
  const sender = typeof raw.sender === 'string' && raw.sender.trim() ? raw.sender.trim() : (raw.smtp?.user || '').trim()
  const receiver = (typeof raw.receiver === 'string' && raw.receiver.trim() ? raw.receiver.trim() : '') || (raw.recipientEmail || '').trim()
  const smtpRaw = raw.smtp && typeof raw.smtp === 'object' ? raw.smtp : {}
  const autoSmtp = inferSmtpSettings(sender)
  const smtp = {
    host: typeof smtpRaw.host === 'string' && smtpRaw.host.trim() ? smtpRaw.host.trim() : autoSmtp.host,
    port: Number.isInteger(Number(smtpRaw.port)) && Number(smtpRaw.port) > 0 && Number(smtpRaw.port) <= 65535 ? Number(smtpRaw.port) : autoSmtp.port,
    secure: typeof smtpRaw.secure === 'boolean' ? smtpRaw.secure : autoSmtp.secure,
  }
  const transport = raw.transport && typeof raw.transport.sendMail === 'function' ? raw.transport : null
  const smtpPass = typeof smtpRaw.pass === 'string' ? smtpRaw.pass : ''
  const smtpUser = smtpRaw.user || sender
  const smtpReady = transport || (smtp.host && smtpUser && smtpPass.length > 0)

  let cookieSecret = typeof raw.cookieSecret === 'string' && raw.cookieSecret.length >= 32 ? raw.cookieSecret : ''
  let persistNeeded = !raw.cookieSecret || raw.cookieSecret !== cookieSecret
  if (!cookieSecret) { cookieSecret = crypto.randomBytes(32).toString('hex'); persistNeeded = true }

  let error = null
  if (enabled) {
    if (!isValidEmail(sender) && !transport) error = 'sender 发件邮箱未填写或格式不正确'
    else if (!isValidEmail(receiver)) error = 'receiver 收件邮箱未填写或格式不正确'
    else if (!smtpReady) error = 'smtpPass（SMTP 授权码）未填写'
  }

  let transporter = null
  if (!error && enabled) {
    try {
      transporter = transport || nodemailer.createTransport({
        host: smtp.host,
        port: smtp.port,
        secure: smtp.secure,
        auth: { user: smtpUser, pass: smtpPass },
        connectionTimeout: 15000,
        greetingTimeout: 15000,
        socketTimeout: 20000,
        tls: { minVersion: 'TLSv1.2' },
      })
    } catch (err) {
      error = `创建邮件发送器失败：${String(err && err.message || err).slice(0, 100)}`
    }
  }

  if (persistNeeded) {
    try { persistRaw(configFile, { ...raw, cookieSecret, sender, receiver }) } catch (e) {
      if (enabled && !error) error = `无法保存网关密钥文件：${String(e && e.message || e).slice(0, 80)}`
    }
  }

  return {
    enabled,
    sessionBoundToBoot,
    autoTunnel,
    cloudflaredPath,
    domain,
    namedTunnelUuid: typeof raw.namedTunnelUuid === 'string' ? raw.namedTunnelUuid.trim() : '',
    namedTunnelCredentialsFile: typeof raw.namedTunnelCredentialsFile === 'string' ? raw.namedTunnelCredentialsFile.trim() : '',
    error: enabled ? error : null,
    sender,
    recipientEmail: receiver,
    smtpPass,
    smtpHost: smtp.host,
    smtpPort: smtp.port,
    fromEmailAddress: (smtpRaw.from && isValidEmail(smtpRaw.from)) ? smtpRaw.from.trim() : (smtpUser || 'test-sender@example.invalid'),
    fromName: typeof raw.fromName === 'string' && raw.fromName.trim() ? raw.fromName.trim() : 'DSH Gate',
    cookieSecret,
    cookieEpoch: Number.isInteger(Number(raw.cookieEpoch)) ? Number(raw.cookieEpoch) : 1,
    cookieMaxAgeSec: Number.isInteger(Number(raw.cookieMaxAgeSec)) && Number(raw.cookieMaxAgeSec) >= 3600 ? Number(raw.cookieMaxAgeSec) : (sessionBoundToBoot ? 24 * 3600 : 30 * 24 * 3600),
    transporter,
  }
}

function renderGateHtml({ maskedTo, flashKey, ready }) {
  const flash = flashKey && FLASH_MESSAGES[flashKey] ? FLASH_MESSAGES[flashKey] : null
  const flashColor = flash ? (flash.kind === 'ok' ? '#166534' : flash.kind === 'err' ? '#b91c1c' : '#1d4ed8') : ''
  const flashBg = flash ? (flash.kind === 'ok' ? '#dcfce7' : flash.kind === 'err' ? '#fee2e2' : '#dbeafe') : ''
  const banner = flash ? `<div class="banner" role="status">${escapeHtml(flash.text)}</div>` : ''

  return `<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<meta name="color-scheme" content="light dark">
<meta name="referrer" content="same-origin">
<title>安全网关验证</title>
<style>
:root { color-scheme: light dark; font-family: system-ui, -apple-system, "Segoe UI", "PingFang SC", "Microsoft YaHei", sans-serif; }
* { box-sizing: border-box; }
body { margin: 0; min-height: 100vh; min-height: 100dvh; display: flex; align-items: center; justify-content: center; padding: 20px; background: #f1f5f9; color: #0f172a; }
@media (prefers-color-scheme: dark) {
  body { background: #0b1220; color: #f1f5f9; }
  .card { background: #162033 !important; border-color: #2a3852 !important; box-shadow: none !important; }
  .sub, .meta { color: #94a3b8 !important; }
  input { background: #0f172a !important; color: #f8fafc !important; border-color: #3b4b66 !important; }
}
.card { width: 100%; max-width: 400px; background: #ffffff; border: 1px solid #e2e8f0; border-radius: 18px; padding: 28px 22px; box-shadow: 0 10px 30px rgba(15,23,42,.08); }
h1 { margin: 0 0 10px; font-size: 22px; line-height: 1.3; }
.sub { margin: 0 0 18px; font-size: 15px; line-height: 1.6; color: #475569; }
.meta { margin: 0 0 16px; font-size: 14px; color: #64748b; word-break: break-all; }
.banner { margin: 0 0 18px; padding: 12px 14px; border-radius: 10px; font-size: 15px; line-height: 1.5; background: ${flashBg || '#e2e8f0'}; color: ${flashColor || '#0f172a'}; }
button { display: block; width: 100%; min-height: 50px; margin-top: 14px; border: 0; border-radius: 12px; font-size: 17px; font-weight: 600; cursor: pointer; -webkit-tap-highlight-color: transparent; }
.send-btn { background: #2563eb; color: #ffffff; }
.verify-btn { background: #16a34a; color: #ffffff; }
label { display: block; margin: 24px 0 8px; font-size: 15px; font-weight: 600; }
input { display: block; width: 100%; height: 54px; padding: 0 14px; border: 2px solid #cbd5e1; border-radius: 12px; font-size: 24px; letter-spacing: 6px; text-align: center; font-variant-numeric: tabular-nums; }
input:focus { outline: 2px solid #2563eb; outline-offset: 2px; border-color: #2563eb; }
.divider { margin-top: 22px; padding-top: 6px; border-top: 1px dashed rgba(148,163,184,.35); }
</style>
</head>
<body>
<main class="card">
  <h1>进入前的安全验证</h1>
  <p class="sub">此入口受机主邮箱保护。点击下方按钮获取 6 位验证码，验证通过后才能访问后续登录页面。</p>
  ${ready ? `<p class="meta">接收邮箱：<strong>${escapeHtml(maskedTo)}</strong></p>` : ''}
  ${banner}
  ${ready ? `
  <form method="post" action="/__gate/send">
    <button type="submit" class="send-btn">发送验证码到机主邮箱</button>
  </form>
  <div class="divider">
    <form method="post" action="/__gate/verify">
      <label for="code">输入 6 位数字验证码</label>
      <input id="code" name="code" type="text" inputmode="numeric" pattern="[0-9]{6}" autocomplete="one-time-code" minlength="6" maxlength="6" required placeholder="000000" autocapitalize="off" autocorrect="off" spellcheck="false">
      <button type="submit" class="verify-btn">验证并进入</button>
    </form>
  </div>` : ''}
</main>
</body>
</html>`
}

export function createMailGate(opts) {
  const logger = opts.logger || { warn: () => {} }
  const configFile = (typeof opts.config?.configFile === 'string' && opts.config.configFile.trim())
    ? opts.config.configFile.trim()
    : DEFAULT_CONFIG_FILE

  let diskRaw = {}
  try {
    if (nodeFs.existsSync(configFile)) diskRaw = JSON.parse(nodeFs.readFileSync(configFile, 'utf8'))
  } catch (err) {
    diskRaw = {}
  }
  let rawState = resolveRaw(opts, diskRaw)
  let current = buildState(opts, { ...rawState, cookieSecret: rawState.cookieSecret || undefined })
  let rawPersistCache = { ...rawState, cookieSecret: current.cookieSecret }
  if (!rawPersistCache.sender && current.sender) rawPersistCache.sender = current.sender
  if (!rawPersistCache.receiver && current.recipientEmail) rawPersistCache.receiver = current.recipientEmail

  const bootId = crypto.randomBytes(16).toString('hex')
  let closed = false
  let currentCode = null
  const sendInFlightRef = { value: false }
  const sendIpLimiter = new RateLimiterMemory({ points: 3, duration: 60, blockDuration: 60 })
  const sendGlobalLimiter = new RateLimiterMemory({ points: 6, duration: 600, blockDuration: 600 })
  const verifyLimiter = new RateLimiterMemory({ points: 8, duration: 300, blockDuration: 900 })

  const publicSettings = () => ({
    enabled: !!current.enabled,
    sessionBoundToBoot: !!current.sessionBoundToBoot,
    autoTunnel: !!current.autoTunnel,
    cloudflaredPath: current.cloudflaredPath || '',
    domain: current.domain || '',
    namedTunnelUuid: current.namedTunnelUuid || '',
    namedTunnelCredentialsFile: current.namedTunnelCredentialsFile || '',
    email: current.recipientEmail || '',
    sender: current.sender || '',
    receiver: current.recipientEmail || '',
    hasSmtpPass: !!current.smtpPass,
    smtpHost: current.smtpHost || '',
    smtpPort: current.smtpPort || 0,
    ready: !!(current.enabled && !current.error && current.transporter),
    error: current.error || null,
  })

  const effectiveKey = () => current.sessionBoundToBoot
    ? crypto.createHmac('sha256', current.cookieSecret).update(`boot-session|${bootId}`).digest('hex')
    : current.cookieSecret
  const expectedAuthSig = (exp) => hmacB64Url(effectiveKey(), `gw-auth|${exp}|${current.cookieEpoch}`)

  function hasValidAuth(req) {
    if (closed) return false
    const raw = singleCookie(req.headers.cookie, AUTH_COOKIE)
    if (!raw) return false
    const parts = raw.split('.')
    const ver = current.sessionBoundToBoot ? 'v2' : 'v1'
    if (parts.length !== 3 || parts[0] !== ver) return false
    const exp = Number(parts[1])
    if (!Number.isInteger(exp) || exp <= Date.now() || exp > Date.now() + 40 * 24 * 3600 * 1000) return false
    return safeEqualText(parts[2], expectedAuthSig(exp))
  }

  function makeAuthCookie(externalHttps) {
    const exp = Date.now() + current.cookieMaxAgeSec * 1000
    const ver = current.sessionBoundToBoot ? 'v2' : 'v1'
    const value = `${ver}.${exp}.${expectedAuthSig(exp)}`
    return serializeCookie(AUTH_COOKIE, value, { maxAgeSec: current.cookieMaxAgeSec, secure: externalHttps, path: '/' })
  }

  function sendHtml(res, status, html, extraCookies = []) {
    const headers = {
      'Content-Type': 'text/html; charset=utf-8',
      'Cache-Control': 'no-store, no-cache, must-revalidate',
      'Pragma': 'no-cache',
      'Content-Security-Policy': "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'",
      'X-Frame-Options': 'DENY',
      'Referrer-Policy': 'same-origin',
      'X-Content-Type-Options': 'nosniff',
      'Connection': 'close',
    }
    if (extraCookies.length) headers['Set-Cookie'] = extraCookies
    res.writeHead(status, headers)
    res.end(html)
  }

  function sendRedirect(res, location, extraCookies = []) {
    res.writeHead(303, {
      'Location': location,
      'Cache-Control': 'no-store',
      'Connection': 'close',
      ...(extraCookies.length ? { 'Set-Cookie': extraCookies } : {}),
    })
    res.end()
  }

  function sendJson(res, status, obj) {
    res.writeHead(status, {
      'Content-Type': 'application/json; charset=utf-8',
      'Cache-Control': 'no-store',
      'Connection': 'close',
    })
    res.end(JSON.stringify(obj))
  }

  function requestPathname(urlText) {
    try { return new URL(String(urlText || '/'), 'http://gw.invalid').pathname } catch { return '/' }
  }

  async function handleSend(req, res) {
    const externalHttps = opts.externalIsHttps(req)
    const externalProto = externalHttps ? 'https' : 'http'
    const flash = (k) => serializeCookie(FLASH_COOKIE, k, { maxAgeSec: 120, secure: externalHttps, path: '/__gate' })
    try { req.resume() } catch {}
    if (!current.enabled) { sendJson(res, 404, { error: 'Not found' }); return }
    if (!current.transporter) { sendRedirect(res, '/__gate', [flash('setup')]); return }

    const verdict = opts.verifyBrowserRequest(req, externalProto, false)
    if (!verdict.ok) {
      sendHtml(res, 403, renderGateHtml({ maskedTo: maskEmail(current.recipientEmail), flashKey: 'badorigin', ready: !current.error }), [])
      return
    }
    if (sendInFlightRef.value) { sendRedirect(res, '/__gate', [flash('sending')]); return }
    const ipKey = opts.clientIpKey(req)
    try {
      await sendIpLimiter.consume(ipKey)
      await sendGlobalLimiter.consume('global')
    } catch (rej) {
      const global = rej && typeof rej.msBeforeNext === 'number' && rej.msBeforeNext > 60000
      sendRedirect(res, '/__gate', [flash(global ? 'sendglobal' : 'sendcool')])
      return
    }

    sendInFlightRef.value = true
    const code = String(crypto.randomInt(0, 1000000)).padStart(6, '0')
    const expiresAt = Date.now() + CODE_TTL_MS
    let sentOk = false
    let timeoutTimer = null
    try {
      await Promise.race([
        current.transporter.sendMail({
          from: { name: current.fromName, address: current.fromEmailAddress },
          to: current.recipientEmail,
          subject: `DSH 登录验证码：${code}（10分钟内有效）`,
          text: `你的 DSH 安全网关登录验证码是：${code}\n\n有效期 10 分钟，验证通过后立即失效。\n若非本人操作，请忽略本邮件，切勿向任何人透露此验证码。`,
          html: `<div style="font-family:system-ui,sans-serif;font-size:16px;color:#0f172a;padding:16px"><p>你的 DSH 安全网关登录验证码是：</p><p style="font-size:32px;font-weight:700;letter-spacing:6px;margin:16px 0">${code}</p><p style="color:#64748b;font-size:14px">有效期 10 分钟，验证通过后立即失效。<br>若非本人操作，请忽略本邮件，切勿向任何人透露此验证码。</p></div>`,
        }),
        new Promise((_, reject) => { timeoutTimer = setTimeout(() => reject(new Error('send timeout')), 25000); if (typeof timeoutTimer.unref === 'function') timeoutTimer.unref() }),
      ])
      sentOk = true
    } catch (err) {
      logger.warn?.(`dsh-mobile-qr-login: email gate send failed (${String(err && (err.code || err.message) || 'error').slice(0, 120)})`)
      sentOk = false
    } finally {
      if (timeoutTimer) clearTimeout(timeoutTimer)
      sendInFlightRef.value = false
    }

    if (sentOk) {
      currentCode = { hash: codeDigest(current.cookieSecret, code, expiresAt), expiresAt, attemptsLeft: 5 }
      sendRedirect(res, '/__gate', [flash('sent')])
    } else {
      sendRedirect(res, '/__gate', [flash('sendfail')])
    }
  }

  async function handleVerify(req, res) {
    const externalHttps = opts.externalIsHttps(req)
    const externalProto = externalHttps ? 'https' : 'http'
    const flash = (k) => serializeCookie(FLASH_COOKIE, k, { maxAgeSec: 120, secure: externalHttps, path: '/__gate' })
    if (!current.enabled) { sendJson(res, 404, { error: 'Not found' }); return }
    if (!current.transporter) { sendRedirect(res, '/__gate', [flash('setup')]); return }

    const verdict = opts.verifyBrowserRequest(req, externalProto, false)
    if (!verdict.ok) {
      try { req.resume() } catch {}
      sendHtml(res, 403, renderGateHtml({ maskedTo: maskEmail(current.recipientEmail), flashKey: 'badorigin', ready: !current.error }), [])
      return
    }
    const ipKey = opts.clientIpKey(req)
    try {
      await verifyLimiter.consume(ipKey)
    } catch {
      try { req.resume() } catch {}
      sendRedirect(res, '/__gate', [flash('vlock')])
      return
    }

    const ctype = String(req.headers['content-type'] || '').split(';')[0].trim().toLowerCase()
    if (ctype && ctype !== 'application/x-www-form-urlencoded') {
      try { req.resume() } catch {}
      sendJson(res, 415, { error: 'Unsupported Media Type' })
      return
    }
    const rawBody = await readLimitedBody(req)
    if (rawBody === null) {
      if (!res.writableEnded && !res.destroyed) sendJson(res, 408, { error: 'Request timeout or invalid body' })
      return
    }
    const code = String(new URLSearchParams(rawBody).get('code') || '').trim()
    if (!/^\d{6}$/.test(code)) { sendRedirect(res, '/__gate', [flash('badcode')]); return }
    if (!currentCode) { sendRedirect(res, '/__gate', [flash('expired')]); return }
    if (Date.now() >= currentCode.expiresAt) { currentCode = null; sendRedirect(res, '/__gate', [flash('expired')]); return }

    const givenHash = codeDigest(current.cookieSecret, code, currentCode.expiresAt)
    if (!crypto.timingSafeEqual(givenHash, currentCode.hash)) {
      currentCode.attemptsLeft--
      if (currentCode.attemptsLeft <= 0) { currentCode = null; sendRedirect(res, '/__gate', [flash('attempts')]) }
      else sendRedirect(res, '/__gate', [flash('badcode')])
      return
    }

    currentCode = null
    const nextRaw = singleCookie(req.headers.cookie, NEXT_COOKIE)
    let next = '/'
    if (nextRaw) { try { next = safeNextPath(decodeURIComponent(nextRaw)) } catch { next = '/' } }
    const clearFlash = serializeCookie(FLASH_COOKIE, '', { maxAgeSec: 0, secure: externalHttps, path: '/__gate' })
    const clearNext = serializeCookie(NEXT_COOKIE, '', { maxAgeSec: 0, secure: externalHttps, path: '/__gate' })
    res.writeHead(303, {
      'Location': next,
      'Cache-Control': 'no-store',
      'Set-Cookie': [makeAuthCookie(externalHttps), clearFlash, clearNext],
    })
    res.end()
  }

  return {
    get enabled() { return !!current.enabled },
    async sendMailToReceiver({ subject, text, html } = {}) {
      if (!current.transporter) return { ok: false, error: '发信器未就绪（请检查发信邮箱和授权码）' }
      if (!isValidEmail(current.recipientEmail)) return { ok: false, error: 'receiver 收件邮箱无效' }
      const safeSubject = String(subject || 'DSH 代理域名通知').slice(0, 200)
      try {
        await Promise.race([
          current.transporter.sendMail({
            from: { name: current.fromName, address: current.fromEmailAddress },
            to: current.recipientEmail,
            subject: safeSubject,
            text: String(text || '').slice(0, 8000),
            ...(html ? { html: String(html).slice(0, 16000) } : {}),
          }),
          new Promise((_, reject) => {
            const t = setTimeout(() => reject(new Error('mail send timeout')), 25000)
            if (typeof t.unref === 'function') t.unref()
          }),
        ])
        return { ok: true }
      } catch (err) {
        return { ok: false, error: String(err && (err.code || err.message) || 'send error').slice(0, 120) }
      }
    },
    allowUpgrade(req) {
      if (!current.enabled) return true
      return hasValidAuth(req)
    },
    getPublicSettings: publicSettings,
    async sendStartupVerificationEmail(publicUrl) {
      if (!current.transporter) return { ok: false, error: '发信器未就绪' }
      if (!isValidEmail(current.recipientEmail)) return { ok: false, error: '收件邮箱未配置或无效' }
      const code = String(crypto.randomInt(0, 1000000)).padStart(6, '0')
      const expiresAt = Date.now() + CODE_TTL_MS
      const urlText = String(publicUrl || '').slice(0, 500)
      let sentOk = false
      let timeoutTimer = null
      try {
        await Promise.race([
          current.transporter.sendMail({
            from: { name: current.fromName, address: current.fromEmailAddress },
            to: current.recipientEmail,
            subject: `DSH 网关已启动，请验证登录（验证码：${code}）`,
            text: [
              'DSH 已重新启动，之前签发的网关验证已失效，请重新验证一次。',
              '',
              `访问地址：${urlText}`,
              `本次启动验证码：${code}（10 分钟内有效，验证一次后即作废）`,
              '',
              '如果打开页面时验证码已过期，点击页面上的「发送验证码到机主邮箱」即可获取新验证码。',
            ].join('\n'),
            html: `<div style="font-family:system-ui,-apple-system,sans-serif;font-size:15px;line-height:1.7;color:#0f172a;padding:16px"><h3 style="margin:0 0 10px">DSH 已重新启动，请重新验证</h3><p>之前签发的网关验证已失效。本次访问地址：</p><p style="font-size:17px;font-weight:700;word-break:break-all;background:#f1f5f9;padding:10px;border-radius:8px"><a href="${escapeHtml(urlText)}" style="color:#2563eb;text-decoration:none">${escapeHtml(urlText)}</a></p><p>本次启动验证码（10 分钟内有效，用一次即作废）：</p><p style="font-size:32px;font-weight:700;letter-spacing:6px;margin:12px 0">${code}</p><p style="color:#64748b;font-size:13px">若验证码已过期，打开上方页面点「发送验证码到机主邮箱」获取新码即可。</p></div>`,
          }),
          new Promise((_, reject) => { timeoutTimer = setTimeout(() => reject(new Error('startup mail timeout')), 25000); if (typeof timeoutTimer.unref === 'function') timeoutTimer.unref() }),
        ])
        sentOk = true
      } catch (err) {
        logger.warn?.(`dsh-mobile-qr-login: startup email send failed (${String(err && (err.code || err.message) || 'error').slice(0, 100)})`)
        sentOk = false
      } finally {
        if (timeoutTimer) clearTimeout(timeoutTimer)
      }
      if (sentOk) {
        currentCode = { hash: codeDigest(current.cookieSecret, code, expiresAt), expiresAt, attemptsLeft: 5 }
        return { ok: true }
      }
      return { ok: false, error: 'SMTP 发送失败' }
    },
    updateSettings(input) {
      const body = input && typeof input === 'object' ? input : {}
      const nextRaw = { ...rawPersistCache }
      const prevSender = current.sender
      const prevReceiver = current.recipientEmail

      if (typeof body.enabled === 'boolean') nextRaw.enabled = body.enabled
      if (typeof body.sessionBoundToBoot === 'boolean') nextRaw.sessionBoundToBoot = body.sessionBoundToBoot
      if (typeof body.autoTunnel === 'boolean') nextRaw.autoTunnel = body.autoTunnel
      if (typeof body.cloudflaredPath === 'string') nextRaw.cloudflaredPath = body.cloudflaredPath.trim().slice(0, 300)
      if (typeof body.sender === 'string') {
        const s = body.sender.trim()
        nextRaw.sender = s
        if (s) nextRaw.smtp = { ...(nextRaw.smtp || {}), user: s }
      }
      if (typeof body.receiver === 'string') {
        const r = body.receiver.trim()
        nextRaw.receiver = r
        nextRaw.recipientEmail = r
      }
      if (typeof body.email === 'string') {
        const r = body.email.trim()
        nextRaw.receiver = r
        nextRaw.recipientEmail = r
      }
      if (body.domain !== undefined) {
        nextRaw.domain = normalizeDomainHost(body.domain) || ''
      }
      if (typeof body.namedTunnelUuid === 'string') nextRaw.namedTunnelUuid = body.namedTunnelUuid.trim().slice(0, 64)
      if (typeof body.namedTunnelCredentialsFile === 'string') nextRaw.namedTunnelCredentialsFile = body.namedTunnelCredentialsFile.trim().slice(0, 400)
      if (typeof body.smtpPass === 'string' && body.smtpPass.trim()) {
        nextRaw.smtp = { ...(nextRaw.smtp || {}), pass: body.smtpPass.trim() }
      }
      if (typeof body.smtpHost === 'string' && body.smtpHost.trim()) {
        nextRaw.smtp = { ...(nextRaw.smtp || {}), host: body.smtpHost.trim() }
      }
      // Recompute SMTP host/port for new sender domain unless explicitly overridden this call.
      const senderNow = nextRaw.sender || nextRaw.smtp?.user || ''
      const senderChanged = senderNow !== prevSender
      if (senderChanged || body.smtpHost) {
        const auto = inferSmtpSettings(senderNow)
        nextRaw.smtp = {
          ...(nextRaw.smtp || {}),
          host: body.smtpHost ? body.smtpHost.trim() : auto.host,
          port: auto.port,
          secure: auto.secure,
          user: senderNow || nextRaw.smtp?.user || '',
        }
      }

      const effectiveSender = String(nextRaw.sender || '').trim() || String(nextRaw.receiver || '').trim()
      if (effectiveSender) {
        nextRaw.sender = effectiveSender
        nextRaw.smtp = { ...(nextRaw.smtp || {}), user: nextRaw.smtp?.user || effectiveSender }
        // Keep smtp.user in sync with explicit sender so single-email config works out of the box
        if (typeof body.sender === 'string' && body.sender.trim()) nextRaw.smtp.user = body.sender.trim()
        else if (!nextRaw.smtp.user) nextRaw.smtp.user = effectiveSender
        if (!nextRaw.smtp.user) nextRaw.smtp.user = effectiveSender
      }

      // Preserve test/mock transport if one was injected at construction time.
      if (opts.config?.transport) nextRaw.transport = opts.config.transport
      nextRaw.cookieSecret = current.cookieSecret

      persistRaw(configFile, nextRaw)
      rawPersistCache = { ...nextRaw }
      const oldTransporter = current.transporter
      current = buildState(opts, nextRaw)
      if (oldTransporter && oldTransporter !== current.transporter && typeof oldTransporter.close === 'function') {
        try { oldTransporter.close() } catch {}
      }
      if (current.sender !== prevSender || current.recipientEmail !== prevReceiver) currentCode = null
      return publicSettings()
    },
    handleRequest(req, res) {
      if (!current.enabled) return false
      const pathname = requestPathname(req.url)
      const method = String(req.method || 'GET').toUpperCase()
      const externalHttps = opts.externalIsHttps(req)
      const secure = externalHttps

      if (pathname === '/__gate/send') {
        if (method !== 'POST') { try { req.resume() } catch {}; sendJson(res, 405, { error: 'Method Not Allowed' }); return true }
        handleSend(req, res).catch(() => { if (!res.writableEnded) sendJson(res, 500, { error: 'Internal error' }) })
        return true
      }
      if (pathname === '/__gate/verify') {
        if (method !== 'POST') { try { req.resume() } catch {}; sendJson(res, 405, { error: 'Method Not Allowed' }); return true }
        handleVerify(req, res).catch(() => { if (!res.writableEnded) sendJson(res, 500, { error: 'Internal error' }) })
        return true
      }
      if (pathname === '/__gate' || pathname === '/__gate/') {
        if (method !== 'GET' && method !== 'HEAD') { try { req.resume() } catch {}; sendJson(res, 405, { error: 'Method Not Allowed' }); return true }
        const flashKey = singleCookie(req.headers.cookie, FLASH_COOKIE)
        const cookies = []
        if (flashKey) cookies.push(serializeCookie(FLASH_COOKIE, '', { maxAgeSec: 0, secure, path: '/__gate' }))
        try { req.resume() } catch {}
        sendHtml(res, current.error ? 503 : 200, renderGateHtml({ maskedTo: maskEmail(current.recipientEmail), flashKey, ready: !current.error }), cookies)
        return true
      }

      if (hasValidAuth(req)) return false

      if (method === 'GET' || method === 'HEAD') {
        const accept = String(req.headers.accept || '')
        const dest = String(req.headers['sec-fetch-dest'] || '')
        if (pathname === '/' || dest === 'document' || accept.includes('text/html')) {
          const rawUrl = String(req.url || '/')
          const pathOnly = rawUrl.startsWith('http')
            ? (() => { try { const u = new URL(rawUrl); return u.pathname + u.search } catch { return '/' } })()
            : rawUrl
          const safeNext = safeNextPath(pathOnly)
          const nextCookie = serializeCookie(NEXT_COOKIE, encodeURIComponent(safeNext), { maxAgeSec: 600, secure, path: '/__gate' })
          try { req.resume() } catch {}
          sendHtml(res, current.error ? 503 : 200, renderGateHtml({ maskedTo: maskEmail(current.recipientEmail), flashKey: null, ready: !current.error }), [nextCookie])
          return true
        }
      }
      try { req.resume() } catch {}
      sendJson(res, current.error ? 503 : 401, { error: current.error ? 'Gateway setup incomplete' : 'Gateway email verification required' })
      return true
    },
    getRuntimeTunnelConfig() {
      return {
        autoTunnel: current.autoTunnel,
        cloudflaredPath: current.cloudflaredPath || '',
        domain: current.domain || '',
        namedTunnelUuid: current.namedTunnelUuid || '',
        namedTunnelCredentialsFile: current.namedTunnelCredentialsFile || '',
      }
    },
    close() {
      closed = true
      currentCode = null
      try { current.transporter?.close?.() } catch {}
    },
  }
}
