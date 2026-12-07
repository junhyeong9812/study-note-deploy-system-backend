package xyz.junproject.backend.chat

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.chat.usecase.LlmUnreachable
import xyz.junproject.backend.content.SectionTestConfiguration
import xyz.junproject.backend.content.SectionTestFakes
import xyz.junproject.backend.content.SectionTestFakes.DOCUMENT_BUDGET
import xyz.junproject.backend.content.SectionTestFakes.HISTORY_ITEM_BUDGET
import xyz.junproject.backend.content.SectionTestFakes.MESSAGE_BUDGET
import xyz.junproject.backend.content.SectionTestFakes.PREVIOUS_END_MARK
import xyz.junproject.backend.content.SectionTestFakes.PROMPT_LEAD
import xyz.junproject.backend.content.SectionTestFakes.SECTION_CUT_NOTICE
import xyz.junproject.backend.content.SectionTestFakes.SECTION_GUIDE_LINE
import xyz.junproject.backend.content.SectionTestFakes.SESSION
import xyz.junproject.backend.content.SectionTestFakes.SYSTEM_GUIDE
import xyz.junproject.backend.content.SectionTestFakes.TABLE_OF_CONTENTS_MARK
import xyz.junproject.backend.content.SectionTestFakes.codePoints
import xyz.junproject.backend.content.SectionTestFakes.fakes
import xyz.junproject.backend.content.SectionTestFakes.lastMessages
import xyz.junproject.backend.content.SectionTestFakes.messageCodePoints
import xyz.junproject.backend.content.SectionTestFakes.sessionCookie
import xyz.junproject.backend.content.SectionTestFakes.systemOf
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.quiz.opinion.SseReading
import xyz.junproject.backend.quiz.opinion.StreamedResponse
import xyz.junproject.backend.quiz.opinion.TopicAgentFakes
import java.net.ConnectException

/**
 * 채팅의 절 단위 질의와 글자의 예산 — 명세 "조각 1 의 계약" backend 3 · 4 와 S1 의 불변식 표.
 * - `POST /api/chat` · `/api/chat/escalate` 의 본문에 선택 칸 `section_id`.
 * - 절을 고른 요청: system = 지시(+ 한 줄) + `[문서: <경로> — 지금 보는 절: <제목>]` + `[이 글의 목차]`(600 코드 포인트까지) +
 *   `[앞 절의 끝]`(바로 앞 절 본문의 끝 300 코드 포인트 · 첫 절이면 없다) + `[지금 보는 절: <제목>]` + 그 절의 글(넘치면 `(절이 길어 뒤는 싣지 못했다)`).
 * - 절을 고르지 않은 요청: 지금의 꼴 — 글의 앞부분 · 몫만 줄인다. 모르는 `section_id` 는 고르지 않은 요청으로 답하고 WARN.
 * - 로컬 모델에 가는 메시지 전체 ≤ 4,000 코드 포인트: 지시와 질문은 그대로 → 글의 몫(절 · 목차 · 앞 절의 끝 · 함께 보는 글 · 진행 조각) ≤ 3,400 →
 *   남는 몫에 기록을 최근 것부터 통째로(한 항목 600 까지 · 들지 않으면 그 앞은 버린다 · 10항목 상한). 글의 몫이 1,500 아래면 기록을 싣지 않는다.
 * - Claude 의 프롬프트는 지금의 몫 그대로 — 절을 고르면 `[지금 보는 절: <제목>]` 한 줄을 문서 앞에.
 * - 기록의 키는 `chat:{세션}:{경로}` 그대로 · 로그에 절의 글 · 제목의 글자가 없다.
 * 실제 앱의 문맥에 가짜 로컬 모델(받은 메시지를 남긴다) · 가짜 Claude · 가짜 글 저장소 · 메모리 Redis · 가짜 진행 조각을 두고 HTTP 로만 본다.
 * 절의 `id` 는 `GET /api/doc/sections` 로 묻는다(채팅과 API 가 같은 나누기를 쓴다).
 */
@SpringBootTest(properties = [TopicAgentFakes.DATABASE_URL, TopicAgentFakes.DATABASE_USER, TopicAgentFakes.DATABASE_PASSWORD, TopicAgentFakes.REDIS_HEALTH_OFF])
@Import(SectionTestConfiguration::class)
class ChatSectionBudgetTest {

    companion object {
        const val PATH = "cs/os/01-process/2-summary.md"
        const val COMPANION_PATH = "cs/os/02-thread/2-summary.md"
        const val QUESTION = "질문"

        /** 절 다섯(intro · ## 셋 · ### 하나) — 절마다 알아볼 표지 */
        val FIRST_SECTION = "## 첫 절\n\nFIRST-BODY-START " + "가".repeat(800) + " FIRST-BODY-END\n\n"
        val SECOND_SECTION = "## 둘째 절\n\nSECOND-BODY-START 둘째 본문 SECOND-BODY-END\n\n"
        val CHAT_DOC = "# 프로세스\n\n머리말 INTRO-BODY-MARK\n\n" + FIRST_SECTION + SECOND_SECTION +
            "### 둘째 아래\n\nSUB-BODY-MARK 아래 본문\n\n" + "## 셋째 절\n\nTHIRD-BODY-MARK 셋째 본문\n"
        val CHAT_TITLES = listOf("첫 절", "둘째 절", "둘째 아래", "셋째 절")

        const val EMOJI = "😀"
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

    private fun chat(question: String = QUESTION, sectionId: Any? = SectionTestFakes.absent, companion: String? = null,
                     path: String = PATH, visitor: Boolean = false, owner: Boolean = false): StreamedResponse {
        val cookies = buildList {
            add(sessionCookie)
            if (visitor) add(SectionTestFakes.visitorCookie)
            if (owner) add(TopicAgentFakes.ownerCookie)
        }.toTypedArray()
        return recorded { SectionTestFakes.chat(mockMvc, path, question, *cookies, sectionId = sectionId, companionDocPath = companion) }
    }

    /**
     * 채팅은 done 을 보낸 뒤에 기록을 쓴다 — done 으로 끝난 채팅은 그 기록(질문 · 답 두 줄)이 생길 때까지 최대 2초 기다린다
     * (다음 단계의 `fakes.redis.clear()` 뒤에 늦은 기록이 끼어들거나, 기록을 읽는 동안 쓰이지 않게)
     */
    private fun recorded(send: () -> StreamedResponse): StreamedResponse {
        val before = fakes.redis.lists.values.sumOf { it.size }
        val response = send()
        if (response.has("done")) {
            val waitUntil = System.currentTimeMillis() + 2_000
            while (System.currentTimeMillis() < waitUntil && fakes.redis.lists.values.sumOf { it.size } < before + 2) Thread.sleep(5)
            // 기다림이 결함을 가리지 않게 — done 으로 끝난 채팅은 기록을 꼭 두 줄(질문 · 답) 더한다
            assertEquals(before + 2, fakes.redis.lists.values.sumOf { it.size }, "done 으로 끝난 채팅이 기록을 두 줄 더하지 않았다")
        }
        return response
    }

    private fun assertDone(response: StreamedResponse) {
        assertEquals(200, response.status, response.body)
        assertTrue(response.has("done"), "채팅이 done 으로 끝나지 않았다: ${response.body}")
        assertFalse(response.has("error"), "채팅이 오류로 끝났다: ${response.body}")
    }

    private fun sectionId(title: String, path: String = PATH) = SectionTestFakes.sectionIdOf(mockMvc, path, title)

    /** 기능 전의 system 꼴 — 글 하나(함께 보는 글 · 진행 조각이 있으면 그 뒤에) */
    private fun currentSystem(document: String, companion: String? = null, fragment: String? = null, path: String = PATH) =
        "$SYSTEM_GUIDE\n\n[문서: $path]\n$document" + (if (companion == null) "" else "\n\n[문서: $COMPANION_PATH]\n$companion") +
            (if (fragment == null) "" else "\n\n$fragment")

    /** system 에서 [from] 표지 뒤 · 다음 표지 앞의 글 */
    private fun partAfter(system: String, from: String): String {
        val start = system.indexOf(from)
        assertTrue(start >= 0, "system 에 $from 이 없다: ${system.take(500)}")
        val rest = system.substring(start + from.length)
        val ends = listOf(PREVIOUS_END_MARK, "[지금 보는 절:", "[문서:", TABLE_OF_CONTENTS_MARK).map { rest.indexOf(it) }.filter { it >= 0 }
        return rest.substring(0, ends.minOrNull() ?: rest.length).trim()
    }

    // ── 절을 고른 요청 ───────────────────────────────────

    @Test
    fun `절을 고르면 system 이 지시로 시작하고 문서 머리와 목차와 앞 절의 끝과 그 절의 글을 차례로 담는다`() {
        SectionTestFakes.install(mapOf(PATH to CHAT_DOC))
        val response = chat(sectionId = sectionId("둘째 절"))
        assertDone(response)
        val messages = lastMessages()
        val system = systemOf(messages)
        assertTrue(system.startsWith(SYSTEM_GUIDE), "지시로 시작하지 않는다: ${system.take(300)}")
        assertTrue(system.contains(SECTION_GUIDE_LINE), "지시에 절의 한 줄이 없다: ${system.take(400)}")

        val documentHead = system.indexOf("[문서: $PATH — 지금 보는 절: 둘째 절]")
        val tableOfContents = system.indexOf(TABLE_OF_CONTENTS_MARK)
        val previousEnd = system.indexOf(PREVIOUS_END_MARK)
        val currentMark = system.indexOf("[지금 보는 절: 둘째 절]")
        val sectionBody = system.indexOf("SECOND-BODY-START 둘째 본문 SECOND-BODY-END")
        assertTrue(documentHead >= 0, "문서 머리가 없다: $system")
        assertTrue(tableOfContents >= 0, "목차가 없다: $system")
        assertTrue(previousEnd >= 0, "앞 절의 끝이 없다: $system")
        assertTrue(currentMark >= 0, "지금 보는 절의 표지가 없다: $system")
        assertTrue(sectionBody >= 0, "고른 절의 글이 없다: $system")
        assertTrue(documentHead < tableOfContents && tableOfContents < previousEnd && previousEnd < currentMark && currentMark < sectionBody,
            "차례가 계약과 다르다: 문서 $documentHead · 목차 $tableOfContents · 앞 절 $previousEnd · 표지 $currentMark · 절 $sectionBody")

        val contents = partAfter(system, TABLE_OF_CONTENTS_MARK)
        CHAT_TITLES.forEach { title -> assertTrue(contents.contains(title), "목차에 '$title' 이 없다: $contents") }

        // 앞 절 본문의 끝(300 코드 포인트) — 끝은 있고 앞머리는 없다
        val previous = partAfter(system, PREVIOUS_END_MARK)
        assertTrue(previous.contains("FIRST-BODY-END"), "앞 절의 끝이 아니다: $previous")
        assertTrue(codePoints(previous) <= 300, "앞 절의 끝이 300 코드 포인트를 넘는다: ${codePoints(previous)}")

        // 다른 절의 본문은 없다(목차의 제목만)
        listOf("FIRST-BODY-START", "INTRO-BODY-MARK", "SUB-BODY-MARK", "THIRD-BODY-MARK").forEach { marker ->
            assertFalse(messages.any { it["content"].orEmpty().contains(marker) }, "다른 절의 본문($marker)이 실렸다: $system")
        }
        assertEquals(mapOf("role" to "user", "content" to QUESTION), messages.last(), "새 질문이 마지막이 아니다")
        assertTrue(messageCodePoints(messages) <= MESSAGE_BUDGET, "메시지가 4000 코드 포인트를 넘는다: ${messageCodePoints(messages)}")
    }

    @Test
    fun `첫 절을 고르면 앞 절의 끝이 없다`() {
        SectionTestFakes.install(mapOf(PATH to CHAT_DOC))
        assertDone(chat(sectionId = "intro"))
        val system = systemOf(lastMessages())
        assertTrue(system.contains("[지금 보는 절:"), "절을 고른 꼴이 아니다: ${system.take(300)}")
        assertTrue(system.contains("INTRO-BODY-MARK"), "고른 절(intro)의 글이 없다: $system")
        assertFalse(system.contains(PREVIOUS_END_MARK), "첫 절인데 앞 절의 끝이 있다: $system")
    }

    @Test
    fun `앞 절의 끝은 코드 포인트로 300 이다`() {
        val document = "# 짝 글자\n\n## 앞 절\n\n" + EMOJI.repeat(1_000) + "\n\n## 뒤 절\n\nAFTER-BODY\n"
        SectionTestFakes.install(mapOf(PATH to document))
        assertDone(chat(sectionId = sectionId("뒤 절")))
        val system = systemOf(lastMessages())
        val previous = partAfter(system, PREVIOUS_END_MARK)
        val emojiCount = previous.codePoints().filter { it == EMOJI.codePointAt(0) }.count().toInt()
        assertTrue(emojiCount in 290..300, "앞 절의 끝이 300 코드 포인트가 아니다(짝 글자 $emojiCount 개)")
        assertTrue(SectionTestFakes.strictlyEncodable(system), "짝 글자를 갈랐다")
    }

    @Test
    fun `절이 3400 을 넘으면 뒤를 자르고 한 줄을 붙인다`() {
        val document = "# 긴 절\n\n## 앞 절\n\n앞 본문\n\n## 긴 절\n\nSECTION-FIRST-LINE\n" + "다".repeat(5_000) + "\nSECTION-END-MARK\n\n## 뒤 절\n\nAFTER-BODY-MARK\n"
        SectionTestFakes.install(mapOf(PATH to document))
        assertDone(chat(sectionId = sectionId("긴 절")))
        val messages = lastMessages()
        val system = systemOf(messages)
        assertTrue(system.startsWith(SYSTEM_GUIDE), system.take(300))
        assertTrue(system.contains("SECTION-FIRST-LINE"), "고른 절의 첫 줄이 없다")
        assertFalse(system.contains("SECTION-END-MARK"), "넘치는 절의 뒤를 자르지 않았다")
        assertTrue(system.contains(SECTION_CUT_NOTICE), "자름의 한 줄이 없다")
        assertTrue(system.count { it == '다' } <= DOCUMENT_BUDGET, "절의 글이 3400 을 넘는다: ${system.count { it == '다' }}")
        assertFalse(system.contains("AFTER-BODY-MARK"), "다른 절의 본문이 실렸다")
        assertTrue(messageCodePoints(messages) <= MESSAGE_BUDGET, "${messageCodePoints(messages)}")
    }

    @Test
    fun `목차는 600 코드 포인트까지다`() {
        val document = "# 많은 절\n\n" + (1..60).joinToString("") { number -> "## 목차 제목 번호 %02d 입니다\n\n본문 %02d\n\n".format(number, number) }
        SectionTestFakes.install(mapOf(PATH to document))
        assertDone(chat(sectionId = sectionId("목차 제목 번호 30 입니다")))
        val system = systemOf(lastMessages())
        val contents = partAfter(system, TABLE_OF_CONTENTS_MARK)
        assertTrue(contents.isNotEmpty(), "목차가 비었다")
        assertTrue(codePoints(contents) <= 600, "목차가 600 코드 포인트를 넘는다: ${codePoints(contents)}")
        assertTrue(system.contains("본문 30"), "고른 절의 글이 없다")
    }

    // ── 절을 고르지 않은 요청 ─────────────────────────────

    @Test
    fun `절을 고르지 않고 글이 짧으면 메시지가 기능 전과 글자까지 같다`() {
        val document = "# 짧은 글\n\n## 가\n\n본문\n"
        val companion = "# 함께 보는 글\n\n짧다\n"
        val fragment = "[학습자의 진행]\n짧은 진행 조각"
        SectionTestFakes.install(mapOf(PATH to document, COMPANION_PATH to companion))

        assertDone(chat())
        assertEquals(listOf(mapOf("role" to "system", "content" to currentSystem(document)), mapOf("role" to "user", "content" to QUESTION)),
            lastMessages(), "글 하나")

        fakes.redis.clear()
        assertDone(chat(companion = COMPANION_PATH))
        assertEquals(currentSystem(document, companion = companion), systemOf(lastMessages()), "함께 보는 글")

        fakes.redis.clear()
        SectionTestFakes.learnerProgress.fragment = fragment
        assertDone(chat(visitor = true))
        assertEquals(currentSystem(document, fragment = fragment), systemOf(lastMessages()), "진행 조각")

        // 짧은 기록 둘은 그대로 실린다(지금의 꼴)
        fakes.redis.clear()
        SectionTestFakes.learnerProgress.fragment = null
        SectionTestFakes.putHistory(PATH, listOf("앞 질문", "앞 답"))
        assertDone(chat())
        assertEquals(listOf(
            mapOf("role" to "system", "content" to currentSystem(document)),
            mapOf("role" to "user", "content" to "앞 질문"),
            mapOf("role" to "assistant", "content" to "앞 답"),
            mapOf("role" to "user", "content" to QUESTION),
        ), lastMessages(), "짧은 기록")
    }

    @Test
    fun `절을 고르지 않으면 긴 글의 앞부분이 글의 몫 3400 까지 실린다`() {
        val document = "DOC-FIRST-LINE 글의 첫 줄\n" + "가".repeat(15_000)
        SectionTestFakes.install(mapOf(PATH to document))
        assertDone(chat())
        val messages = lastMessages()
        val system = systemOf(messages)
        assertTrue(system.startsWith("$SYSTEM_GUIDE\n\n[문서: $PATH]\nDOC-FIRST-LINE 글의 첫 줄\n"), "지시 · 문서 머리 · 글의 앞이 지금의 꼴이 아니다: ${system.take(200)}")
        val loaded = system.count { it == '가' }
        assertTrue(loaded <= DOCUMENT_BUDGET, "글의 몫이 3400 을 넘는다: $loaded")
        assertTrue(messageCodePoints(messages) <= MESSAGE_BUDGET, "${messageCodePoints(messages)}")
        assertFalse(system.contains(TABLE_OF_CONTENTS_MARK), "절을 고르지 않았는데 목차가 있다")
    }

    @Test
    fun `짝 글자로 채운 글도 코드 포인트로 센다`() {
        val document = "DOC-FIRST-LINE\n" + EMOJI.repeat(10_000)
        SectionTestFakes.install(mapOf(PATH to document))
        assertDone(chat())
        val messages = lastMessages()
        val system = systemOf(messages)
        val loaded = system.codePoints().filter { it == EMOJI.codePointAt(0) }.count().toInt()
        assertTrue(loaded <= DOCUMENT_BUDGET, "글의 몫이 3400 코드 포인트를 넘는다: $loaded")
        // UTF-16 의 글자 수로 세면 몫의 절반(1,700)쯤만 싣는다
        assertTrue(loaded > 3_000, "글의 몫을 코드 포인트로 세지 않았다: 짝 글자 $loaded 개")
        assertTrue(messageCodePoints(messages) <= MESSAGE_BUDGET, "${messageCodePoints(messages)}")
        assertTrue(SectionTestFakes.strictlyEncodable(system), "짝 글자를 갈랐다")
    }

    // ── 4,000 코드 포인트의 상한 ──────────────────────────

    private val longHistory = (1..10).map { number -> "H$number-" + "나".repeat(1_500) }

    private data class Load(val messages: List<Map<String, String>>, val question: String)

    private fun budgetRun(question: String, history: Boolean, companion: Boolean, progress: Boolean, sectionId: String? = null): Load {
        fakes.redis.clear()
        if (history) SectionTestFakes.putHistory(PATH, longHistory)
        SectionTestFakes.learnerProgress.fragment = if (progress) "[학습자의 진행]\n" + "ㅍ".repeat(1_480) else null
        assertDone(chat(question = question, sectionId = sectionId ?: SectionTestFakes.absent,
            companion = if (companion) COMPANION_PATH else null, visitor = progress))
        return Load(lastMessages(), question)
    }

    private fun assertWithinBudget(load: Load, what: String, documentLetters: (String) -> Int, firstLine: String) {
        val messages = load.messages
        val system = systemOf(messages)
        assertTrue(messageCodePoints(messages) <= MESSAGE_BUDGET, "($what) 메시지 합이 4000 코드 포인트를 넘는다: ${messageCodePoints(messages)}")
        assertTrue(system.startsWith(SYSTEM_GUIDE), "($what) 지시가 잘렸다")
        assertTrue(system.contains(firstLine), "($what) 글의 머리($firstLine)가 없다")
        assertEquals(mapOf("role" to "user", "content" to load.question), messages.last(), "($what) 질문이 잘렸거나 마지막이 아니다")
        val letters = documentLetters(system) + system.count { it == 'ㅍ' } + system.count { it == 'ㅊ' }
        assertTrue(letters <= DOCUMENT_BUDGET, "($what) 글의 몫(글 + 함께 보는 글 + 진행 조각)이 3400 을 넘는다: $letters")
        assertTrue(SectionTestFakes.strictlyEncodable(system), "($what) 짝 글자를 갈랐다")
    }

    @Test
    fun `절을 고르지 않은 요청의 메시지 합은 긴 글 긴 기록 긴 질문 함께 보는 글 진행 조각의 어느 조합에서도 4000 코드 포인트 이하다`() {
        val documents = mapOf(
            "짧은 글" to "DOC-FIRST-LINE 짧은 글\n",
            "긴 글" to "DOC-FIRST-LINE\n" + "가".repeat(15_000),
            "짝 글자의 글" to "DOC-FIRST-LINE\n" + EMOJI.repeat(10_000),
        )
        documents.forEach { (documentName, document) ->
            SectionTestFakes.install(mapOf(PATH to document, COMPANION_PATH to "COMPANION-FIRST\n" + "ㅊ".repeat(15_000)))
            for (question in listOf(QUESTION, "q".repeat(2_000))) for (history in listOf(false, true))
                for (companion in listOf(false, true)) for (progress in listOf(false, true)) {
                    val what = "$documentName · 질문 ${question.length} · 기록 $history · 함께 $companion · 진행 $progress"
                    assertWithinBudget(budgetRun(question, history, companion, progress), what,
                        { system -> system.count { it == '가' } + system.codePoints().filter { it == EMOJI.codePointAt(0) }.count().toInt() }, "DOC-FIRST-LINE")
                }
        }
    }

    @Test
    fun `절을 고른 요청의 메시지 합도 어느 조합에서나 4000 코드 포인트 이하이고 고른 절의 첫 줄이 남는다`() {
        val document = "# 글\n\n## 앞 절\n\n" + "ㅁ".repeat(500) + "\n\n## 고른 절\n\nSECTION-FIRST-LINE\n" + "다".repeat(5_000) +
            "\nSECTION-END-MARK\n\n## 뒤 절\n\nAFTER-BODY-MARK\n"
        SectionTestFakes.install(mapOf(PATH to document, COMPANION_PATH to "COMPANION-FIRST\n" + "ㅊ".repeat(15_000)))
        val chosen = sectionId("고른 절")
        for (question in listOf(QUESTION, "q".repeat(2_000))) for (history in listOf(false, true))
            for (companion in listOf(false, true)) for (progress in listOf(false, true)) {
                val what = "절 · 질문 ${question.length} · 기록 $history · 함께 $companion · 진행 $progress"
                val load = budgetRun(question, history, companion, progress, chosen)
                assertWithinBudget(load, what, { system -> system.count { it == '다' } + system.count { it == 'ㅁ' } }, "SECTION-FIRST-LINE")
                assertFalse(systemOf(load.messages).contains("AFTER-BODY-MARK"), "($what) 다른 절의 본문이 실렸다")
            }
    }

    @Test
    fun `절을 고르면 고른 절이 먼저이고 함께 보는 글은 남는 몫을 쓴다`() {
        val document = "# 글\n\n## 고른 절\n\nSECTION-FIRST-LINE\n" + "다".repeat(2_000) + "\nSECTION-END-MARK\n\n## 뒤 절\n\n뒤 본문\n"
        SectionTestFakes.install(mapOf(PATH to document, COMPANION_PATH to "COMPANION-FIRST\n" + "ㅊ".repeat(15_000)))
        assertDone(chat(sectionId = sectionId("고른 절"), companion = COMPANION_PATH))
        val messages = lastMessages()
        val system = systemOf(messages)
        assertTrue(system.contains("SECTION-END-MARK"), "고른 절이 잘렸다(함께 보는 글이 먼저 몫을 썼다)")
        assertFalse(system.contains(SECTION_CUT_NOTICE), "고른 절을 잘랐다")
        // 지시문에도 '다'가 있다 — 지금 보는 절의 표지 뒤의 글에서만 센다
        assertEquals(2_000, system.substringAfter("[지금 보는 절:").count { it == '다' }, "고른 절의 글을 다 싣지 않았다")
        val companionLetters = system.count { it == 'ㅊ' }
        assertTrue(2_000 + companionLetters <= DOCUMENT_BUDGET, "글의 몫이 3400 을 넘는다: 절 2000 + 함께 $companionLetters")
        assertTrue(messageCodePoints(messages) <= MESSAGE_BUDGET, "${messageCodePoints(messages)}")
    }

    // ── 기록의 차례 ───────────────────────────────────────

    /** 메시지 가운데 기록(system 뒤 · 질문 앞) */
    private fun historyPart(messages: List<Map<String, String>>): List<Map<String, String>> =
        messages.drop(1).dropLast(1).also { assertEquals("system", messages.first()["role"]) }

    /** 기록 항목의 번호(`H<n>-` 의 n · 작은 항목은 `S<n>-`) */
    private fun numberOf(content: String): Int = Regex("^[HSB](\\d+)-").find(content)?.groupValues?.get(1)?.toInt()
        ?: fail("기록 항목의 번호가 없다: ${content.take(30)}")

    @Test
    fun `기록은 최근 것부터 통째로 들어가고 한 항목은 600 코드 포인트까지이며 시간순 그대로다`() {
        SectionTestFakes.install(mapOf(PATH to "# 짧은 글\n"))
        SectionTestFakes.putHistory(PATH, longHistory)
        assertDone(chat())
        val messages = lastMessages()
        val included = historyPart(messages)
        val numbers = included.map { numberOf(it["content"].orEmpty()) }
        assertTrue(numbers.size >= 5, "남는 몫이 넉넉한데 기록이 적게 들었다: $numbers")
        assertEquals((11 - numbers.size..10).toList(), numbers, "최근 것부터 이어진 묶음이 시간순이 아니다")
        included.forEachIndexed { index, item ->
            assertTrue(codePoints(item["content"].orEmpty()) <= HISTORY_ITEM_BUDGET, "($index) 기록 한 항목이 600 코드 포인트를 넘는다: ${codePoints(item["content"].orEmpty())}")
            assertEquals(if (numbers[index] % 2 == 1) "user" else "assistant", item["role"], "($index) 역할이 바뀌었다")
        }
        assertTrue(messageCodePoints(messages) <= MESSAGE_BUDGET, "${messageCodePoints(messages)}")
    }

    @Test
    fun `들어가지 않는 기록의 앞은 버린다 - 가운데가 빠지지 않는다`() {
        // 긴 글이 몫 3,400 을 다 쓰면 기록에 남는 몫은 500 코드 포인트 안팎 — 큰 항목(600)은 들지 않는다
        SectionTestFakes.install(mapOf(PATH to "DOC-FIRST-LINE\n" + "가".repeat(15_000)))
        val history = (1..4).map { "S$it-짧은 기록" } + listOf("B5-" + "나".repeat(1_500)) + (6..9).map { "S$it-짧은 기록" }
        SectionTestFakes.putHistory(PATH, history)
        assertDone(chat())
        val numbers = historyPart(lastMessages()).map { numberOf(it["content"].orEmpty()) }
        // 리뷰 반영: 기록은 user 로 시작한다 — 담긴 묶음 6 ~ 9 의 맨 앞(S6 · assistant)이 빠진다
        assertEquals(listOf(7, 8, 9), numbers, "큰 항목 앞의 기록을 실었거나(가운데가 빠짐) 뒤의 기록을 뺐다")
    }

    @Test
    fun `기록은 열 항목이 상한이다`() {
        SectionTestFakes.install(mapOf(PATH to "# 짧은 글\n"))
        SectionTestFakes.putHistory(PATH, (1..12).map { "S$it-짧은 기록" })
        assertDone(chat())
        assertEquals((3..12).toList(), historyPart(lastMessages()).map { numberOf(it["content"].orEmpty()) })
    }

    @Test
    fun `질문이 길어 글의 몫이 1500 아래로 내려가면 기록을 싣지 않는다`() {
        val longPath = "cs/" + "p".repeat(1_000) + "/2-summary.md"
        val question = "q".repeat(2_000)
        SectionTestFakes.install(mapOf(PATH to "# 짧은 글\n", longPath to "# 짧은 글\n"))

        // 대조: 경로가 짧으면 글의 몫(4000 − 지시 − 질문)이 1500 이상이라 짧은 기록이 실린다
        SectionTestFakes.putHistory(PATH, listOf("S1-앞 질문", "S2-앞 답"))
        assertDone(chat(question = question))
        assertEquals(listOf(1, 2), historyPart(lastMessages()).map { numberOf(it["content"].orEmpty()) }, "대조: 짧은 기록이 실리지 않았다")

        fakes.redis.clear()
        SectionTestFakes.putHistory(longPath, listOf("S1-앞 질문", "S2-앞 답"))
        assertDone(chat(question = question, path = longPath))
        val messages = lastMessages()
        assertEquals(2, messages.size, "글의 몫이 1500 아래인데 기록을 실었다: ${messages.map { it["role"] }}")
        assertEquals(mapOf("role" to "user", "content" to question), messages.last(), "질문을 잘랐다")
        assertTrue(messageCodePoints(messages) <= MESSAGE_BUDGET, "${messageCodePoints(messages)}")
    }

    // ── 모르는 section_id ─────────────────────────────────

    /** 그 요청의 WARN 줄 — 요청 로그의 줄은 `<요청 id>:<서버>:<글>` 로 시작한다(다른 문맥의 배경 스레드가 남기는 WARN 은 세지 않는다) */
    private fun warningsOf(requestId: String) = logs.lines.filter { it.startsWith("WARN ") && it.contains("$requestId:") }

    @Test
    fun `모르는 section_id 는 절을 고르지 않은 요청과 같은 메시지로 답하고 WARN 을 남긴다`() {
        SectionTestFakes.install(mapOf(PATH to CHAT_DOC))
        assertDone(recorded { SectionTestFakes.chat(mockMvc, PATH, QUESTION, sessionCookie, requestId = "req-section-plain") })
        val baseline = lastMessages()
        assertTrue(warningsOf("req-section-plain").isEmpty(), "대조: 절을 고르지 않은 요청에 WARN 이 있다: ${warningsOf("req-section-plain")}")

        fakes.redis.clear()
        assertDone(recorded { SectionTestFakes.chat(mockMvc, PATH, QUESTION, sessionCookie, sectionId = "deadbeef", requestId = "req-section-unknown") })
        assertEquals(baseline, lastMessages(), "모르는 절의 메시지가 절을 고르지 않은 요청과 다르다")
        assertTrue(warningsOf("req-section-unknown").isNotEmpty(), "모르는 절에 WARN 이 없다: ${logs.lines.takeLast(5)}")
    }

    @Test
    fun `section_id 의 꼴이 틀려도 채팅은 절을 고르지 않은 요청으로 답한다`() {
        SectionTestFakes.install(mapOf(PATH to CHAT_DOC))
        assertDone(chat())
        val baseline = lastMessages()
        listOf<Any?>(null, "", "x".repeat(10_000), "\u0000\n\r\t제어 글자", "../intro", "INTRO").forEach { value ->
            fakes.redis.clear()
            val response = chat(sectionId = value)
            assertDone(response)
            assertEquals(baseline, lastMessages(), "(${value.toString().take(20)}) 메시지가 절을 고르지 않은 요청과 다르다")
        }
    }

    // ── Claude 의 프롬프트 ────────────────────────────────

    private fun button(sectionId: Any? = SectionTestFakes.absent): String {
        fakes.redis.clear()
        val response = SectionTestFakes.escalate(mockMvc, PATH, QUESTION, sessionCookie, TopicAgentFakes.ownerCookie, sectionId = sectionId)
        assertEquals(200, response.status, response.contentAsString)
        return fakes.escalate.prompts.last()
    }

    @Test
    fun `단추의 프롬프트는 절을 고르지 않으면 기능 전과 같고 고르면 지금 보는 절의 한 줄이 문서 앞에 더해질 뿐이다`() {
        val line = "[지금 보는 절: 둘째 절]"
        listOf(CHAT_DOC, CHAT_DOC + "X".repeat(50_000)).forEach { document ->
            SectionTestFakes.install(mapOf(PATH to document))
            val plain = button()
            if (document == CHAT_DOC) assertEquals("$PROMPT_LEAD\n[문서: $PATH]\n$CHAT_DOC\n\n[이전 대화]\n\n\n[질문]\n$QUESTION", plain, "고르지 않은 프롬프트가 지금의 꼴이 아니다")
            assertEquals(plain, button(sectionId = "deadbeef"), "모르는 절의 프롬프트가 고르지 않은 것과 다르다")

            val chosen = button(sectionId = sectionId("둘째 절"))
            assertTrue(chosen.contains(line), "절을 고른 프롬프트에 한 줄이 없다: ${chosen.take(300)}")
            assertTrue(chosen.indexOf(line) < chosen.indexOf("# 프로세스\n"), "한 줄이 문서 앞이 아니다")
            assertEquals(plain, chosen.replace("$line\n", ""), "한 줄 밖의 것(몫 · 꼴)이 바뀌었다 — 글 ${document.length}자")
        }
    }

    @Test
    fun `자동 넘김의 프롬프트에도 절을 고르면 지금 보는 절의 한 줄이 있다`() {
        SectionTestFakes.install(mapOf(PATH to CHAT_DOC))
        fakes.chatStream.behave = { _, _ -> throw LlmUnreachable(ConnectException("refused"), neverConnected = true) }
        val id = sectionId("둘째 절")
        val response = chat(sectionId = id, owner = true)
        assertTrue(response.has("escalated") && response.has("done"), response.body)
        val prompt = fakes.escalate.prompts.last()
        assertTrue(prompt.contains("[지금 보는 절: 둘째 절]"), "자동 넘김의 프롬프트에 한 줄이 없다: ${prompt.take(300)}")
        assertEquals("$PROMPT_LEAD\n[문서: $PATH]\n$CHAT_DOC\n\n[이전 대화]\n\n\n[질문]\n$QUESTION", prompt.replace("[지금 보는 절: 둘째 절]\n", ""))
    }

    @Test
    fun `api chat escalate 도 section_id 를 받는다`() {
        SectionTestFakes.install(mapOf(PATH to CHAT_DOC))
        val prompt = button(sectionId = sectionId("셋째 절"))
        assertTrue(prompt.contains("[지금 보는 절: 셋째 절]"), "단추가 section_id 를 받지 않았다: ${prompt.take(300)}")
    }

    // ── 기록의 키 · 저장 ──────────────────────────────────

    @Test
    fun `절이 달라도 기록의 키는 세션과 글 하나이고 저장되는 기록에 목차와 절의 글이 없다`() {
        SectionTestFakes.install(mapOf(PATH to CHAT_DOC))
        assertDone(chat(question = "첫 질문", sectionId = sectionId("둘째 절")))
        assertDone(chat(question = "둘째 질문", sectionId = sectionId("셋째 절")))
        // 채팅의 기록은 done 뒤에 쓰인다 — chat() 이 그 기록이 생길 때까지 기다린 뒤 돌아온다([recorded])
        val chatKeys = fakes.redis.lists.keys.toList().filter { it.startsWith("chat:") }
        assertEquals(listOf("chat:$SESSION:$PATH"), chatKeys, "기록의 키가 글 하나가 아니다")
        val stored = fakes.redis.lists.getValue("chat:$SESSION:$PATH").map {
            @Suppress("UNCHECKED_CAST")
            SseReading.json.readValue(it, Map::class.java) as Map<String, Any?>
        }
        assertEquals(listOf("user", "assistant", "user", "assistant"), stored.map { it["role"] })
        assertEquals(listOf("첫 질문", "둘째 질문"), stored.filter { it["role"] == "user" }.map { it["content"] })
        stored.forEach { item ->
            val content = item["content"].toString()
            listOf(TABLE_OF_CONTENTS_MARK, "[지금 보는 절", PREVIOUS_END_MARK, "SECOND-BODY-START", "THIRD-BODY-MARK", "FIRST-BODY-END").forEach { marker ->
                assertFalse(content.contains(marker), "저장되는 기록에 $marker 이 들었다: $content")
            }
        }
    }

    // ── 로그 ──────────────────────────────────────────────

    @Test
    fun `채팅의 로그에 절의 글과 제목의 글자가 없다`() {
        val document = "# 글\n\n## LOG-PREVIOUS-TITLE 앞\n\nLOG-PREVIOUS-BODY\n\n## LOG-TITLE-MARK 절\n\nLOG-BODY-MARK 본문\n"
        SectionTestFakes.install(mapOf(PATH to document))
        val id = sectionId("LOG-TITLE-MARK 절")
        assertDone(chat(sectionId = id))
        assertTrue(systemOf(lastMessages()).contains("LOG-BODY-MARK"), "준비: 절을 고른 요청이 아니다")
        fakes.redis.clear()
        assertEquals(200, SectionTestFakes.escalate(mockMvc, PATH, QUESTION, sessionCookie, TopicAgentFakes.ownerCookie, sectionId = id).status)
        fakes.redis.clear()
        assertDone(chat(sectionId = "deadbeef"))
        val leaked = logs.lines.filter { line -> listOf("LOG-PREVIOUS-TITLE", "LOG-PREVIOUS-BODY", "LOG-TITLE-MARK", "LOG-BODY-MARK").any { line.contains(it) } }
        assertTrue(leaked.isEmpty(), "로그에 절의 글자가 남았다: $leaked")
    }
}
