package com.tailscale.ipn

import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaScannerConnection
import android.net.Uri
import android.net.VpnService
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
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import org.json.JSONObject

class DshWebActivity : ComponentActivity() {
  companion object {
    const val PREFS = "dsh_hub_state"
    const val KEY_SERVER_BASE = "server_base"
    const val KEY_COOKIE_HASH = "cookie_hash"
    const val KEY_COOKIE_ISSUED_AT = "cookie_issued_at"
    val DEFAULT_SERVER_BASE: String get() = BuildConfig.DEFAULT_DSH_SERVER
    private const val STATE_SPLASH = 0
    private const val STATE_NATIVE = 1
    private const val STATE_WEB = 2
    private const val REQ_NOTIFY = 1001
  }

  private val handler = Handler(Looper.getMainLooper())
  private lateinit var root: FrameLayout
  private lateinit var webView: WebView
  private lateinit var prefs: android.content.SharedPreferences
  private lateinit var vpnStatusText: TextView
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
                  Log.w("DshWebActivity", "parseResult failed", e)
                  null
                }
            cb.onReceiveValue(uris)
          } else {
            cb.onReceiveValue(null)
          }
        }
      }

  private val scanLauncher =
      registerForActivityResult(ScanContract()) { result ->
        val text = result?.contents
        if (text.isNullOrBlank()) {
          toast("未识别到二维码")
        } else {
          handleScannedUrl(text)
        }
      }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    window.statusBarColor = Color.parseColor("#0B1220")
    window.navigationBarColor = Color.parseColor("#0B1220")
    window.decorView.systemUiVisibility = 0
    prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    root = FrameLayout(this)
    root.setBackgroundColor(Color.parseColor("#0B1220"))
    setContentView(root)

    // targetSdk 35+ 默认强制 edge-to-edge：给根布局留出系统状态栏与底部导航栏区域，
    // 防止 WebView 内容画到顶部时间/状态图标下面。
    ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
      val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
      view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
      insets
    }
    ViewCompat.requestApplyInsets(root)

    setupWebView()
    onBackPressedDispatcher.addCallback(
        this,
        object : OnBackPressedCallback(true) {
          override fun handleOnBackPressed() {
            when (state) {
              STATE_WEB -> {
                if (webView.canGoBack()) webView.goBack() else finish()
              }
              STATE_NATIVE -> showSplash()
              else -> finish()
            }
          }
        })

    // 点击通知进入 App 时直接打开原生管理页
    if (intent?.getBooleanExtra("openNative", false) == true) {
      showNativePage()
    } else {
      showSplash()
    }
    startCookieWatcher()
  }

  override fun onResume() {
    super.onResume()
    ensureVpnRunning(false)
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

  private fun serverBase(): String =
      prefs.getString(KEY_SERVER_BASE, DEFAULT_SERVER_BASE) ?: DEFAULT_SERVER_BASE

  private fun ensureVpnRunning(manualToast: Boolean) {
    try {
      val app = App.get()
      app.startVPN()
      val port = UserspaceProxy.ensureProxy(app)
      if (manualToast) {
        if (app.isAbleToStartVPN()) {
          toast("已启动用户态 Tailscale 直连（不占系统 VPN）")
        } else if (port > 0) {
          toast("代理已就绪，尚未登录 Tailscale 时请进入设置登录")
        } else {
          toast("用户态代理启动失败，请重试")
        }
      }
    } catch (e: Exception) {
      Log.w("DshWebActivity", "ensureUserspaceRunning failed", e)
      if (manualToast) toast("启动异常：" + (e.message ?: e.javaClass.simpleName))
    }
  }

  private fun openHttpConnection(url: String): HttpURLConnection {
    val proxy = UserspaceProxy.javaProxy()
    val conn = if (proxy != null) URL(url).openConnection(proxy) else URL(url).openConnection()
    return conn as HttpURLConnection
  }

  // ---------------- Splash ----------------

  private fun showSplash() {
    splashRunnable?.let { handler.removeCallbacks(it) }
    state = STATE_SPLASH
    ensureVpnRunning(false)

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
    status.text = "阶段 1/3 · 正在检查用户态 Tailscale 直连…"
    status.textSize = 14f
    status.setTextColor(Color.parseColor("#94A3B8"))
    status.gravity = Gravity.CENTER
    status.setPadding(dp(8), dp(8), dp(8), dp(14))
    splashProgress = bar
    splashStatusText = status

    val hint = TextView(this)
    hint.text = "已登录且服务可达时自动进入 · 点击此页随时进入管理 / 扫码登录"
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

  // ---------------- Staged link probe (VPN -> TCP -> DSH HTTP) ----------------

  private fun startProbe() {
    val gen = ++probeGen
    Thread { runProbeLoop(gen) }.start()
  }

  private fun isTunActive(): Boolean {
    return try {
      val ifs = NetworkInterface.getNetworkInterfaces() ?: return false
      for (ni in ifs.toList()) {
        if ((ni.name.startsWith("tun") || ni.name.startsWith("tailscale")) && ni.isUp) return true
      }
      false
    } catch (_: Exception) {
      false
    }
  }

  private fun vpnShortText(): String {
    return try {
      val app = App.get()
      val able = app.isAbleToStartVPN()
      when {
        UserspaceProxy.port > 0 && able -> "用户态直连中（免 VPN 槽位）"
        UserspaceProxy.port > 0 -> "代理已就绪，等待登录 Tailscale"
        else -> "用户态代理未启动"
      }
    } catch (_: Exception) {
      "检查中"
    }
  }

  private fun runProbeLoop(gen: Int) {
    val start = System.currentTimeMillis()
    val deadline = start + 15000L
    var attempt = 0
    while (gen == probeGen && System.currentTimeMillis() < deadline) {
      attempt++
      val vpn = vpnShortText()
      val uri = try { Uri.parse(serverBase()) } catch (_: Exception) { null }
      val host = uri?.host
      val port = if (uri != null && uri.port > 0) uri.port else 80
      if (host.isNullOrBlank()) {
        runOnUiThread { onProbeProgress(gen, vpn, 0, -1L, false, 0L, "服务器地址无效") }
        break
      }

      var tcpOk = false
      var tcpMs = -1L
      var tcpErr = ""
      val t0 = System.nanoTime()
      try {
        val px = UserspaceProxy.javaProxy()
        val sock = if (px != null) Socket(px) else Socket()
        sock.use { s ->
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
          conn = openHttpConnection(serverBase() + "/")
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
        if (httpCode in 100..599) {
          runOnUiThread { onProbeReady(gen, vpn, tcpMs, httpCode, httpMs) }
          return
        }
        runOnUiThread { onProbeProgress(gen, vpn, attempt, tcpMs, tcpOk, -1L, "TCP 已通，等待 DSH HTTP 响应超时") }
      } else {
        val elapsedSec = (System.currentTimeMillis() - start) / 1000L
        runOnUiThread { onProbeProgress(gen, vpn, attempt, tcpMs, tcpOk, 0L, "端口未连通（已等 ${elapsedSec}s，${tcpErr}）") }
      }

      try { Thread.sleep(1200) } catch (_: InterruptedException) { return }
    }
    if (gen == probeGen) {
      runOnUiThread { onProbeTimeout(gen) }
    }
  }

  private fun onProbeProgress(
      gen: Int,
      vpn: String,
      attempt: Int,
      tcpMs: Long,
      tcpOk: Boolean,
      httpMs: Long,
      detail: String
  ) {
    if (gen != probeGen) return
    if (state == STATE_SPLASH) {
      splashProgress?.progress = 25 + (attempt % 4) * 5
      splashStatusText?.text =
          "1/3 内置 Tailscale：$vpn\n2/3 到电脑的隧道/端口连接：${if (tcpOk) "已连通 (${tcpMs}ms)" else "尚未打通"}\n   $detail"
      splashStatusText?.setTextColor(Color.parseColor("#CBD5E1"))
    } else if (state == STATE_NATIVE) {
      nativeProgress?.progress = 35
      netProbeText?.text = "链路检测：$detail\n（经本地用户态代理端口连通即说明链路已通到电脑）"
    }
  }

  private fun onProbeReady(gen: Int, vpn: String, tcpMs: Long, httpCode: Int, httpMs: Long) {
    if (gen != probeGen) return
    val hasCookie = hasValidCookie()
    if (state == STATE_SPLASH) {
      splashProgress?.progress = 100
      splashStatusText?.setTextColor(Color.parseColor("#4ADE80"))
      splashStatusText?.text =
          "1/3 内置 Tailscale：$vpn\n2/3 隧道与端口已连通（${tcpMs}ms）\n3/3 DSH 本体已响应 HTTP $httpCode（${httpMs}ms）\n\n" +
              (if (hasCookie) "登录有效，正在进入界面…" else "未登录或登录临期，进入扫码管理页…")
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
      netProbeText?.text = "链路正常：隧道已连通 (${tcpMs}ms) → DSH 响应 HTTP $httpCode (${httpMs}ms)"
    }
  }

  private fun onProbeTimeout(gen: Int) {
    if (gen != probeGen) return
    if (state == STATE_SPLASH) {
      splashProgress?.progress = 25
      splashStatusText?.setTextColor(Color.parseColor("#FCA5A5"))
      splashStatusText?.text =
          "连接超时（15 秒未连通）\n卡在 Tailscale 隧道建立或目标端口不可达阶段\n\n点击屏幕任意处进入管理页查看详情"
    } else if (state == STATE_NATIVE) {
      nativeProgress?.progress = 20
      netProbeText?.setTextColor(Color.parseColor("#FCA5A5"))
      netProbeText?.text = "链路检测超时：未连上目标端口。请确认内置 Tailscale 已登录且隧道活跃、服务地址与端口正确。"
    }
  }

  // ---------------- Native page ----------------

  private fun showNativePage() {
    splashRunnable?.let { handler.removeCallbacks(it) }
    state = STATE_NATIVE

    val rootLayout = LinearLayout(this)
    rootLayout.orientation = LinearLayout.VERTICAL
    rootLayout.setPadding(dp(20), dp(24), dp(20), dp(24))
    rootLayout.setBackgroundColor(Color.parseColor("#0F172A"))

    val title = TextView(this)
    title.text = "DSH 本地控制台"
    title.textSize = 24f
    title.setTextColor(Color.WHITE)
    rootLayout.addView(title)

    vpnStatusText = TextView(this)
    vpnStatusText.textSize = 14f
    vpnStatusText.setTextColor(Color.parseColor("#A5B4FC"))
    vpnStatusText.setPadding(0, dp(8), 0, dp(12))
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
    netProbeText!!.textSize = 12f
    netProbeText!!.setTextColor(Color.parseColor("#CBD5E1"))
    netProbeText!!.setPadding(0, 0, 0, dp(8))
    rootLayout.addView(netProbeText)

    rootLayout.addView(
        makeButton("扫码登录（扫电脑插件页二维码）", "#2563EB") { startQrScan() })

    rootLayout.addView(
        makeButton("启动 / 重连用户态 Tailscale（免 VPN）", "#0D9488") {
          ensureVpnRunning(true)
          startProbe()
        })

    rootLayout.addView(
        makeButton("打开内置 Tailscale 登录 / 设置", "#334155") {
          try {
            startActivity(Intent(this, MainActivity::class.java))
          } catch (e: Exception) {
            toast("打开失败：" + e.message)
          }
        })

    val serverLabel = TextView(this)
    serverLabel.text = "DSH 服务地址（一般无需修改）"
    serverLabel.textSize = 13f
    serverLabel.setTextColor(Color.parseColor("#CBD5E1"))
    serverLabel.setPadding(0, dp(20), 0, dp(4))
    rootLayout.addView(serverLabel)

    serverInput = makeEditText(DEFAULT_SERVER_BASE)
    serverInput.setText(serverBase())
    rootLayout.addView(serverInput)

    rootLayout.addView(
        makeButton("保存地址并直接进入 DSH", "#2563EB") {
          val base = normalizeBase(serverInput.text.toString())
          if (base == null) {
            toast("地址格式不正确，应形如 http://100.x.x.x:3081")
          } else {
            prefs.edit().putString(KEY_SERVER_BASE, base).apply()
            enterWeb(null)
          }
        })

    val altLabel = TextView(this)
    altLabel.text = "备用：粘贴带 ?token= 的完整链接登录（平时用扫码即可）"
    altLabel.textSize = 12f
    altLabel.setTextColor(Color.parseColor("#94A3B8"))
    altLabel.setPadding(0, dp(20), 0, dp(4))
    rootLayout.addView(altLabel)

    tokenInput = makeEditText("粘贴完整 token 链接…")
    rootLayout.addView(tokenInput)

    rootLayout.addView(
        makeButton("使用此链接登录并进入", "#475569") {
          val raw = tokenInput.text.toString().trim()
          val url = normalizeLoginUrl(raw)
          if (url == null) {
            toast("链接无效，请确认是以 http:// 或 https:// 开头的完整地址")
          } else {
            originOf(url)?.let { origin ->
              prefs.edit().putString(KEY_SERVER_BASE, origin).apply()
            }
            tokenInput.setText("")
            enterWeb(url)
          }
        })

    updateVpnStatus()
    maybeRequestNotificationPermissionOnce()

    val scroll = ScrollView(this)
    scroll.addView(rootLayout)
    swapContent(scroll)
    startProbe()

    vpnRunnable?.let { handler.removeCallbacks(it) }
    val vr =
        object : Runnable {
          override fun run() {
            if (state == STATE_NATIVE) {
              updateVpnStatus()
              handler.postDelayed(this, 3000)
            }
          }
        }
    vpnRunnable = vr
    handler.postDelayed(vr, 3000)
  }

  private fun updateVpnStatus() {
    if (!::vpnStatusText.isInitialized) return
    try {
      val app = App.get()
      val able = app.isAbleToStartVPN()
      val prepareOk = VpnService.prepare(this) == null
      var tunUp = false
      val ifs = NetworkInterface.getNetworkInterfaces()
      if (ifs != null) {
        val list = ifs.toList()
        for (ni in list) {
          if ((ni.name.startsWith("tun") || ni.name.startsWith("tailscale")) && ni.isUp) {
            tunUp = true
            break
          }
        }
      }
      vpnStatusText.text =
          when {
            tunUp -> "内置 VPN 隧道状态：活跃（后台运行中，可划掉本页）"
            able && prepareOk -> "内置 VPN 隧道状态：已登录已授权，待启动（可点下方按钮）"
            !able -> "内置 VPN 隧道状态：未登录 Tailscale（点下方 Tailscale 设置登录一次）"
            else -> "内置 VPN 隧道状态：等待系统 VPN 授权（点下方按钮或 Tailscale 设置）"
          }
    } catch (e: Exception) {
      vpnStatusText.text = "内置 VPN 状态读取中…"
    }
  }

  private fun startQrScan() {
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

  private fun handleScannedUrl(raw: String) {
    val url = normalizeLoginUrl(raw)
    if (url == null) {
      toast("二维码不是有效的 http(s) 链接，请扫插件页里的登录二维码")
      return
    }
    val origin = originOf(url)
    if (origin != null && origin != serverBase()) {
      prefs.edit().putString(KEY_SERVER_BASE, origin).apply()
    }
    enterWeb(url)
  }

  private fun normalizeLoginUrl(raw: String): String? {
    val t = raw.trim()
    if (!t.startsWith("http://") && !t.startsWith("https://")) return null
    val uri = try { Uri.parse(t) } catch (_: Exception) { null } ?: return null
    val host = uri.host ?: return null
    // 仅允许 Tailscale 100.x 内网地址或当前已配置主机，避免恶意二维码跳转外网钓鱼页
    val allowedHost =
        host.startsWith("100.") || host == Uri.parse(serverBase()).host
    if (!allowedHost) return null
    return t
  }

  private fun normalizeBase(raw: String): String? {
    val u = normalizeLoginUrl(raw.trim().removeSuffix("/"))
    return u?.let { originOf(it) }
  }

  private fun originOf(url: String): String? {
    val uri = try { Uri.parse(url) } catch (_: Exception) { null } ?: return null
    val scheme = uri.scheme ?: return null
    val host = uri.host ?: return null
    val port = if (uri.port >= 0) ":${uri.port}" else ""
    return "$scheme://$host$port"
  }

  // ---------------- WebView (Harness) ----------------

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
              request: WebResourceRequest?
          ): Boolean {
            val u = request?.url?.toString() ?: return false
            if (u.startsWith("blob:") || u.startsWith("data:")) {
              triggerJsBlobSave(u, null)
              return true
            }
            if (u.contains("/api/mobile-qr/download")) {
              val hint =
                  try {
                    Uri.parse(u).getQueryParameter("filename")
                        ?: Uri.parse(u).getQueryParameter("path")?.substringAfterLast('/')
                  } catch (_: Exception) {
                    null
                  }
              handleWebDownload(u, webView.settings.userAgentString, null, null, hint)
              return true
            }
            if (u.startsWith("http://") || u.startsWith("https://")) return false
            return try {
              startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
              true
            } catch (_: Exception) {
              true
            }
          }

          private var retryCount = 0

          override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            retryCount = 0
            checkCookieState()
            installDownloadClickHook()
          }

          override fun onReceivedError(
              view: WebView?,
              errorCode: Int,
              description: String?,
              failingUrl: String?
          ) {
            super.onReceivedError(view, errorCode, description, failingUrl)
            if (state == STATE_WEB && retryCount < 3) {
              retryCount++
              handler.postDelayed(
                  {
                    if (state == STATE_WEB) webView.loadUrl(serverBase() + "/")
                  },
                  4000)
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
                        if (action == Intent.ACTION_GET_CONTENT || action == Intent.ACTION_OPEN_DOCUMENT) {
                          addCategory(Intent.CATEGORY_OPENABLE)
                          if (type.isNullOrBlank()) type = "*/*"
                          putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                      }
              fileChooserLauncher.launch(intent)
              true
            } catch (e: Exception) {
              Log.w("DshWebActivity", "launch file chooser failed", e)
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

  // ---------------- 文件下载（App 进程内 HTTP 下载 + Blob 桥，落盘公共 Download 目录） ----------------

  private val blobLock = Any()
  private val blobStreams = mutableMapOf<String, Pair<File, FileOutputStream>>()

  inner class BlobDownloadBridge {
    @JavascriptInterface
    fun begin(id: String): Boolean {
      return try {
        val temp = File(cacheDir, "blob_${id}.tmp")
        val stream = FileOutputStream(temp)
        synchronized(blobLock) {
          blobStreams.remove(id)?.let { it.second.close(); it.first.delete() }
          blobStreams[id] = Pair(temp, stream)
        }
        true
      } catch (e: Exception) {
        Log.w("DshWebActivity", "blob begin failed", e)
        false
      }
    }

    @JavascriptInterface
    fun append(id: String, base64Chunk: String): Boolean {
      return try {
        val bytes = Base64.decode(base64Chunk, Base64.NO_WRAP)
        synchronized(blobLock) {
          val entry = blobStreams[id] ?: return false
          entry.second.write(bytes)
        }
        true
      } catch (e: Exception) {
        Log.w("DshWebActivity", "blob append failed", e)
        false
      }
    }

    @JavascriptInterface
    fun finish(id: String, name: String, mime: String): Boolean {
      val entry: Pair<File, FileOutputStream>? = synchronized(blobLock) {
        val e = blobStreams.remove(id)
        if (e != null) try { e.second.close() } catch (_: Exception) {}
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
      val entry: Pair<File, FileOutputStream>? = synchronized(blobLock) { blobStreams.remove(id) }
      if (entry != null) {
        try { entry.second.close() } catch (_: Exception) {}
        entry.first.delete()
      }
    }

    @JavascriptInterface
    fun notifyError(message: String?) {
      runOnUiThread { toast("下载失败：${message ?: "未知错误"}") }
    }

    @JavascriptInterface
    fun saveBlob(url: String?, suggestedName: String?): Boolean {
      if (url.isNullOrBlank()) return false
      triggerJsBlobSave(url, suggestedName)
      return true
    }
  }

  inner class DownloadBridge {
    @JavascriptInterface
    fun downloadUrl(url: String?, suggestedName: String?): Boolean {
      val ua = try { webView.settings.userAgentString } catch (_: Exception) { null }
      handleWebDownload(url, ua, null, null, suggestedName)
      return true
    }
  }

  private fun installDownloadClickHook() {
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
            if (/^https?:\/\//i.test(url) && nativeDl()) {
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
    val entries = synchronized(blobLock) {
      val list = blobStreams.values.toList()
      blobStreams.clear()
      list
    }
    for (e in entries) {
      try { e.second.close() } catch (_: Exception) {}
      e.first.delete()
    }
  }

  private fun triggerJsBlobSave(blobUrl: String, suggestedName: String?) {
    val id = "b${System.currentTimeMillis()}_${(1000..9999).random()}"
    val fallback = suggestedName?.takeIf { it.isNotBlank() } ?: ""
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
    if (url.isNullOrBlank() || (!url.startsWith("http://") && !url.startsWith("https://"))) {
      runOnUiThread { toast("暂不支持的链接格式") }
      return
    }
    val hintClean = run {
      val raw = suggestedName?.takeIf { it.isNotBlank() } ?: try {
        Uri.parse(url).getQueryParameter("path")?.substringAfterLast('/')
      } catch (_: Exception) { null }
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
          val c = openHttpConnection(currentUrl)
          c.instanceFollowRedirects = false
          c.connectTimeout = 20000
          c.readTimeout = 60000
          c.setRequestProperty("Connection", "close")
          c.setRequestProperty("Accept-Encoding", "identity")
          val cookie = CookieManager.getInstance().getCookie(currentUrl)
          if (!cookie.isNullOrBlank()) c.setRequestProperty("Cookie", cookie)
          if (!userAgent.isNullOrBlank()) c.setRequestProperty("User-Agent", userAgent)
          c.setRequestProperty("Accept", "*/*")
          try {
            c.connect()
          } catch (ce: java.net.SocketTimeoutException) {
            try { c.disconnect() } catch (_: Exception) {}
            val u = Uri.parse(currentUrl)
            throw Exception("连接超时：${u.host}:${u.port} 20秒内未响应")
          }
          val code = c.responseCode
          if (code in 301..303 || code == 307 || code == 308) {
            val loc = c.getHeaderField("Location")
            c.disconnect()
            if (loc.isNullOrBlank() || hops >= 8) throw Exception("重定向异常 (HTTP $code)")
            currentUrl = try { URL(URL(currentUrl), loc).toString() } catch (_: Exception) { throw Exception("无法解析跳转地址") }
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
        val finalUrl = try { conn.url?.toString() ?: currentUrl } catch (_: Exception) { currentUrl }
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
        Log.w("DshWebActivity", "http download failed", e)
        try { activeConn?.disconnect() } catch (_: Exception) {}
        try { temp?.delete() } catch (_: Exception) {}
        val msg = if (e is java.net.SocketTimeoutException) "读取响应超时：60秒未收到完整数据" else (e.message ?: e.toString())
        runOnUiThread { toast("下载失败：$msg") }
      }
    }.start()
  }

  private fun sanitizeFileName(raw: String): String {
    return raw
        .replace('/', '_')
        .replace('\\', '_')
        .filter { it.code >= 32 }
        .trim()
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
      val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, safeName)
        put(MediaStore.Downloads.MIME_TYPE, mime)
        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
      }
      val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
          ?: throw Exception("无法创建下载文件")
      try {
        val out = resolver.openOutputStream(uri) ?: throw Exception("无法写入下载文件")
        val copied = out.use { output ->
          temp.inputStream().use { input -> input.copyTo(output, 65536) }
        }
        if (copied != temp.length()) {
          try { resolver.delete(uri, null, null) } catch (_: Exception) {}
          throw Exception("写入下载目录时字节数不一致")
        }
        temp.delete()
        return Pair(safeName, uri)
      } catch (e: Exception) {
        try { resolver.delete(uri, null, null) } catch (_: Exception) {}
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
    nm.createNotificationChannel(NotificationChannel(channelId, "文件下载", NotificationManager.IMPORTANCE_DEFAULT))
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
              this, System.currentTimeMillis().toInt(), view,
              PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
      builder.setContentIntent(pi)
    }
    try {
      NotificationManagerCompat.from(this).notify(System.currentTimeMillis().toInt(), builder.build())
    } catch (e: Exception) {
      Log.w("DshWebActivity", "notify failed", e)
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
      return try { URLDecoder.decode(raw, StandardCharsets.UTF_8.name()) } catch (_: Exception) { raw }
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

  private fun enterWeb(loginUrl: String?) {
    probeGen++
    splashRunnable?.let { handler.removeCallbacks(it) }
    vpnRunnable?.let { handler.removeCallbacks(it) }
    state = STATE_WEB

    root.removeAllViews()
    root.addView(
        webView,
        FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

    UserspaceProxy.applyWebViewProxy {
      when {
        !loginUrl.isNullOrBlank() -> webView.loadUrl(loginUrl)
        webView.url == null -> webView.loadUrl(serverBase() + "/")
        else -> { /* 已有页面直接保留原状态 */ }
      }
    }
  }

  // ---------------- Cookie 到期追踪 ----------------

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
            android.content.pm.PackageManager.PERMISSION_GRANTED
    val asked = prefs.getBoolean("notif_permission_asked", false)
    if (!granted && !asked) {
      prefs.edit().putBoolean("notif_permission_asked", true).apply()
      ActivityCompat.requestPermissions(
          this, arrayOf("android.permission.POST_NOTIFICATIONS"), REQ_NOTIFY)
    }
  }

  private fun hasValidCookie(): Boolean {
    try {
      val raw = CookieManager.getInstance().getCookie("${serverBase()}/")
      if (raw.isNullOrBlank()) return false
      val issued = prefs.getLong(KEY_COOKIE_ISSUED_AT, 0L)
      if (issued <= 0L) return false
      // 默认 Cookie 寿命 30 天，预留 1 天安全余量；超过 29 天一律进原生页扫码，绝不硬连
      return System.currentTimeMillis() - issued < 29L * 24 * 60 * 60 * 1000L
    } catch (_: Exception) {
      return false
    }
  }

  private fun checkCookieState() {
    try {
      val base = serverBase()
      val raw = CookieManager.getInstance().getCookie("$base/") ?: return
      if (raw.isBlank()) return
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
      Log.w("DshWebActivity", "checkCookieState failed", e)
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
    val lp =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(50))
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
