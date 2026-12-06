package com.claudevoice.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeywordMatcherTest {
    private val starts = KeywordMatcher.parseList(KeywordMatcher.DEFAULT_START)
    private val ends = KeywordMatcher.parseList(KeywordMatcher.DEFAULT_END)

    private fun run(vararg utterances: String): List<String> {
        var c = false
        var buf = ""
        val sent = ArrayList<String>()
        for (u in utterances) {
            val s = KeywordMatcher.step(c, buf, u, starts, ends)
            c = s.collecting; buf = s.buffer
            s.send?.let { sent.add(it) }
        }
        return sent
    }

    @Test fun ignoresSpeechWithoutWakeWord() =
        assertEquals(emptyList<String>(), run("hôm nay trời đẹp", "bật tivi lên"))

    @Test fun singleUtterance() =
        assertEquals(listOf("viết cho tôi một bài thơ"), run("Claude ơi viết cho tôi một bài thơ OK Claude"))

    @Test fun spreadOverSeveralUtterances() =
        assertEquals(listOf("viết cho tôi một bài thơ về mùa thu"),
            run("nói chuyện linh tinh", "Claude ơi, viết cho tôi", "một bài thơ", "về mùa thu. OK Claude"))

    @Test fun recogniserSpellingsAndNoDiacritics() {
        assertEquals(listOf("mấy giờ rồi"), run("Cloud ơi mấy giờ rồi ok cloud"))
        assertEquals(listOf("tóm tắt file này"), run("claude oi tóm tắt file này okay claude"))
        assertEquals(listOf("xin chào"), run("CLO ƠI xin chào Ô KÊ CLAUDE"))
    }

    @Test fun textAfterEndIsIgnoredAndTextBeforeStartIsIgnored() =
        assertEquals(listOf("câu hỏi"), run("bla bla Claude ơi câu hỏi OK Claude thêm chữ"))

    @Test fun newStartRestartsMessage() =
        assertEquals(listOf("câu mới"), run("Claude ơi câu cũ", "à không Claude ơi câu mới OK Claude"))

    @Test fun emptyMessageIsNotSent() =
        assertEquals(emptyList<String>(), run("Claude ơi OK Claude"))

    @Test fun twoMessagesInARow() =
        assertEquals(listOf("một", "hai"), run("Claude ơi một OK Claude", "Claude ơi hai OK Claude"))

    @Test fun wordBoundaries() {
        // "cloudy" or "okay cloudflare" must not trigger.
        assertNull(KeywordMatcher.find("trời cloudy ơi", starts))
        assertNull(KeywordMatcher.find("okay cloudflare", ends))
        assertTrue(KeywordMatcher.find("ừ, Claude ơi!", starts) != null)
    }

    @Test fun stripForPushToTalk() {
        assertEquals("mở file", KeywordMatcher.strip("Claude ơi mở file OK Claude", starts, ends))
        assertEquals("mở file", KeywordMatcher.strip("mở file", starts, ends))
    }

    @Test fun normalizeKeepsLength() {
        val s = "Đây là Tiếng Việt ơi ẩm ướt"
        assertEquals(s.length, KeywordMatcher.normalize(s).length)
        assertEquals("day la tieng viet oi am uot", KeywordMatcher.normalize(s))
        assertFalse(KeywordMatcher.normalize(s).contains('ơ'))
    }
}
