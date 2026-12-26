package xyz.junproject.backend.progress.engine

import org.junit.jupiter.api.Assertions.fail
import org.springframework.jdbc.core.JdbcTemplate
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.progress.usecase.AccountLogin
import xyz.junproject.backend.progress.usecase.AccountMergeResult
import xyz.junproject.backend.progress.usecase.AccountSessions
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Future

/**
 * 합치기의 엔진 시험이 함께 쓰는 자료 — 기록 줄을 SQL 로 바로 넣는다(시각을 분 단위로 정한다).
 * 설계 study-note 저장소 `…/learning-path/t7-login-design.md` 3.1 의 표 정의와 3.4 의 규칙에서 썼고 구현을 보지 않았다.
 */
class AccountEngineRows(private val jdbc: JdbcTemplate, private val store: ProgressStore, private val administrationJdbc: JdbcTemplate) {
    companion object {
        val NOW: Instant = Instant.parse("2026-12-23T01:00:00Z")
        val TODAY: LocalDate = LocalDate.of(2026, 12, 23)
        const val GITHUB_ID = 4242L
        const val TOPIC = "cs/os/process"
        /** 방문자에 바로 매인 표와 그 줄의 열쇠 */
        val RECORD_KEYS = linkedMapOf("quiz_attempt" to "attempt_id", "reading_mark" to "mark_id", "study_prediction" to "prediction_id",
            "study_contrast" to "contrast_id", "study_hint" to "hint_id", "study_connection" to "connection_id", "topic_report" to "report_id")
        /** 시도에 매인 표 */
        val ATTEMPT_TABLES = listOf("quiz_grade", "quiz_opinion", "study_attempt", "study_element_check", "review_attempt")
        val ALL_TABLES = RECORD_KEYS.keys + ATTEMPT_TABLES + listOf("study_visitor", "account", "account_session")

        /** 이틀 전부터 [minute] 분 뒤 */
        fun at(minute: Long): Timestamp = Timestamp.from(NOW.minus(Duration.ofDays(2)).plusSeconds(minute * 60))
        fun hashOf(label: String) = label.padEnd(64, '0')
    }

    fun count(sql: String, vararg arguments: Any): Int = jdbc.queryForObject(sql, Int::class.java, *arguments)!!

    fun visitor(hash: String, lastVisitOn: LocalDate = TODAY): Long = store.createVisitor(hash, lastVisitOn, NOW).id

    fun login(anonymousHash: String?, githubId: Long = GITHUB_ID, session: String = "session-${UUID.randomUUID()}", previousSession: String? = null): AccountMergeResult =
        store.mergeIntoAccount(AccountLogin(githubId, "octo", anonymousHash, previousSession, session, NOW.plus(Duration.ofDays(31)), NOW, TODAY), AccountSessions(setOf(githubId)))!!

    // ── 줄 ───────────────────────────────────────────────

    fun attempt(visitorId: Long, topic: String, question: Int, minute: Long, attemptId: UUID = UUID.randomUUID()): UUID {
        jdbc.update("INSERT INTO quiz_attempt (attempt_id, visitor_id, topic_path, question_number, answer, content_sha, question_hash, submitted_at) " +
            "VALUES (?, ?, ?, ?, ?, 'sha', 'hash', ?)", attemptId, visitorId, topic, question, "답 $attemptId", at(minute))
        return attemptId
    }

    fun learnAttempt(visitorId: Long, topic: String, question: Int, minute: Long, ordinal: Int = 1): UUID = attempt(visitorId, topic, question, minute).also {
        jdbc.update("INSERT INTO study_attempt (attempt_id, kind, round, ordinal, hints_used, study_sha, element_count, submitted_at) VALUES (?, 'ANSWER', 'learn', ?, 0, 'sha', 3, ?)",
            it, ordinal, at(minute))
    }

    /** 복습 화면의 시도 — 단계 학습의 칸(round = review)과 복습의 칸이 함께 붙는다 */
    fun reviewAttempt(visitorId: Long, topic: String, question: Int, minute: Long): UUID = attempt(visitorId, topic, question, minute).also {
        jdbc.update("INSERT INTO study_attempt (attempt_id, kind, round, ordinal, hints_used, study_sha, element_count, submitted_at) VALUES (?, 'ANSWER', 'review', 1, 0, 'sha', 3, ?)",
            it, at(minute))
        jdbc.update("INSERT INTO review_attempt (attempt_id, variant, submitted_at) VALUES (?, 0, ?)", it, at(minute))
    }

    fun grade(attemptId: UUID, minute: Long, grade: String = "CORRECT") = jdbc.update("INSERT INTO quiz_grade (attempt_id, grade, graded_at) VALUES (?, ?, ?)", attemptId, grade, at(minute))
    fun opinion(attemptId: UUID, minute: Long) =
        jdbc.update("INSERT INTO quiz_opinion (attempt_id, opinion, suggested_grade, source, created_at) VALUES (?, '의견', 'WRONG', 'local', ?)", attemptId, at(minute))
    fun check(attemptId: UUID, source: String, element: Int, minute: Long) =
        jdbc.update("INSERT INTO study_element_check (attempt_id, source, element_no, present, created_at) VALUES (?, ?, ?, ?, ?)",
            attemptId, source, element, if (element == 0) null else true, at(minute))

    fun reading(visitorId: Long, topic: String, read: Boolean, minute: Long): Long = jdbc.queryForObject(
        "INSERT INTO reading_mark (visitor_id, topic_path, is_read, marked_at) VALUES (?, ?, ?, ?) RETURNING mark_id", Long::class.java, visitorId, topic, read, at(minute))!!

    private fun inserted(sql: String, vararg arguments: Any): UUID = UUID.randomUUID().also { jdbc.update(sql, it, *arguments) }
    fun prediction(visitorId: Long, topic: String, section: String, minute: Long): UUID =
        inserted("INSERT INTO study_prediction (prediction_id, visitor_id, topic_path, section_id, study_sha, prediction, submitted_at) VALUES (?, ?, ?, ?, 'sha', '예측', ?)",
            visitorId, topic, section, at(minute))
    fun contrast(visitorId: Long, topic: String, section: String, minute: Long): UUID =
        inserted("INSERT INTO study_contrast (contrast_id, visitor_id, topic_path, section_id, verdict, submitted_at) VALUES (?, ?, ?, ?, 'SAME', ?)",
            visitorId, topic, section, at(minute))
    fun hint(visitorId: Long, topic: String, question: Int, slot: Int, minute: Long): UUID =
        inserted("INSERT INTO study_hint (hint_id, visitor_id, topic_path, question_number, slot, draft, opened_at) VALUES (?, ?, ?, ?, ?, '초안', ?)",
            visitorId, topic, question, slot, at(minute))
    fun connection(visitorId: Long, topic: String, slot: Int, minute: Long): UUID =
        inserted("INSERT INTO study_connection (connection_id, visitor_id, topic_path, slot, text, submitted_at) VALUES (?, ?, ?, ?, '연결', ?)",
            visitorId, topic, slot, at(minute))
    fun report(visitorId: Long, topic: String, kind: String, version: String, minute: Long): UUID =
        inserted("INSERT INTO topic_report (report_id, visitor_id, topic_path, kind, version, content_sha, metrics, created_at) VALUES (?, ?, ?, ?, ?, 'sha', '{\"schema\": 1}', ?)",
            visitorId, topic, kind, version, at(minute))

    // ── 읽기 ─────────────────────────────────────────────

    /** 모든 표의 모든 줄 — "아무것도 바뀌지 않았다"를 글자로 견준다 */
    fun snapshot(): Map<String, List<String?>> = ALL_TABLES.associateWith { table -> jdbc.queryForList("SELECT t::text FROM $table t ORDER BY 1", String::class.java) }

    /** 방문자에 매인 표마다 열쇠 → 주인 칸을 뺀 내용 */
    fun recordContents(): Map<String, Map<String, String>> = RECORD_KEYS.entries.associate { (table, key) ->
        table to jdbc.query("SELECT $key::text, (to_jsonb(t) - 'visitor_id')::text FROM $table t") { row, _ -> row.getString(1) to row.getString(2) }.toMap()
    }

    /** 시도에 매인 표마다 (시도, 내용)들 */
    fun attemptContents(): Map<String, Set<Pair<String, String>>> = ATTEMPT_TABLES.associateWith { table ->
        jdbc.query("SELECT attempt_id::text, to_jsonb(t)::text FROM $table t") { row, _ -> row.getString(1) to row.getString(2) }.toSet()
    }

    /** [visitorId] 의 것이 아닌 기록 줄의 수 */
    fun rowsNotOwnedBy(visitorId: Long): Int = RECORD_KEYS.keys.sumOf { count("SELECT count(*) FROM $it WHERE visitor_id <> ?", visitorId) }

    // ── 겹침 ─────────────────────────────────────────────

    /** 잠금을 기다리는 문장의 수 */
    fun blocked(): Int = administrationJdbc.queryForObject(
        "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND backend_type = 'client backend'", Int::class.java)!!

    private fun await(what: String, arrived: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (System.nanoTime() < deadline) {
            if (arrived()) return
            Thread.sleep(10)
        }
        fail<Unit>("30초 안에 이르지 못했다: $what")
    }

    fun awaitBlocked(expected: Int = 1) = await("잠금을 기다리는 문장 $expected 개") { blocked() >= expected }

    /** 모든 쓰기가 끝났거나 잠금을 기다린다 */
    fun awaitSettled(writes: Collection<Future<*>>) = await("쓰기가 끝나거나 멈춤") {
        val running = writes.count { !it.isDone }
        running == 0 || blocked() >= running
    }
}
