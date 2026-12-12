package xyz.junproject.backend.shared.infra

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.indexing.usecase.StoredChunks
import java.net.InetSocketAddress
import java.util.Collections

/**
 * 그 경로의 기존 조각을 검색 엔진에서 읽는다 — 명세 `indexing-speed` 2절("기존 조각을 읽지 못하면 … 전부 다시 임베딩") · 8절의 가정 2.
 * 다 읽었을 때만 Read, 응답이 상했거나 전체 수가 읽은 수보다 많거나 HTTP 오류면 Unreadable(던지지 않는다).
 * 가짜 검색 엔진은 실제 소켓의 JDK `HttpServer` — 받은 요청의 길과 몸을 그대로 본다.
 */
class EsStoredChunksReadTest {
    private val objectMapper = ObjectMapper()
    private val servers = mutableListOf<HttpServer>()

    @AfterEach fun close() = servers.forEach { it.stop(0) }

    data class Received(val method: String, val path: String, val body: String)

    private inner class FakeSearchEngine(private val status: Int, private val answer: String) {
        val received: MutableList<Received> = Collections.synchronizedList(mutableListOf())
        private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 4).also { server ->
            server.createContext("/") { exchange ->
                received += Received(exchange.requestMethod, exchange.requestURI.path, exchange.requestBody.readAllBytes().toString(Charsets.UTF_8))
                val bytes = answer.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.write(bytes)
                exchange.close()
            }
            server.start()
            servers += server
        }
        val url get() = "http://127.0.0.1:${server.address.port}"
    }

    private val path = "cs/os/01-process/2-summary.md"
    private val vector = List(1024) { position -> position / 1024.0 }

    private fun hit(heading: String, content: String, dense: Any?) =
        mapOf("_id" to "$path#0", "_source" to mapOf("heading" to heading, "content" to content, "dense" to dense))

    private fun answer(total: Int, hits: List<Any>) =
        objectMapper.writeValueAsString(mapOf("hits" to mapOf("total" to mapOf("value" to total, "relation" to "eq"), "hits" to hits)))

    @Test
    fun `다 읽은 응답은 조각마다 heading content dense 를 그대로 돌려준다`() {
        val engine = FakeSearchEngine(200, answer(2, listOf(hit("", "# 제목", vector), hit("가 절", "본문", vector))))

        val stored = EsClient(engine.url).chunksByPath(path)

        assertTrue(stored is StoredChunks.Read, "읽지 못함이 되었다: $stored")
        val chunks = (stored as StoredChunks.Read).chunks
        assertEquals(listOf("" to "# 제목", "가 절" to "본문"), chunks.map { it.heading to it.content })
        chunks.forEach { chunk -> assertEquals(vector, (chunk.dense as List<*>).map { (it as Number).toDouble() }, "벡터가 읽은 대로가 아니다") }
    }

    @Test
    fun `요청은 그 경로의 term 과 세 칸의 _source 와 상한 크기를 싣는다`() {
        val engine = FakeSearchEngine(200, answer(0, emptyList()))

        EsClient(engine.url).chunksByPath("cs/\"따옴표\"/글.md")

        val request = engine.received.single()
        assertEquals("POST", request.method)
        assertEquals("/study/_search", request.path)
        val body = objectMapper.readValue(request.body, Map::class.java)
        assertEquals(mapOf("term" to mapOf("path" to "cs/\"따옴표\"/글.md")), body["query"], "그 경로만 고르지 않는다: ${request.body}")
        assertEquals(listOf("heading", "content", "dense"), body["_source"])
        assertEquals(EsClient.STORED_CHUNKS_LIMIT, (body["size"] as Number).toInt())
        assertEquals(true, body["track_total_hits"], "전체 수를 세지 않으면 다 읽었는지 알 수 없다")
    }

    @Test
    fun `조각이 없으면 빈 Read 다`() {
        val engine = FakeSearchEngine(200, answer(0, emptyList()))
        assertEquals(StoredChunks.Read(emptyList()), EsClient(engine.url).chunksByPath(path))
    }

    @Test
    fun `전체 수가 읽은 수보다 많으면 읽지 못함이다`() {
        val engine = FakeSearchEngine(200, answer(3, listOf(hit("가 절", "본문", vector), hit("나 절", "본문", vector))))
        assertTrue(EsClient(engine.url).chunksByPath(path) is StoredChunks.Unreadable)
    }

    @Test
    fun `_source 가 없는 청크가 하나라도 있으면 읽지 못함이다`() {
        val withoutSource = mapOf("_id" to "$path#1")
        val engine = FakeSearchEngine(200, answer(2, listOf(hit("가 절", "본문", vector), withoutSource)))

        val stored = EsClient(engine.url).chunksByPath(path)

        assertTrue(stored is StoredChunks.Unreadable, "_source 가 없는 청크를 읽은 것으로 넘겼다: $stored")
        assertTrue((stored as StoredChunks.Unreadable).reason.contains("2 번째"), "까닭에 몇 번째 청크인지가 없다: ${stored.reason}")
    }

    @Test
    fun `hits 가 없는 응답은 읽지 못함이다`() {
        listOf("{}", """{"hits":{"hits":[]}}""", """{"hits":{"total":{"value":0}}}""").forEach { broken ->
            val engine = FakeSearchEngine(200, broken)
            assertTrue(EsClient(engine.url).chunksByPath(path) is StoredChunks.Unreadable, "읽지 못함이 아니다: $broken")
        }
    }

    @Test
    fun `HTTP 오류는 던지지 않고 읽지 못함이다`() {
        listOf(500, 404, 429).forEach { status ->
            val engine = FakeSearchEngine(status, """{"error":"x"}""")
            assertTrue(EsClient(engine.url).chunksByPath(path) is StoredChunks.Unreadable, "HTTP $status")
        }
    }
}
