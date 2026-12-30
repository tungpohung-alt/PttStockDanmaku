package com.pttstock.danmaku.ptt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PttWebHtmlParserTest {

    @Test
    fun parsePttArticleUrl_extractsBoardAndUpgradesHttps() {
        val result = PttWebHtmlParser.parsePttArticleUrl(
            "快來看這篇 http://www.ptt.cc/bbs/Baseball/M.1798592574.A.072.html 超精彩"
        )
        assertNotNull(result)
        assertEquals("Baseball", result!!.first)
        assertEquals("https://www.ptt.cc/bbs/Baseball/M.1798592574.A.072.html", result.second)

        assertNull(PttWebHtmlParser.parsePttArticleUrl("https://example.com/foo"))
    }

    @Test
    fun normalizeBoardName_stripsInvalidCharacters() {
        assertEquals("C_Chat", PttWebHtmlParser.normalizeBoardName(" C_Chat/! "))
        assertEquals("Gossiping", PttWebHtmlParser.normalizeBoardName("Gossiping"))
    }

    @Test
    fun parseArticleList_separatesPinnedAndRegularNewestFirst() {
        val html = """
            <html><body>
              <div class="btn-group-paging">
                <a class="btn wide" href="/bbs/Baseball/index100.html">&lsaquo; 上頁</a>
                <a class="btn wide disabled">下頁 &rsaquo;</a>
              </div>
              <div class="r-list-container action-bar-margin bbs-screen">
                <div class="r-ent">
                  <div class="nrec"><span class="hl f2">12</span></div>
                  <div class="title"><a href="/bbs/Baseball/M.100.A.001.html">[情報] 舊文章</a></div>
                  <div class="meta"><div class="author">user1</div><div class="date">12/29</div></div>
                </div>
                <div class="r-ent">
                  <div class="nrec"></div>
                  <div class="title">(本文已被刪除) [baduser]</div>
                  <div class="meta"><div class="author">-</div><div class="date">12/29</div></div>
                </div>
                <div class="r-ent">
                  <div class="nrec"><span class="hl f1">爆</span></div>
                  <div class="title"><a href="/bbs/Baseball/M.200.A.002.html">[LIVE] MLB LAD vs NYY</a></div>
                  <div class="meta"><div class="author">mod</div><div class="date">12/30</div></div>
                </div>
                <div class="r-list-sep"></div>
                <div class="r-ent">
                  <div class="nrec"><span class="hl f3">50</span></div>
                  <div class="title"><a href="/bbs/Baseball/M.050.A.999.html">[公告] 板規</a></div>
                  <div class="meta"><div class="author">admin</div><div class="date">1/01</div></div>
                </div>
              </div>
            </body></html>
        """.trimIndent()

        val (articles, prevPageUrl) = PttWebHtmlParser.parseArticleList(html)
        assertEquals(3, articles.size)
        assertTrue(articles[0].isPinned)
        assertEquals("[公告] 板規", articles[0].title)
        assertEquals("[LIVE] MLB LAD vs NYY", articles[1].title)
        assertEquals("爆", articles[1].pushCount)
        assertEquals("[情報] 舊文章", articles[2].title)
        assertEquals("https://www.ptt.cc/bbs/Baseball/index100.html", prevPageUrl)
    }

    @Test
    fun parseArticleList_searchPageNewestFirstStaysNewestFirst() {
        // ptt.cc search pages list newest-first (unlike index pages) - regression test
        val html = """
            <div class="r-list-container action-bar-margin bbs-screen">
              <div class="r-ent"><div class="nrec"></div>
                <div class="title"><a href="/bbs/Baseball/M.1798351189.A.97B.html">[LIVE] 最新的一場</a></div>
                <div class="meta"><div class="author">a</div><div class="date">12/27</div></div></div>
              <div class="r-ent"><div class="nrec"></div>
                <div class="title"><a href="/bbs/Baseball/M.1798264833.A.111.html">[LIVE] 前一場</a></div>
                <div class="meta"><div class="author">b</div><div class="date">12/26</div></div></div>
              <div class="r-ent"><div class="nrec"></div>
                <div class="title"><a href="/bbs/Baseball/M.1797166715.A.222.html">[LIVE] 很久以前</a></div>
                <div class="meta"><div class="author">c</div><div class="date">12/14</div></div></div>
            </div>
        """.trimIndent()

        val (articles, _) = PttWebHtmlParser.parseArticleList(html)
        assertEquals(listOf("[LIVE] 最新的一場", "[LIVE] 前一場", "[LIVE] 很久以前"), articles.map { it.title })
        assertEquals(1798351189L, PttWebHtmlParser.articleEpoch(articles[0].url))
    }

    @Test
    fun parseArticlePage_parsesTitlePushesEntitiesAndLinks() {
        val html = """
            <html>
              <head>
                <meta property="og:title" content="[LIVE] MLB LAD vs NYY - 看板 Baseball - 批踢踢實業坊">
              </head>
              <body>
                <div class="article-metaline">
                  <span class="article-meta-tag">標題</span>
                  <span class="article-meta-value">[LIVE] MLB LAD vs NYY</span>
                </div>
                <div class="push"><span class="hl push-tag">推 </span><span class="f3 hl push-userid">johnwu</span><span class="f3 push-content">: 大谷炸裂 &amp; 全壘打!</span><span class="push-ipdatetime">1.160.1.2 12/30 09:03</span></div>
                <div class="push"><span class="f1 hl push-tag">噓 </span><span class="f3 hl push-userid">nyyfan</span><span class="f3 push-content">: 這球好球帶 &gt;&lt;</span><span class="push-ipdatetime">12/30 09:04</span></div>
                <div class="push"><span class="f1 hl push-tag">→ </span><span class="f3 hl push-userid">imgman</span><span class="f3 push-content">: <a href="https://imgur.com/AbCd123" target="_blank">https://imgur.com/AbCd123</a></span><span class="push-ipdatetime">12/30 09:05</span></div>
              </body>
            </html>
        """.trimIndent()

        val parsed = PttWebHtmlParser.parseArticlePage(html)
        assertEquals("[LIVE] MLB LAD vs NYY", parsed.title)
        assertEquals(3, parsed.pushes.size)

        assertEquals(PushTag.PUSH, parsed.pushes[0].tag)
        assertEquals("johnwu", parsed.pushes[0].author)
        assertEquals("大谷炸裂 & 全壘打!", parsed.pushes[0].content)
        assertEquals("12/30 09:03", parsed.pushes[0].timestamp)

        assertEquals(PushTag.BOO, parsed.pushes[1].tag)
        assertEquals("這球好球帶 ><", parsed.pushes[1].content)

        assertEquals(PushTag.ARROW, parsed.pushes[2].tag)
        assertEquals("https://imgur.com/AbCd123", parsed.pushes[2].content)
    }

    @Test
    fun parseArticlePage_extractsPollingMetadataAndDecodesEntities() {
        val html = """
            <html><body>
              <div id="article-polling"
                   data-pollurl="/poll/Stock/M.1798590603.A.6E9.html?cacheKey=2117-671464102&amp;offset=233692&amp;offset-sig=abc123"
                   data-longpollurl="/v1/longpoll?id=c184b990"
                   data-offset="233692"></div>
            </body></html>
        """.trimIndent()

        val parsed = PttWebHtmlParser.parseArticlePage(html)
        assertNotNull(parsed.pollingMeta)
        val meta = parsed.pollingMeta!!
        assertEquals(
            "https://www.ptt.cc/poll/Stock/M.1798590603.A.6E9.html?cacheKey=2117-671464102&offset=233692&offset-sig=abc123",
            meta.pollUrl
        )
        assertEquals("https://www.ptt.cc/v1/longpoll?id=c184b990", meta.longPollUrl)
        assertEquals(233692L, meta.offset)
        assertEquals(233692L, PttWebHtmlParser.extractPollOffset(meta.pollUrl))

        val refollow = PttWebHtmlParser.buildRefollowPollUrl(meta.pollUrl, "2117-999", 250000L, "sig+/=")
        assertEquals(
            "https://www.ptt.cc/poll/Stock/M.1798590603.A.6E9.html?cacheKey=2117-999&offset=250000&offset-sig=sig%2B%2F%3D",
            refollow
        )
    }

    @Test
    fun parsePushFragment_andIncrementalDeduplicator_avoidOverlapDuplicates() {
        val frag = """
            <div class="push"><span class="hl push-tag">推 </span><span class="f3 hl push-userid">u1</span><span class="f3 push-content">: 買進!</span><span class="push-ipdatetime"> 12/30 11:17</span></div>
            <div class="push"><span class="f1 hl push-tag">→ </span><span class="f3 hl push-userid">u2</span><span class="f3 push-content">: 噴噴噴</span><span class="push-ipdatetime"> 12/30 11:17</span></div>
        """.trimIndent()

        val parsed = PttWebHtmlParser.parsePushFragment(frag, startLineNumber = 100)
        assertEquals(2, parsed.size)
        assertEquals(100, parsed[0].lineNumber)
        assertEquals("u1", parsed[0].author)
        assertEquals("買進!", parsed[0].content)
        assertEquals("12/30 11:17", parsed[0].timestamp)

        val dedup = PttWebPushDeduplicator()
        val p1 = PttPush(PushTag.PUSH, "a", "one", "11:17")
        val p2 = PttPush(PushTag.PUSH, "b", "two", "11:17")
        val p3 = PttPush(PushTag.ARROW, "c", "three", "11:17")
        val p4 = PttPush(PushTag.BOO, "d", "four", "11:18")
        dedup.seedBaseline(listOf(p1, p2))

        // Overlapping chunk containing p2 + genuinely new p3
        assertEquals(listOf(p3), dedup.filterIncremental(listOf(p2, p3)))
        // Identical push repeated cleanly
        assertTrue(dedup.filterIncremental(listOf(p3)).isEmpty())
        // New push + another push with identical content from a different user
        val p4dup = PttPush(PushTag.BOO, "e", "four", "11:18")
        assertEquals(listOf(p4, p4dup), dedup.filterIncremental(listOf(p4, p4dup)))
    }

    @Test
    fun deduplicator_handlesInitialPreviewAppendsAndDeletedEarlierPush() {
        val dedup = PttWebPushDeduplicator()
        val p1 = PttPush(PushTag.PUSH, "a", "one", "09:01")
        val p2 = PttPush(PushTag.PUSH, "b", "two", "09:02")
        val p3 = PttPush(PushTag.ARROW, "c", "three", "09:03")
        val p4 = PttPush(PushTag.BOO, "d", "four", "09:04")

        val first = dedup.diffNewPushes(listOf(p1, p2, p3), initialPreviewCount = 2)
        assertEquals(listOf(p2, p3), first)

        // Same snapshot -> no duplicates
        assertTrue(dedup.diffNewPushes(listOf(p1, p2, p3), initialPreviewCount = 2).isEmpty())

        // Earlier push deleted while a new push p4 arrives -> emit only p4!
        val afterDeleteAndAppend = dedup.diffNewPushes(listOf(p2, p3, p4), initialPreviewCount = 2)
        assertEquals(listOf(p4), afterDeleteAndAppend)

        // Reset with preview = 0 -> emits nothing initially, then emits only newly added
        dedup.reset()
        assertTrue(dedup.diffNewPushes(listOf(p1, p2), initialPreviewCount = 0).isEmpty())
        assertEquals(listOf(p3), dedup.diffNewPushes(listOf(p1, p2, p3), initialPreviewCount = 0))
    }
}
