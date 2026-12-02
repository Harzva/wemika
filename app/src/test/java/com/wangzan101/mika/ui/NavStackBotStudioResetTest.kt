package com.wangzan101.mika.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavStackBotStudioResetTest {

    @Test fun resetToChatKeepsPersonalAtRootInBotStudioAndResetsDirectlyInWechat() {
        val botStudioNav = NavStack(listOf(Route.Personal, Route.Plans), rootRoute = Route.Personal)
        val beforeSerial = botStudioNav.resetSerial

        resetNavToChat(botStudioNav)

        assertEquals(Route.Chat, botStudioNav.current)
        assertEquals(listOf(Route.Personal, Route.Chat), botStudioNav.stack)
        assertEquals(beforeSerial + 1, botStudioNav.resetSerial)
        assertTrue(botStudioNav.canGoBack)
        assertTrue(botStudioNav.back())
        assertEquals(listOf(Route.Personal), botStudioNav.stack)
        assertFalse(botStudioNav.canGoBack)

        val wechatNav = NavStack(listOf(Route.Chat, Route.Plans), rootRoute = Route.Chat)
        resetNavToChat(wechatNav)
        assertEquals(listOf(Route.Chat), wechatNav.stack)
        assertFalse(wechatNav.canGoBack)
    }

    @Test fun navResetReturnsToPersonalInBotStudio() {
        val botStudioNav = NavStack(listOf(Route.Personal, Route.Chat, Route.Settings), rootRoute = Route.Personal)
        botStudioNav.reset()
        assertEquals(listOf(Route.Personal), botStudioNav.stack)
        assertFalse(botStudioNav.canGoBack)
    }
}
