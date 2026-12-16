package xyz.junproject.backend.search.usecase

import xyz.junproject.backend.search.domain.RewriteOutcome
import xyz.junproject.backend.search.domain.SearchHit

import io.mockk.mockk
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class SearchServiceTest {
    private val service = SearchService(mockk(relaxed = true), mockk(relaxed = true),
        mockk(relaxed = true), mockk(relaxed = true), tools.jackson.databind.ObjectMapper())

    private fun hit(path: String, score: Double, chunkNo: Int = 0) =
        SearchHit(path, chunkNo, "h", "s", "summary", score)

    @Test
    fun `RRF - 양쪽 랭킹에 다 있는 문서가 위로 온다`() {
        val bm25 = listOf(hit("a.md", 10.0), hit("b.md", 5.0), hit("c.md", 1.0))
        val knn = listOf(hit("c.md", 0.9), hit("a.md", 0.8))
        val merged = service.rrfMerge(listOf(bm25, knn), size = 3)
        assertEquals("a.md", merged[0].path)          // 1위+2위 — 양쪽 상위
        assertTrue(merged.any { it.path == "c.md" })
    }

    @Test
    fun `RRF - 점수 스케일 무관, 순위만 반영`() {
        val big = listOf(hit("x.md", 9999.0))
        val small = listOf(hit("y.md", 0.001))
        val merged = service.rrfMerge(listOf(big, small), size = 2)
        assertEquals(2, merged.size)
        assertEquals(merged[0].score, merged[1].score, 1e-9)   // 각자 1위 → 동점
    }

    @Test
    fun `같은 파일의 다른 청크는 합쳐지지 않는다 - 병합 키는 path#chunk_no`() {
        val bm25 = listOf(hit("a.md", 2.0, chunkNo = 1), hit("a.md", 1.0, chunkNo = 2))
        val merged = service.rrfMerge(listOf(bm25, emptyList()), size = 5)
        assertEquals(2, merged.size)                            // 리뷰 B1 — heading 키였다면 1개로 접힘
    }

    @Test
    fun `임베딩 장애 시 BM25 단독으로 응답한다 - dense_used=false`() {
        val embedding = mockk<QueryEncoder>()
        io.mockk.every { embedding.embedQuery(any()) } throws RuntimeException("down")
        val es = mockk<SearchIndexPort>()
        io.mockk.every { es.search(any()) } returns mapOf("hits" to mapOf("hits" to listOf(
            mapOf("_score" to 1.0, "_source" to mapOf(
                "path" to "a.md", "chunk_no" to 0, "heading" to "h",
                "content" to "c", "doc_kind" to "summary")))))
        val llm = mockk<QueryRewritePort>()
        io.mockk.every { llm.rewrite(any(), any()) } returns RewriteOutcome(used = false)
        val fallbackService = SearchService(embedding, es, llm,
            mockk(relaxed = true), tools.jackson.databind.ObjectMapper())
        val result = fallbackService.search("req-1", "질의", null, null, 5)
        assertEquals(false, result["dense_used"])               // 리뷰 B4 — search() 레벨 검증
        assertEquals(1, (result["results"] as List<*>).size)
    }

    /**
     * 질의 다듬기가 실패하면 다듬지 않고 검색한다(지금의 동작) — 실제 [xyz.junproject.backend.shared.infra.LlmClient] 를 닫힌 포트 · 503 · 답하지 않는
     * 가짜 llm(JDK `HttpServer`)에 잇고 검색 전체를 부른다. 검색은 던지지 않고 `rewrite_used=false` 이며 BM25 의 질의는 받은 질의 그대로다
     */
    @Test
    fun `질의 다듬기가 실패하면 다듬지 않고 검색한다`() {
        val releaseStalled = java.util.concurrent.CountDownLatch(1)
        val servers = mutableListOf<com.sun.net.httpserver.HttpServer>()
        fun fakeLlm(stall: Boolean): String {
            val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 8)
            server.executor = java.util.concurrent.Executors.newCachedThreadPool()
            server.createContext("/rewrite") { exchange ->
                exchange.requestBody.readAllBytes()
                if (stall) releaseStalled.await(30, java.util.concurrent.TimeUnit.SECONDS)
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
            }
            server.start()
            servers += server
            return "http://127.0.0.1:${server.address.port}"
        }
        try {
            val llmUrls = mapOf(
                "닫힌 포트" to "http://127.0.0.1:${java.net.ServerSocket(0).use { it.localPort }}",
                "503" to fakeLlm(stall = false),
                "읽기 시간 초과" to fakeLlm(stall = true),
            )
            val query = "세마포어가 뭐야"
            val wrong = mutableListOf<String>()
            llmUrls.forEach { (name, url) ->
                val bodies = java.util.Collections.synchronizedList(mutableListOf<String>())
                val es = mockk<SearchIndexPort>()
                io.mockk.every { es.search(any()) } answers {
                    bodies += firstArg<String>()
                    mapOf("hits" to mapOf("hits" to listOf(mapOf("_score" to 1.0, "_source" to mapOf(
                        "path" to "a.md", "chunk_no" to 0, "heading" to "h", "content" to "c", "doc_kind" to "summary")))))
                }
                val embedding = mockk<QueryEncoder>()
                io.mockk.every { embedding.embedQuery(any()) } returns listOf(0.1, 0.2)
                val searchService = SearchService(embedding, es, xyz.junproject.backend.shared.infra.LlmClient(mockk(relaxed = true), url),
                    mockk(relaxed = true), tools.jackson.databind.ObjectMapper())
                val result = try { searchService.search("req-search-$name", query, null, null, 5) } catch (error: Exception) {
                    wrong += "$name: 검색이 던졌다 ${error.javaClass.simpleName}"; return@forEach
                }
                if (result["rewrite_used"] != false) wrong += "$name: rewrite_used=${result["rewrite_used"]}"
                if ((result["results"] as List<*>).size != 1) wrong += "$name: 결과 ${result["results"]}"
                val bm25Queries = bodies.map { tools.jackson.databind.ObjectMapper().readTree(it) }.filter { it.has("query") }
                    .map { it.path("query").path("bool").path("must").path(0).path("multi_match").path("query").asString("") }
                if (bm25Queries != listOf(query)) wrong += "$name: BM25 의 질의 $bm25Queries"
            }
            assertEquals(emptyList<String>(), wrong)
        } finally {
            releaseStalled.countDown()
            servers.forEach { it.stop(0) }
        }
    }

    // ---- LLM 서버의 상태(명세 2절 task 04) ----

    /** 질의 다듬기의 가짜 — 부른 수를 세고 [outcome] 을 돌려준다 */
    private class CountingRewrite(val outcome: RewriteOutcome) : QueryRewritePort {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        override fun rewrite(requestId: String, query: String): RewriteOutcome { calls.incrementAndGet(); return outcome }
    }

    /** 한 번의 검색 — 결과 · ES 에 보낸 BM25 의 질의들 · 그 요청의 로그(추적 ID 를 뺀 글) */
    private data class SearchRun(val result: Map<String, Any?>, val bm25Queries: List<String>, val requestLines: List<String>)

    private fun searchOnce(rewrite: QueryRewritePort, state: xyz.junproject.backend.chat.usecase.LlmServerState,
                           logs: xyz.junproject.backend.progress.LogCapture, requestId: String): SearchRun {
        val bodies = java.util.Collections.synchronizedList(mutableListOf<String>())
        val es = mockk<SearchIndexPort>()
        io.mockk.every { es.search(any()) } answers {
            bodies += firstArg<String>()
            mapOf("hits" to mapOf("hits" to listOf(mapOf("_score" to 1.0, "_source" to mapOf(
                "path" to "a.md", "chunk_no" to 0, "heading" to "h", "content" to "c", "doc_kind" to "summary")))))
        }
        val embedding = mockk<QueryEncoder>()
        io.mockk.every { embedding.embedQuery(any()) } returns listOf(0.1, 0.2)
        val keeper = xyz.junproject.backend.chat.usecase.SteeredLlmServer.at(state, logs.requestLog).keeper
        val result = SearchService(embedding, es, rewrite, logs.requestLog, tools.jackson.databind.ObjectMapper(), keeper)
            .search(requestId, "세마포어가 뭐야", null, null, 5)
        val bm25Queries = bodies.map { tools.jackson.databind.ObjectMapper().readTree(it) }.filter { it.has("query") }
            .map { it.path("query").path("bool").path("must").path(0).path("multi_match").path("query").asString("") }
        val lines = logs.lines.filter { it.contains("$requestId:") }.map { it.replace("$requestId:", "<request>:") }
        return SearchRun(result, bm25Queries, lines)
    }

    @Test
    fun `꺼져 있으면 질의 다듬기를 건너뛴다`() {
        xyz.junproject.backend.progress.LogCapture().use { logs ->
            val used = RewriteOutcome(used = true, keywords = listOf("세마포어"), expanded = listOf("semaphore"))
            val skippedRewrite = CountingRewrite(used)
            val skipped = searchOnce(skippedRewrite, xyz.junproject.backend.chat.usecase.LlmServerState.DOWN, logs, "req-search-down")
            assertEquals(0, skippedRewrite.calls.get(), "꺼짐인데 다듬기를 불렀다")
            assertEquals(false, skipped.result["rewrite_used"])
            assertEquals(listOf("세마포어가 뭐야"), skipped.bm25Queries)
            val skipLines = skipped.requestLines.filter { it.contains("rewrite skipped") }
            assertEquals(1, skipLines.size, "${skipped.requestLines}")
            assertTrue(Regex("^INFO <request>:[^:]+:rewrite skipped: llm server down$").matches(skipLines.single()), skipLines.single())

            // 결과는 다듬기가 실패했을 때(켜짐 + 다듬기가 물러남)와 같은 꼴 — 나란히
            val failedRewrite = CountingRewrite(RewriteOutcome(used = false))
            val failed = searchOnce(failedRewrite, xyz.junproject.backend.chat.usecase.LlmServerState.UP, logs, "req-search-failed")
            assertEquals(1, failedRewrite.calls.get())
            assertEquals(failed.result, skipped.result)
            assertEquals(failed.bm25Queries, skipped.bm25Queries)
            assertEquals(failed.requestLines, skipped.requestLines.filterNot { it.contains("rewrite skipped") }, "건너뜀의 줄 말고 로그가 다르다")

            // 대조 — 켜짐 · 알 수 없음이면 같은 가짜를 한 번 부르고 다듬은 질의로 찾는다
            for (state in listOf(xyz.junproject.backend.chat.usecase.LlmServerState.UP, xyz.junproject.backend.chat.usecase.LlmServerState.UNKNOWN)) {
                val rewrite = CountingRewrite(used)
                val run = searchOnce(rewrite, state, logs, "req-search-${state.word}")
                assertEquals(1, rewrite.calls.get(), "$state: 다듬기를 부르지 않았다")
                assertEquals(true, run.result["rewrite_used"], "$state")
                assertEquals(listOf("세마포어가 뭐야 세마포어 semaphore"), run.bm25Queries, "$state")
                assertTrue(run.requestLines.none { it.contains("rewrite skipped") }, "$state: ${run.requestLines}")
            }
        }
    }

    @Test
    fun `꺼져 있으면 질의 다듬기를 건너뛴다 - 꺼진 서버를 기다리지 않는다`() {
        xyz.junproject.backend.progress.LogCapture().use { logs ->
            val release = java.util.concurrent.CountDownLatch(1)
            val slowRewrite = object : QueryRewritePort {
                override fun rewrite(requestId: String, query: String): RewriteOutcome {
                    release.await(30, java.util.concurrent.TimeUnit.SECONDS); return RewriteOutcome(used = false)
                }
            }
            try {
                val started = System.nanoTime()
                val run = searchOnce(slowRewrite, xyz.junproject.backend.chat.usecase.LlmServerState.DOWN, logs, "req-search-slow")
                val tookMillis = (System.nanoTime() - started) / 1_000_000
                assertTrue(tookMillis < 5_000, "꺼짐인데 ${tookMillis}ms 걸렸다")
                assertEquals(false, run.result["rewrite_used"])
            } finally {
                release.countDown()
            }
        }
    }
}
