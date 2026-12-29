package xyz.junproject.backend.learning.report

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.content.domain.DocumentSections
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.progress.AccountLoginSupport
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.AttemptSummary
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.GradedQuestionAttempts
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.Visitor
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.quiz.domain.QuizQuestion
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.quiz.usecase.NewVisitorLimit
import xyz.junproject.backend.study.FakeGrader
import xyz.junproject.backend.study.domain.TopicReports
import xyz.junproject.backend.study.FakeGradingClaim
import xyz.junproject.backend.study.FakeGradingQuota
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.usecase.StudyService
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/*
 * 주제를 끝낼 때의 보고(T6a) — 설계 study-note 저장소 `docs/cross-cutting/plans/2026-12-06/learning-path/t6a-report-design.md`(2판) 9절의 테스트가 함께 쓰는 자료.
 *
 * 보고는 관찰할 수 있는 것으로만 본다 — `GET /api/learning/reports` 의 응답 · 로그의 줄(엔진에서는 `topic_report` 의 줄).
 *
 * 가짜 기록 저장소([FakeProgressRecords])에 구현이 더할 것(이 테스트들이 기대는 계약 — 이름은 아래 그대로):
 *  - 보고를 메모리에 둔다 — 같은 (방문자 · 주제 · 종류 · 판)은 한 줄(UNIQUE), 목록은 `created_at` 내림차순 · 같으면 `report_id` 내림차순, limit · offset.
 *  - [FakeProgressRecords.failing] 에 `"insertTopicReport"` 가 들면 보고 넣기만 실패한다 — ①(잠금 안의 세션 넣기)은 던지지 않고 FAILED 를 돌려주고,
 *    ②(autocommit 넣기)도 FAILED 를 돌려준다. 학습 쓰기 · 다른 읽기는 그대로다.
 *  - [FakeProgressRecords.failingAll] 은 새 함수에도 듣는다(먼저 `call(이름)` 을 부른다).
 *  - `deleteVisitor` · `deleteVisitorsLastVisitedBefore` 가 그 방문자의 보고도 지운다(표의 CASCADE 처럼) — 테스트 사이의 정리가 이것에 기댄다.
 *  - `recordContrast` 의 고리(설계 2.3 ⑵)를 SAVED 로 넣은 직후 부른다.
 */

/** 보고 테스트의 주제 · 글 · 판 */
object ReportFixture {
    /** 단계 학습 콘텐츠가 없는 경로 퀴즈 주제(②) */
    const val PLAIN = "cs/os/81-tally-plain"
    /** 같은 꼴의 둘째 주제 */
    const val PLAIN_OTHER = "cs/os/82-tally-other"
    /** reading 주제 — 질문 글이 없다 */
    const val READING = "cs/os/83-tally-reading"
    /** 경로 밖의 퀴즈 주제(설정의 영역에 없다) */
    const val OUTSIDE = "cs/zz-tally-outside/01-outside"
    /** 판 H0 에는 학습 콘텐츠가 없고 H1 에 생기는 주제(T-I9b) */
    const val LATE_STUDY = "cs/os/84-tally-late-study"
    /** 경로 하나(cs/os) */
    const val PATH_ID = "cs/os"

    /** 학습자의 글에 심는 표지 — 보고의 어디에도 있으면 안 된다 */
    const val LEARNER_MARK = "LEARNER-SECRET-MARK"
    /** ② 주제의 질문 · 정답 글의 표지 */
    const val PLAIN_QUESTION_MARK = "QUESTION-PLAIN-MARK"
    const val PLAIN_ANSWER_MARK = "ANSWER-PLAIN-MARK"

    /** 글 저장소의 글에 있는 표지(학습 표본) — 보고에 있으면 안 된다 */
    val CONTENT_MARKS = listOf("-TITLE-MARK", "-BODY-MARK", "QUESTION-R", "ANSWER-R", "ELEMENT-Q", "HINT-Q", "REPHRASED-Q", "CONNECT-ONE-MARK", "PRE-",
        PLAIN_QUESTION_MARK, PLAIN_ANSWER_MARK)

    /** 설계 5.2 — ① `study_done` 의 metrics 칸 */
    val STUDY_DONE_KEYS = setOf("schema", "questions_total", "questions_correct", "first_try_correct", "sections", "questions", "connections",
        "started_at", "completed_at", "active_days")
    val STUDY_DONE_SECTION_KEYS = setOf("section_id", "verdict")
    val STUDY_DONE_QUESTION_KEYS = setOf("question", "section_id", "first_grade", "final_grade", "attempts", "hints", "gave_up")
    /** 설계 5.3 — ② `path_completed` 의 metrics 칸 */
    val PATH_COMPLETED_KEYS = setOf("schema", "questions_total", "first_try_correct", "questions", "started_at", "completed_at", "active_days")
    val PATH_COMPLETED_QUESTION_KEYS = setOf("question", "attempts", "graded", "first_grade", "wrong", "partial")

    fun questionsText(topic: String, count: Int, tag: String = ""): String =
        "# $topic — 질문\n\n## 질문\n\n" + (1..count).joinToString("\n") { number -> "$number. $PLAIN_QUESTION_MARK$tag $topic 의 질문 $number 은 무엇인가?" } + "\n"

    fun answersText(topic: String, count: Int): String =
        "# $topic — 정답\n\n## 정답\n\n" + (1..count).joinToString("\n\n") { number -> "### $number. 정답 $number\n\n$PLAIN_ANSWER_MARK $topic 의 정답 $number" } + "\n"

    /** 질문 · 정리 · 정답 세 파일(학습 콘텐츠 없음) */
    fun plainFiles(topic: String, count: Int, tag: String = ""): Map<String, String> = linkedMapOf(
        "$topic/1-question.md" to questionsText(topic, count, tag),
        "$topic/2-summary.md" to "# 요약\n\n$topic 의 정리\n",
        "$topic/3-answer.md" to answersText(topic, count),
    )

    /** 보고 테스트의 바탕 글 — 학습 표본 전부(학습 콘텐츠가 있는 · 없는 · 꼴이 어긋난 주제) + ② 주제 둘 + reading 주제 + 경로 밖 주제 */
    fun baseFiles(): Map<String, String> = RetrieveFixture.allFiles() + plainFiles(PLAIN, 2) + plainFiles(PLAIN_OTHER, 2) +
        mapOf("$READING/2-summary.md" to "# 읽기만 주제\n\n읽는 글\n") + plainFiles(OUTSIDE, 1)

    fun questionsOf(questionMarkdown: String, answerMarkdown: String): List<QuizQuestion> =
        (QuizSplitter.split(questionMarkdown, answerMarkdown) as QuizSplitResult.Split).questions

    /** 그 판의 그 주제 질문 */
    fun questionsAt(notes: FakeNoteSource, sha: String, topic: String): List<QuizQuestion> =
        questionsOf(notes.history.getValue(sha to "$topic/1-question.md"), notes.history.getValue(sha to "$topic/3-answer.md"))

    /** 설계 3.4 — ②의 판: 질문을 번호 차례로 `"<번호> <해시>\n"` 를 이은 UTF-8 의 sha256(소문자 16진 64자) */
    fun questionVersion(questions: List<QuizQuestion>): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(questions.sortedBy { it.number }.joinToString("") { "${it.number} ${it.hash}\n" }.toByteArray(Charsets.UTF_8)))

    /** 설계 2.4 — ①의 판(`studyVersion`) */
    fun studyVersion(summary: String, study: String): String = StudyFixture.studyVersion(summary, study)

    /** 넷째 질문(Q4)을 더한 질문 · 정답 글(T-I7d) */
    val QUESTIONS_WITH_Q4 = RetrieveFixture.QUESTIONS + "4. QUESTION-R4-MARK 넷째 질문은 무엇을 묻는가?\n"
    val ANSWERS_WITH_Q4 = RetrieveFixture.ANSWERS + "\n### 4. 넷째\n\nANSWER-R4-MARK 넷째 정답이다.\n"

    /**
     * 판 B 의 학습 콘텐츠 — [RetrieveFixture.study] 에 읽기만 절(READ, 차례 5)을 BRAVO 와 CHARLIE 사이의 네 단계 절로 더한다.
     * [readQuiz] 가 있으면(예 `Q4`) 그 절의 퀴즈로 두고 힌트 · 요소(둘) · 바꾼 질문을 더한다 — 그때는 질문 글도 [QUESTIONS_WITH_Q4] 여야 한다
     */
    fun studyWithStagedRead(topic: String = RetrieveFixture.TOPIC, readQuiz: String? = null): String {
        val read = StudyFixture.READ
        val charlie = StudyFixture.CHARLIE
        val readSection = "### ${read.title}\n- 읽기 전 질문: ${StudyFixture.preReadingOf(read)}\n" + (readQuiz?.let { "- 퀴즈: $it\n" } ?: "") + "\n"
        var text = RetrieveFixture.study(topic).replace("### ${charlie.title}\n", readSection + "### ${charlie.title}\n")
        if (readQuiz != null) {
            val number = readQuiz.drop(1).toInt()
            text = text.replace("\n## 정답의 요소", "\n### $readQuiz\n" + (1..3).joinToString("") { "$it. ${RetrieveFixture.hintText(number, it)}\n" } + "\n## 정답의 요소")
            text = text.replace("\n## 바꾼 질문", "\n### $readQuiz\n" + (1..2).joinToString("") { "- ${RetrieveFixture.elementText(number, it)}\n" } + "\n## 바꾼 질문")
            text = text.replace("\n## 통합", "\n### $readQuiz\n- REPHRASED-Q$number-MARK 바꾼 질문\n\n## 통합")
        }
        check(text.contains(read.title)) { "준비: 판 B 에 READ 절이 들지 않았다" }
        return text
    }

    /** 응답 글의 UUID 를 가린다 — 시도 · 연결 번호가 다른 두 방문자의 응답을 글자로 견줄 때 */
    private val UUID_FORM = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    fun maskIds(text: String): String = UUID_FORM.replace(text, "<id>")

    fun freshSha(): String = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(40)
}

/**
 * 기록 저장소를 감싸 시도 읽기의 앞 · 뒤에 고리를 건다 — 나머지(구현이 더할 보고의 함수 포함)는 [inner] 그대로(위임).
 * ②의 채우기가 3.3 의 7번에서 그 주제의 보이는 시도를 읽는(`attemptsOfTopic`) 앞 · 뒤에 일을 끼운다.
 */
class ReportProbeRecords(val inner: ProgressRecords) : ProgressRecords by inner {
    /** 접은 기록(후보를 고르는 읽기)을 읽은 직후 — 방문자 */
    @Volatile var afterFoldedRead: ((Long) -> Unit)? = null
    /** 그 주제의 시도를 읽기 직전 — (방문자, 주제) */
    @Volatile var beforeTopicRead: ((Long, String) -> Unit)? = null
    /** 그 주제의 시도를 읽은 직후 — (방문자, 주제) */
    @Volatile var afterTopicRead: ((Long, String) -> Unit)? = null

    override fun gradedQuestionAttemptsOf(visitorId: Long, limit: Int): List<GradedQuestionAttempts> {
        val read = inner.gradedQuestionAttemptsOf(visitorId, limit)
        afterFoldedRead?.invoke(visitorId)
        return read
    }

    override fun attemptsOfTopic(visitorId: Long, topicPath: String): List<AttemptSummary> {
        beforeTopicRead?.invoke(visitorId, topicPath)
        val read = inner.attemptsOfTopic(visitorId, topicPath)
        afterTopicRead?.invoke(visitorId, topicPath)
        return read
    }
}

/**
 * 한 테스트 클래스의 가짜들 — 실제 앱의 문맥(@SpringBootTest)에 @Primary 로 넣는다(가짜 글 저장소 · 가짜 기록 · 시계 · 로그 · 채점 제안의 가짜 Claude).
 * 학습 경로 · 보고 조회는 앱의 조립(LearningConfiguration)이 만든 그대로 쓴다.
 */
class ReportWorld(start: Instant = NOW) {
    companion object {
        /** 한국 시각 2026-12-23 10:00 */
        val NOW: Instant = Instant.parse("2026-12-23T01:00:00Z")
        const val VISITOR_COOKIE = "study_visitor"
    }

    val notes = FakeNoteSource()
    val fake = FakeProgressRecords()
    val records = ReportProbeRecords(fake)
    val clock = MutableClock(start)
    // 처음 쓰일 때 만든다 — Spring 이 logback 을 다시 설정하면 그 전에 붙인 appender 가 떨어진다.
    val logs by lazy { LogCapture() }
    val grader = FakeGrader()
    val gradingQuota = FakeGradingQuota()
    val gradingClaim = FakeGradingClaim()
    val progress by lazy { StudyProgressService(records, clock, logs.requestLog, accountSessions = AccountLoginSupport.SESSIONS) }
    private val tokenCounter = AtomicInteger()

    /** 문맥이 만든 단계 학습 서비스 — 보고 계산을 바꾸는 시험(T-I3c ①)이 쓴다 */
    lateinit var study: StudyService

    fun studyService(newVisitorLimit: NewVisitorLimit) =
        StudyService(notes, progress, clock, logs.requestLog, newVisitorLimit, grader, gradingQuota, gradingClaim).also { study = it }

    /** 테스트 사이의 정리 — 스위치 · 고리를 풀고 방문자를 모두 지운다(그 기록 · 보고도 함께) · 시계를 되돌린다 */
    fun reset(start: Instant = NOW) {
        fake.failing.clear()
        fake.failingAll = false
        fake.reportInsertThrows = false
        fake.sessionReportInsertFailsStorage = false
        if (::study.isInitialized) study.studyDoneMetrics = TopicReports::studyDoneMetrics
        records.afterFoldedRead = null
        records.beforeTopicRead = null
        records.afterTopicRead = null
        fake.visitorsByHash.values.map { it.id }.forEach(::deleteRecordsOf)
        fake.calls.clear()
        notes.failingPaths.clear()
        notes.failingAt.clear()
        notes.currentHeadFails = false
        clock.instant = start
    }

    /** "내 기록 지우기"가 하는 것 — 로그인한 사람이면 계정의 기록과 세션을, 아니면 방문자를 지운다 */
    fun deleteRecordsOf(visitorId: Long) {
        val hash = fake.visitorsByHash.entries.first { it.value.id == visitorId }.key
        if (hash.startsWith("account:")) fake.deleteAccountRecords(hash.removePrefix("account:").toLong()) else fake.deleteVisitor(visitorId)
    }

    /** 새 판 [sha] 에 [files] 를 둔다(작업 트리 · 판별 글 · 지금 판) 그리고 트리를 그 판으로 다시 만든다 */
    fun install(treeService: TreeService, files: Map<String, String>, sha: String = ReportFixture.freshSha()): String {
        notes.head = sha
        notes.current.clear()
        files.forEach { (path, text) -> notes.history[sha to path] = text; notes.current[path] = text }
        treeService.rebuild("tally-test", sha)
        return sha
    }

    /** 지금 판에 [changes] 를 얹은 새 판 — 트리도 그 판으로 */
    fun commit(treeService: TreeService, changes: Map<String, String?>, sha: String = ReportFixture.freshSha()): String {
        notes.commit(sha, changes)
        treeService.rebuild("tally-test", sha)
        return sha
    }

    fun today(): LocalDate = xyz.junproject.backend.progress.domain.ReviewSchedule.dateOf(clock.instant())

    /** 이미 있는 방문자 — 쿠키와 줄(저장소에 바로 만든다) */
    fun knownVisitor(): Pair<Cookie, Visitor> {
        val token = "R".repeat(37) + "%06d".format(tokenCounter.incrementAndGet())
        val visitor = fake.createVisitor(VisitorToken.hash(token), today(), clock.instant())
        return Cookie(VISITOR_COOKIE, token) to visitor
    }

    /** [cookie] 의 익명 방문자가 로그인한 것 — 기록이 그대로 계정의 것이 된다. [owner] 가 거짓이면 승인된 가입자 */
    fun loggedIn(cookie: Cookie, owner: Boolean = true): Cookie = AccountLoginSupport.logIn(fake, cookie, clock.instant(), owner)

    /** 방문자 표지(설계 6절 — 토큰 해시의 앞 6자) */
    fun visitorLabelOf(cookie: Cookie): String = VisitorToken.hash(cookie.value).take(StudyProgressService.VISITOR_LABEL_CHARS)

    /**
     * 위키의 시도 한 줄을 기록에 바로 심는다 — 지금 판([sha] 기본 = 지금 판)의 그 번호 질문 해시로, 채점이 있으면 [gradedAt](기본 낸 시각 1분 뒤).
     * 설계 9절: ②의 시각은 API 로 만들지 않고 픽스처가 정한 낸 시각으로 심는다
     */
    fun seedAttempt(
        visitor: Visitor, topic: String, number: Int, submittedAt: Instant, grade: Grade?,
        sha: String = notes.head, answer: String = "${ReportFixture.LEARNER_MARK} 위키 답 $topic $number",
        gradedAt: Instant = submittedAt.plusSeconds(60), attemptId: UUID = UUID.randomUUID(),
    ): UUID {
        val hash = ReportFixture.questionsAt(notes, sha, topic).single { it.number == number }.hash
        fake.put(visitor.id, AnswerSubmission(attemptId, topic, number, answer, sha, hash), submittedAt)
        if (grade != null) fake.putGrade(attemptId, grade, gradedAt)
        return attemptId
    }

    /** 그 주제의 지금 판 질문을 모두 맞음으로 심는다 — [at] 부터 1분 간격 */
    fun seedCompleted(visitor: Visitor, topic: String, at: Instant) {
        ReportFixture.questionsAt(notes, notes.head, topic).forEachIndexed { index, question ->
            seedAttempt(visitor, topic, question.number, at.plusSeconds(60L * index), Grade.CORRECT)
        }
    }

    /** 지금 판의 그 주제 정리 글에서 차례 [order] 의 절 id */
    fun sectionIdAt(topic: String, order: Int): String =
        DocumentSections.of(notes.history.getValue(notes.head to "$topic/2-summary.md"))[order].id

    /** 로그의 지금 길이 — [linesSince] 로 그 뒤의 줄만 본다 */
    fun logMark(): Int = logs.lines.size
    fun linesSince(mark: Int): List<String> = logs.lines.drop(mark)
}

/** HTTP 로 부르는 도우미 — 실제 앱 문맥의 MockMvc 위에서 */
class ReportClient(private val mockMvc: MockMvc, private val world: ReportWorld) {
    val json: JsonMapper = JsonMapper.builder().build()

    fun perform(builder: MockHttpServletRequestBuilder): MockHttpServletResponse = mockMvc.perform(builder).andReturn().response

    private fun MockHttpServletRequestBuilder.withCookie(cookie: Cookie?) = apply { if (cookie != null) cookie(cookie) }

    fun get(path: String, cookie: Cookie?, vararg params: Pair<String, String>): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.get(path).apply { params.forEach { (name, value) -> param(name, value) } }.withCookie(cookie))

    fun post(path: String, body: Map<String, Any?>, cookie: Cookie?): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.post(path).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(body).toByteArray(Charsets.UTF_8)).withCookie(cookie))

    fun text(response: MockHttpServletResponse): String = response.getContentAsString(Charsets.UTF_8)

    @Suppress("UNCHECKED_CAST")
    fun body(response: MockHttpServletResponse): Map<String, Any?> = json.readValue(text(response), Map::class.java) as Map<String, Any?>

    /** 200 · success 의 data */
    @Suppress("UNCHECKED_CAST")
    fun data(response: MockHttpServletResponse, what: String = ""): Map<String, Any?> {
        assertEquals(200, response.status, "$what 200 이 아니다: ${text(response)}")
        val body = body(response)
        assertEquals(true, body["success"], "$what ${text(response)}")
        return body["data"] as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    fun errorCode(response: MockHttpServletResponse): Any? = (body(response)["error"] as Map<String, Any?>?)?.get("code")

    // ── 보고 조회(설계 7절) ──────────────────────────────

    fun reports(cookie: Cookie?, vararg params: Pair<String, String>): MockHttpServletResponse = get("/api/learning/reports", cookie, *params)

    @Suppress("UNCHECKED_CAST")
    fun reportsOf(data: Map<String, Any?>): List<Map<String, Any?>> = data["reports"] as List<Map<String, Any?>>

    /** 그 방문자의 보고 전부(한 쪽 50 — 이 테스트들의 보고는 그보다 적다) */
    fun reportList(cookie: Cookie): List<Map<String, Any?>> {
        val data = data(reports(cookie, "limit" to "50"), "보고 조회")
        assertEquals(null, data["next_offset"], "준비: 보고가 한 쪽에 다 들지 않았다")
        return reportsOf(data)
    }

    fun studyDone(cookie: Cookie): List<Map<String, Any?>> = reportList(cookie).filter { it["kind"] == "study_done" }
    fun pathCompleted(cookie: Cookie): List<Map<String, Any?>> = reportList(cookie).filter { it["kind"] == "path_completed" }

    @Suppress("UNCHECKED_CAST")
    fun metricsOf(report: Map<String, Any?>): Map<String, Any?> = report["metrics"] as Map<String, Any?>

    // ── 기존 조회 ────────────────────────────────────────

    fun paths(cookie: Cookie?) = get("/api/learning/paths", cookie)
    fun path(cookie: Cookie?, id: String = ReportFixture.PATH_ID) = get("/api/learning/path", cookie, "id" to id)
    fun history(cookie: Cookie?, days: Int = 7) = get("/api/learning/history", cookie, "days" to days.toString())
    fun reviewToday(cookie: Cookie?) = get("/api/review/today", cookie)
    fun studyTopic(cookie: Cookie?, topic: String) = get("/api/study/topic", cookie, "topic" to topic)
    fun myRecords(cookie: Cookie?) = get("/api/quiz/my-records", cookie)

    @Suppress("UNCHECKED_CAST")
    fun topicStateOnPath(cookie: Cookie, topic: String): Any? =
        (data(path(cookie), "경로")["topics"] as List<Map<String, Any?>>).single { it["topic"] == topic }["state"]

    @Suppress("UNCHECKED_CAST")
    fun integrationState(cookie: Cookie, topic: String): Any? = (data(studyTopic(cookie, topic), "주제")["integration"] as Map<String, Any?>)["state"]

    // ── 단계 학습의 쓰기(설계 2.2 의 표 — 실제 API) ─────────

    fun predict(topic: String, order: Int, cookie: Cookie, prediction: String = "${ReportFixture.LEARNER_MARK} 예측 — 둘로 나눠 한쪽만 기계를 만지게 하겠다"):
        MockHttpServletResponse = post("/api/study/predictions", linkedMapOf("prediction_id" to UUID.randomUUID().toString(), "topic" to topic,
            "section_id" to world.sectionIdAt(topic, order), "prediction" to prediction), cookie)

    /** 대조 — 설명은 "달랐다"(DIFFERENT)에만 싣는다(나머지 갈래는 설명이 있으면 422) */
    fun contrast(topic: String, order: Int, cookie: Cookie, verdict: String = "SAME",
                 explanation: String? = if (verdict == "DIFFERENT") "${ReportFixture.LEARNER_MARK} 대조의 설명 — 전환의 비용을 몰랐다" else null): MockHttpServletResponse =
        post("/api/study/contrasts", linkedMapOf("contrast_id" to UUID.randomUUID().toString(), "topic" to topic,
            "section_id" to world.sectionIdAt(topic, order), "verdict" to verdict, "explanation" to explanation), cookie)

    fun hint(topic: String, question: String, draft: String, cookie: Cookie): MockHttpServletResponse =
        post("/api/study/hints", linkedMapOf("hint_id" to UUID.randomUUID().toString(), "topic" to topic, "question" to question, "draft" to draft), cookie)

    fun answer(topic: String, question: String, cookie: Cookie, attemptId: UUID = UUID.randomUUID(),
               answer: String = "${ReportFixture.LEARNER_MARK} 학습 답 — 둘로 나눠 지키고 한쪽만 기계를 만진다"): MockHttpServletResponse =
        post("/api/study/answers", linkedMapOf("attempt_id" to attemptId.toString(), "topic" to topic, "question" to question, "answer" to answer), cookie)

    fun giveUp(topic: String, question: String, cookie: Cookie, attemptId: UUID = UUID.randomUUID()): MockHttpServletResponse =
        post("/api/study/answers", linkedMapOf("attempt_id" to attemptId.toString(), "topic" to topic, "question" to question, "give_up" to true), cookie)

    fun confirm(attemptId: UUID, elements: List<Boolean>, cookie: Cookie): MockHttpServletResponse =
        post("/api/study/confirmations", linkedMapOf("attempt_id" to attemptId.toString(), "elements" to elements), cookie)

    fun connect(topic: String, cookie: Cookie, text: String = "${ReportFixture.LEARNER_MARK} 연결 쓰기 — 두 모드와 인터럽트는 전환으로 이어진다"):
        MockHttpServletResponse = post("/api/study/connections",
            linkedMapOf("connection_id" to UUID.randomUUID().toString(), "topic" to topic, "texts" to listOf(text)), cookie)

    fun suggest(attemptId: UUID, cookie: Cookie): MockHttpServletResponse =
        post("/api/study/suggestions", linkedMapOf("attempt_id" to attemptId.toString()), cookie)

    fun markReading(topic: String, cookie: Cookie): MockHttpServletResponse =
        post("/api/learning/reading", linkedMapOf("topic" to topic, "read" to true), cookie)

    fun quizAnswer(topic: String, number: Int, cookie: Cookie, attemptId: UUID = UUID.randomUUID()): MockHttpServletResponse {
        val hash = ReportFixture.questionsAt(world.notes, world.notes.head, topic).single { it.number == number }.hash
        return post("/api/quiz/answers", linkedMapOf("attempt_id" to attemptId.toString(), "topic" to topic, "question_number" to number,
            "answer" to "${ReportFixture.LEARNER_MARK} 위키 답 $number", "content_sha" to world.notes.head, "question_hash" to hash), cookie)
    }

    fun quizGrade(attemptId: UUID, grade: String, cookie: Cookie): MockHttpServletResponse =
        post("/api/quiz/grades", linkedMapOf("attempt_id" to attemptId.toString(), "grade" to grade), cookie)

    // ── 흐름 ─────────────────────────────────────────────

    fun ok(response: MockHttpServletResponse, what: String): MockHttpServletResponse {
        assertEquals(200, response.status, "준비: $what: ${text(response)}")
        return response
    }

    fun predictAndContrast(topic: String, order: Int, cookie: Cookie, verdict: String = "SAME") {
        ok(predict(topic, order, cookie), "차례 $order 의 예측")
        ok(contrast(topic, order, cookie, verdict = verdict), "차례 $order 의 대조")
    }

    /** 그 질문을 첫 답 · 요소 [elementCount] 개 모두 있음으로 확정 — 확정의 응답 */
    fun pass(topic: String, question: String, elementCount: Int, cookie: Cookie, attemptId: UUID = UUID.randomUUID()): MockHttpServletResponse {
        ok(answer(topic, question, cookie, attemptId), "$question 의 답")
        return ok(confirm(attemptId, List(elementCount) { true }, cookie), "$question 의 확정")
    }

    /** [RetrieveFixture.TOPIC] 꼴의 주제에서 통합 퀴즈(Q3 가 ANSWER)까지 — ALPHA(Q1) · BRAVO · CHARLIE(Q2) · 연결 쓰기 */
    fun reachIntegrationQuiz(topic: String, cookie: Cookie) {
        predictAndContrast(topic, RetrieveFixture.ALPHA.order, cookie)
        pass(topic, "Q1", RetrieveFixture.ELEMENT_COUNTS.getValue(1), cookie)
        predictAndContrast(topic, RetrieveFixture.BRAVO.order, cookie)
        predictAndContrast(topic, RetrieveFixture.CHARLIE.order, cookie)
        pass(topic, "Q2", RetrieveFixture.ELEMENT_COUNTS.getValue(2), cookie)
        ok(connect(topic, cookie), "연결 쓰기")
    }

    /** 통합까지 끝낸다 — 마지막 확정의 시도 번호를 돌려준다 */
    fun finish(topic: String, cookie: Cookie, lastAttempt: UUID = UUID.randomUUID()): UUID {
        reachIntegrationQuiz(topic, cookie)
        pass(topic, "Q3", RetrieveFixture.ELEMENT_COUNTS.getValue(3), cookie, lastAttempt)
        assertEquals("DONE", integrationState(cookie, topic), "준비: 통합이 DONE 이 아니다")
        return lastAttempt
    }

    /** 응답 글 전체에 [marks] 가 하나도 없다 */
    fun assertNoMarks(raw: String, marks: Collection<String>, what: String) {
        marks.forEach { mark -> assertTrue(!raw.contains(mark), "$what 에 표지 $mark 가 있다: ${raw.take(2_000)}") }
    }
}
