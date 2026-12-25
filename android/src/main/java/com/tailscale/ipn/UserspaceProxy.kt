package com.tailscale.ipn

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.Executor

/**
 * Bridge to libtailscale's userspace SOCKS5 proxy (netstack-backed, no Android VpnService tunnel),
 * and apply it only to this app's WebView traffic so other apps / other VPNs are unaffected.
 */
object UserspaceProxy {
  private const val TAG = "UserspaceProxy"

  @Volatile var port: Int = 0
    private set

  @Volatile private var appliedPort: Int = 0

  @Synchronized
  fun ensureProxy(app: App): Int {
    val cached = port
    if (cached > 0) return cached
    return try {
      val p = app.getLibtailscaleApp().startLocalSocksProxy()
      if (p > 0) port = p
      port
    } catch (e: Exception) {
      Log.w(TAG, "startLocalSocksProxy failed", e)
      0
    }
  }

  fun javaProxy(): Proxy? =
      if (port > 0) Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port)) else null

  fun applyWebViewProxy(onApplied: () -> Unit) {
    val p = port
    if (p <= 0) {
      onApplied()
      return
    }
    try {
      if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
        Log.w(TAG, "WebView PROXY_OVERRIDE not supported on this WebView build")
        onApplied()
        return
      }
      if (appliedPort == p) {
        onApplied()
        return
      }
      val config = ProxyConfig.Builder().addProxyRule("socks5://127.0.0.1:$p").build()
      val mainHandler = Handler(Looper.getMainLooper())
      val executor = Executor { runnable -> mainHandler.post(runnable) }
      ProxyController.getInstance().setProxyOverride(config, executor) {
        appliedPort = p
        Log.i(TAG, "WebView SOCKS5 proxy override applied on 127.0.0.1:$p")
        onApplied()
      }
    } catch (e: Exception) {
      Log.w(TAG, "applyWebViewProxy failed", e)
      onApplied()
    }
  }
}
