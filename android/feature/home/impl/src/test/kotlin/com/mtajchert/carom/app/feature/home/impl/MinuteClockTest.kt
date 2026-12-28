package com.mtajchert.carom.app.feature.home.impl

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mtajchert.carom.app.core.ui.rememberMinuteClock
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MinuteClockTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `the clock moves once a minute while the screen is open`() {
        var time = 1_000L
        var seen = 0L
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent { seen = rememberMinuteClock { time } }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(1_000L, seen)

        time = 61_000L
        composeRule.mainClock.advanceTimeBy(30_000)
        assertEquals(1_000L, seen)
        composeRule.mainClock.advanceTimeBy(31_000)
        assertEquals(61_000L, seen)
    }
}
