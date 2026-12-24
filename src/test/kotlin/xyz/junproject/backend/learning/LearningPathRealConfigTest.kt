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
        val PLAYGROUND_AREAS = listOf("animation", "cse")

        /** 언어 묶음의 차례 — 묶음 id → 경로 id 와 이름. 문법과 훈련이 함께 있는 다섯 언어는 경로 둘(글이 아직 없는 config-formats 는 묶음째 빠진다) */
        val LANGUAGE_GROUPS: Map<String, List<Pair<String, String>>> = linkedMapOf(
            "lang-shell" to listOf("languages/shell" to "셸 문법"),
            "lang-c" to listOf("languages/c" to "C 문법"),
            "lang-java" to listOf("languages/java" to "Java 문법", "playground/java" to "Java 훈련"),
            "lang-kotlin" to listOf("languages/kotlin" to "Kotlin 문법"),
            "lang-go" to listOf("languages/go" to "Go 문법"),
            "lang-rust" to listOf("languages/rust" to "Rust 문법", "playground/rust" to "Rust 훈련"),
            "lang-python" to listOf("languages/python" to "Python 문법", "playground/python" to "Python 훈련"),
            "lang-sql" to listOf("languages/sql" to "SQL 문법"),
            "lang-html" to listOf("languages/html" to "HTML 문법"),
            "lang-css" to listOf("languages/css" to "CSS 문법", "playground/css" to "CSS 훈련"),
            "lang-js" to listOf("languages/js" to "JavaScript 문법", "playground/javascript" to "JavaScript 훈련"),
            "lang-ts" to listOf("languages/ts" to "TypeScript 문법"),
            "lang-web-api" to listOf("languages/web-api" to "Web API 문법"),
            "lang-cpp" to listOf("languages/cpp" to "C++ 문법"),
            "lang-csharp" to listOf("languages/csharp" to "C# 문법"),
        )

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

        /**
         * cs/data-structure 의 읽는 차례 — 커리큘럼(`cs/data-structure/curriculum.md`)의 번호 차례(설계 `2026-12-23/learning-path-config/design.md` ③-1 의 목록).
         * 번호가 겹치는 폴더(01 · 02 · 19 · 25 · 26 · 29)가 있어 이름순과 다르다
         */
        val DATA_STRUCTURE_ORDER = listOf(
            "01-data-structures-basics", "02-adt-and-cost-contracts", "01-dynamic-array", "02-linked-list", "03-stack", "04-queue-deque",
            "05-hashmap", "29-open-addressing", "06-binary-search-tree", "07-heap", "08-graph", "09-trie", "20-radix-trie", "10-lru-cache",
            "14-union-find", "15-b-tree", "16-red-black-tree", "24-lsm-tree", "19-lsm-merge-model", "11-bloom-filter", "19-probabilistic-counting",
            "12-skip-list", "31-consistent-hashing", "32-inverted-index", "25-ring-buffer", "26-timer-structures", "27-merkle-tree",
            "29-concurrent-data-structures", "33-filesystem", "35-allocator", "34-dependency-resolver", "13-segment-tree", "17-fenwick-tree",
            "18-bitset", "21-suffix-array", "22-sparse-table", "23-splay-tree", "25-spatial-index", "26-persistent", "28-rope", "30-interval-tree",
            "43-ds-symptom-index", "44-ds-incidents",
        )

        /** cs/data-structure 의 번호 없는 폴더(같은 주제의 폴더가 둘) — 차례에 적지 않아 적힌 주제 뒤(맨 끝)에 선다 */
        const val DATA_STRUCTURE_UNLISTED = "lsm-merge-model"

        /** cs/algorithm 의 읽는 차례 — 커리큘럼(`cs/algorithm/curriculum.md`)의 번호 차례(설계 ③-1 의 목록) */
        val ALGORITHM_ORDER = listOf(
            "01-algorithm-basics", "02-asymptotic-analysis", "03-recursion", "06-binary-search", "01-elementary-sort", "02-merge-sort",
            "03-quick-sort", "04-heap-sort", "09-sorting-in-practice", "05-non-comparison-sort", "11-external-sort-and-k-way-merge",
            "12-hash-functions", "10-prefix-sum", "08-two-pointers", "09-sliding-window", "07-parametric-search", "11-bfs", "12-dfs", "14-dijkstra",
            "15-bellman-floyd", "18-scc", "17-mst", "23-greedy", "24-divide-conquer", "21-dp-basics", "22-dp-advanced", "13-backtracking",
            "25-string-matching", "27-string-hashing", "26-aho-corasick", "28-number-theory", "29-bit-manipulation",
            "33-lossless-compression-lz77-huffman", "34-modern-codecs-lz4-zstd-brotli", "16-euler-path", "19-network-flow", "20-a-star",
            "30-sweeping", "39-randomized-algorithms", "40-complexity-p-np", "41-computability-and-halting", "42-alg-symptom-index", "43-alg-incidents",
        )

        /** cs/web-platform 의 마감 둘(증상 색인 · 실사건) — 본문 주제 25 ~ 27 보다 뒤 */
        val WEB_PLATFORM_CLOSING = listOf("23-web-symptom-index", "24-web-incidents")

        /** cs/web-platform 의 읽는 차례 — 번호 차례, 단 마감 둘(23 · 24)은 맨 뒤: 01 ~ 22 → 25 ~ 27 → 23 · 24 */
        val WEB_PLATFORM_ORDER = listOf(
            "01-browser-architecture", "02-rendering-pipeline", "03-event-loop", "04-dom-and-event-model", "05-fetch-from-browser",
            "06-browser-storage", "07-service-workers-and-offline", "08-web-performance-vitals", "09-js-modules-and-bundling",
            "10-rendering-strategies", "11-accessibility-basics", "12-internationalization-and-localization", "13-critical-path-and-resource-loading",
            "14-image-optimization", "15-web-font-loading", "16-long-tasks-and-web-workers", "17-list-virtualization", "18-ui-rerender-and-memoization",
            "19-hydration-cost-and-partial-hydration", "20-performance-budgets-and-regression-gates", "21-component-and-state-patterns",
            "22-islands-and-micro-frontends",
            "25-stacking-context-and-containing-block", "26-portals-and-two-trees", "27-modal-dialog-behavior",
        ) + WEB_PLATFORM_CLOSING

        /** 차례를 전부 적는 cs 영역 셋 — 경로 id → 글 저장소의 실제 주제 폴더(차례대로 · 적지 않는 폴더는 맨 끝) */
        val THREE_AREA_TOPICS: Map<String, List<String>> = linkedMapOf(
            "cs/data-structure" to DATA_STRUCTURE_ORDER + DATA_STRUCTURE_UNLISTED,
            "cs/algorithm" to ALGORITHM_ORDER,
            "cs/web-platform" to WEB_PLATFORM_ORDER,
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
        LANGUAGE_GROUPS.values.flatten().map { it.first }.filter { it.startsWith("languages/") }.forEach { pathId ->
            put("$pathId/syntax/01-x/1-question.md", QUESTIONS)
            put("$pathId/syntax/01-x/3-answer.md", ANSWERS)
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
    fun `실제 설정의 playground 묶음은 Playground 이고 병행이며 언어가 아닌 갈래 둘을 차례대로 둔다`() {
        val mvc = mockMvc()
        val groups = groupsOf(data(mvc.perform(MockMvcRequestBuilders.get("/api/learning/paths")).andReturn().response))
        val playground = groups.filter { it["section"] == "playground" }
        assertEquals(1, playground.size, groups.toString())
        assertEquals("Playground", playground.single()["title"])
        assertEquals(true, playground.single()["parallel"])
        assertEquals(PLAYGROUND_AREAS.map { "playground/$it" }, pathIdsOf(playground.single()))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `실제 설정의 언어 묶음은 언어마다 하나이고 병행이며 문법과 훈련을 차례대로 둔다`() {
        val groups = groupsOf(data(mockMvc().perform(MockMvcRequestBuilders.get("/api/learning/paths")).andReturn().response))
        val languages = groups.filter { it["section"] == "languages" }
        assertEquals(LANGUAGE_GROUPS.toList(), languages.map { group ->
            group["id"] to (group["paths"] as List<Map<String, Any?>>).map { it["id"] to it["name"] }
        })
        assertTrue(languages.all { it["parallel"] == true }, languages.toString())
        assertEquals(listOf("languages", "history", "playground"), groups.map { it["section"] }.distinct(), "갈래의 차례")
    }

    @Test
    fun `글이 아직 없는 언어는 묶음째 빠지고 경고가 남는다`() {
        val groups = groupsOf(data(mockMvc().perform(MockMvcRequestBuilders.get("/api/learning/paths")).andReturn().response))
        assertTrue(groups.none { it["id"] == "lang-config-formats" }, groups.toString())
        assertTrue(logs.lines.any { it.startsWith("WARN") && it.contains("left out") && it.contains("languages/config-formats") }, logs.lines.toString())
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
    fun `실제 설정의 cs 묶음은 section 이 cs 이고 다른 뿌리의 경로는 cs 묶음에 섞이지 않는다`() {
        notes.head = sha
        put("cs/os/01-process/1-question.md", QUESTIONS)
        put("cs/os/01-process/3-answer.md", ANSWERS)
        val groups = groupsOf(data(mockMvc().perform(MockMvcRequestBuilders.get("/api/learning/paths")).andReturn().response))
        groups.forEach { group ->
            val section = group["section"]
            assertTrue(section in setOf("cs", "languages", "history", "playground"), group.toString())
            // 언어 묶음만 뿌리가 둘이다(문법 languages · 훈련 playground)
            val roots = if (section == "languages") setOf("languages", "playground") else setOf(section)
            assertTrue(pathIdsOf(group).all { (it as String).substringBefore("/") in roots }, group.toString())
        }
        assertTrue(groups.any { it["section"] == "cs" && "cs/os" in pathIdsOf(it) }, groups.toString())
    }

    // ── 차례를 전부 적은 cs 영역 셋(학습 경로 설정 LPC-2) ───────────────

    /** 세 영역의 주제를 글 저장소의 실제 폴더 이름으로 꾸민 트리에 둔다(트리의 폴더는 이름순) */
    private fun putThreeAreas() {
        THREE_AREA_TOPICS.forEach { (pathId, folders) ->
            folders.forEach { folder ->
                put("$pathId/$folder/1-question.md", QUESTIONS)
                put("$pathId/$folder/3-answer.md", ANSWERS)
            }
        }
    }

    /** 그 경로에 대한 "차례의 이름이 트리에 없다" WARN — 차례에 오타가 있으면 그 이름이 여기에 실린다 */
    private fun orderWarningsAbout(pathId: String) =
        logs.lines.filter { it.startsWith("WARN") && it.contains("order names missing") && it.contains("$pathId/") }

    @Test
    fun `실제 설정의 data-structure 차례는 커리큘럼의 번호 차례다`() {
        putThreeAreas()
        val names = names(data(mockMvc().path("cs/data-structure")))
        assertEquals(DATA_STRUCTURE_ORDER + DATA_STRUCTURE_UNLISTED, names)
        assertEquals(emptyList<String>(), orderWarningsAbout("cs/data-structure"))
    }

    @Test
    fun `실제 설정의 algorithm 차례는 커리큘럼의 번호 차례다`() {
        putThreeAreas()
        val names = names(data(mockMvc().path("cs/algorithm")))
        assertEquals(ALGORITHM_ORDER, names)
        assertEquals(emptyList<String>(), orderWarningsAbout("cs/algorithm"))
    }

    @Test
    fun `실제 설정의 web-platform 의 마감 둘은 맨 뒤다`() {
        putThreeAreas()
        val names = names(data(mockMvc().path("cs/web-platform")))
        assertEquals(WEB_PLATFORM_CLOSING, names.takeLast(2), names.toString())
        assertEquals(WEB_PLATFORM_ORDER, names)
        assertEquals(emptyList<String>(), orderWarningsAbout("cs/web-platform"))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `실제 설정의 세 영역의 orders 에 두 번 적힌 이름이 없다`() {
        val config = javaClass.classLoader.getResourceAsStream(LearningPlan.RESOURCE)!!.use { json.readValue(it, Map::class.java) }
        val orders = (config["orders"] as List<Map<String, Any?>>?).orEmpty()
        THREE_AREA_TOPICS.keys.forEach { pathId ->
            val entries = orders.filter { it["path"] == pathId }
            assertEquals(1, entries.size, "$pathId 의 orders 는 하나여야 한다: ${orders.map { it["path"] }}")
            val topics = entries.single()["topics"] as List<String>
            val repeated = topics.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
            assertEquals(emptySet<String>(), repeated, "$pathId 의 orders 에 두 번 적힌 이름")
        }
    }
}
