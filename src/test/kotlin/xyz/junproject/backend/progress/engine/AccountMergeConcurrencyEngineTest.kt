package xyz.junproject.backend.progress.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.jdbc.core.JdbcTemplate
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.engine.AccountEngineRows.Companion.NOW
import xyz.junproject.backend.progress.engine.AccountEngineRows.Companion.TODAY
import xyz.junproject.backend.progress.engine.AccountEngineRows.Companion.TOPIC
import xyz.junproject.backend.progress.engine.AccountEngineRows.Companion.at
import xyz.junproject.backend.progress.engine.AccountEngineRows.Companion.hashOf
import xyz.junproject.backend.progress.infra.AccountTransactionStage
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.ContrastVerdict
import xyz.junproject.backend.progress.usecase.OpinionSource
import xyz.junproject.backend.progress.usecase.QuizOpinion
import xyz.junproject.backend.progress.usecase.ReadingMarkWrite
import xyz.junproject.backend.progress.usecase.StudyContrast
import xyz.junproject.backend.progress.usecase.StudyHint
import xyz.junproject.backend.progress.usecase.StudyPrediction
import xyz.junproject.backend.progress.usecase.StudyWrite
import xyz.junproject.backend.progress.usecase.TopicReport
import xyz.junproject.backend.progress.usecase.TopicReportKind
import xyz.junproject.backend.progress.usecase.TopicReportWrite
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * 실제 PostgreSQL — 합치기 · 지우기 · 정리 · 쓰기가 겹칠 때(설계 3.6 · 3.8 · I6 · I20 · I21 · I23). 겹침은 고리와 열어 둔 트랜잭션으로 만든다 —
 * 시간을 재지 않고 "끝났거나 잠금을 기다린다"를 DB 에 물어 다음으로 간다.
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountMergeConcurrencyEngineTest {
    private val schema = "account_merge_concurrency_engine"
    private val administration = EngineSupport.administration(size = 2)
    private val administrationJdbc = JdbcTemplate(administration)
    private val pool = EngineSupport.schemaPool(schema, size = 16)
    private val jdbc = JdbcTemplate(pool)
    @Volatile private var atMergeStage: (AccountTransactionStage) -> Unit = {}
    @Volatile private var atDeleteStage: (AccountTransactionStage) -> Unit = {}
    private val store = ProgressStore(jdbc, mergeHook = { atMergeStage(it) }, deleteHook = { atDeleteStage(it) })
    private val rows = AccountEngineRows(jdbc, store, administrationJdbc)
    private val threads = Executors.newCachedThreadPool()
    private val browserHash = hashOf("b")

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

    private fun <T> later(work: () -> T): Future<T> = threads.submit(Callable { work() })
    private fun <T> Future<T>.result(): T = get(30, TimeUnit.SECONDS)
    private fun account(): Long = rows.login(null).visitorId

    /** 커밋하지 않은 트랜잭션을 열어 두고 [work] 를 부른다. [work] 가 돌려준 뒤 남은 것이 있으면 되돌린다 */
    private fun <T> withOpenTransaction(work: (Connection) -> T): T = pool.connection.use { connection ->
        connection.autoCommit = false
        try { work(connection) } finally { connection.rollback(); connection.autoCommit = true }
    }

    private fun Connection.run(sql: String, vararg arguments: Any): Int = prepareStatement(sql).use { statement ->
        arguments.forEachIndexed { index, argument -> statement.setObject(index + 1, argument) }
        statement.executeUpdate()
    }

    // ── 합치는 동안의 쓰기 ──────────────────────────────────

    /** 브라우저의 옛 토큰으로 들어오는 쓰기 하나 — [write] 가 참이면 "저장했다"고 답한 것이다. [saved] 는 그 줄을 세는 SQL(주인 번호 하나를 받는다) */
    private class LateWrite(val what: String, val saved: String, val write: () -> Boolean)

    private fun lateWrites(browser: Long, windowAttempt: UUID, wikiAttempt: UUID, ungradedLearnAttempt: UUID): List<LateWrite> {
        val answerId = UUID.randomUUID(); val predictionId = UUID.randomUUID(); val contrastId = UUID.randomUUID()
        val hintId = UUID.randomUUID(); val reportId = UUID.randomUUID()
        val dayStart = NOW.minusSeconds(3_600); val dayEnd = NOW.plusSeconds(3_600)
        val late = "cs/late"
        return listOf(
            LateWrite("일반 답", "SELECT count(*) FROM quiz_attempt WHERE attempt_id = '$answerId' AND visitor_id = ?") {
                store.recordAttempt(browser, AnswerSubmission(answerId, late, 1, "늦은 답", "sha", "hash"), NOW) != null
            },
            LateWrite("읽음", "SELECT count(*) FROM reading_mark WHERE topic_path = '$late' AND visitor_id = ?") {
                store.recordReadingMark(browser, late, true, NOW, dayStart, dayEnd, 100) is ReadingMarkWrite.Saved
            },
            LateWrite("예측", "SELECT count(*) FROM study_prediction WHERE prediction_id = '$predictionId' AND visitor_id = ?") {
                store.recordPrediction(browser, StudyPrediction(predictionId, late, "s1", "sha", "늦은 예측", NOW), { true }, dayStart, dayEnd, 100) is StudyWrite.Stored
            },
            LateWrite("대조", "SELECT count(*) FROM study_contrast WHERE contrast_id = '$contrastId' AND visitor_id = ?") {
                store.recordContrast(browser, StudyContrast(contrastId, late, "s2", ContrastVerdict.SAME, null, NOW), { true }, dayStart, dayEnd, 100) is StudyWrite.Stored
            },
            LateWrite("힌트", "SELECT count(*) FROM study_hint WHERE hint_id = '$hintId' AND visitor_id = ?") {
                store.inStudyLock(browser, late) { session -> session.insertHint(StudyHint(hintId, late, 1, 1, "늦은 초안", NOW)) }
                true
            },
            LateWrite("보고", "SELECT count(*) FROM topic_report WHERE report_id = '$reportId' AND visitor_id = ?") {
                store.insertTopicReport(browser, TopicReport(reportId, late, TopicReportKind.PATH_COMPLETED, "v1", "sha", "{}", NOW)) == TopicReportWrite.Saved
            },
            LateWrite("이긴 답의 의견", "SELECT count(*) FROM quiz_opinion o JOIN quiz_attempt a USING (attempt_id) WHERE attempt_id = '$windowAttempt' AND a.visitor_id = ?") {
                store.recordOpinion(QuizOpinion(windowAttempt, "의견", null, OpinionSource.LOCAL, NOW))
            },
            LateWrite("위키 답의 채점", "SELECT count(*) FROM quiz_grade g JOIN quiz_attempt a USING (attempt_id) WHERE attempt_id = '$wikiAttempt' AND a.visitor_id = ?") {
                store.recordGrade(browser, wikiAttempt, Grade.CORRECT, NOW) != null
            },
            LateWrite("이긴 답의 채점", "SELECT count(*) FROM quiz_grade g JOIN quiz_attempt a USING (attempt_id) WHERE attempt_id = '$ungradedLearnAttempt' AND a.visitor_id = ?") {
                store.recordGrade(browser, ungradedLearnAttempt, Grade.CORRECT, NOW) != null
            },
        )
    }

    /** 그 자리에서 합치기를 세우고 모든 쓰기를 보낸 뒤 이어 간다 — 쓰기마다 (저장했다고 답했나, 합친 뒤 계정에 있나) */
    private fun writeAt(stage: AccountTransactionStage, overlapping: Boolean): Map<String, Pair<Boolean, Int>> {
        reset()
        val target = if (overlapping) account() else null
        val browser = rows.visitor(browserHash)
        val winning = rows.learnAttempt(browser, TOPIC, 1, 9); val ungraded = rows.learnAttempt(browser, TOPIC, 2, 9); val wiki = rows.attempt(browser, TOPIC, 3, 9)
        target?.let { rows.learnAttempt(it, TOPIC, 1, 5); rows.learnAttempt(it, TOPIC, 2, 5) }
        val writes = lateWrites(browser, winning, wiki, ungraded)
        var sent: List<Future<Boolean>> = emptyList()
        atMergeStage = { reached ->
            if (reached == stage) {
                sent = writes.map { write -> later { try { write.write() } catch (_: DataAccessException) { false } } }
                rows.awaitSettled(sent)
            }
        }
        val owner = rows.login(browserHash).visitorId
        assertEquals(writes.size, sent.size, "준비: $stage 에 서지 않았다")
        return writes.zip(sent).associate { (write, answer) -> write.what to (answer.result() to rows.count(write.saved, owner)) }
    }

    @Test
    fun `합치는 어느 자리에서 쓰든 저장했다고 답한 기록은 계정에 있다`() {
        AccountTransactionStage.entries.forEach { stage ->
            writeAt(stage, overlapping = true).forEach { (what, answer) ->
                val (accepted, present) = answer
                if (accepted) assertEquals(1, present, "$stage 의 $what: 저장했다고 답한 기록이 없다")
            }
        }
    }

    @Test
    fun `방문자 줄을 잠그기 전에 들어온 쓰기는 모두 저장되고 계정으로 옮겨진다`() {
        val answers = writeAt(AccountTransactionStage.AFTER_FIRST_LOCK, overlapping = true)
        assertEquals(answers.mapValues { true to 1 }, answers)
    }

    @Test
    fun `입양이면 합치는 동안의 쓰기도 모두 계정에 남는다`() {
        listOf(AccountTransactionStage.AFTER_VISITORS_LOCKED, AccountTransactionStage.BEFORE_COMMIT).forEach { stage ->
            val answers = writeAt(stage, overlapping = false)
            assertEquals(answers.mapValues { true to 1 }, answers, "$stage")
        }
    }

    @Test
    fun `먼저 시작해 아직 커밋하지 않은 답을 기다렸다가 함께 옮긴다`() {
        val target = account()
        val browser = rows.visitor(browserHash)
        val attemptId = UUID.randomUUID()
        val merge = withOpenTransaction { connection ->
            connection.run("INSERT INTO quiz_attempt VALUES (?, ?, 'cs/late', 1, '답', 'sha', 'hash', ?)", attemptId, browser, at(1))
            val merge = later { rows.login(browserHash) }
            rows.awaitBlocked()
            assertFalse(merge.isDone)
            connection.commit()
            merge.also { it.result() }
        }
        assertEquals(1, merge.result().moved["quiz_attempt"])
        assertEquals(1, rows.count("SELECT count(*) FROM quiz_attempt WHERE attempt_id = ? AND visitor_id = ?", attemptId, target))
    }

    /**
     * 시도 줄에만 매인 쓰기(채점 · 의견)가 커밋 직전일 때 합치기가 온다 — 합치기는 시도 줄의 잠금에서 기다린 **뒤에** 쓴 시각을 읽어야 한다.
     * 채점은 쓴 시각에 들므로, 기다리기 전에 읽었다면 진 쪽이 되어 방금 저장한 채점이 사라진다
     */
    @Test
    fun `먼저 시작한 채점을 기다린 뒤에 어느 쪽이 나중인지 정한다`() {
        listOf(true, false).forEach { browserGrades ->
            reset()
            val target = account()
            val browser = rows.visitor(browserHash)
            val browserAttempt = rows.learnAttempt(browser, TOPIC, 1, if (browserGrades) 1 else 9)
            val targetAttempt = rows.learnAttempt(target, TOPIC, 1, 5)
            val graded = if (browserGrades) browserAttempt else targetAttempt
            withOpenTransaction { connection ->
                connection.run("INSERT INTO quiz_grade VALUES (?, 'CORRECT', ?)", graded, at(20))
                val merge = later { rows.login(browserHash) }
                rows.awaitBlocked()
                connection.commit()
                merge.result()
            }
            assertEquals(listOf(graded), jdbc.queryForList("SELECT attempt_id FROM quiz_attempt WHERE visitor_id = ?", UUID::class.java, target), "브라우저가 채점: $browserGrades")
            assertEquals(1, rows.count("SELECT count(*) FROM quiz_grade WHERE attempt_id = ?", graded))
        }
    }

    @Test
    fun `먼저 시작한 의견은 합치기 앞의 기록과 같은 대우를 받는다`() {
        val target = account()
        val browser = rows.visitor(browserHash)
        val winning = rows.learnAttempt(browser, TOPIC, 1, 9); rows.learnAttempt(target, TOPIC, 1, 5)
        val losing = rows.learnAttempt(browser, TOPIC, 2, 1); val kept = rows.learnAttempt(target, TOPIC, 2, 5)
        withOpenTransaction { connection ->
            listOf(winning, losing).forEach { connection.run("INSERT INTO quiz_opinion VALUES (?, '의견', NULL, 'local', ?)", it, at(30)) }
            val merge = later { rows.login(browserHash) }
            rows.awaitBlocked()
            connection.commit()
            merge.result()
        }
        // 의견의 시각은 쓴 시각에 들지 않는다(설계 3.4 의 표) — 진 답은 의견과 함께 지워지고 이긴 답의 의견은 남는다
        assertEquals(setOf(winning, kept), jdbc.queryForList("SELECT attempt_id FROM quiz_attempt WHERE visitor_id = ?", UUID::class.java, target).toSet())
        assertEquals(listOf(winning), jdbc.queryForList("SELECT attempt_id FROM quiz_opinion", UUID::class.java))
    }

    @Test
    fun `지워질 답의 채점은 합치는 동안 성공이라고 답하지 않는다`() {
        val target = account()
        val browser = rows.visitor(browserHash)
        val losing = rows.learnAttempt(browser, TOPIC, 1, 1); rows.learnAttempt(target, TOPIC, 1, 5)
        lateinit var grading: Future<Boolean>
        atMergeStage = { stage ->
            if (stage == AccountTransactionStage.AFTER_ATTEMPTS_LOCKED) {
                grading = later { try { store.recordGrade(browser, losing, Grade.CORRECT, NOW) != null } catch (_: DataAccessException) { false } }
                rows.awaitBlocked()
            }
        }
        rows.login(browserHash)
        assertFalse(grading.result())
        assertEquals(0, rows.count("SELECT count(*) FROM quiz_grade"))
    }

    // ── 되돌림 ────────────────────────────────────────────

    /** 겹친 것과 겹치지 않은 것이 모두 있는 두 쪽 */
    private fun twoSides(): Pair<Long, Long> {
        val target = account()
        val browser = rows.visitor(browserHash)
        listOf(target to 5L, browser to 9L).forEach { (visitorId, minute) ->
            rows.prediction(visitorId, TOPIC, "s1", minute); rows.contrast(visitorId, TOPIC, "s1", minute); rows.hint(visitorId, TOPIC, 1, 1, minute)
            rows.learnAttempt(visitorId, TOPIC, 1, minute).also { rows.grade(it, minute); rows.opinion(it, minute); rows.check(it, "learner", 1, minute) }
            rows.connection(visitorId, TOPIC, 1, minute); rows.report(visitorId, TOPIC, "study_done", "v1", minute)
            rows.attempt(visitorId, TOPIC, 1, minute); rows.reading(visitorId, TOPIC, true, minute)
        }
        return target to browser
    }

    @Test
    fun `합치기가 어느 자리에서 깨지든 모든 표가 글자까지 그대로이고 다시 하면 된다`() {
        val (target, _) = twoSides()
        store.mergeIntoAccount(xyz.junproject.backend.progress.usecase.AccountLogin(1, "octo", null, null, "previous", NOW.plusSeconds(60), NOW, TODAY), xyz.junproject.backend.progress.usecase.AccountSessions(setOf(1)))
        val before = rows.snapshot()
        AccountTransactionStage.entries.forEach { broken ->
            atMergeStage = { if (it == broken) throw DataAccessResourceFailureException("고장") }
            assertThrows(DataAccessException::class.java, { rows.login(browserHash, previousSession = "previous") }, "$broken")
            assertEquals(before, rows.snapshot(), "$broken 에서 깨진 뒤")
        }
        atMergeStage = {}
        // DB 가 마지막 문장(세션 넣기)을 거절해도 같다
        jdbc.execute("CREATE FUNCTION reject_session() RETURNS trigger LANGUAGE plpgsql AS \$\$ BEGIN RAISE EXCEPTION 'rejected by test'; END \$\$")
        jdbc.execute("CREATE TRIGGER reject_session BEFORE INSERT ON account_session FOR EACH ROW EXECUTE FUNCTION reject_session()")
        assertThrows(DataAccessException::class.java) { rows.login(browserHash, previousSession = "previous") }
        assertEquals(before, rows.snapshot())
        jdbc.execute("DROP TRIGGER reject_session ON account_session")
        rows.login(browserHash)
        assertEquals(0, rows.rowsNotOwnedBy(target))
    }

    @Test
    fun `남이 오래 쥔 방문자 줄을 끝없이 기다리지 않고 아무것도 바꾸지 않은 채 실패한다`() {
        val (_, browser) = twoSides()
        val before = rows.snapshot()
        withOpenTransaction { connection ->
            connection.prepareStatement("SELECT 1 FROM study_visitor WHERE id = $browser FOR UPDATE").use { it.executeQuery().next() }
            // 풀리지 않는 잠금이다 — 상한이 없으면 result() 의 30초에 걸려 실패한다
            val merge = later { runCatching { rows.login(browserHash) } }
            assertInstanceOf(DataAccessException::class.java, merge.result().exceptionOrNull())
        }
        assertEquals(before, rows.snapshot())
    }

    // ── 지우기 · 정리와 겹침 ─────────────────────────────────

    @Test
    fun `지우기가 먼저면 합치기는 기다렸다가 새 기록 주인을 세우고 지운 기록은 돌아오지 않는다`() {
        val (target, browser) = twoSides()
        val accountId = jdbc.queryForObject("SELECT id FROM account", Long::class.java)!!
        val browserAttempts = store.countAttempts(browser)
        val browserContents = jdbc.queryForList("SELECT attempt_id FROM quiz_attempt WHERE visitor_id = ?", UUID::class.java, browser).toSet()
        lateinit var merge: Future<Long>
        atDeleteStage = { stage ->
            if (stage == AccountTransactionStage.AFTER_FIRST_LOCK) { merge = later { rows.login(browserHash, session = "after").visitorId }; rows.awaitBlocked() }
        }
        store.deleteAccountRecords(accountId)
        assertEquals(browser, merge.result())
        assertEquals(0, rows.count("SELECT count(*) FROM study_visitor WHERE id = ?", target))
        assertEquals(browserAttempts, store.countAttempts(browser))
        assertEquals(browserContents, jdbc.queryForList("SELECT attempt_id FROM quiz_attempt", UUID::class.java).toSet())
        assertEquals(browser, store.findSessionVisitor("after", NOW)?.visitor?.id)
        assertEquals(1, rows.count("SELECT count(*) FROM account"))
    }

    @Test
    fun `지우기는 계정 줄에서 기다리는 동안 기록 주인의 줄을 쥐지 않는다`() {
        val (target, _) = twoSides()
        val accountId = jdbc.queryForObject("SELECT id FROM account", Long::class.java)!!
        lateinit var deletion: Future<Int>
        var ownerWasFree = false
        atMergeStage = { stage ->
            if (stage == AccountTransactionStage.AFTER_FIRST_LOCK) {
                deletion = later { store.deleteAccountRecords(accountId) }
                rows.awaitBlocked()
                ownerWasFree = try { administrationJdbc.queryForList("SELECT 1 FROM $schema.study_visitor WHERE id = $target FOR UPDATE NOWAIT"); true } catch (_: DataAccessException) { false }
            }
        }
        rows.login(browserHash)
        deletion.result()
        assertTrue(ownerWasFree, "지우기가 기록 주인의 줄을 먼저 잠갔다 — 합치기와 엇갈리면 교착한다")
        assertEquals(0, rows.count("SELECT count(*) FROM study_visitor"))
        assertEquals(0, rows.count("SELECT count(*) FROM account_session"))
    }

    @Test
    fun `1년 정리와 겹쳐도 합친 기록은 지워지지 않고 정리가 먼저면 없는 방문자로 로그인한다`() {
        val cutoff = TODAY.minusYears(1)
        val target = account()
        val old = rows.visitor(browserHash, TODAY.minusYears(2)); val attemptId = rows.attempt(old, TOPIC, 1, 1)
        lateinit var purge: Future<Int>
        atMergeStage = { stage ->
            if (stage == AccountTransactionStage.AFTER_VISITORS_LOCKED) { purge = later { store.deleteVisitorsLastVisitedBefore(cutoff, 10) }; rows.awaitSettled(listOf(purge)) }
        }
        rows.login(browserHash)
        assertEquals(0, purge.result())
        assertEquals(1, rows.count("SELECT count(*) FROM quiz_attempt WHERE attempt_id = ? AND visitor_id = ?", attemptId, target))
        atMergeStage = {}

        val purgedFirst = rows.visitor(hashOf("c"), TODAY.minusYears(2)); rows.attempt(purgedFirst, TOPIC, 1, 1)
        val merged = withOpenTransaction { connection ->
            connection.run("DELETE FROM study_visitor WHERE id = ?", purgedFirst)
            val merge = later { rows.login(hashOf("c")) }
            rows.awaitBlocked()
            connection.commit()
            merge.result()
        }
        assertEquals(target, merged.visitorId)
        assertTrue(merged.moved.values.all { it == 0 }, merged.moved.toString())
        assertEquals(listOf(attemptId), jdbc.queryForList("SELECT attempt_id FROM quiz_attempt", UUID::class.java))
    }

    // ── 두 기기 ──────────────────────────────────────────

    @Test
    fun `겹친 기록을 가진 세 기기가 함께 로그인해도 가장 나중 것 하나만 남고 나머지는 모두 모인다`() {
        repeat(5) { round ->
            reset()
            account()
            val hashes = (1..3).map { hashOf("device$it") }
            val predictions = hashes.mapIndexed { index, hash ->
                val visitorId = rows.visitor(hash)
                rows.attempt(visitorId, TOPIC, 1, 1)
                rows.prediction(visitorId, TOPIC, "s1", index + 1L)
            }
            val merges = hashes.map { hash -> later { rows.login(hash).visitorId } }.map { it.result() }
            assertEquals(1, merges.toSet().size, "($round)")
            assertEquals(3, store.countAttempts(merges.first()), "($round)")
            assertEquals(listOf(predictions.last()), jdbc.queryForList("SELECT prediction_id FROM study_prediction", UUID::class.java), "($round)")
        }
    }

    @Test
    fun `한 브라우저의 같은 콜백 둘이 함께 와도 기록은 한 번만 옮겨진다`() {
        repeat(5) { round ->
            reset()
            val target = account()
            val browser = rows.visitor(browserHash)
            repeat(3) { rows.attempt(browser, TOPIC, it, 1) }
            val merges = List(2) { later { rows.login(browserHash) } }.map { it.result() }
            assertEquals(listOf(0, 3), merges.map { it.moved["quiz_attempt"] ?: 0 }.sorted(), "($round)")
            assertEquals(3, store.countAttempts(target), "($round)")
            assertEquals(1, rows.count("SELECT count(*) FROM study_visitor"), "($round)")
        }
    }
}
