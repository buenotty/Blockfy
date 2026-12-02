package com.buenotty.blockfy.feature_accessibility

import com.buenotty.blockfy.feature_monitor.InstagramSection

/** What was seen on the Instagram screen; [InstagramSectionDetector.classify] turns it into one section. */
data class InstagramSignals(
    val reelsVisible: Boolean = false,
    val selectedTab: InstagramSection? = null,
    val hasBottomTabBar: Boolean = false,
    val hasDirectMarkers: Boolean = false,
    val hasProfileMarkers: Boolean = false,
    val hasExploreMarkers: Boolean = false,
    val hasFeedMarkers: Boolean = false,
    val hasStoryMarkers: Boolean = false
)
