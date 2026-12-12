package xyz.junproject.backend.shared.infra

import xyz.junproject.backend.search.usecase.SearchIndexPort

import xyz.junproject.backend.indexing.usecase.IndexStore
import xyz.junproject.backend.indexing.usecase.StoredChunk
import xyz.junproject.backend.indexing.usecase.StoredChunks

import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import java.time.Duration

/** ES 접근 단일 창구 — 색인·검색 공용 (B3: 타임아웃·인덱스명 정책을 한 곳에). 쓰기·읽기 모두 alias 경유. */
@Component
class EsClient(private val baseUrl: String) : IndexStore, SearchIndexPort {
    /** 운영의 주소 — 테스트는 가짜의 주소를 준다 */
    @org.springframework.beans.factory.annotation.Autowired
    constructor() : this(System.getenv("ES_URL") ?: "http://elasticsearch:9200")
    val indexName = "study-v1"
    val alias = "study"

    private fun clientWith(readTimeout: Duration): RestClient = RestClient.builder()
        .baseUrl(baseUrl)
        .requestFactory(SimpleClientHttpRequestFactory().apply {
            setConnectTimeout(Duration.ofSeconds(3))
            setReadTimeout(readTimeout)
        })
        .build()

    private val queryClient = clientWith(Duration.ofSeconds(5))    // 검색·count — 사용자 경로
    private val bulkClient = clientWith(Duration.ofSeconds(60))    // bulk·delete_by_query — 색인 경로

    override fun ensureIndex() {
        val indexExists = try {
            queryClient.head().uri("/$indexName").retrieve().toBodilessEntity(); true
        } catch (_: Exception) { false }
        if (!indexExists) {
            bulkClient.put().uri("/$indexName").body(MAPPING_JSON.toByteArray())
                .header("Content-Type", "application/json; charset=utf-8")
                .retrieve().toBodilessEntity()
        }
        val aliasExists = try {                       // 인덱스만 있고 alias가 빠진 상태도 복구 (B3)
            queryClient.head().uri("/_alias/$alias").retrieve().toBodilessEntity(); true
        } catch (_: Exception) { false }
        if (!aliasExists) {
            bulkClient.post().uri("/_aliases")
                .body("""{"actions":[{"add":{"index":"$indexName","alias":"$alias"}}]}""".toByteArray())
                .header("Content-Type", "application/json; charset=utf-8").retrieve().toBodilessEntity()
        }
    }

    /** path의 기존 청크 전량 삭제 — 청크 수 감소 시 고아 방지 (D5-2) */
    override fun deleteByPath(path: String) {
        bulkClient.post().uri("/$alias/_delete_by_query?refresh=true")
            .body("""{"query":{"term":{"path":"${escape(path)}"}}}""".toByteArray())
            .header("Content-Type", "application/json; charset=utf-8").retrieve().toBodilessEntity()
    }

    /** full 색인 후 고아 정리 — commit_sha가 이번 값이 아닌 문서 삭제 (B7) */
    @Suppress("UNCHECKED_CAST")
    override fun deleteWhereShaNot(commitSha: String): Long {
        val response = bulkClient.post().uri("/$alias/_delete_by_query?refresh=true")
            .body("""{"query":{"bool":{"must_not":[{"term":{"commit_sha":"${escape(commitSha)}"}}]}}}""".toByteArray())
            .header("Content-Type", "application/json; charset=utf-8").retrieve().body(Map::class.java)
        return (response?.get("deleted") as? Number)?.toLong() ?: 0
    }

    override fun bulkUpsert(documents: List<Pair<String, String>>) {  // (docId, sourceJson)
        if (documents.isEmpty()) return
        val body = buildString {
            documents.forEach { (id, source) ->
                appendLine("""{"index":{"_index":"$alias","_id":"${escape(id)}"}}""")
                appendLine(source)
            }
        }
        val response = bulkClient.post().uri("/_bulk?refresh=true").body(body.toByteArray())
            .header("Content-Type", "application/x-ndjson; charset=utf-8").retrieve().body(Map::class.java)
        if (response?.get("errors") == true) {
            @Suppress("UNCHECKED_CAST")
            val firstError = (response["items"] as? List<Map<String, Map<String, Any?>>>)
                ?.firstNotNullOfOrNull { it["index"]?.get("error") }
            error("bulk 색인 부분 실패: $firstError")
        }
    }

    override fun countByPath(path: String): Long {
        val response = queryClient.post().uri("/$alias/_count")
            .body("""{"query":{"term":{"path":"${escape(path)}"}}}""".toByteArray())
            .header("Content-Type", "application/json; charset=utf-8").retrieve().body(Map::class.java)
        return (response?.get("count") as? Number)?.toLong() ?: -1
    }

    /**
     * path의 기존 청크(heading · content · dense) — 재색인 때 임베딩 입력이 같은 청크의 벡터를 다시 쓰려고 읽는다.
     * 한 번에 [STORED_CHUNKS_LIMIT] 개까지 — 전체 수(track_total_hits)가 그보다 많으면 다 읽지 못한 것이다.
     * 오류는 던지지 않고 Unreadable 로 돌려준다(호출하는 쪽은 그 파일을 전부 다시 임베딩한다).
     */
    override fun chunksByPath(path: String): StoredChunks = try {
        val response = bulkClient.post().uri("/$alias/_search")
            .body(("""{"size":$STORED_CHUNKS_LIMIT,"track_total_hits":true,""" +
                """"query":{"term":{"path":"${escape(path)}"}},"_source":["heading","content","dense"]}""").toByteArray())
            .header("Content-Type", "application/json; charset=utf-8").retrieve().body(Map::class.java)
        val hitsBlock = response?.get("hits") as? Map<*, *>
        val total = ((hitsBlock?.get("total") as? Map<*, *>)?.get("value") as? Number)?.toLong()
        val hits = hitsBlock?.get("hits") as? List<*>
        val sources = hits?.map { hit -> (hit as? Map<*, *>)?.get("_source") as? Map<*, *> }
        val missingSourceAt = sources?.indexOfFirst { it == null } ?: -1
        when {
            total == null || sources == null -> StoredChunks.Unreadable("응답에 hits.total · hits.hits 가 없다")
            total != sources.size.toLong() -> StoredChunks.Unreadable("기존 청크 $total 개 가운데 ${sources.size} 개만 읽었다(상한 $STORED_CHUNKS_LIMIT)")
            // _source 가 없는 청크가 있으면 그 파일의 기존 청크를 다 안다고 할 수 없다
            missingSourceAt >= 0 -> StoredChunks.Unreadable("${missingSourceAt + 1} 번째 청크에 _source 가 없다(${sources.size} 개 가운데)")
            else -> StoredChunks.Read(sources.map { source ->
                StoredChunk(source?.get("heading") as? String, source?.get("content") as? String, source?.get("dense"))
            })
        }
    } catch (error: Exception) {
        StoredChunks.Unreadable("${error.javaClass.simpleName}: ${error.message?.take(200)}")
    }

    /** 검색 실행 — SearchService가 body(JSON)를 만들고 실행은 여기로 일원화 (B3) */
    override fun search(bodyJson: String): Map<*, *>? =
        queryClient.post().uri("/$alias/_search").body(bodyJson.toByteArray())
            .header("Content-Type", "application/json; charset=utf-8")
            .retrieve().body(Map::class.java)

    private fun escape(value: String) = value.replace("\\", "\\\\").replace("\"", "\\\"")

    companion object {
        /** 한 경로의 청크를 한 번에 읽는 수 — 운영의 파일당 청크 중앙값 16 · 가장 큰 파일도 수십. 넘는 파일은 전부 다시 임베딩한다 */
        const val STORED_CHUNKS_LIMIT = 500

        // es-index.md D4 매핑 (sparse 제외)
        val MAPPING_JSON = """
        {"settings":{"analysis":{"analyzer":{"ko":{"type":"custom","tokenizer":"nori_tokenizer","filter":["nori_part_of_speech","lowercase"]}}}},
         "mappings":{"properties":{
           "path":{"type":"keyword"},"topic":{"type":"keyword"},"topic_path":{"type":"keyword"},
           "subject":{"type":"keyword"},"depth":{"type":"integer"},"form":{"type":"keyword"},
           "doc_kind":{"type":"keyword"},
           "title":{"type":"text","analyzer":"ko"},"heading":{"type":"text","analyzer":"ko"},
           "content":{"type":"text","analyzer":"ko"},"chunk_no":{"type":"integer"},
           "dense":{"type":"dense_vector","dims":1024,"index":true,"similarity":"cosine"},
           "commit_sha":{"type":"keyword"},"updated_at":{"type":"date"}}}}
        """.trimIndent()
    }
}
