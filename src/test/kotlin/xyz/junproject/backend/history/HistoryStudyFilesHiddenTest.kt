package xyz.junproject.backend.history

import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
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
import xyz.junproject.backend.history.HistoryContent.BIRTH
import xyz.junproject.backend.history.HistoryContent.QUESTION_SECRET
import xyz.junproject.backend.history.HistoryContent.SECRETS
import xyz.junproject.backend.shared.infra.RequestLog
import java.nio.file.Path

/**
 * 변천사 편의 질문 · 정답 글은 글 읽기 길로 나가지 않는다 — 명세 「task 02 의 계약 (확정)」 backend 3 · 8 과 2절 3행
 * ("읽는 화면 · 트리 · 검색은 지금과 같다 · 질문 · 정답 · 학습 글이 읽는 화면이나 검색으로 새지 않는다").
 * 숨김 = 첫 마디가 `history` 이고 파일 이름(마지막 조각)이 `1-question.md` · `3-answer.md`(대소문자 무시) — `4-study.md` 와 같은 한 판정.
 * 출구: 트리 · 글 목록 · `/api/doc` · `/api/doc/sections`(`at=` 옛 판 포함 — 없는 글과 같은 상태 · 같은 오류 코드) · 글 하나의 이력 · 최근 변경 ·
 * 색인 대상의 전체 목록 · 채팅의 `doc_path` · `companion_doc_path` · 채팅 기록(기존 숨김 경로와 같은 422).
 * 가리지 않는 것: `cs` · `playground` 의 질문 · 정답 글(지금처럼 보인다) · 이름이 비슷한 글 · 그 이름의 폴더 아래 글 · 편의 `post.md`.
 * 퀴즈 · 단계 학습은 숨긴 글을 판에서 그대로 읽는다.
 * 노트 소스는 실제 [xyz.junproject.backend.shared.infra.GitRepository](가짜 git 셸 — [HistoryGitBed]).
 */
class HistoryStudyFilesHiddenTest {
    @TempDir lateinit var temp: Path

    companion object {
        /** 가릴 것 — 편의 질문 · 정답(학습 콘텐츠는 기존 규칙) · 대문자 · 섞인 대소문자 · history 바로 아래 */
        val HIDDEN = listOf(
            "$BIRTH/1-question.md",
            "$BIRTH/3-answer.md",
            "$BIRTH/4-study.md",
            "history/java/jdk-1.0/1-QUESTION.md",
            "history/web/era/01-a/3-Answer.md",
            "history/1-question.md",
        )
        /** 가리지 않을 것 — cs · playground 의 질문 · 정답 · 편의 정리 글 · 이름이 비슷한 파일 · 그 이름의 폴더 아래 글 · 저장소 바로 아래 */
        val VISIBLE = listOf(
            "$BIRTH/post.md",
            "cs/os/01-process/1-question.md",
            "cs/os/01-process/3-answer.md",
            "cs/os/01-process/2-summary.md",
            "playground/cse/05-number-theory/1-question.md",
            "$BIRTH/1-question-notes.md",
            "$BIRTH/x3-answer.md",
            "history/odd/3-answer.md/post.md",
            "1-question.md",
            "history/README.md",
        )
        const val MISSING = "$BIRTH/9-none.md"

        val COMMIT_ONLY_HIDDEN = "a".repeat(40)
        val COMMIT_MIXED = "b".repeat(40)
        val COMMIT_POST = "c".repeat(40)
    }

    private lateinit var bed: HistoryGitBed
    private val chatService = mockk<ChatService>(relaxed = true)
    private val requestLog = mockk<RequestLog>(relaxed = true)
    private val json = ObjectMapper()

    /** 최근 변경의 git 출력 — 커밋마다 `\x1e<sha>\0<시각>\0<제목>\0` 뒤에 `<상태>\0<경로>\0`(옮김은 `<상태>\0<옛>\0<새>\0`) */
    private fun commitOutput(sha: String, title: String, vararg changes: List<String>): String =
        "\u001e$sha\u0000${"2026-12-10T09:00:00+09:00"}\u0000$title\u0000" + changes.joinToString("") { change -> change.joinToString("") { "$it\u0000" } }

    @BeforeEach
    fun prepare() {
        val files = linkedMapOf<String, String>()
        HIDDEN.forEach { path -> files[path] = "# 숨길 글 $path\n\n## 질문\n\n1. ${SECRETS.joinToString(" ")} 무엇인가?\n" }
        VISIBLE.forEach { path -> files[path] = "# 보일 글 $path\n\n## 질문\n\n1. 무엇인가?\n" }
        // 퀴즈 · 단계 학습이 읽을 편 하나(위의 숨길 글을 편의 꼴로 덮어쓴다)
        files.putAll(HistoryContent.episode(BIRTH))
        bed = HistoryGitBed(temp.toFile(), files)
        bed.recentFile.writeText(
            commitOutput(COMMIT_ONLY_HIDDEN, "history questions only", listOf("A", "$BIRTH/1-question.md"), listOf("A", "$BIRTH/3-answer.md")) +
            commitOutput(COMMIT_MIXED, "mixed",
                listOf("M", "$BIRTH/post.md"),
                listOf("A", "history/web/era/01-a/3-Answer.md"),
                listOf("A", "cs/os/01-process/1-question.md"),
                listOf("A", "$BIRTH/1-question-notes.md"),
                listOf("R100", "$BIRTH/old-notes.md", "$BIRTH/1-question.md"),
                listOf("R100", "history/java/jdk-1.0/1-QUESTION.md", "history/java/jdk-1.0/post.md")) +
            commitOutput(COMMIT_POST, "post", listOf("M", "$BIRTH/post.md")))
    }

    @AfterEach
    fun close() = bed.close()

    @Suppress("UNCHECKED_CAST")
    private fun bodyOf(response: MockHttpServletResponse): Map<String, Any?> =
        json.readValue(response.getContentAsString(Charsets.UTF_8), Map::class.java) as Map<String, Any?>

    private fun errorCodeOf(response: MockHttpServletResponse): Any? = bed.errorCode(response)

    private fun assertNoSecret(response: MockHttpServletResponse, what: String) =
        SECRETS.forEach { secret -> assertFalse(bed.text(response).contains(secret), "$what: 숨길 글의 $secret 이 응답에 있다") }

    /** 가릴 것은 하나도 없고, 보일 것은 모두 있다 */
    private fun assertHiddenOnly(paths: Collection<String>, what: String, expectedVisible: Collection<String> = VISIBLE) {
        HIDDEN.forEach { hidden -> assertFalse(hidden in paths, "$what 에 $hidden 이 있다: $paths") }
        expectedVisible.forEach { visible -> assertTrue(visible in paths, "$what 에 $visible 이 없다(가리지 않을 글까지 가렸다): $paths") }
    }

    private fun document(endpoint: String, path: String, at: String? = null): MockHttpServletResponse =
        bed.perform(get(endpoint).param("path", path).apply { if (at != null) param("at", at) })

    // ── 트리 · 글 목록 · 색인 대상 ──────────────────────

    @Test
    fun `트리의 docs 에 변천사 편의 질문 정답 글이 없고 cs 의 질문 정답과 편의 post 는 있다`() {
        assertHiddenOnly(bed.treePaths(bed.tree()), "트리")
        // 편의 폴더는 post.md 하나만 가진 주제 — 학습 콘텐츠가 없을 때와 같은 꼴
        @Suppress("UNCHECKED_CAST")
        val episode = bed.treeNode(bed.tree(), BIRTH) ?: fail("트리에 $BIRTH 이 없다")
        @Suppress("UNCHECKED_CAST")
        assertEquals(listOf("$BIRTH/post.md", "$BIRTH/1-question-notes.md", "$BIRTH/x3-answer.md").sorted(),
            (episode["docs"] as List<Map<String, Any?>>).map { it["path"] as String }.sorted(), "편의 폴더의 글")
    }

    @Test
    fun `글 목록에 변천사 편의 질문 정답 글이 없다`() {
        @Suppress("UNCHECKED_CAST")
        val docs = bed.data(bed.get("/api/docs"))["docs"] as List<Map<String, Any?>>
        assertHiddenOnly(docs.map { it["path"] as String }, "글 목록")
    }

    @Test
    fun `색인 대상의 전체 목록에 변천사 편의 질문 정답 글이 없다`() {
        assertHiddenOnly(bed.git.allMarkdown(), "색인 대상의 전체 목록")
    }

    // ── 글 · 절 (지금 판 · 옛 판) ───────────────────────

    private fun assertSameAsMissing(endpoint: String, at: String?) {
        val missing = document(endpoint, MISSING, at)
        assertEquals(404, missing.status, "준비: 없는 글이 404 가 아니다 — ${bed.text(missing)}")
        HIDDEN.forEach { hidden ->
            val response = document(endpoint, hidden, at)
            val what = "$endpoint path=$hidden at=$at"
            assertEquals(missing.status, response.status, "$what: 없는 글과 상태가 다르다 — ${bed.text(response)}")
            assertEquals(errorCodeOf(missing), errorCodeOf(response), "$what: 없는 글과 오류 코드가 다르다")
            assertNoSecret(response, what)
        }
        VISIBLE.forEach { visible ->
            assertEquals(200, document(endpoint, visible, at).status, "$endpoint path=$visible at=$at: 가리지 않을 글까지 가렸다")
        }
    }

    @Test
    fun `글 읽기는 변천사 편의 질문 정답 글을 없는 글과 같은 상태와 같은 오류 코드로 답한다`() = assertSameAsMissing("/api/doc", at = null)

    @Test
    fun `절 읽기도 변천사 편의 질문 정답 글을 없는 글과 같게 답한다`() = assertSameAsMissing("/api/doc/sections", at = null)

    @Test
    fun `옛 판 at 을 주어도 글 읽기는 변천사 편의 질문 정답 글을 열지 않는다`() = assertSameAsMissing("/api/doc", at = HistoryGitBed.HEAD)

    @Test
    fun `옛 판 at 을 주어도 절 읽기는 변천사 편의 질문 정답 글을 열지 않는다`() = assertSameAsMissing("/api/doc/sections", at = HistoryGitBed.HEAD)

    // ── 이력 · 최근 변경 ────────────────────────────────

    @Test
    fun `글 하나의 이력은 변천사 편의 질문 정답 글을 없는 글과 같게 답한다`() {
        val missing = bed.perform(get("/api/history/doc").param("path", MISSING))
        assertEquals(404, missing.status, "준비: 없는 글의 이력이 404 가 아니다 — ${bed.text(missing)}")
        HIDDEN.forEach { hidden ->
            val response = bed.perform(get("/api/history/doc").param("path", hidden))
            assertEquals(missing.status, response.status, "이력 path=$hidden: ${bed.text(response)}")
            assertEquals(errorCodeOf(missing), errorCodeOf(response), "이력 path=$hidden: 오류 코드")
        }
        listOf("$BIRTH/post.md", "cs/os/01-process/1-question.md", "$BIRTH/1-question-notes.md").forEach { visible ->
            assertEquals(200, bed.perform(get("/api/history/doc").param("path", visible)).status, "이력 path=$visible: 가리지 않을 글까지 가렸다")
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `최근 변경에 변천사 편의 질문 정답 글이 없고 그것만 바꾼 커밋은 싣지 않는다`() {
        val commits = bed.data(bed.get("/api/history/recent"))["commits"] as List<Map<String, Any?>>
        assertEquals(listOf(COMMIT_MIXED, COMMIT_POST), commits.map { it["sha"] }, "질문 · 정답 글만 바꾼 커밋을 실었다: $commits")
        val docs = commits.flatMap { it["docs"] as List<Map<String, Any?>> }
        val paths = docs.flatMap { listOfNotNull(it["path"] as String?, it["from"] as String?) }
        HIDDEN.forEach { hidden -> assertFalse(hidden in paths, "최근 변경에 $hidden 이 있다: $docs") }
        assertTrue("cs/os/01-process/1-question.md" in paths, "cs 의 질문 글까지 가렸다: $docs")
        assertTrue("$BIRTH/1-question-notes.md" in paths, "이름이 비슷한 글까지 가렸다: $docs")
        val mixed = commits.first()["docs"] as List<Map<String, Any?>>
        // 숨김 경계를 넘는 옮김은 공개 쪽만 — 공개 글이 1-question 으로 옮겨지면 지워짐 · 1-QUESTION 이 post 로 옮겨지면 더해짐
        assertTrue(mixed.any { it["path"] == "$BIRTH/old-notes.md" && it["kind"] == "deleted" }, "$mixed")
        assertTrue(mixed.any { it["path"] == "history/java/jdk-1.0/post.md" && it["kind"] == "added" && it["from"] == null }, "$mixed")
    }

    // ── 채팅 ────────────────────────────────────────────

    /** 주인 표시 — HiddenDocumentPathTest · StudyContentHiddenTest 와 같은 열쇠와 값 */
    private val ownerSecret = "0123456789abcdef0123456789abcdef"
    private val ownerMarkValue = "ow1.1764000000000.SsdDQjHHXxd2qHi5SeD58PoS0zumVJNEKlcZgUAgM54"
    private val chatMvc by lazy {
        val judge = xyz.junproject.backend.owner.usecase.OwnerJudge(
            ownerSecret, java.time.Clock.fixed(java.time.Instant.ofEpochMilli(1_764_000_000_000L).plusSeconds(60), java.time.ZoneOffset.UTC), requestLog)
        MockMvcBuilders.standaloneSetup(ChatController(chatService, requestLog, ObjectMapper(), judge)).build()
    }

    private fun chatBody(docPath: String, companionDocPath: String? = null): String =
        json.writeValueAsString(buildMap {
            put("doc_path", docPath); put("question", "이 편의 정답을 알려 줘")
            if (companionDocPath != null) put("companion_doc_path", companionDocPath)
        })

    private fun chat(body: String): MockHttpServletResponse =
        chatMvc.perform(post("/api/chat").contentType(MediaType.APPLICATION_JSON).content(body.toByteArray(Charsets.UTF_8))).andReturn().response

    private fun escalate(body: String): MockHttpServletResponse =
        chatMvc.perform(post("/api/chat/escalate").contentType(MediaType.APPLICATION_JSON).content(body.toByteArray(Charsets.UTF_8))
            .cookie(jakarta.servlet.http.Cookie(xyz.junproject.backend.owner.api.OwnerCookie.NAME, ownerMarkValue))).andReturn().response

    private fun chatHistory(docPath: String): MockHttpServletResponse =
        chatMvc.perform(get("/api/chat/history").param("doc_path", docPath)).andReturn().response

    private fun assertSameRejection(expected: MockHttpServletResponse, actual: MockHttpServletResponse, what: String) {
        assertEquals(422, expected.status, "준비: 숨김 폴더의 글이 422 가 아니다 — ${expected.contentAsString}")
        assertEquals(expected.status, actual.status, "$what: 기존 숨김 경로와 상태가 다르다 — ${actual.getContentAsString(Charsets.UTF_8)}")
        assertEquals(errorCodeOf(expected), errorCodeOf(actual), "$what: 기존 숨김 경로와 오류 코드가 다르다")
    }

    @Test
    fun `채팅의 doc_path 로 변천사 편의 질문 정답 글을 주면 기존 숨김 경로와 같게 거절하고 채팅 서비스를 부르지 않는다`() {
        val hiddenFolder = "docs/secret.md"
        HIDDEN.forEach { hidden ->
            assertSameRejection(chat(chatBody(hiddenFolder)), chat(chatBody(hidden)), "/api/chat doc_path=$hidden")
            assertSameRejection(escalate(chatBody(hiddenFolder)), escalate(chatBody(hidden)), "/api/chat/escalate doc_path=$hidden")
            assertSameRejection(chatHistory(hiddenFolder), chatHistory(hidden), "/api/chat/history doc_path=$hidden")
        }
        verify(exactly = 0) { chatService.chat(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) }
        verify(exactly = 0) { chatService.history(any(), any()) }
    }

    @Test
    fun `채팅의 companion_doc_path 로 변천사 편의 질문 정답 글을 주면 기존 숨김 경로와 같게 거절한다`() {
        val post = "$BIRTH/post.md"
        HIDDEN.forEach { hidden ->
            assertSameRejection(chat(chatBody(post, "docs/secret.md")), chat(chatBody(post, hidden)), "/api/chat companion_doc_path=$hidden")
            assertSameRejection(escalate(chatBody(post, "docs/secret.md")), escalate(chatBody(post, hidden)), "/api/chat/escalate companion_doc_path=$hidden")
        }
    }

    @Test
    fun `채팅은 편의 post 와 cs 의 질문 정답 글을 거절하지 않는다`() {
        listOf("$BIRTH/post.md", "cs/os/01-process/1-question.md", "cs/os/01-process/3-answer.md", "$BIRTH/1-question-notes.md").forEach { visible ->
            assertNotEquals(422, chatHistory(visible).status, "/api/chat/history doc_path=$visible: 거절했다")
            assertNotEquals(422, chat(chatBody("$BIRTH/post.md", visible)).status, "/api/chat companion_doc_path=$visible: 거절했다")
        }
    }

    // ── 퀴즈 · 단계 학습은 판에서 그대로 읽는다 ──────────

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `퀴즈와 단계 학습은 숨긴 질문 정답 학습 콘텐츠를 판에서 그대로 읽는다`() {
        val questions = bed.data(bed.quizQuestions(BIRTH))
        val texts = (questions["questions"] as List<Map<String, Any?>>).map { it["text"] as String }
        assertEquals(2, texts.size, "변천사 편의 퀴즈 질문 수: $questions")
        assertTrue(texts.all { it.contains(QUESTION_SECRET) }, "숨긴 질문 글을 읽지 못했다: $texts")
        val topic = bed.data(bed.studyTopic(BIRTH))
        assertEquals(true, topic["available"], "숨긴 학습 콘텐츠 · 질문 · 정답을 읽지 못해 단계 학습이 열리지 않았다: $topic")
    }
}
