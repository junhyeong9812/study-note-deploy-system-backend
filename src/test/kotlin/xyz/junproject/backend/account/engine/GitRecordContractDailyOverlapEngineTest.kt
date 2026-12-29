package xyz.junproject.backend.account.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import xyz.junproject.backend.account.engine.GitRecordContractBed.Companion.nextMorning
import xyz.junproject.backend.account.engine.GitRecordContractDailyBed.Companion.NOON
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** 살핌끼리 · 살핌과 "지금 저장"의 겹침, 끊긴 저장의 이어받기(I35 · I44 · I45). 구현을 보지 않고 계약에서 썼다 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GitRecordContractDailyOverlapEngineTest {
    private companion object {
        const val INTERRUPTED = "git record save failed reason=interrupted stage=claim status=-"
        val LIFETIME: Duration = Duration.ofMinutes(15)
    }

    private val bed = GitRecordContractDailyBed("git_record_contract_daily_overlap")
    private val seat get() = bed.seat
    private val github get() = bed.github
    private val now get() = bed.now

    @AfterAll fun close() = bed.close()
    @BeforeEach fun start() = bed.start()
    @AfterEach fun stop() = bed.stop()

    private fun saved(person: GitRecordContractBed.Person, topics: Int = 1) = "git record saved account_id=${person.accountId} topics=$topics skipped=0"
    private fun pass(claimed: Int) = "git record daily pass: claimed=$claimed"
    private fun GitRecordContractBed.Person.saveNow(): String? = bed.saveNow(this)
    private fun commits() = github.writes.count { it.isCommit }

    /** 그 줄을 잠근 동안 [works] 를 함께 시작해 모두 그 줄 앞에 세운 뒤 놓는다 */
    private fun <T> together(person: GitRecordContractBed.Person, vararg works: () -> T): List<T> =
        bed.base.database.whileHolding("SELECT 1 FROM git_record WHERE account_id = ${person.accountId} FOR UPDATE") {
            works.map { work -> bed.base.database.later(work) }.also { bed.base.database.rows.awaitBlocked(works.size) }
        }.map { bed.base.database.resultOf(it) }

    // ── 한 번에 하나 ─────────────────────────────────────

    @Test
    fun `두 자리의 살핌이 함께 차지해도 저장은 한 번이고 이어받기도 한 번만 센다`() {
        val green = bed.seat()
        val fresh = bed.connected(7501)
        together(fresh, seat::saveDue, green::saveDue)
        assertEquals(1 to 1, bed.savedInstallations().size to commits())
        bed.assertMessages(saved(fresh), pass(1))

        val interrupted = bed.connected(7502)
        bed.claimed(interrupted, until = now)
        var failures: Any? = null
        bed.whileSaving { failures = interrupted.row()!!["failures"] }
        github.forget()
        together(interrupted, seat::saveDue, green::saveDue)
        assertEquals(1 to 1, bed.savedInstallations().size to commits())
        assertEquals(1, failures)
        bed.assertMessages(saved(fresh), pass(1), INTERRUPTED, saved(interrupted), pass(1))
    }

    @Test
    fun `살핌과 지금 저장이 함께 와도 저장은 한 번이다`() {
        val green = bed.seat()
        val person = bed.connected(7503)
        val answers = together(person, { seat.saveDue(); "살핌" }, { bed.saveNow(person, green) })
        assertEquals(1 to 1, bed.savedInstallations().size to commits())
        val byPass = bed.passLines() == listOf(pass(1))
        // 살핌이 이겼으면 눌러도 시작하지 못하고, 눌러서 시작했으면 살핌은 조용하다
        if (byPass) assertTrue(answers[1] in listOf("saving", "too_soon"), answers.toString()) else assertEquals(null to emptyList<String>(), answers[1] to bed.passLines())
    }

    @Test
    fun `저장 중인 연결은 서로 차지하지 못하고 자동 저장 뒤 5분은 누를 수 없다`() {
        val person = bed.connected(7504)
        // 눌러서 시작한 저장이 아직 돌지 않는다
        val waiting = CopyOnWriteArrayList<Runnable>()
        seat.execute = { waiting += it }
        assertNull(person.saveNow())
        val claimed = person.row()
        val green = bed.seat()
        green.saveDue()
        assertEquals(claimed, person.row())
        // 때가 지났더라도 살아 있는 차지는 빼앗지 않는다
        person.set("next_save_at = ?", Timestamp.from(now - Duration.ofHours(1)))
        val overdue = person.row()
        green.saveDue()
        assertEquals(overdue, person.row())
        bed.assertMessages()
        waiting.single().run()
        assertEquals(1, commits())

        // 누른 지 1분이어도 때가 되었으면 살핌은 저장한다 — 5분은 누르는 것의 제한이다
        seat.execute = Runnable::run
        seat.at(NOON + Duration.ofMinutes(1))
        person.set("next_save_at = ?", Timestamp.from(now))
        var whileSaving: String? = null
        bed.whileSaving { whileSaving = person.saveNow() }
        seat.saveDue()
        assertEquals("saving", whileSaving)
        assertEquals(Timestamp.from(now), person.row()!!["last_attempt_at"])
        github.before = { null }
        assertEquals("too_soon", person.saveNow())
        seat.at(now + Duration.ofMinutes(5) - Duration.ofMillis(1)); assertEquals("too_soon", person.saveNow())
        seat.at(now + Duration.ofMillis(1)); assertNull(person.saveNow())
    }

    // ── 자리 ─────────────────────────────────────────────

    @Test
    fun `동시 저장의 자리가 없으면 차지하지 않고 끝내며 다음 살핌이 이어 한다`() {
        val people = (0L..1L).map { bed.connected(7510 + it, now + Duration.ofHours(1)) }
        val due = bed.connected(7512)
        val waiting = CopyOnWriteArrayList<Runnable>()
        seat.execute = { waiting += it }
        people.forEach { assertNull(it.saveNow()) }
        seat.execute = Runnable::run
        val before = due.row()
        seat.saveDue()
        assertEquals(before, due.row())
        bed.assertMessages()
        waiting.first().run()
        seat.saveDue()
        bed.assertMessages(saved(people[0]), saved(due), pass(1))
        waiting.last().run()
    }

    @Test
    fun `살핌은 자리를 하나만 써서 지금 저장의 자리가 하나 남는다`() {
        val due = (0L..2L).map { bed.connected(7520 + it, now - Duration.ofMinutes(3 - it)) }
        val pressing = (0L..1L).map { bed.connected(7525 + it, now + Duration.ofHours(1)) }
        val waiting = CopyOnWriteArrayList<Runnable>()
        val answers = mutableListOf<String?>()
        bed.whileSaving { accountId ->
            if (accountId == due[0].accountId) { seat.execute = { waiting += it }; pressing.mapTo(answers) { it.saveNow() } }
        }
        seat.saveDue()
        assertEquals(listOf(null, "busy"), answers)
        assertEquals(due.map { it.installation.id }, bed.savedInstallations())
        assertEquals(listOf(pass(3)), bed.passLines())
        github.before = { null }
        waiting.single().run()
        // 살핌이 끝나면 자리 둘이 모두 돌아와 있다
        pressing.forEach { it.set("last_attempt_at = NULL") }
        pressing.forEach { assertNull(it.saveNow()) }
        waiting.drop(1).forEach { it.run() }
    }

    // ── 예약 ─────────────────────────────────────────────

    @Test
    fun `살핌은 일을 넘기고 곧바로 돌아오며 앞 살핌이 돌고 있으면 하지 않는다`() {
        val people = (0L..1L).map { bed.connected(7530 + it, now - Duration.ofMinutes(2 - it)) }
        val before = people.map { it.row() }
        val waiting = CopyOnWriteArrayList<Runnable>()
        seat.execute = { waiting += it }
        seat.saveDue()
        assertEquals(before, people.map { it.row() }, "넘기지 않고 그 자리에서 차지했다")
        seat.execute = Runnable::run
        var second: Pair<Any?, Any?>? = null
        bed.whileSaving { accountId ->
            if (accountId == people[0].accountId) {
                val untouched = people[1].row()
                seat.saveDue()
                // 앞 살핌이 차지의 수명보다 오래 매여 있어도 버리거나 대신하지 않는다
                seat.at(NOON + LIFETIME.multipliedBy(2)); seat.saveDue(); seat.at(NOON)
                second = untouched to people[1].row()
            }
        }
        waiting.single().run()
        assertEquals(second!!.first, second!!.second, "앞 살핌이 도는데 또 돌았다")
        bed.assertMessages(saved(people[0]), saved(people[1]), pass(2))
        // 끝난 뒤에는 다시 돈다
        people[0].set("next_save_at = ?", Timestamp.from(now)); seat.saveDue()
        assertEquals(listOf(pass(2), pass(1)), bed.passLines())
    }

    // ── 끊긴 저장 ────────────────────────────────────────

    private val columns = listOf("claim_id", "claimed_until", "last_attempt_at", "next_save_at", "failures", "reason", "last_success_at", "last_commit_sha")

    /** 살핌이 저장하는 도중에 서버가 꺼진다 — 차지한 순간의 줄로 되돌린다. 그 줄을 돌려준다 */
    private fun interruptedPass(person: GitRecordContractBed.Person): Map<String, Any?> {
        var claimed: Map<String, Any?>? = null
        bed.whileSaving { claimed = person.row() }
        seat.saveDue()
        val row = requireNotNull(claimed) { "차지하지 않았다 ${person.row()} ${bed.messages()}" }
        person.set(columns.joinToString { "$it = ?" }, *columns.map { row[it] }.toTypedArray())
        return row
    }

    @Test
    fun `끊긴 저장을 이어받을 때마다 세고 세 번째부터는 이튿날로 적되 이번 저장은 한다`() {
        val person = bed.connected(7560)
        fun assertClaimed(row: Map<String, Any?>, failures: Int, next: Instant) =
            assertEquals(listOf(failures, Timestamp.from(next), Timestamp.from(now + LIFETIME), Timestamp.from(now)), listOf("failures", "next_save_at", "claimed_until", "last_attempt_at").map { row[it] }, "$failures 번째")
        fun interruptions() = bed.said().filter { INTERRUPTED in it }

        assertClaimed(interruptedPass(person), 0, now + LIFETIME)
        assertEquals(0, interruptions().size, "처음 차지한 것은 끊긴 것이 아니다")
        // 기한이 되기 전에는 이어받지 않는다
        val held = person.row()
        seat.at(NOON + LIFETIME - Duration.ofMillis(1)); seat.saveDue()
        assertEquals(held, person.row())

        listOf(1, 2).forEach { count ->
            seat.at(NOON + LIFETIME.multipliedBy(count.toLong()))
            assertClaimed(interruptedPass(person), count, now + LIFETIME)
            assertEquals(count, interruptions().size)
        }
        seat.at(NOON + LIFETIME.multipliedBy(3))
        person.attempt("2026-12-21 10:00", "세 번째에 올라갈 답")
        val morning = nextMorning(NOON)
        assertClaimed(interruptedPass(person), 3, morning)
        assertTrue(person.repository.recordFiles().values.single().contains("> 세 번째에 올라갈 답"), "이번에 차지한 저장을 하지 않았다")
        assertEquals(3, interruptions().size)
        assertTrue(interruptions().all { Regex("WARN req-[A-Za-z0-9-]+:[^:]+:" + Regex.escape(INTERRUPTED)).matches(it) }, interruptions().toString())

        // 그날은 더 하지 않고 이튿날 다섯 시에 한 번 더 한다
        val waiting = person.row()
        listOf(NOON + LIFETIME.multipliedBy(4) + Duration.ofMillis(1), morning - Duration.ofMillis(1)).forEach { seat.at(it); seat.saveDue(); assertEquals(waiting, person.row(), "$it") }
        seat.at(morning)
        assertClaimed(interruptedPass(person), 4, morning + Duration.ofDays(1))

        // 끝까지 한 저장이 성공하면 0 으로 돌아간다
        seat.at(morning + Duration.ofDays(1)); github.before = { null }; seat.saveDue()
        assertEquals(listOf(0, "linked", null, null), listOf("failures", "state", "reason", "claim_id").map { person.row()!![it] })
        assertEquals(5, interruptions().size)
    }

    @Test
    fun `지난 실패와 이어서 세고 이어받은 저장이 실패하면 하나 더 센다`() {
        val person = bed.connected(7561)
        person.set("failures = 2, reason = 'github_unavailable'")
        bed.claimed(person, until = now)
        assertEquals(listOf(3, Timestamp.from(nextMorning(now))), interruptedPass(person).let { listOf(it["failures"], it["next_save_at"]) })

        person.set("failures = 1")
        bed.claimed(person, until = now)
        github.before = { request -> github.refusal(503, "x").takeIf { request.isWriteToken } }
        seat.saveDue()
        assertEquals(listOf(3, "github_unavailable", Timestamp.from(nextMorning(now))), listOf("failures", "reason", "next_save_at").map { person.row()!![it] })
    }

    @Test
    fun `지금 저장이 기한이 지난 차지를 이어받을 때는 세지도 미루지도 않는다`() {
        val person = bed.connected(7562)
        person.set("failures = 2")
        bed.claimed(person, until = now)
        var claimed: Map<String, Any?>? = null
        bed.whileSaving { claimed = person.row() }
        assertNull(person.saveNow())
        assertEquals(listOf(2, Timestamp.from(now + LIFETIME)), listOf(claimed!!["failures"], claimed!!["next_save_at"]))
        bed.assertMessages(saved(person))
    }

    @Test
    fun `멈춘 연결의 끊긴 저장은 이어받지 않는다`() {
        val person = bed.connected(7563)
        bed.claimed(person, until = now)
        person.set("state = 'stopped', reason = 'became_public'")
        val before = person.row()
        seat.saveDue()
        assertEquals(before, person.row())
        bed.assertMessages()
    }
}
