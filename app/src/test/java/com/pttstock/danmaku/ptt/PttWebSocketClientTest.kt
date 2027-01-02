package com.pttstock.danmaku.ptt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

class PttWebSocketClientTest {

    @Test
    fun formatUsernameForLogin_addsCommaOnlyWhenLengthAtMost11() {
        assertEquals("abc,", PttWebSocketClient.formatUsernameForLogin("abc"))
        assertEquals("elevenchars,", PttWebSocketClient.formatUsernameForLogin("elevenchars"))
        assertEquals("twelvechar12", PttWebSocketClient.formatUsernameForLogin("twelvechar12"))
        assertEquals("twelvechar12", PttWebSocketClient.formatUsernameForLogin("twelvechar12,"))
        assertEquals("user1,", PttWebSocketClient.formatUsernameForLogin(" user1,\r\n"))
    }

    @Test
    fun isSearchNotFoundBanner_onlyChecksBottomTwoLines() {
        val normalTitles = listOf(
            "看板《Stock》",
            "100  [請益] 沒有資金了該怎麼辦",
            " 99  [討論] 找不到比這更好的標的嗎",
            "────────────────────────────────────────",
            "文章選讀  (y)回應 (X)推文"
        )
        assertFalse(PttWebSocketClient.isSearchNotFoundBanner(normalTitles))

        val notFound = listOf(
            "看板《Stock》",
            "────────────────────────────────────────",
            "找不到符合的文章!"
        )
        assertTrue(PttWebSocketClient.isSearchNotFoundBanner(notFound))
    }

    @Test
    fun detectFatalLoginError_handlesAuthRateLimitSessionLimitAnd2FA() {
        assertNotNull(PttWebSocketClient.detectFatalLoginError("密碼不對或無此帳號"))
        assertNotNull(PttWebSocketClient.detectFatalLoginError("登入太頻繁，請稍候"))
        assertNotNull(PttWebSocketClient.detectFatalLoginError("重複登入過多"))
        assertNotNull(PttWebSocketClient.detectFatalLoginError("請輸入聯絡信箱 13 碼驗證碼"))
        assertNull(PttWebSocketClient.detectFatalLoginError("請輸入您的密碼:"))
    }

    @Test
    fun pickCleanerScreen_prefersScreenWithFewerReplacementChars() {
        val garbled = "\uFFFD\uFFFDKX\uFFFDLb\uFFFD"
        val clean = "密碼不對或無此帳號"
        assertEquals(clean, PttWebSocketClient.pickCleanerScreen(garbled, clean))
        assertEquals(clean, PttWebSocketClient.pickCleanerScreen(clean, garbled))
    }

    @Test
    fun encodeForSession_switchesBetweenUtf8AndBig5() {
        val keyword = "/盤中閒聊\r"
        assertArrayEquals(
            keyword.toByteArray(Charsets.UTF_8),
            PttWebSocketClient.encodeForSession(keyword, useUtf8 = true)
        )
        assertArrayEquals(
            keyword.toByteArray(Charset.forName("Big5")),
            PttWebSocketClient.encodeForSession(keyword, useUtf8 = false)
        )
    }
}
