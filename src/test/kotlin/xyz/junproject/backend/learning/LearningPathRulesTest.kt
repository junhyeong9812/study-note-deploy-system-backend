package xyz.junproject.backend.learning

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.api.LearningController
import xyz.junproject.backend.learning.domain.LearningPlan
import xyz.junproject.backend.learning.usecase.LearningPathService
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.Visitor
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 학습 경로의 규칙 가운데 앱 문맥 없이 서비스 · 컨트롤러를 바로 세워 보는 것(⑩ S4 조각 1 · T1 의 리뷰 반영) —
 * 시도를 질문 하나로 접어 읽음(줄 수 상한 없음) · 같은 시각의 시도 · 낸 시각으로 고르는 채점 · 이어서 공부의 후보 ·
 * 글 읽기 장애와 실패를 쥐는 5초 · 기다림의 상한 · 판이 바뀌는 순간 · 거절 응답의 no-store · 조회가 하는 쓰기 · 로그.
 * 시계 · 기다림의 상한 · 접은 줄의 상한을 주입하려고 서비스를 직접 만든다(설정은 실제 리소스 `learning-paths.json`).
 */
class LearningPathRulesTest {
    companion object {
        val NOW: Instant = Instant.parse("2026-11-25T01:00:00Z")
        val TODAY: LocalDate = LocalDate.of(2026, 11, 25)
        val EARLIER: Instant = Instant.parse("2026-11-20T01:00:00Z")
        const val SHA = "1111111111111111111111111111111111111111"
        const val NEW_SHA = "2222222222222222222222222222222222222222"
        const val PROCESS = "cs/os/01-process"
        val TOPICS: Map<String, Int> = linkedMapOf(
            "cs/math/01-sets" to 1, "cs/data-structure/01-array" to 1, "cs/algorithm/01-sort" to 1,
            "cs/architecture/01-cpu" to 1, PROCESS to 3, "cs/os/02-thread" to 1,
            "cs/network/01-tcp" to 1, "cs/security/01-tls" to 1, "playground/java/01-hello" to 1,
        )
        val json: JsonMapper = JsonMapper.builder().build()

        fun questionsText(topic: String, count: Int) = "# 질문\n\n## 질문\n\n" + (1..count).joinToString("\n") { "$it. $topic 의 질문 $it 은?" } + "\n"
        fun answersText(topic: String, count: Int) = "# 정답\n\n## 정답\n\n" + (1..count).joinToString("\n\n") { "### $it. 정답\n\n$topic 의 정답 $it" } + "\n"
    }

    /** 글 읽기를 문에 걸 수 있는 내용 저장소 — 나머지는 [FakeNoteSource] 그대로 */
    private class GatedNoteSource(val inner: FakeNoteSource) : NoteSourcePort by inner {
        @Volatile var gate: CountDownLatch? = null
        override fun readFileAt(sha: String, path: String): String {
            gate?.await(10, TimeUnit.SECONDS)
            return inner.readFileAt(sha, path)
        }
    }

    /** 트리 — [script] 에 넣은 것을 먼저 하나씩 내준다(판이 바뀌는 순간의 요청을 만든다) */
    private class ScriptedTree(notes: NoteSourcePort, requestLog: xyz.junproject.backend.shared.infra.RequestLog) : TreeService(notes, requestLog) {
        val script = ArrayDeque<CachedTree>()
        override fun get(requestId: String): CachedTree = synchronized(script) { script.removeFirstOrNull() } ?: super.get(requestId)
    }

    private val notes = FakeNoteSource()
    private val gated = GatedNoteSource(notes)
    private val records = FakeProgressRecords()
    private val clock = MutableClock(NOW)
    private lateinit var logs: LogCapture
    private lateinit var tree: ScriptedTree
    private val services = mutableListOf<LearningPathService>()
    private var visitorCount = 0

    @BeforeEach
    fun prepare() {
        logs = LogCapture()
        notes.head = SHA
        TOPICS.forEach { (topic, count) ->
            listOf("$topic/1-question.md" to questionsText(topic, count), "$topic/3-answer.md" to answersText(topic, count)).forEach { (path, text) ->
                notes.history[SHA to path] = text
                notes.current[path] = text
            }
        }
        tree = ScriptedTree(gated, logs.requestLog).also { it.rebuild("rules-test", SHA) }
    }

    @AfterEach
    fun close() {
        services.forEach { it.close() }
        logs.close()
    }

    private fun mockMvc(
        computeWait: Duration = LearningPathService.COMPUTE_WAIT,
        questionReadLimit: Int = LearningPathService.QUESTION_READ_LIMIT,
    ): MockMvc {
        val plan = javaClass.classLoader.getResourceAsStream(LearningPlan.RESOURCE)!!.use(LearningPlan::read)
        val progress = StudyProgressService(records, clock, logs.requestLog)
        val service = LearningPathService(plan, tree, gated, progress, logs.requestLog, clock = clock,
            computeWait = computeWait, questionReadLimit = questionReadLimit).also { services += it }
        return MockMvcBuilders.standaloneSetup(LearningController(service, logs.requestLog)).build()
    }

    private fun MockMvc.paths(cookie: Cookie? = null): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.get("/api/learning/paths").apply { if (cookie != null) cookie(cookie) }).andReturn().response

    private fun MockMvc.path(id: String?, cookie: Cookie? = null): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.get("/api/learning/path").apply {
            if (id != null) param("id", id)
            if (cookie != null) cookie(cookie)
        }).andReturn().response

    @Suppress("UNCHECKED_CAST")
    private fun body(response: MockHttpServletResponse) = json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun data(response: MockHttpServletResponse): Map<String, Any?> {
        assertEquals(200, response.status, response.contentAsString)
        return body(response)["data"] as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun errorCode(response: MockHttpServletResponse) = (body(response)["error"] as Map<String, Any?>)["code"]

    @Suppress("UNCHECKED_CAST")
    private fun stateOf(data: Map<String, Any?>, topic: String) =
        (data["topics"] as List<Map<String, Any?>>).single { it["topic"] == topic }

    private fun assertNoStore(response: MockHttpServletResponse) =
        assertTrue(response.getHeaders("Cache-Control").any { it.contains("no-store") }, "${response.status} Cache-Control=${response.getHeaders("Cache-Control")}")

    private fun knownVisitor(lastVisitOn: LocalDate = TODAY): Pair<Cookie, Visitor> {
        visitorCount += 1
        val token = "R".repeat(40) + "%03d".format(visitorCount)
        val visitor = records.createVisitor(VisitorToken.hash(token), lastVisitOn, NOW)
        records.calls.clear()
        return Cookie("study_visitor", token) to visitor
    }

    private fun hashOf(topic: String, number: Int): String =
        (QuizSplitter.split(notes.history.getValue(SHA to "$topic/1-question.md"), notes.history.getValue(SHA to "$topic/3-answer.md")) as QuizSplitResult.Split)
            .questions.single { it.number == number }.hash

    private fun putAttempt(visitor: Visitor, topic: String, number: Int, submittedAt: Instant, grade: Grade? = null,
                           gradedAt: Instant = submittedAt.plusSeconds(60), attemptId: UUID = UUID.randomUUID()): UUID {
        records.put(visitor.id, AnswerSubmission(attemptId, topic, number, "답", SHA, hashOf(topic, number)), submittedAt)
        if (grade != null) records.putGrade(attemptId, grade, gradedAt)
        return attemptId
    }

    private fun minutes(count: Long): Instant = EARLIER.plus(Duration.ofMinutes(count))

    private fun completeTopic(visitor: Visitor, topic: String, minutesAfter: Long) =
        (1..TOPICS.getValue(topic)).forEach { number -> putAttempt(visitor, topic, number, minutes(minutesAfter + number), Grade.CORRECT) }

    private fun topicReads(sha: String) = notes.readsAt.toList().count { it.first == sha }

    // ── 시도를 질문 하나로 접어 읽는다 ─────────────────────

    @Test
    fun `시도가 5,000줄을 넘어도 앞에서 끝낸 주제는 completed 다`() {
        val mvc = mockMvc()
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, PROCESS, 0)
        (1..6_000L).forEach { step -> putAttempt(visitor, "cs/network/01-tcp", 1, minutes(100 + step)) }   // 그 뒤에 6,000번

        val os = data(mvc.path("cs/os", cookie))
        assertEquals("loaded", os["progress"])
        assertEquals("completed", stateOf(os, PROCESS)["state"])
        assertEquals(3, stateOf(os, PROCESS)["questions_correct"])
    }

    @Test
    fun `같은 시각의 두 시도는 시도 번호의 차례로 가른다 - 나중 번호의 채점이 마지막이다`() {
        val mvc = mockMvc()
        val (cookie, visitor) = knownVisitor()
        (1..3).forEach { number ->
            putAttempt(visitor, PROCESS, number, minutes(1), Grade.WRONG, attemptId = UUID.fromString("00000000-0000-0000-0000-00000000000$number"))
            putAttempt(visitor, PROCESS, number, minutes(1), Grade.CORRECT, attemptId = UUID.fromString("f0000000-0000-0000-0000-00000000000$number"))
        }
        assertEquals("completed", stateOf(data(mvc.path("cs/os", cookie)), PROCESS)["state"])
    }

    @Test
    fun `앞선 시도를 나중에 채점해도 판정은 낸 시각이 가장 늦은 채점된 시도로 한다`() {
        val mvc = mockMvc()
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, PROCESS, 0)
        putAttempt(visitor, PROCESS, 2, minutes(10), Grade.CORRECT, gradedAt = minutes(30))   // 먼저 냈고 나중에 채점
        putAttempt(visitor, PROCESS, 2, minutes(20), Grade.WRONG, gradedAt = minutes(21))     // 나중에 냈고 먼저 채점

        val process = stateOf(data(mvc.path("cs/os", cookie)), PROCESS)
        assertEquals("in_progress", process["state"])
        assertEquals(2, process["questions_correct"])
    }

    @Test
    fun `접은 줄이 상한을 넘으면 진행을 숨긴다 - progress 는 unavailable 이고 WARN 한 줄`() {
        val mvc = mockMvc(questionReadLimit = 2)
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, PROCESS, 0)      // 질문 셋 = 접은 줄 셋

        val list = data(mvc.paths(cookie))
        assertEquals("unavailable", list["progress"])
        assertNull(list["resume"])
        assertEquals("not_started", stateOf(data(mvc.path("cs/os", cookie)), PROCESS)["state"])
        assertTrue(logs.lines.any { it.startsWith("WARN") && it.contains("question attempts over limit") }, logs.lines.toString())
    }

    // ── 이어서 공부 ───────────────────────────────────────

    @Test
    fun `cs 를 풀다 마지막에 playground 를 풀어도 resume 은 cs 의 다음 주제다`() {
        val mvc = mockMvc()
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, PROCESS, 1, minutes(1))
        putAttempt(visitor, "playground/java/01-hello", 1, minutes(2), Grade.CORRECT)

        // 조각 2: playground/java 는 이제 경로라 그 시도가 가장 최근의 활동이다 — 그 경로를 끝냈고 같은 갈래(playground)에 뒤따를 경로가 없어 null
        // (cs 로 넘어가지 않는다 — 갈래 밖으로 넘어가지 않는다)
        assertNull(data(mvc.paths(cookie))["resume"])
    }

    @Test
    fun `가장 최근의 주제가 Part 0 이고 그 경로를 다 끝냈으면 resume 은 Part 0 의 다음 경로로 넘어간다`() {
        val mvc = mockMvc()
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, PROCESS, 1, minutes(1))
        completeTopic(visitor, "cs/math/01-sets", 10)          // Part 0 의 math — 다 끝남, 가장 최근

        // 조각 2: 지금 경로가 병행 묶음 안이면 그 묶음의 뒤 경로가 후보다(선검증 6항 — 모든 병행 묶음에 한 규칙)
        assertEquals(mapOf("path_id" to "cs/data-structure", "topic" to "cs/data-structure/01-array", "name" to "01-array"), data(mvc.paths(cookie))["resume"])
    }

    @Test
    fun `Part 0 의 마지막 경로까지 끝냈으면 resume 은 같은 갈래의 병행이 아닌 첫 미완료 경로다`() {
        val mvc = mockMvc()
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, "cs/algorithm/01-sort", 10)     // Part 0 의 마지막 경로 algorithm — 다 끝남, 가장 최근

        assertEquals(mapOf("path_id" to "cs/architecture", "topic" to "cs/architecture/01-cpu", "name" to "01-cpu"), data(mvc.paths(cookie))["resume"])
    }

    // ── 글 읽기 장애 · 실패를 쥠 · 기다림의 상한 ───────────

    @Test
    fun `글을 읽지 못하면 503 content_unavailable 이고 no-store 다`() {
        val mvc = mockMvc()
        notes.failingPaths += "$PROCESS/1-question.md"
        listOf(mvc.paths(), mvc.path("cs/os")).forEach { response ->
            assertEquals(503, response.status, response.contentAsString)
            assertEquals("content_unavailable", errorCode(response))
            assertNoStore(response)
        }
    }

    @Test
    fun `계산이 실패하면 5초 동안은 글을 다시 읽지 않고 5초 뒤에는 다시 읽는다`() {
        val mvc = mockMvc()
        notes.failingPaths += "$PROCESS/1-question.md"
        assertEquals(503, mvc.paths().status)
        val readsAfterFailure = topicReads(SHA)

        clock.advance(Duration.ofSeconds(4))
        assertEquals(503, mvc.paths().status)
        assertEquals(readsAfterFailure, topicReads(SHA), "실패를 쥐는 동안 글을 다시 읽었다")

        notes.failingPaths.clear()
        clock.advance(Duration.ofSeconds(1))
        assertEquals(200, mvc.paths().status)
        assertTrue(topicReads(SHA) > readsAfterFailure, "5초 뒤에도 다시 읽지 않았다")
    }

    @Test
    fun `기다림의 상한을 넘으면 503 이고 계산은 이어져 다음 요청이 그 결과를 쓴다`() {
        val mvc = mockMvc(computeWait = Duration.ofMillis(200))
        gated.gate = CountDownLatch(1)
        val slow = mvc.paths()
        assertEquals(503, slow.status, slow.contentAsString)
        assertEquals("content_unavailable", errorCode(slow))
        assertNoStore(slow)

        gated.gate!!.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (topicReads(SHA) < TOPICS.keys.count { it.startsWith("cs/") } * 2) {     // cs 의 주제마다 질문 · 정답
            check(System.nanoTime() < deadline) { "계산이 끝나지 않았다: ${topicReads(SHA)}" }
            Thread.sleep(10)
        }
        val list = data(mvc.paths())
        assertEquals(SHA, list["content_sha"])
        val counted = notes.readsAt.toList().groupingBy { it }.eachCount()
        assertTrue(counted.values.all { it == 1 }, "다음 요청이 다시 읽었다: ${counted.filterValues { it > 1 }}")
    }

    @Test
    fun `옛 판의 경로를 쥔 요청은 새 판의 기억을 밀어내지 않는다`() {
        val mvc = mockMvc()
        val oldTree = tree.get("rules-test")
        notes.commit(NEW_SHA, mapOf("$PROCESS/1-question.md" to questionsText(PROCESS, 2), "$PROCESS/3-answer.md" to answersText(PROCESS, 2)))
        tree.rebuild("rules-test", NEW_SHA)
        assertEquals(200, mvc.paths().status)                   // 새 판을 센다
        val newReads = topicReads(NEW_SHA)

        tree.script.addLast(oldTree)                             // 동기화 직전에 트리를 읽은 요청
        val stale = data(mvc.path("cs/os"))
        assertEquals(SHA, stale["content_sha"])
        assertEquals(3, stateOf(stale, PROCESS)["questions_total"], "그 요청은 제 판으로 답한다")

        val fresh = data(mvc.path("cs/os"))
        assertEquals(NEW_SHA, fresh["content_sha"])
        assertEquals(2, stateOf(fresh, PROCESS)["questions_total"])
        assertEquals(newReads, topicReads(NEW_SHA), "옛 판의 요청이 새 판의 기억을 밀어내 새 판을 다시 읽었다")
    }

    // ── 거절 응답 ─────────────────────────────────────────

    @Test
    fun `404 와 422 응답도 no-store 이고 설정에는 있고 트리에 없는 영역은 404 다`() {
        val mvc = mockMvc()
        val missing = mvc.path("cs/language")
        assertEquals(404, missing.status, missing.contentAsString)
        assertEquals("not_found", errorCode(missing))
        assertNoStore(missing)
        listOf(mvc.path("cs/nothing")).forEach { assertEquals(404, it.status); assertNoStore(it) }
        listOf(mvc.path(null), mvc.path("cs/../etc")).forEach { assertEquals(422, it.status); assertNoStore(it) }
    }

    @Test
    fun `거절한 id 는 원문 그대로 로그에 남지 않는다`() {
        val mvc = mockMvc()
        assertEquals(422, mvc.path("cs/../SECRET-MARK\nFAKE-LINE").status)
        assertEquals(404, mvc.path("cs/" + "LONG-MARK".repeat(20)).status)
        val joined = logs.lines.joinToString("\n")
        assertFalse(joined.contains("SECRET-MARK"), joined)
        assertFalse(joined.contains("LONG-MARK".repeat(12)), "100자를 넘는 id 가 그대로 남았다: $joined")
    }

    // ── 조회가 하는 쓰기 ───────────────────────────────────

    @Test
    fun `날짜가 바뀐 뒤의 조회가 하는 쓰기는 마지막 방문일의 갱신뿐이다`() {
        val mvc = mockMvc()
        val (cookie, visitor) = knownVisitor(lastVisitOn = TODAY.minusDays(1))
        completeTopic(visitor, PROCESS, 0)
        val attemptsBefore = records.attempts.toMap()
        val visitorIds = records.visitorsByHash.values.map { it.id }

        assertEquals("loaded", data(mvc.paths(cookie))["progress"])
        assertEquals("loaded", data(mvc.path("cs/os", cookie))["progress"])

        assertEquals(attemptsBefore, records.attempts.toMap())
        assertEquals(visitorIds, records.visitorsByHash.values.map { it.id })
        assertEquals(TODAY, records.visitorsByHash.values.single { it.id == visitor.id }.lastVisitOn)
        val writes = setOf("createSchema", "createVisitor", "recordAttempt", "recordGrade", "recordFirstAttempt", "deleteVisitor",
            "deleteVisitorsLastVisitedBefore", "touchVisit")
        assertEquals(listOf("touchVisit"), records.calls.filter { it in writes }, records.calls.toString())
    }
}
