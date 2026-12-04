package com.douyin.tv.pump

import android.content.Context
import android.net.Uri
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import org.json.JSONTokener
import java.net.HttpURLConnection
import java.net.URL

/**
 * Pure request signing.
 *
 * douyin's web endpoints require `a_bogus` plus, for profile pages, a secsdk
 * signature. The official implementation lives inside the page SDK and has to
 * collect a browser fingerprint, which costs tens of seconds on TV hardware.
 *
 * The bundled [abogus.bundle.js] is the same algorithm without the fingerprint
 * collection: it runs the plain math (RC4 + s1 base64 over a 98 byte payload)
 * in the hidden page, which takes milliseconds anywhere. No network, no page
 * state, no dependence on douyin's own scripts.
 */
object Bogus {

    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val TAG = "Bogus"
    private const val ORIGIN = "https://www.douyin.com"

    @Volatile
    private var bundle: String? = null

    fun load(context: Context) {
        if (bundle != null) return
        bundle = runCatching {
            context.assets.open("abogus.bundle.js").bufferedReader().use { it.readText() }
        }.getOrElse {
            Log.w(TAG, "asset missing: ${it.message}")
            null
        }
    }

    /** Mint a real msToken from mssdk (a random look-alike makes search empty). */
    fun mintMsToken(wv: WebView) {
        val js = bundle ?: return
        val code = "(function(){try{" +
            "if(!window.__dyMsToken){\n$js\n}\n" +
            "__dyMsToken(${quote(UA)})" +
            ".then(function(t){dyBridge.postMsToken(t||'');})" +
            ".catch(function(e){dyBridge.postMsToken('');});" +
            "return 'go';}catch(e){return 'err';}})()"
        wv.post { runCatching { wv.evaluateJavascript(code, null) } }
    }

    /** `a_bogus` for one query string (GET: body is empty). */
    fun sign(wv: WebView, query: String, body: String = "", cb: (String?) -> Unit) {
        eval(wv, "return __dyAbogus(${quote(query)}, ${quote(body)}, ${quote(UA)});", cb)
    }

    /** Adds `uifid`, `timestamp` and `x-secsdk-web-signature` to a URL. */
    fun signUrl(wv: WebView, url: String, uifid: String, cb: (String?) -> Unit) {
        eval(wv, "return __dySignUrl(${quote(url)}, ${quote(uifid)});", cb)
    }

    fun cookieHeader(): String =
        CookieManager.getInstance().getCookie(ORIGIN).orEmpty()

    @Volatile
    private var webId = ""

    /**
     * Search answers are empty unless the request carries the device `webid`
     * that douyin's web SDK registers once per client. It is a plain POST, so
     * it is fetched natively and cached for the session.
     */
    fun cachedWebId(): String = webId

    fun ensureWebId(cb: (String) -> Unit) {
        if (webId.isNotEmpty()) {
            cb(webId)
            return
        }
        val body = "{\"app_id\":6383,\"url\":\"https://www.douyin.com/\"," +
            "\"user_agent\":${quote(UA)}}"
        NativeApi.postJsonIsolated(
            "https://mcs.zijieapi.com/webid?aid=6383&sdk_version=5.1.18_zip&device_platform=web",
            body
        ) { text ->
            val id = runCatching {
                JSONTokener(text.orEmpty()).nextValue() as? org.json.JSONObject
            }.getOrNull()?.optString("web_id").orEmpty()
            if (id.isNotEmpty()) webId = id
            cb(id)
        }
    }

    fun cookie(name: String): String {
        for (part in cookieHeader().split(';')) {
            val kv = part.trim()
            val i = kv.indexOf('=')
            if (i > 0 && kv.substring(0, i) == name) return kv.substring(i + 1)
        }
        return ""
    }

    private fun eval(wv: WebView, expr: String, cb: (String?) -> Unit) {
        val js = bundle
        if (js == null) {
            cb(null)
            return
        }
        val code = "(function(){try{" +
            "if(!window.__dyAbogus){\n$js\n}\n$expr" +
            "}catch(e){return '';}})()"
        wv.post {
            runCatching {
                wv.evaluateJavascript(code) { raw ->
                    cb(runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull())
                }
            }.onFailure { cb(null) }
        }
    }

    private fun quote(s: String): String {
        val b = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '\\' -> b.append("\\\\")
                '"' -> b.append("\\\"")
                '\n' -> b.append("\\n")
                '\r' -> b.append("\\r")
                '\t' -> b.append("\\t")
                else ->
                    if (c.code < 0x20) b.append("\\u%04x".format(c.code))
                    else b.append(c)
            }
        }
        b.append('"')
        return b.toString()
    }

    fun encode(value: String): String = Uri.encode(value)
}

/** Minimal HTTP for the signed JSON endpoints (no WebView involved). */
object NativeApi {

    private const val TAG = "NativeApi"
    private const val ORIGIN = "https://www.douyin.com"

    fun get(url: String, cb: (String?) -> Unit) = request(url, null, null, true, null, cb)

    fun postJson(url: String, body: String, cb: (String?) -> Unit) =
        request(url, body, "application/json", false, null, cb)

    /**
     * 第三方域（mcs.zijieapi.com）的 POST。它下发的 Cookie 属于别的域名，绝
     * 不能折进 douyin.com 的 Cookie 罐，否则会覆盖 s_v_web_id/ttwid 指纹，
     * 让已经登录的会话突然被判成未登录。
     */
    fun postJsonIsolated(url: String, body: String, cb: (String?) -> Unit) =
        request(url, body, "application/json", false, null, cb, absorb = false)

    /** Blocking GET, used by the sequential signing -> fetch flows. */
    fun getSync(url: String, referer: String? = null): String? =
        getBytesSync(url, referer)?.toString(Charsets.UTF_8)

    /**
     * Same GET but hands back the raw bytes. The search stream frames its
     * chunks with byte lengths, so decoding it from a String would slice at
     * the wrong offsets for any non-ASCII payload.
     */
    fun getBytesSync(url: String, referer: String? = null): ByteArray? =
        requestBytesSync(url, null, null, true, referer, emptyMap())

    /**
     * Blocking form POST (收藏 is POST-only). The gateway also wants the
     * csrf downgrade marker and the profile referer, otherwise it answers
     * 404 Unsupported path(Janus).
     */
    fun postFormSync(url: String, body: String, referer: String): String? =
        requestBytesSync(
            url, body, "application/x-www-form-urlencoded; charset=UTF-8", true,
            referer,
            mapOf(
                "x-secsdk-csrf-token" to "DOWNGRADE",
                "Origin" to ORIGIN
            )
        )?.toString(Charsets.UTF_8)

    private fun request(
        url: String,
        body: String?,
        contentType: String?,
        sendCookie: Boolean,
        referer: String?,
        cb: (String?) -> Unit,
        absorb: Boolean = true
    ) {
        Thread {
            val text = requestBytesSync(url, body, contentType, sendCookie, referer, emptyMap(), absorb)
                ?.toString(Charsets.UTF_8)
            android.os.Handler(android.os.Looper.getMainLooper()).post { cb(text) }
        }.apply { isDaemon = true }.start()
    }

    private fun requestBytesSync(
        url: String,
        body: String?,
        contentType: String?,
        sendCookie: Boolean,
        referer: String?,
        headers: Map<String, String>,
        absorb: Boolean = true
    ): ByteArray? {
        var bytes: ByteArray? = null
        runCatching {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 10_000
            c.readTimeout = 15_000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", Bogus.UA)
            c.setRequestProperty("Referer", referer ?: "$ORIGIN/")
            c.setRequestProperty("Accept", "application/json, text/plain, */*")
            c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            for ((k, v) in headers) c.setRequestProperty(k, v)
            // Cookies must be attached before the output stream opens: after
            // that the connection is committed and setRequestProperty throws.
            if (sendCookie) {
                val cookie = Bogus.cookieHeader()
                if (cookie.isNotEmpty()) c.setRequestProperty("Cookie", cookie)
            }
            if (body != null) {
                c.requestMethod = "POST"
                c.setRequestProperty("Content-Type", contentType ?: "application/json")
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            bytes = stream?.use { it.readBytes() }
            if (absorb) absorbCookies(c)
            Log.d(TAG, "REQ $code ${bytes?.size ?: 0}")
            c.disconnect()
        }.onFailure { Log.w(TAG, "REQ fail ${it.message}") }
        return bytes
    }

    /**
     * douyin hands out `UIFID_TEMP` on the first API call of a session; profile
     * endpoints refuse to answer until it is echoed back in the secsdk
     * signature, so every response is folded into the shared cookie jar.
     */
    private fun absorbCookies(c: HttpURLConnection) {
        val cm = CookieManager.getInstance()
        runCatching {
            for ((name, values) in c.headerFields) {
                if (name == null || !name.equals("Set-Cookie", ignoreCase = true)) continue
                for (line in values) {
                    val kv = line.split(';').firstOrNull()?.trim().orEmpty()
                    // 空值相当于删除 Cookie：丢掉会把 sessionid 一起清掉，登录瞬间失效。
                    val value = kv.substringAfter('=', "")
                    if (value.isNotEmpty()) cm.setCookie(ORIGIN, "$kv; path=/")
                }
            }
            cm.flush()
        }
    }
}
