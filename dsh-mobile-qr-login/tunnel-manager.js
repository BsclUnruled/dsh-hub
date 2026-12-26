import nodeFs from 'node:fs'
import nodeOs from 'node:os'
import nodePath from 'node:path'
import { spawn, spawnSync } from 'node:child_process'

const URL_REGEX = /https:\/\/[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?\.trycloudflare\.com/g

export function resolveCloudflaredBinary(explicitPath) {
  const candidates = []
  if (typeof explicitPath === 'string' && explicitPath.trim()) candidates.push(explicitPath.trim())
  if (process.env.CLOUDFLARED_PATH && process.env.CLOUDFLARED_PATH.trim()) candidates.push(process.env.CLOUDFLARED_PATH.trim())
  candidates.push(nodePath.join(nodeOs.homedir(), '.local', 'bin', process.platform === 'win32' ? 'cloudflared.exe' : 'cloudflared'))
  candidates.push('/usr/local/bin/cloudflared', '/usr/bin/cloudflared', '/opt/homebrew/bin/cloudflared')

  for (const p of candidates) {
    try { if (p && nodeFs.existsSync(p) && nodeFs.statSync(p).isFile()) return p } catch {}
  }
  try {
    const r = spawnSync(process.platform === 'win32' ? 'where' : 'which', [process.platform === 'win32' ? 'cloudflared.exe' : 'cloudflared'], { encoding: 'utf8', timeout: 4000 })
    if (r.status === 0 && r.stdout) {
      const first = r.stdout.split(/\r?\n/).map((s) => s.trim()).find(Boolean)
      if (first && nodeFs.existsSync(first)) return first
    }
  } catch {}
  return null
}

/**
 * Manages a plugin-owned `cloudflared tunnel --url http://127.0.0.1:<port>` quick-tunnel child process.
 * On obtaining a trycloudflare.com URL, notifies the owner via email (domain ONLY — never token/cookie).
 * Stops and cleans child + timers on stop() so plugin unload leaves zero orphans.
 */
export function createTunnelManager(opts) {
  const logger = opts.logger || { warn: () => {} }
  const getOriginUrl = opts.getOriginUrl
  const getSettings = opts.getSettings
  const sendDomainEmail = opts.sendDomainEmail || (async () => ({ ok: false }))
  const retryDelaysSec = Array.isArray(opts.retryDelaysSec) && opts.retryDelaysSec.length ? opts.retryDelaysSec : [15, 25, 45, 60]
  const firstEmailDelayMs = Number.isFinite(opts.firstEmailDelayMs) ? opts.firstEmailDelayMs : 3500

  let child = null
  let stopped = true
  let currentUrl = ''
  let lastError = ''
  let startedAt = 0
  let restartTimer = null
  let emailTimers = []
  const emailedUrls = new Set()
  let exitTimes = []
  let retryCount = 0
  let lastMode = 'quick'
  let emailScheduledForRun = false

  function clearEmailTimers() {
    for (const t of emailTimers) clearTimeout(t)
    emailTimers = []
  }

  function clearRestartTimer() {
    if (restartTimer) { clearTimeout(restartTimer); restartTimer = null }
  }

  function triggerDomainEmailOnce(url) {
    if (emailScheduledForRun) return
    emailScheduledForRun = true
    scheduleDomainEmail(url, 0)
  }

  function scheduleDomainEmail(url, attempt = 0) {
    const delay = attempt === 0 ? firstEmailDelayMs : (attempt === 1 ? 30000 : 90000)
    const t = setTimeout(async () => {
      emailTimers = emailTimers.filter((x) => x !== t)
      if (stopped || currentUrl !== url) return
      try {
        const res = await sendDomainEmail(url)
        if (res && res.ok) {
          emailedUrls.add(url)
          lastError = ''
          return
        }
        lastError = `域名邮件发送未成功${res && res.error ? `（${String(res.error).slice(0, 80)}）` : ''}`
      } catch (e) {
        lastError = `域名邮件发送异常（${String(e && e.message || e).slice(0, 80)}）`
      }
      if (!stopped && currentUrl === url && attempt < 2 && !emailedUrls.has(url)) {
        scheduleDomainEmail(url, attempt + 1)
      }
    }, delay)
    if (typeof t.unref === 'function') t.unref()
    emailTimers.push(t)
  }

  function scheduleRestart(reason) {
    if (stopped) return
    // Never give up permanently while autoTunnel is enabled: escalate gently from fast initial retries
    // to a steady 60s cadence (polite to Cloudflare's anonymous provisioning rate limit) until it succeeds.
    const delays = retryDelaysSec
    const delaySec = retryCount < delays.length ? delays[retryCount] : delays[delays.length - 1]
    retryCount++
    lastError = `cloudflared 未就绪（${reason}），将在 ${delaySec}s 后重试（第 ${retryCount} 次）。`
    logger.warn?.(`dsh-mobile-qr-login: cloudflared exited (${reason}), restarting in ${delaySec}s`)
    clearRestartTimer()
    restartTimer = setTimeout(() => {
      restartTimer = null
      if (!stopped) spawnChild()
    }, delaySec * 1000)
    if (typeof restartTimer.unref === 'function') restartTimer.unref()
  }

  function spawnChild() {
    if (stopped) return
    const st = getSettings() || {}
    const bin = resolveCloudflaredBinary(st.cloudflaredPath)
    if (!bin) {
      lastError = `未找到 cloudflared 可执行文件（当前配置路径：${st.cloudflaredPath || '自动查找'}）。`
      logger.warn?.(`dsh-mobile-qr-login: ${lastError}`)
      scheduleRestart(lastError)
      return
    }
    const originUrl = getOriginUrl()
    if (!originUrl || !/^http:\/\/127\.0\.0\.1:\d+$/.test(originUrl)) {
      lastError = `隧道源地址无效：${String(originUrl || '')}`
      return
    }

    const useNamed = !!st.domain
    let args
    let namedTargetUrl = ''
    if (useNamed) {
      lastMode = 'named'
      if (!st.namedTunnelUuid || !st.namedTunnelCredentialsFile || !nodeFs.existsSync(st.namedTunnelCredentialsFile)) {
        lastError = '命名隧道尚未在本地初始化（缺少 tunnel UUID 或 credentials-file），请先完成命名隧道创建与授权。'
        scheduleRestart(lastError)
        return
      }
      const cfgDir = nodePath.join(nodeOs.homedir(), '.cloudflared')
      const cfgPath = nodePath.join(cfgDir, 'mobile-qr-named.yml')
      const yamlContent = [
        `tunnel: ${JSON.stringify(st.namedTunnelUuid)}`,
        `credentials-file: ${JSON.stringify(st.namedTunnelCredentialsFile)}`,
        'ingress:',
        `  - hostname: ${JSON.stringify(st.domain)}`,
        `    service: ${JSON.stringify(originUrl)}`,
        '  - service: "http_status:404"',
        '',
      ].join('\n')
      try {
        nodeFs.mkdirSync(cfgDir, { recursive: true })
        nodeFs.writeFileSync(cfgPath + '.tmp', yamlContent, { mode: 0o600 })
        nodeFs.renameSync(cfgPath + '.tmp', cfgPath)
      } catch (err) {
        lastError = `写入命名隧道配置文件失败：${String(err && err.message || err).slice(0, 100)}`
        scheduleRestart(lastError)
        return
      }
      namedTargetUrl = `https://${st.domain}`
      args = ['tunnel', '--no-autoupdate', '--metrics', '127.0.0.1:0', '--config', cfgPath, 'run', st.namedTunnelUuid]
    } else {
      lastMode = 'quick'
      args = ['tunnel', '--url', originUrl, '--no-autoupdate', '--metrics', '127.0.0.1:0']
    }
    emailScheduledForRun = false
    lastError = ''
    startedAt = Date.now()
    let proc
    try {
      proc = spawn(bin, args, { stdio: ['ignore', 'pipe', 'pipe'], shell: false })
    } catch (err) {
      lastError = `启动 cloudflared 失败：${String(err && err.message || err)}`
      scheduleRestart(lastError)
      return
    }
    child = proc
    let handledExit = false
    let scanBuf = ''

    const handleData = (chunk) => {
      scanBuf = (scanBuf + chunk.toString('utf8')).slice(-4096)
      if (useNamed) {
        if (scanBuf.includes('Registered tunnel connection') && !stopped) {
          currentUrl = namedTargetUrl
          triggerDomainEmailOnce(namedTargetUrl)
        }
        return
      }
      URL_REGEX.lastIndex = 0
      let m
      let latest = null
      while ((m = URL_REGEX.exec(scanBuf)) !== null) latest = m[0].toLowerCase()
      if (latest && !stopped) {
        currentUrl = latest
        triggerDomainEmailOnce(latest)
      }
      if (scanBuf.includes('status 429')) {
        lastError = 'Cloudflare quick tunnel 创建接口返回 429（频率限制），自动退避重试中。'
      }
    }
    proc.stdout?.on('data', handleData)
    proc.stderr?.on('data', handleData)
    proc.on('error', (err) => {
      if (handledExit) return
      handledExit = true
      if (child === proc) child = null
      lastError = String(err && err.code || err.message || 'spawn error').slice(0, 120)
      scheduleRestart(lastError)
    })
    proc.on('exit', (code, signal) => {
      if (handledExit) return
      handledExit = true
      if (child === proc) child = null
      if (stopped) return
      // If tunnel stayed up for >3 minutes, reset backoff ladder.
      if (Date.now() - startedAt > 3 * 60 * 1000) retryCount = 0
      scheduleRestart(code !== null ? `exit code ${code}` : `signal ${signal}`)
    })
    logger.warn?.(`dsh-mobile-qr-login: started cloudflared (pid ${proc.pid}) -> ${originUrl}`)
  }

  return {
    start() {
      if (!stopped) return
      const st = getSettings() || {}
      if (!st.autoTunnel && !st.domain) return
      stopped = false
      exitTimes = []
      retryCount = 0
      currentUrl = ''
      emailedUrls.clear()
      spawnChild()
    },
    stop() {
      stopped = true
      clearRestartTimer()
      clearEmailTimers()
      const proc = child
      child = null
      if (proc) {
        let exited = false
        proc.once('exit', () => { exited = true })
        try { proc.kill('SIGTERM') } catch {}
        const killTimer = setTimeout(() => {
          if (!exited) { try { proc.kill('SIGKILL') } catch {} }
        }, 4000)
        if (typeof killTimer.unref === 'function') killTimer.unref()
      }
    },
    restart() {
      this.stop()
      const _st = getSettings() || {}
      if (!_st.autoTunnel && !_st.domain) return
      const t = setTimeout(() => {
        emailTimers = emailTimers.filter((x) => x !== t)
        this.start()
      }, 600)
      if (typeof t.unref === 'function') t.unref()
      emailTimers.push(t)
    },
    getStatus() {
      return {
        mode: lastMode,
        running: !!child && child.exitCode === null,
        pid: child ? child.pid : null,
        url: currentUrl,
        lastError,
        startedAt: startedAt || null,
      }
    },
  }
}
