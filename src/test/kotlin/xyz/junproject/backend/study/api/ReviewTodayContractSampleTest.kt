package xyz.junproject.backend.study.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.chat.usecase.EscalateResult
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.ReviewFixture
import xyz.junproject.backend.study.ReviewFixture.PLAIN_TOPIC
import xyz.junproject.backend.study.ReviewFixture.STAGED_TOPIC
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answerItem
import xyz.junproject.backend.study.dueToday
import xyz.junproject.backend.study.installReview
import xyz.junproject.backend.study.reviewConfirm
import xyz.junproject.backend.study.reviewGrade
import xyz.junproject.backend.study.reviewItem
import xyz.junproject.backend.study.reviewSuggest
import xyz.junproject.backend.study.reviewToday
import xyz.junproject.backend.study.seedCorrectOn
import xyz.junproject.backend.study.todayData
import java.io.File
import java.util.UUID

/**
 * 오늘의 복습 응답의 표본(명세 "조각 4 의 계약 — 고침 1"의 2 · 10 — backend · front 는 같은 배포 · 같은 표본) — 실제 `GET /api/review/today` 의 몸을
 * 저장소의 표본 파일 `src/test/resources/study/review-today-contract.json` 과 견준다. front 는 같은 파일을 복사해 파서 테스트의 입력으로 쓴다.
 * - `today`: 오늘(12-08) 복습일인 다섯 — self 의 GRADE(Q1) · elements 의 CONFIRM(제안 있음 — 요소 2 는 없음) · elements 의 ANSWER(바꾼 질문) ·
 *   확정 대기 중 학습 콘텐츠가 없어진 elements 시도(`give_up_only` — 고침 2 의 2) ·
 *   끝낸 것 셋은 목록의 끝(self 의 틀림 · elements 의 맞음 — 바꾼 질문의 답 · self 의 익힘 — `next_review_on` 없음, 고침 2 의 7).
 * 고침 4 의 2: CONFIRM · GRADE · DONE 항목(포기 · give_up_only 밖)에 `my_answer`(쓴 글 = [xyz.junproject.backend.study.RetrieveFixture.ANSWER_TEXT]).
 * 번호는 고정값이다. 어긋나면 실제 몸을 `build/review-today-contract.actual.json` 에 쓴다(검토한 뒤에만 표본으로 옮긴다).
 */
class ReviewTodayContractSampleTest {
    companion object {
        const val SAMPLE = "/study/review-today-contract.json"
        fun fixed(kind: Int, number: Int): UUID = UUID.fromString("00000000-0000-4000-8000-%04d%08d".format(kind, number))
    }

    private val bed = StudyTestBed().also { it.installReview() }

    @AfterEach
    fun close() = bed.close()

    private fun ok(response: MockHttpServletResponse, what: String) = assertEquals(200, response.status, "준비: $what: ${bed.text(response)}")

    @Test
    fun `오늘의 복습 응답의 꼴은 저장소의 표본 JSON 과 같다`() {
        val cookie = bed.loggedIn(bed.knownVisitor())
        listOf(PLAIN_TOPIC to 1, PLAIN_TOPIC to 2, STAGED_TOPIC to 1, STAGED_TOPIC to 2, STAGED_TOPIC to 3).forEach { (topic, number) ->
            bed.dueToday(cookie, topic, number)
        }
        bed.dueToday(cookie, RetrieveFixture.TOPIC, 2)
        // plain Q3: 1 · 3 · 7 · 21 · 60일 단계를 지나 180일 단계 — 오늘(12-08)이 그 복습일
        val start = ReviewFixture.daysFrom(bed.clock.instant(), -272)
        bed.seedCorrectOn(cookie, PLAIN_TOPIC, 3, listOf<Long>(0, 1, 4, 11, 32, 92).map { ReviewFixture.daysFrom(start, it) })
        // 끝낸 것 — self 의 틀림 · elements 의 맞음
        ok(bed.answerItem(reviewItem(bed.todayData(cookie), PLAIN_TOPIC, "Q2"), cookie, attemptId = fixed(11, 2)), "plain Q2 답")
        ok(bed.reviewGrade(fixed(11, 2), Grade.WRONG.name, cookie), "plain Q2 채점")
        ok(bed.answerItem(reviewItem(bed.todayData(cookie), STAGED_TOPIC, "Q1"), cookie, attemptId = fixed(12, 1)), "staged Q1 답")
        ok(bed.reviewConfirm(fixed(12, 1), listOf(true, true, true), cookie), "staged Q1 확정")
        // 대기 — self 의 채점 대기 · elements 의 확정 대기(제안 있음)
        ok(bed.answerItem(reviewItem(bed.todayData(cookie), PLAIN_TOPIC, "Q1"), cookie, attemptId = fixed(11, 1)), "plain Q1 답")
        ok(bed.answerItem(reviewItem(bed.todayData(cookie), STAGED_TOPIC, "Q2"), cookie, attemptId = fixed(12, 2)), "staged Q2 답")
        bed.grader.answer = { EscalateResult.Answered("1. 있음 | \"둘로 나눠\"\n2. 없음 | -", false) }
        ok(bed.reviewSuggest(fixed(12, 2), cookie), "staged Q2 제안")
        // 고침 2 의 2 — 확정 대기 중 학습 콘텐츠가 없어진 시도(give_up_only)
        ok(bed.answerItem(reviewItem(bed.todayData(cookie), RetrieveFixture.TOPIC, "Q2"), cookie, attemptId = fixed(13, 2)), "retrieve Q2 답")
        bed.commit("e7".repeat(20), mapOf("${RetrieveFixture.TOPIC}/4-study.md" to null))
        // 고침 2 의 7 — 180일 단계에서 맞혀 익힘(DONE 에 next_review_on 이 없다) · 끝낸 것 가운데 마지막
        ok(bed.answerItem(reviewItem(bed.todayData(cookie), PLAIN_TOPIC, "Q3"), cookie, attemptId = fixed(11, 3)), "plain Q3 답")
        ok(bed.reviewGrade(fixed(11, 3), Grade.CORRECT.name, cookie), "plain Q3 채점")

        val actual = linkedMapOf<String, Any?>("today" to bed.body(bed.reviewToday(cookie).also { ok(it, "today") }))
        val expected = javaClass.getResource(SAMPLE)?.readText(Charsets.UTF_8)
        assertNotNull(expected, "표본 파일 $SAMPLE 이 없다")
        val expectedBody = parse(expected!!)
        if (expectedBody != actual) {
            File("build/review-today-contract.actual.json").apply { parentFile.mkdirs() }.writeText(pretty(actual), Charsets.UTF_8)
        }
        assertEquals(expectedBody, actual, "오늘의 복습 응답이 표본과 다르다 — 실제 몸: build/review-today-contract.actual.json")
    }

    /** 표본 자체가 표본 자료(해시 · 글)와 맞는지 — 손으로 쓴 표본의 오타가 구현의 빨강으로 보이지 않게 */
    @Test
    @Suppress("UNCHECKED_CAST")
    fun `표본 JSON 의 해시 질문 글 정답 글은 표본 자료와 맞다`() {
        val sample = parse(checkNotNull(javaClass.getResource(SAMPLE)).readText(Charsets.UTF_8))
        val items = ((sample["today"] as Map<String, Any?>)["data"] as Map<String, Any?>)["items"] as List<Map<String, Any?>>
        items.forEach { item ->
            val topic = item["topic"] as String
            val number = (item["question"] as String).drop(1).toInt()
            assertEquals(ReviewFixture.hashOf(topic, number), item["question_hash"], "표본의 해시가 틀렸다: $topic Q$number")
            item["my_answer"]?.let { assertEquals(RetrieveFixture.ANSWER_TEXT, it, "표본의 내 답이 틀렸다: $topic Q$number") }
            item["answer_text"]?.let { assertEquals(ReviewFixture.answerTextOf(topic, number), it, "표본의 정답 글이 틀렸다: $topic Q$number") }
            if (item["give_up_only"] == true) assertEquals(ReviewFixture.questionTextOf(topic, number), item["text"], "give_up_only 의 글은 원래 질문")
            else if (item["variant"] == null) assertEquals(ReviewFixture.questionTextOf(topic, number), item["text"], "표본의 질문 글이 틀렸다")
            else assertTrue(ReviewFixture.STAGED_STUDY.contains("- ${item["text"]}"), "표본의 바꾼 질문이 학습 콘텐츠에 없다: ${item["text"]}")
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun parse(text: String): Map<String, Any?> = StudyTestBed.json.readValue(text, Map::class.java) as Map<String, Any?>

    private fun pretty(value: Any?): String = StudyTestBed.json.writerWithDefaultPrettyPrinter().writeValueAsString(sorted(value)) + "\n"

    private fun sorted(value: Any?): Any? = when (value) {
        is Map<*, *> -> value.entries.sortedBy { it.key.toString() }.associateTo(linkedMapOf()) { it.key.toString() to sorted(it.value) }
        is List<*> -> value.map { sorted(it) }
        else -> value
    }
}
