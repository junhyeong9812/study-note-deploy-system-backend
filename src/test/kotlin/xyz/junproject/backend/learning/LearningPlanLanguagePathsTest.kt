package xyz.junproject.backend.learning

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.learning.domain.LearningPlan

/**
 * 묶음의 `paths` 칸(뿌리가 다른 경로를 한 묶음에)을 읽을 때의 거절 — 설계 study-note 저장소 `2026-12-23/learning-path-config/design-languages.md` 4.3,
 * 뜰 때 실패하는 설정의 목록은 README "학습 경로". 읽기가 던지면 앱이 뜨지 않는다. 어느 항목인지 메시지가 말하는지도 본다.
 */
class LearningPlanLanguagePathsTest {
    private fun read(vararg groups: String, extra: String = ""): LearningPlan =
        LearningPlan.read("""{ "groups": [ ${groups.joinToString(", ")} ]$extra }""".byteInputStream())

    private fun failure(vararg groups: String, extra: String = ""): String =
        assertThrows(IllegalArgumentException::class.java, { read(*groups, extra = extra) }, groups.joinToString()).message.orEmpty()

    private fun group(id: String, paths: String, section: String = "languages") =
        """{ "id": "$id", "title": "제목", "parallel": true, "section": "$section", "paths": $paths }"""

    private val css = """[ { "path": "languages/css", "title": "CSS 문법" }, { "path": "playground/css", "title": "CSS 훈련" } ]"""

    @Test
    fun `areas 를 쓰는 묶음과 paths 를 쓰는 묶음을 한 설정에 함께 받는다`() {
        val areas = """{ "id": "part-1", "title": "Part 1", "parallel": false, "areas": ["os", "network"] }"""
        val plan = read(areas, group("lang-css", css))
        assertEquals(listOf(listOf("cs/os", "cs/network"), listOf("languages/css", "playground/css")), plan.groups.map { group -> group.paths.map { it.id } })
    }

    @Test
    fun `paths 의 path 가 뿌리와 영역 두 마디가 아니면 실패하고 그 항목을 말한다`() {
        listOf(
            "", " ", "/", "languages", "/css", "languages/", "languages//css", "languages/css/", "/languages/css",
            "languages/css/syntax", "languages/css/syntax/01-a",
            "..", "../css", "languages/..", "languages/.", "./css", "languages/../css",
            "languages/.git", ".git/css", "languages/CSS", "languages css", "languages/c ss",
        ).forEach { path ->
            val message = failure(group("lang-x", """[ { "path": "languages/go" }, { "path": "$path" } ]"""))
            assertTrue(message.contains("groups[0].paths[1]"), "path='$path': $message")
        }
    }

    @Test
    fun `paths 의 꼴이 틀리면 실패한다 - 배열이 아님 · 빈 path 칸 · 글자가 아닌 값 · 모르는 칸`() {
        listOf(
            """{ "path": "languages/css" }""", """"languages/css"""", """[ "languages/css" ]""", """[ { "title": "CSS 문법" } ]""",
            """[ { "path": 5 } ]""", """[ { "path": null } ]""", """[ { "path": "languages/css", "title": 5 } ]""",
            """[ { "path": "languages/css", "titel": "CSS 문법" } ]""",
        ).forEach { paths ->
            val message = failure(group("lang-css", paths))
            assertTrue(message.contains("groups[0].paths"), "$paths: $message")
        }
    }

    @Test
    fun `같은 경로가 두 번이면 실패한다 - 한 묶음 안 · paths 의 두 묶음 · areas 의 묶음과`() {
        val messages = listOf(
            failure(group("lang-css", """[ { "path": "languages/css" }, { "path": "languages/css" } ]""")),
            failure(group("lang-css", css), group("lang-css-2", """[ { "path": "playground/css" } ]""")),
            failure(group("lang-css", css),
                """{ "id": "playground", "title": "Playground", "parallel": true, "root": "playground", "section": "playground", "areas": ["animation", "css"] }"""),
        )
        messages.forEach { message -> assertTrue(message.contains("/css"), "겹친 경로를 말해야 한다: $message") }
    }

    @Test
    fun `모르는 갈래는 실패하고 languages 는 받는다`() {
        listOf("language", "Languages", "lang", "").forEach { section ->
            assertThrows(IllegalArgumentException::class.java, { read(group("lang-css", css, section)) }, "section='$section'")
        }
        assertEquals("languages", read(group("lang-css", css)).groups.single().section)
    }

    @Test
    fun `차례는 paths 의 경로도 id 로 찾고 설정에 없는 경로를 가리키면 실패한다`() {
        val orders = { path: String -> """, "bundle_orders": [ { "path": "$path", "folders": ["grid"] } ]""" }
        assertEquals(mapOf("playground/css" to listOf("grid")), read(group("lang-css", css), extra = orders("playground/css")).bundleOrders)
        val message = failure(group("lang-css", css), extra = orders("playground/python"))
        assertTrue(message.contains("playground/python") || message.contains("bundle_orders[0]"), message)
    }
}
