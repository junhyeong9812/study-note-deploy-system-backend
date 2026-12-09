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
import xyz.junproject.backend.study.reviewGiveUp
import xyz.junproject.backend.study.reviewSuggest
import xyz.junproject.backend.study.visitorIdOf
import xyz.junproject.backend.study.RetrieveFixture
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
 * 새 질문과 복습의 상한 · 관문 · 장애 — 명세 "조각 5 의 계약 — 새 질문 N 을 받는다" 4 · 5 와 "고침 1"의 1 · 7 · 8(구현 리뷰 1 · 2 · 3 의 판정과 고침 2 · 3).
 * - 글 저장소의 읽기 장애(한 주제의 `4-study.md` · `2-summary.md` — 고침 2 · 3): 그 판의 학습 콘텐츠가 기억에 없고 읽기도 실패하면(COLD)
 *   그 주제의 새 질문은 이 요청에서 보이지 않는다(항목 · 자리 · 관문 · `missing_questions` 에 들지 않고 대기를 give_up_only 로 내리지 않는다 · 숨긴 대기의 쓰기는 503) ·
 *   풀리면 원래의 상태로 돌아온다 · 장애 주제의 기존 질문이 복습일이면 기준과 같이 503 · 한 번 읽힌 판(WARM)은 기억으로 평소처럼 답한다(실패하는 읽기 · WARN 없음) ·
 *   기억이 찬 판의 글 읽기 수는 새 질문의 기록이 없는 방문자와 같다 · `truncated` 는 읽은 원래 줄 수로.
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

    /** [run] 동안 장애가 걸린 읽기(failingAt 의 판 · 경로)를 시도한 수 — 기억에서 답하면 0 */
    private fun failingReads(run: () -> Unit): Int {
        val before = bed.notes.readsAt.size
        run()
        return bed.notes.readsAt.drop(before).count { it in bed.notes.failingAt }
    }

    /** 다섯 줄의 기록 — PLAIN Q1(복습일) · RANGE Q2(아님) · RANGE N9999(복습일) · MIXED Q2(아님) · MIXED N1(복습일) */
    private fun seedSpread(cookie: Cookie) {
        bed.seedAttempt(cookie, PLAIN_TOPIC, 1, december(7), Grade.CORRECT)
        bed.seedAttempt(cookie, RANGE_TOPIC, 2, december(8), Grade.CORRECT)
        bed.seedAttempt(cookie, RANGE_TOPIC, -9999, december(7), Grade.CORRECT,
            questionHash = NewQuestionFixture.newHashOf("N9999", NewQuestionFixture.RANGE_STUDY))
        bed.seedAttempt(cookie, MIXED_TOPIC, 2, december(8), Grade.CORRECT)
        seedNew(cookie, 1, december(7), Grade.CORRECT)
    }

    // ── COLD — 처음부터 장애(그 판의 학습 콘텐츠가 기억에 없다 — 고침 2 의 1 그대로) ──

    @Test
    fun `처음부터 장애면 그 주제의 새 질문만 보이지 않고 나머지 목록 빠진 수 관문은 장애가 없을 때와 같으며 풀리면 돌아온다`() {
        faultFiles.forEach { file ->
            val what = "$file · COLD"
            val cookie = bed.knownVisitor()
            seedSpread(cookie)
            fault(Branch.COLD, cookie, file)

            val (faulty, warnings) = warningsAbout(MIXED_TOPIC) { bed.reviewToday(cookie) }
            assertEquals(200, faulty.status, "($what) 오늘의 복습이 실패했다: ${bed.text(faulty)}")
            assertEquals(1, warnings, "($what) 한 요청에서 장애 주제의 WARN 은 한 줄")
            val during = bed.data(faulty)
            val gateDuring = topicData(cookie)
            bed.notes.failingAt.clear()
            val healthy = bed.todayData(cookie)
            val gateHealthy = topicData(cookie)

            assertTrue(hasReviewItem(healthy, MIXED_TOPIC, "N1"), "($what) 준비: 장애가 없으면 N1 이 나온다")
            assertEquals(reviewItems(healthy).filterNot { it["topic"] == MIXED_TOPIC && it["question"] == "N1" }, reviewItems(during),
                "($what) 장애 동안의 목록 = 장애 주제의 새 질문만 뺀 것")
            assertEquals(healthy["missing_questions"], during["missing_questions"], "($what) 장애 동안의 새 질문을 빠진 수로 셌다")
            assertEquals(healthy["remaining"], during["remaining"], "($what)")
            assertEquals(3, (pendingOf(gateHealthy) as Number).toInt(), "($what) 준비: PLAIN Q1 · RANGE N9999 · MIXED N1")
            assertEquals(2, (pendingOf(gateDuring) as Number).toInt(), "($what) 관문이 장애 주제의 새 질문을 셌거나 다른 주제의 것을 빼먹었다")
            assertTrue("REVIEW_LOCKED" in bed.states(gateDuring), "($what) 다른 주제의 복습일인데 새 절이 잠기지 않았다")
        }
    }

    @Test
    fun `처음부터 장애면 채점 전의 새 질문 대기는 보이지 않고 관문을 잠그지 않으며 그 대기의 확정 제안 포기는 503 이고 기록이 그대로이며 풀리면 같은 시도로 돌아와 일정이 그대로다`() {
        faultFiles.forEach { file ->
            val what = "$file · COLD"
            val cookie = bed.knownVisitor()
            val attemptId = pendingN1(cookie, what)
            fault(Branch.COLD, cookie, file)

            val faulty = bed.reviewToday(cookie)
            assertEquals(200, faulty.status, "($what) ${bed.text(faulty)}")
            assertEquals(emptyList<Any?>(), reviewItems(bed.data(faulty)), "($what) 장애 동안 대기가 보였다(give_up_only 로 내리지 않는다)")
            val gate = topicData(cookie)
            assertEquals(0, (pendingOf(gate) as Number).toInt(), "($what) 보이지 않는 대기가 관문을 잠갔다")
            assertFalse("REVIEW_LOCKED" in bed.states(gate), "($what)")

            // 숨겨진 대기에 대한 쓰기(고침 3 의 5) — 503 content_unavailable · 채점 · 요소 확인 · Claude 호출이 생기지 않는다
            val callsBefore = bed.grader.calls.get()
            val checksBefore = bed.fake.studyChecks.count { it.attemptId == attemptId }
            val pendingItem = mapOf("topic" to MIXED_TOPIC, "question" to "N1", "question_hash" to NewQuestionFixture.newHashOf("N1"), "variant" to 0)
            listOf("confirmations" to bed.reviewConfirm(attemptId, List(NewQuestionFixture.elementsOf("N1").size) { true }, cookie),
                "suggestions" to bed.reviewSuggest(attemptId, cookie),
                "give-ups" to bed.reviewGiveUp(pendingItem, cookie)).forEach { (write, response) ->
                assertEquals(503, response.status, "($what) 숨겨진 대기의 $write · ${bed.text(response)}")
                assertEquals("content_unavailable", bed.errorCode(response), "($what) $write")
            }
            assertNull(bed.fake.attempts.getValue(attemptId).grade, "($what) 장애가 대기 시도에 채점을 남겼다")
            assertEquals(checksBefore, bed.fake.studyChecks.count { it.attemptId == attemptId }, "($what) 장애가 요소 확인을 남겼다")
            assertEquals(callsBefore, bed.grader.calls.get(), "($what) 장애 동안 Claude 를 불렀다")

            bed.notes.failingAt.clear()
            confirmBackToSchedule(cookie, attemptId, what)
        }
    }

    @Test
    fun `처음부터 장애면 장애 주제의 새 질문에 대한 쓰기는 같은 장애에서 기존 질문이 받는 실패와 같다`() {
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(NewQuestionFixture.ALPHA.order, cookie, MIXED_TOPIC)     // 학습 흐름의 쓰기 — Q3 · N3 이 ANSWER
        bed.seedAttempt(cookie, MIXED_TOPIC, 1, december(7), Grade.CORRECT)
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        val healthy = bed.todayData(cookie)
        val q1 = reviewItem(healthy, MIXED_TOPIC, "Q1")
        val n1 = reviewItem(healthy, MIXED_TOPIC, "N1")
        fault(Branch.COLD, cookie, "4-study.md")

        fun failureOf(response: org.springframework.mock.web.MockHttpServletResponse) = response.status to bed.errorCode(response)
        val oldReview = failureOf(bed.answerItem(q1, cookie))
        val newReview = failureOf(bed.answerItem(n1, cookie))
        assertTrue(oldReview.first >= 500, "준비: 기존 질문의 복습 답은 장애에서 실패한다(기준과 같다) · $oldReview")
        assertEquals(oldReview, newReview, "복습 답 — 새 질문의 실패가 기존 질문과 다르다")
        val oldLearn = failureOf(bed.answer("Q3", cookie, topic = MIXED_TOPIC))
        val newLearn = failureOf(bed.answer("N3", cookie, topic = MIXED_TOPIC))
        assertTrue(oldLearn.first >= 500, "준비: 기존 질문의 학습 답은 장애에서 실패한다 · $oldLearn")
        assertEquals(oldLearn, newLearn, "학습 답 — 새 질문의 실패가 기존 질문과 다르다")
    }

    /** 그 요청에서 장애 주제의 WARN 줄 수와 그 주제의 `4-study.md` 를 읽은 수(실패한 읽기도 센다) */
    private fun faultFootprint(run: () -> org.springframework.mock.web.MockHttpServletResponse): Triple<org.springframework.mock.web.MockHttpServletResponse, Int, Int> {
        val readsBefore = bed.notes.readsAt.size
        val (response, warnings) = warningsAbout(MIXED_TOPIC, run)
        val reads = bed.notes.readsAt.drop(readsBefore).count { it.second == "$MIXED_TOPIC/4-study.md" }
        return Triple(response, warnings, reads)
    }

    @Test
    fun `처음부터 장애면 한 요청에서 장애 주제를 여러 번 물어도 장애는 한 번만 판정한다 - WARN 한 줄 학습 콘텐츠 읽기 한 번`() {
        val cookie = bed.knownVisitor()
        bed.seedAttempt(cookie, PLAIN_TOPIC, 1, december(7), Grade.CORRECT)
        bed.seedAttempt(cookie, PLAIN_TOPIC, 2, december(7), Grade.CORRECT)
        (1..3).forEach { k -> seedNew(cookie, k, december(7), Grade.CORRECT) }      // 장애 주제의 새 질문 셋 — 모두 복습일
        val healthy = bed.todayData(cookie)
        assertEquals(200, bed.answerItem(reviewItem(healthy, MIXED_TOPIC, "N1"), cookie).status, "준비: N1 의 복습 대기")
        fault(Branch.COLD, cookie, "4-study.md")

        val (today, todayWarnings, todayReads) = faultFootprint { bed.reviewToday(cookie) }
        assertEquals(200, today.status, bed.text(today))
        assertEquals(listOf(PLAIN_TOPIC to "Q1", PLAIN_TOPIC to "Q2"), reviewItems(bed.data(today)).map { it["topic"] to it["question"] }, "준비")
        assertEquals(1, todayWarnings, "오늘의 복습 한 번에 장애 주제의 WARN 이 한 줄이 아니다")
        assertEquals(1, todayReads, "오늘의 복습 한 번에 장애 주제의 학습 콘텐츠를 되풀이해 읽었다")

        val (written, writeWarnings, writeReads) = faultFootprint { bed.answerItem(reviewItem(healthy, PLAIN_TOPIC, "Q1"), cookie) }
        assertEquals(200, written.status, "다른 주제의 복습 답 · ${bed.text(written)}")
        assertEquals(1, writeWarnings, "복습 쓰기 한 번(그 응답의 목록 포함)에 장애 주제의 WARN 이 한 줄이 아니다")
        assertEquals(1, writeReads, "복습 쓰기 한 번(그 응답의 목록 포함)에 장애 주제의 학습 콘텐츠를 되풀이해 읽었다")
    }

    @Test
    fun `처음부터 장애면 장애 주제의 기존 질문이 오늘 복습일일 때 기준과 같이 오늘의 복습은 503 이다`() {
        val cookie = bed.knownVisitor()
        bed.seedAttempt(cookie, PLAIN_TOPIC, 1, december(7), Grade.CORRECT)
        bed.seedAttempt(cookie, MIXED_TOPIC, 1, december(7), Grade.CORRECT)
        fault(Branch.COLD, cookie, "4-study.md")
        val response = bed.reviewToday(cookie)
        assertEquals(503, response.status, bed.text(response))
        assertEquals("content_unavailable", bed.errorCode(response))
    }

    @Test
    fun `처음부터 장애로 새 질문의 줄이 숨겨져도 truncated 는 읽은 원래 줄 수로 장애가 없을 때와 같다`() {
        val cookie = bed.knownVisitor()
        val start = java.time.Instant.parse("2026-10-01T00:00:00Z")
        val visitorId = bed.visitorIdOf(cookie)
        val plainHashes = (1..2).associateWith { ReviewFixture.hashOf(PLAIN_TOPIC, it) }
        // 창(5,000줄)을 기존 질문으로 채우고 그보다 나중에 새 질문 둘 — 모두 5,002줄
        repeat(5_000) { i ->
            val number = 1 + (i % 2)
            val attemptId = UUID.randomUUID()
            val at = start.plusSeconds(i.toLong() * 60)
            bed.fake.put(visitorId, xyz.junproject.backend.progress.usecase.AnswerSubmission(attemptId, PLAIN_TOPIC, number, "심어 둔 답", bed.notes.head,
                plainHashes.getValue(number)), at)
            bed.fake.putGrade(attemptId, Grade.CORRECT, at)
        }
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        seedNew(cookie, 2, december(7).plusSeconds(60), Grade.CORRECT)
        fault(Branch.COLD, cookie, "4-study.md")
        val during = bed.todayData(cookie)
        bed.notes.failingAt.clear()
        val healthy = bed.todayData(cookie)
        assertEquals(true, healthy["truncated"], "준비: 5,002줄은 창을 넘는다")
        assertEquals(healthy["truncated"], during["truncated"], "새 질문의 줄을 숨긴 뒤의 수로 잘림을 판정했다")
    }

    @Test
    fun `복습 확정 요청의 도중에 장애가 시작돼도 그 응답의 목록에 방금 확정한 새 질문이 DONE 으로 있다`() {
        val cookie = bed.knownVisitor()
        val attemptId = pendingN1(cookie, "mid-request")
        fault(Branch.COLD, cookie, "4-study.md")
        bed.notes.failingAt.clear()                                                // 새 판에서 처음 읽기는 확정 요청 안에서
        val faultFile = bed.notes.head to "$MIXED_TOPIC/4-study.md"
        // 확정이 내용을 읽은 뒤(첫 currentHead 뒤) 목록을 만들기 전(둘째 currentHead 뒤)에 장애가 시작된다
        bed.notes.afterCurrentHead = { bed.notes.afterCurrentHead = { bed.notes.failingAt += faultFile } }
        val confirmed = bed.reviewConfirm(attemptId, List(NewQuestionFixture.elementsOf("N1").size) { true }, cookie)
        assertEquals(200, confirmed.status, bed.text(confirmed))
        assertEquals(Grade.CORRECT, bed.fake.attempts.getValue(attemptId).grade, "준비: 확정이 저장됐다")
        val done = reviewItems(bed.data(confirmed)).singleOrNull { it["topic"] == MIXED_TOPIC && it["question"] == "N1" }
        assertEquals("DONE", done?.get("state"), "한 요청 안에서 판정이 갈려 방금 확정한 항목이 응답의 목록에 없다: ${reviewItems(bed.data(confirmed))}")
        assertEquals(1, (bed.data(confirmed)["done_today"] as Number).toInt())
    }

    // ── WARM — 정상 응답 뒤 같은 판에서 장애(고침 3 — 읽힌 학습 콘텐츠는 판마다 기억한다) ──

    @Test
    fun `정상 응답 뒤 같은 판에서 장애가 와도 기억한 학습 콘텐츠로 새 질문이 그대로 보이고 실패하는 읽기와 WARN 이 없다`() {
        faultFiles.forEach { file ->
            val what = "$file · WARM"
            val cookie = bed.knownVisitor()
            seedSpread(cookie)
            val gateHealthy = topicData(cookie)
            val healthy = fault(Branch.WARM, cookie, file)!!

            lateinit var during: org.springframework.mock.web.MockHttpServletResponse
            lateinit var gate: Map<String, Any?>
            var warnings = 0
            val failed = failingReads {
                val (response, todayWarnings) = warningsAbout(MIXED_TOPIC) { bed.reviewToday(cookie) }
                during = response
                warnings = todayWarnings
                gate = topicData(cookie)
            }
            assertEquals(200, during.status, "($what) ${bed.text(during)}")
            val data = bed.data(during)
            assertEquals(reviewItems(healthy), reviewItems(data), "($what) 기억이 찬 판에서 장애가 목록을 바꿨다")
            assertEquals(healthy["missing_questions"], data["missing_questions"], "($what)")
            assertEquals(pendingOf(gateHealthy), pendingOf(gate), "($what) 관문의 수")
            assertEquals(0, failed, "($what) 기억한 학습 콘텐츠를 두고 장애 난 글을 다시 읽었다")
            assertEquals(0, warnings, "($what) 기억에서 답했는데 WARN 이 남았다")

            val attemptId = UUID.randomUUID()
            val answered = bed.answerItem(reviewItem(data, MIXED_TOPIC, "N1"), cookie, attemptId = attemptId)
            assertEquals(200, answered.status, "($what) 장애 중 기억한 새 질문에 답하지 못했다 · ${bed.text(answered)}")
            assertTrue(bed.fake.attempts.containsKey(attemptId), "($what) 답이 저장되지 않았다")
            bed.notes.failingAt.clear()
        }
    }

    @Test
    fun `정상 응답 뒤 같은 판에서 장애가 와도 채점 전의 새 질문 대기는 확정 대기로 보이고 확정할 수 있으며 일정이 그대로다`() {
        faultFiles.forEach { file ->
            val what = "$file · WARM"
            val cookie = bed.knownVisitor()
            val attemptId = pendingN1(cookie, what)
            fault(Branch.WARM, cookie, file)
            lateinit var confirmed: org.springframework.mock.web.MockHttpServletResponse
            val failed = failingReads {
                val pending = reviewItem(bed.todayData(cookie), MIXED_TOPIC, "N1")
                assertEquals("CONFIRM", pending["state"], "($what) 장애 동안의 대기")
                assertEquals(attemptId.toString(), pending["attempt_id"])
                assertFalse(pending.containsKey("give_up_only"), "($what) $pending")
                confirmed = bed.reviewConfirm(attemptId, List(NewQuestionFixture.elementsOf("N1").size) { true }, cookie)
            }
            assertEquals(200, confirmed.status, "($what) 장애 중 기억한 새 질문의 대기를 확정하지 못했다 · ${bed.text(confirmed)}")
            val done = reviewItem(bed.data(confirmed), MIXED_TOPIC, "N1")
            assertEquals("TWENTY_ONE_DAYS", done["stage"], "($what)")
            assertEquals("2026-12-29", done["next_review_on"], "($what)")
            assertEquals(0, failed, "($what) 기억한 학습 콘텐츠를 두고 장애 난 글을 다시 읽었다")
            bed.notes.failingAt.clear()
        }
    }

    @Test
    fun `정상 응답 뒤 같은 판에서 장애가 와도 기존 질문과 새 질문의 복습 답 학습 답을 받는다`() {
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(NewQuestionFixture.ALPHA.order, cookie, MIXED_TOPIC)
        bed.seedAttempt(cookie, MIXED_TOPIC, 1, december(7), Grade.CORRECT)
        seedNew(cookie, 1, december(7), Grade.CORRECT)
        val healthy = fault(Branch.WARM, cookie, "4-study.md")!!
        val failed = failingReads {
            listOf("Q1", "N1").forEach { label ->
                val response = bed.answerItem(reviewItem(healthy, MIXED_TOPIC, label), cookie)
                assertEquals(200, response.status, "복습 답 $label · ${bed.text(response)}")
            }
            listOf("Q3", "N3").forEach { label ->
                val response = bed.answer(label, cookie, topic = MIXED_TOPIC)
                assertEquals(200, response.status, "학습 답 $label · ${bed.text(response)}")
            }
        }
        assertEquals(0, failed, "기억한 학습 콘텐츠를 두고 장애 난 글을 다시 읽었다")
    }

    @Test
    fun `정상 응답 뒤 같은 판에서 장애가 오면 장애 주제의 기존 질문 복습일도 평소처럼 200 이다`() {
        val cookie = bed.knownVisitor()
        bed.seedAttempt(cookie, PLAIN_TOPIC, 1, december(7), Grade.CORRECT)
        bed.seedAttempt(cookie, MIXED_TOPIC, 1, december(7), Grade.CORRECT)
        val healthy = fault(Branch.WARM, cookie, "4-study.md")!!
        val response = bed.reviewToday(cookie)
        assertEquals(200, response.status, bed.text(response))
        assertEquals(reviewItems(healthy), reviewItems(bed.data(response)))
        assertEquals("elements", reviewItem(bed.data(response), MIXED_TOPIC, "Q1")["mode"])
    }

    // ── 비용(고침 3 의 3) ─────────────────────────────────

    @Test
    fun `기억이 찬 판에서 새 질문의 기록이 여러 주제에 있어도 학습 API 와 오늘의 복습의 글 읽기 수는 그 기록이 없는 방문자와 같다`() {
        val newTopic = RetrieveFixture.NEW_QUESTION_TOPIC
        val newTopicStudy = RetrieveFixture.study(newTopic, quizOfAlpha = "N1")
        fun seedOldRecords(cookie: Cookie) = listOf(MIXED_TOPIC, RANGE_TOPIC, newTopic).forEach { topic ->
            bed.seedAttempt(cookie, topic, 1, december(8), Grade.CORRECT)
        }
        val plain = bed.knownVisitor().also(::seedOldRecords)
        val withNew = bed.knownVisitor().also(::seedOldRecords)
        seedNew(withNew, 1, december(8), Grade.CORRECT)
        bed.seedAttempt(withNew, RANGE_TOPIC, -9999, december(8), Grade.CORRECT,
            questionHash = NewQuestionFixture.newHashOf("N9999", NewQuestionFixture.RANGE_STUDY))
        bed.seedAttempt(withNew, newTopic, -1, december(8), Grade.CORRECT, questionHash = NewQuestionFixture.newHashOf("N1", newTopicStudy))
        // 같은 판에서 한 번씩 — 기억을 채운다
        listOf(plain, withNew).forEach { cookie -> topicData(cookie); bed.todayData(cookie) }

        fun readsOf(run: () -> Unit): Int { val before = bed.notes.readsAt.size + bed.notes.reads.size; run(); return bed.notes.readsAt.size + bed.notes.reads.size - before }
        val plainTopic = readsOf { topicData(plain) }
        val newTopicReads = readsOf { topicData(withNew) }
        val plainToday = readsOf { bed.todayData(plain) }
        val newToday = readsOf { bed.todayData(withNew) }
        assertEquals(plainTopic, newTopicReads, "학습 API 한 번의 글 읽기 — 새 질문의 기록이 없는 방문자 $plainTopic · 있는 방문자 $newTopicReads")
        assertEquals(plainToday, newToday, "오늘의 복습 한 번의 글 읽기 — 새 질문의 기록이 없는 방문자 $plainToday · 있는 방문자 $newToday")
    }

    // ── 받침 ──────────────────────────────────────────────

    /** N1 을 7일 단계까지 심고(11-27 · 11-28 · 12-01 맞힘 → 12-08 복습일) 복습 답으로 확정 대기를 만든다 — 그 시도 번호 */
    private fun pendingN1(cookie: Cookie, what: String): UUID {
        listOf(ReviewFixture.november(27), ReviewFixture.november(28), december(1)).forEach { seedNew(cookie, 1, it, Grade.CORRECT) }
        val attemptId = UUID.randomUUID()
        val answered = bed.answerItem(reviewItem(bed.todayData(cookie), MIXED_TOPIC, "N1"), cookie, attemptId = attemptId)
        assertEquals(200, answered.status, "($what) 준비: N1 의 복습 답 · ${bed.text(answered)}")
        return attemptId
    }

    /** 장애가 풀린 뒤 같은 시도가 확정 대기로 돌아오고, 확정하면 7일 단계의 맞음 → 21일 */
    private fun confirmBackToSchedule(cookie: Cookie, attemptId: UUID, what: String) {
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
