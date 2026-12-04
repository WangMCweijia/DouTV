package com.douyin.tv

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * GitHub Releases 更新检查与下载。
 *
 * 国内直连 api.github.com / release 资源经常超时，这里内置了多个镜像：
 * 检查接口和 APK 下载都会按顺序回退，任何一个源可用就能完成更新。
 */
object UpdateManager {

    private const val REPO = "WangMCweijia/DouTV"
    private const val UA = "DouTV-Update/1.0 (Android)"

    /** 检查更新接口：国内镜像优先，官方接口兜底。 */
    private val API_ENDPOINTS = listOf(
        "https://api.kkgithub.com/repos/$REPO/releases/latest",
        "https://gh-proxy.com/https://api.github.com/repos/$REPO/releases/latest",
        "https://ghfast.top/https://api.github.com/repos/$REPO/releases/latest",
        "https://api.github.com/repos/$REPO/releases/latest"
    )

    /** release 资源下载镜像，前缀 + 原始地址。 */
    private val MIRRORS = listOf(
        "https://ghproxy.net/",
        "https://gh-proxy.com/",
        "https://ghfast.top/",
        "https://mirror.ghproxy.com/"
    )

    data class Release(
        val versionName: String,
        val apkUrl: String,
        val size: Long,
        val sha256Url: String?
    )

    class UpdateException(message: String) : Exception(message)

    fun latestRelease(): Release {
        var lastError: Exception? = null
        for (endpoint in API_ENDPOINTS) {
            try {
                val json = JSONObject(readText(endpoint, 8_000, 15_000))
                val tag = json.optString("tag_name").trim()
                    .removePrefix("v").removePrefix("V")
                if (tag.isEmpty()) continue
                val assets = json.optJSONArray("assets") ?: continue
                var apkUrl = ""
                var size = 0L
                var sha256Url: String? = null
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name")
                    when {
                        name.endsWith(".apk", ignoreCase = true) -> {
                            apkUrl = asset.optString("browser_download_url")
                            size = asset.optLong("size")
                        }
                        name.contains("sha256", ignoreCase = true) -> {
                            sha256Url = asset.optString("browser_download_url")
                        }
                    }
                }
                if (apkUrl.isNotEmpty()) return Release(tag, apkUrl, size, sha256Url)
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: UpdateException("无法连接更新服务器")
    }

    /**
     * 下载 APK 到 [target]，镜像逐级回退。
     * [onProgress] 会收到 0~100 的进度（服务端未返回大小时为 0）。
     */
    fun download(release: Release, target: File, onProgress: (Int) -> Unit): File {
        target.parentFile?.mkdirs()
        var lastError: Exception? = null
        val sources = MIRRORS.map { it + release.apkUrl } + release.apkUrl
        for (url in sources) {
            try {
                downloadTo(url, target, release.size, onProgress)
                val expected = release.sha256Url?.let { fetchSha256(it) }
                if (expected != null && !sha256(target).equals(expected, ignoreCase = true)) {
                    target.delete()
                    throw UpdateException("安装包校验失败")
                }
                return target
            } catch (e: Exception) {
                target.delete()
                lastError = e
            }
        }
        throw lastError ?: UpdateException("下载失败")
    }

    /** 比较语义化版本号，返回远端是否更新。 */
    fun isNewer(remote: String, local: String): Boolean {
        val r = remote.split('.').map { it.toIntOrNull() ?: 0 }
        val l = local.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(r.size, l.size)) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    private fun downloadTo(url: String, target: File, expectedSize: Long, onProgress: (Int) -> Unit) {
        val conn = open(url, 10_000, 30_000)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw UpdateException("HTTP $code")
            val headerSize = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            val total = if (expectedSize > 0) expectedSize else headerSize
            var copied = 0L
            var lastPercent = -1
            conn.inputStream.use { input ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        val percent = if (total > 0) ((copied * 100) / total).toInt() else 0
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onProgress(percent)
                        }
                    }
                }
            }
            if (total > 0 && copied != total) throw UpdateException("下载不完整")
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchSha256(url: String): String? {
        val sources = MIRRORS.map { it + url } + url
        for (source in sources) {
            val text = runCatching { readText(source, 8_000, 10_000) }.getOrNull() ?: continue
            val match = Regex("[a-fA-F0-9]{64}").find(text) ?: continue
            return match.value.lowercase()
        }
        return null
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun readText(url: String, connectMs: Int, readMs: Int): String {
        val conn = open(url, connectMs, readMs)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw UpdateException("HTTP $code")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun open(url: String, connectMs: Int, readMs: Int): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = connectMs
            readTimeout = readMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "*/*")
        }
}
