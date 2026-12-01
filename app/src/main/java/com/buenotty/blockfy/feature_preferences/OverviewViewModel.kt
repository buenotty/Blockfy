package com.buenotty.blockfy.feature_preferences

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.buenotty.blockfy.datastore.AppSettings
import com.buenotty.blockfy.datastore.DailyUsage
import com.buenotty.blockfy.datastore.DataStoreManager
import com.buenotty.blockfy.feature_preferences.repository.models.App
import com.buenotty.blockfy.feature_accessibility.AdultEntry
import com.buenotty.blockfy.feature_monitor.BlockPolicy
import com.buenotty.blockfy.feature_monitor.WeekRecap
import com.buenotty.blockfy.feature_progress.DayOutcome
import com.buenotty.blockfy.feature_progress.JourneyEngine
import com.buenotty.blockfy.feature_progress.JourneyUi
import com.buenotty.blockfy.feature_progress.Medals
import com.buenotty.blockfy.feature_monitor.DayState
import com.buenotty.blockfy.feature_monitor.StreakCalculator
import com.buenotty.blockfy.feature_monitor.StreakInfo
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId

const val MAX_WHY_LENGTH = 200

class OverviewViewModel(private val dataStoreManager: DataStoreManager) : ViewModel() {

    val appSettings: StateFlow<AppSettings> =
        dataStoreManager.appSettingsFlow
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = AppSettings()
            )

    /** False until DataStore has delivered the stored settings, so screens do not flash defaults. */
    val isLoaded: StateFlow<Boolean> =
        dataStoreManager.appSettingsFlow
            .map { true }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = false
            )

    val dailyUsage: StateFlow<DailyUsage> =
        dataStoreManager.dailyUsageFlow
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = DailyUsage()
            )

    val journeyUi: StateFlow<JourneyUi> =
        combine(dataStoreManager.journeyFlow, dailyUsage, appSettings) { journey, usage, settings ->
            JourneyUi.of(journey, usage, settings)
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = JourneyUi()
        )

    val streak: StateFlow<StreakInfo> =
        combine(dataStoreManager.historyFlow, dailyUsage, appSettings, journeyUi) { history, usage, settings, ui ->
            val info = StreakCalculator.compute(
                history.days, usage, settings,
                todayBroken = ui.todayOutcome == DayOutcome.BREAK
            )
            // The journey keeps the run for good; the 90-day history would cap a long one.
            if (ui.journey.lastCredited.isEmpty()) info
            else info.copy(current = ui.liveRun, best = maxOf(info.best, ui.journey.bestRun, ui.liveRun))
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = StreakInfo(current = 0, best = 0, todayClean = false, lostDays = 0, lastDays = List(7) { DayState.EMPTY })
        )

    val weekRecap: StateFlow<WeekRecap> =
        combine(dataStoreManager.historyFlow, dailyUsage, streak) { history, usage, streak ->
            WeekRecap.of(history.days, usage, streak.todayClean)
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = WeekRecap(0, 0, 0)
        )

    init {
        viewModelScope.launch {
            dataStoreManager.ensureTodayUsage()
            dataStoreManager.bootstrapJourney()
        }
        // Turning on the first protection is the first step: it makes a recruit at once. New
        // medals are booked as soon as they are earned, not at the end of the day.
        viewModelScope.launch {
            journeyUi.collect { ui ->
                val settings = appSettings.value
                val today = LocalDate.now()
                val needsEnlist = !ui.journey.enlisted && BlockPolicy.hasAnyProtection(settings)
                val withMedals = Medals.unlock(ui.journey, ui.liveRun, today)
                if (needsEnlist || withMedals.medals.size != ui.journey.medals.size) {
                    dataStoreManager.updateJourney { j ->
                        val enlisted = if (!j.enlisted && BlockPolicy.hasAnyProtection(settings)) {
                            j.copy(enlisted = true, xp = j.xp + JourneyEngine.ENLIST_XP)
                        } else j
                        Medals.unlock(enlisted, ui.liveRun, today)
                    }
                }
            }
        }
    }

    private fun update(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch { dataStoreManager.updateSettings(transform) }
    }

    fun updateApp(app: App) = update { settings ->
        when (app.name) {
            settings.instagram.name -> settings.copy(instagram = app)
            settings.youtube.name -> settings.copy(youtube = app)
            settings.tiktok.name -> settings.copy(tiktok = app)
            settings.facebook.name -> settings.copy(facebook = app)
            settings.x.name -> settings.copy(x = app)
            settings.telegram.name -> settings.copy(telegram = app)
            settings.discord.name -> settings.copy(discord = app)
            settings.reddit.name -> settings.copy(reddit = app)
            settings.pinterest.name -> settings.copy(pinterest = app)
            settings.tumblr.name -> settings.copy(tumblr = app)
            else -> settings
        }
    }

    fun setAppBlocked(appName: String, blocked: Boolean) = update { settings ->
        fun App.toggled() = if (name == appName) copy(blocked = blocked) else this
        settings.copy(
            instagram = settings.instagram.toggled(),
            youtube = settings.youtube.toggled(),
            tiktok = settings.tiktok.toggled(),
            facebook = settings.facebook.toggled(),
            x = settings.x.toggled(),
            telegram = settings.telegram.toggled(),
            discord = settings.discord.toggled(),
            reddit = settings.reddit.toggled(),
            pinterest = settings.pinterest.toggled(),
            tumblr = settings.tumblr.toggled()
        )
    }

    fun setAdultContentBlocker(enabled: Boolean) = update { it.copy(adultContentBlockerEnabled = enabled) }

    /** The private-tab guard of the adult shield; the service still needs the shield itself to be on. */
    fun setBlockIncognito(enabled: Boolean) = update { it.copy(blockIncognitoEnabled = enabled) }

    /** Starts focus mode; the data layer never lets it be shortened afterwards. */
    fun startFocus(untilMillis: Long) = update { it.copy(focusUntilEpoch = untilMillis) }

    /** The user saw the promotion and the medals celebrated, so they are not shown again. */
    fun markJourneySeen(level: Int, medals: List<String>) = viewModelScope.launch {
        dataStoreManager.updateJourney { it.copy(seenLevel = maxOf(it.seenLevel, level), seenMedals = (it.seenMedals + medals).distinct()) }
    }

    /** The user admits a relapse: today counts as broken and the run starts over, without touching XP or medals. */
    fun admitRelapse() = viewModelScope.launch { dataStoreManager.markRelapse() }

    /** A short game was finished: pay its XP (the engine caps it per day) and count it for the medal. */
    fun gameFinished() = viewModelScope.launch {
        dataStoreManager.updateJourney { JourneyEngine.awardGame(it, LocalDate.now()) }
    }

    fun answerCheckIn(apps: List<String>) = update { BlockPolicy.applyCheckIn(it, apps) }

    /** Permanent: the data layer never drops a site or keyword once added. */
    fun addAdultEntry(entry: AdultEntry) = update {
        if (entry.isSite) it.copy(customAdultSites = it.customAdultSites + entry.value)
        else it.copy(customAdultKeywords = it.customAdultKeywords + entry.value)
    }

    fun setProvocationMode(enabled: Boolean) = update { it.copy(provocationModeEnabled = enabled) }

    fun setThemeMode(mode: String) = update { it.copy(themeMode = mode) }

    fun setFunChallenges(enabled: Boolean) = update { it.copy(funChallengesEnabled = enabled) }

    fun setStrictMode(enabled: Boolean, type: String = "MIDNIGHT") = update { settings ->
        val lockedUntil = if (enabled && type == "MIDNIGHT") {
            LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toEpochSecond() * 1000L
        } else {
            0L
        }
        settings.copy(
            strictModeEnabled = enabled,
            strictModeType = type,
            strictModeLockedUntilEpoch = lockedUntil
        )
    }

    fun setSchedule(start: Int, end: Int, weekdays: Int) = update {
        it.copy(scheduleStart = start, scheduleEnd = end, scheduleWeekdays = weekdays)
    }

    /** Accessibility is on: remember it, so a later "off" can be recognised as the user's choice. */
    fun noteAccessibilityGranted() = update { it.copy(accessibilityWasGranted = true) }

    /** Accessibility is off. If it was on before and protection is configured, today is not clean. */
    fun noteAccessibilityMissing() {
        val settings = appSettings.value
        if (settings.accessibilityWasGranted && BlockPolicy.hasAnyProtection(settings)) {
            viewModelScope.launch { dataStoreManager.markLoosened() }
        }
    }

    fun setSetupDone() = update { it.copy(setupDone = true) }

    fun setMyWhy(text: String) = update { it.copy(myWhy = text.trim().take(MAX_WHY_LENGTH)) }

    /** Remembers how far the user got in a concept topic; never moves backwards. */
    fun markConceptRead(topicRoute: String, cardsRead: Int) = update { settings ->
        val previous = settings.conceptsRead[topicRoute] ?: 0
        if (cardsRead <= previous) settings else settings.copy(conceptsRead = settings.conceptsRead + (topicRoute to cardsRead))
    }

    fun markWhatsNewSeen(versionCode: Int) = update { it.copy(lastSeenVersionCode = versionCode) }

    fun setOnboardingDone() = update { it.copy(onboardingDone = true) }

    fun resetDailyUsage(appName: String) {
        viewModelScope.launch { dataStoreManager.resetUsage(appName) }
    }

    fun isStrictLocked(): Boolean = appSettings.value.isStrictLocked()
}
