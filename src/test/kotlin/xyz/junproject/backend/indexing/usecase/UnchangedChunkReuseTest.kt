package xyz.junproject.backend.indexing.usecase

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.progress.LogCapture
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Instant
import kotlin.random.Random

/**
 * 임베딩 입력이 같은 조각은 다시 임베딩하지 않는다 — 명세 `indexing-speed` 2절의 표 · 5절의 반증.
 * 임베딩 입력 = `"heading\ncontent"` 를 9,000자에서 자른 글. 짝은 조각의 번호가 아니라 이 글로 맞춘다.
 * 색인 저장소는 쓴 문서를 그대로 간직하고 `chunksByPath` 가 그것을 다시 읽어 주는 메모리 가짜,
 * 임베딩은 받은 글을 기록하고 글마다 결정적인 벡터(1024)를 돌려주는 가짜다.
 */
class UnchangedChunkReuseTest {
    private val objectMapper = ObjectMapper()
    private val logs = LogCapture()
    private val path = "cs/os/01-process/2-summary.md"

    @AfterEach fun closeLogs() = logs.close()

    /** 쓴 문서를 문서 ID → `_source`(JSON 을 다시 읽은 맵)로 간직하는 색인 저장소 */
    private inner class MemoryIndexStore : IndexStore {
        val documents = linkedMapOf<String, Map<String, Any?>>()
        /** 저장소에 한 일을 차례로 — `read 경로` · `delete 경로` · `write 문서ID들` */
        val calls = mutableListOf<String>()
        /** 읽어 돌려주는 기존 조각을 바꾼다(저장된 칸이 상한 경우) */
        var storedChunkChange: (StoredChunk) -> StoredChunk = { it }
        /** 정하면 기존 조각을 읽는 대신 이것을 부른다(읽지 못하는 경우) */
        var readInstead: ((String) -> StoredChunks)? = null
        /** 문서 수의 확인이 받는 수에 더하는 값 */
        var countOffset = 0L

        override fun ensureIndex() = Unit
        override fun deleteByPath(path: String) {
            calls += "delete $path"
            documents.keys.removeIf { pathOf(it) == path }
        }
        override fun bulkUpsert(documents: List<Pair<String, String>>) {
            calls += "write " + documents.joinToString(",") { it.first }
            documents.forEach { (id, source) ->
                @Suppress("UNCHECKED_CAST")
                this.documents[id] = objectMapper.readValue(source, Map::class.java) as Map<String, Any?>
            }
        }
        override fun countByPath(path: String): Long = documents.keys.count { pathOf(it) == path } + countOffset
        override fun deleteWhereShaNot(commitSha: String): Long = 0
        override fun chunksByPath(path: String): StoredChunks {
            calls += "read $path"
            readInstead?.let { return it(path) }
            return StoredChunks.Read(documents.filterKeys { pathOf(it) == path }.values.map { source ->
                storedChunkChange(StoredChunk(source["heading"] as String?, source["content"] as String?, source["dense"]))
            })
        }
        fun documentsOf(path: String): List<Map<String, Any?>> =
            documents.filterKeys { pathOf(it) == path }.toSortedMap(compareBy { it.substringAfterLast('#').toInt() }).values.toList()
        /** 저장된 벡터를 문서마다 다른 표시 벡터로 바꿔 둔다 — 재사용했는지가 값으로 보이게 */
        fun markStoredVectors(): Map<String, List<Double>> {
            val markers = linkedMapOf<String, List<Double>>()
            documents.keys.toList().forEachIndexed { order, id ->
                val marker = List(DIMENSIONS) { position -> 1000.0 + order + position / 100_000.0 }
                documents[id] = documents.getValue(id) + ("dense" to marker)
                markers[id] = marker
            }
            return markers
        }
        private fun pathOf(id: String) = id.substringBeforeLast('#')
    }

    /** 받은 글을 요청마다 기록하고, 글의 해시로 만든 벡터를 돌려주는 임베딩 */
    private class RecordingEncoder : TextEncoder {
        val requests = mutableListOf<List<String>>()
        /** 돌려줄 벡터 목록을 바꾼다(응답이 상한 경우) */
        var answerChange: (List<List<Double>>) -> List<List<Double>> = { it }
        val requestedTexts get() = requests.flatten()
        override fun embed(texts: List<String>): List<List<Double>> {
            requests += texts
            return answerChange(texts.map(::vectorOf))
        }
    }

    private val files = mutableMapOf<String, String>()
    private val reader = object : DocumentReader {
        override fun readFile(path: String): String = files.getValue(path)
    }

    private fun service(store: IndexStore, encoder: TextEncoder) =
        IndexingService(reader, encoder, store, logs.requestLog, objectMapper)

    private fun index(store: IndexStore, encoder: TextEncoder, markdown: String, commitSha: String,
                      state: Char = 'M'): IndexingService.IndexResult {
        files[path] = markdown
        return service(store, encoder).indexPaths("req-reuse", listOf(state to path), commitSha)
    }

    // --- 테스트의 글 ---------------------------------------------------------------------------

    /** 절의 본문 — 1KB 를 넘겨 `##` 마다 조각이 나뉘게 */
    private fun body(seed: String, length: Int = 300): String =
        buildString { while (this.length < length) append("$seed 절의 문장이 이어진다. ") }.take(length).trim()

    private fun markdown(title: String, vararg sections: Pair<String, String>): String =
        "# $title\n\n" + sections.joinToString("") { (heading, text) -> "## $heading\n$text\n\n" }

    private val sectionA = "가 절" to body("가")
    private val sectionB = "나 절" to body("나")
    private val sectionC = "다 절" to body("다")
    private val sectionD = "라 절" to body("라")
    private val sectionNew = "새 절" to body("새")
    private val sectionBChanged = "나 절" to body("나") + " 한 줄을 더했다."

    /** 명세의 임베딩 입력 — `heading\ncontent` 를 9,000자에서 자른다 */
    private fun input(heading: String, content: String) = "$heading\n$content".take(9000)
    private fun input(section: Pair<String, String>) = input(section.first, section.second)
    private fun preambleInput(title: String) = input("", "# $title")

    @Suppress("UNCHECKED_CAST")
    private fun dense(document: Map<String, Any?>) = document["dense"] as List<Double>

    /** 이 줄 수 뒤에 남은 WARN 가운데 저장된 벡터를 쓸 수 없다는 줄 */
    private fun partialReuseWarnings(linesBefore: Int) =
        logs.lines.drop(linesBefore).filter { it.startsWith("WARN") && it.contains("index reuse partial") }

    // --- 2절의 표 --------------------------------------------------------------------------------

    @Test
    fun `임베딩 입력이 같은 조각은 다시 임베딩하지 않는다`() {
        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()
        index(store, encoder, markdown("제목", sectionA, sectionB, sectionC), "sha-old")
        val markers = store.markStoredVectors()
        encoder.requests.clear()

        val result = index(store, encoder, markdown("제목", sectionA, sectionBChanged, sectionC), "sha-new")

        val unchanged = listOf(preambleInput("제목"), input(sectionA), input(sectionC))
        assertTrue(encoder.requestedTexts.none { it in unchanged }, "같은 조각을 다시 임베딩했다: ${encoder.requestedTexts.map { it.take(10) }}")
        val documents = store.documentsOf(path)
        assertEquals(markers.getValue("$path#0"), dense(documents[0]), "전문 조각이 저장된 벡터를 쓰지 않았다")
        assertEquals(markers.getValue("$path#1"), dense(documents[1]), "가 절이 저장된 벡터를 쓰지 않았다")
        assertEquals(markers.getValue("$path#3"), dense(documents[3]), "다 절이 저장된 벡터를 쓰지 않았다")
        assertEquals(vectorOf(input(sectionBChanged)), dense(documents[2]), "바뀐 조각은 새 벡터여야 한다")
        assertEquals(IndexingService.IndexResult(chunks = 4, embeddedChunks = 1, reusedChunks = 3), result)
    }

    @Test
    fun `바뀐 조각만 임베딩을 요청한다`() {
        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()
        index(store, encoder, markdown("제목", sectionA, sectionB, sectionC), "sha-old")
        encoder.requests.clear()

        val result = index(store, encoder, markdown("제목", sectionA, sectionBChanged, sectionC, sectionNew), "sha-new")

        assertEquals(setOf(input(sectionBChanged), input(sectionNew)), encoder.requestedTexts.toSet(), "요청된 글이 바뀐 조각과 다르다")
        assertEquals(2, encoder.requestedTexts.size, "바뀐 조각보다 많이 요청했다")
        assertEquals(IndexingService.IndexResult(chunks = 5, embeddedChunks = 2, reusedChunks = 3), result)
    }

    @Test
    fun `바뀐 조각이 없으면 임베딩을 요청하지 않는다`() {
        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()
        val unchanged = markdown("제목", sectionA, sectionB, sectionC)
        index(store, encoder, unchanged, "sha-old")
        encoder.requests.clear()

        val result = index(store, encoder, unchanged, "sha-new")

        assertEquals(emptyList<List<String>>(), encoder.requests, "바뀐 조각이 없는데 임베딩을 불렀다(빈 요청 포함)")
        assertEquals(IndexingService.IndexResult(chunks = 4, embeddedChunks = 0, reusedChunks = 4), result)
        assertEquals(4, store.documentsOf(path).size)
    }

    @Test
    fun `재사용한 조각의 문서도 이번 커밋으로 다시 쓴다`() {
        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()
        val unchanged = markdown("제목", sectionA, sectionB, sectionC)
        index(store, encoder, unchanged, "sha-old")
        val before = Instant.now()
        store.calls.clear()

        index(store, encoder, unchanged, "sha-new")

        val written = store.calls.filter { it.startsWith("write ") }
        assertEquals(listOf("write $path#0,$path#1,$path#2,$path#3"), written, "재사용한 조각의 문서를 다시 쓰지 않았다")
        store.documentsOf(path).forEach { document ->
            assertEquals("sha-new", document["commit_sha"], "재사용한 조각의 commit_sha 가 옛 값이다: ${document["chunk_no"]}")
            assertFalse(Instant.parse(document["updated_at"] as String).isBefore(before), "재사용한 조각의 updated_at 이 옛 값이다")
        }
    }

    @Test
    fun `색인 결과는 전부 다시 임베딩한 것과 같다`() {
        val oldVersion = markdown("옛 제목", sectionA, sectionB, sectionC, sectionD)
        val newVersion = markdown("새 제목", sectionNew, sectionA, sectionBChanged, sectionD, sectionA)

        val freshStore = MemoryIndexStore()
        index(freshStore, RecordingEncoder(), newVersion, "sha-new")

        val reusedStore = MemoryIndexStore()
        val encoder = RecordingEncoder()
        index(reusedStore, encoder, oldVersion, "sha-old")
        encoder.requests.clear()
        index(reusedStore, encoder, newVersion, "sha-new")

        assertEquals(setOf(preambleInput("새 제목"), input(sectionNew), input(sectionBChanged)), encoder.requestedTexts.toSet(),
            "이 비교가 재사용을 거치지 않았다")
        fun comparable(store: MemoryIndexStore) = store.documents.mapValues { (_, source) -> source - "commit_sha" - "updated_at" }
        assertEquals(comparable(freshStore).keys, comparable(reusedStore).keys, "문서 ID 가 다르다")
        comparable(freshStore).forEach { (id, source) ->
            val reused = comparable(reusedStore).getValue(id)
            source.keys.union(reused.keys).forEach { field ->
                assertEquals(source[field], reused[field], "$id 의 $field 가 전부 다시 임베딩한 결과와 다르다")
            }
        }
    }

    @Test
    fun `조각의 번호가 밀려도 내용이 같으면 재사용한다`() {
        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()
        index(store, encoder, markdown("제목", sectionA, sectionB, sectionC), "sha-old")
        val markers = store.markStoredVectors()
        encoder.requests.clear()

        val result = index(store, encoder, markdown("제목", sectionNew, sectionA, sectionB, sectionC), "sha-new")

        assertEquals(listOf(input(sectionNew)), encoder.requestedTexts, "번호가 밀린 조각을 다시 임베딩했다")
        val documents = store.documentsOf(path)
        assertEquals(listOf("", "새 절", "가 절", "나 절", "다 절"), documents.map { it["heading"] })
        assertEquals(markers.getValue("$path#1"), dense(documents[2]), "가 절(#1 → #2)이 제 벡터를 쓰지 않았다")
        assertEquals(markers.getValue("$path#2"), dense(documents[3]), "나 절(#2 → #3)이 제 벡터를 쓰지 않았다")
        assertEquals(markers.getValue("$path#3"), dense(documents[4]), "다 절(#3 → #4)이 제 벡터를 쓰지 않았다")
        assertEquals(vectorOf(input(sectionNew)), dense(documents[1]), "새 절이 다른 조각의 벡터를 받았다")
        assertEquals(IndexingService.IndexResult(chunks = 5, embeddedChunks = 1, reusedChunks = 4), result)
    }

    @Test
    fun `저장된 벡터가 온전하지 않으면 다시 임베딩한다`() {
        val broken: Map<String, Any?> = linkedMapOf(
            "null" to null,
            "빈 배열" to emptyList<Double>(),
            "1023개" to List(1023) { 0.5 },
            "1025개" to List(1025) { 0.5 },
            "글자가 섞인 배열" to List<Any>(1023) { 0.5 } + "0.5",
            "배열이 아님(글)" to "0.5,0.5",
            "배열이 아님(객체)" to mapOf("values" to List(1024) { 0.5 }),
        )
        broken.forEach { (case, storedDense) ->
            val store = MemoryIndexStore()
            val encoder = RecordingEncoder()
            index(store, encoder, markdown("제목", sectionA, sectionB, sectionC), "sha-old")
            store.storedChunkChange = { chunk -> if (chunk.heading == "나 절") chunk.copy(dense = storedDense) else chunk }
            encoder.requests.clear()
            val linesBefore = logs.lines.size

            val result = index(store, encoder, markdown("제목", sectionA, sectionB, sectionC), "sha-new")

            assertEquals(listOf(input(sectionB)), encoder.requestedTexts, "[$case] 상한 벡터의 조각을 다시 임베딩하지 않았다")
            assertEquals(vectorOf(input(sectionB)), dense(store.documentsOf(path)[2]), "[$case] 상한 벡터가 문서에 남았다")
            assertEquals(IndexingService.IndexResult(chunks = 4, embeddedChunks = 1, reusedChunks = 3), result, "[$case]")
            val warnings = partialReuseWarnings(linesBefore)
            assertEquals(1, warnings.size, "[$case] 파일마다 경고 한 줄이 아니다: $warnings")
            assertTrue(warnings.single().contains(path), "[$case] 경고에 그 경로가 없다: $warnings")
            assertTrue(warnings.single().contains("저장된 청크 4 개 가운데 1 개"), "[$case] 경고에 뺀 수 / 읽은 수가 없다: $warnings")
        }
    }

    @Test
    fun `저장된 벡터가 여럿 상해도 경고는 파일마다 한 줄이다`() {
        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()
        index(store, encoder, markdown("제목", sectionA, sectionB, sectionC), "sha-old")
        store.storedChunkChange = { chunk -> if (chunk.heading != "") chunk.copy(dense = null) else chunk }
        val linesBefore = logs.lines.size

        index(store, encoder, markdown("제목", sectionA, sectionB, sectionC), "sha-new")

        val warnings = partialReuseWarnings(linesBefore)
        assertEquals(1, warnings.size, "청크마다 경고를 남겼다: $warnings")
        assertTrue(warnings.single().contains("저장된 청크 4 개 가운데 3 개"), "경고의 수가 틀리다: $warnings")
    }

    @Test
    fun `저장된 벡터가 모두 온전하면 경고가 없다`() {
        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()
        index(store, encoder, markdown("제목", sectionA, sectionB, sectionC), "sha-old")
        val linesBefore = logs.lines.size

        val result = index(store, encoder, markdown("제목", sectionA, sectionBChanged, sectionC), "sha-new")

        assertEquals(IndexingService.IndexResult(chunks = 4, embeddedChunks = 1, reusedChunks = 3), result)
        assertEquals(emptyList<String>(), logs.lines.drop(linesBefore).filter { it.startsWith("WARN") }, "온전한 파일에 경고가 남았다")
    }

    @Test
    fun `저장된 heading 이나 content 가 없으면 그 조각은 다시 임베딩한다`() {
        val changes: Map<String, (StoredChunk) -> StoredChunk> = linkedMapOf(
            "heading 이 null" to { chunk -> chunk.copy(heading = null) },
            "content 가 null" to { chunk -> chunk.copy(content = null) },
        )
        changes.forEach { (case, change) ->
            val store = MemoryIndexStore()
            val encoder = RecordingEncoder()
            index(store, encoder, markdown("제목", sectionA, sectionB, sectionC), "sha-old")
            store.storedChunkChange = { chunk -> if (chunk.heading == "나 절") change(chunk) else chunk }
            encoder.requests.clear()
            val linesBefore = logs.lines.size

            val result = index(store, encoder, markdown("제목", sectionA, sectionB, sectionC), "sha-new")

            assertEquals(listOf(input(sectionB)), encoder.requestedTexts, "[$case]")
            val written = store.documentsOf(path)[2]
            assertEquals("나 절", written["heading"], "[$case]")
            assertEquals(sectionB.second, written["content"], "[$case]")
            assertEquals(IndexingService.IndexResult(chunks = 4, embeddedChunks = 1, reusedChunks = 3), result, "[$case]")
            val warnings = partialReuseWarnings(linesBefore)
            assertEquals(1, warnings.size, "[$case] 파일마다 경고 한 줄이 아니다: $warnings")
            assertTrue(warnings.single().contains(path) && warnings.single().contains("저장된 청크 4 개 가운데 1 개"),
                "[$case] 경고에 경로와 수가 없다: $warnings")
        }
    }

    @Test
    fun `기존 조각을 읽지 못하면 전부 다시 임베딩한다`() {
        val failures: Map<String, (String) -> StoredChunks> = linkedMapOf(
            "Unreadable" to { _ -> StoredChunks.Unreadable("기존 조각 600 개 가운데 500 개만 읽었다") },
            "예외" to { _ -> throw IllegalStateException("검색 엔진에 닿지 못했다") },
        )
        failures.forEach { (case, failure) ->
            val store = MemoryIndexStore()
            val encoder = RecordingEncoder()
            index(store, encoder, markdown("제목", sectionA, sectionB, sectionC), "sha-old")
            store.readInstead = failure
            encoder.requests.clear()
            val warningsBefore = logs.lines.count { it.startsWith("WARN") }

            val result = index(store, encoder, markdown("제목", sectionA, sectionB, sectionC), "sha-new")

            assertEquals(setOf(preambleInput("제목"), input(sectionA), input(sectionB), input(sectionC)), encoder.requestedTexts.toSet(),
                "[$case] 읽지 못했는데 일부만 임베딩했다")
            assertEquals(IndexingService.IndexResult(chunks = 4, embeddedChunks = 4, reusedChunks = 0), result, "[$case]")
            assertEquals(4, store.documentsOf(path).size, "[$case] 색인이 끝나지 않았다")
            val warnings = logs.lines.filter { it.startsWith("WARN") }.drop(warningsBefore)
            assertTrue(warnings.any { it.contains(path) }, "[$case] 경고에 그 경로가 없다: $warnings")
        }
    }

    // --- 5절의 반증 ------------------------------------------------------------------------------

    /** 머리글 1,500자 + 본문 8,000자(ASCII — 8KB 안이라 조각 하나) → 임베딩 입력 9,501자 */
    private val longHeading = "머리글".repeat(500)
    private fun longBody(change: (StringBuilder) -> Unit = {}) =
        StringBuilder(buildString { while (length < 8000) append("long body sentence number ${length / 30}. ") }.take(8000))
            .also(change).toString()

    @Test
    fun `9,000자를 넘는 조각은 잘린 임베딩 입력으로 견준다`() {
        val original = longHeading to longBody()
        assertTrue(("${original.first}\n${original.second}").length > 9000, "준비: 임베딩 입력이 9,000자를 넘어야 한다")
        val changedAfterLimit = longHeading to longBody { it.setCharAt(7990, '#') }
        val changedBeforeLimit = longHeading to longBody { it.setCharAt(100, '#') }

        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()
        index(store, encoder, markdown("제목", sectionA, original), "sha-old")
        assertTrue(encoder.requestedTexts.all { it.length <= 9000 }, "임베딩 입력이 9,000자를 넘었다")
        encoder.requests.clear()

        // 9,000자 뒤만 바뀜 → 잘린 임베딩 입력이 같다 → 다시 임베딩하지 않는다(전부 다시 임베딩해도 같은 글을 보내므로 같은 벡터)
        index(store, encoder, markdown("제목", sectionA, changedAfterLimit), "sha-2")
        assertEquals(emptyList<String>(), encoder.requestedTexts, "잘린 입력이 같은데 다시 임베딩했다(자르지 않은 글로 견줬다)")
        val afterLimitDocument = store.documentsOf(path)[2]
        assertEquals(changedAfterLimit.second, afterLimitDocument["content"], "문서의 content 는 새 글이어야 한다")
        assertEquals(vectorOf(input(original)), dense(afterLimitDocument))

        // 9,000자 안이 바뀜 → 다시 임베딩한다(잘린 새 입력으로)
        index(store, encoder, markdown("제목", sectionA, changedBeforeLimit), "sha-3")
        assertEquals(listOf(input(changedBeforeLimit)), encoder.requestedTexts, "9,000자 안이 바뀐 조각을 다시 임베딩하지 않았다")
        assertEquals(9000, encoder.requestedTexts.single().length)
    }

    @Test
    fun `한 파일에 같은 임베딩 입력이 둘이면 같은 벡터를 쓴다`() {
        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()
        val withDuplicate = markdown("제목", sectionA, sectionB, sectionA)
        index(store, encoder, withDuplicate, "sha-old")
        assertEquals(setOf(preambleInput("제목"), input(sectionA), input(sectionB)), encoder.requestedTexts.toSet())
        val first = store.documentsOf(path)
        assertEquals(dense(first[1]), dense(first[3]), "새 파일의 같은 입력이 다른 벡터를 받았다")
        assertEquals(vectorOf(input(sectionA)), dense(first[1]))

        val markers = store.markStoredVectors()
        encoder.requests.clear()
        val result = index(store, encoder, markdown("제목", sectionA, sectionBChanged, sectionA), "sha-new")

        assertEquals(listOf(input(sectionBChanged)), encoder.requestedTexts, "같은 입력 둘을 다시 임베딩했다")
        val second = store.documentsOf(path)
        assertEquals(dense(second[1]), dense(second[3]), "같은 입력의 두 조각이 다른 벡터를 받았다")
        assertTrue(dense(second[1]) in listOf(markers.getValue("$path#1"), markers.getValue("$path#3")), "저장된 벡터가 아니다")
        assertEquals(IndexingService.IndexResult(chunks = 4, embeddedChunks = 1, reusedChunks = 3), result)
    }

    @Test
    fun `제목만 바뀐 파일은 제목이 든 첫 조각만 다시 임베딩하고 모든 문서의 제목은 새 값이다`() {
        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()
        index(store, encoder, markdown("옛 제목", sectionA, sectionB), "sha-old")
        encoder.requests.clear()

        val result = index(store, encoder, markdown("새 제목", sectionA, sectionB), "sha-new")

        // h1 은 전문 조각(#0)의 content 에 든다(Chunker) — 그래서 그 조각의 임베딩 입력은 바뀐다
        assertEquals(listOf(preambleInput("새 제목")), encoder.requestedTexts)
        assertEquals(listOf("새 제목", "새 제목", "새 제목"), store.documentsOf(path).map { it["title"] }, "title 이 옛 값이다")
        assertEquals(IndexingService.IndexResult(chunks = 3, embeddedChunks = 1, reusedChunks = 2), result)
    }

    @Test
    fun `기존 조각이 없는 새 파일은 모든 조각을 임베딩한다`() {
        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()

        val result = index(store, encoder, markdown("제목", sectionA, sectionB), "sha-new", state = 'A')

        assertEquals(setOf(preambleInput("제목"), input(sectionA), input(sectionB)), encoder.requestedTexts.toSet())
        assertEquals(IndexingService.IndexResult(chunks = 3, embeddedChunks = 3, reusedChunks = 0), result)
        assertEquals(listOf(preambleInput("제목"), input(sectionA), input(sectionB)).map(::vectorOf), store.documentsOf(path).map(::dense))
    }

    @Test
    fun `기존 조각은 지우기 전에 읽는다`() {
        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()
        index(store, encoder, markdown("제목", sectionA, sectionB), "sha-old")
        store.calls.clear()

        index(store, encoder, markdown("제목", sectionA, sectionBChanged), "sha-new")

        assertEquals(listOf("read $path", "delete $path"), store.calls.take(2), "차례가 읽기 → 지우기가 아니다: ${store.calls}")
    }

    // --- 그대로인 것 -----------------------------------------------------------------------------

    @Test
    fun `지워진 파일은 조각을 지우고 임베딩하지 않는다`() {
        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()
        index(store, encoder, markdown("제목", sectionA, sectionB), "sha-old")
        store.calls.clear()
        encoder.requests.clear()

        val result = service(store, encoder).indexPaths("req-reuse", listOf('D' to path), "sha-new")

        assertEquals(listOf("delete $path"), store.calls, "지워진 파일의 기존 조각을 읽거나 썼다")
        assertEquals(emptyList<List<String>>(), encoder.requests)
        assertEquals(emptyList<Map<String, Any?>>(), store.documentsOf(path))
        assertEquals(IndexingService.IndexResult(chunks = 0, embeddedChunks = 0, reusedChunks = 0), result)
    }

    @Test
    fun `조각이 없는 파일은 지우기만 하고 임베딩하지 않는다`() {
        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()
        index(store, encoder, markdown("제목", sectionA, sectionB), "sha-old")
        encoder.requests.clear()

        val result = index(store, encoder, "\n\n", "sha-new")

        assertEquals(emptyList<List<String>>(), encoder.requests)
        assertEquals(emptyList<Map<String, Any?>>(), store.documentsOf(path))
        assertEquals(IndexingService.IndexResult(chunks = 0, embeddedChunks = 0, reusedChunks = 0), result)
    }

    @Test
    fun `임베딩 응답의 개수가 요청과 다르면 실패한다`() {
        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()
        index(store, encoder, markdown("제목", sectionA, sectionB, sectionC), "sha-old")
        encoder.answerChange = { vectors -> vectors.dropLast(1) }

        // 바뀐 조각 둘을 요청하고 하나만 받는다 — 견주는 수는 전체 조각 수가 아니라 요청한 수다
        val error = assertThrows<IllegalStateException> {
            index(store, encoder, markdown("제목", sectionA, sectionBChanged, sectionC, sectionNew), "sha-new")
        }
        assertTrue(error.message!!.contains("임베딩 개수 불일치"), error.message)
        assertTrue(store.calls.none { it.startsWith("write ") && it.contains("#4") }, "개수가 틀린 응답으로 문서를 썼다")
    }

    @Test
    fun `임베딩 응답의 차원이 1024 가 아니면 실패한다`() {
        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()
        encoder.answerChange = { vectors -> vectors.map { it.dropLast(1) } }

        val error = assertThrows<IllegalStateException> { index(store, encoder, markdown("제목", sectionA), "sha-new") }
        assertTrue(error.message!!.contains("임베딩 차원 불일치"), error.message)
        assertEquals(emptyList<Map<String, Any?>>(), store.documentsOf(path))
    }

    @Test
    fun `색인 뒤 문서 수가 조각 수와 다르면 실패한다`() {
        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()
        index(store, encoder, markdown("제목", sectionA, sectionB), "sha-old")
        store.countOffset = -1

        val error = assertThrows<IllegalStateException> { index(store, encoder, markdown("제목", sectionA, sectionB), "sha-new") }
        assertTrue(error.message!!.contains("count 불일치"), error.message)
    }

    @Test
    fun `50 파일마다 진행을 남긴다`() {
        val store = MemoryIndexStore()
        val encoder = RecordingEncoder()
        val paths = (1..101).map { number -> "cs/os/notes/$number.md" }
        paths.forEach { notePath -> files[notePath] = "# 메모 $notePath\n\n짧은 본문" }
        val progress = mutableListOf<Pair<Int, Int>>()

        val result = service(store, encoder).indexPaths("req-reuse", paths.map { 'A' to it }, "sha-new") { done, total -> progress += done to total }

        assertEquals(listOf(50 to 101, 100 to 101), progress)
        assertTrue(logs.lines.any { it.contains("index progress 50/101") }, "진행 로그가 없다")
        assertTrue(logs.lines.any { it.contains("index progress 100/101") }, "진행 로그가 없다")
        assertEquals(IndexingService.IndexResult(chunks = 101, embeddedChunks = 101, reusedChunks = 0), result)
    }

    companion object {
        const val DIMENSIONS = 1024

        /** 글마다 결정적인 벡터 — 글의 SHA-256 앞 8바이트를 씨앗으로 */
        fun vectorOf(text: String): List<Double> {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            val random = Random(ByteBuffer.wrap(digest).long)
            return List(DIMENSIONS) { random.nextDouble() }
        }
    }
}
