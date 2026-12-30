package io.github.kniv001.apkworkbench.core.session

import org.junit.Assert.*
import org.junit.Test

class ReplyStreamTest {
    private fun parse(source: String) = ReplyStream().update(source, streaming = false)

    @Test fun identicalDeltasSkippedFramesAndReattachAreLossless() {
        val stream = ReplyStream()
        val source = "## Title\n\n**ok**\n\n```kotlin\nx\nx\n```\nA | B\n---|:--:\na|b\n\nend"
        val expected = listOf(
            ReplyBlock.Text("## Title"),
            ReplyBlock.Text("**ok**"),
            ReplyBlock.Code("kotlin", "x\nx\n"),
            ReplyBlock.Table(listOf("A", "B"), listOf(listOf("a", "b")), "A | B\n---|:--:\na|b\n"),
            ReplyBlock.Text("end"),
        )
        for (step in listOf(1, 2, 5, 27)) {
            for (end in 1..source.length step step) {
                val prefix = source.take(end)
                val blocks = stream.update(prefix, true)
                assertEquals(ReplyStream().update(prefix, true), blocks)
                assertSame(blocks, stream.update(prefix, true))
            }
            assertEquals(expected, stream.update(source, false))
        }
        assertEquals(expected, parse(source))
    }

    @Test fun closedBlocksAreReusedWhileTheTailGrowsOrIsCancelled() {
        val stream = ReplyStream()
        val source = "Normal\n\n~~~xml\n<u>**literal**</u>"
        val first = stream.update(source, true)
        val latest = stream.update("$source!", true)
        val stopped = stream.update("$source!", false)
        assertSame(first.first(), latest.first())
        assertSame(first.first(), stopped.first())
        assertEquals(ReplyBlock.Code("xml", "<u>**literal**</u>!"), stopped.last())
        assertEquals(stopped, parse("$source!"))
        assertEquals(listOf(ReplyBlock.Text("new")), stream.update("new", true))
    }

    @Test fun longFencesAndCrlfDoNotStripInnerMarkdownOrPipes() {
        val literal = "```sh\r\na|b\r\n---|---\r\n```\r\n"
        val source = "````md sample\r\n" + literal + "````  \r\nok"
        assertEquals(listOf(ReplyBlock.Code("md", literal), ReplyBlock.Text("ok")), parse(source))
        assertEquals(ReplyBlock.Code("", "1\n"), parse("```\n1\n```").single())
    }

    @Test fun tableGrammarPreservesSourceAndDoesNotSwallowFollowingText() {
        val raw = "|Name|Value|\n|:---|---:|\n|a\\|b|`one|two`|\n"
        val blocks = parse("summary\n" + raw + "done\n```sh\nok\n```")
        val table = blocks[1] as ReplyBlock.Table
        assertEquals(raw, table.source)
        assertEquals(listOf("Name", "Value"), table.header)
        assertEquals(tableCells("|a\\|b|`one|two`|"), table.rows.single())
        assertEquals(ReplyBlock.Text("done"), blocks[2])
        assertEquals(ReplyBlock.Code("sh", "ok\n"), blocks.last())
        assertEquals(listOf("a\\|b", "`one|two`"), tableCells("|a\\|b|`one|two`|"))
        assertEquals(listOf("a", "", "c"), tableCells("a||c"))
    }

    @Test fun plainPipesAndMalformedOrExcessiveColumnsRemainReadable() {
        val many = "a|".repeat(13) + "\n" + "---|".repeat(13)
        for (source in listOf("cat f | grep v", "x|y\n-|z", "x|y\n-|-|-", many, "a\n---")) {
            assertEquals(ReplyBlock.Text(source), parse(source).single())
        }
    }

    @Test fun budgetKeepsTheTailAsText() {
        val source = "entry\n\n".repeat(1000) + "tail"
        val blocks = parse(source)
        assertEquals(48, blocks.size)
        assertEquals(ReplyBlock.Text(source.removePrefix("entry\n\n".repeat(47)), literal = true), blocks.last())
    }

    @Test fun exhaustedBudgetNeverHidesAnOpeningFenceOrSwallowsLaterProse() {
        for (tail in listOf("```kt\nval x = 1\n```\ntext", "a|b\n-|-\n1|2\ntext")) {
            val source = "item\n\n".repeat(46) + "intro\n" + tail
            assertEquals(ReplyBlock.Text(tail, literal = true), parse(source).last())
        }
    }

    @Test fun rowsRemainImmutableAcrossAppendingAndRestart() {
        val stream = ReplyStream()
        val source = "a|b\n-|-\n1|2\n"
        val table = stream.update(source, true).single() as ReplyBlock.Table
        val more = stream.update(source + "3|4\n", true).single() as ReplyBlock.Table
        assertSame(table.rows.first(), more.rows.first())
        stream.update("changed", false)
        assertEquals(listOf(listOf("1", "2")), table.rows)
        assertEquals(2, more.rows.size)
    }

    @Test fun tableTailAndCodeBodyAreAvailableBeforeCompletion() {
        val stream = ReplyStream()
        val source = "a|b\n-|-\n1|"
        val partial = stream.update(source, true).single() as ReplyBlock.Table
        assertEquals(source, partial.source)
        assertEquals(listOf("1"), partial.rows.single())
        val code = "$source\n```\nfun"
        assertEquals(ReplyBlock.Code("", "fun"), stream.update(code, true).last())
        assertEquals(ReplyBlock.Code("", "fun\n"), stream.update(code + "\n```", true).last())
    }
}
