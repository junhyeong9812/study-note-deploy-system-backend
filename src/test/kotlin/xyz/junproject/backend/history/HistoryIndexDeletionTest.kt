package xyz.junproject.backend.history

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.history.HistoryContent.BIRTH
import xyz.junproject.backend.history.HistoryContent.EDITION
import xyz.junproject.backend.indexing.usecase.IndexStore
import xyz.junproject.backend.indexing.usecase.IndexingService
import xyz.junproject.backend.indexing.usecase.TextEncoder
import java.nio.file.Path

/**
 * 증분 색인의 숨김 경로는 버리지 않고 지움으로 다룬다 — 명세 「task 02 의 계약 (확정)」 backend 4
 * ("숨김이 뒤늦게 적용돼도 색인에 남은 글이 지워진다 — `4-study.md` 에도 같은 규칙") · "차례와 운영 확인" 1 · 3(색인에 `history` 의 질문 · 정답 글 0).
 * 숨김(변천사 편의 `1-question.md` · `3-answer.md` · 모든 `4-study.md`)이 바뀌거나 처음 숨김이 된 커밋의 그 경로는 상태와 상관없이 지움('D')으로 넘어가고,
 * 색인은 그 경로의 문서를 지우되 다시 넣지 않는다(그 글을 읽지도 않는다). 숨김이 아닌 글의 변경은 지금과 같다.
 * 노트 소스는 실제 [xyz.junproject.backend.shared.infra.GitRepository](가짜 git 의 `diff` 출력 — [HistoryGitBed]) · 색인은 실제 [IndexingService] 위의 메모리 색인.
 */
class HistoryIndexDeletionTest {
    @TempDir lateinit var temp: Path

    private lateinit var bed: HistoryGitBed

    /** 메모리 색인 — 경로 → 그 경로의 문서 id 들 */
    private class MemoryIndex : IndexStore {
        val documents = linkedMapOf<String, MutableList<String>>()
        val deleted = mutableListOf<String>()
        override fun ensureIndex() = Unit
        override fun deleteByPath(path: String) { deleted += path; documents.remove(path) }
        override fun bulkUpsert(documents: List<Pair<String, String>>) {
            documents.forEach { (id, _) -> this.documents.getOrPut(id.substringBeforeLast("#")) { mutableListOf() } += id }
        }
        override fun countByPath(path: String): Long = (documents[path]?.size ?: 0).toLong()
        override fun deleteWhereShaNot(commitSha: String): Long = 0
        override fun chunksByPath(path: String): xyz.junproject.backend.indexing.usecase.StoredChunks = xyz.junproject.backend.indexing.usecase.StoredChunks.Read(emptyList())
    }

    private class FixedEncoder : TextEncoder {
        override fun embed(texts: List<String>): List<List<Double>> = texts.map { List(1024) { 0.0 } }
    }

    /** 읽은 경로를 남기는 글 읽기 — 실제 GitRepository 의 readFile 을 그대로 부른다 */
    private val reads = mutableListOf<String>()

    @BeforeEach
    fun prepare() {
        bed = HistoryGitBed(temp.toFile(), HistoryContent.after() + mapOf("$BIRTH/notes.md" to "# 메모\n\n본문\n"))
    }

    @AfterEach
    fun close() = bed.close()

    private fun changes(diff: String): List<Pair<Char, String>> {
        bed.diffFile.writeText(diff)
        return bed.git.changedMarkdown("0".repeat(40), HistoryGitBed.HEAD)
    }

    @Test
    fun `숨김 경로가 바뀐 커밋은 상태와 상관없이 그 경로를 지움으로 넘긴다`() {
        val result = changes(
            "M\t$BIRTH/3-answer.md\n" +
            "A\t$BIRTH/1-question.md\n" +
            "M\t$BIRTH/4-study.md\n" +
            "A\t$EDITION/3-ANSWER.md\n" +
            "A\tcs/os/01-process/4-study.md\n" +
            "D\t$EDITION/1-question.md\n")
        val expected = listOf(
            'D' to "$BIRTH/3-answer.md", 'D' to "$BIRTH/1-question.md", 'D' to "$BIRTH/4-study.md",
            'D' to "$EDITION/3-ANSWER.md", 'D' to "cs/os/01-process/4-study.md", 'D' to "$EDITION/1-question.md",
        )
        assertEquals(expected.toSet(), result.toSet(), "숨김 경로의 변경이 지움으로 넘어가지 않았다: $result")
        assertTrue(result.none { (state, path) -> state != 'D' && (path.endsWith("question.md", true) || path.endsWith("answer.md", true) || path.endsWith("4-study.md", true)) },
            "숨김 경로가 지움이 아닌 상태로 넘어갔다(색인이 다시 넣는다): $result")
    }

    @Test
    fun `공개 글이 숨김 이름으로 옮겨지면 옛 경로도 새 경로도 지움이다`() {
        val result = changes("R100\t$BIRTH/notes.md\t$BIRTH/3-answer.md\nR090\t$EDITION/3-answer.md\t$EDITION/post-extra.md\n")
        assertTrue(('D' to "$BIRTH/notes.md") in result, "옮김의 옛 공개 경로를 잃었다: $result")
        assertTrue(('D' to "$BIRTH/3-answer.md") in result, "옮김의 새 숨김 경로가 지움이 아니다: $result")
        assertTrue(result.none { it == ('A' to "$BIRTH/3-answer.md") }, "숨김 경로를 더함으로 넘겼다: $result")
        // 숨김에서 공개로 옮겨진 글 — 공개 쪽은 지금처럼 더함, 숨김 쪽은 지움
        assertTrue(('A' to "$EDITION/post-extra.md") in result, "숨김에서 나온 공개 글을 더함으로 넘기지 않았다: $result")
        assertTrue(('D' to "$EDITION/3-answer.md") in result, "옮김의 옛 숨김 경로가 지움이 아니다: $result")
    }

    @Test
    fun `지움으로 다루는 숨김은 history 의 질문 정답과 4-study 뿐이고 docs templates 실습 폴더의 변경은 지금처럼 목록에서 빠진다`() {
        val others = listOf("docs/design/notes.md", "templates/topic/post.md", "cs/os/01-process/practice/01-x/problem.md",
            "playground/cse/05-number-theory/practice/02-y/README.md", "docs/plans/2026-12-10/x/log.md", "templates/old.md")
        val result = changes(
            "M\tdocs/design/notes.md\nA\ttemplates/topic/post.md\nA\tcs/os/01-process/practice/01-x/problem.md\n" +
            "D\tplayground/cse/05-number-theory/practice/02-y/README.md\nR100\tdocs/plans/2026-12-10/x/log.md\ttemplates/old.md\n" +
            "M\t$BIRTH/3-answer.md\n")
        others.forEach { path -> assertTrue(result.none { it.second == path }, "숨김 폴더의 $path 가 변경 목록에 있다(지움으로 넘기는 범위가 넓다): $result") }
        assertEquals(listOf('D' to "$BIRTH/3-answer.md"), result, "대조: 같은 커밋의 history 정답 글은 지움으로 있어야 한다")
    }

    @Test
    fun `숨김이 아닌 글의 변경은 지금과 같다`() {
        val result = changes(
            "M\t$BIRTH/post.md\nA\tcs/os/01-process/1-question.md\nM\tcs/os/01-process/3-answer.md\nD\tcs/os/02-reading/2-summary.md\n" +
            "R100\tcs/os/03-thread/2-summary.md\tcs/os/03-thread/2-summary-new.md\n")
        assertEquals(listOf(
            'M' to "$BIRTH/post.md", 'A' to "cs/os/01-process/1-question.md", 'M' to "cs/os/01-process/3-answer.md",
            'D' to "cs/os/02-reading/2-summary.md", 'D' to "cs/os/03-thread/2-summary.md", 'A' to "cs/os/03-thread/2-summary-new.md",
        ), result, "숨김이 아닌 글의 변경 목록이 바뀌었다")
    }

    @Test
    fun `색인에 이미 있던 변천사 편의 정답과 학습 콘텐츠 문서가 다음 증분 동기화에서 지워지고 다시 들어가지 않는다`() {
        val index = MemoryIndex()
        // 숨김이 적용되기 전(옛 backend · 차례 사고)에 색인된 문서
        listOf("$BIRTH/3-answer.md", "$BIRTH/1-question.md", "$BIRTH/4-study.md", "$BIRTH/post.md", "cs/os/01-process/2-summary.md").forEach { path ->
            index.documents[path] = mutableListOf("$path#0")
        }
        val reader = object : xyz.junproject.backend.indexing.usecase.DocumentReader {
            override fun readFile(path: String): String { reads += path; return bed.git.readFile(path) }
        }
        val indexing = IndexingService(reader, FixedEncoder(), index, bed.requestLog, ObjectMapper())
        // 다음 커밋: 정답 글과 학습 콘텐츠를 고치고 정리 글도 고친다
        val changed = changes("M\t$BIRTH/3-answer.md\nM\t$BIRTH/4-study.md\nM\t$BIRTH/post.md\n")
        indexing.indexPaths("history-index-test", changed, HistoryGitBed.HEAD)

        assertFalse("$BIRTH/3-answer.md" in index.documents, "색인에 정답 글이 남았다: ${index.documents.keys}")
        assertFalse("$BIRTH/4-study.md" in index.documents, "색인에 학습 콘텐츠가 남았다: ${index.documents.keys}")
        assertTrue("$BIRTH/post.md" in index.documents, "정리 글을 다시 넣지 않았다: ${index.documents.keys}")
        assertTrue("cs/os/01-process/2-summary.md" in index.documents, "바뀌지 않은 글까지 지웠다")
        assertTrue(reads.none { it.endsWith("3-answer.md") || it.endsWith("4-study.md") }, "숨김 글을 읽었다(색인에 넣으려 했다): $reads")
        // 이 커밋에서 바뀌지 않은 숨김 글은 이 동기화가 손대지 않는다(전체 동기화 · 운영 확인의 몫)
        assertTrue("$BIRTH/1-question.md" in index.documents, "바뀌지 않은 경로까지 지웠다(증분이 아니다)")
    }
}
