package xyz.junproject.backend.content.api

import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.chat.api.ChatController
import xyz.junproject.backend.chat.usecase.ChatService
import xyz.junproject.backend.content.usecase.HistoryService
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.indexing.domain.DocClassifier
import xyz.junproject.backend.shared.api.GlobalErrorHandler
import xyz.junproject.backend.shared.infra.GitRepository
import xyz.junproject.backend.shared.infra.RequestLog
import java.io.File
import java.nio.file.Path
import java.time.Duration

/**
 * 학습 콘텐츠 파일 `4-study.md` 는 어느 읽기 길로도 나가지 않는다 — 명세 "조각 2 의 계약" backend 의 몫(study-note 저장소
 * `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md`).
 * 트리 · 글 목록 · `/api/doc` · `/api/doc/sections`(없는 글과 구별되지 않는 404) · 옛 판(`at`) · 이력과 변경 목록 · 색인 대상 목록 ·
 * 채팅의 `doc_path` · `companion_doc_path`(기존 숨김 경로와 같은 422). 파일 이름으로 가린다 — 폴더 깊이 · 대소문자와 상관없이.
 * 이름이 비슷한 파일(`4-study-notes.md` · `x4-study.md` · `4-study.md` 라는 이름의 폴더 아래 글)은 가리지 않는다.
 *
 * 노트 소스는 실제 [GitRepository] 다(숨김을 거르는 자리가 거기 있다) — git 은 가짜 셸 스크립트로 바꾼다(테스트 이미지에 git 이 없어
 * 실제 git 테스트는 건너뛰어진다). 가짜 git 은 작업 트리의 파일을 보고 답한다: `ls-files` = 작업 트리의 `.md` 전부 · `show <판>:<경로>` = 그 파일 ·
 * `ls-tree` = 있으면 그 파일 · `log` = 준비한 최근 변경(경로를 주면 그 경로를 더한 커밋 하나) · `diff` = 준비한 변경 목록.
 */
class StudyContentHiddenTest {
    @TempDir lateinit var temp: Path

    companion object {
        const val TOPIC = "cs/os/01-kernel-and-user-mode"
        const val HEAD = "1234567890abcdef1234567890abcdef12345678"
        const val STUDY_SECRET = "STUDY-HINT-SECRET-4c1e"

        /** 가릴 것 — 주제 폴더 · playground 의 깊은 폴더 · 대문자 · 섞인 대소문자 · 저장소 바로 아래 */
        val HIDDEN = listOf(
            "$TOPIC/4-study.md",
            "playground/python/python-data-structures/07-bisect/4-study.md",
            "cs/os/02-system-calls/4-STUDY.md",
            "cs/net/tcp/4-Study.md",
            "4-study.md",
        )
        /** 가리지 않을 것 — 이름이 비슷한 파일 · 그 이름의 폴더 아래 글 */
        val SIMILAR = listOf(
            "$TOPIC/4-study-notes.md",
            "$TOPIC/x4-study.md",
            "cs/odd/4-study.md/1-question.md",
        )
        val PUBLIC = listOf("$TOPIC/1-question.md", "$TOPIC/2-summary.md", "$TOPIC/3-answer.md", "cs/os/02-system-calls/2-summary.md")
        const val MISSING = "$TOPIC/9-none.md"

        val COMMIT_ONLY_STUDY = "a".repeat(40)
        val COMMIT_MIXED = "b".repeat(40)
        val COMMIT_SUMMARY = "c".repeat(40)
    }

    private val repoDir by lazy { File(temp.toFile(), "repo") }
    private val recentFile by lazy { File(temp.toFile(), "recent.out") }
    private val diffFile by lazy { File(temp.toFile(), "diff.out") }
    private val requestLog = mockk<RequestLog>(relaxed = true)
    private val chatService = mockk<ChatService>(relaxed = true)
    private val json = ObjectMapper()
    private lateinit var git: GitRepository

    private fun write(path: String, text: String) {
        val file = File(repoDir, path)
        file.parentFile.mkdirs()
        file.writeText(text)
    }

    /** 가짜 git — 처음 나온 하위 명령으로 가른다. 마지막 인자가 경로(또는 `<판>:<경로>`) */
    private fun fakeGit(): String {
        val script = File(temp.toFile(), "git")
        script.writeText("""
            #!/bin/sh
            command=''
            last=''
            for argument in "${'$'}@"; do
              last="${'$'}argument"
              if [ -z "${'$'}command" ]; then
                case "${'$'}argument" in ls-files|diff|log|show|rev-parse|ls-tree) command="${'$'}argument" ;; esac
              fi
            done
            case "${'$'}command" in
              ls-files) find . -name '*.md' -type f | sed 's|^\./||' | sort ;;
              diff) cat '${diffFile.absolutePath}' ;;
              log)
                if [ "${'$'}last" = "HEAD" ]; then cat '${recentFile.absolutePath}'
                else printf '\036%s\000%s\000%s\000A\000%s\000' "$COMMIT_SUMMARY" '2026-12-08T03:00:00+09:00' 'add' "${'$'}last"; fi ;;
              rev-parse) echo $HEAD ;;
              ls-tree) if [ -f "${'$'}last" ]; then printf '100644 blob 0123456789012345678901234567890123456789\t%s\000' "${'$'}last"; fi ;;
              show)
                path="${'$'}{last#*:}"
                if [ -f "${'$'}path" ]; then cat "${'$'}path"; else echo "fatal: path '${'$'}path' does not exist in '$HEAD'"; exit 128; fi ;;
              *) exit 0 ;;
            esac
        """.trimIndent() + "\n")
        script.setExecutable(true)
        return script.absolutePath
    }

    /** 최근 변경의 git 출력 — 커밋마다 `\x1e<sha>\0<시각>\0<제목>\0` 뒤에 `<상태>\0<경로>\0`(옮김은 `<상태>\0<옛>\0<새>\0`) */
    private fun commitOutput(sha: String, title: String, vararg changes: List<String>): String =
        "\u001e$sha\u0000${"2026-12-08T03:00:00+09:00"}\u0000$title\u0000" + changes.joinToString("") { change -> change.joinToString("") { "$it\u0000" } }

    @BeforeEach
    fun prepare() {
        repoDir.mkdirs()
        PUBLIC.forEach { path -> write(path, "# public $path\n\n## 질문\n\n1. 무엇인가?\n") }
        HIDDEN.forEach { path ->
            write(path, "# ${path.substringBeforeLast("/", "")} — 학습\n\n## 절\n\n### 1. 개요\n- 읽기 전 질문: $STUDY_SECRET\n\n" +
                "## 힌트\n\n### Q1\n1. $STUDY_SECRET 힌트 1\n2. 힌트 2\n3. 힌트 3\n\n## 정답의 요소\n\n### Q1\n- 요소 1.\n- 요소 2.\n\n" +
                "## 바꾼 질문\n\n### Q1\n- 바꾼 질문 — 답: $STUDY_SECRET\n\n## 통합\n- 연결 쓰기: 잇기.\n- 퀴즈: Q1\n")
        }
        SIMILAR.forEach { path -> write(path, "# similar $path\n") }
        recentFile.writeText(
            commitOutput(COMMIT_ONLY_STUDY, "study only", listOf("A", "$TOPIC/4-study.md")) +
            commitOutput(COMMIT_MIXED, "mixed",
                listOf("M", "$TOPIC/2-summary.md"),
                listOf("A", "playground/python/python-data-structures/07-bisect/4-study.md"),
                listOf("A", "$TOPIC/4-study-notes.md"),
                listOf("R100", "$TOPIC/2-summary.md", "cs/os/02-system-calls/4-STUDY.md"),
                listOf("R100", "cs/net/tcp/4-Study.md", "cs/net/tcp/2-summary.md")) +
            commitOutput(COMMIT_SUMMARY, "summary", listOf("M", "$TOPIC/2-summary.md")))
        diffFile.writeText(
            "M\t$TOPIC/2-summary.md\nA\t$TOPIC/4-study.md\nA\tplayground/python/python-data-structures/07-bisect/4-study.md\n" +
            "A\t$TOPIC/4-study-notes.md\nA\t$TOPIC/x4-study.md\nR100\t$TOPIC/old.md\tcs/os/02-system-calls/4-STUDY.md\nD\tcs/net/tcp/4-Study.md\n")
        git = GitRepository(repoDir, fakeGit(), requestTimeout = Duration.ofSeconds(10), syncTimeout = Duration.ofSeconds(30))
    }

    private val contentMvc by lazy {
        MockMvcBuilders.standaloneSetup(ContentController(git, TreeService(git, requestLog), requestLog))
            .setControllerAdvice(GlobalErrorHandler(requestLog)).build()
    }
    private val historyMvc by lazy {
        MockMvcBuilders.standaloneSetup(HistoryController(HistoryService(git, requestLog), requestLog))
            .setControllerAdvice(GlobalErrorHandler(requestLog)).build()
    }
    /** 주인 표시 — 열쇠 [ownerSecret] 로 1764000000000 에 만든 값(OwnerMarkTest 의 벡터 · HiddenDocumentPathTest 와 같다) */
    private val ownerSecret = "0123456789abcdef0123456789abcdef"
    private val ownerMarkValue = "ow1.1764000000000.SsdDQjHHXxd2qHi5SeD58PoS0zumVJNEKlcZgUAgM54"
    private val chatMvc by lazy {
        val judge = xyz.junproject.backend.owner.usecase.OwnerJudge(
            ownerSecret, java.time.Clock.fixed(java.time.Instant.ofEpochMilli(1_764_000_000_000L).plusSeconds(60), java.time.ZoneOffset.UTC), requestLog)
        MockMvcBuilders.standaloneSetup(ChatController(chatService, requestLog, ObjectMapper(), judge)).build()
    }

    // ── 읽기 ────────────────────────────────────────────

    @Suppress("UNCHECKED_CAST")
    private fun bodyOf(response: MockHttpServletResponse): Map<String, Any?> =
        json.readValue(response.getContentAsString(Charsets.UTF_8), Map::class.java) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun errorCodeOf(response: MockHttpServletResponse): Any? = (bodyOf(response)["error"] as Map<String, Any?>?)?.get("code")

    @Suppress("UNCHECKED_CAST")
    private fun dataOf(response: MockHttpServletResponse): Map<String, Any?> {
        assertEquals(200, response.status, response.getContentAsString(Charsets.UTF_8))
        return bodyOf(response)["data"] as Map<String, Any?>
    }

    /** 트리의 모든 폴더의 docs 의 경로 */
    @Suppress("UNCHECKED_CAST")
    private fun treePaths(node: Map<String, Any?>): List<String> =
        (node["docs"] as List<Map<String, Any?>>).map { it["path"] as String } +
            (node["children"] as List<Map<String, Any?>>).flatMap { child -> treePaths(child) }

    private fun assertNoSecret(response: MockHttpServletResponse, what: String) =
        assertFalse(response.getContentAsString(Charsets.UTF_8).contains(STUDY_SECRET), "$what: 학습 콘텐츠의 글이 응답에 있다")

    /** 가릴 것은 하나도 없고, 비슷한 것 · 공개 글은 모두 있다 */
    private fun assertHiddenOnly(paths: Collection<String>, what: String, expectedVisible: Collection<String> = SIMILAR + PUBLIC) {
        HIDDEN.forEach { hidden -> assertFalse(hidden in paths, "$what 에 $hidden 이 있다: $paths") }
        expectedVisible.forEach { visible -> assertTrue(visible in paths, "$what 에 $visible 이 없다(이름이 비슷한 글까지 가렸다): $paths") }
    }

    private fun document(endpoint: String, path: String, at: String? = null): MockHttpServletResponse =
        contentMvc.perform(get(endpoint).param("path", path).apply { if (at != null) param("at", at) }).andReturn().response

    // ── 트리 · 글 목록 ──────────────────────────────────

    @Test
    fun `트리의 docs 에 4-study 가 없고 이름이 비슷한 글은 있다`() {
        @Suppress("UNCHECKED_CAST")
        val tree = dataOf(contentMvc.perform(get("/api/tree")).andReturn().response)["tree"] as Map<String, Any?>
        assertHiddenOnly(treePaths(tree), "트리")
    }

    @Test
    fun `글 목록에 4-study 가 없고 이름이 비슷한 글은 있다`() {
        @Suppress("UNCHECKED_CAST")
        val docs = dataOf(contentMvc.perform(get("/api/docs")).andReturn().response)["docs"] as List<Map<String, Any?>>
        assertHiddenOnly(docs.map { it["path"] as String }, "글 목록")
    }

    // ── 글 · 절 ─────────────────────────────────────────

    private fun assertSameAsMissing(endpoint: String, at: String?) {
        val missing = document(endpoint, MISSING, at)
        assertEquals(404, missing.status, "준비: 없는 글이 404 가 아니다 — ${missing.contentAsString}")
        HIDDEN.forEach { hidden ->
            val response = document(endpoint, hidden, at)
            val what = "$endpoint path=$hidden at=$at"
            assertEquals(missing.status, response.status, "$what: 없는 글과 상태가 다르다 — ${response.getContentAsString(Charsets.UTF_8)}")
            assertEquals(errorCodeOf(missing), errorCodeOf(response), "$what: 없는 글과 오류 코드가 다르다")
            assertNoSecret(response, what)
        }
        (SIMILAR + PUBLIC).forEach { visible ->
            assertEquals(200, document(endpoint, visible, at).status, "$endpoint path=$visible at=$at: 이름이 비슷한 글까지 가렸다")
        }
    }

    @Test
    fun `글 읽기는 4-study 를 없는 글과 같은 상태와 같은 오류 코드로 답한다`() = assertSameAsMissing("/api/doc", at = null)

    @Test
    fun `절 읽기도 4-study 를 없는 글과 같은 상태와 같은 오류 코드로 답한다`() = assertSameAsMissing("/api/doc/sections", at = null)

    @Test
    fun `옛 판을 주어도 글 읽기는 4-study 를 없는 글과 같게 답한다`() = assertSameAsMissing("/api/doc", at = HEAD)

    @Test
    fun `옛 판을 주어도 절 읽기는 4-study 를 없는 글과 같게 답한다`() = assertSameAsMissing("/api/doc/sections", at = HEAD)

    // ── 이력 · 변경 목록 ────────────────────────────────

    @Test
    fun `글 하나의 이력은 4-study 를 없는 글과 같은 상태와 같은 오류 코드로 답한다`() {
        val missing = historyMvc.perform(get("/api/history/doc").param("path", MISSING)).andReturn().response
        assertEquals(404, missing.status, "준비: 없는 글의 이력이 404 가 아니다 — ${missing.contentAsString}")
        HIDDEN.forEach { hidden ->
            val response = historyMvc.perform(get("/api/history/doc").param("path", hidden)).andReturn().response
            assertEquals(missing.status, response.status, "이력 path=$hidden: ${response.getContentAsString(Charsets.UTF_8)}")
            assertEquals(errorCodeOf(missing), errorCodeOf(response), "이력 path=$hidden: 오류 코드")
        }
        SIMILAR.forEach { visible ->
            assertEquals(200, historyMvc.perform(get("/api/history/doc").param("path", visible)).andReturn().response.status,
                "이력 path=$visible: 이름이 비슷한 글까지 가렸다")
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `최근 변경에 4-study 가 없고 4-study 만 바꾼 커밋은 싣지 않는다`() {
        val commits = dataOf(historyMvc.perform(get("/api/history/recent")).andReturn().response)["commits"] as List<Map<String, Any?>>
        assertEquals(listOf(COMMIT_MIXED, COMMIT_SUMMARY), commits.map { it["sha"] }, "4-study 만 바꾼 커밋을 실었다: $commits")
        val docs = commits.flatMap { it["docs"] as List<Map<String, Any?>> }
        val paths = docs.flatMap { listOfNotNull(it["path"] as String?, it["from"] as String?) }
        HIDDEN.forEach { hidden -> assertFalse(hidden in paths, "최근 변경에 $hidden 이 있다: $docs") }
        assertTrue("$TOPIC/4-study-notes.md" in paths, "이름이 비슷한 글까지 가렸다: $docs")
        // 숨김 경계를 넘는 옮김은 공개 쪽만 — 정리 글이 4-STUDY 로 옮겨지면 정리 글이 지워짐 · 4-Study 가 정리 글로 옮겨지면 정리 글이 더해짐
        val mixed = commits.first()["docs"] as List<Map<String, Any?>>
        assertTrue(mixed.any { it["path"] == "$TOPIC/2-summary.md" && it["kind"] == "deleted" }, "$mixed")
        assertTrue(mixed.any { it["path"] == "cs/net/tcp/2-summary.md" && it["kind"] == "added" && it["from"] == null }, "$mixed")
    }

    // ── 색인 대상 목록(색인 · 검색 · 자동완성의 입력) ───────

    @Test
    fun `색인 대상의 전체 목록에 4-study 가 없고 이름이 비슷한 글은 있다`() {
        assertHiddenOnly(git.allMarkdown(), "전체 목록")
    }

    @Test
    // 변천사 갱신 task 02 의 계약 backend 4(study-note 저장소 `docs/cross-cutting/plans/2026-12-10/history-update/requirement-spec.md`)가 바꾼 줄 —
    // 전에는 "4-study 의 변경은 목록에 없다". 이제 숨김 경로의 변경은 버리지 않고 지움('D')으로 넘긴다(색인에 남은 글을 지우려고)
    fun `색인 대상의 변경 목록에서 4-study 의 변경은 상태와 상관없이 지움이다`() {
        val changes = git.changedMarkdown("0".repeat(40), HEAD)
        val changedStudy = listOf("$TOPIC/4-study.md", "playground/python/python-data-structures/07-bisect/4-study.md",
            "cs/os/02-system-calls/4-STUDY.md", "cs/net/tcp/4-Study.md")
        changedStudy.forEach { study -> assertTrue(('D' to study) in changes, "$study 의 변경이 지움으로 목록에 없다: $changes") }
        assertTrue(changes.none { (state, path) -> path in HIDDEN && state != 'D' }, "4-study 가 지움이 아닌 상태로 목록에 있다(색인이 다시 넣는다): $changes")
        assertFalse(changes.any { it.second == "4-study.md" }, "바뀌지 않은 4-study 가 목록에 있다: $changes")
        assertTrue(('M' to "$TOPIC/2-summary.md") in changes, "$changes")
        assertTrue(('A' to "$TOPIC/4-study-notes.md") in changes, "이름이 비슷한 글까지 가렸다: $changes")
        assertTrue(('A' to "$TOPIC/x4-study.md") in changes, "이름이 비슷한 글까지 가렸다: $changes")
        assertTrue(('D' to "$TOPIC/old.md") in changes, "옮김의 옛 공개 경로(지워짐)를 잃었다: $changes")
    }

    // ── 채팅 ────────────────────────────────────────────

    private fun chatBody(docPath: String, companionDocPath: String? = null): String =
        json.writeValueAsString(buildMap {
            put("doc_path", docPath); put("question", "이 글의 힌트를 알려 줘")
            if (companionDocPath != null) put("companion_doc_path", companionDocPath)
        })

    private fun chat(body: String): MockHttpServletResponse =
        chatMvc.perform(post("/api/chat").contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().response

    private fun escalate(body: String): MockHttpServletResponse =
        chatMvc.perform(post("/api/chat/escalate").contentType(MediaType.APPLICATION_JSON).content(body)
            .cookie(jakarta.servlet.http.Cookie(xyz.junproject.backend.owner.api.OwnerCookie.NAME, ownerMarkValue))).andReturn().response

    private fun chatHistory(docPath: String): MockHttpServletResponse =
        chatMvc.perform(get("/api/chat/history").param("doc_path", docPath)).andReturn().response

    private fun assertSameRejection(expected: MockHttpServletResponse, actual: MockHttpServletResponse, what: String) {
        assertEquals(422, expected.status, "준비: 숨김 폴더의 글이 422 가 아니다 — ${expected.contentAsString}")
        assertEquals(expected.status, actual.status, "$what: 기존 숨김 경로와 상태가 다르다 — ${actual.getContentAsString(Charsets.UTF_8)}")
        assertEquals(errorCodeOf(expected), errorCodeOf(actual), "$what: 기존 숨김 경로와 오류 코드가 다르다")
    }

    @Test
    fun `채팅의 doc_path 로 4-study 를 주면 기존 숨김 경로와 같게 거절하고 채팅 서비스를 부르지 않는다`() {
        val hiddenFolder = "docs/secret.md"
        HIDDEN.forEach { hidden ->
            assertSameRejection(chat(chatBody(hiddenFolder)), chat(chatBody(hidden)), "/api/chat doc_path=$hidden")
            assertSameRejection(escalate(chatBody(hiddenFolder)), escalate(chatBody(hidden)), "/api/chat/escalate doc_path=$hidden")
            assertSameRejection(chatHistory(hiddenFolder), chatHistory(hidden), "/api/chat/history doc_path=$hidden")
        }
        verify(exactly = 0) { chatService.chat(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { chatService.escalateAnswer(any(), any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { chatService.history(any(), any()) }
    }

    @Test
    fun `채팅의 companion_doc_path 로 4-study 를 주면 기존 숨김 경로와 같게 거절한다`() {
        val summary = "$TOPIC/2-summary.md"
        HIDDEN.forEach { hidden ->
            assertSameRejection(chat(chatBody(summary, "docs/secret.md")), chat(chatBody(summary, hidden)), "/api/chat companion_doc_path=$hidden")
            assertSameRejection(escalate(chatBody(summary, "docs/secret.md")), escalate(chatBody(summary, hidden)),
                "/api/chat/escalate companion_doc_path=$hidden")
        }
        verify(exactly = 0) { chatService.chat(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { chatService.escalateAnswer(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `채팅은 이름이 비슷한 글을 거절하지 않는다`() {
        SIMILAR.forEach { visible ->
            assertNotEquals(422, chatHistory(visible).status, "/api/chat/history doc_path=$visible: 이름이 비슷한 글까지 거절했다")
            assertNotEquals(422, chat(chatBody("$TOPIC/2-summary.md", visible)).status, "/api/chat companion_doc_path=$visible: 거절했다")
        }
    }

    // ── 분류 ────────────────────────────────────────────

    @Test
    fun `DocClassifier 는 4-study 를 study 로 분류하고 이름이 비슷한 파일은 그렇게 분류하지 않는다`() {
        assertEquals("study", DocClassifier.classify("$TOPIC/4-study.md").docKind)
        assertEquals("study", DocClassifier.classify("playground/python/python-data-structures/07-bisect/4-study.md").docKind)
        SIMILAR.forEach { path -> assertNotEquals("study", DocClassifier.classify(path).docKind, path) }
        assertEquals("summary", DocClassifier.classify("$TOPIC/2-summary.md").docKind)
    }
}
