package com.douyin.tv.pump

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.douyin.tv.AuthorHit
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.GZIPInputStream

/**
 * Invisible data pump.
 *
 * douyin.com feed APIs are signed with `a_bogus`, which only their obfuscated
 * JS can compute. So we keep a small, transparent WebView that lets the real
 * page generate signed requests, and we grab the JSON on the way out.
 *
 * What the WebView does NOT do:
 *  - show anything (alpha 0.01, behind the native video surface)
 *  - download video segments (blocked in shouldInterceptRequest)
 *  - play audio/video at all
 *
 * All decoding and display happens in ExoPlayer (see [com.douyin.tv.NativeFeedActivity]).
 */
class FeedPump(
    private val context: Context,
    private val host: ViewGroup,
    private val callback: Callback
) {

    interface Callback {
        /** New videos, always delivered on the main thread. */
        fun onFeed(items: List<FeedItem>)

        /** Search hits for [keyword]. */
        fun onSearchResult(keyword: String, items: List<FeedItem>)

        /** Author cards of a search answer (the profile entry above the wall). */
        fun onSearchAuthors(keyword: String, authors: List<AuthorHit>) {}

        /**
         * Videos for a keyword-backed section tab (放映厅/短剧/精选). These are
         * wall content, not search-overlay results.
         */
        fun onSectionFeed(items: List<FeedItem>)

        /** Douyin refused a section API (2483) because the user is not logged in. */
        fun onSectionBlocked()

        /**
         * Search answered 2483 ("请先登录，再继续搜索吧"). This is a login gate,
         * not a signing problem: every endpoint and every signature returns the
         * same body until a real session exists.
         */
        fun onSearchBlocked() {}

        /** Latest posts of an author opened from the search grid. */
        fun onAuthorFeed(items: List<FeedItem>)

        /**
         * One of 我的 lists (作品/喜欢/收藏), already filtered to the signed-in
         * account. Empty is meaningful: it means the account really has none,
         * so the wall must be cleared instead of keeping a stale snapshot.
         */
        fun onMineList(section: String, items: List<FeedItem>)

        /** Background prefetch of 关注/朋友 ("follow"/"friend"), for instant tabs. */
        fun onWarmFeed(kind: String, items: List<FeedItem>) {}

        /** One shared video resolved from an aweme id; null + reason on failure. */
        fun onSharedVideo(item: FeedItem?, reason: String) {}

        /** Human readable progress line for the UI. */
        fun onStatus(text: String)

        /** Diagnostic line, kept on screen so black screens are explainable. */
        fun onDebug(line: String)

        /** The pump cannot work anymore (renderer crash etc). */
        fun onFatal(message: String)
    }

    companion object {
        private const val TAG = "FeedPump"

        private const val HOME_URL = "https://www.douyin.com/jingxuan?from_nav=1"
        private const val ORIGIN = "https://www.douyin.com"

        /**
         * Must stay a desktop UA. The signed `a_bogus` value is computed by the
         * page for this exact UA; a mobile UA also makes douyin.com redirect to
         * the "download the app" landing page, which never fires the feed API.
         */
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        /**
         * The mobile site is the only search surface that is not gated by the
         * X-Bogus signature + slider captcha; a real mobile browser gets plain
         * results, so the pump switches to this UA for search only.
         */
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 14; PLQ110) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        /** GET endpoints that return `aweme_list`. */
        private val FEED_PATHS = arrayOf(            "/aweme/v1/web/tab/feed",
            "/aweme/v1/web/feed",
            "/aweme/v1/web/module/feed",
            "/aweme/v1/web/follow/feed",
            "/aweme/v1/web/friend/feed",
            "/aweme/v1/web/series/",
            "/aweme/v1/web/theater/",
            "/aweme/v1/web/drama/",
            "/aweme/v1/web/short_play/",
            "/aweme/v1/web/collection/",
            "/aweme/v1/web/mix/",
            "/aweme/v1/web/aweme/post",
            "/aweme/v1/web/aweme/favorite",
            "/aweme/v1/web/aweme/listcollection",
            "/aweme/v1/web/collect"
        )

        /** Login-only feeds asked for directly instead of via page navigation. */
        private const val FOLLOW_PATH = "/aweme/v1/web/follow/feed/"
        private const val FRIEND_PATH = "/aweme/v1/web/friend/feed/"

        /** Video CDN hosts - nothing here is ever needed by a hidden page. */
        private val MEDIA_HOSTS = arrayOf("douyinvod.com")

        /** Query every web API shares (UA / platform fingerprint fields). */
        private const val COMMON_QUERY = "device_platform=webapp&aid=6383" +
            "&channel=channel_pc_web&pc_client_type=1&version_code=170400" +
            "&version_name=17.4.0&cookie_enabled=true&platform=PC" +
            "&browser_language=zh-CN&browser_platform=Win32&browser_name=Chrome" +
            "&browser_version=131.0.0.0&browser_online=true&engine_name=Blink" +
            "&engine_version=131.0.0.0&os_name=Windows&os_version=10" +
            "&cpu_core_num=4&device_memory=8&screen_width=1920&screen_height=1080"

        private const val PUMP_INTERVAL_MS = 1_200L
        private const val CAPTURE_THROTTLE_MS = 600L
        private const val SILENCE_WARN_MS = 15_000L

        private const val SCROLL_JS = """
            (function(){
              try {
                var next = document.querySelector('[data-e2e="video-switch-next"]');
                if (next) { next.click(); return 'click'; }
                var h = Math.max(window.innerHeight - 10, 500);
                window.scrollBy(0, h);
                return 'scroll';
              } catch (e) { return 'err'; }
            })();
        """

        private const val PROBE_JS = """
            (function(){
              try {
                var d = document.cookie || '';
                return ['wms=' + (typeof window._webmsxyw),
                        'wmsx=' + (typeof window.bytedacrawler),
                        'sdk=' + document.querySelectorAll('script[src*="webmssdk"],script[src*="sdk"]').length,
                        'acr=' + Object.keys(window.byted_acrawler || {}).join('|').slice(0, 40),
                        'msT=' + (d.indexOf('msToken') >= 0 ? 1 : 0),
                        'ttw=' + (d.indexOf('ttwid') >= 0 ? 1 : 0),
                        'sid=' + (d.indexOf('sessionid') >= 0 ? 1 : 0),
                        'cards=' + document.querySelectorAll('[data-e2e]').length,
                        'flash=' + (document.querySelectorAll('[data-e2e="feed-active-video"]').length)].join(' ');
              } catch (e) { return 'probe-err:' + e.message; }
            })();
        """

        /**
         * The page never calls the feed endpoint by itself (its grid comes from
         * server side HTML), so we ask its own signer for an X-Bogus value and
         * fetch the feed from inside the page. Running in page context means
         * cookies, msToken and the signer are all exactly what douyin expects.
         */
        /**
         * Search goes through the same page-context signing as the feed. The
         * keyword is already URL encoded by the caller.
         */
        private const val SEARCH_JS = """
            (function(){
              try {
                if (window.__dySearching) return 'busy';
                window.__dySearching = true;
                var kw = '__KW__';
                var base = ['device_platform=webapp','aid=6383','channel=channel_pc_web',
                            'pc_client_type=1','version_code=170400','version_name=17.4.0',
                            'cookie_enabled=true','platform=PC','browser_language=zh-CN',
                            'browser_platform=Win32','browser_name=Chrome',
                            'browser_version=131.0.0.0','browser_online=true',
                            'engine_name=Blink','engine_version=131.0.0.0',
                            'os_name=Windows','os_version=10','cpu_core_num=4',
                            'device_memory=8','screen_width=1920','screen_height=1080'].join('&');
                var ms = '';
                try {
                  var m = String(document.cookie || '').match(/(?:^|;\s*)msToken=([^;]+)/);
                  if (m) ms = '&msToken=' + m[1];
                } catch (e) {}
                // One page holds ~10 videos, which is not enough for a TV grid;
                // fire several offsets at once (each gets its own guard).
                // offset>0 is refused for this session (the request never
                // completes), so extra rows come from the other channels.
                // Two channels, spaced out: bursting four at once gets the
                // session throttled and every request then hangs.
                var chans = ['aweme_general', 'aweme_user_web'];
                for (var k = 0; k < chans.length; k++) {
                  (function(ch, delay) {
                    setTimeout(function() {
                    var q = '/aweme/v1/web/general/search/single/?keyword=' + kw +
                      '&search_channel=' + ch + '&enable_history=1' +
                      '&search_source=normal_search&query_correct_type=1' +
                      '&is_filter_search=0&from_group_id=&offset=0' +
                      '&count=12&need_filter_settings=0&list_type=single&' + base + ms;
                    var s = '';
                    try {
                      var o = window.byted_acrawler.frontierSign({'X-Bogus': q});
                      s = (o && o['X-Bogus']) || '';
                    } catch (e) {}
                    var u = 'https://www.douyin.com' + q + (s ? '&X-Bogus=' + s : '');
                    fetch(u, {credentials: 'include'})
                      .then(function(r){ return r.text(); })
                      .then(function(t){
                        dyBridge.postSearch(t);
                        dyBridge.log('search ch=' + ch + ' len=' + t.length);
                      })
                      .catch(function(e){
                        dyBridge.log('search-err ' + ch + ' ' + e.message);
                      });
                    }, delay);
                  })(chans[k], k * 1_500);
                }
                window.__dySearching = false;
                return 'go';
              } catch (e) {
                window.__dySearching = false;
                return 'err:' + e.message;
              }
            })();
        """

        /**
         * Single-video detail for a link shared from the phone. Runs on the
         * already signed-in page so the request carries the same cookies and
         * X-Bogus signature as the feed calls.
         */
        private const val DETAIL_JS = """            (function(){
              try {
                var p = ['device_platform=webapp','aid=6383','channel=channel_pc_web',
                         'pc_client_type=1','version_code=170400','version_name=17.4.0',
                         'cookie_enabled=true','platform=PC','browser_language=zh-CN',
                         'browser_platform=Win32','browser_name=Chrome',
                         'browser_version=131.0.0.0','browser_online=true',
                         'engine_name=Blink','engine_version=131.0.0.0',
                         'os_name=Windows','os_version=10','cpu_core_num=4',
                         'device_memory=8','screen_width=1920','screen_height=1080'];
                var ms = '';
                try {
                  var m = String(document.cookie || '').match(/(?:^|;\s*)msToken=([^;]+)/);
                  if (m) ms = '&msToken=' + m[1];
                } catch (e) {}
                var q = '/aweme/v1/web/aweme/detail/?aweme_id=__ID__&' + p.join('&') + ms;
                var s = '';
                try {
                  var o = window.byted_acrawler.frontierSign({'X-Bogus': q});
                  s = (o && o['X-Bogus']) || '';
                } catch (e) {}
                var u = 'https://www.douyin.com' + q + (s ? '&X-Bogus=' + s : '');
                fetch(u, {credentials: 'include'})
                  .then(function(r){ return r.text(); })
                  .then(function(t){
                    dyBridge.log('detail len=' + t.length + ' xb=' + (s ? 1 : 0));
                    dyBridge.postDetail(t);
                  })
                  .catch(function(e){ dyBridge.postDetail(''); });
                return 'go';
              } catch (e) {
                try { dyBridge.postDetail(''); } catch (_) {}
                return 'err:' + e.message;
              }
            })();
        """

        private const val FETCH_JS = """            (function(){
              try {
                var p = ['device_platform=webapp','aid=6383','channel=channel_pc_web',
                         'count=20','refresh_index=1','video_type_select=1',
                         'pc_client_type=1',
                         'version_code=170400','version_name=17.4.0',
                         'cookie_enabled=true','platform=PC','browser_language=zh-CN',
                         'browser_platform=Win32','browser_name=Chrome',
                         'browser_version=131.0.0.0','browser_online=true',
                         'engine_name=Blink','engine_version=131.0.0.0',
                         'os_name=Windows','os_version=10','cpu_core_num=4',
                         'device_memory=8','screen_width=1920','screen_height=1080'];
                var q = '/aweme/v1/web/tab/feed/?' + p.join('&');
                var ms = '';
                try {
                  var m = String(document.cookie || '').match(/(?:^|;\s*)msToken=([^;]+)/);
                  if (m) ms = m[1];
                } catch (e) {}
                if (ms) q += '&msToken=' + ms;
                var s = '';
                try {
                  var o = window.byted_acrawler.frontierSign({'X-Bogus': q});
                  s = (o && o['X-Bogus']) || '';
                } catch (e) {}
                var u = 'https://www.douyin.com' + q + (s ? '&X-Bogus=' + s : '');
                fetch(u, {credentials: 'include'})
                  .then(function(r){ return r.text(); })
                  .then(function(t){
                    dyBridge.log('fetch len=' + t.length + ' xb=' + (s ? 1 : 0));
                    dyBridge.postFeed(t, __EP__);
                  })
                  .catch(function(e){
                    dyBridge.log('fetch-err ' + e.message);
                  });
                return 'go';
              } catch (e) {
                return 'err:' + e.message;
              }
            })();
        """
    }

    private val main = Handler(Looper.getMainLooper())

    private var webView: WebView? = null
    private var started = false
    @Volatile
    private var lastFeedAt = 0L
    private var lastCaptureAt = 0L
    private var lastApiLogAt = 0L
    private var warnShown = false
    private var tickCount = 0

    @Volatile
    private var searchMode = false
    @Volatile
    private var lastKeyword = ""

    /**
     * Only the recommendation-style tabs are polled with [FETCH_JS]; on the
     * other sections (live, games) that endpoint would return the wrong feed.
     */
    @Volatile
    private var autoFetch = true

    /**
     * Non-empty while a section tab is fed by keyword search. Douyin's web has
     * no feed endpoint at all for 短剧/放映厅, so those tabs are backed by the
     * (anonymous-friendly, 12-items-per-call) search API instead of showing an
     * empty wall.
     */
    @Volatile
    private var sectionKeyword = ""
    private var lastAuthorSecUid = ""
    private var authorAttempt = 0
    /** Bumped per author request so stale timers can be ignored. */
    private var authorEpoch = 0

    /** Keyword of the in-flight instant search, and its generation. */
    private var searchKeyword = ""
    /** Encoded keyword of the running search, reused when msToken arrives late. */
    private var lastSearchEncoded = ""
    /** Genuine msToken last seen in the page's own requests. */
    private var lastMsToken = ""
    private var searchEpoch = 0
    private var searchAnswered = false
    /** The current search hit douyin's login gate (2483). */
    private var searchNeedsLogin = false
    /** 我的：only our own signed list requests may feed the wall. */
    private var mineActive = false
    private var mineSectionName = ""
    /** Own sec_uid; every 我的 item must belong to it. */
    @Volatile
    private var mineSelfUid = ""
    /** True once the current 我的 request produced at least one video. */
    @Volatile
    private var mineGotData = false
    /**
     * Bumped per 我的 request. Capture hooks post their payload with this
     * generation, so an answer arriving after the user switched sections is
     * dropped instead of landing in the wrong list (喜欢 videos used to show up
     * under 收藏 that way).
     */
    @Volatile
    private var mineGen = 0

    /**
     * Set false once the wall holds enough videos. The recommendation endpoint
     * then stays quiet instead of pushing thousands of extra items (which used
     * to be parsed, cached and re-rendered for minutes).
     */
    @Volatile
    private var fetchEnabled = true

    /**
     * True while an author's post list is being fetched. Author posts share the
     * feed interception path (`/aweme/v1/web/aweme/post`), so while this is set
     * their payloads must never be mistaken for tab feed data.
     */
    @Volatile
    private var authorActive = false
    /**
     * The signed author API came back empty (TV sessions get an unsigned or
     * blocked answer). The pump then opens the author's real page and replays
     * the profile request the page itself makes, which is always signed.
     */
    @Volatile
    private var authorFallback = false
    @Volatile
    private var authorFallbackUsed = false
    /** Keywords rotate because anonymous search only answers offset=0. */
    @Volatile
    private var sectionKeywords: List<String> = emptyList()
    @Volatile
    private var sectionIndex = 0
    /** Last keyword actually sent, so an answer can be filed under it. */
    @Volatile
    private var lastSectionKeyword = ""
    /** Keyword results kept in memory: revisiting a section paints instantly. */
    private val sectionMemo = HashMap<String, Pair<Long, List<FeedItem>>>()
    /** Response belongs to a background warm-up, not the visible wall. */
    @Volatile
    private var sectionWarm = false

    /**
     * Bumped on every tab switch. Responses carry the epoch they were requested
     * in, so a request still in flight from the previous tab cannot leak its
     * videos into the new tab's wall.
     */
    @Volatile
    private var epoch = 0

    /** True while the hidden page itself is showing a search result list. */
    @Volatile
    private var pageSearch = false

    /** Encoded keyword waiting for the page to become searchable. */
    @Volatile
    private var pendingSearchKeyword: String? = null

    @Volatile
    private var ssrProbed = false

    /**
     * The last feed request the page itself made (path + query, signature and
     * paging params stripped). Replaying *this* URL is what keeps every tab on
     * its own feed: 精选/推荐/关注/朋友 all hit different endpoints or tab ids,
     * and a hard-coded recommendation URL would silently show the wrong list.
     */
    @Volatile
    private var capturedPath: String? = null
    @Volatile
    private var capturedQuery: String = ""
    @Volatile
    private var feedPage = 1

    /** True once the page finished loading at least once. */
    private var pageReady = false

    /**
     * 关注/朋友 are login feeds with their own JSON endpoints. Asking for them
     * from the already loaded page is what removes the 10s "cold start" page
     * navigation: the endpoint answers in ~1-2s, and the page is only opened as
     * a fallback when the API stays silent.
     */
    @Volatile
    private var loginFeedKind: String = ""
    @Volatile
    private var loginFeedPath: String? = null
    /** Exact query the page used for this endpoint on an earlier visit. */
    @Volatile
    private var loginFeedQuery: String? = null
    private var loginFeedPageUrl = ""
    private var loginFeedStartAt = 0L

    /** Feeds prefetched in the background while the user is on another tab. */
    private val warmFeeds = HashMap<String, List<FeedItem>>()
    @Volatile
    private var warming = false

    /** Search JS waiting for the page to be usable (e.g. right after login). */
    private var pendingSearchJs: String? = null

    private val pumpTick = object : Runnable {
        override fun run() {
            if (!started) return
            val wv = webView
            if (wv != null && searchMode && pageSearch) {
                // Scroll the search result page so it loads further pages for us.
                tickCount++
                if (tickCount % 4 == 0) {
                    runCatching { wv.evaluateJavascript(SCROLL_JS, null) }
                }
            } else if (wv != null && !searchMode) {
                tickCount++
                val keyword = sectionKeyword
                val loginPath = loginFeedPath
                when {
                    // 关注/朋友: ask their own JSON endpoint from the page that is
                    // already loaded instead of waiting for a fresh page boot.
                    loginPath != null -> {
                        if (fetchEnabled && tickCount % 2 == 0) {
                            runCatching {
                                wv.evaluateJavascript(
                                    loginFeedJs(
                                        loginPath, loginFeedKind, epoch, false, loginFeedQuery
                                    ), null
                                )
                            }
                        }
                    }
                    // Keyword-backed section: anonymous search answers only a
                    // dozen items at offset 0 and starts refusing (2483) when
                    // hammered, so rotate keywords slowly - one call at a time.
                    keyword.isNotEmpty() -> {
                        if (fetchEnabled && tickCount % 2 == 0) {
                            val list = sectionKeywords.ifEmpty { listOf(keyword) }
                            val kw = list[sectionIndex % list.size]
                            sectionIndex++
                            lastSectionKeyword = kw
                            runCatching {
                                wv.evaluateJavascript(buildSectionJs(kw, 0, epoch, false), null)
                            }
                        }
                    }
                    // Replaying the page's captured URL returns a page payload
                    // rather than a feed list, so the clean recommendation
                    // request is the data path for 精选/推荐.
                    autoFetch -> {
                        if (!fetchEnabled) {
                            // Wall is full enough: stay quiet, the user can still
                            // pull more with the menu key.
                        } else if (tickCount % 6 == 0) {
                            runCatching { wv.evaluateJavascript(SCROLL_JS, null) }
                        } else {
                            // One or two videos per call; four concurrent calls
                            // per tick is what makes the wall fill in seconds.
                            repeat(4) {
                                runCatching { wv.evaluateJavascript(buildFetchJs(), null) }
                            }
                        }
                    }
                    // A login-only section (关注/朋友/我的): nudge the page once
                    // in a while so anything it can load does load.
                    !autoFetch -> if (tickCount % 4 == 0) {
                        runCatching { wv.evaluateJavascript(SCROLL_JS, null) }
                    }
                    tickCount % 6 == 0 -> runCatching { wv.evaluateJavascript(SCROLL_JS, null) }
                    // No page request seen yet: legacy recommendation poll, so
                    // 推荐 never ends up with an empty wall.
                    else -> runCatching { wv.evaluateJavascript(FETCH_JS, null) }
                }
            }
            if (lastFeedAt > 0 && System.currentTimeMillis() - lastFeedAt > SILENCE_WARN_MS && !warnShown) {
                warnShown = true
                callback.onStatus("长时间没有新数据 · 可切换到网页模式检查登录状态")
            }
            main.postDelayed(this, PUMP_INTERVAL_MS)
        }
    }

    fun start() {
        if (started) return
        started = true
        Bogus.load(context)
        val wv = createWebView() ?: run {
            callback.onFatal("WebView 初始化失败")
            return
        }
        webView = wv

        // Chromium pauses rAF and React never finishes hydrating when a WebView
        // is transparent, covered by a SurfaceView or otherwise treated as
        // invisible. So keep a real, opaque, laid out view and move it off
        // screen instead of hiding it.
        val lp = FrameLayout.LayoutParams(dp(480), dp(270))
        wv.alpha = 1f
        host.addView(wv, lp)
        wv.translationX = 0f

        callback.onStatus("正在连接抖音…")
        // Drop any msToken planted by older builds: a random look-alike makes
        // the search API answer status 0 with an empty list.
        CookieManager.getInstance().setCookie(ORIGIN, "msToken=; Max-Age=0; path=/")
        CookieManager.getInstance().flush()
        wv.loadUrl(HOME_URL)
        main.postDelayed(pumpTick, PUMP_INTERVAL_MS)
    }

    fun stop() {
        started = false
        main.removeCallbacks(pumpTick)
        loginFeedPath = null
        warming = false
        synchronized(warmFeeds) { warmFeeds.clear() }
        val wv = webView
        webView = null
        if (wv != null) {
            runCatching {
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.destroy()
            }
        }
    }

    /** Pause/resume the background recommendation polling. */
    fun setFetchEnabled(enabled: Boolean) {
        fetchEnabled = enabled
    }

    /** Ask the page for one more screen of feed, e.g. when the queue ran dry. */
    fun requestMore() {
        if (searchMode) return
        val loginPath = loginFeedPath
        if (loginPath != null) {
            webView?.let {
                runCatching {
                    it.evaluateJavascript(
                        loginFeedJs(loginPath, loginFeedKind, epoch, false, loginFeedQuery), null
                    )
                }
            }
            return
        }
        val keyword = sectionKeyword
        val js = when {
            keyword.isNotEmpty() -> {
                val list = sectionKeywords.ifEmpty { listOf(keyword) }
                val kw = list[sectionIndex % list.size]
                sectionIndex++
                buildSectionJs(kw, 0, epoch)
            }
            autoFetch -> buildFetchJs()
            else -> SCROLL_JS
        }
        webView?.let { runCatching { it.evaluateJavascript(js, null) } }
    }

    /** Stop pulling recommendations and run one search (keyword is raw text). */
    fun search(keyword: String) {
        epoch++
        searchMode = true
        loginFeedPath = null
        // Section polling and search must never run at the same time.
        sectionKeyword = ""
        lastKeyword = keyword
        val encoded = runCatching {
            java.net.URLEncoder.encode(keyword, "UTF-8")
        }.getOrDefault(keyword)
        // Search runs as a real page: douyin's own script signs, paginates and
        // answers user queries with users. We only harvest its responses, which
        // avoids the unsigned-request hangs seen with hand-built fetches.
        pageSearch = true
        pendingSearchJs = null
        pendingSearchKeyword = encoded
        main.post { webView?.settings?.userAgentString = MOBILE_UA }
        tryOpenSearchPage(0)
    }

    /**
     * douyin refuses search requests that carry no msToken cookie (msT=0) and
     * the cookie is planted by the page's own script, so wait for it first.
     */
    private fun tryOpenSearchPage(attempt: Int) {
        val kw = pendingSearchKeyword ?: return
        var cookie = CookieManager.getInstance().getCookie(ORIGIN).orEmpty()
        // The page never plants msToken in a hidden WebView, and douyin's
        // search rejects requests without it. msToken is a client-generated
        // fingerprint token, so mint one and keep it for the session.
        if (!cookie.contains("msToken=") && attempt >= 1) {
            val token = generateMsToken()
            CookieManager.getInstance().setCookie(
                ORIGIN, "msToken=$token; path=/; max-age=86400"
            )
            CookieManager.getInstance().flush()
            cookie = CookieManager.getInstance().getCookie(ORIGIN).orEmpty()
            debug("msToken injected len=${token.length}")
        }
        // The mobile search page signs nothing it needs itself, so page-ready
        // is enough; the msToken wait is only kept for the desktop fallback.
        val ready = pageReady
        if (!ready && attempt < 10) {
            main.postDelayed({ tryOpenSearchPage(attempt + 1) }, 1_500)
            return
        }
        debug("search open attempt=$attempt ready=$ready")
        if (!ssrProbed) {
            ssrProbed = true
            probeSearchHtml(kw)
        }
        main.post {
            webView?.let {
                runCatching { it.loadUrl("https://www.douyin.com/search/$kw?type=video") }
            }
        }
    }

    /**
     * Diagnostics: does the search page carry server-rendered data? If the
     * HTML embeds RENDER_DATA / aweme ids, search can be done without signing
     * at all and the whole WebView detour disappears.
     */
    private fun probeSearchHtml(encodedKw: String) {
        Thread {
            try {
                val url = "https://www.douyin.com/search/$encodedKw?type=video"
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10_000
                    readTimeout = 12_000
                    setRequestProperty("User-Agent", DESKTOP_UA)
                    setRequestProperty("Accept", "text/html,application/xhtml+xml")
                    setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
                    setRequestProperty("Referer", "https://www.douyin.com/")
                    setRequestProperty("Accept-Encoding", "gzip")
                    val cookie = CookieManager.getInstance().getCookie(ORIGIN)
                    if (!cookie.isNullOrEmpty()) setRequestProperty("Cookie", cookie)
                }
                val code = conn.responseCode
                val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.use { it.readBytes() } ?: ByteArray(0)
                conn.disconnect()
                val html = decode(raw)
                debug(
                    "ssr html $code len=${html.length} " +
                        "render=${html.contains("RENDER_DATA").compareTo(false) == 0} " +
                        "aweme=${html.contains("aweme_list").compareTo(false) == 0} " +
                        "secuid=${html.contains("sec_uid").compareTo(false) == 0} " +
                        "login=${html.contains("登录").compareTo(false) == 0}"
                )
                debug("ssr head: ${html.replace("\n", " ").take(160)}")
                // Full body in slices: this tells us whether the page is real
                // result data or a risk-control interstitial.
                val flat = html.replace(Regex("\\s+"), " ")
                var i = 0
                while (i < flat.length && i < 6_000) {
                    debug("ssr[$i] ${flat.substring(i, minOf(i + 500, flat.length))}")
                    i += 500
                }
            } catch (t: Throwable) {
                debug("ssr fail: ${t.javaClass.simpleName}")
            }
        }.apply { isDaemon = true }.start()
    }

    private fun generateMsToken(): String {        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val rnd = java.security.SecureRandom()
        return buildString {
            repeat(107) { append(chars[rnd.nextInt(chars.length)]) }
        }
    }

    /**
     * Report which signing entry points the live page exposes. The TV build
     * uses this to decide whether a_bogus (window._webmsxyw/bdms) or only the
     * old X-Bogus (frontierSign) is available - that difference is what makes
     * search/profile requests fail silently on some boxes.
     */
    fun probeSigner() {
        val js = """
            (function(){
              try {
                var a = window.byted_acrawler || {};
                var names = Object.keys(window).filter(function(k){
                  return /bogus|bms|acrawler|webmsxyw|mssdk/i.test(k);
                }).join('|').slice(0,120);
                return ['acr=' + Object.keys(a).join('|').slice(0,80),
                        'fs=' + (typeof a.frontierSign),
                        'sg=' + (typeof a.sign),
                        'ini=' + (typeof a.init),
                        'wms=' + (typeof window._webmsxyw),
                        'bdms=' + (typeof window.bdms),
                        'globals=' + names].join(' ; ');
              } catch (e) { return 'probe-err:' + e.message; }
            })();
        """
        main.post {
            webView?.evaluateJavascript(js) { r ->
                callback.onDebug("signer $r")
            }
        }
    }

    /** Leave search mode and resume the recommendation feed. */
    fun resumeFeed() {
        searchMode = false
        pageSearch = false
        lastKeyword = ""
        // The search fallback switches the hidden page to the mobile UA; tab
        // switches set it back themselves, but restore it here as well so a
        // stale mobile UA can never leak into the next feed request.
        main.post {
            runCatching {
                val wv = webView ?: return@post
                wv.settings.userAgentString = DESKTOP_UA
                // Search/author fallbacks navigate the hidden page away from a
                // feed page; put it back so the recommendation stream resumes.
                val at = wv.url.orEmpty()
                if (at.contains("/search/") || at.contains("/user/")) wv.loadUrl(HOME_URL)
            }
        }
    }

    /**
     * Switch the hidden page to another douyin section.
     *
     * [autoFetch] stays true for sections built on the recommendation API and
     * false elsewhere, so the pump never injects recommendations into a page
     * that shows something else.
     */
    /**
     * 我的: 作品/喜欢/收藏 come from our own signed request, so the wall holds
     * exactly that list and never the recommendation feed behind the page.
     */
    fun loadMine(section: String) {
        epoch++
        mineGen++
        val ep = epoch
        val gen = mineGen
        mineActive = true
        searchMode = false
        sectionKeyword = ""
        sectionKeywords = emptyList()
        autoFetch = false
        fetchEnabled = true
        mineGotData = false
        loginFeedPath = null
        capturedPath = null
        capturedQuery = ""
        pageReady = false
        mineSectionName = section
        debug("mine load $section")
        main.post {
            val wv = webView ?: return@post
            if (!(wv.url ?: "").contains("/user/")) {
                runCatching { wv.loadUrl("https://www.douyin.com/user/self") }
            }
            resolveSelfUid(ep, gen, section, 0)
        }
    }

    /** The profile page's canonical link carries our own sec_uid. */
    private fun resolveSelfUid(ep: Int, gen: Int, section: String, attempt: Int) {
        main.postDelayed({
            if (ep != epoch || gen != mineGen) return@postDelayed
            val wv = webView ?: return@postDelayed
            wv.evaluateJavascript(SELF_UID_JS) { r ->
                if (gen != mineGen) return@evaluateJavascript
                val uid = r?.trim()?.trim('"').orEmpty()
                if (uid.length > 20) {
                    debug("mine uid=$uid")
                    fetchMineList(section, uid, gen)
                } else if (attempt < 30) {
                    // TV WebViews take far longer than phones to boot the
                    // profile page; 14 tries often ran out before it rendered.
                    resolveSelfUid(ep, gen, section, attempt + 1)
                } else {
                    // Profile unavailable: fall back to the page's own tab.
                    mineActive = false
                    clickProfileTab(section, 0)
                }
            }
        }, if (attempt == 0) 500 else 900)
    }

    private fun fetchMineList(section: String, uid: String, gen: Int) {
        if (gen != mineGen) return
        mineSelfUid = uid
        // Every list is best captured from the page's own request (it carries
        // a_bogus), while the signed call runs in parallel as a fallback. Both
        // paths post into handleMine, whichever answers first fills the wall.
        val want = when (section) {
            "收藏" -> "listcollection"
            "喜欢" -> "aweme/favorite"
            else -> "/aweme/post/"
        }
        webView?.evaluateJavascript(
            MINE_HOOK_JS.replace("__WANT__", want).replace("__GEN__", gen.toString())
        ) { r -> debug("mine hook=$r" ) }
        webView?.evaluateJavascript(
            MINE_API_JS.replace("__SEC__", section).replace("__UID__", uid)
                .replace("__GEN__", gen.toString())
        ) { r -> debug("mine api js=$r") }
        // Clicking the active tab fires nothing, so bounce through a sibling.
        val other = if (section == "作品") "喜欢" else "作品"
        clickProfileTab(other, 0)
        main.postDelayed({ clickProfileTab(section, 0) }, 3_000)
        // TV renders the tab switch slowly; retry the bounce before giving up.
        val expectEp = epoch
        main.postDelayed({
            if (gen == mineGen && expectEp == epoch && mineActive && !mineGotData) {
                clickProfileTab(other, 0)
                main.postDelayed({ clickProfileTab(section, 0) }, 2_500)
            }
        }, 7_000)
        // Nothing arriving at all must end as an explicit empty answer instead
        // of leaving the wall on its loading state forever.
        main.postDelayed({
            if (gen == mineGen && expectEp == epoch && mineActive && !mineGotData) {
                mineGotData = true
                callback.onMineList(section, emptyList())
            }
        }, 24_000)
    }

    private fun handleMine(body: String, gen: Int) {
        if (gen != mineGen) {
            debug("mine stale gen=$gen now=$mineGen")
            return
        }
        val result = if (body.isEmpty()) {
            ParseResult(emptyList(), -1, 0, 0, "empty")
        } else {
            FeedParser.parseSearch(body)
        }
        debug("mine sc=${result.statusCode} list=${result.listSize} ok=${result.items.size}")
        result.items.firstOrNull()?.let { debug("mine first=@${it.author} ${it.desc.take(24)}") }
        if (body.length < 400) debug("mine body=${body.replace("\n", " ")}")
        // 作品 lists only videos we published, so anything by another creator is
        // a page artefact and must be dropped. 喜欢/收藏 are lists of *other*
        // people's videos by design - filtering those by sec_uid would erase
        // the whole section.
        val own = mineSelfUid
        val items = if (own.isNotEmpty() && mineSectionName == "作品") {
            result.items.filter { it.secUid.isEmpty() || it.secUid == own }
        } else {
            result.items
        }
        if (items.size != result.items.size) {
            debug("mine drop ${result.items.size - items.size} foreign")
        }
        if (items.isEmpty()) {
            if (result.listSize > 0) debug("mine item0: ${result.firstInfo}")
            main.post { callback.onMineList(mineSectionName, emptyList()) }
            return
        }
        mineGotData = true
        main.post { callback.onMineList(mineSectionName, items) }
    }

    /** Stop the current tab feed. Used by tabs that have no network source. */
    fun idle() {
        epoch++
        loginFeedPath = null
        loginFeedKind = ""
        sectionKeyword = ""
        sectionKeywords = emptyList()
        autoFetch = false
        fetchEnabled = false
        mineActive = false
        searchMode = false
        pageSearch = false
    }

    /**
     * Warm one keyword-backed tab (短剧/放映厅) while the user is still on 精选,
     * so its first visit paints from the memo instead of an empty wall.
     */
    fun prefetchSections(keyword: String) {
        if (!started || searchMode || mineActive || sectionKeyword.isNotEmpty()) return
        if (loginFeedPath != null) return
        val url = webView?.url ?: return
        val signingPage = url.contains("/jingxuan") || url.contains("recommend=1") ||
            url.contains("/video/")
        if (!signingPage) return
        val known = synchronized(sectionMemo) { sectionMemo[keyword] }
        if (known != null && known.second.isNotEmpty()) return
        main.postDelayed({
            if (!started || searchMode || mineActive || sectionKeyword.isNotEmpty()) return@postDelayed
            debug("warm section fire $keyword")
            lastSectionKeyword = keyword
            webView?.evaluateJavascript(buildSectionJs(keyword, 0, epoch, true), null)
        }, 1_500)
    }

    /**
     * 关注/朋友: fetch the login feeds directly from the page that is already
     * loaded. The page itself is opened only when the endpoint stays silent, so
     * a first visit no longer pays a full page boot (~10s).
     */
    fun loadLoginFeed(kind: String, pageUrl: String) {
        epoch++
        val ep = epoch
        pageSearch = false
        searchMode = false
        mineActive = false
        lastKeyword = ""
        sectionKeyword = ""
        sectionKeywords = emptyList()
        autoFetch = false
        fetchEnabled = true
        capturedPath = null
        capturedQuery = ""
        feedPage = 1
        loginFeedKind = kind
        loginFeedPageUrl = pageUrl
        // Reuse the request shape the page itself used last time; the very first
        // visit only has the generic one and may fall back to the real page.
        val saved = savedLoginRequest(kind)
        loginFeedPath = saved?.first ?: if (kind == "friend") FRIEND_PATH else FOLLOW_PATH
        loginFeedQuery = saved?.second
        loginFeedStartAt = System.currentTimeMillis()
        val warm = warmFeeds[kind]
        debug("login feed $kind warm=${warm?.size ?: 0} saved=${saved != null}")
        main.post {
            ensureSigningPage()
            if (warm != null && warm.isNotEmpty()) {
                // Prefetched a few seconds ago: paint instantly, then refresh.
                callback.onFeed(warm)
            }
            webView?.evaluateJavascript(
                loginFeedJs(loginFeedPath!!, kind, ep, false, loginFeedQuery), null
            )
        }
        // No answer and no warm cache: fall back to the real page.
        main.postDelayed({
            if (ep != epoch) return@postDelayed
            loginFallback(kind)
        }, 4_000)
    }

    /** Persisted page request for 关注/朋友, so replays survive an app restart. */
    private fun savedLoginRequest(kind: String): Pair<String, String>? {
        val raw = context.getSharedPreferences("feed_pump", Context.MODE_PRIVATE)
            .getString("req_$kind", null) ?: return null
        val cut = raw.indexOf('\n')
        if (cut <= 0) return null
        return raw.substring(0, cut) to raw.substring(cut + 1)
    }

    private fun rememberLoginRequest(path: String, query: String) {
        val kind = when {
            path.contains("/follow/feed") -> "follow"
            path.contains("/friend/feed") -> "friend"
            else -> return
        }
        context.getSharedPreferences("feed_pump", Context.MODE_PRIVATE)
            .edit().putString("req_$kind", "$path\n$query").apply()
        debug("login req saved $kind keys=${query.split("&").joinToString(",") { it.substringBefore("=") }}")
    }

    /** Open the real tab page when the API path has nothing to give. */
    private fun loginFallback(kind: String) {
        if (loginFeedPath == null) return
        if (lastFeedAt >= loginFeedStartAt) return
        if (kind.isNotEmpty() && warmFeeds[kind]?.isNotEmpty() == true) return
        debug("login feed fallback $kind")
        loginFeedPath = null
        // 朋友 has no usable web feed for most accounts (the page itself answers
        // 2483), so opening it only adds ten seconds of blank screen.
        if (kind == "friend" || loginFeedPageUrl.isEmpty()) return
        main.post { runCatching { webView?.loadUrl(loginFeedPageUrl) } }
    }

    /**
     * Load 关注/朋友 in the background so their tabs open with content instead
     * of a spinner. Runs on the already loaded page, never navigates.
     */
    fun prefetchLoginFeeds() {
        if (!started || searchMode || mineActive || sectionKeyword.isNotEmpty()) return
        val url = webView?.url ?: return
        // Only reuse a feed page; navigating away from 我的/搜索 would be rude.
        val signingPage = url.contains("/jingxuan") || url.contains("recommend=1") ||
            url.contains("/video/")
        if (!signingPage || warmFeeds["follow"] != null) return
        warming = true
        val ep = epoch
        main.postDelayed({
            if (!started) { warming = false; return@postDelayed }
            // 朋友 has no web feed (always 2483), so only 关注 is worth warming.
            if (warmFeeds["follow"] == null) {
                val saved = savedLoginRequest("follow")
                webView?.evaluateJavascript(
                    loginFeedJs(saved?.first ?: FOLLOW_PATH, "follow", ep, true, saved?.second),
                    null
                )
            }
            main.postDelayed({ warming = false }, 12_000)
        }, 1_500)
    }

    private fun handleWarm(body: String, kind: String) {
        val result = FeedParser.parseLoose(body)
        debug("warm $kind sc=${result.statusCode} list=${result.listSize} ok=${result.items.size}")
        if (result.items.isEmpty()) return
        synchronized(warmFeeds) { warmFeeds[kind] = result.items }
        main.post { callback.onWarmFeed(kind, result.items) }
    }

    /** Resolve one shared video by aweme id on the signed-in page. */
    fun loadSharedVideo(awemeId: String) {
        if (awemeId.isBlank()) {
            main.post { callback.onSharedVideo(null, "bad-id") }
            return
        }
        val wv = webView
        if (!started || wv == null) {
            main.post { callback.onSharedVideo(null, "not-ready") }
            return
        }
        val js = DETAIL_JS.replace("__ID__", awemeId)
        main.post { runCatching { wv.evaluateJavascript(js, null) } }
    }

    private fun handleDetail(body: String) {
        if (body.isBlank()) {
            main.post { callback.onSharedVideo(null, "empty") }
            return
        }
        val result = FeedParser.parseLoose(body)
        debug("detail sc=${result.statusCode} ok=${result.items.size} ${result.firstInfo}")
        val item = result.items.firstOrNull()
        main.post {
            if (item == null) callback.onSharedVideo(null, "no-video")
            else callback.onSharedVideo(item, "ok")
        }
    }

    /**
     * 我的: switch the signed-in profile page to 作品/喜欢/收藏. The list the
     * page itself loads is then captured like any other feed.
     */
    fun loadProfileTab(which: String) {
        epoch++
        pageSearch = false
        searchMode = false
        lastKeyword = ""
        sectionKeyword = ""
        sectionKeywords = emptyList()
        capturedPath = null
        capturedQuery = ""
        feedPage = 1
        pageReady = false
        autoFetch = false
        main.post {
            val wv = webView ?: return@post
            if (!(wv.url ?: "").contains("/user/self")) {
                runCatching { wv.loadUrl("https://www.douyin.com/user/self") }
            }
            wv.evaluateJavascript(PROFILE_INFO_JS) { r ->
                debug("mine info $r")
            }
            clickProfileTab(which, 0)
        }
    }

    private fun clickProfileTab(which: String, attempt: Int) {
        main.postDelayed({
            val wv = webView ?: return@postDelayed
            wv.evaluateJavascript(PROFILE_TAB_JS.replace("__T__", which)) { r ->
                debug("mine $which ret=$r url=${wv.url?.take(90)}")
                if (r != null && r.contains("1")) return@evaluateJavascript
                if (attempt < 18) {
                    clickProfileTab(which, attempt + 1)
                } else if (which != "作品") {
                    // Last resort: the profile URL accepts a tab query.
                    val q = if (which == "喜欢") "like" else "favorite"
                    runCatching {
                        wv.loadUrl("https://www.douyin.com/user/self?showTab=$q")
                    }
                }
            }
        }, if (attempt == 0) 1_500 else 800)
    }

    /**
     * Switch the hidden page to another douyin section.
     *
     * [autoFetch] stays true for sections built on the recommendation API and
     * false elsewhere, so the pump never injects recommendations into a page
     * that shows something else.
     */
    fun loadTab(url: String, autoFetch: Boolean) {
        epoch++
        pageSearch = false
        searchMode = false
        mineActive = false
        loginFeedPath = null
        lastKeyword = ""
        this.autoFetch = autoFetch
        fetchEnabled = true
        pageReady = false
        pendingSearchJs = null
        // Each section has its own feed endpoint; the capture must not leak
        // across tabs or 精选 would keep polling 推荐's list.
        capturedPath = null
        capturedQuery = ""
        feedPage = 1
        sectionKeyword = ""
        sectionKeywords = emptyList()
        sectionIndex = 0
        main.post {
            webView?.let {
                runCatching { it.settings.userAgentString = DESKTOP_UA }
                runCatching { it.loadUrl(url) }
            }
        }
    }

    /**
     * Feed a tab from keyword search instead of a page feed.
     *
     * Douyin's web build has no 短剧/放映厅 feed endpoint, and its anonymous
     * recommendation feed hands out one or two videos per call, so those tabs
     * stayed empty or crawled. Search answers ~12 items per call anonymously;
     * the page itself is reused, only the API calls change.
     */
    /**
     * The signature lives in the current page context; pages like 我的 do not
     * initialise `byted_acrawler`, so API calls from there go out unsigned and
     * come back as 2483. Bring the pump back to a feed page before asking.
     */
    private fun ensureSigningPage() {
        main.post {
            val wv = webView ?: return@post
            val u = wv.url ?: return@post
            if (!u.contains("douyin.com")) return@post
            if (u.contains("/jingxuan") || u.contains("recommend=1") || u.contains("/video/")) return@post
            runCatching { wv.loadUrl(HOME_URL) }
            pageReady = false
        }
    }

    fun loadSection(keywords: List<String>, force: Boolean = false) {
        val list = keywords.filter { it.isNotBlank() }
        if (list.isEmpty()) return
        epoch++
        pageSearch = false
        searchMode = false
        lastKeyword = ""
        sectionKeyword = list.first()
        sectionKeywords = list
        sectionIndex = 0
        autoFetch = false
        fetchEnabled = true
        loginFeedPath = null
        pendingSearchJs = null
        capturedPath = null
        capturedQuery = ""
        feedPage = 1
        // A keyword we already fetched this session paints immediately and, if
        // it is only a couple of minutes old, needs no network at all - this is
        // what makes 短剧/放映厅 instant when hopping between tabs.
        val now = System.currentTimeMillis()
        val memo = synchronized(sectionMemo) { sectionMemo[list.first()] }
        if (memo != null && memo.second.isNotEmpty()) {
            val age = now - memo.first
            debug("section memo hit ${list.first()} age=${age / 1000}s n=${memo.second.size}")
            main.post { callback.onSectionFeed(memo.second) }
            if (!force && age < 120_000) {
                // Nothing new to ask for yet; keep the wall quiet.
                fetchEnabled = false
                return
            }
        }
        // First call now instead of waiting for the next poll tick.
        main.post {
            val kw = list.first()
            sectionIndex = 1
            lastSectionKeyword = kw
            runCatching {
                webView?.evaluateJavascript(buildSectionJs(kw, 0, epoch, false), null)
            }
        }
        // Any douyin page can sign the request; only load one if the pump has
        // not navigated anywhere yet.
        if (!pageReady) {
            main.post {
                val wv = webView ?: return@post
                if (wv.url == null) runCatching { wv.loadUrl(HOME_URL) }
            }
        }
        ensureSigningPage()
    }

    // ---------------------------------------------------------------- internals

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView? = try {
        val wv = WebView(context)
        wv.setBackgroundColor(Color.TRANSPARENT)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            // Same value as the proven web mode: requiring a gesture makes the
            // page defer feed/video bootstrapping forever on TV remotes.
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            allowFileAccess = false
            // Images are blocked in shouldInterceptRequest instead: the flag below
            // makes some douyin bundles stall during boot.
            userAgentString = DESKTOP_UA
        }
        wv.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        runCatching { wv.addJavascriptInterface(Bridge(), "dyBridge") }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            wv.settings.offscreenPreRaster = true
        }
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
        }
        wv.webViewClient = PumpClient()
        wv.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                val text = msg.message()
                // CSP warnings are constant noise on douyin, ignore them
                if (msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR &&
                    !text.contains("Content Security Policy") &&
                    !text.contains("chrome-extension://")
                ) {
                    debug("console: ${text.take(60)}")
                }
                return true
            }
        }
        wv
    } catch (t: Throwable) {
        Log.e(TAG, "createWebView failed", t)
        null
    }

    private inner class PumpClient : WebViewClient() {

        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
            debug("open: ${url?.take(70)}")
            // Install the response hook before the page's bundles run: it
            // captures the page's own signed search/profile answers as-is, so
            // nothing has to be re-signed or replayed from native code.
            runCatching { view?.evaluateJavascript(NET_HOOK_JS, null) }
        }

        override fun onPageCommitVisible(view: WebView?, url: String?) {
            // First paint: install again. TV WebViews occasionally lose a
            // script injected in onPageStarted; the hook is idempotent.
            runCatching { view?.evaluateJavascript(NET_HOOK_JS, null) }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            val finalUrl = view?.url.orEmpty()
            debug("loaded: ${finalUrl.take(70)}")
            pageReady = true
            // Some TV WebViews drop a script injected in onPageStarted; the
            // hook is idempotent (it installs itself once).
            runCatching { view?.evaluateJavascript(NET_HOOK_JS, null) }
            pendingSearchJs?.let { js ->
                pendingSearchJs = null
                if (searchMode) runCatching { view?.evaluateJavascript(js, null) }
            }
            // If douyin redirected us somewhere else the feed API will never fire.
            if (finalUrl.isNotEmpty() && !finalUrl.contains("www.douyin.com")) {
                callback.onStatus("页面被重定向到 $finalUrl")
            }
            runCatching {
                view?.evaluateJavascript(
                    "(function(){return document.title+'|'+location.href})()", null
                )
            }
            // Probe what the page really contains: SSR payload presence, video
            // elements and a text preview. This decides where data comes from.
            main.postDelayed({
                runCatching {
                    view?.evaluateJavascript(PROBE_JS) { v ->
                        debug("probe: ${v?.replace("\\n", " ")?.take(230)}")
                    }
                }
            }, 4_000)
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?
        ) {
            if (request?.isForMainFrame == true) {
                debug("error: ${error?.errorCode} ${error?.description}")
            }
        }

        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?
        ): WebResourceResponse? {
            val url = request?.url?.toString() ?: return null
            // The page mints a genuine msToken for every API call; steal it
            // instead of computing one (a random look-alike makes search empty).
            val msAt = url.indexOf("msToken=")
            if (msAt > 0) {
                val token = url.substring(msAt + 8).substringBefore('&')
                if (token.length in 60..400) onRealMsToken(token)
            }
            // Ground truth for the native search: which parameters the official
            // page itself attaches to a search request.
            if (url.contains("/general/search/single", true) ||
                url.contains("/web/search/item", true)
            ) {
                val keys = listOf(
                    "msToken", "webid", "verifyFp", "fp", "uifid",
                    "a_bogus", "X-Bogus", "x-secsdk-web-signature"
                ).filter { url.contains("$it=") }
                debug("pageq " + keys.joinToString(","))
            }
            if (url.contains("private", true) || url.contains("/aweme/post", true)) {
                debug("urlprobe ${url.substringBefore('?')}?${url.substringAfter('?', "").take(0)}")
            }

            if (isMedia(url)) {
                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }

            if (isFeedApi(url)) {
                val warmReq = warming &&
                    (url.contains(FOLLOW_PATH) || url.contains(FRIEND_PATH))
                val activeLoginPath = loginFeedPath
                if (warmReq) {
                    // Prefetch answers arrive over the JS bridge; never let them
                    // leak into the tab the user is looking at.
                } else if (activeLoginPath != null && !url.contains(activeLoginPath)) {
                    // A 关注 answer arriving after the user switched to 朋友 used
                    // to land in the wrong wall; only the active endpoint counts.
                } else if (url.contains("/aweme/v1/web/aweme/post")) {
                    // One-shot author list: the injected JS returns the body
                    // over the bridge, so only take it as a tab source when no
                    // author request is running (the user page opened by hand).
                    // While the profile fallback is loading, never replay it:
                    // the page's own (correctly signed) response is mirrored by
                    // NET_HOOK_JS, and an empty replay used to arrive first and
                    // cancel the request before the real body did.
                    if (authorFallback) debug("author page post")
                    else if (!authorActive) captureFeedRequest(url)
                } else {
                    captureFeedRequest(url)
                    fetchFeed(url, request.requestHeaders ?: emptyMap())
                }
            } else if (pageSearch && url.contains("douyin.com") &&
                (url.contains("/aweme/v1/web/general/search/single/") ||
                    url.contains("/aweme/v1/web/search/item/"))) {
                // The search page's own signed request: harvest the body and
                // let the page render normally.
                fetchSearch(url, request.requestHeaders ?: emptyMap())
            } else if (url.contains(".js") &&
                (url.contains("webmssdk") || url.contains("/sdk/"))) {
                // Diagnostics only: is the signing sdk even requested/loaded?
                debug("sdk-js ${runCatching { URL(url).path }.getOrDefault("?")}")
            } else if (url.contains("douyin.com") && url.contains("/aweme/v1/web/")) {
                val now = System.currentTimeMillis()
                if (now - lastApiLogAt > 800) {
                    lastApiLogAt = now
                    debug("api ${runCatching { URL(url).path }.getOrDefault("?")}")
                }
            }
            return null
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            Log.e(TAG, "render process gone, didCrash=${detail?.didCrash()}")
            callback.onFatal("WebView 内核已崩溃，请重启应用")
            return true
        }
    }

    private fun isFeedApi(url: String): Boolean =
        url.contains("douyin.com") && FEED_PATHS.any { url.contains(it) }

    /**
     * Remember the feed endpoint the current page uses, without the signature
     * and paging params (they are regenerated on every replay).
     */
    private fun captureFeedRequest(url: String) {
        runCatching {
            val u = URL(url)
            val path = u.path ?: return
            val params = (u.query ?: "").split("&").filter { kv ->
                val key = kv.substringBefore("=")
                kv.isNotBlank() &&
                    key != "X-Bogus" && key != "a_bogus" &&
                    key != "refresh_index" && key != "msToken"
            }
            val query = params.joinToString("&")
            // Our own replays are intercepted too; re-capturing them would
            // reset the paging index and pin every tab to its first page.
            if (path == capturedPath && query == capturedQuery) return
            capturedPath = path
            capturedQuery = query
            feedPage = 1
            rememberLoginRequest(path, query)
            debug("capture $path params=${params.size}")
        }
    }

    /** Same request the page just made, re-signed, with the paging index bumped. */
    private fun buildFeedJs(index: Int): String {
        val path = capturedPath ?: return FETCH_JS
        val query = capturedQuery.replace("\\", "\\\\").replace("'", "\\'")
        return """
            (function(){
              if (window.__dyF$index) return 'busy';
              window.__dyF$index = true;
              try {
                var q = '$path' + '?$query' + '&refresh_index=$index';
                var ms = '';
                try {
                  var m = String(document.cookie || '').match(/(?:^|;\s*)msToken=([^;]+)/);
                  if (m) ms = m[1];
                } catch (e) {}
                if (ms) q += '&msToken=' + ms;
                var s = '';
                try {
                  var o = window.byted_acrawler.frontierSign({'X-Bogus': q});
                  s = (o && o['X-Bogus']) || '';
                } catch (e) {}
                var u = 'https://www.douyin.com' + q + (s ? '&X-Bogus=' + s : '');
                fetch(u, {credentials: 'include'})
                  .then(function(r){ return r.text(); })
                  .then(function(t){
                    window.__dyF$index = false;
                    dyBridge.log('replay idx=$index len=' + t.length);
                    dyBridge.postFeed(t);
                  })
                  .catch(function(){ window.__dyF$index = false; });
              } catch (e) { window.__dyF$index = false; }
              return 'ok';
            })();
        """.trimIndent()
    }

    private fun isMedia(url: String): Boolean {
        if (url.contains("/video/tos/")) return true
        return MEDIA_HOSTS.any { url.contains(it) }
    }

    /** The recommendation request, tagged with the tab epoch it belongs to. */
    private fun buildFetchJs(): String = FETCH_JS.replace("__EP__", epoch.toString())

    /**
     * Signed 关注/朋友 request from the current page. [warm] routes the answer to
     * the prefetch cache instead of the visible wall.
     */
    private fun loginFeedJs(
        path: String,
        kind: String,
        ep: Int,
        warm: Boolean,
        query: String? = null
    ): String {
        val post = if (warm) "dyBridge.postWarm(t, '$kind', $ep)" else "dyBridge.postFeed(t, $ep)"
        val q = query?.replace("\\", "\\\\")?.replace("'", "\\'")
        val queryJs = if (q.isNullOrEmpty()) {
            """
                var p = ['device_platform=webapp','aid=6383','channel=channel_pc_web',
                         'count=20','max_cursor=0','min_cursor=0','refresh_index=1',
                         'cookie_enabled=true','platform=PC','browser_language=zh-CN',
                         'browser_platform=Win32','browser_name=Chrome',
                         'browser_version=131.0.0.0','browser_online=true',
                         'engine_name=Blink','engine_version=131.0.0.0',
                         'os_name=Windows','os_version=10','cpu_core_num=4',
                         'device_memory=8','screen_width=1920','screen_height=1080'];
                var q = '$path' + '?' + p.join('&');
            """
        } else {
            "var q = '$path' + '?$q';"
        }
        return """
            (function(){
              try {
                $queryJs
                var ms = '';
                try {
                  var m = String(document.cookie || '').match(/(?:^|;\s*)msToken=([^;]+)/);
                  if (m) ms = m[1];
                } catch (e) {}
                if (ms) q += '&msToken=' + ms;
                var s = '';
                try {
                  var o = window.byted_acrawler.frontierSign({'X-Bogus': q});
                  s = (o && o['X-Bogus']) || '';
                } catch (e) {}
                var u = 'https://www.douyin.com' + q + (s ? '&X-Bogus=' + s : '');
                fetch(u, {credentials: 'include'})
                  .then(function(r){ return r.text(); })
                  .then(function(t){
                    dyBridge.log('$kind len=' + t.length + ' xb=' + (s ? 1 : 0));
                    $post;
                  })
                  .catch(function(e){ dyBridge.log('$kind-err ' + e.message); });
                return 'go';
              } catch (e) { return 'err:' + e.message; }
            })();
        """.trimIndent()
    }

    /** One page of keyword search, used as the feed source of section tabs. */
    private fun buildSectionJs(keyword: String, offset: Int, ep: Int, warm: Boolean = false): String {
        val kw = runCatching {
            java.net.URLEncoder.encode(keyword, "UTF-8")
        }.getOrDefault(keyword)
        val post = if (warm) "dyBridge.postSectionWarm(t, $ep)" else "dyBridge.postSection(t, $ep)"
        return """
            (function(){
              if (window.__dySec$offset) return 'busy';
              window.__dySec$offset = true;
              try {
                var base = ['device_platform=webapp','aid=6383','channel=channel_pc_web',
                            'pc_client_type=1','version_code=170400','version_name=17.4.0',
                            'cookie_enabled=true','platform=PC','browser_language=zh-CN',
                            'browser_platform=Win32','browser_name=Chrome',
                            'browser_version=131.0.0.0','browser_online=true',
                            'engine_name=Blink','engine_version=131.0.0.0',
                            'os_name=Windows','os_version=10','cpu_core_num=4',
                            'device_memory=8','screen_width=1920','screen_height=1080'].join('&');
                var ms = '';
                try {
                  var m = String(document.cookie || '').match(/(?:^|;\s*)msToken=([^;]+)/);
                  if (m) ms = '&msToken=' + m[1];
                } catch (e) {}
                var q = '/aweme/v1/web/general/search/single/?keyword=$kw' +
                    '&search_channel=aweme_general&enable_history=1&search_source=normal_search' +
                    '&query_correct_type=1&is_filter_search=0&from_group_id=&offset=$offset&count=12' +
                    '&need_filter_settings=0&list_type=single&' + base + ms;
                var s = '';
                try {
                  var o = window.byted_acrawler.frontierSign({'X-Bogus': q});
                  s = (o && o['X-Bogus']) || '';
                } catch (e) {}
                var u = 'https://www.douyin.com' + q + (s ? '&X-Bogus=' + s : '');
                fetch(u, {credentials: 'include'})
                  .then(function(r){ return r.text(); })
                  .then(function(t){
                    window.__dySec$offset = false;
                    dyBridge.log('section off=$offset len=' + t.length);
                    $post;
                  })
                  .catch(function(){ window.__dySec$offset = false; });
              } catch (e) { window.__dySec$offset = false; }
              return 'ok';
            })();
        """.trimIndent()
    }

    /**
     * Re-issue the signed request from native code so we can read the body.
     *
     * Every header the page used is forwarded verbatim (UA, sec-ch-ua, Referer,
     * ...). Douyin validates the signature together with several of them, so
     * changing any of them makes the API answer an empty payload.
     */
    private fun fetchFeed(url: String, headers: Map<String, String>) {
        val now = System.currentTimeMillis()
        if (now - lastCaptureAt < CAPTURE_THROTTLE_MS) return
        lastCaptureAt = now
        val ep = epoch

        Thread {
            val startedAt = System.currentTimeMillis()
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10_000
                    readTimeout = 12_000
                    instanceFollowRedirects = true
                    for ((k, v) in headers) {
                        when (k.lowercase()) {
                            "host", "connection", "content-length", "accept-encoding", "cookie" -> Unit
                            else -> runCatching { setRequestProperty(k, v) }
                        }
                    }
                    setRequestProperty("Accept-Encoding", "gzip")
                    val cookie = CookieManager.getInstance().getCookie(ORIGIN)
                    if (!cookie.isNullOrEmpty()) setRequestProperty("Cookie", cookie)
                }

                val code = conn.responseCode
                val ct = conn.contentType?.substringBefore(';') ?: "-"
                val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.use { it.readBytes() } ?: ByteArray(0)
                conn.disconnect()

                val body = decode(raw)
                val b0 = body.trimStart().take(1).ifEmpty { "-" }
                val path = runCatching { URL(url).path }.getOrDefault("-")
                val ck = CookieManager.getInstance().getCookie(ORIGIN).orEmpty()
                val ckFlag = buildString {
                    append(if (ck.contains("sessionid=")) "S" else "-")
                    append(if (ck.contains("ttwid=")) "T" else "-")
                    append(if (ck.contains("msToken=")) "M" else "-")
                }
                debug(
                    "feed $code $path ct=$ct b0=$b0 ck=$ckFlag " +
                        "${System.currentTimeMillis() - startedAt}ms"
                )
                handleBody(body, "native", ep)
            } catch (t: Throwable) {
                debug("feed fail: ${t.javaClass.simpleName} ${t.message?.take(50)}")
            }
        }.apply { isDaemon = true }.start()
    }

    /** Harvest one signed search response produced by the search page. */
    private fun fetchSearch(url: String, headers: Map<String, String>) {
        Thread {
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10_000
                    readTimeout = 12_000
                    for ((k, v) in headers) {
                        when (k.lowercase()) {
                            "host", "connection", "content-length", "accept-encoding", "cookie" -> Unit
                            else -> runCatching { setRequestProperty(k, v) }
                        }
                    }
                    setRequestProperty("Accept-Encoding", "gzip")
                    val cookie = CookieManager.getInstance().getCookie(ORIGIN)
                    if (!cookie.isNullOrEmpty()) setRequestProperty("Cookie", cookie)
                }
                val code = conn.responseCode
                val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.use { it.readBytes() } ?: ByteArray(0)
                conn.disconnect()
                val body = decode(raw)
                debug("search-page $code len=${body.length}")
                if (body.isNotEmpty()) handleSearch(body)
            } catch (t: Throwable) {
                debug("search-page fail: ${t.javaClass.simpleName}")
            }
        }.apply { isDaemon = true }.start()
    }

    /** JS bridge used by [FETCH_JS] to hand the response back to native code. */
    inner class Bridge {
        @android.webkit.JavascriptInterface
        fun log(msg: String) = debug("js: ${msg.take(60)}")

        @android.webkit.JavascriptInterface
        fun postFeed(json: String, ep: Int) {
            Thread { handleBody(json, "page", ep) }.apply { isDaemon = true }.start()
        }

        @android.webkit.JavascriptInterface
        fun postSearch(json: String) {
            Thread { handleSearch(json) }.apply { isDaemon = true }.start()
        }

        @android.webkit.JavascriptInterface
        fun postUsers(json: String) {
            Thread { handleSearchUsers(json) }.apply { isDaemon = true }.start()
        }

        @android.webkit.JavascriptInterface
        fun postMine(json: String, gen: Int) {
            Thread { handleMine(json, gen) }.apply { isDaemon = true }.start()
        }

        @android.webkit.JavascriptInterface
        fun postWarm(json: String, kind: String, ep: Int) {
            Thread { handleWarm(json, kind) }.apply { isDaemon = true }.start()
        }

        @android.webkit.JavascriptInterface
        fun postDetail(json: String) {
            Thread { handleDetail(json) }.apply { isDaemon = true }.start()
        }

        @android.webkit.JavascriptInterface
        fun postSection(json: String, ep: Int) {
            Thread { handleSection(json, ep, false) }.apply { isDaemon = true }.start()
        }

        @android.webkit.JavascriptInterface
        fun postSectionWarm(json: String, ep: Int) {
            Thread { handleSection(json, ep, true) }.apply { isDaemon = true }.start()
        }

        @android.webkit.JavascriptInterface
        fun postAuthor(json: String) {
            Thread { handleAuthor(json) }.apply { isDaemon = true }.start()
        }

        /** Real msToken minted inside the page by the bundled mssdk client. */
        @android.webkit.JavascriptInterface
        fun postMsToken(token: String) {
            if (token.isEmpty()) {
                debug("msToken fail")
                return
            }
            onRealMsToken(token)
        }
    }

    /**
     * A genuine msToken, harvested either from the page's own requests or from
     * the mssdk client. It is stored as a cookie and used by every native call.
     */
    private fun onRealMsToken(token: String) {
        if (token.isEmpty() || token == lastMsToken) return
        lastMsToken = token
        main.post {
            CookieManager.getInstance().setCookie(
                ORIGIN, "msToken=$token; path=/; max-age=86400"
            )
            CookieManager.getInstance().flush()
            debug("msToken real ${token.length}")
            if (searchMode && !searchAnswered && lastSearchEncoded.isNotEmpty()) {
                nativeSearch(searchEpoch, lastSearchEncoded)
            }
        }
    }

    /**
     * Instant keyword search: the hidden page is already loaded, so only the
     * signed request is on the critical path - no Activity, no page load.
     */
    fun searchNow(raw: String) {
        val kw = raw.trim()
        if (kw.isEmpty()) return
        searchKeyword = kw
        lastKeyword = kw
        searchEpoch++
        mineActive = false
        val ep = searchEpoch
        searchMode = true
        searchAnswered = false
        searchNeedsLogin = false
        pageSearch = false
        sectionKeyword = ""
        ensureSigningPage()
        // A hidden page never gets a real msToken; mint one from mssdk instead
        // of planting a random look-alike (which makes search return no data).
        // msToken comes from the page's own signed requests (see onRealMsToken).
        val encoded = runCatching { URLEncoder.encode(kw, "UTF-8") }.getOrDefault(kw)
        // Native path: sign with the bundled pure implementation and fetch with
        // a plain HTTP request. No page SDK, no fingerprint collection, so the
        // whole search costs milliseconds of CPU no matter how slow the TV is.
        nativeSearch(ep, encoded)
        main.postDelayed({
            if (ep == searchEpoch && !searchAnswered) nativeSearch(ep, encoded)
        }, 1_800)
        main.postDelayed({
            if (ep == searchEpoch && !searchAnswered) nativeSearch(ep, encoded)
        }, 5_000)
        main.postDelayed({ if (ep == searchEpoch) searchMode = false }, 20_000)
    }

    private fun nativeSearch(ep: Int, encoded: String) {
        lastSearchEncoded = encoded
        // 搜索已不依赖隐藏页/签名：纯 GET 即可。这里故意不检查 webView——
        // 电视上 WebView 创建失败（renderer 崩溃/内核缺省）时，搜索仍然要能出结果。
        searchCandidate(ep, encoded, 0)
    }

    /**
     * Search endpoint variants, tried in order. douyin keeps several generations
     * alive and an account may be served by any of them; `general/search/single`
     * answering `data: []` does not mean the others will.
     */
    private val SEARCH_TARGETS = listOf(
        Triple("/aweme/v1/web/general/search/single/", "aweme_general", true),
        Triple("/aweme/v1/web/general/search/single/", "aweme_video_web", true),
        Triple("/aweme/v1/web/search/item/", "aweme_video_web", false)
    )

    private fun searchCandidate(
        ep: Int,
        encoded: String,
        idx: Int
    ) {
        if (ep != searchEpoch) return
        if (idx >= SEARCH_TARGETS.size) {
            debug("search all empty")
            // Nothing on any endpoint: let the search page issue the request and
            // harvest its answer instead.
            if (!searchNeedsLogin) pageSearchFallback(encoded)
            return
        }
        val (path, channel, single) = SEARCH_TARGETS[idx]
        // 实测结论：登录态下搜索接口不校验签名。带我们自算的 a_bogus 会被判定
        // 为无效签名 → status 0 + 空列表（730 字节）；完全不带签名、同一 Cookie
        // 直接返回 10~20 条。所以这里发纯 GET，不再做任何签名。
        val q = "keyword=$encoded&search_channel=$channel&enable_history=1" +
            "&search_source=normal_search&query_correct_type=1&is_filter_search=0" +
            "&from_group_id=&disable_rs=0&offset=0&count=20&need_filter_settings=0" +
            (if (single) "&list_type=single" else "") +
            "&device_platform=webapp&aid=6383&channel=channel_pc_web&pc_client_type=1" +
            "&version_code=170400&version_name=17.4.0&cookie_enabled=true&platform=PC" +
            "&browser_language=zh-CN&browser_platform=Win32&browser_name=Chrome" +
            "&browser_version=131.0.0.0&browser_online=true&engine_name=Blink" +
            "&engine_version=131.0.0.0&os_name=Windows&os_version=10&cpu_core_num=8" +
            "&device_memory=8&screen_width=800&screen_height=600" +
            "&downlink=10&effective_type=4g&round_trip_time=150"
        val url = "https://www.douyin.com$path?" + q
        debug("search req $channel")
        NativeApi.get(url) { body ->
            if (ep != searchEpoch) return@get
            val parsed = if (body.isNullOrEmpty()) null else FeedParser.parseSearch(body)
            val n = parsed?.items?.size ?: 0
            debug("search $channel n=$n sc=${parsed?.statusCode ?: -1}")
            if (n > 0) {
                handleSearch(body!!)
            } else if (parsed != null && parsed.statusCode == 2483) {
                // 搜索整体在登录之后：未登录/登录态失效时换端点、换签名都一样。
                searchNeedsLogin = true
                debug("search 2483 login")
                callback.onSearchBlocked()
            } else {
                searchCandidate(ep, encoded, idx + 1)
            }
        }
    }

    /**
     * Fallback search: open the real search page in the hidden WebView and let
     * douyin's own SDK sign/paginate the request. [NET_HOOK_JS] mirrors the
     * answer over the bridge, and [shouldInterceptRequest] replays the URL as a
     * second chance when the page fires before the hook is installed.
     */
    private fun pageSearchFallback(encoded: String) {
        if (pageSearch) return
        pageSearch = true
        pendingSearchKeyword = encoded
        pendingSearchJs = null
        debug("search page fallback")
        main.post { runCatching { webView?.settings?.userAgentString = MOBILE_UA } }
        tryOpenSearchPage(0)
    }

    /**
     * Ask the SPA to change route in place. A real navigation would reload the
     * whole document (challenge + several MB of bundles) which is what took
     * minutes on TVs; pushState reuses the page whose SDK is already warm.
     */
    private fun routePage(path: String) {
        val safe = path.replace("\\", "\\\\").replace("'", "\\'")
        val js = """
            (function(){
              try {
                var p = '$safe';
                try { history.pushState({}, '', p); } catch (e) {}
                try {
                  window.dispatchEvent(new PopStateEvent('popstate', {state: history.state}));
                } catch (e) {}
                try {
                  var a = document.querySelector('a[href="' + p + '"]');
                  if (a) a.click();
                } catch (e) {}
                return 'ok:' + location.pathname;
              } catch (e) { return 'err:' + e.message; }
            })();
        """
        main.post {
            runCatching {
                webView?.evaluateJavascript(js) { r -> debug("route $r") }
            }
        }
    }

    /** Full document navigation; only used when in-page routing produced nothing. */
    private fun loadPage(url: String) {
        main.post {
            val wv = webView ?: return@post
            runCatching { wv.settings.userAgentString = DESKTOP_UA }
            runCatching { wv.loadUrl(url) }
        }
    }

    /** Send one signed search request from inside the hidden page. */
    private fun fireSearchJs(ep: Int, encoded: String, forceX: Boolean) {
        if (ep != searchEpoch) return
        main.post {
            val wv = webView ?: return@post
            runCatching {
                wv.evaluateJavascript(buildSearchJs(encoded, forceX)) { r ->
                    debug("sq x=$forceX ret=$r")
                }
            }
        }
    }

    /**
     * Search request built for the live page. Signing happens at fetch time so
     * the signature covers exactly the query string being sent.
     */
    private fun buildSearchJs(encoded: String, forceX: Boolean): String = """
        (function(){
          try {
            $SIGN_HELPERS_JS
            var base = 'keyword=$encoded&search_channel=aweme_general&enable_history=1' +
              '&search_source=normal_search&query_correct_type=1&is_filter_search=0' +
              '&from_group_id=&offset=0&count=12&need_filter_settings=0&list_type=single' +
              '&device_platform=webapp&aid=6383&channel=channel_pc_web&pc_client_type=1' +
              '&version_code=170400&version_name=17.4.0&cookie_enabled=true&platform=PC' +
              '&browser_language=zh-CN&browser_platform=Win32&browser_name=Chrome' +
              '&browser_version=131.0.0.0&browser_online=true&engine_name=Blink' +
              '&engine_version=131.0.0.0&os_name=Windows&os_version=10&cpu_core_num=4' +
              '&device_memory=8&screen_width=1920&screen_height=1080';
            var ms = dyMs();
            var q = base + (ms ? '&msToken=' + ms : '');
            var sig = ${if (forceX) "dySignX(q)" else "dySign(q)"};
            var url = 'https://www.douyin.com/aweme/v1/web/general/search/single/?' + q + sig;
            fetch(url, {credentials: 'include'})
              .then(function(r){ return r.text(); })
              .then(function(t){
                try {
                  dyBridge.log('sq len=' + t.length + ' x=' + (${if (forceX) 1 else 0}));
                } catch (e) {}
                dyBridge.postSearch(t);
                dyBridge.postUsers(t);
              })
              .catch(function(e){ try { dyBridge.log('sq err ' + e.message); } catch (_){} });
            return 'sent';
          } catch (e) { return 'err:' + e.message; }
        })();
    """

    /** Wait for the page's signer, then run [action]; gives up after ~6 s. */
    private fun pollSigner(ep: Int, poll: Int, action: () -> Unit) {
        main.post {
            if (ep != searchEpoch) return@post
            val wv = webView ?: return@post
            wv.evaluateJavascript(SIGNER_READY_JS) { ready ->
                if (ep != searchEpoch) return@evaluateJavascript
                if (ready != null && ready.contains("1")) {
                    action()
                } else if (poll < 24) {
                    main.postDelayed({ pollSigner(ep, poll + 1, action) }, 250)
                } else {
                    action()
                }
            }
        }
    }

    /** Author profile: replace the result grid with this author's posts. */
    fun loadAuthor(secUid: String) {
        if (secUid.isEmpty()) return
        mineActive = false
        lastAuthorSecUid = secUid
        authorAttempt = 0
        authorEpoch++
        authorActive = true
        authorFallback = false
        authorFallbackUsed = false
        // Pages like 我的 never initialise the request signer.
        ensureSigningPage()
        // Anonymous requests without msToken are treated as bots.
        val cookie = CookieManager.getInstance().getCookie(ORIGIN).orEmpty()
        // msToken comes from the page's own signed requests (see onRealMsToken).
        requestAuthorPosts(secUid, 0)
    }

    /**
     * Native author load: sign `a_bogus` + secsdk locally, fetch over plain
     * HTTP. `UIFID_TEMP` is minted by the first API answer of the session, so
     * one signed feed call is made only when the cookie is missing.
     */
    private fun requestAuthorPosts(secUid: String, poll: Int) {
        val ep = authorEpoch
        // 先挂超时再检查 WebView：电视上 WebView 创建失败时，原来的写法会直接
        // return，连超时都没挂，界面永远停在“正在获取作品…”。
        main.postDelayed({
            if (ep == authorEpoch && authorActive) {
                debug("author timeout")
                authorActive = false
                main.post { callback.onAuthorFeed(emptyList()) }
            }
        }, 25_000)
        if (webView == null) {
            debug("author no webview")
            authorActive = false
            main.post { callback.onAuthorFeed(emptyList()) }
            return
        }
        ensureUifid {
            if (ep != authorEpoch || !authorActive) return@ensureUifid
            nativeAuthor(secUid, ep)
            main.postDelayed({
                if (ep == authorEpoch && authorActive) nativeAuthor(secUid, ep)
            }, 1_500)
        }
    }

    private fun ensureUifid(after: () -> Unit) {
        if (Bogus.cookie("UIFID_TEMP").isNotEmpty() || Bogus.cookie("UIFID").isNotEmpty()) {
            after()
            return
        }
        val wv = webView
        if (wv == null) {
            after()
            return
        }
        val q = COMMON_QUERY + "&count=8"
        Bogus.sign(wv, q) { sig ->
            if (sig.isNullOrEmpty()) {
                after()
                return@sign
            }
            debug("uifid bootstrap")
            NativeApi.get(
                "https://www.douyin.com/aweme/v1/web/tab/feed/?" + q +
                    "&a_bogus=" + Bogus.encode(sig)
            ) { after() }
        }
    }

    private fun nativeAuthor(secUid: String, ep: Int) {
        val wv = webView ?: return
        val q = COMMON_QUERY +
            "&sec_user_id=$secUid&max_cursor=0&count=12" +
            "&publish_video_strategy_type=2&locate_query=false&need_time_list=1" +
            "&time_list_query=0&cut_version=1"
        Bogus.sign(wv, q) { sig ->
            if (ep != authorEpoch || !authorActive) return@sign
            if (sig.isNullOrEmpty()) {
                debug("author sign fail")
                return@sign
            }
            val url = "https://www.douyin.com/aweme/v1/web/aweme/post/?" +
                q + "&a_bogus=" + Bogus.encode(sig)
            val uifid = Bogus.cookie("UIFID_TEMP").ifEmpty { Bogus.cookie("UIFID") }
            if (uifid.isEmpty()) {
                debug("author no uifid")
                fetchAuthor(ep, url)
                return@sign
            }
            Bogus.signUrl(wv, url, uifid) { signed ->
                if (ep != authorEpoch) return@signUrl
                fetchAuthor(ep, signed ?: url)
            }
        }
    }

    private fun fetchAuthor(ep: Int, url: String) {
        debug("author native")
        NativeApi.get(url) { body ->
            if (ep != authorEpoch) return@get
            if (body.isNullOrEmpty()) {
                debug("author empty body")
            } else {
                handleAuthor(body)
            }
        }
    }

    private fun handleAuthor(body: String) {
        val result = if (body.isEmpty()) {
            ParseResult(emptyList(), -1, 0, 0, "empty")
        } else {
            FeedParser.parseSearch(body)
        }
        debug("author sc=${result.statusCode} n=${result.listSize} ok=${result.items.size}")
        if (result.items.isEmpty()) {
            // Never fail on a fast empty reply: the a_bogus request may still
            // be running (it is slow on TV CPUs) and the 36 s timeout is the
            // only thing allowed to end the wait.
            return
        }
        authorActive = false
        authorFallback = false
        main.post { callback.onAuthorFeed(result.items) }
    }

    /**
     * Plan A: never navigate the hidden page to /user/. That full-document load
     * re-runs douyin's challenge + reload chain, which is exactly what timed
     * out on TVs. Report empty and let the UI offer a retry instead.
     */
    private fun startAuthorPageFallback(secUid: String) {
        debug("author no-result")
        authorActive = false
        authorFallback = false
        main.post { callback.onAuthorFeed(emptyList()) }
    }

    /** Replay one profile request the author page just made, signed on-page. */
    private fun fetchAuthorUrl(rawUrl: String) {
        val u = runCatching { URL(rawUrl) }.getOrNull() ?: return
        val path = u.path ?: return
        val query = (u.query ?: "").split("&")
            .filter { kv ->
                kv.isNotBlank() &&
                    !kv.startsWith("X-Bogus") &&
                    !kv.startsWith("a_bogus") &&
                    !kv.startsWith("msToken")
            }
            .joinToString("&")
        val q = (path + "?" + query).replace("\\", "\\\\").replace("'", "\\'")
        val js = """
            (function(){
              if (window.__dyAuthor) return 'busy';
              window.__dyAuthor = true;
              try {
                var q = '$q';
                var ms = '';
                try {
                  var m = String(document.cookie || '').match(/(?:^|;\s*)msToken=([^;]+)/);
                  if (m) ms = m[1];
                } catch (e) {}
                if (ms) q += '&msToken=' + ms;
                var s = '';
                try {
                  var o = window.byted_acrawler.frontierSign({'X-Bogus': q});
                  s = (o && o['X-Bogus']) || '';
                } catch (e) {}
                var u = 'https://www.douyin.com' + q + (s ? '&X-Bogus=' + s : '');
                fetch(u, {credentials: 'include'})
                  .then(function(r){ return r.text(); })
                  .then(function(t){
                    window.__dyAuthor = false;
                    dyBridge.log('author-page len=' + t.length);
                    dyBridge.postAuthor(t);
                  })
                  .catch(function(){ window.__dyAuthor = false; });
                return 'ok';
              } catch (e) { window.__dyAuthor = false; return 'err'; }
            })();
        """.trimIndent()
        main.post { runCatching { webView?.evaluateJavascript(js, null) } }
    }

    private fun handleSection(body: String, ep: Int, warm: Boolean) {
        if (warm) {
            // Background warm-up: file the answer for later, never paint now.
            val result = if (body.isEmpty()) return else FeedParser.parseSearch(body)
            debug("warm section n=${result.listSize} ok=${result.items.size} kw=$lastSectionKeyword")
            if (result.items.isNotEmpty() && lastSectionKeyword.isNotEmpty()) {
                rememberSection(lastSectionKeyword, result.items)
            }
            return
        }
        if (sectionKeyword.isEmpty() || ep != epoch) return
        val result = if (body.isEmpty()) {
            ParseResult(emptyList(), -1, 0, 0, "empty")
        } else {
            FeedParser.parseSearch(body)
        }
        debug("section sc=${result.statusCode} n=${result.listSize} ok=${result.items.size}")
        // 2483 = "请先登录" - retrying is pointless, tell the UI right away so
        // it can fall back instead of showing a blank wall for ages.
        if (result.statusCode == 2483) {
            main.post { callback.onSectionBlocked() }
            return
        }
        if (result.items.isEmpty()) return
        lastFeedAt = System.currentTimeMillis()
        warnShown = false
        if (lastSectionKeyword.isNotEmpty()) rememberSection(lastSectionKeyword, result.items)
        main.post { callback.onSectionFeed(result.items) }
    }

    /** Keep the newest answer per keyword; a revisit then paints immediately. */
    private fun rememberSection(keyword: String, items: List<FeedItem>) {
        synchronized(sectionMemo) {
            val old = sectionMemo[keyword]?.second.orEmpty()
            val ids = HashSet<String>()
            val merged = ArrayList<FeedItem>(old.size + items.size)
            for (it in old + items) if (ids.add(it.id)) merged.add(it)
            sectionMemo[keyword] = System.currentTimeMillis() to merged.take(240)
        }
    }

    private fun handleSearch(body: String) {
        val kw = searchKeyword.ifEmpty { lastKeyword }
        val result = if (body.isEmpty()) {
            ParseResult(emptyList(), -1, 0, 0, "empty")
        } else {
            FeedParser.parseSearch(body)
        }
        debug("search sc=${result.statusCode} n=${result.listSize} ok=${result.items.size}")
        if (result.statusCode == 2483) {
            searchNeedsLogin = true
            callback.onSearchBlocked()
            return
        }
        // Only a real answer counts. Marking an empty/2483 reply as "answered"
        // used to cancel the page-level fallbacks, so a refused signed call
        // looked like "search returns nothing" forever.
        if (result.items.isNotEmpty()) {
            searchAnswered = true
            main.post { callback.onSearchResult(kw, result.items) }
            // Video rows carry their creator; without this the author card can
            // miss the actual owner (it may rank below fan accounts).
            val owners = extractAuthors(body)
            if (owners.isNotEmpty()) main.post { callback.onSearchAuthors(kw, owners) }
        }
    }

    /** Author cards are posted by the search JS itself, ahead of the videos. */
    private fun handleSearchUsers(body: String) {
        val kw = searchKeyword.ifEmpty { lastKeyword }
        val authors = extractAuthors(body)
        if (authors.isEmpty()) return
        debug("search authors=${authors.size}")
        main.post { callback.onSearchAuthors(kw, authors) }
    }

    /** Walk the payload for user objects (channels nest them differently). */
    private fun extractAuthors(body: String): List<AuthorHit> {
        if (body.length < 100) return emptyList()
        val out = LinkedHashMap<String, AuthorHit>()
        fun walk(node: Any?) {
            when (node) {
                is org.json.JSONObject -> {
                    val uid = node.optString("sec_uid")
                    val nick = node.optString("nickname")
                    if (uid.length > 20 && nick.isNotEmpty() && !out.containsKey(uid)) {
                        out[uid] = AuthorHit(
                            nick,
                            uid,
                            node.optLong("follower_count", 0L),
                            node.optString("avatar_thumb", "")
                        )
                    }
                    val it = node.keys()
                    while (it.hasNext()) walk(node.opt(it.next()))
                }
                is org.json.JSONArray -> for (i in 0 until node.length()) walk(node.opt(i))
            }
        }
        runCatching { walk(org.json.JSONObject(body)) }
        return out.values.take(12)
    }

    /** sec_uid of the authors matched by the search body, if any. */
    private fun handleUserList(body: String) {
        if (body.length < 200) return
        // User hits are nested differently per channel (user_list / data[].user_info
        // / data[].user_list), so pull the ids straight out of the payload.
        val users = ArrayList<String>()
        val re = Regex("\"sec_uid\"\\s*:\\s*\"([^\"]{20,})\"")
        for (m in re.findAll(body)) {
            val uid = m.groupValues[1]
            if (uid !in users) users.add(uid)
            if (users.size >= 2) break
        }
        if (users.isEmpty()) return
        debug("search users=${users.size}")
        main.post {
            val wv = webView ?: return@post
            for (u in users) {
                runCatching { wv.evaluateJavascript(buildUserPostsJs(u, false), null) }
            }
        }
    }

    /** Latest posts of one author, answered into the same results list. */
    private fun buildUserPostsJs(secUid: String, forceX: Boolean = false): String = """
        (function(){
          try {
            $SIGN_HELPERS_JS
            var q = '/aweme/v1/web/aweme/post/?device_platform=webapp&aid=6383' +
              '&channel=channel_pc_web&sec_user_id=$secUid&max_cursor=0&count=12' +
              '&locate_query=false&show_live_replay_strategy=1&need_time_list=1' +
              '&time_list_query=0&whale_cut_token=&cut_version=1' +
              '&publish_video_strategy_type=2&version_code=170400&version_name=17.4.0' +
              '&cookie_enabled=true&platform=PC&browser_language=zh-CN' +
              '&browser_platform=Win32&browser_name=Chrome&browser_version=131.0.0.0' +
              '&browser_online=true&engine_name=Blink&engine_version=131.0.0.0' +
              '&os_name=Windows&os_version=10&cpu_core_num=4&device_memory=8' +
              '&screen_width=1920&screen_height=1080';
            var ms = dyMs();
            var full = q + (ms ? '&msToken=' + ms : '');
            var sig = ${if (forceX) "dySignX(full)" else "dySign(full)"};
            var u = 'https://www.douyin.com' + full + sig;
            fetch(u, {credentials: 'include'})
              .then(function(r){ return r.text(); })
              .then(function(t){
                dyBridge.log('user-post len=' + t.length + ' x=' + (${if (forceX) 1 else 0}));
                dyBridge.postAuthor(t);
              })
              .catch(function(e){ dyBridge.log('user-post-err ' + e.message); });
          } catch (e) { dyBridge.log('user-post-ex ' + e.message); }
          return 'ok';
        })();
    """

    private fun handleBody(body: String, source: String, ep: Int = epoch) {
        // Keyword sections must not be polluted by the page's own feed, and a
        // response from the previous tab is dropped by the epoch check.
        if (searchMode || sectionKeyword.isNotEmpty() || mineActive || ep != epoch) return
        val result = if (body.isEmpty()) {
            ParseResult(emptyList(), -1, 0, 0, "empty")
        } else if (loginFeedPath != null) {
            // 关注/朋友 payloads vary; locate the aweme objects whatever the wrap.
            FeedParser.parseLoose(body)
        } else {
            FeedParser.parseDetailed(body)
        }
        debug("$source sc=${result.statusCode} list=${result.listSize} ok=${result.items.size} bad=${result.badCount}")
        if (result.items.isEmpty()) {
            if (result.listSize > 0) debug("item0: ${result.firstInfo}")
            // 关注/朋友 API answered but with nothing usable: open the real page
            // now instead of waiting for the 4s timeout.
            if (loginFeedPath != null) main.post { loginFallback(loginFeedKind) }
            return
        }
        lastFeedAt = System.currentTimeMillis()
        warnShown = false
        main.post { callback.onFeed(result.items) }
    }

    private fun decode(bytes: ByteArray): String {
        if (bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            return runCatching {
                GZIPInputStream(ByteArrayInputStream(bytes))
                    .bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.getOrDefault("")
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun debug(line: String) {
        Log.d(TAG, line)
        // Feed interception and page console spam would push the search/author
        // lines out of the five-line on-screen buffer.
        if (line.startsWith("api ") || line.startsWith("console:") ||
            line.startsWith("urlprobe")
        ) return
        main.post { callback.onDebug(line) }
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()
}

/** 1 when the page's own signer is callable. */
/** First line of the profile page: "狐兔 抖音号… 作品 5 私密作品 12 喜欢 300". */
private const val PROFILE_TABS_JS = """
    (function(){
      try {
        return (document.body.innerText || '').replace(/\s+/g, ' ').slice(0, 90);
      } catch (e) { return ''; }
    })();
"""

/** Capture the collection list the page itself requests (a_bogus included). */
private const val MINE_HOOK_JS = """
    (function(){
      try {
        // Which endpoint the current section needs. Kept in a page variable so
        // switching 作品/收藏 only retargets the hook instead of installing a
        // second one (an installed hook used to pin the first section's URL).
        window.__dyMineWant = '__WANT__';
        window.__dyMineGen = __GEN__;
        if (window.__dyMineHook) return 'updated';
        window.__dyMineHook = true;
        function want(u) {
          var w = window.__dyMineWant;
          return u && w && u.indexOf(w) >= 0;
        }
        var of = window.fetch;
        if (of) {
          window.fetch = function(input, init) {
            var url = (typeof input === 'string') ? input : ((input && input.url) || '');
            var p = of.apply(this, arguments);
            if (want(url)) {
              p.then(function(r){
                r.clone().text().then(function(t){ dyBridge.postMine(t, window.__dyMineGen); }).catch(function(){});
              }).catch(function(){});
            }
            return p;
          };
        }
        var op = XMLHttpRequest.prototype.open;
        var os = XMLHttpRequest.prototype.send;
        XMLHttpRequest.prototype.open = function(m, u) {
          this.__mineUrl = u;
          return op.apply(this, arguments);
        };
        XMLHttpRequest.prototype.send = function() {
          var x = this;
          if (want(x.__mineUrl)) {
            x.addEventListener('load', function(){
              try { dyBridge.postMine(String(x.responseText || ''), window.__dyMineGen); } catch (e) {}
            });
          }
          return os.apply(this, arguments);
        };
        return 'hooked';
      } catch (e) { return 'err:' + e.message; }
    })();
"""

/** Own sec_uid, read from the profile page's canonical link. */
private const val SELF_UID_JS = """
    (function(){
      try {
        var c = document.querySelector('link[rel="canonical"]');
        var u = (c && c.href) || location.href;
        var m = u.match(/\/user\/(MS4[A-Za-z0-9_-]{20,})/);
        if (m) return m[1];
        var as = document.querySelectorAll('a[href*="/user/MS4"]');
        for (var i = 0; i < as.length; i++) {
          m = (as[i].getAttribute('href') || '').match(/\/user\/(MS4[A-Za-z0-9_-]{20,})/);
          if (m) return m[1];
        }
        return '';
      } catch (e) { return ''; }
    })();
"""

/**
 * The three 我的 lists, signed in the page. 收藏 lives on the -hj host, the
 * other two on the main one.
 */
private const val MINE_API_JS = """
    (function(){
      try {
        var sec = '__SEC__', uid = '__UID__';
        var base = '&locate_query=false&show_live_replay_strategy=1' +
          '&need_time_list=1&time_list_query=0&whale_cut_token=&cut_version=1' +
          '&publish_video_strategy_type=2&version_code=170400&version_name=17.4.0' +
          '&cookie_enabled=true&platform=PC&browser_language=zh-CN' +
          '&browser_platform=Win32&browser_name=Chrome&browser_version=131.0.0.0' +
          '&browser_online=true&engine_name=Blink&engine_version=131.0.0.0' +
          '&os_name=Windows&os_version=10&cpu_core_num=4&device_memory=8' +
          '&screen_width=1920&screen_height=1080';
        var host = 'https://www.douyin.com', q;
        if (sec === '作品') {
          q = '/aweme/v1/web/aweme/post/?device_platform=webapp&aid=6383' +
            '&channel=channel_pc_web&sec_user_id=' + uid + '&max_cursor=0&count=18' + base;
        } else if (sec === '喜欢') {
          q = '/aweme/v1/web/aweme/favorite/?device_platform=webapp&aid=6383' +
            '&channel=channel_pc_web&sec_user_id=' + uid + '&max_cursor=0&count=18' + base;
        } else {
          host = 'https://www-hj.douyin.com';
          q = '/aweme/v1/web/aweme/listcollection/?device_platform=webapp&aid=6383' +
            '&channel=channel_pc_web&count=18&cursor=0' + base;
        }
        var ms = '';
        try {
          var m = String(document.cookie || '').match(/(?:^|;\s*)msToken=([^;]+)/);
          if (m) ms = '&msToken=' + m[1];
        } catch (e) {}
        var s = '';
        try {
          var o = window.byted_acrawler.frontierSign({'X-Bogus': q});
          s = (o && o['X-Bogus']) || '';
        } catch (e) {}
        fetch(host + q + ms + (s ? '&X-Bogus=' + s : ''), {credentials: 'include'})
          .then(function(r){ return r.text(); })
          .then(function(t){
            dyBridge.postMine(t, __GEN__);
            dyBridge.log('mine ' + sec + ' len=' + t.length + ' xb=' + (s ? 1 : 0));
          })
          .catch(function(e){ dyBridge.log('mine-err ' + e.message); });
        return 'go';
      } catch (e) { return 'err:' + e.message; }
    })();
"""

private const val PROFILE_INFO_JS = """
    (function(){
      try {
        var out = 'url=' + location.href + ' || ';
        var as = document.querySelectorAll('a[href*="/user/"]');
        for (var i = 0; i < as.length && i < 4; i++) {
          out += (as[i].getAttribute('href') || '') + ' | ';
        }
        var c = document.querySelector('link[rel="canonical"]');
        if (c) out += ' || canon=' + c.href;
        return out;
      } catch (e) { return 'err:' + e.message; }
    })();
"""

private const val PROFILE_TAB_JS = """
    (function(){
      try {
        var want = '__T__';
        var best = null, area = 1e9;
        var nodes = document.querySelectorAll('div,span,a,button,p');
        for (var i = 0; i < nodes.length; i++) {
          var e = nodes[i];
          if ((e.innerText || '').trim() !== want) continue;
          var r = e.getBoundingClientRect();
          if (r.width < 2 || r.height < 2) continue;
          var s = getComputedStyle(e);
          if (s.visibility === 'hidden' || s.display === 'none') continue;
          var a = r.width * r.height;
          if (a < area) { area = a; best = e; }
        }
        if (!best) return '0';
        var el = best.closest('[role="tab"]') || best;
        el.click();
        return '1';
      } catch (e) { return 'err:' + e.message; }
    })();
"""

private const val SIGNER_READY_JS = """
    (function(){
      try {
        if (typeof window._webmsxyw === 'function') return 1;
        var a = window.byted_acrawler;
        return (a && (typeof a.frontierSign === 'function' ||
                      typeof a.sign === 'function')) ? 1 : 0;
      } catch (e) { return 0; }
    })();
"""

/**
 * Shared signing helpers injected with every API request. `dySign` walks every
 * entry point douyin has shipped, preferring a_bogus (what current search and
 * profile endpoints actually require) and falling back to X-Bogus.
 */
private const val SIGN_HELPERS_JS = """
    function dyMs() {
      try {
        var m = String(document.cookie || '').match(/(?:^|;\s*)msToken=([^;]+)/);
        return m ? m[1] : '';
      } catch (e) { return ''; }
    }
    function dyNorm(v, n) {
      try {
        if (!v) return '';
        if (typeof v === 'string') {
          if (v.indexOf(n + '=') === 0) return '&' + v;
          return '&' + n + '=' + encodeURIComponent(v);
        }
        if (typeof v === 'object') {
          var x = v[n] || v.data || '';
          if (x && typeof x === 'string') return '&' + n + '=' + encodeURIComponent(x);
        }
      } catch (e) {}
      return '';
    }
    function dySignX(q) {
      try {
        if (window.byted_acrawler &&
            typeof window.byted_acrawler.frontierSign === 'function') {
          var o = window.byted_acrawler.frontierSign({'X-Bogus': q});
          if (o && o['X-Bogus']) return '&X-Bogus=' + encodeURIComponent(o['X-Bogus']);
        }
      } catch (e) {}
      try {
        if (window.byted_acrawler && typeof window.byted_acrawler.sign === 'function') {
          var s = window.byted_acrawler.sign(q);
          if (s && typeof s === 'string') return '&X-Bogus=' + encodeURIComponent(s);
        }
      } catch (e) {}
      return '';
    }
    function dySign(q) {
      if (typeof window._webmsxyw === 'function') {
        try {
          var r = window._webmsxyw(q, '');
          var s = dyNorm(r, 'a_bogus');
          if (s) return s;
        } catch (e) {}
        try {
          var r2 = window._webmsxyw(q);
          var s2 = dyNorm(r2, 'a_bogus');
          if (s2) return s2;
        } catch (e) {}
      }
      return dySignX(q);
    }
"""

/**
 * Installed in every page. It mirrors the responses of the page's own signed
 * requests (search / profile posts) over the JS bridge, which removes the
 * dependency on our own X-Bogus signing and on replaying captured URLs - both
 * of which fail silently on TVs whose page boots slowly or whose signer is
 * refused. Idempotent: a second injection is a no-op.
 */
private const val NET_HOOK_JS = """
    (function(){
      try {
        if (window.__dyNetHook) return 'already';
        window.__dyNetHook = true;
        function tag(u) {
          if (!u) return '';
          if (u.indexOf('/aweme/v1/web/general/search/single/') >= 0 ||
              u.indexOf('/aweme/v1/web/search/item/') >= 0 ||
              u.indexOf('/aweme/v1/web/discover/search/') >= 0) return 'search';
          if (u.indexOf('/aweme/v1/web/aweme/post') >= 0) return 'post';
          return '';
        }
        function post(kind, t) {
          try {
            if (!t || t.length < 40) return;
            if (kind === 'search') {
              dyBridge.postSearch(t);
              dyBridge.postUsers(t);
            } else if (kind === 'post') {
              dyBridge.postAuthor(t);
            }
          } catch (e) {}
        }
        var of = window.fetch;
        if (of) {
          window.fetch = function(input, init) {
            var url = (typeof input === 'string') ? input : ((input && input.url) || '');
            var kind = tag(url);
            var p = of.apply(this, arguments);
            if (kind) {
              p.then(function(r){
                r.clone().text().then(function(t){ post(kind, t); }).catch(function(){});
              }).catch(function(){});
            }
            return p;
          };
        }
        var op = XMLHttpRequest.prototype.open;
        var os = XMLHttpRequest.prototype.send;
        XMLHttpRequest.prototype.open = function(m, u) {
          this.__dyNetUrl = u;
          return op.apply(this, arguments);
        };
        XMLHttpRequest.prototype.send = function() {
          var x = this;
          var kind = tag(x.__dyNetUrl);
          if (kind) {
            x.addEventListener('load', function(){
              try { post(kind, String(x.responseText || '')); } catch (e) {}
            });
          }
          return os.apply(this, arguments);
        };
        return 'hooked';
      } catch (e) { return 'err:' + e.message; }
    })();
"""

/**
 * Search that runs inside the already-loaded hidden page. One video channel
 * for the wall plus the user channel for the author card; both signed with the
 * page's own X-Bogus implementation.
 */
private const val SEARCH_API_JS = """
    (function(){
      try {
        if (window.__dyQ) return 'busy';
        window.__dyQ = true;
        var kw = '__KW__';
        var base = ['device_platform=webapp','aid=6383','channel=channel_pc_web',
                    'pc_client_type=1','version_code=170400','version_name=17.4.0',
                    'cookie_enabled=true','platform=PC','browser_language=zh-CN',
                    'browser_platform=Win32','browser_name=Chrome',
                    'browser_version=131.0.0.0','browser_online=true',
                    'engine_name=Blink','engine_version=131.0.0.0',
                    'os_name=Windows','os_version=10','cpu_core_num=4',
                    'device_memory=8','screen_width=1920','screen_height=1080'].join('&');
        var ms = '';
        try {
          var m = String(document.cookie || '').match(/(?:^|;\s*)msToken=([^;]+)/);
          if (m) ms = '&msToken=' + m[1];
        } catch (e) {}
        function sign(q) {
          try {
            var o = window.byted_acrawler.frontierSign({'X-Bogus': q});
            return (o && o['X-Bogus']) || '';
          } catch (e) { return ''; }
        }
        function get(path, cb) {
          var s = sign(path);
          var u = 'https://www.douyin.com' + path + (s ? '&X-Bogus=' + s : '');
          fetch(u, {credentials: 'include'})
            .then(function(r){ return r.text(); })
            .then(cb)
            .catch(function(e){ dyBridge.log('sq-err ' + e.message); });
        }
        var q = '/aweme/v1/web/general/search/single/?keyword=' + kw +
          '&search_channel=aweme_general&enable_history=1' +
          '&search_source=normal_search&query_correct_type=1' +
          '&is_filter_search=0&from_group_id=&offset=0' +
          '&count=20&need_filter_settings=0&list_type=single&' + base + ms;
        get(q, function(t){
          dyBridge.postSearch(t);
          dyBridge.log('sq len=' + t.length);
          // The user channel answers with author cards for the profile chip.
          var q2 = q.replace('aweme_general', 'aweme_user_web');
          setTimeout(function(){
            get(q2, function(t2){ dyBridge.postUsers(t2); });
          }, 500);
        });
        window.__dyQ = false;
        return 'go';
      } catch (e) {
        window.__dyQ = false;
        return 'err:' + e.message;
      }
    })();
"""
