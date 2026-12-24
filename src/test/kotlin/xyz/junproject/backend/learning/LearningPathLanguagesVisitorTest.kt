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
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * 기록이 있는 방문자의 세 조회(`/paths` · `/path` · `/history`)를 언어 묶음을 더하기 전과 뒤의 설정으로 견준다 —
 * 설계 study-note 저장소 `2026-12-23/learning-path-config/design-languages.md` 3.3 의 표 · 4.3 의 이어서 공부 · 6절의 언5 · 언7 · 언8.
 * 옛 설정은 테스트 리소스, 새 설정은 실제 리소스이고 트리 · 기록 · 시계는 둘이 함께 쓴다. HTTP 의 응답으로만 본다.
 */
class LearningPathLanguagesVisitorTest {
    companion object {
        const val SHA = "8888888888888888888888888888888888888888"
        const val OLD_SHA = "7777777777777777777777777777777777777777"
        const val BEFORE_RESOURCE = "learning/learning-paths-before-languages.json"
        /** 한국 2026-12-23 12:00 */
        val NOW: Instant = Instant.parse("2026-12-23T03:00:00Z")

        /** 문법과 훈련이 함께 있는 다섯 언어 — 문법 경로 → 훈련 경로 */
        val TWO_PATH_LANGUAGES = linkedMapOf(
            "languages/java" to "playground/java", "languages/rust" to "playground/rust", "languages/python" to "playground/python",
            "languages/css" to "playground/css", "languages/js" to "playground/javascript",
        )
        /** 옮긴 훈련 경로 → 새 이름(설계 4.3 · 7절 "카드의 이름은 문법과 훈련") */
        val MOVED_NAMES = mapOf("playground/java" to "Java 훈련", "playground/rust" to "Rust 훈련", "playground/python" to "Python 훈련",
            "playground/css" to "CSS 훈련", "playground/javascript" to "JavaScript 훈련")

        val QUIZ_TOPICS = TWO_PATH_LANGUAGES.keys.flatMap { listOf("$it/syntax/01-a", "$it/syntax/02-b") } +
            TWO_PATH_LANGUAGES.values.flatMap { listOf("$it/part/01-a", "$it/part/02-b") } +
            listOf("languages/go/syntax/01-a", "languages/kotlin/syntax/01-a",
                "cs/math/01-logic", "cs/os/01-process", "cs/os/02-thread", "cs/zz-outside/01-old",
                "playground/animation/01-a", "playground/cse/01-a", "history/go/go-1.0")
        val READING_TOPICS = listOf("history/java/jdk-1.0", "history/java/jdk-1.1", "history/web/01-a")

        private const val QUESTIONS = "# 질문\n\n## 질문\n\n1. 무엇인가?\n2. 왜인가?\n"
        /** 둘째 질문의 글이 다른 옛 판 */
        private const val OLD_QUESTIONS = "# 질문\n\n## 질문\n\n1. 무엇인가?\n2. 예전에는 왜였나?\n"
        private const val ANSWERS = "# 정답\n\n## 정답\n\n### 1. 정답\n\n이것\n\n### 2. 정답\n\n그것\n"

        fun files(): Map<String, String> = QUIZ_TOPICS.flatMap { listOf("$it/1-question.md" to QUESTIONS, "$it/3-answer.md" to ANSWERS) }.toMap() +
            READING_TOPICS.associate { "$it/post.md" to "# 편\n" } +
            // 변천사의 편은 학습 콘텐츠까지 있어야 quiz 이고 질문 · 정답 · 학습 글은 트리에서 숨겨져 본문이 있어야 주제로 선다
            mapOf("history/go/go-1.0/post.md" to "# 편\n", "history/go/go-1.0/4-study.md" to "# 학습\n")
    }

    private class Learner(val visitor: Visitor, val cookie: Cookie) {
        var minutes = 0L
    }

    private val notes = FakeNoteSource()
    private val records = FakeProgressRecords()
    private val logs = LogCapture()
    private val json = JsonMapper.builder().build()
    private val clock = MutableClock(NOW)
    private val services = mutableListOf<LearningPathService>()
    private var learnerCount = 0

    @AfterEach
    fun close() {
        services.forEach { it.close() }
        logs.close()
    }

    // ── 준비 ──────────────────────────────────────────────

    private fun tree(files: Map<String, String> = files()): TreeService {
        notes.head = SHA
        notes.current.clear()
        notes.history.clear()
        files.forEach { (path, text) -> notes.history[SHA to path] = text; notes.current[path] = text }
        return TreeService(notes, logs.requestLog).also { it.rebuild("languages-visitor-test", SHA) }
    }

    private fun mockMvc(tree: TreeService, resource: String): MockMvc {
        val plan = checkNotNull(javaClass.classLoader.getResourceAsStream(resource)) { "$resource 가 없다" }.use(LearningPlan::read)
        val service = LearningPathService(plan, tree, notes, StudyProgressService(records, clock, logs.requestLog), logs.requestLog, clock = clock)
            .also { services += it }
        return MockMvcBuilders.standaloneSetup(LearningController(service, logs.requestLog)).build()
    }

    /** 같은 트리 · 같은 기록 위의 (옛 설정, 새 설정) */
    private fun beforeAndAfter(): Pair<MockMvc, MockMvc> = tree().let { mockMvc(it, BEFORE_RESOURCE) to mockMvc(it, LearningPlan.RESOURCE) }

    private fun learner(): Learner {
        learnerCount += 1
        val token = "V".repeat(40) + "%03d".format(learnerCount)
        return Learner(records.createVisitor(VisitorToken.hash(token), LocalDate.of(2026, 12, 23), NOW), Cookie(VisitorCookie.NAME, token))
    }

    /** [daysAgo] 일 전에 낸 시도 — 부를 때마다 1분 뒤 */
    private fun Learner.answer(topic: String, number: Int, grade: Grade?, daysAgo: Long = 1, questions: String = QUESTIONS, sha: String = SHA) {
        minutes += 1
        val hash = (QuizSplitter.split(questions, ANSWERS) as QuizSplitResult.Split).questions.single { it.number == number }.hash
        val submittedAt = NOW.minus(Duration.ofDays(daysAgo)).plusSeconds(minutes * 60)
        val attemptId = UUID.randomUUID()
        records.put(visitor.id, AnswerSubmission(attemptId, topic, number, "답", sha, hash), submittedAt)
        if (grade != null) records.putGrade(attemptId, grade, submittedAt.plusSeconds(30))
    }

    private fun Learner.complete(topic: String, daysAgo: Long = 1) = (1..2).forEach { answer(topic, it, Grade.CORRECT, daysAgo) }
    private fun Learner.completePath(pathId: String, daysAgo: Long = 1) = QUIZ_TOPICS.filter { it.startsWith("$pathId/") }
        .also { assertTrue(it.isNotEmpty(), "준비: $pathId 의 주제가 없다") }.forEach { complete(it, daysAgo) }

    private fun Learner.mark(topic: String, read: Boolean, daysAgo: Long) {
        val markedAt = NOW.minus(Duration.ofDays(daysAgo))
        records.recordReadingMark(visitor.id, topic, read, markedAt, markedAt.minusSeconds(3_600), markedAt.plusSeconds(3_600), 1_000)
    }

    /** cs · playground · history 를 여러 날에 걸쳐 여러 꼴로 푼 기록 — 언어는 풀지 않았다 */
    private fun Learner.studyOldPaths() {
        complete("cs/math/01-logic", daysAgo = 9)
        complete("cs/zz-outside/01-old", daysAgo = 8)                                        // 경로 밖
        mark("history/java/jdk-1.0", true, daysAgo = 7)
        mark("history/java/jdk-1.1", true, daysAgo = 7)
        mark("history/java/jdk-1.1", false, daysAgo = 6)                                     // 읽음을 취소
        complete("history/go/go-1.0", daysAgo = 6)
        completePath("playground/rust", daysAgo = 5)                                         // 끝낸 훈련 경로
        complete("playground/css/part/01-a", daysAgo = 4)
        answer("playground/css/part/02-b", 1, Grade.PARTIAL, daysAgo = 4)
        complete("playground/java/part/01-a", daysAgo = 4)
        answer("playground/java/part/01-a", 2, Grade.WRONG, daysAgo = 3)                     // 끝냈다가 틀림
        answer("playground/python/part/01-a", 1, null, daysAgo = 3)                          // 채점 전
        answer("playground/javascript/part/01-a", 1, Grade.CORRECT, daysAgo = 3, questions = OLD_QUESTIONS, sha = OLD_SHA) // 옛 판 · 글이 같은 질문
        answer("playground/javascript/part/01-a", 2, Grade.CORRECT, daysAgo = 3, questions = OLD_QUESTIONS, sha = OLD_SHA) // 옛 판 · 글이 바뀐 질문
        complete("playground/animation/01-a", daysAgo = 2)
    }

    // ── 읽기 ──────────────────────────────────────────────

    private fun MockMvc.response(url: String, cookie: Cookie?, vararg parameters: Pair<String, String>): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.get(url).apply {
            if (cookie != null) cookie(cookie)
            parameters.forEach { (name, value) -> param(name, value) }
        }).andReturn().response

    @Suppress("UNCHECKED_CAST")
    private fun MockMvc.data(url: String, cookie: Cookie?, vararg parameters: Pair<String, String>): Map<String, Any?> {
        val response = response(url, cookie, *parameters)
        assertEquals(200, response.status, response.contentAsString)
        return (json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>)["data"] as Map<String, Any?>
    }

    private fun MockMvc.paths(cookie: Cookie?) = data("/api/learning/paths", cookie)
    private fun MockMvc.path(id: String, cookie: Cookie?) = data("/api/learning/path", cookie, "id" to id)
    private fun MockMvc.history(cookie: Cookie?) = data("/api/learning/history", cookie, "days" to "30")

    @Suppress("UNCHECKED_CAST")
    private fun groupsOf(list: Map<String, Any?>) = list["groups"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun pathsOf(group: Map<String, Any?>) = group["paths"] as List<Map<String, Any?>>
    private fun pathsById(list: Map<String, Any?>) = groupsOf(list).flatMap(::pathsOf).associateBy { it["id"] as String }

    @Suppress("UNCHECKED_CAST")
    private fun topicsOf(detail: Map<String, Any?>) = (detail["topics"] as List<Map<String, Any?>>).associateBy { it["topic"] as String }

    @Suppress("UNCHECKED_CAST")
    private fun daysOf(history: Map<String, Any?>) = history["days"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun completedTopics(history: Map<String, Any?>) = daysOf(history).flatMap { it["completed"] as List<Map<String, Any?>> }.map { it["topic"] }

    @Suppress("UNCHECKED_CAST")
    private fun currentPathOf(history: Map<String, Any?>) = history["current_path"] as Map<String, Any?>?

    private fun MockMvc.resumeTopic(learner: Learner): Any? = (paths(learner.cookie)["resume"] as Map<*, *>?)?.get("topic")

    // ── 언5 · 언7 — 기존 방문자의 세 응답 ─────────────────

    @Test
    fun `기록이 있는 방문자의 옛 경로마다 목록과 상세가 같고 옮긴 다섯은 이름만 바뀐다`() {
        val (before, after) = beforeAndAfter()
        val learner = learner().apply { studyOldPaths(); answer("cs/os/01-process", 1, Grade.CORRECT, daysAgo = 1) }
        val oldList = before.paths(learner.cookie)
        val newList = after.paths(learner.cookie)
        assertEquals("loaded", oldList["progress"], "준비")
        // 준비한 기록이 실제로 여러 상태를 만든다 — 아래의 견줌이 빈 진행끼리의 견줌이 아니다
        val rust = pathsById(newList).getValue("playground/rust")
        assertEquals(listOf(2, 2, 2, null), listOf(rust["topics_total"], rust["topics_completed"], rust["topics_started"], rust["next_topic"]), "$rust")
        val css = topicsOf(after.path("playground/css", learner.cookie))
        assertEquals(listOf("completed", "in_progress"), css.values.map { it["state"] }, "$css")
        assertEquals("in_progress", topicsOf(after.path("playground/java", learner.cookie)).getValue("playground/java/part/01-a")["state"])
        val script = topicsOf(after.path("playground/javascript", learner.cookie)).getValue("playground/javascript/part/01-a")
        assertEquals(listOf(2, 1, 1), listOf(script["questions_total"], script["questions_answered"], script["questions_correct"]), "옛 판의 시도: $script")

        assertEquals(oldList - "groups", newList - "groups", "묶음 밖의 칸(이어서 공부 포함)")
        val oldPaths = pathsById(oldList)
        val newPaths = pathsById(newList)
        assertTrue(oldPaths.keys.containsAll(MOVED_NAMES.keys), "준비: ${oldPaths.keys}")
        assertEquals(TWO_PATH_LANGUAGES.keys + setOf("languages/go", "languages/kotlin"), newPaths.keys - oldPaths.keys, "더해진 경로")
        oldPaths.forEach { (pathId, oldPath) ->
            val renamed = MOVED_NAMES[pathId]?.let { mapOf("name" to it) }.orEmpty()
            assertEquals(oldPath + renamed, newPaths[pathId], "$pathId 의 목록")
            assertEquals(before.path(pathId, learner.cookie) + renamed, after.path(pathId, learner.cookie), "$pathId 의 상세")
        }
        assertTrue((newPaths - oldPaths.keys).values.all { it["topics_started"] == 0 }, "풀지 않은 언어의 진행은 0 이다: $newPaths")
    }

    @Test
    fun `옮긴 다섯은 언어 섹션의 제 언어 묶음에 문법 다음으로 서고 나머지 묶음은 그대로다`() {
        val (before, after) = beforeAndAfter()
        val learner = learner().apply { studyOldPaths() }
        val newGroups = groupsOf(after.paths(learner.cookie))
        TWO_PATH_LANGUAGES.forEach { (grammar, training) ->
            val group = newGroups.single { group -> pathsOf(group).any { it["id"] == training } }
            assertEquals("languages", group["section"], "$group")
            assertEquals(listOf(grammar, training), pathsOf(group).map { it["id"] })
        }
        val oldGroups = groupsOf(before.paths(learner.cookie)).map { group -> group + ("paths" to pathsOf(group).filter { it["id"] !in MOVED_NAMES }) }
        assertEquals(oldGroups, newGroups.filter { it["section"] != "languages" })
    }

    @Test
    fun `기록이 있는 방문자의 히스토리가 옛 설정과 새 설정에서 글자까지 같다`() {
        val (before, after) = beforeAndAfter()
        val learner = learner().apply { studyOldPaths(); answer("cs/os/01-process", 1, Grade.CORRECT, daysAgo = 1) }
        val history = after.history(learner.cookie)
        assertEquals("loaded", history["progress"])
        assertEquals("cs/os", currentPathOf(history)?.get("id"))
        assertEquals(9, daysOf(history).size, "준비: 기록이 있는 날 — $history")
        assertEquals(
            setOf("cs/math/01-logic", "history/java/jdk-1.0", "history/go/go-1.0", "playground/rust/part/01-a", "playground/rust/part/02-b",
                "playground/css/part/01-a", "playground/animation/01-a"),
            completedTopics(history).toSet(), "끝낸 주제",
        )
        assertEquals(before.response("/api/learning/history", learner.cookie, "days" to "30").contentAsString,
            after.response("/api/learning/history", learner.cookie, "days" to "30").contentAsString)
    }

    @Test
    fun `훈련을 하던 방문자의 히스토리는 날짜별 기록과 지금 경로의 id 와 수가 같다`() {
        val (before, after) = beforeAndAfter()
        val learner = learner().apply { studyOldPaths(); answer("playground/css/part/02-b", 1, Grade.CORRECT, daysAgo = 1) }
        val oldHistory = before.history(learner.cookie)
        val newHistory = after.history(learner.cookie)
        assertEquals(oldHistory - "current_path", newHistory - "current_path")
        val current = checkNotNull(currentPathOf(newHistory)) { "$newHistory" }
        assertEquals(listOf("playground/css", 2, 1), listOf(current["id"], current["topics_total"], current["topics_completed"]))
        assertEquals(currentPathOf(oldHistory)!! - "name", current - "name")
    }

    @Test
    fun `설정을 켜기 전에 언어를 푼 방문자는 켠 뒤에 그 진행이 셈해지고 날짜별 수는 그대로다`() {
        val (before, after) = beforeAndAfter()
        val learner = learner().apply {
            answer("cs/os/01-process", 1, Grade.CORRECT, daysAgo = 3)
            complete("languages/go/syntax/01-a", daysAgo = 2)
            complete("languages/css/syntax/01-a", daysAgo = 1)
        }
        val firstOld = before.paths(learner.cookie)
        assertEquals("cs/os/01-process", before.resumeTopic(learner), "켜기 전에는 언어의 시도가 이어서 공부를 옮기지 않는다")
        val oldHistory = before.history(learner.cookie)
        val newHistory = after.history(learner.cookie)
        assertEquals(emptyList<Any?>(), completedTopics(oldHistory))
        assertEquals(listOf("languages/css/syntax/01-a", "languages/go/syntax/01-a"), completedTopics(newHistory))
        assertEquals(daysOf(oldHistory).map { it - "completed" }, daysOf(newHistory).map { it - "completed" }, "날짜별 수와 주제 목록")
        assertEquals("languages/css/syntax/02-b", after.resumeTopic(learner))
        assertEquals(1, pathsById(after.paths(learner.cookie)).getValue("languages/css")["topics_completed"])
        // 되돌리기(설계 5.2) — 새 설정의 조회가 기록을 바꾸지 않아 옛 설정의 답이 처음과 같다
        assertEquals(firstOld, before.paths(learner.cookie))
    }

    // ── 4.3 — 이어서 공부의 다음 후보 ─────────────────────

    @Test
    fun `훈련을 끝낸 방문자는 다섯 언어 모두 다음 후보가 없다 - 문법으로 되돌아가지도 다른 언어로 넘어가지도 않는다`() {
        val after = beforeAndAfter().second
        TWO_PATH_LANGUAGES.values.forEach { training ->
            val learner = learner().apply { completePath(training) }
            val list = after.paths(learner.cookie)
            assertEquals(2, pathsById(list).getValue(training)["topics_completed"], "준비: $training")
            assertTrue(list.containsKey("resume"))
            assertNull(list["resume"], "$training 을 끝낸 뒤")
        }
    }

    @Test
    fun `문법을 끝내고 훈련이 남은 방문자의 다음은 같은 언어의 훈련에서 끝내지 않은 첫 주제다`() {
        val after = beforeAndAfter().second
        TWO_PATH_LANGUAGES.forEach { (grammar, training) ->
            val untouched = learner().apply { completePath(grammar) }
            assertEquals("$training/part/01-a", after.resumeTopic(untouched), "$grammar 를 끝낸 뒤")
            val started = learner().apply { complete("$training/part/01-a", daysAgo = 3); completePath(grammar, daysAgo = 1) }
            assertEquals("$training/part/02-b", after.resumeTopic(started), "$training 을 하다 $grammar 를 끝낸 뒤")
            val finished = learner().apply { completePath(training, daysAgo = 3); completePath(grammar, daysAgo = 1) }
            assertNull(after.resumeTopic(finished), "$grammar 와 $training 을 모두 끝낸 뒤")
        }
    }

    @Test
    fun `경로가 하나뿐인 언어를 끝내면 다음 후보가 없다 - 다음 언어 묶음으로 넘어가지 않는다`() {
        val after = beforeAndAfter().second
        val learner = learner().apply { completePath("languages/kotlin") }
        assertEquals(1, pathsById(after.paths(learner.cookie)).getValue("languages/kotlin")["topics_completed"], "준비")
        assertNull(after.resumeTopic(learner))
    }

    @Test
    fun `animation 을 끝낸 방문자의 다음은 같은 묶음에 남은 뒤 경로 cse 이고 cse 까지 끝내면 없다`() {
        val (before, after) = beforeAndAfter()
        val learner = learner().apply { completePath("playground/animation", daysAgo = 2) }
        assertEquals("playground/python/part/01-a", before.resumeTopic(learner), "준비: 옛 묶음에서는 python 이 뒤따랐다")
        assertEquals("playground/cse/01-a", after.resumeTopic(learner))
        learner.completePath("playground/cse", daysAgo = 1)
        assertNull(after.resumeTopic(learner))
    }

    // 두 조건(갈래가 같음 · 병행 묶음이 아님)이 함께 막아 하나만 고장 나면 초록이다 — 갈래는 LearningPathSectionResumeTest 의 "cs 의 마지막 경로를 끝내도 …", 병행은 위의 "훈련을 끝낸 방문자는 다섯 언어 모두 …" 가 따로 지킨다
    @Test
    fun `커리큘럼의 남은 경로를 모두 끝낸 방문자를 언어로 보내지 않는다 - 옛 설정과 같다`() {
        val (before, after) = beforeAndAfter()
        val learner = learner().apply { completePath("cs/math", daysAgo = 2); completePath("cs/os", daysAgo = 1) }
        assertNull(before.resumeTopic(learner))
        assertNull(after.resumeTopic(learner))
    }

    // ── 언8 — 트리에 없는 언어 ────────────────────────────

    private fun without(vararg pathIds: String) = files().filterKeys { path -> pathIds.none { path.startsWith("$it/") } }

    /** 트리에서 [missing] 을 뺀 답이, 온전한 트리의 답에서 그 경로(와 빈 묶음)만 뺀 것과 같다 */
    private fun assertOnlyLeftOut(vararg missing: String) {
        val learner = learner().apply { studyOldPaths() }
        val whole = mockMvc(tree(), LearningPlan.RESOURCE).paths(learner.cookie)
        val wholeLogs = logs.lines.size
        assertTrue(pathsById(whole).keys.containsAll(missing.toList()), "준비: ${missing.toList()}")
        val partial = mockMvc(tree(without(*missing)), LearningPlan.RESOURCE)
        val list = partial.paths(learner.cookie)
        val expected = groupsOf(whole).map { group -> group + ("paths" to pathsOf(group).filter { it["id"] !in missing }) }.filter { pathsOf(it).isNotEmpty() }
        assertEquals(expected, groupsOf(list))
        missing.forEach { assertEquals(404, partial.response("/api/learning/path", learner.cookie, "id" to it).status, it) }
        pathsById(list).keys.forEach { partial.path(it, learner.cookie) }
        val warnings = logs.lines.drop(wholeLogs).filter { it.startsWith("WARN") && it.contains("left out") }
        assertEquals(1, warnings.size, "판마다 한 줄: $warnings")
        val named = Regex("[a-z]+/[a-z-]+").findAll(warnings.single()).map { it.value }.toSet()
        assertTrue(named.containsAll(missing.toList()), "빠진 경로를 말해야 한다: $warnings")
        assertEquals(emptySet<String>(), named intersect pathsById(list).keys, "남은 경로를 빠졌다고 말했다: $warnings")
    }

    @Test
    fun `글 저장소에 없는 언어는 그 묶음만 빠지고 경고가 남으며 나머지 경로는 그대로 답한다`() = assertOnlyLeftOut("languages/css", "playground/css")

    @Test
    fun `경로가 하나뿐인 언어가 글 저장소에 없으면 그 묶음만 빠진다`() = assertOnlyLeftOut("languages/go")

    @Test
    fun `묶음의 둘 가운데 문법만 없으면 훈련이 그 묶음에 남는다`() = assertOnlyLeftOut("languages/java")

    @Test
    fun `묶음의 둘 가운데 훈련만 없으면 문법이 그 묶음에 남는다`() = assertOnlyLeftOut("playground/java")
}
