package xyz.junproject.backend.account.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import xyz.junproject.backend.account.GitRecordContractObjects
import xyz.junproject.backend.account.GitRecordContractReading.GONE_QUESTION
import xyz.junproject.backend.account.GitRecordContractReading.questionText
import xyz.junproject.backend.account.engine.GitRecordContractBed.Companion.OTHER_TOPIC
import xyz.junproject.backend.account.engine.GitRecordContractBed.Companion.TOPIC
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.quiz.QuizContent
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.study.NewQuestionFixture
import java.util.UUID

/** 깃에 올라간 파일의 바이트(계약 4절 · I34 · I38 · I41). 기대하는 글은 손으로 썼다 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GitRecordContractFileEngineTest {
    private companion object {
        const val FIRST_LINE = "<!-- 학습 사이트가 만든 파일입니다. 여기서 고친 내용은 다음 저장 때 덮어씁니다. 메모는 study-record 폴더 밖에 두세요. -->"
        fun id(last: Int): UUID = UUID.fromString("00000000-0000-4000-8000-%012d".format(last))
        fun quoted(text: String) = text.split('\n').joinToString("\n") { if (it.isEmpty()) ">" else "> $it" }
        val Q1 = quoted(questionText("1. QUESTION-MARK-1 프로세스란 무엇인가?"))
        val Q2 = quoted(questionText("2. QUESTION-MARK-2 스레드와 프로세스는 어떻게 다른가?"))
        val Q3 = quoted(questionText("3. QUESTION-MARK-3 문맥 교환이 비싼 까닭은 무엇인가? 이 질문은 복습 목록에 싣는 앞부분 자르기를 보려고 일부러 길게 쓴다. 레지스터와 캐시와 TLB 를 함께 생각한다.\n" +
            "   - 힌트: 커널 모드로 들어가는 비용도 있다."))
        val TCP1 = quoted(questionText("1. QUESTION-MARK-TCP-1 3-way handshake 는 왜 세 번인가?"))
    }

    private val bed = GitRecordContractBed("git_record_contract_file")
    private lateinit var logs: LogCapture

    @AfterAll fun close() = bed.close()
    @BeforeEach fun clear() { bed.clear(); logs = LogCapture() }
    @AfterEach fun closeLogs() = logs.close()

    private fun filesOf(person: GitRecordContractBed.Person) = person.repository.recordFiles()

    @Test
    fun `여러 갈래의 기록이 한 파일에 정한 바이트로 적힌다`() {
        val person = bed.person(7001)
        person.reading("2026-12-01 10:00"); person.reading("2026-12-02 10:00", read = false)
        person.reading("2026-12-20 00:30")   // UTC 로는 하루 앞이다
        person.attempt("2026-12-20 20:02", "첫 답", "CORRECT", study = "learn")
        person.attempt("2026-12-21 09:00", "")
        person.attempt("2026-12-23 21:14", "둘째 줄이\n있는 답", "CORRECT", study = "review", review = true)
        person.attempt("2026-12-10 09:05", "옛 질문의 답", "WRONG", number = 2, hash = QuizContent.oldQuestionTwoHash, study = "review", giveUp = true, review = true, variant = 0)
        // 같은 시각이면 시도 번호의 글자 차례
        person.attempt("2026-12-22 08:00", "뒤 번호", "WRONG", number = 3, id = id(2))
        person.attempt("2026-12-22 08:00", "앞 번호", "PARTIAL", number = 3, id = id(1))
        person.attempt("2026-12-05 08:00", "포기했다", "WRONG", number = 7, hash = QuizContent.UNKNOWN_HASH, study = "learn", giveUp = true)
        // 채점을 기다리는 학습의 시도는 아직 보이지 않는 기록이다
        person.attempt("2026-12-24 08:00", "PENDING-ANSWER", study = "learn")
        person.prediction("2026-12-20 19:40", "alpha", "헷갈리는 정도")
        person.contrast("2026-12-20 19:55", "alpha", "SAME_DIRECTION", "방향은 맞았다")
        person.prediction("2026-12-20 19:00", "zeta", "먼저 쓴 예측"); person.contrast("2026-12-20 19:10", "zeta", "SAME", null)
        person.prediction("2026-12-20 19:40", "가운데\n절", "같은 시각이면 글자 차례"); person.contrast("2026-12-21 00:05", "가운데\n절", "DIFFERENT", "달랐다")
        person.connection("2026-12-20 20:40", 2, "둘째 연결"); person.connection("2026-12-20 20:50", 1, "첫 연결")
        person.linked()

        bed.assertBytes("""
            |$FIRST_LINE
            |# cs/os/process
            |
            |- 읽음: 2026-12-20
            |- 질문 1: 맞음 2번 · 채점 안 함 1번 · 다음 복습 2026-12-26
            |- 질문 2: 지금 질문의 답 없음
            |- 질문 3: 부분 1번 · 틀림 1번 · 다음 복습 2026-12-23
            |- 질문 7: 지금 질문의 답 없음
            |
            |## 질문 1
            |
            |$Q1
            |
            |### 2026-12-23 21:14 · 복습 · 맞음
            |
            |> 둘째 줄이
            |> 있는 답
            |
            |### 2026-12-21 09:00 · 퀴즈 · 채점 안 함
            |
            |(쓴 답 없음)
            |
            |### 2026-12-20 20:02 · 학습 · 맞음
            |
            |> 첫 답
            |
            |## 질문 2
            |
            |$Q2
            |
            |### 2026-12-10 09:05 · 복습 · 틀림 · 포기 · 바꾼 질문 · 질문이 바뀌기 전에 쓴 답
            |
            |> 옛 질문의 답
            |
            |## 질문 3
            |
            |$Q3
            |
            |### 2026-12-22 08:00 · 퀴즈 · 부분
            |
            |> 앞 번호
            |
            |### 2026-12-22 08:00 · 퀴즈 · 틀림
            |
            |> 뒤 번호
            |
            |## 질문 7
            |
            |$GONE_QUESTION
            |
            |### 2026-12-05 08:00 · 학습 · 틀림 · 포기 · 질문이 바뀌기 전에 쓴 답
            |
            |> 포기했다
            |
            |## 예측과 대조
            |
            |### 절 zeta
            |
            |내 예측 · 2026-12-20 19:00
            |
            |> 먼저 쓴 예측
            |
            |대조 · 같음 · 2026-12-20 19:10
            |
            |### 절 alpha
            |
            |내 예측 · 2026-12-20 19:40
            |
            |> 헷갈리는 정도
            |
            |대조 · 방향은 같음 · 2026-12-20 19:55
            |
            |> 방향은 맞았다
            |
            |### 절 가운데 절
            |
            |내 예측 · 2026-12-20 19:40
            |
            |> 같은 시각이면 글자 차례
            |
            |대조 · 다름 · 2026-12-21 00:05
            |
            |> 달랐다
            |
            |## 연결해 쓴 글
            |
            |### 1 · 2026-12-20 20:50
            |
            |> 첫 연결
            |
            |### 2 · 2026-12-20 20:40
            |
            |> 둘째 연결
            |""".trimMargin(), filesOf(person)["cs/os/process.md"], "여러 갈래")
        assertEquals(setOf("cs/os/process.md"), filesOf(person).keys)
    }

    @Test
    fun `한 갈래의 기록만 있으면 없는 덩이는 제목도 없고 지금 읽음도 다른 기록도 아니면 파일이 없다`() {
        val person = bed.person(7002)
        person.reading("2026-12-20 10:00", topic = "cs/only/reading")
        person.reading("2026-12-20 10:00", topic = "cs/only/unread"); person.reading("2026-12-21 10:00", read = false, topic = "cs/only/unread")
        person.reading("2026-12-20 10:00", topic = "cs/only/connection"); person.reading("2026-12-21 10:00", read = false, topic = "cs/only/connection")
        person.connection("2026-12-20 20:30", 1, "연결", topic = "cs/only/connection")
        person.prediction("2026-12-20 19:40", "s", "예측", topic = "cs/only/prediction")
        person.contrast("2026-12-20 19:55", "s", "SAME", "설명", topic = "history/web/01-웹")
        person.attempt("2026-12-20 19:55", "PENDING-ANSWER", topic = "cs/only/pending", hash = QuizContent.UNKNOWN_HASH, study = "learn")
        person.linked()
        fun head(topic: String) = "$FIRST_LINE\n# $topic\n\n"
        assertEquals(mapOf(
            "cs/only/reading.md" to head("cs/only/reading") + "- 읽음: 2026-12-20\n",
            "cs/only/connection.md" to head("cs/only/connection") + "## 연결해 쓴 글\n\n### 1 · 2026-12-20 20:30\n\n> 연결\n",
            "cs/only/prediction.md" to head("cs/only/prediction") + "## 예측과 대조\n\n### 절 s\n\n내 예측 · 2026-12-20 19:40\n\n> 예측\n",
            "history/web/01-웹.md" to head("history/web/01-웹") + "## 예측과 대조\n\n### 절 s\n\n대조 · 같음 · 2026-12-20 19:55\n\n> 설명\n",
        ), filesOf(person))
        assertEquals("study record: 주제 4개", person.repository.head().message)
    }

    @Test
    fun `새 질문은 기존 질문 뒤에 수의 차례로 오고 없는 새 질문은 지금 글에 없다고 적는다`() {
        val person = bed.person(7003)
        val topic = NewQuestionFixture.MIXED_TOPIC
        val existing = (QuizSplitter.questionsOf(bed.application.notes.history.getValue(QuizContent.HEAD to "$topic/1-question.md")) as QuizSplitResult.Split).questions.single { it.number == 3 }
        person.attempt("2026-12-20 10:00", "답 N2", "CORRECT", topic, -2, NewQuestionFixture.newHashOf("N2"), study = "learn")
        person.attempt("2026-12-20 10:01", "답 N9", "CORRECT", topic, -9, QuizContent.UNKNOWN_HASH, study = "learn")
        person.attempt("2026-12-20 10:02", "답 N1", "WRONG", topic, -1, NewQuestionFixture.newHashOf("N1"), study = "learn")
        person.attempt("2026-12-20 10:03", "답 Q3", "PARTIAL", topic, 3, existing.hash)
        person.linked()
        fun block(name: String, question: String, title: String, answer: String) = "\n## $name\n\n$question\n\n### $title\n\n> $answer\n"
        bed.assertBytes("$FIRST_LINE\n# $topic\n\n" +
            "- 질문 3: 부분 1번 · 다음 복습 2026-12-21\n- 새 질문 1: 틀림 1번 · 다음 복습 2026-12-21\n- 새 질문 2: 맞음 1번 · 다음 복습 2026-12-21\n- 새 질문 9: 지금 질문의 답 없음\n" +
            block("질문 3", quoted(questionText(existing.text)), "2026-12-20 10:03 · 퀴즈 · 부분", "답 Q3") +
            block("새 질문 1", quoted(questionText(NewQuestionFixture.newQuestionLine(1))), "2026-12-20 10:02 · 학습 · 틀림", "답 N1") +
            block("새 질문 2", quoted(questionText(NewQuestionFixture.newQuestionLine(2))), "2026-12-20 10:00 · 학습 · 맞음", "답 N2") +
            block("새 질문 9", GONE_QUESTION, "2026-12-20 10:01 · 학습 · 맞음 · 질문이 바뀌기 전에 쓴 답", "답 N9"),
            filesOf(person)["$topic.md"], "새 질문")
    }

    @Test
    fun `없어진 주제와 쪼갤 수 없게 된 주제는 지금 글에 없다고 적고 받지 않는 경로는 빼고 센다`() {
        val person = bed.person(7004)
        val topics = listOf(QuizContent.GONE_TOPIC, QuizContent.BROKEN_TOPIC)
        topics.forEach { person.attempt("2026-12-20 10:00", "답", "CORRECT", it, 1, QuizContent.UNKNOWN_HASH) }
        val refused = listOf(QuizContent.OUTSIDE_TOPIC, "cs/../secret", "cs/.git/config", "cs//empty", "cs\\back", "cs/new\nline", "/cs/os/absolute")
        refused.forEach { person.attempt("2026-12-20 10:00", "REFUSED-ANSWER", "CORRECT", it, 1, QuizContent.UNKNOWN_HASH) }
        person.linked()
        assertEquals(topics.associate { topic -> "$topic.md" to "$FIRST_LINE\n# $topic\n\n- 질문 1: 지금 질문의 답 없음\n\n## 질문 1\n\n$GONE_QUESTION\n\n" +
            "### 2026-12-20 10:00 · 퀴즈 · 맞음 · 질문이 바뀌기 전에 쓴 답\n\n> 답\n" }, filesOf(person))
        assertTrue(logs.lines.any { it.contains("git record saved account_id=${person.accountId} topics=2 skipped=${refused.size}") }, logs.lines.filter { "git record" in it }.toString())
    }

    @Test
    fun `울타리와 주석과 제목과 CRLF 가 든 글은 인용 밖으로 나오지 못한다`() {
        val person = bed.person(7005)
        val wild = "```kotlin\r\nval x = 1\r\r<!-- 열린 주석\n# 제목\n\n> 인용\n---\t끝\u0007\u001b\r\n\n\r"
        val caged = "> ```kotlin\n> val x = 1\n>\n> <!-- 열린 주석\n> # 제목\n>\n> > 인용\n> ---\t끝"
        person.attempt("2026-12-20 10:00", wild, topic = OTHER_TOPIC)
        person.prediction("2026-12-20 19:40", "절\r\n# 제목\u0007<!--", wild, OTHER_TOPIC); person.contrast("2026-12-20 19:55", "절\r\n# 제목\u0007<!--", "SAME", wild, OTHER_TOPIC)
        person.connection("2026-12-20 20:30", 1, wild, OTHER_TOPIC)
        person.linked()
        val expected = "$FIRST_LINE\n# cs/net/tcp\n\n- 질문 1: 채점 안 함 1번 · 다음 복습 2026-12-21\n\n## 질문 1\n\n$TCP1\n\n### 2026-12-20 10:00 · 퀴즈 · 채점 안 함\n\n$caged\n\n" +
            "## 예측과 대조\n\n### 절 절  # 제목 <!--\n\n내 예측 · 2026-12-20 19:40\n\n$caged\n\n대조 · 같음 · 2026-12-20 19:55\n\n$caged\n\n## 연결해 쓴 글\n\n### 1 · 2026-12-20 20:30\n\n$caged\n"
        bed.assertBytes(expected, filesOf(person)["cs/net/tcp.md"], "가둔 글")
        // 올린 것의 SHA 가 기대한 바이트의 것이다
        assertEquals(GitRecordContractObjects.blobSha(expected), person.repository.entries().getValue("study-record/cs/net/tcp.md").sha)
    }

    @Test
    fun `익힘은 다음 복습 대신 익힘이라고 적고 도움을 받은 맞음은 단계를 올리지 않는다`() {
        val person = bed.person(7006)
        // 1 · 3 · 7 · 21 · 60 · 180일을 차례로 맞힌다
        listOf("2025-01-01", "2025-01-02", "2025-01-05", "2025-01-12", "2025-02-02", "2025-04-03", "2025-09-30").forEach { person.attempt("$it 10:00", "답", "CORRECT") }
        person.attempt("2026-12-01 10:00", "답", "CORRECT", number = 2); person.attempt("2026-12-05 10:00", "포기", "CORRECT", number = 2, study = "learn", giveUp = true)
        person.linked()
        assertEquals(listOf("- 질문 1: 맞음 7번 · 익힘", "- 질문 2: 맞음 2번 · 다음 복습 2026-12-06"), filesOf(person).getValue("cs/os/process.md").lines().filter { it.startsWith("- 질문") })
    }

    @Test
    fun `꼭 1,000,000 바이트는 그대로 두고 넘으면 가장 오래된 답부터 뺀다`() {
        val person = bed.person(7007)
        fun file(topic: String, question: String, summary: String, dropped: String?, vararg attempts: Pair<String, String>) = "$FIRST_LINE\n# $topic\n\n$summary\n" + (dropped?.let { "$it\n" } ?: "") +
            "\n## 질문 1\n\n$question\n" + attempts.joinToString("") { (at, answer) -> "\n### $at · 퀴즈 · 채점 안 함\n\n> $answer\n" }
        val summary = "- 질문 1: 채점 안 함 3번 · 다음 복습 2026-12-04"
        val middle = "나".repeat(100_000)
        fun full(topic: String, question: String, oldest: String) = file(topic, question, summary, null, "2026-12-03 10:00" to "새 답", "2026-12-01 10:00" to middle, "2026-12-01 10:00" to oldest)
        val fitting = "a".repeat(1_000_000 - full(OTHER_TOPIC, TCP1, "").toByteArray().size)
        val over = "a".repeat(1_000_001 - full(TOPIC, Q1, "").toByteArray().size)
        assertEquals(1_000_000 to 1_000_001, full(OTHER_TOPIC, TCP1, fitting).toByteArray().size to full(TOPIC, Q1, over).toByteArray().size)
        listOf(OTHER_TOPIC to fitting, TOPIC to over).forEachIndexed { index, (topic, oldest) ->
            // 가장 이른 시각이 둘이면 시도 번호의 글자 차례로 뒤의 것이 먼저 빠진다
            person.attempt("2026-12-01 10:00", oldest, topic = topic, id = id(index * 10 + 2)); person.attempt("2026-12-01 10:00", middle, topic = topic, id = id(index * 10 + 1))
            person.attempt("2026-12-03 10:00", "새 답", topic = topic)
        }
        person.linked()
        val files = filesOf(person)
        assertTrue(files["cs/net/tcp.md"] == full(OTHER_TOPIC, TCP1, fitting), "꼭 1,000,000 바이트: ${files["cs/net/tcp.md"]?.take(600)}")
        val dropped = file(TOPIC, Q1, summary, "- 오래된 답 1개는 사이트에만 있습니다", "2026-12-03 10:00" to "새 답", "2026-12-01 10:00" to middle)
        assertTrue(files["cs/os/process.md"] == dropped, "넘친 파일: ${files["cs/os/process.md"]?.take(600)}")
    }

    @Test
    fun `두 사람이 같은 주제를 풀어도 저마다의 저장소에 자기 답만 있다`() {
        val people = listOf(7011L, 7012L).map { bed.person(it) }
        people.forEach { person ->
            person.reading("2026-12-20 10:00"); person.attempt("2026-12-20 10:00", "ANSWER-OF-${person.githubId}"); person.prediction("2026-12-20 10:00", "s", "ANSWER-OF-${person.githubId}")
            person.contrast("2026-12-20 10:00", "s", "SAME", "ANSWER-OF-${person.githubId}"); person.connection("2026-12-20 10:00", 1, "ANSWER-OF-${person.githubId}")
        }
        // 익명 방문자도 같은 주제를 풀었다
        bed.database.anonymous(TOPIC)
        people.forEach { it.linked() }
        people.forEach { person ->
            val text = filesOf(person).values.single()
            assertEquals(4, Regex("ANSWER-OF-${person.githubId}").findAll(text).count(), text)
            assertEquals(4, Regex("ANSWER-OF-").findAll(text).count(), text)
            assertEquals(1, Regex("### .*퀴즈").findAll(text).count(), text)
        }
    }
}
