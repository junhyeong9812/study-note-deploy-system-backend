package xyz.junproject.backend.learning

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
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
 * 묶음 폴더의 자리(⑩ S4 조각 1b · T2b 리뷰 반영 — 12-06 사용자 결정 "안내 주제 바로 뒤에 끼우기").
 * 영역 바로 아래의 주제는 이름순 · 설정의 `bundles` 에 자리가 적힌 묶음은 그 주제 바로 뒤에 묶음 안의 주제(경로 글자의 이름순 · 끝까지 깊이)를 끼운다 ·
 * 설정에 없는 묶음과 가리키는 주제가 트리에 없는 묶음은 맨 뒤에 묶음 이름순(가리키는 주제가 없을 때만 WARN) · 실습 폴더는 주제가 아니다.
 * 설정은 [LearningPlan.read] 로 글에서 읽어 서비스에 바로 넣는다.
 */
class LearningPathBundlePlacementTest {
    private val sha = "4444444444444444444444444444444444444444"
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

    private fun plan(bundles: String = ""): LearningPlan = LearningPlan.read("""
        { "groups": [ { "id": "part-1", "title": "Part 1", "parallel": false, "areas": ["os"] } ]$bundles }
    """.trimIndent().byteInputStream())

    private val placed = """, "bundles": [
        { "area": "os", "folder": "basic", "after": "02-exercises" },
        { "area": "os", "folder": "alpha", "after": "99-missing" } ]"""

    private fun mockMvc(plan: LearningPlan, extraFiles: Map<String, String> = emptyMap()): MockMvc {
        notes.head = sha
        val quiz = mapOf("1-question.md" to "# 질문\n\n## 질문\n\n1. 무엇인가?\n", "3-answer.md" to "# 정답\n\n## 정답\n\n### 1. 정답\n\n이것\n")
        listOf("01-intro-guide", "02-exercises", "03-next", "basic/01-a", "basic/02-b/01-deep", "alpha/01-a", "zeta/01-z").forEach { topic ->
            quiz.forEach { (file, text) ->
                notes.history[sha to "cs/os/$topic/$file"] = text
                notes.current["cs/os/$topic/$file"] = text
            }
        }
        notes.current["cs/os/basic/index.md"] = "# basic\n"
        extraFiles.forEach { (path, text) -> notes.current[path] = text; notes.history[sha to path] = text }
        val tree = TreeService(notes, logs.requestLog).also { it.rebuild("bundle-placement-test", sha) }
        val clock = MutableClock(Instant.parse("2026-12-06T03:00:00Z"))
        val service = LearningPathService(plan, tree, notes, StudyProgressService(records, clock, logs.requestLog), logs.requestLog, clock = clock)
            .also { services += it }
        return MockMvcBuilders.standaloneSetup(LearningController(service, logs.requestLog)).build()
    }

    @Suppress("UNCHECKED_CAST")
    private fun MockMvc.topics(): List<Map<String, Any?>> {
        val response = perform(MockMvcRequestBuilders.get("/api/learning/path").param("id", "cs/os")).andReturn().response
        assertEquals(200, response.status, response.contentAsString)
        val data = (json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>)["data"] as Map<String, Any?>
        return data["topics"] as List<Map<String, Any?>>
    }

    @Test
    fun `자리가 적힌 묶음은 그 주제 바로 뒤에 끼우고 설정에 없거나 가리키는 주제가 없는 묶음은 맨 뒤에 묶음 이름순이다`() {
        val topics = mockMvc(plan(placed)).topics()
        assertEquals(
            listOf("01-intro-guide", "02-exercises", "basic/01-a", "basic/02-b/01-deep", "03-next", "alpha/01-a", "zeta/01-z"),
            topics.map { it["name"] },
        )
        assertEquals(topics.map { "cs/os/${it["name"]}" }, topics.map { it["topic"] }, "name 은 영역에서부터의 상대 경로")
        val warnings = logs.lines.filter { it.contains("learning paths bundle") }
        assertEquals(1, warnings.size, warnings.toString())
        assertTrue(warnings.single().contains("os/alpha") && warnings.single().contains("99-missing"), warnings.single())
        assertFalse(warnings.single().contains("zeta"), "설정에 없는 묶음은 WARN 하지 않는다: ${warnings.single()}")
    }

    @Test
    fun `설정에 묶음이 없으면 묶음은 모두 바로 아래의 주제 뒤에 묶음 이름순으로 붙는다`() {
        assertEquals(
            listOf("01-intro-guide", "02-exercises", "03-next", "alpha/01-a", "basic/01-a", "basic/02-b/01-deep", "zeta/01-z"),
            mockMvc(plan()).topics().map { it["name"] },
        )
        assertTrue(logs.lines.none { it.contains("learning paths bundle") }, logs.lines.toString())
    }

    @Test
    fun `실습 폴더는 주제가 아니고 실습 폴더를 품은 주제는 그대로 주제다`() {
        val topics = mockMvc(plan(placed), mapOf("cs/os/03-next/practice/01-x/problem.md" to "# 문제\n", "cs/os/zeta/practice/02-y/problem.md" to "# 문제\n"))
            .topics()
        assertTrue(topics.none { (it["topic"] as String).contains("/practice/") }, topics.toString())
        assertEquals("not_started", topics.single { it["name"] == "03-next" }["state"], "03-next 는 질문 하나의 주제 그대로")
        assertEquals(7, topics.size, topics.toString())
    }

    @Test
    fun `묶음의 설정이 틀리면 읽기에서 실패한다 - 같은 묶음 두 번 빈 이름 경로 조작 글자 설정에 없는 영역`() {
        listOf(
            """, "bundles": [ { "area": "os", "folder": "basic", "after": "01-a" }, { "area": "os", "folder": "basic", "after": "02-b" } ]""",
            """, "bundles": [ { "area": "os", "folder": "", "after": "01-a" } ]""",
            """, "bundles": [ { "area": "os", "folder": "basic", "after": "" } ]""",
            """, "bundles": [ { "area": "os", "folder": "../basic", "after": "01-a" } ]""",
            """, "bundles": [ { "area": "os", "folder": "basic", "after": "a/b" } ]""",
            """, "bundles": [ { "area": "os", "folder": "..", "after": "01-a" } ]""",
            """, "bundles": [ { "area": "network", "folder": "basic", "after": "01-a" } ]""",
        ).forEach { bundles -> assertThrows<Exception>(bundles) { plan(bundles) } }
    }

    @Test
    fun `실제 설정은 도메인 모델링의 basic 과 advanced 를 연습 주제 바로 뒤에 둔다`() {
        val plan = javaClass.classLoader.getResourceAsStream(LearningPlan.RESOURCE)!!.use(LearningPlan::read)
        assertEquals(mapOf("basic" to "15-basic-modeling-exercises", "advanced" to "26-advanced-modeling-exercises"), plan.bundlesAfter("domain-modeling"))
        assertEquals(emptyMap<String, String>(), plan.bundlesAfter("os"))
    }
}
