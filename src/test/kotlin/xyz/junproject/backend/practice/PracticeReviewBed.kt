package xyz.junproject.backend.practice

import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.chat.usecase.EscalatePort
import xyz.junproject.backend.owner.api.OwnerCookie
import xyz.junproject.backend.owner.domain.OwnerMark
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.practice.api.PracticeReviewController
import xyz.junproject.backend.practice.usecase.PracticeRecords
import xyz.junproject.backend.practice.usecase.PracticeReviewFixtures
import xyz.junproject.backend.practice.usecase.PracticeReviewService
import xyz.junproject.backend.practice.usecase.PracticeSourcePort
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.shared.api.GlobalErrorHandler
import jakarta.servlet.http.Cookie

/** 의견의 두 길을 HTTP 로 부르는 시험대 — 실제 컨트롤러와 서비스 위에 받은 기록 · 글 저장소 · Claude */
class PracticeReviewBed(
    records: PracticeRecords, val clock: MutableClock = MutableClock(PracticeTestBed.NOW), source: PracticeSourcePort = PracticeReviewFixtures.source(), claude: EscalatePort,
) : AutoCloseable {
    val logs = LogCapture()
    private val mockMvc = MockMvcBuilders
        .standaloneSetup(PracticeReviewController(PracticeReviewService(source, records, claude, clock, logs.requestLog), logs.requestLog,
            OwnerJudge(PracticeTestBed.OWNER_SECRET, clock, logs.requestLog)))
        .setControllerAdvice(GlobalErrorHandler(logs.requestLog)).build()
    private val ownerCookie = Cookie(OwnerCookie.NAME, OwnerMark.value(PracticeTestBed.OWNER_SECRET, PracticeTestBed.NOW.minusSeconds(3600).toEpochMilli()))

    fun get(id: Any, owner: Boolean = true) = perform(MockMvcRequestBuilders.get("/api/practice/submissions/$id/review"), owner)
    fun post(id: Any, owner: Boolean = true) = perform(MockMvcRequestBuilders.post("/api/practice/submissions/$id/review"), owner)

    private fun perform(builder: org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder, owner: Boolean): MockHttpServletResponse =
        mockMvc.perform(if (owner) builder.cookie(ownerCookie) else builder).andReturn().response

    override fun close() = logs.close()

    companion object {
        private val json = JsonMapper.builder().build()

        @Suppress("UNCHECKED_CAST")
        fun data(response: MockHttpServletResponse) = (json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>)["data"] as Map<String, Any?>

        @Suppress("UNCHECKED_CAST")
        fun review(response: MockHttpServletResponse) = data(response)["review"] as Map<String, Any?>?
    }
}
