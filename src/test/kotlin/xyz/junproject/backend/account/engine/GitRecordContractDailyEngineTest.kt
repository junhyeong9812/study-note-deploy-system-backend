package xyz.junproject.backend.account.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import xyz.junproject.backend.account.GitRecordContractGitHub
import xyz.junproject.backend.account.GitRecordContractSettings
import xyz.junproject.backend.account.SignupApplication
import xyz.junproject.backend.account.assertNoSecrets
import xyz.junproject.backend.account.engine.GitRecordContractBed.Companion.nextMorning
import xyz.junproject.backend.account.engine.GitRecordContractDailyBed.Companion.NOON
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 하루 한 번 저장의 살핌 하나 — 무엇을 고르고 어떻게 끝나는가(I43 · I44). 구현을 보지 않고 계약에서 썼다 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GitRecordContractDailyEngineTest {
    private val bed = GitRecordContractDailyBed("git_record_contract_daily")
    private val seat get() = bed.seat
    private val github get() = bed.github
    private val now get() = bed.now

    @AfterAll fun close() = bed.close()
    @BeforeEach fun start() = bed.start()
    @AfterEach fun stop() = bed.stop()

    private fun saved(person: GitRecordContractBed.Person, topics: Int = 1) = "git record saved account_id=${person.accountId} topics=$topics skipped=0"
    private fun pass(claimed: Int) = "git record daily pass: claimed=$claimed"
    private fun refused(status: Int) = { github.refusal(status, "x") }

    // ── 고르기 ───────────────────────────────────────────

    @Test
    fun `때가 된 연결만 저장하고 차지는 지금 저장과 같은 값을 쓴다`() {
        val due = bed.connected(7401, now)
        val early = bed.connected(7402, now + Duration.ofMillis(1))
        val untouched = early.row()
        var claimed: Map<String, Any?>? = null
        bed.whileSaving { claimed = due.row() }
        seat.saveDue()
        val until = Timestamp.from(NOON + Duration.ofMinutes(15))
        assertEquals(listOf(Timestamp.from(NOON), until, until, 0), listOf("last_attempt_at", "claimed_until", "next_save_at", "failures").map { claimed!![it] })
        assertNotNull(claimed!!["claim_id"])

        val row = due.row()!!
        assertEquals(listOf("linked", null, 0, null, Timestamp.from(NOON), Timestamp.from(nextMorning(NOON)), due.repository.tip),
            listOf("state", "reason", "failures", "claim_id", "last_success_at", "next_save_at", "last_commit_sha").map { row[it] })
        assertTrue(due.repository.recordFiles().getValue("cs/os/process.md").contains("> 답 7401"))
        assertEquals(untouched, early.row())
        assertEquals(listOf(due.installation.id), bed.savedInstallations())
        bed.assertMessages(saved(due), pass(1))

        // 1ms 뒤에는 그 연결의 때다
        seat.at(NOON + Duration.ofMillis(1)); seat.saveDue()
        assertEquals(Timestamp.from(NOON + Duration.ofMillis(1)), early.row()!!["last_success_at"])
        bed.assertMessages(saved(due), pass(1), saved(early), pass(1))
    }

    @Test
    fun `할 것이 없으면 아무것도 남기지 않는다`() {
        seat.saveDue()
        bed.connected(7403, now + Duration.ofMinutes(1))
        seat.saveDue()
        bed.assertMessages()
        assertEquals(0, github.received.size)
    }

    @Test
    fun `멈춘 연결과 허용되지 않는 계정은 때가 되어도 저장하지 않고 풀리면 저장한다`() {
        val person = bed.connected(7404, now - Duration.ofDays(3))
        fun assertSkipped(what: String) {
            val before = person.row()
            seat.saveDue()
            assertEquals(before, person.row(), what)
            assertEquals(0, github.received.size, what)
            bed.assertMessages()
        }
        person.set("state = 'stopped', reason = 'branch_protected'")
        assertSkipped("멈춤")
        person.set("state = 'linked', reason = NULL")
        listOf("pending", "rejected", "suspended").forEach { bed.base.database.setStatus(person.githubId, it); assertSkipped(it) }
        // 풀린 계정은 지난 때 때문에 다음 살핌에서 저장된다
        bed.base.database.setStatus(person.githubId, "approved")
        seat.saveDue()
        bed.assertMessages(saved(person), pass(1))
    }

    @Test
    fun `설정의 허용 목록에 든 계정은 상태와 무관하게 저장한다`() {
        val owner = bed.connected(SignupApplication.CO_OWNER)
        listOf("pending", "rejected", "suspended", "approved").forEachIndexed { index, status ->
            bed.base.database.setStatus(owner.githubId, status)
            bed.dueAt(owner, now - Duration.ofSeconds(1))
            seat.saveDue()
            assertEquals(index + 1, bed.passLines().size, status)
            assertEquals(Timestamp.from(nextMorning(now)), owner.row()!!["next_save_at"], status)
        }
        assertTrue(bed.passLines().all { it == pass(1) }, bed.passLines().toString())
    }

    @Test
    fun `이른 것부터 같으면 계정 번호순으로 저장한다`() {
        val same = now - Duration.ofMinutes(10)
        val people = listOf(bed.connected(7411, same), bed.connected(7412, same), bed.connected(7413, now), bed.connected(7414, now - Duration.ofDays(1)), bed.connected(7415, same))
        // 줄을 고친 차례가 읽는 차례가 되지 않게 — 앞 번호의 줄을 맨 뒤에 다시 쓴다
        listOf(people[1], people[0]).forEach { it.set("failures = 0") }
        seat.saveDue()
        val expected = listOf(people[3], people[0], people[1], people[4], people[2])
        assertEquals(expected.map { it.installation.id }, bed.savedInstallations())
        bed.assertMessages(*expected.map(::saved).toTypedArray(), pass(5))
    }

    /** 답이 없는 계정의 연결을 한꺼번에 — 만들 파일이 없어 GitHub 에 닿지 않고 성공한다 */
    private fun crowd(count: Int, status: String, firstGithubId: Long) {
        val jdbc = bed.base.database.jdbc
        jdbc.update("INSERT INTO account (github_id, github_login, created_at, last_login_at, status) SELECT ? + n, 'crowd-' || n, now(), now(), ? FROM generate_series(1, ?) n", firstGithubId, status, count)
        jdbc.update("INSERT INTO git_record (account_id, link_id, installation_id, repository_id, repository_name, is_private, state, next_save_at) " +
            "SELECT id, gen_random_uuid(), github_id, github_id, 'crowd', true, 'linked', ? FROM account WHERE github_login LIKE 'crowd-%' AND status = ?", Timestamp.from(now - Duration.ofDays(9)), status)
    }

    @Test
    fun `수를 자르지 않고 허용되지 않는 줄이 앞을 막지 않는다`() {
        crowd(1_200, "suspended", 1_000_000)
        crowd(300, "approved", 2_000_000)
        val last = bed.connected(7420, now)
        seat.saveDue()
        assertEquals(listOf(pass(301)), bed.passLines())
        assertTrue(bed.uploaded(last))
        assertEquals(0, bed.base.database.count("SELECT count(*) FROM git_record g JOIN account a ON a.id = g.account_id WHERE a.status = 'suspended' AND g.last_attempt_at IS NOT NULL"))
    }

    // ── 읽은 뒤에 달라짐 ─────────────────────────────────

    @Test
    fun `읽은 뒤에 달라진 연결은 조용히 넘어간다`() {
        var githubId = 7430L
        val changes = linkedMapOf<String, (GitRecordContractBed.Person) -> Unit>(
            "그대로" to { _ -> },
            "끊음" to { person -> bed.base.database.jdbc.update("DELETE FROM git_record WHERE account_id = ?", person.accountId) },
            "다시 연결" to { person -> person.set("link_id = ?", UUID.randomUUID()) },
            "정지" to { person -> bed.base.database.setStatus(person.githubId, "suspended") },
            "대기" to { person -> bed.base.database.setStatus(person.githubId, "pending") },
            "거절" to { person -> bed.base.database.setStatus(person.githubId, "rejected") },
            "멈춤" to { person -> person.set("state = 'stopped', reason = 'became_public'") },
            "때가 미뤄짐" to { person -> bed.dueAt(person, now + Duration.ofMillis(1)) },
            // 때는 지났고 차지만 살아 있다 — 때의 조건이 대신 막아 주지 않는다
            "살아 있는 차지" to { person -> bed.claimed(person, until = now + Duration.ofMillis(1), nextSaveAt = now - Duration.ofSeconds(1)) },
        )
        changes.forEach { (what, change) ->
            val first = bed.connected(githubId++, now - Duration.ofMinutes(2))
            val second = bed.connected(githubId++, now - Duration.ofMinutes(1))
            val third = bed.connected(githubId++, now)
            var changed: Map<String, Any?>? = null
            bed.whileSaving { accountId -> if (accountId == first.accountId) { change(second); changed = second.row() } }
            val from = bed.said().size
            github.forget()
            seat.saveDue()
            val expected = if (what == "그대로") listOf(first, second, third) else listOf(first, third)
            assertEquals(expected.map { it.installation.id }, bed.savedInstallations(), what)
            // 넘어간 까닭도 남기지 않는다
            assertEquals(expected.map(::saved) + pass(expected.size), bed.messages().drop(from), what)
            if (what != "그대로") assertEquals(changed, second.row(), "$what: 넘어간 줄을 고쳤다")
            bed.base.database.jdbc.update("DELETE FROM git_record")
        }
    }

    // ── 실패 ─────────────────────────────────────────────

    @Test
    fun `가운데의 저장이 실패해도 다음 연결을 저장하고 실패한 것은 한 시간 뒤다`() {
        val people = (0L..2L).map { bed.connected(7460 + it, now - Duration.ofMinutes(3 - it)) }
        github.before = { request -> if (request.isWriteToken && request.segments[2] == people[1].installation.id.toString()) refused(503)() else null }
        seat.saveDue()
        assertEquals(listOf(true, false, true), people.map(bed::uploaded))
        assertEquals(listOf("github_unavailable", 1, "linked", null, Timestamp.from(now + Duration.ofHours(1))), listOf("reason", "failures", "state", "claim_id", "next_save_at").map { people[1].row()!![it] })
        bed.assertMessages(saved(people[0]), "git record save failed reason=github_unavailable stage=token status=503", saved(people[2]), pass(3))
        assertEquals(1, bed.said().count { it.startsWith("WARN ") })
        // 저장마다 요청 번호가 다르다
        val requestIds = bed.said().take(3).map { it.substringAfter(' ').substringBefore(':') }
        assertEquals(3, requestIds.toSet().size, requestIds.toString())
    }

    @Test
    fun `가운데의 저장이 예외로 끝나거나 차지하다 DB 오류가 나도 다음 연결과 다음 살핌이 돈다`() {
        val people = (0L..2L).map { bed.connected(7470 + it) }
        fun due() = people.forEachIndexed { index, person -> person.set("next_save_at = ?, claim_id = NULL, claimed_until = NULL, last_success_at = NULL, failures = 0", Timestamp.from(now - Duration.ofMinutes(3L - index))) }
        fun succeeded() = people.map { it.row()!!["last_success_at"] != null }

        // 저장이 잡지 못하는 예외 — 자리를 돌려주지 않으면 두 번 만에 자리가 없어진다
        seat.beforeLog = { message -> if (message.startsWith("git record saved account_id=${people[1].accountId} ")) throw StackOverflowError("ERROR-TEXT-MARKER") }
        repeat(3) { round ->
            due()
            seat.saveDue()
            assertEquals(listOf(true, true, true), succeeded(), "던짐 $round")
        }
        assertEquals(3, bed.passLines().size)
        seat.beforeLog = {}

        val jdbc = bed.base.database.jdbc
        jdbc.execute("CREATE FUNCTION refuse_daily_claim() RETURNS trigger LANGUAGE plpgsql AS \$\$ BEGIN RAISE EXCEPTION 'SQL-TEXT-MARKER'; END \$\$")
        jdbc.execute("CREATE TRIGGER refuse_daily_claim BEFORE UPDATE ON git_record FOR EACH ROW WHEN (NEW.claim_id IS NOT NULL AND NEW.account_id = ${people[1].accountId}) EXECUTE FUNCTION refuse_daily_claim()")
        try {
            repeat(3) { round ->
                due()
                seat.saveDue()
                assertEquals(listOf(true, false, true), succeeded(), "차지의 오류 $round")
            }
        } finally {
            jdbc.execute("DROP TRIGGER refuse_daily_claim ON git_record")
            jdbc.execute("DROP FUNCTION refuse_daily_claim()")
        }
        due(); seat.saveDue()
        assertEquals(listOf(true, true, true), succeeded(), "풀린 뒤")
        assertTrue(bed.logs.lines.none { "SQL-TEXT-MARKER" in it || "ERROR-TEXT-MARKER" in it }, "예외의 글이 로그에 있다")
    }

    @Test
    fun `DB 가 끊기면 오류 한 줄을 남기고 던지지 않으며 돌아오면 다음 살핌이 저장한다`() {
        val person = bed.connected(7480, now + Duration.ofMinutes(1))
        seat.saveDue()   // 표 준비를 마친다
        seat.at(now + Duration.ofMinutes(1))
        seat.database.failure = SQLException("SQL-TEXT-MARKER")
        repeat(2) { round ->
            seat.saveDue()
            assertEquals(round + 1, bed.said().size, bed.said().toString())
            assertTrue(Regex("ERROR req-[A-Za-z0-9-]+:[^:]+:git record daily pass failed: [A-Za-z]+").matches(bed.said().last()), bed.said().last())
        }
        // DB 의 예외가 아니어도 다음 살핌은 돈다
        seat.database.failure = NoClassDefFoundError("SQL-TEXT-MARKER")
        seat.saveDue()
        assertTrue(bed.logs.lines.none { "SQL-TEXT-MARKER" in it }, "예외의 글이 로그에 있다")
        assertEquals(0, github.received.size)

        seat.database.failure = null
        val from = bed.messages().size
        seat.saveDue()
        assertEquals(listOf(saved(person), pass(1)), bed.messages().drop(from))
    }

    @Test
    fun `일을 넘기지 못해도 던지지 않고 다음 살핌이 저장한다`() {
        val person = bed.connected(7481)
        val before = person.row()
        listOf(java.util.concurrent.RejectedExecutionException("full"), OutOfMemoryError("unable to create native thread")).forEach { failure ->
            seat.execute = { throw failure }
            seat.saveDue()
            assertEquals(before, person.row())
        }
        seat.execute = Runnable::run
        seat.saveDue()
        assertTrue(bed.uploaded(person))
        assertEquals(listOf(pass(1)), bed.passLines().filter { "claimed" in it })
    }

    // ── 하루 ─────────────────────────────────────────────

    /** 5분마다 [duration] 동안 살핀다 — 저장을 시작한 때 */
    private fun lookEveryFiveMinutes(duration: Duration): List<Instant> {
        val started = mutableListOf<Instant>()
        val end = now + duration
        bed.whileSaving { started += now }
        while (now < end) { seat.saveDue(); seat.at(now + Duration.ofMinutes(5)) }
        return started
    }

    @Test
    fun `성공하면 이튿날 다섯 시에 하루 한 번만 저장하고 바뀐 것이 없으면 커밋하지 않는다`() {
        val person = bed.connected(7490)
        val morning = nextMorning(NOON)
        val started = lookEveryFiveMinutes(Duration.ofDays(2))
        assertEquals(listOf(NOON, morning, morning + Duration.ofDays(1)), started)
        assertEquals(1, github.writes.count { it.isCommit })
        assertEquals(Timestamp.from(morning + Duration.ofDays(2)), person.row()!!["next_save_at"])
        assertEquals(List(3) { pass(1) }, bed.passLines())
    }

    @Test
    fun `실패하면 한 시간마다 다시 하고 세 번째부터는 이튿날 다섯 시다`() {
        val person = bed.connected(7491)
        val started = mutableListOf<Instant>()
        github.before = { request -> if (request.isWriteToken) { started += now; refused(502)() } else null }
        val end = nextMorning(NOON) + Duration.ofHours(3)
        while (now < end) { seat.saveDue(); seat.at(now + Duration.ofMinutes(5)) }
        assertEquals(listOf(NOON, NOON + Duration.ofHours(1), NOON + Duration.ofHours(2), nextMorning(NOON)), started)
        assertEquals(4, person.row()!!["failures"])
        // 손으로 눌러 멈춤이 풀린 연결은 다시 자동 저장의 대상이다
        person.set("state = 'stopped', reason = 'branch_protected'")
        seat.at(end + Duration.ofDays(3)); github.before = { null }; seat.saveDue()
        assertEquals("stopped", person.row()!!["state"])
        assertNull(bed.saveNow(person))
        assertEquals("linked", person.row()!!["state"])
        seat.at(nextMorning(now)); seat.saveDue()
        assertEquals(Timestamp.from(now), person.row()!!["last_success_at"])
    }

    // ── 로그 ─────────────────────────────────────────────

    @Test
    fun `로그에 토큰과 열쇠와 답과 저장소 이름과 GitHub 의 글이 없다`() {
        val answer = "ANSWER-TEXT-MARKER"
        val branch = "BRANCH-NAME-MARKER"
        val people = (0L..2L).map { index ->
            bed.connected(7495 + index, now - Duration.ofMinutes(3 - index), answer).also { it.repository.push("README.md" to "x", branch = branch); it.repository.defaultBranch = branch }
        }
        // 끊긴 저장 · 실패 · 성공을 한 살핌에
        bed.claimed(people[0], until = now - Duration.ofMinutes(3))
        github.before = { request -> if (request.isBranchMove && request.segments[2] == people[1].repository.name) refused(500)() else null }
        seat.saveDue()
        assertEquals(listOf("interrupted", "github_unavailable"), bed.messages().filter { "save failed" in it }.map { it.substringAfter("reason=").substringBefore(' ') })
        assertEquals(listOf(pass(3)), bed.passLines())
        people.forEach { person ->
            assertNoSecrets(bed.logs.lines, mapOf("토큰" to GitRecordContractGitHub.TOKEN_MARKER, "열쇠" to GitRecordContractSettings.PRIVATE_KEY.take(60), "JWT" to "eyJhbGci", "JWT(다른 차례)" to "eyJ0eXAi", "답" to answer,
                "저장소 이름" to person.repository.name, "브랜치 이름" to branch, "GitHub 의 글" to GitRecordContractGitHub.MESSAGE_MARKER), "살핌")
        }
    }
}
