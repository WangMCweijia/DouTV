package com.douyin.tv

import android.os.Handler
import android.os.Looper
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder

/**
 * Tiny LAN page so a phone can type a search keyword or paste a shared Douyin
 * link for the TV.
 *
 * The TV has no usable keyboard, so when the search box opens it shows a QR
 * that points at `http://<tv-ip>:<port>/`. The phone opens a one-field form,
 * submits, and the TV starts the search. Everything is plain HTTP on the local
 * network - no cloud service, no account.
 */
class LanSearchServer(
    private val startPort: Int,
    private val onKeyword: (String) -> Unit,
    private val onLink: (String) -> Unit = {}
) {
    companion object {
        /** First IPv4 address of a real interface, or "" when offline. */
        fun localIp(): String = runCatching {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        return addr.hostAddress ?: ""
                    }
                }
            }
            ""
        }.getOrDefault("")
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = true
    private var socket: ServerSocket? = null
    var port: Int = startPort
        private set

    fun start() {
        Thread {
            // A busy port (another instance, adb forward) must not kill the page.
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
        }.apply { isDaemon = true; name = "lan-search" }.start()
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
                if (length in 1..8192) {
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
                var kw = ""
                var link = ""
                if (path.startsWith("/go")) {
                    val query = path.substringAfter('?', "")
                    kw = param(query, "kw").ifBlank { param(body, "kw") }
                    link = param(query, "link").ifBlank { param(body, "link") }
                }
                respond(
                    c,
                    if (kw.isBlank() && link.isBlank()) formPage()
                    else donePage(link.ifBlank { kw })
                )
                when {
                    link.isNotBlank() -> {
                        android.util.Log.d("LanSearch", "got link=${link.take(40)}")
                        main.post { onLink(link) }
                    }
                    kw.isNotBlank() -> {
                        android.util.Log.d("LanSearch", "got kw=${kw.take(20)}")
                        main.post { onKeyword(kw) }
                    }
                    else -> Unit
                }
            }
        }
    }

    /** Reads `kw` from `a=1&kw=%E7%8C%AB`. */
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
        <title>电视搜索</title>
        <style>
          body{margin:0;font-family:-apple-system,"PingFang SC","Microsoft YaHei",sans-serif;
               background:#101014;color:#fff;display:flex;min-height:100vh;align-items:center;justify-content:center}
          form{width:88%;max-width:420px}
          h1{font-size:20px;margin:0 0 6px}
          p{color:#9a9aa2;font-size:13px;margin:0 0 18px}
          input,textarea{width:100%;box-sizing:border-box;font-size:17px;padding:13px 15px;
                border-radius:12px;border:1px solid #35353d;background:#1b1b21;color:#fff;
                outline:none;font-family:inherit}
          textarea{margin-top:12px;resize:vertical;min-height:84px}
          button{width:100%;margin-top:14px;font-size:18px;padding:14px;border:0;border-radius:12px;
                 background:#fe2c55;color:#fff;font-weight:600}
          button:active{opacity:.85}
        </style></head><body>
        <form method="get" action="/go">
          <h1>发送到电视</h1>
          <p>输入关键词搜索，或粘贴抖音分享链接直接播放。</p>
          <input name="kw" autocomplete="off" placeholder="搜索关键词（可选）">
          <textarea name="link" placeholder="粘贴分享内容，例如：https://v.douyin.com/xxxx/"></textarea>
          <button type="submit">发送到电视</button>
        </form>
        </body></html>
    """.trimIndent()

    private fun donePage(kw: String): String {
        val safe = kw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        return """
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
              <b>$safe</b>
              <p>已发送到电视，请看电视屏幕。</p>
              <p><a href="/">再发一个</a></p>
            </div></body></html>
        """.trimIndent()
    }
}
