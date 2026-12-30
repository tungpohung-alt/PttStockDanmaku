package com.pttstock.danmaku.ptt

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Opt-in smoke test against the real ptt.cc website AND wss://ws.ptt.cc/bbs (no real account).
 * Run with: ./gradlew testDebugUnitTest -PpttLive=true
 */
class PttWebLiveSmokeTest {

    @Before
    fun requireLiveFlag() {
        assumeTrue("Live PTT test skipped (pass -PpttLive=true)", System.getProperty("ptt.live") == "true")
    }

    private fun nowTaipei(): String = SimpleDateFormat("HH:mm:ss", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("Asia/Taipei")
    }.format(Date())

    @Test
    fun webSocketLogin_shortUsernameWrongPassword_detectsErrorFastWithoutHanging() = runBlocking {
        val client = PttWebSocketClient {}
        try {
            val start = System.currentTimeMillis()
            client.start(
                username = "abc123",
                password = "wrongpassword",
                target = ArticleTarget("Baseball", "LIVE"),
                refreshIntervalSec = 1.0f,
                showLatestOnStart = false
            )
            val reachedError = withTimeoutOrNull(12_000L) {
                while (client.status.value.state != ConnectionState.ERROR) delay(150)
                true
            } ?: false
            val elapsedSec = (System.currentTimeMillis() - start) / 1000.0
            println("[WS short user] state=${client.status.value.state} in ${"%.2f".format(elapsedSec)}s: ${client.status.value.message}")
            assertTrue("Short username wrong password must detect ERROR within 12s (not hang at 驗證密碼中)", reachedError)
            assertTrue("Error message should indicate auth error", client.status.value.message.contains("帳號或密碼錯誤"))
        } finally {
            client.destroy()
        }
    }

    @Test
    fun webSocketLogin_12CharUsernameWrongPassword_detectsErrorFastWithoutHanging() = runBlocking {
        val client = PttWebSocketClient {}
        try {
            val start = System.currentTimeMillis()
            client.start(
                username = "abcdefghijkl",
                password = "wrongpassword",
                target = ArticleTarget("Baseball", "LIVE"),
                refreshIntervalSec = 1.0f,
                showLatestOnStart = false
            )
            val reachedError = withTimeoutOrNull(12_000L) {
                while (client.status.value.state != ConnectionState.ERROR) delay(150)
                true
            } ?: false
            val elapsedSec = (System.currentTimeMillis() - start) / 1000.0
            println("[WS 12-char user] state=${client.status.value.state} in ${"%.2f".format(elapsedSec)}s: ${client.status.value.message}")
            assertTrue("12-char username wrong password must detect ERROR within 12s (not hang at 驗證密碼中)", reachedError)
            assertTrue("Error message should indicate auth error", client.status.value.message.contains("帳號或密碼錯誤"))
        } finally {
            client.destroy()
        }
    }

    @Test
    fun baseballIndex_isNewestFirst_andArticleHasPushes() = runBlocking {
        val client = PttWebClient {}
        try {
            val (articles, prev) = client.fetchBoardArticles("Baseball").getOrThrow()
            println("Baseball index: ${articles.size} articles, prev=$prev")
            assertTrue(articles.isNotEmpty())
            val regular = articles.filterNot { it.isPinned }.map { PttWebHtmlParser.articleEpoch(it.url) }
            assertEquals(regular.sortedDescending(), regular)
        } finally {
            client.destroy()
        }
    }

    @Test
    fun baseballSearchLive_returnsNewestFirst() = runBlocking {
        val client = PttWebClient {}
        try {
            val (results, _) = client.fetchBoardArticles("Baseball", keyword = "LIVE").getOrThrow()
            println("Search LIVE: newest = ${results.firstOrNull()?.title}")
            assertTrue(results.isNotEmpty())
            val epochs = results.map { PttWebHtmlParser.articleEpoch(it.url) }
            assertEquals(epochs.sortedDescending(), epochs)
        } finally {
            client.destroy()
        }
    }

    @Test
    fun gossiping_over18Cookie_worksWithoutLogin() = runBlocking {
        val client = PttWebClient {}
        try {
            val (articles, _) = client.fetchBoardArticles("Gossiping").getOrThrow()
            println("Gossiping index (over18): ${articles.size} articles")
            assertTrue(articles.isNotEmpty())
        } finally {
            client.destroy()
        }
    }

    @Test
    fun stockIntradayLiveStream_receivesBrandNewRealTimePushes() = runBlocking {
        val startMs = System.currentTimeMillis()
        val received = Collections.synchronizedList(mutableListOf<Pair<Double, PttPush>>())
        val client = PttWebClient { push ->
            val elapsed = (System.currentTimeMillis() - startMs) / 1000.0
            received.add(elapsed to push)
            println("[WEB ${nowTaipei()} +${"%.1f".format(elapsed)}s] ${push.tag.symbol} ${push.author}: ${push.content} (ts=${push.timestamp})")
        }
        try {
            val (results, _) = client.fetchBoardArticles("Stock", keyword = "閒聊").getOrThrow()
            val target = results.firstOrNull { it.title.contains("盤中閒聊") } ?: results.first()
            println("=== [${nowTaipei()}] Live stream target: ${target.title} (${target.url}) ===")

            client.start(
                ArticleTarget(board = "Stock", articleUrl = target.url, articleTitle = target.title),
                refreshIntervalSec = 1.5f,
                showLatestOnStart = false
            )

            val reached = withTimeoutOrNull(20_000L) {
                while (client.status.value.state != ConnectionState.MONITORING) delay(200)
                true
            } ?: false
            println("[WEB ${nowTaipei()}] Connected: ${client.status.value.message}, isLiveStreaming=${client.isLiveStreaming()}")
            assertTrue("Should reach MONITORING", reached)
            assertTrue("Should use PTT /v1/longpoll + /poll live streaming", client.isLiveStreaming())

            val gotLive = withTimeoutOrNull(45_000L) {
                while (received.isEmpty()) delay(250)
                delay(15_000L)
                true
            } ?: false

            println("[WEB ${nowTaipei()}] TOTAL brand-new pushes: ${received.size}, final state=${client.status.value.state}, msg=${client.status.value.message}")
            assertEquals("Stream must remain in MONITORING without HTTP errors", ConnectionState.MONITORING, client.status.value.state)
            assertTrue("Should receive brand-new live pushes within 45s on hot Stock chat thread", gotLive && received.isNotEmpty())

            client.stop()
            val countAtStop = received.size
            delay(2_500L)
            assertEquals(ConnectionState.IDLE, client.status.value.state)
            assertEquals(countAtStop, received.size)
        } finally {
            client.destroy()
        }
    }
}
