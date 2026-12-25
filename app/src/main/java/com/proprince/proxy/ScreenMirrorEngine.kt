package com.proprince.proxy

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

object ScreenMirrorEngine {

    private const val TARGET_SHORT_SIDE = 540
    private const val MAX_LONG_SIDE = 1200
    private const val JPEG_QUALITY = 58
    private const val MIN_FRAME_INTERVAL_MS = 55L // ~18 FPS cap

    private val running = AtomicBoolean(false)
    private val frameLock = Object()

    @Volatile
    private var latestFrame: ByteArray? = null

    @Volatile
    private var frameSequence: Long = 0L

    @Volatile
    var captureWidth: Int = 0
        private set

    @Volatile
    var captureHeight: Int = 0
        private set

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var projectionCallback: MediaProjection.Callback? = null

    private var reusablePaddedBitmap: Bitmap? = null
    private var reusableOutBitmap: Bitmap? = null
    private var jpegBuffer = ByteArrayOutputStream(64 * 1024)
    private var lastEncodeMs: Long = 0L
    private var onStateChanged: (() -> Unit)? = null

    val isCapturing: Boolean
        get() = running.get()

    fun start(
        context: Context,
        resultCode: Int,
        resultData: Intent,
        stateCallback: (() -> Unit)? = null
    ) {
        stop()

        val pm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = pm.getMediaProjection(resultCode, resultData)
            ?: throw IllegalStateException("MediaProjection permission was not granted")

        val (rawW, rawH, densityDpi) = getDisplayMetrics(context)
        val (scaledW, scaledH) = computeScaledSize(rawW, rawH)

        val thread = HandlerThread("ProPrinceMirrorCapture").apply { start() }
        val handler = Handler(thread.looper)

        onStateChanged = stateCallback
        captureThread = thread
        captureHandler = handler
        mediaProjection = projection
        captureWidth = scaledW
        captureHeight = scaledH
        lastEncodeMs = 0L

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                stop()
            }
        }
        projectionCallback = callback
        // Android 14 (API 34) requires registering a callback BEFORE createVirtualDisplay()
        projection.registerCallback(callback, handler)

        val reader = ImageReader.newInstance(scaledW, scaledH, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        running.set(true)

        reader.setOnImageAvailableListener({ r ->
            if (!running.get()) return@setOnImageAvailableListener
            processAvailableImage(r, scaledW, scaledH)
        }, handler)

        virtualDisplay = projection.createVirtualDisplay(
            "ProPrinceMirror",
            scaledW,
            scaledH,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )

        TrafficStats.addLog("Screen Mirror started (${scaledW}x${scaledH})")
        onStateChanged?.invoke()
    }

    fun stop() {
        val wasRunning = running.getAndSet(false)

        try {
            imageReader?.setOnImageAvailableListener(null, null)
        } catch (_: Exception) {
        }
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        val proj = mediaProjection
        mediaProjection = null
        val cb = projectionCallback
        projectionCallback = null
        if (proj != null) {
            if (cb != null) {
                try {
                    proj.unregisterCallback(cb)
                } catch (_: Exception) {
                }
            }
            try {
                proj.stop()
            } catch (_: Exception) {
            }
        }

        try {
            captureThread?.quitSafely()
        } catch (_: Exception) {
        }
        captureThread = null
        captureHandler = null

        reusablePaddedBitmap?.recycle()
        reusablePaddedBitmap = null
        reusableOutBitmap?.recycle()
        reusableOutBitmap = null

        synchronized(frameLock) {
            latestFrame = null
            frameLock.notifyAll()
        }

        if (wasRunning) {
            TrafficStats.addLog("Screen Mirror stopped")
            onStateChanged?.invoke()
        }
        onStateChanged = null
    }

    fun waitForNextFrame(lastSeq: Long, timeoutMs: Long): Pair<Long, ByteArray?> {
        synchronized(frameLock) {
            if (running.get() && frameSequence == lastSeq) {
                try {
                    frameLock.wait(timeoutMs)
                } catch (_: InterruptedException) {
                }
            }
            return frameSequence to latestFrame
        }
    }

    private fun processAvailableImage(reader: ImageReader, width: Int, height: Int) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            val now = System.currentTimeMillis()
            if (now - lastEncodeMs < MIN_FRAME_INTERVAL_MS) {
                return
            }

            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (pixelStride <= 0) return

            val rowPadding = rowStride - pixelStride * width
            val paddedWidth = width + (rowPadding / pixelStride)

            var paddedBmp = reusablePaddedBitmap
            if (paddedBmp == null || paddedBmp.isRecycled || paddedBmp.width != paddedWidth || paddedBmp.height != height) {
                paddedBmp?.recycle()
                paddedBmp = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
                reusablePaddedBitmap = paddedBmp
            }
            paddedBmp.copyPixelsFromBuffer(buffer)

            val finalBitmap: Bitmap = if (paddedWidth == width) {
                paddedBmp
            } else {
                var outBmp = reusableOutBitmap
                if (outBmp == null || outBmp.isRecycled || outBmp.width != width || outBmp.height != height) {
                    outBmp?.recycle()
                    outBmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    reusableOutBitmap = outBmp
                }
                val canvas = Canvas(outBmp)
                canvas.drawBitmap(
                    paddedBmp,
                    Rect(0, 0, width, height),
                    Rect(0, 0, width, height),
                    null
                )
                outBmp
            }

            jpegBuffer.reset()
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpegBuffer)
            val jpegBytes = jpegBuffer.toByteArray()
            lastEncodeMs = now

            synchronized(frameLock) {
                latestFrame = jpegBytes
                frameSequence++
                frameLock.notifyAll()
            }
        } catch (_: Exception) {
        } finally {
            try {
                image.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun getDisplayMetrics(context: Context): Triple<Int, Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val density = context.resources.displayMetrics.densityDpi.coerceAtLeast(160)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            Triple(bounds.width().coerceAtLeast(360), bounds.height().coerceAtLeast(640), density)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Triple(dm.widthPixels.coerceAtLeast(360), dm.heightPixels.coerceAtLeast(640), dm.densityDpi.coerceAtLeast(160))
        }
    }

    private fun computeScaledSize(rawW: Int, rawH: Int): Pair<Int, Int> {
        val shortSide = minOf(rawW, rawH).toFloat()
        val longSide = maxOf(rawW, rawH).toFloat()
        var scale = (TARGET_SHORT_SIDE / shortSide).coerceAtMost(1f)
        if (longSide * scale > MAX_LONG_SIDE) {
            scale = MAX_LONG_SIDE / longSide
        }
        val w = ((rawW * scale).toInt() and 1.inv()).coerceAtLeast(240)
        val h = ((rawH * scale).toInt() and 1.inv()).coerceAtLeast(240)
        return w to h
    }
}
