package com.mtajchert.carom.app.navigation

import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.activity.compose.setContent
import com.mtajchert.carom.app.MainActivity
import com.mtajchert.carom.app.core.designsystem.theme.CaromTheme
import com.mtajchert.carom.app.core.protocol.Identity
import com.mtajchert.carom.app.core.protocol.Protocol
import com.mtajchert.carom.app.core.security.SecretVault
import com.mtajchert.carom.app.core.security.di.SecurityModule
import com.mtajchert.carom.app.core.testing.security.InMemorySecretVault
import dagger.hilt.android.testing.BindValue
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import dagger.hilt.android.testing.UninstallModules
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Launches the real MainActivity with the real Hilt graph on Robolectric. A fresh install has no
 * keys, so it starts in onboarding. Home-based tests swap in a nav host that starts on Home;
 * every destination is reachable and Back returns to Home. The vault is in memory, because
 * Robolectric has no Android Keystore to store a paired phone's keys with.
 */
@HiltAndroidTest
@UninstallModules(SecurityModule::class)
@RunWith(AndroidJUnit4::class)
@Config(application = HiltTestApplication::class)
class AppNavigationTest {

    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @BindValue
    @JvmField
    val vault: SecretVault = InMemorySecretVault()

    @Before
    fun setUp() {
        hiltRule.inject()
    }

    @Test
    fun `a fresh install starts in onboarding and Back walks its steps`() {
        awaitText("Welcome to Carom").assertIsDisplayed()
        awaitText("Get started").performClick()
        awaitText("Scan your code").assertIsDisplayed()
        back()
        awaitText("Welcome to Carom").assertIsDisplayed()
        back()
        awaitText("Welcome to Carom").assertIsDisplayed()
    }

    @Test
    fun `Home offers setup and opens onboarding`() {
        startOnHome()
        awaitText("Connect this phone").assertIsDisplayed()
        awaitText("Set up Carom").performClick()
        awaitText("Welcome to Carom").assertIsDisplayed()
        back()
        awaitText("Connect this phone").assertIsDisplayed()
    }

    @Test
    fun `settings open from Home and show the toggles`() {
        startOnPairedHome()
        composeRule.onNodeWithContentDescription("Settings").performClick()
        awaitText("Pause notification forwarding").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Navigate back").performClick()
        awaitText("Add a device").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `settings hold the forwarding switches and open the Apps and Clipboard screens`() {
        startOnPairedHome()
        composeRule.onNodeWithContentDescription("Settings").performClick()
        awaitText("Only when screen is locked or off").performScrollTo().assertIsDisplayed()
        awaitText("Apps").performScrollTo().performClick()
        awaitText("No apps yet").assertIsDisplayed()
        back()
        awaitText("Clipboard").performScrollTo().performClick()
        awaitText("Show a notification when a clipboard arrives").performScrollTo().assertIsDisplayed()
        back()
        awaitText("Pause notification forwarding").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `settings of an unpaired phone offer setup and open onboarding`() {
        startOnHome()
        composeRule.onNodeWithContentDescription("Settings").performClick()
        awaitText("This phone is not connected to a Hub.").assertIsDisplayed()
        composeRule.onNodeWithText("Pause notification forwarding").assertDoesNotExist()
        awaitText("Set up Carom").performClick()
        awaitText("Welcome to Carom").assertIsDisplayed()
        back()
        awaitText("This phone is not connected to a Hub.").assertIsDisplayed()
    }

    @Test
    fun `back on Home keeps Home on screen`() {
        startOnHome()
        back()
        awaitText("Connect this phone").assertIsDisplayed()
    }

    /** Replaces the activity's content with a nav host that starts on Home and waits for [firstText]. */
    private fun startOnHome(firstText: String = "Connect this phone") {
        composeRule.runOnUiThread {
            composeRule.activity.setContent { CaromTheme { CaromNavHost(needsOnboarding = false) } }
        }
        // Home loads the session first.
        awaitText(firstText)
    }

    private fun startOnPairedHome() {
        runBlocking {
            vault.update {
                it.copy(identity = Identity.generate(), deviceToken = "token", hubUrl = "https://hub.example.test")
                    .withGroupKey(kv = 1, key = ByteArray(Protocol.KEY_LENGTH), now = 0)
            }
        }
        startOnHome(firstText = "Add a device")
    }

    /**
     * Waits until exactly one node shows [text]. Screens load their state and animate in, and the
     * outgoing screen may still be on screen.
     */
    private fun awaitText(text: String): SemanticsNodeInteraction {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
        return composeRule.onNodeWithText(text, useUnmergedTree = true)
    }

    private fun back() {
        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()
    }
}
