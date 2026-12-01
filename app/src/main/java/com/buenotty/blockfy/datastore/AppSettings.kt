package com.buenotty.blockfy.datastore

import com.buenotty.blockfy.feature_preferences.repository.models.App
import com.buenotty.blockfy.feature_preferences.repository.models.Feature
import kotlinx.serialization.Serializable

@Serializable
data class AppSettings(
    val instagram: App = App(
        name = "Instagram",
        blocked = false,
        blockedStart = 0,
        blockedEnd = 1439,
        blockedTimer = 0,
        features = listOf(
            Feature(
                name = "Reels",
                enabled = true,
                startTime = 0,
                endTime = 1439,
            ),
            Feature(
                name = "Stories",
                enabled = false,
                startTime = 0,
                endTime = 1439,
            ),
            Feature(
                name = "Search",
                enabled = false,
                startTime = 0,
                endTime = 1439,
            ),
            Feature(
                name = "Comments",
                enabled = false,
                startTime = 0,
                endTime = 1439,
            )
        )
    ),
    val youtube: App = App(
        name = "YouTube",
        blocked = false,
        blockedStart = 0,
        blockedEnd = 1439,
        blockedTimer = 0,
        features = listOf(
            Feature(
                name = "Shorts",
                enabled = true,
                startTime = 0,
                endTime = 1439,
            ),
        )
    ),
    val tiktok: App = App(
        name = "TikTok",
        blocked = false,
        blockedStart = 0,
        blockedEnd = 1439,
        blockedTimer = 0,
        features = emptyList()
    ),
    val facebook: App = App(
        name = "Facebook",
        blocked = false,
        blockedStart = 0,
        blockedEnd = 1439,
        blockedTimer = 0,
        features = listOf(
            Feature(
                name = "Reels",
                enabled = true,
                startTime = 0,
                endTime = 1439,
            )
        )
    ),
    val x: App = App(
        name = "X",
        blocked = false,
        blockedStart = 0,
        blockedEnd = 1439,
        blockedTimer = 0,
        features = emptyList()
    ),
    val telegram: App = App(
        name = "Telegram",
        blocked = false,
        blockedStart = 0,
        blockedEnd = 1439,
        blockedTimer = 0,
        features = emptyList()
    ),
    val discord: App = App(
        name = "Discord",
        blocked = false,
        blockedStart = 0,
        blockedEnd = 1439,
        blockedTimer = 0,
        features = emptyList()
    ),
    val reddit: App = App(
        name = "Reddit",
        blocked = false,
        blockedStart = 0,
        blockedEnd = 1439,
        blockedTimer = 0,
        features = emptyList()
    ),
    val pinterest: App = App(
        name = "Pinterest",
        blocked = false,
        blockedStart = 0,
        blockedEnd = 1439,
        blockedTimer = 0,
        features = emptyList()
    ),
    val tumblr: App = App(
        name = "Tumblr",
        blocked = false,
        blockedStart = 0,
        blockedEnd = 1439,
        blockedTimer = 0,
        features = emptyList()
    ),
    val provocationModeEnabled: Boolean = true,
    /** Show a light trick question (and a useful suggestion) when a block fires, instead of a plain alert. */
    val funChallengesEnabled: Boolean = true,
    /** SYSTEM, LIGHT or DARK. */
    val themeMode: String = "SYSTEM",
    val strictModeEnabled: Boolean = false,
    val strictModeType: String = "MIDNIGHT",
    val strictModeLockedUntilEpoch: Long = 0L,
    val adultContentBlockerEnabled: Boolean = false,
    /**
     * Also leave the browser when a private (incognito) tab is open. Its own switch, under the adult
     * shield, so a browser that gets caught by mistake can be freed without giving up the site list.
     * On by default (private tabs are the easiest way around the shield); it only works while
     * [adultContentBlockerEnabled] is on.
     */
    val blockIncognitoEnabled: Boolean = true,
    /** Sites the user added to the adult list. Append-only: [DataStoreManager.updateSettings] never lets one go. */
    val customAdultSites: List<String> = emptyList(),
    /** Search words the user added to the adult list. Append-only, like [customAdultSites]. */
    val customAdultKeywords: List<String> = emptyList(),
    /** Epoch millis until which focus mode blocks every tracked app. Only ever grows (see [DataStoreManager.updateSettings]). */
    val focusUntilEpoch: Long = 0L,
    /** The honest check-in ("have you seen porn in these apps?") was answered. */
    val checkInDone: Boolean = false,
    /** Apps where the user said they saw porn. Append-only, like [customAdultSites]: it is the user's own commitment. */
    val seenAdultIn: List<String> = emptyList(),
    /** Hours and weekdays when the rules are enforced. Shared by every app. */
    val scheduleStart: Int = 0,
    val scheduleEnd: Int = 1439,
    /** Bits 0-6 are Sunday-Saturday. 127 means every day. */
    val scheduleWeekdays: Int = 127,
    /** The first-launch notice about what the app is and is not has been accepted. */
    val onboardingDone: Boolean = false,
    /** Accessibility was on at least once, so finding it off later means the user turned it off. */
    val accessibilityWasGranted: Boolean = false,
    /** The mandatory first-use setup (Accessibility and battery) was completed. */
    val setupDone: Boolean = false,
    /** Version code of the last release whose changelog the user saw; 0 until the first one. */
    val lastSeenVersionCode: Int = 0,
    /** The user's own reason for changing, shown when they are tempted to give up. */
    val myWhy: String = "",
    /** Concept topic route to the number of cards read in it. */
    val conceptsRead: Map<String, Int> = emptyMap()
) {
    /** Every app Blockfy can block, in the order the home screen lists them. */
    val apps: List<App> get() = listOf(instagram, youtube, tiktok, facebook, x, telegram, discord, reddit, pinterest, tumblr)

    /** True while strict mode forbids loosening any block. A midnight lock expires by itself. */
    fun isStrictLocked(nowMillis: Long = System.currentTimeMillis()): Boolean {
        if (!strictModeEnabled) return false
        return if (strictModeType == "MIDNIGHT") nowMillis < strictModeLockedUntilEpoch else true
    }
}
