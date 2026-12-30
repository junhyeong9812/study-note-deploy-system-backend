package xyz.junproject.backend.study.api

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.chat.usecase.EscalateRefusal
import xyz.junproject.backend.chat.usecase.EscalateResult
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.StudyFixture.ALPHA
import xyz.junproject.backend.study.StudyFixture.BRAVO
import xyz.junproject.backend.study.StudyFixture.CHARLIE
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.study.ReviewFixture
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.seedAttempt
import xyz.junproject.backend.study.answer
import xyz.junproject.backend.study.confirm
import xyz.junproject.backend.study.connect
import xyz.junproject.backend.study.giveUp
import xyz.junproject.backend.study.hint
import xyz.junproject.backend.study.retrieveTopic
import xyz.junproject.backend.study.suggest
import java.io.File
import java.util.UUID

/**
 * topic 응답의 표본(명세 "조각 3b 의 계약 — 고침 2"의 1) — 실제 `GET /api/study/topic` 의 몸을 셋 직렬화해 저장소의 표본 파일
 * `src/test/resources/study/topic-contract.json` 과 견준다. front 는 같은 파일을 복사해 파서 테스트의 입력으로 쓴다(꼴이 갈리면 한쪽이 깨진다).
 * - `retrieving`: ALPHA = QUIZ — Q1 ANSWER(힌트 둘) · Q2 CONFIRM(제안 있음 — 근거를 못 찾은 요소 하나) · Q3 CONFIRM(제안 없음) ·
 *   Q4 CONFIRM(제안 실패 manual) · Q5 RETRY · Q6 DONE(맞음) · Q7 DONE(포기) — 인출 중이라 DONE 에 요소 · 정답 글이 없다 · BRAVO · CHARLIE LOCKED · 통합 LOCKED.
 * - `connecting`: 모든 네 단계 절 CONTRASTED · ALPHA 의 질문 모두 DONE(요소 · 정답 글이 있다) · 통합 CONNECT(Q8 LOCKED).
 * - `integrating`: 연결 쓰기를 낸 뒤 · 통합 QUIZ + connections · Q8 ANSWER(통합 인출 중 — 네 단계 절의 DONE 에 요소 · 정답 글이 없다).
 * - `review_locked`(S4): 오늘 복습이 하나 남은 새 방문자 — ALPHA = REVIEW_LOCKED(`id` 만) · 셋 모두 `review_gate` 를 싣는다(앞의 셋은 `{pending: 0}`).
 * 번호 · 시각은 고정값이다. 견줌에서 어긋나면 실제 몸을 `build/topic-contract.actual.json` 에 쓴다(검토한 뒤에만 표본으로 옮긴다).
 */
class StudyTopicContractSampleTest {
    companion object {
        const val TOPIC = "cs/os/98-contract-sample"
        const val SAMPLE = "/study/topic-contract.json"
        val ALPHA_QUESTIONS = (1..7).toList()
        const val INTEGRATION_QUESTION = 8

        fun fixed(kind: Int, number: Int): UUID = UUID.fromString("00000000-0000-4000-8000-%04d%08d".format(kind, number))

        fun questionText(number: Int) = "질문 $number 의 글"
        fun elementText(number: Int, element: Int) = "질문 $number 의 요소 $element"
        fun hintText(number: Int, slot: Int) = "질문 $number 의 힌트 $slot"
        fun answerText(number: Int) = "질문 $number 의 정답 글이다."

        val QUESTIONS = "# 표본 — 질문\n\n## 질문\n\n" + (1..INTEGRATION_QUESTION).joinToString("") { "$it. ${questionText(it)}\n" }
        val ANSWERS = "## 정답\n\n" + (1..INTEGRATION_QUESTION).joinToString("\n") { "### $it. 정답 $it\n\n${answerText(it)}\n" }
        val STUDY: String = run {
            val labels = (1..INTEGRATION_QUESTION).map { "Q$it" }
            "# $TOPIC — 학습\n\n## 절\n\n" +
                "### ${ALPHA.title}\n- 읽기 전 질문: ${StudyFixture.preReadingOf(ALPHA)}\n- 퀴즈: ${ALPHA_QUESTIONS.joinToString(", ") { "Q$it" }}\n\n" +
                "### ${BRAVO.title}\n- 읽기 전 질문: ${StudyFixture.preReadingOf(BRAVO)}\n\n" +
                "### ${CHARLIE.title}\n- 읽기 전 질문: ${StudyFixture.preReadingOf(CHARLIE)}\n\n" +
                "## 힌트\n\n" + labels.joinToString("\n") { label -> "### $label\n" + (1..3).joinToString("") { "$it. ${hintText(label.drop(1).toInt(), it)}\n" } } +
                "\n## 정답의 요소\n\n" + labels.joinToString("\n") { label -> "### $label\n" + (1..2).joinToString("") { "- ${elementText(label.drop(1).toInt(), it)}\n" } } +
                "\n## 바꾼 질문\n\n" + labels.joinToString("\n") { label -> "### $label\n- 바꾼 질문 ${label.drop(1)}\n" } +
                "\n## 통합\n\n- 연결 쓰기: 세 절을 이어 설명하라.\n- 퀴즈: Q$INTEGRATION_QUESTION\n"
        }
        const val LEARNER_ANSWER = "둘로 나눠 한쪽만 기계를 만진다"
    }

    private val bed = StudyTestBed().also {
        it.install(StudyFixture.allFiles() + mapOf("$TOPIC/1-question.md" to QUESTIONS, "$TOPIC/2-summary.md" to StudyFixture.SUMMARY,
            "$TOPIC/3-answer.md" to ANSWERS, "$TOPIC/4-study.md" to STUDY))
    }

    @AfterEach
    fun close() = bed.close()

    private fun ok(response: MockHttpServletResponse, what: String) = assertEquals(200, response.status, "준비: $what: ${bed.text(response)}")

    private fun predictAndContrast(order: Int, cookie: Cookie) {
        ok(bed.predict(order, cookie, topic = TOPIC, predictionId = fixed(1, order)), "차례 $order 예측")
        ok(bed.contrast(bed.sectionIdAt(order, TOPIC), cookie, verdict = "SAME", explanation = null, topic = TOPIC, contrastId = fixed(2, order)), "차례 $order 대조")
    }

    private fun answer(number: Int, cookie: Cookie, ordinal: Int = 1) =
        ok(bed.answer("Q$number", cookie, answer = LEARNER_ANSWER, attemptId = fixed(10 + ordinal, number), topic = TOPIC), "Q$number 의 답 $ordinal")

    private fun confirm(number: Int, cookie: Cookie, elements: List<Boolean>, ordinal: Int = 1) =
        ok(bed.confirm(fixed(10 + ordinal, number), elements, cookie), "Q$number 의 확정 $ordinal")

    @Suppress("UNCHECKED_CAST")
    private fun snapshot(cookie: Cookie): Map<String, Any?> = bed.body(bed.retrieveTopic(cookie, TOPIC).also { ok(it, "topic") })

    @Test
    fun `topic 응답의 꼴은 저장소의 표본 JSON 과 같다`() {
        val cookie = bed.loggedIn(bed.knownVisitor())
        predictAndContrast(ALPHA.order, cookie)
        // Q1 ANSWER — 힌트 둘
        ok(bed.hint("Q1", "첫 초안 — 둘로 나눠 지킨다고 쓴다", cookie, hintId = fixed(3, 1), topic = TOPIC), "Q1 힌트 1")
        ok(bed.hint("Q1", "둘째 초안 — 한쪽만 기계를 만진다고 쓴다", cookie, hintId = fixed(3, 2), topic = TOPIC), "Q1 힌트 2")
        // Q2 CONFIRM — 제안 있음(요소 2 는 답에 없는 구절 → 제안하지 않음)
        answer(2, cookie)
        bed.grader.answer = { EscalateResult.Answered("1. 있음 | \"둘로 나눠\"\n2. 있음 | \"답에 없는 구절\"", false) }
        ok(bed.suggest(fixed(11, 2), cookie), "Q2 제안")
        // Q3 CONFIRM — 제안 없음
        answer(3, cookie)
        // Q4 CONFIRM — 제안 실패(manual)
        answer(4, cookie)
        bed.grader.answer = { EscalateResult.Refused(EscalateRefusal.TIMEOUT) }
        assertEquals(503, bed.suggest(fixed(11, 4), cookie).status, "준비: Q4 제안 실패")
        // Q5 RETRY · Q6 DONE(맞음) · Q7 DONE(포기)
        answer(5, cookie); confirm(5, cookie, listOf(true, false))
        answer(6, cookie); confirm(6, cookie, listOf(true, true))
        ok(bed.giveUp("Q7", cookie, attemptId = fixed(11, 7), topic = TOPIC), "Q7 포기")
        val retrieving = snapshot(cookie)

        // ALPHA 를 모두 끝낸다 — Q1 맞음 · Q2 RETRY 뒤 포기 · Q3 둘째 시도 · Q4 맞음 · Q5 둘째 시도
        answer(1, cookie); confirm(1, cookie, listOf(true, true))
        confirm(2, cookie, listOf(false, true))
        ok(bed.giveUp("Q2", cookie, attemptId = fixed(12, 2), topic = TOPIC), "Q2 포기")
        confirm(3, cookie, listOf(false, false)); answer(3, cookie, ordinal = 2); confirm(3, cookie, listOf(true, false), ordinal = 2)
        confirm(4, cookie, listOf(true, true))
        answer(5, cookie, ordinal = 2); confirm(5, cookie, listOf(true, true), ordinal = 2)
        predictAndContrast(BRAVO.order, cookie)
        predictAndContrast(CHARLIE.order, cookie)
        val connecting = snapshot(cookie)

        ok(bed.connect(listOf("세 절은 보호를 위해 모드를 나누고 인터럽트로 잇는다"), cookie, connectionId = fixed(4, 1), topic = TOPIC), "연결 쓰기")
        val integrating = snapshot(cookie)

        // 오늘 복습이 남은 새 방문자(S4 — 조각 4 의 계약 backend 4 · 고침 1 의 10): ALPHA 가 REVIEW_LOCKED(id 만) · review_gate.pending = 1
        val reviewer = bed.knownVisitor()
        bed.seedAttempt(reviewer, StudyFixture.PLAIN_TOPIC, 1, ReviewFixture.daysFrom(bed.clock.instant(), -1), Grade.CORRECT)
        val reviewLocked = snapshot(reviewer)

        val actual = linkedMapOf<String, Any?>("retrieving" to retrieving, "connecting" to connecting, "integrating" to integrating,
            "review_locked" to reviewLocked)
        val expected = javaClass.getResource(SAMPLE)?.readText(Charsets.UTF_8)
        if (expected == null || bed.body(expected) != actual) {
            File("build/topic-contract.actual.json").apply { parentFile.mkdirs() }.writeText(pretty(actual), Charsets.UTF_8)
        }
        assertNotNull(expected, "표본 파일 $SAMPLE 이 없다 — build/topic-contract.actual.json 을 계약과 견줘 검토한 뒤 옮긴다")
        assertEquals(bed.body(expected!!), actual, "topic 응답이 표본과 다르다 — 실제 몸: build/topic-contract.actual.json")
    }

    private fun StudyTestBed.body(text: String): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        return StudyTestBed.json.readValue(text, Map::class.java) as Map<String, Any?>
    }

    /** 칸 이름의 차례로 정렬해 들여 쓴 JSON(표본 파일의 꼴) */
    private fun pretty(value: Any?): String = StudyTestBed.json.writerWithDefaultPrettyPrinter().writeValueAsString(sorted(value)) + "\n"

    private fun sorted(value: Any?): Any? = when (value) {
        is Map<*, *> -> value.entries.sortedBy { it.key.toString() }.associateTo(linkedMapOf()) { it.key.toString() to sorted(it.value) }
        is List<*> -> value.map { sorted(it) }
        else -> value
    }
}
