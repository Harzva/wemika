package com.wangzan101.mika.ui

import com.wangzan101.mika.CurrentEdition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguagePromptLaunchGuardTest {

    @Test fun botStudioSuppressesColdStartLanguagePromptEvenWhenUnpromptedAndNoOnboarding() {
        assertFalse(shouldPromptLanguageOnLaunch(isBotStudio = true, hasPrompted = false, onboardingActive = false))
        assertFalse(shouldPromptLanguageOnLaunch(isBotStudio = true, hasPrompted = true, onboardingActive = false))
        assertFalse(shouldPromptLanguageOnLaunch(isBotStudio = true, hasPrompted = false, onboardingActive = true))
    }

    @Test fun wechatAllowsLanguagePromptWhenUnpromptedAndOnboardingInactive() {
        assertTrue(shouldPromptLanguageOnLaunch(isBotStudio = false, hasPrompted = false, onboardingActive = false))
        assertFalse(shouldPromptLanguageOnLaunch(isBotStudio = false, hasPrompted = true, onboardingActive = false))
        assertFalse(shouldPromptLanguageOnLaunch(isBotStudio = false, hasPrompted = false, onboardingActive = true))
    }

    @Test fun currentEditionMatchesColdStartLanguagePromptPolicy() {
        assertEquals(
            !CurrentEdition.isBotStudio,
            shouldPromptLanguageOnLaunch(
                isBotStudio = CurrentEdition.isBotStudio,
                hasPrompted = false,
                onboardingActive = false,
            ),
        )
    }
}
