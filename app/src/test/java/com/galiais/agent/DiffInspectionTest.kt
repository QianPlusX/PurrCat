package com.galiais.agent

import com.galiais.agent.engine.*
import com.galiais.agent.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import kotlin.system.measureNanoTime

class DiffInspectionTest {
    private fun edit(id: String, path: String = "$id.kt") = TimelineItem.FileEdit(id,
        listOf(FileDiff(path, "update", "@@ -1 +1 @@\n-old\n+new\n")), ItemStatus.COMPLETED)

    @Test fun claudeStructuredPatchRendersRealFileLineNumbers() {
        val patch = org.json.JSONArray().put(org.json.JSONObject()
            .put("oldStart", 10).put("oldLines", 3)
            .put("newStart", 10).put("newLines", 4)
            .put("lines", org.json.JSONArray().put(" context").put("-old line").put("+new line").put("+added").put(" tail")))
        val rendered = unifiedDiffFromStructuredPatch("src/a.kt", patch)!!
        assertTrue(rendered.startsWith("--- a/src/a.kt\n+++ b/src/a.kt\n"))
        assertTrue(rendered.contains("@@ -10,3 +10,4 @@\n context\n-old line\n+new line\n+added\n tail"))
        assertNull(unifiedDiffFromStructuredPatch("src/a.kt", org.json.JSONArray()))
        assertNull(unifiedDiffFromStructuredPatch("src/a.kt", org.json.JSONArray().put(org.json.JSONObject().put("lines", org.json.JSONArray()))))
        assertEquals(11, indexDiff(rendered).summary.firstChangedLine)
    }

    @Test fun statisticsAndRowsAgreeForHeaderLikeContentAndMultipleFiles() {
        val diff = "--- a/one\n+++ b/one\n@@ -8,2 +8,2 @@\n--- literal\n+++ literal\n context\n" +
            "diff --git a/two b/two\n--- a/two\n+++ b/two\n@@ -0,0 +1,1 @@\n+created\n"
        val indexed = indexDiff(diff)
        assertEquals(2 to 1, diffStats(diff))
        assertEquals(8, indexed.summary.firstChangedLine)
        assertEquals("-- literal", indexed[1].text)
        assertEquals(8, indexed[1].oldNumber)
        assertEquals("++ literal", indexed[2].text)
        assertEquals(8, indexed[2].newNumber)
        assertEquals("created", indexed[indexed.size - 1].text)
        assertEquals(1, indexed[indexed.size - 1].newNumber)
        assertEquals(9, indexed.summary.maxLineNumber)
    }

    @Test fun equalHashAndLengthNeverShareTheWrongStatistics() {
        val prefix = "--- a/long-file-name.kt\n+++ b/long-file-name.kt\n@@ -1 +1 @@\n"
        val addition = prefix + "+~"
        val removal = prefix + "-@"
        assertEquals(addition.hashCode(), removal.hashCode())
        assertEquals(addition.length, removal.length)
        assertEquals(addition.take(24), removal.take(24))
        assertEquals(1 to 0, diffStats(addition))
        assertEquals(0 to 1, diffStats(removal))
    }

    @Test(timeout = 10_000) fun largeDiffKeepsAllRowsAddressableBeyondTheOld800LineLimit() {
        val count = 100_000
        val source = buildString {
            append("@@ -0,0 +1,$count @@\n")
            repeat(count) { append("+line_").append(it + 1).append('\n') }
        }
        lateinit var index: IndexedDiff
        val elapsed = measureNanoTime { index = indexDiff(source) }
        assertEquals(count + 1, index.size)
        assertEquals(count, index.summary.added)
        assertEquals("line_100000", index[100_000].text)
        assertEquals(100_000, index[100_000].newNumber)
        assertEquals("line_801", index[801].text)
        assertSame(source, index.source)
        println("DIFF_BENCH index_100000_lines_ms=${elapsed / 1_000_000}")
    }

    @Test(timeout = 10_000) fun manyFilesCanBeListedBeforeStatisticsAreScanned() {
        val changes = (1..1500).map { file -> FileDiff("src/file_$file.kt", "update", buildString {
            append("@@ -0,0 +1,400 @@\n")
            repeat(400) { append("+file_").append(file).append("_line_").append(it).append('\n') }
        }) }
        lateinit var groups: List<DiffFileGroup>
        val grouping = measureNanoTime { groups = groupDiffFiles(changes) }
        assertEquals(1500, groups.size)
        assertSame(changes.last(), groups.last().changes.single())
        val cache = DiffOverviewStats()
        val statistics = measureNanoTime { assertEquals(600_000 to 0, cache.totals(changes)) }
        val repeated = measureNanoTime { assertEquals(600_000 to 0, cache.totals(changes)) }
        println("DIFF_BENCH files=1500 lines=600000 list_ms=${grouping / 1_000_000} stats_ms=${statistics / 1_000_000} cached_ms=${repeated / 1_000_000}")
    }

    @Test fun groupingPreservesRepeatedEditsAndStatisticsUpdateWhenTextChanges() {
        val first = FileDiff("same.kt", "update", "@@ -1 +1 @@\n-old\n+new\n")
        val second = first.copy(diff = "@@ -0,0 +1,2 @@\n+a\n+b\n")
        val groups = groupDiffFiles(listOf(first, second))
        assertEquals(listOf(first, second), groups.single().changes)
        val cache = DiffOverviewStats()
        assertEquals(1 to 1, cache.totals(listOf(first)))
        assertEquals(3 to 1, cache.totals(listOf(first, second)))
    }

    @Test fun cancelledIndexingStopsBeforeFinishingLargeInput() {
        var checkpoints = 0
        val diff = "@@ -0,0 +1,10000 @@\n" + "+line\n".repeat(10_000)
        try {
            indexDiff(diff) { if (++checkpoints == 2) throw CancellationException("closed") }
            fail("Indexing continued after cancellation")
        } catch (_: CancellationException) { assertEquals(2, checkpoints) }
    }

    @Test fun historyPublishesEveryPageAndReopeningReusesOnlyFileEdits() = runBlocking {
        val cache = DiffHistoryCache()
        val published = mutableListOf<List<FileDiff>>()
        var requests = 0
        val loader: suspend (String) -> ConversationHistoryPage = { cursor ->
            requests++
            when (cursor) {
                "recent" -> ConversationHistoryPage(listOf(edit("middle"), edit("already-loaded"), TimelineItem.AgentMessage("reply", "large response")), "older")
                else -> {
                    assertEquals(1, published.size) // The first page is usable before this request finishes.
                    ConversationHistoryPage(listOf(edit("old"), edit("middle")), null)
                }
            }
        }
        cache.read("recent", setOf("already-loaded"), loader) { changes, count ->
            assertEquals(published.size + 1, count)
            published += changes
        }
        assertEquals(listOf("middle.kt"), published.first().map { it.path })
        assertEquals(listOf("old.kt", "middle.kt"), published.last().map { it.path })
        cache.read("recent", setOf("already-loaded"), loader) { _, _ -> }
        assertEquals(2, requests)
    }

    @Test fun historyFailureKeepsPublishedFilesAndRetryDoesNotReloadSuccessfulPages() = runBlocking {
        val cache = DiffHistoryCache()
        var firstLoads = 0
        var published = emptyList<FileDiff>()
        try {
            cache.read("first", emptySet(), { cursor ->
                if (cursor != "first") error("offline")
                firstLoads++
                ConversationHistoryPage(listOf(edit("first")), "next")
            }) { changes, _ -> published = changes }
            fail("Expected the fetch failure")
        } catch (_: IllegalStateException) { assertEquals("first.kt", published.single().path) }
        cache.read("first", emptySet(), { cursor ->
            assertEquals("next", cursor)
            ConversationHistoryPage(listOf(edit("older")), null)
        }) { changes, _ -> published = changes }
        assertEquals(1, firstLoads)
        assertEquals(listOf("older.kt", "first.kt"), published.map { it.path })
    }

    @Test fun closingInspectionCancelsPendingLoadAndKeepsCompletedPageCache() = runBlocking {
        val cache = DiffHistoryCache()
        val fetchingNext = CompletableDeferred<Unit>()
        val job = launch {
            cache.read("first", emptySet(), { cursor ->
                if (cursor == "first") ConversationHistoryPage(listOf(edit("recent")), "next")
                else { fetchingNext.complete(Unit); awaitCancellation() }
            }) { _, _ -> }
        }
        fetchingNext.await()
        job.cancelAndJoin()
        var requests = 0
        cache.read("first", emptySet(), { cursor ->
            assertEquals("next", cursor)
            requests++
            ConversationHistoryPage(emptyList(), null)
        }) { _, _ -> }
        assertEquals(1, requests)
    }

    @Test fun historyCursorCyclesFailInsteadOfLoadingForever() = runBlocking {
        val cache = DiffHistoryCache()
        var requests = 0
        try {
            cache.read("same", emptySet(), {
                requests++
                ConversationHistoryPage(emptyList(), "same")
            }) { _, _ -> }
            fail("Expected invalid pagination to stop")
        } catch (_: IllegalStateException) { assertEquals(1, requests) }
    }

    @Test fun syncedHorizontalScrollControllerPansMonotonicallyWithoutSnapBack() {
        val ctrl = SyncedHorizontalScrollController(initialContentWidthPx = 200)
        ctrl.reportViewportWidth(300)
        assertEquals(0f, ctrl.maxScrollPx, 0.01f)
        assertFalse(ctrl.canScrollForward)
        assertFalse(ctrl.canScrollBackward)
        assertEquals(0f, ctrl.consumeDelta(50f), 0.01f)

        // Wide row enters viewport -> unlocks exact pan range
        ctrl.reportContentWidth(900)
        assertEquals(600f, ctrl.maxScrollPx, 0.01f)
        assertTrue(ctrl.canScrollForward)
        assertFalse(ctrl.canScrollBackward)

        assertEquals(250f, ctrl.consumeDelta(250f), 0.01f)
        assertEquals(250f, ctrl.scrollPx, 0.01f)
        assertTrue(ctrl.canScrollForward)
        assertTrue(ctrl.canScrollBackward)

        // Short row enters LazyColumn -> MUST NOT shrink maxScrollPx or snap scroll back to 0
        ctrl.reportContentWidth(120)
        assertEquals(600f, ctrl.maxScrollPx, 0.01f)
        assertEquals(250f, ctrl.clampedScrollPx(), 0.01f)

        // Overscroll past right edge clamps cleanly and reports exact consumed delta
        assertEquals(350f, ctrl.consumeDelta(500f), 0.01f)
        assertEquals(600f, ctrl.scrollPx, 0.01f)
        assertFalse(ctrl.canScrollForward)
        assertTrue(ctrl.canScrollBackward)

        // Scrolling back left clamps at 0
        assertEquals(-600f, ctrl.consumeDelta(-999f), 0.01f)
        assertEquals(0f, ctrl.scrollPx, 0.01f)
        assertFalse(ctrl.canScrollBackward)

        ctrl.consumeDelta(120f)
        ctrl.reset()
        assertEquals(0f, ctrl.scrollPx, 0.01f)
    }

    @Test fun diffColumnEstimatorsHandleTabsCjkAndIgnorePathologicalLines() {
        assertEquals(4 + 3 + 4, estimateTextDisplayColumns("\tabc中文"))
        val hugeLine = "x".repeat(MAX_SYNC_PAN_LINE_CHARS + 200)
        val sampleLine = "    val codeSuccess = Color(0xFF2E7D32)"
        val diff = "@@ -1,3 +1,3 @@ very long hunk context header that should not inflate code scroll width\n" +
            "-short\n" +
            "+$sampleLine\n" +
            "+$hugeLine\n"
        val indexed = indexDiff(diff)
        assertEquals(sampleLine.length, estimateDiffMaxDisplayColumns(indexed, indexed.size))

        val pairLines = listOf(
            '-' to "val count = 1",
            '+' to "val count = 42",
            ' ' to "end",
        )
        assertEquals(14, estimatePairDiffMaxDisplayColumns(pairLines))
        assertEquals(12..12, pairedInlineHighlightForPairRow(pairLines, 0))
        assertEquals(12..13, pairedInlineHighlightForPairRow(pairLines, 1))
        assertNull(pairedInlineHighlightForPairRow(pairLines, 2))
    }

    @Test fun allDiffAndLazyCodeViewersUseUnifiedSyncedHorizontalScrollInsteadOfPerRowScroll() {
        val repoRoot = listOf(java.io.File("."), java.io.File("..")).first { java.io.File(it, "app/src/main/java").isDirectory }
        val diffViewSrc = java.io.File(repoRoot, "app/src/main/java/com/galiais/agent/ui/DiffView.kt").readText()
        val rowBlock = diffViewSrc.substringAfter("private fun DiffRowItem(")
        assertFalse(
            "DiffRowItem and LinePairDiffBox must never attach independent horizontalScroll(rememberScrollState()) per row",
            rowBlock.contains("horizontalScroll("),
        )
        assertTrue("DiffView must wire container-level syncedHorizontalContainer", diffViewSrc.contains("syncedHorizontalContainer("))
        assertTrue("DiffRowItem must pan via syncedHorizontalViewport", rowBlock.contains("syncedHorizontalViewport("))

        val fileDialogsSrc = java.io.File(repoRoot, "app/src/main/java/com/galiais/agent/ui/files/FileDialogs.kt").readText()
        assertTrue("TwoFileDiffSheet must delegate to LinePairDiffBox", fileDialogsSrc.contains("LinePairDiffBox("))
        assertFalse("FileDialogs must not render per-line CodeContent inside diff rows", fileDialogsSrc.contains("CodeContent("))

        val editorSrc = java.io.File(repoRoot, "app/src/main/java/com/galiais/agent/ui/files/CodeEditorScreen.kt").readText()
        assertTrue("CodeEditorScreen conflict diff must delegate to LinePairDiffBox", editorSrc.contains("LinePairDiffBox("))
        assertFalse("CodeEditorScreen must not render per-line CodeContent inside conflict diff", editorSrc.contains("CodeContent("))

        val lazyCodeSrc = java.io.File(repoRoot, "app/src/main/java/com/galiais/agent/ui/LazyCodeContent.kt").readText()
        assertTrue("LazyCodeContent must use SyncedHorizontalScrollController", lazyCodeSrc.contains("SyncedHorizontalScrollController("))
        assertFalse("LazyCodeContent must not attach per-row horizontalScroll", lazyCodeSrc.contains(".horizontalScroll("))
    }
}
