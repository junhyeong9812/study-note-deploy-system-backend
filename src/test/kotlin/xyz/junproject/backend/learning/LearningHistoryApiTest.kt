package xyz.junproject.backend.learning

import io.mockk.mockk
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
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
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

/**
 * 진행의 히스토리 조회 API(⑩ S4 조각 1b · T2b 의 2) — `GET /api/learning/history?days=<1..84>`.
 * 명세 `docs/cross-cutting/plans/2026-12-06/learning-path/requirement-spec.md` 의 "조각 1b 의 계약 — T2b" 2 와 0절 · 2절 · "T1 의 계약".
 *
 * 하루 = Asia/Seoul 의 날짜(UTC 15:00 에 날이 바뀐다) · 기간 = today 를 포함해 days 일 · answered = 그날 낸 시도의 수(채점 전 · 옛 판도) ·
 * correct = 그 가운데 채점이 CORRECT 인 수(낸 날에 센다) · topics = 그날 시도한 주제(경로 밖도) · completed = 지금 completed 인 경로 안의
 * 주제 가운데 끝낸 날이 그날인 것(끝낸 날 = 지금 판 질문마다의 "가장 나중에 낸 채점된 시도" 가운데 가장 늦은 낸 시각의 날짜).
 *
 * [LearningPathApiTest] 와 같은 틀 — 실제 앱의 문맥을 세우고 HTTP 로만 본다. 기록은 가짜 저장소의 기존 쓰기 길(put · putGrade)로 준비한다.
 * 오늘은 주입한 시계가 정한다 — 공부 기록 서비스의 시계와, 앱이 시계를 빈으로 받는다면 그 빈도 같은 시계다.
 */
@SpringBootTest(
    properties = [
        "study.db.url=jdbc:postgresql://127.0.0.1:1/study",
        "study.db.user=study",
        "study.db.password=unused",
        "management.health.redis.enabled=false",
    ],
)
@Import(LearningHistoryApiTest.Fakes::class)
@DirtiesContext
class LearningHistoryApiTest {

    companion object {
        val ZONE: ZoneId = ZoneId.of("Asia/Seoul")
        /** 한국 시각 2026-12-06 12:00 */
        val NOW: Instant = Instant.parse("2026-12-06T03:00:00Z")
        val TODAY: LocalDate = LocalDate.of(2026, 12, 6)

        val notes = FakeNoteSource()
        val records = FakeProgressRecords()
        val clock = MutableClock(NOW)
        val requestLog = RequestLog(mockk(relaxed = true))
        val json: JsonMapper = JsonMapper.builder().build()

        const val PROCESS = "cs/os/01-process"
        const val INTRO = "cs/os/02-basic/01-intro"
        const val DEEP = "cs/os/02-basic/02-more/01-deep"
        const val THREAD = "cs/os/03-thread"
        const val READING = "cs/os/04-reading"
        const val OLD_COLLECTION = "cs/foundations/01-old"
        const val PLAYGROUND = "playground/java/01-hello"
        const val TCP = "cs/network/01-tcp"

        val QUIZ_TOPICS: Map<String, Int> = linkedMapOf(
            PROCESS to 2,
            INTRO to 1,
            DEEP to 1,
            THREAD to 1,
            "cs/architecture/01-cpu" to 1,
            TCP to 1,
            OLD_COLLECTION to 1,
            PLAYGROUND to 1,
        )

        /** 응답에 나오면 안 되는 글자 — 질문 · 정답 · 요약의 본문, 내가 쓴 답 */
        val BODY_MARKERS = listOf("QUESTION-MARK", "ANSWER-MARK", "ANSWER-TITLE", "SUMMARY-MARK", "MY-ANSWER-MARK")

        fun questionsText(marker: String, count: Int): String =
            "# $marker — 질문\n\n## 질문\n\n" + (1..count).joinToString("\n") { number -> "$number. QUESTION-MARK $marker 의 질문 $number 은 무엇인가?" } + "\n"

        fun answersText(marker: String, count: Int): String =
            "# $marker — 정답\n\n## 정답\n\n" + (1..count).joinToString("\n\n") { number -> "### $number. ANSWER-TITLE $marker $number\n\nANSWER-MARK $marker 의 정답 $number" } + "\n"

        fun contentFiles(): Map<String, String> {
            val files = linkedMapOf<String, String>()
            QUIZ_TOPICS.forEach { (topic, count) ->
                files["$topic/1-question.md"] = questionsText(topic, count)
                files["$topic/2-summary.md"] = "# 요약\n\nSUMMARY-MARK $topic\n"
                files["$topic/3-answer.md"] = answersText(topic, count)
            }
            files["$READING/2-summary.md"] = "# 요약\n\nSUMMARY-MARK $READING\n"
            return files
        }

        fun freshSha(): String = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(40)

        /** 한국 시각의 그 순간 */
        fun kst(date: LocalDate, hour: Int, minute: Int = 0, second: Int = 0): Instant =
            LocalDateTime.of(date, java.time.LocalTime.of(hour, minute, second)).atZone(ZONE).toInstant()

        fun daysAgo(count: Long): LocalDate = TODAY.minusDays(count)
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary
        fun historyTestNotes(): NoteSourcePort = notes

        @Bean @Primary
        fun historyTestRequestLog(): RequestLog = requestLog

        @Bean @Primary
        fun historyTestProgress(): StudyProgressService = StudyProgressService(records, clock, requestLog)

        /** 앱이 시계를 빈으로 받는다면 이 시계를 받는다(지금의 앱에는 시계 빈이 없다) */
        @Bean @Primary
        fun historyTestClock(): Clock = clock
    }

    @Autowired private lateinit var context: WebApplicationContext
    @Autowired private lateinit var treeService: TreeService

    private lateinit var mockMvc: MockMvc
    private lateinit var sha: String
    private var visitorCount = 0

    @BeforeEach
    fun prepare() {
        sha = freshSha()
        notes.currentHeadFails = false
        notes.failingPaths.clear()
        notes.failingAt.clear()
        notes.current.clear()
        notes.history.clear()
        notes.reads.clear()
        notes.readsAt.clear()
        notes.head = sha
        contentFiles().forEach { (path, text) ->
            notes.history[sha to path] = text
            notes.current[path] = text
        }
        treeService.rebuild("learning-history-test", sha)

        records.failing.clear()
        records.visitorsByHash.clear()
        records.attempts.clear()
        records.attemptOwners.clear()
        records.calls.clear()
        clock.instant = NOW

        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    }

    // ── 부르기 · 읽기 ─────────────────────────────────────

    private fun history(cookie: Cookie? = null, days: String? = null): MockHttpServletResponse =
        mockMvc.perform(MockMvcRequestBuilders.get("/api/learning/history").apply {
            if (days != null) param("days", days)
            if (cookie != null) cookie(cookie)
        }).andReturn().response

    @Suppress("UNCHECKED_CAST")
    private fun body(response: MockHttpServletResponse): Map<String, Any?> =
        json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun okData(response: MockHttpServletResponse): Map<String, Any?> {
        assertEquals(200, response.status, response.contentAsString)
        val body = body(response)
        assertEquals(true, body["success"], response.contentAsString)
        return body["data"] as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun errorCode(response: MockHttpServletResponse): Any? = (body(response)["error"] as Map<String, Any?>?)?.get("code")

    @Suppress("UNCHECKED_CAST")
    private fun daysOf(data: Map<String, Any?>) = data["days"] as List<Map<String, Any?>>

    private fun day(data: Map<String, Any?>, date: LocalDate): Map<String, Any?> =
        daysOf(data).singleOrNull { it["date"] == date.toString() } ?: fail("days 에 $date 가 없다: ${daysOf(data).map { it["date"] }}")

    @Suppress("UNCHECKED_CAST")
    private fun topicsOf(day: Map<String, Any?>) = day["topics"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun completedOf(day: Map<String, Any?>) = day["completed"] as List<Map<String, Any?>>

    private fun assertNoStore(response: MockHttpServletResponse) =
        assertTrue(response.getHeaders("Cache-Control").any { it.contains("no-store") }, "Cache-Control=${response.getHeaders("Cache-Control")}")

    private fun assertNoSetCookie(response: MockHttpServletResponse) =
        assertTrue(response.getHeaders("Set-Cookie").isEmpty(), "Set-Cookie=${response.getHeaders("Set-Cookie")}")

    /** 기록이 없는 응답(none · unavailable)의 나머지 — visitor_label · current_path 는 null(칸은 있다), days 는 빈 배열 */
    private fun assertEmptyRest(data: Map<String, Any?>) {
        assertTrue(data.containsKey("visitor_label") && data["visitor_label"] == null, data.toString())
        assertTrue(data.containsKey("current_path") && data["current_path"] == null, data.toString())
        assertEquals(emptyList<Any?>(), data["days"], data.toString())
        assertEquals(TODAY.toString(), data["today"], data.toString())
    }

    // ── 기록 준비(가짜 저장소에 바로 넣는다 — 부른 것으로 세지 않는다) ──

    private fun knownVisitor(): Pair<Cookie, Visitor> {
        visitorCount += 1
        val token = "H".repeat(40) + "%03d".format(visitorCount)
        val visitor = records.createVisitor(VisitorToken.hash(token), TODAY, NOW)
        records.calls.clear()
        return Cookie("study_visitor", token) to visitor
    }

    private fun hashOf(topic: String, number: Int): String {
        val split = QuizSplitter.split(notes.history.getValue(notes.head to "$topic/1-question.md"),
            notes.history.getValue(notes.head to "$topic/3-answer.md")) as QuizSplitResult.Split
        return split.questions.single { it.number == number }.hash
    }

    /** 그 시각에 낸 시도 한 줄 — 채점은 [gradedAt](없으면 낸 시각 1분 뒤)에 붙인다 */
    private fun putAttempt(
        visitor: Visitor, topic: String, number: Int, submittedAt: Instant, grade: Grade? = null,
        gradedAt: Instant = submittedAt.plusSeconds(60), questionHash: String = hashOf(topic, number), contentSha: String = sha,
    ): UUID {
        val attemptId = UUID.randomUUID()
        records.put(visitor.id, AnswerSubmission(attemptId, topic, number, "MY-ANSWER-MARK $topic $number", contentSha, questionHash), submittedAt)
        if (grade != null) records.putGrade(attemptId, grade, gradedAt)
        return attemptId
    }

    private fun completeTopic(visitor: Visitor, topic: String, submittedAt: Instant) {
        (1..QUIZ_TOPICS.getValue(topic)).forEach { number -> putAttempt(visitor, topic, number, submittedAt.plusSeconds(number.toLong()), Grade.CORRECT) }
    }

    // ── 쿠키 · 기록을 읽지 못함 ─────────────────────────────

    @Test
    fun `쿠키가 없으면 progress 는 none 이고 days 는 비고 방문자를 만들지 않고 쿠키를 내리지 않는다`() {
        val response = history()
        val data = okData(response)
        assertEquals("none", data["progress"])
        assertEmptyRest(data)
        assertNoStore(response)
        assertNoSetCookie(response)
        assertTrue(records.visitorsByHash.isEmpty(), "방문자 표가 그대로여야 한다: ${records.visitorsByHash}")
        assertFalse(records.calls.any { it in setOf("createVisitor", "recordFirstAttempt", "recordAttempt") }, records.calls.toString())
    }

    @Test
    fun `모르는 쿠키 값이면 progress 는 none 이고 남의 기록이 섞이지 않는다`() {
        val (_, other) = knownVisitor()
        completeTopic(other, PROCESS, kst(TODAY, 9))
        val visitorsBefore = records.visitorsByHash.toMap()

        listOf("U".repeat(43), "not-a-token").forEach { value ->
            val response = history(Cookie("study_visitor", value))
            val data = okData(response)
            assertEquals("none", data["progress"], value)
            assertEmptyRest(data)
            assertNoSetCookie(response)
        }
        assertEquals(visitorsBefore, records.visitorsByHash.toMap())
    }

    @Test
    fun `기록을 읽지 못하면 progress 는 unavailable 이고 나머지는 none 과 같게 200 이다`() {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, PROCESS, kst(TODAY, 9))
        records.failing += "findVisitor"

        val response = history(cookie)
        val data = okData(response)
        assertEquals("unavailable", data["progress"])
        assertEmptyRest(data)
        assertNoStore(response)
        assertNoSetCookie(response)
    }

    @Test
    fun `기록이 없는 방문자는 loaded 이고 days 는 비고 current_path 는 null 이다`() {
        val (cookie, _) = knownVisitor()
        val data = okData(history(cookie))
        assertEquals("loaded", data["progress"])
        assertEquals(TODAY.toString(), data["today"])
        assertEquals(emptyList<Any?>(), data["days"])
        assertTrue(data.containsKey("current_path") && data["current_path"] == null, data.toString())
        assertNotNull(data["visitor_label"], "방문자면 visitor_label 이 있다: $data")
    }

    // ── 날짜별 수 ─────────────────────────────────────────

    @Test
    fun `answered 는 그날 낸 시도의 수이고 correct 는 그 가운데 채점이 맞음인 수다 - 채점 전과 옛 판의 시도도 센다`() {
        val (cookie, visitor) = knownVisitor()
        val oldHash = QuizSplitter.questionHash("QUESTION-MARK 옛 판의 질문 1 — 글자가 달랐다")
        putAttempt(visitor, PROCESS, 1, kst(TODAY, 9), Grade.CORRECT)
        putAttempt(visitor, PROCESS, 2, kst(TODAY, 9, 5), Grade.WRONG)
        putAttempt(visitor, PROCESS, 2, kst(TODAY, 9, 10))                  // 채점 전
        putAttempt(visitor, PROCESS, 1, kst(TODAY, 9, 15), Grade.CORRECT, questionHash = oldHash, contentSha = freshSha())   // 옛 판의 질문
        putAttempt(visitor, PROCESS, 2, kst(TODAY, 9, 20), Grade.PARTIAL)

        val today = day(okData(history(cookie)), TODAY)
        assertEquals(5, today["answered"], today.toString())
        assertEquals(2, today["correct"], today.toString())
    }

    @Test
    fun `correct 는 채점한 날이 아니라 낸 날에 센다`() {
        val (cookie, visitor) = knownVisitor()
        val yesterday = daysAgo(1)
        putAttempt(visitor, THREAD, 1, kst(yesterday, 22), Grade.CORRECT, gradedAt = kst(TODAY, 8))

        val data = okData(history(cookie))
        assertEquals(listOf(yesterday.toString()), daysOf(data).map { it["date"] }, "채점한 날(오늘)은 시도가 없으니 days 에 없다")
        val previous = day(data, yesterday)
        assertEquals(1, previous["answered"])
        assertEquals(1, previous["correct"])
    }

    @Test
    fun `하루는 한국 시각의 날짜다 - UTC 15시에 날이 바뀐다`() {
        val (cookie, visitor) = knownVisitor()
        val boundaryDay = daysAgo(1)                                          // 12-05
        // 12-04T14:59:59Z = 한국 12-04 23:59:59 · 12-04T15:00:00Z = 한국 12-05 00:00:00
        putAttempt(visitor, THREAD, 1, kst(boundaryDay, 0).minusSeconds(1), Grade.WRONG)
        putAttempt(visitor, THREAD, 1, kst(boundaryDay, 0), Grade.CORRECT)
        assertEquals(Instant.parse("2026-12-04T15:00:00Z"), kst(boundaryDay, 0), "준비의 시각 확인")

        val data = okData(history(cookie))
        assertEquals(listOf(boundaryDay.toString(), daysAgo(2).toString()), daysOf(data).map { it["date"] })
        assertEquals(1, day(data, boundaryDay)["answered"])
        assertEquals(1, day(data, boundaryDay)["correct"])
        assertEquals(1, day(data, daysAgo(2))["answered"])
        assertEquals(0, day(data, daysAgo(2))["correct"])
    }

    @Test
    fun `days 는 시도가 있는 날만 최근 날짜 먼저다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, THREAD, 1, kst(daysAgo(5), 10))
        putAttempt(visitor, THREAD, 1, kst(TODAY, 10))
        putAttempt(visitor, THREAD, 1, kst(daysAgo(3), 10))

        val data = okData(history(cookie))
        assertEquals(listOf(TODAY, daysAgo(3), daysAgo(5)).map(LocalDate::toString), daysOf(data).map { it["date"] })
    }

    @Test
    fun `기간은 today 를 포함해 days 일이다 - days=1 이면 오늘만이다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, THREAD, 1, kst(TODAY, 0))
        putAttempt(visitor, THREAD, 1, kst(TODAY, 0).minusSeconds(1))        // 어제 23:59:59

        assertEquals(listOf(TODAY.toString()), daysOf(okData(history(cookie, "1"))).map { it["date"] })
    }

    @Test
    fun `기간의 첫날은 넣고 그 앞날은 넣지 않는다 - days=3`() {
        val (cookie, visitor) = knownVisitor()
        val first = daysAgo(2)
        putAttempt(visitor, THREAD, 1, kst(first, 0))
        putAttempt(visitor, THREAD, 1, kst(first, 0).minusSeconds(1))

        assertEquals(listOf(first.toString()), daysOf(okData(history(cookie, "3"))).map { it["date"] })
    }

    @Test
    fun `days 가 없으면 84 일이다`() {
        val (cookie, visitor) = knownVisitor()
        val first = daysAgo(83)
        putAttempt(visitor, THREAD, 1, kst(first, 0))
        putAttempt(visitor, THREAD, 1, kst(first, 0).minusSeconds(1))

        assertEquals(listOf(first.toString()), daysOf(okData(history(cookie))).map { it["date"] })
        assertEquals(listOf(first.toString()), daysOf(okData(history(cookie, "84"))).map { it["date"] })
    }

    // ── 그날의 주제 ───────────────────────────────────────

    @Test
    fun `topics 는 그날 시도한 주제마다의 수이고 경로 밖의 주제도 싣고 시도 수가 많은 차례이며 같으면 경로 글자순이다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, THREAD, 1, kst(TODAY, 8), Grade.CORRECT)
        putAttempt(visitor, PLAYGROUND, 1, kst(TODAY, 8, 1), Grade.CORRECT)
        putAttempt(visitor, PLAYGROUND, 1, kst(TODAY, 8, 2))
        putAttempt(visitor, OLD_COLLECTION, 1, kst(TODAY, 8, 3), Grade.WRONG)
        putAttempt(visitor, OLD_COLLECTION, 1, kst(TODAY, 8, 4), Grade.WRONG)
        putAttempt(visitor, PROCESS, 1, kst(TODAY, 8, 5), Grade.CORRECT)
        putAttempt(visitor, PROCESS, 2, kst(TODAY, 8, 6), Grade.WRONG)
        putAttempt(visitor, PROCESS, 2, kst(TODAY, 8, 7), Grade.CORRECT)

        val topics = topicsOf(day(okData(history(cookie)), TODAY))
        assertEquals(
            listOf(
                mapOf("topic" to PROCESS, "name" to "01-process", "answered" to 3, "correct" to 2),
                mapOf("topic" to OLD_COLLECTION, "name" to "01-old", "answered" to 2, "correct" to 0),
                mapOf("topic" to PLAYGROUND, "name" to "01-hello", "answered" to 2, "correct" to 1),
                mapOf("topic" to THREAD, "name" to "03-thread", "answered" to 1, "correct" to 1),
            ),
            topics,
        )
    }

    @Test
    fun `topics 의 name 은 주제 폴더의 이름이다 - 묶음 안의 주제도 마지막 조각이다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, DEEP, 1, kst(TODAY, 8))

        val topics = topicsOf(day(okData(history(cookie)), TODAY))
        assertEquals(listOf(mapOf("topic" to DEEP, "name" to "01-deep", "answered" to 1, "correct" to 0)), topics)
    }

    @Test
    fun `topics 는 그날의 시도만 센다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, THREAD, 1, kst(TODAY, 8))
        putAttempt(visitor, THREAD, 1, kst(daysAgo(1), 8), Grade.CORRECT)
        putAttempt(visitor, PROCESS, 1, kst(daysAgo(1), 9))

        val data = okData(history(cookie))
        assertEquals(listOf(mapOf("topic" to THREAD, "name" to "03-thread", "answered" to 1, "correct" to 0)), topicsOf(day(data, TODAY)))
        assertEquals(listOf(PROCESS, THREAD), topicsOf(day(data, daysAgo(1))).map { it["topic"] })
    }

    // ── 그날 끝낸 주제 ─────────────────────────────────────

    @Test
    fun `끝낸 날은 질문마다 가장 나중에 낸 채점된 시도 가운데 가장 늦은 낸 시각의 날짜다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, PROCESS, 1, kst(daysAgo(3), 10), Grade.CORRECT)
        putAttempt(visitor, PROCESS, 2, kst(daysAgo(1), 10), Grade.CORRECT)   // 마지막 질문을 맞힌 날 — 12-05
        putAttempt(visitor, PROCESS, 1, kst(TODAY, 10))                       // 다시 풀고 채점하지 않음 — 끝낸 날을 옮기지 않는다

        val data = okData(history(cookie))
        assertEquals(listOf(mapOf("topic" to PROCESS, "name" to "01-process")), completedOf(day(data, daysAgo(1))))
        assertEquals(emptyList<Any?>(), completedOf(day(data, TODAY)), "채점 전의 시도는 끝낸 날을 옮기지 않는다")
        assertEquals(emptyList<Any?>(), completedOf(day(data, daysAgo(3))))
    }

    @Test
    fun `끝낸 뒤 다시 풀어 맞히면 끝낸 날은 그 나중의 날이다`() {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, THREAD, kst(daysAgo(2), 10))
        putAttempt(visitor, THREAD, 1, kst(TODAY, 10), Grade.CORRECT)

        val data = okData(history(cookie))
        assertEquals(listOf(mapOf("topic" to THREAD, "name" to "03-thread")), completedOf(day(data, TODAY)))
        assertEquals(emptyList<Any?>(), completedOf(day(data, daysAgo(2))), "한 주제는 한 날에만 실린다")
    }

    @Test
    fun `끝낸 날은 채점한 날이 아니라 낸 날이다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, THREAD, 1, kst(daysAgo(1), 23), Grade.CORRECT, gradedAt = kst(TODAY, 1))

        val data = okData(history(cookie))
        assertEquals(listOf(mapOf("topic" to THREAD, "name" to "03-thread")), completedOf(day(data, daysAgo(1))))
    }

    @Test
    fun `지금 completed 가 아닌 주제는 completed 에 없다 - 맞힌 뒤 틀림 또는 옛 판의 맞음뿐`() {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, PROCESS, kst(daysAgo(2), 10))
        putAttempt(visitor, PROCESS, 2, kst(daysAgo(1), 10), Grade.WRONG)      // 다시 풀어 틀림 — 지금은 in_progress
        val oldHash = QuizSplitter.questionHash("QUESTION-MARK 옛 판의 thread 질문 — 글자가 달랐다")
        putAttempt(visitor, THREAD, 1, kst(TODAY, 10), Grade.CORRECT, questionHash = oldHash, contentSha = freshSha())

        val data = okData(history(cookie))
        assertEquals(3, daysOf(data).size, daysOf(data).toString())
        daysOf(data).forEach { entry -> assertEquals(emptyList<Any?>(), completedOf(entry), entry.toString()) }
    }

    @Test
    fun `경로 밖의 주제는 끝내도 completed 에 없다`() {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, PLAYGROUND, kst(TODAY, 10))
        completeTopic(visitor, OLD_COLLECTION, kst(TODAY, 11))

        val today = day(okData(history(cookie)), TODAY)
        assertEquals(2, topicsOf(today).size, today.toString())
        // 조각 2: playground/java 는 이제 경로라 끝낸 그 주제가 실린다(경로 밖은 설정 밖의 cs/foundations 뿐)
        assertEquals(listOf(mapOf("topic" to PLAYGROUND, "name" to "01-hello")), completedOf(today))
    }

    @Test
    fun `묶음 안의 주제의 completed 의 name 은 경로에서의 이름이다`() {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, DEEP, kst(TODAY, 10))

        val today = day(okData(history(cookie)), TODAY)
        assertEquals(listOf(mapOf("topic" to DEEP, "name" to "02-basic/02-more/01-deep")), completedOf(today))
        assertEquals("01-deep", topicsOf(today).single()["name"], "topics 의 name 은 폴더 이름(마지막 조각)")
    }

    @Test
    fun `기간 밖에 끝낸 주제는 싣지 않는다`() {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, PROCESS, kst(daysAgo(5), 10))
        putAttempt(visitor, THREAD, 1, kst(TODAY, 10))

        val data = okData(history(cookie, "3"))
        assertEquals(listOf(TODAY.toString()), daysOf(data).map { it["date"] })
        assertEquals(emptyList<Any?>(), completedOf(day(data, TODAY)))
    }

    @Test
    fun `날 하나의 칸은 date answered correct topics completed 이다`() {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, THREAD, kst(TODAY, 10))

        val today = day(okData(history(cookie)), TODAY)
        // 조각 2: 날마다 읽음 수(read)가 더해진다
        assertEquals(setOf("date", "answered", "correct", "read", "topics", "completed"), today.keys, today.toString())
        topicsOf(today).forEach { assertEquals(setOf("topic", "name", "answered", "correct"), it.keys, it.toString()) }
        completedOf(today).forEach { assertEquals(setOf("topic", "name"), it.keys, it.toString()) }
    }

    // ── 지금의 경로 · 방문자 표시 ───────────────────────────

    @Test
    fun `current_path 는 resume 의 경로의 요약이다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, TCP, 1, kst(daysAgo(1), 10))
        completeTopic(visitor, PROCESS, kst(TODAY, 9))                         // 가장 최근 — cs/os

        val data = okData(history(cookie))
        assertEquals("loaded", data["progress"])
        assertEquals(mapOf("id" to "cs/os", "name" to "os", "topics_total" to 5, "topics_completed" to 1), data["current_path"],
            "cs/os 의 주제 = 01-process · 02-basic/01-intro · 02-basic/02-more/01-deep · 03-thread · 04-reading")
    }

    @Test
    fun `경로 안의 기록이 없으면 current_path 는 null 이다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, PLAYGROUND, 1, kst(TODAY, 9))

        val data = okData(history(cookie))
        assertEquals("loaded", data["progress"])
        // 조각 2: playground/java 는 이제 경로라 그 시도의 경로가 current_path 다
        assertEquals(mapOf("id" to "playground/java", "name" to "Java 훈련", "topics_total" to 1, "topics_completed" to 0), data["current_path"], data.toString())
        assertEquals(1, daysOf(data).size, "경로 밖의 시도도 days 에는 실린다")
    }

    @Test
    fun `visitor_label 은 서버의 방문자 식별자의 앞 6자이고 쿠키의 토큰이 아니다`() {
        val (cookie, visitor) = knownVisitor()
        val (otherCookie, other) = knownVisitor()
        putAttempt(visitor, THREAD, 1, kst(TODAY, 9))

        val label = okData(history(cookie))["visitor_label"]
        val otherLabel = okData(history(otherCookie))["visitor_label"]
        assertTrue(label is String && label.isNotEmpty() && label.length <= 6, "label=$label")
        // 서버의 방문자 식별자 — 방문자 ID 또는 저장소가 쥔 토큰의 해시. 어느 쪽이든 앞 6자
        val candidates = setOf(visitor.id.toString().take(6), VisitorToken.hash(cookie.value).take(6))
        assertTrue(label in candidates, "label=$label · 기대 후보=$candidates")
        assertTrue(otherLabel in setOf(other.id.toString().take(6), VisitorToken.hash(otherCookie.value).take(6)), "otherLabel=$otherLabel")
        assertNotEquals(label, otherLabel, "방문자마다 다르다")
        assertFalse(cookie.value.startsWith(label as String), "쿠키의 토큰의 앞자리다: $label")
    }

    // ── 섞임 · 쓰기 · 싣지 않는 것 ──────────────────────────

    @Test
    fun `다른 방문자의 기록이 섞이지 않는다`() {
        val (mine, me) = knownVisitor()
        val (_, other) = knownVisitor()
        putAttempt(me, THREAD, 1, kst(TODAY, 9))
        completeTopic(other, PROCESS, kst(TODAY, 10))
        putAttempt(other, PLAYGROUND, 1, kst(daysAgo(1), 10))

        val data = okData(history(mine))
        assertEquals(listOf(TODAY.toString()), daysOf(data).map { it["date"] })
        val today = day(data, TODAY)
        assertEquals(1, today["answered"])
        assertEquals(listOf(THREAD), topicsOf(today).map { it["topic"] })
        assertEquals(emptyList<Any?>(), completedOf(today))
        assertEquals(mapOf("id" to "cs/os", "name" to "os", "topics_total" to 5, "topics_completed" to 0), data["current_path"])
    }

    @Test
    fun `히스토리의 조회는 기록을 바꾸지 않는다`() {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, PROCESS, kst(daysAgo(1), 9))
        putAttempt(visitor, THREAD, 1, kst(TODAY, 9))
        val attemptsBefore = records.attempts.toMap()
        val visitorsBefore = records.visitorsByHash.toMap()

        assertEquals("loaded", okData(history(cookie))["progress"])
        assertEquals("loaded", okData(history(cookie, "7"))["progress"])

        assertEquals(attemptsBefore, records.attempts.toMap(), "시도 · 채점이 바뀌었다")
        assertEquals(visitorsBefore, records.visitorsByHash.toMap(), "방문자 표가 바뀌었다")
        val writes = setOf("createSchema", "createVisitor", "recordAttempt", "recordGrade", "recordFirstAttempt", "deleteVisitor", "deleteVisitorsLastVisitedBefore")
        assertTrue(records.calls.none { it in writes }, "조회가 저장소에 썼다: ${records.calls}")
    }

    @Test
    fun `응답에 답의 글자 질문 글자 쿠키의 토큰이 없다`() {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, PROCESS, kst(TODAY, 9))
        putAttempt(visitor, PLAYGROUND, 1, kst(TODAY, 10))

        val response = history(cookie)
        assertEquals(200, response.status, response.contentAsString)
        BODY_MARKERS.forEach { marker -> assertFalse(response.contentAsString.contains(marker), "본문($marker)이 응답에 있다: ${response.contentAsString}") }
        assertFalse(response.contentAsString.contains(cookie.value), "쿠키의 토큰이 응답에 있다")
        assertFalse(response.contentAsString.contains(VisitorToken.hash(cookie.value)), "토큰의 해시 전체가 응답에 있다")
        assertNoStore(response)
        assertNoSetCookie(response)
    }

    // ── 입력 검증 ─────────────────────────────────────────

    @Test
    fun `days 가 정수가 아니거나 1 미만이거나 84 초과면 422 invalid_request 다`() {
        val (cookie, _) = knownVisitor()
        listOf("0", "85", "-1", "abc", "1.5", "84x", "99999999999999999999").forEach { value ->
            val response = history(cookie, value)
            assertEquals(422, response.status, "days=$value: ${response.contentAsString}")
            assertEquals("invalid_request", errorCode(response), value)
            assertNoStore(response)
        }
    }

    @Test
    fun `days 의 경계 1 과 84 는 받는다`() {
        val (cookie, _) = knownVisitor()
        listOf("1", "84").forEach { value ->
            assertEquals("loaded", okData(history(cookie, value))["progress"], value)
        }
    }
}
