package xyz.junproject.backend.learning

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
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
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import java.time.Instant

/**
 * 경로의 일반화와 차례의 설정(⑩ S4 조각 2 · T3 의 1 · 2 · 3 과 "설계 선검증의 반영" 1 · 5).
 * 명세 `docs/cross-cutting/plans/2026-12-06/learning-path/requirement-spec.md` 의 "조각 2 의 계약" · "조각 2 — 설계 선검증의 반영".
 *
 * 설정은 [LearningPlan.read] 로 글에서 읽어 서비스에 바로 넣는다(실제 리소스의 내용은 [LearningPathRealConfigTest]).
 * 설정의 꼴 — 계약이 칸 이름만 정했고 JSON 의 꼴은 이 테스트가 정한다(메인이 확정할 것):
 * - 묶음: `{ "id", "title", "parallel", "root"?, "section"?, "areas" }` — `root` · `section` 이 없으면 `cs`
 * - `"orders": [ { "path": "<경로 id>", "topics": ["<바로 아래 주제 폴더 이름>", …] } ]`
 * - `"bundle_orders": [ { "path": "<경로 id>", "folders": ["<묶음 폴더 이름>", …] } ]`
 *
 * 지금의 읽기는 모르는 칸을 무시하거나 같은 영역 이름을 거절해 예외를 던질 수 있다 — 준비를 테스트 안에 두어 테스트마다 따로 실패한다.
 */
class LearningPathSectionsTest {
    private val sha = "6666666666666666666666666666666666666666"
    private val notes = FakeNoteSource()
    private val records = FakeProgressRecords()
    private val logs = LogCapture()
    private val json = JsonMapper.builder().build()
    private val services = mutableListOf<LearningPathService>()

    @AfterEach
    fun close() {
        services.forEach { it.close() }
        logs.close()
    }

    companion object {
        const val CS_GROUP = """{ "id": "part-1", "title": "Part 1", "parallel": false, "areas": ["os", "database"] }"""
        const val HISTORY_GROUP =
            """{ "id": "history", "title": "변천사", "parallel": true, "root": "history", "section": "history", "areas": ["java", "database"] }"""
        /** 검증의 테스트가 쓰는 history 묶음 — cs 묶음과 겹치는 영역 이름이 없어 검증의 실패가 오직 그 테스트가 넣은 틀림에서 나온다 */
        const val HISTORY_JAVA_GROUP =
            """{ "id": "history", "title": "변천사", "parallel": true, "root": "history", "section": "history", "areas": ["java"] }"""
        const val PLAYGROUND_GROUP =
            """{ "id": "playground", "title": "Playground", "parallel": true, "root": "playground", "section": "playground", "areas": ["css"] }"""

        private const val QUESTIONS = "# 질문\n\n## 질문\n\n1. QUESTION-MARK 무엇인가?\n"
        private const val ANSWERS = "# 정답\n\n## 정답\n\n### 1. 정답\n\nANSWER-MARK 이것\n"

        /** 퀴즈가 있는 주제(질문 하나) */
        val QUIZ_TOPICS = listOf(
            "cs/os/01-process", "cs/database/01-index",
            "playground/css/direct-topic", "playground/css/alpha/01-a", "playground/css/beta/01-b", "playground/css/gamma/01-c",
        )

        /** 질문 글이 없는 주제(글 하나 — 변천사의 편) */
        val READING_TOPICS = listOf(
            "history/java/0-zero", "history/java/a-one", "history/java/b-two", "history/java/c-three", "history/java/99-그-뒤",
            "history/database/01-관계형-시대", "history/database/02-오픈소스-웹-시대",
            "cs/os/02-reading",
        )

        fun plan(groups: List<String>, extra: String = ""): LearningPlan =
            LearningPlan.read("""{ "groups": [ ${groups.joinToString(", ")} ]$extra }""".byteInputStream())
    }

    private fun mockMvc(plan: LearningPlan): MockMvc {
        notes.head = sha
        QUIZ_TOPICS.forEach { topic ->
            listOf("$topic/1-question.md" to QUESTIONS, "$topic/3-answer.md" to ANSWERS).forEach { (path, text) ->
                notes.history[sha to path] = text
                notes.current[path] = text
            }
        }
        READING_TOPICS.forEach { topic ->
            val path = if (topic.startsWith("history/")) "$topic/post.md" else "$topic/2-summary.md"
            notes.history[sha to path] = "# 글\n\nSUMMARY-MARK $topic\n"
            notes.current[path] = "# 글\n\nSUMMARY-MARK $topic\n"
        }
        notes.current["history/java/README.md"] = "# java\n"
        // 질문 글은 있는데 쪼갤 수 없는 주제(질문 2 · 정답 1)
        notes.history[sha to "cs/os/03-broken/1-question.md"] = "# 질문\n\n## 질문\n\n1. 하나?\n2. 둘?\n"
        notes.current["cs/os/03-broken/1-question.md"] = "# 질문\n\n## 질문\n\n1. 하나?\n2. 둘?\n"
        notes.history[sha to "cs/os/03-broken/3-answer.md"] = ANSWERS
        notes.current["cs/os/03-broken/3-answer.md"] = ANSWERS
        val tree = TreeService(notes, logs.requestLog).also { it.rebuild("learning-sections-test", sha) }
        val clock = MutableClock(Instant.parse("2026-12-06T03:00:00Z"))
        val service = LearningPathService(plan, tree, notes, StudyProgressService(records, clock, logs.requestLog), logs.requestLog, clock = clock)
            .also { services += it }
        return MockMvcBuilders.standaloneSetup(LearningController(service, logs.requestLog)).build()
    }

    private fun allGroups() = plan(listOf(CS_GROUP, HISTORY_GROUP, PLAYGROUND_GROUP))

    private fun MockMvc.path(id: String): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.get("/api/learning/path").param("id", id)).andReturn().response

    private fun MockMvc.paths(): MockHttpServletResponse = perform(MockMvcRequestBuilders.get("/api/learning/paths")).andReturn().response

    @Suppress("UNCHECKED_CAST")
    private fun data(response: MockHttpServletResponse): Map<String, Any?> {
        assertEquals(200, response.status, response.contentAsString)
        return (json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>)["data"] as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun topicsOf(data: Map<String, Any?>) = data["topics"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun groupsOf(data: Map<String, Any?>) = data["groups"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun pathIdsOf(group: Map<String, Any?>) = (group["paths"] as List<Map<String, Any?>>).map { it["id"] }

    // ── 경로의 일반화 ─────────────────────────────────────

    @Test
    fun `history 의 경로 id 는 root 와 영역이고 GET path 가 history 의 경로에 답한다`() {
        val mvc = mockMvc(allGroups())
        val java = data(mvc.path("history/java"))
        assertEquals("history/java", java["id"])
        assertEquals("java", java["name"])
        assertTrue(topicsOf(java).all { (it["topic"] as String).startsWith("history/java/") }, topicsOf(java).toString())
        assertEquals(5, topicsOf(java).size, "README 는 주제가 아니다: ${topicsOf(java)}")
    }

    @Test
    fun `이름이 같은 영역 cs database 와 history database 는 따로의 경로다`() {
        val mvc = mockMvc(allGroups())
        val cs = data(mvc.path("cs/database"))
        val history = data(mvc.path("history/database"))
        assertEquals(listOf("cs/database/01-index"), topicsOf(cs).map { it["topic"] })
        assertEquals(listOf("history/database/01-관계형-시대", "history/database/02-오픈소스-웹-시대"), topicsOf(history).map { it["topic"] })

        val ids = groupsOf(data(mvc.paths())).flatMap(::pathIdsOf)
        assertTrue("cs/database" in ids && "history/database" in ids, ids.toString())
        assertEquals(ids.size, ids.toSet().size, "경로 id 가 겹친다: $ids")
    }

    @Test
    fun `paths 의 묶음마다 section 칸이 있고 root 와 section 을 적지 않은 묶음은 cs 다`() {
        val groups = groupsOf(data(mockMvc(allGroups()).paths()))
        assertEquals(listOf("cs", "history", "playground"), groups.map { it["section"] }, groups.toString())
        assertEquals(listOf(listOf("cs/os", "cs/database"), listOf("history/java", "history/database"), listOf("playground/css")),
            groups.map(::pathIdsOf))
        assertEquals(listOf(false, true, true), groups.map { it["parallel"] })
        assertEquals(listOf("Part 1", "변천사", "Playground"), groups.map { it["title"] })
    }

    @Test
    fun `root 가 다른 경로의 id 는 cs 아래에서 찾지 않는다 - cs java 는 404 다`() {
        val response = mockMvc(allGroups()).path("cs/java")
        assertEquals(404, response.status, response.contentAsString)
    }

    // ── 종류와 상태 ─────────────────────────────────────────

    @Test
    fun `질문 글이 없는 주제는 kind reading 이고 상태는 not_started 이며 수는 0 이다`() {
        val mvc = mockMvc(allGroups())
        topicsOf(data(mvc.path("history/java"))).forEach { topic ->
            assertEquals("reading", topic["kind"], topic.toString())
            assertEquals("not_started", topic["state"], topic.toString())
            assertEquals(0, topic["questions_total"], topic.toString())
            assertEquals(0, topic["questions_answered"], topic.toString())
            assertEquals(0, topic["questions_correct"], topic.toString())
        }
        val os = topicsOf(data(mvc.path("cs/os"))).associateBy { it["topic"] }
        assertEquals("quiz", os.getValue("cs/os/01-process")["kind"])
        assertEquals("not_started", os.getValue("cs/os/01-process")["state"])
        assertEquals("reading", os.getValue("cs/os/02-reading")["kind"], "cs 의 요약만 있는 주제도 reading 이다")
        assertEquals("not_started", os.getValue("cs/os/02-reading")["state"])
        assertEquals("quiz", os.getValue("cs/os/03-broken")["kind"], "질문 글이 있으면 쪼갤 수 없어도 quiz 다")
        assertEquals("no_quiz", os.getValue("cs/os/03-broken")["state"], "질문 글은 있는데 퀴즈를 낼 수 없으면 no_quiz 다")
    }

    @Test
    fun `reading 주제도 next_topic 이 된다`() {
        val mvc = mockMvc(allGroups())
        val java = data(mvc.path("history/java"))
        assertEquals(topicsOf(java).first().let { mapOf("topic" to it["topic"], "name" to it["name"]) }, java["next_topic"])
        val summary = groupsOf(data(mvc.paths())).flatMap { it["paths"] as List<*> }.map { it as Map<*, *> }.single { it["id"] == "history/java" }
        assertEquals(5, summary["topics_total"])
        assertNotNull(summary["next_topic"], summary.toString())
    }

    @Test
    fun `reading 주제는 git 으로 질문과 정답 글을 읽지 않는다`() {
        val mvc = mockMvc(allGroups())
        assertEquals(200, mvc.paths().status)
        assertEquals(200, mvc.path("history/java").status)
        val readingReads = notes.everyReadPath().filter { path ->
            READING_TOPICS.any { topic -> path.startsWith("$topic/") }
        }
        assertEquals(emptyList<String>(), readingReads, "질문 글이 없는 주제를 git 으로 읽었다")
        assertTrue(notes.everyReadPath().any { it == "cs/os/01-process/1-question.md" }, "퀴즈 주제는 읽는다: ${notes.everyReadPath()}")
    }

    // ── 차례의 설정 ─────────────────────────────────────────

    @Test
    fun `orders 에 적힌 주제가 그 차례로 먼저이고 적히지 않은 주제는 뒤에 이름순이다`() {
        val orders = """, "orders": [ { "path": "history/java", "topics": ["b-two", "99-그-뒤", "a-one"] } ]"""
        val names = topicsOf(data(mockMvc(plan(listOf(CS_GROUP, HISTORY_GROUP, PLAYGROUND_GROUP), orders)).path("history/java"))).map { it["name"] }
        assertEquals(listOf("b-two", "99-그-뒤", "a-one", "0-zero", "c-three"), names)
    }

    @Test
    fun `orders 에 적혔는데 트리에 없는 이름은 무시하고 WARN 한다`() {
        val orders = """, "orders": [ { "path": "history/java", "topics": ["missing-topic", "c-three"] } ]"""
        val names = topicsOf(data(mockMvc(plan(listOf(CS_GROUP, HISTORY_GROUP, PLAYGROUND_GROUP), orders)).path("history/java"))).map { it["name"] }
        assertEquals(listOf("c-three", "0-zero", "99-그-뒤", "a-one", "b-two"), names)
        assertTrue(logs.lines.any { it.startsWith("WARN") && it.contains("missing-topic") }, logs.lines.filter { it.startsWith("WARN") }.toString())
    }

    @Test
    fun `orders 가 없는 경로는 지금처럼 이름순이다`() {
        val names = topicsOf(data(mockMvc(allGroups()).path("history/java"))).map { it["name"] }
        assertEquals(listOf("0-zero", "99-그-뒤", "a-one", "b-two", "c-three"), names)
    }

    @Test
    fun `bundle_orders 에 적힌 묶음 폴더가 그 차례로 먼저이고 적히지 않은 묶음은 뒤에 이름순이다`() {
        val bundleOrders = """, "bundle_orders": [ { "path": "playground/css", "folders": ["gamma", "alpha"] } ]"""
        val names = topicsOf(data(mockMvc(plan(listOf(CS_GROUP, HISTORY_GROUP, PLAYGROUND_GROUP), bundleOrders)).path("playground/css"))).map { it["name"] }
        assertEquals(listOf("direct-topic", "gamma/01-c", "alpha/01-a", "beta/01-b"), names)
    }

    @Test
    fun `bundle_orders 가 없으면 묶음은 지금처럼 이름순이다`() {
        val names = topicsOf(data(mockMvc(allGroups()).path("playground/css"))).map { it["name"] }
        assertEquals(listOf("direct-topic", "alpha/01-a", "beta/01-b", "gamma/01-c"), names)
    }

    @Test
    fun `이름에 한글이 든 orders 를 읽는다`() {
        assertDoesNotThrow {
            plan(listOf(CS_GROUP, HISTORY_JAVA_GROUP), """, "orders": [ { "path": "history/java", "topics": ["jdk-1.0", "99-그-뒤"] } ]""")
        }
    }

    // ── 설정의 검증(앱이 뜰 때 실패) ───────────────────────────

    @Test
    fun `cs 와 history 에 같은 이름의 영역이 있어도 설정을 읽는다`() {
        assertDoesNotThrow { plan(listOf(CS_GROUP, HISTORY_GROUP)) }
    }

    @Test
    fun `같은 경로 id 가 둘이면 읽기에서 실패한다`() {
        val twice = """{ "id": "history-2", "title": "변천사 2", "parallel": true, "root": "history", "section": "history", "areas": ["java"] }"""
        assertThrows(Exception::class.java) { plan(listOf(CS_GROUP, HISTORY_JAVA_GROUP, twice)) }
        val csTwice = """{ "id": "part-9", "title": "Part 9", "parallel": false, "areas": ["os"] }"""
        assertThrows(Exception::class.java) { plan(listOf(CS_GROUP, csTwice)) }
    }

    @Test
    fun `알 수 없는 section 이면 읽기에서 실패한다`() {
        val unknown = """{ "id": "music", "title": "음악", "parallel": true, "root": "music", "section": "music", "areas": ["jazz"] }"""
        assertThrows(Exception::class.java) { plan(listOf(CS_GROUP, unknown)) }
    }

    @Test
    fun `root 의 꼴이 폴더 하나가 아니면 읽기에서 실패한다`() {
        listOf("../history", "history/java", "", "..", ".git").forEach { root ->
            val group = """{ "id": "bad", "title": "나쁨", "parallel": true, "root": "$root", "section": "history", "areas": ["java"] }"""
            assertThrows(Exception::class.java, { plan(listOf(CS_GROUP, group)) }, "root=$root")
        }
    }

    @Test
    fun `orders 의 같은 경로가 둘이면 읽기에서 실패한다`() {
        val orders = """, "orders": [ { "path": "history/java", "topics": ["a-one"] }, { "path": "history/java", "topics": ["b-two"] } ]"""
        assertThrows(Exception::class.java) { plan(listOf(CS_GROUP, HISTORY_JAVA_GROUP), orders) }
    }

    @Test
    fun `bundle_orders 의 같은 경로가 둘이면 읽기에서 실패한다`() {
        val orders = """, "bundle_orders": [ { "path": "playground/css", "folders": ["alpha"] }, { "path": "playground/css", "folders": ["beta"] } ]"""
        assertThrows(Exception::class.java) { plan(listOf(CS_GROUP, PLAYGROUND_GROUP), orders) }
    }

    @Test
    fun `한 목록 안에 같은 이름이 둘이면 읽기에서 실패한다`() {
        assertThrows(Exception::class.java) {
            plan(listOf(CS_GROUP, HISTORY_JAVA_GROUP), """, "orders": [ { "path": "history/java", "topics": ["a-one", "b-two", "a-one"] } ]""")
        }
        assertThrows(Exception::class.java) {
            plan(listOf(CS_GROUP, PLAYGROUND_GROUP), """, "bundle_orders": [ { "path": "playground/css", "folders": ["alpha", "alpha"] } ]""")
        }
    }

    @Test
    fun `설정에 없는 경로를 가리키면 읽기에서 실패한다`() {
        assertThrows(Exception::class.java) {
            plan(listOf(CS_GROUP, HISTORY_JAVA_GROUP), """, "orders": [ { "path": "history/kotlin", "topics": ["a-one"] } ]""")
        }
        assertThrows(Exception::class.java) {
            plan(listOf(CS_GROUP, HISTORY_JAVA_GROUP), """, "orders": [ { "path": "cs/java", "topics": ["a-one"] } ]""")
        }
        assertThrows(Exception::class.java) {
            plan(listOf(CS_GROUP, PLAYGROUND_GROUP), """, "bundle_orders": [ { "path": "playground/java", "folders": ["alpha"] } ]""")
        }
    }

    @Test
    fun `orders 와 bundle_orders 의 이름이 폴더 하나의 꼴이 아니면 읽기에서 실패한다`() {
        listOf("../a-one", "a/b", "", "..", ".", ".git").forEach { name ->
            assertThrows(Exception::class.java, {
                plan(listOf(CS_GROUP, HISTORY_JAVA_GROUP), """, "orders": [ { "path": "history/java", "topics": ["$name"] } ]""")
            }, "orders name=$name")
            assertThrows(Exception::class.java, {
                plan(listOf(CS_GROUP, PLAYGROUND_GROUP), """, "bundle_orders": [ { "path": "playground/css", "folders": ["$name"] } ]""")
            }, "bundle_orders name=$name")
        }
    }
}
