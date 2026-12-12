package xyz.junproject.backend.indexing.usecase

/** indexing 유즈케이스가 소유하는 포트들 — 구현은 shared/infra (DIP) */
interface DocumentReader {
    fun readFile(path: String): String
}

interface TextEncoder {
    fun embed(texts: List<String>): List<List<Double>>
}

/** 그 경로에 이미 색인된 조각 하나 — 임베딩 입력을 다시 만들 heading · content 와 저장된 벡터(저장소에 있던 값 그대로 — 꼴은 쓰는 쪽이 확인한다) */
data class StoredChunk(val heading: String?, val content: String?, val dense: Any?)

/** 그 경로의 기존 조각을 읽은 결과 — 조각이 없음(빈 Read)과 읽지 못함(Unreadable)을 가른다 */
sealed interface StoredChunks {
    data class Read(val chunks: List<StoredChunk>) : StoredChunks
    /** 저장소의 오류 · 한 번에 읽는 수를 넘김 · `_source` 가 없는 조각 — 기존 조각을 다 안다고 할 수 없다 */
    data class Unreadable(val reason: String) : StoredChunks
}

interface IndexStore {
    fun ensureIndex()
    fun deleteByPath(path: String)
    fun bulkUpsert(documents: List<Pair<String, String>>)
    fun countByPath(path: String): Long
    fun deleteWhereShaNot(commitSha: String): Long
    /** 그 경로의 기존 조각 전부 — 다 읽지 못하면 Unreadable */
    fun chunksByPath(path: String): StoredChunks
}
