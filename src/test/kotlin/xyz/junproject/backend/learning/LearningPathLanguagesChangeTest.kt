package xyz.junproject.backend.learning

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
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
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * 언어 갈래를 더하기 전과 뒤(언어 주제를 학습 경로에 넣기 L4 — 설계 `2026-12-23/learning-path-config/design-languages.md` 6절의 언5 · 언7).
 * 같은 꾸민 트리 · 같은 방문자 · 같은 기록 위에 **옛 설정**(테스트 리소스 [BEFORE_RESOURCE])과 **새 설정**(실제 리소스)으로 서비스 둘을 세워 답을 견준다.
 * - 언어 묶음으로 옮긴 훈련 경로 다섯은 이름만 바뀐다 — id · 주제마다의 상태와 수 · 전체 · 끝냄 · 시작 수가 같다.
 * - 그 밖의 옛 경로 · 묶음은 글자까지 같고, 더해진 것은 언어 묶음뿐이다.
 * - 이어서 공부는 훈련 경로를 끝낸 방문자에게서만 달라진다.
 */
class LearningPathLanguagesChangeTest {
    companion object {
        const val SHA = "9999999999999999999999999999999999999999"
        /** 언어 묶음을 더하기 전의 `learning-paths.json` */
        const val BEFORE_RESOURCE = "learning/learning-paths-before-languages.json"
        val NOW: Instant = Instant.parse("2026-12-23T03:00:00Z")
        val MOVED_PATHS = setOf("playground/css", "playground/javascript", "playground/python", "playground/java", "playground/rust")

        val QUIZ_TOPICS = MOVED_PATHS.flatMap { listOf("$it/part/01-a", "$it/part/02-b") } +
            listOf("cs/math/01-logic", "cs/os/01-process", "cs/os/02-thread", "playground/animation/01-a", "playground/cse/01-a",
                "languages/css/syntax/01-a", "languages/java/syntax/01-a", "languages/go/syntax/01-a")
        const val READING_TOPIC = "history/java/jdk-1.0"

        private const val QUESTIONS = "# 질문\n\n## 질문\n\n1. 무엇인가?\n2. 왜인가?\n"
        private const val ANSWERS = "# 정답\n\n## 정답\n\n### 1. 정답\n\n이것\n\n### 2. 정답\n\n그것\n"
    }

    private val notes = FakeNoteSource()
    private val records = FakeProgressRecords()
    private val logs = LogCapture()
    private val json = JsonMapper.builder().build()
    private val services = mutableListOf<LearningPathService>()
    private val token = "L".repeat(43)
    private val cookie = Cookie(VisitorCookie.NAME, token)
    private val visitor = records.createVisitor(VisitorToken.hash(token), LocalDate.of(2026, 12, 23), NOW)
    private var minutes = 0L

    @AfterEach
    fun close() {
        services.forEach { it.close() }
        logs.close()
    }

    private fun put(path: String, text: String) {
        notes.history[SHA to path] = text
        notes.current[path] = text
    }

    /** 같은 트리 · 같은 기록 위의 두 설정 — (옛, 새) */
    private fun beforeAndAfter(): Pair<MockMvc, MockMvc> {
        notes.head = SHA
        QUIZ_TOPICS.forEach { topic ->
            put("$topic/1-question.md", QUESTIONS)
            put("$topic/3-answer.md", ANSWERS)
        }
        put("$READING_TOPIC/post.md", "# 편\n")
        val tree = TreeService(notes, logs.requestLog).also { it.rebuild("languages-change-test", SHA) }
        val clock = MutableClock(NOW)
        fun mockMvc(resource: String): MockMvc {
            val plan = checkNotNull(javaClass.classLoader.getResourceAsStream(resource)) { "$resource 가 없다" }.use(LearningPlan::read)
            val service = LearningPathService(plan, tree, notes, StudyProgressService(records, clock, logs.requestLog), logs.requestLog, clock = clock)
                .also { services += it }
            return MockMvcBuilders.standaloneSetup(LearningController(service, logs.requestLog)).build()
        }
        return mockMvc(BEFORE_RESOURCE) to mockMvc(LearningPlan.RESOURCE)
    }

    /** 부를 때마다 앞의 것보다 1분 뒤의 시도 */
    private fun answer(topic: String, number: Int, grade: Grade) {
        minutes += 1
        val hash = (QuizSplitter.split(QUESTIONS, ANSWERS) as QuizSplitResult.Split).questions.single { it.number == number }.hash
        val submittedAt = NOW.minusSeconds(86_400).plusSeconds(minutes * 60)
        val attemptId = UUID.randomUUID()
        records.put(visitor.id, AnswerSubmission(attemptId, topic, number, "답", SHA, hash), submittedAt)
        records.putGrade(attemptId, grade, submittedAt.plusSeconds(30))
    }

    private fun complete(topic: String) = (1..2).forEach { number -> answer(topic, number, Grade.CORRECT) }

    @Suppress("UNCHECKED_CAST")
    private fun MockMvc.data(url: String, vararg parameters: Pair<String, String>): Map<String, Any?> {
        val request = MockMvcRequestBuilders.get(url).cookie(cookie).apply { parameters.forEach { (name, value) -> param(name, value) } }
        val response = perform(request).andReturn().response
        assertEquals(200, response.status, response.contentAsString)
        return (json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>)["data"] as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun groupsOf(list: Map<String, Any?>) = list["groups"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun pathsOf(group: Map<String, Any?>) = group["paths"] as List<Map<String, Any?>>

    private fun MockMvc.resumePath(): Any? = (data("/api/learning/paths")["resume"] as Map<*, *>?)?.get("path_id")

    /** 옛 설정의 응답 가운데 언어 묶음으로 옮긴 훈련 경로 다섯의 이름만 달라졌는지 본다 */
    private fun assertRecordsKept(before: MockMvc, after: MockMvc) {
        val old = before.data("/api/learning/paths")
        val new = after.data("/api/learning/paths")
        assertEquals("loaded", old["progress"], "준비: 기록이 읽힌다")
        assertEquals(old - "groups" - "resume", new - "groups" - "resume", "묶음 · 이어서 공부 밖의 칸")

        val newPaths = groupsOf(new).flatMap(::pathsOf).associateBy { it["id"] as String }
        val oldPaths = groupsOf(old).flatMap(::pathsOf).associateBy { it["id"] as String }
        assertTrue(oldPaths.keys.containsAll(MOVED_PATHS), "준비: 옮길 경로가 모두 있다 — ${oldPaths.keys}")
        assertEquals(setOf("languages/css", "languages/java", "languages/go"), newPaths.keys - oldPaths.keys, "더해진 경로")
        oldPaths.forEach { (pathId, oldPath) ->
            val oldDetail = before.data("/api/learning/path", "id" to pathId)
            val newDetail = after.data("/api/learning/path", "id" to pathId)
            if (pathId in MOVED_PATHS) {
                assertEquals(oldPath - "name", newPaths.getValue(pathId) - "name", "$pathId 의 수와 다음 주제")
                assertEquals(oldDetail - "name", newDetail - "name", "$pathId 의 주제마다 상태와 수")
            } else {
                assertEquals(oldPath, newPaths[pathId], pathId)
                assertEquals(oldDetail, newDetail, pathId)
            }
        }
        // 묶음 — 언어 묶음을 빼면 옛 묶음 그대로이고, playground 에서는 옮긴 다섯만 빠진다
        val oldGroups = groupsOf(old).map { group -> group + ("paths" to pathsOf(group).filter { it["id"] !in MOVED_PATHS }) }
        assertEquals(oldGroups, groupsOf(new).filter { it["section"] != "languages" }, "언어 밖의 묶음")
    }

    @Test
    fun `여러 갈래를 공부한 방문자의 기록과 이어서 공부가 그대로다`() {
        val mocks = beforeAndAfter()
        MOVED_PATHS.forEach { pathId ->
            complete("$pathId/part/01-a")
            answer("$pathId/part/02-b", 1, Grade.WRONG)
        }
        complete("playground/cse/01-a")
        complete("cs/math/01-logic")
        records.recordReadingMark(visitor.id, READING_TOPIC, true, NOW.minusSeconds(90_000), NOW.minusSeconds(93_600), NOW, 1_000)
        answer("cs/os/01-process", 1, Grade.CORRECT)
        val css = groupsOf(mocks.second.data("/api/learning/paths")).flatMap(::pathsOf).single { it["id"] == "playground/css" }
        assertEquals(listOf(2, 1, 2), listOf(css["topics_total"], css["topics_completed"], css["topics_started"]), "준비: $css")
        assertRecordsKept(mocks.first, mocks.second)
        assertEquals("cs/os", mocks.first.resumePath())
        assertEquals("cs/os", mocks.second.resumePath())
    }

    @Test
    fun `훈련을 하던 방문자의 이어서 공부는 같은 주제다`() {
        val (before, after) = beforeAndAfter()
        complete("playground/css/part/01-a")
        val resume = before.data("/api/learning/paths")["resume"]
        assertEquals(mapOf("path_id" to "playground/css", "topic" to "playground/css/part/02-b", "name" to "part/02-b"), resume)
        assertEquals(resume, after.data("/api/learning/paths")["resume"])
        assertRecordsKept(before, after)
    }

    @Test
    fun `훈련을 끝낸 방문자의 이어서 공부만 달라진다 - 바뀌는 곳에 적은 하나`() {
        val (before, after) = beforeAndAfter()
        QUIZ_TOPICS.filter { it.startsWith("playground/css/") }.forEach(::complete)
        assertEquals("playground/javascript", before.resumePath())
        assertNull(after.resumePath())
        assertRecordsKept(before, after)
    }

    @Test
    fun `문법을 끝낸 방문자의 이어서 공부는 같은 언어의 훈련이다`() {
        val after = beforeAndAfter().second
        complete("languages/css/syntax/01-a")
        assertEquals("playground/css", after.resumePath())
    }
}
