package xyz.junproject.backend.study.api

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.study.NewQuestionFixture
import xyz.junproject.backend.study.NewQuestionFixture.MIXED_TOPIC
import xyz.junproject.backend.study.ReviewFixture
import xyz.junproject.backend.study.ReviewFixture.PLAIN_TOPIC
import xyz.junproject.backend.study.ReviewFixture.december
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answerItem
import xyz.junproject.backend.study.hasReviewItem
import xyz.junproject.backend.study.reviewConfirm
import xyz.junproject.backend.study.answer
import xyz.junproject.backend.study.NewQuestionFixture.RANGE_TOPIC
import xyz.junproject.backend.study.reviewGrade
import xyz.junproject.backend.study.reviewItem
import xyz.junproject.backend.study.reviewItems
import xyz.junproject.backend.study.reviewToday
import xyz.junproject.backend.study.seedAttempt
import xyz.junproject.backend.study.todayData
import java.util.UUID

/**
 * 새 질문과 복습의 상한 · 관문 · 장애 — 명세 "조각 5 의 계약 — 새 질문 N 을 받는다" 4 · 5 와 "고침 1"의 1 · 7 · 8(구현 리뷰 1 · 2 의 판정과 고침 2).
 * - 글 저장소의 읽기 장애(한 주제의 `4-study.md` · `2-summary.md` — 고침 2): 그 주제의 새 질문은 이 요청에서 보이지 않는다(항목 · 자리 · 관문 ·
 *   `missing_questions` 에 들지 않고 대기를 give_up_only 로 내리지 않는다) · 쪼갬의 기억이 차 있든 비어 있든 같다 · 풀리면 원래의 상태로 돌아온다 ·
 *   새 질문의 쓰기는 기존 질문과 같은 실패 · 장애 주제의 기존 질문이 복습일이면 기준과 같이 503.
 * - `/api/review/grades` 는 새 질문의 복습 시도를 요소 모드의 기존 질문처럼 거절한다 · 하루 상한 20 과 새 절의 잠금은 새 질문도 센다.
 * 시험대의 오늘 = 2026-12-08(한국) · 새 질문의 기록은 저장의 꼴(`question_number = -k`)로 심는다.
 */
class ReviewNewQuestionGateTest {
    private val bed = StudyTestBed().also { it.install(NewQuestionFixture.allFiles() + ReviewFixture.files()) }

    @AfterEach
    fun close() = bed.close()

    private fun seedNew(cookie: Cookie, k: Int, at: java.time.Instant, grade: Grade?) =
        bed.seedAttempt(cookie, MIXED_TOPIC, -k, at, grade, questionHash = NewQuestionFixture.newHashOf("N$k"))

    private fun topicData(cookie: Cookie) = bed.data(bed.topic(StudyFixture.TOPIC, cookie))

    @Suppress("UNCHECKED_CAST")
    private fun pendingOf(data: Map<String, Any?>): Any? = (data["review_gate"] as Map<String, Any?>)["pending"]

    /** 지금 판을 같은 글의 새 판으로 옮긴다 — 판으로 기억한 쪼갬을 비켜 그 판의 첫 읽기를 만든다 */
    private fun freshHead(sha: String) = bed.commit(sha, mapOf("$MIXED_TOPIC/4-study.md" to NewQuestionFixture.mixedStudy()))

    // ── A. 글 저장소의 읽기 장애(고침 2) ───────────────────

    /** 장애의 두 갈래 — 처음부터 장애(새 판 · 쪼갬의 기억이 빔) · 정상 응답을 한 번 받은 뒤 같은 판에서 장애(기억이 참) */
    private enum class Branch { COLD, WARM }

    private var headCounter = 0

    /** [branch] 대로 장애를 건다 — WARM 이면 먼저 정상 today 를 받아 돌려준다(장애 없을 때의 값) · COLD 면 새 판으로 옮기고 null */
    private fun fault(branch: Branch, cookie: Cookie, file: String): Map<String, Any?>? {
        val healthy = when (branch) {
            Branch.WARM -> bed.todayData(cookie)
            Branch.COLD -> { headCounter += 1; freshHead("%02d".format(headCounter).repeat(20)); null }
        }
        bed.notes.failingAt += bed.notes.head to "$MIXED_TOPIC/$file"
        return healthy
    }

    private fun warningsAbout(topic: String, run: () -> org.springframework.mock.web.MockHttpServletResponse): Pair<org.springframework.mock.web.MockHttpServletResponse, Int> {
        val before = bed.logs.lines.size
        val response = run()
        return response to bed.logs.lines.drop(before).count { it.startsWith("WARN") && it.contains("topic=$topic") }
    }

    private val faultFiles = listOf("4-study.md", "2-summary.md")

    @Test
    fun `처음부터 장애면 그 주제의 새 질문만 보이지 않고 나머지 목록 빠진 수 관문은 장애가 없을 때와 같으며 풀리면 돌아온다`() = hiddenDuringFault(Branch.COLD)

    @Test
    fun `정상 응답 뒤에 장애가 와도 그 주제의 새 질문만 보이지 않고 나머지 목록 빠진 수 관문은 장애가 없을 때와 같으며 풀리면 돌아온다`() = hiddenDuringFault(Branch.WARM)

    private fun hiddenDuringFault(branch: Branch) {
        faultFiles.forEach { file ->
            val what = "$file · $branch"
            val cookie = bed.knownVisitor()
            bed.seedAttempt(cookie, PLAIN_TOPIC, 1, december(7), Grade.CORRECT)          // 다른 주제의 기존 질문 — 복습일
            bed.seedAttempt(cookie, RANGE_TOPIC, 2, december(8), Grade.CORRECT)          // 다른 주제의 기존 질문 — 복습일 아님
            bed.seedAttempt(cookie, RANGE_TOPIC, -9999, december(7), Grade.CORRECT,       // 다른 주제의 새 질문 — 복습일
                questionHash = NewQuestionFixture.newHashOf("N9999", NewQuestionFixture.RANGE_STUDY))
            bed.seedAttempt(cookie, MIXED_TOPIC, 2, december(8), Grade.CORRECT)          // 장애 주제의 기존 질문 — 복습일 아님
            seedNew(cookie, 1, december(7), Grade.CORRECT)                               // 장애 주제의 새 질문 — 복습일
            val warmHealthy = fault(branch, cookie, file)

            val (faulty, warnings) = warningsAbout(MIXED_TOPIC) { bed.reviewToday(cookie) }
            assertEquals(200, faulty.status, "($what) 오늘의 복습이 실패했다: ${bed.text(faulty)}")
            assertEquals(1, warnings, "($what) 한 요청에서 장애 주제의 WARN 은 한 줄")
            val during = bed.data(faulty)
            val gateDuring = topicData(cookie)
            bed.notes.failingAt.clear()
            val healthy = warmHealthy ?: bed.todayData(cookie)
            val gateHealthy = topicData(cookie)

            assertTrue(hasReviewItem(healthy, MIXED_TOPIC, "N1"), "($what) 준비: 장애가 없으면 N1 이 나온다")
            assertEquals(reviewItems(healthy).filterNot { it["topic"] == MIXED_TOPIC && it["question"] == "N1" }, reviewItems(during),
                "($what) 장애 동안의 목록 = 장애 주제의 새 질문만 뺀 것")
            assertEquals(healthy["missing_questions"], during["missing_questions"], "($what) 장애 동안의 새 질문을 빠진 수로 셌다")
            assertEquals(healthy["remaining"], during["remaining"], "($what)")
            assertEquals(3, (pendingOf(gateHealthy) as Number).toInt(), "($what) 준비: PLAIN Q1 · RANGE N9999 · MIXED N1")
            assertEquals(2, (pendingOf(gateDuring) as Number).toInt(), "($what) 관문이 장애 주제의 새 질문을 셌거나 다른 주제의 것을 빼먹었다")
            assertTrue("REVIEW_LOCKED" in bed.states(gateDuring), "($what) 다른 주제의 복습일인데 새 절이 잠기지 않았다")
            assertTrue(hasReviewItem(bed.todayData(cookie), MIXED_TOPIC, "N1"), "($what) 장애가 풀렸는데 새 질문이 돌아오지 않았다")
        }
    }

    @Test
    fun `처음부터 장애면 채점 전의 새 질문 대기는 보이지 않고 관문을 잠그지 않으며 풀리면 같은 시도로 돌아와 확정하면 일정이 그대로다`() = pendingDuringFault(Branch.COLD)

    @Test
    fun `정상 응답 뒤에 장애가 와도 채점 전의 새 질문 대기는 보이지 않고 관문을 잠그지 않으며 풀리면 같은 시도로 돌아와 확정하면 일정이 그대로다`() = pendingDuringFault(Branch.WARM)

    private fun pendingDuringFault(branch: Branch) {
        faultFiles.forEach { file ->
            val what = "$file · $branch"
            val cookie = bed.knownVisitor()
            // N1 을 7일 단계까지 — 11-27 · 11-28 · 12-01 맞힘 → 12-08 복습일
            listOf(ReviewFixture.november(27), ReviewFixture.november(28), december(1)).forEach { seedNew(cookie, 1, it, Grade.CORRECT) }
            val attemptId = UUID.randomUUID()
            val answered = bed.answerItem(reviewItem(bed.todayData(cookie), MIXED_TOPIC, "N1"), cookie, attemptId = attemptId)
            assertEquals(200, answered.status, "($what) 준비: N1 의 복습 답 · ${bed.text(answered)}")
            fault(branch, cookie, file)

            val faulty = bed.reviewToday(cookie)
            assertEquals(200, faulty.status, "($what) ${bed.text(faulty)}")
            val during = bed.data(faulty)
            assertEquals(emptyList<Any?>(), reviewItems(during), "($what) 장애 동안 대기가 보였다(give_up_only 로 내리지 않는다)")
            val gate = topicData(cookie)
            assertEquals(0, (pendingOf(gate) as Number).toInt(), "($what) 보이지 않는 대기가 관문을 잠갔다")
            assertFalse("REVIEW_LOCKED" in bed.states(gate), "($what)")
            assertNull(bed.fake.attempts.getValue(attemptId).grade, "($what) 장애가 대기 시도에 채점을 남겼다")

            bed.notes.failingAt.clear()
            val back = reviewItem(bed.todayData(cookie), MIXED_TOPIC, "N1")
            assertEquals("CONFIRM", back["state"], "($what) 풀린 뒤의 상태")
            assertEquals(attemptId.toString(), back["attempt_id"], "($what) 같은 시도로 돌아오지 않았다")
            assertFalse(back.containsKey("give_up_only"), "($what) $back")
            val confirmed = bed.reviewConfirm(attemptId, List(NewQuestionFixture.elementsOf("N1").size) { true }, cookie)
            assertEquals(200, confirmed.status, "($what) ${bed.text(confirmed)}")
            val done = reviewItem(bed.data(confirmed), MIXED_TOPIC, "N1")
            assertEquals("TWENTY_ONE_DAYS", done["stage"], "($what) 장애가 일정을 되감았다")
            assertEquals("2026-12-29", done["next_review_on"], "($what)")
        }
    }

    @Test
    fun `처음부터 장애면 장애 주제의 새 질문에 대한 쓰기는 같은 장애에서 기존 질문이 받는 실패와 같다`() = writesDuringFault(Branch.COLD)

    @Test
    fun `정상 응답 뒤에 장애가 와도 장애 주제의 새 질문에 대한 쓰기는 같은 장애에서 기존 질문이 받는 실패와 같다`() = writesDuringFault(Branch.WARM)

    private fun writesDuringFault(branch: Branch) {
        run {
            val cookie = bed.knownVisitor()
            bed.predictAndContrast(NewQuestionFixture.ALPHA.order, cookie, MIXED_TOPIC)     // 학습 흐름의 쓰기 — Q3 · N3 이 ANSWER
            bed.seedAttempt(cookie, MIXED_TOPIC, 1, december(7), Grade.CORRECT)
            seedNew(cookie, 1, december(7), Grade.CORRECT)
            val healthy = bed.todayData(cookie)
            val q1 = reviewItem(healthy, MIXED_TOPIC, "Q1")
            val n1 = reviewItem(healthy, MIXED_TOPIC, "N1")
            if (branch == Branch.COLD) { headCounter += 1; freshHead("%02d".format(headCounter + 50).repeat(20)) }
            bed.notes.failingAt += bed.notes.head to "$MIXED_TOPIC/4-study.md"

            fun failureOf(response: org.springframework.mock.web.MockHttpServletResponse) = response.status to bed.errorCode(response)
            val oldReview = failureOf(bed.answerItem(q1, cookie))
            val newReview = failureOf(bed.answerItem(n1, cookie))
            assertTrue(oldReview.first >= 500, "($branch) 준비: 기존 질문의 복습 답은 장애에서 실패한다(기준과 같다) · $oldReview")
            assertEquals(oldReview, newReview, "($branch) 복습 답 — 새 질문의 실패가 기존 질문과 다르다")
            val oldLearn = failureOf(bed.answer("Q3", cookie, topic = MIXED_TOPIC))
            val newLearn = failureOf(bed.answer("N3", cookie, topic = MIXED_TOPIC))
            assertTrue(oldLearn.first >= 500, "($branch) 준비: 기존 질문의 학습 답은 장애에서 실패한다 · $oldLearn")
            assertEquals(oldLearn, newLearn, "($branch) 학습 답 — 새 질문의 실패가 기존 질문과 다르다")
            bed.notes.failingAt.clear()
        }
    }

    /** 그 요청에서 장애 주제의 WARN 줄 수와 그 주제의 `4-study.md` 를 읽은 수(실패한 읽기도 센다) */
    private fun faultFootprint(run: () -> org.springframework.mock.web.MockHttpServletResponse): Triple<org.springframework.mock.web.MockHttpServletResponse, Int, Int> {
        val readsBefore = bed.notes.readsAt.size
        val (response, warnings) = warningsAbout(MIXED_TOPIC, run)
        val reads = bed.notes.readsAt.drop(readsBefore).count { it.second == "$MIXED_TOPIC/4-study.md" }
        return Triple(response, warnings, reads)
    }

    @Test
    fun `한 요청에서 장애 주제를 여러 번 물어도 장애는 한 번만 판정한다 - WARN 한 줄 학습 콘텐츠 읽기 한 번`() {
        Branch.entries.forEach { branch ->
            val cookie = bed.knownVisitor()
            bed.seedAttempt(cookie, PLAIN_TOPIC, 1, december(7), Grade.CORRECT)
            bed.seedAttempt(cookie, PLAIN_TOPIC, 2, december(7), Grade.CORRECT)
            (1..3).forEach { k -> seedNew(cookie, k, december(7), Grade.CORRECT) }      // 장애 주제의 새 질문 셋 — 모두 복습일
            val healthy = bed.todayData(cookie)
            assertEquals(200, bed.answerItem(reviewItem(healthy, MIXED_TOPIC, "N1"), cookie).status, "($branch) 준비: N1 의 복습 대기")
            fault(branch, cookie, "4-study.md")

            val (today, todayWarnings, todayReads) = faultFootprint { bed.reviewToday(cookie) }
            assertEquals(200, today.status, "($branch) ${bed.text(today)}")
            assertEquals(listOf(PLAIN_TOPIC to "Q1", PLAIN_TOPIC to "Q2"), reviewItems(bed.data(today)).map { it["topic"] to it["question"] }, "($branch) 준비")
            assertEquals(1, todayWarnings, "($branch) 오늘의 복습 한 번에 장애 주제의 WARN 이 한 줄이 아니다")
            assertEquals(1, todayReads, "($branch) 오늘의 복습 한 번에 장애 주제의 학습 콘텐츠를 되풀이해 읽었다")

            val (written, writeWarnings, writeReads) = faultFootprint { bed.answerItem(reviewItem(healthy, PLAIN_TOPIC, "Q1"), cookie) }
            assertEquals(200, written.status, "($branch) 다른 주제의 복습 답 · ${bed.text(written)}")
            assertEquals(1, writeWarnings, "($branch) 복습 쓰기 한 번(그 응답의 목록 포함)에 장애 주제의 WARN 이 한 줄이 아니다")
            assertEquals(1, writeReads, "($branch) 복습 쓰기 한 번(그 응답의 목록 포함)에 장애 주제의 학습 콘텐츠를 되풀이해 읽었다")
            bed.notes.failingAt.clear()
        }
    }

    @Test
    fun `장애 주제의 기존 질문이 오늘 복습일이면 기준과 같이 오늘의 복습은 503 이다`() {
        Branch.entries.forEach { branch ->
            val cookie = bed.knownVisitor()
            bed.seedAttempt(cookie, PLAIN_TOPIC, 1, december(7), Grade.CORRECT)
            bed.seedAttempt(cookie, MIXED_TOPIC, 1, december(7), Grade.CORRECT)
            fault(branch, cookie, "4-study.md")
            val response = bed.reviewToday(cookie)
            assertEquals(503, response.status, "($branch) ${bed.text(response)}")
            assertEquals("content_unavailable", bed.errorCode(response))
            bed.notes.failingAt.clear()
        }
    }

    // ── C. 스스로 채점의 거절 ─────────────────────────────

    @Test
    fun `review grades 는 새 질문의 복습 시도를 요소 모드의 기존 질문 시도와 같이 거절한다`() {
        val cookie = bed.knownVisitor()
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        bed.seedAttempt(cookie, MIXED_TOPIC, 1, december(7), Grade.CORRECT)
        val today = bed.todayData(cookie)
        assertEquals("elements", reviewItem(today, MIXED_TOPIC, "Q1")["mode"], "준비: 견줄 기존 질문은 요소 모드")
        val newAttempt = UUID.randomUUID()
        val oldAttempt = UUID.randomUUID()
        assertEquals(200, bed.answerItem(reviewItem(today, MIXED_TOPIC, "N1"), cookie, attemptId = newAttempt).status)
        assertEquals(200, bed.answerItem(reviewItem(today, MIXED_TOPIC, "Q1"), cookie, attemptId = oldAttempt).status)
        val old = bed.reviewGrade(oldAttempt, "CORRECT", cookie)
        val new = bed.reviewGrade(newAttempt, "CORRECT", cookie)
        assertEquals(409, old.status, "준비: 요소 모드의 기존 질문 · ${bed.text(old)}")
        assertEquals(old.status, new.status, bed.text(new))
        assertEquals(bed.text(old), bed.text(new), "새 질문의 거절이 기존 질문과 다르다")
        assertNull(bed.fake.attempts.getValue(newAttempt).grade, "거절된 스스로 채점이 새 질문의 시도에 채점을 남겼다")
    }

    // ── D · E. 하루 상한 · 새 절의 잠금 ────────────────────

    @Test
    fun `하루 상한 20 은 새 질문의 시작한 칸도 센다`() {
        val cookie = bed.knownVisitor()
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        assertEquals(200, bed.answerItem(reviewItem(bed.todayData(cookie), MIXED_TOPIC, "N1"), cookie).status, "준비: N1 을 시작")
        (1..20).forEach { bed.seedAttempt(cookie, PLAIN_TOPIC, it, december(7), Grade.CORRECT) }
        val data = bed.todayData(cookie)
        val items = reviewItems(data)
        assertEquals(ReviewFixture.CAP, items.size, "목록이 상한 20 이 아니다: ${items.map { it["question"] }}")
        assertEquals("CONFIRM", reviewItem(data, MIXED_TOPIC, "N1")["state"])
        assertEquals(19, items.count { it["topic"] == PLAIN_TOPIC }, "새 질문의 칸이 상한에 들지 않았다")
        assertEquals(1, (data["remaining"] as Number).toInt())
    }

    @Test
    fun `새 질문만 복습일이어도 새 절이 잠긴다`() {
        val cookie = bed.knownVisitor()
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        val data = topicData(cookie)
        assertEquals(1, (pendingOf(data) as Number).toInt())
        assertTrue("REVIEW_LOCKED" in bed.states(data), "새 질문의 복습일인데 새 절이 잠기지 않았다: ${bed.states(data)}")
        val predicted = bed.predict(StudyFixture.ALPHA.order, cookie)
        assertEquals(409, predicted.status, bed.text(predicted))
        assertEquals("review_pending", bed.errorCode(predicted))
    }
}
