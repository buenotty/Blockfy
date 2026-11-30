package com.buenotty.blockfy.feature_monitor

object TrackedPackages {
    const val INSTAGRAM = "com.instagram.android"
    const val YOUTUBE = "com.google.android.youtube"
    const val TIKTOK = "com.zhiliaoapp.musically"
    const val FACEBOOK = "com.facebook.katana"
    const val X = "com.twitter.android"

    /** Official Telegram, its direct-download build, Telegram X and the Plus fork. */
    val TELEGRAM = listOf(
        "org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram", "org.telegram.plus"
    )

    val DISCORD = listOf("com.discord")
    val REDDIT = listOf(
        "com.reddit.frontpage", "com.rubenmayayo.reddit", "free.reddit.news", "com.laurencedawson.reddit_sync"
    )
    val PINTEREST = listOf("com.pinterest")
    val TUMBLR = listOf("com.tumblr")

    /** Apps that can only be limited as a whole (no Reels/Shorts screen), counted in [com.buenotty.blockfy.datastore.DailyUsage.otherTotalSeconds]. */
    val EXTRA_WHOLE_APPS = setOf("Discord", "Reddit", "Pinterest", "Tumblr")

    val ALL: Map<String, String> = mapOf(
        INSTAGRAM to "Instagram",
        YOUTUBE to "YouTube",
        TIKTOK to "TikTok",
        FACEBOOK to "Facebook",
        X to "X"
    ) + TELEGRAM.associateWith { "Telegram" } + DISCORD.associateWith { "Discord" } +
        REDDIT.associateWith { "Reddit" } + PINTEREST.associateWith { "Pinterest" } + TUMBLR.associateWith { "Tumblr" }

    fun displayName(packageName: String): String? = ALL[packageName]

    fun isTracked(packageName: String): Boolean = ALL.containsKey(packageName)
}
