package xyz.junproject.backend.content.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.content.SectionTestConfiguration
import xyz.junproject.backend.content.SectionTestFakes
import xyz.junproject.backend.content.SectionTestFakes.fakes
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.quiz.opinion.SseReading
import xyz.junproject.backend.quiz.opinion.TopicAgentFakes
import java.security.MessageDigest

/**
 * 정리 글을 절로 나누는 API `GET /api/doc/sections?path=<md 경로>[&at=<sha>]` — 명세 "조각 1 의 계약" backend 1 · 2 · 4.
 * - 코드 울타리(``` · ~~~) 밖의 `## ` · `### ` 줄이 절의 머리. 첫 `## ` 앞(글 제목과 머리말)은 절 `intro`. `###` 가 있는 `##` 는 그 머리 줄부터 첫 `###` 앞까지.
 *   `####` 이하는 나누지 않는다.
 * - `data` = `{"path", "at", "sections": [{"id", "title", "parent_title", "level", "markdown"}]}` — `markdown` 은 머리 줄을 포함한 원문 그대로(이어 붙이면 글 전체).
 * - `id` = `sha256(부모 제목 + "\n" + 제목)` 의 앞 8자(16진) — 같은 글 안에서 겹치면 `-2` · `-3`. `intro` 는 글자 그대로.
 * - 경로의 검증 · 숨김 · 404 · `at` 의 뜻 · `cache-control` 은 `GET /api/doc` 과 같다.
 * - 로그에는 절의 글 · 제목의 글자를 남기지 않는다.
 * 실제 앱의 문맥에 가짜 글 저장소를 두고 HTTP 로만 본다.
 */
@SpringBootTest(properties = [TopicAgentFakes.DATABASE_URL, TopicAgentFakes.DATABASE_USER, TopicAgentFakes.DATABASE_PASSWORD, TopicAgentFakes.REDIS_HEALTH_OFF])
@Import(SectionTestConfiguration::class)
class DocSectionsApiTest {

    companion object {
        const val PATH = "cs/os/01-process/2-summary.md"

        /** 여러 꼴이 섞인 글 — 절의 원문을 차례로 적어 둔다(이어 붙이면 글 전체) */
        val MIXED_SECTIONS = listOf(
            "# 프로세스\n\n머리말 INTRO-MARK\n\n",
            "## 1. 개요\n\n개요 본문 A-BODY\n\n",
            "## 2. 스케줄링\n\n스케줄링 머리 B-HEAD\n\n",
            "### 2.1 FCFS\n\nFCFS 본문 B1-BODY\n\n#### 2.1.1 깊은 제목\n\n깊은 본문\n\n##### 더 깊은 제목\n\n",
            "### 2.2 SJF\n\nSJF 본문 B2-BODY\n\n",
            "## 3. 코드\n\n```kotlin\n## 울타리 안의 줄\n### 울타리 안의 줄 둘\nval x = 1\n```\n\n~~~\n## 물결 울타리 안\n~~~\n\n끝 C-BODY\n",
        )
        val MIXED = MIXED_SECTIONS.joinToString("")

        fun sha256Prefix(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(8)

        val ID_FORM = Regex("^[0-9a-f]{8}(-[0-9]+)?$")
    }

    @Autowired private lateinit var context: WebApplicationContext
    private lateinit var mockMvc: MockMvc
    private lateinit var logs: LogCapture

    @BeforeEach
    fun prepare() {
        SectionTestFakes.reset()
        logs = LogCapture()
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    }

    @AfterEach
    fun close() = logs.close()

    private fun sectionsOf(document: String, path: String = PATH): List<Map<String, Any?>> {
        SectionTestFakes.install(mapOf(path to document))
        return SectionTestFakes.sectionListOf(SectionTestFakes.sections(mockMvc, path))
    }

    private fun markdownOf(sections: List<Map<String, Any?>>): List<String> = sections.map { it["markdown"] as String }

    // ── 이어 붙이면 원문과 같다 ─────────────────────────

    @Test
    fun `절들의 markdown 을 차례로 이으면 원문과 글자까지 같다`() {
        val documents = mapOf(
            "제목과 머리말 · ## · ### · #### 이하 · 코드 울타리 · 물결 울타리" to MIXED,
            "## 만" to "## 가\n\n가 본문\n\n## 나\n\n나 본문\n",
            "## 아래 ###" to "# 제목\n\n## 가\n\n### 가-1\n\n본문\n\n### 가-2\n\n본문\n",
            "빈 글" to "",
            "## 가 없는 글" to "# 제목만\n\n머리말만 있는 글이다.\n\n#### 깊은 제목\n\n본문\n",
            "끝에 줄바꿈이 없는 글" to "# 제목\n\n## 가\n\n마지막 줄",
            "CRLF" to "# 제목\r\n\r\n머리말\r\n\r\n## 가\r\n\r\n가 본문\r\n\r\n### 가-1\r\n\r\n아래 본문\r\n",
            "머리말 없이 ## 로 시작" to "## 가\n본문\n### 가-1\n아래\n",
            "본문 없는 ##" to "## 빈 절\n### 아래\n본문\n",
            "줄 가운데의 ## 와 빈칸 없는 ##" to "## 가\n본문 ## 이 줄 가운데에 있다\n##빈칸없음\n #### 앞에 빈칸\n",
            "짝 글자" to "# 🎉\n\n## 🎉 절\n\n🎉🎉 본문\n",
        )
        documents.forEach { (what, document) ->
            val sections = sectionsOf(document)
            assertEquals(document, markdownOf(sections).joinToString(""), "($what) 이어 붙인 글이 원문과 다르다")
        }
    }

    @Test
    fun `코드 울타리 안의 ## 줄은 절의 머리가 아니다`() {
        val sections = sectionsOf(MIXED)
        assertEquals(MIXED_SECTIONS, markdownOf(sections), "절의 경계가 계약과 다르다")
        assertFalse(sections.any { (it["title"] as String?).orEmpty().contains("울타리 안") }, "울타리 안의 줄을 절의 머리로 보았다: $sections")
    }

    // ── 절의 칸 ───────────────────────────────────────

    @Test
    fun `절의 level 과 title 과 parent_title 은 머리 줄의 깊이와 바로 위 ## 의 제목이다`() {
        val sections = sectionsOf(MIXED)
        val expected = listOf(
            Triple(1, null, null),                              // intro — 제목은 따로 보지 않는다
            Triple(2, "1. 개요", null),
            Triple(2, "2. 스케줄링", null),
            Triple(3, "2.1 FCFS", "2. 스케줄링"),
            Triple(3, "2.2 SJF", "2. 스케줄링"),
            Triple(2, "3. 코드", null),
        )
        assertEquals(expected.size, sections.size, sections.toString())
        sections.zip(expected).forEachIndexed { index, (section, triple) ->
            assertEquals(triple.first, (section["level"] as Number).toInt(), "($index) level")
            if (index > 0) assertEquals(triple.second, section["title"], "($index) title")
            assertEquals(triple.third, section["parent_title"], "($index) parent_title")
            assertTrue(section.containsKey("parent_title"), "($index) parent_title 칸이 없다(null 이어도 칸은 있다)")
        }
    }

    @Test
    fun `첫 ## 앞의 글 제목과 머리말은 id 가 intro 인 절이다`() {
        val sections = sectionsOf(MIXED)
        val first = sections.first()
        assertEquals("intro", first["id"])
        assertEquals("# 프로세스\n\n머리말 INTRO-MARK\n\n", first["markdown"])
        assertEquals(1, (first["level"] as Number).toInt())
        assertNull(first["parent_title"])
        assertEquals(1, sections.count { it["id"] == "intro" }, "intro 가 둘 이상이다")
    }

    @Test
    fun `## 가 없는 글은 intro 하나다`() {
        val document = "# 제목만\n\n머리말만 있는 글이다.\n\n#### 깊은 제목\n\n본문\n"
        val sections = sectionsOf(document)
        assertEquals(listOf("intro"), sections.map { it["id"] })
        assertEquals(document, sections.single()["markdown"])
    }

    @Test
    fun `### 가 있는 ## 는 머리 줄부터 첫 ### 앞까지가 그 절이고 본문이 없으면 머리 줄만이다`() {
        val sections = sectionsOf("## 빈 절\n### 아래\n본문\n")
        val head = sections.single { it["title"] == "빈 절" }
        assertEquals("## 빈 절\n", head["markdown"])
        assertEquals(2, (head["level"] as Number).toInt())
        val child = sections.single { it["title"] == "아래" }
        assertEquals("### 아래\n본문\n", child["markdown"])
        assertEquals("빈 절", child["parent_title"])
    }

    @Test
    fun `CRLF 글의 제목에는 줄바꿈 글자가 없다`() {
        val sections = sectionsOf("# 제목\r\n\r\n## 가\r\n\r\n가 본문\r\n\r\n### 가-1\r\n\r\n아래 본문\r\n")
        assertEquals(listOf("가", "가-1"), sections.filter { it["id"] != "intro" }.map { it["title"] })
        assertEquals("가", sections.single { it["title"] == "가-1" }["parent_title"])
    }

    @Test
    fun `응답에는 path 와 at 과 sections 가 있다`() {
        SectionTestFakes.install(mapOf(PATH to MIXED))
        val response = SectionTestFakes.sections(mockMvc, PATH)
        assertEquals(200, response.status, response.contentAsString)
        val data = SseReading.data(response)
        assertEquals(PATH, data["path"])
        assertTrue(data.containsKey("at"), "at 칸이 없다: $data")
        assertNull(data["at"])
        assertTrue(data["sections"] is List<*>, data.toString())
    }

    // ── id ────────────────────────────────────────────

    @Test
    fun `id 는 16진 8자이고 같은 글을 두 번 불러도 같다`() {
        val first = sectionsOf(MIXED).map { it["id"] as String }
        val second = SectionTestFakes.sectionListOf(SectionTestFakes.sections(mockMvc, PATH)).map { it["id"] as String }
        assertEquals(first, second)
        first.drop(1).forEach { id -> assertTrue(Regex("^[0-9a-f]{8}$").matches(id), "id 의 꼴: $id") }
        assertEquals(first.size, first.toSet().size, "한 글 안의 id 가 겹친다: $first")
    }

    @Test
    fun `id 는 부모 제목과 제목을 줄바꿈으로 이은 글의 sha256 앞 8자다`() {
        val sections = sectionsOf(MIXED)
        val overview = sections.single { it["title"] == "1. 개요" }
        val fcfs = sections.single { it["title"] == "2.1 FCFS" }
        assertEquals(sha256Prefix("\n1. 개요"), overview["id"], "## 의 id(부모 없음 = 빈 글자)")
        assertEquals(sha256Prefix("2. 스케줄링\n2.1 FCFS"), fcfs["id"], "### 의 id")
    }

    @Test
    fun `부모가 다르면 같은 제목이어도 id 가 다르다`() {
        val sections = sectionsOf("## 가\n\n### 정의\n\n가의 정의\n\n## 나\n\n### 정의\n\n나의 정의\n")
        val ids = sections.filter { it["title"] == "정의" }.map { it["id"] as String }
        assertEquals(2, ids.size)
        assertNotEquals(ids[0], ids[1])
        ids.forEach { id -> assertTrue(Regex("^[0-9a-f]{8}$").matches(id), "부모가 다른데 겹침 표시가 붙었다: $id") }
    }

    @Test
    fun `같은 부모 아래 같은 제목은 뒤의 것부터 -2 와 -3 이 붙는다`() {
        val sections = sectionsOf("## 가\n\n### 예\n\n첫째\n\n### 예\n\n둘째\n\n### 예\n\n셋째\n")
        val ids = sections.filter { it["title"] == "예" }.map { it["id"] as String }
        assertEquals(3, ids.size, sections.toString())
        assertTrue(Regex("^[0-9a-f]{8}$").matches(ids[0]), ids[0])
        assertEquals(ids[0] + "-2", ids[1])
        assertEquals(ids[0] + "-3", ids[2])
        assertEquals(sha256Prefix("가\n예"), ids[0])
    }

    @Test
    fun `글의 다른 곳이 바뀌어도 그 절의 제목과 부모가 같으면 id 가 같다`() {
        val before = sectionsOf(MIXED).associate { (it["title"] as String?).orEmpty() to it["id"] }
        val changed = MIXED.replace("개요 본문 A-BODY", "개요 본문을 고쳐 쓴 글 A-BODY-NEW") +
            "## 4. 새로 더한 절\n\n새 본문\n"
        val after = sectionsOf(changed.replace("머리말 INTRO-MARK", "바뀐 머리말")).associate { (it["title"] as String?).orEmpty() to it["id"] }
        listOf("1. 개요", "2. 스케줄링", "2.1 FCFS", "2.2 SJF", "3. 코드").forEach { title ->
            assertEquals(before[title], after[title], "($title) id 가 바뀌었다")
        }
        assertTrue(after.values.all { it == "intro" || ID_FORM.matches(it as String) }, after.toString())
    }

    // ── at · 경로의 검증 · 숨김 · 없음 · cache-control 은 GET /api/doc 과 같다 ──

    @Test
    fun `at 을 주면 그 판의 글을 나눈다`() {
        val oldSha = "0123456789abcdef0123456789abcdef01234567"
        SectionTestFakes.install(mapOf(PATH to MIXED))
        SectionTestFakes.installAt(oldSha, mapOf(PATH to "# 옛 글\n\n## 옛 절\n\nOLD-BODY\n"))
        val response = SectionTestFakes.sections(mockMvc, PATH, oldSha)
        assertEquals(200, response.status, response.contentAsString)
        val data = SseReading.data(response)
        assertEquals(oldSha, data["at"])
        assertEquals(PATH, data["path"])
        @Suppress("UNCHECKED_CAST")
        val sections = data["sections"] as List<Map<String, Any?>>
        assertEquals("# 옛 글\n\n## 옛 절\n\nOLD-BODY\n", sections.joinToString("") { it["markdown"] as String })
        assertEquals(listOf("옛 절"), sections.filter { it["id"] != "intro" }.map { it["title"] })
    }

    private fun errorCodeOf(response: MockHttpServletResponse): Any? = runCatching {
        @Suppress("UNCHECKED_CAST")
        (SseReading.envelope(response)["error"] as Map<String, Any?>?)?.get("code")
    }.getOrNull()

    @Test
    fun `경로의 검증과 숨김과 없는 글과 at 은 GET api doc 과 같은 상태와 오류 코드와 cache-control 이다`() {
        val oldSha = "0123456789abcdef0123456789abcdef01234567"
        val unknownSha = "fedcba9876543210fedcba9876543210fedcba98"
        val failingPath = "cs/os/09-failing/2-summary.md"
        SectionTestFakes.install(mapOf(
            PATH to MIXED,
            "docs/plan.md" to "# 숨김\n\n## 숨김 절\n",
            "templates/note.md" to "# 숨김\n",
            "cs/algorithm/06-binary-search/practice/01-boundary-search/problem.md" to "# 실습\n",
            failingPath to "# 장애\n",
        ))
        SectionTestFakes.installAt(oldSha, mapOf(PATH to "# 옛 글\n"))
        fakes.notes.failingPaths += failingPath

        val cases: List<Pair<String?, String?>> = listOf(
            PATH to null,
            PATH to oldSha,
            PATH to unknownSha,
            PATH to "HEAD~1",
            PATH to "abc",
            PATH to "ABCDEF1",
            "cs/os/none/2-summary.md" to null,
            "docs/plan.md" to null,
            "templates/note.md" to null,
            "cs/algorithm/06-binary-search/practice/01-boundary-search/problem.md" to null,
            "../etc/passwd.md" to null,
            "cs/../docs/plan.md" to null,
            "/etc/passwd.md" to null,
            "./docs/plan.md" to null,
            "cs//a.md" to null,
            "cs/a.txt" to null,
            failingPath to oldSha,
            null to null,
        )
        cases.forEach { (path, at) ->
            val document = SectionTestFakes.document(mockMvc, path, at)
            val sections = SectionTestFakes.sections(mockMvc, path, at)
            assertEquals(document.status, sections.status, "($path, $at) 상태가 다르다: doc=${document.contentAsString} sections=${sections.contentAsString}")
            assertEquals(errorCodeOf(document), errorCodeOf(sections), "($path, $at) 오류 코드가 다르다")
            assertEquals(document.getHeader("Cache-Control"), sections.getHeader("Cache-Control"), "($path, $at) cache-control 이 다르다")
        }
        // 위의 견줌이 "둘 다 없는 길"로 같아진 것이 아니다 — 맞는 요청은 200 이다
        assertEquals(200, SectionTestFakes.sections(mockMvc, PATH).status)
    }

    @Test
    fun `숨김 글은 절로도 404 이고 글을 읽지 않는다`() {
        SectionTestFakes.install(mapOf("docs/plan.md" to "# 숨김\n\n## 숨김 절\n\nHIDDEN-BODY\n"))
        val response = SectionTestFakes.sections(mockMvc, "docs/plan.md")
        assertEquals(404, response.status, response.contentAsString)
        assertFalse(response.contentAsString.contains("HIDDEN-BODY"))
        assertFalse(fakes.notes.everyReadPath().contains("docs/plan.md"), "숨김 글을 읽었다")
    }

    // ── 로그 ──────────────────────────────────────────

    @Test
    fun `절을 나누는 요청의 로그에 절의 글과 제목의 글자가 없다`() {
        val document = "# LOG-DOC-TITLE-MARK\n\n## LOG-TITLE-MARK 절\n\nLOG-BODY-MARK 본문\n\n### LOG-SUBTITLE-MARK\n\nLOG-SUBBODY-MARK\n"
        val sections = sectionsOf(document)
        assertTrue(sections.isNotEmpty())
        val leaked = logs.lines.filter { line ->
            listOf("LOG-DOC-TITLE-MARK", "LOG-TITLE-MARK", "LOG-BODY-MARK", "LOG-SUBTITLE-MARK", "LOG-SUBBODY-MARK").any { line.contains(it) }
        }
        assertTrue(leaked.isEmpty(), "로그에 절의 글자가 남았다: $leaked")
    }
}
