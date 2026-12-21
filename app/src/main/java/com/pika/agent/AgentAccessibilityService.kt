package com.pika.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

data class ScreenSnapshot(
    val packageName: String,
    val json: String,
    val rawText: String,
    val nodeCount: Int
)

class AgentAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.d(TAG, "AgentAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand tree inspection avoids unnecessary CPU use on Tecno Camon 16.
    }

    override fun onInterrupt() {
        Log.d(TAG, "AgentAccessibilityService interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) {
            instance = null
        }
        Log.d(TAG, "AgentAccessibilityService destroyed")
    }

    fun captureSnapshot(maxNodes: Int = 80): ScreenSnapshot {
        val root = rootInActiveWindow ?: return ScreenSnapshot("", "[]", "", 0)
        val pkg = root.packageName?.toString().orEmpty()
        val textBuilder = StringBuilder()
        var count = 0

        val nodesArray = buildJsonArray {
            fun walk(node: AccessibilityNodeInfo?, depth: Int) {
                if (node == null || count >= maxNodes || depth > 14) return
                val text = node.text?.toString().orEmpty().trim()
                val desc = node.contentDescription?.toString().orEmpty().trim()
                val resId = node.viewIdResourceName?.substringAfterLast('/').orEmpty()
                val isInteresting = node.isClickable || node.isEditable ||
                    node.isScrollable || text.isNotEmpty() || desc.isNotEmpty()

                if (isInteresting && node.isVisibleToUser) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (rect.width() > 0 && rect.height() > 0) {
                        count++
                        if (text.isNotEmpty()) textBuilder.append(text).append(' ')
                        if (desc.isNotEmpty()) textBuilder.append(desc).append(' ')
                        add(buildJsonObject {
                            put("i", count)
                            if (resId.isNotEmpty()) put("id", resId)
                            if (text.isNotEmpty()) put("t", ActionGuard.sanitizeForApi(text.take(80)))
                            if (desc.isNotEmpty()) put("d", ActionGuard.sanitizeForApi(desc.take(80)))
                            if (node.isClickable) put("clk", true)
                            if (node.isEditable) put("edt", true)
                            if (node.isScrollable) put("scr", true)
                            put("cx", rect.centerX())
                            put("cy", rect.centerY())
                        })
                    }
                }

                for (i in 0 until node.childCount) {
                    walk(node.getChild(i), depth + 1)
                    if (count >= maxNodes) break
                }
            }
            walk(root, 0)
        }

        val finalJson = buildJsonObject {
            put("pkg", pkg)
            put("nodes", nodesArray)
        }.toString()

        return ScreenSnapshot(
            packageName = pkg,
            json = finalJson,
            rawText = textBuilder.toString(),
            nodeCount = count
        )
    }

    fun tap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 320L): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(100L, 1200L))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun swipeUpUnlock(): Boolean {
        val metrics = resources.displayMetrics
        val cx = metrics.widthPixels * 0.5f
        val startY = metrics.heightPixels * 0.85f
        val endY = metrics.heightPixels * 0.25f
        return swipe(cx, startY, cx, endY, 350L)
    }

    fun scroll(forward: Boolean): Boolean {
        val metrics = resources.displayMetrics
        val cx = metrics.widthPixels * 0.5f
        return if (forward) {
            swipe(cx, metrics.heightPixels * 0.72f, cx, metrics.heightPixels * 0.28f, 350L)
        } else {
            swipe(cx, metrics.heightPixels * 0.28f, cx, metrics.heightPixels * 0.72f, 350L)
        }
    }

    fun typeText(text: String, sensitive: Boolean = false): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!sensitive) {
            Log.d(TAG, "typeText result=$ok length=${text.length}")
        }
        return ok
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    fun performBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun performHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    suspend fun captureScreenshotBase64(): String? {
        // takeScreenshot requires Android 11 (API 30); Android 10 returns null safely.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return null
        }
        return suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            try {
                                val hwBitmap = Bitmap.wrapHardwareBuffer(
                                    screenshot.hardwareBuffer,
                                    screenshot.colorSpace
                                )
                                val swBitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                                screenshot.hardwareBuffer.close()
                                if (swBitmap == null) {
                                    cont.resume(null)
                                    return
                                }
                                val scaled = Bitmap.createScaledBitmap(
                                    swBitmap,
                                    (swBitmap.width * 0.5f).toInt().coerceAtLeast(1),
                                    (swBitmap.height * 0.5f).toInt().coerceAtLeast(1),
                                    true
                                )
                                val out = ByteArrayOutputStream()
                                scaled.compress(Bitmap.CompressFormat.JPEG, 60, out)
                                val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                                swBitmap.recycle()
                                scaled.recycle()
                                cont.resume(b64)
                            } catch (e: Exception) {
                                Log.e(TAG, "Screenshot conversion failed", e)
                                cont.resume(null)
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.e(TAG, "takeScreenshot failed errorCode=$errorCode")
                            cont.resume(null)
                        }
                    }
                )
            } catch (e: Exception) {
                Log.e(TAG, "takeScreenshot exception", e)
                cont.resume(null)
            }
        }
    }

    companion object {
        private const val TAG = "AgentA11y"

        @Volatile
        var instance: AgentAccessibilityService? = null
    }
}
