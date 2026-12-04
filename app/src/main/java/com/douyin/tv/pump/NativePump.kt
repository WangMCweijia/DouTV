package com.douyin.tv.pump

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Feed source with **no WebView at all**.
 *
 * Every douyin web endpoint used by the app is reachable with plain HTTP once
 * the query is signed:
 *  - `a_bogus`  (whole query)                 -> [Abogus.abogus]
 *  - `x-secsdk-web-signature` + uifid         -> [Abogus.signUrl]
 *
 * Douyin's own UI needs a page for nothing here: the recommendation tab, the
 * keyword sections (短剧/放映厅), search, 作者主页 and 我的 lists are all plain
 * GET/POST. Only the QR login flow still uses a WebView (LoginActivity).
 *
 * The public surface mirrors [FeedPump] so NativeFeedActivity can swap pumps
 * without touching the UI code.
 */
class NativePump(
    context: Context,
    private val callback: FeedPump.Callback
) {

    companion object {
        private const val TAG = "NativePump"
        private const val ORIGIN = "https://www.douyin.com"

        private const val MODE_IDLE = 0
        private const val MODE_TAB = 1
        private const val MODE_SECTION = 2
        private const val MODE_MINE = 3
        private const val MODE_AUTHOR = 4
        private const val MODE_FOLLOW = 5
        private const val MODE_SEARCH = 6

        private const val TAB_PATH = "/aweme/v1/web/tab/feed/"
        private const val POST_PATH = "/aweme/v1/web/aweme/post/"
        private const val FAV_PATH = "/aweme/v1/web/aweme/favorite/"
        private const val COLLECT_PATH = "/aweme/v1/web/aweme/listcollection/"
        private const val FOLLOW_PATH = "/aweme/v1/web/follow/feed/"
        private const val SELF_PATH = "/aweme/v1/web/user/profile/self/"

        /** Shared browser fingerprint query every web API expects. */
        private const val COMMON =
            "device_platform=webapp&aid=6383&channel=channel_pc_web&pc_client_type=1" +
                "&version_code=170400&version_name=17.4.0&cookie_enabled=true&platform=PC" +
                "&browser_language=zh-CN&browser_platform=Win32&browser_name=Chrome" +
                "&browser_version=131.0.0.0&browser_online=true&engine_name=Blink" +
                "&engine_version=131.0.0.0&os_name=Windows&os_version=10&cpu_core_num=4" +
                "&device_memory=8&screen_width=1920&screen_height=1080"

        /**
         * Search endpoint generations, tried in order.
         *
         * `/single/` is now answered with an empty body plus
         * `search_nil_info.verify_check`, whatever signature is sent. The web
         * client moved to `/stream/`, which is served **without** a_bogus and
         * frames its answer as length-prefixed JSON chunks.
         */
        private val SEARCH_TARGETS = listOf(
            Triple("/aweme/v1/web/general/search/stream/", "aweme_general", true),
            Triple("/aweme/v1/web/general/search/stream/", "aweme_video_web", true)
        )

        /**
         * 精选/推荐 web 流每次只回 2-6 条，单次响应却有 0.2-1 MB。串行拉 10 次
         * 在电视上要 20-40 秒，中途一次超时整条链就断（墙一直空着）。改成一次
         * 并发 4 路、总量封顶，首页约 3 秒出图。
         */
        private const val TAB_BURST = 4
        private const val TAB_MAX_CALLS = 24
        /** 一面墙最多发几轮并发请求（与 refresh_index 游标无关）。 */
        private const val TAB_MAX_BURSTS = TAB_MAX_CALLS / TAB_BURST
        /** 短剧/放映厅一面墙最多跑几轮关键词搜索。 */
        private const val SECTION_MAX_ROUNDS = 8
    }

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var started = false

    @Volatile
    private var mode = MODE_IDLE

    /** Bumped by every tab/section/author switch; stale answers are dropped. */
    @Volatile
    private var epoch = 0

    @Volatile
    private var fetchEnabled = true

    /** refresh_index of the recommendation stream, 1-based. */
    private var tabRefresh = 0
    @Volatile
    private var tabUrl = ""
    /** ids delivered for the current wall; guards the parallel burst. */
    private val tabSeen = HashSet<String>()
    private var tabPendingEpoch = 0
    private var tabPending = 0
    private var tabFresh = 0
    /** 本轮（epoch）已发出的并发批次，只限制单面墙的抓取量。 */
    private var tabBursts = 0

    private var sectionKeywords: List<String> = emptyList()
    /** 本面墙用到的关键词起点（窗口式轮换，见 loadSection）。 */
    private var sectionStart = 0
    /** 已发出的关键词轮数（本面墙）。 */
    private var sectionFetched = 0
    /**
     * 关键词池的游标：每次刷新整段向后跳，让相邻两次刷新用的是两组不同的词。
     * 只挪一位时相邻两墙共享大部分关键词，搜索结果的排序又很稳定，刷新出来
     * 几乎还是同一批视频。
     */
    private var sectionRotate = 0
    /**
     * 每个关键词的搜索结果页码游标（offset + search_id）。
     *
     * 刷新时接着上一次的位置往后翻页，而不是从第 1 页重搜一遍——抖音搜索第一页
     * 的排序很稳定，重搜只会拿回同一批热门视频，墙就永远不变。
     */
    private val sectionCursor = HashMap<String, SecCursor>()
    /** 一个关键词的搜索续页位置。 */
    private data class SecCursor(val offset: Int = 0, val searchId: String = "")
    private val warmFeeds = HashMap<String, List<FeedItem>>()
    /** Recently delivered walls per tab url: switching back is instant. */
    private val tabMemo = HashMap<String, Pair<Long, List<FeedItem>>>()

    /** Continuation of the last search (stream pages replay `search_id`). */
    @Volatile
    private var moreKeyword = ""
    @Volatile
    private var moreEncoded = ""
    @Volatile
    private var moreSearchId = ""
    @Volatile
    private var moreOffset = 0
    @Volatile
    private var moreHas = false
    @Volatile
    private var moreLoading = false

    /** 我的 cursor pagination. */
    @Volatile
    private var mineCursor = 0L
    @Volatile
    private var mineHas = false
    @Volatile
    private var mineLoading = false

    @Volatile
    private var searchKeyword = ""
    @Volatile
    private var searchEpoch = 0

    @Volatile
    private var mineGen = 0
    @Volatile
    private var selfSecUid = ""

    @Volatile
    private var authorEpoch = 0
    @Volatile
    private var authorActive = false
    /** Author wall accumulated across pages (18-20 per page). */
    private val authorItems = ArrayList<FeedItem>()
    @Volatile
    private var authorSecUid = ""
    @Volatile
    private var authorCursor = 0L
    @Volatile
    private var authorHasMore = false
    @Volatile
    private var authorLoading = false
    /** 自动翻页已排队，避免重复调度。 */
    private var authorMoreQueued = false

    @Volatile
    private var followCursor = 0L

    // ------------------------------------------------------------------ public

    fun start() {
        if (started) return
        started = true
        status("已就绪")
        if (mode == MODE_IDLE) {
            mode = MODE_TAB
            epoch++
            tabRefresh = 0
            fetchTab(epoch)
        }
    }

    fun stop() {
        started = false
        epoch++
        mode = MODE_IDLE
    }

    fun setFetchEnabled(enabled: Boolean) {
        fetchEnabled = enabled
        if (enabled && started && mode == MODE_TAB && tabRefresh == 0) fetchTab(epoch)
    }

    /** 精选 / 推荐. Both are served by the same signed recommendation stream. */
    fun loadTab(url: String, autoFetch: Boolean, force: Boolean = false) {
        epoch++
        // 刷新同一条流时接着往后取 refresh_index：重放第 1 页会被抖音限流，
        // 连发几次后整批返回空，墙就空了。换 tab 才把游标归零。
        if (url != tabUrl) tabRefresh = 0
        searchKeyword = ""
        tabUrl = url
        mode = if (autoFetch) MODE_TAB else MODE_IDLE
        if (!autoFetch) return
        // A tab visited moments ago answers from memory instead of the network.
        val memo = synchronized(tabMemo) { tabMemo[url] }
        if (!force && memo != null && memo.second.isNotEmpty() &&
            System.currentTimeMillis() - memo.first < 180_000
        ) {
            main.post { callback.onFeed(memo.second) }
            return
        }
        if (started) fetchTab(epoch)
    }

    /** One more screen of the current source (called when the queue runs dry). */
    fun requestMore() {
        when (mode) {
            MODE_TAB -> if (fetchEnabled) fetchTab(epoch)
            MODE_SECTION -> fetchSection(epoch)
            MODE_FOLLOW -> fetchFollow(epoch, "follow")
            else -> Unit
        }
    }

    /** 短剧 / 放映厅: keyword search, several rounds at once to fill a TV grid. */
    fun loadSection(keywords: List<String>, force: Boolean = false) {
        val list = keywords.filter { it.isNotBlank() }
        if (list.isEmpty()) return
        epoch++
        mode = MODE_SECTION
        sectionKeywords = list
        // 每次刷新整段换关键词，并且每个词都接着上次的搜索结果往后翻页。
        // 只重搜第 1 页时抖音返回的是同一批热门视频，墙看起来永远不会变。
        sectionStart = sectionRotate % list.size
        sectionRotate = (sectionStart + 5) % list.size
        sectionFetched = 0
        searchKeyword = ""
        fetchSection(epoch)
    }

    /** 我的: 作品 / 喜欢 / 收藏, straight from the signed list APIs. */
    fun loadMine(section: String) {
        epoch++
        mineGen++
        val gen = mineGen
        mode = MODE_MINE
        searchKeyword = ""
        mineCursor = 0L
        mineHas = false
        mineLoading = false
        debug("mine $section")
        Thread {
            val uid = selfSecUid.ifEmpty { fetchSelfSecUid() }
            if (gen != mineGen) return@Thread
            if (uid.isEmpty()) {
                debug("mine $section no sec_uid")
                main.post { callback.onMineList(section, emptyList()) }
                return@Thread
            }
            val body = when (section) {
                "作品" -> signedGet(
                    POST_PATH,
                    "$COMMON&sec_user_id=$uid&max_cursor=0&count=18" +
                        "&publish_video_strategy_type=2&locate_query=false" +
                        "&need_time_list=1&time_list_query=0&cut_version=1"
                )
                "喜欢" -> signedGet(
                    FAV_PATH,
                    "$COMMON&sec_user_id=$uid&max_cursor=0&min_cursor=0" +
                        "&whale_cut_token=&cut_version=1&count=18" +
                        "&publish_video_strategy_type=2"
                )
                else -> signedPost(
                    COLLECT_PATH,
                    "$COMMON&publish_video_strategy_type=2",
                    "count=18&cursor=0",
                    "$ORIGIN/user/self?showTab=favorite_collection"
                )
            }
            val result = if (section == "收藏") parseLoose(body) else parse(body)
            debug("mine $section n=${result.items.size} sc=${result.statusCode}")
            readMinePage(body, result.items.size)
            val own = selfSecUid
            val items = if (section == "作品" && own.isNotEmpty()) {
                result.items.filter { it.secUid.isEmpty() || it.secUid == own }
            } else {
                result.items
            }
            if (gen != mineGen) return@Thread
            main.post { callback.onMineList(section, items) }
        }.apply { isDaemon = true }.start()
    }

    /** Next page of 我的 (18 per page), used when the wall reaches its end. */
    fun loadMineMore(section: String) {
        if (mode != MODE_MINE || !mineHas || mineLoading || mineCursor <= 0) return
        mineLoading = true
        val gen = mineGen
        val cursor = mineCursor
        val ep = epoch
        debug("mine more $section cursor=$cursor")
        Thread {
            val uid = selfSecUid.ifEmpty { fetchSelfSecUid() }
            if (uid.isEmpty()) {
                mineLoading = false
                return@Thread
            }
            val body = when (section) {
                "作品" -> signedGet(
                    POST_PATH,
                    "$COMMON&sec_user_id=$uid&max_cursor=$cursor&count=18" +
                        "&publish_video_strategy_type=2&locate_query=false" +
                        "&need_time_list=1&time_list_query=0&cut_version=1"
                )
                "喜欢" -> signedGet(
                    FAV_PATH,
                    "$COMMON&sec_user_id=$uid&max_cursor=$cursor&min_cursor=$cursor" +
                        "&whale_cut_token=&cut_version=1&count=18" +
                        "&publish_video_strategy_type=2"
                )
                else -> signedPost(
                    COLLECT_PATH,
                    "$COMMON&publish_video_strategy_type=2",
                    "count=18&cursor=$cursor",
                    "$ORIGIN/user/self?showTab=favorite_collection"
                )
            }
            val result = if (section == "收藏") parseLoose(body) else parse(body)
            readMinePage(body, result.items.size)
            mineLoading = false
            debug("mine more $section n=${result.items.size}")
            if (gen == mineGen && ep == epoch && result.items.isNotEmpty()) {
                main.post { callback.onMineList(section, result.items) }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun readMinePage(raw: String?, n: Int) {
        val o = runCatching { JSONObject(raw ?: "") }.getOrNull() ?: return
        val next = o.optLong("max_cursor", o.optLong("cursor", 0L))
        if (next > 0) mineCursor = next
        mineHas = o.optInt("has_more", 0) == 1 && n > 0
    }

    /** 关注的视频流. */
    fun loadLoginFeed(kind: String, pageUrl: String) {
        epoch++
        mode = MODE_FOLLOW
        followCursor = 0L
        val ep = epoch
        val warm = synchronized(warmFeeds) { warmFeeds[kind] }
        if (warm != null && warm.isNotEmpty()) main.post { callback.onFeed(warm) }
        fetchFollow(ep, kind)
        main.postDelayed({
            if (ep == epoch && mode == MODE_FOLLOW) debug("follow empty $kind")
        }, 15_000)
    }

    /** 关注 prefetch, so the tab opens with content instead of a spinner. */
    fun prefetchLoginFeeds() {
        if (!started || mode != MODE_TAB) return
        if (synchronized(warmFeeds) { warmFeeds["follow"] } != null) return
        Thread {
            val body = signedGet(FOLLOW_PATH, followQuery(0L))
            val result = if (body.isNullOrEmpty()) null else FeedParser.parseLoose(body)
            if (result != null && result.items.isNotEmpty()) {
                synchronized(warmFeeds) { warmFeeds["follow"] = result.items }
                debug("warm follow n=${result.items.size}")
                main.post { callback.onWarmFeed("follow", result.items) }
            }
        }.apply { isDaemon = true }.start()
    }

    /** Back to the recommendation stream after a search. */
    fun resumeFeed() {
        epoch++
        mode = MODE_TAB
        // 不重置 refresh_index：墙上的内容还在，重放第 1 页只会拿到重复内容
        // 或被限流；接着往后取才是真正的新视频。
        searchKeyword = ""
        if (started) fetchTab(epoch)
    }

    /** Search, issued from native code only. */
    fun searchNow(raw: String) {
        val kw = raw.trim()
        if (kw.isEmpty()) return
        searchKeyword = kw
        searchEpoch++
        moreHas = false
        moreLoading = false
        moreOffset = 0
        moreSearchId = ""
        val ep = searchEpoch
        mode = MODE_SEARCH
        val startedAt = System.currentTimeMillis()
        debug("search start kw=$kw login=${Bogus.cookie("sessionid").isNotEmpty()}")
        // 抖音 web 搜索必须带 mcs 注册的 webid，缺了/过期了就一律回
        // verify_check（“校验未通过”）。先在后台注册一次再发搜索。
        Bogus.ensureWebId { id ->
            debug("search webid=${if (id.isEmpty()) "none" else id.take(12)}")
            if (ep != searchEpoch) return@ensureWebId
            searchItems(kw, pages = 3) { result ->
                if (ep != searchEpoch) return@searchItems
                debug(
                    "search done n=${result.items.size} sc=${result.statusCode} " +
                        "${System.currentTimeMillis() - startedAt}ms"
                )
                if (result.statusCode == 2483) {
                    main.post { callback.onSearchBlocked() }
                    return@searchItems
                }
                if (result.items.isNotEmpty()) {
                    main.post { callback.onSearchResult(kw, result.items) }
                }
            }
        }
    }

    fun search(keyword: String) = searchNow(keyword)

    /** One more page of the current search, triggered at the grid's bottom. */
    fun searchMore() {
        if (mode != MODE_SEARCH) return
        val kw = moreKeyword
        if (kw.isEmpty() || !moreHas || moreLoading) return
        moreLoading = true
        val ep = searchEpoch
        val enc = moreEncoded
        val sid = moreSearchId
        val off = moreOffset
        debug("search more off=$off")
        Thread {
            val target = SEARCH_TARGETS.firstOrNull()
            if (target == null) {
                moreLoading = false
                return@Thread
            }
            val (path, channel, single) = target
            val bytes = fetchSearchPage(path, enc, channel, single, off, sid)
            val items = LinkedHashMap<String, FeedItem>()
            var more = false
            var sid2 = sid
            if (bytes != null) {
                for (body in decodeStreamChunks(bytes)) {
                    if (!body.startsWith("{")) continue
                    for (it in FeedParser.parseSearch(body).items) {
                        if (!items.containsKey(it.id)) items[it.id] = it
                    }
                    if (sid2.isEmpty()) sid2 = searchIdOf(body)
                    if (hasMore(body)) more = true
                }
            }
            moreLoading = false
            if (ep != searchEpoch || mode != MODE_SEARCH) return@Thread
            moreOffset = off + 20
            moreSearchId = sid2
            moreHas = more
            debug("search more n=${items.size} off=$off has=$more")
            if (items.isNotEmpty()) {
                main.post { callback.onSearchResult(kw, items.values.toList()) }
            }
        }.apply { isDaemon = true }.start()
    }

    /** Drop every in-memory cache (设置 → 清理缓存). */
    fun dropCaches() {
        synchronized(tabMemo) { tabMemo.clear() }
        synchronized(sectionCursor) { sectionCursor.clear() }
        synchronized(warmFeeds) { warmFeeds.clear() }
        synchronized(authorItems) { authorItems.clear() }
        moreHas = false
        mineHas = false
    }

    /** 作者主页: latest posts, signed natively. */
    fun loadAuthor(secUid: String) {
        if (secUid.isEmpty()) return
        epoch++
        authorEpoch++
        val ep = authorEpoch
        mode = MODE_AUTHOR
        authorActive = true
        authorSecUid = secUid
        searchKeyword = ""
        synchronized(authorItems) {
            authorItems.clear()
            authorCursor = 0L
            authorHasMore = true
            authorLoading = false
            authorMoreQueued = false
        }
        debug("author $secUid")
        main.postDelayed({
            if (ep == authorEpoch && authorActive) {
                authorActive = false
                debug("author timeout")
                main.post { callback.onAuthorFeed(emptyList()) }
            }
        }, 25_000)
        Thread {
            var raw = signedGet(POST_PATH, authorQuery(secUid, 0L))
            debug("author len=${raw?.length ?: -1} head=${raw?.take(48)?.replace('\n', ' ')}")
            var result = parse(raw)
            if (result.items.isEmpty() && ep == authorEpoch && authorActive) {
                Thread.sleep(1_200)
                raw = signedGet(POST_PATH, authorQuery(secUid, 0L))
                debug("author retry len=${raw?.length ?: -1}")
                result = parse(raw)
            }
            if (ep != authorEpoch || !authorActive) return@Thread
            debug("author n=${result.items.size} sc=${result.statusCode}")
            if (result.items.isNotEmpty()) {
                authorActive = false
                val merged = synchronized(authorItems) {
                    authorItems.clear()
                    authorItems.addAll(result.items)
                    readAuthorPage(raw, result.items.size)
                    authorItems.toList()
                }
                main.post { callback.onAuthorFeed(merged) }
                scheduleAuthorMore()
            } else {
                // 两次都空：立即给出失败态，不必等 25 秒超时。
                authorActive = false
                main.post { callback.onAuthorFeed(emptyList()) }
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * Next page of the current author. The web API caps a page at 18-20 items,
     * which is why every profile looked like it had ~20 works; pressing down at
     * the end of the wall asks for the rest.
     */
    fun loadAuthorMore() {
        val uid = authorSecUid
        if (uid.isEmpty() || mode != MODE_AUTHOR) return
        var cursor = 0L
        var go = false
        synchronized(authorItems) {
            if (authorHasMore && !authorLoading) {
                authorLoading = true
                cursor = authorCursor
                go = true
            }
        }
        if (!go) return
        val ep = authorEpoch
        debug("author more cursor=$cursor")
        Thread {
            val raw = signedGet(POST_PATH, authorQuery(uid, cursor))
            val result = parse(raw)
            val merged = synchronized(authorItems) {
                authorLoading = false
                if (ep != authorEpoch) return@synchronized null
                val ids = authorItems.mapTo(HashSet()) { it.id }
                for (it in result.items) if (ids.add(it.id)) authorItems.add(it)
                readAuthorPage(raw, result.items.size)
                authorItems.toList()
            }
            debug("author more n=${result.items.size} total=${merged?.size ?: -1}")
            if (merged != null && result.items.isNotEmpty()) {
                main.post { callback.onAuthorFeed(merged) }
                scheduleAuthorMore()
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * 作者作品页每页只有 18 条。首屏到达后自动把后续页拉完（上限约 108 条），
     * 用户不必滚到墙尾才触发下一页；任何一页为空即停下，避免风控时空转。
     */
    private fun scheduleAuthorMore() {
        if (authorMoreQueued || !authorHasMore || authorItems.size >= 90) return
        authorMoreQueued = true
        main.postDelayed({
            authorMoreQueued = false
            if (mode == MODE_AUTHOR && authorHasMore &&
                !authorLoading && authorItems.size < 90
            ) {
                loadAuthorMore()
            }
        }, 600)
    }

    private fun authorQuery(uid: String, cursor: Long): String =
        "$COMMON&sec_user_id=$uid&max_cursor=$cursor&count=18" +
            "&publish_video_strategy_type=2&locate_query=false" +
            "&need_time_list=1&time_list_query=0&cut_version=1"

    /** Consume `has_more` / `max_cursor` of the last author page. */
    private fun readAuthorPage(raw: String?, n: Int) {
        val o = runCatching { JSONObject(raw ?: "") }.getOrNull() ?: return
        authorHasMore = o.optInt("has_more", 0) == 1 && n > 0
        val next = o.optLong("max_cursor", 0L)
        if (next > 0) authorCursor = next
    }

    fun idle() {
        epoch++
        mode = MODE_IDLE
    }

    fun probeSigner() {
        debug("signer=java")
    }

    // ------------------------------------------------------------- tab/section

    private fun fetchTab(ep: Int) {
        if (ep != epoch || mode != MODE_TAB || !fetchEnabled) return
        synchronized(tabSeen) {
            if (tabPendingEpoch != ep) {
                tabPendingEpoch = ep
                tabPending = 0
                tabFresh = 0
                tabBursts = 0
                tabSeen.clear()
            }
        }
        // 上限只按“这一面墙发了几轮”算：refresh_index 游标在刷新时会继续增长，
        // 不能再拿它做上限，否则刷新几次就永远拉不动了。
        if (tabBursts >= TAB_MAX_BURSTS) return
        tabBursts++
        for (k in 0 until TAB_BURST) {
            val ri = ++tabRefresh
            synchronized(tabSeen) { tabPending++ }
            fetchTabOne(ep, ri, retried = false)
        }
    }

    /**
     * One page of the wall. Each answer carries only 2-6 videos, so a burst of
     * [TAB_BURST] runs at once; a failed page is retried once instead of
     * killing the rest of the wall.
     */
    private fun fetchTabOne(ep: Int, ri: Int, retried: Boolean) {
        fetchSigned(TAB_PATH, "$COMMON&count=18&max_cursor=0&refresh_index=$ri") { body ->
            if (ep != epoch || mode != MODE_TAB || !fetchEnabled) return@fetchSigned
            val result = parse(body)
            debug("tab ri=$ri n=${result.items.size} sc=${result.statusCode}")
            if (result.items.isEmpty()) {
                if (!retried) {
                    main.postDelayed({ fetchTabOne(ep, ri, true) }, 1_200)
                } else {
                    finishTabCall(ep, 0)
                }
                return@fetchSigned
            }
            val fresh = synchronized(tabSeen) { result.items.filter { tabSeen.add(it.id) } }
            finishTabCall(ep, fresh.size)
            if (fresh.isNotEmpty()) {
                synchronized(tabMemo) {
                    val old = tabMemo[tabUrl]?.second.orEmpty()
                    val ids = HashSet<String>()
                    val merged = ArrayList<FeedItem>(old.size + fresh.size)
                    for (it in old + fresh) if (ids.add(it.id)) merged.add(it)
                    tabMemo[tabUrl] = System.currentTimeMillis() to merged.take(120)
                }
                main.post { callback.onFeed(fresh) }
            }
        }
    }

    private fun finishTabCall(ep: Int, fresh: Int) {
        val failed = synchronized(tabSeen) {
            if (ep != tabPendingEpoch) return
            tabPending--
            if (fresh > 0) tabFresh += fresh
            tabPending <= 0 && tabFresh == 0
        }
        if (failed && ep == epoch && mode == MODE_TAB) {
            status("内容加载失败，请检查网络后按菜单键刷新")
        }
    }

    private fun fetchSection(ep: Int) {
        if (ep != epoch || mode != MODE_SECTION || sectionKeywords.isEmpty()) return
        if (sectionFetched >= SECTION_MAX_ROUNDS) return
        val keyword = sectionKeywords[(sectionStart + sectionFetched) % sectionKeywords.size]
        sectionFetched++
        // 续页位置：off + search_id 就是网页版「下一页」用的那对参数。
        val cursor = synchronized(sectionCursor) {
            sectionCursor[keyword] ?: SecCursor()
        }
        searchItems(
            keyword,
            startOffset = cursor.offset,
            startSearchId = cursor.searchId,
            onCursor = { nextOffset, sid ->
                synchronized(sectionCursor) { sectionCursor[keyword] = SecCursor(nextOffset, sid) }
            }
        ) { result ->
            if (ep != epoch || mode != MODE_SECTION) return@searchItems
            debug("section $keyword off=${cursor.offset} n=${result.items.size} sc=${result.statusCode}")
            if (result.statusCode == 2483) {
                // 风控/登录失效：首个关键词就失败才交给上层提示；继续重试只会
                // 把整个会话标得更脏。
                if (sectionFetched == 1) main.post { callback.onSectionBlocked() }
                if (sectionFetched < SECTION_MAX_ROUNDS) {
                    main.postDelayed({ fetchSection(ep) }, 250)
                }
                return@searchItems
            }
            if (result.items.isNotEmpty()) {
                main.post { callback.onSectionFeed(result.items) }
                if (sectionFetched < SECTION_MAX_ROUNDS) {
                    main.postDelayed({ fetchSection(ep) }, 250)
                }
                return@searchItems
            }
            // 这个关键词的续页失效（搜索会话过期）：回到第 1 页，下次重新取。
            if (cursor.offset > 0) {
                synchronized(sectionCursor) { sectionCursor[keyword] = SecCursor() }
            }
            // 一个关键词没结果不该让整面墙作废（以前是空结果直接停，放映厅因此
            // 只发一次请求就没下文了），接着试下一个关键词。
            if (sectionFetched < SECTION_MAX_ROUNDS) {
                main.postDelayed({ fetchSection(ep) }, 250)
            }
        }
    }

    // ------------------------------------------------------------------ follow

    private fun followQuery(cursor: Long): String =
        "$COMMON&cursor=$cursor&level=1&count=20&pull_type=0&aweme_ids=&room_ids=" +
            "&webcast_sdk_version=170400&webcast_version_code=170400" + msTokenQuery()

    /** 手机投递的分享视频：按 aweme_id 取详情，失败时回调 null。 */
    fun loadSharedVideo(awemeId: String) {
        if (awemeId.isBlank()) {
            main.post { callback.onSharedVideo(null, "bad-id") }
            return
        }
        val query = "$COMMON&aweme_id=$awemeId" +
            msTokenQuery() + webIdQuery() + verifyFpQuery()
        debug("share request id=$awemeId")
        fetchSigned(
            "/aweme/v1/web/aweme/detail/", query,
            "https://www.douyin.com/video/$awemeId"
        ) { body ->
            debug("share resp len=${body?.length ?: -1} head=${body?.take(120)}")
            if (body.isNullOrEmpty()) {
                main.post { callback.onSharedVideo(null, "empty") }
                return@fetchSigned
            }
            val result = FeedParser.parseLoose(body)
            debug("share id=$awemeId sc=${result.statusCode} n=${result.items.size} ${result.firstInfo}")
            val item = result.items.firstOrNull()
            main.post { callback.onSharedVideo(item, if (item == null) "no-video" else "ok") }
        }
    }

    /** 分享详情：视频本体 + 所属合集（短剧）信息。 */
    data class ShareDetail(
        val item: FeedItem,
        val mixId: String = "",
        val mixName: String = "",
        val mixIndex: Int = 0
    )

    /**
     * 分享链接快速解析：用已签名的详情接口直接取视频信息，不启 WebView。
     *
     * 解析失败回调 null，由 ShareResolver 的隐藏 WebView 兜底。手机投递到电视
     * 的 15 秒里绝大部分都耗在 WebView 启动 + 桌面 SPA 加载上，这条快路径通常
     * 1 秒内就能给出结果。
     */
    fun resolveSharedVideo(awemeId: String, cb: (ShareDetail?) -> Unit) {
        if (awemeId.isBlank()) {
            main.post { cb(null) }
            return
        }
        // request_source=6 是页面详情请求带的参数，缺了会被静默打回空响应。
        val query = "$COMMON&aweme_id=$awemeId&request_source=6" +
            msTokenQuery() + webIdQuery() + verifyFpQuery()
        fetchSigned(
            "/aweme/v1/web/aweme/detail/", query,
            "https://www.douyin.com/video/$awemeId"
        ) { body ->
            val text = body?.takeIf { it.length > 40 }
            val item = text?.let { b ->
                FeedParser.parseLoose(b).items.firstOrNull { it.id == awemeId }
            }
            var mixId = ""
            var mixName = ""
            var mixIndex = 0
            if (text != null) {
                runCatching {
                    val root = JSONObject(text)
                    val d = root.optJSONObject("aweme_detail") ?: root
                    val mix = d.optJSONObject("mix_info") ?: return@runCatching
                    mixId = mix.optString("mix_id")
                    mixName = mix.optString("mix_name")
                    mixIndex = mix.optJSONObject("statis")?.optInt("current_index", 0) ?: 0
                }
            }
            debug(
                "share-fast id=$awemeId len=${body?.length ?: -1} " +
                    "hit=${item?.id ?: "-"} mix=$mixId head=${body?.take(90) ?: ""}"
            )
            main.post {
                if (item == null) cb(null) else cb(ShareDetail(item, mixId, mixName, mixIndex))
            }
        }
    }

    /** 合集/短剧的分集列表（第一页，足够电视端选集与连播）。 */
    fun loadMixEpisodes(mixId: String, cb: (List<FeedItem>) -> Unit) {
        if (mixId.isBlank()) {
            main.post { cb(emptyList()) }
            return
        }
        val query = "$COMMON&mix_id=$mixId&cursor=0&count=50" +
            msTokenQuery() + webIdQuery() + verifyFpQuery()
        fetchSigned("/aweme/v1/web/mix/aweme/", query, "https://www.douyin.com/") { body ->
            val items = body?.let { FeedParser.parseLoose(it).items }.orEmpty()
            debug("mix $mixId n=${items.size}")
            main.post { cb(items) }
        }
    }

    private fun fetchFollow(ep: Int, kind: String) {
        if (ep != epoch || mode != MODE_FOLLOW) return
        val cursor = followCursor
        fetchSigned(FOLLOW_PATH, followQuery(cursor)) { body ->
            if (ep != epoch || mode != MODE_FOLLOW) return@fetchSigned
            val result = if (body.isNullOrEmpty()) {
                ParseResult(emptyList(), -1, 0, 0, "empty")
            } else {
                FeedParser.parseLoose(body)
            }
            debug("follow n=${result.items.size} sc=${result.statusCode}")
            runCatching {
                val next = JSONObject(body ?: "").optLong("cursor", 0L)
                if (next > cursor) followCursor = next
            }
            if (result.items.isNotEmpty()) main.post { callback.onFeed(result.items) }
        }
    }

    private fun msTokenQuery(): String {
        val token = Bogus.cookie("msToken")
        return if (token.isEmpty()) "" else "&msToken=" + urlEncode(token)
    }

    /**
     * Web risk control ties the request to the browser fingerprint cookie
     * `s_v_web_id`; the page echoes it as `verifyFp`/`fp`. A session that has
     * the cookie but omits the parameters is answered with
     * `search_nil_info.verify_check` and no results.
     */
    private fun verifyFpQuery(): String {
        val fp = Bogus.cookie("s_v_web_id").ifEmpty { Bogus.cookie("verifyFp") }
        if (fp.isEmpty()) return ""
        val enc = urlEncode(fp)
        return "&verifyFp=$enc&fp=$enc"
    }

    private fun webIdQuery(): String {
        // mcs 注册拿到的 webid 最新，优先用它；Cookie 里的可能早就过期，
        // 带旧值请求会被回 verify_check。
        val id = Bogus.cachedWebId().ifEmpty { Bogus.cookie("webid") }
        return if (id.isEmpty()) "" else "&webid=" + urlEncode(id)
    }
    // ------------------------------------------------------------------ search

    /**
     * Keyword to videos, paged.
     *
     * The `/stream/` endpoint answers with several length-prefixed JSON chunks
     * (`<hex byte length>\r\n<json>\r\n`), each carrying a slice of `data`.
     * Page 0 needs no signature; pages >= 1 replay `log_pb.impr_id` as
     * `search_id`. [pages] is how many 20-item pages to pull at most; sections
     * stay on one page, an interactive search pulls three.
     */
    private fun searchItems(
        keyword: String,
        pages: Int = 1,
        startOffset: Int = 0,
        startSearchId: String = "",
        onCursor: ((offset: Int, searchId: String) -> Unit)? = null,
        cb: (ParseResult) -> Unit
    ) {
        Thread {
            val encoded = urlEncode(keyword)
            var final = ParseResult(emptyList(), -1, 0, 0, "empty")
            var emitted = false
            for ((path, channel, single) in SEARCH_TARGETS) {
                val merged = LinkedHashMap<String, FeedItem>()
                var status = 0
                var searchId = startSearchId
                var nilType = ""
                var page = 0
                var more = true
                var riskBlocked = false
                while (page < pages && more) {
                    val bytes =
                        fetchSearchPage(path, encoded, channel, single, startOffset + page * 20, searchId)
                    if (bytes == null || bytes.isEmpty()) {
                        debug("search $channel p$page empty-body")
                        break
                    }
                    var pageItems = 0
                    var pageMore = false
                    var chunkCount = 0
                    for (body in decodeStreamChunks(bytes)) {
                        if (!body.startsWith("{")) continue
                        chunkCount++
                        val parsed = FeedParser.parseSearch(body)
                        if (parsed.statusCode >= 0) status = parsed.statusCode
                        if (searchId.isEmpty()) searchId = searchIdOf(body)
                        if (hasMore(body)) pageMore = true
                        val nil = nilInfoOf(body)
                        if (nil.isNotEmpty()) nilType = nil
                        for (item in parsed.items) {
                            if (!merged.containsKey(item.id)) merged[item.id] = item
                        }
                        pageItems += parsed.items.size
                    }
                    debug(
                        "search $channel p$page bytes=${bytes.size} sc=$status " +
                            "n=$pageItems chunks=$chunkCount" +
                            (if (nilType.isEmpty()) "" else " nil=$nilType")
                    )
                    if (status == 2483) break
                    // verify_check 是会话级风控：这一页没有结果就不要再翻页，
                    // 继续请求只会把后续搜索也一起标脏。
                    if (merged.isEmpty() && nilType.startsWith("verify_check")) {
                        riskBlocked = true
                        break
                    }
                    more = pageMore && pageItems > 0
                    page++
                    if (merged.isNotEmpty()) {
                        // First page paints immediately, later pages grow the list.
                        val snap = ParseResult(
                            ArrayList(merged.values), status, merged.size, 0, "pages=$page"
                        )
                        final = snap
                        emitted = true
                        onCursor?.invoke(startOffset + page * 20, searchId)
                        main.post { cb(snap) }
                    }
                    if (more && page < pages) Thread.sleep(250)
                }
                if (status == 2483 || riskBlocked) {
                    final = ParseResult(
                        emptyList(), 2483, 0, 0, if (riskBlocked) "verify_check" else "login"
                    )
                    break
                }
                if (merged.isNotEmpty()) {
                    // Remember where to continue: the stream endpoint wants the
                    // same search_id plus the next 20-item offset.
                    synchronized(this@NativePump) {
                        moreKeyword = keyword
                        moreEncoded = encoded
                        moreSearchId = searchId
                        moreOffset = startOffset + page * 20
                        moreHas = more
                    }
                    break
                }
            }
            if (!emitted) main.post { cb(final) }
        }.apply { isDaemon = true }.start()
    }

    private fun fetchSearchPage(
        path: String,
        encoded: String,
        channel: String,
        single: Boolean,
        offset: Int,
        searchId: String
    ): ByteArray? {
        val q = "keyword=$encoded&search_channel=$channel&enable_history=1" +
            "&search_source=normal_search&query_correct_type=1&is_filter_search=0" +
            "&from_group_id=&disable_rs=0&offset=$offset&count=20&need_filter_settings=1" +
            (if (single) "&list_type=single" else "") +
            (if (searchId.isNotEmpty()) "&search_id=" + urlEncode(searchId) else "") +
            verifyFpQuery() +
            webIdQuery() +
            "&device_platform=webapp&aid=6383&channel=channel_pc_web&pc_client_type=1" +
            "&version_code=190600&version_name=19.6.0&cookie_enabled=true&platform=PC" +
            "&browser_language=zh-CN&browser_platform=Win32&browser_name=Chrome" +
            "&browser_version=131.0.0.0&browser_online=true&engine_name=Blink" +
            "&engine_version=131.0.0.0&os_name=Windows&os_version=10&cpu_core_num=8" +
            "&device_memory=8&screen_width=800&screen_height=600" +
            "&downlink=10&effective_type=4g&round_trip_time=150"
        return NativeApi.getBytesSync(
            "$ORIGIN$path?$q",
            "$ORIGIN/search/" + urlEncode(encoded)
        )
    }

    /**
     * Split the stream answer into its JSON payloads. Each chunk header is the
     * payload length **in bytes** (hex) followed by CRLF, so this must run on
     * the raw bytes rather than a decoded String.
     */
    private fun decodeStreamChunks(bytes: ByteArray): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < bytes.size) {
            while (i < bytes.size && bytes[i].toInt().toChar().isWhitespace()) i++
            val headStart = i
            while (i < bytes.size && bytes[i] != ' '.code.toByte() &&
                bytes[i] != '\r'.code.toByte() && bytes[i] != '\n'.code.toByte()
            ) i++
            val len = String(bytes, headStart, i - headStart, Charsets.US_ASCII)
                .trim().toIntOrNull(16) ?: break
            if (len <= 0) break
            // Header ends at CRLF (space-separated framing is accepted too).
            if (i < bytes.size && bytes[i] == ' '.code.toByte()) i++ else {
                while (i < bytes.size && bytes[i] != '\n'.code.toByte()) i++
                i++
            }
            if (i + len > bytes.size) break
            out.add(String(bytes, i, len, Charsets.UTF_8))
            i += len
        }
        return out
    }

    /** `log_pb.impr_id` of a search answer, replayed as `search_id` for page 2+. */
    private fun searchIdOf(body: String): String = runCatching {
        JSONObject(body).optJSONObject("log_pb")?.optString("impr_id").orEmpty()
    }.getOrDefault("")

    private fun hasMore(body: String): Boolean = runCatching {
        when (val v = JSONObject(body).opt("has_more")) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            else -> v?.toString() == "true"
        }
    }.getOrDefault(false)

    /** Why a search came back empty; `verify_check` means risk control. */
    private fun nilInfoOf(body: String): String = runCatching {
        val o = JSONObject(body).optJSONObject("search_nil_info") ?: return ""
        o.optString("search_nil_type") + "/" + o.optString("search_nil_item")
    }.getOrDefault("")

    // -------------------------------------------------------------------- http

    /** Signed GET on a worker thread. Runs the whole sign + fetch off the UI. */
    private fun fetchSigned(
        path: String,
        query: String,
        referer: String? = null,
        cb: (String?) -> Unit
    ) {
        Thread { cb(signedGet(path, query, referer)) }.apply { isDaemon = true }.start()
    }

    /**
     * GET with `a_bogus` + secsdk. Blocks; call from a worker thread.
     * `a_bogus` covers the query *before* it is appended, secsdk covers the
     * query with the timestamp - exactly the order the web client uses.
     */
    private fun signedGet(path: String, query: String, referer: String? = null): String? {
        val uifid = ensureUifid()
        var url = "$ORIGIN$path?$query"
        val ab = Abogus.abogus(query, "", Bogus.UA)
        if (ab.isNotEmpty()) url += "&a_bogus=" + urlEncode(ab)
        if (uifid.isNotEmpty()) url = Abogus.signUrl(url, uifid, System.currentTimeMillis() / 1000)
        return NativeApi.getSync(url, referer)
    }

    /** Form POST (收藏 is POST-only). Blocks; call from a worker thread. */
    private fun signedPost(path: String, query: String, body: String, referer: String): String? {
        val uifid = ensureUifid()
        var url = "$ORIGIN$path?$query"
        val ab = Abogus.abogus(query, body, Bogus.UA)
        if (ab.isNotEmpty()) url += "&a_bogus=" + urlEncode(ab)
        if (uifid.isNotEmpty()) url = Abogus.signUrl(url, uifid, System.currentTimeMillis() / 1000)
        return NativeApi.postFormSync(url, body, referer)
    }

    /**
     * douyin mints `UIFID_TEMP` on the first API answer of a session and then
     * refuses every signed endpoint until it is echoed back. One anonymous
     * recommendation call is enough to obtain it.
     */
    private fun ensureUifid(): String {
        synchronized(this) {
            val have = Bogus.cookie("UIFID_TEMP").ifEmpty { Bogus.cookie("UIFID") }
            if (have.isNotEmpty()) return have
            NativeApi.getSync("$ORIGIN$TAB_PATH?$COMMON&count=4")
            return Bogus.cookie("UIFID_TEMP").ifEmpty { Bogus.cookie("UIFID") }
        }
    }

    private fun fetchSelfSecUid(): String {
        var body = NativeApi.getSync("$ORIGIN$SELF_PATH?$COMMON")
        var uid = runCatching {
            JSONObject(body ?: "").optJSONObject("user")?.optString("sec_uid").orEmpty()
        }.getOrDefault("")
        if (uid.isEmpty()) {
            // 未签名请求会被拒；补一次带 a_bogus/secsdk 的请求再判断。
            body = signedGet(SELF_PATH, COMMON)
            uid = runCatching {
                JSONObject(body ?: "").optJSONObject("user")?.optString("sec_uid").orEmpty()
            }.getOrDefault("")
        }
        if (uid.isNotEmpty()) selfSecUid = uid
        return uid
    }

    /**
     * 登录态体检：抖音的 2483 实际含义是“请先登录，再继续搜索吧”，不是签名错误。
     * 搜索与作者主页都要求登录，所以启动时探测一次，失效就明确提示重新扫码。
     */
    fun checkLogin(cb: (Boolean) -> Unit) {
        Thread {
            val ok = fetchSelfSecUid().isNotEmpty()
            main.post { cb(ok) }
        }.apply { isDaemon = true }.start()
    }

    // ------------------------------------------------------------------ tools

    private fun parse(body: String?): ParseResult =
        if (body.isNullOrEmpty()) ParseResult(emptyList(), -1, 0, 0, "empty")
        else FeedParser.parseSearch(body)

    private fun parseLoose(body: String?): ParseResult =
        if (body.isNullOrEmpty()) ParseResult(emptyList(), -1, 0, 0, "empty")
        else FeedParser.parseLoose(body)

    private fun urlEncode(value: String): String =
        runCatching { URLEncoder.encode(value, "UTF-8") }.getOrDefault(value)

    private fun status(text: String) {
        Log.d(TAG, text)
        main.post { callback.onStatus(text) }
    }

    private fun debug(line: String) {
        Log.d(TAG, line)
        main.post { callback.onDebug(line) }
    }
}
