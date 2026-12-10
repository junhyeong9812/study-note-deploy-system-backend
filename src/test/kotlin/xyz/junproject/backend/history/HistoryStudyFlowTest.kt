package xyz.junproject.backend.history

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xyz.junproject.backend.history.HistoryContent.BIRTH
import xyz.junproject.backend.history.HistoryContent.RUST_PATH
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/**
 * 전 구간 한 줄기 — 명세 「task 02 의 계약 (확정)」 1목표("운영 사이트에서 그 편을 단계 학습과 복습으로 풀 수 있다") · backend 2 · 5 · 6 · 7.
 * 글 저장소에 `history/rust/01-탄생-1.0/{post,1-question,3-answer,4-study}.md` 를 두고: 단계 학습의 주제 열기(post.md 의 절) → 예측 → 대조 →
 * 절의 퀴즈(Q1) 답 · 확정 → 다음 절 → 통합(연결 쓰기 · Q2) → 끝냄 → 학습 경로의 completed → 다음 날 오늘의 복습에 나온다.
 * 기존 cs 의 단계 학습 테스트(`StudyRetrieveFlowTest` · `ReviewTodayTest`)와 같은 HTTP 의 길 — 노트 소스는 실제 GitRepository(가짜 git — [HistoryGitBed]).
 */
class HistoryStudyFlowTest {
    @TempDir lateinit var temp: Path

    private lateinit var bed: HistoryGitBed

    @BeforeEach
    fun prepare() {
        bed = HistoryGitBed(temp.toFile(), HistoryContent.after())
    }

    @AfterEach
    fun close() = bed.close()

    private fun ok(response: org.springframework.mock.web.MockHttpServletResponse, what: String): Map<String, Any?> {
        assertEquals(200, response.status, "$what: ${bed.text(response)}")
        return bed.data(response)
    }

    @Suppress("UNCHECKED_CAST")
    private fun sectionAt(data: Map<String, Any?>, order: Int) =
        (data["sections"] as List<Map<String, Any?>>).single { (it["order"] as Number).toInt() == order }

    @Suppress("UNCHECKED_CAST")
    private fun quizState(data: Map<String, Any?>, order: Int, question: String): Any? =
        (sectionAt(data, order)["quiz"] as List<Map<String, Any?>>?)?.single { it["question"] == question }?.get("state")

    @Suppress("UNCHECKED_CAST")
    private fun integration(data: Map<String, Any?>) = data["integration"] as Map<String, Any?>

    private fun pass(question: String, cookie: jakarta.servlet.http.Cookie) {
        val attemptId = UUID.randomUUID()
        ok(bed.answer(BIRTH, question, attemptId, cookie), "$question 의 답")
        val count = HistoryContent.ELEMENT_COUNTS.getValue(question.drop(1).toInt())
        ok(bed.confirm(attemptId, List(count) { true }, cookie), "$question 의 확정")
    }

    @Test
    fun `변천사 편 하나를 단계 학습으로 끝내면 학습 경로에서 completed 이고 다음 날 오늘의 복습에 나온다`() {
        val (cookie, _) = bed.knownVisitor()
        val alpha = bed.sectionIdOf(BIRTH, 1)
        val bravo = bed.sectionIdOf(BIRTH, 2)

        // 주제 열기 — post.md 의 절 · 첫 네 단계 절은 예측 전
        val opened = ok(bed.studyTopic(BIRTH, cookie), "주제 열기")
        assertEquals(true, opened["available"], "$opened")
        assertEquals(alpha, sectionAt(opened, 1)["id"])
        assertEquals("PREDICT", sectionAt(opened, 1)["state"])

        // ALPHA: 예측 → 대조 → Q1
        ok(bed.predict(BIRTH, alpha, cookie), "ALPHA 의 예측")
        ok(bed.contrast(BIRTH, alpha, cookie), "ALPHA 의 대조")
        assertEquals("ANSWER", quizState(bed.data(bed.studyTopic(BIRTH, cookie)), 1, "Q1"), "대조 뒤 Q1 이 답할 자리가 아니다")
        pass("Q1", cookie)
        assertEquals("DONE", quizState(bed.data(bed.studyTopic(BIRTH, cookie)), 1, "Q1"))

        // BRAVO: 예측 → 대조 → 통합(연결 쓰기 → Q2)
        ok(bed.predict(BIRTH, bravo, cookie), "BRAVO 의 예측")
        ok(bed.contrast(BIRTH, bravo, cookie), "BRAVO 의 대조")
        assertEquals("CONNECT", integration(bed.data(bed.studyTopic(BIRTH, cookie)))["state"], "모든 절 뒤 통합이 연결 쓰기가 아니다")
        ok(bed.connect(BIRTH, listOf("소유권과 안정성 약속은 둘 다 깨지지 않는 코드를 위해 이어진다"), cookie), "연결 쓰기")
        pass("Q2", cookie)
        val finished = bed.data(bed.studyTopic(BIRTH, cookie))
        @Suppress("UNCHECKED_CAST")
        val q2 = (integration(finished)["quiz"] as List<Map<String, Any?>>).single { it["question"] == "Q2" }
        assertEquals("DONE", q2["state"], "통합의 Q2 가 끝나지 않았다: $q2")

        // 학습 경로의 끝냄 — 지금 판의 질문을 모두 맞혔다
        val topic = bed.topicsOf(bed.data(bed.learningPath(RUST_PATH, cookie))).getValue(BIRTH)
        assertEquals("quiz", topic["kind"])
        assertEquals("completed", topic["state"], "단계 학습으로 모든 질문을 맞혔는데 학습 경로에서 끝나지 않았다: $topic")
        assertEquals(2, topic["questions_correct"])

        // 다음 날 오늘의 복습
        bed.clock.advance(Duration.ofDays(1))
        val today = bed.data(bed.reviewToday(cookie))
        @Suppress("UNCHECKED_CAST")
        val items = (today["items"] as List<Map<String, Any?>>).filter { it["topic"] == BIRTH }.map { it["question"] }
        assertEquals(setOf("Q1", "Q2"), items.toSet(), "다음 날 오늘의 복습에 변천사 편의 질문이 없다: $today")
    }
}
