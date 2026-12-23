package xyz.junproject.backend.study.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.quiz.LanguagesQuizContent.CS
import xyz.junproject.backend.quiz.LanguagesQuizContent.DEEP_TOPIC
import xyz.junproject.backend.quiz.LanguagesQuizContent.ENDS_WITH_FILE_NAME
import xyz.junproject.backend.quiz.LanguagesQuizContent.LANGUAGES
import xyz.junproject.backend.quiz.LanguagesQuizContent.REJECTED
import xyz.junproject.backend.quiz.LanguagesQuizContent.SHALLOW_TOPIC
import xyz.junproject.backend.quiz.LanguagesQuizContent.WITHOUT_QUESTIONS_TOPIC
import xyz.junproject.backend.quiz.LanguagesQuizContent.underCs
import xyz.junproject.backend.study.NewQuestionFixture
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.RetrieveFixture.ALPHA
import xyz.junproject.backend.study.RetrieveFixture.BRAVO
import xyz.junproject.backend.study.RetrieveFixture.CHARLIE
import xyz.junproject.backend.study.ReviewFixture
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answer
import xyz.junproject.backend.study.answerItem
import xyz.junproject.backend.study.assertNoneOf
import xyz.junproject.backend.study.connect
import xyz.junproject.backend.study.giveUp
import xyz.junproject.backend.study.hint
import xyz.junproject.backend.study.passLabel
import xyz.junproject.backend.study.passQuestion
import xyz.junproject.backend.study.reviewGiveUp
import xyz.junproject.backend.study.reviewItem
import xyz.junproject.backend.study.reviewItems
import xyz.junproject.backend.study.reviewToday
import xyz.junproject.backend.study.seedAttempt
import xyz.junproject.backend.study.todayData
import java.time.Duration

/**
 * 단계 학습의 길마다(주제 상태 · 예측 · 대조 · 힌트 · 답과 포기 · 연결 쓰기)와 오늘의 복습(목록 · 답 · 포기)이 언어 주제를 `cs` 와 같이 받고 같이 거절한다 —
 * 명세 study-note 저장소 `docs/cross-cutting/plans/2026-12-23/languages-in-path/requirement-spec.md` 2절의 불변식 1,
 * 설계 `…/learning-path-config/design-languages.md` 1.1 의 표(`StudyService` 의 여섯 곳과 새 질문의 표시).
 * 같은 글을 `cs` 아래와 `languages` 아래에 두고 같은 일을 시켜 응답을 견준다.
 */
class StudyLanguagesTopicTest {
    private val beds = mutableListOf<StudyTestBed>()

    @AfterEach
    fun close() = beds.forEach { it.close() }

    /** [topic] 에 [files] 를 둔 새 시험대 — 시계와 토큰이 처음부터라 뿌리가 다른 두 시험대의 응답을 견줄 수 있다 */
    private fun bedWith(files: Map<String, String>): StudyTestBed = StudyTestBed().also { bed -> beds += bed; bed.install(files) }

    private fun retrieveBed(topic: String) = bedWith(RetrieveFixture.files(topic))

    private val identifier = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    /** 뿌리와 요청마다 새로 만든 번호만 지운 응답 */
    private fun StudyTestBed.comparable(response: MockHttpServletResponse, topic: String): String =
        "${response.status} " + text(response).replace(topic, "TOPIC").replace(identifier, "ID")

    // ── 받는다 ────────────────────────────────────────────

    @Test
    fun `주제 상태 - 학습 콘텐츠가 있는 언어 주제는 cs 와 같은 상태이고 닫힌 절과 정답이 없다`() {
        listOf(DEEP_TOPIC, SHALLOW_TOPIC).forEach { topic ->
            val responses = listOf(underCs(topic), topic).map { path ->
                val bed = retrieveBed(path)
                val response = bed.topic(path)
                val data = bed.data(response)
                assertEquals(true, data["available"], path)
                assertEquals(listOf("OPEN", "OPEN", "PREDICT", "LOCKED", "LOCKED", "LOCKED", "LOCKED", "LOCKED"), bed.states(data), path)
                bed.assertClosedHidden(bed.text(response), (2..7).toList(), (3..7).toList(), path)
                (1..3).forEach { question -> bed.assertNoneOf(bed.text(response), RetrieveFixture.hiddenMarks(question), path) }
                bed.comparable(response, path)
            }
            assertEquals(responses[0], responses[1], "언어 주제의 상태가 cs 와 다르다")
        }
    }

    @Test
    fun `학습 콘텐츠가 없는 언어 주제는 no_content 이고 질문 글이 없는 언어 편은 404 이다 - cs 와 같다`() {
        listOf(underCs(DEEP_TOPIC), DEEP_TOPIC).forEach { topic ->
            val bed = bedWith(StudyFixture.topicFiles(topic, study = null))
            val data = bed.data(bed.topic(topic))
            assertEquals(false, data["available"], topic)
            assertEquals("no_content", data["unavailable_reason"], topic)
            assertEquals(404, bed.predict(ALPHA.order, bed.knownVisitor(), topic = topic).status, "콘텐츠가 없는 주제의 예측 $topic")
        }
        listOf(underCs(WITHOUT_QUESTIONS_TOPIC), WITHOUT_QUESTIONS_TOPIC).forEach { topic ->
            val bed = bedWith(mapOf("$topic/README.md" to "# 기초\n"))
            assertEquals(404, bed.topic(topic).status, topic)
        }
    }

    /** 단계 학습을 처음부터 끝까지 — 쓰기의 길마다 이름과 응답을 남긴다 */
    private fun studyFlow(topic: String): List<Pair<String, String>> {
        val bed = retrieveBed(topic)
        val cookie = bed.knownVisitor()
        val steps = mutableListOf<Pair<String, String>>()
        fun step(name: String, response: MockHttpServletResponse): MockHttpServletResponse {
            assertEquals(200, response.status, "[$name] topic=$topic ${bed.text(response)}")
            steps += name to bed.comparable(response, topic)
            return response
        }
        step("예측", bed.predict(ALPHA.order, cookie, topic = topic))
        step("대조", bed.contrast(bed.sectionIdAt(ALPHA.order, topic), cookie, verdict = "SAME", explanation = null, topic = topic))
        step("힌트", bed.hint("Q1", RetrieveFixture.draft(1), cookie, topic = topic))
        bed.passQuestion("Q1", cookie, topic)
        bed.predictAndContrast(BRAVO.order, cookie, topic)
        bed.predictAndContrast(CHARLIE.order, cookie, topic)
        step("포기", bed.giveUp("Q2", cookie, topic = topic))
        step("연결 쓰기", bed.connect(listOf(RetrieveFixture.ANSWER_TEXT), cookie, topic = topic))
        step("답", bed.answer("Q3", cookie, topic = topic))
        step("끝의 상태", bed.topic(topic, cookie))
        assertTrue(bed.fake.attempts.values.all { it.topicPath == topic }, "다른 주제에 시도가 저장됐다: ${bed.fake.attempts.values.map { it.topicPath }}")
        return steps
    }

    @Test
    fun `언어 주제에서 예측 대조 힌트 답 포기 연결 쓰기가 모두 받아지고 응답이 cs 의 같은 주제와 같다`() {
        val expected = studyFlow(underCs(DEEP_TOPIC))
        val actual = studyFlow(DEEP_TOPIC)
        assertEquals(expected.map { it.first }, actual.map { it.first })
        expected.zip(actual).forEach { (cs, languages) -> assertEquals(cs.second, languages.second, "[${cs.first}] 의 응답이 cs 와 다르다") }
    }

    @Test
    fun `오늘의 복습 - 복습일이 된 언어 질문이 목록에 들고 답과 포기를 cs 와 같이 받는다`() {
        val responses = listOf(underCs(DEEP_TOPIC), DEEP_TOPIC).map { topic ->
            val bed = retrieveBed(topic)
            val cookie = bed.knownVisitor()
            listOf(1, 2).forEach { number ->
                bed.seedAttempt(cookie, topic, number, ReviewFixture.daysFrom(bed.clock.instant(), -1), Grade.CORRECT)
            }
            val today = bed.reviewToday(cookie)
            val data = bed.data(today)
            assertEquals(0, data["missing_topics"], "$topic 을 없어진 주제로 셌다: ${bed.text(today)}")
            assertEquals(listOf(topic to "Q1", topic to "Q2"), reviewItems(data).map { it["topic"] to it["question"] }, topic)
            (1..2).forEach { question -> bed.assertNoneOf(bed.text(today), RetrieveFixture.hiddenMarks(question) - "REPHRASED-Q$question-MARK", topic) }
            val answered = bed.answerItem(reviewItem(data, topic, "Q1"), cookie)
            assertEquals(200, answered.status, "[복습 답] $topic ${bed.text(answered)}")
            val gaveUp = bed.reviewGiveUp(reviewItem(data, topic, "Q2"), cookie)
            assertEquals(200, gaveUp.status, "[복습 포기] $topic ${bed.text(gaveUp)}")
            listOf(today, answered, gaveUp).map { bed.comparable(it, topic) }
        }
        assertEquals(responses[0], responses[1], "언어 주제의 복습 응답이 cs 와 다르다")
    }

    @Test
    fun `오늘의 복습 - 언어 주제의 학습 콘텐츠를 읽지 못하면 cs 와 같이 새 질문을 그 요청에서만 빼고 없어진 질문으로 세지 않는다`() {
        listOf(underCs(DEEP_TOPIC), DEEP_TOPIC).forEach { topic ->
            val study = NewQuestionFixture.study(topic, listOf("N3", "N1", "Q2"), "Q1, Q3, N2", listOf(1, 2, 3))
            val bed = bedWith(RetrieveFixture.files(topic, study))
            val cookie = bed.knownVisitor()
            bed.predictAndContrast(ALPHA.order, cookie, topic)
            bed.passLabel("N3", cookie, topic)
            bed.clock.advance(Duration.ofDays(1))
            assertEquals(listOf(topic to "N3"), reviewItems(bed.todayData(cookie)).map { it["topic"] to it["question"] }, "새 질문이 복습에 없다")

            bed.commit("b8b8b8b8b8b8b8b8b8b8b8b8b8b8b8b8b8b8b8b8", emptyMap())      // 새 판 — 기억한 콘텐츠를 쓰지 않는다
            bed.notes.failingPaths += "$topic/4-study.md"
            val data = bed.todayData(cookie)
            assertEquals(emptyList<Any?>(), reviewItems(data), topic)
            assertEquals(0, data["missing_questions"], "$topic 의 읽지 못한 새 질문을 없어진 질문으로 셌다")
        }
    }

    // ── 받지 않는다 ───────────────────────────────────────

    @Test
    fun `cs 가 거절하는 꼴은 뿌리를 languages 로 바꿔도 단계 학습과 복습의 모든 길이 422 로 거절하고 글과 기록에 닿지 않는다`() {
        val rejected = REJECTED + ENDS_WITH_FILE_NAME
        val bed = bedWith(rejected.flatMap { path -> listOf(CS, LANGUAGES).map { path.at(it) } }.fold(emptyMap()) { files, topic -> files + RetrieveFixture.files(topic) })
        val cookie = bed.knownVisitor()
        val wrong = rejected.flatMap { path ->
            listOf(CS, LANGUAGES).flatMap { root ->
                val topic = path.at(root)
                val sectionId = bed.sectionIdAt(ALPHA.order, topic)
                assertNotEquals("deadbeef", sectionId, "준비: $topic 에 정리 글이 없다")
                val item = mapOf("topic" to topic, "question" to "Q1", "question_hash" to ReviewFixture.hashOf(topic, 1), "variant" to 0)
                mapOf(
                    "주제 상태" to bed.topic(topic),
                    "예측" to bed.predict(ALPHA.order, cookie, topic = topic),
                    "대조" to bed.contrast(sectionId, cookie, topic = topic),
                    "힌트" to bed.hint("Q1", RetrieveFixture.draft(1), cookie, topic = topic),
                    "답" to bed.answer("Q1", cookie, topic = topic),
                    "포기" to bed.giveUp("Q1", cookie, topic = topic),
                    "연결 쓰기" to bed.connect(listOf(RetrieveFixture.ANSWER_TEXT), cookie, topic = topic),
                    "복습 답" to bed.answerItem(item, cookie),
                    "복습 포기" to bed.reviewGiveUp(item, cookie),
                ).filterValues { it.status != 422 || bed.errorCode(it) != "invalid_request" }
                    .map { (site, response) -> "[$site · $root · ${path.what}] ${response.status}" }
            }
        }
        assertEquals(emptyList<String>(), wrong, "422 invalid_request 가 아닌 응답")
        assertEquals(emptyList<String>(), bed.notes.everyReadPath(), "거절한 경로의 글을 읽었다")
        assertTrue(bed.fake.attempts.isEmpty(), "거절한 경로에 시도가 저장됐다")
    }
}
