package com.tailscale.ipn

import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import org.json.JSONObject

class DshWebActivity : ComponentActivity() {
  companion object {
    const val PREFS = "dsh_hub_state"
    const val KEY_SERVER_BASE = "server_base"
    const val KEY_PAGES_URL = "github_pages_url"
    const val KEY_AUTH_COOKIES = "saved_auth_cookies_json"
    const val KEY_COOKIE_HASH = "cookie_hash"
    const val KEY_COOKIE_ISSUED_AT = "cookie_issued_at"
    private const val TAG = "DshWebActivity"
    private const val STATE_SPLASH = 0
    private const val STATE_NATIVE = 1
    private const val STATE_WEB = 2
    private const val REQ_NOTIFY = 1001
    private const val MAX_PAGES_TEXT_BYTES = 65536
  }

  private val handler = Handler(Looper.getMainLooper())
  private lateinit var root: FrameLayout
  private lateinit var webView: WebView
  private lateinit var prefs: android.content.SharedPreferences
  private lateinit var vpnStatusText: TextView
  private lateinit var pagesInput: EditText
  private lateinit var serverInput: EditText
  private lateinit var tokenInput: EditText

  private var state = STATE_SPLASH
  private var splashRunnable: Runnable? = null
  private var cookieRunnable: Runnable? = null
  private var vpnRunnable: Runnable? = null
  private var splashProgress: ProgressBar? = null
  private var splashStatusText: TextView? = null
  private var nativeProgress: ProgressBar? = null
  private var netProbeText: TextView? = null
  private var probeGen = 0
  private var filePathCallback: ValueCallback<Array<Uri>>? = null
  private var autoFetchAttempted = false

  @Volatile private var fetchInProgress = false
  @Volatile private var lastPageUrl: String? = null

  private val fileChooserLauncher =
      registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val cb = filePathCallback
        filePathCallback = null
        if (cb != null) {
          if (result.resultCode == Activity.RESULT_OK) {
            val uris =
                try {
                  WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
                } catch (e: Exception) {
                  Log.w(TAG, "parseResult failed", e)
                  null
                }
            cb.onReceiveValue(uris)
          } else {
            cb.onReceiveValue(null)
          }
        }
      }

  private val cameraPermissionLauncher =
      registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchQrScanner() else toast("未授予相机权限，也可使用下方粘贴 token / 登录链接")
      }

  private val scanLauncher =
      registerForActivityResult(ScanContract()) { result ->
        val text = result?.contents
        if (text.isNullOrBlank()) {
          toast("未识别到二维码")
        } else {
          handleScannedText(text)
        }
      }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    window.statusBarColor = Color.parseColor("#0B1220")
    window.navigationBarColor = Color.parseColor("#0B1220")
    window.decorView.systemUiVisibility = 0
    prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    // Ensure HttpURLConnection never uses an ambient CookieHandler; cookies are attached explicitly
    // only for the exact current proxy host.
    try {
      java.net.CookieHandler.setDefault(null)
    } catch (_: Exception) {
    }

    root = FrameLayout(this)
    root.setBackgroundColor(Color.parseColor("#0B1220"))
    setContentView(root)

    ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
      val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
      view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
      insets
    }
    ViewCompat.requestApplyInsets(root)

    // Clear legacy WebView SOCKS5 override before any URL is loaded.
    UserspaceProxy.clearWebViewProxy {}
    setupWebView()
    onBackPressedDispatcher.addCallback(
        this,
        object : OnBackPressedCallback(true) {
          override fun handleOnBackPressed() {
            when (state) {
              STATE_WEB -> {
                if (webView.canGoBack()) webView.goBack() else showNativePage()
              }
              STATE_NATIVE -> {
                if (serverBase().isNotBlank() && hasValidCookie()) enterWeb(null) else finish()
              }
              else -> finish()
            }
          }
        })

    if (intent?.getBooleanExtra("openNative", false) == true) {
      showNativePage()
    } else if (serverBase().isBlank()) {
      showNativePage()
      toast("请先填写代理域名、获取域名或扫码登录")
    } else {
      showSplash()
    }
    startCookieWatcher()
    handler.postDelayed({ if (serverBase().isBlank()) maybeAutoFetchDomain() }, 800)
  }

  override fun onResume() {
    super.onResume()
    UserspaceProxy.clearWebViewProxy {}
    checkCookieState()
  }

  override fun onDestroy() {
    filePathCallback?.onReceiveValue(null)
    filePathCallback = null
    cleanupBlobStreams()
    super.onDestroy()
    splashRunnable?.let { handler.removeCallbacks(it) }
    cookieRunnable?.let { handler.removeCallbacks(it) }
    vpnRunnable?.let { handler.removeCallbacks(it) }
    probeGen++
    root.removeAllViews()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    if (intent.getBooleanExtra("openNative", false)) {
      showNativePage()
    }
  }

  // ---------------- Domain normalization & storage ----------------

  private fun serverBase(): String =
      prefs.getString(KEY_SERVER_BASE, "")?.trim()?.removeSuffix("/").orEmpty()

  private fun currentProxyHost(): String? =
      try {
        serverBase().takeIf { it.isNotBlank() }?.let { Uri.parse(it).host }
      } catch (_: Exception) {
        null
      }

  private fun currentProxyPort(): Int {
    val u = try { Uri.parse(serverBase()) } catch (_: Exception) { null }
    return if (u != null && u.port > 0) u.port else 443
  }

  /**
   * Normalizes bare domain or https URL to https://<host>. Rejects http://, spaces, @ userinfo and
   * malformed hostnames; strips trailing slash, non-root path and port.
   */
  private fun normalizeProxyBase(raw: String): String? {
    val t = raw.trim()
    if (t.isEmpty() || t.any { it.isWhitespace() } || '@' in t) return null
    val withScheme =
        when {
          t.startsWith("https://", ignoreCase = true) -> t
          t.startsWith("http://", ignoreCase = true) -> return null
          t.contains("://") -> return null
          else -> "https://$t"
        }
    val uri = try { Uri.parse(withScheme) } catch (_: Exception) { null } ?: return null
    if (!"https".equals(uri.scheme, ignoreCase = true)) return null
    if (!uri.userInfo.isNullOrEmpty()) return null
    val authority = withScheme.substringAfter("://", "").substringBefore('/').substringBefore('?')
    val colonIdx = authority.lastIndexOf(':')
    if (colonIdx >= 0) {
      val portPart = authority.substring(colonIdx + 1)
      if (portPart.isEmpty() || portPart.any { !it.isDigit() }) return null
    }
    val host = uri.host?.lowercase(Locale.ROOT) ?: return null
    val valid =
        Regex(
            "^(?=.{1,253}$)([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)*" +
                "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
            .matches(host)
    if (!valid) return null
    return "https://$host"
  }

  private fun saveServerBase(base: String) {
    prefs.edit().putString(KEY_SERVER_BASE, base).apply()
    plantAuthCookies(base)
  }

  private fun isCurrentProxyOrigin(url: String?): Boolean {
    if (url.isNullOrBlank() || serverBase().isBlank()) return false
    val uri = try { Uri.parse(url) } catch (_: Exception) { null } ?: return false
    if (!"https".equals(uri.scheme, ignoreCase = true)) return false
    val targetPort = if (uri.port > 0) uri.port else 443
    return uri.host.equals(currentProxyHost(), ignoreCase = true) && targetPort == currentProxyPort()
  }

  private fun isAllowedProxyUrl(url: String?): Boolean = isCurrentProxyOrigin(url)

  private fun isTrustedWebPage(): Boolean = isCurrentProxyOrigin(lastPageUrl ?: webViewSafeUrl())

  private fun webViewSafeUrl(): String? =
      try {
        webView.url
      } catch (_: Exception) {
        null
      }

  // ---------------- HTTPS probe (direct, no Tailscale / SOCKS5) ----------------

  private fun showSplash() {
    splashRunnable?.let { handler.removeCallbacks(it) }
    state = STATE_SPLASH
    UserspaceProxy.clearWebViewProxy {}

    val container = LinearLayout(this)
    container.orientation = LinearLayout.VERTICAL
    container.gravity = Gravity.CENTER
    container.setBackgroundColor(Color.parseColor("#0B1220"))
    val pad = dp(28)
    container.setPadding(pad, pad, pad, pad)

    val title = TextView(this)
    title.text = "DSH"
    title.textSize = 44f
    title.setTextColor(Color.WHITE)
    title.gravity = Gravity.CENTER

    val bar = ProgressBar(this, null, android.R.style.Widget_ProgressBar_Horizontal)
    bar.max = 100
    bar.progress = 10
    bar.progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#3B82F6"))
    val blp = LinearLayout.LayoutParams(dp(260), dp(8))
    blp.setMargins(0, dp(26), 0, dp(16))
    bar.layoutParams = blp

    val status = TextView(this)
    status.text = "HTTPS 直连中 · 正在检查代理域名连接…"
    status.textSize = 14f
    status.setTextColor(Color.parseColor("#94A3B8"))
    status.gravity = Gravity.CENTER
    status.setPadding(dp(8), dp(8), dp(8), dp(14))
    splashProgress = bar
    splashStatusText = status

    val hint = TextView(this)
    hint.text = "已登录且服务可达时自动进入 · 点击此页进入域名设置 / 扫码登录"
    hint.textSize = 12f
    hint.setTextColor(Color.parseColor("#64748B"))
    hint.gravity = Gravity.CENTER

    container.addView(title)
    container.addView(bar)
    container.addView(status)
    container.addView(hint)
    container.setOnClickListener { if (state == STATE_SPLASH) showNativePage() }

    swapContent(container)
    startProbe()
  }

  private fun startProbe() {
    val base = serverBase()
    if (base.isBlank() || normalizeProxyBase(base) == null) {
      if (state == STATE_SPLASH) {
        showNativePage()
      } else {
        nativeProgress?.progress = 15
        netProbeText?.text = "尚未设置有效代理域名：请在下方填写或从 GitHub Pages 获取。"
      }
      return
    }
    val gen = ++probeGen
    Thread { runProbeLoop(gen, base) }.start()
  }

  private fun runProbeLoop(gen: Int, base: String) {
    val start = System.currentTimeMillis()
    val deadline = start + 15000L
    var attempt = 0
    val uri = Uri.parse(base)
    val host = uri.host ?: return
    val port = if (uri.port > 0) uri.port else 443

    while (gen == probeGen && System.currentTimeMillis() < deadline) {
      attempt++
      var tcpOk = false
      var tcpMs = -1L
      var tcpErr = ""
      val t0 = System.nanoTime()
      try {
        Socket().use { s ->
          s.connect(InetSocketAddress(host, port), 4000)
          tcpMs = (System.nanoTime() - t0) / 1000000L
          tcpOk = true
        }
      } catch (e: Exception) {
        tcpErr = e.javaClass.simpleName
      }

      if (tcpOk) {
        var httpCode = -1
        var httpMs = -1L
        val h0 = System.nanoTime()
        var conn: HttpURLConnection? = null
        try {
          // Direct HTTPS GET; deliberately never attach DSH Cookie or Authorization.
          conn = openDirectConnection("$base/")
          conn.connectTimeout = 5000
          conn.readTimeout = 5000
          conn.instanceFollowRedirects = false
          conn.requestMethod = "GET"
          httpCode = conn.responseCode
          httpMs = (System.nanoTime() - h0) / 1000000L
        } catch (_: Exception) {
          httpMs = (System.nanoTime() - h0) / 1000000L
        } finally {
          conn?.disconnect()
        }
        if (httpCode in 200..499) {
          runOnUiThread { onProbeReady(gen, tcpMs, httpCode, httpMs) }
          return
        }
        runOnUiThread {
          onProbeProgress(gen, attempt, tcpMs, true, "HTTPS 已连接，等待 DSH 响应（HTTP $httpCode）")
        }
      } else {
        val elapsedSec = (System.currentTimeMillis() - start) / 1000L
        runOnUiThread {
          onProbeProgress(gen, attempt, tcpMs, false, "HTTPS 端口未连通（已等 ${elapsedSec}s，$tcpErr）")
        }
      }

      try {
        Thread.sleep(1500)
      } catch (_: InterruptedException) {
        return
      }
    }
    if (gen == probeGen) {
      runOnUiThread { onProbeTimeout(gen) }
    }
  }

  private fun onProbeProgress(
      gen: Int,
      attempt: Int,
      tcpMs: Long,
      tcpOk: Boolean,
      detail: String,
  ) {
    if (gen != probeGen) return
    if (state == STATE_SPLASH) {
      splashProgress?.progress = 25 + (attempt % 4) * 10
      splashStatusText?.text =
          "HTTPS 直连中（免 VPN）\n代理主机：${currentProxyHost()}\n" +
              (if (tcpOk) "网络已连通 (${tcpMs}ms)\n" else "正在重试连接…\n") + detail
      splashStatusText?.setTextColor(Color.parseColor("#CBD5E1"))
    } else if (state == STATE_NATIVE && netProbeText != null) {
      nativeProgress?.progress = 35
      netProbeText?.text = "链路检测：$detail\n（手机系统网络直接访问 https:// 代理域名）"
    }
  }

  private fun onProbeReady(gen: Int, tcpMs: Long, httpCode: Int, httpMs: Long) {
    if (gen != probeGen) return
    val hasCookie = hasValidCookie()
    if (state == STATE_SPLASH) {
      splashProgress?.progress = 100
      splashStatusText?.setTextColor(Color.parseColor("#4ADE80"))
      splashStatusText?.text =
          "HTTPS 直连成功（${tcpMs}ms）\nDSH 响应 HTTP $httpCode（${httpMs}ms）\n\n" +
              (if (hasCookie) "登录有效，正在进入界面…" else "未登录，进入扫码 / 登录管理页…")
      val r = Runnable {
        if (state == STATE_SPLASH && gen == probeGen) {
          if (hasCookie) enterWeb(null) else showNativePage()
        }
      }
      splashRunnable = r
      handler.postDelayed(r, 450)
    } else if (state == STATE_NATIVE) {
      nativeProgress?.progress = 100
      netProbeText?.setTextColor(Color.parseColor("#4ADE80"))
      netProbeText?.text = "HTTPS 直连正常：已连通 (${tcpMs}ms) → DSH 响应 HTTP $httpCode (${httpMs}ms)"
    }
  }

  private fun onProbeTimeout(gen: Int) {
    if (gen != probeGen) return
    if (state == STATE_SPLASH) {
      splashProgress?.progress = 25
      splashStatusText?.setTextColor(Color.parseColor("#FCA5A5"))
      splashStatusText?.text =
          "HTTPS 连接超时（15 秒未连通）\n代理域名可能已失效，可自动尝试从 GitHub Pages 更新。\n\n点击屏幕进入管理页"
    } else if (state == STATE_NATIVE) {
      nativeProgress?.progress = 20
      netProbeText?.setTextColor(Color.parseColor("#FCA5A5"))
      netProbeText?.text = "HTTPS 连接超时：当前代理域名未连通，请检查域名或从 GitHub Pages 重新获取。"
    }
    maybeAutoFetchDomain()
  }

  // ---------------- Native management page ----------------

  private fun showNativePage() {
    splashRunnable?.let { handler.removeCallbacks(it) }
    probeGen++
    state = STATE_NATIVE

    val rootLayout = LinearLayout(this)
    rootLayout.orientation = LinearLayout.VERTICAL
    rootLayout.setPadding(dp(20), dp(24), dp(20), dp(24))
    rootLayout.setBackgroundColor(Color.parseColor("#0F172A"))

    val title = TextView(this)
    title.text = "DSH 控制台（HTTPS 直连）"
    title.textSize = 23f
    title.setTextColor(Color.WHITE)
    rootLayout.addView(title)

    vpnStatusText = TextView(this)
    vpnStatusText.textSize = 14f
    vpnStatusText.setTextColor(Color.parseColor("#A5B4FC"))
    vpnStatusText.setPadding(0, dp(8), 0, dp(8))
    rootLayout.addView(vpnStatusText)

    val nbar = ProgressBar(this, null, android.R.style.Widget_ProgressBar_Horizontal)
    nbar.max = 100
    nbar.progress = 10
    nbar.progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#3B82F6"))
    val nblp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8))
    nblp.setMargins(0, dp(4), 0, dp(6))
    nbar.layoutParams = nblp
    nativeProgress = nbar
    rootLayout.addView(nbar)

    netProbeText = TextView(this)
    netProbeText?.textSize = 12f
    netProbeText?.setTextColor(Color.parseColor("#CBD5E1"))
    netProbeText?.setPadding(0, 0, 0, dp(8))
    rootLayout.addView(netProbeText)

    // Input A: GitHub Pages URL -> auto fetch proxy domain
    val pagesLabel = TextView(this)
    pagesLabel.text = "GitHub Pages 地址（自动获取代理域名）"
    pagesLabel.textSize = 14f
    pagesLabel.setTextColor(Color.parseColor("#E2E8F0"))
    pagesLabel.setPadding(0, dp(12), 0, dp(4))
    rootLayout.addView(pagesLabel)

    pagesInput = makeEditText("https://xxx.github.io/xxx/")
    pagesInput.setText(prefs.getString(KEY_PAGES_URL, ""))
    rootLayout.addView(pagesInput)

    rootLayout.addView(
        makeButton("获取域名", "#0D9488") {
          val raw = pagesInput.text.toString().trim()
          if (raw.isNotEmpty()) prefs.edit().putString(KEY_PAGES_URL, raw).apply()
          fetchProxyDomainFromPages(raw, manual = true)
        })

    // Input B: manual proxy domain (source of truth)
    val serverLabel = TextView(this)
    serverLabel.text = "手动填写代理域名"
    serverLabel.textSize = 14f
    serverLabel.setTextColor(Color.parseColor("#E2E8F0"))
    serverLabel.setPadding(0, dp(12), 0, dp(4))
    rootLayout.addView(serverLabel)

    serverInput = makeEditText("https://xxxx.trycloudflare.com")
    serverInput.setText(serverBase())
    rootLayout.addView(serverInput)

    rootLayout.addView(
        makeButton("保存并连接", "#2563EB") {
          val raw = serverInput.text.toString()
          if (raw.trim().startsWith("http://", ignoreCase = true)) {
            toast("公网代理必须使用 https://")
            return@makeButton
          }
          val base = normalizeProxyBase(raw)
          if (base == null) {
            toast("域名格式不正确，应为 https://xxxx.trycloudflare.com")
          } else {
            serverInput.setText(base)
            saveServerBase(base)
            toast("已保存代理域名，HTTPS 直连中…")
            enterWeb(serverBase() + "/", forceReload = true)
          }
        })

    // Prominent QR login + paste token fallback
    rootLayout.addView(
        makeButton("扫码登录（扫电脑插件页二维码）", "#2563EB") { startQrScan() })

    val altLabel = TextView(this)
    altLabel.text = "兜底：粘贴 token 或带 ?token= 的登录链接（忽略链接里的 IP/域名）"
    altLabel.textSize = 12f
    altLabel.setTextColor(Color.parseColor("#94A3B8"))
    altLabel.setPadding(0, dp(14), 0, dp(4))
    rootLayout.addView(altLabel)

    tokenInput = makeEditText("粘贴 token 或完整登录链接…")
    rootLayout.addView(tokenInput)

    rootLayout.addView(
        makeButton("使用 token / 登录链接登录", "#475569") {
          loginWithToken(tokenInput.text.toString())
        })

    if ((webViewSafeUrl() ?: "").isNotBlank() && isCurrentProxyOrigin(webViewSafeUrl())) {
      rootLayout.addView(
          makeButton("返回当前 DSH 页面", "#334155") { enterWeb(null) })
    }
    rootLayout.addView(
        makeButton("重新检测 HTTPS 连接", "#334155") {
          updateConnectionStatus()
          startProbe()
        })

    updateConnectionStatus()
    maybeRequestNotificationPermissionOnce()

    val scroll = ScrollView(this)
    scroll.addView(rootLayout)
    swapContent(scroll)
    if (serverBase().isNotBlank()) startProbe()

    vpnRunnable?.let { handler.removeCallbacks(it) }
    val vr =
        object : Runnable {
          override fun run() {
            if (state == STATE_NATIVE) {
              updateConnectionStatus()
              handler.postDelayed(this, 3000)
            }
          }
        }
    vpnRunnable = vr
    handler.postDelayed(vr, 3000)
  }

  private fun updateConnectionStatus() {
    if (!::vpnStatusText.isInitialized) return
    val base = serverBase()
    vpnStatusText.text =
        if (base.isBlank()) "当前模式：HTTPS 直连中（免 VPN）\n当前代理域名：未设置"
        else "当前模式：HTTPS 直连中（免 VPN）\n当前代理域名：$base"
  }

  // ---------------- GitHub Pages plain-text fetch ----------------

  private fun maybeAutoFetchDomain() {
    if (autoFetchAttempted) return
    val pages = prefs.getString(KEY_PAGES_URL, "")?.trim().orEmpty()
    if (pages.isBlank()) return
    autoFetchAttempted = true
    fetchProxyDomainFromPages(pages, manual = false)
  }

  private fun normalizePagesUrl(raw: String): String? {
    val t = raw.trim()
    if (t.isEmpty() || t.any { it.isWhitespace() } || '@' in t) return null
    val candidate =
        when {
          t.startsWith("https://", ignoreCase = true) -> t
          t.startsWith("http://", ignoreCase = true) -> return null
          t.contains("://") -> return null
          else -> "https://$t"
        }
    val uri = try { Uri.parse(candidate) } catch (_: Exception) { null } ?: return null
    if (uri.scheme != "https" || uri.host.isNullOrBlank()) return null
    return candidate
  }

  private fun openDirectConnection(url: String): HttpURLConnection {
    // Never pass a java.net.Proxy; direct HTTPS only.
    return URL(url).openConnection() as HttpURLConnection
  }

  private fun fetchProxyDomainFromPages(rawPagesUrl: String, manual: Boolean) {
    if (fetchInProgress) {
      if (manual) toast("正在获取域名，请稍候…")
      return
    }
    val validPagesUrl = normalizePagesUrl(rawPagesUrl)
    if (validPagesUrl == null) {
      if (manual) toast("GitHub Pages 地址需使用 https:// 且域名合法")
      return
    }
    fetchInProgress = true
    if (manual) toast("正在从 GitHub Pages 获取代理域名…")

    Thread {
      var result: String? = null
      var error: String = "未获取到有效代理域名"
      try {
        var current = appendCacheBuster(validPagesUrl)
        var hops = 0
        while (hops <= 3) {
          var conn: HttpURLConnection? = null
          try {
            conn = openDirectConnection(current)
            conn.connectTimeout = 10000
            conn.readTimeout = 10000
            conn.instanceFollowRedirects = false
            conn.requestMethod = "GET"
            conn.setRequestProperty("Accept", "text/plain, text/*, */*")
            conn.setRequestProperty("Cache-Control", "no-cache")
            // SECURITY: never set Cookie, Authorization or token headers on GitHub Pages requests.
            val code = conn.responseCode
            if (code in 301..303 || code == 307 || code == 308) {
              val loc = conn.getHeaderField("Location")
              val next = loc?.let { runCatching { URL(URL(current), it).toString() }.getOrNull() }
              if (next.isNullOrBlank() || !next.startsWith("https://", ignoreCase = true)) {
                error = "GitHub Pages 重定向地址非 HTTPS，已中止"
                break
              }
              current = next
              hops++
              continue
            }
            if (code !in 200..299) {
              error = "GitHub Pages 返回 HTTP $code"
              break
            }
            val text = readLimitedUtf8(conn, MAX_PAGES_TEXT_BYTES)
            val parsed = parseProxyDomainFromText(text)
            if (parsed != null) result = parsed else error = "页面内容中未找到 *.trycloudflare.com 域名"
          } catch (e: Exception) {
            error = "获取失败：" + (e.javaClass.simpleName)
          } finally {
            try {
              conn?.disconnect()
            } catch (_: Exception) {
            }
          }
          break
        }
      } finally {
        fetchInProgress = false
      }

      val domain = result
      runOnUiThread {
        if (domain != null) {
          prefs.edit()
              .putString(KEY_PAGES_URL, validPagesUrl)
              .apply()
          saveServerBase(domain)
          if (::serverInput.isInitialized && state == STATE_NATIVE) {
            serverInput.setText(domain)
          }
          toast("已获取并保存代理域名：$domain")
          Log.d(TAG, "Proxy domain updated from GitHub Pages: $domain")
          if (state == STATE_NATIVE || state == STATE_SPLASH) {
            updateConnectionStatus()
            startProbe()
          } else if (state == STATE_WEB && !isCurrentProxyOrigin(webViewSafeUrl())) {
            enterWeb(domain + "/", forceReload = true)
          }
        } else if (manual) {
          toast(error)
        } else {
          Log.w(TAG, "Auto fetch domain failed: $error")
        }
      }
    }.start()
  }

  private fun appendCacheBuster(url: String): String {
    val sep = if (url.contains('?')) '&' else '?'
    return "$url${sep}t=${System.currentTimeMillis()}"
  }

  private fun readLimitedUtf8(conn: HttpURLConnection, maxBytes: Int): String {
    val out = java.io.ByteArrayOutputStream()
    conn.inputStream.use { input ->
      val buf = ByteArray(4096)
      var total = 0
      while (total < maxBytes) {
        val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
        if (n < 0) break
        out.write(buf, 0, n)
        total += n
      }
    }
    return String(out.toByteArray(), StandardCharsets.UTF_8)
  }

  private fun parseProxyDomainFromText(body: String): String? {
    val t = body.trim()
    if (t.isEmpty()) return null
    val bare = t.removeSuffix("/").trim()
    if (Regex("^[a-zA-Z0-9.-]+\\.trycloudflare\\.com$", RegexOption.IGNORE_CASE).matches(bare)) {
      return normalizeProxyBase(bare)
    }
    if (Regex("^https://[a-zA-Z0-9.-]+\\.trycloudflare\\.com/?$", RegexOption.IGNORE_CASE).matches(t)) {
      return normalizeProxyBase(t)
    }
    Regex("https://[a-zA-Z0-9.-]+\\.trycloudflare\\.com", RegexOption.IGNORE_CASE)
        .find(t)
        ?.let { return normalizeProxyBase(it.value) }
    // Fallback to first other valid https hostname if no trycloudflare URL is present.
    Regex("https://[a-zA-Z0-9](?:[a-zA-Z0-9.-]*[a-zA-Z0-9])?", RegexOption.IGNORE_CASE)
        .find(t)
        ?.let { return normalizeProxyBase(it.value) }
    return null
  }

  // ---------------- QR scan & token login ----------------

  private fun startQrScan() {
    val granted =
        ActivityCompat.checkSelfPermission(this, android.Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    if (granted) launchQrScanner() else cameraPermissionLauncher.launch(android.Manifest.permission.CAMERA)
  }

  private fun launchQrScanner() {
    try {
      val options = ScanOptions()
      options.setDesiredBarcodeFormats(ScanOptions.QR_CODE)
      options.setPrompt("对准电脑屏幕上的登录二维码")
      options.setBeepEnabled(false)
      options.setOrientationLocked(false)
      scanLauncher.launch(options)
    } catch (e: Exception) {
      toast("无法启动相机扫码：" + e.message)
    }
  }

  private fun handleScannedText(raw: String) {
    val token = extractLoginToken(raw)
    if (token.isNullOrBlank()) {
      toast("二维码中未找到有效 token，请扫插件页登录二维码或手动粘贴 token")
      return
    }
    loginWithToken(raw)
  }

  /**
   * Rules agreed with desktop plugin:
   * 1) For URL: query parameter token first (URLDecoder.decode once), else fragment token=.
   * 2) Otherwise the whole trimmed text is the token.
   */
  private fun extractLoginToken(raw: String): String? {
    val t = raw.trim()
    if (t.isEmpty()) return null
    if (t.startsWith("https://", ignoreCase = true) || t.startsWith("http://", ignoreCase = true)) {
      fun decodePart(v: String): String? =
          runCatching { URLDecoder.decode(v, StandardCharsets.UTF_8.name()) }
              .getOrNull()
              ?.takeIf { it.isNotBlank() }

      val qIdx = t.indexOf('?')
      if (qIdx >= 0) {
        val hashIdx = t.indexOf('#', qIdx)
        val query = t.substring(qIdx + 1, if (hashIdx >= 0) hashIdx else t.length)
        for (pair in query.split('&')) {
          if (pair.substringBefore('=') == "token") {
            val v = decodePart(pair.substringAfter('=', ""))
            if (v != null) return v
          }
        }
      }
      val hashIdx = t.indexOf('#')
      if (hashIdx >= 0) {
        val fragment = t.substring(hashIdx + 1)
        for (pair in fragment.split('&')) {
          if (pair.substringBefore('=') == "token") {
            val v = decodePart(pair.substringAfter('=', ""))
            if (v != null) return v
          }
        }
      }
      return null
    }
    return t
  }

  private fun maskSecret(secret: String): String =
      if (secret.length <= 6) "***" else secret.take(6) + "..."

  private fun loginWithToken(rawText: String) {
    val token = extractLoginToken(rawText)
    if (token.isNullOrBlank()) {
      toast("请输入 token 或带 token 参数的登录链接")
      return
    }
    var base = serverBase()
    if (base.isBlank()) {
      // Ignore QR IP/host for login, but offer its https origin as a hint for the user to confirm.
      val candidateOrigin =
          runCatching { Uri.parse(rawText.trim()) }
              .getOrNull()
              ?.let { uri ->
                if (uri.scheme.equals("https", true) && uri.host != null) {
                  normalizeProxyBase("https://${uri.host}")
                } else null
              }
      if (state != STATE_NATIVE) showNativePage()
      if (candidateOrigin != null) {
        serverInput.setText(candidateOrigin)
        tokenInput.setText(rawText.trim())
        toast("当前代理域名为空，已填入链接中的域名供参考；请先确认点击「保存并连接」，再重新扫码登录")
      } else {
        toast("当前代理域名为空，请先在上方填写代理域名并点击「保存并连接」，然后再扫码")
      }
      return
    }
    base = normalizeProxyBase(base) ?: base
    val loginUrl = base + "/?token=" + URLEncoder.encode(token, StandardCharsets.UTF_8.name())
    Log.d(TAG, "Login via token=" + maskSecret(token) + " on proxy host=" + currentProxyHost())
    if (::tokenInput.isInitialized) tokenInput.text?.clear()
    enterWeb(loginUrl, forceReload = true)
  }

  // ---------------- WebView (HTTPS direct + strict origin guard) ----------------

  @SuppressLint("SetJavaScriptEnabled")
  private fun setupWebView() {
    webView = WebView(this)
    val cm = CookieManager.getInstance()
    cm.setAcceptCookie(true)
    cm.setAcceptThirdPartyCookies(webView, false)

    val s = webView.settings
    s.javaScriptEnabled = true
    s.domStorageEnabled = true
    s.databaseEnabled = true
    s.useWideViewPort = true
    s.loadWithOverviewMode = true
    s.mediaPlaybackRequiresUserGesture = false

    webView.webViewClient =
        object : WebViewClient() {
          override fun shouldOverrideUrlLoading(
              view: WebView?,
              request: WebResourceRequest?,
          ): Boolean {
            val u = request?.url?.toString() ?: return true
            if (u.startsWith("about:blank")) return false
            if (u.startsWith("blob:") || u.startsWith("data:")) {
              if (isTrustedWebPage()) triggerJsBlobSave(u, null) else toast("已阻止非当前代理页面的下载")
              return true
            }
            val uri = try { Uri.parse(u) } catch (_: Exception) { null }
            if (uri == null || !"https".equals(uri.scheme, ignoreCase = true)) {
              toast("公网代理必须使用 https://，已阻止非 HTTPS 访问")
              return true
            }
            if (u.contains("/api/mobile-qr/download") && isAllowedProxyUrl(u)) {
              val hint =
                  try {
                    uri.getQueryParameter("filename")
                        ?: uri.getQueryParameter("path")?.substringAfterLast('/')
                  } catch (_: Exception) {
                    null
                  }
              handleWebDownload(u, webView.settings.userAgentString, null, null, hint)
              return true
            }
            if (isAllowedProxyUrl(u)) return false

            openExternalUrl(u)
            return true
          }

          override fun shouldInterceptRequest(
              view: WebView?,
              request: WebResourceRequest?,
          ): WebResourceResponse? {
            val scheme = request?.url?.scheme?.lowercase(Locale.ROOT)
            if (scheme == "http" || scheme == "file") {
              return WebResourceResponse(
                  "text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }
            return super.shouldInterceptRequest(view, request)
          }

          override fun onPageStarted(
              view: WebView?,
              url: String?,
              favicon: android.graphics.Bitmap?,
          ) {
            super.onPageStarted(view, url, favicon)
            lastPageUrl = url
            if (url.isNullOrBlank() || url.startsWith("about:blank")) return
            if (isCurrentProxyOrigin(url)) return
            view?.stopLoading()
            if (url.startsWith("https://", ignoreCase = true)) {
              openExternalUrl(url)
            } else {
              toast("公网代理必须使用 https://，已阻止非 HTTPS 页面")
            }
          }

          private var retryCount = 0

          override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            lastPageUrl = url
            retryCount = 0
            if (isCurrentProxyOrigin(url)) {
              persistAuthCookies(serverBase())
              checkCookieState()
              installDownloadClickHook()
            }
          }

          override fun onReceivedError(
              view: WebView?,
              errorCode: Int,
              description: String?,
              failingUrl: String?,
          ) {
            super.onReceivedError(view, errorCode, description, failingUrl)
            if (state == STATE_WEB && isCurrentProxyOrigin(failingUrl)) {
              if (retryCount < 3) {
                retryCount++
                handler.postDelayed(
                    {
                      if (state == STATE_WEB) {
                        plantAuthCookies(serverBase())
                        webView.loadUrl(serverBase() + "/")
                      }
                    },
                    4000)
              } else {
                maybeAutoFetchDomain()
              }
            }
          }
        }

    webView.webChromeClient =
        object : WebChromeClient() {
          override fun onShowFileChooser(
              view: WebView?,
              filePathCallback: ValueCallback<Array<Uri>>?,
              fileChooserParams: FileChooserParams?,
          ): Boolean {
            this@DshWebActivity.filePathCallback?.onReceiveValue(null)
            this@DshWebActivity.filePathCallback = filePathCallback
            return try {
              val intent =
                  (fileChooserParams?.createIntent()
                      ?: Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                      }).apply {
                        if (action == Intent.ACTION_GET_CONTENT ||
                            action == Intent.ACTION_OPEN_DOCUMENT) {
                          addCategory(Intent.CATEGORY_OPENABLE)
                          if (type.isNullOrBlank()) type = "*/*"
                          putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                      }
              fileChooserLauncher.launch(intent)
              true
            } catch (e: Exception) {
              Log.w(TAG, "launch file chooser failed", e)
              this@DshWebActivity.filePathCallback = null
              filePathCallback?.onReceiveValue(null)
              toast("无法打开文件选择器")
              true
            }
          }
        }

    webView.addJavascriptInterface(BlobDownloadBridge(), "__dshFileBridge")
    webView.addJavascriptInterface(DownloadBridge(), "__dshDownloadBridge")
    webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
      if (!isTrustedWebPage()) {
        toast("已阻止非当前代理域名的下载请求")
        return@setDownloadListener
      }
      if (url != null && (url.startsWith("blob:") || url.startsWith("data:"))) {
        val name =
            if (contentDisposition.isNullOrBlank()) null
            else extractDownloadFileName(contentDisposition, url, mimeType, null)
        triggerJsBlobSave(url, name)
      } else {
        handleWebDownload(url, userAgent, contentDisposition, mimeType, null)
      }
    }
  }

  private fun openExternalUrl(url: String) {
    try {
      // Never attach Cookie / Authorization / EXTRA_HEADERS to external browser intents.
      val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
      startActivity(intent)
    } catch (_: Exception) {
      toast("无法在外部浏览器打开该链接")
    }
  }

  private fun loadProxyUrl(url: String) {
    if (!isAllowedProxyUrl(url)) {
      toast("已阻止加载非当前代理域名或非 HTTPS 地址")
      return
    }
    plantAuthCookies(serverBase())
    webView.loadUrl(url)
  }

  // ---------------- 文件下载（同源校验 + 跨源跳转去 Cookie + 文件名清洗） ----------------

  private val blobLock = Any()
  private val blobStreams = mutableMapOf<String, Pair<File, FileOutputStream>>()

  inner class BlobDownloadBridge {
    @JavascriptInterface
    fun begin(id: String): Boolean {
      if (!isTrustedWebPage()) return false
      val safeId = sanitizeBridgeId(id) ?: return false
      return try {
        val temp = File(cacheDir, "blob_${safeId}.tmp")
        val stream = FileOutputStream(temp)
        synchronized(blobLock) {
          blobStreams.remove(safeId)?.let {
            it.second.close()
            it.first.delete()
          }
          blobStreams[safeId] = Pair(temp, stream)
        }
        true
      } catch (e: Exception) {
        Log.w(TAG, "blob begin failed", e)
        false
      }
    }

    @JavascriptInterface
    fun append(id: String, base64Chunk: String): Boolean {
      if (!isTrustedWebPage()) return false
      val safeId = sanitizeBridgeId(id) ?: return false
      return try {
        val bytes = Base64.decode(base64Chunk, Base64.NO_WRAP)
        synchronized(blobLock) {
          val entry = blobStreams[safeId] ?: return false
          entry.second.write(bytes)
        }
        true
      } catch (e: Exception) {
        Log.w(TAG, "blob append failed", e)
        false
      }
    }

    @JavascriptInterface
    fun finish(id: String, name: String, mime: String): Boolean {
      if (!isTrustedWebPage()) return false
      val safeId = sanitizeBridgeId(id) ?: return false
      val entry: Pair<File, FileOutputStream>? =
          synchronized(blobLock) {
            val e = blobStreams.remove(safeId)
            if (e != null) try {
              e.second.close()
            } catch (_: Exception) {
            }
            e
          }
      if (entry == null) return false
      return try {
        val named = ensureExtension(if (name.isBlank()) "download" else name, mime)
        val saved = saveTempToDownloads(entry.first, named, mime)
        runOnUiThread {
          toast("已保存到下载目录：${saved.first}")
          notifyFileSaved(saved.first, saved.second)
        }
        true
      } catch (e: Exception) {
        entry.first.delete()
        runOnUiThread { toast("下载保存失败：${e.message}") }
        false
      }
    }

    @JavascriptInterface
    fun abort(id: String) {
      val safeId = sanitizeBridgeId(id) ?: return
      val entry: Pair<File, FileOutputStream>? =
          synchronized(blobLock) { blobStreams.remove(safeId) }
      if (entry != null) {
        try {
          entry.second.close()
        } catch (_: Exception) {
        }
        entry.first.delete()
      }
    }

    @JavascriptInterface
    fun notifyError(message: String?) {
      runOnUiThread { toast("下载失败：${message ?: "未知错误"}") }
    }

    @JavascriptInterface
    fun saveBlob(url: String?, suggestedName: String?): Boolean {
      if (!isTrustedWebPage() || url.isNullOrBlank()) return false
      triggerJsBlobSave(url, suggestedName)
      return true
    }
  }

  inner class DownloadBridge {
    @JavascriptInterface
    fun downloadUrl(url: String?, suggestedName: String?): Boolean {
      if (!isTrustedWebPage() || !isAllowedProxyUrl(url)) {
        runOnUiThread { toast("已阻止非当前代理域名的下载请求") }
        return false
      }
      val ua =
          try {
            webView.settings.userAgentString
          } catch (_: Exception) {
            null
          }
      handleWebDownload(url, ua, null, null, suggestedName)
      return true
    }
  }

  private fun sanitizeBridgeId(id: String): String? {
    val s = id.replace(Regex("[^A-Za-z0-9_-]"), "_").take(80)
    return s.takeIf { it.isNotBlank() && id.length <= 160 }
  }

  private fun installDownloadClickHook() {
    if (!isCurrentProxyOrigin(webViewSafeUrl())) return
    val js =
        """
        (function(){
          if (!document.getElementById('dsh-ext-actions-style')) {
            var st = document.createElement('style');
            st.id = 'dsh-ext-actions-style';
            st.textContent = '[class*="externalActions"]{display:flex!important;align-items:center}';
            (document.head || document.documentElement).appendChild(st);
          }
          if (window.__dshDlHookInstalled) return;
          window.__dshDlHookInstalled = true;
          function nativeDl() {
            return window.__dshDownloadBridge && typeof window.__dshDownloadBridge.downloadUrl === 'function';
          }
          function isDownloadHref(href) {
            return !!href && (href.indexOf('/api/mobile-qr/download') !== -1 ||
              (href.indexOf('/api/file') !== -1 && href.indexOf('download=') !== -1));
          }
          function tryNative(url, name) {
            if (!url) return false;
            if (url.indexOf('blob:') === 0 || url.indexOf('data:') === 0) {
              if (window.__dshFileBridge && window.__dshFileBridge.saveBlob) {
                window.__dshFileBridge.saveBlob(url, name || '');
                return true;
              }
              return false;
            }
            if (/^https:\/\//i.test(url) && nativeDl()) {
              window.__dshDownloadBridge.downloadUrl(url, name || '');
              return true;
            }
            return false;
          }
          document.addEventListener('click', function(ev) {
            var el = ev.target;
            while (el && el.nodeType === 1 && el.tagName !== 'A') el = el.parentElement;
            if (!el || el.tagName !== 'A') return;
            var href = el.href || el.getAttribute('href') || '';
            if (!el.hasAttribute('download') && !isDownloadHref(href)) return;
            if (tryNative(href, el.getAttribute('download') || '')) {
              ev.preventDefault();
              ev.stopImmediatePropagation();
            }
          }, true);
          var origClick = HTMLAnchorElement.prototype.click;
          HTMLAnchorElement.prototype.click = function() {
            try {
              var href = this.href || this.getAttribute('href') || '';
              if ((this.hasAttribute('download') || isDownloadHref(href)) &&
                  tryNative(href, this.getAttribute('download') || '')) {
                return;
              }
            } catch (e) {}
            return origClick.apply(this, arguments);
          };
        })();
        """
            .trimIndent()
    webView.post { webView.evaluateJavascript(js, null) }
  }

  private fun cleanupBlobStreams() {
    val entries =
        synchronized(blobLock) {
          val list = blobStreams.values.toList()
          blobStreams.clear()
          list
        }
    for (e in entries) {
      try {
        e.second.close()
      } catch (_: Exception) {
      }
      e.first.delete()
    }
  }

  private fun triggerJsBlobSave(blobUrl: String, suggestedName: String?) {
    if (!isTrustedWebPage()) {
      toast("已阻止非当前代理页面的 Blob 保存")
      return
    }
    val id = "b${System.currentTimeMillis()}_${(1000..9999).random()}"
    val fallback = suggestedName?.let { sanitizeFileName(it) } ?: ""
    val js =
        """
        (function(){
          var id=${JSONObject.quote(id)};
          var fallback=${JSONObject.quote(fallback)};
          function fail(msg){
            try { window.__dshFileBridge.abort(id); } catch(e) {}
            try { window.__dshFileBridge.notifyError(String(msg||'blob save failed')); } catch(e) {}
          }
          fetch(${JSONObject.quote(blobUrl)}).then(function(r){
            if(!r.ok) throw new Error('HTTP '+r.status);
            return r.blob();
          }).then(function(b){
            var name=fallback || '';
            var mime=b.type||'application/octet-stream';
            if(!window.__dshFileBridge.begin(id)) throw new Error('init failed');
            var reader=new FileReader();
            reader.onload=function(){
              try {
                var res=String(reader.result||'');
                var comma=res.indexOf(',');
                var base=comma>=0?res.slice(comma+1):res;
                for(var i=0;i<base.length;i+=262144){
                  if(!window.__dshFileBridge.append(id, base.slice(i,i+262144))) throw new Error('chunk failed');
                }
                if(!window.__dshFileBridge.finish(id, name, mime)) throw new Error('save failed');
              } catch(e) { fail(e && e.message ? e.message : e); }
            };
            reader.onerror=function(){ fail('读取文件数据失败'); };
            reader.readAsDataURL(b);
          }).catch(function(e){
            fail(e && e.message ? e.message : '无法读取该下载内容');
          });
        })();
        """
            .trimIndent()
    webView.post { webView.evaluateJavascript(js, null) }
  }

  private fun handleWebDownload(
      url: String?,
      userAgent: String?,
      contentDisposition: String?,
      mimeType: String?,
      suggestedName: String? = null,
  ) {
    if (!isAllowedProxyUrl(url)) {
      toast("仅允许从当前代理 HTTPS 域名下载文件")
      return
    }
    val hintClean =
        run {
          val raw =
              suggestedName?.takeIf { it.isNotBlank() }
                  ?: try {
                    Uri.parse(url).getQueryParameter("path")?.substringAfterLast('/')
                  } catch (_: Exception) {
                    null
                  }
          if (raw.isNullOrBlank()) null else sanitizeFileName(raw)
        }
    runOnUiThread { toast(if (hintClean != null) "开始下载：$hintClean" else "开始下载，完成后会通知你") }
    Thread {
      var temp: File? = null
      var activeConn: HttpURLConnection? = null
      try {
        var currentUrl: String = url.orEmpty()
        lateinit var conn: HttpURLConnection
        var hops = 0
        while (true) {
          // Only HTTPS is ever followed, and Cookie is only sent to exact current proxy host.
          if (!currentUrl.startsWith("https://", ignoreCase = true)) {
            throw Exception("下载跳转目标不是 https://，已中止")
          }
          val c = openDirectConnection(currentUrl)
          c.instanceFollowRedirects = false
          c.connectTimeout = 20000
          c.readTimeout = 60000
          c.setRequestProperty("Connection", "close")
          c.setRequestProperty("Accept-Encoding", "identity")
          if (isAllowedProxyUrl(currentUrl)) {
            val cookie = CookieManager.getInstance().getCookie(currentUrl)
            if (!cookie.isNullOrBlank()) c.setRequestProperty("Cookie", cookie)
          }
          if (!userAgent.isNullOrBlank()) c.setRequestProperty("User-Agent", userAgent)
          c.setRequestProperty("Accept", "*/*")
          try {
            c.connect()
          } catch (ce: java.net.SocketTimeoutException) {
            try {
              c.disconnect()
            } catch (_: Exception) {
            }
            val u = Uri.parse(currentUrl)
            throw Exception("连接超时：${u.host} 20秒内未响应")
          }
          val code = c.responseCode
          if (code in 301..303 || code == 307 || code == 308) {
            val loc = c.getHeaderField("Location")
            c.disconnect()
            if (loc.isNullOrBlank() || hops >= 8) throw Exception("重定向异常 (HTTP $code)")
            currentUrl =
                try {
                  URL(URL(currentUrl), loc).toString()
                } catch (_: Exception) {
                  throw Exception("无法解析跳转地址")
                }
            if (!currentUrl.startsWith("https://", ignoreCase = true)) {
              throw Exception("拒绝跳转到非 https:// 地址")
            }
            hops++
            continue
          }
          conn = c
          break
        }
        activeConn = conn
        val code = conn.responseCode
        if (code !in 200..299) {
          conn.disconnect()
          activeConn = null
          throw Exception("HTTP $code")
        }
        val finalUrl =
            try {
              conn.url?.toString() ?: currentUrl
            } catch (_: Exception) {
              currentUrl
            }
        val respCd = conn.getHeaderField("Content-Disposition")
        val respMime = conn.contentType
        val finalName =
            extractDownloadFileName(
                if (!respCd.isNullOrBlank()) respCd else contentDisposition,
                finalUrl,
                if (!respMime.isNullOrBlank()) respMime else mimeType,
                suggestedName)
        val finalMime =
            if (!respMime.isNullOrBlank()) respMime.split(";")[0].trim()
            else guessMimeForName(finalName)
        val expectedLen = conn.contentLengthLong
        val tFile = File(cacheDir, "http_${System.currentTimeMillis()}.tmp")
        temp = tFile
        var gotBytes = 0L
        conn.inputStream.use { input ->
          tFile.outputStream().use { out ->
            val buf = ByteArray(65536)
            while (true) {
              val n = input.read(buf)
              if (n < 0) break
              out.write(buf, 0, n)
              gotBytes += n
            }
            out.flush()
          }
        }
        conn.disconnect()
        if (gotBytes <= 0L) throw Exception("服务器返回了空文件")
        if (expectedLen >= 0L && gotBytes != expectedLen) {
          throw Exception("下载不完整 ($gotBytes/$expectedLen 字节)")
        }
        val saved = saveTempToDownloads(tFile, finalName, finalMime)
        temp = null
        runOnUiThread {
          toast("已保存：内部存储/Download/${saved.first}")
          notifyFileSaved(saved.first, saved.second)
        }
      } catch (e: Exception) {
        Log.w(TAG, "http download failed", e)
        try {
          activeConn?.disconnect()
        } catch (_: Exception) {
        }
        try {
          temp?.delete()
        } catch (_: Exception) {
        }
        val msg =
            if (e is java.net.SocketTimeoutException) "读取响应超时：60秒未收到完整数据"
            else (e.message ?: e.toString())
        runOnUiThread { toast("下载失败：$msg") }
      }
    }.start()
  }

  private fun sanitizeFileName(raw: String): String {
    return raw
        .replace('/', '_')
        .replace('\\', '_')
        .replace("..", "_")
        .filter { it.code >= 32 && it.code != 127 }
        .trim()
        .trimStart('.')
        .take(150)
        .ifBlank { "download" }
  }

  private fun guessMimeForName(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    if (ext.isEmpty()) return "application/octet-stream"
    return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        ?: "application/octet-stream"
  }

  private fun saveTempToDownloads(temp: File, rawName: String, mimeType: String): Pair<String, Uri?> {
    val safeName = sanitizeFileName(rawName)
    val mime = mimeType.ifBlank { guessMimeForName(safeName) }
    if (Build.VERSION.SDK_INT >= 29) {
      val resolver = contentResolver
      val values =
          ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
          }
      val uri =
          resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
              ?: throw Exception("无法创建下载文件")
      try {
        val out = resolver.openOutputStream(uri) ?: throw Exception("无法写入下载文件")
        val copied = out.use { output -> temp.inputStream().use { input -> input.copyTo(output, 65536) } }
        if (copied != temp.length()) {
          try {
            resolver.delete(uri, null, null)
          } catch (_: Exception) {
          }
          throw Exception("写入下载目录时字节数不一致")
        }
        temp.delete()
        return Pair(safeName, uri)
      } catch (e: Exception) {
        try {
          resolver.delete(uri, null, null)
        } catch (_: Exception) {
        }
        throw e
      }
    }
    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    if (!dir.exists()) dir.mkdirs()
    val outFile = uniqueDownloadFile(dir, safeName)
    temp.inputStream().use { input -> outFile.outputStream().use { output -> input.copyTo(output, 65536) } }
    temp.delete()
    MediaScannerConnection.scanFile(this, arrayOf(outFile.absolutePath), null, null)
    return Pair(outFile.name, null)
  }

  private fun notifyFileSaved(name: String, contentUri: Uri?) {
    val channelId = "dsh_downloads"
    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    nm.createNotificationChannel(
        NotificationChannel(channelId, "文件下载", NotificationManager.IMPORTANCE_DEFAULT))
    val builder =
        NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(name)
            .setContentText("已保存到下载目录，点击查看")
            .setAutoCancel(true)
    if (contentUri != null && contentUri.scheme == "content") {
      val view =
          Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, guessMimeForName(name))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
          }
      val pi =
          PendingIntent.getActivity(
              this,
              System.currentTimeMillis().toInt(),
              view,
              PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
      builder.setContentIntent(pi)
    }
    try {
      NotificationManagerCompat.from(this).notify(System.currentTimeMillis().toInt(), builder.build())
    } catch (e: Exception) {
      Log.w(TAG, "notify failed", e)
    }
  }

  private fun uniqueDownloadFile(dir: File, name: String): File {
    var candidate = File(dir, name)
    if (!candidate.exists()) return candidate
    val dot = name.lastIndexOf('.')
    val stem = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    for (i in 1..999) {
      candidate = File(dir, "$stem ($i)$ext")
      if (!candidate.exists()) return candidate
    }
    return File(dir, "${stem}_${System.currentTimeMillis()}$ext")
  }

  private fun ensureExtension(name: String, mimeType: String?): String {
    if (name.contains('.') && !name.endsWith('.')) return name
    val m = mimeType?.split(';')?.firstOrNull()?.trim()?.lowercase()
    if (m.isNullOrBlank() || m == "application/octet-stream") return name
    val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(m) ?: return name
    return "$name.$ext"
  }

  private fun extractDownloadFileName(
      contentDisposition: String?,
      url: String,
      mimeType: String?,
      suggestedName: String? = null,
  ): String {
    fun fromDisposition(): String? {
      val cd = contentDisposition?.takeIf { it.isNotBlank() } ?: return null
      return try {
        val star = Regex("""filename\*\s*=\s*UTF-8''([^;]+)""", RegexOption.IGNORE_CASE).find(cd)
        if (star != null) {
          URLDecoder.decode(star.groupValues[1].trim().trim('"'), StandardCharsets.UTF_8.name())
        } else {
          val quoted = Regex("""filename\s*=\s*"([^"]+)"""").find(cd)
          val unquoted = Regex("""filename\s*=\s*([^;]+)""").find(cd)
          val candidate = quoted?.groupValues?.get(1) ?: unquoted?.groupValues?.get(1)
          candidate?.trim()?.replace("\\\"", "\"")?.ifBlank { null }
        }
      } catch (_: Exception) {
        null
      }
    }

    fun fromSuggested(): String? {
      val raw = suggestedName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
      return try {
        URLDecoder.decode(raw, StandardCharsets.UTF_8.name())
      } catch (_: Exception) {
        raw
      }
    }

    fun fromUrlPath(): String? {
      return try {
        val path = Uri.parse(url).path.orEmpty()
        val seg = path.substringAfterLast('/', "")
        if (seg.isBlank() || seg.equals("download", ignoreCase = true)) null
        else URLDecoder.decode(seg, StandardCharsets.UTF_8.name())
      } catch (_: Exception) {
        null
      }
    }

    val raw = fromDisposition() ?: fromSuggested() ?: fromUrlPath() ?: "download"
    val safe = sanitizeFileName(raw)
    if ((safe == "download" || safe == "download.bin") && !suggestedName.isNullOrBlank()) {
      val sug = sanitizeFileName(suggestedName)
      return ensureExtension(sug, mimeType)
    }
    return ensureExtension(safe, mimeType)
  }

  private fun enterWeb(loginUrl: String?, forceReload: Boolean = false) {
    val base = serverBase()
    if (base.isBlank()) {
      if (state != STATE_NATIVE) showNativePage()
      toast("请先设置代理域名")
      return
    }
    probeGen++
    splashRunnable?.let { handler.removeCallbacks(it) }
    vpnRunnable?.let { handler.removeCallbacks(it) }
    state = STATE_WEB
    plantAuthCookies(base)

    root.removeAllViews()
    root.addView(
        webView,
        FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

    val target: String? =
        when {
          !loginUrl.isNullOrBlank() -> loginUrl
          forceReload -> "$base/"
          webViewSafeUrl() == null || !isCurrentProxyOrigin(webViewSafeUrl()) -> "$base/"
          else -> null
        }
    if (target != null) loadProxyUrl(target)
  }

  // ---------------- Cookie 跨域名平移与到期追踪 ----------------

  private fun startCookieWatcher() {
    cookieRunnable?.let { handler.removeCallbacks(it) }
    val cr =
        object : Runnable {
          override fun run() {
            checkCookieState()
            handler.postDelayed(this, 5000)
          }
        }
    cookieRunnable = cr
    handler.postDelayed(cr, 5000)
  }

  private fun maybeRequestNotificationPermissionOnce() {
    if (Build.VERSION.SDK_INT < 33) return
    val granted =
        checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    val asked = prefs.getBoolean("notif_permission_asked", false)
    if (!granted && !asked) {
      prefs.edit().putBoolean("notif_permission_asked", true).apply()
      ActivityCompat.requestPermissions(
          this, arrayOf("android.permission.POST_NOTIFICATIONS"), REQ_NOTIFY)
    }
  }

  private fun readSavedAuthCookies(): MutableMap<String, String> {
    val out = mutableMapOf<String, String>()
    try {
      val raw = prefs.getString(KEY_AUTH_COOKIES, null) ?: return out
      val obj = JSONObject(raw)
      val keys = obj.keys()
      while (keys.hasNext()) {
        val k = keys.next()
        val v = obj.optString(k, "")
        if (k.startsWith("dsh-auth-") && v.isNotBlank()) {
          out[k] = v.substringBefore(';').trim()
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "readSavedAuthCookies failed", e)
    }
    return out
  }

  private fun persistAuthCookies(baseUrl: String) {
    try {
      val uri = Uri.parse(baseUrl)
      if (!"https".equals(uri.scheme, true) || uri.host == null) return
      if (!uri.host.equals(currentProxyHost(), ignoreCase = true)) return
      val raw = CookieManager.getInstance().getCookie("https://${uri.host}/") ?: return
      val map = readSavedAuthCookies()
      var changed = false
      for (part in raw.split(';')) {
        val p = part.trim()
        val eq = p.indexOf('=')
        if (eq > 0) {
          val name = p.substring(0, eq).trim()
          val value = p.substring(eq + 1).trim().substringBefore(';').trim()
          if (name.startsWith("dsh-auth-") && value.isNotEmpty() && map[name] != value) {
            map[name] = value
            changed = true
          }
        }
      }
      if (changed) {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k, v)
        prefs.edit().putString(KEY_AUTH_COOKIES, obj.toString()).apply()
      }
    } catch (e: Exception) {
      Log.w(TAG, "persistAuthCookies failed", e)
    }
  }

  private fun plantAuthCookies(baseUrl: String) {
    try {
      val host = Uri.parse(baseUrl).host ?: return
      if (!host.equals(currentProxyHost(), ignoreCase = true)) return
      val cm = CookieManager.getInstance()
      val exactOrigin = "https://$host"
      for ((name, value) in readSavedAuthCookies()) {
        val cleanValue = value.substringBefore(';').trim()
        if (name.startsWith("dsh-auth-") && cleanValue.isNotEmpty()) {
          // Exact host only: no Domain=, no parent .trycloudflare.com cookie, no stale attributes.
          cm.setCookie(exactOrigin, "$name=$cleanValue; Path=/; Secure")
        }
      }
      cm.flush()
    } catch (e: Exception) {
      Log.w(TAG, "plantAuthCookies failed", e)
    }
  }

  private fun hasValidCookie(): Boolean {
    try {
      val base = serverBase()
      if (base.isBlank()) return false
      plantAuthCookies(base)
      val raw = CookieManager.getInstance().getCookie("$base/") ?: return false
      if (!raw.split(';').any { it.trim().substringBefore('=').startsWith("dsh-auth-") }) return false
      val issued = prefs.getLong(KEY_COOKIE_ISSUED_AT, 0L)
      if (issued <= 0L) return true
      return System.currentTimeMillis() - issued < 29L * 24 * 60 * 60 * 1000L
    } catch (_: Exception) {
      return false
    }
  }

  private fun checkCookieState() {
    try {
      val base = serverBase()
      if (base.isBlank()) return
      persistAuthCookies(base)
      val raw = CookieManager.getInstance().getCookie("$base/") ?: return
      if (!raw.contains("dsh-auth-")) return
      val hash = sha256(raw)
      val oldHash = prefs.getString(KEY_COOKIE_HASH, "")
      if (hash != oldHash) {
        val now = System.currentTimeMillis()
        prefs.edit()
            .putString(KEY_COOKIE_HASH, hash)
            .putLong(KEY_COOKIE_ISSUED_AT, now)
            .apply()
        DshReminderReceiver.scheduleAll(this, now)
      } else {
        val issued = prefs.getLong(KEY_COOKIE_ISSUED_AT, 0L)
        if (issued > 0L) DshReminderReceiver.scheduleAll(this, issued)
      }
    } catch (e: Exception) {
      Log.w(TAG, "checkCookieState failed", e)
    }
  }

  private fun sha256(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
  }

  // ---------------- UI helpers ----------------

  private fun swapContent(view: View) {
    root.removeAllViews()
    root.addView(
        view,
        FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
  }

  private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

  private fun makeButton(text: String, bgHex: String, onClick: () -> Unit): Button {
    val b = Button(this)
    b.text = text
    b.textSize = 15f
    b.setTextColor(Color.WHITE)
    val bg = GradientDrawable()
    bg.cornerRadius = dp(10).toFloat()
    bg.setColor(Color.parseColor(bgHex))
    b.background = bg
    val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(50))
    lp.setMargins(0, dp(6), 0, dp(6))
    b.layoutParams = lp
    b.setPadding(dp(12), dp(8), dp(12), dp(8))
    b.setOnClickListener { onClick() }
    return b
  }

  private fun makeEditText(hintText: String): EditText {
    val e = EditText(this)
    e.hint = hintText
    e.setTextColor(Color.WHITE)
    e.setHintTextColor(Color.parseColor("#64748B"))
    e.textSize = 14f
    e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
    e.setSingleLine(true)
    val bg = GradientDrawable()
    bg.cornerRadius = dp(8).toFloat()
    bg.setColor(Color.parseColor("#1E293B"))
    bg.setStroke(dp(1), Color.parseColor("#334155"))
    e.background = bg
    e.setPadding(dp(12), dp(10), dp(12), dp(10))
    val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(50))
    lp.setMargins(0, dp(4), 0, dp(6))
    e.layoutParams = lp
    return e
  }

  private fun toast(msg: String) {
    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
  }
}
