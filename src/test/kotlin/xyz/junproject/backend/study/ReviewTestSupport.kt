package xyz.junproject.backend.study

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * 오늘의 복습(S4)의 테스트 자료 — 명세 "조각 4 의 계약"과 "조각 4 의 계약 — 고침 1"(고침 1 이 이긴다 · study-note 저장소
 * `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md`).
 *
 * 주제 둘:
 * - [STAGED_TOPIC]: 학습 콘텐츠가 있는 주제(elements 모드) — 정리 글 · 질문 · 정답 글은 S3b 의 표본([RetrieveFixture])과 같고, 바꾼 질문만 다르다:
 *   Q1 = 바꾼 질문 둘(둘 다 ` — 답:` 이 있다) · Q2 = 하나(답 없음) · Q3 = 하나(답 있음).
 * - [PLAIN_TOPIC]: 학습 콘텐츠가 없는 주제(self 모드) — 질문 [PLAIN_QUESTION_COUNT] 개(상한 20 을 넘는 복습일 질문을 만든다).
 * 보이면 안 되는 것마다 표지: 바꾼 질문의 답 `VARIANT-ANSWER-Q<n>-<A|B>-MARK` · self 의 정답 글 `PLAIN-ANSWER-<n>-MARK` ·
 * S3b 의 요소 `ELEMENT-Q<n>-<k>-MARK` · 정답 글 `ANSWER-R<n>-MARK`.
 */
object ReviewFixture {
    const val STAGED_TOPIC = "cs/os/81-review-staged"
    const val PLAIN_TOPIC = "cs/os/80-review-plain"
    const val PLAIN_QUESTION_COUNT = 24
    const val CAP = 20

    const val VARIANT_Q1_A = "VARIANT-Q1-A-MARK 페이지 크기가 8KB 라면 두 모드는 왜 나뉘는가?"
    const val VARIANT_Q1_B = "VARIANT-Q1-B-MARK 장치가 셋이라면 두 모드는 왜 나뉘는가?"
    const val VARIANT_ANSWER_Q1_A = "VARIANT-ANSWER-Q1-A-MARK 여전히 둘로 나눠 지킨다"
    const val VARIANT_ANSWER_Q1_B = "VARIANT-ANSWER-Q1-B-MARK 장치 수와 무관하게 나눈다"
    const val VARIANT_Q2_A = "REPHRASED-Q2-MARK 바꾼 질문"
    const val VARIANT_Q3_A = "VARIANT-Q3-A-MARK 타이머가 없다면 두 모드와 인터럽트는 어떻게 이어지는가?"
    const val VARIANT_ANSWER_Q3_A = "VARIANT-ANSWER-Q3-A-MARK 장치 인터럽트가 모드를 바꾼다"

    /** 답 전에 응답에 없어야 하는 바꾼 질문의 답 표지 */
    val VARIANT_ANSWER_MARKS = listOf("VARIANT-ANSWER-Q1-A-MARK", "VARIANT-ANSWER-Q1-B-MARK", "VARIANT-ANSWER-Q3-A-MARK")

    /** 학습 콘텐츠 — S3b 표본의 `## 바꾼 질문` 만 바꾼다([q1Elements] 는 Q1 의 요소 수 — 판의 변화) */
    fun stagedStudy(q1Elements: Int = RetrieveFixture.ELEMENT_COUNTS.getValue(1)): String = RetrieveFixture.study(STAGED_TOPIC, q1Elements = q1Elements)
        .replace("### Q1\n- REPHRASED-Q1-MARK 바꾼 질문\n",
            "### Q1\n- $VARIANT_Q1_A — 답: $VARIANT_ANSWER_Q1_A\n- $VARIANT_Q1_B — 답: $VARIANT_ANSWER_Q1_B\n")
        .replace("### Q3\n- REPHRASED-Q3-MARK 바꾼 질문\n", "### Q3\n- $VARIANT_Q3_A — 답: $VARIANT_ANSWER_Q3_A\n")
        .also { check(it.contains(VARIANT_ANSWER_Q1_B) && it.contains(VARIANT_ANSWER_Q3_A)) { "표본의 바꾼 질문을 바꾸지 못했다" } }

    val STAGED_STUDY: String = stagedStudy()

    fun plainQuestionText(number: Int) = "$number. PLAIN-Q$number-MARK 질문 $number 의 글"
    fun plainAnswerText(number: Int) = "PLAIN-ANSWER-$number-MARK 질문 $number 의 정답 글이다."

    val PLAIN_QUESTIONS = "# 복습 표본 — 질문\n\n## 질문\n\n" + (1..PLAIN_QUESTION_COUNT).joinToString("") { plainQuestionText(it) + "\n" }
    val PLAIN_ANSWERS = "## 정답\n\n" + (1..PLAIN_QUESTION_COUNT).joinToString("\n") { "### $it. 정답 $it\n\n${plainAnswerText(it)}\n" }

    fun files(): Map<String, String> = RetrieveFixture.files(STAGED_TOPIC, STAGED_STUDY) + mapOf(
        "$PLAIN_TOPIC/1-question.md" to PLAIN_QUESTIONS, "$PLAIN_TOPIC/3-answer.md" to PLAIN_ANSWERS)

    fun allFiles(): Map<String, String> = RetrieveFixture.allFiles() + files()

    private fun splitOf(topic: String): QuizSplitResult.Split = when (topic) {
        PLAIN_TOPIC -> QuizSplitter.split(PLAIN_QUESTIONS, PLAIN_ANSWERS)
        StudyFixture.TOPIC, StudyFixture.SECOND_TOPIC, StudyFixture.PLAIN_TOPIC, StudyFixture.MALFORMED_TOPIC ->
            QuizSplitter.split(StudyFixture.QUESTIONS, StudyFixture.ANSWERS)
        else -> QuizSplitter.split(RetrieveFixture.QUESTIONS, RetrieveFixture.ANSWERS)
    } as QuizSplitResult.Split

    /** 지금 판의 그 질문의 해시(퀴즈 API 와 같은 값) */
    fun hashOf(topic: String, number: Int): String = splitOf(topic).questions.single { it.number == number }.hash

    /** 지금 판의 그 질문의 글(`<번호>. …` — 퀴즈 API 의 질문 글) */
    fun questionTextOf(topic: String, number: Int): String = splitOf(topic).questions.single { it.number == number }.text

    /** 정답 글(`3-answer.md` 의 그 질문 — 제목 아래의 글) */
    fun answerTextOf(topic: String, number: Int): String = checkNotNull(splitOf(topic).answerOf(number)).text

    /** 한국 날짜 하루 전 · 뒤의 같은 시각 */
    fun daysFrom(instant: Instant, days: Long): Instant = instant.plus(Duration.ofDays(days))

    /** 한국 날짜 2026-12-[day] 10:00 */
    fun december(day: Int): Instant = Instant.parse("2026-12-%02dT01:00:00Z".format(day))

    /** 한국 날짜 2026-11-[day] 10:00 */
    fun november(day: Int): Instant = Instant.parse("2026-11-%02dT01:00:00Z".format(day))

    /** 답 전에 응답에 없어야 하는 것(그 질문 하나) — 요소 · 정답 글 · 바꾼 질문의 답 */
    fun hiddenBeforeAnswer(topic: String, number: Int): List<String> = when (topic) {
        PLAIN_TOPIC -> listOf("PLAIN-ANSWER-$number-MARK")
        else -> (1..RetrieveFixture.ELEMENT_COUNTS.getValue(number)).map { "ELEMENT-Q$number-$it-MARK" } + "ANSWER-R$number-MARK" +
            VARIANT_ANSWER_MARKS.filter { it.startsWith("VARIANT-ANSWER-Q$number-") }
    }
}

// ── 준비 ─────────────────────────────────────────────

fun StudyTestBed.installReview() = install(StudyFixture.allFiles() + ReviewFixture.allFiles())

fun StudyTestBed.visitorIdOf(cookie: Cookie): Long {
    val hash = VisitorToken.hash(cookie.value)
    return checkNotNull(records.findVisitor(hash) ?: records.findSessionVisitor(hash, clock.instant())?.visitor) { "준비: 모르는 방문자" }.id
}

/**
 * 위키 퀴즈의 시도 하나를 저장소에 바로 넣는다(그때의 시각 [at] · 채점 [grade] — null 이면 채점하지 않은 시도). 시도 번호를 돌려준다.
 * 저장소의 포트([xyz.junproject.backend.progress.usecase.ProgressRecords])만 써서 가짜와 실제 저장소(엔진) 모두에서 같다
 */
fun StudyTestBed.seedAttempt(cookie: Cookie, topic: String, number: Int, at: Instant, grade: Grade?,
                             attemptId: UUID = UUID.randomUUID(), questionHash: String = ReviewFixture.hashOf(topic, number)): UUID {
    val visitorId = visitorIdOf(cookie)
    val stored = records.recordAttempt(visitorId, AnswerSubmission(attemptId, topic, number, "심어 둔 답 $number", notes.head, questionHash), at)
    checkNotNull(stored) { "준비: 시도를 넣지 못했다" }
    if (grade != null) checkNotNull(records.recordGrade(visitorId, attemptId, grade, at)) { "준비: 채점을 넣지 못했다" }
    return attemptId
}

/** 어제 맞힌 첫 시도 — 1일 단계 · 오늘이 복습일 */
fun StudyTestBed.dueToday(cookie: Cookie, topic: String, number: Int) {
    seedAttempt(cookie, topic, number, ReviewFixture.daysFrom(clock.instant(), -1), Grade.CORRECT)
}

/** 맞힌 날들의 차례(같은 질문) */
fun StudyTestBed.seedCorrectOn(cookie: Cookie, topic: String, number: Int, days: List<Instant>) =
    days.forEach { seedAttempt(cookie, topic, number, it, Grade.CORRECT) }

// ── 부르기 ───────────────────────────────────────────

fun StudyTestBed.reviewToday(cookie: Cookie?): MockHttpServletResponse =
    perform(MockMvcRequestBuilders.get("/api/review/today").apply { if (cookie != null) cookie(cookie) })

/** 오늘 목록의 `data`(200 이어야 한다) */
fun StudyTestBed.todayData(cookie: Cookie?): Map<String, Any?> = data(reviewToday(cookie))

@Suppress("UNCHECKED_CAST")
fun reviewItems(data: Map<String, Any?>): List<Map<String, Any?>> = data["items"] as? List<Map<String, Any?>> ?: error("items 가 없다: ${data.keys}")

/** 오늘 목록의 그 질문(`Q<n>`) */
fun reviewItem(data: Map<String, Any?>, topic: String, question: String): Map<String, Any?> =
    reviewItems(data).singleOrNull { it["topic"] == topic && it["question"] == question } ?: error("오늘 목록에 $topic $question 이 없다: ${reviewItems(data)}")

fun hasReviewItem(data: Map<String, Any?>, topic: String, question: String): Boolean =
    reviewItems(data).any { it["topic"] == topic && it["question"] == question }

/** 답의 몸 — 기본값은 오늘 목록의 그 항목 그대로(주제 · 질문 · 해시 · variant) */
fun reviewAnswerBody(item: Map<String, Any?>, attemptId: UUID, answer: String?, variant: Any? = item["variant"],
                     questionHash: Any? = item["question_hash"]): Map<String, Any?> = linkedMapOf(
    "attempt_id" to attemptId.toString(), "topic" to item["topic"], "question" to item["question"], "question_hash" to questionHash,
    "variant" to variant, "answer" to answer)

fun StudyTestBed.reviewAnswer(body: Map<String, Any?>, cookie: Cookie?): MockHttpServletResponse =
    post("/api/review/answers", body, *listOfNotNull(cookie).toTypedArray())

/** 오늘 목록의 그 항목에 답한다 */
fun StudyTestBed.answerItem(item: Map<String, Any?>, cookie: Cookie?, answer: String = RetrieveFixture.ANSWER_TEXT,
                            attemptId: UUID = UUID.randomUUID()): MockHttpServletResponse =
    reviewAnswer(reviewAnswerBody(item, attemptId, answer), cookie)

fun StudyTestBed.reviewGiveUp(item: Map<String, Any?>, cookie: Cookie?, attemptId: UUID = UUID.randomUUID()): MockHttpServletResponse =
    post("/api/review/give-ups", linkedMapOf("attempt_id" to attemptId.toString(), "topic" to item["topic"], "question" to item["question"],
        "question_hash" to item["question_hash"], "variant" to item["variant"]), *listOfNotNull(cookie).toTypedArray())

fun StudyTestBed.reviewSuggest(attemptId: UUID, cookie: Cookie?): MockHttpServletResponse =
    post("/api/review/suggestions", linkedMapOf("attempt_id" to attemptId.toString()), *listOfNotNull(cookie).toTypedArray())

fun StudyTestBed.reviewConfirm(attemptId: UUID, elements: List<Boolean>, cookie: Cookie?): MockHttpServletResponse =
    post("/api/review/confirmations", linkedMapOf("attempt_id" to attemptId.toString(), "elements" to elements), *listOfNotNull(cookie).toTypedArray())

fun StudyTestBed.reviewGrade(attemptId: UUID, grade: String, cookie: Cookie?): MockHttpServletResponse =
    post("/api/review/grades", linkedMapOf("attempt_id" to attemptId.toString(), "grade" to grade), *listOfNotNull(cookie).toTypedArray())

/** 오늘 목록에서 그 질문을 찾아 답하고 끝까지 간다 — elements 는 모두 있음으로 확정 · self 는 [selfGrade] 로 채점. 시도 번호 */
fun StudyTestBed.finishReview(cookie: Cookie, topic: String, question: String, selfGrade: String = "CORRECT", present: Boolean = true): UUID {
    val item = reviewItem(todayData(cookie), topic, question)
    val attemptId = UUID.randomUUID()
    val answered = answerItem(item, cookie, attemptId = attemptId)
    assertEquals(200, answered.status, "준비: $topic $question 의 복습 답: ${text(answered)}")
    val finished = if (item["mode"] == "elements") {
        reviewConfirm(attemptId, List(RetrieveFixture.ELEMENT_COUNTS.getValue(question.drop(1).toInt())) { present }, cookie)
    } else {
        reviewGrade(attemptId, selfGrade, cookie)
    }
    assertEquals(200, finished.status, "준비: $topic $question 의 복습 채점: ${text(finished)}")
    return attemptId
}

/** 위키 퀴즈의 질문 상태(`GET /api/quiz/questions` 의 그 질문의 `status`) */
@Suppress("UNCHECKED_CAST")
fun StudyTestBed.wikiStatus(cookie: Cookie, topic: String, number: Int): Map<String, Any?>? {
    val data = data(perform(MockMvcRequestBuilders.get("/api/quiz/questions").param("topic", topic).cookie(cookie)))
    return (data["questions"] as List<Map<String, Any?>>).single { (it["number"] as Number).toInt() == number }["status"] as Map<String, Any?>?
}

/** 위키의 다시 보기(`GET /api/quiz/answers`) — 지금 질문의 내 시도들의 번호 */
@Suppress("UNCHECKED_CAST")
fun StudyTestBed.wikiAttemptIds(cookie: Cookie, topic: String, number: Int): List<String> {
    val data = data(perform(MockMvcRequestBuilders.get("/api/quiz/answers").param("topic", topic).param("number", number.toString()).cookie(cookie)))
    return (data["attempts"] as List<Map<String, Any?>>).map { it["attempt_id"] as String }
}

/** 응답 글에 [marks] 가 하나도 없다 — 표지가 표본에 실제로 있는지 먼저 본다(그린 위장 막기) */
fun assertNoMarks(raw: String, marks: Collection<String>, what: String) {
    val sources = ReviewFixture.STAGED_STUDY + RetrieveFixture.ANSWERS + ReviewFixture.PLAIN_ANSWERS
    marks.forEach { mark ->
        assertTrue(sources.contains(mark), "준비: 표본에 $mark 가 없다")
        assertFalse(raw.contains(mark), "($what) 보이면 안 되는 $mark 가 실렸다: ${raw.take(1_500)}")
    }
}
