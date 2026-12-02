package com.remote.two

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import io.flutter.plugin.common.EventChannel
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Remote Two's consent-gated screen capture service.
 *
 * Pipeline: Android MediaProjection -> VirtualDisplay -> ImageReader -> JPEG frames
 * -> Flutter EventChannel. The EventChannel is a local preview/bridge only; a WebRTC
 * VideoCapturer/VideoTrack must consume frames for network transmission.
 *
 * This service intentionally has no RustDesk FFI, Rust engine, or RustDesk package
 * dependencies. Remote input authorization is managed separately by RemoteInputService.
 */
class MainService : Service() {
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var displayManager: DisplayManager? = null
    private val stopping = AtomicBoolean(false)
    @Volatile private var lastFrameAtMs = 0L
    @Volatile private var frameSequence = 0L
    @Volatile private var captureWidth = 0
    @Volatile private var captureHeight = 0
    @Volatile private var captureDpi = 0

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == android.view.Display.DEFAULT_DISPLAY) {
                captureHandler?.post { resizeCaptureIfNeeded() }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Remote Two screen sharing")
            .setContentText("Your screen is being shared. Stop sharing from Remote Two.")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        captureThread = HandlerThread("RemoteTwoMediaProjection", android.os.Process.THREAD_PRIORITY_DISPLAY)
            .also { it.start() }
        captureHandler = Handler(checkNotNull(captureThread).looper)
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        displayManager?.registerDisplayListener(displayListener, captureHandler)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopCapture("Missing MediaProjection consent result")
            return START_NOT_STICKY
        }
        if (projection != null) {
            Log.w(TAG, "Ignoring duplicate capture start; a projection is already active")
            return START_NOT_STICKY
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            stopCapture("Screen capture consent was not granted")
            return START_NOT_STICKY
        }

        stopping.set(false)
        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val activeProjection = manager.getMediaProjection(resultCode, resultData)
            if (activeProjection == null) {
                stopCapture("Android did not create a MediaProjection")
                return START_NOT_STICKY
            }
            projection = activeProjection

            val metrics = readCaptureMetrics()
            captureWidth = metrics.width
            captureHeight = metrics.height
            captureDpi = metrics.dpi
            val reader = createReader(captureWidth, captureHeight)
            imageReader = reader

            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.i(TAG, "MediaProjection stopped by Android or the user")
                    stopCapture("Screen sharing stopped")
                }
            }
            projectionCallback = callback
            // Required on Android 14+: register the callback before createVirtualDisplay.
            activeProjection.registerCallback(callback, captureHandler)

            val display = activeProjection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                captureWidth,
                captureHeight,
                captureDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                captureHandler
            )
            if (display == null) {
                stopCapture("Android could not create the virtual display")
                return START_NOT_STICKY
            }
            virtualDisplay = display
            Log.i(TAG, "Capture started: ${captureWidth}x${captureHeight}, dpi=$captureDpi")
            publishState("started", null)
        } catch (error: SecurityException) {
            Log.e(TAG, "MediaProjection permission/security failure", error)
            stopCapture("Screen capture permission was rejected by Android")
        } catch (error: Exception) {
            Log.e(TAG, "Unable to initialize MediaProjection capture", error)
            stopCapture("Screen capture failed: ${error.javaClass.simpleName}")
        }
        return START_NOT_STICKY
    }

    /** Uses full-display metrics, then bounds the virtual display to avoid huge frame allocations. */
    private fun readCaptureMetrics(): CaptureMetrics {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val raw = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(raw)
        val rawWidth = max(1, raw.widthPixels)
        val rawHeight = max(1, raw.heightPixels)
        val scale = minOf(1f, MAX_CAPTURE_DIMENSION.toFloat() / max(rawWidth, rawHeight).toFloat())
        var width = (rawWidth * scale).roundToInt().coerceAtLeast(2)
        var height = (rawHeight * scale).roundToInt().coerceAtLeast(2)
        // ImageReader/encoders are more interoperable with even dimensions.
        width -= width % 2
        height -= height % 2
        val dpi = (raw.densityDpi * scale).roundToInt().coerceAtLeast(1)
        return CaptureMetrics(width, height, dpi)
    }

    private fun createReader(width: Int, height: Int): ImageReader {
        return ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, IMAGE_READER_MAX_IMAGES).also { reader ->
            reader.setOnImageAvailableListener({ source -> onImageAvailable(source) }, captureHandler)
        }
    }

    /** Resize the existing VirtualDisplay instead of creating a second display on the same projection. */
    private fun resizeCaptureIfNeeded() {
        if (stopping.get() || projection == null || virtualDisplay == null) return
        val next = readCaptureMetrics()
        if (next.width == captureWidth && next.height == captureHeight && next.dpi == captureDpi) return
        var replacement: ImageReader? = null
        try {
            replacement = createReader(next.width, next.height)
            val oldReader = imageReader
            val display = virtualDisplay ?: return
            display.resize(next.width, next.height, next.dpi)
            display.setSurface(replacement.surface)
            imageReader = replacement
            captureWidth = next.width
            captureHeight = next.height
            captureDpi = next.dpi
            oldReader?.setOnImageAvailableListener(null, null)
            oldReader?.close()
            publishState("resized", null)
            Log.i(TAG, "Capture resized: ${captureWidth}x${captureHeight}, dpi=$captureDpi")
        } catch (error: Exception) {
            replacement?.close()
            Log.e(TAG, "Unable to resize screen capture", error)
            publishState("error", "Screen resize failed: ${error.javaClass.simpleName}")
        }
    }

    private fun onImageAvailable(source: ImageReader) {
        var image: Image? = null
        try {
            image = source.acquireLatestImage() ?: return
            if (stopping.get() || frameSink == null) return
            val now = System.currentTimeMillis()
            if (now - lastFrameAtMs < FRAME_INTERVAL_MS) return
            lastFrameAtMs = now
            val jpeg = imageToJpeg(image) ?: return
            val sequence = ++frameSequence
            val event = mapOf<String, Any>(
                "jpeg" to jpeg,
                "width" to image.width,
                "height" to image.height,
                "sequence" to sequence,
                "capturedAtMs" to now
            )
            mainHandler.post {
                if (!stopping.get()) frameSink?.success(event)
            }
        } catch (error: Exception) {
            Log.e(TAG, "Screen frame conversion failed", error)
        } finally {
            image?.close()
        }
    }

    /** Converts the RGBA ImageReader plane while respecting its row and pixel strides. */
    private fun imageToJpeg(image: Image): ByteArray? {
        val plane = image.planes.firstOrNull() ?: return null
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride < 4 || rowStride < image.width * pixelStride) return null
        val buffer = plane.buffer.duplicate()
        val pixels = IntArray(image.width * image.height)
        for (y in 0 until image.height) {
            val rowOffset = y * rowStride
            for (x in 0 until image.width) {
                val offset = rowOffset + x * pixelStride
                if (offset + 3 >= buffer.limit()) return null
                val red = buffer.get(offset).toInt() and 0xff
                val green = buffer.get(offset + 1).toInt() and 0xff
                val blue = buffer.get(offset + 2).toInt() and 0xff
                val alpha = buffer.get(offset + 3).toInt() and 0xff
                pixels[y * image.width + x] = (alpha shl 24) or (red shl 16) or (green shl 8) or blue
            }
        }
        val bitmap = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.setPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            ByteArrayOutputStream().use { output ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)) return null
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun publishState(state: String, reason: String?) {
        val payload = mutableMapOf<String, Any>("state" to state)
        if (reason != null) payload["reason"] = reason
        if (captureWidth > 0 && captureHeight > 0) {
            payload["width"] = captureWidth
            payload["height"] = captureHeight
        }
        mainHandler.post { frameSink?.success(payload) }
    }

    private fun stopCapture(reason: String) {
        if (!stopping.compareAndSet(false, true)) return
        Log.i(TAG, reason)
        try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Exception) { }
        try { virtualDisplay?.setSurface(null) } catch (_: Exception) { }
        try { virtualDisplay?.release() } catch (_: Exception) { }
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Exception) { }
        imageReader = null

        val activeProjection = projection
        val callback = projectionCallback
        projection = null
        projectionCallback = null
        if (activeProjection != null && callback != null) {
            try { activeProjection.unregisterCallback(callback) } catch (_: Exception) { }
        }
        try { activeProjection?.stop() } catch (_: Exception) { }

        displayManager?.unregisterDisplayListener(displayListener)
        displayManager = null
        publishStopped(reason)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun publishStopped(reason: String) {
        mainHandler.post {
            frameSink?.success(mapOf("state" to "stopped", "stopped" to true, "reason" to reason))
        }
    }

    override fun onDestroy() {
        stopCapture("Screen capture service destroyed")
        try { displayManager?.unregisterDisplayListener(displayListener) } catch (_: Exception) { }
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Screen sharing", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Visible notification while Remote Two is sharing this screen"
                }
            )
        }
    }

    private data class CaptureMetrics(val width: Int, val height: Int, val dpi: Int)

    companion object {
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"
        private const val TAG = "RemoteTwoMainService"
        private const val CHANNEL_ID = "remote_two_screen_share"
        private const val NOTIFICATION_ID = 2201
        private const val VIRTUAL_DISPLAY_NAME = "RemoteTwoScreen"
        private const val MAX_CAPTURE_DIMENSION = 1600
        private const val IMAGE_READER_MAX_IMAGES = 3
        private const val JPEG_QUALITY = 60
        private const val FRAME_INTERVAL_MS = 125L // 8 fps local preview/bridge ceiling
        private val mainHandler = Handler(Looper.getMainLooper())
        @Volatile var frameSink: EventChannel.EventSink? = null
    }
}
