package com.douyin.tv

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.douyin.tv.utils.CookieHelper
import java.io.ByteArrayInputStream

/**
 * 预热抖音 Web 页面（只暖页面，不常驻）。
 *
 * 电视上 `www.douyin.com` 的 SPA（分享链接解析）和 `creator.douyin.com`
 * 的登录页都要等十几秒，时间几乎全花在 JS bundle 的下载执行上。这里在首页
 * 首屏之后、用户还没触发这两个功能之前，先用一个 1px 的隐藏 WebView 把页面
 * 启动一遍：JS 落进磁盘缓存、反爬 Cookie（ttwid / s_v_web_id 等）落到
 * CookieManager。之后真正打开时直接复用这些缓存。
 *
 * 按登录态二选一，共用一个实例，所以永远不会同时占两份内存：
 *  - 未登录：暖 `creator.douyin.com`（扫码登录页）；
 *  - 已登录：暖 `www.douyin.com`（分享链接解析用的 SPA）。
 *
 * 另外两条约束：低内存设备不预热；页面 5 秒后主动销毁，不常驻。
 */
object LoginPrewarm {

    private const val TAG = "LoginPrewarm"
    private const val LOGIN_URL = "https://creator.douyin.com/"
    private const val SHARE_URL = "https://www.douyin.com/"

    private val main = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    @Volatile
    private var started = false

    private val BLOCKED_HOSTS = listOf(
        "mon.zijieapi.com", "log.snssdk.com", "apm.zijieapi.com",
        "mcs.zijieapi.com", "mon.snssdk.com", "vcs.zijieapi.com"
    )
    private val BLOCKED_SUFFIX = listOf(
        ".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg", ".ico",
        ".woff", ".woff2", ".ttf", ".otf",
        ".mp4", ".m3u8", ".webm", ".mp3", ".m4a", ".aac"
    )

    private fun blocked(url: String): Boolean {
        val lower = url.lowercase()
        for (host in BLOCKED_HOSTS) if (lower.contains(host)) return true
        // 抖音视频 CDN 多数没有扩展名，靠路径/参数识别，否则预热的首页会偷偷拉流。
        if (lower.contains("/video/tos/") || lower.contains("mime_type=video_mp4")) return true
        val path = lower.substringBefore('?')
        for (suffix in BLOCKED_SUFFIX) if (path.endsWith(suffix)) return true
        return false
    }

    /** 登录态仍然有效（sid_guard/sessionid 未过期）就暖分享页，否则暖登录页。 */
    private fun sessionAlive(): Boolean {
        val cookie = CookieManager.getInstance().getCookie("https://www.douyin.com").orEmpty()
        // 注意：不能只看 uid_tt 之类的匿名 Cookie，未登录时它们也存在。
        // 只有 sid_guard 能证明是真实登录；sessionid 在匿名访客会话里也会下发。
        if (!cookie.contains("sid_guard=")) return false
        val guard = Regex("(?:^|;\\s*)sid_guard=([^;]+)").find(cookie)
            ?.groupValues?.get(1) ?: return true // 没有 sid_guard 时无法判断，按已登录处理
        // sid_guard = uid|签发时间戳|TTL(秒)|...
        val parts = guard.split('|')
        if (parts.size < 3) return true
        val issued = parts[1].toLongOrNull() ?: return true
        val ttl = parts[2].toLongOrNull() ?: return true
        val left = issued + ttl - System.currentTimeMillis() / 1000
        Log.d(TAG, "session left ${left / 86400}d")
        return left > 3600
    }

    fun maybeStart(activity: Activity) {
        if (started) return
        val shareWarm = sessionAlive()
        val am = activity.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (am == null || am.isLowRamDevice || am.memoryClass <= 128) {
            Log.d(TAG, "low ram, skip")
            return
        }
        val root = activity.findViewById<FrameLayout>(android.R.id.content) ?: return
        started = true
        val wv = WebView(activity)
        wv.setBackgroundColor(Color.BLACK)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = LoginActivity.UA
            mediaPlaybackRequiresUserGesture = true
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val u = request?.url?.toString()?.lowercase() ?: return null
                if (blocked(u)) {
                    return WebResourceResponse(
                        "text/plain", "utf-8", ByteArrayInputStream(ByteArray(0))
                    )
                }
                return null
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                Log.d(TAG, "warm done ${url?.take(60)}")
                // 留几秒让 webmssdk 把 Cookie 写完，然后释放。
                main.postDelayed({ stop() }, 5_000)
            }
        }
        root.addView(wv, FrameLayout.LayoutParams(1, 1))
        web = wv
        val url = if (shareWarm) SHARE_URL else LOGIN_URL
        wv.loadUrl(url)
        Log.d(TAG, "warm ${if (shareWarm) "share" else "login"} start")
        // 页面一直不 finish 也不能长期占内存。
        main.postDelayed({ stop() }, 55_000)
    }

    fun stop() {
        val wv = web ?: return
        web = null
        runCatching {
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.destroy()
        }
        Log.d(TAG, "warm stop")
    }
}
