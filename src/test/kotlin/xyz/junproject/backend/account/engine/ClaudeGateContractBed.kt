package xyz.junproject.backend.account.engine

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.assertEquals
import org.springframework.context.annotation.Bean
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.account.SignupApplication
import xyz.junproject.backend.content.domain.DocumentSections
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.roadmap.StubRunner
import xyz.junproject.backend.progress.engine.AccountEngineRows
import xyz.junproject.backend.progress.engine.EngineSupport
import xyz.junproject.backend.quiz.QuizContent
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.StudyFixture
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * 앱에 넣는 시계 — 한도의 날짜를 시험이 정한다. 세션 · 실행 자리를 부르는 쪽 일부는 실제 시계를 쓰므로 늘 실제보다 앞선 날에 둔다
 */
object ClaudeGateContractClock : Clock() {
    val SEOUL: ZoneId = ZoneId.of("Asia/Seoul")
    @Volatile private var instant: Instant = at(1, "12:00")
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this
    override fun instant(): Instant = instant

    /** 실제 오늘에서 [days] 일 뒤의 한국 시각 */
    fun at(days: Long, time: String): Instant = LocalDate.now(SEOUL).plusDays(days).atTime(LocalTime.parse(time)).atZone(SEOUL).toInstant()
    fun set(days: Long, time: String) { instant = at(days, time) }
}

/** 훑기에 걸리지 않게 표시를 달지 않는다 — `spring.main.sources` 로만 들어간다 */
class ClaudeGateContractClockConfiguration {
    @Bean fun claudeGateContractClock(): Clock = ClaudeGateContractClock
}

/**
 * Claude 의 문턱(계약 2절)의 시험대 — 실제 앱 · 실제 PostgreSQL · 실제 Redis, 그리고 소켓을 여는 가짜 실행 자리.
 * 구현을 보지 않고 계약에서 썼다: HTTP 의 답과 실행 자리가 받은 요청, 저장된 줄로만 본다
 */
class ClaudeGateContractBed(schema: String) : AutoCloseable {
    companion object {
        const val OWNER = SignupApplication.OWNER
        const val CO_OWNER = SignupApplication.CO_OWNER
        /** 한 사람이 확정을 기다리게 둘 수 있는 답의 수 — 주인의 60 을 넘겨 본다 */
        const val TOPICS = 62
        const val SUGGESTION = "1. 없음 | -\n2. 없음 | -\n3. 없음 | -"
        fun topic(index: Int): String = "cs/os/gate-%02d".format(index)
        private val QUESTION_HASH = (QuizSplitter.split(RetrieveFixture.QUESTIONS, RetrieveFixture.ANSWERS) as QuizSplitResult.Split).questions.single { it.number == 1 }.hash
        private val ALPHA = DocumentSections.of(StudyFixture.SUMMARY)[StudyFixture.ALPHA.order].id
        private val json: JsonMapper = JsonMapper.builder().build()
    }

    /** 응답의 상태와 거절의 낱말(성공이면 null) */
    data class Said(val status: Int, val code: String?)

    val runner = StubRunner()
    val database = SignupDatabase(schema)
    private val settings = SignupApplication.LOGIN + mapOf("CLAUDE_RUNNER_URL" to runner.url,
        "spring.main.sources" to ClaudeGateContractClockConfiguration::class.java.name)
    private val people = AtomicLong(8_000)

    init { database.recreate() }

    val application: SignupApplication = prepared(database.application(settings))
    /** 같은 DB 에 붙은, 로그인 기능이 꺼진 앱 */
    val loginOff: SignupApplication by lazy { prepared(database.application(settings + ("GITHUB_OAUTH_CLIENT_SECRET" to ""))) }
    private val withoutRedisStarted = lazy {
        prepared(SignupApplication(settings, "${EngineSupport.databaseUrl}?currentSchema=$schema", EngineSupport.databaseUser, EngineSupport.databasePassword))
    }
    /** 같은 DB 에 붙은, Redis 에 닿지 못하는 앱 */
    val withoutRedis: SignupApplication by withoutRedisStarted

    private fun prepared(started: SignupApplication): SignupApplication = started.also {
        val files = (0 until TOPICS).fold(emptyMap<String, String>()) { all, index -> all + RetrieveFixture.files(topic(index)) }
        it.notes.head = QuizContent.HEAD
        files.forEach { (path, text) -> it.notes.history[QuizContent.HEAD to path] = text; it.notes.current[path] = text }
        it.context.getBean(TreeService::class.java).rebuild("claude-gate", QuizContent.HEAD)
    }

    fun clear() {
        database.clear()
        forgetKeys()
        ClaudeGateContractClock.set(1, "12:00")
        runner.received.clear()
        succeed()
    }

    private fun forgetKeys() { keys().takeIf { it.isNotEmpty() }?.let { database.redis.delete(it) } }
    /** 로그 흐름을 뺀 Redis 의 모든 열쇠 — 한도 · 점유의 열쇠 이름은 계약에 없다 */
    fun keys(): Set<String> = database.redis.keys("*").orEmpty().filter { it != "logs" }.toSet()

    override fun close() {
        try {
            if (withoutRedisStarted.isInitialized()) withoutRedis.close()
            database.close()
        } finally {
            runner.close()
        }
    }

    // ── 실행 자리 ────────────────────────────────────────

    val runs: Int get() = runner.received.size
    fun answerOf(request: StubRunner.Received): Pair<Int, String> = runner.answered(if (request.purpose == "grading") SUGGESTION else "답\n[추천: 없음]")
    fun succeed() { runner.respond = ::answerOf }
    fun refuse(status: Int, code: String) { runner.respond = { runner.refused(status, code) } }

    // ── 사람 ─────────────────────────────────────────────

    inner class Person(val cookie: Cookie, val visitorId: Long) {
        /** 로드맵이 보는 학습 기록 하나 */
        fun withRecord(): Person = apply { database.rows.attempt(visitorId, topic(0), 1, 1) }
        fun studyAttempt(index: Int): UUID = confirming(visitorId, topic(index), review = false)
        fun reviewAttempt(index: Int): UUID = confirming(visitorId, topic(index), review = true)
        fun studyAttempts(count: Int): List<UUID> = (0 until count).map(::studyAttempt)
        fun suggest(attempt: UUID, through: SignupApplication = application) = said(suggestion("study", attempt, cookie, through))
        fun reviewSuggest(attempt: UUID, through: SignupApplication = application) = said(suggestion("review", attempt, cookie, through))
        fun ask(through: SignupApplication = application) = said(question(cookie, through = through))
    }

    /** 승인된 가입자 */
    fun member(): Person = people.incrementAndGet().let { Person(database.member(application, it), database.visitorIdOf(it)) }
    /** 설정의 허용 목록에 있는 사람 */
    fun owner(githubId: Long = OWNER): Person = Person(application.browser().signIn(githubId), database.visitorIdOf(githubId))
    /** 답이 있는 익명 방문자 */
    fun anonymous(): Person = database.anonymous(topic(0)).let { cookie ->
        Person(cookie, database.jdbc.queryForObject("SELECT max(id) FROM study_visitor WHERE account_id IS NULL", Long::class.java)!!)
    }

    /** 확정을 기다리는 답 하나 — 단계 학습(첫 절을 대조까지 마침) 또는 복습 */
    private fun confirming(visitorId: Long, topic: String, review: Boolean): UUID {
        val attempt = UUID.randomUUID()
        val now = Timestamp.from(ClaudeGateContractClock.instant())
        val jdbc = database.jdbc
        if (!review) {
            jdbc.update("INSERT INTO study_prediction (prediction_id, visitor_id, topic_path, section_id, study_sha, prediction, submitted_at) VALUES (?, ?, ?, ?, ?, '예측', ?)",
                UUID.randomUUID(), visitorId, topic, ALPHA, QuizContent.HEAD, now)
            jdbc.update("INSERT INTO study_contrast (contrast_id, visitor_id, topic_path, section_id, verdict, submitted_at) VALUES (?, ?, ?, ?, 'SAME', ?)",
                UUID.randomUUID(), visitorId, topic, ALPHA, now)
        }
        fun insertAttempt(id: UUID, at: Timestamp) = jdbc.update("INSERT INTO quiz_attempt (attempt_id, visitor_id, topic_path, question_number, answer, content_sha, question_hash, submitted_at) VALUES (?, ?, ?, 1, ?, ?, ?, ?)",
            id, visitorId, topic, RetrieveFixture.ANSWER_TEXT, QuizContent.HEAD, QUESTION_HASH, at)
        if (review) {
            // 어제 맞힌 질문이라야 오늘의 복습에 있다
            val yesterday = Timestamp.from(ClaudeGateContractClock.instant().minus(Duration.ofDays(1)))
            val passed = UUID.randomUUID()
            insertAttempt(passed, yesterday)
            jdbc.update("INSERT INTO quiz_grade (attempt_id, grade, graded_at) VALUES (?, 'CORRECT', ?)", passed, yesterday)
        }
        insertAttempt(attempt, now)
        jdbc.update("INSERT INTO study_attempt (attempt_id, kind, round, ordinal, hints_used, study_sha, element_count, submitted_at) VALUES (?, 'ANSWER', ?, 1, 0, ?, 3, ?)",
            attempt, if (review) "review" else "learn", QuizContent.HEAD, now)
        if (review) jdbc.update("INSERT INTO review_attempt (attempt_id, variant, submitted_at) VALUES (?, 0, ?)", attempt, now)
        return attempt
    }

    /** 저장된 제안(표지 줄이면 요소 0 하나) */
    fun store(attempt: UUID, marker: Boolean) = (if (marker) listOf(0) else listOf(1, 2, 3)).forEach { database.rows.check(attempt, "claude", it, 1) }
    fun storedChecks(attempt: UUID): Int = database.count("SELECT count(*) FROM study_element_check WHERE attempt_id = ?", attempt)

    // ── 부르기 ───────────────────────────────────────────

    fun suggestion(flow: String, attempt: Any, cookie: Cookie?, through: SignupApplication = application): MockHttpServletResponse =
        through.perform(post("/api/$flow/suggestions").contentType(MediaType.APPLICATION_JSON).content("""{"attempt_id":"$attempt"}""").apply { cookie?.let { cookie(it) } })

    fun question(cookie: Cookie?, text: Any? = "다음에 뭘 할까?", through: SignupApplication = application): MockHttpServletResponse =
        through.perform(post("/api/learning/roadmap/questions").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(mapOf("question" to text)))
            .apply { cookie?.let { cookie(it) } })

    fun messages(cookie: Cookie?, through: SignupApplication = application): MockHttpServletResponse =
        through.perform(get("/api/learning/roadmap/messages").apply { cookie?.let { cookie(it) } })

    fun said(response: MockHttpServletResponse): Said = Said(response.status, (SignupApplication.bodyOf(response)["error"] as Map<*, *>?)?.get("code") as String?)

    /** 채점 제안의 거절 — 스스로 채점하라는 표시가 함께 온다 */
    fun assertManual(status: Int, code: String, response: MockHttpServletResponse, what: String) {
        assertEquals(status, response.status, "$what ${response.contentAsString}")
        assertEquals(mapOf("success" to false, "error" to mapOf("code" to code, "manual" to true)), SignupApplication.bodyOf(response), what)
    }

    /** 답에 실린 그 시도의 제안 — 없으면 null */
    fun suggestionIn(response: MockHttpServletResponse, attempt: UUID): Map<*, *>? {
        fun find(value: Any?): Map<*, *>? = when (value) {
            is Map<*, *> -> if (value["attempt_id"] == attempt.toString()) value["suggestion"] as Map<*, *>? else value.values.firstNotNullOfOrNull(::find)
            is List<*> -> value.firstNotNullOfOrNull(::find)
            else -> null
        }
        return find(SignupApplication.dataOf(response, "제안"))
    }

    fun <T> together(works: List<() -> T>): List<T> = works.map { database.later(it) }.map(database::resultOf)
}
