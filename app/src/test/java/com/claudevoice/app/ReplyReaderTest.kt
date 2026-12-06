package com.claudevoice.app

import org.junit.Assert.assertEquals
import org.junit.Test

class ReplyReaderTest {
    private fun readAll(steps: List<String>): String {
        val r = ReplyReader()
        val out = ArrayList<String>()
        steps.forEachIndexed { i, s -> r.next(s, final = i == steps.lastIndex).takeIf { it.isNotEmpty() }?.let { out.add(it) } }
        return out.joinToString("\n")
    }

    private val items = (1..6).map { "$it. Việc số $it cần làm" }

    @Test fun listStreamedItemByItem() {
        val steps = (1..6).map { n -> items.take(n).joinToString("\n") }
        assertEquals(items.joinToString("\n"), readAll(steps))
    }

    @Test fun earlierChunkGrowsInTheMiddle() {
        // The intro paragraph grows after list items already appeared below it.
        val steps = listOf(
            "Đây là\n1. Việc một",
            "Đây là sáu việc.\n1. Việc một\n2. Việc hai",
            "Đây là sáu việc.\n1. Việc một\n2. Việc hai\n3. Việc ba",
        )
        val read = readAll(steps)
        for (s in listOf("sáu việc.", "1. Việc một", "2. Việc hai", "3. Việc ba")) assert(read.contains(s)) { read }
    }

    @Test fun textShrinksThenGrows() {
        val steps = listOf(
            "Câu một. Câu hai. Câu ba",
            "Câu một. Câu hai.", // a view scrolled away for a moment
            "Câu một. Câu hai. Câu ba. Câu bốn.",
        )
        assertEquals("Câu một.\nCâu hai.\nCâu ba.\nCâu bốn.", readAll(steps))
    }

    @Test fun nothingReadTwice() {
        val r = ReplyReader()
        assertEquals("Xin chào.", r.next("Xin chào. Tôi", false))
        assertEquals("", r.next("Xin chào. Tôi", false))
        assertEquals("Tôi là Claude.", r.next("Xin chào. Tôi là Claude.", true))
    }

    @Test fun listNumbersAreNotSentenceEnds() {
        assertEquals(listOf("4. Tạo mã vật tư"), ReplyReader.units("4. Tạo mã vật tư"))
    }
}
