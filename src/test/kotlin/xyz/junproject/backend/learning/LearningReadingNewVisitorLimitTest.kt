package xyz.junproject.backend.learning

import io.mockk.mockk
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.LearningReadingTestContent.JDK_10
import xyz.junproject.backend.learning.LearningReadingTestContent.PROCESS
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.quiz.usecase.QuizService
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Clock
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * 읽음 표시의 새 방문자는 퀴즈의 첫 답과 같은 분당 제한을 함께 쓴다(⑩ S4 조각 2 · T3 의 5 · "설계 선검증의 반영" 2).
 * 제한은 앱 전체의 기억이라 이 클래스는 제 문맥을 따로 쓴다(@DirtiesContext — 다른 테스트의 새 방문자를 막지 않게).
 *
 * 분당 제한의 창은 시계의 분이다 — 퀴즈의 제한은 시스템 시계로 센다. 요청이 분의 경계에 걸치지 않게 벽시계의 분이 넉넉히 남았을 때 시작한다.
 * 제한을 넘은 읽음 요청의 응답 꼴은 계약이 "퀴즈의 첫 답이 그때 내는 응답과 같은 꼴"(200 · 저장하지 않음)과 "429" 둘로 적혀 있어
 * 여기서는 저장되지 않았음(쿠키 없음 · 방문자 없음 · 성공한 표시가 아님)만 본다.
 */
@SpringBootTest(
    properties = [
        "study.db.url=jdbc:postgresql://127.0.0.1:1/study",
        "study.db.user=study",
        "study.db.password=unused",
        "management.health.redis.enabled=false",
    ],
)
@Import(LearningReadingNewVisitorLimitTest.Fakes::class)
@DirtiesContext
class LearningReadingNewVisitorLimitTest {

    companion object {
        val NOW: Instant = Instant.parse("2026-12-06T03:00:00Z")
        val fakeNotes = FakeNoteSource()
        val notes = GatedReadingNotes(fakeNotes)
        val records = FakeProgressRecords()
        val clock = MutableClock(NOW)
        val requestLog = RequestLog(mockk(relaxed = true))
        val tree = SwitchableTree(notes, requestLog)
        val json: JsonMapper = JsonMapper.builder().build()
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary
        fun limitTestNotes(): NoteSourcePort = notes

        @Bean @Primary
        fun limitTestTree(): TreeService = tree

        @Bean @Primary
        fun limitTestRequestLog(): RequestLog = requestLog

        @Bean @Primary
        fun limitTestRecords(): ProgressRecords = records

        @Bean @Primary
        fun limitTestProgress(): StudyProgressService = StudyProgressService(records, clock, requestLog)

        @Bean @Primary
        fun limitTestClock(): Clock = clock
    }

    @Autowired private lateinit var context: WebApplicationContext

    private fun mockMvc(): MockMvc = MockMvcBuilders.webAppContextSetup(context).build()

    @Suppress("UNCHECKED_CAST")
    private fun data(response: MockHttpServletResponse): Map<String, Any?> =
        (json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>)["data"] as Map<String, Any?>

    private fun MockMvc.markWithoutCookie(): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.post("/api/learning/reading").contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(mapOf("topic" to JDK_10, "read" to true)).toByteArray(Charsets.UTF_8))).andReturn().response

    private fun MockMvc.answerWithoutCookie(sha: String): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.post("/api/quiz/answers").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(mapOf(
            "attempt_id" to UUID.randomUUID().toString(), "topic" to PROCESS, "question_number" to 1, "answer" to "답",
            "content_sha" to sha, "question_hash" to LearningReadingTestContent.hashOf(fakeNotes, sha, PROCESS),
        )))).andReturn().response

    /** 벽시계의 분이 [seconds] 초 넘게 남을 때까지 기다린다 — 퀴즈의 분당 제한은 시스템 시계의 분으로 센다 */
    private fun waitForRoomInMinute(seconds: Int) {
        while (LocalTime.now(ZoneOffset.UTC).second > 60 - seconds) Thread.sleep(200)
    }

    @Test
    fun `읽음의 새 방문자와 퀴즈의 첫 답은 분당 제한을 함께 쓰고 넘으면 방문자를 만들지 않고 쿠키를 내리지 않는다`() {
        val sha = LearningReadingTestContent.freshSha()
        fakeNotes.head = sha
        LearningReadingTestContent.contentFiles().forEach { (path, text) ->
            fakeNotes.history[sha to path] = text
            fakeNotes.current[path] = text
        }
        tree.rebuild("learning-reading-limit-test", sha)
        val mvc = mockMvc()
        val half = QuizService.NEW_VISITORS_PER_MINUTE / 2
        waitForRoomInMinute(20)

        repeat(half) { index ->
            val response = mvc.answerWithoutCookie(sha)
            assertEquals(true, data(response)["saved"], "퀴즈의 첫 답 ${index + 1}: ${response.contentAsString}")
        }
        repeat(QuizService.NEW_VISITORS_PER_MINUTE - half) { index ->
            val response = mvc.markWithoutCookie()
            assertEquals(200, response.status, "읽음의 첫 표시 ${index + 1}: ${response.contentAsString}")
            assertTrue(response.getHeaders("Set-Cookie").any { it.startsWith("study_visitor=") }, "쿠키를 내리지 않았다 ${index + 1}")
        }
        assertEquals(QuizService.NEW_VISITORS_PER_MINUTE, records.visitorsByHash.size)

        val limited = mvc.markWithoutCookie()
        assertEquals(emptyList<String>(), limited.getHeaders("Set-Cookie"), "제한을 넘었는데 쿠키를 내렸다: ${limited.contentAsString}")
        assertEquals(QuizService.NEW_VISITORS_PER_MINUTE, records.visitorsByHash.size, "제한을 넘었는데 방문자를 만들었다")
        assertTrue(limited.status == 429 || (limited.status == 200 && data(limited)["marked_at"] == null),
            "제한을 넘은 요청이 저장된 것처럼 답했다: ${limited.status} ${limited.contentAsString}")

        val quizLimited = mvc.answerWithoutCookie(sha)
        assertEquals(false, data(quizLimited)["saved"], quizLimited.contentAsString)
        assertEquals("new_visitor_rate_limited", data(quizLimited)["not_saved_reason"], "읽음의 새 방문자도 퀴즈의 제한을 썼다")
    }
}
