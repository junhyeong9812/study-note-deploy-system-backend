package xyz.junproject.backend.progress.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import xyz.junproject.backend.progress.engine.AccountEngineRows.Companion.ATTEMPT_TABLES
import xyz.junproject.backend.progress.engine.AccountEngineRows.Companion.RECORD_KEYS
import xyz.junproject.backend.progress.engine.AccountEngineRows.Companion.TODAY
import xyz.junproject.backend.progress.engine.AccountEngineRows.Companion.TOPIC
import xyz.junproject.backend.progress.engine.AccountEngineRows.Companion.hashOf
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.progress.usecase.DroppedUnits
import java.time.LocalDate
import java.util.UUID
import kotlin.random.Random

/**
 * 실제 PostgreSQL — 두 기록을 합치는 규칙(설계 0.1 · 3.4 의 표 · I14 · I18 · I19 · I21). B = 브라우저의 익명 방문자, P = 계정의 기록 주인.
 * 기대값은 설계의 표에서 따로 계산한다(구현의 SQL 을 보고 쓰지 않는다).
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountMergeRulesEngineTest {
    private val schema = "account_merge_rules_engine"
    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    private val pool = EngineSupport.schemaPool(schema)
    private val jdbc = JdbcTemplate(pool)
    private val store = ProgressStore(jdbc)
    private val rows = AccountEngineRows(jdbc, store, administrationJdbc)
    private val browserHash = hashOf("b")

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

    private fun account(): Long = rows.login(null).visitorId

    // ── 쓴 시각 ───────────────────────────────────────────

    /** 한 단위를 이루는 줄을 넣는 방법 — 넣은 줄의 열쇠를 돌려준다. [minute] 이 그 단위의 쓴 시각이 된다 */
    private class Writing(val what: String, val write: (visitorId: Long, topic: String, minute: Long) -> List<Any>)

    private val sectionWritings = listOf(
        Writing("예측만") { visitorId, topic, minute -> listOf(rows.prediction(visitorId, topic, "s", minute)) },
        Writing("대조만") { visitorId, topic, minute -> listOf(rows.contrast(visitorId, topic, "s", minute)) },
        Writing("먼저 쓴 예측과 대조") { visitorId, topic, minute -> listOf(rows.prediction(visitorId, topic, "s", 1), rows.contrast(visitorId, topic, "s", minute)) },
    )
    private val questionWritings = listOf(
        Writing("힌트만") { visitorId, topic, minute -> listOf(rows.hint(visitorId, topic, 1, 1, minute)) },
        Writing("답만") { visitorId, topic, minute -> listOf(rows.learnAttempt(visitorId, topic, 1, minute)) },
        Writing("먼저 낸 답의 채점") { visitorId, topic, minute -> listOf(rows.learnAttempt(visitorId, topic, 1, 1).also { rows.grade(it, minute) }) },
        Writing("먼저 채점한 답의 포기") { visitorId, topic, minute ->
            listOf(rows.learnAttempt(visitorId, topic, 1, 1).also { rows.grade(it, 2, "WRONG"); rows.check(it, "learner", 0, minute) })
        },
        Writing("먼저 낸 답과 힌트 둘") { visitorId, topic, minute ->
            listOf(rows.learnAttempt(visitorId, topic, 1, 1), rows.hint(visitorId, topic, 1, 1, 2), rows.hint(visitorId, topic, 1, 2, minute))
        },
        Writing("먼저 채점한 첫 답과 둘째 답") { visitorId, topic, minute ->
            listOf(rows.learnAttempt(visitorId, topic, 1, 1).also { rows.grade(it, 2, "WRONG") }, rows.learnAttempt(visitorId, topic, 1, minute, ordinal = 2))
        },
    )
    private val connectionWritings = listOf(
        Writing("연결 하나") { visitorId, topic, minute -> listOf(rows.connection(visitorId, topic, 1, minute)) },
        Writing("먼저 쓴 연결과 나중 연결") { visitorId, topic, minute -> listOf(rows.connection(visitorId, topic, 1, 1), rows.connection(visitorId, topic, 2, minute)) },
        Writing("다른 자리의 연결") { visitorId, topic, minute -> listOf(rows.connection(visitorId, topic, 3, minute)) },
    )
    private val reportWritings = listOf(
        Writing("보고") { visitorId, topic, minute -> listOf(rows.report(visitorId, topic, "study_done", "v1", minute)) },
    )

    private fun keysUnder(topic: String): Set<String> = RECORD_KEYS.flatMap { (table, key) ->
        jdbc.queryForList("SELECT $key::text FROM $table WHERE topic_path = ?", String::class.java, topic)
    }.map { it!! }.toSet()

    @Test
    fun `단위의 어느 줄이 가장 나중이든 그쪽이 통째로 남고 같은 시각이면 계정 쪽이 남는다`() {
        val target = account()
        val browser = rows.visitor(browserHash)
        class Expectation(val topic: String, val kept: Set<String>, val dropped: Set<String>)
        val expectations = mutableListOf<Expectation>()
        listOf(sectionWritings, questionWritings, connectionWritings, reportWritings).forEachIndexed { unit, writings ->
            writings.forEachIndexed { browserIndex, browserWriting ->
                writings.forEachIndexed { targetIndex, targetWriting ->
                    // 분 10 이 가운데 — 브라우저가 한 분 늦음 · 같음 · 한 분 이름
                    listOf(11L to "browser", 10L to "target", 9L to "target").forEach { (browserMinute, winner) ->
                        val topic = "unit$unit/${browserWriting.what}-${targetWriting.what}/$browserIndex-$targetIndex/$browserMinute"
                        val targetKeys = targetWriting.write(target, topic, 10).map { it.toString() }.toSet()
                        val browserKeys = browserWriting.write(browser, topic, browserMinute).map { it.toString() }.toSet()
                        expectations += if (winner == "browser") Expectation(topic, browserKeys, targetKeys) else Expectation(topic, targetKeys, browserKeys)
                    }
                }
            }
        }
        rows.login(browserHash)
        assertEquals((3 * 3 + 6 * 6 + 3 * 3 + 1) * 3, expectations.size)
        expectations.forEach { assertEquals(it.kept, keysUnder(it.topic), it.topic) }
        assertEquals(0, rows.rowsNotOwnedBy(target))
        // 진 답에 매인 줄도 남지 않는다
        val dropped = expectations.flatMap { it.dropped }.toSet()
        rows.attemptContents().forEach { (table, contents) -> assertTrue(contents.none { it.first in dropped }, "$table 에 진 답의 줄이 남았다") }
    }

    @Test
    fun `학습자의 행동이 아닌 줄과 학습 흐름이 아닌 답은 겹친 질문의 쓴 시각에 들지 않는다`() {
        val target = account()
        val browser = rows.visitor(browserHash)
        val kept = rows.learnAttempt(target, TOPIC, 1, 10)
        val losing = rows.learnAttempt(browser, TOPIC, 1, 5)
        rows.check(losing, "claude", 0, 20); rows.check(losing, "claude", 1, 20)
        // 같은 질문의 위키 · 복습 답은 더 늦어도 단위에 들지 않고 모두 옮겨진다
        val wiki = rows.attempt(browser, TOPIC, 1, 30).also { rows.grade(it, 31) }
        val review = rows.reviewAttempt(browser, TOPIC, 1, 30).also { rows.grade(it, 31) }
        rows.login(browserHash)
        assertEquals(setOf(kept, wiki, review), jdbc.queryForList("SELECT attempt_id FROM quiz_attempt", UUID::class.java).toSet())
        assertEquals(2, rows.count("SELECT count(*) FROM quiz_grade"))
    }

    @Test
    fun `단위의 열쇠가 한 칸이라도 다르면 겹친 것이 아니다`() {
        val target = account()
        val browser = rows.visitor(browserHash)
        fun write(visitorId: Long, topic: String, section: String, question: Int, kind: String, version: String, minute: Long) {
            rows.prediction(visitorId, topic, section, minute); rows.contrast(visitorId, topic, section, minute)
            rows.hint(visitorId, topic, question, 1, minute); rows.learnAttempt(visitorId, topic, question, minute)
            rows.report(visitorId, topic, kind, version, minute)
        }
        write(target, TOPIC, "s1", 1, "study_done", "v1", 5); rows.connection(target, TOPIC, 1, 5)
        write(browser, TOPIC, "s2", 2, "path_completed", "v1", 9)                       // 같은 주제 · 다른 절 · 다른 질문 · 다른 종류
        rows.report(browser, TOPIC, "study_done", "v2", 9)                               // 다른 판
        write(browser, "$TOPIC-2", "s1", 1, "study_done", "v1", 9); rows.connection(browser, "$TOPIC-2", 1, 9)   // 다른 주제
        val before = rows.recordContents()
        val merged = rows.login(browserHash)
        assertEquals(before, rows.recordContents())
        assertEquals(0, rows.rowsNotOwnedBy(target))
        assertTrue(merged.dropped.values.all { it == DroppedUnits(0, 0) }, merged.dropped.toString())
    }

    // ── 사라지는 줄 0 ─────────────────────────────────────

    private enum class Side { BROWSER, ACCOUNT }

    /** 넣은 줄 하나 — [unit] 이 null 이면 늘 남는다 */
    private class Placed(val table: String, val key: String, val side: Side, val unit: String?, val writtenAt: Long)

    /** 두 쪽에 무작위의 기록을 넣는다(씨앗이 같으면 같은 자료) */
    private fun scatter(random: Random, owners: Map<Side, Long>): List<Placed> {
        val placed = mutableListOf<Placed>()
        fun chance(percent: Int) = random.nextInt(100) < percent
        fun minute() = random.nextLong(1, 12)          // 좁은 폭 — 같은 시각이 자주 나온다
        owners.forEach { (side, visitorId) ->
            fun place(table: String, key: Any, unit: String?, writtenAt: Long) { placed += Placed(table, key.toString(), side, unit, writtenAt) }
            listOf("cs/a", "cs/b", "cs/c").forEach { topic ->
                listOf("s1", "s2", "s3").forEach { section ->
                    if (chance(60)) minute().let { place("study_prediction", rows.prediction(visitorId, topic, section, it), "section/$topic/$section", it) }
                    if (chance(40)) minute().let { place("study_contrast", rows.contrast(visitorId, topic, section, it), "section/$topic/$section", it) }
                }
                (1..3).forEach { question ->
                    val unit = "question/$topic/$question"
                    (1..3).forEach { slot -> if (chance(35)) minute().let { place("study_hint", rows.hint(visitorId, topic, question, slot, it), unit, it) } }
                    (1..2).forEach { ordinal ->
                        if (chance(45)) {
                            val submitted = minute()
                            val attemptId = rows.learnAttempt(visitorId, topic, question, submitted, ordinal)
                            var written = submitted
                            if (chance(60)) {
                                val graded = submitted + random.nextLong(0, 4)
                                rows.grade(attemptId, graded, "PARTIAL"); rows.check(attemptId, "learner", 1, graded)
                                written = maxOf(written, graded)
                                if (chance(40)) (graded + random.nextLong(0, 4)).let { rows.check(attemptId, "learner", 0, it); written = maxOf(written, it) }
                            }
                            if (chance(30)) rows.check(attemptId, "claude", 0, submitted)
                            if (chance(30)) rows.opinion(attemptId, submitted)
                            place("quiz_attempt", attemptId, unit, written)
                        }
                    }
                    if (chance(50)) minute().let { at -> place("quiz_attempt", rows.attempt(visitorId, topic, question, at).also { rows.grade(it, at); rows.opinion(it, at) }, null, at) }
                    if (chance(30)) minute().let { at -> place("quiz_attempt", rows.reviewAttempt(visitorId, topic, question, at).also { rows.grade(it, at) }, null, at) }
                }
                (1..2).forEach { slot -> if (chance(40)) minute().let { place("study_connection", rows.connection(visitorId, topic, slot, it), "connection/$topic", it) } }
                listOf("study_done", "path_completed").forEach { kind ->
                    listOf("v1", "v2").forEach { version ->
                        if (chance(40)) minute().let { place("topic_report", rows.report(visitorId, topic, kind, version, it), "report/$topic/$kind/$version", it) }
                    }
                }
                repeat(random.nextInt(3)) { minute().let { place("reading_mark", rows.reading(visitorId, topic, chance(50), it), null, it) } }
            }
        }
        return placed
    }

    @Test
    fun `무엇이 어떻게 겹쳐 있든 남는 줄은 규칙이 정한 그대로이고 조용히 사라지는 줄이 없다`() {
        repeat(12) { seed ->
            reset()
            val target = account()
            val browser = rows.visitor(browserHash)
            val placed = scatter(Random(seed), mapOf(Side.BROWSER to browser, Side.ACCOUNT to target))

            // 설계 3.4 의 표: 단위마다 쓴 시각의 최댓값이 큰 쪽 · 같으면 계정 · 한쪽에만 있으면 그쪽
            val latest = placed.filter { it.unit != null }.groupBy { it.unit!! }.mapValues { (_, inUnit) -> inUnit.groupBy { it.side }.mapValues { (_, own) -> own.maxOf { it.writtenAt } } }
            fun loserOf(unit: String): Side? = latest.getValue(unit).let { times ->
                if (times.size < 2) null else if (times.getValue(Side.BROWSER) > times.getValue(Side.ACCOUNT)) Side.ACCOUNT else Side.BROWSER
            }
            val (dropped, kept) = placed.partition { it.unit != null && loserOf(it.unit) == it.side }
            assertTrue(dropped.any { it.side == Side.BROWSER } && dropped.any { it.side == Side.ACCOUNT }, "준비($seed): 양쪽이 지는 단위가 있어야 한다")
            val recordsBefore = rows.recordContents()
            val attachedBefore = rows.attemptContents()

            val merged = rows.login(browserHash)

            val keptKeys = RECORD_KEYS.keys.associateWith { table -> kept.filter { it.table == table }.map { it.key }.toSet() }
            assertEquals(keptKeys.mapValues { (table, keys) -> recordsBefore.getValue(table).filterKeys { it in keys } }, rows.recordContents(), "($seed) 남은 줄과 내용")
            assertEquals(ATTEMPT_TABLES.associateWith { table -> attachedBefore.getValue(table).filter { it.first in keptKeys.getValue("quiz_attempt") }.toSet() },
                rows.attemptContents(), "($seed) 답에 매인 줄")
            assertEquals(0, rows.rowsNotOwnedBy(target), "($seed) 계정의 것이 아닌 줄")
            assertEquals(0, rows.count("SELECT count(*) FROM study_visitor WHERE id = ?", browser), "($seed) 브라우저의 줄이 남았다")

            // 로그에 남길 수 — 옮긴 줄 · 진 단위
            assertEquals(kept.filter { it.side == Side.BROWSER }.groupingBy { it.table }.eachCount(), merged.moved.filterValues { it > 0 }, "($seed) 옮긴 수")
            val losers = latest.keys.groupBy({ it.substringBefore('/') }, { loserOf(it) })
            assertEquals(losers.mapValues { (_, sides) -> DroppedUnits(sides.count { it == Side.BROWSER }, sides.count { it == Side.ACCOUNT }) }, merged.dropped, "($seed) 진 단위의 수")

            // 다시 합쳐도 그대로다
            val after = rows.recordContents() to rows.attemptContents()
            assertTrue(rows.login(browserHash).moved.values.all { it == 0 })
            assertEquals(after, rows.recordContents() to rows.attemptContents(), "($seed) 두 번째 로그인")
        }
    }

    // ── 빈 쪽 · 기록 주인의 칸 ─────────────────────────────

    private fun ownerRow(visitorId: Long): Map<String, Any?> = jdbc.queryForMap("SELECT account_id, token_hash, last_visit_on FROM study_visitor WHERE id = ?", visitorId)

    private fun assertOwner(visitorId: Long, githubId: Long = AccountEngineRows.GITHUB_ID) {
        val accountId = jdbc.queryForObject("SELECT id FROM account WHERE github_id = ?", Long::class.java, githubId)!!
        assertEquals(mapOf("account_id" to accountId, "token_hash" to "account:$accountId", "last_visit_on" to java.sql.Date.valueOf(TODAY)), ownerRow(visitorId))
    }

    @Test
    fun `새로 만들든 입양하든 합치든 기록 주인의 마지막 방문은 오늘이고 해시는 계정 번호에서 온다`() {
        val old = TODAY.minusYears(2)
        val fresh = rows.login(null, githubId = 1)
        assertFalse(fresh.adopted)
        assertOwner(fresh.visitorId, 1)

        val adopted = rows.visitor(hashOf("adopted"), old)
        assertEquals(adopted, rows.login(hashOf("adopted"), githubId = 2).visitorId)
        assertOwner(adopted, 2)

        jdbc.update("UPDATE study_visitor SET last_visit_on = ? WHERE id = ?", old, adopted)
        rows.visitor(hashOf("second"), old)
        assertEquals(adopted, rows.login(hashOf("second"), githubId = 2).visitorId)
        assertOwner(adopted, 2)

        // 옮길 것 없는 다시 로그인도 방문이다
        jdbc.update("UPDATE study_visitor SET last_visit_on = ? WHERE id = ?", old, adopted)
        rows.login(null, githubId = 2)
        assertOwner(adopted, 2)
    }

    @Test
    fun `한쪽이 비었거나 모르는 토큰이어도 있는 기록은 그대로다`() {
        val target = account()
        rows.visitor(browserHash)                                     // 기록 없는 브라우저 → 빈 계정
        assertEquals(target, rows.login(browserHash).visitorId)
        val browser = rows.visitor(hashOf("c"))                       // 기록 있는 브라우저 → 빈 계정
        rows.prediction(browser, TOPIC, "s1", 1); rows.learnAttempt(browser, TOPIC, 1, 1); rows.reading(browser, TOPIC, true, 1)
        val contents = rows.recordContents()
        rows.login(hashOf("c"))
        assertEquals(contents, rows.recordContents())
        assertEquals(0, rows.rowsNotOwnedBy(target))
        rows.visitor(hashOf("d"))                                     // 기록 없는 브라우저 → 기록 있는 계정
        rows.login(hashOf("d"))
        rows.login(hashOf("never-seen"))                              // 모르는 토큰
        assertEquals(contents, rows.recordContents())
        assertEquals(1, rows.count("SELECT count(*) FROM study_visitor"))
        assertEquals(1, rows.count("SELECT count(*) FROM account"))
    }

    @Test
    fun `로그인은 다른 방문자와 다른 계정의 줄을 한 글자도 바꾸지 않는다`() {
        val bystander = rows.visitor(hashOf("bystander"), LocalDate.of(2026, 1, 1))
        val other = rows.login(null, githubId = 7, session = "other-session").visitorId
        listOf(bystander, other).forEach { rows.prediction(it, TOPIC, "s1", 1); rows.learnAttempt(it, TOPIC, 1, 1); rows.report(it, TOPIC, "study_done", "v1", 1) }
        fun theirs() = RECORD_KEYS.keys.associateWith { jdbc.queryForList("SELECT t::text FROM $it t WHERE visitor_id IN (?, ?) ORDER BY 1", String::class.java, bystander, other) } to
            jdbc.queryForList("SELECT t::text FROM study_visitor t WHERE id IN (?, ?) ORDER BY 1", String::class.java, bystander, other)
        val before = theirs()
        val target = account()
        val browser = rows.visitor(browserHash)
        listOf(target, browser).forEach { rows.prediction(it, TOPIC, "s1", 9); rows.learnAttempt(it, TOPIC, 1, 9); rows.report(it, TOPIC, "study_done", "v1", 9) }
        rows.login(browserHash)
        assertEquals(before, theirs())
        assertEquals(1, rows.count("SELECT count(*) FROM account_session WHERE token_hash = 'other-session'"))
    }

    @Test
    fun `합치기의 트랜잭션은 잠금 3초 · 문장 5초의 상한을 쓰고 연결에 남기지 않는다`() {
        jdbc.execute("CREATE TABLE observed_limits (lock_limit TEXT, statement_limit TEXT)")
        jdbc.execute("CREATE FUNCTION observe_limits() RETURNS trigger LANGUAGE plpgsql AS \$\$ BEGIN " +
            "INSERT INTO observed_limits VALUES (current_setting('lock_timeout'), current_setting('statement_timeout')); RETURN NEW; END \$\$")
        jdbc.execute("CREATE TRIGGER observe_limits BEFORE INSERT ON account_session FOR EACH ROW EXECUTE FUNCTION observe_limits()")
        fun limits() = jdbc.queryForObject("SELECT current_setting('lock_timeout') || '/' || current_setting('statement_timeout')", String::class.java)
        val usual = limits()
        account()
        assertEquals(listOf("3s/5s"), jdbc.queryForList("SELECT lock_limit || '/' || statement_limit FROM observed_limits", String::class.java))
        val connections = List(4) { pool.connection }
        try {
            connections.forEach { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT current_setting('lock_timeout') || '/' || current_setting('statement_timeout')").use { it.next(); assertEquals(usual, it.getString(1)) }
                }
            }
        } finally { connections.forEach { it.close() } }
    }
}
