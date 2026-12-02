package com.buenotty.blockfy

import com.buenotty.blockfy.datastore.AppSettings
import com.buenotty.blockfy.datastore.DailyUsage
import com.buenotty.blockfy.feature_accessibility.InstagramSectionDetector
import com.buenotty.blockfy.feature_accessibility.InstagramSignals
import com.buenotty.blockfy.feature_accessibility.RedirectGuard
import com.buenotty.blockfy.feature_monitor.BlockPolicy
import com.buenotty.blockfy.feature_monitor.BlockReason
import com.buenotty.blockfy.feature_monitor.InstagramSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstagramSectionsTest {
    private fun settings(rules: Map<String, Int>) = AppSettings(
        instagram = BlockPolicy.appConfig(AppSettings(), "Instagram").copy(blocked = true, shortsRuleOn = false, sectionRules = rules)
    )

    private fun verdict(rules: Map<String, Int>, section: InstagramSection?, usage: DailyUsage = DailyUsage()) =
        BlockPolicy.evaluate("com.instagram.android", settings(rules), usage, instagramSection = section, shortsVisible = false)

    @Test fun reelsBeatTheTabBar() {
        assertEquals(InstagramSection.REELS, InstagramSectionDetector.classify(InstagramSignals(reelsVisible = true, selectedTab = InstagramSection.FEED)))
    }

    @Test fun selectedTabNamesTheSection() {
        assertEquals(InstagramSection.EXPLORE, InstagramSectionDetector.classify(InstagramSignals(selectedTab = InstagramSection.EXPLORE)))
        assertEquals(InstagramSection.FEED, InstagramSectionDetector.classify(InstagramSignals(hasBottomTabBar = true, hasFeedMarkers = true)))
    }

    @Test fun unknownScreenGivesNull() {
        assertNull(InstagramSectionDetector.classify(InstagramSignals()))
    }

    @Test fun labelsAreMatchedInBothLanguages() {
        assertEquals(InstagramSection.FEED, InstagramSectionDetector.matchSectionLabel("Página inicial"))
        assertEquals(InstagramSection.MESSAGES, InstagramSectionDetector.matchSectionLabel("3 mensagens não lidas"))
        assertEquals(InstagramSection.PROFILE, InstagramSectionDetector.matchSectionLabel("Perfil"))
        assertNull(InstagramSectionDetector.matchSectionLabel("Settings"))
    }

    @Test fun blockedSectionBlocksOnlyThatSection() {
        val rules = mapOf("feed" to 0)
        assertEquals(BlockReason.SCHEDULE, verdict(rules, InstagramSection.FEED).reason)
        assertEquals(InstagramSection.FEED, verdict(rules, InstagramSection.FEED).blockedSection)
        assertEquals(BlockReason.NONE, verdict(rules, InstagramSection.MESSAGES).reason)
    }

    @Test fun profileIsNeverBlocked() {
        assertEquals(BlockReason.NONE, verdict(mapOf("feed" to 0, "explore" to 0, "messages" to 0), InstagramSection.PROFILE).reason)
    }

    @Test fun limitBlocksOnceUsed() {
        val rules = mapOf("explore" to 10)
        assertEquals(BlockReason.NONE, verdict(rules, InstagramSection.EXPLORE, DailyUsage(instagramSectionSeconds = mapOf("explore" to 599L))).reason)
        assertEquals(BlockReason.DAILY_LIMIT, verdict(rules, InstagramSection.EXPLORE, DailyUsage(instagramSectionSeconds = mapOf("explore" to 600L))).reason)
    }

    @Test fun redirectSkipsBlockedSections() {
        val app = settings(mapOf("feed" to 0, "messages" to 0)).instagram
        assertEquals(
            listOf(InstagramSection.PROFILE, InstagramSection.EXPLORE),
            BlockPolicy.preferredRedirectTargets(app, DailyUsage(), InstagramSection.FEED)
        )
    }

    @Test fun removingASectionRuleIsLoosening() {
        val old = settings(mapOf("feed" to 0)).instagram
        assertTrue(BlockPolicy.isLoosening(old, old.copy(sectionRules = emptyMap())))
        assertTrue(BlockPolicy.isLoosening(old, old.copy(sectionRules = mapOf("feed" to 30))))
        assertFalse(BlockPolicy.isLoosening(old, old.copy(sectionRules = mapOf("feed" to 0, "explore" to 0))))
    }

    @Test fun redirectLoopEndsAtHome() {
        val guard = RedirectGuard(maxInAppAttempts = 3, windowMillis = 4000L)
        repeat(3) { assertEquals(RedirectGuard.Action.REDIRECT_IN_APP, guard.recordAttempt(it * 100L)) }
        assertEquals(RedirectGuard.Action.EXIT_TO_HOME, guard.recordAttempt(400L))
    }
}
