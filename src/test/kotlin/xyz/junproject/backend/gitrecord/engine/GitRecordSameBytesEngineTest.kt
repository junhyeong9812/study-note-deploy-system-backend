package xyz.junproject.backend.gitrecord.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import xyz.junproject.backend.account.engine.SignupDatabase
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories.Companion.INSTALLATION_ID
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories.Companion.OWNER_ID
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories.Companion.REPOSITORY_ID
import xyz.junproject.backend.gitrecord.infra.GitRecordStore
import xyz.junproject.backend.gitrecord.usecase.GitRecordClaim
import xyz.junproject.backend.gitrecord.usecase.GitRecordSaver
import xyz.junproject.backend.gitrecord.usecase.GitRecords
import xyz.junproject.backend.gitrecord.usecase.SaveFailure
import xyz.junproject.backend.gitrecord.usecase.SavedRecord
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.quiz.domain.QuizQuestion
import java.nio.charset.StandardCharsets
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * 저장의 결과가 메모리를 줄이기 전과 바이트까지 같은가 — [EXPECTED] 의 번호는 모든 기록을 한꺼번에 메모리에 두던 코드(2291f9f)로
 * 이 자료를 저장해 얻은 것이다. 자료나 파일의 꼴을 일부러 바꿀 때만 다시 얻는다
 */
@Tag("engine")
class GitRecordSameBytesEngineTest {
    companion object {
        private lateinit var database: SignupDatabase
        private val EXPECTED = mapOf(
            "study-record/README.md" to "838d04b017c8d4c275d26b22b1aacd47bf50a872",
            "study-record/cs/os/capped-mixed.md" to "81701c61a8f545a814b9253ee350e75dac6b2c03",
            "study-record/cs/os/capped.md" to "dded39e6d803b2c5acdb24404ab6c6936aaa6d40",
            "study-record/cs/os/control.md" to "c2eeaec61be6449fa4ca914526e9307639389254",
            "study-record/cs/os/many-questions.md" to "3f37713b8f9e7729cbb62e0f9857fcbaaa4bf124",
            "study-record/cs/os/same-time.md" to "6d76a4b602820c36acfd14cda25939804f1ce2fa",
            "study-record/cs/os/small.md" to "73374ab06a339e74361912e79348fb70e2ecf647",
        )
        private const val EXPECTED_COMMIT = "957f81e2e36f9f3e746bd911b5fb2d0271d5ac8c"
        /** 한 글자가 3바이트 — 답 하나가 12,000바이트 */
        private val LONG = "가".repeat(4_000)

        @BeforeAll @JvmStatic fun start() { database = SignupDatabase("git_record_same_bytes").also { it.recreate() } }
        @AfterAll @JvmStatic fun stop() = database.close()
    }

    private val logs = LogCapture()
    private val github = FakeGitHubRepositories()
    private val clock = MutableClock(Instant.parse("2026-12-24T03:00:00Z"))
    private val start = Instant.parse("2026-11-01T00:00:00Z")
    private val questions = (1..300).map { QuizQuestion(it, null, "질문 $it 의 글\n\n둘째 줄", "hash-$it") }
    private var visitorId = 0L
    private var nextId = 0L
    private val ends = mutableListOf<Any>()

    @BeforeEach fun prepare() {
        database.clear()
        visitorId = database.rows.visitor("same-bytes", LocalDate.parse("2026-12-24"))
    }
    @AfterEach fun close() { github.close(); logs.close() }

    private fun id() = UUID.nameUUIDFromBytes("attempt-${nextId++}".toByteArray(StandardCharsets.US_ASCII))

    private fun attempts(topic: String, count: Int, question: (Int) -> Int = { 1 }, at: (Int) -> Instant = { start.plusSeconds(it * 60L) }, answer: (Int) -> String) =
        database.jdbc.batchUpdate("INSERT INTO quiz_attempt (attempt_id, visitor_id, topic_path, question_number, answer, content_sha, question_hash, submitted_at) VALUES (?, ?, ?, ?, ?, 'sha', ?, ?)",
            (0 until count).map { arrayOf(id(), visitorId, topic, question(it), answer(it), "hash-${question(it)}", Timestamp.from(at(it))) })

    private fun prediction(topic: String, section: String, text: String) =
        database.jdbc.update("INSERT INTO study_prediction (prediction_id, visitor_id, topic_path, section_id, study_sha, prediction, submitted_at) VALUES (?, ?, ?, ?, 'sha', ?, ?)",
            id(), visitorId, topic, section, text, Timestamp.from(start))

    private fun save(): Any {
        val records = object : GitRecords by GitRecordStore(database.jdbc) {
            override fun holds(claim: GitRecordClaim, permitted: List<AccountStatus>, now: Instant) = true
            override fun succeed(claim: GitRecordClaim, saved: SavedRecord, now: Instant, nextSaveAt: Instant) { ends += saved }
            override fun fail(claim: GitRecordClaim, failure: SaveFailure, soon: Instant, later: Instant) { ends += failure }
            override fun release(claim: GitRecordClaim) { ends += "released" }
        }
        GitRecordSaver(records, github.client(clock), FakeNoteSource(), { _, _, _ -> questions }, AccountSessions(setOf(OWNER_ID)), clock, logs.requestLog, pause = {})
            .run("req-1", GitRecordClaim(UUID.randomUUID(), 11, OWNER_ID, visitorId, INSTALLATION_ID, REPOSITORY_ID, private = true))
        return ends.last()
    }

    /** 상한에 걸리는 주제 · 질문이 많은 주제 · 같은 시각의 답 · 지워지는 글자가 많은 답 */
    private fun fillVaried() {
        attempts("cs/os/capped", 400, question = { it % 3 + 1 }) { "$it $LONG".take(4_000) }
        attempts("cs/os/capped-mixed", 600) { if (it % 2 == 0) "\r\n".repeat(1_900) + it else "$it\r\n$LONG".take(4_000) }
        // 저장된 크기는 상한을 넘지만 파일에 실리는 크기는 넘지 않는다 — 하나도 빠지지 않아야 한다
        attempts("cs/os/control", 400) { "답 $it" + "\u0001".repeat(3_900) + "\n".repeat(50) }
        attempts("cs/os/many-questions", 3_000, question = { it % 310 + 1 }) { "답 $it\r\n둘째 줄" }
        attempts("cs/os/same-time", 300, at = { start.plusSeconds(it / 100L) }) { "$it $LONG".take(4_000) }
        attempts("cs/os/small", 2) { "" }
        prediction("cs/os/small", "s1", "예측")
    }

    @Test
    fun `저장한 파일의 바이트와 커밋이 메모리를 줄이기 전과 같다`() {
        fillVaried()
        assertEquals(6, (save() as SavedRecord).topics)
        val files = github.filesOf(github.head!!).mapValues { it.value.sha }.toSortedMap()
        assertEquals(EXPECTED, files)
        assertEquals(EXPECTED_COMMIT, github.head)
    }

    @Test
    fun `거절의 까닭과 그 차례가 메모리를 줄이기 전과 같다`() {
        // 상한을 꽉 채운 파일 스물둘 — 합이 20MB 를 넘는다
        repeat(22) { topic -> attempts("cs/big/topic-%02d".format(topic), 90) { "$it $LONG".take(4_000) } }
        val before = github.push("README.md" to "내 글")
        assertEquals(SaveFailure.TOO_LARGE, save())
        assertEquals(before, github.head)
        github.push("study-record/cs/big" to "폴더의 자리에 파일")
        assertEquals(SaveFailure.PATH_CONFLICT, save(), "경로 충돌이 합의 상한보다 먼저다")
        assertEquals(0, github.writes.size, "거절된 저장은 저장소에 쓰지 않는다")
        // 답을 다 빼도 상한을 넘는 주제 — GitHub 에 닿기 전에 끝난다
        repeat(90) { prediction("cs/big/predictions", "s$it", LONG) }
        val received = github.received.size
        assertEquals(SaveFailure.TOO_LARGE, save())
        assertEquals(received, github.received.size)
    }
}
