package xyz.junproject.backend.gitrecord

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.gitrecord.domain.AttemptSource
import xyz.junproject.backend.gitrecord.domain.GitEntry
import xyz.junproject.backend.gitrecord.domain.RecordFile
import xyz.junproject.backend.gitrecord.domain.RecordedAttempt
import xyz.junproject.backend.gitrecord.domain.RecordedConnection
import xyz.junproject.backend.gitrecord.domain.RecordedContrast
import xyz.junproject.backend.gitrecord.domain.RecordedPrediction
import xyz.junproject.backend.gitrecord.domain.StudyRecordFile
import xyz.junproject.backend.gitrecord.domain.TopicRecord
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.quiz.domain.QuizQuestion
import java.time.Instant
import java.util.UUID

/** 주제의 파일 — 바이트까지 */
class StudyRecordFileTest {
    private val topic = "cs/os/process"
    private val questions = listOf(QuizQuestion(1, null, "첫 질문\n\n둘째 줄", "hash-1"), QuizQuestion(-1, null, "새 질문의 글", "hash-new"))

    private fun number(value: Int) = UUID.fromString("00000000-0000-0000-0000-%012d".format(value))
    private fun attempt(id: UUID, at: String, question: Int = 1, hash: String = "hash-1", answer: String = "답", source: AttemptSource = AttemptSource.QUIZ,
                        grade: Grade? = Grade.CORRECT, gaveUp: Boolean = false, variant: Boolean = false) =
        RecordedAttempt(id, question, hash, answer, Instant.parse(at), source, grade, gaveUp, variant, assisted = false)
    private fun record(readAt: String? = null, attempts: List<RecordedAttempt> = emptyList(), predictions: List<RecordedPrediction> = emptyList(),
                       contrasts: List<RecordedContrast> = emptyList(), connections: List<RecordedConnection> = emptyList()) =
        TopicRecord(topic, readAt?.let(Instant::parse), attempts, predictions, contrasts, connections)
    private fun text(record: TopicRecord) = StudyRecordFile.render(record, questions)!!.toString(Charsets.UTF_8)
    private val top = "<!-- 학습 사이트가 만든 파일입니다. 여기서 고친 내용은 다음 저장 때 덮어씁니다. 메모는 study-record 폴더 밖에 두세요. -->\n# cs/os/process\n"

    @Test
    fun `모든 갈래가 든 파일의 글이 글자까지 정한 대로다`() {
        val whole = record(
            readAt = "2026-12-19T15:30:00Z",
            attempts = listOf(
                attempt(number(1), "2026-12-20T11:02:00Z", source = AttemptSource.STUDY, answer = "줄1\r\n\r\n줄3\n\n"),
                attempt(number(2), "2026-12-23T12:14:59Z", source = AttemptSource.REVIEW, variant = true),
                attempt(number(3), "2026-12-19T01:00:00Z", grade = null, answer = "", hash = "old"),
                attempt(number(4), "2026-12-18T01:00:00Z", question = 9, hash = "gone", grade = Grade.WRONG, gaveUp = true, source = AttemptSource.STUDY),
                attempt(number(5), "2026-12-18T01:00:00Z", question = -1, hash = "hash-new", grade = Grade.PARTIAL),
            ),
            predictions = listOf(RecordedPrediction("later", "예측 둘", Instant.parse("2026-12-20T10:41:00Z")), RecordedPrediction("first", "예측", Instant.parse("2026-12-20T10:40:00Z"))),
            contrasts = listOf(RecordedContrast("first", "SAME_DIRECTION", "설명", Instant.parse("2026-12-20T10:55:00Z")), RecordedContrast("later", "SAME", null, Instant.parse("2026-12-20T10:56:00Z"))),
            connections = listOf(RecordedConnection(2, "둘", Instant.parse("2026-12-20T11:31:00Z")), RecordedConnection(1, "하나", Instant.parse("2026-12-20T11:30:00Z"))),
        )
        assertEquals(top + """

            - 읽음: 2026-12-20
            - 질문 1: 맞음 2번 · 다음 복습 2026-12-26
            - 질문 9: 지금 질문의 답 없음
            - 새 질문 1: 부분 1번 · 다음 복습 2026-12-19

            ## 질문 1

            > 첫 질문
            >
            > 둘째 줄

            ### 2026-12-23 21:14 · 복습 · 맞음 · 바꾼 질문

            > 답

            ### 2026-12-20 20:02 · 학습 · 맞음

            > 줄1
            >
            > 줄3

            ### 2026-12-19 10:00 · 퀴즈 · 채점 안 함 · 질문이 바뀌기 전에 쓴 답

            (쓴 답 없음)

            ## 질문 9

            지금 글에는 없는 질문입니다.

            ### 2026-12-18 10:00 · 학습 · 틀림 · 포기 · 질문이 바뀌기 전에 쓴 답

            > 답

            ## 새 질문 1

            > 새 질문의 글

            ### 2026-12-18 10:00 · 퀴즈 · 부분

            > 답

            ## 예측과 대조

            ### 절 first

            내 예측 · 2026-12-20 19:40

            > 예측

            대조 · 방향은 같음 · 2026-12-20 19:55

            > 설명

            ### 절 later

            내 예측 · 2026-12-20 19:41

            > 예측 둘

            대조 · 같음 · 2026-12-20 19:56

            ## 연결해 쓴 글

            ### 1 · 2026-12-20 20:30

            > 하나

            ### 2 · 2026-12-20 20:31

            > 둘

        """.trimIndent(), text(whole))
        assertEquals(text(whole), text(whole.copy(attempts = whole.attempts.reversed(), predictions = whole.predictions.reversed(), connections = whole.connections.reversed())),
            "읽은 차례에 따라 달라진다")
    }

    @Test
    fun `읽음만 있으면 목록 하나이고 예측만 있으면 목록이 없다`() {
        assertEquals("$top\n- 읽음: 2026-12-20\n", text(record(readAt = "2026-12-19T15:00:00Z")))
        assertEquals("$top\n## 예측과 대조\n\n### 절 a b\n\n내 예측 · 2026-12-20 09:00\n\n> x\n",
            text(record(predictions = listOf(RecordedPrediction("a\nb", "x", Instant.parse("2026-12-20T00:00:00Z"))))))
    }

    @Test
    fun `같은 시각의 시도는 번호의 글자 차례다`() {
        val high = UUID.fromString("f0000000-0000-0000-0000-000000000000")
        val rendered = text(record(attempts = listOf(attempt(high, "2026-12-20T00:00:00Z", answer = "뒤"), attempt(number(1), "2026-12-20T00:00:00Z", answer = "앞"))))
        assertTrue(rendered.indexOf("> 앞") < rendered.indexOf("> 뒤"), rendered)
    }

    @Test
    fun `사용자의 글은 어떤 글자로도 인용 밖으로 나오지 못한다`() {
        val hostile = "```\n<!-- \r# 제목\r\n\u0000## 질문 9\u000b\u0085\n\u001b[31m\n---\n\n"
        val whole = record(attempts = listOf(attempt(number(1), "2026-12-20T00:00:00Z", answer = hostile)),
            predictions = listOf(RecordedPrediction("절\r\n# 제목", hostile, Instant.parse("2026-12-20T00:00:00Z"))),
            contrasts = listOf(RecordedContrast("절\r\n# 제목", "DIFFERENT", hostile, Instant.parse("2026-12-20T00:00:00Z"))),
            connections = listOf(RecordedConnection(1, hostile, Instant.parse("2026-12-20T00:00:00Z"))))
        val rendered = StudyRecordFile.render(whole, listOf(QuizQuestion(1, null, hostile, "hash-1")))!!.toString(Charsets.UTF_8)
        val ours = Regex("(<!-- 학습 사이트가 .*-->|# cs/os/process|- 질문 1: .*|## (질문 1|예측과 대조|연결해 쓴 글)|### .*|내 예측 · .*|대조 · .*|)")
        assertEquals(emptyList<String>(), rendered.split('\n').filterNot { it.startsWith(">") || ours.matches(it) }, "인용 밖의 줄")
        assertEquals(5, Regex("(?m)^> ```$").findAll(rendered).count())
        assertTrue(rendered.contains("### 절 절  # 제목\n"), rendered)
        assertFalse(rendered.any { it != '\n' && it.isISOControl() })
        assertTrue(rendered.contains("> ```\n> <!-- \n> # 제목\n> ## 질문 9\n> [31m\n> ---\n"), rendered)
    }

    @Test
    fun `상한을 넘으면 가장 오래된 시도부터 넘지 않을 만큼만 뺀다`() {
        val attempts = (1..5).map { attempt(number(it), "2026-12-2${it}T00:00:00Z", answer = "$it".repeat(300_000)) }
        val rendered = StudyRecordFile.render(record(attempts = attempts), questions)!!
        val shown = rendered.toString(Charsets.UTF_8)
        assertTrue(rendered.size <= 1_000_000)
        assertEquals(listOf("5", "4", "3"), Regex("(?m)^> (\\d)\\1+$").findAll(shown).map { it.groupValues[1] }.toList())
        assertTrue(shown.contains("- 질문 1: 맞음 5번"), "요약은 뺀 답도 센다")
        assertTrue(shown.contains("\n- 오래된 답 2개는 사이트에만 있습니다\n\n## 질문 1"))
        assertNull(StudyRecordFile.render(record(connections = listOf(RecordedConnection(1, "가".repeat(400_000), Instant.EPOCH))), questions))
    }

    @Test
    fun `딱 상한이면 빼지 않는다`() {
        val base = StudyRecordFile.render(record(attempts = listOf(attempt(number(1), "2026-12-20T00:00:00Z", answer = "x"))), questions)!!.size
        val filled = { length: Int -> StudyRecordFile.render(record(attempts = listOf(attempt(number(1), "2026-12-20T00:00:00Z", answer = "x".repeat(length)))), questions)!! }
        assertEquals(1_000_000, filled(1_000_000 - base + 1).size)
        assertTrue(filled(1_000_000 - base + 2).toString(Charsets.UTF_8).contains("오래된 답 1개"))
    }

    @Test
    fun `폴더를 벗어나거나 git 이 받지 않는 주제는 경로가 없다`() {
        assertEquals("cs/os/process.md", RecordFile.pathOf("cs/os/process"))
        assertEquals("history/ai/a가.md", RecordFile.pathOf("history/ai/a가"))
        listOf("", "cs", "cs/../x", "cs/./x", "cs/.git/x", "cs/.GIT", "cs//x", "/cs/x", "cs/x/", "cs\\x/y", "cs/x\ny", "other/x").forEach { assertNull(RecordFile.pathOf(it), it) }
    }

    @Test
    fun `쓸 자리에 다른 종류의 것이 있으면 어긋남이다`() {
        val file = listOf(RecordFile("cs/os/process.md", "글".toByteArray()))
        fun conflicts(path: String, mode: String, type: String) = RecordFile.conflicts(file, mapOf(path to GitEntry(path, mode, type, "sha")))
        assertFalse(conflicts("cs/os/process.md", "100644", "blob"))
        assertFalse(conflicts("cs/os", "040000", "tree"))
        assertFalse(conflicts("cs/other", "120000", "blob"))
        assertTrue(conflicts("cs/os/process.md", "040000", "tree"))
        assertTrue(conflicts("cs/os/process.md", "120000", "blob"))
        assertTrue(conflicts("cs/os", "100644", "blob"))
        assertTrue(conflicts("cs", "160000", "commit"))
        assertTrue(RecordFile.conflicts(listOf(RecordFile("cs/b.md", ByteArray(0)), RecordFile("cs/b.md/c.md", ByteArray(0))), emptyMap()))
        assertEquals("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391", RecordFile("x", ByteArray(0)).blobSha)
    }
}
