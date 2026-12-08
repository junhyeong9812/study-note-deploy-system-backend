package xyz.junproject.backend.content.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.content.SectionTestConfiguration
import xyz.junproject.backend.content.SectionTestFakes
import xyz.junproject.backend.content.SectionTestFakes.fakes
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.quiz.opinion.TopicAgentFakes

/**
 * 꼴이 어긋난 학습 콘텐츠(`4-study.md`)가 있어도 그 주제의 글 · 절 · 채팅은 지금과 같다 — 명세 "조각 2 의 계약"
 * "꼴이 어긋난 주제는 콘텐츠가 없는 주제로 다룬다(WARN — 화면은 지금 그대로)". 예외가 읽기 길로 새지 않는다.
 * 같은 주제를 `4-study.md` 없이 · 꼴이 어긋난 `4-study.md` 와 함께 두고 같은 요청의 응답 · 모델이 받은 메시지를 견준다.
 * 실제 앱의 문맥에 가짜 글 저장소 · 가짜 로컬 모델을 둔다(S1 의 테스트와 같은 설정).
 */
@SpringBootTest(properties = [TopicAgentFakes.DATABASE_URL, TopicAgentFakes.DATABASE_USER, TopicAgentFakes.DATABASE_PASSWORD, TopicAgentFakes.REDIS_HEALTH_OFF])
@Import(SectionTestConfiguration::class)
class StudyContentMalformedUnchangedTest {

    companion object {
        const val TOPIC = "cs/os/01-kernel-and-user-mode"
        const val SUMMARY_PATH = "$TOPIC/2-summary.md"
        const val STUDY_PATH = "$TOPIC/4-study.md"
        val SUMMARY = "# 커널과 사용자 모드\n\n머리말\n\n## 1. 두 모드\n\n두 모드 본문\n\n### 정리\n\n첫 정리\n\n## 2. 모드 전환\n\n전환 본문\n"
        val QUESTIONS = "# 질문\n\n## 질문\n\n1. 커널 모드는 왜 있는가?\n"
        val ANSWERS = "## 정답\n\n### 1. 보호\n\n지킨다.\n"
        /** 꼴이 어긋난 콘텐츠 — 옛 꼴의 이름 · 없는 절 · 없는 번호 · 힌트 둘 · 통합 없음 · 닫히지 않은 울타리 */
        val MALFORMED_STUDY = "# $TOPIC — 학습\n\n## 절\n\n### 없는 절\n- 퀴즈: 99, Q99\n\n## 힌트\n\n### 99\n1. 하나\n2. 둘\n\n```\n### 닫히지 않은 울타리\n"
    }

    @Autowired private lateinit var context: WebApplicationContext
    private lateinit var mockMvc: MockMvc
    private lateinit var logs: LogCapture

    @BeforeEach
    fun prepare() {
        SectionTestFakes.reset()
        logs = LogCapture()
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    }

    @AfterEach
    fun close() = logs.close()

    private fun install(withStudy: Boolean) {
        val files = linkedMapOf(SUMMARY_PATH to SUMMARY, "$TOPIC/1-question.md" to QUESTIONS, "$TOPIC/3-answer.md" to ANSWERS)
        if (withStudy) files[STUDY_PATH] = MALFORMED_STUDY
        SectionTestFakes.install(files)
    }

    private fun assertSameResponse(expected: MockHttpServletResponse, actual: MockHttpServletResponse, what: String) {
        assertEquals(200, expected.status, "준비: $what 가 200 이 아니다 — ${expected.contentAsString}")
        assertEquals(expected.status, actual.status, "$what: 상태가 다르다 — ${actual.getContentAsString(Charsets.UTF_8)}")
        assertEquals(expected.getContentAsString(Charsets.UTF_8), actual.getContentAsString(Charsets.UTF_8), "$what: 본문이 다르다")
    }

    @Test
    fun `꼴이 어긋난 4-study 가 있어도 그 주제의 정리 글 읽기는 지금과 같다`() {
        install(withStudy = false)
        val expected = SectionTestFakes.document(mockMvc, SUMMARY_PATH)
        install(withStudy = true)
        assertSameResponse(expected, SectionTestFakes.document(mockMvc, SUMMARY_PATH), "/api/doc")
    }

    @Test
    fun `꼴이 어긋난 4-study 가 있어도 그 주제의 절 읽기는 지금과 같다`() {
        install(withStudy = false)
        val expected = SectionTestFakes.sections(mockMvc, SUMMARY_PATH)
        install(withStudy = true)
        assertSameResponse(expected, SectionTestFakes.sections(mockMvc, SUMMARY_PATH), "/api/doc/sections")
    }

    /** 채팅 한 번 — done 으로 끝나고 기록 두 줄이 쓰일 때까지 기다린 뒤 모델이 받은 메시지를 돌려준다(다음 채팅에 기록이 끼지 않게 처음으로 돌린다) */
    private fun chatMessages(): List<Map<String, String>> {
        val before = fakes.redis.lists.values.sumOf { it.size }
        val response = SectionTestFakes.chat(mockMvc, SUMMARY_PATH, "커널 모드는 왜 있나?", SectionTestFakes.sessionCookie)
        assertEquals(200, response.status, response.body)
        assertTrue(response.has("done") && !response.has("error"), "채팅이 done 으로 끝나지 않았다: ${response.body}")
        val waitUntil = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < waitUntil && fakes.redis.lists.values.sumOf { it.size } < before + 2) Thread.sleep(5)
        val messages = SectionTestFakes.lastMessages()
        SectionTestFakes.reset()
        return messages
    }

    @Test
    fun `꼴이 어긋난 4-study 가 있어도 그 주제의 정리 글로 묻는 채팅은 모델에 같은 메시지를 보낸다`() {
        install(withStudy = false)
        val expected = chatMessages()
        install(withStudy = true)
        assertEquals(expected, chatMessages())
    }
}
