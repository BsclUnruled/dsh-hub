window.__ModuleLoader__.load({
  id: 'dsh-mobile-qr-login',
  factory: (require) => {
    var module = { exports: {} }
    var exports = module.exports

    const React = require('react')

    // QR Code Model 2 byte-mode encoder, ECC level M, versions 1..10.
    // Reed-Solomon, matrix layout, masking and penalty logic adapted from Nayuki's
    // QR Code generator library (https://www.nayuki.io/page/qr-code-generator-library).
    // MIT License: Copyright (c) Project Nayuki. Permission is hereby granted, free of
    // charge, to any person obtaining a copy of this software and associated
    // documentation files (the "Software"), to deal in the Software without restriction.

    const QR_ECC_CODEWORDS_M = [-1, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30]
    const QR_NUM_BLOCKS_M = [-1, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5]
    const QR_MAX_VERSION = 10

    function getBit(value, index) {
      return ((value >>> index) & 1) !== 0
    }

    function getNumRawDataModules(version) {
      let result = (16 * version + 128) * version + 64
      if (version >= 2) {
        const numAlign = Math.floor(version / 7) + 2
        result -= (25 * numAlign - 10) * numAlign - 55
        if (version >= 7) result -= 36
      }
      return result
    }

    function getNumDataCodewords(version) {
      const blockEccLen = QR_ECC_CODEWORDS_M[version]
      const numBlocks = QR_NUM_BLOCKS_M[version]
      return (getNumRawDataModules(version) >>> 3) - blockEccLen * numBlocks
    }

    function rsMultiply(x, y) {
      let z = 0
      for (let i = 7; i >= 0; i--) {
        z = (z << 1) ^ ((z >>> 7) * 0x11d)
        z ^= ((y >>> i) & 1) * x
      }
      return z & 0xff
    }

    function rsComputeDivisor(degree) {
      const result = new Array(degree).fill(0)
      result[degree - 1] = 1
      let root = 1
      for (let i = 0; i < degree; i++) {
        for (let j = 0; j < degree; j++) {
          result[j] = rsMultiply(result[j], root)
          if (j + 1 < degree) result[j] ^= result[j + 1]
        }
        root = rsMultiply(root, 2)
      }
      return result
    }

    function rsComputeRemainder(data, divisor) {
      const result = new Array(divisor.length).fill(0)
      for (const b of data) {
        const factor = b ^ result.shift()
        result.push(0)
        for (let i = 0; i < result.length; i++) {
          result[i] ^= rsMultiply(divisor[i], factor)
        }
      }
      return result
    }

    function getAlignmentPositions(version) {
      if (version === 1) return []
      const numAlign = Math.floor(version / 7) + 2
      const step = version === 32 ? 26 : Math.floor((version * 4 + numAlign * 2 + 1) / (numAlign * 2 - 2)) * 2
      const result = [6]
      for (let pos = version * 4 + 10; result.length < numAlign; pos -= step) {
        result.splice(1, 0, pos)
      }
      return result
    }

    function makeMatrix(size) {
      return Array.from({ length: size }, () => new Array(size).fill(false))
    }

    function makeFilledMatrix(size, value) {
      return Array.from({ length: size }, () => new Array(size).fill(value))
    }

    function maskCondition(mask, x, y) {
      switch (mask) {
        case 0: return (x + y) % 2 === 0
        case 1: return y % 2 === 0
        case 2: return x % 3 === 0
        case 3: return (x + y) % 3 === 0
        case 4: return (Math.floor(x / 3) + Math.floor(y / 2)) % 2 === 0
        case 5: return ((x * y) % 2) + ((x * y) % 3) === 0
        case 6: return (((x * y) % 2) + ((x * y) % 3)) % 2 === 0
        case 7: return (((x + y) % 2) + ((x * y) % 3)) % 2 === 0
        default: throw new Error('Invalid mask')
      }
    }

    function encodeQr(text) {
      const dataBytes = Array.from(new TextEncoder().encode(String(text)))
      let version = -1
      for (let v = 1; v <= QR_MAX_VERSION; v++) {
        const ccBits = v <= 9 ? 8 : 16
        const neededBits = 4 + ccBits + dataBytes.length * 8
        if (dataBytes.length < (1 << ccBits) && neededBits <= getNumDataCodewords(v) * 8) {
          version = v
          break
        }
      }
      if (version === -1) throw new Error('URL 过长，无法生成二维码')

      // Data bit stream: mode indicator (0100), char count, payload, terminator and pad bytes.
      const bits = []
      const appendBits = (value, len) => {
        for (let i = len - 1; i >= 0; i--) bits.push(((value >>> i) & 1) !== 0)
      }
      const capacityBits = getNumDataCodewords(version) * 8
      appendBits(0x4, 4)
      appendBits(dataBytes.length, version <= 9 ? 8 : 16)
      for (const b of dataBytes) appendBits(b, 8)
      appendBits(0, Math.min(4, capacityBits - bits.length))
      while (bits.length % 8 !== 0) bits.push(false)
      for (let padByte = 0xec; bits.length < capacityBits; padByte ^= 0xec ^ 0x11) {
        appendBits(padByte, 8)
      }
      const dataCodewords = []
      for (let i = 0; i < bits.length; i += 8) {
        let b = 0
        for (let j = 0; j < 8; j++) b = (b << 1) | (bits[i + j] ? 1 : 0)
        dataCodewords.push(b)
      }

      // Reed-Solomon error correction and block interleaving.
      const blockEccLen = QR_ECC_CODEWORDS_M[version]
      const numBlocks = QR_NUM_BLOCKS_M[version]
      const rawCodewords = getNumRawDataModules(version) >>> 3
      const numShortBlocks = numBlocks - (rawCodewords % numBlocks)
      const shortBlockDataLen = Math.floor(rawCodewords / numBlocks) - blockEccLen
      const divisor = rsComputeDivisor(blockEccLen)
      const dataBlocks = []
      const eccBlocks = []
      let offset = 0
      for (let i = 0; i < numBlocks; i++) {
        const len = shortBlockDataLen + (i < numShortBlocks ? 0 : 1)
        const dat = dataCodewords.slice(offset, offset + len)
        offset += len
        dataBlocks.push(dat)
        eccBlocks.push(rsComputeRemainder(dat, divisor))
      }
      const allCodewords = []
      const maxDataLen = shortBlockDataLen + 1
      for (let col = 0; col < maxDataLen; col++) {
        for (let b = 0; b < numBlocks; b++) {
          if (col < dataBlocks[b].length) allCodewords.push(dataBlocks[b][col])
        }
      }
      for (let col = 0; col < blockEccLen; col++) {
        for (let b = 0; b < numBlocks; b++) allCodewords.push(eccBlocks[b][col])
      }

      // Function patterns and codeword placement.
      const size = version * 4 + 17
      const modules = makeMatrix(size)
      const isFunction = makeMatrix(size)
      const setFunction = (x, y, dark) => {
        if (x >= 0 && x < size && y >= 0 && y < size) {
          modules[y][x] = dark
          isFunction[y][x] = true
        }
      }
      const drawFinder = (cx, cy) => {
        for (let dy = -4; dy <= 4; dy++) {
          for (let dx = -4; dx <= 4; dx++) {
            const dist = Math.max(Math.abs(dx), Math.abs(dy))
            setFunction(cx + dx, cy + dy, dist !== 2 && dist !== 4)
          }
        }
      }
      for (let i = 0; i < size; i++) {
        setFunction(6, i, i % 2 === 0)
        setFunction(i, 6, i % 2 === 0)
      }
      drawFinder(3, 3)
      drawFinder(size - 4, 3)
      drawFinder(3, size - 4)

      const alignPos = getAlignmentPositions(version)
      for (let i = 0; i < alignPos.length; i++) {
        for (let j = 0; j < alignPos.length; j++) {
          const last = alignPos.length - 1
          if ((i === 0 && j === 0) || (i === 0 && j === last) || (i === last && j === 0)) continue
          const x = alignPos[i]
          const y = alignPos[j]
          for (let dy = -2; dy <= 2; dy++) {
            for (let dx = -2; dx <= 2; dx++) {
              setFunction(x + dx, y + dy, Math.max(Math.abs(dx), Math.abs(dy)) !== 1)
            }
          }
        }
      }

      const drawFormatBits = (mask) => {
        // ECC level M indicator is 00 (0).
        const data = mask & 7
        let rem = data
        for (let i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537)
        const bits15 = ((data << 10) | rem) ^ 0x5412
        for (let i = 0; i <= 5; i++) setFunction(8, i, getBit(bits15, i))
        setFunction(8, 7, getBit(bits15, 6))
        setFunction(8, 8, getBit(bits15, 7))
        setFunction(7, 8, getBit(bits15, 8))
        for (let i = 9; i < 15; i++) setFunction(14 - i, 8, getBit(bits15, i))
        for (let i = 0; i < 8; i++) setFunction(size - 1 - i, 8, getBit(bits15, i))
        for (let i = 8; i < 15; i++) setFunction(8, size - 15 + i, getBit(bits15, i))
        setFunction(8, size - 8, true)
      }
      drawFormatBits(0) // Reserve format-info modules.

      if (version >= 7) {
        let rem = version
        for (let i = 0; i < 12; i++) rem = (rem << 1) ^ ((rem >>> 11) * 0x1f25)
        const vbits = (version << 12) | rem
        for (let i = 0; i < 18; i++) {
          const bit = getBit(vbits, i)
          const a = size - 11 + (i % 3)
          const b = Math.floor(i / 3)
          setFunction(a, b, bit)
          setFunction(b, a, bit)
        }
      }

      const dataBits = []
      for (const b of allCodewords) {
        for (let j = 7; j >= 0; j--) dataBits.push(((b >>> j) & 1) !== 0)
      }
      let bitIndex = 0
      for (let right = size - 1; right >= 1; right -= 2) {
        if (right === 6) right = 5
        for (let vert = 0; vert < size; vert++) {
          for (let j = 0; j < 2; j++) {
            const x = right - j
            const upward = ((right + 1) & 2) === 0
            const y = upward ? size - 1 - vert : vert
            if (!isFunction[y][x] && bitIndex < dataBits.length) {
              modules[y][x] = dataBits[bitIndex]
              bitIndex++
            }
          }
        }
      }

      const applyMask = (mask) => {
        for (let y = 0; y < size; y++) {
          for (let x = 0; x < size; x++) {
            if (!isFunction[y][x] && maskCondition(mask, x, y)) modules[y][x] = !modules[y][x]
          }
        }
      }

      const penaltyScore = () => {
        let penalty = 0
        // Adjacent modules in row/column having same color.
        for (let y = 0; y < size; y++) {
          let runColor = modules[y][0]
          let runX = 1
          for (let x = 1; x < size; x++) {
            if (modules[y][x] === runColor) {
              runX++
              if (runX === 5) penalty += 3
              else if (runX > 5) penalty++
            } else {
              runColor = modules[y][x]
              runX = 1
            }
          }
        }
        for (let x = 0; x < size; x++) {
          let runColor = modules[0][x]
          let runY = 1
          for (let y = 1; y < size; y++) {
            if (modules[y][x] === runColor) {
              runY++
              if (runY === 5) penalty += 3
              else if (runY > 5) penalty++
            } else {
              runColor = modules[y][x]
              runY = 1
            }
          }
        }
        // 2x2 blocks and finder-like 1:1:3:1:1 patterns in 11-module windows.
        for (let y = 0; y < size; y++) {
          for (let x = 0; x < size; x++) {
            if (x + 1 < size && y + 1 < size) {
              const c = modules[y][x]
              if (modules[y][x + 1] === c && modules[y + 1][x] === c && modules[y + 1][x + 1] === c) penalty += 3
            }
            if (x + 11 <= size) {
              const s = modules[y].slice(x, x + 11).map(Number).join('')
              if (s === '00001011101' || s === '10111010000') penalty += 40
            }
            if (y + 11 <= size) {
              let s = ''
              for (let k = 0; k < 11; k++) s += modules[y + k][x] ? '1' : '0'
              if (s === '00001011101' || s === '10111010000') penalty += 40
            }
          }
        }
        let dark = 0
        for (let y = 0; y < size; y++) for (let x = 0; x < size; x++) if (modules[y][x]) dark++
        const k = Math.ceil(Math.abs(dark * 20 - size * size * 10) / (size * size)) - 1
        penalty += Math.max(0, k) * 10
        return penalty
      }

      let bestMask = 0
      let minPenalty = Infinity
      for (let mask = 0; mask < 8; mask++) {
        applyMask(mask)
        drawFormatBits(mask)
        const p = penaltyScore()
        if (p < minPenalty) {
          minPenalty = p
          bestMask = mask
        }
        applyMask(mask) // Undo XOR mask (modules only; isFunction unchanged).
      }
      applyMask(bestMask)
      drawFormatBits(bestMask)
      return { version, size, modules, mask: bestMask }
    }

    function QrCodeSvg({ text }) {
      const qr = React.useMemo(() => {
        try {
          return encodeQr(text)
        } catch {
          return null
        }
      }, [text])
      if (!qr) return null
      const border = 4
      const dim = qr.size + border * 2
      let d = ''
      for (let y = 0; y < qr.size; y++) {
        let runStart = -1
        for (let x = 0; x <= qr.size; x++) {
          const dark = x < qr.size && qr.modules[y][x]
          if (dark && runStart === -1) runStart = x
          if (!dark && runStart !== -1) {
            d += `M${runStart + border},${y + border}h${x - runStart}v1h-${x - runStart}z`
            runStart = -1
          }
        }
      }
      return React.createElement(
        'svg',
        {
          xmlns: 'http://www.w3.org/2000/svg',
          viewBox: `0 0 ${dim} ${dim}`,
          width: 240,
          height: 240,
          role: 'img',
          'aria-label': '手机登录二维码',
          style: { display: 'block', width: 240, height: 240, background: '#fff', borderRadius: 12, border: '1px solid rgba(127,127,127,0.22)', boxSizing: 'content-box' },
        },
        React.createElement('rect', { x: 0, y: 0, width: dim, height: dim, fill: '#ffffff' }),
        React.createElement('path', { d, fill: '#000000', shapeRendering: 'crispEdges' }),
      )
    }

    function GateEmailPanel() {
      const [form, setForm] = React.useState({ enabled: false, autoTunnel: false, email: '', domain: '', sender: '', smtpPass: '', cloudflaredPath: '', namedTunnelUuid: '', namedTunnelCredentialsFile: '' })
      const [meta, setMeta] = React.useState({ hasSmtpPass: false, smtpHost: '', ready: false, tunnel: null })
      const [status, setStatus] = React.useState({ loading: true, saving: false, msg: '', err: '' })

      React.useEffect(() => {
        let cancelled = false
        fetch('/api/mobile-qr/gate-config', { cache: 'no-store', credentials: 'same-origin' })
          .then(async (res) => {
            let body = null
            try { body = await res.json() } catch { /* ignore */ }
            if (!res.ok) throw new Error((body && body.error) || `读取设置失败 (HTTP ${res.status})`)
            return body
          })
          .then((b) => {
            if (cancelled) return
            setForm({
              enabled: !!b.enabled,
              autoTunnel: !!b.autoTunnel,
              email: b.email || b.receiver || '',
              domain: b.domain || '',
              sender: b.sender || '',
              smtpPass: '',
              cloudflaredPath: b.cloudflaredPath || '',
              namedTunnelUuid: b.namedTunnelUuid || '',
              namedTunnelCredentialsFile: b.namedTunnelCredentialsFile || '',
            })
            setMeta({ hasSmtpPass: !!b.hasSmtpPass, smtpHost: b.smtpHost || '', ready: !!b.ready, tunnel: b.tunnel || null })
            setStatus({ loading: false, saving: false, msg: '', err: '' })
          })
          .catch((err) => {
            if (cancelled) return
            setStatus({ loading: false, saving: false, msg: '', err: String((err && err.message) || err) })
          })
        return () => { cancelled = true }
      }, [])

      const inputStyle = {
        width: '100%', boxSizing: 'border-box', marginTop: 4, padding: '8px 10px', fontSize: 14,
        borderRadius: 8, border: '1px solid var(--dsw-alias-border-l2, rgba(127,127,127,0.35))',
        background: 'var(--dsw-alias-bg-base, transparent)', color: 'inherit', outline: 'none',
      }
      const labelStyle = { display: 'block', fontSize: 13, fontWeight: 500, marginTop: 12 }
      const checkboxLabelStyle = { display: 'flex', alignItems: 'center', gap: 8, fontSize: 13, cursor: 'pointer', marginTop: 8 }

      const onSave = () => {
        if (status.saving) return
        setStatus({ loading: false, saving: true, msg: '', err: '' })
        const payload = {
          enabled: form.enabled,
          autoTunnel: form.autoTunnel,
          email: form.email.trim(),
          domain: form.domain.trim(),
          cloudflaredPath: form.cloudflaredPath.trim(),
          namedTunnelUuid: form.namedTunnelUuid.trim(),
          namedTunnelCredentialsFile: form.namedTunnelCredentialsFile.trim(),
        }
        if (form.sender.trim()) payload.sender = form.sender.trim()
        if (form.smtpPass.trim()) payload.smtpPass = form.smtpPass.trim()
        fetch('/api/mobile-qr/gate-config', {
          method: 'POST',
          credentials: 'same-origin',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(payload),
        })
          .then(async (res) => {
            let body = null
            try { body = await res.json() } catch { /* ignore */ }
            if (!res.ok) throw new Error((body && body.error) || `保存失败 (HTTP ${res.status})`)
            return body
          })
          .then((b) => {
            setForm({
              enabled: !!b.enabled,
              autoTunnel: !!b.autoTunnel,
              email: b.email || b.receiver || '',
              domain: b.domain || '',
              sender: b.sender || '',
              smtpPass: '',
              cloudflaredPath: b.cloudflaredPath || '',
              namedTunnelUuid: b.namedTunnelUuid || '',
              namedTunnelCredentialsFile: b.namedTunnelCredentialsFile || '',
            })
            setMeta({ hasSmtpPass: !!b.hasSmtpPass, smtpHost: b.smtpHost || '', ready: !!b.ready, tunnel: b.tunnel || null })
            setStatus({
              loading: false, saving: false,
              msg: b.domain ? `已保存并即时生效。固定域名：https://${b.domain}` : '已保存并即时生效（无需重启 DSH）。',
              err: '',
            })
          })
          .catch((err) => {
            setStatus({ loading: false, saving: false, msg: '', err: String((err && err.message) || err) })
          })
      }

      return React.createElement(
        'section',
        {
          style: {
            margin: '12px 0', padding: '18px 20px', borderRadius: 12,
            border: '1px solid var(--dsw-alias-border-l1, rgba(127,127,127,0.22))',
            background: 'var(--dsw-alias-bg-layer-1, var(--dsw-alias-background, rgba(127,127,127,0.05)))',
            color: 'var(--dsw-alias-label-primary, inherit)', maxWidth: 460,
          },
        },
        React.createElement('h3', { style: { margin: '0 0 10px', fontSize: 16, fontWeight: 600 } }, '邮箱安全门与访问域名'),
        React.createElement(
          'p',
          { style: { margin: '0 0 12px', fontSize: 12, lineHeight: 1.6, color: 'var(--dsw-alias-label-secondary, rgba(127,127,127,0.95))' } },
          '填写你的邮箱即可接收登录验证码和隧道域名通知。域名可选：填固定域名走命名隧道（永不变化），留空则走临时随机隧道。',
        ),
        React.createElement(
          'label',
          { style: checkboxLabelStyle },
          React.createElement('input', {
            type: 'checkbox', checked: form.enabled,
            onChange: (e) => setForm((prev) => ({ ...prev, enabled: !!(e && e.target && e.target.checked) })),
          }),
          React.createElement('span', null, '启用邮箱验证码门'),
        ),
        React.createElement(
          'label',
          { style: checkboxLabelStyle },
          React.createElement('input', {
            type: 'checkbox', name: 'autoTunnel', checked: form.autoTunnel,
            onChange: (e) => setForm((prev) => ({ ...prev, autoTunnel: !!(e && e.target && e.target.checked) })),
          }),
          React.createElement('span', null, '自动拉起 Cloudflare 隧道（保存后立即生效）'),
        ),
        React.createElement(
          'label',
          { style: labelStyle },
          'email（机主邮箱）',
          React.createElement('input', {
            type: 'email', name: 'email', autoComplete: 'off', placeholder: '例如 you@qq.com（收验证码与域名通知）',
            value: form.email,
            onChange: (e) => setForm((prev) => ({ ...prev, email: String((e && e.target && e.target.value) || '') })),
            style: inputStyle,
          }),
        ),
        React.createElement(
          'label',
          { style: labelStyle },
          'domain（可选固定域名）',
          React.createElement('input', {
            type: 'text', name: 'domain', autoComplete: 'off', spellcheck: false,
            placeholder: '可选：例如 dsh.example.com（留空则使用随机临时域名）',
            value: form.domain,
            onChange: (e) => setForm((prev) => ({ ...prev, domain: String((e && e.target && e.target.value) || '') })),
            style: inputStyle,
          }),
        ),
        React.createElement(
          'details',
          { style: { marginTop: 14, fontSize: 12, color: 'var(--dsw-alias-label-secondary, #888)' } },
          React.createElement('summary', { style: { cursor: 'pointer', userSelect: 'none' } }, '高级设置（SMTP 发件账号 / 授权码 / 程序路径，可选）'),
          React.createElement(
            'div',
            { style: { color: 'var(--dsw-alias-label-primary, inherit)' } },
            React.createElement(
              'label',
              { style: labelStyle },
              'SMTP 发件邮箱（可选，默认同发件配置）',
              React.createElement('input', {
                type: 'email', name: 'sender', autoComplete: 'off', placeholder: '留空则沿用本地已配置的发件账号',
                value: form.sender,
                onChange: (e) => setForm((prev) => ({ ...prev, sender: String((e && e.target && e.target.value) || '') })),
                style: inputStyle,
              }),
            ),
            React.createElement(
              'label',
              { style: labelStyle },
              'SMTP 授权码（不是邮箱登录密码）',
              React.createElement('input', {
                type: 'password', name: 'smtpPass', autoComplete: 'new-password',
                placeholder: meta.hasSmtpPass ? '已保存授权码（留空则不修改）' : '输入邮箱 SMTP 授权码',
                value: form.smtpPass,
                onChange: (e) => setForm((prev) => ({ ...prev, smtpPass: String((e && e.target && e.target.value) || '') })),
                style: inputStyle,
              }),
            ),
            React.createElement(
              'label',
              { style: labelStyle },
              'cloudflared 可执行文件完整路径',
              React.createElement('input', {
                type: 'text', name: 'cloudflaredPath', autoComplete: 'off', spellcheck: false,
                placeholder: '/home/.../cloudflared 或 cloudflared',
                value: form.cloudflaredPath,
                onChange: (e) => setForm((prev) => ({ ...prev, cloudflaredPath: String((e && e.target && e.target.value) || '') })),
                style: inputStyle,
              }),
            ),
            React.createElement(
              'label',
              { style: labelStyle },
              '命名隧道 UUID（domain 模式使用）',
              React.createElement('input', {
                type: 'text', name: 'namedTunnelUuid', autoComplete: 'off', spellcheck: false,
                placeholder: 'cloudflared tunnel create 返回的 UUID',
                value: form.namedTunnelUuid || '',
                onChange: (e) => setForm((prev) => ({ ...prev, namedTunnelUuid: String((e && e.target && e.target.value) || '') })),
                style: inputStyle,
              }),
            ),
            React.createElement(
              'label',
              { style: labelStyle },
              '命名隧道凭证文件路径（credentials-file）',
              React.createElement('input', {
                type: 'text', name: 'namedTunnelCredentialsFile', autoComplete: 'off', spellcheck: false,
                placeholder: '/home/你的用户名/.cloudflared/<UUID>.json',
                value: form.namedTunnelCredentialsFile || '',
                onChange: (e) => setForm((prev) => ({ ...prev, namedTunnelCredentialsFile: String((e && e.target && e.target.value) || '') })),
                style: inputStyle,
              }),
            ),
          ),
        ),
        meta.tunnel && (form.autoTunnel || form.domain)
          ? React.createElement(
              'div',
              { style: { marginTop: 12, fontSize: 12, lineHeight: 1.5, color: meta.tunnel.url ? 'var(--dsw-alias-state-success-primary, #1a7f37)' : 'var(--dsw-alias-label-secondary)' } },
              meta.tunnel.url
                ? `当前隧道（${meta.tunnel.mode === 'named' ? '命名隧道' : '临时隧道'}）：${meta.tunnel.url}`
                : (meta.tunnel.running ? '隧道进程运行中，正在连接…' : (meta.tunnel.lastError || '隧道当前未运行')),
            )
          : null,
        status.err ? React.createElement('div', { role: 'alert', style: { marginTop: 10, fontSize: 12, color: 'var(--dsw-alias-state-error-primary, #d93025)' } }, status.err) : null,
        status.msg ? React.createElement('div', { role: 'status', style: { marginTop: 10, fontSize: 12, color: 'var(--dsw-alias-state-success-primary, #1a7f37)' } }, status.msg) : null,
        React.createElement(
          'button',
          {
            type: 'button', disabled: status.loading || status.saving, onClick: onSave,
            style: {
              marginTop: 14, padding: '8px 18px', borderRadius: 8, border: 'none',
              background: 'var(--dsw-alias-button-primary-fill, #2563eb)', color: 'var(--dsw-alias-button-primary-label, #fff)',
              fontSize: 14, cursor: status.saving ? 'wait' : 'pointer', opacity: (status.loading || status.saving) ? 0.65 : 1,
            },
          },
          status.loading ? '加载中…' : (status.saving ? '保存中…' : '保存设置'),
        ),
      )
    }

    function MobileQrConfig({ view }) {
      if (view === 'summary') return null
      const [state, setState] = React.useState({ loading: true, url: '', error: '', info: null })
      const [nonce, setNonce] = React.useState(0)

      React.useEffect(() => {
        let cancelled = false
        setState((prev) => ({ loading: true, url: prev.url, error: '', info: prev.info }))
        fetch('/api/mobile-qr/token', { cache: 'no-store', credentials: 'same-origin' })
          .then(async (res) => {
            let body = null
            try { body = await res.json() } catch { /* non-JSON error body */ }
            if (!res.ok) throw new Error((body && body.error) || `获取登录链接失败 (HTTP ${res.status})`)
            if (!body || typeof body.url !== 'string' || !body.url.includes('token=')) {
              throw new Error('服务器未返回有效的 token 登录链接')
            }
            return body
          })
          .then((body) => {
            if (!cancelled) setState({ loading: false, url: body.url, error: '', info: body })
          })
          .catch((err) => {
            if (!cancelled) setState({ loading: false, url: '', error: String((err && err.message) || err), info: null })
          })
        return () => { cancelled = true }
      }, [nonce])

      const qrCard = React.createElement(
        'section',
        {
          style: {
            margin: '12px 0',
            padding: '18px 20px',
            borderRadius: 12,
            border: '1px solid var(--dsw-alias-border-l1, rgba(127,127,127,0.22))',
            background: 'var(--dsw-alias-bg-layer-1, var(--dsw-alias-background, rgba(127,127,127,0.05)))',
            color: 'var(--dsw-alias-label-primary, inherit)',
            maxWidth: 460,
          },
        },
        React.createElement('h3', { style: { margin: '0 0 14px', fontSize: 16, fontWeight: 600 } }, '手机扫码登录'),
        React.createElement(
          'div',
          { style: { display: 'flex', flexDirection: 'column', alignItems: 'flex-start', gap: 12 } },
          React.createElement(
            'div',
            { style: { padding: 6, background: '#fff', borderRadius: 14, minHeight: 252, minWidth: 252, display: 'flex', alignItems: 'center', justifyContent: 'center' } },
            state.url && !state.error
              ? React.createElement(QrCodeSvg, { text: state.url })
              : React.createElement('span', { style: { fontSize: 13, color: '#555' } }, state.loading ? '生成中…' : '暂无二维码'),
          ),
          React.createElement(
            'p',
            { style: { margin: 0, fontSize: 13, lineHeight: 1.6, color: 'var(--dsw-alias-label-secondary, rgba(127,127,127,0.95))' } },
            '在手机上用 DSH 客户端扫码，自动完成登录（请勿外传）',
          ),
          state.loading && state.url
            ? React.createElement('span', { style: { fontSize: 12, color: 'var(--dsw-alias-label-tertiary, #888)' } }, '正在刷新二维码…')
            : null,
          state.error
            ? React.createElement('div', { role: 'alert', style: { fontSize: 12, color: 'var(--dsw-alias-state-error-primary, #d93025)', overflowWrap: 'anywhere' } }, `加载失败：${state.error}`)
            : null,
          state.url
            ? React.createElement('div', { style: { fontSize: 11, fontFamily: 'monospace', color: 'var(--dsw-alias-label-tertiary, #888)', overflowWrap: 'anywhere', maxWidth: 400 } }, state.url)
            : null,
          state.info && state.info.proxyRunning
            ? React.createElement('div', { style: { fontSize: 12, lineHeight: 1.5, color: 'var(--dsw-alias-state-success-primary, #1a7f37)', overflowWrap: 'anywhere' } }, `内置反代运行中：${Array.isArray(state.info.proxyUrls) && state.info.proxyUrls.length ? state.info.proxyUrls.join('、') : state.info.proxyUrl}（CF 隧道请指向 127.0.0.1 回环监听端口；App 中域名栏请填 HTTPS 代理域名，下方二维码扫码仅提取 token）`)
            : null,
          state.info && !state.info.proxyRunning
            ? React.createElement('div', { style: { fontSize: 12, lineHeight: 1.5, color: 'var(--dsw-alias-state-error-primary, #d93025)' } }, `内置反代未运行${state.info.proxyError ? `（${state.info.proxyError}）` : ''}，二维码已回退为当前页面地址`)
            : null,
          React.createElement(
            'button',
            {
              type: 'button',
              disabled: state.loading,
              onClick: () => setNonce((n) => n + 1),
              style: {
                padding: '6px 14px',
                borderRadius: 8,
                border: '1px solid var(--dsw-alias-border-l2, rgba(127,127,127,0.35))',
                background: 'var(--dsw-alias-bg-base, transparent)',
                color: 'inherit',
                fontSize: 13,
                cursor: state.loading ? 'wait' : 'pointer',
                opacity: state.loading ? 0.65 : 1,
              },
            },
            state.loading ? '刷新中…' : '刷新二维码',
          ),
        ),
      )
      return React.createElement('div', null, qrCard, React.createElement(GateEmailPanel))
    }

    const DL_BTN_CLASS = 'dsh-mql-dl-btn'
    const DL_WIDE_CLASS = 'dsh-mql-dl-wide'
    const DL_CSS = [
      `.${DL_BTN_CLASS}{width:28px;height:28px;color:var(--dsw-alias-label-secondary);border-radius:var(--dsw-radius-sm);cursor:pointer;background:transparent;border:none;flex:none;justify-content:center;align-items:center;padding:6px;line-height:1;display:inline-flex;box-sizing:border-box;text-decoration:none}`,
      `.${DL_BTN_CLASS} svg{width:15px;height:15px;display:block}`,
      `.${DL_BTN_CLASS}:focus-visible{outline:2px solid var(--dsw-alias-label-primary);outline-offset:1px}`,
      `@media (hover:hover){.${DL_BTN_CLASS}:hover{color:var(--dsw-alias-label-primary);background:var(--dsw-alias-interactive-bg-hover)}}`,
      `.${DL_WIDE_CLASS}{display:inline-flex;align-items:center;gap:8px;padding:8px 16px;border-radius:8px;border:1px solid var(--dsw-alias-border-l2, rgba(127,127,127,0.35));background:var(--dsw-alias-bg-layer-1, transparent);color:var(--dsw-alias-label-primary, inherit);font-size:13px;cursor:pointer;margin:8px 0}`,
    ].join('')

    function downloadAbsPath(abs) {
      const name = String(abs).split('/').filter(Boolean).pop() || 'download'
      const full = new URL('/api/mobile-qr/download', window.location.origin)
      full.searchParams.set('path', abs)
      full.searchParams.set('filename', name)
      if (window.__dshDownloadBridge && typeof window.__dshDownloadBridge.downloadUrl === 'function') {
        window.__dshDownloadBridge.downloadUrl(full.href, name)
        return
      }
      const a = document.createElement('a')
      a.href = full.href
      a.download = name
      a.style.display = 'none'
      document.body.appendChild(a)
      a.click()
      a.remove()
    }

    function DownloadIconSvg() {
      return React.createElement(
        'svg',
        { viewBox: '0 0 24 24', fill: 'none', stroke: 'currentColor', strokeWidth: 1.8, strokeLinecap: 'round', strokeLinejoin: 'round', 'aria-hidden': 'true' },
        React.createElement('path', { d: 'M12 3.5v11m0 0l-4.25-4.25M12 14.5l4.25-4.25M4 16.5v2a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-2' }),
      )
    }

    function PreviewDownloadButton(props) {
      const abs = props && typeof props.absolutePath === 'string' ? props.absolutePath : ''
      if (!abs) return null
      const label = (typeof navigator !== 'undefined' && String(navigator.language || '').toLowerCase().startsWith('zh')) ? '下载到手机' : 'Download to phone'
      return React.createElement(
        'button',
        {
          type: 'button',
          className: DL_BTN_CLASS,
          title: label,
          'aria-label': label,
          'data-mobile-qr-download': '1',
          onClick: (ev) => { if (ev) { ev.preventDefault(); ev.stopPropagation() } downloadAbsPath(abs) },
        },
        DownloadIconSvg(),
      )
    }

    function UnpreviewableDownloadButton(props) {
      const abs = props && typeof props.absolutePath === 'string' ? props.absolutePath : ''
      if (!abs) return null
      const label = (typeof navigator !== 'undefined' && String(navigator.language || '').toLowerCase().startsWith('zh')) ? '下载文件到手机' : 'Download file'
      return React.createElement(
        'button',
        {
          type: 'button',
          className: DL_WIDE_CLASS,
          'data-mobile-qr-unpreviewable-download': '1',
          onClick: (ev) => { if (ev) { ev.preventDefault(); ev.stopPropagation() } downloadAbsPath(abs) },
        },
        DownloadIconSvg(),
        React.createElement('span', null, label),
      )
    }

    const name = 'dsh-mobile-qr-login'
    const inject = ['slots']

    function apply(ctx) {
      ctx.slots.inject('plugins.bundle.config', () =>
        ctx.slots.register({ name: 'plugins.bundle.config', key: 'dsh-mobile-qr-login' }, MobileQrConfig),
      )
      ctx.effect(() => {
        const style = document.createElement('style')
        style.dataset.plugin = 'dsh-mobile-qr-login-download'
        style.textContent = DL_CSS
        document.head.append(style)
        return () => { style.remove() }
      }, 'dsh-mobile-qr-login: download button styles')
      ctx.slots.inject('sidebar.right.tab.document.actions', () =>
        ctx.slots.register(
          { name: 'sidebar.right.tab.document.actions', id: 'mobile-qr-preview-download', order: 20 },
          PreviewDownloadButton,
        ),
      )
      ctx.slots.inject('sidebar.right.tab.document.unpreviewable', () =>
        ctx.slots.register(
          { name: 'sidebar.right.tab.document.unpreviewable', id: 'mobile-qr-unpreviewable-download', order: 20 },
          UnpreviewableDownloadButton,
        ),
      )
    }

    exports.name = name
    exports.inject = inject
    exports.apply = apply
    return module.exports
  },
})
