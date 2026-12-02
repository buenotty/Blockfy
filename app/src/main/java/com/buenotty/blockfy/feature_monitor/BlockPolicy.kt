package com.buenotty.blockfy.feature_monitor

import com.buenotty.blockfy.datastore.AppSettings
import com.buenotty.blockfy.datastore.DailyUsage
import com.buenotty.blockfy.feature_preferences.repository.models.App
import java.util.Calendar
import java.util.TimeZone

enum class BlockReason {
    NONE,
    SCHEDULE,
    DAILY_LIMIT,
    TOTAL_LIMIT,

    /** A session limit was reached and its break is still running. */
    BREAK,

    /** Focus mode is running: every tracked app is blocked. */
    FOCUS,

    /** The longest allowed stay in the app was reached. */
    SESSION_LIMIT,

    /** The app was opened more times today than allowed. */
    OPENS_LIMIT
}

data class BlockVerdict(
    val reason: BlockReason,
    val appName: String,
    val packageName: String,
    /** True when the whole app is blocked, false when only Reels/Shorts are. */
    val wholeApp: Boolean = false,
    /** The Instagram section that is blocked, when the block is about one section rather than the whole app. */
    val blockedSection: InstagramSection? = null
) {
    val shouldBlock: Boolean get() = reason != BlockReason.NONE
}

/**
 * The rules, in one place:
 *
 *  1. The app's master switch must be on.
 *  2. The moment must be inside the global schedule (hours and weekdays, shared by every app).
 *  3. The whole-app rule, if on, either blocks the app (limit 0) or allows N minutes a day of
 *     total use.
 *  4. The Reels/Shorts rule, if on and a short-video screen is showing, either blocks it
 *     (limit 0) or allows N minutes a day of short-video use.
 *
 * The two rules are independent, so "one hour of Instagram, but only 15 minutes of Reels" is
 * simply a whole-app limit of 60 plus a Reels limit of 15.
 */
object BlockPolicy {

    /** How many times a day the user can argue past a limit. */
    const val EXCEPTIONS_PER_DAY = 2

    fun currentMinuteOfDay(nowMillis: Long = System.currentTimeMillis(), timeZone: TimeZone = TimeZone.getDefault()): Int {
        val calendar = Calendar.getInstance(timeZone)
        calendar.timeInMillis = nowMillis
        return calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
    }

    fun isActiveWeekday(mask: Int, nowMillis: Long = System.currentTimeMillis(), timeZone: TimeZone = TimeZone.getDefault()): Boolean {
        val calendar = Calendar.getInstance(timeZone)
        calendar.timeInMillis = nowMillis
        val bit = 1 shl (calendar.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY)
        return mask and bit != 0
    }

    fun isWithinInterval(start: Int, end: Int, minute: Int): Boolean {
        return if (start <= end) {
            minute in start..end
        } else {
            minute >= start || minute <= end
        }
    }

    /**
     * Whether a schedule covers [minute] of weekday [dayIndex] (0 = Sunday). A window that
     * crosses midnight (22:00-06:00) belongs to the weekday it starts on, so the 02:00 part of a
     * Friday night window still counts as Friday.
     */
    fun scheduleCovers(start: Int, end: Int, weekdays: Int, dayIndex: Int, minute: Int): Boolean {
        if (!isWithinInterval(start, end, minute)) return false
        val crossesMidnight = start > end
        val windowDay = if (crossesMidnight && minute <= end) (dayIndex + 6) % 7 else dayIndex
        return weekdays and (1 shl windowDay) != 0
    }

    /**
     * When today's schedule window opened. The phone's own usage time only counts from here, so
     * use before the window never counts against the user the moment it opens.
     */
    fun scheduleWindowStartMillis(
        settings: AppSettings,
        nowMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long {
        val zone = timeZone.toZoneId()
        val now = java.time.Instant.ofEpochMilli(nowMillis).atZone(zone)
        val midnight = now.toLocalDate().atStartOfDay(zone)
        if (settings.scheduleStart <= 0 && settings.scheduleEnd >= 1439) return midnight.toInstant().toEpochMilli()
        val minuteNow = now.hour * 60 + now.minute
        val startedYesterday = settings.scheduleStart > settings.scheduleEnd && minuteNow <= settings.scheduleEnd
        val startDay = if (startedYesterday) now.toLocalDate().minusDays(1) else now.toLocalDate()
        return startDay.atStartOfDay(zone).plusMinutes(settings.scheduleStart.toLong()).toInstant().toEpochMilli()
    }

    fun isScheduleActive(
        settings: AppSettings,
        nowMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Boolean {
        val calendar = Calendar.getInstance(timeZone)
        calendar.timeInMillis = nowMillis
        val minute = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        val day = calendar.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY
        return scheduleCovers(settings.scheduleStart, settings.scheduleEnd, settings.scheduleWeekdays, day, minute)
    }

    /** True when [new] stops covering any minute of the week that [old] covered. */
    fun isScheduleLoosening(old: AppSettings, new: AppSettings): Boolean {
        for (day in 0 until 7) {
            for (minute in 0 until 1440) {
                val before = scheduleCovers(old.scheduleStart, old.scheduleEnd, old.scheduleWeekdays, day, minute)
                val after = scheduleCovers(new.scheduleStart, new.scheduleEnd, new.scheduleWeekdays, day, minute)
                if (before && !after) return true
            }
        }
        return false
    }

    fun isFocusActive(settings: AppSettings, nowMillis: Long = System.currentTimeMillis()): Boolean =
        nowMillis < settings.focusUntilEpoch

    fun isWholeAppOnly(appName: String): Boolean =
        appName == "TikTok" || appName == "X" || appName == "Telegram" || appName in TrackedPackages.EXTRA_WHOLE_APPS

    /** TikTok, X, Telegram, Discord, Reddit, Pinterest and Tumblr can only be limited as a whole, so for them this rule is always on. */
    fun wholeRuleOn(app: App): Boolean = isWholeAppOnly(app.name) || app.wholeApp

    fun shortsRuleOn(app: App): Boolean = !isWholeAppOnly(app.name) && app.shortsRuleOn

    /** Session and opens limits work for every app, alone or next to the whole-app and Reels/Shorts rules. */
    fun extraRulesOn(app: App): Boolean = app.sessionLimitMinutes > 0 || app.opensDailyLimit > 0

    /** True when any rule at all is on for [app], so the service must listen to it. */
    fun anyRuleOn(app: App): Boolean = wholeRuleOn(app) || shortsRuleOn(app) || anySectionRuleOn(app) || extraRulesOn(app)

    /** Only Instagram can be limited section by section. */
    fun supportsPartialSections(appName: String): Boolean = appName == "Instagram"

    fun anySectionRuleOn(app: App): Boolean = supportsPartialSections(app.name) && app.sectionRules.isNotEmpty()

    /** Reels follow the Reels/Shorts rule, Feed, Explore and Messages have their own, Profile has none. */
    fun sectionRuleOn(app: App, section: InstagramSection): Boolean = when (section) {
        InstagramSection.REELS -> shortsRuleOn(app)
        InstagramSection.PROFILE -> false
        else -> supportsPartialSections(app.name) && app.sectionRules.containsKey(section.key)
    }

    fun sectionLimitMinutes(app: App, section: InstagramSection): Int = when (section) {
        InstagramSection.REELS -> app.dailyLimitMinutes
        InstagramSection.PROFILE -> 0
        else -> app.sectionRules[section.key] ?: 0
    }

    fun sectionSeconds(usage: DailyUsage, section: InstagramSection): Long = when (section) {
        InstagramSection.REELS -> usage.instagramSeconds
        InstagramSection.PROFILE -> 0L
        else -> usage.instagramSectionSeconds[section.key] ?: 0L
    }

    /** True when [section] can be used right now under [app]'s rules, so a blocked section can be left for it. */
    fun isSectionCurrentlyAllowed(section: InstagramSection, app: App, usage: DailyUsage, viaBrowser: Boolean = false): Boolean {
        if (!app.blocked || section == InstagramSection.PROFILE || !sectionRuleOn(app, section)) return true
        val allowed = usage.bonusSeconds(app.name, viaBrowser) + sectionLimitMinutes(app, section) * 60L
        return allowed > 0L && sectionSeconds(usage, section) < allowed
    }

    /** Sections to move the user to, in order of preference, skipping [blocked] and any that are blocked too. */
    fun preferredRedirectTargets(app: App, usage: DailyUsage, blocked: InstagramSection? = null, viaBrowser: Boolean = false): List<InstagramSection> =
        listOf(InstagramSection.FEED, InstagramSection.MESSAGES, InstagramSection.PROFILE, InstagramSection.EXPLORE)
            .filter { it != blocked && isSectionCurrentlyAllowed(it, app, usage, viaBrowser) }

    private fun limitLoosened(oldLimit: Int, newLimit: Int): Boolean = when {
        oldLimit <= 0 -> newLimit > 0
        else -> newLimit > oldLimit
    }

    /** For the extra limits, 0 means "off", so switching one off is the loosest change. */
    private fun extraLimitLoosened(oldLimit: Int, newLimit: Int): Boolean =
        oldLimit > 0 && (newLimit <= 0 || newLimit > oldLimit)

    /**
     * True when [new] lets the user use the app in some situation where [old] would have blocked
     * it: the master switch goes off, a rule is dropped, or a limit grows. Hours and weekdays are
     * global and checked with [isScheduleLoosening]. Strict mode forbids all of these, and the
     * editor asks for a pause before accepting them.
     */
    fun isLoosening(old: App, new: App): Boolean {
        if (!old.blocked) return false
        if (!new.blocked) return true
        if (wholeRuleOn(old)) {
            if (!wholeRuleOn(new)) return true
            if (limitLoosened(old.appTotalDailyLimitMinutes, new.appTotalDailyLimitMinutes)) return true
        }
        if (shortsRuleOn(old)) {
            if (!shortsRuleOn(new)) return true
            if (limitLoosened(old.dailyLimitMinutes, new.dailyLimitMinutes)) return true
        }
        if (supportsPartialSections(old.name)) {
            for (section in InstagramSection.CONFIGURABLE) {
                if (sectionRuleOn(old, section) &&
                    (!sectionRuleOn(new, section) || limitLoosened(sectionLimitMinutes(old, section), sectionLimitMinutes(new, section)))
                ) return true
            }
        }
        if (extraLimitLoosened(old.sessionLimitMinutes, new.sessionLimitMinutes)) return true
        if (old.sessionLimitMinutes > 0 && new.sessionBreakMinutes < old.sessionBreakMinutes) return true
        if (extraLimitLoosened(old.opensDailyLimit, new.opensDailyLimit)) return true
        return false
    }

    /** Master switch on and the whole-app rule at zero minutes: the app cannot be opened at all. */
    fun blockWholeApp(app: App): App = app.copy(blocked = true, wholeApp = true, appTotalDailyLimitMinutes = 0)

    /**
     * The honest check-in: the apps the user named are remembered as places they saw porn and
     * are blocked as a whole. Names that are not tracked apps are ignored.
     */
    fun applyCheckIn(settings: AppSettings, apps: List<String>): AppSettings {
        val picked = apps.filter { name -> settings.apps.any { it.name == name } }.distinct()
        fun App.maybeBlocked() = if (name in picked) blockWholeApp(this) else this
        return settings.copy(
            instagram = settings.instagram.maybeBlocked(),
            youtube = settings.youtube.maybeBlocked(),
            tiktok = settings.tiktok.maybeBlocked(),
            facebook = settings.facebook.maybeBlocked(),
            x = settings.x.maybeBlocked(),
            telegram = settings.telegram.maybeBlocked(),
            discord = settings.discord.maybeBlocked(),
            reddit = settings.reddit.maybeBlocked(),
            pinterest = settings.pinterest.maybeBlocked(),
            tumblr = settings.tumblr.maybeBlocked(),
            checkInDone = true,
            seenAdultIn = (settings.seenAdultIn + picked).distinct()
        )
    }

    /** True when at least one app rule or the adult shield is on. */
    fun hasAnyProtection(settings: AppSettings): Boolean {
        return settings.adultContentBlockerEnabled ||
            settings.apps.any { it.blocked && anyRuleOn(it) }
    }

    /** True when [new] circumvents [old] in any way: a looser app rule, a narrower schedule or the shield off. */
    /**
     * Whether a settings change breaks the clean day. Setting up for the first time (nothing was
     * protected yet) is never a slip, even if it narrows the default all-day schedule.
     */
    fun breaksCleanDay(old: AppSettings, new: AppSettings): Boolean =
        hasAnyProtection(old) && isSettingsLoosening(old, new)

    fun isSettingsLoosening(old: AppSettings, new: AppSettings): Boolean {
        val pairs = old.apps.zip(new.apps)
        return pairs.any { (before, after) -> isLoosening(before, after) } ||
            isScheduleLoosening(old, new) ||
            (old.adultContentBlockerEnabled && !new.adultContentBlockerEnabled)
    }

    /**
     * @param shortsVisible whether a Reels/Shorts screen is on display right now. It only
     * matters for the Reels/Shorts rule; the whole-app rule ignores it.
     */
    fun evaluate(
        packageName: String,
        settings: AppSettings,
        usage: DailyUsage,
        nowMillis: Long = System.currentTimeMillis(),
        shortsVisible: Boolean = true,
        timeZone: TimeZone = TimeZone.getDefault(),
        /** Seconds of the running stay in the app, for the session limit. */
        sessionSeconds: Long = 0L,
        /** The user is on the app's website in a browser; [packageName] is then the browser. */
        viaBrowser: Boolean = false,
        /** Which app the browser page belongs to. */
        appNameOverride: String? = null,
        /** The Instagram section on screen, when it is known. */
        instagramSection: InstagramSection? = null
    ): BlockVerdict {
        val appName = appNameOverride ?: TrackedPackages.displayName(packageName)
            ?: return BlockVerdict(BlockReason.NONE, "", packageName)
        val none = BlockVerdict(BlockReason.NONE, appName, packageName)

        fun wholeBlock(reason: BlockReason) = BlockVerdict(reason, appName, packageName, wholeApp = true)
        // Focus mode overrides the app's own rules and the schedule.
        if (isFocusActive(settings, nowMillis)) return wholeBlock(BlockReason.FOCUS)

        val app = appConfig(settings, appName)
        if (!app.blocked) return none
        if (!isScheduleActive(settings, nowMillis, timeZone)) return none

        if (app.sessionLimitMinutes > 0 && nowMillis < (usage.breakUntil[appName] ?: 0L)) {
            return wholeBlock(BlockReason.BREAK)
        }
        if (app.opensDailyLimit > 0 && (usage.opens[appName] ?: 0) > app.opensDailyLimit) {
            return wholeBlock(BlockReason.OPENS_LIMIT)
        }
        if (app.sessionLimitMinutes > 0 && sessionSeconds >= app.sessionLimitMinutes * 60L) {
            return wholeBlock(BlockReason.SESSION_LIMIT)
        }

        // Granted exceptions add seconds to the limit, so a limit of 0 with a grant is "that many seconds".
        val bonus = usage.bonusSeconds(appName, viaBrowser)
        if (wholeRuleOn(app)) {
            val allowed = app.appTotalDailyLimitMinutes * 60L + bonus
            if (allowed <= 0L) return BlockVerdict(BlockReason.SCHEDULE, appName, packageName, wholeApp = true)
            if (totalSeconds(usage, appName) >= allowed) {
                return BlockVerdict(BlockReason.TOTAL_LIMIT, appName, packageName, wholeApp = true)
            }
        }
        val reelsSection = if (appName == "Instagram") InstagramSection.REELS else null
        if (shortsRuleOn(app) && (shortsVisible || (appName == "Instagram" && instagramSection == InstagramSection.REELS))) {
            val allowed = app.dailyLimitMinutes * 60L + bonus
            if (allowed <= 0L) return BlockVerdict(BlockReason.SCHEDULE, appName, packageName, blockedSection = reelsSection)
            if (featureSeconds(usage, appName) >= allowed) {
                return BlockVerdict(BlockReason.DAILY_LIMIT, appName, packageName, blockedSection = reelsSection)
            }
        }
        if (appName == "Instagram" && instagramSection != null && instagramSection != InstagramSection.REELS && sectionRuleOn(app, instagramSection)) {
            val allowed = sectionLimitMinutes(app, instagramSection) * 60L + bonus
            if (allowed <= 0L) return BlockVerdict(BlockReason.SCHEDULE, appName, packageName, blockedSection = instagramSection)
            if (sectionSeconds(usage, instagramSection) >= allowed) {
                return BlockVerdict(BlockReason.DAILY_LIMIT, appName, packageName, blockedSection = instagramSection)
            }
        }
        return none
    }

    fun appConfig(settings: AppSettings, appName: String): App {
        return when (appName) {
            "Instagram" -> settings.instagram
            "YouTube" -> settings.youtube
            "TikTok" -> settings.tiktok
            "Facebook" -> settings.facebook
            "X" -> settings.x
            "Telegram" -> settings.telegram
            "Discord" -> settings.discord
            "Reddit" -> settings.reddit
            "Pinterest" -> settings.pinterest
            "Tumblr" -> settings.tumblr
            else -> App(name = appName, blocked = false, blockedStart = 0, blockedEnd = 1439, blockedTimer = 0, features = emptyList())
        }
    }

    /** Seconds spent on Reels/Shorts today. */
    fun featureSeconds(usage: DailyUsage, appName: String): Long {
        return when (appName) {
            "Instagram" -> usage.instagramSeconds
            "YouTube" -> usage.youtubeSeconds
            "TikTok" -> usage.tiktokSeconds
            "Facebook" -> usage.facebookSeconds
            "X" -> usage.xTotalSeconds
            "Telegram" -> usage.telegramTotalSeconds
            in TrackedPackages.EXTRA_WHOLE_APPS -> usage.otherTotalSeconds[appName] ?: 0L
            else -> 0L
        }
    }

    /** Seconds spent anywhere in the app today. */
    fun totalSeconds(usage: DailyUsage, appName: String): Long {
        return when (appName) {
            "Instagram" -> usage.instagramTotalSeconds
            "YouTube" -> usage.youtubeTotalSeconds
            "TikTok" -> usage.tiktokTotalSeconds
            "Facebook" -> usage.facebookTotalSeconds
            "X" -> usage.xTotalSeconds
            "Telegram" -> usage.telegramTotalSeconds
            in TrackedPackages.EXTRA_WHOLE_APPS -> usage.otherTotalSeconds[appName] ?: 0L
            else -> 0L
        }
    }
}
