package com.example.remoteplay

import android.content.Intent
import android.graphics.Color
import android.media.MediaPlayer
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Full-screen black screen that shows the looping video. The sound and the looping are handled
 * by ReceiverService; this screen only gives the player a surface to draw on.
 * It also shows over the lock screen and turns the screen on.
 */
class PlayerActivity : AppCompatActivity() {

    companion object {
        @Volatile
        var current: PlayerActivity? = null
    }

    private lateinit var surface: SurfaceView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = this

        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        surface = SurfaceView(this)
        root.addView(
            surface,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )
        setContentView(root)

        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                ReceiverService.currentPlayer?.let { attach(it, holder) }
            }

            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                try {
                    ReceiverService.currentPlayer?.setDisplay(null)
                } catch (_: Exception) {
                }
            }
        })

        // Back button = stop everything on this phone.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                startService(
                    Intent(this@PlayerActivity, ReceiverService::class.java)
                        .setAction(ReceiverService.ACTION_STOP_PLAYBACK)
                )
            }
        })
    }

    private fun attach(mp: MediaPlayer, holder: SurfaceHolder) {
        try {
            mp.setDisplay(holder)
            fit(mp.videoWidth, mp.videoHeight)
            mp.setOnVideoSizeChangedListener { _, w, h -> runOnUiThread { fit(w, h) } }
        } catch (_: Exception) {
        }
    }

    /** Keep the video's shape instead of stretching it to the screen. */
    private fun fit(vw: Int, vh: Int) {
        if (vw <= 0 || vh <= 0) return
        val dm = resources.displayMetrics
        val scale = minOf(dm.widthPixels.toFloat() / vw, dm.heightPixels.toFloat() / vh)
        surface.layoutParams = FrameLayout.LayoutParams(
            (vw * scale).toInt(), (vh * scale).toInt(), Gravity.CENTER
        )
    }

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }
}
