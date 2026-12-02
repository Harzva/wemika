package com.wangzan101.mika

import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.FeatureFlagsCapsuleTest
import com.wangzan101.mika.settings.ui.SettingsRequirement
import com.wangzan101.mika.settings.ui.SettingsSearchIndex
import com.wangzan101.mika.ui.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BotStudioEditionTest {
    @Test
    fun botStudioDefaultsToPersonalJarvisRootWithoutWechatOrBundledSandbox() {
        assertTrue(BuildConfig.IS_BOT_STUDIO)
        assertEquals("com.botstudio.mobile", BuildConfig.APPLICATION_ID)
        assertEquals(8766, BuildConfig.DEFAULT_MCP_PORT)
        assertTrue(CurrentEdition.isBotStudio)
        assertFalse(CurrentEdition.supportsWechat)
        assertFalse(CurrentEdition.supportsBundledSandbox)
        assertEquals(Route.Personal, CurrentEdition.rootRoute)
        assertTrue(CurrentEdition.defaultPersonalStart)
        assertTrue(CurrentEdition.onDeviceSttBackends.isEmpty())
        assertTrue(FeatureFlags(FeatureFlagsCapsuleTest.MemoryPrefs()).personalStart())
    }

    @Test
    fun botStudioHardGatesPersonalStartAndProactiveEvenIfPrefsDiffer() {
        val prefs = FeatureFlagsCapsuleTest.MemoryPrefs()
        val flags = FeatureFlags(prefs)

        flags.setPersonalStart(false)
        assertTrue(flags.personalStart())

        flags.setProactive(true)
        assertFalse(flags.proactive())
    }

    @Test
    fun botStudioSearchExcludesWechatProactiveAndPersonalStartToggleWhenGated() {
        val botStudioAvailable = SettingsSearchIndex.available(setOf(SettingsRequirement.PersonalStart))
            .map { it.id }
            .toSet()
        assertFalse("wechat" in botStudioAvailable)
        assertFalse("proactive" in botStudioAvailable)
        assertFalse("personal_start" in botStudioAvailable)
        assertTrue("personal" in botStudioAvailable)

        val withWechat = SettingsSearchIndex.available(setOf(SettingsRequirement.Wechat))
            .map { it.id }
            .toSet()
        assertTrue("wechat" in withWechat)
        assertTrue("proactive" in withWechat)
    }
}
