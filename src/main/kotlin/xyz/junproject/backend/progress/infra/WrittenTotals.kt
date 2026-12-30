package xyz.junproject.backend.progress.infra

import xyz.junproject.backend.progress.usecase.RecordFull
import java.sql.Connection

/**
 * 방문자가 쓴 글의 총량(UTF-8 바이트) — 답 · 예측 · 대조의 글 · 힌트를 열 때 쓰던 글 · 연결해 쓴 글. 모델의 의견 · 줄 · 색인의 크기는 세지 않는다.
 * 합은 그 방문자의 줄을 모두 읽어야 나온다(5만 줄이 흩어져 있으면 200ms 를 넘는다). 글은 덧붙기만 하므로 줄 수가 앞서 잰 때와 같으면 앞의 합을 쓰고,
 * 다르면 다시 잰다 — 줄 수는 색인만으로 센다. 다른 자리(blue · green)나 합치기가 줄을 더하고 지운 것도 줄 수로 드러난다.
 * 기억한 합으로는 받기만 한다 — 막기 전에는 줄 수가 같아도 다시 재어, 쓸 수 있는 사람을 옛 합으로 막지 않는다.
 * 단순화: 다른 자리에서 줄을 지운 만큼 꼭 같은 수를 더해(합치기) 합이 커진 것은 알아보지 못해 상한을 조금 넘게 받는다 — 두 자리가 함께 도는 배포의 몇 초뿐이다.
 * 두 자리를 늘 함께 돌리게 되면 합을 표에 적는다.
 */
internal class WrittenTotals {
    private data class Total(val rows: Long, val bytes: Long)

    private val measured = object : LinkedHashMap<Long, Total>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Long, Total>) = size > REMEMBERED_VISITORS
    }

    /**
     * 넣기 직전에 부른다 — [texts] 는 넣을 줄마다의 글(글이 없는 줄은 null). 이미 상한에 닿았고 새 글이 있으면 [RecordFull].
     * [byLearner] 가 거짓이면(포기의 `(포기)`) 학습자가 쓴 글이 아니라 세기만 하고 막지 않는다.
     * 방문자 줄을 잠근 트랜잭션 안에서만 부른다. 넣은 뒤의 합을 미리 적어 두고, 넣지 못하면 줄 수가 어긋나 다음에 다시 잰다
     */
    fun admit(connection: Connection, visitorId: Long, texts: List<String?>, byLearner: Boolean = true) {
        val rows = countRows(connection, visitorId)
        val added = texts.sumOf { (it ?: "").toByteArray().size.toLong() }
        fun closes(total: Total) = total.bytes >= MAX_BYTES && added > 0 && byLearner
        val known = synchronized(measured) { measured[visitorId] }?.takeIf { it.rows == rows && !closes(it) } ?: measure(connection, visitorId)
        val full = closes(known)
        synchronized(measured) { measured[visitorId] = if (full) known else Total(known.rows + texts.size, known.bytes + added) }
        if (full) throw RecordFull()
    }

    /** 줄이 바뀐 방문자의 합을 버린다(합치기) */
    fun forget(visitorId: Long) {
        synchronized(measured) { measured.remove(visitorId) }
    }

    /** 표를 새로 만들면 방문자의 번호가 처음부터 다시 매겨진다 — 앞의 합이 다른 사람의 것이 된다 */
    fun forgetAll() {
        synchronized(measured) { measured.clear() }
    }

    private fun countRows(connection: Connection, visitorId: Long): Long =
        connection.prepareStatement(ROWS).use { statement ->
            TEXT_COLUMNS.indices.forEach { statement.setLong(it + 1, visitorId) }
            statement.executeQuery().use { result -> result.next(); result.getLong(1) }
        }

    private fun measure(connection: Connection, visitorId: Long): Total =
        connection.prepareStatement(TOTAL).use { statement ->
            TEXT_COLUMNS.indices.forEach { statement.setLong(it + 1, visitorId) }
            statement.executeQuery().use { result -> result.next(); Total(result.getLong(1), result.getLong(2)) }
        }

    companion object {
        /** 한 사람이 쓴 글의 상한 — 이미 닿았으면 새 글을 받지 않는다(넘게 만드는 마지막 하나는 들어간다) */
        const val MAX_BYTES = 52_428_800L
        private const val REMEMBERED_VISITORS = 1_000

        /** 학습자의 글이 든 칸 — 표마다 visitor_id 로 시작하는 색인이 있다 */
        private val TEXT_COLUMNS = listOf(
            "quiz_attempt" to "answer", "study_prediction" to "prediction", "study_contrast" to "explanation",
            "study_hint" to "draft", "study_connection" to "text",
        )
        private val ROWS = TEXT_COLUMNS.joinToString(" + ", "SELECT ") { (table, _) -> "(SELECT count(*) FROM $table WHERE visitor_id = ?)" }
        private val TOTAL = TEXT_COLUMNS.joinToString(" UNION ALL ", "SELECT count(*), COALESCE(sum(bytes), 0) FROM (", ") written") { (table, column) ->
            "SELECT octet_length($column) AS bytes FROM $table WHERE visitor_id = ?"
        }
    }
}
