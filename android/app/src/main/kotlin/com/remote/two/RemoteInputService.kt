
package com.remote.two

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityEvent
import android.view.KeyEvent as AndroidKeyEvent
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

/**
 * Remote Two accessibility input adapter.
 *
 * Actions are accepted only while the exact, locally approved session lease is active.
 * This service does not inject arbitrary hardware keys; Android does not expose a
 * general-purpose key injection API to ordinary AccessibilityService apps.
 */
class RemoteInputService : AccessibilityService() {

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    override fun onServiceConnected() {
        super.onServiceConnected()

        instance = WeakReference(this)

        val currentInfo = serviceInfo
        currentInfo.flags =
            currentInfo.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS

        if (Build.VERSION.SDK_INT >= 33) {
            currentInfo.flags =
                currentInfo.flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
        }

        setServiceInfo(currentInfo)
        Log.i(TAG, "Accessibility input service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        instance = null
        revokeSession()
        super.onDestroy()
    }

    private fun dispatch(
        action: String,
        args: Map<String, Any?>
    ): Boolean {
        val sessionId = args[ARG_SESSION_ID] as? String ?: return false

        if (!isSessionAuthorized(sessionId)) return false

        return try {
            when (action) {
                "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
                "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
                "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
                "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
                "quickSettings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)

                "tap" ->
                    pointAction(args) { x, y -> tap(x, y) }

                "rightClick", "longPress" ->
                    pointAction(args) { x, y ->
                        longPress(x, y, duration(args, 850L))
                    }

                "swipe", "drag" -> swipeAction(args)

                "scrollUp", "scrollDown" ->
                    scrollAction(action, args)

                "mouseEvent" -> mouseEvent(args)

                "setText" ->
                    setFocusedText(args["text"] as? String ?: "")

                "typeText", "appendText" ->
                    appendFocusedText(args["text"] as? String ?: "")

                "clearText" -> setFocusedText("")

                "selectAll" -> selectAllFocusedText()

                "key" ->
                    handleTextKey(args["key"] as? String ?: "")

                "imeEnter" -> performImeEnter()

                "hardwareKey" -> dispatchHardwareKey(args)

                else -> false
            }
        } catch (error: RuntimeException) {
            Log.e(TAG, "Input action failed: $action", error)
            false
        }
    }

    private fun pointAction(
        args: Map<String, Any?>,
        operation: (Float, Float) -> Boolean
    ): Boolean {
        val point = readPoint(args, "x", "y") ?: return false
        return operation(point.first, point.second)
    }

    private fun swipeAction(args: Map<String, Any?>): Boolean {
        val start = readPoint(args, "x", "y") ?: return false
        val end = readPoint(args, "endX", "endY") ?: return false

        return swipe(
            start.first,
            start.second,
            end.first,
            end.second,
            duration(args, 350L)
        )
    }

    /** Accepts Remote Two's normalized mouse event shape. */
    private fun mouseEvent(args: Map<String, Any?>): Boolean {
        val phase = args["phase"] as? String ?: return false

        return when (phase) {
            "click" ->
                pointAction(args) { x, y -> tap(x, y) }

            "rightClick", "longPress" ->
                pointAction(args) { x, y ->
                    longPress(x, y, duration(args, 850L))
                }

            "wheelUp", "wheelDown" ->
                scrollAction(
                    if (phase == "wheelUp") "scrollUp" else "scrollDown",
                    args
                )

            "drag" -> swipeAction(args)

            else -> false
        }
    }

    private fun scrollAction(
        action: String,
        args: Map<String, Any?>
    ): Boolean {
        val point = readPoint(args, "x", "y") ?: return false

        val distance = (args["distance"] as? Number)
            ?.toFloat()
            ?.coerceIn(80f, 1000f)
            ?: 420f

        val delta = if (action == "scrollUp") -distance else distance

        val endY = (point.second + delta)
            .coerceIn(0f, screenBounds().bottom.toFloat())

        return swipe(
            point.first,
            point.second,
            point.first,
            endY,
            duration(args, 420L)
        )
    }

    private fun readPoint(
        args: Map<String, Any?>,
        xKey: String,
        yKey: String
    ): Pair<Float, Float>? {
        val x = (args[xKey] as? Number)?.toFloat() ?: return null
        val y = (args[yKey] as? Number)?.toFloat() ?: return null

        if (!x.isFinite() || !y.isFinite()) return null

        val bounds = screenBounds()

        if (
            x < 0f ||
            y < 0f ||
            x >= bounds.right.toFloat() ||
            y >= bounds.bottom.toFloat()
        ) {
            return null
        }

        return x to y
    }

    private fun screenBounds(): Rect {
        val metrics = resources.displayMetrics

        return Rect(
            0,
            0,
            metrics.widthPixels.coerceAtLeast(1),
            metrics.heightPixels.coerceAtLeast(1)
        )
    }

    private fun duration(
        args: Map<String, Any?>,
        default: Long
    ): Long {
        return (args["durationMs"] as? Number)
            ?.toLong()
            ?.coerceIn(50L, 5000L)
            ?: default
    }

    private fun tap(x: Float, y: Float): Boolean {
        return dispatchPath(x, y, x + 1f, y + 1f, 70L)
    }

    private fun longPress(
        x: Float,
        y: Float,
        duration: Long
    ): Boolean {
        return dispatchPath(
            x,
            y,
            x + 1f,
            y + 1f,
            duration.coerceAtLeast(500L)
        )
    }

    private fun swipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        duration: Long
    ): Boolean {
        return dispatchPath(x1, y1, x2, y2, duration)
    }

    private fun dispatchPath(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        duration: Long
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false

        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }

        val gesture = GestureDescription.Builder()
            .addStroke(
                GestureDescription.StrokeDescription(
                    path,
                    0L,
                    duration.coerceIn(50L, 5000L)
                )
            )
            .build()

        return dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(
                    gestureDescription: GestureDescription?
                ) {
                    Log.v(TAG, "Gesture completed")
                }

                override fun onCancelled(
                    gestureDescription: GestureDescription?
                ) {
                    Log.w(TAG, "Gesture cancelled by Android")
                }
            },
            mainHandler
        )
    }

    private fun setFocusedText(value: String): Boolean {
        if (value.length > MAX_TEXT_LENGTH) return false

        val node = findBestEditableNode() ?: return false

        return try {
            setNodeText(node, value)
        } finally {
            node.recycleCompat()
        }
    }

    private fun appendFocusedText(value: String): Boolean {
        if (value.length > MAX_TEXT_LENGTH) return false

        val node = findBestEditableNode() ?: return false

        return try {
            val current = node.text?.toString().orEmpty()

            val start = node.textSelectionStart
                .takeIf { it >= 0 }
                ?: current.length

            val end = node.textSelectionEnd
                .takeIf { it >= 0 }
                ?: start

            val safeStart = start.coerceIn(0, current.length)
            val safeEnd = end.coerceIn(safeStart, current.length)

            val updated = (
                current.substring(0, safeStart) +
                    value +
                    current.substring(safeEnd)
                ).take(MAX_TEXT_LENGTH)

            val success = setNodeText(node, updated)

            if (success) {
                setSelection(
                    node,
                    safeStart + value.length,
                    safeStart + value.length
                )
            }

            success
        } finally {
            node.recycleCompat()
        }
    }

    private fun selectAllFocusedText(): Boolean {
        val node = findBestEditableNode() ?: return false

        return try {
            val length = node.text?.length ?: return false
            setSelection(node, 0, length)
        } finally {
            node.recycleCompat()
        }
    }

    private fun handleTextKey(key: String): Boolean {
        val node = findBestEditableNode() ?: return false

        return try {
            val text = node.text?.toString().orEmpty()

            var start = node.textSelectionStart
            var end = node.textSelectionEnd

            if (start < 0 || end < 0) {
                start = text.length
                end = start
            }

            start = start.coerceIn(0, text.length)
            end = end.coerceIn(start, text.length)

            when (key.lowercase()) {
                "backspace", "deletebackward" -> {
                    val from = if (start == end) {
                        max(0, start - 1)
                    } else {
                        start
                    }

                    val updated = text.removeRange(from, end)
                    val success = setNodeText(node, updated)

                    if (success) {
                        setSelection(node, from, from)
                    }

                    success
                }

                "delete", "deleteforward" -> {
                    val to = if (start == end) {
                        (end + 1).coerceAtMost(text.length)
                    } else {
                        end
                    }

                    val updated = text.removeRange(start, to)
                    val success = setNodeText(node, updated)

                    if (success) {
                        setSelection(node, start, start)
                    }

                    success
                }

                "enter", "return" ->
                    performImeEnterOn(node)

                "selectall", "ctrl+a" ->
                    setSelection(node, 0, text.length)

                else -> false
            }
        } finally {
            node.recycleCompat()
        }
    }

    /**
     * Sends a key event through the focused input connection on API 33+.
     * This is not a privileged system-wide key injector.
     */
    private fun dispatchHardwareKey(
        args: Map<String, Any?>
    ): Boolean {
        val keyCode = (args["keyCode"] as? Number)?.toInt()
            ?: return false

        val down = args["keyDown"] as? Boolean
            ?: return false

        if (
            keyCode !in
            AndroidKeyEvent.KEYCODE_UNKNOWN..AndroidKeyEvent.getMaxKeyCode()
        ) {
            return false
        }

        if (Build.VERSION.SDK_INT >= 33) {
            val connection = getInputMethod()?.getCurrentInputConnection()

            if (connection != null) {
                val action = if (down) {
                    AndroidKeyEvent.ACTION_DOWN
                } else {
                    AndroidKeyEvent.ACTION_UP
                }

                connection.sendKeyEvent(
                    AndroidKeyEvent(action, keyCode)
                )
                return true
            }
        }

        if (!down) return true

        val node = findBestEditableNode() ?: return false

        return try {
            val text = node.text?.toString().orEmpty()

            val start = node.textSelectionStart
                .takeIf { it >= 0 }
                ?: text.length

            val end = node.textSelectionEnd
                .takeIf { it >= 0 }
                ?: start

            when (keyCode) {
                AndroidKeyEvent.KEYCODE_DEL -> {
                    val from = if (start == end) {
                        (start - 1).coerceAtLeast(0)
                    } else {
                        start
                    }

                    val updated = text.removeRange(
                        from.coerceAtMost(end),
                        end.coerceAtLeast(from)
                    )

                    val success = setNodeText(node, updated)

                    if (success) {
                        setSelection(node, from, from)
                    }

                    success
                }

                AndroidKeyEvent.KEYCODE_FORWARD_DEL -> {
                    val to = if (start == end) {
                        (end + 1).coerceAtMost(text.length)
                    } else {
                        end
                    }

                    val success = setNodeText(
                        node,
                        text.removeRange(start.coerceAtMost(to), to)
                    )

                    if (success) {
                        setSelection(node, start, start)
                    }

                    success
                }

                AndroidKeyEvent.KEYCODE_ENTER ->
                    performImeEnterOn(node)

                AndroidKeyEvent.KEYCODE_DPAD_LEFT -> {
                    val position = (start - 1).coerceAtLeast(0)
                    setSelection(node, position, position)
                }

                AndroidKeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val position = (end + 1).coerceAtMost(text.length)
                    setSelection(node, position, position)
                }

                AndroidKeyEvent.KEYCODE_MOVE_HOME ->
                    setSelection(node, 0, 0)

                AndroidKeyEvent.KEYCODE_MOVE_END ->
                    setSelection(node, text.length, text.length)

                AndroidKeyEvent.KEYCODE_TAB ->
                    node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)

                else -> false
            }
        } finally {
            node.recycleCompat()
        }
    }

    private fun performImeEnter(): Boolean {
        val node = findBestEditableNode() ?: return false

        return try {
            performImeEnterOn(node)
        } finally {
            node.recycleCompat()
        }
    }

    private fun performImeEnterOn(
        node: AccessibilityNodeInfo
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            node.performAction(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
            )
        } else {
            false
        }
    }

    private fun setNodeText(
        node: AccessibilityNodeInfo,
        value: String
    ): Boolean {
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                value
            )
        }

        return node.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            args
        )
    }

    private fun setSelection(
        node: AccessibilityNodeInfo,
        start: Int,
        end: Int
    ): Boolean {
        val args = Bundle().apply {
            putInt(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT,
                start
            )
            putInt(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,
                end
            )
        }

        return node.performAction(
            AccessibilityNodeInfo.ACTION_SET_SELECTION,
            args
        )
    }

    /** Search focused editable nodes first, then active-window descendants. */
    private fun findBestEditableNode(): AccessibilityNodeInfo? {
        val inputFocus = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

        if (inputFocus != null) {
            val found = if (
                inputFocus.isEditable && inputFocus.isFocusable
            ) {
                AccessibilityNodeInfo.obtain(inputFocus)
            } else {
                findEditableDescendant(inputFocus)
            }

            inputFocus.recycleCompat()

            if (found != null) return found
        }

        val accessibilityFocus =
            findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)

        if (accessibilityFocus != null) {
            val found = if (
                accessibilityFocus.isEditable &&
                accessibilityFocus.isFocusable
            ) {
                AccessibilityNodeInfo.obtain(accessibilityFocus)
            } else {
                findEditableDescendant(accessibilityFocus)
            }

            accessibilityFocus.recycleCompat()

            if (found != null) return found
        }

        val root = rootInActiveWindow ?: return null

        return try {
            findEditableDescendant(root)
        } finally {
            root.recycleCompat()
        }
    }

    private fun findEditableDescendant(
        node: AccessibilityNodeInfo
    ): AccessibilityNodeInfo? {
        if (node.isEditable && node.isFocusable) {
            return AccessibilityNodeInfo.obtain(node)
        }

        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue

            val found = try {
                findEditableDescendant(child)
            } finally {
                child.recycleCompat()
            }

            if (found != null) return found
        }

        return null
    }

    @Suppress("DEPRECATION")
    private fun AccessibilityNodeInfo.recycleCompat() {
        recycle()
    }

    companion object {
        private const val TAG = "RemoteTwoInput"
        private const val MAX_TEXT_LENGTH = 16_384
        private const val ARG_SESSION_ID = "sessionId"
        private const val MAX_SESSION_MS = 10 * 60 * 1000L

        private data class SessionLease(
            val id: String,
            val expiresAtMs: Long
        )

        private val session =
            AtomicReference<SessionLease?>(null)

        @Volatile
        private var instance: WeakReference<RemoteInputService>? = null

        /** Call only after backend identity verification and host approval. */
        fun authorizeSession(
            sessionId: String,
            expiresAtMs: Long
        ): Boolean {
            val now = System.currentTimeMillis()

            if (
                sessionId.isBlank() ||
                sessionId.length > 128 ||
                expiresAtMs <= now ||
                expiresAtMs > now + MAX_SESSION_MS
            ) {
                return false
            }

            session.set(SessionLease(sessionId, expiresAtMs))
            return true
        }

        fun revokeSession(sessionId: String? = null) {
            val current = session.get() ?: return

            if (sessionId == null || current.id == sessionId) {
                session.compareAndSet(current, null)
            }
        }

        private fun isSessionAuthorized(
            sessionId: String
        ): Boolean {
            val current = session.get() ?: return false

            if (current.expiresAtMs <= System.currentTimeMillis()) {
                session.compareAndSet(current, null)
                return false
            }

            return current.id == sessionId
        }

        fun perform(
            action: String,
            args: Map<String, Any?>
        ): Boolean {
            return instance?.get()?.dispatch(action, args) ?: false
        }

        fun isEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false

            val expected =
                context.packageName + "/" + RemoteInputService::class.java.name

            return enabled.split(':').any {
                it.equals(expected, ignoreCase = true)
            }
        }
    }
}
