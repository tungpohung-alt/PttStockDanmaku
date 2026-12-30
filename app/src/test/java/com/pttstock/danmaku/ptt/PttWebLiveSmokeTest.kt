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
 * Run with: ./gradlew testDebugUnitTest -PpttLive=true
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
    fun monitoringSession_reachesMonitoringAndEmitsInitialPushes() = runBlocking {
        val received = Collections.synchronizedList(mutableListOf<PttPush>())
        val client = PttWebClient { received.add(it) }
        try {
            // Pick a recent Baseball article that already has pushes
            val (articles, _) = client.fetchBoardArticles("Baseball").getOrThrow()
            val target = articles.filterNot { it.isPinned }
                .firstOrNull { (it.pushCount.toIntOrNull() ?: 0) >= 10 || it.pushCount == "爆" }
                ?: articles.first()
            println("Monitoring: ${target.title} (${target.url})")

            client.start(
                ArticleTarget(board = "Baseball", articleUrl = target.url, articleTitle = target.title),
                refreshIntervalSec = 3f,
                showLatestOnStart = true
            )

            val reached = withTimeoutOrNull(20_000L) {
                while (client.status.value.state != ConnectionState.MONITORING) delay(200)
                true
            } ?: false
            println("Status: ${client.status.value}")
            assertTrue("Should reach MONITORING", reached)

            // Let a second poll happen; dedup must not re-emit the same pushes
            delay(4_000L)
            println("Received ${received.size} pushes:")
            received.forEach { println("  ${it.tag.symbol} ${it.author}: ${it.content} (${it.timestamp})") }
            assertTrue(received.size in 1..64)
            val keys = received.map { "${it.author}|${it.content}|${it.timestamp}|${it.lineNumber}" }
            assertEquals("No duplicate emissions", keys.size, keys.toSet().size)

            // Stop must take effect immediately: status IDLE and no more pushes afterwards
            client.stop()
            val countAtStop = received.size
            delay(4_000L)
            assertEquals(ConnectionState.IDLE, client.status.value.state)
            assertEquals(countAtStop, received.size)
        } finally {
            client.destroy()
        }
    }
}
