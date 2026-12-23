package xyz.junproject.backend.learning

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.learning.domain.LearningPlan

/**
 * 설정 `learning-paths.json` 의 읽기는 조용히 무시하지 않는다(⑩ S4 조각 2 · 리뷰 1바퀴) — 모르는 칸 · 빠진 칸 · 꼴이 틀린 값은 뜰 때 실패하고
 * 메시지가 어느 항목인지 말한다. 같은 묶음 id 두 번도 실패한다.
 */
class LearningPlanReadTest {
    private val group = """{ "id": "history", "title": "변천사", "parallel": true, "root": "history", "section": "history", "areas": ["java", "spring"] }"""

    private fun read(text: String): LearningPlan = LearningPlan.read(text.byteInputStream())

    private fun failure(text: String): String = assertThrows(IllegalArgumentException::class.java) { read(text) }.message.orEmpty()

    @Test
    fun `설정의 꼴이 맞으면 읽는다`() {
        val plan = read("""{ "groups": [ $group ], "orders": [ { "path": "history/java", "topics": ["a"] } ], "bundle_orders": [ { "path": "history/spring", "folders": ["b"] } ] }""")
        assertEquals(mapOf("history/java" to listOf("a")), plan.orders)
        assertEquals(mapOf("history/spring" to listOf("b")), plan.bundleOrders)
    }

    @Test
    fun `최상위의 모르는 칸은 실패한다 - 철자가 틀린 bundle_order`() {
        assertTrue(failure("""{ "groups": [ $group ], "bundle_order": [] }""").contains("bundle_order"))
    }

    @Test
    fun `항목의 모르는 칸은 실패한다`() {
        assertTrue(failure("""{ "groups": [ { "id": "x", "title": "x", "parallel": true, "areas": ["os"], "sections": "cs" } ] }""").contains("groups[0]"))
        assertTrue(failure("""{ "groups": [ $group ], "orders": [ { "path": "history/java", "topic": ["a"] } ] }""").contains("orders[0]"))
        assertTrue(failure("""{ "groups": [ $group ], "bundle_orders": [ { "path": "history/java", "folders": ["a"], "after": "x" } ] }""").contains("bundle_orders[0]"))
        assertTrue(failure("""{ "groups": [ { "id": "c", "title": "c", "parallel": false, "areas": ["os"] } ], "bundles": [ { "area": "os", "folder": "a", "after": "b", "before": "c" } ] }""")
            .contains("bundles[0]"))
    }

    @Test
    fun `꼴이 틀린 값은 어느 항목인지 말하며 실패한다`() {
        val orders = """, "orders": [ { "path": "history/java", "topics": ["a"] }, { "path": "history/spring", "topics": [1] } ]"""
        assertTrue(failure("""{ "groups": [ $group ]$orders }""").contains("orders[1].topics[0]"))
        assertTrue(failure("""{ "groups": [ $group ], "orders": [ { "topics": ["a"] } ] }""").contains("orders[0].path"))
        assertTrue(failure("""{ "groups": [ { "id": "x", "title": "x", "parallel": "yes", "areas": ["os"] } ] }""").contains("groups[0].parallel"))
    }

    @Test
    fun `배열이 아닌 orders 와 글자가 아닌 root 는 실패한다`() {
        assertTrue(failure("""{ "groups": [ $group ], "orders": {} }""").contains("orders"))
        assertTrue(failure("""{ "groups": [ { "id": "x", "title": "x", "parallel": true, "root": 5, "section": "history", "areas": ["java"] } ] }""")
            .contains("groups[0].root"))
    }

    @Test
    fun `묶음의 paths 는 뿌리가 다른 경로를 이름과 함께 담는다`() {
        val plan = read("""{ "groups": [ { "id": "x", "title": "x", "parallel": true, "section": "languages",
            "paths": [ { "path": "languages/css", "title": "CSS 문법" }, { "path": "playground/css" } ] } ] }""")
        assertEquals(listOf("languages/css" to "CSS 문법", "playground/css" to null), plan.groups.single().paths.map { it.id to it.title })
    }

    @Test
    fun `areas 와 paths 는 한 묶음에 하나만 있어야 한다`() {
        val head = """"id": "x", "title": "x", "parallel": true"""
        val paths = """"paths": [ { "path": "languages/css" } ]"""
        assertTrue(failure("""{ "groups": [ { $head, "areas": ["os"], $paths } ] }""").contains("groups[0]"))
        assertTrue(failure("""{ "groups": [ { $head } ] }""").contains("groups[0]"))
        assertTrue(failure("""{ "groups": [ { $head, "root": "languages", $paths } ] }""").contains("groups[0].root"))
    }

    @Test
    fun `paths 의 꼴이 틀리거나 같은 경로가 두 묶음에 있으면 실패한다`() {
        fun group(id: String, path: String) = """{ "id": "$id", "title": "x", "parallel": true, "paths": [ $path ] }"""
        listOf("css", "languages/css/syntax", "languages/", "../css", "languages/CSS").forEach { path ->
            assertTrue(failure("""{ "groups": [ ${group("x", """{ "path": "$path" }""")} ] }""").contains("groups[0].paths[0].path"), path)
        }
        assertTrue(failure("""{ "groups": [ ${group("x", """{ "path": "languages/css", "name": "CSS" }""")} ] }""").contains("groups[0].paths[0]"))
        val areas = """{ "id": "y", "title": "y", "parallel": true, "root": "playground", "section": "playground", "areas": ["css"] }"""
        assertTrue(failure("""{ "groups": [ ${group("x", """{ "path": "playground/css" }""")}, $areas ] }""").contains("같은 경로가 두 번"))
    }

    @Test
    fun `같은 묶음 id 가 둘이면 실패한다`() {
        val first = """{ "id": "part-1", "title": "Part 1", "parallel": false, "areas": ["os"] }"""
        val second = """{ "id": "part-1", "title": "Part 1 again", "parallel": false, "areas": ["network"] }"""
        assertTrue(failure("""{ "groups": [ $first, $second ] }""").contains("묶음 id"))
    }
}
