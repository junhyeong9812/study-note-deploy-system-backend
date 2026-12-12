package xyz.junproject.backend.sync.usecase

import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.indexing.usecase.IndexingService
import xyz.junproject.backend.progress.LogCapture
import java.nio.file.Files

/**
 * 동기화의 끝 로그가 임베딩한 조각과 재사용한 조각의 수를 따로 적는다 — 명세 `indexing-speed` 2절의 마지막 줄.
 * 기존 칸(`sha` · `files` · `chunks` · 걸린 시간)의 이름과 차례는 그대로이고, 동기화 상태의 `last_result` 꼴도 그대로다.
 */
class SyncReusedChunksLogTest {
    private val logs = LogCapture()

    @AfterEach fun closeLogs() = logs.close()

    @Test
    fun `동기화 로그에 재사용한 조각의 수가 나온다`() {
        val git = mockk<SourceControlPort>()
        every { git.syncToRemoteHead() } returns "head77"
        every { git.changedMarkdown(any(), any()) } returns listOf('M' to "cs/x/2-summary.md", 'M' to "cs/x/3-answer.md")
        every { git.historyState() } returns HistoryState(shallow = false, problem = null)
        val indexing = mockk<IndexingService>(relaxed = true)
        every { indexing.indexPaths(any(), any(), any(), any()) } returns IndexingService.IndexResult(chunks = 7, embeddedChunks = 2, reusedChunks = 5)
        val service = SyncService(git, indexing, mockk(relaxed = true), logs.requestLog, mockk(relaxed = true))
        val field = SyncService::class.java.getDeclaredField("stateFile")
        field.isAccessible = true
        field.set(service, Files.createTempDirectory("sync-log").resolve("last_sha").toFile().also { it.writeText("prev11") })

        assertTrue(service.requestSync("req-sync-log", "head77") is SyncService.Decision.Started)
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline && (service.status()["last_result"] as Map<*, *>)["outcome"] == null) Thread.sleep(20)

        val okLines = logs.lines.filter { it.contains("sync ok") }
        assertEquals(1, okLines.size, "끝 로그가 하나가 아니다: ${logs.lines}")
        assertTrue(Regex("""req-sync-log:[^:]+:sync ok sha=head77 files=2 chunks=7 embedded=2 reused=5 \d+ms$""").containsMatchIn(okLines.single()),
            "끝 로그의 꼴이 다르다: ${okLines.single()}")
        val result = service.status()["last_result"] as Map<*, *>
        assertEquals(setOf("outcome", "sha", "files", "chunks", "took_ms"), result.keys, "동기화 결과의 꼴이 바뀌었다: $result")
        assertEquals(7, result["chunks"])
    }
}
