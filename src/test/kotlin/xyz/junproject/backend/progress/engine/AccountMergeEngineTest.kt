package xyz.junproject.backend.progress.engine

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import xyz.junproject.backend.learning.report.ReportFixture
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.infra.AccountTransactionStage
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.progress.usecase.AccountLogin
import xyz.junproject.backend.progress.usecase.AccountMergeResult
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.DroppedUnits
import xyz.junproject.backend.progress.usecase.OpinionSource
import xyz.junproject.backend.progress.usecase.QuizOpinion
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.TopicReport
import xyz.junproject.backend.progress.usecase.TopicReportKind
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.api.StudyController
import xyz.junproject.backend.study.connect
import xyz.junproject.backend.study.installRetrieve
import xyz.junproject.backend.study.integrationOf
import xyz.junproject.backend.study.passQuestion
import xyz.junproject.backend.study.usecase.StudyService
import xyz.junproject.backend.study.visitorAtAlphaQuiz
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * 실제 PostgreSQL — 로그인의 합치기 트랜잭션: 옮김 · 겹친 단위 · 되돌림 · 합치는 동안의 쓰기 · 잠금의 차례 · 계정의 기록 지우기 · 1년 정리.
 * B = 브라우저의 익명 방문자, P = 계정의 기록 주인. 합치기는 자리([AccountTransactionStage])에서 멈춰 세워 겹침을 결정적으로 만든다.
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountMergeEngineTest {
    private val schema = "account_merge_engine"
    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    private val pool = EngineSupport.schemaPool(schema, size = 8)
    private val jdbc = JdbcTemplate(pool)
    @Volatile private var atMergeStage: (AccountTransactionStage) -> Unit = {}
    @Volatile private var atDeleteStage: (AccountTransactionStage) -> Unit = {}
    private val store = ProgressStore(jdbc, mergeHook = { atMergeStage(it) }, deleteHook = { atDeleteStage(it) })
    private val threads = Executors.newCachedThreadPool()

    private val now = Instant.parse("2026-12-23T01:00:00Z")
    private val today = LocalDate.of(2026, 12, 23)
    private val topic = "cs/os/process"
    private val browserHash = "b".repeat(64)

    @BeforeEach
    fun reset() {
        atMergeStage = {}
        atDeleteStage = {}
        EngineSupport.recreateSchema(administrationJdbc, schema)
        store.createSchema()
    }

    @AfterAll
    fun close() {
        threads.shutdownNow()
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        pool.close()
        administration.close()
    }

    // ── 자료 ──────────────────────────────────────────────

    private fun count(sql: String, vararg arguments: Any): Int = jdbc.queryForObject(sql, Int::class.java, *arguments)!!
    private fun visitor(hash: String, lastVisitOn: LocalDate = today): Long = store.createVisitor(hash, lastVisitOn, now).id
    private fun at(minute: Long): Timestamp = Timestamp.from(now.minus(Duration.ofDays(2)).plusSeconds(minute * 60))

    private fun login(anonymousHash: String?, githubId: Long = 4242, session: String = "session-${UUID.randomUUID()}", previousSession: String? = null): AccountMergeResult =
        store.mergeIntoAccount(AccountLogin(githubId, "octo", anonymousHash, previousSession, session, now.plus(Duration.ofDays(31)), now, today), AccountSessions(setOf(githubId)))!!

    /** 먼저 한 번 로그인해 기록 주인 P 를 만든다 */
    private fun account(githubId: Long = 4242): Long = login(null, githubId).visitorId

    private fun attempt(visitorId: Long, question: Int, minute: Long, round: String? = null, gradedAt: Long? = null, topicPath: String = topic): UUID {
        val attemptId = UUID.randomUUID()
        jdbc.update("INSERT INTO quiz_attempt VALUES (?, ?, ?, ?, '답', 'sha', 'hash', ?)", attemptId, visitorId, topicPath, question, at(minute))
        round?.let { jdbc.update("INSERT INTO study_attempt (attempt_id, kind, round, ordinal, hints_used, study_sha, submitted_at) VALUES (?, 'ANSWER', ?, 1, 0, 'sha', ?)", attemptId, it, at(minute)) }
        if (round == "review") jdbc.update("INSERT INTO review_attempt (attempt_id, submitted_at) VALUES (?, ?)", attemptId, at(minute))
        gradedAt?.let { jdbc.update("INSERT INTO quiz_grade VALUES (?, 'CORRECT', ?)", attemptId, at(it)) }
        return attemptId
    }

    private fun prediction(visitorId: Long, section: String, minute: Long) =
        jdbc.update("INSERT INTO study_prediction VALUES (?, ?, ?, ?, 'sha', '예측', ?)", UUID.randomUUID(), visitorId, topic, section, at(minute))
    private fun contrast(visitorId: Long, section: String, minute: Long) =
        jdbc.update("INSERT INTO study_contrast VALUES (?, ?, ?, ?, 'SAME', NULL, ?)", UUID.randomUUID(), visitorId, topic, section, at(minute))
    private fun hint(visitorId: Long, question: Int, minute: Long, slot: Int = 1) =
        jdbc.update("INSERT INTO study_hint (hint_id, visitor_id, topic_path, question_number, slot, draft, opened_at) VALUES (?, ?, ?, ?, ?, '초안', ?)",
            UUID.randomUUID(), visitorId, topic, question, slot, at(minute))
    private fun connection(visitorId: Long, slot: Int, minute: Long, topicPath: String = topic) =
        jdbc.update("INSERT INTO study_connection VALUES (?, ?, ?, ?, ?, ?)", UUID.randomUUID(), visitorId, topicPath, slot, "연결 $minute", at(minute))
    private fun report(version: String, minute: Long) =
        TopicReport(UUID.randomUUID(), topic, TopicReportKind.STUDY_DONE, version, "sha", "{}", at(minute).toInstant())

    /** 모든 기록 표 · 계정 표의 내용 — 되돌림을 글자까지 견준다 */
    private fun snapshot(): Map<String, List<String>> =
        (ProgressStore.RECORD_TABLES + listOf("quiz_grade", "quiz_opinion", "study_attempt", "study_element_check", "review_attempt", "study_visitor", "account", "account_session"))
            .associateWith { table -> jdbc.queryForList("SELECT t::text FROM $table t ORDER BY 1", String::class.java).map { it!! } }

    private fun <T> later(work: () -> T): Future<T> = threads.submit(Callable { work() })

    private fun failureOf(future: Future<*>): Throwable? = try { future.get(20, TimeUnit.SECONDS); null } catch (error: ExecutionException) { error.cause }

    /** 이 스키마의 다른 문장이 잠금을 기다릴 때까지 */
    private fun awaitBlocked(blocked: Int = 1) {
        repeat(200) {
            if (administrationJdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'", Int::class.java)!! >= blocked) return
            Thread.sleep(20)
        }
        fail<Unit>("잠금을 기다리는 문장이 없다")
    }

    private fun lockableNow(sql: String): Boolean = try { administrationJdbc.queryForList(sql); true } catch (_: DataAccessException) { false }

    // ── 옮김 ──────────────────────────────────────────────

    @Test
    fun `첫 로그인은 브라우저의 방문자 줄을 그대로 기록 주인으로 삼고 옛 토큰은 더는 닿지 않는다`() {
        val browser = visitor(browserHash, today.minusDays(5))
        val attemptId = attempt(browser, 1, 0)
        val merged = login(browserHash, session = "first")
        assertEquals(browser to true, merged.visitorId to merged.adopted)
        assertNull(store.findVisitor(browserHash))
        val session = store.findSessionVisitor("first", now)!!
        assertEquals(browser to today, session.visitor.id to session.visitor.lastVisitOn)
        assertEquals("account:${session.accountId}", jdbc.queryForObject("SELECT token_hash FROM study_visitor WHERE id = ?", String::class.java, browser))
        assertNotNull(store.findAttempt(browser, attemptId))
        assertNull(store.findSessionVisitor("first", now.plus(Duration.ofDays(31))))
    }

    @Test
    fun `겹치지 않는 기록은 열쇠와 내용이 그대로인 채 모두 옮겨지고 다시 합쳐도 달라지지 않는다`() {
        val target = account()
        val browser = visitor(browserHash)
        attempt(target, 1, 1)
        val graded = attempt(browser, 1, 5, gradedAt = 6)
        store.recordOpinion(QuizOpinion(graded, "의견", null, OpinionSource.LOCAL, now))
        attempt(browser, 2, 5, round = "learn")
        attempt(browser, 1, 7, round = "review", gradedAt = 8)
        jdbc.update("INSERT INTO reading_mark (visitor_id, topic_path, is_read, marked_at) VALUES (?, ?, true, ?)", browser, topic, at(3))
        prediction(browser, "s1", 1); contrast(browser, "s1", 2); hint(browser, 2, 4); connection(browser, 1, 9)
        store.insertTopicReport(browser, report("v1", 9))
        // 주인 칸을 뺀 내용
        fun contents() = ProgressStore.RECORD_TABLES.associateWith { table ->
            jdbc.queryForList("SELECT (to_jsonb(t) - 'visitor_id')::text FROM $table t ORDER BY 1", String::class.java)
        }
        val before = contents()

        val merged = login(browserHash, session = "second")
        assertEquals(before, contents())
        assertEquals(mapOf("quiz_attempt" to 3, "reading_mark" to 1, "study_prediction" to 1, "study_contrast" to 1, "study_hint" to 1, "study_connection" to 1,
            "topic_report" to 1), merged.moved)
        assertTrue(merged.dropped.values.all { it == DroppedUnits(0, 0) })
        ProgressStore.RECORD_TABLES.forEach { table -> assertEquals(0, count("SELECT count(*) FROM $table WHERE visitor_id <> ?", target), table) }
        assertEquals(0, count("SELECT count(*) FROM study_visitor WHERE id = ?", browser))
        assertEquals(1, count("SELECT count(*) FROM quiz_opinion WHERE attempt_id = ?", graded))

        val again = login(browserHash)
        assertTrue(again.moved.isEmpty())
        assertEquals(before, contents())
    }

    @Test
    fun `겹친 단위는 더 최근에 쓴 쪽만 남고 같은 시각이면 계정 쪽이 남는다`() {
        val target = account()
        val browser = visitor(browserHash)
        // 절 s1: 브라우저의 예측이 나중 · s2: 계정의 대조가 나중 · s3: 같은 시각
        prediction(target, "s1", 1); contrast(target, "s1", 2); prediction(browser, "s1", 3)
        prediction(browser, "s2", 4); contrast(target, "s2", 5); prediction(target, "s2", 1)
        prediction(browser, "s3", 6); prediction(target, "s3", 6)
        // 질문 1: 브라우저의 채점이 나중 · 질문 2: 계정의 힌트가 나중(브라우저는 시도만)
        val olderAttempt = attempt(target, 1, 3, round = "learn", gradedAt = 4); hint(target, 1, 2)
        val newerAttempt = attempt(browser, 1, 1, round = "learn", gradedAt = 9)
        val droppedAttempt = attempt(browser, 2, 1, round = "learn"); hint(target, 2, 8)
        val wikiAttempt = attempt(browser, 2, 1); val reviewAttempt = attempt(browser, 2, 1, round = "review")
        connection(target, 1, 1); connection(target, 2, 1); connection(browser, 1, 5)
        store.insertTopicReport(target, report("v1", 9)); store.insertTopicReport(browser, report("v1", 1)); store.insertTopicReport(browser, report("v2", 1))

        val merged = login(browserHash)
        assertEquals(mapOf("section" to DroppedUnits(2, 1), "question" to DroppedUnits(1, 1), "connection" to DroppedUnits(0, 1), "report" to DroppedUnits(1, 0)), merged.dropped)
        val kept = store.studyRecordsOf(target, topic)
        assertEquals(mapOf("s1" to at(3).toInstant(), "s2" to at(1).toInstant(), "s3" to at(6).toInstant()), kept.predictions.associate { it.sectionId to it.submittedAt })
        assertEquals(listOf("s2"), kept.contrasts.map { it.sectionId })
        assertEquals(listOf(newerAttempt), kept.attempts.map { it.attemptId })
        assertEquals(listOf(2), kept.hints.map { it.questionNumber })
        assertEquals(listOf("연결 5"), kept.connections.map { it.text })
        assertEquals(mapOf("v1" to at(9).toInstant(), "v2" to at(1).toInstant()), store.topicReportsOf(target, 10, 0).associate { it.version to it.createdAt })
        assertEquals(setOf(newerAttempt, wikiAttempt, reviewAttempt),
            jdbc.queryForList("SELECT attempt_id FROM quiz_attempt WHERE visitor_id = ?", UUID::class.java, target).toSet())
        assertEquals(0, count("SELECT count(*) FROM study_attempt WHERE attempt_id IN (?, ?)", olderAttempt, droppedAttempt))
    }

    @Test
    fun `다시 시도에서의 포기가 가장 최근이면 그 질문이 이기고 Claude 의 제안은 세지 않는다`() {
        val target = account()
        val browser = visitor(browserHash)
        fun check(attemptId: UUID, source: String, elementNumber: Int, minute: Long) =
            jdbc.update("INSERT INTO study_element_check (attempt_id, source, element_no, created_at) VALUES (?, ?, ?, ?)", attemptId, source, elementNumber, at(minute))
        // 질문 1: 브라우저의 첫 시도는 먼저지만 포기가 가장 나중 · 질문 2: 브라우저 쪽에서 가장 나중인 것이 Claude 의 제안(0번 = 제안 실패)
        val givenUp = attempt(browser, 1, 1, round = "learn", gradedAt = 2); check(givenUp, "learner", 0, 9)
        attempt(target, 1, 4, round = "learn", gradedAt = 5)
        check(attempt(browser, 2, 1, round = "learn"), "claude", 0, 9)
        val kept = attempt(target, 2, 4, round = "learn")

        assertEquals(DroppedUnits(source = 1, target = 1), login(browserHash).dropped["question"])
        val records = store.studyRecordsOf(target, topic)
        assertEquals(setOf(givenUp, kept), records.attempts.map { it.attemptId }.toSet())
        assertEquals(listOf(givenUp), records.checks.map { it.attemptId })
    }

    @Test
    fun `커밋 앞에서 실패하면 아무것도 바뀌지 않는다`() {
        val target = account()
        val browser = visitor(browserHash)
        prediction(target, "s1", 1); prediction(browser, "s1", 2); attempt(browser, 1, 1)
        val before = snapshot()
        atMergeStage = { if (it == AccountTransactionStage.BEFORE_COMMIT) throw IllegalStateException("고장") }
        assertThrows(IllegalStateException::class.java) { login(browserHash) }
        assertThrows(IllegalStateException::class.java) { login(null, githubId = 9) }
        assertEquals(before, snapshot())
    }

    @Test
    fun `다른 계정으로 바꾸면 앞 세션만 지워지고 앞 계정의 기록은 그대로다`() {
        val browser = visitor(browserHash)
        attempt(browser, 1, 1)
        login(browserHash, githubId = 1, session = "first")
        val second = login(null, githubId = 2, session = "second", previousSession = "first")
        assertNull(store.findSessionVisitor("first", now))
        assertEquals(1, store.countAttempts(browser))
        assertEquals(0, store.countAttempts(second.visitorId))
    }

    @Test
    fun `계정의 줄은 익명 토큰으로도 다른 계정의 세션으로도 찾아지지 않는다`() {
        val other = account(githubId = 1)
        login(null, githubId = 2, session = "mine")
        jdbc.update("UPDATE study_visitor SET token_hash = ? WHERE id = ?", browserHash, other)
        assertNull(store.findVisitor(browserHash))
        jdbc.update("UPDATE account_session SET visitor_id = ? WHERE token_hash = 'mine'", other)
        assertNull(store.findSessionVisitor("mine", now))
    }

    // ── 겹침 ──────────────────────────────────────────────

    @Test
    fun `같은 계정의 두 브라우저가 함께 로그인해도 기록 주인은 하나이고 두 기록이 모두 남는다`() {
        repeat(10) { round ->
            val hashes = listOf("x$round", "y$round").map { it.padEnd(64, '0') }
            hashes.forEach { attempt(visitor(it), 1, 1) }
            val merged = hashes.map { hash -> later { login(hash, githubId = 100L + round) } }.map { it.get(20, TimeUnit.SECONDS) }
            assertEquals(1, merged.map { it.visitorId }.toSet().size)
            assertEquals(2, store.countAttempts(merged.first().visitorId))
        }
    }

    private fun answer() = AnswerSubmission(UUID.randomUUID(), topic, 1, "답", "sha", "hash")

    /** 합치기가 방문자 줄을 잠근 동안 옛 토큰의 답과 읽음 표시를 보낸다 — 둘의 실패 */
    private fun writesDuringMerge(browser: Long): List<Throwable?> {
        lateinit var writes: List<Future<*>>
        atMergeStage = { stage ->
            if (stage == AccountTransactionStage.AFTER_VISITORS_LOCKED) {
                writes = listOf(
                    later { store.recordAttempt(browser, answer(), now) },
                    later { store.recordReadingMark(browser, topic, true, now, now.minusSeconds(60), now.plusSeconds(60), 10) },
                )
                awaitBlocked(2)
            }
        }
        login(browserHash)
        return writes.map(::failureOf)
    }

    @Test
    fun `합치는 동안의 쓰기는 입양이면 계정에 남고 옮김이면 실패로 보인다`() {
        val adopted = visitor(browserHash)
        assertEquals(listOf(null, null), writesDuringMerge(adopted))
        assertEquals(1 to 1, store.countAttempts(adopted) to store.readingMarksOf(adopted).size)

        val moved = visitor(browserHash)
        writesDuringMerge(moved).forEach { assertInstanceOf(DataAccessException::class.java, it) }
        assertEquals(1, count("SELECT count(*) FROM quiz_attempt"))
        assertEquals(1, count("SELECT count(*) FROM reading_mark"))
    }

    @Test
    fun `지워질 시도에 의견을 쓰면 성공이라고 답한 뒤 사라지지 않는다`() {
        val target = account()
        val browser = visitor(browserHash)
        val losing = attempt(browser, 1, 1, round = "learn"); attempt(target, 1, 5, round = "learn")
        val winning = attempt(browser, 2, 9, round = "learn"); attempt(target, 2, 5, round = "learn")
        lateinit var opinions: List<Future<Boolean>>
        atMergeStage = { stage ->
            if (stage == AccountTransactionStage.AFTER_ATTEMPTS_LOCKED) {
                opinions = listOf(losing, winning).map { attemptId -> later { store.recordOpinion(QuizOpinion(attemptId, "의견", null, OpinionSource.LOCAL, now)) } }
                awaitBlocked(2)
            }
        }
        login(browserHash)
        assertInstanceOf(DataAccessException::class.java, failureOf(opinions[0]))
        assertTrue(opinions[1].get(20, TimeUnit.SECONDS))
        assertEquals(listOf(winning), jdbc.queryForList("SELECT attempt_id FROM quiz_opinion", UUID::class.java))
    }

    @Test
    fun `계정 줄을 먼저 잠그고 그 다음에 방문자 줄을 잠근다`() {
        val browser = visitor(browserHash)
        val target = account()
        val observed = mutableListOf<Pair<Boolean, Boolean>>()
        val observe: (AccountTransactionStage) -> Unit = { stage ->
            if (stage == AccountTransactionStage.AFTER_FIRST_LOCK) observed +=
                lockableNow("SELECT 1 FROM $schema.account FOR UPDATE NOWAIT") to
                    lockableNow("SELECT 1 FROM $schema.study_visitor WHERE id IN ($browser, $target) FOR UPDATE NOWAIT")
        }
        atMergeStage = observe
        atDeleteStage = observe
        login(browserHash)
        store.deleteAccountRecords(jdbc.queryForObject("SELECT id FROM account", Long::class.java)!!)
        assertEquals(listOf(false to true, false to true), observed)
    }

    @Test
    fun `합치기와 계정의 기록 지우기가 겹치면 뒤에 온 쪽이 기다렸다가 끝난다`() {
        val target = account()
        attempt(visitor(browserHash), 1, 1); attempt(target, 1, 1)
        val accountId = jdbc.queryForObject("SELECT id FROM account", Long::class.java)!!
        lateinit var deletion: Future<Int>
        atMergeStage = { if (it == AccountTransactionStage.AFTER_FIRST_LOCK) { deletion = later { store.deleteAccountRecords(accountId) }; awaitBlocked() } }
        login(browserHash)
        assertEquals(2, deletion.get(20, TimeUnit.SECONDS))
        assertEquals(listOf(0, 0, 0, 1), listOf("quiz_attempt", "study_visitor", "account_session", "account").map { count("SELECT count(*) FROM $it") })
    }

    /**
     * 끝냄의 보고(②)는 방문자 줄을 잠그지 않고 넣는다 — 다른 기기가 같은 보고를 계정에 넣는 중이면 합치기와 서로 기다릴 수 있고, 그때 PostgreSQL 이 한쪽을 끊는다.
     * 어느 쪽이 끊기든 보고는 하나이고, 끊긴 합치기는 아무것도 바꾸지 않아 다시 할 수 있다
     */
    @Test
    fun `합치는 동안 계정에 같은 보고가 들어와도 보고는 하나이고 합치기는 되거나 통째로 되돌려진다`() {
        val target = account()
        val browser = visitor(browserHash)
        store.insertTopicReport(browser, report("v1", 1))
        attempt(browser, 1, 1)
        lateinit var insertion: Future<*>
        atMergeStage = { if (it == AccountTransactionStage.AFTER_ATTEMPTS_LOCKED) { insertion = later { store.insertTopicReport(target, report("v1", 5)) }; awaitBlocked() } }
        val failure = runCatching { login(browserHash) }.exceptionOrNull()
        insertion.get(20, TimeUnit.SECONDS)
        if (failure != null) {
            assertInstanceOf(DataAccessException::class.java, failure)
            assertEquals(1, store.countAttempts(browser))
            atMergeStage = {}
            login(browserHash)
        }
        assertEquals(1, count("SELECT count(*) FROM topic_report"))
        assertEquals(1, store.countAttempts(target))
    }

    /** 합치기가 방문자 줄을 잠근 동안 같은 브라우저의 다른 탭이 익명 쿠키로 내 기록 지우기를 보낸다 — 그 응답 */
    private fun deletionDuringMerge(bed: StudyTestBed, cookie: Cookie): MockHttpServletResponse {
        lateinit var deletion: Future<MockHttpServletResponse>
        atMergeStage = { stage ->
            if (stage == AccountTransactionStage.AFTER_VISITORS_LOCKED) {
                deletion = later { bed.perform(MockMvcRequestBuilders.delete("/api/quiz/my-records").cookie(cookie)) }
                awaitBlocked()
            }
        }
        login(VisitorToken.hash(cookie.value), session = "merged")
        return deletion.get(20, TimeUnit.SECONDS)
    }

    private fun assertNotDeleted(bed: StudyTestBed, response: MockHttpServletResponse) = assertAll(
        { assertEquals(503, response.status, bed.text(response)) },
        { assertEquals("not_fully_deleted", bed.errorCode(response)) },
        { assertEquals("failed", (bed.body(response)["data"] as Map<*, *>)["quiz_records"]) },
        { assertNull(response.getCookie("study_visitor"), "지우지 못했는데 방문자 쿠키를 만료시켰다") },
    )

    @Test
    fun `익명의 기록 지우기가 옮기는 합치기와 겹치면 지웠다고 답하지 않는다`() {
        StudyTestBed(records = store).use { bed ->
            val target = account()
            attempt(target, 1, 1)
            val cookie = bed.knownVisitor()
            attempt(store.findVisitor(VisitorToken.hash(cookie.value))!!.id, 1, 2)
            val response = deletionDuringMerge(bed, cookie)
            assertAll(
                { assertEquals(2, store.countAttempts(target), "계정의 기록 수") },
                { assertEquals(target, store.findSessionVisitor("merged", now)?.visitor?.id, "새 세션") },
                { assertNotDeleted(bed, response) },
            )
            // 합친 뒤 옛 쿠키로 다시 누르면 모르는 방문자다 — 지금의 답(지울 것이 없음) 그대로
            val again = bed.perform(MockMvcRequestBuilders.delete("/api/quiz/my-records").cookie(cookie))
            assertEquals(200 to 0, again.status to bed.data(again)["deleted_attempts"])
        }
    }

    @Test
    fun `익명의 기록 지우기가 입양과 겹치면 계정의 기록과 새 세션을 지우지 않는다`() {
        StudyTestBed(records = store).use { bed ->
            val cookie = bed.knownVisitor()
            val browser = store.findVisitor(VisitorToken.hash(cookie.value))!!.id
            attempt(browser, 1, 1)
            val response = deletionDuringMerge(bed, cookie)
            assertAll(
                { assertEquals(1, store.countAttempts(browser), "계정의 기록 수") },
                { assertEquals(browser, store.findSessionVisitor("merged", now)?.visitor?.id, "새 세션") },
                { assertNotDeleted(bed, response) },
            )
        }
    }

    // ── 받아들인 한계 ─────────────────────────────────────

    @Test
    fun `받아들인 한계 - 합친 결과로 비로소 끝난 주제에는 study_done 보고가 생기지 않는다`() {
        // 이 보고는 통합을 DONE 으로 넘기는 학습 쓰기 안에서만 들어간다. 합치기도 보고를 넣게 고치면 끝의 0 을 1 로 바꾼다
        StudyTestBed(records = store).use { bed ->
            bed.installRetrieve()
            // 노트북: 옛 판에서 끝냈다(옛 판의 보고 하나)
            val laptop = bed.visitorAtAlphaQuiz()
            bed.passQuestion("Q1", laptop)
            listOf(RetrieveFixture.BRAVO, RetrieveFixture.CHARLIE).forEach { bed.predictAndContrast(it.order, laptop, RetrieveFixture.TOPIC) }
            bed.passQuestion("Q2", laptop)
            assertEquals(200, bed.connect(listOf("노트북의 연결 쓰기 — 전환으로 이어진다"), laptop).status)
            bed.passQuestion("Q3", laptop)
            // 새 판에 절 하나가 늘었다. 폰: 새 판에서 통합의 퀴즈(Q3) 앞까지
            bed.commit("b7".repeat(20), mapOf("${RetrieveFixture.TOPIC}/4-study.md" to ReportFixture.studyWithStagedRead(RetrieveFixture.TOPIC)))
            bed.clock.advance(Duration.ofHours(1))
            val phone = bed.visitorAtAlphaQuiz()
            bed.passQuestion("Q1", phone)
            listOf(RetrieveFixture.BRAVO, StudyFixture.READ, RetrieveFixture.CHARLIE).forEach { bed.predictAndContrast(it.order, phone, RetrieveFixture.TOPIC) }
            bed.passQuestion("Q2", phone)
            assertEquals(200, bed.connect(listOf("폰의 연결 쓰기 — 전환으로 이어진다"), phone).status)
            fun stateOf(cookie: Cookie) = integrationOf(bed.data(bed.topic(RetrieveFixture.TOPIC, cookie)))["state"]
            listOf(laptop, phone).forEach { assertNotEquals("DONE", stateOf(it), "준비: 새 판에서 이미 끝났다") }

            login(VisitorToken.hash(laptop.value))
            val session = VisitorToken.issueSession()
            login(VisitorToken.hash(phone.value), session = VisitorToken.hash(session))

            val progress = StudyProgressService(store, bed.clock, bed.logs.requestLog, accountSessions = AccountSessions(setOf(4242)))
            val service = StudyService(bed.notes, progress, bed.clock, bed.logs.requestLog, bed.newVisitorLimit, bed.grader, bed.gradingQuota, bed.gradingClaim)
            val merged = MockMvcBuilders.standaloneSetup(StudyController(service, bed.logs.requestLog)).build()
                .perform(MockMvcRequestBuilders.get("/api/study/topic").param("topic", RetrieveFixture.TOPIC).cookie(Cookie("study_visitor", session))).andReturn().response
            assertEquals("DONE", integrationOf(bed.data(merged))["state"], "합친 기록으로 주제가 끝나야 한다")
            val newVersion = ReportFixture.studyVersion(StudyFixture.SUMMARY, ReportFixture.studyWithStagedRead(RetrieveFixture.TOPIC))
            assertEquals(1, count("SELECT count(*) FROM topic_report WHERE kind = 'study_done'"), "옛 판의 보고")
            assertEquals(0, count("SELECT count(*) FROM topic_report WHERE version = ?", newVersion))
        }
    }

    // ── 지우기와 정리 ─────────────────────────────────────

    @Test
    fun `계정의 기록 지우기는 그 계정의 기록과 모든 세션만 지운다`() {
        val browser = visitor(browserHash)
        attempt(browser, 1, 1); attempt(browser, 2, 1)
        login(browserHash, githubId = 1, session = "phone"); login(null, githubId = 1, session = "laptop")
        login(null, githubId = 2, session = "other")
        val anonymous = visitor("n".repeat(64))
        assertEquals(2, store.deleteAccountRecords(store.findSessionVisitor("phone", now)!!.accountId))
        assertEquals(listOf("other"), jdbc.queryForList("SELECT token_hash FROM account_session", String::class.java))
        assertEquals(2, count("SELECT count(*) FROM account"))
        assertEquals(1, count("SELECT count(*) FROM study_visitor WHERE id = ?", anonymous))
    }

    @Test
    fun `1년 정리는 익명 방문자만 지우고 고른 사이에 계정으로 간 줄도 지우지 않는다`() {
        val target = account()
        jdbc.update("UPDATE study_visitor SET last_visit_on = ? WHERE id = ?", today.minusYears(2), target)
        visitor("n".repeat(64), today.minusYears(2))
        val cutoff = today.minusYears(1)
        assertEquals(1, store.countVisitorsLastVisitedBefore(cutoff))
        assertEquals(1, store.deleteVisitorsLastVisitedBefore(cutoff, 10))
        assertEquals(1, count("SELECT count(*) FROM study_visitor WHERE id = ?", target))

        val adopted = visitor(browserHash, today.minusYears(2))
        lateinit var purge: Future<Int>
        atMergeStage = { if (it == AccountTransactionStage.BEFORE_COMMIT) { purge = later { store.deleteVisitorsLastVisitedBefore(cutoff, 10) }; awaitBlocked() } }
        login(browserHash, githubId = 7, session = "adopted")
        assertEquals(0, purge.get(20, TimeUnit.SECONDS))
        assertEquals(adopted, store.findSessionVisitor("adopted", now)?.visitor?.id)
    }

    @Test
    fun `세션의 연장은 문턱 아래일 때 한 번이고 만료된 세션만 정리된다`() {
        login(null, session = "live")
        login(null, session = "expired")
        jdbc.update("UPDATE account_session SET expires_at = ? WHERE token_hash = 'expired'", Timestamp.from(now.minusSeconds(1)))
        val later = now.plus(Duration.ofDays(2))
        assertEquals(listOf(1, 0), List(2) { store.extendSession("live", later.plus(Duration.ofDays(31)), later.plus(Duration.ofDays(30))) })
        assertEquals(1, store.deleteExpiredSessions(now))
        assertEquals(listOf("live"), jdbc.queryForList("SELECT token_hash FROM account_session", String::class.java))
    }

    @Test
    fun `두 쪽에 5천 줄씩 있어도 문장의 기한 안에 합친다`() {
        val target = account()
        val browser = visitor(browserHash)
        listOf(target to 0, browser to 1).forEach { (visitorId, minute) ->
            jdbc.update("INSERT INTO quiz_attempt SELECT gen_random_uuid(), ?, 'cs/os/' || (number % 250), number % 20, '답', 'sha', 'hash', ? FROM generate_series(1, 5000) number",
                visitorId, at(minute.toLong()))
            jdbc.update("INSERT INTO study_attempt (attempt_id, kind, ordinal, hints_used, study_sha, submitted_at) SELECT attempt_id, 'ANSWER', 1, 0, 'sha', submitted_at " +
                "FROM quiz_attempt WHERE visitor_id = ?", visitorId)
        }
        val startedAt = System.nanoTime()
        val merged = login(browserHash)
        println("merge of 5000 + 5000 rows took_ms=${(System.nanoTime() - startedAt) / 1_000_000} dropped=${merged.dropped}")
        assertEquals(5_000, store.countAttempts(target))
    }
}
