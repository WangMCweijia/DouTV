package com.douyin.tv.pump

import org.json.JSONArray
import org.json.JSONObject

/**
 * One playable video taken from the douyin web feed JSON.
 * Only fields needed by the native player are kept, so the object stays small
 * in memory on 1GB TV boxes.
 */
data class FeedItem(
    val id: String,
    val desc: String,
    val author: String,
    val url: String,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    /** `video_id` as used by /aweme/v1/play/ - may be empty. */
    val uri: String = "",
    /** Poster image used by search results. */
    val cover: String = "",
    /** Author id used to open the author's profile page. */
    val secUid: String = "",
    /**
     * The `play_addr` uri the API serves by default. Kept as a retry option for
     * the rare box whose H.264 rendition is broken but whose default one works.
     */
    val altUri: String = "",
    /**
     * `video_id` of the largest rendition in the payload (normally 1080P).
     *
     * `/aweme/v1/play/` resolves exactly the rendition a video_id points at, so
     * asking with [uri] can only ever return the small TV-safe stream. This id
     * is what actually makes the 1080P rendition reachable.
     */
    val hiUri: String = "",
    /** Publish time (epoch seconds) shown in the detail panel. */
    val createTime: Long = 0L,
    /** Author avatar URL, shown next to the nickname. */
    val avatar: String = "",
    /** Author follower count, when the payload carries it. */
    val followerCount: Int = 0
)

/** Audio-only address: music posts and image posts carry their BGM here. */
private val AUDIO_URL = Regex("\\.(mp3|m4a|aac|wav|flac|ogg)(\\?|$)", RegexOption.IGNORE_CASE)

private fun isAudioAddress(url: String): Boolean =
    url.contains("ies-music") || AUDIO_URL.containsMatchIn(url)

/** JSON snapshot of a video list, used to make tabs open instantly. */
object FeedCache {

    fun toJson(items: List<FeedItem>): String {
        val arr = JSONArray()
        for (it in items) {
            arr.put(
                JSONObject().apply {
                    put("id", it.id)
                    put("desc", it.desc)
                    put("author", it.author)
                    put("url", it.url)
                    put("w", it.width)
                    put("h", it.height)
                    put("dur", it.durationMs)
                    put("uri", it.uri)
                    put("cover", it.cover)
                    put("sec", it.secUid)
                    put("alt", it.altUri)
                    put("hi", it.hiUri)
                    put("ct", it.createTime)
                    put("av", it.avatar)
                    put("fc", it.followerCount)
                }
            )
        }
        return arr.toString()
    }

    fun fromJson(json: String): List<FeedItem> {
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = ArrayList<FeedItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isEmpty()) continue
            // Drop music/image leftovers stored by older builds: they carry an
            // audio file in place of a video id and can only produce errors.
            if (isAudioAddress(o.optString("url")) || isAudioAddress(o.optString("uri"))) continue
            out.add(
                FeedItem(
                    id = id,
                    desc = o.optString("desc"),
                    author = o.optString("author"),
                    url = o.optString("url"),
                    width = o.optInt("w"),
                    height = o.optInt("h"),
                    durationMs = o.optLong("dur"),
                    uri = o.optString("uri"),
                    cover = o.optString("cover"),
                    secUid = o.optString("sec"),
                    altUri = o.optString("alt"),
                    hiUri = o.optString("hi"),
                    createTime = o.optLong("ct"),
                    avatar = o.optString("av"),
                    followerCount = o.optInt("fc")
                )
            )
        }
        return out
    }
}

/** Parse outcome plus just enough structure info to debug odd responses. */
data class ParseResult(
    val items: List<FeedItem>,
    val statusCode: Int,
    val listSize: Int,
    val badCount: Int,
    val firstInfo: String
)

object FeedParser {

    /** Video address fields, in order of preference. */
    private val PLAY_FIELDS = arrayOf(
        "play_addr_h264",
        "play_addr",
        "play_addr_265",
        "play_addr_lowbr",
        "download_addr"
    )

    fun parse(json: String): List<FeedItem> = parseDetailed(json).items

    fun parseDetailed(json: String): ParseResult {
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: return ParseResult(emptyList(), -1, 0, 0, "not-json")

        val sc = root.optInt("status_code", 0)
        val arr = root.optJSONArray("aweme_list")
            ?: root.optJSONObject("data")?.optJSONArray("aweme_list")
            ?: return ParseResult(emptyList(), sc, 0, 0, "no-list")

        val out = ArrayList<FeedItem>()
        var bad = 0
        for (i in 0 until arr.length()) {
            val aweme = arr.optJSONObject(i) ?: continue
            val item = runCatching { toItem(aweme) }.getOrNull()
            if (item != null) out.add(item) else bad++
        }
        return ParseResult(out, sc, arr.length(), bad, describe(arr.optJSONObject(0)))
    }

    /**
     * Search answers look like `{data:[{aweme_info:{...}}, ...]}` while some
     * endpoints still wrap results in `aweme_list`. Accept every shape.
     */
    fun parseSearch(json: String): ParseResult {
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: return ParseResult(emptyList(), -1, 0, 0, "not-json")

        val sc = root.optInt("status_code", 0)
        val data = root.optJSONArray("data")
        val list = ArrayList<JSONObject>()
        if (data != null) {
            for (i in 0 until data.length()) {
                val entry = data.optJSONObject(i) ?: continue
                val aweme = entry.optJSONObject("aweme_info") ?: entry
                if (aweme.optString("aweme_id").isNotEmpty()) list.add(aweme)
            }
        } else {
            val arr = root.optJSONArray("aweme_list")
                ?: root.optJSONObject("data")?.optJSONArray("aweme_list")
                ?: return ParseResult(emptyList(), sc, 0, 0, "no-list")
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { list.add(it) }
        }

        val out = ArrayList<FeedItem>()
        var bad = 0
        for (aweme in list) {
            val item = runCatching { toItem(aweme) }.getOrNull()
            if (item != null) out.add(item) else bad++
        }
        return ParseResult(out, sc, list.size, bad, describe(list.firstOrNull()))
    }

    /**
     * Login feeds (关注/朋友) wrap their items differently per endpoint and
     * experiment, so fall back to locating every aweme object in the payload.
     */
    fun parseLoose(json: String): ParseResult {
        val detailed = parseDetailed(json)
        if (detailed.items.isNotEmpty()) return detailed
        val search = parseSearch(json)
        if (search.items.isNotEmpty()) return search
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: return ParseResult(emptyList(), -1, 0, 0, "not-json")
        val out = ArrayList<FeedItem>()
        val ids = HashSet<String>()
        collectAwemes(root, out, ids)
        return ParseResult(
            out, root.optInt("status_code", -1), out.size, 0,
            if (out.isEmpty()) "loose-none" else "loose"
        )
    }

    private fun collectAwemes(node: Any?, out: MutableList<FeedItem>, ids: MutableSet<String>) {
        when (node) {
            is JSONObject -> {
                if (node.optString("aweme_id").isNotEmpty() &&
                    node.optJSONObject("video") != null
                ) {
                    val item = runCatching { toItem(node) }.getOrNull()
                    if (item != null && ids.add(item.id)) {
                        out.add(item)
                        return
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    collectAwemes(node.opt(keys.next()), out, ids)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) collectAwemes(node.opt(i), out, ids)
            }
        }
    }

    private fun toItem(aweme: JSONObject): FeedItem? {
        val id = aweme.optString("aweme_id")
        if (id.isEmpty()) return null

        val video = aweme.optJSONObject("video")
        val pick = pickStream(video) ?: return null

        val authorObj = aweme.optJSONObject("author")
        val author = authorObj?.optString("nickname").orEmpty()
        val secUid = authorObj?.optString("sec_uid").orEmpty()
        val desc = aweme.optString("desc").orEmpty()
        val duration = video?.optLong("duration", 0L) ?: 0L
        val defaultVid = video?.optJSONObject("play_addr")?.optString("uri").orEmpty()
            .ifEmpty { video?.optString("uri").orEmpty() }
        // The play endpoint resolves whichever rendition the id points at, so
        // use the id of the stream we picked (usually H.264), not the default.
        val vid = pick.uri.ifEmpty { defaultVid }
        // Playback always goes through /aweme/v1/play/?video_id=; without an
        // id the direct CDN link answers 403, so such entries are unplayable.
        if (vid.isEmpty() || isAudioAddress(vid) || vid.contains("://")) return null

        val cover = firstUrl(video?.optJSONObject("cover"))
            ?: firstUrl(video?.optJSONObject("origin_cover"))
            ?: firstUrl(video?.optJSONObject("dynamic_cover"))
            ?: ""

        val altVid = defaultVid
        // The largest rendition carries its own video_id; that id is what makes
        // /aweme/v1/play/ answer 1080P instead of the small default stream.
        val hiVid = pickHighStream(video)?.uri.orEmpty()
            .takeIf { it.isNotEmpty() && it != vid }
            ?: ""

        return FeedItem(
            id = id,
            desc = desc,
            author = author,
            url = pick.url,
            width = pick.width,
            height = pick.height,
            durationMs = duration,
            uri = vid,
            cover = cover,
            secUid = secUid,
            altUri = if (altVid != vid) altVid else "",
            hiUri = hiVid,
            createTime = aweme.optLong("create_time", 0L),
            avatar = firstUrl(authorObj?.optJSONObject("avatar_thumb"))
                ?: firstUrl(authorObj?.optJSONObject("avatar_medium")) ?: "",
            followerCount = authorObj?.optInt("follower_count", 0) ?: 0
        )
    }

    /**
     * Largest usable rendition in the payload, independent of codec. Only its
     * `video_id` is used - the CDN link itself answers 403 on TV.
     */
    private fun pickHighStream(video: JSONObject?): Stream? {
        val pool = ArrayList<Stream>()

        fun add(addr: JSONObject?, w: Int, h: Int) {
            if (addr == null) return
            val uri = addr.optString("uri").orEmpty()
            val url = firstUrl(addr).orEmpty()
            if (uri.isEmpty() && url.isEmpty()) return
            if (isAudioAddress(uri) || isAudioAddress(url)) return
            pool.add(
                Stream(
                    url = url,
                    uri = uri,
                    width = if (w > 0) w else addr.optInt("width", 0),
                    height = if (h > 0) h else addr.optInt("height", 0),
                    h264 = addr.optInt("is_h264", 1) == 1
                )
            )
        }

        // bit_rate is where douyin lists the real 1080P/720P gears.
        video?.optJSONArray("bit_rate")?.let { arr ->
            for (i in 0 until arr.length()) {
                val entry = arr.optJSONObject(i) ?: continue
                add(
                    entry.optJSONObject("play_addr"),
                    entry.optInt("width", 0),
                    entry.optInt("height", 0)
                )
            }
        }
        for (field in arrayOf("play_addr_h264", "play_addr", "play_addr_265")) {
            add(video?.optJSONObject(field), 0, 0)
        }
        if (pool.isEmpty()) return null
        // Largest short side wins (1080 > 720 > 540); width breaks ties.
        return pool.maxWithOrNull(
            compareBy<Stream> { minOf(it.width, it.height) }.thenBy { it.width }
        )
    }

    /** One rendition of the video: direct CDN link, its own video_id, codec. */
    private class Stream(
        val url: String,
        val uri: String,
        val width: Int,
        val height: Int,
        val h264: Boolean
    )

    /**
     * Choose a rendition a cheap TV box can actually decode.
     *
     * Two things matter more than resolution here:
     *  - codec: many entry-level SoCs have no working HEVC decoder, and
     *    `/aweme/v1/play/?video_id=` resolves to whichever rendition the id
     *    points at, so the id has to be taken from the *chosen* stream. Feeding
     *    it the default `play_addr` id silently played H.265 and died on TV.
     *  - size: 1080p60 drops frames, so keep width <= 1280.
     */
    private fun pickStream(video: JSONObject?): Stream? {
        val candidates = ArrayList<Stream>()

        fun add(addr: JSONObject?, h264: Boolean) {
            val url = firstUrl(addr) ?: return
            // Search results mix in music / image posts whose `play_addr`
            // actually holds an audio file. Passing that to the player yields
            // ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED and a black screen.
            if (isAudioAddress(url) || isAudioAddress(addr?.optString("uri").orEmpty())) return
            candidates.add(
                Stream(
                    url = url,
                    uri = addr?.optString("uri").orEmpty(),
                    width = addr?.optInt("width", 0) ?: 0,
                    height = addr?.optInt("height", 0) ?: 0,
                    h264 = h264
                )
            )
        }

        for (field in PLAY_FIELDS) {
            val addr = video?.optJSONObject(field) ?: continue
            when (field) {
                "play_addr_h264" -> add(addr, true)
                "play_addr_265" -> add(addr, false)
                else -> {
                    // Generic addresses are usually H.264, but honour an
                    // explicit codec flag when the payload carries one.
                    val hevc = addr.optInt("is_bytevc1", 0) == 1 &&
                        addr.optInt("is_h264", 1) == 0
                    add(addr, !hevc)
                }
            }
        }

        video?.optJSONArray("bit_rate")?.let { arr: JSONArray ->
            for (i in 0 until arr.length()) {
                val entry = arr.optJSONObject(i) ?: continue
                val addr = entry.optJSONObject("play_addr") ?: continue
                add(addr, entry.optInt("is_h264", 0) == 1)
            }
        }

        if (candidates.isEmpty()) return null

        val h264 = candidates.filter { it.h264 }
        val pool = h264.ifEmpty { candidates }
        val small = pool.filter { it.width in 1..1280 }
        return small.minByOrNull { it.width }
            ?: pool.minByOrNull { it.width }
            ?: pool.first()
    }

    private fun firstUrl(addr: JSONObject?): String? {
        val urls = addr?.optJSONArray("url_list") ?: return null
        for (i in 0 until urls.length()) {
            var u = urls.optString(i)
            if (u.isEmpty()) continue
            // Protocol-relative CDN entries show up in some responses
            if (u.startsWith("//")) u = "https:$u"
            if (u.startsWith("http")) return u
        }
        return null
    }

    /** Compact description of the first raw item - only used for diagnostics. */
    private fun describe(aweme: JSONObject?): String {
        if (aweme == null) return "-"
        val v = aweme.optJSONObject("video")
        val pa = v?.optJSONObject("play_addr")
        val urls = pa?.optJSONArray("url_list")?.length() ?: 0
        val br = v?.optJSONArray("bit_rate")?.length() ?: 0
        val img = if (aweme.optJSONObject("images") != null) 1 else 0
        return "vid=${if (v != null) 1 else 0} pa=${if (pa != null) 1 else 0} urls=$urls br=$br img=$img"
    }
}
