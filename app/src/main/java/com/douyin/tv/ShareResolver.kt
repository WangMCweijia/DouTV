package com.douyin.tv

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.douyin.tv.pump.FeedItem
import com.douyin.tv.pump.FeedParser
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 把手机投递的分享链接解析成可播放的 [FeedItem]。
 *
 * 两条路并行：
 *  1. **快路径**：调用方注入的 [fastDetail]（NativePump 里带签名的详情接口），
 *     不启 WebView，电视上通常 1 秒内返回。
 *  2. **兜底**：详情接口失败才起 1px 的隐藏 WebView 打开视频页，截获它自己发出的
 *     `/aweme/v1/web/aweme/detail/` 响应。以前一上来就走这条路，WebView 要先把
 *     桌面 SPA 下载并启动完才会发详情请求，电视上动辄十几秒。
 */
class ShareResolver(
    private val activity: Activity,
    private val onDone: (FeedItem?) -> Unit,
    private val fastDetail: ((String, (FeedItem?) -> Unit) -> Unit)? = null,
    /** 详情响应里带的合集信息（mix_id, mix_name），合集/短剧连播用。 */
    private val onMix: ((String, String) -> Unit)? = null
) {

    companion object {
        private const val TAG = "ShareResolver"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val TIMEOUT_MS = 25_000L
        /** 快路径迟迟不返回时，提前把 WebView 拉起来和它赛跑。 */
        private const val FAST_GRACE_MS = 1_500L

        /** 登录卡片用不到的下载，低配电视上纯属拖慢详情请求。 */
        private val BLOCKED_HOSTS = listOf(
            "mon.zijieapi.com", "log.snssdk.com", "apm.zijieapi.com",
            "mcs.zijieapi.com", "mon.snssdk.com", "vcs.zijieapi.com"
        )
        private val BLOCKED_SUFFIX = listOf(
            ".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg", ".ico",
            ".woff", ".woff2", ".ttf", ".otf",
            ".mp4", ".m3u8", ".webm", ".mp3", ".m4a", ".aac"
        )

        private fun heavy(url: String): Boolean {
            val lower = url.lowercase()
            for (host in BLOCKED_HOSTS) if (lower.contains(host)) return true
            val path = lower.substringBefore('?')
            for (suffix in BLOCKED_SUFFIX) if (path.endsWith(suffix)) return true
            return false
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    @Volatile
    private var finished = false
    @Volatile
    private var cancelled = false

    fun resolve(awemeId: String) {
        // 快路径：签名详情接口。失败/超时才把 WebView 拉起来。
        fastDetail?.invoke(awemeId) { item ->
            if (item != null) finish(item) else main.post { startWeb(awemeId) }
        }
        main.postDelayed({ startWeb(awemeId) }, FAST_GRACE_MS)
        main.postDelayed({ finish(null) }, TIMEOUT_MS)
    }

    fun cancel() {
        cancelled = true
        finish(null)
    }

    private fun startWeb(awemeId: String) {
        if (finished || web != null) return
        Log.d(TAG, "web fallback $awemeId")
        val wv = WebView(activity)
        web = wv
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.settings.userAgentString = UA
        // 与预热页面共用同一套缓存/Cookie 键：UA 必须一致，否则缓存不命中。
        wv.settings.cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
        wv.settings.mediaPlaybackRequiresUserGesture = true
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        CookieManager.getInstance().setAcceptCookie(true)
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                val url = request.url.toString()
                if (!url.contains("/aweme/v1/web/")) {
                    // 图片/字体/视频/埋点都挡掉：页面越早启动，详情请求越早发出。
                    if (heavy(url)) {
                        return WebResourceResponse(
                            "text/plain", "utf-8", ByteArrayInputStream(ByteArray(0))
                        )
                    }
                    return null
                }
                // 只截详情，别的接口照常放行；每个都拦下来重抓会拖慢整页。
                if (!url.contains("aweme/detail")) return null
                Log.d(TAG, "hit ${url.take(150)}")
                val bytes = fetch(url, request)
                if (bytes == null) {
                    Log.d(TAG, "fetch-null")
                    return null
                }
                val text = String(bytes, Charsets.UTF_8)
                Log.d(TAG, "body=${bytes.size} head=${text.take(90)}")
                val item = itemFrom(text)
                Log.d(TAG, "item=${item?.id ?: "-"} uri=${item?.uri?.take(20) ?: "-"}")
                if (item != null) {
                    notifyMix(text)
                    finish(item)
                }
                return WebResourceResponse(
                    "application/json", "utf-8", ByteArrayInputStream(bytes)
                )
            }

            override fun onPageFinished(view: WebView, url: String) {
                Log.d(TAG, "page-done ${url.take(120)}")
                // 有些页面把详情放在 SSR 数据里，直接问页面要一份。
                view.evaluateJavascript(
                    "(function(){try{" +
                        "if(window._ROUTER_DATA)return JSON.stringify(window._ROUTER_DATA);" +
                        "var e=document.getElementById('RENDER_DATA');" +
                        "if(e)return decodeURIComponent(e.textContent||'');" +
                        "}catch(x){}return '';})()"
                ) { raw ->
                    if (finished || raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
                    val unescaped = runCatching {
                        org.json.JSONTokener(raw).nextValue() as? String
                    }.getOrNull().orEmpty()
                    if (unescaped.length < 200) return@evaluateJavascript
                    Log.d(TAG, "ssr len=${unescaped.length}")
                    val ssrItem = itemFrom(unescaped)
                    Log.d(TAG, "ssr item=${ssrItem?.id ?: "-"} head=${unescaped.take(120)}")
                    ssrItem?.let { finish(it) }
                }
            }
        }
        runCatching {
            activity.addContentView(wv, ViewGroup.LayoutParams(1, 1))
        }
        wv.loadUrl("https://www.douyin.com/video/$awemeId")
    }

    /** 详情 JSON 里的合集信息；没有就保持单集播放。 */
    private fun notifyMix(text: String) {
        runCatching {
            val root = org.json.JSONObject(text)
            val d = root.optJSONObject("aweme_detail") ?: root
            val mix = d.optJSONObject("mix_info") ?: return
            val id = mix.optString("mix_id")
            val name = mix.optString("mix_name")
            if (id.isNotBlank()) {
                Log.d(TAG, "mix id=$id name=$name")
                onMix?.invoke(id, name)
            }
        }
    }

    /** Parser first; then a direct-CDN fallback for videos whose play_addr has no uri. */
    private fun itemFrom(text: String): FeedItem? {
        FeedParser.parseLoose(text).items.firstOrNull()?.let { return it }
        return runCatching {
            val root = JSONObject(text)
            val detail = root.optJSONObject("aweme_detail")
                ?: root.optJSONObject("aweme_info")
                ?: return@runCatching null
            val video = detail.optJSONObject("video") ?: return@runCatching null
            val play = video.optJSONObject("play_addr") ?: return@runCatching null
            val direct = play.optJSONArray("url_list")?.optString(0).orEmpty()
            if (direct.isEmpty()) return@runCatching null
            val author = detail.optJSONObject("author")
            FeedItem(
                id = detail.optString("aweme_id"),
                desc = detail.optString("desc"),
                author = author?.optString("nickname").orEmpty(),
                url = direct,
                width = video.optInt("width"),
                height = video.optInt("height"),
                durationMs = video.optLong("duration"),
                cover = video.optJSONObject("cover")
                    ?.optJSONArray("url_list")?.optString(0).orEmpty(),
                secUid = author?.optString("sec_uid").orEmpty(),
                createTime = detail.optLong("create_time")
            )
        }.getOrNull()
    }

    private fun fetch(url: String, request: WebResourceRequest): ByteArray? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("User-Agent", request.requestHeaders["User-Agent"] ?: UA)
            request.requestHeaders.forEach { (key, value) ->
                if (!key.equals("Accept-Encoding", true) &&
                    !key.equals("Cookie", true) &&
                    !key.equals("Host", true)
                ) {
                    setRequestProperty(key, value)
                }
            }
            setRequestProperty("Accept-Encoding", "identity")
            CookieManager.getInstance().getCookie(url)?.let {
                setRequestProperty("Cookie", it)
            }
        }
        conn.inputStream.use { it.readBytes() }
    }.getOrNull()

    private fun finish(item: FeedItem?) {
        synchronized(this) {
            if (finished) return
            finished = true
        }
        main.post {
            runCatching {
                (web?.parent as? ViewGroup)?.removeView(web)
                web?.destroy()
            }
            web = null
            // cancel() 是换一条新链接时的静默清理，不该弹「解析失败」。
            if (item != null || !cancelled) onDone(item)
        }
    }
}
