package com.buenotty.blockfy.feature_accessibility

/**
 * Stops the redirect from looping. A blocked section sends the user to another tab; if that
 * keeps happening in a short window, the app is closed to the home screen instead.
 */
class RedirectGuard(private val maxInAppAttempts: Int = 3, private val windowMillis: Long = 4000L) {
    enum class Action { REDIRECT_IN_APP, EXIT_TO_HOME }

    private var attempts = 0
    private var windowStartElapsed = 0L

    fun recordAttempt(nowElapsed: Long): Action {
        if (attempts == 0 || nowElapsed - windowStartElapsed > windowMillis) {
            windowStartElapsed = nowElapsed
            attempts = 1
            return Action.REDIRECT_IN_APP
        }
        attempts++
        if (attempts <= maxInAppAttempts) return Action.REDIRECT_IN_APP
        reset()
        return Action.EXIT_TO_HOME
    }

    fun reset() {
        attempts = 0
        windowStartElapsed = 0L
    }
}
