package xyz.junproject.backend.account.engine

import org.junit.jupiter.api.Assertions.assertEquals
import xyz.junproject.backend.account.GitRecordContractSeat
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.quiz.MutableClock
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * 하루 한 번 저장의 시험대 — [GitRecordContractBed] 의 DB 와 가짜 GitHub 위에 시계를 고정한 자리([GitRecordContractSeat])를 둔다.
 * 때는 먼 앞날이다: 시험대가 띄운 실제 앱의 예약은 실제 시계로 돌므로 이 시험의 줄은 그 앱에게 아직 때가 아니다
 */
class GitRecordContractDailyBed(schema: String) : AutoCloseable {
    companion object {
        /** 2031-03-10 12:00(한국 시간) */
        val NOON: Instant = Instant.parse("2031-03-10T03:00:00Z")
    }

    val base = GitRecordContractBed(schema)
    val github get() = base.github
    val clock = MutableClock(NOON)
    val now: Instant get() = clock.instant
    lateinit var logs: LogCapture
        private set
    lateinit var seat: GitRecordContractSeat
        private set

    fun seat() = GitRecordContractSeat(base.database.jdbc.dataSource!!, clock)

    fun start() {
        // 앞 시험의 줄은 먼 앞날까지 차지된 채일 수 있다
        base.database.jdbc.update("DELETE FROM git_record")
        base.clear()
        clock.instant = NOON
        seat = seat()
        logs = LogCapture()
    }

    fun stop() = logs.close()
    override fun close() = base.close()

    /** 승인되고 답이 하나 있는 사람을 [nextSaveAt] 에 저장할 때가 되는 연결로 — 연결의 요청을 거치지 않아 저장이 돌지 않는다 */
    fun connected(githubId: Long, nextSaveAt: Instant = now, answer: String = "답 $githubId"): GitRecordContractBed.Person = base.person(githubId).also { person ->
        person.attempt("2026-12-20 10:00", answer)
        base.database.jdbc.update("INSERT INTO git_record (account_id, link_id, installation_id, repository_id, repository_name, is_private, state, next_save_at) VALUES (?, ?, ?, ?, ?, true, 'linked', ?)",
            person.accountId, UUID.randomUUID(), person.installation.id, person.repository.id, person.repository.name, Timestamp.from(nextSaveAt))
    }

    fun dueAt(person: GitRecordContractBed.Person, at: Instant) = person.set("next_save_at = ?", Timestamp.from(at))
    /** 저장이 차지한 채 끊긴 줄 — [until] 이 차지의 기한 */
    fun claimed(person: GitRecordContractBed.Person, until: Instant, nextSaveAt: Instant = until) =
        person.set("claim_id = ?, claimed_until = ?, next_save_at = ?, last_attempt_at = ?", UUID.randomUUID(), Timestamp.from(until), Timestamp.from(nextSaveAt), Timestamp.from(until - Duration.ofMinutes(15)))
    fun saveNow(person: GitRecordContractBed.Person, through: GitRecordContractSeat = seat): String? = through.saveNow(person.cookie.value, person.row()!!["link_id"] as UUID)
    fun uploaded(person: GitRecordContractBed.Person): Boolean = person.repository.recordFiles().isNotEmpty()

    /** 이 저장이 올릴 토큰을 청하는 순간마다 한 번 — 차지는 끝났고 저장은 아직이다 */
    fun whileSaving(work: (accountId: Long) -> Unit) {
        github.before = { request ->
            if (request.isWriteToken) work(base.database.jdbc.queryForObject("SELECT account_id FROM git_record WHERE installation_id = ?", Long::class.java, request.segments[2].toLong())!!)
            null
        }
    }

    /** 저장의 토큰을 청한 차례 — 설치의 번호 */
    fun savedInstallations(): List<Long> = github.received.filter { it.isWriteToken }.map { it.segments[2].toLong() }

    /** 깃 저장의 로그만 — `<레벨> <요청 번호>:<서버>:<글>` */
    fun said(): List<String> = logs.lines.filter { "git record" in it }
    fun messages(): List<String> = said().map { it.substringAfter("git record").let { rest -> "git record$rest" } }
    fun passLines(): List<String> = messages().filter { it.startsWith("git record daily pass") }

    /** 저장 · 살핌이 남긴 글이 차례까지 이것뿐이다 */
    fun assertMessages(vararg expected: String) = assertEquals(expected.toList(), messages())
}
