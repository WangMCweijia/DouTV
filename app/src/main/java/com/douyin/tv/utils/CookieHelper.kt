package com.douyin.tv.utils

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import java.io.File
import java.io.FileReader
import java.io.FileWriter
import java.io.IOException

object CookieHelper {

    private const val TAG = "CookieHelper"
    private const val COOKIE_FILE = "douyin_cookies.txt"
    private const val LOGIN_COOKIE_FILE = "douyin_login_cookies.txt"

    // passport_csrf_token 在未登录时也会下发，用它判断登录状态会误报
    private val LOGIN_KEYS = listOf("sessionid=", "sid_guard=", "uid_tt=", "sessionid_ss=")

    fun saveCookies(context: Context, url: String) {
        try {
            val cookieManager = CookieManager.getInstance()
            val cookies = cookieManager.getCookie(url)
            if (cookies.isNullOrEmpty()) return

            FileWriter(File(context.filesDir, COOKIE_FILE)).use { it.write(cookies) }

            if (hasLoginCookie(cookies)) {
                FileWriter(File(context.filesDir, LOGIN_COOKIE_FILE)).use { it.write(cookies) }
                Log.d(TAG, "Login cookies saved")
            }
            cookieManager.flush()
        } catch (e: IOException) {
            Log.e(TAG, "saveCookies error", e)
        } catch (t: Throwable) {
            Log.e(TAG, "saveCookies unexpected error", t)
        }
    }

    fun restoreCookies(context: Context, url: String) {
        try {
            // 当前会话还能用就绝不能用旧文件覆盖：旧 sessionid 会把刚登录成的
            // 新会话顶掉，表现就是“明明登录了，一更新/重启又变成未登录”。
            if (isLoggedIn(url)) {
                Log.d(TAG, "live login session present, skip restore")
                return
            }
            val loginFile = File(context.filesDir, LOGIN_COOKIE_FILE)
            if (loginFile.exists()) {
                restoreFromFile(url, loginFile)
                if (isLoggedIn(url)) {
                    Log.d(TAG, "Login cookies restored successfully")
                    return
                }
            }

            val file = File(context.filesDir, COOKIE_FILE)
            if (file.exists()) restoreFromFile(url, file)
        } catch (e: IOException) {
            Log.e(TAG, "restoreCookies error", e)
        } catch (t: Throwable) {
            Log.e(TAG, "restoreCookies unexpected error", t)
        }
    }

    private fun restoreFromFile(url: String, file: File) {
        val cookies = FileReader(file).use { it.readText() }
        if (cookies.isBlank()) return

        val cookieManager = CookieManager.getInstance()
        val cookieArray = cookies.split("; ")
        for (cookie in cookieArray) {
            val kv = cookie.trim()
            // 空值等于删除该 Cookie（旧文件里的 sessionid= 会直接毁掉登录态）。
            if (kv.isEmpty() || kv.substringAfter('=', "").isEmpty()) continue
            cookieManager.setCookie(url, kv)
        }
        cookieManager.flush()
        Log.d(TAG, "Restored ${cookieArray.size} cookies from ${file.name}")
    }

    fun clearAllCookies(context: Context) {
        try {
            val cookieManager = CookieManager.getInstance()
            cookieManager.removeAllCookies(null)
            cookieManager.flush()

            File(context.filesDir, COOKIE_FILE).delete()
            File(context.filesDir, LOGIN_COOKIE_FILE).delete()
        } catch (t: Throwable) {
            Log.e(TAG, "clearAllCookies error", t)
        }
    }

    fun isLoggedIn(url: String): Boolean {
        return try {
            hasLoginCookie(CookieManager.getInstance().getCookie(url))
        } catch (t: Throwable) {
            Log.e(TAG, "isLoggedIn error", t)
            false
        }
    }

    private fun hasLoginCookie(cookies: String?): Boolean {
        if (cookies.isNullOrEmpty()) return false
        return LOGIN_KEYS.any { cookies.contains(it) }
    }

    fun getCookieInfo(url: String): String {
        return try {
            val cookies = CookieManager.getInstance().getCookie(url)
            if (cookies.isNullOrEmpty()) return "No cookies"
            val loginStatus = if (hasLoginCookie(cookies)) "已登录" else "未登录"
            "Cookie数量: ${cookies.split("; ").size}, 状态: $loginStatus"
        } catch (t: Throwable) {
            "Error: ${t.message}"
        }
    }
}
