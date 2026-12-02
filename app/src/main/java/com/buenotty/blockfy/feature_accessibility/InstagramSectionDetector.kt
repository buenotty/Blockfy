package com.buenotty.blockfy.feature_accessibility

import android.view.accessibility.AccessibilityNodeInfo
import com.buenotty.blockfy.feature_monitor.InstagramSection
import java.util.Locale

/**
 * Tells which part of Instagram is on screen from the view ids and tab labels the app exposes.
 * Instagram changes these ids between releases, so every signal has a fallback and an unknown
 * screen gives null (nothing is blocked on a guess).
 */
object InstagramSectionDetector {
    const val CLIPS_TAB_ID = "com.instagram.android:id/clips_tab"
    const val DIRECT_TAB_ID = "com.instagram.android:id/direct_tab"
    const val FEED_TAB_ID = "com.instagram.android:id/feed_tab"
    const val PROFILE_TAB_ID = "com.instagram.android:id/profile_tab"
    const val SEARCH_TAB_ID = "com.instagram.android:id/search_tab"
    const val TAB_BAR_ID = "com.instagram.android:id/tab_bar"
    private const val MAX_SCAN_NODES = 250

    val INBOX_BUTTON_IDS = listOf(
        "com.instagram.android:id/action_bar_inbox_button",
        "com.instagram.android:id/inbox_button",
        "com.instagram.android:id/direct_inbox_button"
    )
    private val DIRECT_EXACT_IDS = listOf(
        "com.instagram.android:id/inbox_refreshable_thread_list_recyclerview",
        "com.instagram.android:id/direct_inbox_null_state",
        "com.instagram.android:id/thread_list"
    )
    private val PROFILE_EXACT_IDS = listOf(
        "com.instagram.android:id/profile_header_container",
        "com.instagram.android:id/row_profile_header",
        "com.instagram.android:id/profile_tab_layout"
    )
    private val EXPLORE_EXACT_IDS = listOf(
        "com.instagram.android:id/explore_grid",
        "com.instagram.android:id/discovery_grid",
        "com.instagram.android:id/search_results_recyclerview"
    )
    private val FEED_EXACT_IDS = listOf(
        "com.instagram.android:id/title_logo",
        "com.instagram.android:id/reel_tray_container",
        "com.instagram.android:id/tray_recycler_view"
    )
    private val STORY_EXACT_IDS = listOf(
        "com.instagram.android:id/reel_viewer_root",
        "com.instagram.android:id/reel_viewer_image_view",
        "com.instagram.android:id/reel_viewer_texture_view"
    )
    private val DIRECT_FRAGMENTS = listOf("direct_inbox", "direct_thread", "row_thread_composer", "thread_list")
    private val PROFILE_FRAGMENTS = listOf("profile_header", "saved_collection", "menu_settings")
    private val EXPLORE_FRAGMENTS = listOf("explore_grid", "discovery_grid")
    private val FEED_FRAGMENTS = listOf("reel_tray", "tray_recycler")
    private val STORY_FRAGMENTS = listOf("reel_viewer_")

    private val TAB_IDS = listOf(
        CLIPS_TAB_ID to InstagramSection.REELS,
        DIRECT_TAB_ID to InstagramSection.MESSAGES,
        PROFILE_TAB_ID to InstagramSection.PROFILE,
        SEARCH_TAB_ID to InstagramSection.EXPLORE,
        FEED_TAB_ID to InstagramSection.FEED
    )

    private data class TabBarState(val hasBottomTabBar: Boolean, val selectedTab: InstagramSection?)

    private class FragmentHits {
        var direct = false
        var profile = false
        var explore = false
        var feed = false
        var story = false
    }

    /** Pure decision from the signals; the order matters because Reels and Direct overlay the tab bar. */
    fun classify(signals: InstagramSignals): InstagramSection? {
        if (signals.reelsVisible || signals.selectedTab == InstagramSection.REELS) return InstagramSection.REELS
        if (signals.hasDirectMarkers || signals.selectedTab == InstagramSection.MESSAGES) return InstagramSection.MESSAGES
        if (signals.hasProfileMarkers || signals.selectedTab == InstagramSection.PROFILE) return InstagramSection.PROFILE
        if (signals.hasExploreMarkers || signals.selectedTab == InstagramSection.EXPLORE) return InstagramSection.EXPLORE
        if (signals.hasStoryMarkers) return InstagramSection.FEED
        if (signals.selectedTab == InstagramSection.FEED || (signals.hasBottomTabBar && signals.hasFeedMarkers)) {
            return InstagramSection.FEED
        }
        return null
    }

    /**
     * @param reelsVisible the Reels detector already saw a Reels screen
     * @param deepScan walk the view tree for id fragments too; costs more, so the service does it every couple of seconds
     */
    fun detect(root: AccessibilityNodeInfo, reelsVisible: Boolean, deepScan: Boolean): InstagramSection? {
        if (reelsVisible) return InstagramSection.REELS
        val tabBar = readTabBarState(root)
        var direct = DIRECT_EXACT_IDS.any { hasVisibleId(root, it) }
        var profile = PROFILE_EXACT_IDS.any { hasVisibleId(root, it) }
        var explore = EXPLORE_EXACT_IDS.any { hasVisibleId(root, it) }
        var feed = FEED_EXACT_IDS.any { hasVisibleId(root, it) }
        var story = STORY_EXACT_IDS.any { hasVisibleId(root, it) }
        if (deepScan && !direct && !profile && !explore && tabBar.selectedTab == null) {
            val hits = scanFragments(root, intArrayOf(MAX_SCAN_NODES), FragmentHits())
            direct = direct || hits.direct
            profile = profile || hits.profile
            explore = explore || hits.explore
            feed = feed || hits.feed
            story = story || hits.story
        }
        return classify(
            InstagramSignals(
                reelsVisible = false,
                selectedTab = tabBar.selectedTab,
                hasBottomTabBar = tabBar.hasBottomTabBar,
                hasDirectMarkers = direct,
                hasProfileMarkers = profile,
                hasExploreMarkers = explore,
                hasFeedMarkers = feed,
                hasStoryMarkers = story
            )
        )
    }

    /** The first node that opens one of [targets], so a blocked section can be left for an allowed one. */
    fun findRedirectNode(root: AccessibilityNodeInfo, targets: List<InstagramSection>): AccessibilityNodeInfo? {
        for (target in targets) findNavigationNode(root, target)?.let { return it }
        return null
    }

    /** Maps a tab's content description to a section, in English and Portuguese. */
    fun matchSectionLabel(label: CharSequence?): InstagramSection? {
        val text = label?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (text.isEmpty()) return null
        return when {
            text == "reels" -> InstagramSection.REELS
            text in setOf("home", "início", "inicio", "página inicial", "pagina inicial") -> InstagramSection.FEED
            listOf("search", "explore", "pesquisar", "explorar").any { text.contains(it) } -> InstagramSection.EXPLORE
            text in setOf("direct", "messages", "mensagens") ||
                listOf("unread message", "mensagem não lida", "mensagens não lidas").any { text.contains(it) } -> InstagramSection.MESSAGES
            text == "profile" || text == "perfil" -> InstagramSection.PROFILE
            else -> null
        }
    }

    private fun findNavigationNode(root: AccessibilityNodeInfo, section: InstagramSection): AccessibilityNodeInfo? {
        val ids = when (section) {
            InstagramSection.MESSAGES -> listOf(DIRECT_TAB_ID) + INBOX_BUTTON_IDS
            InstagramSection.PROFILE -> listOf(PROFILE_TAB_ID)
            InstagramSection.FEED -> listOf(FEED_TAB_ID)
            InstagramSection.EXPLORE -> listOf(SEARCH_TAB_ID)
            InstagramSection.REELS -> listOf(CLIPS_TAB_ID)
        }
        for (id in ids) findClickableVisibleById(root, id)?.let { return it }
        return findClickableByLabel(root, section, intArrayOf(MAX_SCAN_NODES))
    }

    private fun findClickableVisibleById(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? {
        val nodes = try { root.findAccessibilityNodeInfosByViewId(id) } catch (e: Exception) { null } ?: return null
        var found: AccessibilityNodeInfo? = null
        for (node in nodes) {
            if (found == null && node.isVisibleToUser && !node.isSelected) found = node else node.recycle()
        }
        return found
    }

    private fun findClickableByLabel(node: AccessibilityNodeInfo, section: InstagramSection, budget: IntArray): AccessibilityNodeInfo? {
        if (budget[0] <= 0) return null
        budget[0]--
        if (node.isVisibleToUser && node.isClickable && !node.isSelected && matchSectionLabel(node.contentDescription) == section) {
            return AccessibilityNodeInfo.obtain(node)
        }
        for (i in 0 until node.childCount) {
            if (budget[0] <= 0) break
            val child = node.getChild(i) ?: continue
            try {
                findClickableByLabel(child, section, budget)?.let { return it }
            } finally {
                child.recycle()
            }
        }
        return null
    }

    private fun hasVisibleId(root: AccessibilityNodeInfo, id: String): Boolean {
        return try {
            val nodes = root.findAccessibilityNodeInfosByViewId(id) ?: return false
            val visible = nodes.any { it.isVisibleToUser }
            nodes.forEach { it.recycle() }
            visible
        } catch (e: Exception) {
            false
        }
    }

    private fun readTabBarState(root: AccessibilityNodeInfo): TabBarState {
        var hasBar = hasVisibleId(root, TAB_BAR_ID)
        var selected: InstagramSection? = null
        for ((id, section) in TAB_IDS) {
            var visible = false
            var isSelected = false
            try {
                val nodes = root.findAccessibilityNodeInfosByViewId(id)
                if (nodes != null) {
                    for (node in nodes) {
                        if (node.isVisibleToUser) {
                            visible = true
                            if (node.isSelected) isSelected = true
                        }
                        node.recycle()
                    }
                }
            } catch (e: Exception) {
                // An id that cannot be read counts as absent.
            }
            if (visible) hasBar = true
            if (visible && isSelected && selected == null) selected = section
        }
        if (selected == null) {
            readSelectedFromTabBarChildren(root)?.let {
                selected = it
                hasBar = true
            }
        }
        return TabBarState(hasBar, selected)
    }

    private fun readSelectedFromTabBarChildren(root: AccessibilityNodeInfo): InstagramSection? {
        try {
            val bars = root.findAccessibilityNodeInfosByViewId(TAB_BAR_ID) ?: return null
            var result: InstagramSection? = null
            for (bar in bars) {
                if (result == null && bar.isVisibleToUser) {
                    for (i in 0 until bar.childCount) {
                        val child = bar.getChild(i) ?: continue
                        if (result == null && child.isVisibleToUser && child.isSelected) {
                            result = matchSectionLabel(child.contentDescription ?: child.text)
                        }
                        child.recycle()
                    }
                }
                bar.recycle()
            }
            return result
        } catch (e: Exception) {
            return null
        }
    }

    private fun scanFragments(node: AccessibilityNodeInfo, budget: IntArray, hits: FragmentHits): FragmentHits {
        if (budget[0] <= 0) return hits
        budget[0]--
        val id = if (node.isVisibleToUser) node.viewIdResourceName else null
        if (id != null) {
            if (!hits.direct && DIRECT_FRAGMENTS.any { id.contains(it) }) hits.direct = true
            if (!hits.profile && PROFILE_FRAGMENTS.any { id.contains(it) }) hits.profile = true
            if (!hits.explore && EXPLORE_FRAGMENTS.any { id.contains(it) }) hits.explore = true
            if (!hits.feed && FEED_FRAGMENTS.any { id.contains(it) }) hits.feed = true
            if (!hits.story && STORY_FRAGMENTS.any { id.contains(it) }) hits.story = true
        }
        for (i in 0 until node.childCount) {
            if (budget[0] <= 0) break
            val child = node.getChild(i) ?: continue
            try {
                scanFragments(child, budget, hits)
            } finally {
                child.recycle()
            }
        }
        return hits
    }
}
