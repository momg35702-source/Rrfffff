package com.remote.two

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.annotation.NonNull
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.EventChannel

class MainActivity : FlutterActivity() {
    private val channelName = "com.remote.two/native"
    private val projectionRequest = 7201
    private var pending: MethodChannel.Result? = null

    override fun configureFlutterEngine(@NonNull flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        EventChannel(flutterEngine.dartExecutor.binaryMessenger, "com.remote.two/frames")
            .setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    MainService.frameSink = events
                }
                override fun onCancel(arguments: Any?) {
                    MainService.frameSink = null
                }
            })
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, channelName)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "requestScreenCapture" -> requestCapture(result)
                    "accessibilityEnabled" -> result.success(RemoteInputService.isEnabled(this))
                    "authorizeInputSession" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val expiresAt = call.argument<Number>("expiresAtMs")?.toLong() ?: 0L
                        result.success(RemoteInputService.authorizeSession(sessionId, expiresAt))
                    }
                    "revokeInputSession" -> {
                        RemoteInputService.revokeSession(call.argument<String>("sessionId"))
                        result.success(true)
                    }
                    "performRemoteAction" -> {
                        val action = call.argument<String>("action") ?: ""
                        val args = call.arguments as? Map<String, Any?> ?: emptyMap()
                        result.success(RemoteInputService.perform(action, args))
                    }
                    "openAccessibilitySettings" -> {
                        startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        result.success(true)
                    }
                    "readClipboard" -> result.success(ClipboardBridge.read(this))
                    "writeClipboard" -> {
                        val value = call.argument<String>("text") ?: ""
                        ClipboardBridge.write(this, value)
                        result.success(true)
                    }
                    "stopScreenCapture" -> {
                        stopService(Intent(this, MainService::class.java))
                        result.success(true)
                    }
                    else -> result.notImplemented()
                }
            }
    }

    private fun requestCapture(result: MethodChannel.Result) {
        if (pending != null) { result.error("BUSY", "A capture request is already pending", null); return }
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        pending = result
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), projectionRequest)
    }

    @Deprecated("Deprecated by Android API; retained for broad API compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != projectionRequest) return
        val callback = pending ?: return
        pending = null
        if (resultCode != Activity.RESULT_OK || data == null) {
            callback.success(false)
            return
        }
        val intent = Intent(this, MainService::class.java).apply {
            putExtra(MainService.EXTRA_RESULT_CODE, resultCode)
            putExtra(MainService.EXTRA_RESULT_DATA, data)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        callback.success(true)
    }
}
