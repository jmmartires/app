package com.example.remoteplay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Lets the receiver phone close all recent apps and lock the screen when the controller asks.
 * Android only allows this through an accessibility service that the user switches on once.
 */
class PhoneControlService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: PhoneControlService? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private var busy = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    /** Opens the recent-apps screen, clears every card, goes Home, and optionally locks. */
    fun closeAllApps(lock: Boolean) {
        if (busy) return
        busy = true
        performGlobalAction(GLOBAL_ACTION_RECENTS)
        main.postDelayed({ attempt(0, lock) }, 1000)
    }

    fun lockNow() {
        performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
    }

    private fun attempt(n: Int, lock: Boolean) {
        if (clickClearAll()) {
            main.postDelayed({ finish(lock) }, 600)
            return
        }
        if (n >= 10) {
            finish(lock)
            return
        }
        // No "Close all" button visible: first scroll the card list, then swipe cards away one by one.
        if (n == 0) swipeScroll() else swipeCardUp()
        main.postDelayed({ attempt(n + 1, lock) }, 450)
    }

    private fun finish(lock: Boolean) {
        performGlobalAction(GLOBAL_ACTION_HOME)
        if (lock) {
            main.postDelayed({
                performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                busy = false
            }, 700)
        } else {
            busy = false
        }
    }

    private fun clickClearAll(): Boolean {
        val root = rootInActiveWindow ?: return false
        for (label in listOf("Close all", "Clear all")) {
            val nodes = root.findAccessibilityNodeInfosByText(label)
            for (node in nodes) {
                var n: AccessibilityNodeInfo? = node
                while (n != null) {
                    if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return true
                    }
                    n = n.parent
                }
            }
        }
        return false
    }

    private fun swipe(x1: Float, y1: Float, x2: Float, y2: Float) {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 250))
            .build()
        dispatchGesture(g, null, null)
    }

    private fun swipeScroll() {
        val dm = resources.displayMetrics
        val y = dm.heightPixels * 0.5f
        swipe(dm.widthPixels * 0.15f, y, dm.widthPixels * 0.85f, y)
    }

    private fun swipeCardUp() {
        val dm = resources.displayMetrics
        val x = dm.widthPixels * 0.5f
        swipe(x, dm.heightPixels * 0.6f, x, dm.heightPixels * 0.1f)
    }
}
