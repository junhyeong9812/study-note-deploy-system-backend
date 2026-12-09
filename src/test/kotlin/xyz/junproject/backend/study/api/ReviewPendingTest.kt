package xyz.junproject.backend.study.api

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.study.ReviewFixture
import xyz.junproject.backend.study.ReviewFixture.PLAIN_TOPIC
import xyz.junproject.backend.study.ReviewFixture.STAGED_TOPIC
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answerItem
import xyz.junproject.backend.study.dueToday
import xyz.junproject.backend.study.finishReview
import xyz.junproject.backend.study.installReview
import xyz.junproject.backend.study.reviewConfirm
import xyz.junproject.backend.study.reviewGiveUp
import xyz.junproject.backend.study.reviewItem
import xyz.junproject.backend.study.reviewItems
import xyz.junproject.backend.study.reviewAnswer
import xyz.junproject.backend.study.reviewAnswerBody
import xyz.junproject.backend.study.reviewToday
import xyz.junproject.backend.study.seedAttempt
import xyz.junproject.backend.study.todayData
import xyz.junproject.backend.study.wikiStatus
import java.time.Duration
import java.util.UUID

/**
 * 대기 시도와 오늘의 자리 — 명세 "조각 4 의 계약 — 고침 2"의 1 ~ 4.
 * - 1: 오늘의 자리 = 채점 대기(날짜와 상관없이) + 오늘 낸 것 + 오늘 채점된 것(어제 답 · 오늘 확정) · 상한 수는 지금 판의 해시와 상관없이 센다.
 * - 2: 판을 읽을 수 없거나 해시가 바뀐 대기 시도 = `give_up_only: true`(요소 · 정답 글 없음) · 그 포기는 해시를 보지 않는다 · pending 에 든다.
 * - 3: 대기 시도의 포기를 같은 id 로 다시 보내면 200 · 처음 결과.
 * - 4: 답 · 포기는 잠금 안에서 복습일인가를 다시 판정한다(잠금 밖 목록과 그 사이의 위키 채점) — 409 `not_in_today`.
 * 시험대의 오늘 = 2026-12-08(한국).
 */
class ReviewPendingTest {
    private val bed = StudyTestBed().also { it.installReview() }

    @AfterEach
    fun close() = bed.close()

    private fun itemOf(cookie: Cookie, topic: String, question: String) = reviewItem(bed.todayData(cookie), topic, question)

    @Suppress("UNCHECKED_CAST")
    private fun pendingOf(cookie: Cookie): Any? = (bed.data(bed.topic(StudyFixture.TOPIC, cookie))["review_gate"] as Map<String, Any?>)["pending"]

    /** 질문 [number] 의 글만 바꾼 콘텐츠 없는 주제의 질문 파일(해시가 바뀐다) */
    private fun plainQuestionsWithChanged(number: Int) =
        ReviewFixture.PLAIN_QUESTIONS.replace(ReviewFixture.plainQuestionText(number), "$number. PLAIN-Q$number-MARK 고쳐 쓴 질문 $number 의 글")
            .also { check(it != ReviewFixture.PLAIN_QUESTIONS) }

    private fun assertGiveUpOnly(item: Map<String, Any?>, state: String) {
        assertEquals(state, item["state"], "$item")
        assertEquals(true, item["give_up_only"], "풀 수 없게 된 대기 시도에 give_up_only 가 없다: $item")
        listOf("elements", "suggestion", "answer_text", "variant_answer").forEach { key ->
            assertFalse(item.containsKey(key), "give_up_only 항목에 $key 가 실렸다: $item")
        }
    }

    // ── 1: 오늘의 자리 ─────────────────────────────────────

    @Test
    fun `어제 답하고 오늘 확정한 복습은 오늘 목록에 DONE 으로 남아 결과를 싣는다`() {
        val cookie = bed.knownVisitor()
        val now = bed.clock.instant()
        bed.seedAttempt(cookie, STAGED_TOPIC, 1, now.minus(Duration.ofDays(2)), Grade.CORRECT)      // 어제(12-07)가 복습일
        bed.clock.instant = now.minus(Duration.ofDays(1))
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie, attemptId = attemptId).status, "준비: 어제의 답")
        bed.clock.instant = now

        val confirmed = bed.reviewConfirm(attemptId, listOf(true, true, true), cookie)
        assertEquals(200, confirmed.status, bed.text(confirmed))
        listOf(bed.data(confirmed), bed.todayData(cookie)).forEach { data ->
            val item = reviewItem(data, STAGED_TOPIC, "Q1")
            assertEquals("DONE", item["state"], "어제 답 · 오늘 확정한 결과가 오늘 목록에서 사라졌다: $item")
            assertEquals(attemptId.toString(), item["attempt_id"])
            assertEquals("CORRECT", item["grade"])
            assertEquals(ReviewFixture.answerTextOf(STAGED_TOPIC, 1), item["answer_text"])
        }
    }

    @Test
    fun `전날의 채점 대기 시도는 오늘의 자리에 들어 상한의 수를 쓴다`() {
        val cookie = bed.knownVisitor()
        val now = bed.clock.instant()
        (1..21).forEach { bed.seedAttempt(cookie, PLAIN_TOPIC, it, now.minus(Duration.ofDays(2)), Grade.CORRECT) }
        bed.clock.instant = now.minus(Duration.ofDays(1))
        assertEquals(200, bed.answerItem(itemOf(cookie, PLAIN_TOPIC, "Q1"), cookie).status, "준비: 어제의 답(채점하지 않음)")
        bed.clock.instant = now

        val data = bed.todayData(cookie)
        val items = reviewItems(data)
        assertEquals(20, items.size, "대기 하나 + 새 질문 19")
        assertEquals("GRADE", reviewItem(data, PLAIN_TOPIC, "Q1")["state"])
        assertEquals(19, items.count { it["state"] == "ANSWER" })
        assertEquals(1, (data["remaining"] as Number).toInt())
    }

    @Test
    fun `답한 뒤 질문의 해시가 바뀌어도 오늘 시작한 수는 줄지 않아 상한 밖의 질문이 들어오지 않는다`() {
        val cookie = bed.knownVisitor()
        (1..21).forEach { bed.dueToday(cookie, PLAIN_TOPIC, it) }
        (1..20).forEach { bed.finishReview(cookie, PLAIN_TOPIC, "Q$it") }
        assertFalse(reviewItems(bed.todayData(cookie)).any { it["question"] == "Q21" }, "준비: 상한이 차지 않았다")

        bed.commit("d1".repeat(20), mapOf("$PLAIN_TOPIC/1-question.md" to plainQuestionsWithChanged(1)))

        val data = bed.todayData(cookie)
        assertFalse(reviewItems(data).any { it["question"] == "Q21" }, "판이 바뀌자 상한이 풀렸다: ${reviewItems(data).map { it["question"] to it["state"] }}")
        assertFalse(reviewItems(data).any { it["question"] == "Q1" }, "옛 해시의 끝낸 시도가 목록에 보인다(보이는 것은 지금 판으로 거른다)")
        assertEquals(1, (data["remaining"] as Number).toInt())
        assertEquals(0, pendingOf(cookie))
    }

    // ── 2: 풀 수 없게 된 대기 시도 ─────────────────────────────

    @Test
    fun `확정 대기 중 학습 콘텐츠가 없어지면 그 항목은 give_up_only 이고 잠금 수에 들며 포기로 끝난다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie, attemptId = attemptId).status)
        bed.commit("b".repeat(40), mapOf("$STAGED_TOPIC/4-study.md" to null))

        val response = bed.reviewToday(cookie)
        assertEquals(200, response.status, bed.text(response))
        val item = reviewItem(bed.data(response), STAGED_TOPIC, "Q1")
        assertGiveUpOnly(item, "CONFIRM")
        assertEquals(attemptId.toString(), item["attempt_id"])
        assertFalse(bed.text(response).contains("ELEMENT-Q1-"), "요소가 실렸다")
        assertEquals(1, pendingOf(cookie), "give_up_only 항목도 남은 복습이다")

        val gaveUp = bed.reviewGiveUp(item, cookie)
        assertEquals(200, gaveUp.status, bed.text(gaveUp))
        assertEquals(Grade.WRONG, bed.fake.attempts.getValue(attemptId).grade, "대기 시도에 틀림을 채점하지 않았다")
        assertEquals(0, pendingOf(cookie))
    }

    @Test
    fun `채점 대기 중 질문의 해시가 바뀌면 그 항목은 give_up_only 이고 포기는 해시를 보지 않는다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val attemptId = UUID.randomUUID()
        val before = itemOf(cookie, PLAIN_TOPIC, "Q1")
        assertEquals(200, bed.answerItem(before, cookie, attemptId = attemptId).status)
        bed.commit("c2".repeat(20), mapOf("$PLAIN_TOPIC/1-question.md" to plainQuestionsWithChanged(1)))

        val item = itemOf(cookie, PLAIN_TOPIC, "Q1")
        assertGiveUpOnly(item, "GRADE")
        assertEquals(attemptId.toString(), item["attempt_id"])
        assertEquals(1, pendingOf(cookie))

        val stale = item + mapOf("question_hash" to "f".repeat(64))
        val gaveUp = bed.reviewGiveUp(stale, cookie)
        assertEquals(200, gaveUp.status, "대기 시도의 포기에 해시를 검사했다: ${bed.text(gaveUp)}")
        assertEquals(Grade.WRONG, bed.fake.attempts.getValue(attemptId).grade)
        assertEquals(0, pendingOf(cookie))
    }

    // ── 3: 포기의 재전송 ───────────────────────────────────

    @Test
    fun `확정 대기 중 포기를 같은 번호로 다시 보내면 200 이고 처음 결과다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, STAGED_TOPIC, 1)
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(itemOf(cookie, STAGED_TOPIC, "Q1"), cookie, attemptId = attemptId).status)
        val pending = itemOf(cookie, STAGED_TOPIC, "Q1")
        val giveUpId = UUID.randomUUID()
        assertEquals(200, bed.reviewGiveUp(pending, cookie, giveUpId).status)
        val rows = bed.fake.attempts.size

        val again = bed.reviewGiveUp(pending, cookie, giveUpId)
        assertEquals(200, again.status, "포기의 재전송: ${bed.text(again)}")
        val item = reviewItem(bed.data(again), STAGED_TOPIC, "Q1")
        assertEquals("DONE", item["state"])
        assertEquals("WRONG", item["grade"])
        assertEquals(attemptId.toString(), item["attempt_id"])
        assertEquals(rows, bed.fake.attempts.size, "재전송이 시도를 넣었다")
    }

    @Test
    fun `답 전의 포기를 같은 번호로 다시 보내면 200 이고 시도는 하나다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 2)
        val item = itemOf(cookie, PLAIN_TOPIC, "Q2")
        val giveUpId = UUID.randomUUID()
        assertEquals(200, bed.reviewGiveUp(item, cookie, giveUpId).status)
        val again = bed.reviewGiveUp(item, cookie, giveUpId)
        assertEquals(200, again.status, bed.text(again))
        assertEquals("DONE", reviewItem(bed.data(again), PLAIN_TOPIC, "Q2")["state"])
        assertEquals(2, bed.fake.attempts.values.count { it.topicPath == PLAIN_TOPIC && it.questionNumber == 2 }, "심어 둔 시도 1 + 포기 1")
    }

    // ── 4: 잠금 안에서 다시 판정 ──────────────────────────────

    /**
     * 같은 준비(복습일인 plain Q1 하나)의 다른 시험대에서 [request] 가 잠금을 몇 번 쥐는지 센다 — 끼워 넣기는 그 마지막(쓰기의 잠금) 직전에.
     * 앞의 잠금(재전송 확인 등) 앞에 끼우면 그 뒤의 잠금 밖 목록이 이미 바뀐 채점을 보아 잠금 안의 판정을 증명하지 못한다
     */
    private fun writeLockOrdinal(request: StudyTestBed.(Cookie, Map<String, Any?>) -> Unit): Int = StudyTestBed().use { dry ->
        dry.installReview()
        val cookie = dry.knownVisitor()
        dry.dueToday(cookie, PLAIN_TOPIC, 1)
        val item = reviewItem(dry.todayData(cookie), PLAIN_TOPIC, "Q1")
        val before = dry.fake.studyLockCount
        dry.request(cookie, item)
        (dry.fake.studyLockCount - before).also { check(it >= 1) { "준비: 요청이 방문자 잠금(inStudyLock)을 쥐지 않았다" } }
    }

    /** 그 요청의 쓰기 잠금 직전에 위키에서 맞힌다(3일 단계 · 다음 12-11) — 끼워 넣기 전 목록 읽기는 모두 복습일로 본다 */
    private fun interleaveWikiCorrect(cookie: Cookie, lockOrdinal: Int): () -> Boolean {
        var done = false
        bed.fake.interleaveBeforeStudyLock(lockOrdinal) {
            bed.seedAttempt(cookie, PLAIN_TOPIC, 1, bed.clock.instant(), Grade.CORRECT)
            done = true
        }
        return { done }
    }

    @Test
    fun `목록을 받은 뒤 위키 채점으로 복습일이 아니게 된 질문의 답은 잠금 안에서 409 not_in_today 이다`() {
        val ordinal = writeLockOrdinal { cookie, item -> assertEquals(200, answerItem(item, cookie).status, "준비: 끼우지 않은 답") }
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val item = itemOf(cookie, PLAIN_TOPIC, "Q1")
        val interleaved = interleaveWikiCorrect(cookie, ordinal)
        val response = bed.answerItem(item, cookie)
        assertTrue(interleaved(), "준비: 쓰기의 잠금 직전에 끼우지 못했다")
        assertEquals(409, response.status, bed.text(response))
        assertEquals("not_in_today", bed.errorCode(response))
        assertEquals(2, bed.fake.attempts.values.count { it.topicPath == PLAIN_TOPIC && it.questionNumber == 1 }, "복습 시도가 저장됐다")
    }

    @Test
    fun `목록을 받은 뒤 위키 채점으로 복습일이 아니게 된 질문의 포기도 409 not_in_today 이다`() {
        val ordinal = writeLockOrdinal { cookie, item -> assertEquals(200, reviewGiveUp(item, cookie).status, "준비: 끼우지 않은 포기") }
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val item = itemOf(cookie, PLAIN_TOPIC, "Q1")
        val interleaved = interleaveWikiCorrect(cookie, ordinal)
        val response = bed.reviewGiveUp(item, cookie)
        assertTrue(interleaved(), "준비: 쓰기의 잠금 직전에 끼우지 못했다")
        assertEquals(409, response.status, bed.text(response))
        assertEquals("not_in_today", bed.errorCode(response))
        assertEquals("THREE_DAYS", bed.wikiStatus(cookie, PLAIN_TOPIC, 1)?.get("stage"), "포기가 위키의 맞음을 덮었다")
    }

    // ── 고침 3 의 1: 같은 번호는 하루 한 자리 ─────────────────────

    @Test
    fun `해시가 바뀐 대기가 있으면 새 판의 같은 번호는 오늘 한 자리뿐이고 포기 뒤에도 들지 않으며 다음 날 나온다`() {
        val cookie = bed.knownVisitor()
        (1..21).forEach { bed.dueToday(cookie, PLAIN_TOPIC, it) }
        val pendingId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(itemOf(cookie, PLAIN_TOPIC, "Q1"), cookie, attemptId = pendingId).status, "준비: 대기")
        val changed = plainQuestionsWithChanged(1)
        val newHash = (QuizSplitter.split(changed, ReviewFixture.PLAIN_ANSWERS) as QuizSplitResult.Split).questions.single { it.number == 1 }.hash
        // 새 판의 Q1 도 오늘이 복습일 — 위키에서 어제 맞힌 기록
        bed.seedAttempt(cookie, PLAIN_TOPIC, 1, ReviewFixture.daysFrom(bed.clock.instant(), -1), Grade.CORRECT, questionHash = newHash)
        bed.commit("f3".repeat(20), mapOf("$PLAIN_TOPIC/1-question.md" to changed))

        val before = bed.todayData(cookie)
        val q1 = reviewItems(before).filter { it["topic"] == PLAIN_TOPIC && it["question"] == "Q1" }
        assertEquals(1, q1.size, "같은 번호가 두 자리: $q1")
        assertGiveUpOnly(q1.single(), "GRADE")
        assertEquals(20, reviewItems(before).size, "상한은 (주제 · 번호)로 한 자리 — Q1 하나 + Q2 ~ Q20")
        assertEquals(1, (before["remaining"] as Number).toInt(), "상한 밖은 Q21 하나")

        assertEquals(200, bed.reviewGiveUp(q1.single(), cookie).status)
        val after = bed.todayData(cookie)
        assertFalse(reviewItems(after).any { it["topic"] == PLAIN_TOPIC && it["question"] == "Q1" && it["state"] != "DONE" },
            "포기 뒤 새 판의 Q1 이 오늘 들어왔다: ${reviewItems(after).filter { it["question"] == "Q1" }}")
        val newItem = mapOf("topic" to PLAIN_TOPIC, "question" to "Q1", "question_hash" to newHash, "variant" to null)
        val refused = bed.reviewAnswer(reviewAnswerBody(newItem, UUID.randomUUID(), "새 판의 답"), cookie)
        assertEquals(409, refused.status, bed.text(refused))
        assertEquals("not_in_today", bed.errorCode(refused))

        bed.clock.advance(Duration.ofDays(1))
        val tomorrow = itemOf(cookie, PLAIN_TOPIC, "Q1")
        assertEquals("ANSWER", tomorrow["state"], "다음 날 새 판의 Q1 이 나오지 않는다")
        assertEquals(newHash, tomorrow["question_hash"])
    }

    // ── 고침 3 의 3: 번호의 종류 ──────────────────────────────

    @Test
    fun `답 시도의 번호로 포기를 보내면 처음 결과가 아니라 409 id_taken 이다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answerItem(itemOf(cookie, PLAIN_TOPIC, "Q1"), cookie, attemptId = attemptId).status)
        val response = bed.reviewGiveUp(itemOf(cookie, PLAIN_TOPIC, "Q1"), cookie, attemptId)
        assertEquals(409, response.status, bed.text(response))
        assertEquals("id_taken", bed.errorCode(response))
        assertNull(bed.fake.attempts.getValue(attemptId).grade, "대기 시도가 채점됐다")
    }

    @Test
    fun `포기의 번호로 답을 보내면 409 id_taken 이다`() {
        val cookie = bed.knownVisitor()
        bed.dueToday(cookie, PLAIN_TOPIC, 1)
        bed.dueToday(cookie, PLAIN_TOPIC, 2)
        bed.dueToday(cookie, PLAIN_TOPIC, 3)
        // 답 전의 포기(새 시도 줄)의 번호
        val giveUpBefore = UUID.randomUUID()
        assertEquals(200, bed.reviewGiveUp(itemOf(cookie, PLAIN_TOPIC, "Q1"), cookie, giveUpBefore).status)
        val first = bed.answerItem(itemOf(cookie, PLAIN_TOPIC, "Q2"), cookie, attemptId = giveUpBefore)
        assertEquals(409, first.status, bed.text(first))
        assertEquals("id_taken", bed.errorCode(first))
        // 대기 시도의 포기(give_up_id)의 번호
        assertEquals(200, bed.answerItem(itemOf(cookie, PLAIN_TOPIC, "Q2"), cookie).status)
        val giveUpPending = UUID.randomUUID()
        assertEquals(200, bed.reviewGiveUp(itemOf(cookie, PLAIN_TOPIC, "Q2"), cookie, giveUpPending).status)
        val second = bed.answerItem(itemOf(cookie, PLAIN_TOPIC, "Q3"), cookie, attemptId = giveUpPending)
        assertEquals(409, second.status, bed.text(second))
        assertEquals("id_taken", bed.errorCode(second))
        assertEquals("ANSWER", itemOf(cookie, PLAIN_TOPIC, "Q3")["state"])
    }
}
