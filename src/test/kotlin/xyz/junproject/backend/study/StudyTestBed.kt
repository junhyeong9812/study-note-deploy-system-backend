package xyz.junproject.backend.study

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.content.domain.DocumentSection
import xyz.junproject.backend.content.domain.DocumentSections
import xyz.junproject.backend.progress.AccountLoginSupport
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.FakeChatHistory
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.quiz.api.QuizController
import xyz.junproject.backend.quiz.usecase.NewVisitorLimit
import xyz.junproject.backend.quiz.usecase.QuizService
import xyz.junproject.backend.shared.api.GlobalErrorHandler
import xyz.junproject.backend.study.api.ReviewController
import xyz.junproject.backend.study.api.StudyController
import xyz.junproject.backend.study.usecase.StudyService
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * 단계 학습(S3a — 예측 → 대조)의 테스트 자료. 명세 `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md`
 * (study-note 저장소) 의 "조각 3a 의 계약"과 "조각 3a 의 계약 — 고침 1".
 *
 * 표본 주제 [TOPIC] 의 정리 글은 절 여덟(차례 0 ~ 7) — 절마다 제목과 본문에 알아볼 표지가 있다(`<이름>-TITLE-MARK` · `<이름>-BODY-MARK`).
 * 네 단계 절(학습 콘텐츠에 적은 절)은 ALPHA(2) · BRAVO(4) · CHARLIE(6) · 나머지는 읽기만 절. 읽기 전 질문의 표지는 `PRE-<이름>-MARK`.
 */
object StudyFixture {
    const val TOPIC = "cs/os/90-study-sample"
    /** 같은 꼴의 두 번째 주제(하루 상한을 두 주제에 걸쳐 본다) */
    const val SECOND_TOPIC = "cs/os/92-study-second"
    /** 학습 콘텐츠가 없는 주제(질문 · 정리 · 정답은 있다) */
    const val PLAIN_TOPIC = "cs/os/93-no-study"
    /** 학습 콘텐츠의 꼴이 어긋난 주제 */
    const val MALFORMED_TOPIC = "cs/os/94-malformed-study"
    /** 네 단계 절이 많은 주제(하루 상한 300 을 HTTP 로 채운다) */
    const val MANY_TOPIC = "cs/os/91-many-sections"
    /** 어느 판에도 없는 주제 */
    const val MISSING_TOPIC = "cs/os/99-missing"

    /** 정리 글의 절 — 차례 · 이름 · 제목 · 네 단계 절인가 */
    data class Part(val order: Int, val name: String, val title: String, val staged: Boolean) {
        val titleMark get() = "$name-TITLE-MARK"
        val bodyMark get() = "$name-BODY-MARK"
        val preMark get() = "PRE-$name-MARK"
    }

    val PARTS = listOf(
        Part(0, "INTRO", "", false),
        Part(1, "PROBLEM", "해결하는 문제 PROBLEM-TITLE-MARK", false),
        Part(2, "ALPHA", "1. 첫 절 ALPHA-TITLE-MARK", true),
        Part(3, "ALPHA-SUB", "1.1 첫 절 아래 ALPHA-SUB-TITLE-MARK", false),
        Part(4, "BRAVO", "2. 둘째 절 BRAVO-TITLE-MARK", true),
        Part(5, "READ", "3. 읽기만 절 READ-TITLE-MARK", false),
        Part(6, "CHARLIE", "4. 셋째 절 CHARLIE-TITLE-MARK", true),
        Part(7, "RELATED", "관련 주제 RELATED-TITLE-MARK", false),
    )
    val INTRO get() = PARTS[0]
    val PROBLEM get() = PARTS[1]
    val ALPHA get() = PARTS[2]
    val ALPHA_SUB get() = PARTS[3]
    val BRAVO get() = PARTS[4]
    val READ get() = PARTS[5]
    val CHARLIE get() = PARTS[6]
    val RELATED get() = PARTS[7]

    val SUMMARY = """
        # 학습 표본 INTRO-TITLE-MARK

        머리말 INTRO-BODY-MARK

        ## 해결하는 문제 PROBLEM-TITLE-MARK

        PROBLEM-BODY-MARK 이 주제가 푸는 문제의 글

        ## 1. 첫 절 ALPHA-TITLE-MARK

        ALPHA-BODY-MARK 첫 절의 글

        ### 1.1 첫 절 아래 ALPHA-SUB-TITLE-MARK

        ALPHA-SUB-BODY-MARK 첫 절 아래의 글

        ## 2. 둘째 절 BRAVO-TITLE-MARK

        BRAVO-BODY-MARK 둘째 절의 글

        ## 3. 읽기만 절 READ-TITLE-MARK

        READ-BODY-MARK 읽기만 절의 글

        ## 4. 셋째 절 CHARLIE-TITLE-MARK

        CHARLIE-BODY-MARK 셋째 절의 글

        ## 관련 주제 RELATED-TITLE-MARK

        RELATED-BODY-MARK 관련 주제의 글
    """.trimIndent() + "\n"

    fun preReadingOf(part: Part) = "${part.preMark} 이 절이 푸는 문제를 내가 푼다면 어떻게 하겠는가?"

    val QUESTIONS = """
        # 표본 — 질문

        ## 질문

        1. QUESTION-ONE-MARK 두 모드는 왜 나뉘는가?
        2. QUESTION-TWO-MARK 모드 전환은 무엇을 치르는가?
    """.trimIndent() + "\n"

    val ANSWERS = "## 정답\n\n### 1. 보호\n\nANSWER-ONE-MARK 둘로 나눠 지킨다.\n\n### 2. 비용\n\nANSWER-TWO-MARK 레지스터를 바꾼다.\n"

    /** 학습 콘텐츠(`4-study.md`) — [staged] 의 (제목, 읽기 전 질문)을 차례로 적고 기존 질문 Q1 · Q2 는 통합에 둔다 */
    fun studyMarkdown(topic: String, staged: List<Pair<String, String>>): String =
        "# $topic — 학습\n\n## 절\n\n" +
            staged.joinToString("\n") { (title, question) -> "### $title\n- 읽기 전 질문: $question\n" } +
            "\n## 힌트\n\n" + listOf("Q1", "Q2").joinToString("\n") { "### $it\n1. 방향 $it\n2. 뼈대 $it\n3. 거의 $it\n" } +
            "\n## 정답의 요소\n\n" + listOf("Q1", "Q2").joinToString("\n") { "### $it\n- 요소 $it 하나.\n- 요소 $it 둘.\n" } +
            "\n## 바꾼 질문\n\n" + listOf("Q1", "Q2").joinToString("\n") { "### $it\n- 바꾼 질문 $it\n" } +
            "\n## 통합\n\n- 연결 쓰기: 절들을 이어 설명하라.\n- 퀴즈: Q1, Q2\n"

    val STUDY = studyMarkdown(TOPIC, PARTS.filter { it.staged }.map { it.title to preReadingOf(it) })

    /** 주제 하나의 네 파일(경로 → 글) — [study] 가 null 이면 학습 콘텐츠가 없다 */
    fun topicFiles(topic: String, summary: String = SUMMARY, study: String? = studyMarkdown(topic, PARTS.filter { it.staged }.map { it.title to preReadingOf(it) })):
        Map<String, String> = buildMap {
        put("$topic/1-question.md", QUESTIONS)
        put("$topic/2-summary.md", summary)
        put("$topic/3-answer.md", ANSWERS)
        if (study != null) put("$topic/4-study.md", study)
    }

    /** 네 단계 절이 [count] 개인 정리 글과 그 학습 콘텐츠(차례 0 은 intro, 차례 n 은 `## 절 n`) */
    fun manySectionFiles(topic: String, count: Int): Map<String, String> {
        val summary = "# 큰 주제\n\n머리말\n\n" + (1..count).joinToString("") { "## 절 $it\n\n본문 $it\n\n" }
        return topicFiles(topic, summary, studyMarkdown(topic, (1..count).map { "절 $it" to "절 $it 의 문제를 어떻게 풀겠는가?" }))
    }

    /** 꼴이 어긋난 학습 콘텐츠 — `## 통합` 이 없다 */
    fun malformedStudy(topic: String): String = studyMarkdown(topic, PARTS.filter { it.staged }.map { it.title to preReadingOf(it) })
        .substringBefore("\n## 통합")

    /** 정리 글을 [DocumentSections] 로 나눈 절(차례 = 목록의 자리) */
    fun sectionsOf(summary: String = SUMMARY): List<DocumentSection> = DocumentSections.of(summary)

    /** 모든 표본 파일(다섯 주제) */
    fun allFiles(): Map<String, String> =
        topicFiles(TOPIC) + topicFiles(SECOND_TOPIC) + topicFiles(PLAIN_TOPIC, study = null) +
            topicFiles(MALFORMED_TOPIC, study = malformedStudy(MALFORMED_TOPIC))

    /**
     * 학습 콘텐츠의 판(고침 2 의 1) — 그 주제의 정리 글과 `4-study.md` 의 글을 이은 것의 sha256 앞 8자(소문자 16진).
     * 학습 채팅의 기록 키 = `chat:{session}:study:{topic}/{판}/{방문자}`(고침 3 의 1 — 방문자 번호 · 쿠키 없음 · 모르는 토큰 · 지운 방문자는 [ANONYMOUS])
     */
    fun studyVersion(summary: String, study: String): String =
        java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest((summary + study).toByteArray(Charsets.UTF_8))).take(8)

    const val ANONYMOUS = "anon"

    fun studyHistoryKey(session: String, topic: String, summary: String, study: String, visitor: String = ANONYMOUS): String =
        "chat:$session:study:$topic/${studyVersion(summary, study)}/$visitor"

    /** 공통의 "생각의 실마리"(명세 0절 — 모든 절 공통) */
    val THINKING_PROMPTS = listOf("내가 풀어야 한다면 가장 단순한 방법은?", "그 방법은 어디서 문제가 생길까?", "비슷한 문제를 어디서 봤나?")

    /** 예측으로 받는 바른 글(공백을 뺀 글자 10자 이상) */
    const val PREDICTION = "PREDICTION-TEXT-MARK 둘로 나눠 한쪽만 기계를 만지게 하겠다"
    const val EXPLANATION = "EXPLANATION-TEXT-MARK 내 방법은 전환의 비용을 몰랐다"

    // ── 상태의 기대 ──────────────────────────────────────

    const val LOCKED = "LOCKED"
    const val PREDICT = "PREDICT"
    const val CONTRAST = "CONTRAST"
    const val CONTRASTED = "CONTRASTED"
    const val OPEN = "OPEN"
    const val STAGED = "STAGED"
    const val READ_ONLY = "READ_ONLY"
    val CLOSED_STATES = setOf(LOCKED, PREDICT)
    val OPEN_STATES = setOf(CONTRAST, CONTRASTED, OPEN)
}

/**
 * 단계 학습 API 를 HTTP 로 부르는 시험대 — 실제 [StudyController] · [StudyService] · [StudyProgressService] · [QuizController] 위에
 * 가짜 저장소([FakeProgressRecords] — 엔진 테스트는 실제 [xyz.junproject.backend.progress.infra.ProgressStore]) · 가짜 글 저장소([FakeNoteSource]).
 * 퀴즈와 같은 새 방문자의 분당 상한([NewVisitorLimit]) 하나를 둘이 함께 쓴다. 발급되는 토큰은 차례로 `T…000001` …(43글자).
 */
class StudyTestBed(
    val records: ProgressRecords = FakeProgressRecords(),
    start: Instant = NOW,
    newVisitorsPerMinute: Int = QuizService.NEW_VISITORS_PER_MINUTE,
) : AutoCloseable {
    companion object {
        /** 한국 시각 2026-12-08 10:00 */
        val NOW: Instant = Instant.parse("2026-12-08T01:00:00Z")
        val TODAY: LocalDate = LocalDate.of(2026, 12, 8)
        const val HEAD = "a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1"
        const val VISITOR_COOKIE = "study_visitor"
        val json: JsonMapper = JsonMapper.builder().build()
    }

    val clock = MutableClock(start)
    val logs = LogCapture()
    val notes = FakeNoteSource()
    val chatHistory = FakeChatHistory()
    val issuedTokens: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    private val tokenCounter = java.util.concurrent.atomic.AtomicInteger()

    val progress = StudyProgressService(records, clock, logs.requestLog, accountSessions = AccountLoginSupport.SESSIONS, issueToken = {
        ("T".repeat(37) + "%06d".format(tokenCounter.incrementAndGet())).also { issuedTokens += it }
    })
    val newVisitorLimit = NewVisitorLimit(clock, newVisitorsPerMinute)
    val quizService = QuizService(notes, progress, chatHistory, clock, logs.requestLog, newVisitorLimit = newVisitorLimit)
    /** 채점 제안의 Claude(S3b) — 부른 수 · 받은 프롬프트 · 답을 정한다 */
    val grader = FakeGrader()
    /** 채점 제안의 방문자 한도(S3b) — 기본은 늘 받는다 */
    val gradingQuota = FakeGradingQuota()
    /** 채점 제안의 점유(S3b 고침 2 의 10) — 기본은 아무도 쥐고 있지 않다 */
    val gradingClaim = FakeGradingClaim()
    val studyService = StudyService(notes, progress, clock, logs.requestLog, newVisitorLimit, grader, gradingQuota, gradingClaim)

    /** 오늘의 복습(S4) — 같은 [studyService] 위의 `/api/review/…` */
    val mockMvc: MockMvc = MockMvcBuilders.standaloneSetup(StudyController(studyService, logs.requestLog), QuizController(quizService, logs.requestLog),
        ReviewController(studyService, logs.requestLog))
        .setControllerAdvice(GlobalErrorHandler(logs.requestLog)).build()

    val fake: FakeProgressRecords get() = records as FakeProgressRecords

    init {
        install(StudyFixture.allFiles())
    }

    override fun close() = logs.close()

    /** 판 [sha] 에 [files] 를 둔다(작업 트리와 판별 글 둘 다 — 앞의 글은 지운다) */
    fun install(files: Map<String, String>, sha: String = HEAD) {
        notes.head = sha
        notes.current.clear()
        files.forEach { (path, text) -> notes.history[sha to path] = text; notes.current[path] = text }
    }

    /** 지금 판에 [changes](경로 → 새 글, null 이면 지움)를 얹은 새 판 [sha] — 작업 트리와 지금 판의 표시도 옮긴다 */
    fun commit(sha: String, changes: Map<String, String?>) = notes.commit(sha, changes)

    // ── 부르기 ──────────────────────────────────────────

    fun perform(builder: MockHttpServletRequestBuilder): MockHttpServletResponse = mockMvc.perform(builder).andReturn().response

    private fun MockHttpServletRequestBuilder.withCookies(cookies: Array<out Cookie>) = apply { if (cookies.isNotEmpty()) cookie(*cookies) }

    fun topic(topic: String?, vararg cookies: Cookie): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.get("/api/study/topic").apply { if (topic != null) param("topic", topic) }.withCookies(cookies))

    /** 본문을 JSON 으로 — 값이 null 인 칸은 싣는다(칸이 없는 것과 가르려면 [rawPost]) */
    fun post(path: String, body: Map<String, Any?>, vararg cookies: Cookie): MockHttpServletResponse = rawPost(path, json.writeValueAsString(body), *cookies)

    fun rawPost(path: String, body: String, vararg cookies: Cookie): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.post(path).contentType(MediaType.APPLICATION_JSON).content(body.toByteArray(Charsets.UTF_8)).withCookies(cookies))

    fun predictionBody(sectionId: Any?, prediction: Any? = StudyFixture.PREDICTION, topic: Any? = StudyFixture.TOPIC,
                       predictionId: Any? = UUID.randomUUID().toString()): Map<String, Any?> =
        linkedMapOf("prediction_id" to predictionId, "topic" to topic, "section_id" to sectionId, "prediction" to prediction)

    /**
     * 지금 판(작업 트리)의 그 주제 정리 글에서 차례 [order] 의 절 id — 공개된 정리 글을 나눠 알 수 있다(잠긴 절을 겨냥하는 테스트도 이것으로).
     * 그 차례가 없으면 어느 절의 id 도 아닌 `deadbeef`
     */
    fun sectionIdAt(order: Int, topic: String = StudyFixture.TOPIC): String =
        notes.current["$topic/2-summary.md"]?.let { DocumentSections.of(it).getOrNull(order)?.id } ?: "deadbeef"

    fun contrastBody(sectionId: Any?, verdict: Any? = "DIFFERENT", explanation: Any? = StudyFixture.EXPLANATION, topic: Any? = StudyFixture.TOPIC,
                     contrastId: Any? = UUID.randomUUID().toString()): Map<String, Any?> =
        linkedMapOf("contrast_id" to contrastId, "topic" to topic, "section_id" to sectionId, "verdict" to verdict, "explanation" to explanation)

    fun predict(order: Int, vararg cookies: Cookie, prediction: String = StudyFixture.PREDICTION, topic: String = StudyFixture.TOPIC,
                predictionId: UUID = UUID.randomUUID()): MockHttpServletResponse =
        post("/api/study/predictions", predictionBody(sectionIdAt(order, topic), prediction, topic, predictionId.toString()), *cookies)

    fun contrast(sectionId: String, vararg cookies: Cookie, verdict: String = "DIFFERENT", explanation: String? = StudyFixture.EXPLANATION,
                 topic: String = StudyFixture.TOPIC, contrastId: UUID = UUID.randomUUID()): MockHttpServletResponse =
        post("/api/study/contrasts", contrastBody(sectionId, verdict, explanation, topic, contrastId.toString()), *cookies)

    // ── 준비 ────────────────────────────────────────────

    /** 이미 있는 방문자 — 그 쿠키(저장소에 바로 만든다) */
    fun knownVisitor(): Cookie {
        val token = "K".repeat(37) + "%06d".format(tokenCounter.incrementAndGet())
        records.createVisitor(VisitorToken.hash(token), TODAY, clock.instant())
        if (records is FakeProgressRecords) records.calls.clear()
        return Cookie(VISITOR_COOKIE, token)
    }

    /** [cookie] 의 익명 방문자가 로그인한 것 — 기록이 그대로 계정의 것이 된다. [owner] 가 거짓이면 승인된 가입자 */
    fun loggedIn(cookie: Cookie, owner: Boolean = true): Cookie = AccountLoginSupport.logIn(records, cookie, clock.instant(), owner)

    /** 그 절(차례)을 HTTP 로 예측하고 대조한다 — 대조는 같았다(SAME) · 둘 다 200 이어야 한다 */
    fun predictAndContrast(order: Int, cookie: Cookie, topic: String = StudyFixture.TOPIC) {
        val predicted = predict(order, cookie, topic = topic)
        assertEquals(200, predicted.status, "준비: 차례 $order 의 예측이 저장되지 않았다: ${text(predicted)}")
        val id = idAt(data(predicted), order)
        val contrasted = contrast(id, cookie, verdict = "SAME", explanation = null, topic = topic)
        assertEquals(200, contrasted.status, "준비: 차례 $order 의 대조가 저장되지 않았다: ${text(contrasted)}")
    }

    // ── 응답 읽기 ──────────────────────────────────────

    fun text(response: MockHttpServletResponse): String = response.getContentAsString(Charsets.UTF_8)

    @Suppress("UNCHECKED_CAST")
    fun body(response: MockHttpServletResponse): Map<String, Any?> = json.readValue(text(response), Map::class.java) as Map<String, Any?>

    /** 200 의 `data` — 200 이 아니면 그 응답을 실패로 보인다 */
    @Suppress("UNCHECKED_CAST")
    fun data(response: MockHttpServletResponse): Map<String, Any?> {
        assertEquals(200, response.status, "200 이 아니다: ${text(response)}")
        return body(response)["data"] as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    fun errorCode(response: MockHttpServletResponse): Any? = (body(response)["error"] as Map<String, Any?>?)?.get("code")

    @Suppress("UNCHECKED_CAST")
    fun sections(data: Map<String, Any?>): List<Map<String, Any?>> = data["sections"] as List<Map<String, Any?>>

    fun states(data: Map<String, Any?>): List<Any?> = sections(data).map { it["state"] }

    /** 차례 [order] 의 절 */
    fun sectionAt(data: Map<String, Any?>, order: Int): Map<String, Any?> =
        sections(data).single { (it["order"] as Number).toInt() == order }

    /** 차례 [order] 의 열린 절의 `id` */
    fun idAt(data: Map<String, Any?>, order: Int): String =
        sectionAt(data, order)["id"] as? String ?: error("차례 $order 의 절에 id 가 없다: ${sectionAt(data, order)}")

    /** 응답이 놓은 방문자 쿠키(없으면 null) */
    fun visitorCookieOf(response: MockHttpServletResponse): Cookie? =
        response.getHeaders("Set-Cookie").firstOrNull { it.startsWith("$VISITOR_COOKIE=") }
            ?.substringAfter("=")?.substringBefore(";")?.takeIf { it.isNotEmpty() }?.let { Cookie(VISITOR_COOKIE, it) }

    /**
     * 닫힌 절의 표지가 [raw](응답의 글 전체 · 로그 등)에 없다 — 차례 [closedOrders] 의 제목 표지 · 본문 표지.
     * [lockedOrders](PREDICT 가 아닌 닫힌 절)는 절 id 와 읽기 전 질문의 표지도 없다(PREDICT 에는 id · 읽기 전 질문이 실린다).
     * 그린 위장을 막는다: 표지가 원래 정리 글에 실제로 있는지 먼저 본다.
     */
    fun assertClosedHidden(raw: String, closedOrders: Collection<Int>, lockedOrders: Collection<Int> = closedOrders, what: String = "") {
        val sections = StudyFixture.sectionsOf()
        closedOrders.forEach { order ->
            val part = StudyFixture.PARTS[order]
            val marks = listOf(part.titleMark, part.bodyMark)
            marks.forEach { mark -> assertTrue(StudyFixture.SUMMARY.contains(mark), "준비: 정리 글에 $mark 가 없다") }
            marks.forEach { mark -> assertFalse(raw.contains(mark), "$what 닫힌 절(차례 $order)의 $mark 가 실렸다: ${raw.take(2_000)}") }
            if (order in lockedOrders) {
                assertFalse(raw.contains(sections[order].id), "$what 잠긴 절(차례 $order)의 id ${sections[order].id} 가 실렸다: ${raw.take(2_000)}")
            }
            if (order in lockedOrders && part.staged) {
                assertTrue(StudyFixture.STUDY.contains(part.preMark), "준비: 학습 콘텐츠에 ${part.preMark} 가 없다")
                assertFalse(raw.contains(part.preMark), "$what 잠긴 절(차례 $order)의 읽기 전 질문이 실렸다: ${raw.take(2_000)}")
            }
        }
    }
}
