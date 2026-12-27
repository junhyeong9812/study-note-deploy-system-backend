package xyz.junproject.backend.account.engine

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.account.GIT_RECORD_POSTS
import xyz.junproject.backend.account.GitRecordContractGitHub
import xyz.junproject.backend.account.GitRecordContractInstallation
import xyz.junproject.backend.account.GitRecordContractRepository
import xyz.junproject.backend.account.GitRecordContractSettings
import xyz.junproject.backend.account.SOME_LINK_ID
import xyz.junproject.backend.account.SignupApplication
import xyz.junproject.backend.account.SignupApplication.Companion.assertNotStored
import xyz.junproject.backend.account.gitRecord
import xyz.junproject.backend.account.gitRecordPost
import xyz.junproject.backend.quiz.QuizContent
import xyz.junproject.backend.study.NewQuestionFixture
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 깃 저장의 엔진 시험대 — 실제 앱 · 실제 PostgreSQL · 실제 Redis, 그리고 상태를 가진 가짜 GitHub. 구현을 보지 않고 계약에서 썼다 */
class GitRecordContractBed(schema: String) : AutoCloseable {
    companion object {
        val SEOUL: ZoneId = ZoneId.of("Asia/Seoul")
        const val TOPIC = QuizContent.TOPIC
        const val OTHER_TOPIC = QuizContent.OTHER_TOPIC
        /** `2026-12-20 19:40`(한국 시간) */
        fun seoul(text: String): Instant = LocalDateTime.parse(text.replace(' ', 'T')).atZone(SEOUL).toInstant()
        /** 이튿날 05:00 KST */
        fun nextMorning(now: Instant): Instant = LocalDate.ofInstant(now, SEOUL).plusDays(1).atTime(LocalTime.of(5, 0)).atZone(SEOUL).toInstant()
        fun hashOf(topic: String, number: Int): String = QuizContent.hashOf(topic, number)
    }

    /** 승인된 사람 하나와 그 사람의 설치 · 저장소 */
    inner class Person(val githubId: Long) {
        val login: String = database.github.nameOf(githubId)
        val repository = GitRecordContractRepository(900_000 + githubId, login, githubId, "REPOSITORY-MARKER-$githubId").also { it.push("README.md" to "내 저장소\n", "docs/memo.md" to "메모\n") }
        val installation = GitRecordContractInstallation(500_000 + githubId, login, githubId, repository).also { github.installations += it }
        @Volatile var cookie: Cookie = database.member(application, githubId)
        val accountId: Long = database.idOf(githubId)
        val visitorId: Long get() = database.visitorIdOf(githubId)

        fun view(through: SignupApplication = application): Map<String, Any?> = SignupApplication.dataOf(through.gitRecord(cookie), "git-record")
        @Suppress("UNCHECKED_CAST")
        fun linkView(through: SignupApplication = application): Map<String, Any?> = view(through)["link"] as Map<String, Any?>
        /** 저장은 화면이 본 번호를 싣는다 — 따로 주지 않으면 지금 줄의 번호(줄이 없으면 아무 번호) */
        fun post(name: String, through: SignupApplication = application,
                 body: String = if (name == "save") """{"link_id":"${row()?.get("link_id") ?: SOME_LINK_ID}"}""" else GIT_RECORD_POSTS.getValue(name)): MockHttpServletResponse =
            through.gitRecordPost(name, cookie, body)
        /** 화면이 본 번호를 싣고 끊는다 — 따로 주지 않으면 지금 줄의 번호(줄이 없으면 아무 번호) */
        fun unlink(linkId: Any? = row()?.get("link_id") ?: SOME_LINK_ID): MockHttpServletResponse =
            application.gitRecordPost("unlink", cookie, """{"confirm":"unlink","link_id":"$linkId"}""")
        fun link(repositoryId: Long = repository.id, publicConfirmed: Boolean = false, through: SignupApplication = application): MockHttpServletResponse =
            through.gitRecordPost("link", cookie, """{"repository_id":$repositoryId,"public_confirmed":$publicConfirmed}""")

        fun row(): Map<String, Any?>? = database.jdbc.queryForList("SELECT * FROM git_record WHERE account_id = ?", accountId).singleOrNull()
        fun instant(column: String): Instant? = (row()?.get(column) as Timestamp?)?.toInstant()
        fun set(assignment: String, vararg values: Any?) = check(database.jdbc.update("UPDATE git_record SET $assignment WHERE account_id = ?", *values, accountId) == 1)
        /** 5분 제한이 지난 것으로 */
        fun allowSave() = set("last_attempt_at = now() - interval '6 minutes'")

        /** 차지가 풀릴 때까지 */
        fun finish(): Person = apply { await("$githubId 의 저장이 끝남") { row().let { it == null || it["claim_id"] == null } } }

        /** 연결하고 첫 저장까지 성공한다 — 그 뒤 받은 요청의 기록을 비운다 */
        fun linked(publicConfirmed: Boolean = false): Person = apply {
            assertEquals(200, link(publicConfirmed = publicConfirmed).let { assertEquals(200, it.status, "준비: 연결 ${it.contentAsString}"); it.status })
            finish()
            assertEquals(listOf("linked", null), row()!!.let { listOf(it["state"], it["reason"]) }, "준비: 첫 저장이 실패했다 — 모르는 요청 ${github.unknown} 가짜의 예외 ${github.failures}")
            assertNotNull(instant("last_success_at"), "준비: 첫 저장이 끝나지 않았다")
            allowSave()
            github.forget()
        }

        /** 누르고 끝날 때까지 기다린다 */
        fun save(): Person = apply { startSave(); finish() }
        fun startSave() { post("save").let { assertEquals(202, it.status, "저장을 시작하지 못했다: ${it.contentAsString}"); assertNotStored(it, "save") } }

        // ── 기록 ─────────────────────────────────────────

        fun attempt(at: String, answer: String, grade: String? = null, topic: String = TOPIC, number: Int = 1, hash: String = hashOf(topic, number), id: UUID = UUID.randomUUID(),
                    study: String? = null, giveUp: Boolean = false, review: Boolean = false, variant: Int? = null): UUID {
            val time = Timestamp.from(seoul(at))
            database.jdbc.update("INSERT INTO quiz_attempt (attempt_id, visitor_id, topic_path, question_number, answer, content_sha, question_hash, submitted_at) VALUES (?, ?, ?, ?, ?, 'sha', ?, ?)",
                id, visitorId, topic, number, answer, hash, time)
            study?.let { database.jdbc.update("INSERT INTO study_attempt (attempt_id, kind, round, ordinal, hints_used, study_sha, element_count, submitted_at) VALUES (?, ?, ?, 1, 0, 'sha', 3, ?)",
                id, if (giveUp) "GIVE_UP" else "ANSWER", it, time) }
            if (review) database.jdbc.update("INSERT INTO review_attempt (attempt_id, variant, submitted_at) VALUES (?, ?, ?)", id, variant, time)
            grade?.let { database.jdbc.update("INSERT INTO quiz_grade (attempt_id, grade, graded_at) VALUES (?, ?, ?)", id, it, time) }
            return id
        }

        fun reading(at: String, read: Boolean = true, topic: String = TOPIC) =
            database.jdbc.update("INSERT INTO reading_mark (visitor_id, topic_path, is_read, marked_at) VALUES (?, ?, ?, ?)", visitorId, topic, read, Timestamp.from(seoul(at)))
        fun prediction(at: String, section: String, text: String, topic: String = TOPIC) =
            database.jdbc.update("INSERT INTO study_prediction (prediction_id, visitor_id, topic_path, section_id, study_sha, prediction, submitted_at) VALUES (?, ?, ?, ?, 'sha', ?, ?)",
                UUID.randomUUID(), visitorId, topic, section, text, Timestamp.from(seoul(at)))
        fun contrast(at: String, section: String, verdict: String, explanation: String?, topic: String = TOPIC) =
            database.jdbc.update("INSERT INTO study_contrast (contrast_id, visitor_id, topic_path, section_id, verdict, explanation, submitted_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                UUID.randomUUID(), visitorId, topic, section, verdict, explanation, Timestamp.from(seoul(at)))
        fun connection(at: String, slot: Int, text: String, topic: String = TOPIC) =
            database.jdbc.update("INSERT INTO study_connection (connection_id, visitor_id, topic_path, slot, text, submitted_at) VALUES (?, ?, ?, ?, ?, ?)",
                UUID.randomUUID(), visitorId, topic, slot, text, Timestamp.from(seoul(at)))
    }

    val database = SignupDatabase(schema)
    val github = GitRecordContractGitHub(GitRecordContractSettings.APP_KEYS.public)
    val settings: Map<String, String> = GitRecordContractSettings.ON + mapOf("ACCOUNT_ADMIN_SECRET" to SignupApplication.ADMIN_SECRET, "ACCOUNT_PENDING_LIMIT" to "5")
    val application: SignupApplication

    init {
        database.recreate()
        application = anotherApplication()
    }

    fun anotherApplication(): SignupApplication = database.application(settings).also { started ->
        QuizContent.install(started.notes)
        NewQuestionFixture.files().forEach { (path, text) -> started.notes.history[QuizContent.HEAD to path] = text; started.notes.current[path] = text }
    }

    /** 앞 시험의 저장이 남지 않게 기다린 뒤 줄 · 표시 · 가짜 GitHub 을 비운다 */
    fun clear() {
        github.before = { null }
        github.after = { _, answer -> answer }
        // 표가 아직 없는(기능이 없는) 앱에서도 비우기는 된다
        if (database.jdbc.queryForObject("SELECT to_regclass('git_record') IS NOT NULL", Boolean::class.java) == true) {
            await("앞 시험의 저장이 끝남") { database.count("SELECT count(*) FROM git_record WHERE claimed_until > now()") == 0 }
        }
        database.clear()
        forgetRequestCounts()
        github.reset()
        application.notes.failingPaths.clear()
        application.notes.currentHeadFails = false
    }

    /** 분당 5번의 창을 비운다 — 열쇠의 이름은 계약에 없어 로그 흐름만 남기고 모두 지운다 */
    fun forgetRequestCounts() { database.redis.keys("*").orEmpty().filter { it != "logs" }.takeIf { it.isNotEmpty() }?.let { database.redis.delete(it) } }

    fun person(githubId: Long) = Person(githubId)

    override fun close() { try { database.close() } finally { github.close() } }

    fun await(what: String, seconds: Long = 45, arrived: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(seconds).toNanos()
        while (System.nanoTime() < deadline) { if (arrived()) return; Thread.sleep(20) }
        fail<Unit>("$seconds 초 안에 이르지 못했다: $what — 받은 요청 ${github.received} 모르는 요청 ${github.unknown} 가짜의 예외 ${github.failures}")
    }

    /** GitHub 에 2.5초 동안 아무 요청도 오지 않는다 — 차지를 잃은 저장이 멈췄다(쓰기 사이의 쉼 1초보다 길다) */
    fun settle() {
        var seen = -1
        await("GitHub 이 조용해짐") { (github.received.size == seen).also { seen = github.received.size; if (!it) Thread.sleep(2_500) } }
    }

    // ── 끼어들기 ─────────────────────────────────────────

    /** [matches] 인 첫 요청을 처리한 뒤, 답을 보내기 앞에 한 번 [work] 를 한다 */
    fun afterFirst(matches: (GitRecordContractGitHub.Request) -> Boolean, work: () -> Unit) {
        val waiting = AtomicBoolean(true)
        github.after = { request, answer -> if (matches(request) && waiting.compareAndSet(true, false)) work(); answer }
    }

    /** 커밋을 만든 뒤의 [ordinal] 번째 읽기에 끼어든다 — 0 이면 커밋을 만든 답의 직전 */
    fun afterCommit(ordinal: Int = 0, work: () -> Unit) {
        var committed = false
        var reads = 0
        val waiting = AtomicBoolean(true)
        github.after = { request, answer ->
            val due = synchronized(waiting) {
                if (request.isCommit) committed = true else if (committed && request.method == "GET") reads++
                committed && reads == ordinal
            }
            if (due && waiting.compareAndSet(true, false)) work()
            answer
        }
    }

    /** 저장의 토큰을 청하는 요청을 붙잡는다 — 요청 하나의 상한(10초) 안에 놓아야 한다 */
    inner class Held : AutoCloseable {
        private val released = CountDownLatch(1)
        private val arrived = java.util.concurrent.atomic.AtomicInteger()
        init { github.before = { request -> if (request.isWriteToken) { arrived.incrementAndGet(); released.await(9, TimeUnit.SECONDS) }; null } }
        fun awaitArrived(count: Int) = await("저장 $count 개가 토큰을 청함") { arrived.get() >= count }
        val count: Int get() = arrived.get()
        override fun close() = released.countDown()
    }

    /** 같은 줄 번호로 견주기 쉬운 바이트의 견줌 */
    fun assertBytes(expected: String, actual: String?, what: String) {
        assertNotNull(actual, "$what: 파일이 없다")
        assertEquals(expected, actual, what)
        assertTrue(expected.toByteArray().contentEquals(actual!!.toByteArray()), what)
    }
}
