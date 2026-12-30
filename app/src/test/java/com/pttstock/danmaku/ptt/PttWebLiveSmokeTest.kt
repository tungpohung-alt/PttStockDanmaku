package com.pttstock.danmaku.ptt

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections

/**
 * Opt-in smoke test against the real ptt.cc website (no login).
 * Run with: ./gradlew testDebugUnitTest -PpttLive=true --info
 */
class PttWebLiveSmokeTest {

    @Before
    fun requireLiveFlag() {
        assumeTrue("Live PTT test skipped (pass -PpttLive=true)", System.getProperty("ptt.live") == "true")
    }

    @Test
    fun baseballIndex_isNewestFirst_andArticleHasPushes() = runBlocking {
        val client = PttWebClient {}
        try {
            val (articles, prev) = client.fetchBoardArticles("Baseball").getOrThrow()
            println("Baseball index: ${articles.size} articles, prev=$prev")
            articles.take(5).forEach { println("  ${if (it.isPinned) "[置底]" else ""}${it.pushCount} ${it.title}") }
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
            println("LIVE +${"%.1f".format(elapsed)}s  ${push.tag.symbol} ${push.author}: ${push.content} (${push.timestamp})")
        }
        try {
            val (results, _) = client.fetchBoardArticles("Stock", keyword = "閒聊").getOrThrow()
            val target = results.firstOrNull { it.title.contains("盤中閒聊") } ?: results.first()
            println("=== Live stream target: ${target.title} (${target.url}) ===")

            // showLatestOnStart = false ensures ONLY brand-new real-time pushes are counted!
            client.start(
                ArticleTarget(board = "Stock", articleUrl = target.url, articleTitle = target.title),
                refreshIntervalSec = 2f,
                showLatestOnStart = false
            )

            val reached = withTimeoutOrNull(20_000L) {
                while (client.status.value.state != ConnectionState.MONITORING) delay(200)
                true
            } ?: false
            println("Status after connect: ${client.status.value.message}, isLiveStreaming=${client.isLiveStreaming()}")
            assertTrue("Should reach MONITORING", reached)
            assertTrue("Should use PTT /v1/longpoll + /poll live streaming", client.isLiveStreaming())

            // Wait up to 40s for brand-new real-time pushes to stream in
            val gotLive = withTimeoutOrNull(40_000L) {
                while (received.isEmpty()) delay(250)
                // Keep observing for 15 more seconds to verify continuous streaming!
                delay(15_000L)
                true
            } ?: false

            println("TOTAL brand-new live pushes received: ${received.size}")
            println("Final status: ${client.status.value.message}")
            assertEquals("Stream must remain in MONITORING without HTTP errors", ConnectionState.MONITORING, client.status.value.state)
            assertTrue("Should receive brand-new live pushes within 40s on hot Stock chat thread", gotLive && received.isNotEmpty())

            // Ensure stop terminates immediately
            client.stop()
            val countAtStop = received.size
            delay(3_000L)
            assertEquals(ConnectionState.IDLE, client.status.value.state)
            assertEquals(countAtStop, received.size)
        } finally {
            client.destroy()
        }
    }
}
