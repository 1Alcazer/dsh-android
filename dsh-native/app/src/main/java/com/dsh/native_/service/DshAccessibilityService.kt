package com.dsh.native_.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Native ScreenSense Accessibility Engine built into DSH Native.
 * Gives the AI agent cross-app UI inspection, semantic clicking, scrolling, Unicode text entry,
 * physical gestures, global keys, and Android 11+ native screenshot capture without ADB or root.
 */
class DshAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        private var instance: DshAccessibilityService? = null

        private val nodeCache = ConcurrentHashMap<String, AccessibilityNodeInfo>()
        private val nodeSeq = AtomicInteger(0)
        private val recentEvents = ArrayDeque<String>(64)

        fun isConnected(): Boolean = instance != null
        fun getInstance(): DshAccessibilityService? = instance

        fun getRecentEvents(): List<String> = synchronized(recentEvents) { recentEvents.toList() }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: ""
        val cls = event.className?.toString()?.substringAfterLast('.') ?: ""
        val txt = event.text.joinToString(" ").take(60)
        val typeName = AccessibilityEvent.eventTypeToString(event.eventType)
        val line = "$typeName pkg=$pkg cls=$cls${if (txt.isNotEmpty()) " \"$txt\"" else ""}"
        synchronized(recentEvents) {
            if (recentEvents.size >= 64) recentEvents.removeFirst()
            recentEvents.addLast(line)
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        nodeCache.clear()
        super.onDestroy()
    }

    fun dumpScreenTree(maxNodes: Int = 180): String {
        val root = rootInActiveWindow ?: return "Error: No active window available (ensure screen is unlocked)"
        nodeCache.clear()
        nodeSeq.set(0)
        val sb = StringBuilder(4096)
        val pkg = root.packageName?.toString() ?: "unknown"
        sb.append("window_package=").append(pkg).append('\n')
        val count = IntArray(1)
        traverseNode(root, 0, maxNodes.coerceIn(10, 500), count, sb)
        return sb.toString()
    }

    private fun traverseNode(
        node: AccessibilityNodeInfo,
        depth: Int,
        maxNodes: Int,
        count: IntArray,
        sb: StringBuilder
    ) {
        if (count[0] >= maxNodes) return
        val label = (node.text ?: node.contentDescription ?: "").toString().replace('\n', ' ').trim()
        val viewId = node.viewIdResourceName?.substringAfter(":id/") ?: ""
        val role = node.className?.toString()?.substringAfterLast('.') ?: "View"

        val flags = buildString {
            if (node.isClickable) append('c')
            if (node.isLongClickable) append('l')
            if (node.isScrollable) append('s')
            if (node.isEditable) append('t')
            if (node.isChecked) append('*')
            if (node.isFocused) append('%')
            if (!node.isEnabled) append('!')
        }

        if (label.isNotEmpty() || viewId.isNotEmpty() || flags.isNotEmpty()) {
            val id = "n${nodeSeq.incrementAndGet()}"
            nodeCache[id] = node
            count[0]++
            val rect = Rect()
            node.getBoundsInScreen(rect)
            repeat(minOf(depth, 10)) { sb.append(' ') }
            sb.append(id).append(' ').append(role)
            if (viewId.isNotEmpty()) sb.append("#").append(viewId)
            if (label.isNotEmpty()) sb.append(" \"").append(label.take(80)).append('"')
            sb.append(" [").append(rect.left).append(',').append(rect.top)
                .append(',').append(rect.right).append(',').append(rect.bottom).append(']')
            if (flags.isNotEmpty()) sb.append(" {").append(flags).append('}')
            sb.append('\n')
        }

        for (i in 0 until node.childCount) {
            if (count[0] >= maxNodes) break
            node.getChild(i)?.let { traverseNode(it, depth + 1, maxNodes, count, sb) }
        }
    }

    fun clickNode(nodeId: String): Boolean {
        val node = nodeCache[nodeId] ?: return false
        var target: AccessibilityNodeInfo? = node
        while (target != null) {
            if (target.isClickable) {
                return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            target = target.parent
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        return if (!r.isEmpty) tap(r.centerX().toFloat(), r.centerY().toFloat()) else false
    }

    fun clickByText(query: String): String {
        val root = rootInActiveWindow ?: return "Error: No active window"
        val matches = root.findAccessibilityNodeInfosByText(query)
        if (matches.isNullOrEmpty()) return "Error: No node matching '$query'"
        for (m in matches) {
            var target: AccessibilityNodeInfo? = m
            while (target != null) {
                if (target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return "Clicked node matching '$query'"
                }
                target = target.parent
            }
            val r = Rect()
            m.getBoundsInScreen(r)
            if (!r.isEmpty && tap(r.centerX().toFloat(), r.centerY().toFloat())) {
                return "Tapped bounds center (${r.centerX()},${r.centerY()}) for '$query'"
            }
        }
        return "Error: Matching node found but not clickable"
    }

    fun inputText(text: String, nodeId: String? = null): Boolean {
        val target = if (!nodeId.isNullOrBlank()) nodeCache[nodeId]
        else rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(rootInActiveWindow)
        target ?: return false
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        node ?: return null
        if (node.isEditable && node.isFocusable) return node
        for (i in 0 until node.childCount) {
            findFirstEditable(node.getChild(i))?.let { return it }
        }
        return null
    }

    fun scroll(direction: String, nodeId: String? = null): Boolean {
        val node = if (!nodeId.isNullOrBlank()) nodeCache[nodeId] else findScrollable(rootInActiveWindow)
        node ?: return false
        val action = when (direction.lowercase()) {
            "backward", "up", "left" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            else -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        }
        return node.performAction(action)
    }

    private fun findScrollable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        node ?: return null
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            findScrollable(node.getChild(i))?.let { return it }
        }
        return null
    }

    fun tap(x: Float, y: Float, durationMs: Long = 50L): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(10L, 2000L))
        return dispatchBlocking(GestureDescription.Builder().addStroke(stroke).build())
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 280L): Boolean {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(50L, 3000L))
        return dispatchBlocking(GestureDescription.Builder().addStroke(stroke).build())
    }

    private fun dispatchBlocking(gesture: GestureDescription): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { ok = true; latch.countDown() }
            override fun onCancelled(g: GestureDescription?) { ok = false; latch.countDown() }
        }, null)
        if (!dispatched) return false
        latch.await(3, TimeUnit.SECONDS)
        return ok
    }

    fun performGlobalKey(name: String): Boolean {
        val action = when (name.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quicksettings", "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power" -> GLOBAL_ACTION_POWER_DIALOG
            "lock" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_LOCK_SCREEN else return false
            "screenshot" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_TAKE_SCREENSHOT else return false
            else -> return false
        }
        return performGlobalAction(action)
    }

    fun captureScreenshot(outFile: File): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val latch = CountDownLatch(1)
        var saved = false
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                runCatching {
                    val hw = result.hardwareBuffer
                    val wrapped = Bitmap.wrapHardwareBuffer(hw, result.colorSpace)
                    if (wrapped != null) {
                        val soft = wrapped.copy(Bitmap.Config.ARGB_8888, false)
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos -> soft.compress(Bitmap.CompressFormat.PNG, 92, fos) }
                        soft.recycle()
                        wrapped.recycle()
                        saved = true
                    }
                    hw.close()
                }
                latch.countDown()
            }

            override fun onFailure(errorCode: Int) {
                saved = false
                latch.countDown()
            }
        })
        latch.await(5, TimeUnit.SECONDS)
        return saved
    }
}
