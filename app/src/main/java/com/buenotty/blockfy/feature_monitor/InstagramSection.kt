package com.buenotty.blockfy.feature_monitor

/** The parts of Instagram that can be told apart on screen. Reels share the Reels/Shorts rule; Profile is never blocked. */
enum class InstagramSection(val key: String) {
    FEED("feed"),
    REELS("reels"),
    EXPLORE("explore"),
    MESSAGES("messages"),
    PROFILE("profile");

    companion object {
        /** Sections with their own daily limit. */
        val CONFIGURABLE = listOf(FEED, EXPLORE, MESSAGES)

        fun fromKey(key: String): InstagramSection? = entries.firstOrNull { it.key == key }
    }
}
