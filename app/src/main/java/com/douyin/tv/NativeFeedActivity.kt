package com.douyin.tv

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.webkit.CookieManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.douyin.tv.pump.FeedCache
import com.douyin.tv.pump.FeedItem
import com.douyin.tv.pump.FeedPump
import com.douyin.tv.pump.NativePump
import com.douyin.tv.ui.GlyphView
import com.douyin.tv.ui.SpinnerArcView
import com.douyin.tv.utils.CookieHelper
import com.douyin.tv.utils.ThumbLoader
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.ArrayDeque

/**
 * Native playback: ExoPlayer renders the video, the hidden [FeedPump] WebView
 * only supplies feed JSON. This is the mode that actually fixes stutter on
 * low-end TVs, because the page never renders video or scrolls a DOM.
 */
class NativeFeedActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "NativeFeed"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val OVERLAY_HIDE_MS = 4_000L
        private const val SEEK_STEP_MS = 10_000L
        /** 传统模式底部工具栏的自动隐藏时间。 */
        private const val TRAY_HIDE_MS = 4_000L
        private val SPEEDS =
            listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
        private val ASPECT_LABELS = listOf("适应屏幕", "拉伸全屏", "裁剪填满")
        private val ASPECT_MODES = listOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT,
            AspectRatioFrameLayout.RESIZE_MODE_FILL,
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        )
        /** 播放模式：feed = 视频流（↑↓切视频），tray = 传统（OK/↓呼出工具栏）。 */
        private const val MODE_FEED = "feed"
        private const val MODE_TRAY = "tray"
        private val ACCENT = Color.parseColor("#FE2C55")

        /** 第12集 / 第3期 / 第十二部 … */
        private val DRAMA_EPISODE =
            Regex("第[0-9一二三四五六七八九十百]{1,3}[集期部]")

        private const val FOCUS_SCALE = 1.06f
        private const val NAV_FOCUS_SCALE = 1.03f
        private const val FOCUS_ANIM_MS = 150L
        /**
         * Upper bound of one wall. The recommendation endpoint never stops
         * answering, and every extra batch means another full parse, a
         * notifyDataSetChanged and a SharedPreferences rewrite - at ~18k items
         * that is what made tab switches feel frozen.
         */
        private const val MAX_CATALOG = 240
        private const val HOME_TAB = 0
        private const val HOME_GRID = 1
        /** Focus sits on the 我的 sub-tab strip (作品/喜欢/收藏). */
        private const val HOME_MINE = 2
        private const val MINE_TAB = 5
        private val MINE_SECTIONS = listOf("作品", "喜欢", "收藏")
        private val MINE_LABELS = listOf("作品", "喜欢", "收藏")
        private const val ID_COVER = 1001
        private const val ID_TITLE = 1002
        private const val ID_AUTHOR = 1003
        private const val ID_SKELETON = 1004
        private const val ID_CARD = 1005
        private const val SKELETON_COUNT = 8

        /**
         * One dark palette for the whole app: charcoal tiers for depth, a single
         * hairline colour, and red kept for brand accents only. Using named
         * constants stops every panel from inventing its own near-black.
         */
        private val C_BG_TOP = Color.parseColor("#101015")
        private val C_BG = Color.parseColor("#08080B")
        private val C_SURFACE = Color.parseColor("#16161C")
        private val C_SURFACE_FOCUS = Color.parseColor("#1F1F27")
        private val C_PANEL = Color.parseColor("#111117")
        private val C_HAIRLINE = Color.parseColor("#2A2A33")
        private val C_HAIRLINE_SOFT = Color.parseColor("#212129")
        private val C_TEXT = Color.parseColor("#F4F4F7")
        private val C_TEXT_2 = Color.parseColor("#A7A7B2")
        private val C_TEXT_3 = Color.parseColor("#70707C")
        private val C_COVER = Color.parseColor("#1A1A21")
    }

    private lateinit var root: FrameLayout
    private lateinit var pumpHost: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var infoPanel: LinearLayout
    private lateinit var authorText: TextView
    private lateinit var descText: TextView
    private lateinit var statusText: TextView
    private lateinit var hintText: TextView
    private lateinit var diagText: TextView
    /** Actual decoded picture size, shown in the playback info panel. */
    private lateinit var resText: TextView
    private lateinit var bufferingBar: android.widget.ProgressBar

    private lateinit var menuOverlay: FrameLayout
    private lateinit var menuPanel: LinearLayout
    private lateinit var searchOverlay: FrameLayout
    private lateinit var searchInput: EditText
    private lateinit var resultsOverlay: FrameLayout
    private lateinit var resultsTitle: TextView
    private lateinit var resultsList: GridView
    private lateinit var resultsEmpty: TextView
    private lateinit var resultsHint: TextView
    private lateinit var authorChip: TextView
    private lateinit var tabBar: LinearLayout
    /** 左侧导航栏的一行：红色指示条 + 图标 + 标签（SmartTube 风格）。 */
    private data class NavItem(
        val root: LinearLayout,
        val label: TextView,
        val bar: View,
        val icon: GlyphView
    )
    private val navItems = ArrayList<NavItem>()

    /** Phone QR entry for the search box (LAN, no account needed). */
    private var lanServer: LanSearchServer? = null
    /** 分享链接解析的序号，用来丢弃过期结果与超时提示。 */
    private var sharedToken = 0
    private var shareResolver: ShareResolver? = null
    private lateinit var lanQr: ImageView
    private lateinit var lanHint: TextView

    /** Browse layer: tab strip + cover wall. Shown on launch, hidden in playback. */
    private lateinit var homeView: LinearLayout
    private lateinit var homeGrid: GridView
    private lateinit var homeEmpty: TextView
    private var homeCardWidth = 0

    /** A+C hybrid: focused card's details sit in a right hand panel. */
    private lateinit var detailPanel: LinearLayout
    private lateinit var detailCover: ImageView
    private lateinit var detailTitle: TextView
    private lateinit var detailAuthor: TextView
    private lateinit var detailMeta: TextView
    private lateinit var detailHint: TextView

    /** 我的 sub-tabs, mirroring douyin's own profile sections. */
    private lateinit var mineBar: LinearLayout
    private val mineItems = ArrayList<TextView>()
    private var mineSection = 0

    /** Everything the current tab has delivered; the wall is rendered from it. */
    private val catalog = ArrayList<FeedItem>()
    /** Background-prefetched 关注 walls, keyed by tab index. */
    private val warmFeeds = HashMap<Int, List<FeedItem>>()
    private var inPlayer = false
    private var lastSeekAt = 0L
    /** Preferred rendition requested from /aweme/v1/play/. */
    private var qualityRatio = "1080p"
    /** 默认最高档位：1080p / 1440p(2K) / 2160p(4K)。 */
    private var maxQuality = "1440p"
    /** 记忆续播开关。 */
    private var resumeEnabled = true
    /** 播放模式（feed/tray），持久化在 player/mode。 */
    private var playMode = MODE_FEED
    /** 传统模式工具栏状态。 */
    private lateinit var trayOverlay: FrameLayout
    private lateinit var trayPanel: LinearLayout
    private lateinit var trayProgress: android.widget.ProgressBar
    private lateinit var trayTime: TextView
    private data class TrayBtn(val root: LinearLayout, val icon: GlyphView, val label: TextView)
    private val trayButtons = ArrayList<TrayBtn>()
    private var trayVisible = false
    private var trayIndex = 0
    /** 0 适应屏幕 / 1 拉伸 / 2 裁剪。 */
    private var aspectIndex = 0
    /** 循环连播：片单播完后从头再来。 */
    private var loopPlaylist = false
    /** 倍速下标，对应 [SPEEDS]。 */
    private var speedIndex = 1
    /** 选集浮层。 */
    private lateinit var episodeOverlay: FrameLayout
    private lateinit var episodeList: ListView
    private lateinit var episodeTitle: TextView
    private var episodeIndex = 0
    private var episodeVisible = false
    /** Ordered play URL candidates for the current video (url, headers, label). */
    private var attempts: List<Triple<String, HashMap<String, String>, String>> = emptyList()
    private var attemptIndex = 0
    /** Consecutive unplayable items; any successful frame resets it. */
    private var skipStreak = 0
    /** Playback was started from the search grid, so BACK returns there. */
    private var fromResults = false
    /** 上一次按返回键的时间；2 秒内再按一次才真正退出播放。 */
    private var backPressedAt = 0L
    /** 3:4 竖版封面，列数按屏宽自适应（TV 5 列 / 手机预览 4 列）。 */
    private var gridCols = 4
    private var homeFocus = HOME_GRID
    private var homeIndex = 0
    /** Focus memory per tab, so hopping back lands on the video you left. */
    private val tabFocusMemory = HashMap<Int, Int>()
    /** First screen still loading: the grid shows grey skeleton cards. */
    private var wallLoading = false
    /**
     * 刷新进行中：旧墙先保留，第一批新内容到达时才整墙替换。
     * 这样接口超时/风控时，用户看到的是旧内容而不是“暂无可播放”。
     */
    private var refreshPending = false
    private val refreshTimeout = Runnable {
        if (!refreshPending) return@Runnable
        refreshPending = false
        status("刷新超时，已保留原有内容 · 菜单键可重试")
    }
    private var tabFocusIndex = 0
    /** Pending auto-switch while the user keeps hopping left/right. */
    private var pendingTabSwitch: Runnable? = null

    /** One entry of the top tab strip; order matches douyin's own nav. */
    private data class TabSpec(
        val label: String,
        val url: String,
        val autoFetch: Boolean = true,
        /** Non-empty when the tab is fed by keyword search (no web feed API). */
        val keywords: List<String> = emptyList(),
        /** Login-only sections: show that instead of a silent empty wall. */
        val needsLogin: Boolean = false
    )

    private val tabs = listOf(
        TabSpec("精选", "https://www.douyin.com/jingxuan"),
        TabSpec("推荐", "https://www.douyin.com/?recommend=1"),
        TabSpec(
            "放映厅", "https://www.douyin.com/theater", autoFetch = false,
            keywords = listOf(
                "电影解说", "电影推荐", "高分电影", "科幻电影", "动作电影",
                "悬疑电影", "犯罪电影", "喜剧电影", "战争电影", "恐怖电影",
                "爱情电影", "经典电影", "影视剪辑", "电影片段", "华语电影",
                "动画电影"
            )
        ),
        TabSpec(
            "短剧", "https://www.douyin.com/short-play", autoFetch = false,
            // The generic feed answers 1-2 clips per call and almost none of
            // them are episodes, so this tab is fed by drama keywords instead.
            // 词池要够大：每次刷新整段换词，才能真的换一批内容。
            keywords = listOf(
                "短剧", "短剧推荐", "短剧全集", "霸道总裁短剧", "逆袭短剧",
                "古装短剧", "甜宠短剧", "都市短剧", "战神短剧", "重生短剧",
                "复仇短剧", "赘婿短剧", "穿越短剧", "豪门短剧", "悬疑短剧",
                "搞笑短剧", "打脸短剧", "家庭短剧"
            )
        ),
        TabSpec("关注", "https://www.douyin.com/follow", autoFetch = false, needsLogin = true),
        TabSpec("我的", "https://www.douyin.com/user/self", autoFetch = false, needsLogin = true)
    )
    private var currentTab = 0

    private val loginLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            // Cookies changed, so the pump must restart inside the new session.
            CookieHelper.saveCookies(this, "https://www.douyin.com")
            sessionDead = false
            searchLoginBroken = false
            resetQueue()
            pump?.stop()
            pump = createPump()
            pump?.start()
            status("登录成功")
            ui.postDelayed({ pump?.prefetchLoginFeeds() }, 8_000)
            // A login-only section can now load its own content.
            val spec = tabs.getOrNull(currentTab)
            if (spec != null && spec.needsLogin) {
                ui.postDelayed({ selectTab(currentTab) }, 1_500)
            }
            if (retrySearchAfterLogin) {
                retrySearchAfterLogin = false
                val kw = searchKeyword
                // Give the rebuilt page a moment, then repeat the same search.
                if (kw.isNotEmpty()) ui.postDelayed({ startSearch(kw) }, 4_000)
            }
        } else {
            retrySearchAfterLogin = false
            status("已取消登录")
        }
    }

    /** Search hits, shown as a pickable list instead of an endless feed. */
    private val resultsAdapter = object : BaseAdapter() {
        override fun getCount(): Int = currentResults().size
        override fun getItem(position: Int): Any? = currentResults().getOrNull(position)
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val card = convertView as? FrameLayout ?: makeCardView()
            // A page refresh can clear the list between a layout pass and this
            // call; an out-of-range index used to crash the whole activity.
            val item = currentResults().getOrNull(position) ?: return card
            bindCard(card, item, position == resultIndex && !chipFocused)
            return card
        }
    }
    /**
     * Cover wall: one card per delivered video, red-fruit-TV style - thumbnail,
     * two caption lines, author, accent border on the focused card. Focus lives
     * in [homeIndex] instead of the view tree so the grid never loses its place.
     */
    private val homeAdapter = object : BaseAdapter() {
        override fun getCount(): Int =
            if (catalog.isEmpty() && wallLoading) SKELETON_COUNT else catalog.size
        override fun getItem(position: Int): Any = catalog[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            if (catalog.isEmpty() && wallLoading) {
                return convertView?.takeIf { it.id == ID_SKELETON } ?: makeSkeletonView()
            }
            // A skeleton row may be recycled into a real row; only reuse views
            // that were built by makeCardView (otherwise findViewById is null).
            val card = (convertView as? FrameLayout)?.takeIf { it.id == ID_CARD }
                ?: makeCardView()
            bindCard(card, catalog[position], position == homeIndex && homeFocus == HOME_GRID)
            return card
        }
    }

    /** Neutral placeholder card shown until the first real videos arrive. */
    private fun makeSkeletonView(): FrameLayout = FrameLayout(this).apply {
        id = ID_SKELETON
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#14141A"))
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), Color.parseColor("#1FFFFFFF"))
        }
        addView(LinearLayout(this@NativeFeedActivity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(10))
            addView(View(this@NativeFeedActivity).apply {
                setBackgroundColor(Color.parseColor("#1B1B22"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    homeCardWidth * 4 / 3
                )
            })
            addView(View(this@NativeFeedActivity).apply {
                setBackgroundColor(Color.parseColor("#22222A"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(9)
                ).apply { topMargin = dp(10) }
            })
            addView(View(this@NativeFeedActivity).apply {
                setBackgroundColor(Color.parseColor("#1C1C24"))
                layoutParams = LinearLayout.LayoutParams(
                    dp(72), dp(8)
                ).apply { topMargin = dp(7) }
            })
        })
    }

    /** Poster card shared by the wall and the search results grid. 3:4 portrait. */
    private fun makeCardView(): FrameLayout = FrameLayout(this).apply {
        id = ID_CARD
        addView(LinearLayout(this@NativeFeedActivity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(10))
            addView(ImageView(this@NativeFeedActivity).apply {
                id = ID_COVER
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(C_COVER)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    homeCardWidth * 4 / 3
                )
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, outline: android.graphics.Outline) {
                        outline.setRoundRect(0, 0, v.width, v.height, dp(14).toFloat())
                    }
                }
            })
            addView(TextView(this@NativeFeedActivity).apply {
                id = ID_TITLE
                setTextColor(C_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 2
                minLines = 2
                setLineSpacing(dp(2).toFloat(), 1f)
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(9), 0, 0)
            })
            addView(TextView(this@NativeFeedActivity).apply {
                id = ID_AUTHOR
                setTextColor(C_TEXT_3)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                setPadding(0, dp(5), 0, 0)
            })
        })
    }

    private fun bindCard(card: FrameLayout, item: FeedItem, selected: Boolean) {
        card.background = cardBackground(selected)
        // tv-samples focus: 1.06 lift with a 150 ms tween. Reset happens on
        // every bind so a recycled cell can never keep a stale scale.
        val target = if (selected) FOCUS_SCALE else 1f
        card.animate().cancel()
        if (card.scaleX != target) {
            card.animate().scaleX(target).scaleY(target)
                .setDuration(FOCUS_ANIM_MS).start()
        }
        card.elevation = if (selected) dp(14).toFloat() else 0f
        ThumbLoader.load(card.findViewById(ID_COVER), item.cover)
        card.findViewById<TextView>(ID_TITLE).text = item.desc.ifBlank { "无标题" }
        card.findViewById<TextView>(ID_AUTHOR).text =
            if (item.author.isBlank()) "抖音" else "@${item.author}"
    }

    private fun cardBackground(selected: Boolean): GradientDrawable = GradientDrawable().apply {
        setColor(if (selected) Color.parseColor("#1E1E25") else Color.parseColor("#15151B"))
        cornerRadius = dp(16).toFloat()
        // Hairline is 8% white instead of a hard grey line; focus is a clean
        // white ring, so focused/selected can never be confused.
        if (selected) {
            setStroke(dp(3), Color.WHITE)
        } else {
            setStroke(dp(1), Color.parseColor("#14FFFFFF"))
        }
    }

    /** Right panel of the A+C hybrid: details follow the focused card. */
    private fun buildDetailPanel() {
        detailPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = GradientDrawable().apply {
                setColor(C_PANEL)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), C_HAIRLINE_SOFT)
            }
            // INVISIBLE keeps the reserved column, so cards never resize when
            // the first item arrives.
            visibility = View.INVISIBLE
        }
        detailCover = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(C_COVER)
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, v.width, v.height, dp(10).toFloat())
                }
            }
        }
        // The poster takes whatever vertical space the text block leaves, so the
        // author/index/hint lines can never be pushed out of the panel.
        detailPanel.addView(
            detailCover,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { bottomMargin = dp(12) }
        )
        detailTitle = TextView(this).apply {
            setTextColor(C_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setLineSpacing(dp(3).toFloat(), 1f)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        detailPanel.addView(detailTitle)
        detailAuthor = TextView(this).apply {
            setTextColor(C_TEXT_2)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(8), 0, 0)
        }
        detailPanel.addView(detailAuthor)
        detailMeta = TextView(this).apply {
            setTextColor(C_TEXT_3)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(6), 0, 0)
        }
        detailPanel.addView(detailMeta)
        // Hairline before the key hints separates "content" from "controls".
        detailPanel.addView(View(this).apply {
            setBackgroundColor(C_HAIRLINE_SOFT)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
            ).apply { topMargin = dp(12) }
        })
        detailHint = TextView(this).apply {
            text = "OK 播放 · 长按 OK 进入作者主页"
            setTextColor(C_TEXT_3)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(dp(5).toFloat(), 1f)
            setPadding(0, dp(10), 0, 0)
        }
        detailPanel.addView(detailHint)
    }

    private fun updateDetailPanel() {
        if (!::detailPanel.isInitialized) return
        val item = catalog.getOrNull(homeIndex)
        if (item == null) {
            // Nothing to preview: hide the whole panel instead of showing an
            // empty "抖音TV" placeholder card.
            detailPanel.visibility = View.INVISIBLE
            detailCover.setImageDrawable(null)
            return
        }
        detailPanel.visibility = View.VISIBLE
        detailTitle.text = item.desc.ifBlank { "无标题" }
        val fans = fansLabel(item.followerCount)
        detailAuthor.text = buildString {
            append(if (item.author.isBlank()) "抖音" else "@${item.author}")
            if (fans.isNotEmpty()) append(" · $fans 粉丝")
        }
        val age = agoLabel(item.createTime)
        detailMeta.text = buildString {
            append("#${homeIndex + 1} / ${catalog.size}")
            if (age.isNotEmpty()) append(" · $age")
        }
        // Portrait posters must not be cropped to a landscape strip: show the
        // whole frame (fit) and fall back to fill for normal 16:9 covers.
        detailCover.scaleType = ImageView.ScaleType.CENTER_CROP
        ThumbLoader.load(detailCover, item.cover) { ratio ->
            detailCover.scaleType = if (ratio < 0.9f) {
                ImageView.ScaleType.FIT_CENTER
            } else {
                ImageView.ScaleType.CENTER_CROP
            }
        }
    }

    private fun agoLabel(ct: Long): String {
        if (ct <= 0) return ""
        val d = (System.currentTimeMillis() / 1000 - ct).coerceAtLeast(0)
        return when {
            d < 3600 -> "${(d / 60).coerceAtLeast(1)}分钟前"
            d < 86_400 -> "${d / 3600}小时前"
            d < 86_400 * 30 -> "${d / 86_400}天前"
            d < 86_400 * 365 -> "${d / (86_400 * 30)}个月前"
            else -> "${d / (86_400 * 365)}年前"
        }
    }

    private fun fansLabel(n: Int): String = when {
        n >= 10_000 -> String.format("%.1f万", n / 10_000f)
        n > 0 -> "$n"
        else -> ""
    }

    private fun refreshHome() {
        homeAdapter.notifyDataSetChanged()
        homeEmpty.visibility = if (catalog.isEmpty()) View.VISIBLE else View.GONE
        homeGrid.setSelection(homeIndex)
        updateTabHighlight()
        updateDetailPanel()
    }

    private val menuItems = mutableListOf<View>()
    private var menuVisible = false
    private var menuIndex = 0
    /** 0 = 主菜单, 1 = 播放设置, 2 = 账号与登录, 3 = 数据与诊断, 4 = 关于。 */
    private var menuMode = 0
    /** 一行菜单：标题 + 右侧当前值（空值不显示）。 */
    private data class MenuRow(
        val title: String,
        val value: String = "",
        val action: () -> Unit
    )
    private val menuRows = mutableListOf<MenuRow>()
    private lateinit var menuScroll: android.widget.ScrollView

    /** Locally kept play history (most recent first), shown from 设置. */
    private val watchHistory = ArrayList<FeedItem>()
    private var historyMode = false
    /** Position to restore when the current video becomes ready. */
    private var resumePos = 0L

    private var player: ExoPlayer? = null
    private var pump: NativePump? = null

    private val ui = Handler(Looper.getMainLooper())

    private val pending = ArrayDeque<FeedItem>()
    private val history = ArrayList<FeedItem>()
    private val seen = HashSet<String>()
    private val diagLines = ArrayDeque<String>()
    private var cursor = -1
    private var current: FeedItem? = null
    /** 分享链接带的合集分集；非空时播放器的选集/上下集都走它。 */
    private var shareMix: List<FeedItem> = emptyList()
    private var shareMixName = ""
    /** 详情接口返回的合集信息，playSharedItem 时消费。 */
    private var pendingShare: NativePump.ShareDetail? = null
    /** WebView 兜底路径解析出的合集信息（快路径失败时用）。 */
    private var pendingMixId = ""
    private var pendingMixName = ""
    /** 分享解析是否仍在进行（分段进度提示用）。 */
    @Volatile
    private var sharePending = false
    private var autoHideOverlay = true
    private var searchKeyword = ""
    private var searchHits = 0
    private var retrySearchAfterLogin = false
    /** A search is in flight; the empty grid shows progress instead of "none". */
    private var searching = false
    /** 抖音以 2483 拒绝搜索：Cookie 还在，但登录态已经失效。 */
    private var searchLoginBroken = false
    private var resultIndex = 0
    private val searchResults = ArrayList<FeedItem>()

    /** Author profile mode: the same grid shows one author's posts. */
    private var authorMode = false
    private var authorFromPlayer = false
    /** Author page opened from the cover wall: BACK returns to the wall. */
    private var authorFromWall = false
    /** A long OK press already opened the author page; the release must not play. */
    private var okLongPressed = false
    /** 只有“在墙面上按下过 OK”才允许抬起时起播，避免菜单里按 OK 后误播。 */
    private var okArmed = false
    /** 遥控器 OK 的起播延迟：等长按判定，也兜底没有 ACTION_UP 的遥控器。 */
    private val okTapRun = Runnable {
        if (okArmed && !inPlayer && !menuVisible && homeFocus == HOME_GRID && !okLongPressed) {
            okArmed = false
            handleHomeKey(KeyEvent.KEYCODE_DPAD_CENTER)
        }
    }
    private var authorName = ""
    private var authorSecUid = ""
    private val authorResults = ArrayList<FeedItem>()
    private val searchAuthors = ArrayList<AuthorHit>()
    private var chipFocused = false

    /**
     * Bumped on every author request (and on every delivered answer), so a
     * late watchdog or a stale response from the previous author is ignored.
     */
    private var authorSeq = 0
    private var authorFailed = false

    /** List the grid currently renders. */
    private fun currentResults(): List<FeedItem> =
        if (authorMode) authorResults else searchResults

    private val hideOverlayTask = Runnable { setOverlayVisible(false) }
    private val hideStatusTask = Runnable { statusText.visibility = View.GONE }

    // —— 手机投递「接收中」卡片：等待期间常驻，有结果才消失 ——
    private var shareCard: FrameLayout? = null
    private var shareScrim: View? = null
    private var shareSpinner: SpinnerArcView? = null
    private var shareTitle: TextView? = null
    private var sharePhase: TextView? = null
    private var shareElapsed: TextView? = null
    private var shareCardFailed = false
    private var shareRetry: (() -> Unit)? = null
    private var shareCardStartAt = 0L

    private val shareTick = object : Runnable {
        override fun run() {
            val card = shareCard ?: return
            if (card.visibility != View.VISIBLE || shareCardFailed) return
            val sec = (System.currentTimeMillis() - shareCardStartAt) / 1000
            shareElapsed?.text = "${sec.coerceAtLeast(0)}s"
            ui.postDelayed(this, 500)
        }
    }

    // -------------------------------------------------------------- lifecycle

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        setupFullScreen()

        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(UA)
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(mapOf("Referer" to "https://www.douyin.com/"))

        // 2GB boxes keep the short buffers; low-RAM boxes get 8s/20s.
        val lowRam = (getSystemService(android.app.ActivityManager::class.java))
            ?.isLowRamDevice == true
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (lowRam) 8_000 else 12_000,
                if (lowRam) 20_000 else 30_000,
                800, 1_500
            )
            .build()

        // Decoder fallback: many TV SoCs ship a flaky hardware HEVC/H.264
        // decoder. Without this flag ExoPlayer gives up after one failed init
        // (black screen + endless "换源重试"), with it the next decoder is tried.
        val renderers = androidx.media3.exoplayer.DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
        val exo = ExoPlayer.Builder(this, renderers)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(this).setDataSourceFactory(httpFactory)
            )
            .build()
        player = exo

        playerView.player = exo
        playerView.setShutterBackgroundColor(Color.BLACK)

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                bufferingBar.visibility =
                    if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                pushDiag("state=$state")
                if (state == Player.STATE_READY) {
                    skipStreak = 0
                    if (resumePos > 0) {
                        val p = resumePos
                        resumePos = 0L
                        exo.seekTo(p)
                        val s = p / 1000
                        status("已从 ${s / 60}:${"%02d".format(s % 60)} 继续播放")
                    }
                }
                if (state == Player.STATE_ENDED) {
                    next()
                }
            }

            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                val w = videoSize.width
                val h = videoSize.height
                if (w <= 0 || h <= 0) return
                val shortSide = minOf(w, h)
                val label = when {
                    shortSide >= 2000 -> "4K"
                    shortSide >= 1400 -> "1440P"
                    shortSide >= 1000 -> "1080P"
                    shortSide >= 700 -> "720P"
                    shortSide >= 500 -> "540P"
                    shortSide >= 300 -> "360P"
                    else -> "低清"
                }
                resText.text = "$label · ${w}×${h}"
                pushDiag("video ${w}x${h}")
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "playback error: ${error.errorCodeName}")
                pushDiag("err ${error.errorCodeName}")
                // The play endpoint is signed per request; when it refuses the
                // item, the plain CDN link from the JSON usually still works.
                // The play endpoint and the plain CDN link have different
                // vendor rules; try each representation once before skipping.
                val item = current
                if (item != null && attemptIndex + 1 < attempts.size) {
                    attemptIndex++
                    val (url, headers, label) = attempts[attemptIndex]
                    if (label.isNotEmpty()) status(label)
                    pushDiag("retry $attemptIndex $label")
                    prepareSource(url, headers)
                    return
                }
                // Skipping forever turns one unsupported codec into an endless
                // black screen, so give up after a few in a row and tell the user.
                skipStreak++
                if (skipStreak >= 3) {
                    status("该视频无法播放（${error.errorCodeName}）")
                    hintText.text = "该视频无法播放\n按返回键退出\n${error.errorCodeName}"
                    hintText.visibility = View.VISIBLE
                    // Keep the chrome on screen: an angry black frame with no
                    // hint is what made this look like a frozen app.
                    autoHideOverlay = false
                    showOverlayTemporarily()
                    return
                }
                status("当前视频无法播放，已跳到下一个")
                hintText.text = "当前视频无法播放，已跳到下一个"
                hintText.visibility = View.VISIBLE
                ui.postDelayed({ next() }, 400)
            }
        })

        CookieHelper.restoreCookies(this, "https://www.douyin.com")
        pump = createPump()
        pump?.start()
        // 搜索与作者主页都要求登录态（抖音 2483 = 请先登录）。本地 Cookie 过期时
        // 以前只会提示“被风控”，现在启动就体检一次，直接说清楚要重新登录。
        pump?.checkLogin { ok -> if (!ok) onLoginExpired() }
        // Warm 关注 while the user is still on 精选: first visit then paints
        // from memory instead of waiting for a fresh page boot.
        ui.postDelayed({ pump?.prefetchLoginFeeds() }, 6_000)
        ui.postDelayed({ pump?.prefetchLoginFeeds() }, 14_000)
        // 未登录且非低内存设备：首屏稳定后预热扫码登录页（只暖 JS 与反爬 Cookie，
        // 不预取二维码）。真正点登录时从十几秒降到 1~3 秒出码。
        ui.postDelayed({ LoginPrewarm.maybeStart(this) }, 25_000)

        // Paint the last snapshot first so a cold start is not a blank wall.
        // Snapshots from older builds could hold thousands of items (and the
        // wrong 我的 content), so they are dropped once per format change.
        val cachePrefs = getSharedPreferences("feed_cache", MODE_PRIVATE)
        getSharedPreferences("player", MODE_PRIVATE).let { pref ->
            maxQuality = pref.getString("maxQuality", "1440p") ?: "1440p"
            // 没有手动选过画质时，默认就是设定的最高档位。
            qualityRatio = pref.getString("quality", maxQuality) ?: maxQuality
            resumeEnabled = pref.getBoolean("resume", true)
        }
        // 播放模式与工具栏偏好：老版本没有这些键时回落到视频流模式。
        getSharedPreferences("player", MODE_PRIVATE).let { pref ->
            playMode = pref.getString("mode", MODE_FEED) ?: MODE_FEED
            aspectIndex = pref.getInt("aspect", 0).coerceIn(0, ASPECT_MODES.size - 1)
            speedIndex = pref.getInt("speed", 1).coerceIn(0, SPEEDS.size - 1)
            loopPlaylist = pref.getBoolean("loop", false)
        }
        playerView.resizeMode = ASPECT_MODES[aspectIndex]
        player?.setPlaybackSpeed(SPEEDS[speedIndex])
        if (cachePrefs.getInt("cache_v", 0) < 8) {
            cachePrefs.edit().clear().putInt("cache_v", 8).apply()
        }
        val startCache = cachePrefs
            .getString("tab_0", null)
            ?.let { FeedCache.fromJson(it) }
            .orEmpty()
        if (startCache.isNotEmpty()) {
            for (item in startCache) {
                if (seen.add(item.id)) catalog.add(item)
            }
            homeAdapter.notifyDataSetChanged()
            homeEmpty.visibility = View.GONE
            // The wall is painted before any feed arrives, so the right panel
            // must be filled here too - otherwise its poster stays blank until
            // the first D-pad move.
            updateDetailPanel()
        }

        // Local play history, restored before the first screen is painted.
        watchHistory.addAll(
            getSharedPreferences("history", MODE_PRIVATE)
                .getString("items", null)
                ?.let { FeedCache.fromJson(it) }
                .orEmpty()
        )

        // Launch straight into the first section's own source instead of
        // waiting for the default recommendation feed.
        val first = tabs[0]
        if (first.keywords.isNotEmpty()) pump?.loadSection(first.keywords)
        else pump?.loadTab(first.url, first.autoFetch)

        status("正在连接抖音，请稍候…")
        ui.postDelayed({ setOverlayVisible(false) }, 3_500)

        // Allow "am start ... --es kw 猫咪" (and launcher shortcuts) to search
        // straight away, without typing on a remote.
        handleSearchIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (handleShareIntent(intent)) return
        handleSearchIntent(intent)
    }

    /** 手机「分享到本应用」：取出分享文案，走与扫码投递相同的解析链路。 */
    private fun handleShareIntent(intent: Intent?): Boolean {
        if (intent?.action != Intent.ACTION_SEND) return false
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        if (text.isEmpty()) return false
        intent.removeExtra(Intent.EXTRA_TEXT)
        status("收到手机分享，正在解析…")
        root.post { playSharedLink(text) }
        return true
    }

    private fun handleSearchIntent(intent: Intent?) {
        val hex = intent?.getStringExtra("kw_hex")?.trim().orEmpty()
        val kw = (intent?.getStringExtra("kw")?.trim().orEmpty()).ifEmpty {
            if (hex.isEmpty()) "" else decodeHex(hex)
        }
        val tab = intent?.getIntExtra("tab", -1) ?: -1
        if (tab in tabs.indices) {
            intent?.removeExtra("tab")
            ui.postDelayed({ selectTab(tab) }, 1_200)
        }
        val dbgUrl = intent?.getStringExtra("url")?.trim().orEmpty()
        if (dbgUrl.isNotEmpty()) {
            intent?.removeExtra("url")
            ui.postDelayed({ pump?.loadTab(dbgUrl, true) }, 800)
            return
        }
        if (kw.isEmpty()) return
        intent?.removeExtra("kw")
        intent?.removeExtra("kw_hex")
        ui.postDelayed({ startSearch(kw) }, 2_500)
    }

    private fun decodeHex(hex: String): String = runCatching {
        val bytes = ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        String(bytes, Charsets.UTF_8)
    }.getOrDefault("")

    override fun onStart() {
        super.onStart()
        // Resume only if the user is actually inside the player; the wall must
        // stay silent even though ExoPlayer still holds the last video.
        if (inPlayer) player?.playWhenReady = true
    }

    override fun onStop() {
        super.onStop()
        saveProgress()
        player?.pause()
        // 后台不需要预热 WebView，释放它省内存。
        LoginPrewarm.stop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        ThumbLoader.trim(level)
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        lanServer?.stop()
        lanServer = null
        pump?.stop()
        player?.release()
        player = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- UI setup

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun buildUi() {
        root = FrameLayout(this).apply {
            // Very soft top light: gives the dark UI depth without looking glossy.
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(C_BG_TOP, C_BG)
            )
        }
        setContentView(root, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        // Pump first, player on top: the video surface hides the hidden page
        // while keeping it a normal, fully rendered view for Chromium.
        pumpHost = FrameLayout(this).apply {
            isFocusable = false
            isClickable = false
            setBackgroundColor(C_BG)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(pumpHost)

        playerView = PlayerView(this).apply {
            useController = false
            setShutterBackgroundColor(Color.BLACK)
            // Opaque: the pump WebView sits underneath and must never show
            // through the letterboxed area around the video.
            setBackgroundColor(C_BG)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(playerView)

        bufferingBar = android.widget.ProgressBar(this).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(ACCENT)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                dp(44), dp(44), Gravity.CENTER
            )
        }
        root.addView(bufferingBar)

        // SmartTube overlay: title + author over a soft top gradient, no box.
        infoPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(44), dp(30), dp(36), dp(28))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#C8000000"), Color.TRANSPARENT)
            )
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            )
        }
        descText = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 2
            maxWidth = (resources.displayMetrics.widthPixels * 0.60f).toInt()
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        authorText = TextView(this).apply {
            setTextColor(Color.parseColor("#B8B8C2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(6), 0, 0)
        }
        infoPanel.addView(descText)
        infoPanel.addView(authorText)
        resText = TextView(this).apply {
            setTextColor(C_TEXT_3)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(6), 0, 0)
        }
        infoPanel.addView(resText)
        root.addView(infoPanel)

        statusText = TextView(this).apply {
            setTextColor(C_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(20), dp(10), dp(20), dp(10))
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6121218"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), C_HAIRLINE_SOFT)
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        root.addView(statusText)

        hintText = TextView(this).apply {
            text = "↑↓ 切换 · OK 暂停 · 长按OK 作者 · 返回键 回首页 · 菜单键 更多"
            setTextColor(Color.parseColor("#CCCCCC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(20), dp(8), dp(20), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#99000000"))
                cornerRadius = dp(8).toFloat()
            }
            // Bottom-right: the top-left corner belongs to title/author now.
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                bottomMargin = dp(28)
                rightMargin = dp(36)
            }
        }
        root.addView(hintText)

        buildHome()

        // Hidden by default (0 key toggles it): without adb this is the only
        // way to see where the pump got stuck.
        diagText = TextView(this).apply {
            visibility = View.GONE
            setTextColor(Color.parseColor("#8899AABB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(20), dp(8), dp(20), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#66000000"))
                cornerRadius = dp(6).toFloat()
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                bottomMargin = dp(28)
                rightMargin = dp(36)
            }
        }
        root.addView(diagText)

        buildMenu()
        buildSearchOverlay()
        buildResultsOverlay()
        buildTray()
        buildEpisodeList()
    }

    /** Browse layer: left rail + big cover wall. Shown before playback. */
    private fun buildHome() {
        val widthPx = resources.displayMetrics.widthPixels
        // SmartTube layout: a fixed rail on the left, big cards fill the rest.
        // Keep it slim - the wall is the star, the rail is just navigation.
        val navWidth = minOf(dp(170), (widthPx * 0.20f).toInt())
        // 3:4 portrait cards need more columns on a real 1080p TV.
        val contentDp = (widthPx - navWidth) / resources.displayMetrics.density
        gridCols = if (contentDp >= 1000f) 5 else 4
        homeCardWidth =
            (widthPx - navWidth - dp(20) * 2 - dp(12) * (gridCols - 1)) / gridCols

        homeView = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(C_BG_TOP, C_BG)
            )
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        buildTabBar()
        homeView.addView(
            tabBar,
            LinearLayout.LayoutParams(navWidth, LinearLayout.LayoutParams.MATCH_PARENT)
        )

        val contentCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        buildMineBar()
        contentCol.addView(
            mineBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        homeGrid = GridView(this).apply {
            numColumns = gridCols
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing = dp(12)
            verticalSpacing = dp(20)
            setPadding(dp(20), dp(18), dp(20), dp(24))
            clipToPadding = false
            // Cards lift beyond their cell while focused.
            clipChildren = false
            setBackgroundColor(Color.TRANSPARENT)
            // Focus lives in [homeIndex]; a focusable grid fights the manual
            // key handling and loses its scroll position on every refresh.
            isFocusable = false
            adapter = homeAdapter
            setOnItemClickListener { _, _, position, _ -> openPlayer(position) }
        }
        // Empty wall needs a permanent explanation; the transient status line
        // disappears after a few seconds and leaves a black screen behind.
        homeEmpty = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(C_TEXT_2)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setLineSpacing(dp(6).toFloat(), 1f)
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val gridBox = FrameLayout(this).apply {
            clipChildren = false
            addView(
                homeGrid,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            addView(
                homeEmpty,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
        }
        contentCol.addView(
            gridBox,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        homeView.addView(
            contentCol,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        )

        root.addView(homeView)
        updateTabHighlight()
        homeEmpty.text = "正在连接抖音…"
        refreshHome()
        // Launch state: browsing, nothing is playing yet.
        inPlayer = false
        infoPanel.visibility = View.GONE
        hintText.visibility = View.GONE
        // 手机投递页常驻：不必先打开电视端的搜索框也能扫码发送链接。
        ensureLanServer()
        // 从抖音「分享 → 本应用」直接启动时，立刻播放。
        handleShareIntent(intent)
    }

    /** Vertical rail: brand, section list, search and settings. */
    private fun buildTabBar() {
        navItems.clear()
        // Density-proof row height: on a TV 48dp is fine, on a 3x phone 48dp
        // rows would push 我的/搜索/设置 off-screen.
        val rowH = minOf(dp(48), resources.displayMetrics.heightPixels / (tabs.size + 7))
        tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(16), dp(10), dp(12))
            clipChildren = false
            clipToPadding = false
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#131318"), Color.parseColor("#0A0A0E"))
            )
        }
        tabBar.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, 0, dp(14))
            addView(FrameLayout(this@NativeFeedActivity).apply {
                background = GradientDrawable().apply {
                    setColor(ACCENT)
                    cornerRadius = dp(8).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
                addView(GlyphView(this@NativeFeedActivity, "play").apply {
                    tint = Color.WHITE
                    layoutParams = FrameLayout.LayoutParams(
                        dp(15), dp(15), Gravity.CENTER
                    )
                })
            })
            addView(TextView(this@NativeFeedActivity).apply {
                text = "抖音 TV"
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(9), 0, 0, 0)
            })
        })
        val glyphs = listOf(
            "star", "compass", "film", "playbox", "plus", "person"
        )
        tabs.forEachIndexed { index, spec ->
            addNavItem(index, spec.label, rowH, glyphs.getOrElse(index) { "star" })
        }
        addNavItem(tabs.size, "搜索", rowH, "search")
        addNavItem(tabs.size + 1, "设置", rowH, "settings")
        tabBar.addView(View(this), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        tabBar.addView(TextView(this).apply {
            text = "↑↓ 选择 · → 进入"
            setTextColor(C_TEXT_3)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(16), dp(6), 0, 0)
        })
    }

    /** One rail row: red selection bar + glyph + label, white pill on focus. */
    private fun addNavItem(index: Int, text: String, rowHeight: Int, glyph: String) {
        val bar = View(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(dp(3), dp(20))
        }
        val icon = GlyphView(this, glyph).apply {
            tint = C_TEXT_2
            layoutParams = LinearLayout.LayoutParams(dp(19), dp(19))
        }
        val label = TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(C_TEXT_2)
            setPadding(dp(11), 0, 0, 0)
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = false
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(8), 0)
            isFocusable = false
            setOnClickListener {
                tabFocusIndex = index
                homeFocus = HOME_TAB
                when {
                    index < tabs.size -> {
                        selectTab(index)
                        homeFocus = HOME_GRID
                        refreshHome()
                    }
                    index == tabs.size -> {
                        refreshHome()
                        showSearchDialog()
                    }
                    else -> showMenu()
                }
            }
        }
        row.addView(bar)
        row.addView(icon)
        row.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        navItems.add(NavItem(row, label, bar, icon))
        tabBar.addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, rowHeight
        ).apply { bottomMargin = dp(3) })
    }

    /** Second-level strip under the top tabs: 作品 / 喜欢 / 收藏. */
    private fun buildMineBar() {
        mineBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), 0, dp(24), dp(4))
            visibility = View.GONE
        }
        mineItems.clear()
        MINE_LABELS.forEachIndexed { index, label ->
            val tv = TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(C_TEXT_2)
                setPadding(dp(16), dp(6), dp(16), dp(6))
                setOnClickListener { switchMineSection(index) }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
            }
            mineItems.add(tv)
            mineBar.addView(tv)
        }
        updateMineHighlight()
    }

    private fun updateMineHighlight() {
        if (!::mineBar.isInitialized) return
        mineItems.forEachIndexed { i, tv ->
            val active = i == mineSection
            val focused = homeFocus == HOME_MINE && active
            // Same language as the top tabs: focus = white pill, selection = grey
            // pill. No second red state to confuse with focus.
            tv.setTextColor(
                when {
                    focused -> Color.parseColor("#141419")
                    active -> Color.WHITE
                    else -> C_TEXT_2
                }
            )
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (active) 15.5f else 15f)
            tv.background = when {
                focused -> GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(16).toFloat()
                }
                active -> GradientDrawable().apply {
                    setColor(Color.parseColor("#2A2A33"))
                    cornerRadius = dp(16).toFloat()
                }
                else -> null
            }
        }
    }

    /** 作品/喜欢/收藏: each is its own list, cached separately. */
    private fun switchMineSection(index: Int) {
        if (index !in MINE_SECTIONS.indices) return
        mineSection = index
        updateMineHighlight()
        resetQueue()
        val key = "mine4_$index"
        val cached = getSharedPreferences("feed_cache", MODE_PRIVATE)
            .getString(key, null)
            ?.let { FeedCache.fromJson(it) }
            .orEmpty()
        if (cached.isNotEmpty()) {
            for (item in cached) if (seen.add(item.id)) catalog.add(item)
            homeAdapter.notifyDataSetChanged()
            homeEmpty.visibility = View.GONE
            status("「我的·${MINE_SECTIONS[index]}」已缓存 ${cached.size} 条 · 正在刷新")
        } else {
            homeEmpty.text = "正在加载「我的·${MINE_SECTIONS[index]}」…"
            homeEmpty.visibility = View.VISIBLE
            refreshHome()
        }
        homeFocus = if (homeFocus == HOME_MINE) HOME_MINE else HOME_GRID
        if (!hasLoginCookie()) {
            status("「我的·${MINE_SECTIONS[index]}」需要登录抖音")
            ui.postDelayed({
                if (currentTab == MINE_TAB && !hasLoginCookie()) {
                    loginLauncher.launch(Intent(this, LoginActivity::class.java))
                }
            }, 400)
            return
        }
        pump?.loadMine(MINE_SECTIONS[index])
        status("正在加载「我的·${MINE_SECTIONS[index]}」…")
    }

    private fun updateTabHighlight() {
        navItems.forEachIndexed { i, item ->
            val active = i == currentTab
            val focused = homeFocus == HOME_TAB && i == tabFocusIndex
            // tvOS style: focus = inverted white pill, selection = soft grey
            // pill plus the red rail bar. Red never marks focus.
            val ink = when {
                focused -> Color.parseColor("#141419")
                active -> Color.WHITE
                else -> C_TEXT_2
            }
            item.label.setTextColor(ink)
            item.label.setTextSize(
                TypedValue.COMPLEX_UNIT_SP, if (active || focused) 15.5f else 15f
            )
            item.icon.tint = ink
            item.bar.setBackgroundColor(if (active) ACCENT else Color.TRANSPARENT)
            item.root.background = when {
                focused -> GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(12).toFloat()
                }
                active -> GradientDrawable().apply {
                    setColor(Color.parseColor("#23232B"))
                    cornerRadius = dp(12).toFloat()
                }
                else -> null
            }
            // tv-samples: a gentle lift, 150 ms, always reset when unfocused.
            val target = if (focused) NAV_FOCUS_SCALE else 1f
            item.root.animate().cancel()
            item.root.animate().scaleX(target).scaleY(target)
                .setDuration(FOCUS_ANIM_MS).start()
        }
    }

    private fun selectTab(index: Int, autoSwitch: Boolean = false) {
        if (index !in tabs.indices) return
        val spec = tabs[index]
        if (index == currentTab && (catalog.isNotEmpty() || pending.isNotEmpty())) return
        if (inPlayer) backToHome()
        tabFocusMemory[currentTab] = homeIndex
        currentTab = index
        tabFocusIndex = index
        updateTabHighlight()
        mineBar.visibility = if (index == MINE_TAB) View.VISIBLE else View.GONE
        if (index == MINE_TAB) updateMineHighlight()
        resultsOverlay.visibility = View.GONE
        resetQueue()
        pump?.setFetchEnabled(true)
        // Kill the previous tab's in-flight feed first; otherwise a late
        // 关注 answer lands on the new wall after a quick tab hop.
        pump?.idle()
        // A previously visited tab paints from its snapshot immediately; the
        // network refresh lands on top of it a moment later.
        val cacheKey = if (index == MINE_TAB) "mine4_$mineSection" else "tab_$index"
        val cached = getSharedPreferences("feed_cache", MODE_PRIVATE)
            .getString(cacheKey, null)
            ?.let { FeedCache.fromJson(it) }
            .orEmpty()
        if (cached.isNotEmpty()) {
            for (item in cached) {
                if (seen.add(item.id)) catalog.add(item)
            }
            homeAdapter.notifyDataSetChanged()
            homeEmpty.visibility = View.GONE
            status("「${spec.label}」已缓存 ${cached.size} 条 · 正在刷新")
        }
        // 短剧/放映厅：缓存先垫着，第一批新搜索结果到了就整墙替换。否则新内容
        // 只能追加在几十条旧视频后面，用户看到的就是「刷新不出新内容」。
        if (spec.keywords.isNotEmpty() && cached.isNotEmpty()) {
            refreshPending = true
            ui.removeCallbacks(refreshTimeout)
            ui.postDelayed(refreshTimeout, 12_000L)
        }
        when {
            index == MINE_TAB -> pump?.loadMine(MINE_SECTIONS[mineSection])
            spec.keywords.isNotEmpty() -> pump?.loadSection(spec.keywords)
            spec.label == "关注" -> {
                warmFeeds[index]?.takeIf { it.isNotEmpty() }?.let { enqueue(it) }
                pump?.loadLoginFeed("follow", spec.url)
            }
            else -> pump?.loadTab(spec.url, spec.autoFetch)
        }
        if (spec.keywords.isNotEmpty()) topUpSection()
        // Arriving from the tab strip: 我的 starts on its sub-tab strip (作品/
        // 喜欢/收藏), every other tab hands the wall the D-pad.
        homeFocus = if (index == MINE_TAB) HOME_MINE else HOME_GRID
        homeIndex = (tabFocusMemory[index] ?: 0).coerceIn(0, (catalog.size - 1).coerceAtLeast(0))
        refreshHome()
        // While the first screen is on its way, show grey skeleton cards instead
        // of a lonely "loading" line - it reads as a finished layout instantly.
        val skeletonOk = catalog.isEmpty() && index != MINE_TAB &&
            !(spec.needsLogin && !hasLoginCookie())
        wallLoading = skeletonOk
        homeEmpty.text = when {
            spec.needsLogin && !hasLoginCookie() ->
                "「${spec.label}」需要登录抖音\n菜单键 → 扫码登录"
            else -> "正在加载「${spec.label}」…"
        }
        homeEmpty.visibility = if (skeletonOk) View.GONE else View.VISIBLE
        if (skeletonOk) homeAdapter.notifyDataSetChanged()
        status(
            if (spec.needsLogin && !hasLoginCookie()) "「${spec.label}」需要登录抖音"
            else "正在加载「${spec.label}」…"
        )
        refreshHome()
        // 我的 is a personal page: without a session there is nothing to show,
        // so bring the login page up straight away instead of an empty wall.
        if (spec.needsLogin && spec.label == "我的" && !hasLoginCookie() && !autoSwitch) {
            ui.postDelayed({
                if (currentTab == index && !hasLoginCookie()) {
                    loginLauncher.launch(Intent(this, LoginActivity::class.java))
                }
            }, 500)
        }
        // Douyin rejects anonymous section APIs with 2483 and web has no
        // 短剧/放映厅 feed, so fall back to the anonymous feed instead of
        // leaving an empty wall; 关注/我的 stay login-only.
        // Login-only tabs never produce data for a signed-out session, so stop
        // waiting early instead of leaving the user on a blank wall.
        ui.postDelayed({
            if (currentTab != index || catalog.isNotEmpty()) return@postDelayed
            when {
                currentTab == MINE_TAB -> {
                    val label = MINE_SECTIONS[mineSection]
                    homeEmpty.text = "「我的·$label」还没有内容\n菜单键 → 刷新当前栏目"
                    status("「我的·$label」还没有内容")
                }
                spec.needsLogin -> {
                    if (hasLoginCookie()) {
                        homeEmpty.text = "「${spec.label}」暂时没有内容"
                        status("「${spec.label}」暂时没有内容")
                    } else {
                        homeEmpty.text = "「${spec.label}」需要登录抖音\n菜单键 → 扫码登录"
                        status("「${spec.label}」需要登录抖音 · 菜单键 → 扫码登录")
                    }
                }
                spec.keywords.isNotEmpty() -> {
                    // Never mix the recommendation feed into 短剧/放映厅: wrong
                    // videos are worse than a clear empty state.
                    homeEmpty.text = "正在加载「${spec.label}」…"
                    status("正在加载「${spec.label}」…")
                }
                else -> {
                    homeEmpty.text = "「${spec.label}」暂无可播放的视频"
                    status("「${spec.label}」暂无可播放的视频")
                }
            }
            refreshHome()
        }, if (spec.needsLogin) 3_000L else 12_000L)
    }

    /** D-pad on the tab strip switches tabs immediately, no OK press needed. */
    private fun focusTab(index: Int) {
        if (index < 0) return
        tabFocusIndex = index
        if (index >= tabs.size) {
            // 搜索 slot: only a real OK opens it.
            updateTabHighlight()
            return
        }
        updateTabHighlight()
        // Highlight moves at once, the load waits ~300ms so sweeping across the
        // strip does not fire one request per tab and get rate-limited.
        pendingTabSwitch?.let { ui.removeCallbacks(it) }
        val task = Runnable {
            if (tabFocusIndex != index || homeFocus != HOME_TAB) return@Runnable
            if (index != currentTab) selectTab(index, autoSwitch = true)
            homeFocus = HOME_TAB
            updateTabHighlight()
            refreshHome()
        }
        pendingTabSwitch = task
        ui.postDelayed(task, 320)
    }

    /** Enter immersive playback for one card of the cover wall. */
    private fun openPlayer(index: Int) {
        val item = catalog.getOrNull(index) ?: return
        // 从卡片墙进入：退出上一次分享带来的合集上下文。
        shareMix = emptyList()
        shareMixName = ""
        pendingShare = null
        okArmed = false
        okLongPressed = false
        ui.removeCallbacks(okTapRun)
        refreshPending = false
        ui.removeCallbacks(refreshTimeout)
        backPressedAt = 0L
        if (::trayOverlay.isInitialized && trayVisible) hideTray()
        if (::episodeOverlay.isInitialized && episodeVisible) hideEpisodeList()
        fromResults = false
        inPlayer = true
        homeIndex = index
        homeView.visibility = View.GONE
        infoPanel.visibility = View.VISIBLE
        tabBar.visibility = View.GONE
        hintText.visibility = View.GONE
        statusText.visibility = View.GONE

        pending.clear()
        history.clear()
        for (i in 0 until index) history.add(catalog[i])
        history.add(item)
        cursor = history.size - 1
        for (i in index + 1 until catalog.size) pending.addLast(catalog[i])
        play(item)
    }

    /** Back to the wall, playback paused but the last frame is still there. */
    private fun backToHome() {
        if (::trayOverlay.isInitialized && trayVisible) hideTray()
        if (::episodeOverlay.isInitialized && episodeVisible) hideEpisodeList()
        inPlayer = false
        saveProgress()
        player?.pause()
        ui.removeCallbacks(hideOverlayTask)
        homeView.visibility = View.VISIBLE
        infoPanel.visibility = View.GONE
        hintText.visibility = View.GONE
        statusText.visibility = View.GONE
        tabBar.visibility = View.VISIBLE
        homeFocus = HOME_GRID
        refreshHome()
        // Browsing needs a deeper wall than continuous playback does.
        if (catalog.size < 12) pump?.requestMore()
    }

    /** A real session, not the anonymous sessionid douyin hands out on visit. */
    private fun hasLoginCookie(): Boolean {
        val cookie = android.webkit.CookieManager.getInstance()
            .getCookie("https://www.douyin.com") ?: return false
        return cookie.contains("sid_guard=") || cookie.contains("uid_tt=")
    }

    /** 服务端判定登录已失效（本地 Cookie 还在或已过期）。 */
    private var sessionDead = false
    /** 放映厅/短剧接口连续被限流的次数。 */
    private var sectionBlockedStreak = 0

    private fun onLoginExpired() {
        sessionDead = true
        status(
            if (hasLoginCookie()) "登录已失效（Cookie 已过期）· 菜单键 → 扫码登录 / 导入 Cookie"
            else "未登录 · 搜索与作者主页需要登录 · 菜单键 → 扫码登录"
        )
    }

    private fun buildResultsOverlay() {
        resultsOverlay = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#08080B"))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(36), dp(28), dp(36), dp(20))
        }
        resultsTitle = TextView(this).apply {
            text = "搜索结果"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setPadding(0, 0, 0, dp(14))
        }
        resultsList = GridView(this).apply {
            adapter = resultsAdapter
            numColumns = gridCols
            horizontalSpacing = dp(14)
            verticalSpacing = dp(14)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            clipToPadding = false
            setPadding(dp(4), 0, dp(4), dp(8))
            setOnItemClickListener { _, _, position, _ -> playResultAt(position) }
        }
        resultsEmpty = TextView(this).apply {
            setTextColor(Color.parseColor("#CCCCCC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            visibility = View.GONE
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        authorChip = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setPadding(dp(20), dp(10), dp(20), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2A2A2A"))
                cornerRadius = dp(10).toFloat()
            }
            visibility = View.GONE
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { openAuthor() }
        }
        resultsHint = TextView(this).apply {
            setTextColor(Color.parseColor("#99FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(14), 0, 0)
        }
        panel.addView(resultsTitle)
        panel.addView(
            authorChip,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        )
        // 搜索结果、播放历史、作者页统一为整宽网格（作者页不再有右侧面板）。
        panel.addView(
            resultsList,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        panel.addView(
            resultsEmpty,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        panel.addView(resultsHint)
        resultsOverlay.addView(panel)
        root.addView(resultsOverlay)
    }

    private fun showResults(keepFocus: Boolean = false) {
        val list = currentResults()
        val n = list.size
        player?.pause()
        tabBar.visibility = View.GONE
        resultsOverlay.visibility = View.VISIBLE
        chipFocused = false
        // Keep GridView's item count in sync even on the empty branch; without
        // this an old 20-item layout could ask for position 19 of an empty list.
        resultsAdapter.notifyDataSetChanged()
        if (n == 0) {
            resultsTitle.text = if (authorMode) "作者主页 · @$authorName" else
                "搜索结果 · ${searchKeyword.ifBlank { "" }}"
            authorChip.visibility = View.GONE
            resultsEmpty.text = when {
                authorMode && authorFailed ->
                    "没获取到 @$authorName 的作品\n\nOK 重试 · 返回键 返回"
                authorMode -> "正在获取 @$authorName 的作品…"
                searching -> "正在搜索「$searchKeyword」…"
                hasLoginCookie() ->
                    "没有找到「$searchKeyword」相关内容\n\n菜单键 → 搜索换个关键词\n或按 OK 重试"
                else -> "搜索需要先登录抖音。\n\n按 OK 打开登录页，登录后会自动重新搜索。"
            }
            resultsEmpty.visibility = View.VISIBLE
            resultsList.visibility = View.GONE
            resultsHint.text = if (authorMode && authorFailed) "OK 重试 · 返回键 返回"
                else if (hasLoginCookie()) "OK 重试 · 菜单键 重新搜索 · 返回键 关闭"
                else "OK 扫码登录      返回键 关闭"
        } else {
            resultsTitle.text = when {
                authorMode -> {
                    val fans = fansLabel(list.firstOrNull()?.followerCount ?: 0)
                    buildString {
                        append("作者主页 · @").append(authorName)
                        if (fans.isNotEmpty()) append(" · ").append(fans).append(" 粉丝")
                        append(" · ").append(n).append(" 个作品")
                    }
                }
                historyMode -> "播放历史 · $n"
                else -> "搜索结果 · $n 条"
            }
            resultsEmpty.visibility = View.GONE
            resultsList.visibility = View.VISIBLE
            val author = if (authorMode || historyMode) null else keywordAuthor()
            authorChip.visibility = if (author == null) View.GONE else View.VISIBLE
            if (author != null) {
                val fans = followersText(author.followerCount)
                authorChip.text = buildString {
                    append("作者：@").append(author.nickname)
                    if (fans.isNotEmpty()) append("   ").append(fans).append("粉丝")
                    append("   ·   OK 进入主页")
                }
            }
            resultsHint.text = if (historyMode) {
                "方向键 选择 · OK 播放 · 返回键 关闭"
            } else if (authorMode) {
                when {
                    authorFromPlayer -> "方向键 选择 · OK 播放 · ↓ 加载更多 · 返回键 返回播放"
                    authorFromWall -> "方向键 选择 · OK 播放 · ↓ 加载更多 · 返回键 返回首页"
                    else -> "方向键 选择 · OK 播放 · ↓ 加载更多 · 返回键 返回搜索结果"
                }
            } else if (author != null) {
                "方向键 选择 · OK 播放 · ↑ 作者主页 · 返回键 关闭"
            } else {
                "方向键 选择 · OK 播放 · 返回键 关闭"
            }
            if (!keepFocus) resultIndex = 0
            resultsList.setSelection(resultIndex)
            resultsList.requestFocus()
            resultsAdapter.notifyDataSetChanged()
        }
    }

    /**
     * Author the keyword most likely means: a real user hit of this search
     * (douyin's own author card) wins, otherwise the author that dominates
     * the video hits.
     */
    private fun keywordAuthor(): AuthorHit? {
        // douyin's own ranking decides: the creator of the top hits is the
        // wall's author. Counting every hit over-weights repost/fan accounts.
        val votes = LinkedHashMap<String, Int>()
        for (item in searchResults.take(4)) {
            if (item.secUid.isNotEmpty()) votes[item.secUid] = (votes[item.secUid] ?: 0) + 1
        }
        val win = votes.maxByOrNull { it.value }
        if (win != null) {
            searchAuthors.firstOrNull { it.secUid == win.key }?.let { return it }
            val item = searchResults.firstOrNull { it.secUid == win.key }
            if (item != null) return AuthorHit(item.author, win.key, 0L, "")
        }
        // No usable hits: fall back to the user card douyin ranked, ignoring
        // accounts merely named after the keyword.
        val others = searchAuthors.filter { it.nickname != searchKeyword }
        others.maxByOrNull { it.followerCount }?.let { return it }
        return searchAuthors.firstOrNull()
    }

    private fun openAuthor() {
        val author = keywordAuthor() ?: return
        authorFromPlayer = false
        authorFromWall = false
        authorMode = true
        authorName = author.nickname
        authorSecUid = author.secUid
        authorResults.clear()
        resultIndex = 0
        chipFocused = false
        resultsAdapter.notifyDataSetChanged()
        resultsTitle.text = "作者主页 · @$authorName"
        resultsEmpty.text = "正在获取 @$authorName 的作品…"
        resultsEmpty.visibility = View.VISIBLE
        resultsList.visibility = View.GONE
        authorChip.visibility = View.GONE
        resultsHint.text = "返回键 返回搜索结果"
        requestAuthorPosts()
    }

    /**
     * Ask the hidden pump for the author's posts. The pump opens the real
     * profile page *in the background* and mirrors the request the page makes
     * itself, so no foreground WebView is needed.
     */
    private fun requestAuthorPosts() {
        authorFailed = false
        authorSeq++
        authorResults.clear()
        resultsAdapter.notifyDataSetChanged()
        if (authorSecUid.isEmpty()) {
            markAuthorFailed()
            return
        }
        status("正在获取 @$authorName 的作品…")
        pump?.loadAuthor(authorSecUid)
    }

    /** Last few pump lines, so a failure screen is diagnosable without the menu. */
    private fun diagTail(): String = diagLines.toList().takeLast(3).joinToString("\n")

    /** The pump answered with nothing: give the user a way out. */
    private fun markAuthorFailed() {
        if (!authorMode) return
        authorFailed = true
        resultsTitle.text = "作者主页 · @$authorName"
        resultsEmpty.text = if (!hasLoginCookie() || sessionDead) {
            "@$authorName 的作品需要登录后查看\n\n" +
                "登录状态已失效：按 OK 扫码登录 · 返回键 返回"
        } else {
            "没获取到 @$authorName 的作品\n\nOK 重试 · 返回键 返回\n\n" + diagTail()
        }
        resultsEmpty.visibility = View.VISIBLE
        resultsList.visibility = View.GONE
        resultsHint.text = "OK 重试 · 返回键 返回"
        resultsOverlay.visibility = View.VISIBLE
    }

    private fun followersText(count: Long): String = when {
        count >= 100_000_000 -> String.format("%.1f亿", count / 100_000_000.0)
        count >= 10_000 -> String.format("%.1f万", count / 10_000.0)
        count > 0 -> "$count"
        else -> ""
    }

    /** Open the author page of whatever is playing right now. */
    private fun openAuthorOfCurrent() {
        val item = current ?: return
        if (item.secUid.isEmpty()) {
            status("当前视频没有作者信息")
            return
        }
        if (::trayOverlay.isInitialized && trayVisible) hideTray()
        if (::episodeOverlay.isInitialized && episodeVisible) hideEpisodeList()
        authorFromPlayer = true
        authorFromWall = false
        authorMode = true
        authorName = item.author
        authorSecUid = item.secUid
        authorResults.clear()
        resultIndex = 0
        chipFocused = false
        player?.pause()
        infoPanel.visibility = View.GONE
        hintText.visibility = View.GONE
        statusText.visibility = View.GONE
        tabBar.visibility = View.GONE
        resultsAdapter.notifyDataSetChanged()
        resultsTitle.text = "作者主页 · @$authorName"
        resultsEmpty.text = "正在获取 @$authorName 的作品…"
        resultsEmpty.visibility = View.VISIBLE
        resultsList.visibility = View.GONE
        authorChip.visibility = View.GONE
        resultsHint.text = "返回键 返回播放"
        resultsOverlay.visibility = View.VISIBLE
        requestAuthorPosts()
    }

    /** Open the author of the video focused on the cover wall (long press OK). */
    private fun openAuthorAt(index: Int) {
        val item = catalog.getOrNull(index) ?: return
        if (item.secUid.isEmpty()) {
            status("当前视频没有作者信息")
            return
        }
        if (::trayOverlay.isInitialized && trayVisible) hideTray()
        if (::episodeOverlay.isInitialized && episodeVisible) hideEpisodeList()
        authorFromPlayer = false
        authorFromWall = true
        authorMode = true
        authorName = item.author
        authorSecUid = item.secUid
        authorResults.clear()
        resultIndex = 0
        chipFocused = false
        tabBar.visibility = View.GONE
        resultsAdapter.notifyDataSetChanged()
        resultsTitle.text = "作者主页 · @$authorName"
        resultsEmpty.text = "正在获取 @$authorName 的作品…"
        resultsEmpty.visibility = View.VISIBLE
        resultsList.visibility = View.GONE
        authorChip.visibility = View.GONE
        resultsHint.text = "返回键 返回首页"
        resultsOverlay.visibility = View.VISIBLE
        requestAuthorPosts()
    }

    /** Leave the author profile, back to the keyword hits. */
    private fun exitAuthorMode() {
        authorMode = false
        authorFromWall = false
        authorFailed = false
        authorSeq++
        authorResults.clear()
        resultIndex = 0
        showResults()
    }

    private fun hideResults() {
        ui.removeCallbacks(searchFallback)
        searching = false
        resultsOverlay.visibility = View.GONE
        if (inPlayer) {
            player?.play()
            showOverlayTemporarily()
        } else {
            // Search cleared the wall for nothing; put the tab back.
            setOverlayVisible(true)
            if (catalog.isEmpty()) {
                val spec = tabs[currentTab]
                if (spec.keywords.isNotEmpty()) pump?.loadSection(spec.keywords)
                else pump?.loadTab(spec.url, spec.autoFetch)
            }
        }
        // An empty result screen means the feed was paused for nothing; put it
        // back so the user is never left staring at the last video.
        if (searchResults.isEmpty()) {
            pump?.resumeFeed()
            pump?.requestMore()
        }
    }

    /** Play the tapped hit and keep the rest of the hits as the queue. */
    private fun moveResultFocus() {
        resultsList.setSelection(resultIndex)
        resultsAdapter.notifyDataSetChanged()
    }

    private fun updateChipLook() {
        authorChip.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (chipFocused) "#FE2C55" else "#2A2A2A"))
            cornerRadius = dp(10).toFloat()
        }
        resultsAdapter.notifyDataSetChanged()
    }

    private fun playResultAt(index: Int) {
        val list = currentResults()
        val item = list.getOrNull(index) ?: return
        backPressedAt = 0L
        if (::trayOverlay.isInitialized && trayVisible) hideTray()
        if (::episodeOverlay.isInitialized && episodeVisible) hideEpisodeList()
        fromResults = true
        inPlayer = true
        homeView.visibility = View.GONE
        infoPanel.visibility = View.VISIBLE
        tabBar.visibility = View.GONE
        hideResults()
        pending.clear()
        history.clear()
        cursor = 0
        seen.add(item.id)
        for (i in index + 1 until list.size) {
            val rest = list[i]
            if (seen.add(rest.id)) pending.addLast(rest)
        }
        history.add(item)
        play(item)
        status("搜索结果 ${index + 1}/${list.size} · ↑↓ 切换")
    }

    private fun buildMenu() {
        menuOverlay = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#99000000"))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        menuPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6111111"))
                cornerRadius = dp(12).toFloat()
            }
        }
        menuScroll = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(menuPanel, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            layoutParams = FrameLayout.LayoutParams(
                dp(360),
                (resources.displayMetrics.heightPixels - dp(36)).coerceAtLeast(dp(240)),
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply { rightMargin = dp(48) }
        }
        menuOverlay.addView(menuScroll)
        root.addView(menuOverlay)

        renderMenu()
    }

    /** Rebuild the panel for the current page. */
    private fun renderMenu() {
        menuItems.clear()
        menuPanel.removeAllViews()
        menuRows.clear()
        when (menuMode) {
            1 -> buildPlayActions()
            2 -> buildAccountActions()
            3 -> buildDataActions()
            4 -> buildAboutActions()
            else -> buildMainActions()
        }
        menuRows.forEach { row ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(11), dp(14), dp(11))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4) }
                isFocusable = true
                setOnClickListener {
                    menuIndex = menuItems.indexOf(this)
                    updateMenuSelection()
                    row.action()
                }
            }
            item.addView(TextView(this).apply {
                text = row.title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTextColor(Color.parseColor("#E8E8EC"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (row.value.isNotEmpty()) {
                item.addView(TextView(this).apply {
                    text = row.value
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTextColor(ACCENT)
                    setPadding(dp(10), 0, 0, 0)
                })
            }
            menuItems.add(item)
            menuPanel.addView(item)
        }
        menuIndex = 0
        updateMenuSelection()
    }

    private fun buildMainActions() {
        if (inPlayer) {
            menuRows.add(MenuRow("重播当前视频") {
                hideMenu()
                player?.seekTo(0)
                player?.play()
            })
            menuRows.add(MenuRow("快退 10 秒") {
                hideMenu()
                seekBy(-SEEK_STEP_MS)
            })
            menuRows.add(MenuRow("快进 10 秒") {
                hideMenu()
                seekBy(SEEK_STEP_MS)
            })
        }
        menuRows.add(MenuRow("刷新当前栏目") {
            hideMenu()
            refreshCurrent()
        })
        menuRows.add(MenuRow("搜索") {
            hideMenu()
            showSearchDialog()
        })
        // 画质只保留在「播放设置」里，避免一级/二级菜单重复出现。
        menuRows.add(MenuRow("播放设置", "›") {
            menuMode = 1
            renderMenu()
        })
        menuRows.add(MenuRow("账号与登录", accountValue()) {
            menuMode = 2
            renderMenu()
        })
        menuRows.add(MenuRow("数据与诊断", "›") {
            menuMode = 3
            renderMenu()
        })
        menuRows.add(MenuRow("播放历史") {
            hideMenu()
            showHistory()
        })
        if (!inPlayer && !authorMode) {
            menuRows.add(MenuRow("返回推荐流") {
                hideMenu()
                selectTab(1)
            })
        }
        menuRows.add(MenuRow("关于") {
            menuMode = 4
            renderMenu()
        })
        menuRows.add(MenuRow("关闭菜单") { hideMenu() })
    }

    private fun buildPlayActions() {
        menuRows.add(MenuRow("‹ 返回") {
            menuMode = 0
            renderMenu()
        })
        menuRows.add(MenuRow("画质", qualityLabel()) { cycleQuality() })
        menuRows.add(MenuRow("默认最高画质", capLabel()) { cycleMaxQuality() })
        menuRows.add(MenuRow("播放模式", if (playMode == MODE_TRAY) "传统" else "视频流") {
            cyclePlayMode()
        })
        menuRows.add(MenuRow("记忆续播", if (resumeEnabled) "开" else "关") { toggleResume() })
        menuRows.add(MenuRow("循环连播", if (loopPlaylist) "开" else "关") { toggleLoopPlaylist() })
    }

    private fun buildAccountActions() {
        menuRows.add(MenuRow("‹ 返回") {
            menuMode = 0
            renderMenu()
        })
        menuRows.add(MenuRow("账号", accountValue()) {
            hideMenu()
            val days = loginDaysLeft()
            status(
                when {
                    !hasLoginCookie() -> "未登录：搜索与作者主页需要登录"
                    days == -2 -> "登录已过期，请扫码或导入 Cookie 续期"
                    days == -1 -> "已登录 · 有效期未知"
                    days in 0..6 -> "登录即将过期（剩余 $days 天），请扫码或导入 Cookie 续期"
                    else -> "登录剩余 $days 天 · 有效期至 ${loginExpiryText()}"
                }
            )
        })
        menuRows.add(MenuRow("有效期至", loginExpiryText()) {
            hideMenu()
            status("登录有效期至 ${loginExpiryText()}")
        })
        menuRows.add(MenuRow("扫码登录 / 切换账号") {
            hideMenu()
            loginLauncher.launch(
                Intent(this, LoginActivity::class.java)
                    .putExtra(LoginActivity.EXTRA_RELOGIN, true)
            )
        })
        menuRows.add(MenuRow("导入登录 Cookie") {
            hideMenu()
            loginLauncher.launch(
                Intent(this, LoginActivity::class.java)
                    .putExtra(LoginActivity.EXTRA_IMPORT, true)
            )
        })
        menuRows.add(MenuRow("退出登录") {
            hideMenu()
            logout()
        })
    }

    private fun buildDataActions() {
        menuRows.add(MenuRow("‹ 返回") {
            menuMode = 0
            renderMenu()
        })
        menuRows.add(MenuRow("播放历史") {
            hideMenu()
            showHistory()
        })
        menuRows.add(MenuRow("清理缓存") {
            hideMenu()
            clearCaches()
        })
        menuRows.add(MenuRow("重新连接抖音") {
            hideMenu()
            resetQueue()
            pump?.stop()
            pump = createPump()
            pump?.start()
            status("正在重新连接…")
        })
        menuRows.add(MenuRow("诊断日志") {
            hideMenu()
            diagText.visibility =
                if (diagText.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        })
        menuRows.add(MenuRow("退出应用") {
            hideMenu()
            finishAffinity()
        })
    }

    private fun versionLabel(): String = runCatching {
        val info = packageManager.getPackageInfo(packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        "${info.versionName} ($code)"
    }.getOrDefault("未知")

    private fun buildAboutActions() {
        menuRows.add(MenuRow("‹ 返回") {
            menuMode = 0
            renderMenu()
        })
        menuRows.add(MenuRow("应用", "DouTV") { status("DouTV · 抖音电视版") })
        menuRows.add(MenuRow("版本", versionLabel()) { status("当前版本 ${versionLabel()}") })
        menuRows.add(MenuRow("作者", "Wang") { status("作者：Wang") })
        menuRows.add(MenuRow("检查更新") { checkForUpdate() })
        menuRows.add(MenuRow("关闭菜单") { hideMenu() })
    }

    /**
     * 从 GitHub Releases 检查更新。国内直连经常超时，
     * [UpdateManager] 内置镜像加速与自动回退；下载完成后交给系统安装器。
     */
    private fun checkForUpdate() {
        hideMenu()
        status("正在检查更新…")
        Thread {
            runCatching { UpdateManager.latestRelease() }
                .onSuccess { release ->
                    val local = runCatching {
                        packageManager.getPackageInfo(packageName, 0).versionName ?: "0"
                    }.getOrDefault("0")
                    if (!UpdateManager.isNewer(release.versionName, local)) {
                        ui.post { status("已是最新版本 $local") }
                        return@onSuccess
                    }
                    ui.post { status("发现新版本 ${release.versionName}，开始下载…") }
                    val target = File(File(cacheDir, "update"), "DouTV-${release.versionName}.apk")
                    runCatching {
                        UpdateManager.download(release, target) { percent ->
                            ui.post { status("正在下载 ${release.versionName} · $percent%") }
                        }
                    }.onSuccess { apk ->
                        ui.post {
                            status("下载完成，正在打开安装器…")
                            installUpdate(apk)
                        }
                    }.onFailure { e ->
                        ui.post { status("更新失败：${e.message ?: "网络异常"}") }
                    }
                }
                .onFailure { e ->
                    ui.post { status("检查更新失败：${e.message ?: "网络异常"}") }
                }
        }.start()
    }

    private fun installUpdate(apk: File) {
        if (!signatureMatches(apk)) {
            apk.delete()
            status("安装包签名不一致，已取消更新")
            return
        }
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            status("请先允许本应用安装未知来源应用")
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                )
            }
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apk)
            startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }.onFailure { status("无法启动安装器：${it.message ?: "未知错误"}") }
    }

    /** 更新包必须与当前安装包同签名，避免镜像被篡改后装上伪造 APK。 */
    @Suppress("DEPRECATION")
    private fun signatureMatches(apk: File): Boolean = runCatching {
        val archive = packageManager.getPackageArchiveInfo(
            apk.absolutePath,
            PackageManager.GET_SIGNATURES
        ) ?: return@runCatching false
        val current = packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
        val remote = archive.signatures?.map { it.toCharsString() }?.toSet().orEmpty()
        val local = current.signatures?.map { it.toCharsString() }?.toSet().orEmpty()
        remote.isNotEmpty() && remote == local
    }.getOrDefault(false)

    private fun accountValue(): String {
        if (!hasLoginCookie()) return "未登录"
        return when (val days = loginDaysLeft()) {
            -1 -> "已登录"
            -2 -> "登录已过期"
            else -> "剩余 $days 天"
        }
    }

    /** 重画菜单但保持当前光标位置（用于切换类选项）。 */
    private fun refreshMenuKeepingFocus() {
        val idx = menuIndex
        renderMenu()
        menuIndex = idx.coerceIn(0, (menuRows.size - 1).coerceAtLeast(0))
        updateMenuSelection()
    }

    /**
     * `sid_guard` is `id|issuedAt|ttlSeconds|...`. The old code read field 2 as
     * the expiry, so a freshly issued cookie produced a negative difference
     * that integer division truncated to "0 days". Expiry = issued + ttl.
     *
     * @return -1 unknown, -2 expired, otherwise remaining days (rounded up).
     */
    private fun loginDaysLeft(): Int {
        val left = loginSessionLeftSeconds()
        if (left == -1L) return -1
        if (left <= 0L) return -2
        return ((left + 86_399L) / 86_400L).toInt()
    }

    /** Seconds left on the session, or -1 when `sid_guard` is absent/malformed. */
    private fun loginSessionLeftSeconds(): Long {
        val guard = runCatching { com.douyin.tv.pump.Bogus.cookie("sid_guard") }
            .getOrDefault("")
            .replace("%7C", "|").replace("%7c", "|").replace("\"", "")
        if (guard.isEmpty()) return -1L
        val parts = guard.split("|")
        val issued = parts.getOrNull(1)?.trim()?.toLongOrNull() ?: return -1L
        val ttl = parts.getOrNull(2)?.trim()?.toLongOrNull() ?: return -1L
        if (ttl <= 0L) return -1L
        return issued + ttl - System.currentTimeMillis() / 1000
    }

    /** Absolute expiry for the account page, e.g. `2027-06-01 14:20`. */
    private fun loginExpiryText(): String {
        val left = loginSessionLeftSeconds()
        if (left == -1L) return "未知"
        val exp = System.currentTimeMillis() + left * 1000
        return runCatching {
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA)
                .format(java.util.Date(exp))
        }.getOrDefault("未知")
    }

    private fun showHistory() {
        if (watchHistory.isEmpty()) {
            status("暂无播放历史")
            return
        }
        historyMode = true
        authorMode = false
        authorFromWall = false
        resultsTitle.text = "播放历史 · ${watchHistory.size}"
        searchResults.clear()
        resultIndex = 0
        searchResults.addAll(watchHistory)
        chipFocused = false
        resultsEmpty.visibility = View.GONE
        resultsList.visibility = View.VISIBLE
        authorChip.visibility = View.GONE
        showResults()
        status("播放历史 · OK 播放 · 返回键 关闭")
    }

    private fun clearCaches() {
        val n = catalog.size
        resetQueue()
        getSharedPreferences("feed_cache", MODE_PRIVATE).edit().clear().apply()
        getSharedPreferences("search_cache", MODE_PRIVATE).edit().clear().apply()
        com.douyin.tv.utils.ThumbLoader.clear()
        pump?.dropCaches()
        status("已清理缓存（列表 $n 条、封面与搜索缓存）")
        selectTab(currentTab)
    }

    private fun updateMenuSelection() {
        menuItems.forEachIndexed { i, row ->
            val selected = i == menuIndex
            row.background = if (selected) GradientDrawable().apply {
                setColor(ACCENT)
                cornerRadius = dp(8).toFloat()
            } else null
            // On the red selected pill both texts must go white, otherwise the
            // red current-value would vanish into the red background.
            val group = row as? ViewGroup
            (group?.getChildAt(0) as? TextView)?.setTextColor(
                if (selected) Color.WHITE else Color.parseColor("#E8E8EC")
            )
            if ((group?.childCount ?: 0) > 1) {
                (group?.getChildAt(1) as? TextView)?.setTextColor(
                    if (selected) Color.WHITE else ACCENT
                )
            }
        }
        if (::menuScroll.isInitialized) {
            val v = menuItems.getOrNull(menuIndex)
            if (v != null) {
                menuScroll.post {
                    menuScroll.smoothScrollTo(0, (v.top - dp(12)).coerceAtLeast(0))
                }
            }
        }
    }

    // ------------------------------------------------------------ player tray

    /** 传统模式：底部工具栏（进度、播放/暂停、选集、倍速、清晰度、比例、循环）。 */
    private fun buildTray() {
        trayOverlay = FrameLayout(this).apply {
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        trayOverlay.setOnClickListener { hideTray() }
        trayPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(44), dp(18), dp(44), dp(24))
            // SmartTube control layer: edge-to-edge bottom gradient, no card.
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.parseColor("#F5000000"), Color.parseColor("#00000000"))
            )
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }
        val progRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        trayProgress =
            android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progressTintList =
                    android.content.res.ColorStateList.valueOf(ACCENT)
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            }
        trayTime = TextView(this).apply {
            setTextColor(C_TEXT_2)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(14), 0, 0, 0)
            text = "00:00 / 00:00"
        }
        progRow.addView(trayProgress)
        progRow.addView(trayTime)
        trayPanel.addView(
            progRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        )

        // One row of icon buttons, SmartTube style.
        val glyphs = listOf(
            "play", "prev", "next", "list", "speed",
            "hd", "aspect", "loop", "person", "mode"
        )
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        trayPanel.addView(
            row,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        )
        glyphs.forEachIndexed { i, glyph ->
            val icon = GlyphView(this, glyph).apply {
                tint = C_TEXT_2
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
            }
            val label = TextView(this).apply {
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(C_TEXT_2)
                maxLines = 1
                setPadding(0, dp(5), 0, 0)
            }
            val btn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(8), dp(4), dp(8))
                isFocusable = false
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply { setMargins(dp(3), 0, dp(3), 0) }
                addView(icon)
                addView(label)
                setOnClickListener {
                    trayIndex = i
                    updateTraySelection()
                    activateTray(i)
                }
            }
            trayButtons.add(TrayBtn(btn, icon, label))
            row.addView(btn)
        }
        trayOverlay.addView(trayPanel)
        root.addView(trayOverlay)
        refreshTrayLabels()
        updateTraySelection()
    }

    private fun speedLabel(): String {
        val s = SPEEDS[speedIndex]
        return if (s == s.toInt().toFloat()) "${s.toInt()}.0×" else "${s}×"
    }

    private fun refreshTrayLabels() {
        if (!::trayPanel.isInitialized || trayButtons.isEmpty()) return
        val playing = player?.isPlaying == true
        val labels = listOf(
            if (playing) "暂停" else "播放",
            "上一集",
            "下一集",
            "选集",
            speedLabel(),
            qualityLabel(),
            ASPECT_LABELS[aspectIndex],
            if (loopPlaylist) "循环 开" else "循环 关",
            "作者",
            if (playMode == MODE_TRAY) "传统" else "视频流"
        )
        trayButtons.forEachIndexed { i, btn ->
            // Only touch views whose caption actually changed: a full relayout
            // every 500 ms is noticeable on a 1GB TV box.
            if (i < labels.size && btn.label.text != labels[i]) btn.label.text = labels[i]
        }
        trayButtons.getOrNull(0)?.icon?.let { icon ->
            val g = if (playing) "pause" else "play"
            if (icon.glyph != g) icon.glyph = g
        }
    }

    private fun updateTraySelection() {
        trayButtons.forEachIndexed { i, btn ->
            val selected = i == trayIndex
            // tv-samples focus: white pill, dark icon + label, slight lift.
            val ink = if (selected) Color.parseColor("#141419") else C_TEXT_2
            btn.label.setTextColor(ink)
            btn.label.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (selected) 11.5f else 11f)
            btn.icon.tint = ink
            btn.root.background = if (selected) GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(12).toFloat()
            } else null
            btn.root.animate().cancel()
            val target = if (selected) 1.05f else 1f
            btn.root.animate().scaleX(target).scaleY(target)
                .setDuration(FOCUS_ANIM_MS).start()
        }
    }

    private val trayTick = object : Runnable {
        override fun run() {
            if (!trayVisible) return
            val exo = player ?: return
            val dur = exo.duration.coerceAtLeast(0L)
            val pos = exo.currentPosition.coerceAtLeast(0L)
            trayProgress.progress =
                if (dur > 0) ((pos * 1000) / dur).toInt().coerceIn(0, 1000) else 0
            trayTime.text = "${fmtTime(pos)} / ${fmtTime(dur)}"
            refreshTrayLabels()
            ui.postDelayed(this, 500)
        }
    }

    private val trayHidden = Runnable { hideTray() }

    private fun fmtTime(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        return String.format("%02d:%02d", total / 60, total % 60)
    }

    private fun showTray() {
        if (!inPlayer) return
        trayVisible = true
        trayIndex = 0
        trayOverlay.visibility = View.VISIBLE
        // SmartTube keeps the title/author block visible above the controls.
        infoPanel.visibility = View.VISIBLE
        hintText.visibility = View.GONE
        refreshTrayLabels()
        updateTraySelection()
        ui.removeCallbacks(trayTick)
        ui.post(trayTick)
        bumpTrayTimer()
    }

    private fun hideTray() {
        if (!trayVisible) return
        trayVisible = false
        trayOverlay.visibility = View.GONE
        ui.removeCallbacks(trayTick)
        ui.removeCallbacks(trayHidden)
        if (inPlayer) showOverlayTemporarily()
    }

    private fun bumpTrayTimer() {
        ui.removeCallbacks(trayHidden)
        if (trayVisible && autoHideOverlay) ui.postDelayed(trayHidden, TRAY_HIDE_MS)
    }

    private fun activateTray(index: Int) {
        when (index) {
            0 -> { togglePlay(); refreshTrayLabels() }
            1 -> previous()
            2 -> next()
            3 -> showEpisodeList()
            4 -> cycleSpeed()
            5 -> cycleQuality()
            6 -> cycleAspect()
            7 -> toggleLoop()
            8 -> { hideTray(); openAuthorOfCurrent() }
            9 -> cyclePlayMode()
        }
        bumpTrayTimer()
    }

    private fun cycleSpeed() {
        speedIndex = (speedIndex + 1) % SPEEDS.size
        player?.setPlaybackSpeed(SPEEDS[speedIndex])
        getSharedPreferences("player", MODE_PRIVATE)
            .edit().putInt("speed", speedIndex).apply()
        status("倍速 ${speedLabel()}")
        refreshTrayLabels()
    }

    private fun cycleAspect() {
        aspectIndex = (aspectIndex + 1) % ASPECT_MODES.size
        playerView.resizeMode = ASPECT_MODES[aspectIndex]
        getSharedPreferences("player", MODE_PRIVATE)
            .edit().putInt("aspect", aspectIndex).apply()
        status("画面比例：${ASPECT_LABELS[aspectIndex]}")
        refreshTrayLabels()
    }

    private fun toggleLoop() {
        loopPlaylist = !loopPlaylist
        getSharedPreferences("player", MODE_PRIVATE)
            .edit().putBoolean("loop", loopPlaylist).apply()
        status(if (loopPlaylist) "循环连播：开" else "循环连播：关")
        refreshTrayLabels()
    }

    private fun modeLabel(): String = if (playMode == MODE_TRAY) "传统" else "视频流"

    private fun playerHint(): String = if (playMode == MODE_TRAY) {
        "OK 暂停/播放 · ↑↓ 呼出工具栏 · ←→ 快退/快进 · 长按OK 作者主页 · 返回键 回首页"
    } else {
        "↑↓ 切换视频 · OK 暂停 · 长按OK 作者主页 · ←→ 快退/快进 · 返回键 回首页 · 菜单键 更多"
    }

    private fun cyclePlayMode() {
        playMode = if (playMode == MODE_TRAY) MODE_FEED else MODE_TRAY
        getSharedPreferences("player", MODE_PRIVATE)
            .edit().putString("mode", playMode).apply()
        if (playMode == MODE_FEED) hideTray()
        hintText.text = playerHint()
        status(
            if (playMode == MODE_TRAY) "传统模式 · OK 暂停/播放 · ↑↓ 呼出工具栏"
            else "视频流模式 · ↑↓ 切换视频"
        )
        refreshTrayLabels()
        if (menuVisible) refreshMenuKeepingFocus()
    }

    /** 默认最高档位：1080P → 2K → 4K。 */
    private fun cycleMaxQuality() {
        maxQuality = when (maxQuality) {
            "1080p" -> "1440p"
            "1440p" -> "2160p"
            else -> "1080p"
        }
        getSharedPreferences("player", MODE_PRIVATE)
            .edit().putString("maxQuality", maxQuality).apply()
        // 当前请求不能高过新上限。
        val tiers = listOf("540p", "720p", "1080p", "1440p", "2160p")
        if (tiers.indexOf(qualityRatio) > tiers.indexOf(maxQuality)) {
            qualityRatio = maxQuality
            getSharedPreferences("player", MODE_PRIVATE)
                .edit().putString("quality", qualityRatio).apply()
        }
        status("默认最高画质：${capLabel()}")
        if (menuVisible) refreshMenuKeepingFocus()
    }

    private fun toggleResume() {
        resumeEnabled = !resumeEnabled
        getSharedPreferences("player", MODE_PRIVATE)
            .edit().putBoolean("resume", resumeEnabled).apply()
        status("记忆续播：${if (resumeEnabled) "开" else "关"}")
        if (menuVisible) refreshMenuKeepingFocus()
    }

    private fun toggleLoopPlaylist() {
        loopPlaylist = !loopPlaylist
        getSharedPreferences("player", MODE_PRIVATE)
            .edit().putBoolean("loop", loopPlaylist).apply()
        status("循环连播：${if (loopPlaylist) "开" else "关"}")
        refreshTrayLabels()
        if (menuVisible) refreshMenuKeepingFocus()
    }

    private fun episodeSource(): List<FeedItem> =
        if (shareMix.isNotEmpty()) shareMix else catalog

    private val episodeAdapter = object : BaseAdapter() {
        override fun getCount(): Int = episodeSource().size
        override fun getItem(position: Int): Any = episodeSource()[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val tv = (convertView as? TextView) ?: TextView(this@NativeFeedActivity).apply {
                setTextColor(C_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setPadding(dp(16), dp(12), dp(16), dp(12))
            }
            val item = episodeSource()[position]
            val title = item.desc.ifBlank { "无标题" }.replace("\n", " ")
            tv.text = "${position + 1}. $title"
            val selected = position == episodeIndex
            tv.setTextColor(if (selected) Color.WHITE else C_TEXT_2)
            tv.background = if (selected) GradientDrawable().apply {
                setColor(ACCENT)
                cornerRadius = dp(8).toFloat()
            } else null
            return tv
        }
    }

    private fun buildEpisodeList() {
        episodeOverlay = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#E6000000"))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(36), dp(24), dp(36), dp(20))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F2141419"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), C_HAIRLINE_SOFT)
            }
            layoutParams = FrameLayout.LayoutParams(
                dp(620), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER
            )
        }
        episodeTitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setPadding(0, 0, 0, dp(12))
        }
        episodeList = ListView(this).apply {
            adapter = episodeAdapter
            isFocusable = false
            divider = null
            dividerHeight = 0
            setPadding(0, 0, 0, dp(8))
            setOnItemClickListener { _, _, position, _ -> playEpisodeAt(position) }
        }
        panel.addView(episodeTitle)
        panel.addView(
            episodeList,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        episodeOverlay.addView(panel)
        root.addView(episodeOverlay)
    }

    private fun showEpisodeList() {
        val list = episodeSource()
        if (list.isEmpty()) {
            status("当前没有可选的选集")
            return
        }
        episodeVisible = true
        episodeIndex = list.indexOfFirst { it.id == current?.id }.coerceAtLeast(0)
        val title = if (shareMix.isNotEmpty()) {
            shareMixName.ifBlank { "合集" }
        } else {
            tabs.getOrNull(currentTab)?.label ?: ""
        }
        episodeTitle.text = "选集 · $title（${list.size}）"
        episodeAdapter.notifyDataSetChanged()
        episodeOverlay.visibility = View.VISIBLE
        episodeList.setSelection(episodeIndex)
        // The tray stays "open": closing the list brings it back.
        trayOverlay.visibility = View.GONE
        ui.removeCallbacks(trayHidden)
    }

    private fun hideEpisodeList() {
        if (!episodeVisible) return
        episodeVisible = false
        episodeOverlay.visibility = View.GONE
        if (trayVisible) {
            trayOverlay.visibility = View.VISIBLE
            bumpTrayTimer()
        }
    }

    private fun playEpisodeAt(position: Int) {
        val list = episodeSource()
        val item = list.getOrNull(position) ?: return
        hideEpisodeList()
        pending.clear()
        history.clear()
        seen.add(item.id)
        for (i in 0 until position) history.add(list[i])
        history.add(item)
        cursor = history.size - 1
        for (i in position + 1 until list.size) {
            val rest = list[i]
            if (seen.add(rest.id)) pending.addLast(rest)
        }
        play(item)
        status("第 ${position + 1} 集 · 共 ${list.size} 集")
    }

    /** Keys while the 选集 list is open. */
    private fun handleEpisodeKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_BACK -> { hideEpisodeList(); true }
        KeyEvent.KEYCODE_DPAD_UP -> {
            if (episodeIndex > 0) {
                episodeIndex -= 1
                episodeAdapter.notifyDataSetChanged()
                episodeList.setSelection(episodeIndex)
            }
            true
        }
        KeyEvent.KEYCODE_DPAD_DOWN -> {
            if (episodeIndex < catalog.size - 1) {
                episodeIndex += 1
                episodeAdapter.notifyDataSetChanged()
                episodeList.setSelection(episodeIndex)
            }
            true
        }
        KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER -> { playEpisodeAt(episodeIndex); true }
        else -> true
    }

    /** Keys while the tray is open (左右选按钮，OK 执行，返回键收起). */
    private fun handleTrayKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_BACK -> { hideTray(); true }
        KeyEvent.KEYCODE_DPAD_LEFT -> {
            if (trayIndex > 0) trayIndex -= 1
            updateTraySelection(); bumpTrayTimer(); true
        }
        KeyEvent.KEYCODE_DPAD_RIGHT -> {
            if (trayIndex + 1 < trayButtons.size) trayIndex += 1
            updateTraySelection(); bumpTrayTimer(); true
        }
        KeyEvent.KEYCODE_DPAD_UP,
        KeyEvent.KEYCODE_DPAD_DOWN -> {
            // 工具栏是单行：上下没有第二个落点，保持当前按钮即可。
            bumpTrayTimer(); true
        }
        KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER -> { activateTray(trayIndex); true }
        KeyEvent.KEYCODE_MENU,
        KeyEvent.KEYCODE_SETTINGS,
        KeyEvent.KEYCODE_INFO -> { hideTray(); showMenu(); true }
        else -> { bumpTrayTimer(); true }
    }

    /**
     * 短剧/放映厅: 搜索流一次只回几条，墙体不足 80 条时继续补几轮，
     * 避免刷新后只落下一两个视频。
     */
    private fun topUpSection() {
        repeat(5) { i ->
            ui.postDelayed({
                val spec = tabs.getOrNull(currentTab)
                if (spec == null || spec.keywords.isEmpty()) return@postDelayed
                if (inPlayer) return@postDelayed
                if (catalog.size < 80) pump?.requestMore()
            }, 2_000L + i * 2_000L)
        }
    }

    /** Menu key → refresh: re-pull the current tab / author page / queue. */
    private fun refreshCurrent() {
        if (inPlayer) {
            pending.clear()
            pump?.requestMore()
            status("正在刷新推荐…")
            return
        }
        if (authorMode) {
            authorResults.clear()
            authorFailed = false
            resultIndex = 0
            showResults()
            requestAuthorPosts()
            status("正在刷新作者主页…")
            return
        }
        val spec = tabs.getOrNull(currentTab) ?: return
        // 软刷新：旧墙先留着，新内容到达后由 enqueue 整墙替换。以前先 resetQueue
        // 再请求，一旦接口限流/超时，墙就永久空着，只能看到“暂无可播放的视频”。
        val hadWall = catalog.isNotEmpty()
        if (hadWall) {
            refreshPending = true
        } else {
            resetQueue()
            homeIndex = 0
        }
        ui.removeCallbacks(refreshTimeout)
        ui.postDelayed(refreshTimeout, 12_000L)
        // 墙体拉满 MAX_CATALOG 时 pump 会停掉自动抓取；刷新必须先重新放行。
        pump?.setFetchEnabled(true)
        when {
            currentTab == MINE_TAB -> pump?.loadMine(MINE_SECTIONS[mineSection])
            spec.keywords.isNotEmpty() -> {
                pump?.loadSection(spec.keywords, force = true)
                topUpSection()
            }
            spec.label == "关注" -> pump?.loadLoginFeed("follow", spec.url)
            else -> pump?.loadTab(spec.url, true, force = true)
        }
        homeEmpty.text = "正在刷新「${spec.label}」…"
        homeEmpty.visibility = if (catalog.isEmpty()) View.VISIBLE else View.GONE
        refreshHome()
        status("正在刷新「${spec.label}」…")
    }

    private fun setupFullScreen() {
        window.setBackgroundDrawableResource(android.R.color.black)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.setFlags(
                WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN
            )
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // -------------------------------------------------------------- feed/queue

    private fun createPump(): NativePump = NativePump(this, object : FeedPump.Callback {
        override fun onFeed(items: List<FeedItem>) {
            // 短剧 is fed by drama keywords, so every hit is already relevant;
            // filtering by title used to cut 12 results down to ~5.
            enqueue(items)
        }

        /** One of 我的 lists; already filtered to the signed-in account. */
        override fun onMineList(section: String, items: List<FeedItem>) {            if (currentTab != MINE_TAB) return
            if (section != MINE_SECTIONS.getOrNull(mineSection)) return
            if (items.isEmpty()) {
                // Clear the stale wall and its snapshot: the account really has
                // nothing here, so showing old/foreign covers would be a lie.
                resetQueue()
                getSharedPreferences("feed_cache", MODE_PRIVATE)
                    .edit().putString("mine4_$mineSection", "[]").apply()
                homeEmpty.text = when (section) {
                    "作品" -> "「我的·作品」暂无公开作品\n私密作品请在手机端查看 · 菜单键刷新"
                    "喜欢" -> "「我的·喜欢」暂无点赞内容\n菜单键 → 刷新当前栏目"
                    else -> "「我的·收藏」暂无收藏内容\n菜单键 → 刷新当前栏目"
                }
                homeEmpty.visibility = View.VISIBLE
                refreshHome()
                status("「我的·$section」0 条")
                return
            }
            enqueue(items)
            status("「我的·$section」${catalog.size} 条")
        }

        /** 关注 prefetched in the background: its tab opens with content. */
        override fun onWarmFeed(kind: String, items: List<FeedItem>) {
            if (kind != "follow") return
            val idx = tabs.indexOfFirst { it.label == "关注" }
            if (idx < 0) return
            warmFeeds[idx] = items
            if (currentTab == idx && !inPlayer && catalog.isEmpty()) {
                enqueue(items)
                status("「关注」已就绪 ${items.size} 条")
            }
        }

        /** 手机投递的分享视频解析完成（null 表示失败）。 */
        override fun onSharedVideo(item: FeedItem?, reason: String) {
            ui.post {
                if (item == null) {
                    status("分享视频解析失败（$reason）· 请确认电视端已登录后重试")
                } else {
                    sharedToken++
                    playSharedItem(item)
                }
            }
        }
        override fun onSearchResult(keyword: String, items: List<FeedItem>) {
            if (historyMode) return
            if (keyword != searchKeyword) return
            if (items.isEmpty()) return
            searching = false
            ui.removeCallbacks(searchFallback)
            for (item in items) {
                if (searchResults.none { it.id == item.id }) searchResults.add(item)
            }
            resultsAdapter.notifyDataSetChanged()
            searchHits = searchResults.size
            saveSearchCache(keyword)
            Log.d("NativeFeed", "search hits ${searchResults.size}")
            status("搜索到 ${searchResults.size} 条")
            // 结果到达时列表还停在“正在搜索”的空状态：只改标题会让网格一直
            // 保持 GONE，看起来就是“只有条数、没有内容”。这里统一切到结果态。
            if (resultsOverlay.visibility == View.VISIBLE) {
                showResults(keepFocus = true)
            } else {
                showResults()
            }
        }
        override fun onSearchAuthors(keyword: String, authors: List<AuthorHit>) {
            if (keyword != searchKeyword) return
            if (authors.isEmpty()) return
            // Video rows and the user channel arrive separately: merge.
            for (a in authors) {
                if (searchAuthors.none { it.secUid == a.secUid }) searchAuthors.add(a)
            }
            if (resultsOverlay.visibility == View.VISIBLE) showResults(keepFocus = true)
            saveSearchCache(keyword)
        }
        override fun onSearchBlocked() {
            if (!searching) return
            if (searchResults.isNotEmpty()) return
            searching = false
            searchLoginBroken = true
            sessionDead = true
            ui.removeCallbacks(searchFallback)
            resultsEmpty.text =
                "抖音要求先登录才能搜索（2483）\n\n" +
                "当前登录已失效：按 OK 重新扫码登录；\n" +
                "或菜单键 → 导入登录 Cookie\n" +
                "登录后会自动重搜「$searchKeyword」"
            resultsEmpty.visibility = View.VISIBLE
            resultsList.visibility = View.GONE
            resultsHint.text = "OK 重新登录      返回键 关闭"
            status("搜索校验未通过 · 需要换登录会话")
        }
        override fun onAuthorFeed(items: List<FeedItem>) {
            if (!authorMode) return
            if (items.isEmpty()) {
                // Both attempts came back empty: stop pretending to load.
                markAuthorFailed()
                return
            }
            authorSeq++
            val hadItems = authorResults.isNotEmpty()
            val keepIndex = resultIndex
            val ids = HashSet<String>()
            authorResults.clear()
            for (item in items) if (ids.add(item.id)) authorResults.add(item)
            resultIndex = if (hadItems) keepIndex.coerceIn(0, authorResults.size - 1) else 0
            showResults(keepFocus = hadItems)
            status("@$authorName · ${authorResults.size} 个作品")
        }

        override fun onStatus(text: String) {
            if (current == null) status(text)
        }
        override fun onSectionFeed(items: List<FeedItem>) {
            // Keyword sections are already on-topic; filtering by title was what
            // left 短剧 with only ~5 of every 12 results.
            sectionBlockedStreak = 0
            enqueue(items)
        }
        override fun onSectionBlocked() {
            if (inPlayer) return
            val spec = tabs.getOrNull(currentTab) ?: return
            if (spec.keywords.isEmpty()) return
            // Not logged in: the section API needs a session. Logged in: 2483
            // means throttling, keep polling instead of swapping the source.
            if (hasLoginCookie()) {
                sectionBlockedStreak++
                if (sectionBlockedStreak == 3) {
                    status("「${spec.label}」接口限流，请稍后按菜单键刷新")
                }
                return
            }
            homeEmpty.text = "「${spec.label}」需要登录抖音\n在「我的」里扫码登录后即可查看"
            refreshHome()
        }
        override fun onDebug(line: String) = pushDiag(line)
        override fun onFatal(message: String) = status(message)
    })

    private fun pushDiag(line: String) {
        diagLines.addLast(line)
        while (diagLines.size > 5) diagLines.removeFirst()
        diagText.text = diagLines.joinToString("\n")
    }

    /**
     * Feed data lands here. On the home wall it only grows the catalog - the
     * app must never start playing on its own. During playback the same items
     * also extend the up/down queue.
     */
    private fun enqueue(items: List<FeedItem>) {
        // 软刷新到货：旧墙整面换掉，再从第 0 格开始铺新内容。
        if (refreshPending && items.isNotEmpty() && !inPlayer) {
            refreshPending = false
            ui.removeCallbacks(refreshTimeout)
            pending.clear()
            history.clear()
            seen.clear()
            catalog.clear()
            cursor = -1
            current = null
            homeIndex = 0
        }
        var added = 0
        for (item in items) {
            if (catalog.size >= MAX_CATALOG) break
            if (!seen.add(item.id)) continue
            catalog.add(item)
            if (inPlayer) pending.addLast(item)
            added++
        }
        if (added > 0) {
            wallLoading = false
            pushDiag("catalog=${catalog.size}")
            homeAdapter.notifyDataSetChanged()
            homeEmpty.visibility = View.GONE
            if (!inPlayer) {
                homeGrid.setSelection(homeIndex)
                updateDetailPanel()
            }
            // Keep the tab's snapshot so the next visit is instant; writes are
            // coalesced because a burst delivers several batches per second.
            scheduleSnapshot()
            if (!inPlayer) {
                val from = homeIndex.coerceIn(0, (catalog.size - 1).coerceAtLeast(0))
                ThumbLoader.prefetch(catalog.drop(from).take(12).map { it.cover })
            }
        }
        // A full wall needs no more polling; the menu key can still pull more.
        pump?.setFetchEnabled(catalog.size < MAX_CATALOG)
        if (inPlayer && current == null && pending.isNotEmpty()) playNext()
    }

    /** Coalesced wall snapshot write (see enqueue). */
    private val snapshotTask = Runnable { saveSnapshot() }

    private fun scheduleSnapshot() {
        ui.removeCallbacks(snapshotTask)
        ui.postDelayed(snapshotTask, 800)
    }

    private fun saveSnapshot() {
        val key = if (currentTab == MINE_TAB) "mine4_$mineSection" else "tab_$currentTab"
        getSharedPreferences("feed_cache", MODE_PRIVATE)
            .edit().putString(key, FeedCache.toJson(catalog)).apply()
    }

    private fun playNext() {
        val next = pending.pollFirst()
        if (next == null) {
            status("缓冲中…正在获取更多视频")
            pump?.requestMore()
            return
        }
        if (cursor < history.size - 1) {
            history.subList(cursor + 1, history.size).clear()
        }
        history.add(next)
        cursor = history.size - 1
        play(next)
    }

    private fun play(item: FeedItem) {
        // Music / image posts reach the wall with an audio file where the
        // video id should be; the player can only fail on them.
        if (item.uri.contains("://")) {
            status("该内容不是视频，已跳到下一个")
            ui.postDelayed({ next() }, 300)
            return
        }
        if (current != null && current?.id != item.id) saveProgress()
        current = item
        recordHistory(item)
        resumePos = if (resumeEnabled) {
            getSharedPreferences("progress", MODE_PRIVATE).getLong(item.id, 0L)
        } else 0L
        authorText.text = if (item.author.isBlank()) "抖音" else "@${item.author}"
        descText.text = item.desc
        descText.visibility = if (item.desc.isBlank()) View.GONE else View.VISIBLE
        resText.text = "请求 ${qualityRatio.uppercase()} · 源 ${item.width}×${item.height}"
        hintText.text = playerHint()
        refreshTrayLabels()

        val exo = player ?: return
        pushDiag("play ${item.width}x${item.height} ${item.url.take(46)}")
        Log.d(TAG, "url=${item.url}")

        // The CDN links in the feed JSON (ply_type=4 / tk=webid) answer 403 to
        // every direct request, even from the page itself. Douyin's own player
        // goes through /aweme/v1/play/, which redirects to a link that works.
        attempts = buildAttempts(item)
        attemptIndex = 0
        if (attempts.isEmpty()) {
            status("该视频没有可用的播放地址")
            ui.postDelayed({ next() }, 300)
            return
        }
        Log.d(TAG, "uri=${item.uri} hi=${item.hiUri} quality=$qualityRatio play=${attempts.first().first}")
        autoHideOverlay = true
        prepareSource(attempts.first().first, attempts.first().second)

        if (pending.size < 2) pump?.requestMore()
        showOverlayTemporarily()
        statusText.visibility = View.GONE
    }

    /** Keep the most recent 60 played items for the 播放历史 page. */
    private fun recordHistory(item: FeedItem) {
        watchHistory.removeAll { it.id == item.id }
        watchHistory.add(0, item)
        while (watchHistory.size > 60) watchHistory.removeAt(watchHistory.size - 1)
        getSharedPreferences("history", MODE_PRIVATE)
            .edit().putString("items", FeedCache.toJson(watchHistory)).apply()
    }

    /** Remember where playback stopped so the next visit can resume. */
    private fun saveProgress() {
        val item = current ?: return
        val exo = player ?: return
        val pos = exo.currentPosition
        val dur = exo.duration.takeIf { it > 0 } ?: item.durationMs
        if (pos < 5_000 || (dur > 0 && pos > dur - 8_000)) {
            getSharedPreferences("progress", MODE_PRIVATE).edit().remove(item.id).apply()
        } else {
            getSharedPreferences("progress", MODE_PRIVATE).edit().putLong(item.id, pos).apply()
        }
    }

    private fun qualityLabel(): String = when (qualityRatio) {
        "2160p" -> "4K"
        "1440p" -> "2K"
        "1080p" -> "1080P"
        "720p" -> "720P"
        "540p" -> "540P"
        else -> qualityRatio.uppercase()
    }

    private fun capLabel(): String = when (maxQuality) {
        "2160p" -> "4K"
        "1440p" -> "2K"
        else -> "1080P"
    }

    private fun playEndpoint(item: FeedItem, ratio: String, line: Int = 0): String =
        playEndpointId(item.uri, ratio, line)

    private fun playEndpointId(uri: String, ratio: String, line: Int = 0): String =
        "https://www.douyin.com/aweme/v1/play/?video_id=$uri&ratio=$ratio&line=$line"

    /**
     * Playback ladder. The play endpoint resolves exactly the rendition whose
     * `video_id` it is given, so the 1080P id is requested first with the
     * signed-in Cookie and a Referer - that combination is what stops every
     * video from being served as the anonymous 576p default. Each later entry
     * trades quality for a better chance of decoding.
     */
    private fun buildAttempts(
        item: FeedItem
    ): List<Triple<String, HashMap<String, String>, String>> {
        val out = ArrayList<Triple<String, HashMap<String, String>, String>>()
        fun add(label: String, url: String, headers: HashMap<String, String>) {
            if (url.isBlank()) return
            if (out.any { it.first == url }) return
            out.add(Triple(url, headers, label))
        }
        val hi = item.hiUri.ifEmpty { item.uri }
        if (hi.isNotEmpty()) {
            add(
                "",
                playEndpointId(hi, qualityRatio),
                playHeaders(item, withReferer = true, withCookie = true)
            )
            if (item.uri.isNotEmpty() && item.uri != hi) {
                // The TV-safe rendition of the same video.
                add(
                    "默认清晰度重试…",
                    playEndpoint(item, qualityRatio),
                    playHeaders(item, withReferer = true, withCookie = true)
                )
            }
            val lower = when (qualityRatio) {
                "2160p" -> "1440p"
                "1440p" -> "1080p"
                "1080p" -> "720p"
                "720p" -> "540p"
                else -> ""
            }
            if (lower.isNotEmpty()) {
                add("换清晰度重试…", playEndpointId(hi, lower), playHeaders(item))
            }
            add(
                "换线路重试…",
                playEndpointId(hi, "540p", 1),
                playHeaders(item, withCookie = true)
            )
        }
        if (item.url.isNotEmpty()) {
            add("换源重试…", item.url, playHeaders(item))
            add(
                "源+登录态重试…",
                item.url,
                playHeaders(item, withReferer = true, withCookie = true)
            )
        }
        val alt = item.altUri
        if (alt.isNotEmpty() && alt != hi && alt != item.uri) {
            add(
                "备用清晰度重试…",
                playEndpointId(alt, "540p", 1),
                playHeaders(item)
            )
        }
        if (out.isEmpty() && item.url.isNotEmpty()) add("", item.url, playHeaders(item))
        return out
    }

    /** 在“最高档位”以内循环：540P → 720P → 1080P → 2K → 4K。 */
    private fun cycleQuality() {
        val tiers = listOf("540p", "720p", "1080p", "1440p", "2160p")
        val capIdx = tiers.indexOf(maxQuality).let { if (it < 0) tiers.indexOf("1080p") else it }
        val cur = tiers.indexOf(qualityRatio).let { if (it < 0) 0 else it }
        qualityRatio = tiers[if (cur >= capIdx) 0 else cur + 1]
        getSharedPreferences("player", MODE_PRIVATE)
            .edit().putString("quality", qualityRatio).apply()
        status("画质：${qualityLabel()}")
        if (menuVisible) refreshMenuKeepingFocus()
        val item = current ?: return
        val list = buildAttempts(item)
        if (list.isEmpty()) return
        attempts = list
        attemptIndex = 0
        resText.text = "请求 ${qualityRatio.uppercase()} · 源 ${item.width}×${item.height}"
        prepareSource(list.first().first, list.first().second)
    }

    /** Media request headers; see the note inside. */
    private fun playHeaders(
        item: FeedItem,
        withReferer: Boolean = false,
        withCookie: Boolean = false
    ): HashMap<String, String> {
        val headers = HashMap<String, String>()
        // No Referer/Origin and no Cookie by default: some douyin CDN vendors
        // answer 403 when a referer is present, and the play endpoint redirects
        // fine without one. Retries add them back selectively.
        headers["User-Agent"] = UA
        headers["Accept"] = "*/*"
        headers["Accept-Language"] = "zh-CN,zh;q=0.9,en-US;q=0.8"
        if (withReferer) headers["Referer"] = "https://www.douyin.com/"
        if (withCookie) {
            val cookie = android.webkit.CookieManager.getInstance()
                .getCookie("https://www.douyin.com")
            if (!cookie.isNullOrEmpty()) headers["Cookie"] = cookie
        }
        return headers
    }

    /** Build a progressive source and hand it to the player. */
    private fun prepareSource(url: String, headers: Map<String, String>) {
        val exo = player ?: return
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(UA)
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(headers)

        runCatching {
            val source = DefaultMediaSourceFactory(this)
                .setDataSourceFactory(httpFactory)
                .createMediaSource(MediaItem.fromUri(url))
            exo.setMediaSource(source)
            exo.prepare()
            exo.playWhenReady = true
        }.onFailure {
            pushDiag("prep err ${it.javaClass.simpleName}")
        }
    }

    private fun resetQueue() {
        refreshPending = false
        ui.removeCallbacks(refreshTimeout)
        pending.clear()
        history.clear()
        seen.clear()
        catalog.clear()
        wallLoading = false
        homeIndex = 0
        homeAdapter.notifyDataSetChanged()
        if (::homeGrid.isInitialized) homeGrid.setSelection(0)
        if (::homeEmpty.isInitialized) homeEmpty.visibility = View.VISIBLE
        cursor = -1
        current = null
        player?.stop()
        player?.clearMediaItems()
    }

    // ------------------------------------------------------------------ search

    private fun showSearchDialog() {
        Log.d(TAG, "showSearch")
        if (::trayOverlay.isInitialized && trayVisible) hideTray()
        if (::episodeOverlay.isInitialized && episodeVisible) hideEpisodeList()
        tabBar.visibility = View.GONE
        searchOverlay.visibility = View.VISIBLE
        searchInput.setText(searchKeyword)
        searchInput.setSelection(searchInput.text.length)
        searchInput.requestFocus()
        ensureLanServer()
        ui.postDelayed({ updateLanQr() }, 250)
        // No auto keyboard: it would cover the QR. Tapping the field still
        // opens the IME for remote users, and the phone page is the fast path.
    }

    /** Start the phone-side search page once; it lives as long as the app. */
    private fun ensureLanServer() {
        if (lanServer != null) return
        lanServer = LanSearchServer(
            startPort = 8765,
            onKeyword = { kw ->
                ui.post {
                    hideSearch()
                    startSearch(kw)
                }
            },
            onLink = { link ->
                ui.post {
                    hideSearch()
                    playSharedLink(link)
                }
            }
        ).also { it.start() }
    }

    /**
     * 手机端投递的分享文案：取出短链并解析出 aweme_id，再让已登录的隐藏
     * WebView 用带签名的详情接口取回视频信息，最后原生播放。
     */
    private fun playSharedLink(raw: String) {
        val token = ++sharedToken
        Log.d("ShareLink", "raw=${raw.take(40)}")
        showShareCard("正在解析分享链接…")
        // 预热实例立刻释放：缓存已经写到磁盘，留它在内存里只会和解析 WebView 抢 CPU/内存。
        LoginPrewarm.stop()
        Thread {
            val finalUrl = runCatching {
                val link = Regex("https?://[^\\s，。；、）)]+").find(raw)?.value
                    ?.trimEnd('`', '"', '\'', '.', ',', ';', '）', ')', '】', '」', '』')
                if (link.isNullOrBlank()) "" else resolveRedirect(link)
            }.getOrDefault("")
            ui.post {
                if (token != sharedToken) return@post
                val id = extractSharedId(finalUrl)
                Log.d("ShareLink", "final=${finalUrl.take(80)} id=$id")
                if (id == null) {
                    shareCardFail("链接无效 · 不是抖音视频链接") { playSharedLink(raw) }
                } else {
                    shareResolver?.cancel()
                    sharePending = true
                    pendingShare = null
                    pendingMixId = ""
                    pendingMixName = ""
                    shareResolver = ShareResolver(
                        this,
                        onDone = { item ->
                            ui.post {
                                // 旧链接的解析结果晚到：直接丢弃，别覆盖新一次投递。
                                if (token != sharedToken) return@post
                                sharePending = false
                                if (item == null) {
                                    pendingShare = null
                                    shareCardFail("解析失败 · 请确认电视端已登录") {
                                        playSharedLink(raw)
                                    }
                                } else {
                                    sharedToken++
                                    playSharedItem(item)
                                }
                            }
                        },
                        // 快路径：已签名的详情接口，通常 1 秒内出结果，不用等 WebView。
                        fastDetail = { linkId, cb ->
                            val p = pump
                            if (p == null) {
                                cb(null)
                            } else {
                                p.resolveSharedVideo(linkId) { detail ->
                                    if (token == sharedToken && detail != null) pendingShare = detail
                                    cb(detail?.item)
                                }
                            }
                        },
                        onMix = { mixId, mixName ->
                            // WebView 兜底路径：详情 JSON 里同样带 mix_info。
                            if (token == sharedToken) {
                                pendingMixId = mixId
                                pendingMixName = mixName
                            }
                        }
                    ).also { it.resolve(id) }
                    // 分段提示：快路径一般 1~3 秒完成，这几条只在卡住时出现。
                    ui.postDelayed({ if (sharePending) shareCardPhase("正在读取视频详情…") }, 5_000)
                    ui.postDelayed({ if (sharePending) shareCardPhase("正在加载视频页面，请稍候…") }, 15_000)
                    ui.postDelayed({ if (sharePending) shareCardPhase("解析较慢，最多再等 10 秒…") }, 20_000)
                }
            }
        }.apply { isDaemon = true; name = "share-resolve" }.start()
    }

    private fun extractSharedId(url: String): String? = listOf(
        Regex("/video/(\\d{6,})"),
        Regex("/share/video/(\\d{6,})"),
        Regex("[?&]modal_id=(\\d{6,})"),
        Regex("[?&]aweme_id=(\\d{6,})")
    ).firstNotNullOfOrNull { it.find(url)?.groupValues?.getOrNull(1) }

    private fun playSharedItem(item: FeedItem) {
        backPressedAt = 0L
        fromResults = false
        if (::trayOverlay.isInitialized && trayVisible) hideTray()
        if (::episodeOverlay.isInitialized && episodeVisible) hideEpisodeList()
        inPlayer = true
        homeView.visibility = View.GONE
        infoPanel.visibility = View.VISIBLE
        tabBar.visibility = View.GONE
        pending.clear()
        history.clear()
        cursor = 0
        seen.add(item.id)
        history.add(item)
        val detail = pendingShare
        pendingShare = null
        play(item)
        // 等待卡片还在：先切成「已接收」，800ms 后收起，让用户看到结果。
        if (shareCard?.visibility == View.VISIBLE) {
            shareCardSuccess(item.author)
            ui.postDelayed({ hideShareCard() }, 850)
        } else {
            status("正在播放分享视频 · ${item.author}")
        }
        // 合集/短剧：先播当前这一集，分集列表后台补，不拖慢首帧。
        // 快路径给 mixId；快路径失败时用 WebView 兜底解析到的同名字段。
        val mixId = detail?.mixId.orEmpty().ifBlank { pendingMixId }
        val mixName = detail?.mixName.orEmpty().ifBlank { pendingMixName }
        pendingMixId = ""
        pendingMixName = ""
        shareMix = emptyList()
        shareMixName = ""
        if (mixId.isNotBlank()) {
            shareMixName = mixName
            pump?.loadMixEpisodes(mixId) { list ->
                ui.post {
                    // 已经退出播放器 / 换了别的视频，就别再挂合集了。
                    if (current?.id != item.id) return@post
                    if (list.any { it.id == item.id }) {
                        shareMix = list
                        status("合集「${mixName.ifBlank { "短剧" }}」· 共 ${list.size} 集 · 播完自动连播")
                    }
                }
            }
        }
    }

    /** 手动跟随 302（HttpURLConnection 在 connect() 时不会更新最终 URL）。 */
    private fun resolveRedirect(link: String): String {
        var current = link
        repeat(5) {
            val next = runCatching {
                val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", UA)
                }
                val code = conn.responseCode
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (code in 300..399 && !location.isNullOrBlank()) {
                    if (location.startsWith("http")) location
                    else URL(URL(current), location).toString()
                } else null
            }.getOrNull() ?: return current
            current = next
        }
        return current
    }

    /** Draw the QR of this device's LAN address, refreshed on every open. */
    private fun updateLanQr() {
        val ip = LanSearchServer.localIp()
        val port = lanServer?.port ?: 0
        if (ip.isEmpty() || port == 0) {
            lanQr.setImageDrawable(null)
            lanHint.text = "手机扫码搜索或投递分享链接\n未连接局域网"
            return
        }
        val url = "http://$ip:$port/"
        lanHint.text = "手机扫码搜索或投递分享链接\n$url"
        // Render the code at 320px and let the view downscale: crisp modules,
        // scannable from across the room.
        val size = 320
        val bmp = runCatching {
            val m = com.google.zxing.qrcode.QRCodeWriter().encode(
                url, com.google.zxing.BarcodeFormat.QR_CODE, size, size
            )
            val px = IntArray(size * size)
            for (y in 0 until size) for (x in 0 until size) {
                px[y * size + x] = if (m[x, y]) Color.BLACK else Color.WHITE
            }
            android.graphics.Bitmap.createBitmap(
                px, size, size, android.graphics.Bitmap.Config.ARGB_8888
            )
        }.getOrNull()
        lanQr.setImageBitmap(bmp)
        (lanQr.drawable as? android.graphics.drawable.BitmapDrawable)
            ?.paint?.isFilterBitmap = false
    }

    private fun hideSearch() {
        Log.d(TAG, "hideSearch")
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        imm?.hideSoftInputFromWindow(searchInput.windowToken, 0)
        searchOverlay.visibility = View.GONE
        showOverlayTemporarily()
    }

    private fun buildSearchOverlay() {
        searchOverlay = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#CC000000"))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F21A1A1A"))
                cornerRadius = dp(16).toFloat()
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                marginStart = dp(28)
                marginEnd = dp(28)
            }
        }
        panel.addView(TextView(this).apply {
            text = "搜索抖音"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setPadding(0, 0, 0, dp(8))
        })
        // Phone input: a TV remote cannot type Chinese. The QR opens a one
        // field page on the phone that posts the keyword back over the LAN.
        // Kept above the field so the soft keyboard never covers it.
        val lanRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        lanQr = ImageView(this).apply {
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            scaleType = ImageView.ScaleType.FIT_XY
        }
        // Ten-inch TV, user sits 2-3 m away: a 96dp code cannot be scanned.
        lanRow.addView(lanQr, LinearLayout.LayoutParams(dp(200), dp(200)))
        lanHint = TextView(this).apply {
            setTextColor(Color.parseColor("#CCFFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(20), 0, 0, 0)
            text = "手机扫码搜索或投递分享链接"
        }
        lanRow.addView(lanHint)
        panel.addView(lanRow)
        searchInput = EditText(this).apply {
            hint = "输入关键词，回车开始搜索"
            setSingleLine()
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#88888888"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setBackgroundColor(Color.parseColor("#33FFFFFF"))
            setPadding(dp(18), dp(12), dp(18), dp(12))
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, actionId, _ ->
                // Soft keyboards swallow the enter key, so the IME search
                // action is the only reliable submit on a phone.
                if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH ||
                    actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                ) {
                    submitSearch()
                    true
                } else {
                    false
                }
            }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN &&
                    (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
                ) {
                    submitSearch()
                    true
                } else {
                    false
                }
            }
        }
        panel.addView(searchInput, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        panel.addView(TextView(this).apply {
            text = "回车 = 搜索     返回键 = 取消"
            setTextColor(Color.parseColor("#99FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, dp(8), 0, 0)
        })
        // Explicit buttons: a phone IME can swallow the enter key, and a TV
        // remote cannot type at all until the soft keyboard is up.
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        row.addView(actionButton("搜索") { submitSearch() })
        row.addView(actionButton("取消") { hideSearch() })
        panel.addView(row)
        searchOverlay.addView(panel)
        root.addView(searchOverlay)
    }

    private fun actionButton(label: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            background = GradientDrawable().apply {
                setColor(
                    if (label == "搜索") Color.parseColor("#FE2C55") else Color.parseColor("#3A3A3A")
                )
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(28), dp(12), dp(28), dp(12))
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(12) }
        }

    private fun submitSearch() {
        val kw = searchInput.text.toString().trim()
        hideSearch()
        if (kw.isNotEmpty()) startSearch(kw)
    }

    /**
     * The hidden page stayed silent too long. No foreground WebView is opened
     * (it lags badly on TVs): just say so and let OK retry / the user log in.
     */
    private val searchFallback: Runnable = Runnable {
        if (!searching) return@Runnable
        searching = false
        if (searchResults.isNotEmpty()) return@Runnable
        resultsEmpty.text = if (!hasLoginCookie()) {
            "搜索需要先登录抖音\n\n按 OK 打开登录页，登录后会自动重新搜索"
        } else {
            "抖音响应较慢，仍在等待…\n\nOK 重试 · 返回键 关闭\n\n" + diagTail()
        }
        resultsEmpty.visibility = View.VISIBLE
        resultsList.visibility = View.GONE
        resultsHint.text = "OK 重试 · 返回键 关闭"
        status("搜索没有结果")
    }

    /**
     * Searches run inside the already-loaded hidden page, so the critical path
     * is the network round trip only. Cached hits of the same keyword paint
     * first, then the network answer replaces them.
     */
    private fun startSearch(keyword: String) {
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        searchKeyword = kw
        searchHits = 0
        searchLoginBroken = false
        authorMode = false
        authorResults.clear()
        chipFocused = false
        searchAuthors.clear()
        searchResults.clear()
        resultsAdapter.notifyDataSetChanged()
        hideSearch()
        ui.removeCallbacks(searchFallback)
        val cached = readSearchCache(kw)
        if (cached != null) {
            searchResults.addAll(cached.first)
            searchAuthors.addAll(cached.second)
            searchHits = searchResults.size
        }
        searching = true
        showResults()
        Log.d("NativeFeed", "search go $kw")
        // Anonymous web search is answered with 2483 ("请先登录"), so with no
        // signed-in session the honest answer is the login prompt - waiting for
        // a timeout only looks like "search is broken".
        if (!hasLoginCookie() && cached == null) {
            searching = false
            resultsEmpty.text =
                "搜索需要先登录抖音\n\n按 OK 打开登录页，登录后会自动重新搜索"
            resultsEmpty.visibility = View.VISIBLE
            resultsList.visibility = View.GONE
            resultsHint.text = "OK 扫码登录      返回键 关闭"
            status("搜索需要先登录抖音")
            return
        }
        status(if (cached != null) "已显示上次结果 · 正在更新…" else "正在搜索「$kw」…")
        // 全程在后台隐藏页完成：先让它自己签名直搜，失败就导航到搜索页，
        // 由隐藏页镜像页面自身的签名请求。电视上不打开任何前台网页。
        pump?.searchNow(kw)
        ui.postDelayed(searchFallback, 20_000)
    }

    /** Cached wall + author card of [kw], or null when there is no fresh copy. */
    private fun readSearchCache(kw: String): Pair<List<FeedItem>, List<AuthorHit>>? {
        val raw = getSharedPreferences("search_cache", MODE_PRIVATE)
            .getString("kw_$kw", null) ?: return null
        val o = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: return null
        if (System.currentTimeMillis() - o.optLong("t") > 6 * 3600_000L) return null
        val items = FeedCache.fromJson(o.optJSONArray("items")?.toString().orEmpty())
        if (items.isEmpty()) return null
        val authors = ArrayList<AuthorHit>()
        val arr = o.optJSONArray("authors") ?: org.json.JSONArray()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            authors.add(
                AuthorHit(a.optString("n"), a.optString("s"), a.optLong("f"), a.optString("g"))
            )
        }
        return items to authors
    }

    /** Same slot SearchActivity uses, so the two share one cache. */
    private fun saveSearchCache(kw: String) {
        if (kw != searchKeyword || searchResults.isEmpty()) return
        val o = org.json.JSONObject()
        o.put("t", System.currentTimeMillis())
        o.put("items", org.json.JSONArray(FeedCache.toJson(searchResults)))
        val arr = org.json.JSONArray()
        for (a in searchAuthors) {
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
            .edit().putString("kw_$kw", o.toString()).apply()
    }

    /** Open the QR login page; repeat the pending search on success if asked. */
    private fun openLoginForSearch(retrySearch: Boolean = true) {
        retrySearchAfterLogin = retrySearch
        loginLauncher.launch(Intent(this, LoginActivity::class.java))
    }

    /**
     * Drop every douyin cookie and rebuild the pump, so 关注/我的 and search
     * fall back to the signed-out state instead of a half-broken session.
     */
    private fun logout() {
        CookieHelper.clearAllCookies(this)
        // 落盘的旧 Cookie 也要一起删掉，否则下次启动会把它恢复回来。
        resetQueue()
        pump?.stop()
        pump = createPump()
        pump?.start()
        status("已退出登录 · 按 OK 可重新扫码登录")
    }

    private fun next() {
        // 分享进来的合集/短剧：按分集顺序连播，不掺入首页推荐。
        if (shareMix.isNotEmpty()) {
            val i = shareMix.indexOfFirst { it.id == current?.id }
            if (i >= 0 && i + 1 < shareMix.size) {
                play(shareMix[i + 1])
                status("第 ${i + 2} 集 · 共 ${shareMix.size} 集")
            } else {
                status("已经是最后一集")
            }
            return
        }
        if (pending.isEmpty()) {
            // 循环连播：片单播完后回到第一条，而不是停在黑屏等新视频。
            if (loopPlaylist && history.isNotEmpty()) {
                val first = history.first()
                pending.clear()
                history.clear()
                seen.clear()
                for (it in catalog) seen.add(it.id)
                history.add(first)
                cursor = 0
                status("循环连播 · 从头开始")
                play(first)
                return
            }
            status("正在获取更多视频…")
            pump?.requestMore()
        }
        playNext()
    }

    private fun previous() {
        if (shareMix.isNotEmpty()) {
            val i = shareMix.indexOfFirst { it.id == current?.id }
            if (i > 0) {
                play(shareMix[i - 1])
                status("第 $i 集 · 共 ${shareMix.size} 集")
            } else {
                status("已经是第一集")
            }
            return
        }
        if (cursor <= 0) {
            status("已经是第一个视频")
            return
        }
        cursor -= 1
        play(history[cursor])
    }

    // ------------------------------------------------------------------- input

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 分享接收失败时：OK 重试、返回取消，别让按键落到下面的页面。
        if (event.action == KeyEvent.ACTION_DOWN && shareCardFailed &&
            shareCard?.visibility == View.VISIBLE
        ) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    val retry = shareRetry
                    shareCardFailed = false
                    retry?.invoke()
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    hideShareCard()
                    return true
                }
            }
        }
        // While typing, the EditText owns the keys except BACK.
        if (::resultsOverlay.isInitialized && resultsOverlay.visibility == View.VISIBLE) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_BACK -> {
                        when {
                            historyMode -> {
                                historyMode = false
                                resultsOverlay.visibility = View.GONE
                                setOverlayVisible(true)
                            }
                            authorMode && authorFromPlayer -> {
                                authorFromPlayer = false
                                authorMode = false
                                authorFailed = false
                                authorSeq++
                                authorResults.clear()
                                resultsAdapter.notifyDataSetChanged()
                                hideResults()
                            }
                            authorMode && authorFromWall -> {
                                authorFromWall = false
                                authorMode = false
                                authorFailed = false
                                authorSeq++
                                authorResults.clear()
                                resultsAdapter.notifyDataSetChanged()
                                hideResults()
                            }
                            authorMode -> exitAuthorMode()
                            else -> hideResults()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_MENU,
                    KeyEvent.KEYCODE_SETTINGS,
                    KeyEvent.KEYCODE_INFO -> {
                        // The results / failure screens must still reach the
                        // diagnostics menu (the user cannot otherwise open it).
                        menuOverlay.bringToFront()
                        showMenu()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (chipFocused) {
                            chipFocused = false
                            updateChipLook()
                            resultsList.requestFocus()
                        }
                        if (resultIndex < currentResults().size - 1) {
                            resultIndex += 1
                            moveResultFocus()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (chipFocused) {
                            chipFocused = false
                            updateChipLook()
                            resultsList.requestFocus()
                        }
                        if (resultIndex > 0) {
                            resultIndex -= 1
                            moveResultFocus()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (chipFocused) {
                            chipFocused = false
                            updateChipLook()
                            resultsList.requestFocus()
                            return true
                        }
                        val list = currentResults()
                        val next = resultIndex + gridCols
                        if (next < list.size) {
                            resultIndex = next
                            moveResultFocus()
                            // Reaching the last row warms the next page early.
                            if (authorMode && resultIndex >= list.size - gridCols) {
                                status("正在加载更多作品…")
                                pump?.loadAuthorMore()
                            }
                        } else if (authorMode) {
                            // Bottom of the profile: the web API paginates at
                            // 18-20 works, so ask for the next page.
                            status("正在加载更多作品…")
                            pump?.loadAuthorMore()
                        } else if (!historyMode && searchKeyword.isNotEmpty() &&
                            searchResults.isNotEmpty()
                        ) {
                            status("正在加载更多搜索结果…")
                            pump?.searchMore()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (!authorMode && authorChip.visibility == View.VISIBLE &&
                            resultIndex < gridCols
                        ) {
                            chipFocused = true
                            updateChipLook()
                            authorChip.requestFocus()
                            return true
                        }
                        if (resultIndex - gridCols >= 0) {
                            resultIndex -= gridCols
                            moveResultFocus()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (chipFocused) {
                            openAuthor()
                            return true
                        }
                        if (currentResults().isEmpty()) {
                            // Author page: retry the post request. Search:
                            // douyin refused it, so logging in is the way out.
                            if (authorMode) {
                                // Profile posts are login-gated on the web build;
                                // retrying anonymously can only fail again.
                                if (!hasLoginCookie()) {
                                    openLoginForSearch(retrySearch = false)
                                } else {
                                    resultsEmpty.text = "正在获取 @$authorName 的作品…"
                                    resultsHint.text = "返回键 返回"
                                    requestAuthorPosts()
                                }
                            } else {
                                // Logged in: the slow a_bogus call may still be
                                // in flight, so retry instead of forcing login.
                                // 2483 means the cookie is dead, so there is
                                // nothing to retry with.
                                if (!hasLoginCookie() || searchLoginBroken) openLoginForSearch()
                                else startSearch(searchKeyword)
                            }
                            return true
                        }
                        playResultAt(resultIndex)
                        return true
                    }
                }
            }
            return super.dispatchKeyEvent(event)
        }
        if (::episodeOverlay.isInitialized && episodeOverlay.visibility == View.VISIBLE) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (handleEpisodeKey(event.keyCode)) return true
            }
            return true
        }
        if (::searchOverlay.isInitialized && searchOverlay.visibility == View.VISIBLE) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_BACK -> {
                        hideSearch()
                        return true
                    }
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER,
                    KeyEvent.KEYCODE_DPAD_CENTER -> {
                        // Hardware enter never reaches the EditText on some
                        // IMEs, so submit here as well.
                        submitSearch()
                        return true
                    }
                }
            }
            return super.dispatchKeyEvent(event)
        }
        // 封面墙 OK：按下先挂 350ms 起播；按住出现重复事件就改开作者页。
        // 起播既等松手也等超时，因为部分遥控器根本发不出 ACTION_UP。
        if (!menuVisible && !inPlayer && homeFocus == HOME_GRID && isOkKey(event.keyCode)) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount >= 1 || event.isLongPress) {
                        // 已经起播就不再把人拽进作者页，避免“先播后跳”。
                        if (!okLongPressed && !inPlayer) {
                            okLongPressed = true
                            okArmed = false
                            ui.removeCallbacks(okTapRun)
                            openAuthorAt(homeIndex)
                        }
                    } else {
                        okLongPressed = false
                        okArmed = true
                        ui.removeCallbacks(okTapRun)
                        ui.postDelayed(okTapRun, 350L)
                    }
                    return true
                }
                KeyEvent.ACTION_UP -> {
                    ui.removeCallbacks(okTapRun)
                    // 菜单项/搜索框里按下的 OK 不应该在抬起时把墙上的视频播了。
                    if (okArmed && !okLongPressed) handleHomeKey(KeyEvent.KEYCODE_DPAD_CENTER)
                    okArmed = false
                    okLongPressed = false
                    return true
                }
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (menuVisible) {
                if (handleMenuKey(event.keyCode)) return true
            } else if (inPlayer) {
                // Long press OK opens the author page of the current video.
                if (event.repeatCount >= 1 && !trayVisible &&
                    (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                        event.keyCode == KeyEvent.KEYCODE_ENTER ||
                        event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
                ) {
                    openAuthorOfCurrent()
                    return true
                }
                if (trayVisible) {
                    if (handleTrayKey(event.keyCode)) return true
                }
                if (handlePlayerKey(event.keyCode)) {
                    // Any remote key wakes the immersive chrome for a few seconds.
                    if (!trayVisible) showOverlayTemporarily()
                    return true
                }
            } else if (handleHomeKey(event.keyCode)) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** Browse layer keys: arrows walk the wall, ↑ on the first row reaches the tabs. */
    private fun isOkKey(code: Int): Boolean =
        code == KeyEvent.KEYCODE_DPAD_CENTER ||
            code == KeyEvent.KEYCODE_ENTER ||
            code == KeyEvent.KEYCODE_NUMPAD_ENTER

    private fun handleHomeKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_BACK -> {
            // 焦点在封面墙深处时，一次返回键先回到顶部 tab 条，再按一次才退出。
            if (homeFocus != HOME_TAB) {
                homeFocus = HOME_TAB
                tabFocusIndex = currentTab
                updateTabHighlight()
                updateMineHighlight()
                refreshHome()
            } else {
                finish()
            }
            true
        }
        KeyEvent.KEYCODE_MENU,
        KeyEvent.KEYCODE_SETTINGS,
        KeyEvent.KEYCODE_INFO -> {
            showMenu()
            true
        }
        KeyEvent.KEYCODE_0 -> {
            diagText.visibility =
                if (diagText.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            true
        }
        KeyEvent.KEYCODE_DPAD_UP -> {
            when {
                homeFocus == HOME_TAB -> {
                    // Vertical rail: move the highlight up, debounce the load.
                    focusTab((tabFocusIndex - 1).coerceAtLeast(0))
                }
                homeFocus == HOME_MINE -> {
                    homeFocus = HOME_TAB
                    tabFocusIndex = currentTab
                    updateTabHighlight()
                    updateMineHighlight()
                    refreshHome()
                }
                homeIndex - gridCols >= 0 -> {
                    homeIndex -= gridCols
                    refreshHome()
                }
                currentTab == MINE_TAB -> {
                    homeFocus = HOME_MINE
                    updateMineHighlight()
                    refreshHome()
                }
                else -> {
                    homeFocus = HOME_TAB
                    tabFocusIndex = currentTab
                    updateTabHighlight()
                    refreshHome()
                }
            }
            true
        }
        KeyEvent.KEYCODE_DPAD_DOWN -> {
            when {
                homeFocus == HOME_TAB -> {
                    // 竖向导航栏：↓ 在栏内下移（末尾是 搜索/设置），不是进入卡片墙。
                    focusTab((tabFocusIndex + 1).coerceAtMost(tabs.size + 1))
                }
                homeFocus == HOME_MINE -> {
                    homeFocus = HOME_GRID
                    updateMineHighlight()
                    refreshHome()
                }
                homeIndex + gridCols <= catalog.size - 1 -> {
                    homeIndex += gridCols
                    refreshHome()
                }
                else -> {
                    // Bottom row: pull the next page for the paginated sources.
                    if (currentTab == MINE_TAB) {
                        status("正在加载更多…")
                        pump?.loadMineMore(MINE_SECTIONS.getOrElse(mineSection) { "作品" })
                    } else if (tabs.getOrNull(currentTab)?.label == "关注") {
                        pump?.requestMore()
                    }
                }
            }
            true
        }
        KeyEvent.KEYCODE_DPAD_LEFT -> {
            when {
                homeFocus == HOME_TAB -> {
                    // Leftmost column of the UI: nothing further left.
                }
                homeFocus == HOME_MINE -> {
                    if (mineSection > 0) switchMineSection(mineSection - 1)
                }
                homeIndex % gridCols > 0 -> {
                    homeIndex -= 1
                    refreshHome()
                }
                else -> {
                    // First column: ← returns to the navigation rail.
                    homeFocus = HOME_TAB
                    tabFocusIndex = currentTab
                    updateTabHighlight()
                    refreshHome()
                }
            }
            true
        }
        KeyEvent.KEYCODE_DPAD_RIGHT -> {
            when {
                homeFocus == HOME_TAB -> {
                    // → hands the D-pad to the wall.
                    pendingTabSwitch?.let { ui.removeCallbacks(it) }
                    pendingTabSwitch = null
                    if (tabFocusIndex < tabs.size && tabFocusIndex != currentTab) {
                        selectTab(tabFocusIndex, autoSwitch = true)
                    }
                    homeFocus = HOME_GRID
                    updateTabHighlight()
                    refreshHome()
                }
                homeFocus == HOME_MINE -> {
                    if (mineSection < MINE_SECTIONS.size - 1) switchMineSection(mineSection + 1)
                }
                homeIndex % gridCols < gridCols - 1 && homeIndex + 1 < catalog.size -> {
                    homeIndex += 1
                    refreshHome()
                }
            }
            true
        }
        KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER -> {
            if (homeFocus == HOME_MINE) {
                switchMineSection(mineSection)
            } else if (homeFocus == HOME_TAB) {
                pendingTabSwitch?.let { ui.removeCallbacks(it) }
                pendingTabSwitch = null
                when {
                    tabFocusIndex == tabs.size -> {
                        // 搜索 slot
                        homeFocus = HOME_GRID
                        refreshHome()
                        showSearchDialog()
                    }
                    tabFocusIndex > tabs.size -> {
                        // 设置 slot
                        homeFocus = HOME_GRID
                        refreshHome()
                        showMenu()
                    }
                    else -> {
                        selectTab(tabFocusIndex)
                        // 我的 starts on its own sub-tab strip; selectTab already
                        // picked the right focus, so do not force the wall here.
                        if (currentTab != MINE_TAB) {
                            homeFocus = HOME_GRID
                            refreshHome()
                        }
                    }
                }
            } else if (tabs[currentTab].needsLogin && !hasLoginCookie()) {
                // OK on a login-only wall means "log me in".
                loginLauncher.launch(Intent(this, LoginActivity::class.java))
            } else if (catalog.isEmpty()) {
                status("正在加载视频，请稍候…")
            } else {
                openPlayer(homeIndex)
            }
            true
        }
        KeyEvent.KEYCODE_SEARCH -> {
            homeFocus = HOME_GRID
            refreshHome()
            showSearchDialog()
            true
        }
        KeyEvent.KEYCODE_CHANNEL_UP -> {
            selectTab(currentTab + 1)
            true
        }
        KeyEvent.KEYCODE_CHANNEL_DOWN -> {
            selectTab(currentTab - 1)
            true
        }
        else -> false
    }

    private fun handlePlayerKey(keyCode: Int): Boolean {
        // 传统模式：OK 直接暂停/播放，↑/↓ 呼出底部工具栏。
        if (playMode == MODE_TRAY) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    togglePlay()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    showTray()
                    return true
                }
            }
        }
        return when (keyCode) {
        KeyEvent.KEYCODE_BACK -> {
            if (fromResults) {
                fromResults = false
                inPlayer = false
                player?.pause()
                infoPanel.visibility = View.GONE
                hintText.visibility = View.GONE
                statusText.visibility = View.GONE
                showResults(keepFocus = true)
            } else {
                // 沉浸播放：退出需要连按两次返回键，防止误触直接跳出。
                val now = System.currentTimeMillis()
                if (now - backPressedAt < 2_000L) {
                    backPressedAt = 0L
                    backToHome()
                } else {
                    backPressedAt = now
                    showOverlayTemporarily()
                    status("再按一次返回键退出播放")
                }
            }
            true
        }
        KeyEvent.KEYCODE_DPAD_UP -> { previous(); true }
        KeyEvent.KEYCODE_DPAD_DOWN -> { next(); true }
        // ←→ seek inside the video; channel keys still hop between tabs.
        KeyEvent.KEYCODE_DPAD_LEFT -> { seekStep(-1); true }
        KeyEvent.KEYCODE_DPAD_RIGHT -> { seekStep(1); true }
        KeyEvent.KEYCODE_CHANNEL_UP -> { backToHome(); selectTab(currentTab + 1); true }
        KeyEvent.KEYCODE_CHANNEL_DOWN -> { backToHome(); selectTab(currentTab - 1); true }
        KeyEvent.KEYCODE_MEDIA_REWIND -> { seekBy(-SEEK_STEP_MS); true }
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekBy(SEEK_STEP_MS); true }
        KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePlay(); true }
        KeyEvent.KEYCODE_MEDIA_NEXT -> { next(); true }
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { previous(); true }
        KeyEvent.KEYCODE_MENU,
        KeyEvent.KEYCODE_SETTINGS,
        KeyEvent.KEYCODE_INFO -> { showMenu(); true }
        KeyEvent.KEYCODE_SEARCH -> { showSearchDialog(); true }
        // Debug only: show/hide the diagnostics block (0 key on a remote).
        KeyEvent.KEYCODE_0 -> {
            diagText.visibility =
                if (diagText.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            true
        }
        else -> false
        }
    }

    private fun handleMenuKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> {
            if (menuRows.isNotEmpty()) {
                menuIndex = (menuIndex - 1 + menuRows.size) % menuRows.size
                updateMenuSelection()
            }
            true
        }
        KeyEvent.KEYCODE_DPAD_DOWN -> {
            if (menuRows.isNotEmpty()) {
                menuIndex = (menuIndex + 1) % menuRows.size
                updateMenuSelection()
            }
            true
        }
        KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER -> {
            menuRows.getOrNull(menuIndex)?.action?.invoke(); true
        }
        KeyEvent.KEYCODE_MENU,
        KeyEvent.KEYCODE_SETTINGS,
        KeyEvent.KEYCODE_INFO,
        KeyEvent.KEYCODE_BACK -> {
            // 子页返回上一级，主菜单才关闭。
            if (keyCode == KeyEvent.KEYCODE_BACK && menuMode != 0) {
                menuMode = 0
                renderMenu()
            } else {
                hideMenu()
            }
            true
        }
        else -> true
    }

    private fun togglePlay() {
        val exo = player ?: return
        if (exo.isPlaying) exo.pause() else exo.play()
        status(if (exo.isPlaying) "播放" else "暂停")
        if (trayVisible) {
            refreshTrayLabels()
            bumpTrayTimer()
        } else {
            showOverlayTemporarily()
        }
    }

    /** Held keys repeat every ~50 ms; gate them so seeking stays controllable. */
    private fun seekStep(dir: Int) {
        val now = System.currentTimeMillis()
        if (now - lastSeekAt < 260) return
        lastSeekAt = now
        seekBy(dir * SEEK_STEP_MS)
    }

    private fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        val target = (exo.currentPosition + deltaMs).coerceAtLeast(0L)
        exo.seekTo(target)
        showOverlayTemporarily()
        status(if (deltaMs > 0) "快进 10 秒" else "快退 10 秒")
    }

    // ----------------------------------------------------------------- overlay

    private fun showMenu() {
        // 菜单里的 OK 不能落到墙面上的起播逻辑里。
        okArmed = false
        okLongPressed = false
        ui.removeCallbacks(okTapRun)
        menuMode = 0
        menuIndex = 0
        renderMenu()
        menuVisible = true
        menuOverlay.visibility = View.VISIBLE
        hintText.visibility = View.GONE
        tabBar.visibility = View.GONE
    }

    private fun hideMenu() {
        menuVisible = false
        menuOverlay.visibility = View.GONE
        if (inPlayer) {
            hintText.visibility = View.VISIBLE
            showOverlayTemporarily()
        } else {
            setOverlayVisible(true)
        }
    }

    private fun setOverlayVisible(visible: Boolean) {
        val dialogOpen = menuVisible ||
            (::searchOverlay.isInitialized && searchOverlay.visibility == View.VISIBLE) ||
            (::resultsOverlay.isInitialized && resultsOverlay.visibility == View.VISIBLE)
        // Browsing layer: wall chrome instead of player chrome.
        if (!inPlayer) {
            infoPanel.visibility = View.GONE
            hintText.visibility = View.GONE
            homeView.visibility = View.VISIBLE
            tabBar.visibility = if (dialogOpen) View.GONE else View.VISIBLE
            if (::mineBar.isInitialized) {
                mineBar.visibility =
                    if (!dialogOpen && currentTab == MINE_TAB) View.VISIBLE else View.GONE
            }
            return
        }
        infoPanel.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        hintText.visibility = if (visible) View.VISIBLE else View.GONE
        // Immersive: the left rail is browsing chrome and never enters playback.
        tabBar.visibility = View.GONE
    }

    private fun showOverlayTemporarily() {
        setOverlayVisible(true)
        ui.removeCallbacks(hideOverlayTask)
        if (autoHideOverlay) ui.postDelayed(hideOverlayTask, OVERLAY_HIDE_MS)
    }

    private fun status(text: String) {
        statusText.text = text
        statusText.visibility = View.VISIBLE
        ui.removeCallbacks(hideStatusTask)
        ui.postDelayed(hideStatusTask, 2_800)
    }

    // ---------------------------------------------------------- 分享接收卡片

    /**
     * 手机投递的等待卡片。
     *
     * 以前只在中间闪一行小字、2.8 秒自动消失，等待 5~8 秒时大部分时间是空屏，
     * 看起来像没收到。这里做成常驻卡片：转圈 + 标题 + 阶段文案 + 已等待秒数，
     * 成功/失败才收尾。
     */
    private fun ensureShareCard(): FrameLayout {
        shareCard?.let { return it }
        if (shareScrim == null) {
            val scrim = View(this).apply {
                setBackgroundColor(Color.parseColor("#66000000"))
                visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            root.addView(scrim)
            shareScrim = scrim
        }
        val card = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F214141A"))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.parseColor("#2EFFFFFF"))
            }
            elevation = dp(18).toFloat()
            visibility = View.GONE
            setPadding(dp(26), dp(22), dp(26), dp(22))
            layoutParams = FrameLayout.LayoutParams(
                dp(470),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val spinner = SpinnerArcView(this, ACCENT).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                rightMargin = dp(18)
            }
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val title = TextView(this).apply {
            text = "正在接收手机投递的视频"
            setTextColor(C_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        val elapsed = TextView(this).apply {
            setTextColor(C_TEXT_3)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        titleRow.addView(title)
        // 秒数靠右：中间用权重撑开，标题再长也不会把秒数挤到文字后面。
        titleRow.addView(View(this), LinearLayout.LayoutParams(0, dp(1), 1f))
        titleRow.addView(elapsed, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = dp(18) })
        val sub = TextView(this).apply {
            text = "来自手机 · 局域网投递"
            setTextColor(C_TEXT_3)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, 0)
        }
        val phase = TextView(this).apply {
            text = "正在解析分享链接…"
            setTextColor(C_TEXT_2)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(10), 0, 0)
        }
        col.addView(titleRow)
        col.addView(sub)
        col.addView(phase)
        row.addView(spinner)
        row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(row)
        root.addView(card)
        shareCard = card
        shareSpinner = spinner
        shareTitle = title
        shareElapsed = elapsed
        sharePhase = phase
        return card
    }

    private fun showShareCard(phase: String) {
        val card = ensureShareCard()
        shareCardFailed = false
        shareRetry = null
        shareCardStartAt = System.currentTimeMillis()
        shareTitle?.text = "正在接收手机投递的视频"
        shareTitle?.setTextColor(C_TEXT)
        sharePhase?.setTextColor(C_TEXT_2)
        sharePhase?.text = phase
        shareElapsed?.text = "0s"
        shareSpinner?.visibility = View.VISIBLE
        shareSpinner?.start()
        val scrim = shareScrim
        if (scrim != null && scrim.visibility != View.VISIBLE) {
            scrim.visibility = View.VISIBLE
            scrim.alpha = 0f
            scrim.animate().alpha(1f).setDuration(160).start()
        }
        if (card.visibility != View.VISIBLE) {
            card.visibility = View.VISIBLE
            card.alpha = 0f
            card.scaleX = 0.96f
            card.scaleY = 0.96f
            card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160).start()
        } else {
            card.alpha = 1f
        }
        ui.removeCallbacks(shareTick)
        ui.postDelayed(shareTick, 500)
    }

    /** 只在等待中更新阶段文案；失败/成功后不再被时间轴覆盖。 */
    private fun shareCardPhase(text: String) {
        if (shareCard?.visibility != View.VISIBLE || shareCardFailed) return
        sharePhase?.text = text
    }

    private fun shareCardSuccess(author: String) {
        ui.removeCallbacks(shareTick)
        shareSpinner?.stop()
        shareSpinner?.visibility = View.INVISIBLE
        shareTitle?.text = "已接收 · $author"
        shareTitle?.setTextColor(ACCENT)
        sharePhase?.setTextColor(C_TEXT_2)
        sharePhase?.text = "正在打开播放器…"
        shareElapsed?.text = ""
    }

    private fun shareCardFail(reason: String, retry: (() -> Unit)?) {
        ui.removeCallbacks(shareTick)
        shareCardFailed = true
        shareRetry = retry
        shareSpinner?.stop()
        shareSpinner?.visibility = View.INVISIBLE
        shareTitle?.text = "接收失败"
        shareTitle?.setTextColor(Color.parseColor("#FF6B81"))
        sharePhase?.setTextColor(Color.parseColor("#FF9AA8"))
        sharePhase?.text = "$reason\nOK 重试 · 返回取消"
        shareElapsed?.text = ""
    }

    private fun hideShareCard() {
        val card = shareCard ?: return
        shareCardFailed = false
        shareRetry = null
        ui.removeCallbacks(shareTick)
        card.animate().alpha(0f).setDuration(140).withEndAction {
            card.visibility = View.GONE
            card.alpha = 1f
            shareSpinner?.stop()
        }.start()
        shareScrim?.let { scrim ->
            scrim.animate().alpha(0f).setDuration(140).withEndAction {
                scrim.visibility = View.GONE
                scrim.alpha = 1f
            }.start()
        }
    }
}
