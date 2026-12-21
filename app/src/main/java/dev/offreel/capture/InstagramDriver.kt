package dev.offreel.capture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Everything offreel knows about Instagram's screen. Instagram never exposes a reel's URL in its
 * UI tree, so we press its own Share → Copy link and read the result from the clipboard.
 *
 * Tested against Instagram 455 and 458 (Android 16). When Instagram renames a view, fix it here.
 */
class InstagramDriver(private val service: AccessibilityService) {

    companion object {
        const val IG = "com.instagram.android"
        private const val TAG = "offreel.driver"

        private const val REEL_SHARE_ID = "$IG:id/direct_share_button"
        private const val REEL_AUTHOR_ID = "$IG:id/clips_author_username"
        private const val FEED_AUTHOR_ID = "$IG:id/row_feed_photo_profile_name"
        private const val FEED_SHARE_ID = "$IG:id/row_feed_button_share"
        private const val FEED_HEADER_ID = "$IG:id/row_feed_profile_header"
        private const val FEED_BUTTONS_ID = "$IG:id/row_feed_view_group_buttons"
        private const val TAB_BAR_ID = "$IG:id/tab_bar"
        private const val TOP_BAR_ID = "$IG:id/action_bar_LinearLayout"

        /** Only the share sheet has these. Never go by the label "Dismiss": suggestion cards in the feed have it too. */
        private const val SHARE_SHEET_ID = "$IG:id/direct_private_share_container_view"
        private const val SHARE_ROW_ID = "$IG:id/direct_external_reshare_row"
        private const val SHEET_BACKDROP_ID = "$IG:id/background_dimmer"

        /** Label starts; the feed's says e.g. "Send post. 234K shares. Button. Double tap to…". */
        private val SHARE_DESCRIPTION_STARTS = listOf("share", "send post", "send")
        private const val COPY_LINK = "Copy link"
        private const val COPIED = "Copied"
    }

    /** The reel or post on screen: its Share button, and the creator's name when we can see it. */
    class Target(val share: AccessibilityNodeInfo, val author: String?)

    sealed interface CopyOutcome {
        /** Instagram put the link on the clipboard. */
        data object Copied : CopyOutcome
        /** The share sheet has no Copy link (ads). */
        data object NoCopyLink : CopyOutcome
        /** The share sheet closed under us (the user pressed Back) or never opened. */
        data object SheetClosed : CopyOutcome
        /** Instagram is no longer on screen. */
        data object Lost : CopyOutcome
        data object TimedOut : CopyOutcome
    }

    // ---------- which app is on screen ----------

    /** Package of the top app window, ignoring system UI, keyboards and our own overlays. */
    fun topAppPackage(): String? {
        for (w in service.windows) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val pkg = w.root?.packageName ?: continue
            return pkg.toString()
        }
        return null
    }

    /** Instagram has a visible window (possibly under a see-through window of another app). */
    fun instagramVisible(): Boolean = igRoot() != null

    fun igRoot(): AccessibilityNodeInfo? {
        for (w in service.windows) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = w.root ?: continue
            if (r.packageName?.toString() == IG) return r
        }
        return null
    }

    // ---------- finding the reel or post ----------

    /**
     * The reel or post to save, or null. If the post filling the screen has its Share button
     * below the edge, scrolls the feed just enough to bring it into view.
     */
    suspend fun locateTarget(): Target? {
        if (shareSheetOpen(igRoot())) closeLeftoverSheet(settleMs = 0)
        findTarget()?.let { return it }
        val root = igRoot() ?: return null
        val post = mainFeedPost(root)?.takeIf { it.share == null } ?: return null
        val listTop = visibleBounds(root, TOP_BAR_ID)?.bottom ?: 0
        val distance = post.top - listTop
        if (distance < 40) return null
        Log.i(TAG, "Share button of the post on screen is below the edge; scrolling the feed by $distance px")
        if (!dragUp(distance)) return null
        // Usually that's enough. Shop posts have product tiles between the video and its buttons: nudge further.
        repeat(4) { step ->
            repeat(5) {
                delay(80)
                findTarget()?.let { return it }
            }
            if (step < 3 && !dragUp(service.resources.displayMetrics.heightPixels / 7)) return null
        }
        return null
    }

    fun findTarget(): Target? {
        val root = igRoot() ?: return null
        if (shareSheetOpen(root)) return null

        // Reels viewer (Reels tab, or a reel opened from anywhere).
        pickMostVisible(root.findAccessibilityNodeInfosByViewId(REEL_SHARE_ID))?.let { share ->
            val author = pickMostVisible(root.findAccessibilityNodeInfosByViewId(REEL_AUTHOR_ID))?.text?.toString()
            return Target(share, handle(author))
        }

        // Feed or a single post: the post that fills most of the screen.
        mainFeedPost(root)?.let { post -> return post.share?.let { Target(it, post.author) } }

        // Some other screen with a Share button on it: the one closest to the middle.
        val screenMid = service.resources.displayMetrics.heightPixels * 0.5f
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collect(root, candidates) { n ->
            val d = n.contentDescription?.toString()?.trim()?.lowercase()
            d != null && SHARE_DESCRIPTION_STARTS.any { d == it || d.startsWith("$it.") || d.startsWith("$it ") } &&
                n.isVisibleToUser && n.viewIdResourceName?.contains("tab") != true
        }
        val share = candidates.minByOrNull { abs(bounds(it).exactCenterY() - screenMid) } ?: return null
        return Target(share, null)
    }

    /** Instagram 458 shows verified creators as "name, Verified" to accessibility services; keep the handle. */
    private fun handle(name: String?): String? = name?.substringBefore(',')?.trim()?.takeIf { it.isNotEmpty() }

    /** A feed post as far as it is on screen. [share] is null while its button row is below the edge. */
    private class FeedPost(val top: Int, val bottom: Int, val share: AccessibilityNodeInfo?, val author: String?)

    /**
     * The feed is a header (creator), the photo or video, then a row of buttons, per post. Each
     * visible stretch from a header down to the next button row is one post; the tallest is the
     * one being watched. Going by the nearest Share button instead would pick the post above.
     */
    private fun mainFeedPost(root: AccessibilityNodeInfo): FeedPost? {
        fun visible(id: String) = root.findAccessibilityNodeInfosByViewId(id).filter { it.isVisibleToUser }.sortedBy { bounds(it).top }
        val headers = visible(FEED_HEADER_ID)
        val rows = visible(FEED_BUTTONS_ID)
        if (headers.isEmpty() && rows.isEmpty()) return null
        val shares = visible(FEED_SHARE_ID)
        val names = visible(FEED_AUTHOR_ID)
        val screenTop = visibleBounds(root, TOP_BAR_ID)?.bottom ?: 0
        val screenBottom = visibleBounds(root, TAB_BAR_ID)?.top ?: service.resources.displayMetrics.heightPixels

        val posts = mutableListOf<FeedPost>()
        fun add(top: Int, row: AccessibilityNodeInfo?, header: AccessibilityNodeInfo?) {
            val rowBounds = row?.let(::bounds)
            val share = rowBounds?.let { rb -> shares.firstOrNull { bounds(it).centerY() in rb.top..rb.bottom } }
            val author = header?.let(::bounds)?.let { hb -> names.firstOrNull { bounds(it).centerY() in hb.top..hb.bottom } }
            posts += FeedPost(top, minOf(rowBounds?.top ?: screenBottom, screenBottom), share, handle(author?.text?.toString()))
        }
        // The first post's header may already have scrolled off the top.
        rows.firstOrNull()?.takeIf { r -> headers.none { bounds(it).top < bounds(r).top } }?.let { add(screenTop, it, null) }
        headers.forEachIndexed { i, h ->
            val top = bounds(h).top
            val next = headers.getOrNull(i + 1)?.let { bounds(it).top } ?: Int.MAX_VALUE
            add(top, rows.firstOrNull { bounds(it).top in top until next }, h)
        }
        return posts.maxByOrNull { it.bottom - it.top }
    }

    /** Drags the feed up by [distance] px like a finger would, resting before lifting so it doesn't fling on. */
    private suspend fun dragUp(distance: Int): Boolean {
        val m = service.resources.displayMetrics
        val x = m.widthPixels * 0.4f                       // clear of our own button on either edge
        val from = m.heightPixels * 0.84f
        val to = (from - distance).coerceAtLeast(m.heightPixels * 0.06f)
        val drag = GestureDescription.StrokeDescription(Path().apply { moveTo(x, from); lineTo(x, to) }, 0, 320, true)
        val rest = drag.continueStroke(Path().apply { moveTo(x, to) }, 0, 120, false)
        return gesture(drag) && gesture(rest)
    }

    private suspend fun gesture(stroke: GestureDescription.StrokeDescription): Boolean = suspendCancellableCoroutine { cont ->
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { if (cont.isActive) cont.resume(true) }
            override fun onCancelled(g: GestureDescription?) { if (cont.isActive) cont.resume(false) }
        }
        val sent = service.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), callback, null)
        if (!sent && cont.isActive) cont.resume(false)
    }

    private fun visibleBounds(root: AccessibilityNodeInfo, id: String): Rect? =
        root.findAccessibilityNodeInfosByViewId(id).firstOrNull { it.isVisibleToUser }?.let(::bounds)

    /** For the log when no reel is found: the visible labelled views, so a changed screen can be fixed. */
    fun describeScreen(): String {
        val root = igRoot() ?: return "no Instagram window"
        val out = mutableListOf<AccessibilityNodeInfo>()
        collect(root, out) { it.isVisibleToUser && (it.contentDescription != null || it.viewIdResourceName != null) }
        return out.take(120).joinToString("\n") { n ->
            "${n.viewIdResourceName?.removePrefix("$IG:id/") ?: "-"} | ${n.contentDescription ?: ""} | ${n.text ?: ""} | ${bounds(n).toShortString()}"
        }
    }

    // ---------- Share → Copy link ----------

    /**
     * Opens the share sheet and taps Copy link, then waits until Instagram shows "Copied".
     * Instagram fetches the link from its server, which takes 0.5–10 s.
     */
    suspend fun copyLink(target: Target, onCopyClicked: () -> Unit = {}): CopyOutcome {
        val start = SystemClock.uptimeMillis()
        if (!click(target.share)) Log.w(TAG, "share click not accepted")

        // Phase 1: wait for the sheet to open and finish sliding in (a tap mid-animation is ignored).
        var sheetSeen = false
        var goneSince = 0L
        var coveredSince = 0L
        var lastBounds: Rect? = null
        var stable = 0
        var copy: AccessibilityNodeInfo? = null
        while (copy == null) {
            delay(50)
            val now = SystemClock.uptimeMillis()
            val root = igRoot()
            if (root == null) {
                // Covered by another app's window; may be brief. The service cancels if the user really left.
                if (coveredSince == 0L) coveredSince = now else if (now - coveredSince > 3_000) return CopyOutcome.Lost
                continue
            }
            coveredSince = 0
            if (shareSheetOpen(root)) { sheetSeen = true; goneSince = 0 } else {
                if (!sheetSeen && now - start > 1_500) return CopyOutcome.SheetClosed
                if (sheetSeen) {
                    if (goneSince == 0L) goneSince = now else if (now - goneSince > 300) return CopyOutcome.SheetClosed
                }
            }
            val node = findCopyLink(root)
            if (node == null) {
                if (sheetSeen && now - start > 3_500) return CopyOutcome.NoCopyLink
                continue
            }
            val b = bounds(node)
            if (b == lastBounds) stable++ else { stable = 0; lastBounds = b }
            if (stable >= 2) copy = node
        }

        // Phase 2: tap Copy link and wait for "Copied". One retry if Instagram ignored the tap.
        click(copy)
        onCopyClicked()
        val clickedAt = SystemClock.uptimeMillis()
        var retried = false
        goneSince = 0
        coveredSince = 0
        while (SystemClock.uptimeMillis() - clickedAt < 10_000) {
            delay(50)
            val now = SystemClock.uptimeMillis()
            val root = igRoot()
            if (root == null) {
                // A window popping up over Instagram right after Copy link is what clipboard-sync apps
                // do the moment something is copied, so the link is there. The caller checks.
                if (coveredSince == 0L) coveredSince = now
                else if (now - coveredSince > 150) return CopyOutcome.Copied
                continue
            }
            coveredSince = 0
            if (findByDescOrText(root, COPIED) != null) return CopyOutcome.Copied
            if (!shareSheetOpen(root)) {
                if (goneSince == 0L) goneSince = now else if (now - goneSince > 300) return CopyOutcome.SheetClosed
            } else goneSince = 0
            if (!retried && now - clickedAt > 4_000) {
                retried = true
                findCopyLink(root)?.let { Log.i(TAG, "retrying Copy link"); click(it) }
            }
        }
        return CopyOutcome.TimedOut
    }

    fun shareSheetOpen(root: AccessibilityNodeInfo?): Boolean =
        root != null && (hasId(root, SHARE_SHEET_ID) || hasId(root, SHARE_ROW_ID) || findByDesc(root, COPY_LINK) != null)

    /** Closes Instagram's share sheet if it is open. Returns true when no sheet is left open. */
    fun dismissShareSheet(): Boolean {
        val root = igRoot() ?: return false
        if (!shareSheetOpen(root)) return true
        root.findAccessibilityNodeInfosByViewId(SHEET_BACKDROP_ID).firstOrNull()?.let { click(it) }
        return false
    }

    /** Closes a sheet we left open (e.g. the user left Instagram mid-save), checking that it closed. */
    suspend fun closeLeftoverSheet(settleMs: Long = 300) {
        delay(settleMs)   // after returning to Instagram, let it finish restoring its screen
        repeat(3) {
            if (dismissShareSheet()) return
            delay(400)
        }
        if (shareSheetOpen(igRoot())) service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    }

    private fun findCopyLink(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        findByDesc(root, COPY_LINK)?.let { return it }
        // Copy link can be scrolled off the end of the share row.
        root.findAccessibilityNodeInfosByViewId(SHARE_ROW_ID).firstOrNull()
            ?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        return null
    }

    // ---------- node helpers ----------

    /** Clicks the node or, if it refuses, the nearest ancestor that accepts the click. */
    fun click(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        repeat(5) {
            val cur = n ?: return false
            if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            n = cur.parent
        }
        return false
    }

    private fun hasId(root: AccessibilityNodeInfo, id: String) = root.findAccessibilityNodeInfosByViewId(id).isNotEmpty()

    private fun bounds(n: AccessibilityNodeInfo) = Rect().also { n.getBoundsInScreen(it) }

    private fun pickMostVisible(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? =
        nodes.filter { it.isVisibleToUser }.maxByOrNull { val r = bounds(it); r.width().coerceAtLeast(0) * r.height().coerceAtLeast(0) }

    private fun findByDesc(n: AccessibilityNodeInfo, desc: String): AccessibilityNodeInfo? {
        if (n.contentDescription?.toString()?.equals(desc, ignoreCase = true) == true) return n
        for (i in 0 until n.childCount) {
            val found = n.getChild(i)?.let { findByDesc(it, desc) }
            if (found != null) return found
        }
        return null
    }

    private fun findByDescOrText(n: AccessibilityNodeInfo, s: String): AccessibilityNodeInfo? {
        if (n.contentDescription?.toString()?.equals(s, ignoreCase = true) == true ||
            n.text?.toString()?.equals(s, ignoreCase = true) == true
        ) return n
        for (i in 0 until n.childCount) {
            val found = n.getChild(i)?.let { findByDescOrText(it, s) }
            if (found != null) return found
        }
        return null
    }

    private fun collect(n: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>, match: (AccessibilityNodeInfo) -> Boolean) {
        if (match(n)) out += n
        for (i in 0 until n.childCount) n.getChild(i)?.let { collect(it, out, match) }
    }
}
