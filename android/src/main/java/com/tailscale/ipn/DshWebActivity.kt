package com.tailscale.ipn

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.app.ActivityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.net.NetworkInterface
import java.security.MessageDigest

class DshWebActivity : ComponentActivity() {
  companion object {
    const val PREFS = "dsh_hub_state"
    const val KEY_SERVER_BASE = "server_base"
    const val KEY_COOKIE_HASH = "cookie_hash"
    const val KEY_COOKIE_ISSUED_AT = "cookie_issued_at"
    const val DEFAULT_SERVER_BASE = "http://100.127.125.123:3081"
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
    super.onDestroy()
    splashRunnable?.let { handler.removeCallbacks(it) }
    cookieRunnable?.let { handler.removeCallbacks(it) }
    vpnRunnable?.let { handler.removeCallbacks(it) }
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
      val prepareIntent = VpnService.prepare(this)
      if (app.isAbleToStartVPN() && prepareIntent == null) {
        app.startVPN()
        if (manualToast) toast("已发送内置 VPN 启动指令")
      } else if (prepareIntent != null) {
        if (manualToast) toast("请先授予一次 VPN 权限（点击下方 Tailscale 设置）")
      } else {
        if (manualToast) toast("尚未登录 Tailscale，请先进入 Tailscale 设置登录")
      }
    } catch (e: Exception) {
      Log.w("DshWebActivity", "ensureVpnRunning failed", e)
      if (manualToast) toast("VPN 启动异常：" + (e.message ?: e.javaClass.simpleName))
    }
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

    val status = TextView(this)
    status.text = "正在准备本地隧道与连接…"
    status.textSize = 16f
    status.setTextColor(Color.parseColor("#94A3B8"))
    status.gravity = Gravity.CENTER
    status.setPadding(0, dp(18), 0, dp(28))

    val hint = TextView(this)
    hint.text = "已登录时 1 秒后自动进入 · 未登录或点击此处进入管理 / 扫码登录"
    hint.textSize = 13f
    hint.setTextColor(Color.parseColor("#64748B"))
    hint.gravity = Gravity.CENTER

    container.addView(title)
    container.addView(status)
    container.addView(hint)

    container.setOnClickListener { if (state == STATE_SPLASH) showNativePage() }

    val r = Runnable {
      if (state == STATE_SPLASH) {
        if (hasValidCookie()) enterWeb(null) else showNativePage()
      }
    }
    splashRunnable = r
    handler.postDelayed(r, 1000)

    swapContent(container)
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

    rootLayout.addView(
        makeButton("扫码登录（扫电脑插件页二维码）", "#2563EB") { startQrScan() })

    rootLayout.addView(
        makeButton("立即启动 / 重连内置 VPN", "#0D9488") { ensureVpnRunning(true) })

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

    serverInput = makeEditText("http://100.127.125.123:3081")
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
  }

  private fun enterWeb(loginUrl: String?) {
    splashRunnable?.let { handler.removeCallbacks(it) }
    vpnRunnable?.let { handler.removeCallbacks(it) }
    state = STATE_WEB

    root.removeAllViews()
    root.addView(
        webView,
        FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

    when {
      !loginUrl.isNullOrBlank() -> webView.loadUrl(loginUrl)
      webView.url == null -> webView.loadUrl(serverBase() + "/")
      else -> { /* 已有页面直接保留原状态 */ }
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
