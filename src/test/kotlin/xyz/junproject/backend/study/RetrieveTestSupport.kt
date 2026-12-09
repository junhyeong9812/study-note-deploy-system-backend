package xyz.junproject.backend.study

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.chat.usecase.EscalatePort
import xyz.junproject.backend.chat.usecase.EscalateResult
import xyz.junproject.backend.study.usecase.GradingAccess
import xyz.junproject.backend.study.usecase.GradingClaim
import xyz.junproject.backend.study.usecase.GradingClaimPort
import xyz.junproject.backend.study.usecase.GradingQuotaPort
import java.time.Instant
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 단계 학습 S3b(인출 → 통합)의 테스트 자료 — 명세 "조각 3b 의 계약"과 "조각 3b 의 계약 — 고침 1"(study-note 저장소
 * `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md`).
 *
 * 표본 주제 [TOPIC] 의 정리 글은 S3a 의 표본과 같다(차례 0 ~ 7 · 네 단계 절 ALPHA(2) · BRAVO(4) · CHARLIE(6)).
 * 퀴즈: ALPHA = Q1 · BRAVO = 없음(대조까지) · CHARLIE = Q2 · 통합 = 연결 쓰기 하나 + Q3.
 * 시도 전에 보이면 안 되는 것마다 표지: 요소 `ELEMENT-Q<n>-<k>-MARK` · 정답 글 `ANSWER-R<n>-MARK` · 힌트 `HINT-Q<n>-<k>-MARK` · 바꾼 질문 `REPHRASED-Q<n>-MARK`.
 */
object RetrieveFixture {
    const val TOPIC = "cs/os/95-retrieve-sample"
    /** ALPHA 의 퀴즈가 새 질문 N1 뿐인 주제(조각 5 부터 N 을 받는다 — 기존 질문과 같은 퀴즈로) */
    const val NEW_QUESTION_TOPIC = "cs/os/96-new-question"

    val ALPHA = StudyFixture.ALPHA
    val ALPHA_SUB = StudyFixture.ALPHA_SUB
    val BRAVO = StudyFixture.BRAVO
    val CHARLIE = StudyFixture.CHARLIE

    /** 질문마다 요소의 수 */
    val ELEMENT_COUNTS = mapOf(1 to 3, 2 to 2, 3 to 2)

    val QUESTIONS = """
        # 인출 표본 — 질문

        ## 질문

        1. QUESTION-R1-MARK 두 모드는 왜 나뉘는가?
        2. QUESTION-R2-MARK 장치는 CPU 를 어떻게 부르는가?
        3. QUESTION-R3-MARK 두 모드와 인터럽트는 어떻게 이어지는가?
    """.trimIndent() + "\n"

    val ANSWERS = "## 정답\n\n### 1. 보호\n\nANSWER-R1-MARK 둘로 나눠 지킨다.\n\n### 2. 인터럽트\n\nANSWER-R2-MARK 인터럽트를 건다.\n\n" +
        "### 3. 연결\n\nANSWER-R3-MARK 인터럽트가 모드를 바꾼다.\n"

    fun elementText(question: Int, number: Int, tag: String = "") = "ELEMENT-Q$question-$number-MARK$tag 요소 $question-$number 의 주장이다."
    fun hintText(question: Int, slot: Int) = "HINT-Q$question-$slot-MARK 힌트 $slot 칸"
    const val CONNECTING = "CONNECT-ONE-MARK 두 모드와 인터럽트를 이어 설명하라."

    /** 학습 콘텐츠 — [quizOfAlpha] 는 ALPHA 의 퀴즈 줄(기본 Q1) · [elementTag] 를 주면 요소의 글이 바뀐다(판의 변화) · [q1Elements] 는 Q1 의 요소 수 */
    fun study(topic: String = TOPIC, quizOfAlpha: String = "Q1", elementTag: String = "", q1Elements: Int = ELEMENT_COUNTS.getValue(1)): String {
        val labels = (if (quizOfAlpha == "Q1") listOf("Q1") else listOf(quizOfAlpha, "Q1")) + listOf("Q2", "Q3")
        val counts = ELEMENT_COUNTS + (1 to q1Elements)
        fun countOf(label: String) = if (label.startsWith("Q")) counts.getValue(label.drop(1).toInt()) else 2
        fun numberOf(label: String) = if (label.startsWith("Q")) label.drop(1).toInt() else 9
        val newQuestions = if (quizOfAlpha.startsWith("N")) "## 새 질문\n\n- $quizOfAlpha. (개념) NEW-QUESTION-MARK 새로 쓴 질문\n\n" else ""
        // Q1 은 ALPHA 의 퀴즈가 N 이면 통합으로 간다(기존 질문은 모두 어딘가에 속해야 한다)
        val integrationQuiz = if (quizOfAlpha == "Q1") "Q3" else "Q1, Q3"
        return "# $topic — 학습\n\n## 절\n\n" +
            "### ${ALPHA.title}\n- 읽기 전 질문: ${StudyFixture.preReadingOf(ALPHA)}\n- 퀴즈: $quizOfAlpha\n\n" +
            "### ${BRAVO.title}\n- 읽기 전 질문: ${StudyFixture.preReadingOf(BRAVO)}\n\n" +
            "### ${CHARLIE.title}\n- 읽기 전 질문: ${StudyFixture.preReadingOf(CHARLIE)}\n- 퀴즈: Q2\n\n" +
            newQuestions +
            "## 힌트\n\n" + labels.joinToString("\n") { label -> "### $label\n" + (1..3).joinToString("") { "$it. ${hintText(numberOf(label), it)}\n" } } +
            "\n## 정답의 요소\n\n" + labels.joinToString("\n") { label ->
                "### $label\n" + (1..countOf(label)).joinToString("") { "- ${elementText(numberOf(label), it, elementTag)}\n" }
            } +
            "\n## 바꾼 질문\n\n" + labels.joinToString("\n") { label -> "### $label\n- REPHRASED-Q${numberOf(label)}-MARK 바꾼 질문\n" } +
            "\n## 통합\n\n- 연결 쓰기: $CONNECTING\n- 퀴즈: $integrationQuiz\n"
    }

    fun files(topic: String = TOPIC, study: String = study(topic)): Map<String, String> = mapOf(
        "$topic/1-question.md" to QUESTIONS, "$topic/2-summary.md" to StudyFixture.SUMMARY, "$topic/3-answer.md" to ANSWERS, "$topic/4-study.md" to study)

    fun allFiles(): Map<String, String> = StudyFixture.allFiles() + files() + files(NEW_QUESTION_TOPIC, study(NEW_QUESTION_TOPIC, quizOfAlpha = "N1"))

    /** 그 질문의 시도 전에 응답에 없어야 하는 표지 — 요소 · 정답 글 · [openedHints] 칸 뒤의 힌트 · 바꾼 질문 */
    fun hiddenMarks(question: Int, openedHints: Int = 0): List<String> =
        (1..ELEMENT_COUNTS.getValue(question)).map { "ELEMENT-Q$question-$it-MARK" } + "ANSWER-R$question-MARK" +
            ((openedHints + 1)..3).map { "HINT-Q$question-$it-MARK" } + "REPHRASED-Q$question-MARK"

    /** 공백을 뺀 10자 이상의 초안 · 답 */
    fun draft(number: Int) = "DRAFT-TEXT-MARK 초안 $number 번째 — 둘로 나눠 한쪽만 기계를 만진다"
    const val ANSWER_TEXT = "LEARNER-ANSWER-MARK 둘로 나눠 지키고 한쪽만 기계를 만진다"
}

/** 채점 제안의 가짜 Claude — 부른 수 · 프롬프트를 남기고 [answer] 를 돌려준다. [hold] 면 [release] 까지 기다린다(진행 중을 만든다) */
class FakeGrader : EscalatePort {
    /** 거짓이면 러너가 설정되지 않은 곳(고침 2 의 10 — 한도를 쓰지 않는다) */
    @Volatile override var available: Boolean = true
    override val autoEscalation: Boolean = false
    val calls = AtomicInteger()
    val prompts: MutableList<String> = Collections.synchronizedList(mutableListOf())
    /** 부를 때 받은 마감(고침 2 의 6 — 제안 기한 60초) */
    val deadlines: MutableList<Instant> = Collections.synchronizedList(mutableListOf())
    @Volatile var answer: (prompt: String) -> EscalateResult = { EscalateResult.Answered("1. 없음 | -", false) }
    @Volatile private var gate: CountDownLatch? = null
    @Volatile var entered = CountDownLatch(1)
        private set

    fun hold() { gate = CountDownLatch(1); entered = CountDownLatch(1) }
    fun release() { gate?.countDown(); gate = null }

    override fun ask(requestId: String, prompt: String, deadline: Instant): EscalateResult {
        calls.incrementAndGet()
        prompts += prompt
        deadlines += deadline
        gate?.let { entered.countDown(); it.await(30, TimeUnit.SECONDS) }
        return answer(prompt)
    }
}

/** 채점 제안의 방문자 한도 가짜 — [allow] 가 거짓이면 닫는다 · [outage] 면 장애(고침 3 의 4) · 물은 방문자를 남긴다(두 판 어느 것으로 물어도 한 번) */
class FakeGradingQuota : GradingQuotaPort {
    @Volatile var allow = true
    @Volatile var outage = false
    /** 물을 때 먼저 돈다(한도 뒤의 일을 만든다 — 고침 4 의 3) */
    @Volatile var onUse: () -> Unit = {}
    val asked: MutableList<Long> = Collections.synchronizedList(mutableListOf())
    override fun use(visitorId: Long): GradingAccess {
        asked += visitorId
        onUse()
        return when { outage -> GradingAccess.UNAVAILABLE; allow -> GradingAccess.GRANTED; else -> GradingAccess.REFUSED }
    }
    override fun tryUse(visitorId: Long): Boolean = use(visitorId) == GradingAccess.GRANTED
}

/**
 * 채점 제안의 점유 가짜(고침 2 의 10 · 고침 4 의 2) — 점유 값 = 요청마다의 토큰([holders]). [heldElsewhere] 의 시도는 다른 인스턴스가 쥐고 있다 ·
 * 쥔 시도는 다시 쥐지 못한다 · 토큰 판의 풀기는 값이 같을 때만 지운다 · 옛 판의 풀기(토큰 없음)는 값을 보지 않고 지운다(그래서 남의 점유를 지운다).
 */
class FakeGradingClaim : GradingClaimPort {
    val heldElsewhere: MutableSet<UUID> = Collections.synchronizedSet(mutableSetOf())
    /** 시도 → 지금의 점유 값 */
    val holders = java.util.concurrent.ConcurrentHashMap<UUID, String>()
    val asked: MutableList<UUID> = Collections.synchronizedList(mutableListOf())
    /** 참이면 장애(고침 3 의 4) — 쥐지 않는다 */
    @Volatile var outage = false
    /** 쥔 직후에 돈다(점유와 Claude 사이에 일어나는 일을 만든다) */
    @Volatile var afterClaim: (UUID) -> Unit = {}
    /** 푼 시도(옛 판 · 토큰 판 모두 — 값이 맞지 않아 지우지 못한 것도) */
    val released: MutableList<UUID> = Collections.synchronizedList(mutableListOf())

    override fun acquire(attemptId: UUID): GradingClaim {
        asked += attemptId
        if (outage) return GradingClaim(GradingAccess.UNAVAILABLE)
        val token = UUID.randomUUID().toString()
        if (attemptId in heldElsewhere || holders.putIfAbsent(attemptId, token) != null) return GradingClaim(GradingAccess.REFUSED)
        afterClaim(attemptId)
        return GradingClaim(GradingAccess.GRANTED, token)
    }
    override fun claim(attemptId: UUID): GradingAccess = acquire(attemptId).access
    override fun tryClaim(attemptId: UUID): Boolean = claim(attemptId) == GradingAccess.GRANTED
    override fun release(attemptId: UUID, token: String) { released += attemptId; holders.remove(attemptId, token) }
    override fun release(attemptId: UUID) { released += attemptId; holders.remove(attemptId) }

    /** 이 요청의 점유가 기한으로 사라지고 다른 인스턴스가 그 시도를 쥔다 */
    fun takenOverElsewhere(attemptId: UUID) { holders[attemptId] = "OTHER-INSTANCE-TOKEN" }
}

// ── 시험대의 부르기(S3b) ─────────────────────────────────

fun StudyTestBed.installRetrieve() = install(RetrieveFixture.allFiles())

fun StudyTestBed.hint(question: String, draft: String, cookie: Cookie?, hintId: UUID = UUID.randomUUID(), topic: String = RetrieveFixture.TOPIC):
    MockHttpServletResponse = post("/api/study/hints", linkedMapOf("hint_id" to hintId.toString(), "topic" to topic, "question" to question, "draft" to draft),
        *listOfNotNull(cookie).toTypedArray())

fun StudyTestBed.answer(question: String, cookie: Cookie?, answer: String = RetrieveFixture.ANSWER_TEXT, attemptId: UUID = UUID.randomUUID(),
                        topic: String = RetrieveFixture.TOPIC): MockHttpServletResponse =
    post("/api/study/answers", linkedMapOf("attempt_id" to attemptId.toString(), "topic" to topic, "question" to question, "answer" to answer),
        *listOfNotNull(cookie).toTypedArray())

fun StudyTestBed.giveUp(question: String, cookie: Cookie?, attemptId: UUID = UUID.randomUUID(), topic: String = RetrieveFixture.TOPIC): MockHttpServletResponse =
    post("/api/study/answers", linkedMapOf("attempt_id" to attemptId.toString(), "topic" to topic, "question" to question, "give_up" to true),
        *listOfNotNull(cookie).toTypedArray())

fun StudyTestBed.suggest(attemptId: UUID, cookie: Cookie?): MockHttpServletResponse =
    post("/api/study/suggestions", linkedMapOf("attempt_id" to attemptId.toString()), *listOfNotNull(cookie).toTypedArray())

fun StudyTestBed.confirm(attemptId: UUID, elements: List<Boolean>, cookie: Cookie?): MockHttpServletResponse =
    post("/api/study/confirmations", linkedMapOf("attempt_id" to attemptId.toString(), "elements" to elements), *listOfNotNull(cookie).toTypedArray())

fun StudyTestBed.connect(texts: List<Any?>, cookie: Cookie?, connectionId: UUID = UUID.randomUUID(), topic: String = RetrieveFixture.TOPIC): MockHttpServletResponse =
    post("/api/study/connections", linkedMapOf("connection_id" to connectionId.toString(), "topic" to topic, "texts" to texts),
        *listOfNotNull(cookie).toTypedArray())

fun StudyTestBed.retrieveTopic(cookie: Cookie?, topic: String = RetrieveFixture.TOPIC): MockHttpServletResponse = topic(topic, *listOfNotNull(cookie).toTypedArray())

/** 절(차례)의 퀴즈 목록 — 칸이 없으면 실패 */
@Suppress("UNCHECKED_CAST")
fun StudyTestBed.quizOf(data: Map<String, Any?>, order: Int): List<Map<String, Any?>> =
    sectionAt(data, order)["quiz"] as? List<Map<String, Any?>> ?: error("차례 $order 의 절에 quiz 가 없다: ${sectionAt(data, order)}")

/** 그 절의 질문 하나(`Q<n>`) */
fun StudyTestBed.questionOf(data: Map<String, Any?>, order: Int, question: String): Map<String, Any?> =
    quizOf(data, order).singleOrNull { it["question"] == question } ?: error("차례 $order 에 $question 이 없다: ${quizOf(data, order)}")

@Suppress("UNCHECKED_CAST")
fun integrationOf(data: Map<String, Any?>): Map<String, Any?> = data["integration"] as? Map<String, Any?> ?: error("integration 이 없다: ${data.keys}")

@Suppress("UNCHECKED_CAST")
fun integrationQuestion(data: Map<String, Any?>, question: String): Map<String, Any?> =
    (integrationOf(data)["quiz"] as List<Map<String, Any?>>).single { it["question"] == question }

/** ALPHA 를 예측 · 대조해 Q1 을 ANSWER 로 둔 아는 방문자 */
fun StudyTestBed.visitorAtAlphaQuiz(): Cookie {
    val cookie = knownVisitor()
    predictAndContrast(RetrieveFixture.ALPHA.order, cookie, RetrieveFixture.TOPIC)
    return cookie
}

/** 그 질문을 첫 답 · 모두 있음으로 확정해 DONE 으로 */
fun StudyTestBed.passQuestion(question: String, cookie: Cookie, topic: String = RetrieveFixture.TOPIC) {
    val attemptId = UUID.randomUUID()
    val answered = answer(question, cookie, attemptId = attemptId, topic = topic)
    assertEquals(200, answered.status, "준비: $question 의 답이 저장되지 않았다: ${text(answered)}")
    val count = RetrieveFixture.ELEMENT_COUNTS.getValue(question.drop(1).toInt())
    val confirmed = confirm(attemptId, List(count) { true }, cookie)
    assertEquals(200, confirmed.status, "준비: $question 의 확정이 저장되지 않았다: ${text(confirmed)}")
}

/** 응답 글에 [marks] 가 하나도 없다 — 표지가 학습 콘텐츠 · 정답 글에 실제로 있는지 먼저 본다(그린 위장 막기) */
fun StudyTestBed.assertNoneOf(raw: String, marks: Collection<String>, what: String) {
    val sources = RetrieveFixture.study() + RetrieveFixture.ANSWERS
    marks.forEach { mark ->
        assertTrue(sources.contains(mark), "준비: 표본에 $mark 가 없다")
        assertFalse(raw.contains(mark), "($what) 시도 전에 보이면 안 되는 $mark 가 실렸다: ${raw.take(1_500)}")
    }
}
