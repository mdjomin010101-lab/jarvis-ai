package com.example.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

data class ScreenElement(
    val text: String,
    val isClickable: Boolean,
    val isEditable: Boolean,
    val bounds: Rect
)

data class ScreenSnapshot(
    val packageName: String,
    val elements: List<ScreenElement>,
    val capturedAtMs: Long = System.currentTimeMillis()
) {
    fun toReadableSummary(maxLines: Int = 18): String {
        if (elements.isEmpty()) {
            return "পর্দায় কোনো পাঠযোগ্য কনটেন্ট পাওয়া যায়নি ($packageName)।"
        }
        return buildString {
            append("অ্যাপ: ").append(packageName).append("\n")
            elements.take(maxLines).forEachIndexed { idx, el ->
                val tag = when {
                    el.isEditable -> "[ইনপুট]"
                    el.isClickable -> "[বাটন]"
                    else -> "[টেক্সট]"
                }
                append("${idx + 1}. $tag ${el.text}\n")
            }
        }.trim()
    }
}

class JarvisAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
        refreshSnapshot()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val now = System.currentTimeMillis()
        val pkg = event.packageName?.toString().orEmpty()

        // Update snapshot when window changes or scrolls
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            refreshSnapshot()
        }

        // Detect manual phone interaction by the user outside JARVIS's own automated actions
        val isUserGestureEvent = event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED

        if (isUserGestureEvent && now > agentActionUntilMs && autonomousTaskActive) {
            // If the user taps/scrolls inside an external app (or initiates touch interaction), pause immediately
            if (pkg != applicationContext.packageName ||
                event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START
            ) {
                _userTouchEvents.tryEmit(pkg.ifBlank { "screen" })
            }
        }
    }

    override fun onInterrupt() {
        // Service interrupted by system
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
    }

    fun refreshSnapshot(): ScreenSnapshot? {
        val root = rootInActiveWindow ?: return _screenSnapshot.value
        val pkg = root.packageName?.toString().orEmpty()
        val elements = mutableListOf<ScreenElement>()
        collectNodes(root, elements, depth = 0)
        val snap = ScreenSnapshot(
            packageName = pkg.ifBlank { "unknown" },
            elements = elements.distinctBy { "${it.text}_${it.isClickable}_${it.isEditable}" }
        )
        _screenSnapshot.value = snap
        return snap
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<ScreenElement>,
        depth: Int
    ) {
        if (node == null || depth > 14 || out.size >= 40) return
        val label = (node.text ?: node.contentDescription ?: nodeHintCompat(node))?.toString()?.trim().orEmpty()
        if (label.isNotBlank() || node.isEditable) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            out.add(
                ScreenElement(
                    text = if (label.isNotBlank()) label.take(120) else "ইনপুট বক্স",
                    isClickable = node.isClickable,
                    isEditable = node.isEditable,
                    bounds = rect
                )
            )
        }
        for (i in 0 until node.childCount) {
            collectNodes(node.getChild(i), out, depth + 1)
        }
    }

    fun performTapByText(targetText: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val targetNode = findMatchingNode(root, targetText.trim(), requireEditable = false) ?: return false
        markAgentAction(1400L)

        var current: AccessibilityNodeInfo? = targetNode
        while (current != null) {
            if (current.isClickable) {
                return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current = current.parent
        }

        // Fallback: dispatch tap gesture at center of node bounds
        val rect = Rect()
        targetNode.getBoundsInScreen(rect)
        if (!rect.isEmpty) {
            return performTapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
        }
        return false
    }

    fun performTapAt(x: Float, y: Float): Boolean {
        markAgentAction(1200L)
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        var dispatched = false
        mainHandler.post {
            dispatched = dispatchGesture(gesture, null, null)
        }
        return true
    }

    fun performTypeText(text: String, fieldHint: String? = null): Boolean {
        val root = rootInActiveWindow ?: return false
        val editNode = if (!fieldHint.isNullOrBlank()) {
            findMatchingNode(root, fieldHint.trim(), requireEditable = true)
        } else {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
                ?: findFirstEditableNode(root)
        } ?: return false

        markAgentAction(1500L)
        editNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        editNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return editNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun pressBackButton(): Boolean {
        markAgentAction(1000L)
        return performGlobalAction(GLOBAL_ACTION_BACK)
    }

    fun pressHomeButton(): Boolean {
        markAgentAction(1000L)
        return performGlobalAction(GLOBAL_ACTION_HOME)
    }

    fun captureScreenDigest(): String {
        val snap = refreshSnapshot() ?: return ""
        return snap.packageName + "|" + snap.elements.take(12).joinToString(";") { it.text }
    }

    fun performScrollForward(): Boolean {
        val root = rootInActiveWindow ?: return false
        markAgentAction(1400L)
        val scrollable = findFirstScrollableNode(root)
        if (scrollable != null && scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
            return true
        }
        val dm = resources.displayMetrics
        val x = dm.widthPixels * 0.5f
        val startY = dm.heightPixels * 0.72f
        val endY = dm.heightPixels * 0.28f
        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 260L))
            .build()
        mainHandler.post { dispatchGesture(gesture, null, null) }
        return true
    }

    fun findFuzzyMatchingLabel(targetQuery: String, requireEditable: Boolean = false): String? {
        val snap = refreshSnapshot() ?: return null
        val tokens = targetQuery.lowercase()
            .split(Regex("[\\s,.;:?!()\\[\\]{}\"'/\\\\]+"))
            .map { it.trim() }
            .filter { it.length >= 2 }
        if (tokens.isEmpty()) return null
        return snap.elements
            .asSequence()
            .filter { !requireEditable || it.isEditable }
            .map { el ->
                val lower = el.text.lowercase()
                val score = tokens.count { lower.contains(it) } + if (el.isClickable) 1 else 0
                el to score
            }
            .filter { it.second >= 2 || (tokens.size == 1 && it.first.text.lowercase().contains(tokens.first())) }
            .maxByOrNull { it.second }
            ?.first
            ?.text
    }

    private fun findFirstScrollableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isScrollable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val found = findFirstScrollableNode(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private fun findMatchingNode(
        node: AccessibilityNodeInfo?,
        query: String,
        requireEditable: Boolean
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        val text = (node.text ?: node.contentDescription ?: nodeHintCompat(node))?.toString().orEmpty()
        val matchesText = text.contains(query, ignoreCase = true)
        if (matchesText && (!requireEditable || node.isEditable)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val found = findMatchingNode(node.getChild(i), query, requireEditable)
            if (found != null) return found
        }
        return null
    }

    private fun nodeHintCompat(node: AccessibilityNodeInfo): CharSequence? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText else null
    }

    private fun findFirstEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditableNode(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    companion object {
        @Volatile
        var instance: JarvisAccessibilityService? = null
            private set

        @Volatile
        var autonomousTaskActive: Boolean = false

        @Volatile
        private var agentActionUntilMs: Long = 0L

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _screenSnapshot = MutableStateFlow<ScreenSnapshot?>(null)
        val screenSnapshot: StateFlow<ScreenSnapshot?> = _screenSnapshot.asStateFlow()

        private val _userTouchEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
        val userTouchEvents: SharedFlow<String> = _userTouchEvents.asSharedFlow()

        fun markAgentAction(durationMs: Long = 1200L) {
            agentActionUntilMs = System.currentTimeMillis() + durationMs
        }
    }
}
