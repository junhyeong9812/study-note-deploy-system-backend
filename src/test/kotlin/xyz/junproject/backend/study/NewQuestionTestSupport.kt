package xyz.junproject.backend.study

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.assertEquals
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.study.domain.StudyContentReader
import xyz.junproject.backend.study.domain.StudyContentReading
import xyz.junproject.backend.study.domain.StudyQuestion
import xyz.junproject.backend.study.domain.StudyQuestionReference
import java.util.UUID

/**
 * 새 질문 `N<k>` 을 받는 학습 흐름 · 복습(S5b)의 테스트 자료 — 명세 "조각 5 의 계약 — 새 질문 N 을 받는다"와 "고침 1"(고침이 이긴다 · study-note 저장소
 * `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md`).
 *
 * 주제 둘(정리 글 · 질문 · 정답 글은 S3b 의 표본 [RetrieveFixture] 그대로 — Q1 · Q2 · Q3):
 * - [MIXED_TOPIC]: ALPHA = `Q3, N3`(기존 · 새 질문이 한 절에 — 같은 수 3) · BRAVO = `N1`(새 질문만 있는 절) · CHARLIE = `Q2` · 통합 = `Q1, N2`(새 질문이 든 통합).
 * - [RANGE_TOPIC]: ALPHA = `N9999`(받는 이름의 끝) · BRAVO = `N10000`(받지 않는 이름 — 목록에서 빠진다) · CHARLIE = `Q2` · 통합 = `Q1, Q3`.
 * 새 질문의 표지: 질문 `NEWQ-N<k>-MARK` · 힌트 `NEW-HINT-N<k>-<칸>-MARK` · 요소 `NEW-ELEMENT-N<k>-<i>-MARK` · 바꾼 질문 `NEW-REPHRASED-N<k>-<A|B>-MARK` ·
 * 바꾼 질문의 답 `NEW-VARIANT-ANSWER-N1-B-MARK`.
 */
object NewQuestionFixture {
    const val MIXED_TOPIC = "cs/os/86-new-mixed"
    const val RANGE_TOPIC = "cs/os/85-new-range"

    val ALPHA = StudyFixture.ALPHA
    val BRAVO = StudyFixture.BRAVO
    val CHARLIE = StudyFixture.CHARLIE

    /** 새 질문마다 요소의 수 */
    private val NEW_ELEMENT_COUNTS = mapOf(1 to 3, 2 to 2, 3 to 2, 9999 to 2, 10000 to 2)

    fun newQuestionLine(k: Int) = "N$k. (개념) NEWQ-N$k-MARK 새 질문 $k 은 무엇을 묻는가?"
    fun newHintText(k: Int, slot: Int) = "NEW-HINT-N$k-$slot-MARK 새 질문 $k 의 힌트 $slot 칸"
    fun newElementText(k: Int, number: Int, tag: String = "") = "NEW-ELEMENT-N$k-$number-MARK$tag 새 질문 $k 의 요소 $number 의 주장이다."
    const val REPHRASED_N1_A = "NEW-REPHRASED-N1-A-MARK 장치가 하나뿐이라면 새 질문 1 은 어떻게 되는가?"
    const val REPHRASED_N1_B = "NEW-REPHRASED-N1-B-MARK 장치가 셋이라면 새 질문 1 은 어떻게 되는가?"
    const val VARIANT_ANSWER_N1_B = "NEW-VARIANT-ANSWER-N1-B-MARK 장치 수와 무관하다"
    fun rephrasedOf(k: Int) = "NEW-REPHRASED-N$k-A-MARK 새 질문 $k 을 바꿔 물은 것"

    /** 그 이름(`Q<n>` · `N<k>`)의 요소 — 판의 표지 [tag] 는 새 질문의 요소에만 */
    fun elementsOf(label: String, tag: String = ""): List<String> {
        val number = label.drop(1).toInt()
        return if (label.startsWith("Q")) (1..RetrieveFixture.ELEMENT_COUNTS.getValue(number)).map { RetrieveFixture.elementText(number, it) }
        else (1..NEW_ELEMENT_COUNTS.getValue(number)).map { newElementText(number, it, tag) }
    }

    /** 끝난 뒤 보이는 새 질문의 정답 글 — 요소의 줄을 `- <요소>` 로 이은 목록(계약 3 · 고침 1 의 3) */
    fun answerListOf(label: String, tag: String = ""): List<String> = elementsOf(label, tag).map { "- $it" }

    /** 그 정답 글의 바이트 — `- <요소>` 줄을 `\n` 으로 이은 것(끝 줄바꿈 없음 · 덧붙임 (라)) */
    fun answerTextOf(label: String, tag: String = ""): String = answerListOf(label, tag).joinToString("\n")

    /**
     * 학습 콘텐츠 — [quizzes] = ALPHA · BRAVO · CHARLIE 의 `- 퀴즈:` 줄(null 이면 그 절에 퀴즈가 없다) · [integration] = 통합의 퀴즈 줄 ·
     * [newQuestions] = 새 질문의 수(차례대로 `## 새 질문` 에 적는다) · [newQuestionLines] 로 줄의 글을 바꿀 수 있다(판의 변화)
     */
    fun study(topic: String, quizzes: List<String?>, integration: String, newQuestions: List<Int>,
              newQuestionLines: (Int) -> String = ::newQuestionLine, elementTag: String = ""): String {
        val labels = (quizzes.filterNotNull() + integration).flatMap { line -> line.split(",").map { it.trim() } }
        fun hintsOf(label: String): String {
            val number = label.drop(1).toInt()
            return (1..3).joinToString("") { slot -> "$slot. ${if (label.startsWith("Q")) RetrieveFixture.hintText(number, slot) else newHintText(number, slot)}\n" }
        }
        fun rephrasedLinesOf(label: String): String {
            val number = label.drop(1).toInt()
            return when {
                label.startsWith("Q") -> "- REPHRASED-Q$number-MARK 바꾼 질문\n"
                number == 1 -> "- $REPHRASED_N1_A\n- $REPHRASED_N1_B — 답: $VARIANT_ANSWER_N1_B\n"
                else -> "- ${rephrasedOf(number)}\n"
            }
        }
        val parts = listOf(ALPHA, BRAVO, CHARLIE).zip(quizzes)
        return "# $topic — 학습\n\n## 절\n\n" +
            parts.joinToString("\n") { (part, quiz) ->
                "### ${part.title}\n- 읽기 전 질문: ${StudyFixture.preReadingOf(part)}\n" + (quiz?.let { "- 퀴즈: $it\n" } ?: "")
            } +
            "\n## 새 질문\n\n" + newQuestions.joinToString("") { "- ${newQuestionLines(it)}\n" } +
            "\n## 힌트\n\n" + labels.joinToString("\n") { "### $it\n" + hintsOf(it) } +
            "\n## 정답의 요소\n\n" + labels.joinToString("\n") { label ->
                "### $label\n" + elementsOf(label, if (label.startsWith("N")) elementTag else "").joinToString("") { "- $it\n" }
            } +
            "\n## 바꾼 질문\n\n" + labels.joinToString("\n") { "### $it\n" + rephrasedLinesOf(it) } +
            "\n## 통합\n\n- 연결 쓰기: ${RetrieveFixture.CONNECTING}\n- 퀴즈: $integration\n"
    }

    fun mixedStudy(newQuestionLines: (Int) -> String = ::newQuestionLine, elementTag: String = ""): String =
        study(MIXED_TOPIC, listOf("Q3, N3", "N1", "Q2"), "Q1, N2", listOf(1, 2, 3), newQuestionLines, elementTag)

    val RANGE_STUDY: String = study(RANGE_TOPIC, listOf("N9999", "N10000", "Q2"), "Q1, Q3", listOf(9999, 10000))

    fun files(): Map<String, String> = RetrieveFixture.files(MIXED_TOPIC, mixedStudy()) + RetrieveFixture.files(RANGE_TOPIC, RANGE_STUDY)

    fun allFiles(): Map<String, String> = StudyFixture.allFiles() + RetrieveFixture.allFiles() + files()

    /** 읽는 도메인이 낸 그 새 질문(글 · 해시 — 해시는 조각 2 의 규칙 그대로) */
    fun newQuestionOf(study: String, label: String): StudyQuestion {
        val reading = StudyContentReader.read(study, RetrieveFixture.QUESTIONS, StudyFixture.SUMMARY)
        val content = (reading as? StudyContentReading.Read)?.content ?: error("준비: 표본이 읽히지 않는다: $reading")
        return (content.sections.flatMap { it.questions } + content.integration.questions)
            .single { (it.reference as? StudyQuestionReference.New)?.label == label }
    }

    /** 지금 판(MIXED)의 새 질문 해시 */
    fun newHashOf(label: String, study: String = mixedStudy()): String = newQuestionOf(study, label).hash
}

// ── 시험대의 부르기 ─────────────────────────────────────

fun StudyTestBed.installNewQuestions() = install(NewQuestionFixture.allFiles())

/** 그 질문(`Q<n>` · `N<k>`)을 첫 답 · 모두 있음으로 확정해 DONE 으로 */
fun StudyTestBed.passLabel(label: String, cookie: Cookie, topic: String = NewQuestionFixture.MIXED_TOPIC) {
    val attemptId = UUID.randomUUID()
    val answered = answer(label, cookie, attemptId = attemptId, topic = topic)
    assertEquals(200, answered.status, "준비: $label 의 답이 저장되지 않았다: ${text(answered)}")
    val confirmed = confirm(attemptId, List(NewQuestionFixture.elementsOf(label).size) { true }, cookie)
    assertEquals(200, confirmed.status, "준비: $label 의 확정이 저장되지 않았다: ${text(confirmed)}")
}

/** 그 질문의 칸(절 또는 통합) — 없으면 null */
@Suppress("UNCHECKED_CAST")
fun StudyTestBed.anyQuestion(data: Map<String, Any?>, label: String): Map<String, Any?>? =
    (sections(data).flatMap { (it["quiz"] as? List<Map<String, Any?>>).orEmpty() } +
        ((data["integration"] as? Map<String, Any?>)?.get("quiz") as? List<Map<String, Any?>>).orEmpty())
        .firstOrNull { it["question"] == label }

/** 그 절의 퀴즈의 이름들(차례 그대로) */
fun StudyTestBed.labelsAt(data: Map<String, Any?>, order: Int): List<Any?> = quizOf(data, order).map { it["question"] }


/** [run] 동안 새로 남은 WARN 줄 */
fun StudyTestBed.warningsDuring(run: () -> MockHttpServletResponse): Pair<MockHttpServletResponse, List<String>> {
    val before = logs.lines.size
    val response = run()
    return response to logs.lines.drop(before).filter { it.startsWith("WARN") }
}
