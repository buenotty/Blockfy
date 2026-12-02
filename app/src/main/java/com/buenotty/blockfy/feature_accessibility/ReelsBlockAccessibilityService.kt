package com.buenotty.blockfy.feature_accessibility

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.content.BroadcastReceiver
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import com.buenotty.blockfy.feature_accessibility.overlay.ChallengeBank
import com.buenotty.blockfy.feature_accessibility.overlay.ChallengeOverlay
import com.buenotty.blockfy.feature_monitor.ListeningScope
import com.buenotty.blockfy.R
import com.buenotty.blockfy.datastore.AppSettings
import com.buenotty.blockfy.datastore.DailyUsage
import com.buenotty.blockfy.datastore.DataStoreManager
import com.buenotty.blockfy.feature_monitor.BlockPolicy
import com.buenotty.blockfy.feature_monitor.BlockReason
import com.buenotty.blockfy.feature_monitor.InstagramSection
import com.buenotty.blockfy.feature_monitor.BlockVerdict
import com.buenotty.blockfy.feature_monitor.BrowserSites
import com.buenotty.blockfy.feature_monitor.TrackedPackages
import com.buenotty.blockfy.feature_monitor.UsageMeter
import com.buenotty.blockfy.feature_monitor.UsageStatsReader
import com.buenotty.blockfy.feature_preferences.repository.models.App
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class ReelsBlockAccessibilityService : AccessibilityService(), KoinComponent {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(com.buenotty.blockfy.AppLocale.wrap(newBase))
    }

    private val dataStore: DataStoreManager by inject()
    // A failed write must be logged, never allowed to kill the process.
    private val serviceScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Log.e(TAG, "Background work failed", e) }
    )

    @Volatile
    private var settings = AppSettings()

    @Volatile
    private var currentUsage = DailyUsage()

    private var lastActionTime = 0L
    private val debounceMillis = 700L

    private val lastProvocation = mutableMapOf<String, Long>()
    private var lastSoftAlertTime = 0L
    private var lastFinalAlertTime = 0L
    private val lastWarnedMinutes = mutableMapOf<String, Int>()
    private val lastBlockElapsed = mutableMapOf<String, Long>()

    private var lastDeepScanElapsed = 0L
    private var lastDeepShorts = false
    private val redirectGuard = RedirectGuard()
    private var lastEventElapsed = 0L

    private val meter = UsageMeter()
    private var lastFlushElapsed = 0L
    private var lastSyncElapsed = 0L
    private var tickerJob: Job? = null
    private var anchor: AccessibilityNodeInfo? = null
    private var anchorPkg: String? = null

    private var channelsCreated = false
    private val countdownLeft = mutableMapOf<String, Pair<String, Long>>()
    private var lastCountdownTime = 0L

    private var overlay: ChallengeOverlay? = null
    private var lastChallengeIndex: Int? = null
    private var lastOverlayElapsed = 0L

    private fun overlay(): ChallengeOverlay = (overlay ?: ChallengeOverlay(this).also { overlay = it }).also {
        it.dark = when (settings.themeMode) {
            "DARK" -> true
            "LIGHT" -> false
            else -> (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        ServiceHealth.markBound(true)
        serviceScope.launch { dataStore.ensureTodayUsage() }
        runCatching { (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(OFF_NOTICE_ID) }
        serviceScope.launch {
            dataStore.appSettingsFlow.collect {
                settings = it
                applyListeningScope()
            }
        }
        serviceScope.launch {
            dataStore.dailyUsageFlow.collect { currentUsage = keepLocalGrants(it, currentUsage) }
        }
        // Re-check the scope when the screen turns on, and every so often while it is on, so a
        // schedule that just started begins listening without waiting for a settings change.
        ContextCompat.registerReceiver(
            this,
            screenOnReceiver,
            IntentFilter(Intent.ACTION_SCREEN_ON),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        serviceScope.launch {
            while (isActive) {
                delay(SCOPE_REFRESH_MILLIS)
                applyListeningScope()
            }
        }
    }

    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            applyListeningScope()
            // Closes yesterday even when nothing else wrote today, so a quiet, clean day is not lost.
            serviceScope.launch { dataStore.ensureTodayUsage() }
        }
    }

    @Volatile
    private var appliedScope: Set<String> = emptySet()

    /**
     * Android only delivers events from the packages listed in the service info, so listing just
     * the apps with an active rule (and nothing outside their schedule) keeps every other app
     * from waking the service. Only the live info is mutated, never replaced by a blank one.
     */
    private fun applyListeningScope() {
        val wanted = ListeningScope.packages(settings)
        if (wanted == appliedScope) return
        serviceScope.launch(Dispatchers.Main) {
            try {
                val info = serviceInfo ?: return@launch
                info.packageNames = wanted.toTypedArray()
                serviceInfo = info
                appliedScope = wanted
            } catch (e: Exception) {
                Log.e(TAG, "Error updating the listening scope", e)
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            if (event == null) return
            val pkg = event.packageName?.toString() ?: return
            if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
                handleBrowserNotification(event, pkg)
                return
            }

            // Bursts of content changes carry no new information; window changes always do.
            val nowElapsed = SystemClock.elapsedRealtime()
            if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                nowElapsed - lastEventElapsed < MIN_EVENT_GAP_MILLIS
            ) {
                return
            }
            lastEventElapsed = nowElapsed

            maybeFlagAdultSite(event, pkg)
            if (pkg in AdultContentDetector.BROWSER_PACKAGES) updateWebApp(event, pkg)
            val (appName, app) = enforcedApp(pkg) ?: run {
                // Nothing to enforce or count here right now. Only the app being counted ending its
                // own session matters; an unrelated event must not cut a quiet Reels session short.
                if (anchorPkg == null || pkg == anchorPkg) endSession()
                return
            }

            rollDayIfNeeded()
            holdAnchor(event, pkg)
            ensureTicker()
            val needShorts = needsScreenRead(pkg, appName, app)
            val root = if (needShorts) rootFromEvent(event, pkg) else null
            try {
                process(pkg, appName, app, needShorts, root)
            } finally {
                root?.recycle()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Unhandled error in onAccessibilityEvent", t)
        }
    }

    /** The tracked app behind [pkg] and its config, only when a rule is on for it right now. */
    private fun enforcedApp(pkg: String): Pair<String, App>? {
        val appName = TrackedPackages.displayName(pkg)
            ?: webApp.takeIf { pkg in AdultContentDetector.BROWSER_PACKAGES }
            ?: return null
        val app = BlockPolicy.appConfig(settings, appName)
        if (BlockPolicy.isFocusActive(settings)) return appName to app
        val ruleOn = BlockPolicy.anyRuleOn(app)
        return if (app.blocked && ruleOn && BlockPolicy.isScheduleActive(settings)) appName to app else null
    }

    private fun rollDayIfNeeded() {
        val today = java.time.LocalDate.now().toString()
        if (currentUsage.date != today) {
            currentUsage = DailyUsage(date = today)
            serviceScope.launch { dataStore.ensureTodayUsage() }
        }
    }

    /**
     * Accessibility events only arrive when the screen changes, and a video that just plays
     * changes nothing, so counting on events alone misses most of a Reels or Shorts session.
     * While a tracked app is in front and the screen is on, this tick keeps the clock honest and
     * lets the limit fire even when the user stops swiping.
     */
    private fun ensureTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = serviceScope.launch(Dispatchers.Main) {
            try {
                var blind = 0
                while (isActive) {
                    delay(TICK_MILLIS)
                    val keep = try {
                        tick()
                    } catch (e: Exception) {
                        Log.e(TAG, "Error in usage tick", e)
                        false
                    }
                    // The window can be briefly unreadable during a transition.
                    blind = if (keep == null) blind + 1 else 0
                    if (keep == false || blind >= MAX_BLIND_TICKS) break
                }
            } finally {
                endSession()
            }
        }
    }

    /**
     * True to keep ticking, false to stop, null when the tracked window could not be read. Only
     * the window of the tracked app that sent the last event is ever touched (never whichever
     * app is in front): once that window is no longer visible, the user has left.
     */
    private fun tick(): Boolean? {
        val power = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (!power.isInteractive) return false
        val node = anchor ?: return null
        if (!node.refresh()) {
            // The window was rebuilt; the next event brings a fresh one.
            anchor = null
            return null
        }
        if (!node.isVisibleToUser) return false
        val pkg = anchorPkg ?: return false
        val (appName, app) = enforcedApp(pkg) ?: return false
        rollDayIfNeeded()
        val needShorts = needsScreenRead(pkg, appName, app)
        process(pkg, appName, app, needShorts, if (needShorts) node else null)
        return true
    }

    /** Keeps the tracked app's window root so the tick can read it without waiting for an event. */
    private fun holdAnchor(event: AccessibilityEvent, pkg: String) {
        if (anchor != null && anchorPkg == pkg) return
        anchor?.recycle()
        anchor = rootFromEvent(event, pkg)
        anchorPkg = pkg
    }

    private fun endSession() {
        webApp = null
        flushUsage()
        meter.stop(SystemClock.elapsedRealtime())
        anchor?.recycle()
        anchor = null
    }

    /** Accessibility was switched off while protection is set up: say so, loudly, with a way back. */
    override fun onUnbind(intent: Intent?): Boolean {
        ServiceHealth.markBound(false)
        overlay?.dismiss()
        if (settings.setupDone && BlockPolicy.hasAnyProtection(settings)) {
            runCatching {
                val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                ensureChannels(manager)
                val open = android.app.PendingIntent.getActivity(
                    this, 0,
                    Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
                )
                manager.notify(
                    OFF_NOTICE_ID,
                    NotificationCompat.Builder(this, ALERT_CHANNEL)
                        .setSmallIcon(R.drawable.ic_stat_blockfy)
                        .setContentTitle(getString(R.string.service_off_title))
                        .setContentText(getString(R.string.service_off_body))
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setContentIntent(open)
                        .setOngoing(true)
                        .build()
                )
            }
        }
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {
        overlay?.dismiss()
    }

    override fun onDestroy() {
        super.onDestroy()
        ServiceHealth.markBound(false)
        runCatching { unregisterReceiver(screenOnReceiver) }
        overlay?.dismiss()
        flushUsage(final = true)
        serviceScope.cancel()
    }

    /**
     * Reading the screen is the expensive part, so only do it when something needs it: the
     * Reels/Shorts rule or the mindfulness reminder.
     */
    private fun needsScreenRead(pkg: String, appName: String, app: App): Boolean =
        pkg !in AdultContentDetector.BROWSER_PACKAGES &&
            !BlockPolicy.isWholeAppOnly(appName) && (BlockPolicy.shortsRuleOn(app) || BlockPolicy.anySectionRuleOn(app) || settings.provocationModeEnabled)

    private fun process(pkg: String, appName: String, app: App, needShorts: Boolean, root: AccessibilityNodeInfo?) {
        val nowElapsed = SystemClock.elapsedRealtime()

        // Run the cheap id lookup on every event and the slower fallback scan at most every
        // DEEP_SCAN_INTERVAL_MILLIS. Enforcement only trusts what this very event saw, so
        // leaving Reels never triggers one stray "back".
        val canScan = needShorts && root != null
        val deep = canScan && nowElapsed - lastDeepScanElapsed >= DEEP_SCAN_INTERVAL_MILLIS
        if (deep) lastDeepScanElapsed = nowElapsed
        val shortsVisible = canScan && ShortsDetector.isVisible(appName, root!!, deepScan = deep)
        if (deep) lastDeepShorts = shortsVisible
        // Time counting may lean on the last deep scan so a fallback-detected Reels session
        // is not under-counted between scans.
        val shortsForCredit = shortsVisible || (canScan && !deep && lastDeepShorts)

        val section = if (appName == "Instagram" && canScan) InstagramSectionDetector.detect(root!!, shortsVisible, deep) else null
        creditUsage(appName, shortsForCredit, section?.takeIf { it in InstagramSection.CONFIGURABLE }?.key)
        syncWithSystem(appName)

        val usage = usageWithPending()
        val verdict = BlockPolicy.evaluate(
            packageName = pkg,
            appNameOverride = appName,
            viaBrowser = pkg in AdultContentDetector.BROWSER_PACKAGES,
            settings = settings,
            usage = usage,
            shortsVisible = shortsVisible,
            sessionSeconds = meter.sessionSeconds(appName),
            instagramSection = section
        )

        if (verdict.reason == BlockReason.SESSION_LIMIT) startBreak(appName, app)
        if (verdict.shouldBlock) {
            enforce(verdict, app, usage, root)
            return
        }
        if (appName == "Instagram") redirectGuard.reset()

        if (shortsVisible || appName == "TikTok") maybeProvoke(appName)
        if (appName == "Instagram" && section != null && section in InstagramSection.CONFIGURABLE &&
            app.blocked && BlockPolicy.isScheduleActive(settings) && BlockPolicy.sectionRuleOn(app, section)
        ) {
            val limit = BlockPolicy.sectionLimitMinutes(app, section)
            if (limit > 0) {
                checkAndNotifyRemainingTime("Instagram:${section.key}", sectionLabel(section), BlockPolicy.sectionSeconds(usage, section), limit)
            }
        }

        if (app.blocked && BlockPolicy.isScheduleActive(settings)) {
            if (BlockPolicy.wholeRuleOn(app) && app.appTotalDailyLimitMinutes > 0) {
                checkAndNotifyRemainingTime(
                    key = "$appName:whole",
                    label = appName,
                    usedSeconds = BlockPolicy.totalSeconds(usage, appName),
                    limitMinutes = app.appTotalDailyLimitMinutes
                )
            }
            if (BlockPolicy.shortsRuleOn(app) && shortsVisible && app.dailyLimitMinutes > 0) {
                checkAndNotifyRemainingTime(
                    key = "$appName:shorts",
                    label = shortsLabel(appName),
                    usedSeconds = BlockPolicy.featureSeconds(usage, appName),
                    limitMinutes = app.dailyLimitMinutes
                )
            }
        }
    }

    /** The session limit was reached: keep the app blocked for the break, and start the next session from zero. */
    private fun startBreak(appName: String, app: App) {
        val until = System.currentTimeMillis() + app.sessionBreakMinutes.coerceAtLeast(1) * 60_000L
        currentUsage = currentUsage.withBreak(appName, until)
        meter.resetSession()
        serviceScope.launch { dataStore.startBreak(appName, until) }
    }


    @Volatile
    private var webApp: String? = null
    private var lastWebReadElapsed = 0L

    /**
     * A limited app is also reachable as a website. While a browser shows one of those sites,
     * its time counts like time in the app, so the website cannot be used to go around the limit.
     * Only the address bar text is read, the same as the adult shield does.
     */
    private fun updateWebApp(event: AccessibilityEvent, pkg: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastWebReadElapsed < WEB_READ_GAP_MILLIS) return
        lastWebReadElapsed = now
        val root = rootFromEvent(event, pkg)
        // Chrome hides its address bar while scrolling; an unreadable bar keeps the last known site.
        val text = try {
            root?.let { readAddressBar(it, pkg) }
        } finally {
            root?.recycle()
        }
        if (text != null) webApp = BrowserSites.appFor(text)
    }

    /** The conversation after a limit: leave, or argue for a few more minutes, with tomorrow offered every time. */
    private fun negotiate(title: String, message: String, appName: String) {
        val left = BlockPolicy.EXCEPTIONS_PER_DAY - currentUsage.exceptions
        val shown = settings.funChallengesEnabled && overlay().showNegotiation(message, left) { browser ->
            grantException(appName, browser)
        }
        if (!shown) notifyAlert(title, withWhy(message), isFinal = true)
    }

    private fun grantException(appName: String, browser: Boolean) {
        val seconds = if (browser) BROWSER_EXCEPTION_SECONDS else APP_EXCEPTION_SECONDS
        currentUsage = currentUsage.withException(appName, seconds, browser)
        serviceScope.launch { dataStore.grantException(appName, seconds, browser) }
    }

    private fun shortsLabel(appName: String) = if (appName == "YouTube") "YouTube Shorts" else "$appName Reels"

    /** Alert once per episode, but keep pushing the user out until the app actually leaves. */
    private fun enforce(verdict: BlockVerdict, app: App, usage: DailyUsage, root: AccessibilityNodeInfo?) {
        val appName = verdict.appName
        val section = verdict.blockedSection?.takeIf { it != InstagramSection.REELS }
        // One episode per blocked section, so leaving Feed for Messages does not hide the next alert.
        val episodeKey = verdict.blockedSection?.let { "$appName:${it.key}" } ?: appName
        val now = SystemClock.elapsedRealtime()
        val newEpisode = now - (lastBlockElapsed[episodeKey] ?: 0L) > EPISODE_GAP_MILLIS
        lastBlockElapsed[episodeKey] = now

        if (newEpisode) {
            val (title, message) = when (verdict.reason) {
                BlockReason.SCHEDULE -> getString(R.string.alert_blocked_title) to if (verdict.wholeApp) {
                    getString(R.string.toast_app_window_blocked, appName)
                } else if (section != null) {
                    getString(R.string.toast_section_window_blocked, sectionLabel(section))
                } else {
                    getString(R.string.toast_shorts_window_blocked, appName)
                }
                BlockReason.DAILY_LIMIT -> getString(R.string.alert_limit_title) to if (section != null) {
                    getString(R.string.toast_limit_reached, BlockPolicy.sectionLimitMinutes(app, section), sectionLabel(section))
                } else {
                    getString(R.string.toast_limit_reached, app.dailyLimitMinutes, shortsLabel(appName))
                }
                BlockReason.FOCUS -> getString(R.string.alert_blocked_title) to
                    getString(R.string.toast_focus_active, appName)
                BlockReason.SESSION_LIMIT -> getString(R.string.alert_limit_title) to
                    getString(R.string.toast_session_limit, appName, app.sessionLimitMinutes, app.sessionBreakMinutes.coerceAtLeast(1))
                BlockReason.BREAK -> getString(R.string.alert_limit_title) to
                    getString(R.string.toast_break_active, appName, breakMinutesLeft(appName))
                BlockReason.OPENS_LIMIT -> getString(R.string.alert_limit_title) to
                    getString(R.string.toast_opens_limit, appName, app.opensDailyLimit)
                else -> getString(R.string.alert_app_total_limit_title) to
                    getString(R.string.toast_app_total_limit_reached, app.appTotalDailyLimitMinutes, appName)
            }
            if (verdict.reason == BlockReason.TOTAL_LIMIT || verdict.reason == BlockReason.DAILY_LIMIT) {
                negotiate(title, message, appName)
            } else {
                alertOrChallenge(title, message)
            }
            serviceScope.launch { dataStore.recordBlockedDistraction(300L) }
        }

        if (verdict.wholeApp) {
            exitTheDoom(null) { performGlobalAction(GLOBAL_ACTION_HOME) }
        } else if (appName == "Instagram" && verdict.packageName !in AdultContentDetector.BROWSER_PACKAGES) {
            redirectInstagram(app, usage, verdict.blockedSection, root)
        } else {
            exitShorts(appName, root)
        }
    }

    private fun sectionLabel(section: InstagramSection): String = when (section) {
        InstagramSection.FEED -> getString(R.string.instagram_section_feed_label)
        InstagramSection.REELS -> shortsLabel("Instagram")
        InstagramSection.EXPLORE -> getString(R.string.instagram_section_explore_label)
        InstagramSection.MESSAGES -> getString(R.string.instagram_section_messages_label)
        InstagramSection.PROFILE -> getString(R.string.instagram_section_profile_label)
    }

    /**
     * Moves the user out of a blocked Instagram section by tapping an allowed tab. If that keeps
     * failing the app is closed to the home screen, so the user is never trapped in a loop.
     */
    private fun redirectInstagram(app: App, usage: DailyUsage, blocked: InstagramSection?, root: AccessibilityNodeInfo?) {
        val now = System.currentTimeMillis()
        if (now - lastActionTime < REDIRECT_DEBOUNCE_MILLIS) return
        lastActionTime = now
        if (redirectGuard.recordAttempt(SystemClock.elapsedRealtime()) == RedirectGuard.Action.EXIT_TO_HOME) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            return
        }
        val targets = BlockPolicy.preferredRedirectTargets(app, usage, blocked)
        if (root != null && targets.isNotEmpty()) {
            try {
                val node = InstagramSectionDetector.findRedirectNode(root, targets)
                if (node != null) {
                    val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    node.recycle()
                    if (clicked) return
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error redirecting Instagram", e)
            }
        }
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    /**
     * A block fired for a new episode. With fun challenges on, the user gets a short, light trick
     * question and a useful suggestion; otherwise (or if the window cannot be shown) the classic
     * notification and toast.
     */
    private fun alertOrChallenge(title: String, message: String) {
        if (settings.funChallengesEnabled && showChallenge(message)) return
        notifyAlert(title, withWhy(message), isFinal = true)
    }

    /** True when the overlay is up (or was just up), so the caller skips the classic alert. */
    private fun showChallenge(contextLine: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastOverlayElapsed < MIN_OVERLAY_GAP_MILLIS) return overlay?.isShowing == true
        lastOverlayElapsed = now
        val bank = ChallengeBank.load(resources)
        val index = ChallengeBank.pick(bank.size, lastChallengeIndex)
        lastChallengeIndex = index
        return overlay().showChallenge(bank[index], contextLine, randomSuggestion())
    }

    private fun showCheckIn(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastOverlayElapsed < MIN_OVERLAY_GAP_MILLIS) return overlay?.isShowing == true
        lastOverlayElapsed = now
        val titles = resources.getStringArray(R.array.checkin_titles)
        val bodies = resources.getStringArray(R.array.checkin_bodies)
        val i = kotlin.random.Random.nextInt(minOf(titles.size, bodies.size))
        return overlay().showCheckIn(titles[i], bodies[i], randomSuggestion(), getString(R.string.checkin_help)) {
            performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        }
    }

    private fun randomSuggestion(): String = resources.getStringArray(R.array.challenge_suggestions).random()

    /** Adds the user's own reason for changing under a block message, when they wrote one. */
    private fun withWhy(message: String): String {
        val why = settings.myWhy
        return if (why.isBlank()) message else "$message\n\u201C$why\u201D"
    }

    private fun maybeProvoke(appName: String) {
        if (!settings.provocationModeEnabled) return
        val now = System.currentTimeMillis()
        val last = lastProvocation[appName] ?: 0L
        if (now - last <= PROVOCATION_INTERVAL_MILLIS) return
        lastProvocation[appName] = now
        notifyAlert(
            getString(R.string.app_name),
            MindfulnessProvocationEngine.getRandomReelsQuote(this),
            isFinal = false
        )
    }

    private fun breakMinutesLeft(appName: String): Int {
        val left = (currentUsage.breakUntil[appName] ?: 0L) - System.currentTimeMillis()
        return ((left + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
    }

    private fun usageWithPending(): DailyUsage {
        var usage = currentUsage
        meter.pendingOpens.forEach { (app, count) -> usage = usage.plusOpens(app, count) }
        meter.pendingTotal.forEach { (app, seconds) -> usage = usage.plusTotal(app, seconds) }
        meter.pendingShorts.forEach { (app, seconds) -> usage = usage.plusShorts(app, seconds) }
        meter.pendingSections.forEach { (key, seconds) -> usage = usage.plusSection(key, seconds) }
        return usage
    }

    /**
     * With "Usage access" granted, the phone's own time in the app is the floor for ours: it
     * covers anything our counting missed and matches what Digital Wellbeing shows. One cheap
     * query every [SYSTEM_SYNC_MILLIS] while the app is in front, and only the raise is applied.
     */
    private fun syncWithSystem(appName: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastSyncElapsed < SYSTEM_SYNC_MILLIS) return
        lastSyncElapsed = now
        // Only time since the schedule window opened counts, so use outside the window never
        // turns into an instant block (or a broken day) when the window starts.
        val since = BlockPolicy.scheduleWindowStartMillis(settings)
        var system = 0L
        for ((pkg, name) in TrackedPackages.ALL) {
            if (name == appName) system += UsageStatsReader.secondsToday(this, pkg, sinceMillis = since) ?: return
        }
        val have = BlockPolicy.totalSeconds(usageWithPending(), appName)
        if (system > have) meter.pendingTotal.merge(appName, system - have, Long::plus)
    }

    private fun creditUsage(appName: String, shortsVisible: Boolean, sectionKey: String? = null) {
        val now = SystemClock.elapsedRealtime()
        meter.credit(appName, shortsVisible, now, sectionKey)
        if (now - lastFlushElapsed >= FLUSH_INTERVAL_MILLIS) flushUsage()
    }

    /**
     * One DataStore write per interval instead of one per accessibility event. Until the
     * write lands, [usageWithPending] keeps limit checks accurate.
     */
    private fun flushUsage(final: Boolean = false) {
        lastFlushElapsed = SystemClock.elapsedRealtime()
        val (total, shorts, opens, sections) = meter.drain()
        if (total.isEmpty() && shorts.isEmpty() && opens.isEmpty() && sections.isEmpty()) return
        // Fold into currentUsage right away so nothing is counted twice or lost while the
        // write is in flight.
        var merged = currentUsage
        total.forEach { (app, seconds) -> merged = merged.plusTotal(app, seconds) }
        shorts.forEach { (app, seconds) -> merged = merged.plusShorts(app, seconds) }
        opens.forEach { (app, count) -> merged = merged.plusOpens(app, count) }
        sections.forEach { (key, seconds) -> merged = merged.plusSection(key, seconds) }
        currentUsage = merged
        val write: suspend () -> Unit = {
            opens.forEach { (app, count) -> dataStore.addOpens(app, count) }
            total.forEach { (app, seconds) -> dataStore.addTotalAppUsage(app, seconds) }
            shorts.forEach { (app, seconds) -> dataStore.addUsage(app, seconds) }
            sections.forEach { (key, seconds) -> dataStore.addInstagramSectionUsage(key, seconds) }
        }
        // When the service is going away its scope is cancelled next, so the last seconds are written first.
        if (final) runCatching { runBlocking { write() } } else serviceScope.launch { write() }
    }

    private fun exitShorts(appName: String, root: AccessibilityNodeInfo?) {
        when (appName) {
            "Instagram" -> {
                if (root != null) {
                    try {
                        val feedTabs = root.findAccessibilityNodeInfosByViewId("com.instagram.android:id/feed_tab")
                        val feedTab = feedTabs?.firstOrNull()
                        if (feedTab != null && !feedTab.isSelected) {
                            exitTheDoom(feedTab)
                        } else {
                            exitTheDoom(null)
                        }
                        feedTabs?.forEach { it.recycle() }
                        return
                    } catch (e: Exception) {
                        Log.e(TAG, "Error exiting Instagram Reels", e)
                    }
                }
                exitTheDoom(null)
            }
            "YouTube" -> {
                if (root != null) {
                    try {
                        val pivotBar = root.findAccessibilityNodeInfosByViewId("com.google.android.youtube:id/pivot_bar").firstOrNull()
                        val homeTab = pivotBar?.getChild(0)?.getChild(0)
                        exitTheDoom(homeTab) {
                            homeTab?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        }
                        homeTab?.recycle()
                        pivotBar?.recycle()
                        return
                    } catch (e: Exception) {
                        Log.e(TAG, "Error exiting YouTube Shorts", e)
                    }
                }
                exitTheDoom(null)
            }
            else -> exitTheDoom(null)
        }
    }

    private fun checkAndNotifyRemainingTime(key: String, label: String, usedSeconds: Long, limitMinutes: Int) {
        val remainingSeconds = limitMinutes * 60L - usedSeconds
        if (remainingSeconds <= 0L) {
            countdownLeft.remove(key)
            if (countdownLeft.isEmpty()) cancelCountdown()
            return
        }
        updateCountdown(key, label, remainingSeconds)
        val remainingMinutes = ((remainingSeconds + 59L) / 60L).toInt()
        val lastWarned = lastWarnedMinutes[key] ?: -1
        if (remainingMinutes == lastWarned) return
        val shouldWarn = remainingMinutes <= 5 || remainingMinutes % 5 == 0
        if (!shouldWarn) return
        lastWarnedMinutes[key] = remainingMinutes
        val minText = if (remainingMinutes == 1) {
            getString(R.string.toast_remaining_one_minute, label)
        } else {
            getString(R.string.toast_remaining_minutes, remainingMinutes, label)
        }
        notifyAlert(getString(R.string.alert_warning_title), minText, isFinal = false)
    }

    /** In the last [COUNTDOWN_WINDOW_SECONDS] a live bar and clock sit in the shade, for whichever limit is closest. */
    private fun updateCountdown(key: String, label: String, remainingSeconds: Long) {
        if (remainingSeconds > COUNTDOWN_WINDOW_SECONDS) {
            countdownLeft.remove(key)
            if (countdownLeft.isEmpty()) cancelCountdown()
            return
        }
        countdownLeft[key] = label to remainingSeconds
        val now = System.currentTimeMillis()
        if (now - lastCountdownTime < COUNTDOWN_GAP_MILLIS) return
        lastCountdownTime = now
        val (closeLabel, left) = countdownLeft.values.minByOrNull { it.second } ?: return
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            ensureChannels(manager)
            manager.notify(
                COUNTDOWN_ID,
                NotificationCompat.Builder(this, REMINDER_CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_blockfy)
                    .setContentTitle(getString(R.string.countdown_title, closeLabel))
                    .setContentText(getString(R.string.countdown_text))
                    .setProgress(COUNTDOWN_WINDOW_SECONDS.toInt(), left.toInt(), false)
                    .setUsesChronometer(true)
                    .setChronometerCountDown(true)
                    .setWhen(now + left * 1000L)
                    .setOnlyAlertOnce(true)
                    .setOngoing(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .setTimeoutAfter(COUNTDOWN_TIMEOUT_MILLIS)
                    .build()
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error showing countdown", e)
        }
    }

    private fun cancelCountdown() {
        runCatching { (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(COUNTDOWN_ID) }
    }

    private fun exitTheDoom(node: AccessibilityNodeInfo?, extra: (() -> Unit)? = null) {
        val now = System.currentTimeMillis()
        if (now - lastActionTime < debounceMillis) return
        lastActionTime = now
        try {
            if (node != null) {
                val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (!clicked) performGlobalAction(GLOBAL_ACTION_BACK)
            } else {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
            extra?.invoke()
        } catch (e: Exception) {
            Log.e(TAG, "Error in exitTheDoom", e)
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }

    private fun notifyAlert(title: String, message: String, isFinal: Boolean = false) {
        val now = System.currentTimeMillis()
        if (isFinal) {
            if (now - lastFinalAlertTime < MIN_FINAL_ALERT_GAP_MILLIS) return
            lastFinalAlertTime = now
        } else {
            if (now - lastSoftAlertTime < MIN_SOFT_ALERT_GAP_MILLIS) return
            lastSoftAlertTime = now
        }
        triggerVibration(isFinal)
        showNotification(title, message, isFinal)
        showToast(message)
    }

    private fun triggerVibration(isFinal: Boolean) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vibratorManager = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vibratorManager?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.let { v ->
                if (!v.hasVibrator()) return@let
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val timings = if (isFinal) longArrayOf(0, 180, 100, 220) else longArrayOf(0, 100)
                    val amplitudes = if (isFinal) intArrayOf(0, 255, 0, 255) else intArrayOf(0, 180)
                    v.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1))
                } else {
                    @Suppress("DEPRECATION")
                    v.vibrate(if (isFinal) 350L else 120L)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error vibrating", e)
        }
    }

    private fun ensureChannels(manager: NotificationManager) {
        if (channelsCreated) return
        manager.createNotificationChannel(
            NotificationChannel(ALERT_CHANNEL, getString(R.string.focus_alerts_channel_name), NotificationManager.IMPORTANCE_HIGH)
        )
        manager.createNotificationChannel(
            NotificationChannel(REMINDER_CHANNEL, getString(R.string.focus_reminders_channel_name), NotificationManager.IMPORTANCE_LOW)
        )
        channelsCreated = true
    }

    private fun showNotification(title: String, message: String, isFinal: Boolean) {
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            ensureChannels(manager)
            val builder = NotificationCompat.Builder(this, if (isFinal) ALERT_CHANNEL else REMINDER_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_blockfy)
                .setContentTitle(title)
                .setContentText(message)
                .setPriority(if (isFinal) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW)
                .setTimeoutAfter(NOTIFICATION_TIMEOUT_MILLIS)
                .setAutoCancel(true)
            manager.notify(if (isFinal) 1001 else 1002, builder.build())
        } catch (e: Exception) {
            Log.e(TAG, "Error showing notification", e)
        }
    }

    private fun showToast(message: String) {
        serviceScope.launch(Dispatchers.Main) {
            Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Walk up from the event source. Never inspect whichever window is in
     * front - that would include a banking app after the user switches apps.
     */
    private fun rootFromEvent(event: AccessibilityEvent, expectedPkg: String): AccessibilityNodeInfo? {
        var node = event.source ?: return null
        if (node.packageName?.toString() != expectedPkg) {
            node.recycle()
            return null
        }
        while (true) {
            val parent = try {
                node.parent
            } catch (_: Exception) {
                null
            } ?: return node
            if (parent.packageName?.toString() != expectedPkg) {
                parent.recycle()
                return node
            }
            node.recycle()
            node = parent
        }
    }

    private var lastAdultScanElapsed = 0L

    /**
     * Adult-site blocking reads ONLY the browser's address bar, not any other
     * text on screen and not what you type inside apps. It never inspects
     * banking, messaging or social-app content.
     */
    private fun maybeFlagAdultSite(event: AccessibilityEvent, pkg: String) {
        if (!settings.adultContentBlockerEnabled) return
        if (pkg !in AdultContentDetector.BROWSER_PACKAGES) return
        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastAdultScanElapsed < ADULT_SCAN_GAP_MILLIS) return
        lastAdultScanElapsed = now

        // Focus, Tor and the like have no normal mode at all: every tab is private.
        if (settings.blockIncognitoEnabled && pkg in AdultContentDetector.ALWAYS_PRIVATE_BROWSERS) {
            leaveAdultScreen(R.string.incognito_blocked)
            return
        }

        val root = rootFromEvent(event, pkg) ?: return
        try {
            val addressBarText = readAddressBar(root, pkg)
            if (addressBarText != null &&
                (AdultContentDetector.isAdultContent(addressBarText, settings.customAdultSites) ||
                    AdultContentDetector.isAdultSearch(addressBarText, settings.customAdultKeywords) ||
                    AdultContentDetector.isSafeSearchBypass(addressBarText))
            ) {
                leaveAdultScreen()
            } else if (settings.blockIncognitoEnabled && addressBarText != null &&
                hasIncognitoMarker(root, remaining = intArrayOf(MAX_INCOGNITO_SCAN_NODES))
            ) {
                // Only with the address bar on screen (empty on a new tab counts): the tab switcher, menus
                // and settings screens of a normal window also talk about private tabs and are never caught.
                leaveAdultScreen(R.string.incognito_blocked)
            }
        } finally {
            root.recycle()
        }
    }

    /**
     * Known address-bar view ids first (exact and cheap), then the generic "first visible,
     * non-password EditText" search for browsers whose ids we do not know.
     */
    private fun readAddressBar(root: AccessibilityNodeInfo, pkg: String): String? {
        val ids = (ADDRESS_BAR_IDS[pkg] ?: emptyList()) + "$pkg:id/url_bar"
        for (id in ids) {
            val nodes = try {
                root.findAccessibilityNodeInfosByViewId(id)
            } catch (_: Exception) {
                null
            } ?: continue
            var text: String? = null
            for (node in nodes) {
                if (text == null && node.isVisibleToUser && !node.isPassword) {
                    // An empty bar (a new tab) still counts as the bar being on screen.
                    text = node.text?.toString()?.takeIf { it.isNotBlank() } ?: ""
                }
                node.recycle()
            }
            if (!text.isNullOrEmpty()) return text
            if (text != null) return findAddressBarText(root, intArrayOf(MAX_ADDRESS_BAR_SCAN_NODES)) ?: text
        }
        return findAddressBarText(root, remaining = intArrayOf(MAX_ADDRESS_BAR_SCAN_NODES))
    }

    /**
     * The address bar is the one editable field browsers keep visible at the
     * top of the window. We do not know each browser's exact view id, so we
     * look for a visible, non-password EditText instead.
     */
    /** The address bar sits at the top of the window; a text field further down is page content and is never read. */
    private fun isInTopOfScreen(node: AccessibilityNodeInfo): Boolean {
        val bounds = android.graphics.Rect()
        node.getBoundsInScreen(bounds)
        return bounds.top < resources.displayMetrics.heightPixels * ADDRESS_BAR_TOP_SHARE
    }

    /** Keeps what was granted or started locally when a stored value that is a moment behind arrives. */
    private fun keepLocalGrants(emitted: DailyUsage, local: DailyUsage): DailyUsage {
        if (emitted.date != local.date) return emitted
        fun <V : Comparable<V>> merge(a: Map<String, V>, b: Map<String, V>) = (a.keys + b.keys).associateWith { k ->
            val x = a[k]; val y = b[k]
            if (x == null) y!! else if (y == null) x else maxOf(x, y)
        }
        return emitted.copy(
            breakUntil = merge(emitted.breakUntil, local.breakUntil),
            bonusApp = merge(emitted.bonusApp, local.bonusApp),
            bonusBrowser = merge(emitted.bonusBrowser, local.bonusBrowser),
            exceptions = maxOf(emitted.exceptions, local.exceptions)
        )
    }

    private fun findAddressBarText(node: AccessibilityNodeInfo, remaining: IntArray): String? {
        if (remaining[0] <= 0) return null
        remaining[0]--
        if (node.isVisibleToUser && !node.isPassword && node.className == "android.widget.EditText" && isInTopOfScreen(node)) {
            val text = node.text?.toString()
            if (!text.isNullOrBlank()) return text
        }
        for (i in 0 until node.childCount) {
            if (remaining[0] <= 0) return null
            val child = node.getChild(i) ?: continue
            try {
                val found = findAddressBarText(child, remaining)
                if (found != null) return found
            } finally {
                child.recycle()
            }
        }
        return null
    }

    /** Only the browser's own controls are checked (views with ids or labels), never the web page. */
    private fun hasIncognitoMarker(node: AccessibilityNodeInfo, remaining: IntArray): Boolean {
        if (remaining[0] <= 0) return false
        remaining[0]--
        if (AdultContentDetector.isPageContent(node.className)) return false
        if (node.isVisibleToUser &&
            AdultContentDetector.isIncognitoMarker(node.viewIdResourceName, node.contentDescription, node.text)
        ) {
            return true
        }
        for (i in 0 until node.childCount) {
            if (remaining[0] <= 0) return false
            val child = node.getChild(i) ?: continue
            try {
                if (hasIncognitoMarker(child, remaining)) return true
            } finally {
                child.recycle()
            }
        }
        return false
    }

    /**
     * Browsers keep a notification while a private tab is open ("Close all Incognito tabs"). Seeing it
     * is the surest sign of a private tab in any browser, so the private tabs are closed through that
     * same notification (what tapping it does) and the browser is left. Only browser notifications
     * arrive here, and only their title and text are read.
     */
    private fun handleBrowserNotification(event: AccessibilityEvent, pkg: String) {
        if (!settings.adultContentBlockerEnabled || !settings.blockIncognitoEnabled) return
        if (pkg !in AdultContentDetector.BROWSER_PACKAGES) return
        val notification = event.parcelableData as? Notification
        val extras = notification?.extras
        // A page playing audio or video also shows a notification, titled after the page: never read it as a sign.
        if (extras?.getString(Notification.EXTRA_TEMPLATE)?.contains("MediaStyle") == true) return
        val texts = buildList<CharSequence?> {
            addAll(event.text)
            add(notification?.tickerText)
            if (extras != null) {
                add(extras.getCharSequence(Notification.EXTRA_TITLE))
                add(extras.getCharSequence(Notification.EXTRA_TEXT))
                add(extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
            }
        }
        if (!AdultContentDetector.isIncognitoNotification(texts)) return
        closePrivateTabs(notification)
        leaveAdultScreen(R.string.incognito_blocked)
    }

    /** Fires the notification's own "close" button, or its tap, which in Chrome, Edge, Brave and Firefox closes every private tab. */
    private fun closePrivateTabs(notification: Notification?) {
        notification ?: return
        val close = notification.actions?.firstOrNull { AdultContentDetector.isCloseAction(it.title) }?.actionIntent
        runCatching { (close ?: notification.contentIntent)?.send() }
            .onFailure { Log.w(TAG, "Could not close private tabs", it) }
    }

    private fun leaveAdultScreen(@androidx.annotation.StringRes messageRes: Int? = null) {
        performGlobalAction(GLOBAL_ACTION_HOME)
        if (settings.funChallengesEnabled && showCheckIn()) return
        val message = messageRes?.let { getString(it) } ?: AdultContentDetector.getRandomWarning(this)
        notifyAlert(getString(R.string.adult_blocker_title), withWhy(message), isFinal = true)
    }

    companion object {
        private const val TAG = "BlockfyService"
        private const val ALERT_CHANNEL = "blockfy_alerts_channel"
        private const val REMINDER_CHANNEL = "blockfy_reminders_channel"
        private const val TICK_MILLIS = 1_000L
        private const val ADDRESS_BAR_TOP_SHARE = 0.25f
        private const val WEB_READ_GAP_MILLIS = 1_000L
        private const val BROWSER_EXCEPTION_SECONDS = 600L
        private const val APP_EXCEPTION_SECONDS = 300L
        private const val SYSTEM_SYNC_MILLIS = 30_000L
        private const val MAX_BLIND_TICKS = 3
        private const val FLUSH_INTERVAL_MILLIS = 10_000L
        private const val MAX_ADDRESS_BAR_SCAN_NODES = 40
        private const val MAX_INCOGNITO_SCAN_NODES = 150
        private const val DEEP_SCAN_INTERVAL_MILLIS = 2_000L
        private const val REDIRECT_DEBOUNCE_MILLIS = 450L
        private const val MIN_EVENT_GAP_MILLIS = 150L
        private const val SCOPE_REFRESH_MILLIS = 30_000L
        private const val EPISODE_GAP_MILLIS = 8_000L
        private const val PROVOCATION_INTERVAL_MILLIS = 180_000L
        private const val MIN_SOFT_ALERT_GAP_MILLIS = 4_000L
        private const val MIN_OVERLAY_GAP_MILLIS = 6_000L
        private const val ADULT_SCAN_GAP_MILLIS = 400L
        private const val OFF_NOTICE_ID = 1003
        private const val COUNTDOWN_ID = 1004
        private const val COUNTDOWN_WINDOW_SECONDS = 600L
        private const val COUNTDOWN_GAP_MILLIS = 5_000L
        private const val COUNTDOWN_TIMEOUT_MILLIS = 30_000L
        private const val MIN_FINAL_ALERT_GAP_MILLIS = 2_000L
        private const val NOTIFICATION_TIMEOUT_MILLIS = 15_000L

        private val ADDRESS_BAR_IDS = mapOf(
            "com.android.chrome" to listOf("com.android.chrome:id/url_bar"),
            "com.sec.android.app.sbrowser" to listOf("com.sec.android.app.sbrowser:id/location_bar_edit_text"),
            "org.mozilla.firefox" to listOf(
                "org.mozilla.firefox:id/mozac_browser_toolbar_url_view",
                "org.mozilla.firefox:id/url_bar_title"
            ),
            "com.opera.browser" to listOf("com.opera.browser:id/url_field"),
            "com.duckduckgo.mobile.android" to listOf("com.duckduckgo.mobile.android:id/omnibarTextInput")
        )
    }
}
