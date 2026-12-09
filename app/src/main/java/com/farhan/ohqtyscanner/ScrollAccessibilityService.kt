package com.farhan.ohqtyscanner

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

class ScrollAccessibilityService : AccessibilityService() {
    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) {}
    override fun onInterrupt() {}

    fun readActiveWindowText(): String {
        val targetWindow = windows
            ?.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?.firstOrNull { w ->
                val r = try { w.root } catch (_: Exception) { null }
                val pkg = r?.packageName?.toString()
                r?.recycle()
                pkg != null && pkg != packageName
            }

        val root = try { targetWindow?.root } catch (_: Exception) { null }
            ?: rootInActiveWindow
            ?: return ""

        val parts = mutableListOf<String>()
        try { collectText(root, parts) } catch (_: Exception) { }
        finally { try { root.recycle() } catch (_: Exception) {} }
        return parts.joinToString("\n").trim()
    }

    /** Teks hanya dari elemen yang berada di dalam area [region] (koordinat layar). */
    fun readTextInBounds(region: android.graphics.Rect): String {
        val targetWindow = windows
            ?.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?.firstOrNull { w ->
                val r = try { w.root } catch (_: Exception) { null }
                val pkg = r?.packageName?.toString()
                r?.recycle()
                pkg != null && pkg != packageName
            }
        val root = try { targetWindow?.root } catch (_: Exception) { null }
            ?: rootInActiveWindow ?: return ""
        val parts = mutableListOf<String>()
        try { collectTextIn(root, region, parts) } catch (_: Exception) { }
        finally { try { root.recycle() } catch (_: Exception) {} }
        return parts.joinToString("\n").trim()
    }

    private fun collectTextIn(node: AccessibilityNodeInfo, region: android.graphics.Rect, out: MutableList<String>) {
        val b = android.graphics.Rect()
        node.getBoundsInScreen(b)
        if (!android.graphics.Rect.intersects(b, region)) return
        val t = node.text?.toString()?.takeIf { it.isNotBlank() }
            ?: node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
        if (t != null) {
            val i = android.graphics.Rect(b)
            val area = b.width().toLong() * b.height()
            val inter = if (i.intersect(region)) i.width().toLong() * i.height() else 0L
            if (area > 0 && (inter * 2 >= area || region.contains(b.centerX(), b.centerY()))) out.add(t)
        }
        for (i in 0 until node.childCount) {
            val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
            try { collectTextIn(child, region, out) } finally { child.recycle() }
        }
    }

    private fun collectText(node: AccessibilityNodeInfo, out: MutableList<String>) {
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let(out::add)
        for (i in 0 until node.childCount) {
            val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
            try { collectText(child, out) } finally { child.recycle() }
        }
    }

    fun scrollForward(): Boolean {
        val root = rootInActiveWindow ?: return false
        try {
            if (root.isScrollable && root.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return true
            val nodes = mutableListOf<AccessibilityNodeInfo>()
            collectScrollable(root, nodes)
            try {
                for (node in nodes) {
                    if (node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return true
                }
            } finally {
                nodes.forEach { try { it.recycle() } catch (_: Exception) {} }
            }
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }

        val dm = resources.displayMetrics
        val path = Path().apply {
            moveTo(dm.widthPixels * 0.5f, dm.heightPixels * 0.78f)
            lineTo(dm.widthPixels * 0.5f, dm.heightPixels * 0.30f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 80, 500)).build()
        return dispatchGesture(gesture, null, null)
    }

    private fun collectScrollable(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        if (node.isScrollable) out.add(AccessibilityNodeInfo.obtain(node))
        for (i in 0 until node.childCount) {
            val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
            try { collectScrollable(child, out) } finally { child.recycle() }
        }
    }

    companion object { @Volatile var current: ScrollAccessibilityService? = null }
    override fun onServiceConnected() { current = this }
    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }
}
