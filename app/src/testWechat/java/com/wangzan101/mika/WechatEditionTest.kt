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

class WechatEditionTest {
    @Test
    fun wechatEditionPreservesChatRootWechatAndSandboxDefaults() {
        assertFalse(BuildConfig.IS_BOT_STUDIO)
        assertFalse(CurrentEdition.isBotStudio)
        assertTrue(CurrentEdition.supportsWechat)
        assertTrue(CurrentEdition.supportsBundledSandbox)
        assertEquals(Route.Chat, CurrentEdition.rootRoute)
        assertFalse(CurrentEdition.defaultPersonalStart)
        assertEquals(1, CurrentEdition.onDeviceSttBackends.size)
        assertFalse(FeatureFlags(FeatureFlagsCapsuleTest.MemoryPrefs()).personalStart())
    }

    @Test
    fun wechatEditionRespectsPersonalStartAndProactivePrefs() {
        val prefs = FeatureFlagsCapsuleTest.MemoryPrefs()
        val flags = FeatureFlags(prefs)

        assertFalse(flags.personalStart())
        flags.setPersonalStart(true)
        assertTrue(flags.personalStart())
        flags.setPersonalStart(false)
        assertFalse(flags.personalStart())

        assertFalse(flags.proactive())
        flags.setProactive(true)
        assertTrue(flags.proactive())
        flags.setProactive(false)
        assertFalse(flags.proactive())
    }

    @Test
    fun wechatEditionSearchIncludesWechatProactiveAndPersonalStartToggle() {
        val wechatAvailable = SettingsSearchIndex.available(
            setOf(SettingsRequirement.Wechat, SettingsRequirement.NonBotStudio),
        ).map { it.id }.toSet()
        assertTrue("wechat" in wechatAvailable)
        assertTrue("proactive" in wechatAvailable)
        assertTrue("personal_start" in wechatAvailable)
    }
}
