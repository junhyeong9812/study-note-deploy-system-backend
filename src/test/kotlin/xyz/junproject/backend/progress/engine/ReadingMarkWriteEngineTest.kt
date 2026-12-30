package xyz.junproject.backend.progress.engine

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.mockk.mockk
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.domain.LearningPlan
import xyz.junproject.backend.learning.domain.PlanGroup
import xyz.junproject.backend.learning.usecase.LearningOutcome
import xyz.junproject.backend.learning.usecase.LearningPathService
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.progress.usecase.CountOutcome
import xyz.junproject.backend.progress.usecase.DeleteOutcome
import xyz.junproject.backend.progress.usecase.ReadingMark
import xyz.junproject.backend.progress.usecase.ReadingMarkWrite
import xyz.junproject.backend.progress.usecase.ReadingOutcome
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.shared.infra.RequestLog
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 실제 PostgreSQL — 서비스를 거친 읽음 표시의 쓰기와 읽기(⑩ S4 조각 2 · T3 의 4 · 5 · 6 · 7 과 "설계 선검증의 반영" 2 · 3 · 8).
 * 덧붙이기만 · 방문자 줄의 잠금 아래의 차례(mark_id) · 같은 상태의 재요청 · 하루 상한 · 새 방문자와 첫 표시의 한 트랜잭션 · 지금 읽음인 주제 ·
 * 한국 날짜로 접는 히스토리 · 다른 방문자와 섞이지 않음. 연결의 세션 시간대는 한국과 먼 곳(Pacific/Honolulu)으로 둔다.
 * 표의 꼴과 지우기의 딸림은 [ReadingMarkEngineTest] 가 본다.
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReadingMarkWriteEngineTest {
    private val schema = "reading_mark_write_engine"
    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    /** 동시 쓰기를 보는 사례가 연결 여럿을 쓴다 — 연결마다 시간대를 연결 초기화로 바꾼다(전용 스키마의 풀과 같은 접속) */
    private val pool = HikariDataSource(HikariConfig().apply {
        jdbcUrl = "${EngineSupport.databaseUrl}?currentSchema=${this@ReadingMarkWriteEngineTest.schema}"; username = EngineSupport.databaseUser; password = EngineSupport.databasePassword
        maximumPoolSize = 8
        connectionInitSql = "SET TIME ZONE 'Pacific/Honolulu'"
    })
    private val jdbc = JdbcTemplate(pool)
    private val store = ProgressStore(jdbc)
    private val now = Instant.parse("2026-12-06T03:00:00Z")                 // 한국 12-06 12:00
    private val today = LocalDate.of(2026, 12, 6)
    private val clock = MutableClock(now)
    private val requestLog = RequestLog(mockk(relaxed = true))
    private val service = StudyProgressService(store, clock, requestLog)
    private val dayStart = Instant.parse("2026-12-05T15:00:00Z")
    private val dayEnd = Instant.parse("2026-12-06T15:00:00Z")

    @BeforeEach
    fun reset() {
        EngineSupport.recreateSchema(administrationJdbc, schema)
        store.createSchema()
        clock.instant = now
    }

    @AfterAll
    fun close() {
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        pool.close()
        administration.close()
    }

    private fun rows(visitorId: Long): List<Pair<String, Boolean>> =
        jdbc.query("SELECT topic_path, is_read FROM reading_mark WHERE visitor_id = ? ORDER BY mark_id", RowMapper { row, _ -> row.getString(1) to row.getBoolean(2) }, visitorId)

    /** 새 방문자를 서비스의 첫 읽음으로 만든다 — 쿠키의 토큰과 방문자 id */
    private fun newVisitor(topic: String = "history/java/jdk-1.0"): Pair<String, Long> {
        val saved = service.markReading("req-new", null, topic, true) as ReadingOutcome.Saved
        return saved.cookieToken to store.findVisitor(VisitorToken.hash(saved.cookieToken))!!.id
    }

    private fun <T> concurrently(count: Int, work: (Int) -> T): List<T> {
        val executor = Executors.newFixedThreadPool(count)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until count).map { index -> executor.submit(Callable { start.await(); work(index) }) }
            start.countDown()
            return futures.map { it.get(60, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `읽음 취소 읽음을 서비스로 넣으면 줄 셋이고 상태는 읽음이다`() {
        val (token, visitorId) = newVisitor()
        assertTrue(service.markReading("req-1", token, "history/java/jdk-1.0", false) is ReadingOutcome.Saved)
        assertTrue(service.markReading("req-2", token, "history/java/jdk-1.0", true) is ReadingOutcome.Saved)

        assertEquals(listOf("history/java/jdk-1.0" to true, "history/java/jdk-1.0" to false, "history/java/jdk-1.0" to true), rows(visitorId))
        assertEquals(listOf("history/java/jdk-1.0"), store.readingMarksOf(visitorId).map { it.topicPath })
    }

    @Test
    fun `같은 방문자가 같은 상태를 동시에 보내면 줄 하나다`() {
        val (token, visitorId) = newVisitor("history/java/jdk-1.1")
        val outcomes = concurrently(8) { service.markReading("req-$it", token, "history/java/jdk-1.0", true) }

        assertEquals(1, outcomes.count { it is ReadingOutcome.Saved }, outcomes.toString())
        assertEquals(7, outcomes.count { it is ReadingOutcome.Unchanged }, outcomes.toString())
        assertEquals(1, rows(visitorId).count { it.first == "history/java/jdk-1.0" })
        val markedAt = (outcomes.single { it is ReadingOutcome.Saved } as ReadingOutcome.Saved).markedAt
        outcomes.filterIsInstance<ReadingOutcome.Unchanged>().forEach { assertEquals(markedAt, it.markedAt, "같은 상태의 재요청은 그 상태를 만든 표시의 시각") }
    }

    @Test
    fun `읽음과 취소가 엇갈려도 줄은 상태가 바뀔 때만 늘고 마지막 mark_id 의 상태가 조회와 같다`() {
        val (token, visitorId) = newVisitor("history/java/jdk-1.1")
        val outcomes = concurrently(8) { index -> service.markReading("req-$index", token, "history/java/jdk-1.0", index % 2 == 0) }

        val states = rows(visitorId).filter { it.first == "history/java/jdk-1.0" }.map { it.second }
        assertEquals(outcomes.count { it is ReadingOutcome.Saved }, states.size, "넣었다고 답한 수와 줄 수 — $outcomes")
        assertEquals(true, states.first(), "표시가 없는 주제의 첫 줄은 읽음뿐이다(안 읽음은 이미 그 상태)")
        states.zipWithNext().forEach { (before, after) -> assertNotEquals(before, after, "같은 상태가 두 줄 이어졌다 — 잠금이 줄 세우지 않았다: $states") }
        val readNow = store.readingMarksOf(visitorId).any { it.topicPath == "history/java/jdk-1.0" }
        assertEquals(states.last(), readNow, "마지막 mark_id 의 상태와 조회가 다르다: $states")
    }

    @Test
    fun `하루 상한은 방문자 줄의 잠금 아래에서 센다 - 잠금을 쥔 쪽이 300 번째를 넣는 동안 기다렸다가 거절한다`() {
        val visitorId = store.createVisitor("h1", today, now).id
        jdbc.update("INSERT INTO reading_mark (visitor_id, topic_path, is_read, marked_at) SELECT ?, 'history/filler/' || n, true, ? FROM generate_series(1, 299) n",
            visitorId, Timestamp.from(now))
        pool.connection.use { holder ->
            holder.autoCommit = false
            holder.prepareStatement("SELECT id FROM study_visitor WHERE id = ? FOR UPDATE").use { it.setLong(1, visitorId); it.executeQuery().close() }
            holder.prepareStatement("INSERT INTO reading_mark (visitor_id, topic_path, is_read, marked_at) VALUES (?, 'history/filler/300', true, ?)").use {
                it.setLong(1, visitorId); it.setTimestamp(2, Timestamp.from(now)); it.executeUpdate()
            }
            val executor = Executors.newSingleThreadExecutor()
            try {
                val write = executor.submit(Callable {
                    store.recordReadingMark(visitorId, "history/java/x", true, now, dayStart, dayEnd, StudyProgressService.DAILY_READING_MARK_LIMIT)
                })
                val waited = try {
                    write.get(700, TimeUnit.MILLISECONDS)
                    false
                } catch (_: TimeoutException) {
                    true
                }
                holder.commit()
                assertTrue(waited, "쓰기가 방문자 줄의 잠금을 기다리지 않았다")
                assertEquals(ReadingMarkWrite.DailyLimitReached, write.get(30, TimeUnit.SECONDS))
            } finally {
                executor.shutdownNow()
            }
        }
        assertEquals(StudyProgressService.DAILY_READING_MARK_LIMIT, rows(visitorId).size)
    }

    @Test
    fun `하루는 세션의 시간대와 상관없이 한국 날짜다`() {
        assertEquals("Pacific/Honolulu", jdbc.queryForObject("SHOW TIME ZONE", String::class.java), "준비 확인 — 세션 시간대")
        val visitorId = store.createVisitor("h1", today, now).id
        val lastMinute = Instant.parse("2026-12-06T14:59:59Z")              // 한국 12-06 23:59:59
        val nextDay = Instant.parse("2026-12-06T15:00:00Z")                 // 한국 12-07 00:00:00
        assertTrue(store.recordReadingMark(visitorId, "history/java/a", true, lastMinute, dayStart, dayEnd, 2) is ReadingMarkWrite.Saved)
        assertTrue(store.recordReadingMark(visitorId, "history/java/b", true, lastMinute, dayStart, dayEnd, 2) is ReadingMarkWrite.Saved)
        assertEquals(ReadingMarkWrite.DailyLimitReached, store.recordReadingMark(visitorId, "history/java/c", true, lastMinute, dayStart, dayEnd, 2))
        assertTrue(store.recordReadingMark(visitorId, "history/java/c", true, nextDay, dayEnd, dayEnd.plusSeconds(86_400), 2) is ReadingMarkWrite.Saved,
            "한국 날짜가 바뀌면 다시 받는다")
    }

    @Test
    fun `새 방문자와 첫 표시는 한 트랜잭션이다 - 표시가 실패하면 방문자 줄도 없다`() {
        // PostgreSQL 의 글 칸은 NUL 을 담지 못한다 — 표시 넣기만 실패하게 만든다
        assertThrows(DataAccessException::class.java) { store.recordFirstReadingMark("h-broken", today, "history/java/\u0000", now) }
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM study_visitor", Int::class.java))

        var released = 0
        val outcome = service.markReading("req-1", null, "history/java/\u0000", true, releaseNewVisitor = { released += 1 })
        assertEquals(ReadingOutcome.StorageUnavailable, outcome)
        assertEquals(1, released, "저장하지 못한 새 방문자의 칸을 돌려주지 않았다")
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM study_visitor", Int::class.java))
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM reading_mark", Int::class.java))
    }

    @Test
    fun `reading_marks 는 주제마다 가장 나중의 표시가 읽음인 것만이고 그 표시의 시각이다`() {
        val (token, visitorId) = newVisitor("history/java/a")                       // a: 읽음
        listOf("b" to true, "b" to false, "c" to true, "c" to false).forEach { (name, read) ->
            service.markReading("req", token, "history/java/$name", read)
        }
        clock.instant = now.plusSeconds(60)
        service.markReading("req", token, "history/java/c", true)                   // c: 읽음 · 취소 · 읽음

        assertEquals(listOf(ReadingMark("history/java/a", now), ReadingMark("history/java/c", now.plusSeconds(60))), store.readingMarksOf(visitorId))
        assertEquals(CountOutcome.Counted(0, 2), service.countForDeletion("req", token))
        assertEquals(DeleteOutcome.Deleted(0, 2, visitorId), service.deleteMine("req", token))
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM reading_mark", Int::class.java), "방문자를 지우면 표시도 지워진다")
    }

    @Test
    fun `히스토리의 read 는 세션의 시간대와 상관없이 한국 날짜로 접힌다`() {
        val sha = "8".repeat(40)
        val notes = FakeNoteSource().apply {
            head = sha
            listOf("history/java/jdk-1.0", "history/java/jdk-1.1", "history/java/jdk-1.2").forEach { topic ->
                current["$topic/post.md"] = "# 편\n"
                history[sha to "$topic/post.md"] = "# 편\n"
            }
        }
        val tree = TreeService(notes, requestLog).also { it.rebuild("reading-engine", sha) }
        val plan = LearningPlan(listOf(PlanGroup("history", "변천사", true, listOf("java"), root = "history", section = "history")))
        clock.instant = Instant.parse("2026-12-04T14:59:59Z")                      // 한국 12-04 23:59:59
        val (token, _) = newVisitor("history/java/jdk-1.0")
        clock.instant = Instant.parse("2026-12-04T15:00:00Z")                      // 한국 12-05 00:00:00
        service.markReading("req", token, "history/java/jdk-1.1", true)
        clock.instant = now

        LearningPathService(plan, tree, notes, service, requestLog, clock = clock).use { learning ->
            val history = (learning.history("req", token, null) as LearningOutcome.Done).value
            assertEquals(listOf(LocalDate.of(2026, 12, 5) to 1, LocalDate.of(2026, 12, 4) to 1), history.days.map { it.date to it.read })
            assertEquals(listOf("history/java/jdk-1.1"), history.days.first().completed.map { it.topic })
            assertEquals("history/java", history.currentPath?.id)
        }
    }

    @Test
    fun `다른 방문자의 표시는 섞이지 않고 하루 상한에도 세지 않는다`() {
        val mine = store.createVisitor("mine", today, now).id
        val other = store.createVisitor("other", today, now).id
        store.recordReadingMark(other, "history/java/a", true, now, dayStart, dayEnd, 1)
        store.recordReadingMark(other, "history/java/b", true, now, dayStart, dayEnd, 2)

        assertEquals(emptyList<ReadingMark>(), store.readingMarksOf(mine))
        assertEquals(ReadingMarkWrite.Unchanged(null), store.recordReadingMark(mine, "history/java/a", false, now, dayStart, dayEnd, 1),
            "남의 읽음은 내 상태가 아니다")
        assertTrue(store.recordReadingMark(mine, "history/java/a", true, now, dayStart, dayEnd, 1) is ReadingMarkWrite.Saved, "남의 표시는 내 하루 상한에 세지 않는다")
        assertEquals(listOf("history/java/a", "history/java/b"), store.readingMarksOf(other).map { it.topicPath })
    }

    @Test
    fun `새 조회는 색인 reading_mark_visitor_topic 을 탄다`() {
        // 방문자 2,000 명 × 표시 10 — 표가 작으면 순차 읽기가 싸서 색인을 고르지 않는다
        jdbc.update("INSERT INTO study_visitor (token_hash, last_visit_on, created_at) SELECT 'hash-' || n, ?, ? FROM generate_series(1, 2000) n",
            today, Timestamp.from(now))
        jdbc.update("""
            INSERT INTO reading_mark (visitor_id, topic_path, is_read, marked_at)
            SELECT v.id, 'history/java/topic-' || (n % 5), n % 2 = 0, ? FROM study_visitor v, generate_series(1, 10) n
            """.trimIndent(), Timestamp.from(now))
        jdbc.execute("ANALYZE reading_mark")
        val visitorId = jdbc.queryForObject("SELECT min(id) FROM study_visitor", Long::class.java)!!
        val queries = mapOf(
            // ProgressStore.READING_MARKS 와 같은 글
            "reading marks" to """
                SELECT topic_path, marked_at FROM (
                    SELECT DISTINCT ON (topic_path) topic_path, is_read, marked_at
                    FROM reading_mark WHERE visitor_id = $visitorId
                    ORDER BY topic_path, mark_id DESC
                ) latest
                WHERE is_read
                ORDER BY topic_path""",
            "latest state" to "SELECT is_read, marked_at FROM reading_mark WHERE visitor_id = $visitorId AND topic_path = 'history/java/topic-1' ORDER BY mark_id DESC LIMIT 1",
            "marks today" to "SELECT count(*) FROM reading_mark WHERE visitor_id = $visitorId AND marked_at >= '2026-12-05T15:00:00Z' AND marked_at < '2026-12-06T15:00:00Z'",
        )
        queries.forEach { (name, sql) ->
            val plan = jdbc.queryForList("EXPLAIN (ANALYZE, COSTS OFF, TIMING OFF, SUMMARY OFF) ${sql.trimIndent()}", String::class.java).joinToString("\n")
            println("EXPLAIN $name\n$plan\n")
            assertTrue(plan.contains("reading_mark_visitor_topic"), "$name 이 색인을 타지 않는다:\n$plan")
        }
    }
}
