package com.proprince.proxy

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Point
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent

class MirrorAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        TrafficStats.addLog("Remote Touch Accessibility enabled")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Strictly used for user-initiated remote gestures.
    }

    override fun onInterrupt() {
        // Nothing to interrupt.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) {
            instance = null
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    private fun getPhysicalScreenDimensions(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        } else {
            val size = Point()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealSize(size)
            size.x.coerceAtLeast(1) to size.y.coerceAtLeast(1)
        }
    }

    private fun executeTap(normX: Float, normY: Float) {
        val (w, h) = getPhysicalScreenDimensions()
        val maxX = (w - 1).toFloat()
        val maxY = (h - 1).toFloat()
        val px = (normX.coerceIn(0f, 1f) * maxX).coerceIn(0f, maxX)
        val py = (normY.coerceIn(0f, 1f) * maxY).coerceIn(0f, maxY)

        // Tiny 0.5px micro-movement improves tap recognition reliability across apps
        val path = Path().apply {
            moveTo(px, py)
            lineTo((px + 0.5f).coerceAtMost(maxX), (py + 0.5f).coerceAtMost(maxY))
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, TAP_DURATION_MS)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        mainHandler.post {
            try {
                dispatchGesture(gesture, null, null)
            } catch (_: Exception) {
            }
        }
    }

    private fun executeLongPress(normX: Float, normY: Float) {
        val (w, h) = getPhysicalScreenDimensions()
        val maxX = (w - 1).toFloat()
        val maxY = (h - 1).toFloat()
        val px = (normX.coerceIn(0f, 1f) * maxX).coerceIn(0f, maxX)
        val py = (normY.coerceIn(0f, 1f) * maxY).coerceIn(0f, maxY)

        val path = Path().apply {
            moveTo(px, py)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, LONG_PRESS_DURATION_MS)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        mainHandler.post {
            try {
                dispatchGesture(gesture, null, null)
            } catch (_: Exception) {
            }
        }
    }

    private fun executeSwipe(
        normX1: Float,
        normY1: Float,
        normX2: Float,
        normY2: Float,
        durationMs: Long
    ) {
        val (w, h) = getPhysicalScreenDimensions()
        val x1 = (normX1.coerceIn(0f, 1f) * (w - 1)).coerceIn(0f, (w - 1).toFloat())
        val y1 = (normY1.coerceIn(0f, 1f) * (h - 1)).coerceIn(0f, (h - 1).toFloat())
        val x2 = (normX2.coerceIn(0f, 1f) * (w - 1)).coerceIn(0f, (w - 1).toFloat())
        val y2 = (normY2.coerceIn(0f, 1f) * (h - 1)).coerceIn(0f, (h - 1).toFloat())
        val safeDuration = durationMs.coerceIn(50L, 2000L)

        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        mainHandler.post {
            try {
                dispatchGesture(gesture, null, null)
            } catch (_: Exception) {
            }
        }
    }

    private fun executeNavAction(action: String): Boolean {
        val globalAction = when (action.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            else -> return false
        }
        mainHandler.post {
            try {
                performGlobalAction(globalAction)
            } catch (_: Exception) {
            }
        }
        return true
    }

    companion object {
        private const val TAP_DURATION_MS = 90L
        private const val LONG_PRESS_DURATION_MS = 650L

        @Volatile
        private var instance: MirrorAccessibilityService? = null

        fun isEnabled(): Boolean = instance != null

        fun performTap(normX: Float, normY: Float): Boolean {
            val svc = instance ?: return false
            svc.executeTap(normX, normY)
            return true
        }

        fun performLongPress(normX: Float, normY: Float): Boolean {
            val svc = instance ?: return false
            svc.executeLongPress(normX, normY)
            return true
        }

        fun performSwipe(
            normX1: Float,
            normY1: Float,
            normX2: Float,
            normY2: Float,
            durationMs: Long
        ): Boolean {
            val svc = instance ?: return false
            svc.executeSwipe(normX1, normY1, normX2, normY2, durationMs)
            return true
        }

        fun performNavAction(action: String): Boolean {
            val svc = instance ?: return false
            return svc.executeNavAction(action)
        }
    }
}
