package xyz.junproject.backend.practice.review

import org.springframework.mock.web.MockHttpServletResponse
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.chat.usecase.EscalatePort
import xyz.junproject.backend.chat.usecase.EscalateResult
import xyz.junproject.backend.practice.PracticeReviewBed
import xyz.junproject.backend.practice.usecase.PracticeSourcePort
import xyz.junproject.backend.practice.usecase.PracticeSubmission
import xyz.junproject.backend.practice.usecase.TreeEntry
import java.time.Instant
import java.util.Collections

/** 답을 정해 두는 Claude — 받은 프롬프트와 마감을 남긴다 */
class ScriptedClaude(
    @Volatile override var available: Boolean = true,
    @Volatile var reply: (String) -> EscalateResult = { answered(ReviewSamples.answer(issues = listOf(ReviewSamples.issue()))) },
) : EscalatePort {
    override val autoEscalation: Boolean get() = available
    val prompts: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val deadlines: MutableList<Instant> = Collections.synchronizedList(mutableListOf())

    override fun ask(requestId: String, prompt: String, deadline: Instant): EscalateResult {
        prompts += prompt
        deadlines += deadline
        return reply(prompt)
    }

    companion object {
        fun answered(text: String, truncated: Boolean = false): EscalateResult = EscalateResult.Answered(text, truncated)
    }
}

/** 폴더를 읽을 때마다 [onRead] 를 부르는 글 저장소 — 읽는 데 걸린 시간과 장애를 흉내 낸다 */
class HookedSource(private val delegate: PracticeSourcePort = ReviewSamples.source(), private val onRead: () -> Unit) : PracticeSourcePort by delegate {
    override fun listTree(commit: String, folder: String): List<TreeEntry> {
        onRead()
        return delegate.listTree(commit, folder)
    }
}

object ReviewRoutes {
    private val json = JsonMapper.builder().build()
    val REVIEW_FIELDS = setOf("summary", "good", "issues", "next", "dropped", "created_at")

    @Suppress("UNCHECKED_CAST")
    fun errorCode(response: MockHttpServletResponse): Any? =
        ((json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>)["error"] as Map<String, Any?>?)?.get("code")

    fun outcome(response: MockHttpServletResponse): Pair<Int, Any?> = response.status to errorCode(response)

    fun data(response: MockHttpServletResponse) = PracticeReviewBed.data(response)
    fun review(response: MockHttpServletResponse) = PracticeReviewBed.review(response)

    val PracticeSubmission.id get() = submissionId
}
