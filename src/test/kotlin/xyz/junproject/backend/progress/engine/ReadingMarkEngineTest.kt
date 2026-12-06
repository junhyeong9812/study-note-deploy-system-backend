package xyz.junproject.backend.progress.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import xyz.junproject.backend.progress.infra.ProgressStore
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate

/**
 * 실제 PostgreSQL — 읽음 표시의 표 `reading_mark`(⑩ S4 조각 2 · T3 의 4 · 7 과 "설계 선검증의 반영" 2 · 8).
 * 열(`mark_id` · `visitor_id` · `topic_path` · `is_read` · `marked_at`)은 계약이 정했다 — 표의 꼴과 지우기의 딸림만 SQL 로 직접 본다.
 * 표시를 넣는 서비스의 메서드는 아직 이름이 없어 이 테스트는 줄을 SQL 로 넣는다(`mark_id` 는 DB 가 매기는 값으로 본다).
 * 서비스를 거친 쓰기(덧붙이기만 · 잠금 아래의 차례 · 같은 상태의 재요청 · 하루 상한)는 구현이 메서드를 더한 뒤 엔진에서 따로 본다.
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReadingMarkEngineTest {
    private val schema = "reading_mark_engine"
    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    private val pool = EngineSupport.schemaPool(schema)
    private val jdbc = JdbcTemplate(pool)
    private val store = ProgressStore(jdbc)
    private val now = Instant.parse("2026-12-06T03:00:00Z")
    private val today = LocalDate.of(2026, 12, 6)

    @BeforeEach
    fun reset() {
        EngineSupport.recreateSchema(administrationJdbc, schema)
        store.createSchema()
    }

    @AfterAll
    fun close() {
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        pool.close()
        administration.close()
    }

    /** 표가 없으면 줄을 넣기 전에 단언으로 실패한다(SQL 오류가 아니라) */
    private fun assertTableExists() {
        val tables = jdbc.queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema = ?", String::class.java, schema)
        assertTrue("reading_mark" in tables, "표 준비가 reading_mark 를 만들지 않았다: $tables")
    }

    private fun insertMark(visitorId: Long, topic: String, read: Boolean, markedAt: Instant = now) =
        jdbc.update("INSERT INTO reading_mark (visitor_id, topic_path, is_read, marked_at) VALUES (?, ?, ?, ?)",
            visitorId, topic, read, Timestamp.from(markedAt))

    private fun marksOf(visitorId: Long): Int =
        jdbc.queryForObject("SELECT count(*) FROM reading_mark WHERE visitor_id = ?", Int::class.java, visitorId)!!

    @Test
    fun `표 준비가 reading_mark 를 만들고 계약의 열을 가진다`() {
        val columns = jdbc.queryForList(
            "SELECT column_name FROM information_schema.columns WHERE table_schema = ? AND table_name = 'reading_mark'", String::class.java, schema)
        assertTrue(columns.containsAll(listOf("mark_id", "visitor_id", "topic_path", "is_read", "marked_at")), columns.toString())
    }

    @Test
    fun `visitor_id 는 study_visitor 를 ON DELETE CASCADE 로 가리킨다`() {
        val rows = jdbc.queryForList(
            """
            SELECT c.confdeltype::text AS on_delete, target.relname AS target
            FROM pg_constraint c
            JOIN pg_class source ON source.oid = c.conrelid
            JOIN pg_namespace space ON space.oid = source.relnamespace
            JOIN pg_class target ON target.oid = c.confrelid
            WHERE c.contype = 'f' AND space.nspname = ? AND source.relname = 'reading_mark'
            """.trimIndent(), schema)
        val toVisitor = rows.filter { it["target"] == "study_visitor" }
        assertEquals(1, toVisitor.size, rows.toString())
        assertEquals("c", toVisitor.single()["on_delete"], "ON DELETE CASCADE 가 아니다: $rows")
    }

    @Test
    fun `reading_mark 에 방문자와 주제로 찾는 색인이 있다`() {
        val definitions = jdbc.queryForList(
            "SELECT indexdef FROM pg_indexes WHERE schemaname = ? AND tablename = 'reading_mark'", String::class.java, schema)
        assertTrue(definitions.filterNotNull().any { it.contains("(visitor_id, topic_path") }, definitions.toString())
    }

    @Test
    fun `mark_id 는 넣은 차례로 커진다`() {
        assertTableExists()
        val visitor = store.createVisitor("h1", today, now)
        insertMark(visitor.id, "history/java/jdk-1.0", true)
        insertMark(visitor.id, "history/java/jdk-1.0", false)
        insertMark(visitor.id, "history/java/jdk-1.0", true)
        val order = jdbc.queryForList("SELECT is_read FROM reading_mark WHERE visitor_id = ? ORDER BY mark_id", Boolean::class.java, visitor.id)
        assertEquals(listOf(true, false, true), order)
    }

    @Test
    fun `방문자를 지우면 그 방문자의 표시가 0줄이고 다른 방문자의 표시는 남는다`() {
        assertTableExists()
        val visitor = store.createVisitor("h1", today, now)
        val other = store.createVisitor("h2", today, now)
        insertMark(visitor.id, "history/java/jdk-1.0", true)
        insertMark(visitor.id, "history/java/jdk-1.0", false)
        insertMark(visitor.id, "history/java/99-그-뒤", true)
        insertMark(other.id, "history/java/jdk-1.0", true)

        store.deleteVisitor(visitor.id)

        assertEquals(0, marksOf(visitor.id))
        assertEquals(1, marksOf(other.id))
    }

    @Test
    fun `1년 삭제가 그 방문자의 표시도 지운다`() {
        assertTableExists()
        val old = store.createVisitor("old", today.minusDays(400), now.minusSeconds(400L * 86_400))
        val recent = store.createVisitor("recent", today, now)
        insertMark(old.id, "history/java/jdk-1.0", true, now.minusSeconds(400L * 86_400))
        insertMark(recent.id, "history/java/jdk-1.0", true)

        assertEquals(1, store.deleteVisitorsLastVisitedBefore(today.minusYears(1), 500))

        assertEquals(0, marksOf(old.id))
        assertEquals(1, marksOf(recent.id))
    }
}
