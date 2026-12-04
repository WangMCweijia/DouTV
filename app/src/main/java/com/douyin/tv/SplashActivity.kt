package com.douyin.tv

import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity

class SplashActivity : AppCompatActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private val goMain = Runnable {
        if (!isFinishing && !isDestroyed) {
            val next = Intent(this, NativeFeedActivity::class.java)
            // Forward launch parameters (e.g. "kw" for a direct search) so
            // external launchers and adb can jump straight to a keyword.
            intent?.getStringExtra("kw")?.let { next.putExtra("kw", it) }
            // UTF-8 hex form, so adb (ASCII only) can pass Chinese keywords.
            intent?.getStringExtra("kw_hex")?.let { next.putExtra("kw_hex", it) }
            // Debug hook: open a douyin page directly in the pump.
            intent?.getStringExtra("url")?.let { next.putExtra("url", it) }
            // Debug hook: jump to a tab index (3 = 短剧).
            if (intent?.hasExtra("tab") == true) next.putExtra("tab", intent.getIntExtra("tab", -1))
            startActivity(next)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyOrientation()
        // 必须先 setContentView，DecorView 才会创建；否则 window.insetsController
        // 内部会因 mDecor 为 null 抛 NullPointerException（Android 15+ 复现）
        setContentView(R.layout.activity_splash)
        setupFullScreen()
        handler.postDelayed(goMain, 1000L)
    }

    private fun applyOrientation() {
        val mode = getSharedPreferences("douyin_tv_prefs", MODE_PRIVATE)
            .getString("orientation", "landscape")
        requestedOrientation = when (mode) {
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            "auto" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR
            else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    private fun setupFullScreen() {
        window.setBackgroundDrawableResource(android.R.color.black)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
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

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // The launcher may reuse this instance: forward the new extras too.
        setIntent(intent)
        handler.removeCallbacks(goMain)
        handler.post(goMain)
    }

    override fun onDestroy() {
        handler.removeCallbacks(goMain)
        super.onDestroy()
    }
}
