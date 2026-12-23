package xyz.junproject.backend.learning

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
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import java.time.Instant

/**
 * 실제 설정(리소스 `learning-paths.json`)의 조각 2 내용(⑩ S4 조각 2 · T3 의 1 · 2 — 12-06 15:4x 합의:
 * history 의 java · spring 차례 = "설정에 차례를 적기" · playground 의 분류 차례 = "원래 study-site 의 차례").
 * 설정의 JSON 꼴에 기대지 않게 실제 리소스를 읽은 서비스에 글 저장소의 실제 폴더 이름으로 만든 트리를 주고 HTTP 의 답으로 본다.
 */
class LearningPathRealConfigTest {
    private val sha = "7777777777777777777777777777777777777777"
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
        /** 변천사의 갈래 — 주제끼리 이웃하게(웹 · 망 · 컨테이너 · DB, 언어끼리, java 와 kotlin · spring) */
        val HISTORY_AREAS = listOf("web", "network", "linux-container", "database", "js", "typescript", "python", "rust", "go", "java", "kotlin", "spring")

        /** 12-23 에 변천사에 더한 갈래 넷의 첫 편 — 글 저장소의 실제 폴더 이름(편마다 post.md 와 학습 파일 셋) */
        val NEW_HISTORY_FIRST_EDITIONS: Map<String, String> = linkedMapOf(
            "linux-container" to "01-유닉스에서-리눅스로",
            "typescript" to "01-탄생-1.0",
            "go" to "01-탄생-1.0",
            "kotlin" to "01-탄생-1.0",
        )
        val PLAYGROUND_AREAS = listOf("css", "javascript", "animation", "python", "java", "rust", "cse")

        /** history/java 의 차례 — jdk-1.0 … jdk-1.4 → java-5 … java-26 → 99-그-뒤 */
        val JAVA_ORDER = listOf("jdk-1.0", "jdk-1.1", "jdk-1.2", "jdk-1.3", "jdk-1.4") + (5..26).map { "java-$it" } + "99-그-뒤"

        /** history/spring 의 차례 — 나온 때의 순서로 framework 와 boot 를 엮는다 */
        val SPRING_ORDER = listOf(
            "framework-1.x", "framework-2.x", "framework-3.x", "framework-4.x", "boot-1.x", "framework-5.x", "boot-2.x",
            "framework-6.x", "boot-3.x", "framework-7.x", "boot-4.x", "kotlin-and-spring", "99-그-뒤",
        )

        /** playground 의 갈래마다 묶음 폴더의 차례(`_source/categories.json` 의 차례에서 실제로 있는 폴더만) */
        val PLAYGROUND_BUNDLE_ORDER: Map<String, List<String>> = linkedMapOf(
            "css" to listOf("at-rules", "units-values", "grid", "layout", "box-model", "responsive", "color-background", "selectors", "visual",
                "cascade-specificity", "typography", "filter-effects"),
            "java" to listOf("java-jpa", "java-fundamentals", "java-spring", "java-oop", "java-advanced-patterns", "java-data-processing",
                "java-design-patterns", "java-project-structures", "java-coding-patterns", "java-testing"),
            "javascript" to listOf("dom-style", "math-motion"),
            "python" to listOf("python-oop", "python-advanced", "python-networking", "python-data-science", "python-concurrency", "python-patterns",
                "python-interview", "python-security", "python-project-structures", "python-web", "python-web-deep", "python-data-structures",
                "python-libraries", "python-testing-deep", "python-stdlib"),
            "rust" to listOf("rust-systems", "rust-project-structures", "rust-practical", "rust-algorithms", "rust-error-concurrency", "rust-io",
                "rust-collections", "rust-testing-security", "rust-patterns"),
            "animation" to listOf("advanced-effects"),
        )

        private const val QUESTIONS = "# 질문\n\n## 질문\n\n1. 무엇인가?\n"
        private const val ANSWERS = "# 정답\n\n## 정답\n\n### 1. 정답\n\n이것\n"
    }

    private fun put(path: String, text: String) {
        notes.history[sha to path] = text
        notes.current[path] = text
    }

    /** 실제 설정 + 글 저장소의 폴더 이름으로 만든 트리 — 트리의 폴더는 이름순(차례를 흩어 두지 않아도 설정의 차례가 이름순과 다르다) */
    private fun mockMvc(): MockMvc {
        notes.head = sha
        HISTORY_AREAS.filter { it != "java" && it != "spring" && it !in NEW_HISTORY_FIRST_EDITIONS }.forEach { area -> put("history/$area/01-a/post.md", "# 편\n") }
        NEW_HISTORY_FIRST_EDITIONS.forEach { (area, edition) ->
            put("history/$area/$edition/post.md", "# $edition\n")
            put("history/$area/$edition/1-question.md", QUESTIONS)
            put("history/$area/$edition/3-answer.md", ANSWERS)
            put("history/$area/$edition/4-study.md", "# 학습\n")
            put("history/$area/README.md", "# $area\n")
        }
        JAVA_ORDER.forEach { name -> put("history/java/$name/post.md", "# $name\n") }
        SPRING_ORDER.forEach { name -> put("history/spring/$name/post.md", "# $name\n") }
        put("history/java/README.md", "# java\n")
        PLAYGROUND_BUNDLE_ORDER.forEach { (area, folders) ->
            folders.forEach { folder ->
                put("playground/$area/$folder/01-x/1-question.md", QUESTIONS)
                put("playground/$area/$folder/01-x/3-answer.md", ANSWERS)
            }
        }
        put("playground/cse/01-calculus/1-question.md", QUESTIONS)
        put("playground/cse/01-calculus/3-answer.md", ANSWERS)
        val plan = javaClass.classLoader.getResourceAsStream(LearningPlan.RESOURCE)!!.use(LearningPlan::read)
        val tree = TreeService(notes, logs.requestLog).also { it.rebuild("learning-real-config-test", sha) }
        val clock = MutableClock(Instant.parse("2026-12-06T03:00:00Z"))
        val service = LearningPathService(plan, tree, notes, StudyProgressService(records, clock, logs.requestLog), logs.requestLog, clock = clock)
            .also { services += it }
        return MockMvcBuilders.standaloneSetup(LearningController(service, logs.requestLog)).build()
    }

    private fun MockMvc.path(id: String): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.get("/api/learning/path").param("id", id)).andReturn().response

    @Suppress("UNCHECKED_CAST")
    private fun data(response: MockHttpServletResponse): Map<String, Any?> {
        assertEquals(200, response.status, response.contentAsString)
        return (json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>)["data"] as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun names(data: Map<String, Any?>) = (data["topics"] as List<Map<String, Any?>>).map { it["name"] }

    @Suppress("UNCHECKED_CAST")
    private fun groupsOf(data: Map<String, Any?>) = data["groups"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun pathIdsOf(group: Map<String, Any?>) = (group["paths"] as List<Map<String, Any?>>).map { it["id"] }

    @Test
    fun `GET path 가 history java 에 답한다`() {
        val java = data(mockMvc().path("history/java"))
        assertEquals("history/java", java["id"])
        assertEquals("java", java["name"])
    }

    @Test
    fun `실제 설정의 history 묶음은 변천사이고 병행이며 영역 열둘을 차례대로 둔다`() {
        val mvc = mockMvc()
        val groups = groupsOf(data(mvc.perform(MockMvcRequestBuilders.get("/api/learning/paths")).andReturn().response))
        val history = groups.filter { it["section"] == "history" }
        assertEquals(1, history.size, groups.toString())
        assertEquals("변천사", history.single()["title"])
        assertEquals(true, history.single()["parallel"])
        assertEquals(HISTORY_AREAS.map { "history/$it" }, pathIdsOf(history.single()))
    }

    @Test
    fun `실제 설정의 playground 묶음은 Playground 이고 병행이며 갈래 일곱을 차례대로 둔다`() {
        val mvc = mockMvc()
        val groups = groupsOf(data(mvc.perform(MockMvcRequestBuilders.get("/api/learning/paths")).andReturn().response))
        val playground = groups.filter { it["section"] == "playground" }
        assertEquals(1, playground.size, groups.toString())
        assertEquals("Playground", playground.single()["title"])
        assertEquals(true, playground.single()["parallel"])
        assertEquals(PLAYGROUND_AREAS.map { "playground/$it" }, pathIdsOf(playground.single()))
    }

    @Test
    fun `새 갈래의 첫 편은 quiz 이고 경로의 주제 하나다`() {
        val mvc = mockMvc()
        NEW_HISTORY_FIRST_EDITIONS.forEach { (area, edition) ->
            val path = data(mvc.path("history/$area"))
            @Suppress("UNCHECKED_CAST")
            val topics = path["topics"] as List<Map<String, Any?>>
            assertEquals(listOf("history/$area/$edition"), topics.map { it["topic"] }, "history/$area 의 주제")
            assertEquals("quiz", topics.single()["kind"], "history/$area 의 첫 편: $topics")
            assertEquals("not_started", topics.single()["state"], "history/$area 의 첫 편: $topics")
            assertEquals(1, topics.single()["questions_total"], "history/$area 의 첫 편의 질문 수: $topics")
        }
    }

    @Test
    fun `실제 설정의 history java 의 차례는 jdk 1점0 부터 java 26 그리고 99-그-뒤 다`() {
        assertEquals(JAVA_ORDER, names(data(mockMvc().path("history/java"))))
        assertTrue(logs.lines.none { it.startsWith("WARN") && it.contains("history/java") && !it.contains("left out") }, logs.lines.toString())
    }

    @Test
    fun `실제 설정의 history spring 의 차례는 framework 와 boot 를 나온 때의 순서로 엮는다`() {
        assertEquals(SPRING_ORDER, names(data(mockMvc().path("history/spring"))))
    }

    @Test
    fun `실제 설정의 playground 갈래마다 묶음 폴더의 차례는 원래 study-site 의 차례다`() {
        val mvc = mockMvc()
        PLAYGROUND_BUNDLE_ORDER.forEach { (area, folders) ->
            assertEquals(folders.map { "$it/01-x" }, names(data(mvc.path("playground/$area"))), "playground/$area")
        }
    }

    @Test
    fun `실제 설정의 cs 묶음은 section 이 cs 이고 history 와 playground 의 경로는 cs 묶음에 섞이지 않는다`() {
        notes.head = sha
        put("cs/os/01-process/1-question.md", QUESTIONS)
        put("cs/os/01-process/3-answer.md", ANSWERS)
        val groups = groupsOf(data(mockMvc().perform(MockMvcRequestBuilders.get("/api/learning/paths")).andReturn().response))
        groups.forEach { group ->
            val section = group["section"]
            assertTrue(section in setOf("cs", "history", "playground"), group.toString())
            assertTrue(pathIdsOf(group).all { (it as String).startsWith("$section/") }, group.toString())
        }
        assertTrue(groups.any { it["section"] == "cs" && "cs/os" in pathIdsOf(it) }, groups.toString())
    }
}
