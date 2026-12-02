package com.buenotty.blockfy

import com.buenotty.blockfy.feature_whatsnew.Changelog
import org.junit.Assert.assertEquals
import org.junit.Test

class ChangelogTest {
    @Test fun listsOnlyReleasesAfterLastSeenUpToCurrent() {
        assertEquals(listOf(59, 58, 56), Changelog.unseen(55, 59).map { it.code })
        assertEquals(listOf(59, 58), Changelog.unseen(56, 59).map { it.code })
    }

    @Test fun nothingWhenUpToDate() {
        assertEquals(emptyList<Int>(), Changelog.unseen(59, 59).map { it.code })
    }
}
