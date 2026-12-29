package xyz.junproject.backend.account.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import xyz.junproject.backend.account.GitRecordContractObjects
import xyz.junproject.backend.account.GitRecordContractRepository.Companion.LINK
import xyz.junproject.backend.account.GitRecordContractRepository.Entry
import xyz.junproject.backend.account.engine.GitRecordContractBed.Companion.OTHER_TOPIC
import xyz.junproject.backend.account.engine.GitRecordContractBed.Companion.TOPIC
import xyz.junproject.backend.quiz.QuizContent
import java.util.UUID

/**
 * 깃 저장이 읽고 쥐는 양을 줄여도 결과는 앞과 같다(계약 3절 3, I50). [Golden] 의 값은 줄이기 전의 코드(2291f9f)가 올린 파일의 것이다 —
 * 같은 기록에서 다른 바이트가 나오면 모든 사람의 저장소에 뜻 없는 커밋이 생긴다
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RecordSizeContractGitEngineTest {
    /** 올라간 파일 하나 — git 의 번호, 바이트 수, 빠진 답을 적은 줄 */
    private data class Golden(val sha: String, val bytes: Int, val dropped: String?)

    private companion object {
        const val FIRST_LINE = "<!-- 학습 사이트가 만든 파일입니다. 여기서 고친 내용은 다음 저장 때 덮어씁니다. 메모는 study-record 폴더 밖에 두세요. -->"
        fun id(number: Int): UUID = UUID.fromString("%08x-0000-4000-8000-%012d".format((number * 2_654_435_761L) and 0xffffffffL, number))
        /** 하루에 셋씩, 셋은 같은 시각 */
        fun at(number: Int): String = "2026-%02d-%02d 10:00".format(1 + number / 3 / 28, 1 + number / 3 % 28)
        val GRADES = listOf("CORRECT", "PARTIAL", "WRONG", null)
    }

    private val bed = GitRecordContractBed("record_size_contract_git")

    @AfterAll fun close() = bed.close()
    @BeforeEach fun clear() = bed.clear()

    private fun goldenOf(person: GitRecordContractBed.Person, topic: String = TOPIC): Golden {
        val text = person.repository.recordFiles().getValue("$topic.md")
        assertEquals(GitRecordContractObjects.blobSha(text), person.repository.entries().getValue("study-record/$topic.md").sha)
        return Golden(GitRecordContractObjects.blobSha(text), text.toByteArray().size, text.lines().firstOrNull { it.startsWith("- 오래된 답 ") })
    }

    /** 질문 셋에 흩어진 답 [count] 개 — 갈래 · 채점 · 바뀌기 전의 질문이 섞인다 */
    private fun scatter(person: GitRecordContractBed.Person, count: Int, answer: (Int) -> String) = (1..count).forEach { number ->
        val question = 1 + number % 3
        val old = question == 2 && number % 5 == 0
        val studied = number % 4 == 1
        person.attempt(at(number), answer(number), if (studied) "CORRECT" else GRADES[number % 4], number = question, id = id(number),
            hash = if (old) QuizContent.oldQuestionTwoHash else QuizContent.hashOf(TOPIC, question), study = if (studied) "learn" else null)
    }

    private fun others(person: GitRecordContractBed.Person) {
        person.reading("2026-03-01 10:00")
        person.prediction("2026-02-01 10:00", "alpha", "예측 ".repeat(1_000)); person.contrast("2026-02-01 11:00", "alpha", "DIFFERENT", "대조 ".repeat(1_000))
        person.connection("2026-02-02 10:00", 1, "연결 ".repeat(1_000))
    }

    @Test
    fun `답이 많아 1MB 를 넘는 주제는 최근 것부터 담고 요약은 모든 답으로 센다`() {
        val person = bed.person(9_101)
        others(person)
        scatter(person, 400) { number -> "답 $number " + "가나다라마바사아자차".repeat(100 + number % 7 * 50) }
        person.linked()
        assertEquals(Golden("6a58b1aa00ed9b3fe1b55ccd061ba31e602b3682", 994_213, "- 오래된 답 271개는 사이트에만 있습니다"), goldenOf(person))
    }

    @Test
    fun `파일에 적히지 않는 제어 글자가 많은 답은 저장된 크기가 커도 빠지지 않는다`() {
        val person = bed.person(9_102)
        scatter(person, 150) { number -> "\u0007".repeat(12_000) + "답 $number" + "\r".repeat(number % 3) }
        person.linked()
        assertEquals(Golden("75333032e0dcd36b655f82d5fbf6c79d9d7b6467", 9_423, null), goldenOf(person))
        assertEquals(150, person.repository.recordFiles().getValue("$TOPIC.md").lines().count { it.startsWith("> 답 ") })
    }

    @Test
    fun `인용하면 커지는 짧은 줄의 답도 파일의 바이트로 센다`() {
        val person = bed.person(9_103)
        scatter(person, 130) { number -> "답 $number\n" + (if (number % 2 == 0) "\n" else "a\r\n").repeat(4_000) + "끝" }
        person.linked()
        assertEquals(Golden("345d008f93f8ace8196190ec998e53114b2ad36a", 998_191, "- 오래된 답 47개는 사이트에만 있습니다"), goldenOf(person))
    }

    @Test
    fun `큰 답 뒤의 작은 답도 차례를 건너뛰어 담지 않는다`() {
        val person = bed.person(9_104)
        // 최근 것부터: 작은 답들 → 들어가지 않는 큰 답 → 들어갈 수 있지만 더 오래된 작은 답
        person.attempt("2026-01-01 10:00", "가장 오래된 작은 답", id = id(1))
        person.attempt("2026-01-02 10:00", "나".repeat(200_000), id = id(2))
        person.attempt("2026-01-03 10:00", "다".repeat(200_000), id = id(3))
        (4..20).forEach { person.attempt("2026-02-%02d 10:00".format(it), "작은 답 $it", id = id(it)) }
        person.linked()
        val text = person.repository.recordFiles().getValue("$TOPIC.md")
        assertTrue("- 오래된 답 2개는 사이트에만 있습니다" in text, text.take(400))
        assertTrue("다다다" in text && "나나나" !in text && "가장 오래된" !in text)
        assertTrue("- 질문 1: 채점 안 함 20번 · " in text, text.take(400))
    }

    @Test
    fun `경로가 부딪히면 올릴 것이 20MB 를 넘어도 path_conflict 다`() {
        val person = bed.person(9_105)
        // 크기의 합이 넘치는 것은 앞의 주제들이고, 부딪히는 것은 이름의 차례로 맨 뒤의 주제다
        repeat(22) { large(person, it) }
        person.connection("2026-12-20 10:00", 1, "연결", topic = "cs/zz-last/topic")
        val blob = person.repository.storeBlob("x".toByteArray())
        person.repository.pushEntries(mapOf("study-record/cs/zz-last/topic.md" to Entry(LINK, blob)))
        assertRefused(person, "path_conflict")
        // 우리 파일의 경로끼리 부딪혀도 같다
        person.repository.pushEntries(mapOf("study-record/cs/zz-last/topic.md" to null))
        person.connection("2026-12-20 10:00", 1, "연결", topic = "cs/zz-last/topic.md/inner")
        again(person)
        assertRefused(person, "path_conflict")
        // 부딪히는 것이 없으면 그제야 크기다
        bed.database.jdbc.update("DELETE FROM study_connection WHERE visitor_id = ? AND topic_path LIKE '%inner'", person.visitorId)
        again(person)
        assertRefused(person, "too_large")
    }

    @Test
    fun `이미 같은 파일은 합이 20MB 를 넘어도 세지 않고 바뀐 것만 올린다`() {
        val person = bed.person(9_106)
        repeat(22) { large(person, it) }
        person.repository.push(*(0 until 22).map { "study-record/${largeTopic(it)}.md" to largeFile(it) }.toTypedArray())
        person.connection("2026-12-20 10:00", 1, "연결", topic = OTHER_TOPIC)
        val tip = person.repository.tip!!
        val before = person.repository.recordFiles()
        person.linked()
        assertEquals("study record: 주제 1개" to listOf(tip), person.repository.head().let { it.message to it.parents })
        assertEquals(before + ("$OTHER_TOPIC.md" to "$FIRST_LINE\n# $OTHER_TOPIC\n\n## 연결해 쓴 글\n\n### 1 · 2026-12-20 10:00\n\n> 연결\n"), person.repository.recordFiles())
    }

    @Test
    fun `파일이 되지 않는 기록의 자리는 부딪힘으로 보지 않는다`() {
        val person = bed.person(9_107)
        person.attempt("2026-12-20 10:00", "답")
        person.reading("2026-12-20 10:00", topic = "cs/only/unread"); person.reading("2026-12-21 10:00", read = false, topic = "cs/only/unread")
        person.attempt("2026-12-20 10:00", "채점을 기다리는 답", topic = "cs/only/pending", study = "learn", hash = QuizContent.UNKNOWN_HASH)
        val blob = person.repository.storeBlob("x".toByteArray())
        person.repository.pushEntries(listOf("unread", "pending").associate { "study-record/cs/only/$it.md" to Entry(LINK, blob) })
        person.linked()
        assertEquals("study record: 주제 1개", person.repository.head().message)
    }

    // ── 990KB 의 주제 ────────────────────────────────────

    private fun largeTopic(index: Int) = "cs/large/topic-%02d".format(index)
    private fun large(person: GitRecordContractBed.Person, index: Int) = person.connection("2026-12-20 10:00", 1, "a".repeat(990_000), topic = largeTopic(index))
    private fun largeFile(index: Int) = "$FIRST_LINE\n# ${largeTopic(index)}\n\n## 연결해 쓴 글\n\n### 1 · 2026-12-20 10:00\n\n> ${"a".repeat(990_000)}\n"

    private fun again(person: GitRecordContractBed.Person) {
        person.set("last_attempt_at = now() - interval '6 minutes', failures = 0, state = 'linked', reason = NULL")
        bed.github.forget()
    }

    /** 그 까닭으로 멈추고 커밋도 브랜치의 움직임도 없다 */
    private fun assertRefused(person: GitRecordContractBed.Person, reason: String) {
        val tip = person.repository.tip
        if (person.row() == null) assertEquals(200, person.link().status) else person.startSave()
        person.finish()
        assertEquals(listOf(reason, "stopped"), person.row()!!.let { listOf(it["reason"], it["state"]) }, "모르는 요청 ${bed.github.unknown} 가짜의 예외 ${bed.github.failures}")
        assertEquals(tip, person.repository.tip)
        assertEquals(0, bed.github.writes.count { it.isCommit || it.isBranchMove })
    }
}
