package xyz.junproject.backend.learning

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.api.LearningController
import xyz.junproject.backend.learning.domain.LearningPlan
import xyz.junproject.backend.learning.usecase.LearningPathService
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.api.VisitorCookie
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
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * 학습 경로 설정을 바꾸기 전과 뒤(학습 경로 설정 LPC-2 — 명세 `docs/cross-cutting/plans/2026-12-23/learning-path-config/requirement-spec.md`
 * ② 불변식 1 · 2, 설계 `design.md` 4.1 의 불1 · 불2 · ③-1).
 *
 * 같은 꾸민 트리 · 같은 방문자 · 같은 기록 위에 **옛 설정**(테스트 리소스 [BEFORE_RESOURCE] — 지금 설정에서 세 영역의 `orders` 항목만 뺀 것)과
 * **새 설정**(실제 리소스 [LearningPlan.RESOURCE])으로 서비스 둘을 세워 `/api/learning/paths` · `/api/learning/path?id=` 의 답을 견준다.
 * - 차례를 적은 세 경로([LearningPathRealConfigTest.THREE_AREA_TOPICS]): 주제의 집합과 주제마다의 상태 · 수, 경로의 전체 · 끝냄 · 시작 수가 같다.
 *   달라도 되는 것은 주제의 차례와 그에 따르는 `next_topic`(첫 미완료 주제) · 그 경로로 가는 이어서 공부의 주제뿐이다.
 *   그 값은 새 차례의 첫 미완료 주제이고 경로 목록 · 경로 하나 · 이어서 공부가 같은 값을 준다.
 * - 그 밖의 경로 · 묶음 · 이어서 공부는 글자까지 같다.
 */
class LearningPathOrderChangeTest {
    private val sha = "8888888888888888888888888888888888888888"
    private val notes = FakeNoteSource()
    private val records = FakeProgressRecords()
    private val logs = LogCapture()
    private val json = JsonMapper.builder().build()
    private val services = mutableListOf<LearningPathService>()
    private var visitorCount = 0

    @AfterEach
    fun close() {
        services.forEach { it.close() }
        logs.close()
    }

    companion object {
        /** 차례를 적기 전의 설정 — 지금 `src/main/resources/learning-paths.json` 에서 세 영역의 `orders` 항목만 뺀 것(낡으면 아래 첫 테스트가 실패한다) */
        const val BEFORE_RESOURCE = "learning/learning-paths-before-three-area-orders.json"

        val NOW: Instant = Instant.parse("2026-12-23T03:00:00Z")
        val TODAY: LocalDate = LocalDate.of(2026, 12, 23)
        val EARLIER: Instant = Instant.parse("2026-12-20T03:00:00Z")

        /** 주제마다 질문 둘 — 하나만 맞으면 in_progress, 둘 다 맞으면 completed */
        const val QUESTION_COUNT = 2

        /** 질문 글이 없는 주제(reading) — 세 영역 안에도 하나 둔다(읽음 표시가 차례와 무관하게 쓰이는지) */
        const val WEB_READING_TOPIC = "cs/web-platform/22-islands-and-micro-frontends"

        /** 변천사의 새 갈래의 편 — 학습 파일 셋이 있어 quiz 다 */
        const val HISTORY_QUIZ_TOPIC = "history/go/01-탄생-1.0"

        /** 세 영역 밖의 경로 — 글자까지 같아야 한다 */
        val OTHER_QUIZ_TOPICS = listOf("cs/os/01-process", "cs/os/02-thread", "cs/math/01-logic", "playground/css/grid/01-x", HISTORY_QUIZ_TOPIC)
        val OTHER_READING_TOPICS = listOf("history/java/jdk-1.0", "history/java/java-5")

        fun questionsText(marker: String): String =
            "# $marker — 질문\n\n## 질문\n\n" + (1..QUESTION_COUNT).joinToString("\n") { number -> "$number. $marker 의 질문 $number 은 무엇인가?" } + "\n"

        fun answersText(marker: String): String =
            "# $marker — 정답\n\n## 정답\n\n" + (1..QUESTION_COUNT).joinToString("\n\n") { number -> "### $number. 정답\n\n$marker 의 정답 $number" } + "\n"
    }

    private fun put(path: String, text: String) {
        notes.history[sha to path] = text
        notes.current[path] = text
    }

    private fun putQuizTopic(topic: String) {
        put("$topic/1-question.md", questionsText(topic))
        put("$topic/3-answer.md", answersText(topic))
    }

    /** 세 영역은 글 저장소의 실제 폴더 이름 그대로 · 그 밖의 경로는 몇 주제씩 */
    private fun putTree() {
        notes.head = sha
        LearningPathRealConfigTest.THREE_AREA_TOPICS.forEach { (pathId, folders) ->
            folders.map { "$pathId/$it" }.filter { it != WEB_READING_TOPIC }.forEach(::putQuizTopic)
        }
        put("$WEB_READING_TOPIC/2-summary.md", "# 글\n")
        OTHER_QUIZ_TOPICS.forEach(::putQuizTopic)
        put("$HISTORY_QUIZ_TOPIC/4-study.md", "# 단계 학습\n")
        (OTHER_READING_TOPICS + HISTORY_QUIZ_TOPIC).forEach { topic -> put("$topic/post.md", "# 편\n") }
    }

    /** 같은 트리 · 같은 기록 저장소 위의 두 설정 — (옛, 새) */
    private fun beforeAndAfter(): Pair<MockMvc, MockMvc> {
        putTree()
        val tree = TreeService(notes, logs.requestLog).also { it.rebuild("learning-order-change-test", sha) }
        val clock = MutableClock(NOW)
        fun mockMvc(plan: LearningPlan): MockMvc {
            val service = LearningPathService(plan, tree, notes, StudyProgressService(records, clock, logs.requestLog), logs.requestLog, clock = clock)
                .also { services += it }
            return MockMvcBuilders.standaloneSetup(LearningController(service, logs.requestLog)).build()
        }
        val before = javaClass.classLoader.getResourceAsStream(BEFORE_RESOURCE)!!.use(LearningPlan::read)
        val after = javaClass.classLoader.getResourceAsStream(LearningPlan.RESOURCE)!!.use(LearningPlan::read)
        return mockMvc(before) to mockMvc(after)
    }

    // ── 기록 준비(가짜 저장소에 바로 넣는다) ─────────────────────────

    private fun knownVisitor(): Pair<Cookie, Visitor> {
        visitorCount += 1
        val token = "R".repeat(40) + "%03d".format(visitorCount)
        val visitor = records.createVisitor(VisitorToken.hash(token), TODAY, NOW)
        return Cookie(VisitorCookie.NAME, token) to visitor
    }

    private fun hashOf(topic: String, number: Int): String {
        val split = QuizSplitter.split(notes.history.getValue(sha to "$topic/1-question.md"), notes.history.getValue(sha to "$topic/3-answer.md"))
            as QuizSplitResult.Split
        return split.questions.single { it.number == number }.hash
    }

    private fun putAttempt(visitor: Visitor, topic: String, number: Int, minutesAfter: Long, grade: Grade) {
        val attemptId = UUID.randomUUID()
        val submittedAt = EARLIER.plusSeconds(minutesAfter * 60)
        records.put(visitor.id, AnswerSubmission(attemptId, topic, number, "MY-ANSWER $topic $number", sha, hashOf(topic, number)), submittedAt)
        records.putGrade(attemptId, grade, submittedAt.plusSeconds(30))
    }

    private fun completeTopic(visitor: Visitor, topic: String, minutesAfter: Long) =
        (1..QUESTION_COUNT).forEach { number -> putAttempt(visitor, topic, number, minutesAfter + number, Grade.CORRECT) }

    private fun markRead(visitor: Visitor, topic: String, minutesAfter: Long) {
        val markedAt = EARLIER.plusSeconds(minutesAfter * 60)
        records.recordReadingMark(visitor.id, topic, true, markedAt, markedAt.minusSeconds(3_600), markedAt.plusSeconds(3_600), 1_000)
    }

    /**
     * 세 영역 곳곳의 기록 — 이름순에서 앞인 주제 · 뒤인 주제 · 끝낸 주제 · 하다 만 주제 · 틀린 주제 · 읽음 표시, 그리고 세 영역 밖의 기록.
     * [latestIn] 의 주제에 가장 나중의 활동을 둔다(이어서 공부가 가는 경로)
     */
    private fun studiedVisitor(latestIn: String): Cookie {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, "cs/data-structure/01-data-structures-basics", 0)
        putAttempt(visitor, "cs/data-structure/05-hashmap", 1, 10, Grade.CORRECT)
        completeTopic(visitor, "cs/data-structure/44-ds-incidents", 20)
        putAttempt(visitor, "cs/data-structure/lsm-merge-model", 1, 30, Grade.WRONG)
        completeTopic(visitor, "cs/algorithm/01-elementary-sort", 40)
        putAttempt(visitor, "cs/algorithm/06-binary-search", 2, 50, Grade.CORRECT)
        completeTopic(visitor, "cs/web-platform/01-browser-architecture", 60)
        putAttempt(visitor, "cs/web-platform/27-modal-dialog-behavior", 1, 70, Grade.CORRECT)
        markRead(visitor, WEB_READING_TOPIC, 80)
        completeTopic(visitor, "cs/math/01-logic", 90)
        markRead(visitor, "history/java/jdk-1.0", 100)
        completeTopic(visitor, "playground/css/grid/01-x", 110)
        completeTopic(visitor, HISTORY_QUIZ_TOPIC, 120)
        putAttempt(visitor, latestIn, 1, 200, Grade.CORRECT)
        return cookie
    }

    // ── 부르기 · 읽기 ─────────────────────────────────────

    private fun MockMvc.paths(cookie: Cookie?): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.get("/api/learning/paths").apply { if (cookie != null) cookie(cookie) }).andReturn().response

    private fun MockMvc.path(id: String, cookie: Cookie?): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.get("/api/learning/path").param("id", id).apply { if (cookie != null) cookie(cookie) }).andReturn().response

    @Suppress("UNCHECKED_CAST")
    private fun data(response: MockHttpServletResponse): Map<String, Any?> {
        assertEquals(200, response.status, response.contentAsString)
        return (json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>)["data"] as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun groupsOf(data: Map<String, Any?>) = data["groups"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun pathsOf(group: Map<String, Any?>) = group["paths"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun topicsOf(data: Map<String, Any?>) = data["topics"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun resumeOf(data: Map<String, Any?>) = data["resume"] as Map<String, Any?>?

    private fun summaryOf(data: Map<String, Any?>, pathId: String) = groupsOf(data).flatMap(::pathsOf).single { it["id"] == pathId }

    private fun isReordered(pathId: String) = pathId in LearningPathRealConfigTest.THREE_AREA_TOPICS

    /** 첫 미완료 주제(in_progress · not_started) — next_topic 의 뜻 */
    private fun firstUnfinished(topics: List<Map<String, Any?>>) =
        topics.firstOrNull { it["state"] == "in_progress" || it["state"] == "not_started" }?.let { mapOf("topic" to it["topic"], "name" to it["name"]) }

    /** 옛 설정과 새 설정의 경로 목록을 견준다 — 경로 하나의 답을 견줄 경로 id 를 돌려준다 */
    private fun assertPathListKept(before: MockMvc, after: MockMvc, cookie: Cookie?, label: String): List<String> {
        val old = data(before.paths(cookie))
        val new = data(after.paths(cookie))
        assertEquals(old - "groups" - "resume", new - "groups" - "resume", "$label: 경로 목록의 칸")

        val oldResume = resumeOf(old)
        val newResume = resumeOf(new)
        if (oldResume != null && isReordered(oldResume["path_id"] as String)) {
            assertEquals(oldResume["path_id"], newResume?.get("path_id"), "$label: 이어서 공부의 경로")
        } else {
            assertEquals(oldResume, newResume, "$label: 이어서 공부")
        }

        val oldGroups = groupsOf(old)
        val newGroups = groupsOf(new)
        assertEquals(oldGroups.map { it - "paths" }, newGroups.map { it - "paths" }, "$label: 묶음")
        assertEquals(oldGroups.map { group -> pathsOf(group).map { it["id"] } }, newGroups.map { group -> pathsOf(group).map { it["id"] } }, "$label: 묶음마다 경로")
        oldGroups.zip(newGroups).forEach { (oldGroup, newGroup) ->
            pathsOf(oldGroup).zip(pathsOf(newGroup)).forEach { (oldPath, newPath) ->
                if (isReordered(oldPath["id"] as String)) {
                    assertEquals(oldPath - "next_topic", newPath - "next_topic", "$label: ${oldPath["id"]} 의 전체 · 끝냄 · 시작 수")
                } else {
                    assertEquals(oldPath, newPath, "$label: ${oldPath["id"]}")
                }
            }
        }
        return oldGroups.flatMap { group -> pathsOf(group).map { it["id"] as String } }
    }

    /** 옛 설정과 새 설정의 경로 하나를 견준다 */
    private fun assertPathKept(before: MockMvc, after: MockMvc, pathId: String, cookie: Cookie?, label: String) {
        val old = data(before.path(pathId, cookie))
        val new = data(after.path(pathId, cookie))
        if (!isReordered(pathId)) {
            assertEquals(old, new, "$label: $pathId")
            return
        }
        assertEquals(old - "topics" - "next_topic", new - "topics" - "next_topic", "$label: $pathId 의 칸")
        val byTopic = { topics: List<Map<String, Any?>> -> topics.sortedBy { it["topic"] as String } }
        assertEquals(byTopic(topicsOf(old)), byTopic(topicsOf(new)), "$label: $pathId 의 주제마다 상태 · 수")
    }

    private fun assertKept(before: MockMvc, after: MockMvc, cookie: Cookie?, label: String) {
        val pathIds = assertPathListKept(before, after, cookie, label)
        assertTrue(LearningPathRealConfigTest.THREE_AREA_TOPICS.keys.all { it in pathIds }, "준비: 세 경로가 목록에 있다 — $pathIds")
        assertTrue(OTHER_QUIZ_TOPICS.map { it.split("/").take(2).joinToString("/") }.all { it in pathIds }, "준비: 그 밖의 경로가 목록에 있다 — $pathIds")
        pathIds.forEach { pathId -> assertPathKept(before, after, pathId, cookie, label) }
        assertNextTopicFollowsNewOrder(after, cookie, label)
    }

    /** 세 경로의 다음 주제 — 경로 목록 · 경로 하나 · (그 경로를 가리키는) 이어서 공부가 모두 새 차례의 첫 미완료 주제다 */
    private fun assertNextTopicFollowsNewOrder(after: MockMvc, cookie: Cookie?, label: String) {
        val list = data(after.paths(cookie))
        LearningPathRealConfigTest.THREE_AREA_TOPICS.keys.forEach { pathId ->
            val detail = data(after.path(pathId, cookie))
            val expected = firstUnfinished(topicsOf(detail))
            assertNotNull(expected, "준비: $pathId 에 미완료 주제가 있다")
            assertEquals(expected, detail["next_topic"], "$label: $pathId 의 next_topic")
            assertEquals(expected, summaryOf(list, pathId)["next_topic"], "$label: 경로 목록의 $pathId 의 next_topic")
            val resume = resumeOf(list)
            if (resume?.get("path_id") == pathId) assertEquals(expected, resume - "path_id", "$label: 이어서 공부의 주제")
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun config(resource: String): Map<String, Any?> =
        javaClass.classLoader.getResourceAsStream(resource)!!.use { json.readValue(it, Map::class.java) } as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun ordersOf(config: Map<String, Any?>) = config["orders"] as List<Map<String, Any?>>

    // ── 테스트 ─────────────────────────────────────────────

    @Test
    fun `옛 설정과 새 설정은 orders 의 세 항목만 다르다`() {
        val old = config(BEFORE_RESOURCE)
        val new = config(LearningPlan.RESOURCE)
        assertEquals(new - "orders", old - "orders", "orders 밖의 칸")
        val (added, kept) = ordersOf(new).partition { isReordered(it["path"] as String) }
        assertEquals(kept, ordersOf(old), "세 영역 밖의 orders")
        assertEquals(LearningPathRealConfigTest.THREE_AREA_TOPICS.keys, added.map { it["path"] }.toSet(), "새 설정에만 있는 orders")
        assertEquals(3, added.size, "새 설정에만 있는 orders 의 수")
    }

    @Test
    fun `옛 설정과 새 설정은 세 영역의 차례만 다르다 - 준비`() {
        val (before, after) = beforeAndAfter()
        LearningPathRealConfigTest.THREE_AREA_TOPICS.keys.forEach { pathId ->
            val oldNames = topicsOf(data(before.path(pathId, null))).map { it["name"] }
            val newNames = topicsOf(data(after.path(pathId, null))).map { it["name"] }
            assertEquals(oldNames.sortedBy { it as String }, oldNames, "준비: 옛 설정의 $pathId 는 이름순이다")
            assertNotEquals(oldNames, newNames, "$pathId 의 차례가 바뀌지 않았다 — 견주는 테스트가 아무것도 지키지 않는다")
        }
    }

    @Test
    fun `설정을 바꾸기 전과 뒤에 기존 경로의 주제마다 상태와 수가 같다 - 세 영역에서 공부한 방문자`() {
        val (before, after) = beforeAndAfter()
        val cookie = studiedVisitor(latestIn = "cs/os/02-thread")
        val dataStructure = summaryOf(data(before.paths(cookie)), "cs/data-structure")
        assertEquals(2, dataStructure["topics_completed"], "준비: 끝낸 주제가 있다 — $dataStructure")
        assertEquals(4, dataStructure["topics_started"], "준비: 시작한 주제가 있다 — $dataStructure")
        val historyTopic = topicsOf(data(after.path("history/go", cookie))).single()
        assertEquals("quiz" to "completed", historyTopic["kind"] to historyTopic["state"], "준비: 변천사 새 갈래의 편은 끝낸 퀴즈 주제다 — $historyTopic")
        assertKept(before, after, cookie, "세 영역에서 공부한 방문자")
    }

    @Test
    fun `설정을 바꾸기 전과 뒤에 이어서 공부는 같은 경로로 간다 - 가장 나중의 활동이 data-structure 인 방문자`() {
        val (before, after) = beforeAndAfter()
        val cookie = studiedVisitor(latestIn = "cs/data-structure/10-lru-cache")
        val resume = resumeOf(data(before.paths(cookie)))
        assertEquals("cs/data-structure", resume?.get("path_id"), "준비: 이어서 공부가 data-structure 로 간다 — $resume")
        assertKept(before, after, cookie, "data-structure 를 이어 가는 방문자")
    }

    @Test
    fun `다음 주제와 이어서 공부는 옛 차례가 아니라 새 차례의 첫 미완료 주제다`() {
        val (before, after) = beforeAndAfter()
        // 경로 → (끝낸 주제, 옛 차례의 다음 주제, 새 차례의 다음 주제) — 두 차례의 답이 갈리는 데까지 끝낸 방문자
        listOf(
            Triple("cs/data-structure", listOf("01-data-structures-basics"), "01-dynamic-array" to "02-adt-and-cost-contracts"),
            Triple("cs/algorithm", listOf("01-algorithm-basics", "01-elementary-sort", "02-asymptotic-analysis"), "02-merge-sort" to "03-recursion"),
            Triple("cs/web-platform", LearningPathRealConfigTest.WEB_PLATFORM_ORDER.take(22), "23-web-symptom-index" to "25-stacking-context-and-containing-block"),
        ).forEach { (pathId, finished, nextNames) ->
            val (cookie, visitor) = knownVisitor()
            finished.map { "$pathId/$it" }.forEachIndexed { index, topic ->
                if (topic == WEB_READING_TOPIC) markRead(visitor, topic, index * 10L) else completeTopic(visitor, topic, index * 10L)
            }
            listOf(before to nextNames.first, after to nextNames.second).forEach { (mockMvc, name) ->
                val expected = mapOf("topic" to "$pathId/$name", "name" to name)
                val list = data(mockMvc.paths(cookie))
                assertEquals(expected, data(mockMvc.path(pathId, cookie))["next_topic"], "$pathId 의 next_topic")
                assertEquals(expected, summaryOf(list, pathId)["next_topic"], "경로 목록의 $pathId 의 next_topic")
                assertEquals(expected + ("path_id" to pathId), resumeOf(list), "$pathId 로 가는 이어서 공부")
            }
            assertKept(before, after, cookie, "$pathId 를 이어 가는 방문자")
        }
    }

    @Test
    fun `설정을 바꾸기 전과 뒤에 기록이 없는 방문자의 응답은 세 영역의 차례 밖에서 같다`() {
        val (before, after) = beforeAndAfter()
        assertKept(before, after, null, "기록이 없는 방문자")
    }
}
