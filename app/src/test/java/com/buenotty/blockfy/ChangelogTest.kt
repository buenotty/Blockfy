package com.buenotty.blockfy

import com.buenotty.blockfy.feature_whatsnew.Changelog
import org.junit.Assert.assertEquals
import org.junit.Test

class ChangelogTest {
    @Test fun listsOnlyReleasesAfterLastSeenUpToCurrent() {
        assertEquals(listOf(58, 56), Changelog.unseen(55, 58).map { it.code })
        assertEquals(listOf(58), Changelog.unseen(56, 58).map { it.code })
    }

    @Test fun nothingWhenUpToDate() {
        assertEquals(emptyList<Int>(), Changelog.unseen(58, 58).map { it.code })
    }
}
