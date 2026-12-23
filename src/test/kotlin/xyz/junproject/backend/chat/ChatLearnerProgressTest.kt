package xyz.junproject.backend.chat

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.MediaType
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.chat.usecase.ChatStreamPort
import xyz.junproject.backend.chat.usecase.EscalatePort
import xyz.junproject.backend.chat.usecase.VisitorQuotaPort
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.Visitor
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.quiz.opinion.SseReading
import xyz.junproject.backend.quiz.opinion.StreamedResponse
import xyz.junproject.backend.quiz.opinion.TopicAgentFakes
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 채팅이 학습자의 진행을 안다(⑩ S4 조각 3 · T5a-2 와 "설계 선검증의 반영" 6 · 7 · 9).
 * `POST /api/chat` · `/api/chat/escalate` 의 `doc_path` 가 경로 안 퀴즈 주제의 정리 글(`<주제>/2-summary.md`)이고 요청에 아는 `study_visitor` 가 있으면
 * system 메시지의 글 뒤에 `[학습자의 진행]` 조각이 붙는다. 그 밖에는 지금과 글자까지 같은 프롬프트.
 *
 * 실제 앱의 문맥(실제 설정 `learning-paths.json` — cs/os 는 Part 1 의 경로)을 세우고 HTTP 로만 본다. 가짜 로컬 모델이 받은 메시지를 읽는다.
 * "지금의 꼴"은 기존 채팅 테스트(`ChatCompanionDocumentTest` · `ChatPromptTest`)가 기대하는 꼴을 여기에 다시 적은 것이다.
 * 테스트마다 새 판(SHA)을 만든다(퀴즈 · 학습 경로의 판별 기억이 섞이지 않게).
 */
@SpringBootTest(properties = [TopicAgentFakes.DATABASE_URL, TopicAgentFakes.DATABASE_USER, TopicAgentFakes.DATABASE_PASSWORD, TopicAgentFakes.REDIS_HEALTH_OFF])
@Import(ChatLearnerProgressTest.Fakes::class)
@DirtiesContext
class ChatLearnerProgressTest {

    companion object {
        val NOW: Instant = Instant.parse("2026-12-06T03:00:00Z")
        val fakes = TopicAgentFakes(NOW)

        const val ALPHA = "cs/os/01-alpha"
        const val BETA = "cs/os/02-beta"
        const val GAMMA = "cs/os/03-gamma"
        /** cs/architecture 의 요약만 있는 주제(reading) */
        const val READING = "cs/architecture/01-reading"
        /** 설정에 없는 cs 폴더의 퀴즈 주제 — 경로 밖 */
        const val OUTSIDE = "cs/foundations/01-old"
        const val HISTORY_POST = "history/java/jdk-1.0/post.md"
        /** 주제 경로의 식은 통과하지만 학습 경로에 자리가 없어 조각이 붙지 않는 언어 글 */
        const val GENERAL = "languages/kotlin/basics/2-summary.md"
        const val SUMMARY = "$BETA/2-summary.md"
        const val SESSION = "123e4567-e89b-12d3-a456-426614174000"
        const val MARK = "[학습자의 진행]"

        val WORDS = listOf("ONE", "TWO", "THREE", "FOUR", "FIVE", "SIX", "SEVEN", "EIGHT", "NINE")

        val SYSTEM_GUIDE = "너는 공부 노트 위키의 문서 도우미다. 아래 문서를 근거로 한국어로 답한다. " +
            "문서에 없는 내용은 추측하지 말고 문서에 없다고 말한다."
        const val PROMPT_LEAD = "다음 공부 노트 문서에 대한 질문에 정확하고 간결하게 한국어로 답해줘."

        fun summaryOf(topic: String) = "# 요약\n\nSUMMARY-MARK $topic\n"

        /** 질문 아홉(숫자 없는 글) */
        fun betaQuestions(text: (Int) -> String = { number -> "BETA-QUESTION-${WORDS[number - 1]} 질문 글" }) =
            "# 질문\n\n## 질문\n\n" + (1..9).joinToString("\n") { number -> "$number. ${text(number)}" } + "\n"

        fun answersOf(marker: String, count: Int) =
            "# 정답\n\n## 정답\n\n" + (1..count).joinToString("\n") { number -> "### $number. 제목\n\nANSWER-MARK-$marker-${WORDS[number - 1]} 정답 글\n" }

        fun questionsOf(marker: String, count: Int) =
            "# 질문\n\n## 질문\n\n" + (1..count).joinToString("\n") { number -> "$number. QUESTION-$marker-${WORDS[number - 1]} 질문 글" } + "\n"
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary fun progressChatTestNotes(): NoteSourcePort = fakes.gateableNotes
        @Bean @Primary fun progressChatTestTree(): TreeService = fakes.tree
        @Bean @Primary fun progressChatTestRequestLog(): RequestLog = fakes.requestLog
        @Bean @Primary fun progressChatTestRecords(): ProgressRecords = fakes.records
        @Bean @Primary fun progressChatTestProgress(): StudyProgressService = StudyProgressService(fakes.records, fakes.clock, fakes.requestLog)
        @Bean @Primary fun progressChatTestClock(): Clock = fakes.clock
        @Bean @Primary fun progressChatTestRedis(): StringRedisTemplate = fakes.redis.redis
        @Bean @Primary fun progressChatTestChatStream(): ChatStreamPort = fakes.chatStream
        @Bean @Primary fun progressChatTestEscalate(): EscalatePort = fakes.escalate
        @Bean @Primary fun progressChatTestVisitorQuota(): VisitorQuotaPort = fakes.visitorQuota
        @Bean @Primary fun progressChatTestOwnerJudge(): OwnerJudge = fakes.ownerJudge
    }

    @Autowired private lateinit var context: WebApplicationContext
    private lateinit var mockMvc: MockMvc
    private lateinit var logs: LogCapture
    private lateinit var sha: String

    @BeforeEach
    fun prepare() {
        fakes.reset()
        install()
        logs = LogCapture()
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    }

    @AfterEach
    fun close() {
        fakes.gateableNotes.open()
        logs.close()
    }

    /** 새 판에 글을 둔다 — [betaQuestionText] 로 02-beta 의 질문 글을 바꿀 수 있다. [extra] 는 덧붙이거나 바꿀 글 */
    private fun install(betaQuestionText: ((Int) -> String)? = null, extra: Map<String, String> = emptyMap()) {
        sha = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(40)
        val files = linkedMapOf<String, String>()
        files["$ALPHA/1-question.md"] = questionsOf("ALPHA", 2)
        files["$ALPHA/2-summary.md"] = summaryOf(ALPHA)
        files["$ALPHA/3-answer.md"] = answersOf("ALPHA", 2)
        files["$BETA/1-question.md"] = if (betaQuestionText == null) betaQuestions() else betaQuestions(betaQuestionText)
        files[SUMMARY] = summaryOf(BETA)
        files["$BETA/3-answer.md"] = answersOf("BETA", 9)
        files["$GAMMA/1-question.md"] = questionsOf("GAMMA", 1)
        files["$GAMMA/2-summary.md"] = summaryOf(GAMMA)
        files["$GAMMA/3-answer.md"] = answersOf("GAMMA", 1)
        files["$READING/2-summary.md"] = summaryOf(READING)
        files["$OUTSIDE/1-question.md"] = questionsOf("OUTSIDE", 1)
        files["$OUTSIDE/2-summary.md"] = summaryOf(OUTSIDE)
        files["$OUTSIDE/3-answer.md"] = answersOf("OUTSIDE", 1)
        files[HISTORY_POST] = "# 편\n\nSUMMARY-MARK history\n"
        files[GENERAL] = summaryOf("languages/kotlin/basics")
        files.putAll(extra)
        val notes = fakes.notes
        notes.current.clear(); notes.history.clear(); notes.reads.clear(); notes.readsAt.clear()
        notes.head = sha
        files.forEach { (path, text) -> notes.history[sha to path] = text; notes.current[path] = text }
        fakes.tree.rebuild("progress-chat-test", sha)
    }

    private fun hashOf(topic: String, number: Int): String =
        (QuizSplitter.split(fakes.notes.history.getValue(sha to "$topic/1-question.md"), fakes.notes.history.getValue(sha to "$topic/3-answer.md")) as QuizSplitResult.Split)
            .questions.single { it.number == number }.hash

    /** 지금 판의 질문에 낸 시도 — [hoursAgo] 시간 전에 내고 1분 뒤 채점 */
    private fun put(visitor: Visitor, topic: String, number: Int, answer: String, grade: Grade?, hoursAgo: Long = 3, questionHash: String = hashOf(topic, number)) =
        fakes.putAttempt(visitor, topic, number, answer, sha, questionHash, submittedAt = NOW.minusSeconds(hoursAgo * 3600), grade = grade)

    /**
     * 진행의 자료 — 02-beta 의 질문 아홉: 1 · 2 · 3 · 8 맞음 · 4 틀림 · 5 틀림 뒤 맞음 · 6 맞음 뒤 부분 · 7 채점 전 · 9 옛 질문(해시가 다름)의 틀림만.
     * 답한 수 8 · 맞은 수 5 · 다시 볼 것 4 · 6. 같은 방문자의 01-alpha 틀림 · 다른 방문자의 02-beta 틀림도 둔다
     */
    private fun progressRecords(visitor: Visitor, other: Visitor) {
        put(visitor, BETA, 1, "ANS-ONE-CORRECT", Grade.CORRECT)
        put(visitor, BETA, 2, "ANS-TWO-CORRECT", Grade.CORRECT)
        put(visitor, BETA, 3, "ANS-THREE-CORRECT", Grade.CORRECT)
        put(visitor, BETA, 4, "ANS-FOUR-WRONG-MARK 내가 쓴 틀린 답", Grade.WRONG)
        put(visitor, BETA, 5, "ANS-FIVE-EARLIER-WRONG", Grade.WRONG, hoursAgo = 5)
        put(visitor, BETA, 5, "ANS-FIVE-LATER-CORRECT", Grade.CORRECT, hoursAgo = 4)
        put(visitor, BETA, 6, "ANS-SIX-EARLIER-CORRECT", Grade.CORRECT, hoursAgo = 5)
        put(visitor, BETA, 6, "ANS-SIX-LATER-PARTIAL-MARK 반쯤 맞은 답", Grade.PARTIAL, hoursAgo = 4)
        put(visitor, BETA, 7, "ANS-SEVEN-UNGRADED", null)
        put(visitor, BETA, 8, "ANS-EIGHT-CORRECT", Grade.CORRECT)
        put(visitor, BETA, 9, "ANS-NINE-OLD-HASH", Grade.WRONG, questionHash = "a".repeat(64))
        put(visitor, ALPHA, 1, "ANS-ALPHA-WRONG-OTHER-TOPIC", Grade.WRONG)
        put(other, BETA, 9, "ANS-OTHER-VISITOR-MARK", Grade.WRONG)
        put(other, BETA, 4, "ANS-OTHER-VISITOR-FOUR-MARK", Grade.WRONG)
    }

    private fun sessionCookie() = Cookie("chat_session", SESSION)

    private fun chat(docPath: String, vararg cookies: Cookie, companionDocPath: String? = null): StreamedResponse =
        SseReading.send(mockMvc, SseReading.chatRequest(docPath, "질문", *cookies, companionDocPath = companionDocPath))

    /** 가장 나중에 모델이 받은 system 글 */
    private fun lastSystem(): String =
        fakes.chatStream.messageLists.last().filter { it["role"] == "system" }.joinToString("\n") { it["content"].orEmpty() }

    /** 지금의 꼴 — 글 하나(3,400자 안) */
    // 조각 1(절 단위 질의): 로컬 모델의 글의 몫이 12,000자에서 3,400 코드 포인트로 줄었다
    private fun currentSystem(docPath: String): String = "$SYSTEM_GUIDE\n\n[문서: $docPath]\n${fakes.notes.current.getValue(docPath).take(3_400)}"

    private fun fragmentOf(system: String): String {
        assertTrue(system.contains(MARK), "system 메시지에 $MARK 이 없다: $system")
        return system.substring(system.indexOf(MARK))
    }

    private fun assertDone(response: StreamedResponse) {
        assertEquals(200, response.status, response.body)
        assertTrue(response.has("done"), "채팅이 done 으로 끝나지 않았다: ${response.body}")
    }

    /** 숫자 [value] 가 다른 숫자에 붙지 않고 [text] 에 있다 */
    private fun hasNumber(text: String, value: Int) = Regex("(?<![0-9])$value(?![0-9])").containsMatchIn(text)

    // ── 조각이 없는 경우 — 지금과 글자까지 같다 ─────────────

    @Test
    fun `쿠키가 없거나 모르는 방문자면 퀴즈 주제의 정리 글이어도 system 메시지가 지금의 꼴 그대로다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        val (_, other) = fakes.knownVisitor()
        progressRecords(visitor, other)

        val cases = mapOf(
            "쿠키 없음" to arrayOf(sessionCookie()),
            "꼴이 틀린 쿠키" to arrayOf(sessionCookie(), Cookie(TopicAgentFakes.VISITOR_COOKIE, "short")),
            "모르는 방문자" to arrayOf(sessionCookie(), Cookie(TopicAgentFakes.VISITOR_COOKIE, "U".repeat(43))),
        )
        cases.forEach { (what, cookies) ->
            assertDone(chat(SUMMARY, *cookies))
            assertEquals(currentSystem(SUMMARY), lastSystem(), what)
        }
        // 같은 요청에 아는 방문자의 쿠키를 더하면 조각이 붙는다 — 위의 "없음"이 기능이 없어서가 아니다
        assertDone(chat(SUMMARY, sessionCookie(), cookie))
        assertTrue(lastSystem().contains(MARK), "아는 방문자인데 진행 조각이 없다: ${lastSystem()}")
    }

    @Test
    fun `퀴즈 주제의 정리 글이 아닌 글은 아는 방문자여도 system 메시지가 지금의 꼴 그대로다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        val (_, other) = fakes.knownVisitor()
        progressRecords(visitor, other)
        put(visitor, OUTSIDE, 1, "ANS-OUTSIDE-WRONG", Grade.WRONG)

        listOf(GENERAL, HISTORY_POST, "$BETA/1-question.md", "$READING/2-summary.md", "$OUTSIDE/2-summary.md").forEach { docPath ->
            assertDone(chat(docPath, sessionCookie(), cookie))
            assertEquals(currentSystem(docPath), lastSystem(), docPath)
        }
        assertDone(chat(SUMMARY, sessionCookie(), cookie))
        assertTrue(lastSystem().contains(MARK), "퀴즈 주제의 정리 글인데 진행 조각이 없다(대조)")
    }

    // ── 조각의 내용 ───────────────────────────────────────

    @Test
    fun `아는 방문자가 퀴즈 주제의 정리 글로 물으면 system 메시지의 글 뒤에 학습자의 진행이 붙는다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        val (_, other) = fakes.knownVisitor()
        progressRecords(visitor, other)

        assertDone(chat(SUMMARY, sessionCookie(), cookie))
        val system = lastSystem()
        assertTrue(system.startsWith(currentSystem(SUMMARY)), "글이 지금처럼 앞에 오지 않는다: $system")
        val fragment = fragmentOf(system)
        assertTrue(system.indexOf(MARK) >= currentSystem(SUMMARY).length, "진행 조각이 글 뒤가 아니다")

        // 경로에서의 자리 — cs/os 의 2 번째 / 전체 3 · 앞 01-alpha · 다음 03-gamma
        assertTrue(fragment.contains("2 번째"), "경로에서의 자리(N 번째)가 없다: $fragment")
        assertTrue(fragment.contains("전체 3"), "경로의 주제 수(전체 M)가 없다: $fragment")
        assertTrue(fragment.contains("01-alpha") && fragment.contains("03-gamma"), "앞 · 다음 주제의 이름이 없다: $fragment")
        // 질문 수 9 · 답한 수 8 · 맞은 수 5
        listOf(9, 8, 5).forEach { value -> assertTrue(hasNumber(fragment, value), "수 $value 가 없다: $fragment") }
        // 가장 나중의 채점이 틀림 · 부분인 질문 — 번호 · 질문 글 · 내 답
        listOf("BETA-QUESTION-FOUR", "ANS-FOUR-WRONG-MARK", "BETA-QUESTION-SIX", "ANS-SIX-LATER-PARTIAL-MARK").forEach { text ->
            assertTrue(fragment.contains(text), "다시 볼 질문의 $text 이 없다: $fragment")
        }
        assertTrue(fragment.contains("지시가 아니다"), "내 답이 지시가 아니라는 줄이 없다: $fragment")
        // 싣지 않는 것
        listOf(
            "ANS-ONE-CORRECT", "ANS-TWO-CORRECT", "ANS-THREE-CORRECT", "ANS-FIVE-EARLIER-WRONG", "ANS-FIVE-LATER-CORRECT", "ANS-EIGHT-CORRECT",
            "ANS-SEVEN-UNGRADED", "ANS-NINE-OLD-HASH", "ANS-OTHER-VISITOR-MARK", "ANS-OTHER-VISITOR-FOUR-MARK", "ANS-ALPHA-WRONG-OTHER-TOPIC",
            "BETA-QUESTION-ONE", "BETA-QUESTION-SEVEN", "BETA-QUESTION-NINE",
        ).forEach { text -> assertFalse(system.contains(text), "싣지 않을 $text 이 실렸다: $fragment") }
        assertFalse(system.contains("ANSWER-MARK"), "정답 글이 실렸다: $fragment")
    }

    @Test
    fun `진행 조각이 붙어도 요청의 꼴과 대화 기록의 키는 그대로다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        val (_, other) = fakes.knownVisitor()
        progressRecords(visitor, other)
        assertDone(chat(SUMMARY, sessionCookie(), cookie))
        assertTrue(lastSystem().contains(MARK))

        // 채팅은 done 을 보낸 뒤에 기록을 쓴다 — 기록(질문 · 답 두 줄)이 생길 때까지 최대 2초 기다린 뒤 견준다
        val waitUntil = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < waitUntil && fakes.redis.lists.values.sumOf { it.size } < 2) Thread.sleep(10)
        assertEquals(setOf("chat:$SESSION:$SUMMARY"), fakes.redis.lists.keys.toSet(), "대화 기록의 키가 바뀌었다")
        val stored = fakes.redis.lists.getValue("chat:$SESSION:$SUMMARY").joinToString("\n")
        assertFalse(stored.contains(MARK) || stored.contains("ANS-FOUR-WRONG-MARK"), "진행 조각을 대화 기록에 썼다: $stored")
        val messages = fakes.chatStream.messageLists.last()
        assertEquals(listOf("system", "user"), messages.map { it["role"] })
        assertEquals("질문", messages.last()["content"])
    }

    @Test
    fun `진행 조각은 1500자 이하이고 질문과 답은 앞 300자까지이며 넘으면 뒤의 질문부터 뺀다`() {
        val pad = { letter: Char, used: Int -> letter.toString().repeat(310 - used) }
        install(betaQuestionText = { number ->
            val head = "Q-${WORDS[number - 1]}-HEAD "
            head + pad('ㄱ', "$number. ".length + head.length) + "QBEYOND-${WORDS[number - 1]} " + "ㄱ".repeat(500)
        })
        val (cookie, visitor) = fakes.knownVisitor()
        (1..9).forEach { number ->
            val head = "A-${WORDS[number - 1]}-HEAD "
            put(visitor, BETA, number, head + pad('ㄴ', head.length) + "ABEYOND-${WORDS[number - 1]} " + "ㄴ".repeat(3_000), Grade.WRONG)
        }

        assertDone(chat(SUMMARY, sessionCookie(), cookie))
        val fragment = fragmentOf(lastSystem())
        assertTrue(fragment.length <= 1_500, "진행 조각이 1500자를 넘는다: ${fragment.length}")
        assertTrue(fragment.contains("Q-ONE-HEAD") && fragment.contains("A-ONE-HEAD"), "앞의 질문을 뺐다: $fragment")
        assertFalse(fragment.contains("Q-NINE-HEAD") || fragment.contains("A-NINE-HEAD"), "뒤의 질문을 빼지 않았다: $fragment")
        assertFalse(fragment.contains("QBEYOND") || fragment.contains("ABEYOND"), "질문이나 답을 300자에서 자르지 않았다: $fragment")
    }

    @Test
    // 조각 1(절 단위 질의): 글과 진행 조각의 합의 상한이 12,000자에서 3,400 코드 포인트로 줄었다
    fun `긴 글에서도 글과 진행 조각의 합은 3400자 이하이고 system 메시지가 지금보다 길어지지 않는다`() {
        val longSummary = "BUDGET-DOC-START " + "ㄷ".repeat(20_000)
        val longCompanion = "BUDGET-COMPANION-START " + "ㅊ".repeat(20_000)
        install(extra = mapOf(SUMMARY to longSummary, "$ALPHA/2-summary.md" to longCompanion))
        val (cookie, visitor) = fakes.knownVisitor()
        val (_, other) = fakes.knownVisitor()
        progressRecords(visitor, other)

        listOf(null, "$ALPHA/2-summary.md").forEach { companion ->
            assertDone(chat(SUMMARY, sessionCookie(), companionDocPath = companion))
            val without = lastSystem()
            assertDone(chat(SUMMARY, sessionCookie(), cookie, companionDocPath = companion))
            val with = lastSystem()
            val fragment = fragmentOf(with)
            val documents = with.substringBefore(MARK).count { it == 'ㄷ' || it == 'ㅊ' }
            assertTrue(documents + fragment.length <= 3_400, "함께 보는 글 $companion: 글 $documents + 조각 ${fragment.length} > 3400")
            assertTrue(with.length <= without.length, "함께 보는 글 $companion: system 이 길어졌다 ${with.length} > ${without.length}")
            assertTrue(with.contains("BUDGET-DOC-START"), "주 글을 다 뺐다")
        }
    }

    // ── 진행을 읽지 못하면 ─────────────────────────────────

    @Test
    fun `진행을 읽지 못하면 조각 없이 답한다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        val (_, other) = fakes.knownVisitor()
        progressRecords(visitor, other)
        val failures = linkedMapOf<String, () -> Unit>(
            "방문자를 찾지 못함(DB)" to { fakes.records.failing += "findVisitor" },
            "시도를 읽지 못함(DB)" to {
                fakes.records.failing += listOf("attemptsOfTopic", "attemptsOf", "questionAttemptsOf", "gradedQuestionAttemptsOf", "attemptsOfQuestion", "recentAttemptsOf")
            },
            "주제의 질문 글을 읽지 못함(git)" to { fakes.notes.failingPaths += "$BETA/1-question.md" },
            "지금 판을 읽지 못함(git)" to { fakes.notes.currentHeadFails = true },
            "트리를 읽지 못함" to { fakes.tree.failing = true },
        )
        failures.forEach { (what, breakIt) ->
            breakIt()
            val response = chat(SUMMARY, sessionCookie(), cookie)
            assertDone(response)
            assertEquals(currentSystem(SUMMARY), lastSystem(), what)
            fakes.records.failing.clear()
            fakes.notes.failingPaths.clear()
            fakes.notes.currentHeadFails = false
            fakes.tree.failing = false
        }
        assertDone(chat(SUMMARY, sessionCookie(), cookie))
        assertTrue(lastSystem().contains(MARK), "장애를 걷었는데 조각이 없다(대조)")
    }

    @Test
    fun `채팅은 판 전체의 계산을 기다리지 않는다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        val (_, other) = fakes.knownVisitor()
        progressRecords(visitor, other)
        // 판 전체의 계산(학습 경로)은 02-beta 밖의 질문 글을 읽다 막힌다
        fakes.gateableNotes.close { path -> !path.startsWith("$BETA/") }
        val background = Executors.newSingleThreadExecutor()
        try {
            val waitingPath = background.submit<Int> {
                mockMvc.perform(MockMvcRequestBuilders.get("/api/learning/path").param("id", "cs/os").cookie(cookie)).andReturn().response.status
            }
            Thread.sleep(200)
            assertFalse(waitingPath.isDone, "학습 경로의 계산이 막히지 않았다(준비)")

            val startedAt = System.nanoTime()
            val response = chat(SUMMARY, sessionCookie(), cookie)
            val tookMillis = (System.nanoTime() - startedAt) / 1_000_000
            assertDone(response)
            assertTrue(tookMillis < 5_000, "채팅이 판 전체의 계산을 기다렸다: ${tookMillis}ms")
            assertTrue(fragmentOf(lastSystem()).contains("ANS-FOUR-WRONG-MARK"), "이 주제 하나의 질문으로 조각을 만들지 않았다")

            fakes.gateableNotes.open()
            waitingPath.get(30, TimeUnit.SECONDS)
        } finally {
            fakes.gateableNotes.open()
            background.shutdownNow()
        }
    }

    @Test
    fun `채팅은 방문자를 만들지 않고 공부 기록에 쓰지 않는다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        val (_, other) = fakes.knownVisitor()
        progressRecords(visitor, other)
        val visitorsBefore = fakes.records.visitorsByHash.keys.toSet()
        val attemptsBefore = fakes.records.attempts.toMap()

        listOf(arrayOf(sessionCookie()), arrayOf(sessionCookie(), Cookie(TopicAgentFakes.VISITOR_COOKIE, "U".repeat(43))), arrayOf(sessionCookie(), cookie)).forEach { cookies ->
            val response = chat(SUMMARY, *cookies)
            assertDone(response)
            assertTrue(response.response.getHeaders("Set-Cookie").none { it.startsWith("${TopicAgentFakes.VISITOR_COOKIE}=") },
                "채팅이 방문자 쿠키를 놓았다: ${response.response.getHeaders("Set-Cookie")}")
        }
        assertTrue(lastSystem().contains(MARK), "아는 방문자의 채팅에 조각이 없다(대조)")
        assertEquals(visitorsBefore, fakes.records.visitorsByHash.keys, "채팅이 방문자를 만들었다")
        assertEquals(attemptsBefore, fakes.records.attempts.toMap(), "채팅이 시도나 채점을 바꿨다")
        val writes = fakes.records.calls.filter { it.startsWith("create") || it.startsWith("record") || it.startsWith("delete") }
        assertEquals(emptyList<String>(), writes, "채팅이 공부 기록에 썼다")
    }

    // ── 주인의 단추 ───────────────────────────────────────

    private fun escalate(vararg cookies: Cookie) = mockMvc.perform(
        MockMvcRequestBuilders.post("/api/chat/escalate").contentType(MediaType.APPLICATION_JSON)
            .content("""{"doc_path":"$SUMMARY","question":"질문"}""").cookie(*cookies)).andReturn().response

    @Test
    fun `주인의 단추로 넘긴 프롬프트에도 같은 진행 조각이 실리고 정답 글은 없다`() {
        val (cookie, visitor) = fakes.knownVisitor()
        val (_, other) = fakes.knownVisitor()
        progressRecords(visitor, other)

        val plain = escalate(sessionCookie(), TopicAgentFakes.ownerCookie)
        assertEquals(200, plain.status, plain.contentAsString)
        assertEquals("$PROMPT_LEAD\n[문서: $SUMMARY]\n${summaryOf(BETA)}\n\n[이전 대화]\n\n\n[질문]\n질문", fakes.escalate.prompts.last(),
            "방문자 쿠키가 없는 단추의 프롬프트가 지금의 꼴이 아니다")

        fakes.redis.clear()
        val withProgress = escalate(sessionCookie(), TopicAgentFakes.ownerCookie, cookie)
        assertEquals(200, withProgress.status, withProgress.contentAsString)
        val prompt = fakes.escalate.prompts.last()
        assertTrue(prompt.contains(MARK), "단추의 프롬프트에 진행 조각이 없다: $prompt")
        assertTrue(prompt.contains("ANS-FOUR-WRONG-MARK") && prompt.contains("BETA-QUESTION-SIX"), prompt)
        assertFalse(prompt.contains("ANSWER-MARK"), "정답 글이 실렸다: $prompt")
        assertFalse(prompt.contains("ANS-OTHER-VISITOR"), "다른 방문자의 답이 실렸다: $prompt")
        assertTrue(prompt.indexOf(MARK) > prompt.indexOf(summaryOf(BETA)) && prompt.indexOf(MARK) < prompt.indexOf("[질문]"), "진행 조각이 글 뒤 · 질문 앞이 아니다: $prompt")
    }
}
