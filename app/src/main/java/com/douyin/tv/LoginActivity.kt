package com.douyin.tv

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Scan-to-login screen.
 *
 * The user only ever sees a QR code; the page itself is not displayed. A
 * full-size WebView still runs behind an opaque panel (douyin's login is JS
 * driven, so it must be laid out and executed), and the QR is lifted out of
 * that page and drawn natively at TV size.
 *
 * Why the creator centre: www.douyin.com now answers this WebView with a
 * 验证码/密码-only modal, while creator.douyin.com still renders a real
 * 扫码登录 QR. Its SSO session lands on .douyin.com, i.e. the same cookies
 * the playback screen checks.
 */
class LoginActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "LoginActivity"

        const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        /**
         * 实测：`sso.douyin.com/login/` 会 302 到 douyin.com 首页，而首页点「登录」
         * 弹的是人机验证（rmc-nocaptcha），不是二维码。创作者中心仍会渲染真正的
         * 扫码登录二维码，所以入口用它。
         */
        private const val ENTRY_URL = "https://creator.douyin.com/"

        /**
         * Target CSS width handed to the WebView. 2800 px / (350/160) ≈ 1280 CSS
         * px on a phone, the width of a normal laptop. TV boxes are 1920 or
         * 3840 px wide, so the density is computed from the real screen width
         * instead of being fixed - a 1080p TV otherwise got an ~878 px viewport
         * and douyin served its mobile layout, which has no login QR at all.
         */
        private const val TARGET_CSS_WIDTH = 1280

        /** Debug hook: open another douyin page instead of the creator centre. */
        private const val EXTRA_URL = "url"

        /**
         * Open straight into the cookie import panel. Needed when the device is
         * already signed in but the session itself is bad (douyin answers web
         * search with `verify_check`), so the QR flow cannot replace it.
         */
        const val EXTRA_IMPORT = "import"

        /**
         * Opened from the menu while already signed in: keep the QR on screen so
         * the account can be switched, and only finish once the session id
         * actually changes. Without this the 1.5 s poll closed the page at once
         * and "扫码登录" did nothing.
         */
        const val EXTRA_RELOGIN = "relogin"

        /** A QR older than this is refreshed automatically. */
        private const val QR_TTL_MS = 150_000L

        /** 登录卡片用不到的下载，低配电视上纯属拖慢二维码出现。 */
        private val BLOCKED_HOSTS = listOf(
            "mon.zijieapi.com", "log.snssdk.com", "apm.zijieapi.com",
            "mcs.zijieapi.com", "mon.snssdk.com"
        )

        private fun blockForSpeed(u: String): Boolean {
            if (u.endsWith(".woff") || u.endsWith(".woff2") ||
                u.endsWith(".ttf") || u.endsWith(".otf")
            ) return true
            if (u.contains(".mp4") || u.contains(".m3u8") || u.contains(".webm") ||
                u.contains(".mp3") || u.contains(".m4a") || u.contains(".aac")
            ) return true
            for (host in BLOCKED_HOSTS) if (u.contains(host)) return true
            return false
        }

        private const val FINGERPRINT_JS = """
            (function(){
              try {
                function def(obj, key, value){
                  try { Object.defineProperty(obj, key, {get: function(){ return value; }, configurable: true}); }
                  catch (e) {}
                }
                def(navigator, 'platform', 'Win32');
                def(navigator, 'vendor', 'Google Inc.');
                def(navigator, 'languages', ['zh-CN', 'zh']);
                def(navigator, 'webdriver', undefined);
                if (!window.chrome) {
                  window.chrome = {runtime: {}, app: {isInstalled: false, InstallState: {}}};
                }
                if (!navigator.userAgentData) {
                  def(navigator, 'userAgentData', {
                    brands: [
                      {brand: 'Chromium', version: '131'},
                      {brand: 'Google Chrome', version: '131'},
                      {brand: 'Not_A Brand', version: '24'}
                    ],
                    mobile: false,
                    platform: 'Windows'
                  });
                }
                return 'ok';
              } catch (e) { return 'err:' + e.message; }
            })();
        """

        /** 程序化点击：合成触摸在缩放过的 WebView 里容易落空，直接点 DOM 更可靠。 */
        private const val CLICK_JS = """
            (function(){
              try{
                var out={};
                function vis(e){
                  if(!e||!e.getBoundingClientRect) return false;
                  var r=e.getBoundingClientRect();
                  return r.width>2 && r.height>2;
                }
                function byText(texts){
                  var els=document.querySelectorAll('button,a,div,span,li');
                  for(var i=0;i<els.length;i++){
                    var t=(els[i].innerText||'').trim();
                    if(texts.indexOf(t)>=0 && vis(els[i])) return els[i];
                  }
                  return null;
                }
                var btn=document.querySelector('[data-e2e="login-button"]');
                if(!btn||!vis(btn)) btn=byText(['登录','立即登录']);
                out.found=!!btn;
                if(btn){ btn.click(); out.clicked=true; }
                var tab=byText(['扫码登录','二维码登录']);
                if(tab){ tab.click(); out.scan=true; }
                out.iframes=document.querySelectorAll('iframe').length;
                out.src=[];
                var fr=document.querySelectorAll('iframe');
                for(var k=0;k<fr.length&&k<3;k++) out.src.push((fr[k].src||'').slice(0,90));
                return JSON.stringify(out);
              }catch(e){ return JSON.stringify({e:e.message}); }
            })();
        """

        /** 异步探测：页面同源 fetch 二维码接口，结果暂存在 window.__qrProbe。 */
        private const val QR_FETCH_JS = """
            (function(){
              try{
                if(window.__qrProbe) return window.__qrProbe;
                window.__qrProbe='pending';
                fetch('https://sso.douyin.com/get_qrcode/?aid=6383&app_name=douyin_web&channel=channel_pc_web&next=https%3A%2F%2Fwww.douyin.com%2F',{credentials:'include'})
                  .then(function(r){return r.text()})
                  .then(function(t){window.__qrProbe=t.slice(0,4000)})
                  .catch(function(e){window.__qrProbe='ERR:'+e});
                return 'started';
              }catch(e){ return 'ERR:'+e.message; }
            })();
        """

        /** douyin picks its login layout from `window.screen`. */
        private const val FAKE_SCREEN_JS = """
            (function(){
              try {
                function def(obj, key, value){
                  try {
                    Object.defineProperty(obj, key, {
                      get: function(){ return value; }, configurable: true
                    });
                  } catch (e) {}
                }
                def(window.screen, 'width', 1440);
                def(window.screen, 'height', 900);
                def(window.screen, 'availWidth', 1440);
                def(window.screen, 'availHeight', 860);
                def(window, 'devicePixelRatio', 1.75);
                return 'ok';
              } catch (e) { return 'err'; }
            })();
        """

        /** Fit the creator login card into the off-screen viewport. */
        private const val PAGE_ZOOM_JS = """
            (function(){
              try {
                document.documentElement.style.zoom = '0.62';
                return 'ok';
              } catch (e) { return 'err'; }
            })();
        """

        /**
         * Move a page to its QR state: open the login modal / switch to the
         * scan tab. The taps are injected as real touches by the host.
         */
        private const val STEP_JS = """
            (function(){
              try {
                function vis(e){
                  if (!e || !e.getBoundingClientRect) return false;
                  var r = e.getBoundingClientRect();
                  if (r.width < 2 || r.height < 2) return false;
                  var s = getComputedStyle(e);
                  return s.visibility !== 'hidden' && s.display !== 'none';
                }
                function center(e){
                  var r = e.getBoundingClientRect();
                  return {x: r.left + r.width / 2, y: r.top + r.height / 2};
                }
                function findText(texts, tags){
                  var els = document.querySelectorAll(tags);
                  for (var i = 0; i < els.length; i++) {
                    var t = (els[i].innerText || '').trim();
                    if (texts.indexOf(t) >= 0 && vis(els[i])) return els[i];
                  }
                  return null;
                }
                var w = window.innerWidth, h = window.innerHeight;
                var modal = findText(['验证码登录', '密码登录', '扫码登录'], 'div,span,button');
                if (!modal) {
                  var btn = document.querySelector('[data-e2e="login-button"]');
                  if (!btn || !vis(btn)) btn = findText(['登录'], 'button,a,div,span');
                  if (btn) {
                    var c = center(btn);
                    return JSON.stringify({a: 'login', x: c.x, y: c.y, w: w, h: h});
                  }
                  return JSON.stringify({a: 'none', w: w, h: h});
                }
                var tab = findText(['扫码登录', '扫码'], 'button,a,div,span');
                if (tab) {
                  var taps = window.__dyScanTaps || 0;
                  if (taps < 3) {
                    window.__dyScanTaps = taps + 1;
                    var c2 = center(tab);
                    return JSON.stringify({a: 'scan', x: c2.x, y: c2.y, w: w, h: h});
                  }
                  return JSON.stringify({a: 'ready', w: w, h: h});
                }
                return JSON.stringify({a: 'ready', w: w, h: h});
              } catch (e) { return JSON.stringify({a: 'err', msg: e.message}); }
            })();
        """

        /** Debug: where the QR actually lives (iframes, hidden nodes, sizes). */
        private const val DEBUG_JS = """
            (function(){
              try {
                var out = [];
                var ifs = document.querySelectorAll('iframe');
                out.push('iframes=' + ifs.length);
                for (var f = 0; f < ifs.length && f < 4; f++) {
                  var src = (ifs[f].src || '').slice(0, 90);
                  var ok = false;
                  try { ok = !!ifs[f].contentDocument; } catch (e) {}
                  out.push('iframe[' + f + '] same=' + (ok ? 1 : 0) + ' ' + src);
                }
                function scan(doc, tag){
                  if (!doc) return;
                  var els = doc.querySelectorAll('img,canvas');
                  for (var i = 0; i < els.length && out.length < 22; i++) {
                    var e = els[i];
                    var r = e.getBoundingClientRect();
                    if (r.width < 80 || r.height < 80) continue;
                    out.push(tag + ' ' + e.tagName + ' ' + Math.round(r.width) + 'x' +
                             Math.round(r.height) + ' @' + Math.round(r.left) + ',' +
                             Math.round(r.top) + ' cls=' + ((e.className || '') + '').slice(0, 24) +
                             ' src=' + ((e.currentSrc || e.src || '') + '').slice(0, 60));
                  }
                }
                scan(document, 'top');
                for (var g = 0; g < ifs.length; g++) {
                  try { scan(ifs[g].contentDocument, 'if' + g); } catch (e2) {}
                }
                return out.join('\n');
              } catch (e) { return 'dbg-err:' + e.message; }
            })();
        """

        /**
         * Lift the QR out of the page. Returns
         *  {a:'data', u:'data:image/png;base64,...'}  or
         *  {a:'src',  u:'https://...'}                or {a:'none'}.
         */
        private const val QR_CAPTURE_JS = """
            (function(){
              try {
                function vis(doc, e){
                  if (!e || !e.getBoundingClientRect) return false;
                  var r = e.getBoundingClientRect();
                  if (r.width < 2 || r.height < 2) return false;
                  var s = doc.defaultView.getComputedStyle(e);
                  return s.visibility !== 'hidden' && s.display !== 'none' && s.opacity !== '0';
                }
                function square(doc, e){
                  if (!vis(doc, e)) return null;
                  var r = e.getBoundingClientRect();
                  if (r.width < 80 || r.height < 80) return null;
                  if (r.width > 420 || r.height > 420) return null;
                  if (Math.abs(r.width - r.height) > r.width * 0.2) return null;
                  return r;
                }
                function find(doc){
                  if (!doc) return null;
                  var els = doc.querySelectorAll('img,canvas');
                  // Pass 1: an inline data:image that is square is the QR. No
                  // on-top test here: the app logo sits on the QR's centre.
                  for (var i = 0; i < els.length; i++) {
                    var e = els[i];
                    if (!square(doc, e)) continue;
                    var src = (e.currentSrc || e.src || '') + '';
                    if (src.indexOf('data:image') === 0) {
                      return JSON.stringify({a: 'data', u: src});
                    }
                  }
                  // Pass 2: canvas / remote image, verified to be clickable-top.
                  for (var j = 0; j < els.length; j++) {
                    var el = els[j];
                    var rc = square(doc, el);
                    if (!rc) continue;
                    var px = rc.left + rc.width * 0.25;
                    var py = rc.top + rc.height * 0.25;
                    var t = doc.elementFromPoint(px, py);
                    if (!t || (t !== el && !el.contains(t))) continue;
                    if (el.tagName === 'CANVAS') {
                      try { return JSON.stringify({a: 'data', u: el.toDataURL('image/png')}); } catch (x) {}
                    }
                    var s2 = (el.currentSrc || el.src || '') + '';
                    if (s2.indexOf('http') === 0) return JSON.stringify({a: 'src', u: s2});
                    try {
                      var c = doc.createElement('canvas');
                      c.width = 300; c.height = 300;
                      c.getContext('2d').drawImage(el, 0, 0, 300, 300);
                      return JSON.stringify({a: 'data', u: c.toDataURL('image/png')});
                    } catch (x2) {}
                  }
                  return null;
                }
                // The login form sometimes lives in an iframe (SSO); scan every
                // readable document, not just the top one.
                var docs = [document];
                var ifs = document.querySelectorAll('iframe');
                for (var g = 0; g < ifs.length; g++) {
                  try {
                    var d = ifs[g].contentDocument;
                    if (d) docs.push(d);
                  } catch (e3) {}
                }
                for (var k = 0; k < docs.length; k++) {
                  var hit = find(docs[k]);
                  if (hit) return hit;
                }
                return JSON.stringify({a: 'none'});
              } catch (e) { return JSON.stringify({a: 'err', m: e.message}); }
            })();
        """
    }

    private val ui = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    private var qrShown = false
    /** SSO 页面 12 秒还没出码时，回退到创作者中心再试一次。 */
    private var loginFallbackTried = false
    private var captureBusy = false
    private var captureAttempts = 0
    private val startedAt = SystemClock.uptimeMillis()
    private var pageError = ""
    /** 最近一次拿到二维码的时间，用于 TTL 刷新与诊断日志。 */
    private var lastQrAt = 0L
    /** 上一次上报给界面的扫码状态，避免每 1.5 秒刷新一次相同文案。 */
    private var lastScanState = -1
    /** Set when opened from the menu while signed in: wait for a different account. */
    private var switchAccount = false
    /** 换号模式：SSO 直接跳回抖音首页时，清一次旧 Cookie 再回登录页。 */
    private var clearedForRelogin = false
    /** sessionid present when the page opened, so a no-op scan is not "success". */
    private var baselineSession = ""
    private var errorReloads = 0
    /** 二维码迟迟不出现时的自愈重载次数。 */
    private var autoReloads = 0
    /** 页面已经发过 get_qrcode：再慢也只是加载慢，不要重载/换入口打断它。 */
    @Volatile
    private var sawQrRequest = false

    private val stuckReload = object : Runnable {
        override fun run() {
            if (qrShown || importPanel != null || sawQrRequest) return
            val cookie = CookieManager.getInstance()
                .getCookie("https://www.douyin.com") ?: ""
            if (cookie.contains("sid_guard=")) return
            if (autoReloads >= 2) {
                hint.text = "二维码加载失败：按 OK 重试，或按菜单键用 Cookie 导入"
                return
            }
            autoReloads++
            Log.w(TAG, "qr not ready, reload #$autoReloads")
            hint.text = "网络较慢，正在重新加载二维码…（$autoReloads/2）"
            web?.stopLoading()
            web?.loadUrl(ENTRY_URL)
            ui.postDelayed(this, 30_000)
        }
    }

    private lateinit var qrPanel: LinearLayout
    private lateinit var qrImage: ImageView
    private lateinit var hint: TextView
    private lateinit var hintBar: TextView
    private lateinit var rootView: FrameLayout
    /** Cookie import: some TVs are served a login page without any QR. */
    private var importPanel: LinearLayout? = null
    private var cookieServer: LanCookieServer? = null
    private var importStatus: TextView? = null

    private val pollCookies = object : Runnable {
        override fun run() {
            val cm = CookieManager.getInstance()
            // SSO writes the session on .douyin.com; both hosts can see it.
            val cookie = (cm.getCookie("https://www.douyin.com") ?: "") + ";" +
                (cm.getCookie("https://creator.douyin.com") ?: "") + ";" +
                (cm.getCookie("https://sso.douyin.com") ?: "")
            // sid_guard / uid_tt only exist after a real sign-in; the playback
            // screen uses the same test.
            val loggedIn = cookie.contains("sid_guard=") || cookie.contains("uid_tt=") ||
                cookie.contains("LOGIN_STATUS=1")
            if (loggedIn) {
                val session = sessionOf(cookie)
                // 换号模式：登录态还是原来那个会话时保持二维码，等新一轮扫码。
                if (switchAccount && baselineSession.isNotEmpty() && session == baselineSession) {
                    if (qrShown) {
                        hint.text = "当前已登录 · 扫码可切换账号，登录后自动返回"
                    }
                    ui.postDelayed(this, 1_500)
                    return
                }
                Log.d(TAG, "session cookie found, login ok")
                finishWith(true)
                return
            }
            ui.postDelayed(this, 1_500)
        }
    }

    private fun sessionOf(cookie: String): String =
        Regex("(?:^|;\\s*)sessionid=([^;]+)").find(cookie)?.groupValues?.get(1).orEmpty()

    private val nudgeLogin = object : Runnable {
        override fun run() {
            val elapsed = SystemClock.uptimeMillis() - startedAt
            if (!qrShown) {
                when {
                    elapsed > 45_000 && !loginFallbackTried && !sawQrRequest -> {
                        loginFallbackTried = true
                        hint.text = "正在切换登录入口…"
                        web?.loadUrl("https://www.douyin.com/")
                    }
                    elapsed > 25_000 -> {
                        hint.text = "二维码没有出来"
                        hintBar.visibility = View.VISIBLE
                        hintBar.text = "菜单键＝用 Cookie 导入登录 · OK＝重试"
                    }
                    else -> hint.text = "正在获取二维码…（${elapsed / 1000}s）"
                }
                // 网络层没截到码时，8 秒后让页面 DOM 兜底一次。
                if (elapsed > 8_000 && !captureBusy && captureAttempts < 3) {
                    web?.let { captureQr(it) }
                }
            }
            // 首页未登录时不会自动弹窗：程序化点击「登录」→「扫码登录」。
            // 只点前几次：反复点会把刚打开的弹窗又切走/关掉，二维码反而不出。
            val wv = web
            if (!qrShown && wv != null) {
                if (clickTries < 3) {
                    clickTries++
                    wv.evaluateJavascript(CLICK_JS) { raw ->
                        Log.d(TAG, "click=$raw")
                    }
                }
                probeQr(wv)
                if (elapsed > 6_000 && elapsed - lastScreenScan > 3_500) {
                    lastScreenScan = elapsed
                    captureQrFromScreen()
                }
            }
            ui.postDelayed(this, 1_500)
        }
    }

    private val refreshQr = Runnable {
        if (isFinishing) return@Runnable
        qrShown = false
        captureBusy = false
        captureAttempts = 0
        lastScanState = -1
        hintBar.visibility = View.GONE
        qrPanel.visibility = View.VISIBLE
        hint.text = "二维码已刷新 · 请重新扫码"
        web?.reload()
    }

    /** 用户按 OK：重新走一遍登录页，复用已缓存的 JS 和反爬 Cookie。 */
    private fun retryLogin(reason: String) {
        pageError = ""
        qrShown = false
        captureBusy = false
        captureAttempts = 0
        lastScanState = -1
        autoReloads = 0
        loginFallbackTried = false
        clickTries = 0
        hintBar.visibility = View.GONE
        qrPanel.visibility = View.VISIBLE
        hint.text = reason
        web?.reload()
    }

    /** Pull the QR image out of the page and show it full screen. */
    private fun captureQr(wv: WebView) {
        // Give the page ~12 s to draw the QR, then fall back to the page view
        // (the QR is still scannable there) instead of a blank panel.
        if (captureBusy) return
        if (captureAttempts > 12) {
            qrPanel.visibility = View.GONE
            return
        }
        captureBusy = true
        captureAttempts++
        wv.evaluateJavascript(QR_CAPTURE_JS) { raw ->
            val o = runCatching { JSONObject(unquote(raw)) }.getOrNull()
            when (o?.optString("a")) {
                "data" -> {
                    val url = o.optString("u")
                    val b64 = url.substringAfter(",", "")
                    val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                    val bmp = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    // A blank canvas would also "decode"; require real QR ink.
                    if (bmp != null && looksLikeQr(bmp)) showQr(bmp) else captureBusy = false
                }
                "src" -> fetchQrImage(o.optString("u"))
                else -> captureBusy = false
            }
        }
    }

    /** QR served as an image URL: fetch it with the page's own cookies. */
    private fun fetchQrImage(url: String) {
        Thread {
            var bmp: Bitmap? = null
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 15_000
                    setRequestProperty("User-Agent", UA)
                    setRequestProperty("Accept", "image/*,*/*;q=0.8")
                    setRequestProperty("Referer", "https://sso.douyin.com/login/")
                    CookieManager.getInstance().getCookie(url)?.let {
                        setRequestProperty("Cookie", it)
                    }
                }
                val bytes = conn.inputStream.use { it.readBytes() }
                bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } catch (e: Exception) {
                Log.d(TAG, "qr image failed: ${e.message}")
            } finally {
                conn?.disconnect()
            }
            val result = if (bmp != null && looksLikeQr(bmp)) bmp else null
            ui.post {
                if (result != null) {
                    showQr(result)
                } else {
                    captureBusy = false
                }
            }
        }.start()
    }

    /** 网络层截到的二维码/状态 JSON，后台线程执行。 */
    private fun observeJson(url: String, check: Boolean) {
        val body = httpGet(url) ?: return
        if (check) handleScanState(body) else handleQrJson(body)
    }

    private fun httpGet(url: String): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 8_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Referer", "https://sso.douyin.com/login/")
            setRequestProperty("Accept", "application/json, text/plain, */*")
            CookieManager.getInstance().getCookie(url)?.let {
                setRequestProperty("Cookie", it)
            }
        }
        val bytes = conn.inputStream.use { it.readBytes() }
        conn.disconnect()
        String(bytes, Charsets.UTF_8)
    }.getOrNull()

    /** `get_qrcode` 的响应：把二维码图片原样取出来原生绘制。 */
    private fun handleQrJson(body: String) {
        Log.d(TAG, "get_qrcode ${body.length}B ${body.take(120)}")
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return
        val data = o.optJSONObject("data") ?: o
        val qr = data.optJSONObject("qrcode")
        val candidates = listOf(
            qr?.optString("qrcode_index_url").orEmpty(),
            qr?.optString("url").orEmpty(),
            qr?.optString("qrcode").orEmpty(),
            qr?.optString("image").orEmpty(),
            data.optString("qrcode_index_url").orEmpty(),
            o.optString("qrcode_index_url").orEmpty()
        ).filter { it.isNotBlank() }
        for (c in candidates) {
            if (c.startsWith("http")) {
                // 图片地址：带着页面 Cookie 单独抓一次。
                fetchQrImage(c)
                return
            }
            val b64 = if (c.startsWith("data:image")) c.substringAfter(",", "") else c
            if (b64.length < 200) continue
            val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: continue
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
            if (looksLikeQr(bmp)) {
                ui.post { showQr(bmp) }
                return
            }
        }
        Log.d(TAG, "get_qrcode no usable image")
    }

    /**
     * 把隐藏 WebView 画成位图，用 ZXing 从像素里找二维码。
     *
     * 二维码可能画在跨域 iframe / canvas / shadow DOM 里，DOM 抠图和网络截获都
     * 拿不到；但无论怎么渲染，最终都会落在 WebView 的像素上。
     */
    private var lastScreenScan = 0L
    private var screenScans = 0
    /** 登录/扫码点击次数：页面每次重新加载后重置。 */
    private var clickTries = 0

    private fun captureQrFromScreen() {
        val wv = web ?: return
        if (qrShown || wv.width < 200 || wv.height < 200) return
        if (screenScans >= 8) return
        screenScans++
        val w = wv.width
        val h = wv.height
        val full = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        runCatching { wv.draw(android.graphics.Canvas(full)) }
        val cw = (w * 0.72f).toInt()
        val ch = (h * 0.72f).toInt()
        val crop = Bitmap.createBitmap(full, (w - cw) / 2, (h - ch) / 2, cw, ch)
        val px = IntArray(cw * ch)
        crop.getPixels(px, 0, cw, 0, 0, cw, ch)
        val hints = HashMap<com.google.zxing.DecodeHintType, Any>()
        hints[com.google.zxing.DecodeHintType.TRY_HARDER] = true
        val text = runCatching {
            val source = com.google.zxing.RGBLuminanceSource(cw, ch, px)
            com.google.zxing.MultiFormatReader().decode(
                com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(source)),
                hints
            ).text
        }.getOrNull()
        Log.d(TAG, "screen qr=${text?.take(60) ?: "-"}")
        if (!text.isNullOrBlank() && !qrShown) {
            makeQr(text, 720)?.let { qr -> ui.post { showQr(qr) } }
        }
        full.recycle()
        crop.recycle()
    }

    /** 页面上下文里的异步探测：先发起一次，之后每个 tick 读取结果。 */
    private var probeStarted = false

    private fun probeQr(view: WebView?) {
        val v = view ?: return
        if (qrShown) return
        if (!probeStarted) {
            probeStarted = true
            v.evaluateJavascript(QR_FETCH_JS) { r -> Log.d(TAG, "probe start=$r") }
            return
        }
        v.evaluateJavascript("(function(){return window.__qrProbe||''})()") { raw ->
            val text = unquote(raw)
            if (text.startsWith("{") && text.length > 100) {
                Log.d(TAG, "probe got len=${text.length} head=${text.take(120)}")
                handleQrJson(text)
            }
        }
    }

    /** `check_qrcode` 的响应：只用来更新提示文案，登录态仍以 Cookie 为准。 */
    private fun handleScanState(body: String) {
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return
        val data = o.optJSONObject("data") ?: o
        val status = data.optInt("status", data.optInt("status_code", -1))
        Log.d(TAG, "check_qrcode status=$status")
        if (status == lastScanState) return
        lastScanState = status
        ui.post {
            when (status) {
                1 -> hint.text = if (qrShown) "请用手机抖音扫码" else hint.text
                2 -> hint.text = "已扫码 · 请在手机上确认登录"
                3 -> hint.text = "登录中…"
            }
        }
    }

    /** A real QR has a healthy share of dark modules; blank canvases do not. */
    private fun looksLikeQr(bmp: Bitmap): Boolean {
        if (bmp.width < 80 || bmp.height < 80) return false
        var dark = 0
        var total = 0
        val stepX = maxOf(1, bmp.width / 32)
        val stepY = maxOf(1, bmp.height / 32)
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val p = bmp.getPixel(x, y)
                val lum = ((p shr 16 and 0xFF) * 299 + (p shr 8 and 0xFF) * 587 +
                    (p and 0xFF) * 114) / 1000
                if (lum < 110) dark++
                total++
                x += stepX
            }
            y += stepY
        }
        val ratio = if (total == 0) 0f else dark.toFloat() / total
        return ratio in 0.08f..0.92f
    }

    private fun showQr(bmp: Bitmap) {
        captureBusy = false
        qrShown = true
        lastQrAt = SystemClock.uptimeMillis()
        hintBar.visibility = View.GONE
        // Integer upscale keeps every QR module the same size, which scanners
        // read reliably; fractional scaling makes the grid uneven.
        val target = (resources.displayMetrics.heightPixels * 0.56f).toInt()
        val factor = maxOf(1, target / maxOf(bmp.width, bmp.height))
        val shown = if (factor > 1) {
            Bitmap.createScaledBitmap(bmp, bmp.width * factor, bmp.height * factor, false)
        } else {
            bmp
        }
        qrImage.setImageBitmap(shown)
        (qrImage.drawable as? BitmapDrawable)?.paint?.isFilterBitmap = false
        qrPanel.visibility = View.VISIBLE
        hint.text = "打开手机抖音 → 扫一扫 → 确认登录 · 登录后自动返回"
        Log.d(
            TAG,
            "qr shown ${shown.width}x${shown.height} at ${lastQrAt - startedAt}ms"
        )
        ui.removeCallbacks(refreshQr)
        ui.postDelayed(refreshQr, QR_TTL_MS)
    }

    /** evaluateJavascript returns a JSON string literal; unwrap it. */
    private fun unquote(raw: String?): String {
        var s = raw ?: return "{}"
        if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length - 1)
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
                .replace("\\n", "\n")
        }
        return s
    }

    /**
     * Inject a real touch at a page coordinate. Scripted `element.click()` is
     * ignored by douyin's login button, while a dispatched MotionEvent arrives
     * as a trusted gesture.
     */
    private fun tapPage(wv: WebView, x: Double, y: Double, cssW: Double, cssH: Double) {
        if (cssW <= 0 || cssH <= 0 || wv.width <= 0 || wv.height <= 0) return
        val vx = (x / cssW * wv.width).toFloat()
        val vy = (y / cssH * wv.height).toFloat()
        val down = SystemClock.uptimeMillis()
        val ev1 = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, vx, vy, 0)
        val ev2 = MotionEvent.obtain(down, down + 90, MotionEvent.ACTION_UP, vx, vy, 0)
        wv.dispatchTouchEvent(ev1)
        ui.postDelayed({ wv.dispatchTouchEvent(ev2) }, 90)
        ev1.recycle()
        ev2.recycle()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        switchAccount = intent?.getBooleanExtra(EXTRA_RELOGIN, false) == true
        // 调试用（adb）：--ez clear true 强制清掉 WebView Cookie，模拟未登录。
        // 清理是异步的：等回调完成后再加载页面，否则页面会带着旧会话直接跳走。
        val clearFirst = intent?.getBooleanExtra("clear", false) == true
        if (switchAccount) {
            val cm = CookieManager.getInstance()
            baselineSession = sessionOf(
                (cm.getCookie("https://www.douyin.com") ?: "") + ";" +
                    (cm.getCookie("https://creator.douyin.com") ?: "")
            )
        }

        // A low-density context widens the CSS viewport without shrinking the
        // physical view: this is what makes douyin render its desktop login.
        val dpi = (resources.displayMetrics.widthPixels * 160f / TARGET_CSS_WIDTH)
            .toInt().coerceIn(120, 640)
        val conf = Configuration(resources.configuration)
        conf.densityDpi = dpi
        val wv = WebView(createConfigurationContext(conf))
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
        // The QR lives in an SSO iframe; without third-party cookies that frame
        // gets no session and renders an empty login card on TV.
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        wv.settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        wv.settings.javaScriptCanOpenWindowsAutomatically = true
        wv.settings.setSupportMultipleWindows(true)
        wv.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?
            ): Boolean {
                Log.d(TAG, "new-window dialog=$isDialog gesture=$isUserGesture")
                // 登录框可能是 window.open 打开的弹窗；把它接住并在本 WebView 打开。
                val popup = WebView(this@LoginActivity)
                popup.settings.javaScriptEnabled = true
                popup.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        v: WebView?,
                        req: android.webkit.WebResourceRequest?
                    ): Boolean {
                        val u = req?.url?.toString() ?: return false
                        Log.d(TAG, "popup url=${u.take(100)}")
                        if (u.contains("douyin.com")) ui.post { web?.loadUrl(u) }
                        return true
                    }
                }
                val transport = resultMsg?.obj as? WebView.WebViewTransport
                transport?.webView = popup
                resultMsg?.sendToTarget()
                return true
            }
        }
        wv.webViewClient = object : WebViewClient() {
            /**
             * Low-RAM TVs spend most of the load time downloading fonts, ads and
             * analytics, so the QR appears long after its 2-minute TTL. Drop the
             * resources the login card never needs; the QR image itself keeps
             * loading.
             */
            override fun shouldInterceptRequest(
                view: WebView?,
                request: android.webkit.WebResourceRequest?
            ): android.webkit.WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                val u = url.lowercase()
                if (blockForSpeed(u)) {
                    return android.webkit.WebResourceResponse(
                        "text/plain", "utf-8",
                        java.io.ByteArrayInputStream(ByteArray(0))
                    )
                }
                // 二维码与扫码状态都从网络层直接读 JSON：不用等页面渲染、也不用
                // 抠 DOM，电视上能早好几秒拿到码，页面本身永不显示。
                if (u.contains("check_qrcode")) {
                    Thread { observeJson(url, true) }.apply { isDaemon = true }.start()
                    return null
                }
                if (u.contains("get_qrcode")) {
                    sawQrRequest = true
                    if (!qrShown) {
                        Thread { observeJson(url, false) }.apply { isDaemon = true }.start()
                    }
                    return null
                }
                return null
            }

            override fun onPageStarted(
                view: WebView?,
                url: String?,
                favicon: android.graphics.Bitmap?
            ) {
                // Must be in place before douyin's bundles read the environment.
                pageError = ""
                clickTries = 0
                view?.evaluateJavascript(FINGERPRINT_JS) { }
                view?.evaluateJavascript(FAKE_SCREEN_JS) { }
            }

            override fun onReceivedError(
                view: WebView?,
                request: android.webkit.WebResourceRequest?,
                error: android.webkit.WebResourceError?
            ) {
                if (request?.isForMainFrame != true) return
                pageError = "net ${error?.errorCode} ${error?.description}"
                Log.w(TAG, "load error: $pageError")
                // One silent retry: TV boxes drop the first request after boot.
                if (errorReloads < 1) {
                    errorReloads++
                    ui.postDelayed({ view?.reload() }, 4_000)
                } else if (!qrShown) {
                    hintBar.visibility = View.VISIBLE
                    hintBar.text = "页面加载失败：$pageError · 菜单键用 Cookie 导入"
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: android.webkit.WebResourceRequest?,
                errorResponse: android.webkit.WebResourceResponse?
            ) {
                if (request?.isForMainFrame != true) return
                val code = errorResponse?.statusCode ?: 0
                // 4xx on the main frame means douyin refused this client.
                if (code >= 400) {
                    pageError = "HTTP $code"
                    Log.w(TAG, "load http error: $pageError")
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                Log.d(TAG, "finished ${url?.take(70)} at ${SystemClock.uptimeMillis() - startedAt}ms")
                // 已登录时 sso.douyin.com/login/ 会直接把页面跳回抖音首页，
                // 不会出二维码。换号模式本来就是准备替换会话，清掉旧 Cookie 再来一次。
                if (switchAccount && !clearedForRelogin && !qrShown && url != null &&
                    !url.contains("sso.douyin.com") && url.contains("douyin.com")
                ) {
                    clearedForRelogin = true
                    Log.d(TAG, "relogin redirect -> clear cookies")
                    CookieManager.getInstance().removeAllCookies {
                        CookieManager.getInstance().flush()
                        ui.post { web?.loadUrl(ENTRY_URL) }
                    }
                    return
                }
                view?.evaluateJavascript(FINGERPRINT_JS) { }
                view?.evaluateJavascript(FAKE_SCREEN_JS) { }
                ui.removeCallbacks(nudgeLogin)
                ui.postDelayed(nudgeLogin, 1_500)
                // 页面上下文里同源请求二维码接口：带的是页面自己的 Cookie 与
                // webmssdk 指纹，比外部 HttpClient 更容易过风控。
                ui.postDelayed({ probeQr(view) }, 2_500)
                if (intent?.getBooleanExtra("dump", false) == true) {
                    ui.postDelayed({
                        view?.evaluateJavascript(DEBUG_JS) { r ->
                            Log.d(TAG, "dbg=" + unquote(r))
                        }
                    }, 5_000)
                }
            }
        }

        rootView = FrameLayout(this)
        rootView.setBackgroundColor(Color.BLACK)
        rootView.addView(wv, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // The only thing the user sees: title + QR + hint, on solid black.
        qrPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            visibility = View.VISIBLE
        }
        qrPanel.addView(TextView(this).apply {
            text = "抖音扫码登录"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            gravity = Gravity.CENTER
        })
        val qrBox = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(14).toFloat()
            }
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val qrSize = (resources.displayMetrics.heightPixels * 0.56f).toInt()
        qrImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        qrBox.addView(qrImage, FrameLayout.LayoutParams(
            qrSize, qrSize, Gravity.CENTER
        ))
        qrPanel.addView(qrBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(18) })
        hint = TextView(this).apply {
            text = "正在获取二维码…（电视端无二维码时，按菜单键手动导入登录）"
            setTextColor(Color.parseColor("#D9FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
            setPadding(dp(40), dp(20), dp(40), 0)
        }
        qrPanel.addView(hint)
        rootView.addView(qrPanel, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // Shown only when the QR could not be lifted and the live page is used.
        hintBar = TextView(this).apply {
            text = "正在加载登录页…"
            setTextColor(Color.parseColor("#E6FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#CC000000"))
            setPadding(dp(24), dp(12), dp(24), dp(12))
            visibility = View.GONE
        }
        rootView.addView(hintBar, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ).apply { bottomMargin = dp(24) })

        setContentView(rootView)
        // Must run after setContentView: the decor view (and therefore
        // window.insetsController) does not exist before it.
        hideSystemBars()
        web = wv
        if (clearFirst) {
            Log.d(TAG, "debug clear cookies")
            android.webkit.WebStorage.getInstance().deleteAllData()
            val cm = CookieManager.getInstance()
            val entry = intent?.getStringExtra(EXTRA_URL) ?: ENTRY_URL
            var loaded = false
            fun go() {
                if (loaded) return
                loaded = true
                Log.d(
                    TAG,
                    "after clear cookie=" +
                        (cm.getCookie("https://www.douyin.com") ?: "").length +
                        " sso=" + (cm.getCookie("https://sso.douyin.com") ?: "").length
                )
                wv.loadUrl(entry)
            }
            cm.removeAllCookies {
                cm.flush()
                ui.post { go() }
            }
            // 某些 WebView 版本不回调 removeAllCookies，兜底照样要加载。
            ui.postDelayed({ go() }, 900)
        } else {
            wv.loadUrl(intent?.getStringExtra(EXTRA_URL) ?: ENTRY_URL)
        }
        if (intent?.getBooleanExtra(EXTRA_IMPORT, false) == true) {
            // A stale session must be replaceable without a second device.
            openImport()
            return
        }
        // 调试用（adb）：--ez peek true 把遮挡层拿掉，直接看 WebView 实际渲染。
        if (intent?.getBooleanExtra("peek", false) == true) {
            qrPanel.visibility = View.GONE
            hint.text = "debug peek"
        }
        ui.postDelayed(pollCookies, 1_500)
        // Independent of the page callbacks: the login page may never "finish".
        ui.postDelayed(nudgeLogin, 1_500)
        ui.postDelayed(stuckReload, 30_000)
    }

    private fun finishWith(ok: Boolean) {
        ui.removeCallbacksAndMessages(null)
        setResult(if (ok) RESULT_OK else RESULT_CANCELED, Intent())
        finish()
    }

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt()

    private fun hideSystemBars() {
        window.setBackgroundDrawableResource(android.R.color.black)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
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
    }

    // ------------------------------------------------------------ cookie import

    /**
     * Some TV WebViews render the login page but never its QR image (blocked
     * third-party cookie / mixed-content request). This path is deterministic:
     * sign in on a computer, paste the cookie on the phone page, TV stores it.
     */
    private fun openImport() {
        closeImport()
        val ip = LanSearchServer.localIp()
        val server = LanCookieServer(8078) { text -> runOnUiThread { applyCookie(text) } }
        server.start()
        cookieServer = server
        val url = "http://${ip.ifEmpty { "127.0.0.1" }}:${server.port}/"

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(dp(32), dp(24), dp(32), dp(24))
            isFocusable = true
        }
        panel.addView(TextView(this).apply {
            text = "用电脑登录，手机传 Cookie"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        })
        val size = minOf(
            dp(240),
            (resources.displayMetrics.heightPixels * 0.40f).toInt()
        ).coerceAtLeast(dp(140))
        panel.addView(ImageView(this).apply {
            setImageBitmap(makeQr(url, size))
        }, LinearLayout.LayoutParams(size, size).apply { topMargin = dp(14) })
        panel.addView(TextView(this).apply {
            text = url
            setTextColor(Color.parseColor("#A7A7B2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(8), 0, 0)
        })
        importStatus = TextView(this).apply {
            text = "手机扫码 → 粘贴 Cookie → 发送到电视\n" +
                "电脑：登录 douyin.com → F12 → Application → Cookies → 复制全部\n" +
                "返回键 关闭"
            setTextColor(Color.parseColor("#D9FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }
        panel.addView(importStatus)
        rootView.addView(panel, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        importPanel = panel
    }

    private fun closeImport() {
        cookieServer?.stop()
        cookieServer = null
        importPanel?.let { rootView.removeView(it) }
        importPanel = null
        importStatus = null
    }

    private fun applyCookie(text: String) {
        val cm = CookieManager.getInstance()
        var n = 0
        for (raw in text.split(';')) {
            val pair = raw.trim()
            val i = pair.indexOf('=')
            if (i <= 0) continue
            val k = pair.substring(0, i).trim()
            val v = pair.substring(i + 1).trim()
            if (k.isEmpty() || v.isEmpty()) continue
            if (k.lowercase() in setOf(
                    "domain", "path", "expires", "max-age", "secure", "httponly", "samesite"
                )
            ) continue
            for (host in listOf(
                "https://www.douyin.com",
                "https://creator.douyin.com",
                "https://douyin.com"
            )) {
                cm.setCookie(host, "$k=$v; Domain=.douyin.com; Path=/")
            }
            n++
        }
        cm.flush()
        val cookie = cm.getCookie("https://www.douyin.com") ?: ""
        if (!(cookie.contains("sid_guard=") || cookie.contains("uid_tt=") ||
                cookie.contains("LOGIN_STATUS=1"))
        ) {
            importStatus?.text =
                "已写入 $n 项，但没有检测到登录态\n请确认复制的是 douyin.com 的完整 Cookie"
            return
        }
        // 有 sessionid 字符串不等于会话还有效：电视/网页重新登录时抖音会把旧
        // sessionid 轮换掉，导进来的死 Cookie 只会让搜索一直 2483。这里直接向
        // 抖音确认一次（profile/self 未登录时返回 status_code 8）。
        importStatus?.text = "已写入 $n 项 · 正在向抖音确认登录态…"
        Thread {
            val state = probeLogin(cookie)
            runOnUiThread {
                when (state) {
                    0 -> {
                        importStatus?.text = "已写入 $n 项 · 登录成功"
                        ui.postDelayed({ finishWith(true) }, 600)
                    }
                    8 -> importStatus?.text =
                        "Cookie 已失效：抖音返回「用户未登录」\n" +
                            "请在电脑浏览器重新登录 douyin.com，再复制整段 Cookie 发一次"
                    else -> {
                        importStatus?.text = "已写入 $n 项 · 已保存（未能在线验证）"
                        ui.postDelayed({ finishWith(true) }, 800)
                    }
                }
            }
        }.apply { isDaemon = true }.start()
    }

    /** 0 = 已登录，8 = 未登录，-1 = 无法判断。 */
    private fun probeLogin(cookie: String): Int = runCatching {
        val c = (java.net.URL(
            "https://www.douyin.com/aweme/v1/web/user/profile/self/?device_platform=webapp&aid=6383"
        ).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            )
            setRequestProperty("Referer", "https://www.douyin.com/")
            setRequestProperty("Accept", "application/json, text/plain, */*")
            setRequestProperty("Cookie", cookie)
        }
        val code = c.responseCode
        val body = (if (code in 200..299) c.inputStream else c.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        c.disconnect()
        runCatching { org.json.JSONObject(body).optInt("status_code", -1) }.getOrDefault(-1)
    }.getOrDefault(-1)


    private fun makeQr(text: String, size: Int): Bitmap? = runCatching {
        val m = com.google.zxing.qrcode.QRCodeWriter().encode(
            text, com.google.zxing.BarcodeFormat.QR_CODE, size, size
        )
        val px = IntArray(m.width * m.height)
        for (y in 0 until m.height) {
            for (x in 0 until m.width) {
                px[y * m.width + x] = if (m.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        Bitmap.createBitmap(m.width, m.height, Bitmap.Config.ARGB_8888)
            .apply { setPixels(px, 0, m.width, 0, 0, m.width, m.height) }
    }.getOrNull()

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (importPanel != null) {
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    closeImport()
                    return true
                }
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_MENU) {
                openImport()
                return true
            }
            val ok = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                event.keyCode == KeyEvent.KEYCODE_ENTER
            if (ok && !qrShown) {
                retryLogin("正在重新加载登录页…")
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        closeImport()
        ui.removeCallbacksAndMessages(null)
        web?.apply {
            runCatching {
                stopLoading()
                loadUrl("about:blank")
                destroy()
            }
        }
        web = null
        super.onDestroy()
    }
}
