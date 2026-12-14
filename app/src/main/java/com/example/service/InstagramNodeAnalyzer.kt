package com.example.service

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.engine.InstagramScreenContext

data class NodeAnalysisResult(
    val context: InstagramScreenContext,
    val reelSignature: String? = null,
    val hasScrollableReelPager: Boolean = false,
)

/**
 * Inspects Instagram's live AccessibilityNodeInfo hierarchy locally on-device.
 * No text or content is ever stored or transmitted.
 */
object InstagramNodeAnalyzer {

    private const val INSTAGRAM_PACKAGE = "com.instagram.android"
    private const val MAX_TRAVERSAL_NODES = 180

    private val reelViewIdKeywords = listOf(
        "clips_viewer",
        "clips_video",
        "clips_media",
        "clips_author",
        "clips_ufi",
        "clips_like",
        "clips_comment",
        "reel_viewer",
    )

    private val dmChatViewIdKeywords = listOf(
        "row_thread_composer",
        "direct_thread",
        "direct_inbox",
        "message_list",
        "thread_fragment",
        "direct_private_share",
    )

    private val dmReelInlineReplyKeywords = listOf(
        "direct_reply",
        "reply_in_chat",
        "clips_direct",
        "send_message_to",
    )

    fun analyze(
        rootNode: AccessibilityNodeInfo?,
        packageName: CharSequence?,
        wasRecentlyInDmChat: Boolean,
    ): NodeAnalysisResult {
        if (rootNode == null || packageName?.toString() != INSTAGRAM_PACKAGE) {
            return NodeAnalysisResult(InstagramScreenContext.OUTSIDE_INSTAGRAM)
        }

        var hasReelPlayer = false
        var hasClipsTabSelected = false
        var hasDmChatChrome = false
        var hasDmReelReply = false
        var hasScrollablePager = false
        var reelAuthorOrCaptionSig: String? = null

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(rootNode)
        var visited = 0

        while (queue.isNotEmpty() && visited < MAX_TRAVERSAL_NODES) {
            val node = queue.removeFirst()
            visited++

            val viewId = node.viewIdResourceName?.lowercase().orEmpty()
            val className = node.className?.toString()?.lowercase().orEmpty()
            val contentDesc = node.contentDescription?.toString()?.lowercase().orEmpty()
            val text = node.text?.toString()?.trim().orEmpty()

            if (reelViewIdKeywords.any { viewId.contains(it) }) {
                hasReelPlayer = true
            }

            if (viewId.contains("clips_tab") && node.isSelected) {
                hasClipsTabSelected = true
                hasReelPlayer = true
            }

            if (dmChatViewIdKeywords.any { viewId.contains(it) }) {
                hasDmChatChrome = true
            }

            if (dmReelInlineReplyKeywords.any { viewId.contains(it) || contentDesc.contains(it) }) {
                hasDmReelReply = true
            }

            if (
                hasReelPlayer &&
                node.isScrollable &&
                (className.contains("viewpager") ||
                    className.contains("recyclerview") ||
                    viewId.contains("pager"))
            ) {
                hasScrollablePager = true
            }

            if (
                reelAuthorOrCaptionSig == null &&
                (viewId.contains("clips_author") || viewId.contains("username")) &&
                text.isNotEmpty()
            ) {
                reelAuthorOrCaptionSig = text
            }

            val childCount = node.childCount
            for (i in 0 until childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }

        val resolvedContext = when {
            hasReelPlayer && hasClipsTabSelected -> InstagramScreenContext.NON_DM_REEL
            hasReelPlayer && (hasDmReelReply || wasRecentlyInDmChat) -> InstagramScreenContext.DM_REEL
            hasReelPlayer -> InstagramScreenContext.NON_DM_REEL
            hasDmChatChrome -> InstagramScreenContext.DIRECT_CHAT
            else -> InstagramScreenContext.INSTAGRAM_FEED_OR_OTHER
        }

        return NodeAnalysisResult(
            context = resolvedContext,
            reelSignature = reelAuthorOrCaptionSig,
            hasScrollableReelPager = hasScrollablePager,
        )
    }

    fun isSignificantScrollEvent(event: AccessibilityEvent): Boolean {
        if (event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED) return false
        val className = event.className?.toString()?.lowercase().orEmpty()
        val isPagerOrList = className.contains("viewpager") ||
            className.contains("recyclerview") ||
            className.contains("scrollview")
        if (!isPagerOrList) return false

        val indexChanged = event.fromIndex >= 0 &&
            event.toIndex >= 0 &&
            event.fromIndex != event.toIndex
        val deltaY = kotlin.math.abs(event.scrollDeltaY)
        val scrolledY = event.scrollY > 0
        return indexChanged || deltaY > 40 || scrolledY
    }

    fun findInstagramHomeFeedTab(rootNode: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (rootNode == null) return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(rootNode)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_TRAVERSAL_NODES) {
            val node = queue.removeFirst()
            visited++
            val viewId = node.viewIdResourceName?.lowercase().orEmpty()
            val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
            if (viewId.contains("feed_tab") || (desc == "home" && node.isClickable)) {
                return node
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }
}
