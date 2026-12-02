package xyz.junproject.backend.practice.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import xyz.junproject.backend.practice.infra.PracticeStore
import xyz.junproject.backend.practice.usecase.PracticeSubmission
import xyz.junproject.backend.practice.usecase.RunStatus
import xyz.junproject.backend.practice.usecase.SubmittedFile
import xyz.junproject.backend.practice.usecase.TestOutcome
import xyz.junproject.backend.progress.engine.EngineSupport
import xyz.junproject.backend.progress.infra.ProgressStore
import java.time.Instant
import java.util.UUID

/**
 * 실제 PostgreSQL — 풀이의 기록(명세 §19 "기록의 표" · §20 지적 8 · 10):
 * - 표 `practice_submission` · `practice_baseline` 은 `ProgressStore` 의 표 만들기(`IF NOT EXISTS`)로 생기고 두 번 만들어도 된다 · 지금의 표는 그대로.
 * - baseline 의 열쇠 = 문제 경로 · 판 · baseline 의 판(epoch).
 * - 제출 한 줄의 jsonb(테스트 · 파일 · 덮인 경로)가 그대로 돌아온다 · 목록은 최근 것부터 · 다른 문제와 섞이지 않는다.
 * - 보존: 문제마다 50개 — 51번째에 가장 오래된 것이 지워진다(다른 문제의 것은 그대로) · 넣기와 지우기는 한 트랜잭션.
 * 각 사례는 빈 전용 스키마(`practice_engine`)에서 돈다.
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PracticeStoreEngineTest {
    private val schema = "practice_engine"
    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    private val pool = EngineSupport.schemaPool(schema)
    private val jdbc = JdbcTemplate(pool)
    private val progress = ProgressStore(jdbc)
    private val store = PracticeStore(jdbc)
    private val base = Instant.parse("2026-12-02T03:00:00Z")
    private val problem = "cs/algorithm/01-sample/practice/01-sum"
    private val other = "cs/algorithm/01-sample/practice/02-max"

    @BeforeEach
    fun reset() {
        EngineSupport.recreateSchema(administrationJdbc, schema)
        progress.createSchema()
    }

    @AfterAll
    fun close() {
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        pool.close()
        administration.close()
    }

    private fun submission(
        path: String = problem, at: Instant = base, id: UUID = UUID.randomUUID(), status: RunStatus = RunStatus.PASSED,
        files: List<SubmittedFile> = listOf(SubmittedFile("sum.py", "x = 1\n")),
    ) = PracticeSubmission(
        id, path, "a".repeat(40), status, if (status == RunStatus.INCOMPLETE) "missing_tests" else null,
        listOf(TestOutcome("test_sum::test_one", "passed", "", 0.01), TestOutcome("test_sum::test_two[\"q\"]", "failed", "assert 1 == 2\n한글 \u0001", 0.5)),
        "출력의 끝\r\n", true, listOf("conftest.py"), listOf("json.py"), files, 1234, "runc", at,
    )

    private fun columns(table: String): List<String> = jdbc.queryForList(
        "SELECT column_name FROM information_schema.columns WHERE table_schema = ? AND table_name = ? ORDER BY ordinal_position",
        String::class.java, schema, table).filterNotNull()

    private fun count(path: String) = jdbc.queryForObject("SELECT count(*) FROM practice_submission WHERE problem_path = ?", Int::class.java, path)!!

    @Test
    fun `표가 IF NOT EXISTS 로 만들어지고 두 번 만들어도 있던 줄이 남는다`() {
        val id = UUID.randomUUID()
        store.recordSubmission(submission(id = id))
        store.saveBaseline(problem, "a".repeat(40), "1", listOf("t::a"), base)
        progress.createSchema()
        ProgressStore(jdbc).createSchema()
        assertNotNull(store.findSubmission(id))
        assertEquals(listOf("t::a"), store.findBaseline(problem, "a".repeat(40), "1"))
        assertTrue(columns("practice_submission").containsAll(listOf(
            "submission_id", "problem_path", "content_sha", "status", "reason", "tests", "output", "output_truncated",
            "overwritten_paths", "files", "duration_ms", "runtime", "submitted_at")), columns("practice_submission").toString())
        assertTrue(columns("practice_baseline").containsAll(listOf("problem_path", "content_sha", "expected_tests", "created_at")), columns("practice_baseline").toString())
        listOf("tests", "files", "overwritten_paths").forEach { column ->
            assertEquals("jsonb", jdbc.queryForObject("SELECT data_type FROM information_schema.columns WHERE table_schema = ? AND table_name = 'practice_submission' AND column_name = ?",
                String::class.java, schema, column), column)
        }
    }

    @Test
    fun `지금의 표는 그대로다`() {
        assertEquals(listOf("id", "token_hash", "account_id", "last_visit_on", "created_at"), columns("study_visitor"))
        assertEquals(listOf("attempt_id", "visitor_id", "topic_path", "question_number", "answer", "content_sha", "question_hash", "submitted_at"), columns("quiz_attempt"))
        assertEquals(listOf("attempt_id", "grade", "graded_at"), columns("quiz_grade"))
    }

    @Test
    fun `baseline 의 열쇠는 문제 판 epoch 셋이다`() {
        val sha = "b".repeat(40)
        store.saveBaseline(problem, sha, "1", listOf("t::a", "t::b"), base)
        assertEquals(listOf("t::a", "t::b"), store.findBaseline(problem, sha, "1"))
        assertNull(store.findBaseline(problem, sha, "2"), "다른 epoch")
        assertNull(store.findBaseline(problem, "c".repeat(40), "1"), "다른 판")
        assertNull(store.findBaseline(other, sha, "1"), "다른 문제")
        store.saveBaseline(problem, sha, "2", listOf("t::c"), base)
        assertEquals(listOf("t::a", "t::b"), store.findBaseline(problem, sha, "1"))
        assertEquals(listOf("t::c"), store.findBaseline(problem, sha, "2"))
    }

    @Test
    fun `같은 열쇠의 baseline 을 다시 저장해도 실패하지 않는다`() {
        val sha = "b".repeat(40)
        store.saveBaseline(problem, sha, "1", listOf("t::a"), base)
        store.saveBaseline(problem, sha, "1", listOf("t::a"), base.plusSeconds(1))
        assertEquals(listOf("t::a"), store.findBaseline(problem, sha, "1"))
    }

    @Test
    fun `제출 한 줄이 jsonb 까지 그대로 돌아온다`() {
        val files = listOf(SubmittedFile("crlf.py", "a\r\nb"), SubmittedFile("pkg/한글.py", "# 한글 \"따옴표\" \\ \t탭\n"), SubmittedFile("empty.py", ""))
        val original = submission(files = files, status = RunStatus.INCOMPLETE)
        store.recordSubmission(original)
        assertEquals(original, store.findSubmission(original.submissionId))
        assertNull(store.findSubmission(UUID.randomUUID()))
        assertTrue(store.hasSubmission(problem))
        assertFalse(store.hasSubmission(other))
    }

    @Test
    fun `목록은 그 문제의 것만 최근 것부터 통과 수와 전체 수를 싣는다`() {
        val ids = (0 until 3).map { index -> UUID.randomUUID().also { store.recordSubmission(submission(at = base.plusSeconds(index * 60L), id = it)) } }
        store.recordSubmission(submission(path = other, at = base.plusSeconds(600)))
        val list = store.submissionsOf(problem)
        assertEquals(ids.reversed(), list.map { it.submissionId })
        assertEquals(listOf(1, 1, 1), list.map { it.passedCount })
        assertEquals(listOf(2, 2, 2), list.map { it.totalCount })
        assertEquals(base.plusSeconds(120), list.first().submittedAt)
        assertEquals(1234L, list.first().durationMs)
        assertEquals(RunStatus.PASSED, list.first().status)
        assertEquals(1, store.submissionsOf(other).size)
        assertEquals(emptyList<Any>(), store.submissionsOf("cs/none/practice/01-none"))
    }

    @Test
    fun `문제마다 50개를 남긴다 - 51번째에 가장 오래된 것이 지워지고 다른 문제의 것은 그대로다`() {
        val ids = (0 until 50).map { index -> UUID.randomUUID().also { store.recordSubmission(submission(at = base.plusSeconds(index.toLong()), id = it)) } }
        val others = (0 until 3).map { index -> UUID.randomUUID().also { store.recordSubmission(submission(path = other, at = base.minusSeconds(1000L + index), id = it)) } }
        assertEquals(50, count(problem))
        val newest = UUID.randomUUID()
        store.recordSubmission(submission(at = base.plusSeconds(100), id = newest))
        assertEquals(50, count(problem))
        assertNull(store.findSubmission(ids.first()), "가장 오래된 것이 남았다")
        assertNotNull(store.findSubmission(ids[1]))
        assertNotNull(store.findSubmission(newest))
        assertEquals(3, count(other), "다른 문제의 것이 지워졌다(그 문제의 것이 더 오래되었어도)")
        others.forEach { assertNotNull(store.findSubmission(it)) }
        assertEquals(PracticeStore.KEEP_PER_PROBLEM, 50)
    }

    @Test
    fun `넣기와 지우기는 한 트랜잭션이다 - 넣기가 실패하면 지운 것도 되돌린다`() {
        val ids = (0 until 50).map { index -> UUID.randomUUID().also { store.recordSubmission(submission(at = base.plusSeconds(index.toLong()), id = it)) } }
        // 이미 있는 번호로 넣는다 — 넣기가 실패한다(어떤 차례로 하든 지우기가 남으면 안 된다)
        val duplicate = submission(at = base.plusSeconds(100), id = ids[10])
        assertThrows(DataAccessException::class.java) { store.recordSubmission(duplicate) }
        assertEquals(50, count(problem))
        assertNotNull(store.findSubmission(ids.first()), "실패한 넣기의 지우기가 남았다")
    }

    @Test
    fun `DB 에 닿지 못하면 DataAccessException 이다`() {
        val dead = com.zaxxer.hikari.HikariDataSource(com.zaxxer.hikari.HikariConfig().apply {
            jdbcUrl = "jdbc:postgresql://127.0.0.1:1/study"; username = "x"; password = "x"; connectionTimeout = 500; initializationFailTimeout = -1
        })
        try {
            val deadStore = PracticeStore(JdbcTemplate(dead))
            assertThrows(DataAccessException::class.java) { deadStore.recordSubmission(submission()) }
            assertThrows(DataAccessException::class.java) { deadStore.submissionsOf(problem) }
        } finally {
            dead.close()
        }
    }
}
