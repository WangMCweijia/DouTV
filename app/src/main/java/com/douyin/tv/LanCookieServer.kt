package com.douyin.tv

import android.os.Handler
import android.os.Looper
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder

/**
 * LAN page used to hand a douyin login cookie to the TV.
 *
 * Some TV WebViews are served a login page without any QR code, so the scan
 * flow can never complete there. Instead the user signs in on a normal computer
 * browser, copies the douyin.com cookie header, and pastes it into this page on
 * their phone; the TV stores the cookies and is logged in.
 */
class LanCookieServer(
    private val startPort: Int,
    private val onCookie: (String) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = true
    private var socket: ServerSocket? = null
    var port: Int = startPort
        private set

    fun start() {
        Thread {
            val s = runCatching {
                var bound: ServerSocket? = null
                for (p in startPort until startPort + 10) {
                    bound = runCatching { ServerSocket(p) }.getOrNull()
                    if (bound != null) {
                        port = p
                        break
                    }
                }
                bound
            }.getOrNull() ?: return@Thread
            socket = s
            while (running) {
                val client = runCatching { s.accept() }.getOrNull() ?: break
                Thread { serve(client) }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true; name = "lan-cookie" }.start()
    }

    fun stop() {
        running = false
        runCatching { socket?.close() }
        socket = null
    }

    private fun serve(client: Socket) {
        runCatching {
            client.use { c ->
                c.soTimeout = 10_000
                val reader = BufferedReader(InputStreamReader(c.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine().orEmpty()
                var length = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        length = line.substringAfter(':').trim().toIntOrNull() ?: 0
                    }
                }
                var body = ""
                if (length in 1..16_384) {
                    val buf = CharArray(length)
                    var read = 0
                    while (read < length) {
                        val n = reader.read(buf, read, length - read)
                        if (n < 0) break
                        read += n
                    }
                    body = String(buf, 0, read)
                }
                val path = requestLine.split(' ').getOrNull(1).orEmpty()
                val cookie = if (path.startsWith("/go")) param(body, "ck") else ""
                respond(c, if (cookie.isBlank()) formPage() else donePage())
                if (cookie.isNotBlank()) main.post { onCookie(cookie) }
            }
        }
    }

    private fun param(encoded: String, name: String): String {
        for (pair in encoded.split('&')) {
            val i = pair.indexOf('=')
            if (i <= 0) continue
            if (pair.substring(0, i) != name) continue
            return runCatching {
                URLDecoder.decode(pair.substring(i + 1).replace("+", "%20"), "UTF-8")
            }.getOrDefault("")
        }
        return ""
    }

    private fun respond(client: Socket, html: String) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        client.getOutputStream().apply {
            write(head.toByteArray(Charsets.US_ASCII))
            write(bytes)
            flush()
        }
    }

    private fun formPage(): String = """
        <!doctype html>
        <html lang="zh-CN"><head>
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <title>电视登录导入</title>
        <style>
          body{margin:0;font-family:-apple-system,"PingFang SC","Microsoft YaHei",sans-serif;
               background:#101014;color:#fff;padding:24px;box-sizing:border-box}
          h1{font-size:20px;margin:0 0 8px}
          p{color:#9a9aa2;font-size:13px;line-height:1.6;margin:0 0 6px}
          textarea{width:100%;box-sizing:border-box;height:150px;font-size:13px;padding:12px;
                   border-radius:12px;border:1px solid #35353d;background:#1b1b21;color:#fff;
                   outline:none;resize:vertical}
          button{width:100%;margin-top:14px;font-size:18px;padding:14px;border:0;border-radius:12px;
                 background:#fe2c55;color:#fff;font-weight:600}
          button:active{opacity:.85}
        </style></head><body>
        <h1>把登录 Cookie 发送到电视</h1>
        <p>1. 电脑浏览器打开 douyin.com 并登录</p>
        <p>2. F12 → Application/应用 → Cookies → https://www.douyin.com</p>
        <p>3. 全选复制（形如 sessionid=xxx; sid_guard=xxx; uid_tt=xxx）</p>
        <p>4. 粘贴到下面，点“发送到电视”</p>
        <form method="post" action="/go">
          <textarea name="ck" autofocus placeholder="sessionid=...; sid_guard=...; uid_tt=..."></textarea>
          <button type="submit">发送到电视</button>
        </form>
        </body></html>
    """.trimIndent()

    private fun donePage(): String = """
        <!doctype html>
        <html lang="zh-CN"><head>
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <title>已发送</title>
        <style>
          body{margin:0;font-family:-apple-system,"PingFang SC","Microsoft YaHei",sans-serif;
               background:#101014;color:#fff;display:flex;min-height:100vh;
               align-items:center;justify-content:center;text-align:center}
          div{padding:0 24px}
          b{color:#fe2c55;font-size:22px}
          p{color:#9a9aa2;font-size:14px;margin-top:10px}
          a{color:#fe2c55;text-decoration:none}
        </style></head><body><div>
          <b>已发送到电视</b>
          <p>电视会自动写入登录态，稍等几秒即可。</p>
          <p><a href="/">再发一次</a></p>
        </div></body></html>
    """.trimIndent()
}
