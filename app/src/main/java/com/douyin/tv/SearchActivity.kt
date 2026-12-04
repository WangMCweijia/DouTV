package com.douyin.tv

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.douyin.tv.pump.FeedItem
import com.douyin.tv.pump.FeedParser
import java.net.URLEncoder

/**
 * Search that runs entirely on the TV.
 *
 * Loading /search/ as a document is answered with a slider captcha, so this page
 * never navigates there. It opens the regular douyin home page (visible, desktop
 * UA - that is what lets the page's own signer initialise), then asks the page's
 * `byted_acrawler` for an X-Bogus signature and performs the signed search call
 * from inside the page. Responses come back over a JS bridge.
 */
class SearchActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_KEYWORD = "kw"

        /** Captured results; read by the caller after RESULT_OK. */
        @Volatile
        var results: List<FeedItem> = emptyList()

        /** Author hits of the same search, shown as a profile entry. */
        @Volatile
        var authors: MutableList<AuthorHit> = mutableListOf()

        // Repeat searches are answered from memory: douyin starts hanging
        // requests when the same keyword is fetched again too soon.
        private var cachedKeyword = ""
        private var cachedAt = 0L
        private var cachedResults: List<FeedItem> = emptyList()
        private var cachedAuthors: List<AuthorHit> = emptyList()
        private const val CACHE_MS = 10 * 60_000L

        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        // The lightest douyin page that still loads the request signer.
        private const val HOME_URL = "https://www.douyin.com/hot"
        private const val MAX_SIGN_RETRY = 6

        /** Hand the results over once the page stops delivering new ones. */
        private const val AUTO_FINISH_MS = 1_000L
    }

    private val ui = Handler(Looper.getMainLooper())
    private val seen = LinkedHashMap<String, FeedItem>()
    private lateinit var hint: TextView
    private var keyword = ""
    private var encodedKeyword = ""
    private var web: WebView? = null
    private var signRetries = 0
    private var started = false
    private var requestCount = 0
    private var deviceResets = 0
    private var searchFailures = 0
    private var signerPolls = 0
    /** True once the page itself was opened at /search/ as the fallback. */
    private var pageFallback = false
    private lateinit var cover: FrameLayout

    /**
     * Douyin sometimes accepts a throttled request and never answers; the
     * page-side fetch cannot always be aborted, so native times it out here.
     */
    private val watchdog = object : Runnable {        override fun run() {
            if (seen.isNotEmpty() || pageFallback) return
            searchFailures++
            if (deviceResets < 1) {
                deviceResets++
                resetDeviceCookies()
                started = false
                signRetries = 0
                (cover.getChildAt(0) as? TextView)?.text =
                    "正在重试搜索…\n\n首次加载需要几秒"
                web?.loadUrl(HOME_URL)
            } else {
                refreshHint()
            }
        }
    }

    /** Persist a keyword's answer so the next launch opens it instantly. */
    private fun saveDiskCache() {
        if (results.isEmpty()) return
        val o = org.json.JSONObject()
        o.put("t", System.currentTimeMillis())
        o.put("items", org.json.JSONArray(com.douyin.tv.pump.FeedCache.toJson(results)))
        val arr = org.json.JSONArray()
        for (a in authors) {
            arr.put(
                org.json.JSONObject()
                    .put("n", a.nickname)
                    .put("s", a.secUid)
                    .put("f", a.followerCount)
                    .put("g", a.signature)
            )
        }
        o.put("authors", arr)
        getSharedPreferences("search_cache", MODE_PRIVATE)
            .edit().putString("kw_$keyword", o.toString()).apply()
    }

    /** Returns true when a fresh snapshot was found and applied. */
    private fun loadDiskCache(): Boolean {
        val raw = getSharedPreferences("search_cache", MODE_PRIVATE)
            .getString("kw_$keyword", null) ?: return false
        val o = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: return false
        if (System.currentTimeMillis() - o.optLong("t") > 6 * 3600_000L) return false
        val items = com.douyin.tv.pump.FeedCache.fromJson(
            o.optJSONArray("items")?.toString().orEmpty()
        )
        if (items.isEmpty()) return false
        for (item in items) seen[item.id] = item
        val arr = o.optJSONArray("authors") ?: org.json.JSONArray()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            authors.add(
                AuthorHit(
                    a.optString("n"), a.optString("s"),
                    a.optLong("f"), a.optString("g")
                )
            )
        }
        Log.d("SearchActivity", "disk cache ${items.size}")
        return true
    }

    /** Leave the search screen with whatever has arrived so far. */
    private fun finishWithResults() {
        ui.removeCallbacks(autoFinish)
        ui.removeCallbacks(watchdog)
        results = seen.values.toList()
        if (results.isNotEmpty()) {
            cachedKeyword = keyword
            cachedResults = results
            cachedAuthors = authors.toList()
            cachedAt = System.currentTimeMillis()
            saveDiskCache()
        }
        setResult(if (results.isEmpty()) RESULT_CANCELED else RESULT_OK)
        finish()
    }

    private val autoFinish = Runnable {
        if (seen.isNotEmpty()) finishWithResults()
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keyword = intent?.getStringExtra(EXTRA_KEYWORD)?.trim().orEmpty()
        encodedKeyword = runCatching { URLEncoder.encode(keyword, "UTF-8") }.getOrDefault(keyword)
        results = emptyList()
        authors = mutableListOf()

        val wv = WebView(this)
        wv.setBackgroundColor(Color.BLACK)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = UA
            mediaPlaybackRequiresUserGesture = false
        }
        CookieManager.getInstance().setAcceptCookie(true)
        wv.addJavascriptInterface(Bridge(), "DySearch")
        logSession()
        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                // Mirror the page's own signed responses. This is the path that
                // works when our X-Bogus call is refused: the results come
                // straight from the page's request, no re-signing involved.
                runCatching { view?.evaluateJavascript(SEARCH_HOOK_JS, null) }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                // The first paint is enough for the signer script to exist in
                // most cases; polling starts here instead of waiting for every
                // subresource to finish.
                startSignerPoll()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                refreshHint()
                Log.d("SearchActivity", "finished ${url?.take(80)}")
                runCatching { view?.evaluateJavascript(SEARCH_HOOK_JS, null) }
                startSignerPoll()
                if (pageFallback && seen.isEmpty()) {
                    // The search page only asks for the first screen; nudge it.
                    repeat(6) { i ->
                        ui.postDelayed({
                            if (seen.isEmpty()) {
                                runCatching { view?.evaluateJavascript(SCROLL_HOOK_JS, null) }
                            }
                        }, 2_000L + i * 3_000L)
                    }
                }
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                // Any search call the page makes on its own is a bonus result.
                if (url.contains("/aweme/v1/web/general/search/") ||
                    url.contains("/aweme/v1/web/search/item/")
                ) {
                    Log.d("SearchActivity", "page search xhr")
                }
                return null
            }
        }

        val box = FrameLayout(this)
        box.setBackgroundColor(Color.BLACK)
        box.addView(wv, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        hint = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(36, 16, 36, 16)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#B3000000"))
            }
        }
        box.addView(hint, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ))
        // The page is only a signing host; cover it from the very first frame so
        // the user never sees a web page flash before the search screen.
        // Half-transparent: the page must stay *visibly* rendered. A fully
        // opaque cover is one of the reasons this WebView was suspected of
        // being throttled like the hidden pump.
        cover = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#CC000000"))
            visibility = android.view.View.VISIBLE
            addView(TextView(this@SearchActivity).apply {
                id = 2001
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                gravity = Gravity.CENTER
                text = "正在搜索…"
            }, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }
        box.addView(cover, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        hint.bringToFront()
        setContentView(box)
        setupFullScreen()
        web = wv

        if (keyword == cachedKeyword && cachedResults.isNotEmpty() &&
            System.currentTimeMillis() - cachedAt < CACHE_MS
        ) {
            for (item in cachedResults) seen[item.id] = item
            authors = cachedAuthors.toMutableList()
            Log.d("SearchActivity", "cache hit ${cachedResults.size}")
            cover.visibility = android.view.View.VISIBLE
            refreshHint()
            ui.postDelayed(autoFinish, 1_200)
            return
        }

        if (loadDiskCache()) {
            cover.visibility = android.view.View.VISIBLE
            refreshHint()
            ui.postDelayed(autoFinish, 300)
            return
        }

        wv.loadUrl(HOME_URL)
        // If the page's signer never becomes usable (slow TV WebView), open
        // douyin's own search page: SEARCH_HOOK_JS mirrors its responses.
        ui.postDelayed({ if (seen.isEmpty() && !pageFallback) loadSearchPage() }, 6_000)
        refreshHint()
    }

    private fun setupFullScreen() {
        window.setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN,
            WindowManager.LayoutParams.FLAG_FULLSCREEN
        )
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        runCatching {
            window.insetsController?.let {
                it.hide(android.view.WindowInsets.Type.systemBars())
                it.systemBarsBehavior =
                    android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }

    private fun refreshHint() {
        val n = seen.size
        hint.text = when {
            n > 0 -> "搜索「$keyword」 · 已获取 $n 条 · 按返回键查看大屏列表"
            searchFailures >= 2 -> "搜索「$keyword」 · 服务无响应 · 返回键 关闭"
            signRetries >= MAX_SIGN_RETRY -> "搜索「$keyword」 · 签名未就绪 · 返回键 取消"
            else -> "搜索「$keyword」 · 正在搜索… · 返回键 取消"
        }
        (cover.getChildAt(0) as? TextView)?.text = when {
            n > 0 -> "已获取 $n 条\n\n按返回键查看大屏列表"
            searchFailures >= 2 -> "抖音搜索暂时无响应\n\n返回键关闭，稍后再试"
            signRetries >= MAX_SIGN_RETRY -> "搜索服务暂时不可用\n\n按返回键返回"
            else -> "正在搜索「$keyword」…\n\n首次加载需要几秒"
        }
    }

    /** Run the search as soon as the page's signer object exists. */
    private fun startSignerPoll() {
        if (started) return
        if (signerPolls > 60) {
            runSearch()
            return
        }
        val wv = web ?: return
        wv.evaluateJavascript(
            "(function(){try{return (window.byted_acrawler && " +
                "window.byted_acrawler.frontierSign) ? '1' : '0'}catch(e){return '0'}})()"
        ) { ready ->
            if (started) return@evaluateJavascript
            if (ready != null && ready.contains("1")) {
                runSearch()
            } else {
                signerPolls++
                ui.postDelayed({ startSignerPoll() }, 250)
            }
        }
    }

    /**
     * Open douyin's own search page and mirror its requests. This is the
     * fallback for TVs where our X-Bogus call is refused or the signer never
     * appears; the page's request carries its own signature and our hook
     * simply copies the response.
     */
    private fun loadSearchPage() {
        if (pageFallback || seen.isNotEmpty()) return
        pageFallback = true
        Log.d("SearchActivity", "page fallback")
        ui.removeCallbacks(watchdog)
        cover.visibility = android.view.View.VISIBLE
        (cover.getChildAt(0) as? TextView)?.text =
            "正在打开搜索页…\n\n首次加载需要几秒"
        hint.text = "搜索「$keyword」 · 正在加载搜索页…"
        web?.loadUrl("https://www.douyin.com/search/$encodedKeyword?type=video")
        ui.postDelayed({
            if (seen.isEmpty()) {
                searchFailures = 2
                refreshHint()
            }
        }, 25_000)
    }

    /** Ask the page's own signer for a signed search request. */
    private fun runSearch() {        val wv = web ?: return
        if (started) return
        started = true
        requestCount++
        cover.visibility = android.view.View.VISIBLE
        ui.removeCallbacks(watchdog)
        ui.postDelayed(watchdog, 12_000)
        wv.evaluateJavascript(SEARCH_JS.replace("__KW__", encodedKeyword)) { result ->
            Log.d("SearchActivity", "search js -> $result")
            if (result != null && result.contains("nosign") && signRetries < MAX_SIGN_RETRY) {
                signRetries++
                started = false
                refreshHint()
                ui.postDelayed({ runSearch() }, 2_500)
            }
        }
    }

    /** sid_guard carries `id|issued|ttl|...`; log whether the login expired. */
    private fun logSession() {
        val jar = CookieManager.getInstance().getCookie("https://www.douyin.com").orEmpty()
        val m = Regex("sid_guard=([^;]+)").find(jar)
        if (m == null) {
            Log.d("SearchActivity", "session none")
            return
        }
        val parts = runCatching { java.net.URLDecoder.decode(m.groupValues[1], "UTF-8") }
            .getOrDefault(m.groupValues[1]).split("|")
        val issued = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        val ttl = parts.getOrNull(2)?.toLongOrNull() ?: 0L
        val left = issued + ttl - System.currentTimeMillis() / 1000
        Log.d(
            "SearchActivity",
            "session ttlLeft=$left had=${jar.contains("sessionid=")}"
        )
    }

    private inner class Bridge {
        @JavascriptInterface
        fun post(json: String) {
            val parsed = runCatching { FeedParser.parseSearch(json) }
                .getOrElse { return }
            Log.d("SearchActivity", "post len=${json.length} hits=${parsed.items.size}")
            if (parsed.items.isEmpty()) {
                Log.d("SearchActivity", "post empty ${json.take(200)}")
                return
            }
            ui.post {
                for (item in parsed.items) if (item.id.isNotEmpty()) seen[item.id] = item
                refreshHint()
                // Results are in: hand them to the grid without a key press.
                ui.removeCallbacks(autoFinish)
                ui.postDelayed(autoFinish, AUTO_FINISH_MS)
            }
        }

        @JavascriptInterface
        fun err(message: String) {
            Log.d("SearchActivity", "js err $message")
            if (seen.isNotEmpty()) return
            ui.post {
                if (seen.isNotEmpty()) return@post
                searchFailures++
                if (deviceResets < 1) {
                    // A throttled device id stays silent forever; mint a new
                    // one and retry the same search once.
                    deviceResets++
                    resetDeviceCookies()
                    started = false
                    signRetries = 0
                    (cover.getChildAt(0) as? TextView)?.text =
                        "正在重试搜索…\n\n首次加载需要几秒"
                    web?.loadUrl(HOME_URL)
                } else {
                    (cover.getChildAt(0) as? TextView)?.text =
                        "抖音搜索暂时无响应\n\n返回键关闭，稍后再试"
                    hint.text = "搜索「$keyword」 · 服务无响应 · 返回键 关闭"
                }
            }
        }

        /** User hits of the search (the author cards douyin shows on top). */
        @JavascriptInterface
        fun users(json: String) {
            collectUsers(json)
        }

        /** Same, but the shape is unknown: walk the payload for user objects. */
        @JavascriptInterface
        fun anyUsers(json: String) {
            collectUsers(json)
        }
    }

    /** Renew the device identity cookies; account login cookies stay intact. */
    private fun resetDeviceCookies() {
        val cm = CookieManager.getInstance()
        for (name in arrayOf(
            "ttwid", "odin_tt", "s_v_web_id", "UIFID", "UIFID_TEMP", "tt_scid", "msToken"
        )) {
            for (host in arrayOf("https://www.douyin.com", "https://douyin.com")) {
                runCatching {
                    cm.setCookie(host, "$name=; Max-Age=0; Path=/")
                    cm.setCookie(host, "$name=; Max-Age=0; Path=/; Domain=.douyin.com")
                }
            }
        }
        cm.flush()
        Log.d("SearchActivity", "device reset")
    }

    private fun collectUsers(json: String) {
        Thread {
            val found = ArrayList<AuthorHit>()
            runCatching {
                val root = org.json.JSONObject(json)
                Log.d("SearchActivity", "keys=${root.keys().asSequence().take(12).joinToString(",")}")
                walkUsers(root, found, 0, false)
            }
            if (found.isEmpty()) return@Thread
            ui.post {
                var added = 0
                for (a in found) {
                    if (authors.none { it.secUid == a.secUid }) {
                        authors.add(a)
                        added++
                    }
                }
                if (added > 0) Log.d("SearchActivity", "users=${authors.size}")
            }
        }.apply { isDaemon = true }.start()
    }

    /** Collect author cards; only user containers count, not video authors. */
    private fun walkUsers(value: Any?, out: MutableList<AuthorHit>, depth: Int, inUser: Boolean) {
        if (depth > 10) return
        when (value) {
            is org.json.JSONObject -> {
                val name = value.optString("nickname")
                val uid = value.optString("sec_uid")
                if (inUser && name.isNotEmpty() && uid.length > 20) {
                    out.add(
                        AuthorHit(
                            name, uid,
                            value.optLong("follower_count", 0L),
                            value.optString("signature")
                        )
                    )
                }
                val keys = value.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val child = value.opt(k)
                    walkUsers(
                        child, out, depth + 1,
                        inUser || k == "user_list" || k == "user_info" || k == "user"
                    )
                }
            }
            is org.json.JSONArray -> {
                for (i in 0 until value.length()) {
                    walkUsers(value.opt(i), out, depth + 1, inUser)
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            finishWithResults()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        ui.removeCallbacks(watchdog)
        ui.removeCallbacks(autoFinish)
        runCatching { web?.destroy() }
        web = null
        super.onDestroy()
    }
}

/**
 * One author card from the search answer.
 */
data class AuthorHit(
    val nickname: String,
    val secUid: String,
    val followerCount: Long,
    val signature: String
)

/**
 * Runs in page context: signs the general-search endpoint with the page's own
 * `byted_acrawler` and posts the raw JSON back to [SearchActivity.Bridge].
 */
private const val SEARCH_JS = """(function(){
  try {
    var acr = window.byted_acrawler;
    if (!acr || !acr.frontierSign) return 'nosign';
    var kw = '__KW__';
    var base = ['device_platform=webapp','aid=6383','channel=channel_pc_web',
                'pc_client_type=1','version_code=170400','version_name=17.4.0',
                'cookie_enabled=true','platform=PC','browser_language=zh-CN',
                'browser_platform=Win32','browser_name=Chrome',
                'browser_version=131.0.0.0','browser_online=true',
                'engine_name=Blink','engine_version=131.0.0.0',
                'os_name=Windows','os_version=10','cpu_core_num=8',
                'device_memory=8','screen_width=1920','screen_height=1080'].join('&');
    var ms = '';
    try {
      var m = String(document.cookie || '').match(/(?:^|;\s*)msToken=([^;]+)/);
      if (m) ms = '&msToken=' + m[1];
    } catch (e) {}

    // One request per surface: extra channels only get the session throttled.
    function fetchT(u, ok, tag) {
      var ctl = new AbortController();
      var timer = setTimeout(function(){ try { ctl.abort(); } catch (e) {} }, 9000);
      fetch(u, {credentials: 'include', signal: ctl.signal})
        .then(function(r){ return r.text(); })
        .then(function(t){ clearTimeout(timer); ok(t); })
        .catch(function(e){ clearTimeout(timer); DySearch.err(tag + ' ' + e.message); });
    }

    function go(ch, off, sid, delay, paging) {
      setTimeout(function() {
        var q = '/aweme/v1/web/general/search/single/?keyword=' + kw +
          '&search_channel=' + ch + '&enable_history=1' +
          '&search_source=normal_search&query_correct_type=1' +
          '&is_filter_search=0&from_group_id=&offset=' + off +
          '&count=20&need_filter_settings=0&list_type=single' +
          (sid ? '&search_id=' + sid : '') + '&' + base + ms;
        var s = '';
        try {
          var o = acr.frontierSign({'X-Bogus': q});
          s = (o && o['X-Bogus']) || '';
        } catch (e) {}
        fetchT('https://www.douyin.com' + q + (s ? '&X-Bogus=' + s : ''), function(t){
          DySearch.post(t);
          // Author cards live in a different shape per channel; let the
          // native side walk the payload instead of guessing here.
          DySearch.anyUsers(t);
          if (paging) return;
          // The next page needs the search_id of the first answer, and
          // offset>0 without it simply never completes.
          try {
            if (window.__dySid) return;
            var j = JSON.parse(t);
            var sid = (j.log_pb && j.log_pb.impr_id) ||
                      j.search_id || j.extra_id || '';
            if (!sid) return;
            window.__dySid = 1;
            go('aweme_general', 20, sid, 0, true);
          } catch (e) {}
        }, ch + off);
      }, delay);
    }

    go('aweme_general', 0, '', 0, false);

    // Author card: the dedicated user-search answer names the creator even
    // when the keyword is a video title.
    setTimeout(function() {
      var q = '/aweme/v1/web/discover/search/?keyword=' + kw +
        '&type=1&search_channel=aweme_user_web' +
        '&search_source=normal_search&query_correct_type=1' +
        '&is_filter_search=0&offset=0&count=10&' + base + ms;
      var s = '';
      try {
        var o = acr.frontierSign({'X-Bogus': q});
        s = (o && o['X-Bogus']) || '';
      } catch (e) {}
      fetchT('https://www.douyin.com' + q + (s ? '&X-Bogus=' + s : ''),
        function(t){ DySearch.anyUsers(t); }, 'user');
    }, 2_500);
    return 'ok ms=' + (ms ? 1 : 0) + ' chrome=' + (window.chrome ? 1 : 0);
  } catch (e) { return 'err:' + e.message; }
})();"""

/**
 * Mirrors responses of the page's own search/profile requests over the bridge.
 * Used when navigating to douyin's /search/ page: no signature is computed
 * here, the page's own (a_bogus-signed) request is simply observed.
 */
private const val SEARCH_HOOK_JS = """
    (function(){
      try {
        if (window.__dySearchHook) return 'already';
        window.__dySearchHook = true;
        function isSearch(u) {
          return u && (u.indexOf('/aweme/v1/web/general/search/') >= 0 ||
                       u.indexOf('/aweme/v1/web/search/item/') >= 0 ||
                       u.indexOf('/aweme/v1/web/discover/search/') >= 0);
        }
        function post(t) {
          try {
            if (!t || t.length < 40) return;
            DySearch.post(t);
            DySearch.anyUsers(t);
          } catch (e) {}
        }
        var of = window.fetch;
        if (of) {
          window.fetch = function(input, init) {
            var url = (typeof input === 'string') ? input : ((input && input.url) || '');
            var p = of.apply(this, arguments);
            if (isSearch(url)) {
              p.then(function(r){
                r.clone().text().then(post).catch(function(){});
              }).catch(function(){});
            }
            return p;
          };
        }
        var op = XMLHttpRequest.prototype.open;
        var os = XMLHttpRequest.prototype.send;
        XMLHttpRequest.prototype.open = function(m, u) {
          this.__dySU = u;
          return op.apply(this, arguments);
        };
        XMLHttpRequest.prototype.send = function() {
          var x = this;
          if (isSearch(x.__dySU)) {
            x.addEventListener('load', function(){
              try { post(String(x.responseText || '')); } catch (e) {}
            });
          }
          return os.apply(this, arguments);
        };
        return 'hooked';
      } catch (e) { return 'err:' + e.message; }
    })();
"""

private const val SCROLL_HOOK_JS = """
    (function(){
      try {
        var h = Math.max(window.innerHeight - 10, 500);
        window.scrollBy(0, h);
        return 'scroll';
      } catch (e) { return 'err'; }
    })();
"""
