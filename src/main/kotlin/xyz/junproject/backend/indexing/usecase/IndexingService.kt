package xyz.junproject.backend.indexing.usecase



import xyz.junproject.backend.indexing.domain.DocClassifier

import xyz.junproject.backend.indexing.domain.Chunker

import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Instant

/** 변경 파일 → 청킹 → 임베딩 → ES 색인. record-level 검증 포함 (es-index.md D5). */
@Service
class IndexingService(
    private val git: DocumentReader,
    private val embedding: TextEncoder,
    private val es: IndexStore,
    private val requestLog: RequestLog,
    private val objectMapper: ObjectMapper,
) {
    companion object {
        const val MAX_EMBED_CHARS = 9000   // 청크 상한(8KB)보다 크게 — 절단은 사실상 발생하지 않음(발생 시 warning) [구현 검증]
        const val PROGRESS_EVERY = 50
        const val EMBEDDING_DIMENSIONS = 1024   // 매핑 dims와 일치

        /** 임베딩에 보내는 글 — 새 청크와 저장된 청크가 같은 함수로 만들어 글자 그대로 견준다 */
        fun embedInput(heading: String, content: String): String = "$heading\n$content".take(MAX_EMBED_CHARS)
    }

    /** chunks = 색인한 청크 · embeddedChunks = 이번에 임베딩한 벡터를 쓴 청크 · reusedChunks = 저장된 벡터를 다시 쓴 청크 */
    data class IndexResult(val chunks: Int, val embeddedChunks: Int, val reusedChunks: Int)

    fun indexPaths(requestId: String, changes: List<Pair<Char, String>>, commitSha: String,
                   onProgress: (Int, Int) -> Unit = { _, _ -> }): IndexResult {
        es.ensureIndex()
        var indexedChunks = 0
        var embeddedChunks = 0
        var reusedChunks = 0
        changes.forEachIndexed { fileIndex, (state, path) ->
            // 지우기 전에 기존 청크를 읽는다 — 임베딩 입력이 같은 청크는 그 벡터를 다시 쓴다
            val storedVectors = if (state == 'D') emptyMap() else storedVectorsByInput(requestId, path)
            es.deleteByPath(path)                       // 삭제·개정 공통 선행 (고아 방지)
            if (state == 'D') {
                requestLog.log(requestId, "index delete $path")
                return@forEachIndexed
            }
            val doc = Chunker.chunk(git.readFile(path))
            if (doc.chunks.isEmpty()) return@forEachIndexed
            val meta = DocClassifier.classify(path)
            val title = doc.title.ifBlank {            // D4: h1 없으면 파일명 폴백
                path.substringAfterLast("/").removeSuffix(".md")
            }
            val embedInputs = doc.chunks.map { chunk ->
                val textLength = chunk.heading.length + 1 + chunk.content.length
                if (textLength > MAX_EMBED_CHARS) {
                    requestLog.log(requestId,
                        "embed truncate $path: ${textLength}->${MAX_EMBED_CHARS}chars", "warning")
                }
                embedInput(chunk.heading, chunk.content)
            }
            // 저장된 벡터가 없는 입력만, 같은 입력은 한 번만 요청한다(같은 입력 = 같은 벡터)
            val requestedInputs = embedInputs.filter { it !in storedVectors }.distinct()
            val embeddedVectors = if (requestedInputs.isEmpty()) emptyMap() else {
                val vectors = embedding.embed(requestedInputs)
                check(vectors.size == requestedInputs.size) {   // 응답 개수 검증 (silent 부분 응답 차단)
                    "임베딩 개수 불일치 $path: vectors=${vectors.size} requested=${requestedInputs.size}"
                }
                check(vectors.first().size == EMBEDDING_DIMENSIONS) {      // 매핑 dims와 일치 (감사 지적)
                    "임베딩 차원 불일치 $path: ${vectors.first().size}"
                }
                requestedInputs.zip(vectors).toMap()
            }
            val chunkVectors = embedInputs.map { input -> storedVectors[input] ?: embeddedVectors.getValue(input) }
            val documents = doc.chunks.mapIndexed { chunkNo, chunk ->
                val source = objectMapper.writeValueAsString(mapOf<String, Any?>(
                    "path" to meta.path, "topic" to meta.topic, "topic_path" to meta.topicPath,
                    "subject" to meta.subject, "depth" to meta.depth,
                    "form" to meta.form, "doc_kind" to meta.docKind,
                    "title" to title,
                    "heading" to chunk.heading, "content" to chunk.content,
                    "chunk_no" to chunkNo, "dense" to chunkVectors[chunkNo],
                    "commit_sha" to commitSha, "updated_at" to Instant.now().toString(),
                ))
                "$path#$chunkNo" to source
            }
            es.bulkUpsert(documents)
            // record-level 검증 — "에러 없이 돌았다 ≠ 완료" (silent failure 차단)
            val count = es.countByPath(path)
            check(count == doc.chunks.size.toLong()) { "count 불일치 $path: es=$count chunks=${doc.chunks.size}" }
            indexedChunks += doc.chunks.size
            val reusedInFile = embedInputs.count { it in storedVectors }
            reusedChunks += reusedInFile
            embeddedChunks += doc.chunks.size - reusedInFile
            if ((fileIndex + 1) % PROGRESS_EVERY == 0) {
                requestLog.log(requestId, "index progress ${fileIndex + 1}/${changes.size}")
                onProgress(fileIndex + 1, changes.size)
            }
        }
        return IndexResult(indexedChunks, embeddedChunks, reusedChunks)
    }

    /**
     * 그 경로의 기존 청크를 임베딩 입력 → 저장된 벡터로. heading · content 가 없거나 벡터가 수 1024개의 배열이 아닌 청크는
     * 빼고(다시 임베딩된다) 뺀 것이 있으면 파일마다 warning 한 줄, 읽지 못하면 빈 맵과 warning 한 줄
     * (그 파일은 전부 다시 임베딩된다 — 색인은 멈추지 않는다).
     */
    private fun storedVectorsByInput(requestId: String, path: String): Map<String, List<Double>> {
        val stored = try {
            es.chunksByPath(path)
        } catch (error: Exception) {
            StoredChunks.Unreadable("${error.javaClass.simpleName}: ${error.message?.take(200)}")
        }
        if (stored is StoredChunks.Unreadable) {
            requestLog.log(requestId, "index reuse skipped $path: ${stored.reason}", "warning")
            return emptyMap()
        }
        val storedChunks = (stored as StoredChunks.Read).chunks
        val vectors = linkedMapOf<String, List<Double>>()
        var unusableChunks = 0
        storedChunks.forEach { chunk ->
            val heading = chunk.heading
            val content = chunk.content
            val dense = (chunk.dense as? List<*>)
                ?.takeIf { values -> values.size == EMBEDDING_DIMENSIONS && values.all { it is Number } }
                ?.map { (it as Number).toDouble() }
            if (heading == null || content == null || dense == null) {
                unusableChunks++
                return@forEach
            }
            vectors.putIfAbsent(embedInput(heading, content), dense)
        }
        if (unusableChunks > 0) {
            requestLog.log(requestId,
                "index reuse partial $path: 저장된 청크 ${storedChunks.size} 개 가운데 $unusableChunks 개의 벡터를 쓸 수 없다", "warning")
        }
        return vectors
    }

    /** full 색인 후 고아 정리 — 이번 SHA로 안 찍힌 문서 = 저장소에 더 없는 문서 (B7) */
    fun deleteStale(requestId: String, commitSha: String) {
        val deleted = es.deleteWhereShaNot(commitSha)
        if (deleted > 0) requestLog.log(requestId, "index stale cleanup: $deleted docs (sha!=$commitSha)")
    }
}
