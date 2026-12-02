package com.buenotty.blockfy.feature_whatsnew

import androidx.annotation.StringRes
import com.buenotty.blockfy.R

class Release(val code: Int, val name: String, @StringRes val notes: List<Int>)

object Changelog {
    /** Newest first. Add an entry here with every release that has something the user can see. */
    val releases = listOf(
        Release(59, "1.18.2", listOf(R.string.whatsnew_59_a, R.string.whatsnew_59_b)),
        Release(58, "1.18.1", listOf(R.string.whatsnew_58_a, R.string.whatsnew_58_b)),
        Release(56, "1.17.0", listOf(R.string.whatsnew_56_a, R.string.whatsnew_56_b)),
        Release(55, "1.16.4", listOf(R.string.whatsnew_55_a))
    )

    /** Releases the user has not seen yet, up to the installed one. */
    fun unseen(lastSeen: Int, current: Int): List<Release> =
        releases.filter { it.code > lastSeen && it.code <= current }
}
