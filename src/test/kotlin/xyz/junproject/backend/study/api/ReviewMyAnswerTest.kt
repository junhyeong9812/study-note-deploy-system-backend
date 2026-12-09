package xyz.junproject.backend.study.api

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.study.ReviewFixture.PLAIN_TOPIC
import xyz.junproject.backend.study.ReviewFixture.STAGED_TOPIC
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answerItem
import xyz.junproject.backend.study.dueToday
import xyz.junproject.backend.study.installReview
import xyz.junproject.backend.study.reviewConfirm
import xyz.junproject.backend.study.reviewGiveUp
import xyz.junproject.backend.study.reviewGrade
import xyz.junproject.backend.study.reviewItem
import xyz.junproject.backend.study.reviewToday
import xyz.junproject.backend.study.todayData
import java.util.UUID

/**
 * 내 답 — 명세 "조각 4 의 계약 — 고침 4"의 2.
 * `GET /api/review/today` 와 POST 응답의 CONFIRM · GRADE · DONE 항목에 `my_answer`(그 시도에 방문자가 쓴 글 그대로).
 * ANSWER 항목 · 포기로 끝난 시도 · `give_up_only` 항목에는 그 키가 없다 · 남의 방문자의 글은 실리지 않는다.
 */
class ReviewMyAnswerTest {
    private val bed = StudyTestBed().also { it.installReview() }

    @AfterEach
    fun close() = bed.close()

    /** 앞뒤 공백 · 줄바꿈까지 그대로 돌아와야 하는 글 */
    private val written = "  MY-ANSWER-MARK 둘로 나눠 지킨다\n둘째 줄 — 한쪽만 기계를 만진다  "

    private fun itemOf(cookie: Cookie, topic: String, question: String) = reviewItem(bed.todayData(cookie), topic, question)

    @Test
    fun `elements 복습의 확정 대기와 끝낸 항목은 쓴 글 그대로 my_answer 를 싣는다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        assertFalse(itemOf(cookie, STAGED_TOPIC, "Q1").containsKey("my_answer"), "답 전의 항목에 my_answer 가 있다")
        val attemptId = UUID.randomUUID()

        val answered = reviewItem(bed.data(bed.answerItem(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie, answer = written, attemptId = attemptId)), STAGED_TOPIC, "Q1")
        assertEquals("CONFIRM", answered["state"])
        assertEquals(written, answered["my_answer"], "답의 응답(CONFIRM)")
        assertEquals(written, itemOf(cookie, STAGED_TOPIC, "Q1")["my_answer"], "목록(CONFIRM)")

        val done = reviewItem(bed.data(bed.reviewConfirm(attemptId, listOf(true, false, true), cookie)), STAGED_TOPIC, "Q1")
        assertEquals("DONE", done["state"])
        assertEquals(written, done["my_answer"], "확정의 응답(DONE)")
        assertEquals(written, itemOf(cookie, STAGED_TOPIC, "Q1")["my_answer"], "목록(DONE)")
    }

    @Test
    fun `self 복습의 채점 대기와 끝낸 항목은 쓴 글 그대로 my_answer 를 싣는다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        assertFalse(itemOf(cookie, PLAIN_TOPIC, "Q1").containsKey("my_answer"))
        val attemptId = UUID.randomUUID()
        val answered = reviewItem(bed.data(bed.answerItem(itemOf(cookie, PLAIN_TOPIC, "Q1"), cookie, answer = written, attemptId = attemptId)), PLAIN_TOPIC, "Q1")
        assertEquals("GRADE", answered["state"])
        assertEquals(written, answered["my_answer"])
        assertEquals(written, itemOf(cookie, PLAIN_TOPIC, "Q1")["my_answer"])
        val done = reviewItem(bed.data(bed.reviewGrade(attemptId, "WRONG", cookie)), PLAIN_TOPIC, "Q1")
        assertEquals("DONE", done["state"])
        assertEquals(written, done["my_answer"], "스스로 틀림으로 채점해도 내 답은 남는다(포기가 아니다)")
    }

    @Test
    fun `포기로 끝난 시도에는 my_answer 가 없다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        // 답 전의 포기
        val gaveUp = reviewItem(bed.data(bed.reviewGiveUp(itemOf(cookie, PLAIN_TOPIC, "Q1"), cookie)), PLAIN_TOPIC, "Q1")
        assertEquals("DONE", gaveUp["state"])
        assertFalse(gaveUp.containsKey("my_answer"), "답 전 포기에 my_answer: $gaveUp")
        // 확정 대기 중의 포기 — 대기 시도에 쓴 글이 있어도 포기로 끝났다
        assertEquals(200, bed.answerItem(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie, answer = written).status)
        val pendingGaveUp = reviewItem(bed.data(bed.reviewGiveUp(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie)), STAGED_TOPIC, "Q1")
        assertEquals("DONE", pendingGaveUp["state"])
        assertFalse(pendingGaveUp.containsKey("my_answer"), "대기 중 포기에 my_answer: $pendingGaveUp")
        assertFalse(bed.text(bed.reviewToday(cookie)).contains("MY-ANSWER-MARK"), "포기로 끝난 시도의 글이 목록에 실렸다")
    }

    @Test
    fun `give_up_only 항목에는 my_answer 가 없다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        assertEquals(200, bed.answerItem(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie, answer = written).status)
        bed.commit("b".repeat(40), mapOf("$STAGED_TOPIC/4-study.md" to null))
        val item = itemOf(cookie, STAGED_TOPIC, "Q1")
        assertEquals(true, item["give_up_only"], "준비: $item")
        assertFalse(item.containsKey("my_answer"), "give_up_only 항목에 my_answer: $item")
    }

    @Test
    fun `남의 방문자가 같은 질문에 쓴 글은 내 목록에 실리지 않는다`() {
        val mine = bed.knownVisitor()
        val other = bed.knownVisitor()
        listOf(mine, other).forEach { bed.dueToday(it, PLAIN_TOPIC, 1) }
        assertEquals(200, bed.answerItem(itemOf(other, PLAIN_TOPIC, "Q1"), other, answer = "OTHER-ANSWER-MARK 남이 쓴 글").status)
        assertEquals(200, bed.answerItem(itemOf(mine, PLAIN_TOPIC, "Q1"), mine, answer = written).status)
        val response = bed.reviewToday(mine)
        assertEquals(written, reviewItem(bed.data(response), PLAIN_TOPIC, "Q1")["my_answer"])
        assertFalse(bed.text(response).contains("OTHER-ANSWER-MARK"), "남의 글이 실렸다")
        assertEquals("OTHER-ANSWER-MARK 남이 쓴 글", itemOf(other, PLAIN_TOPIC, "Q1")["my_answer"])
    }
}
