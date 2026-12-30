package xyz.junproject.backend.gitrecord.domain

import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.domain.ReviewStage
import xyz.junproject.backend.progress.domain.ReviewedAttempt
import xyz.junproject.backend.quiz.domain.QuizQuestion
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.math.abs

/** 어디서 낸 시도인가 */
enum class AttemptSource(val word: String) { REVIEW("복습"), STUDY("학습"), QUIZ("퀴즈") }

/**
 * 파일에 싣는 시도 하나 — [assisted] 는 다음 복습의 계산에만 쓴다.
 * [answer] 가 null 이면 더 최근의 답만으로 파일의 상한을 넘어 본문을 읽지 않은 것이다(그래도 요약에는 센다)
 */
data class RecordedAttempt(
    val attemptId: UUID, val questionNumber: Int, val questionHash: String, val answer: String?, val submittedAt: Instant,
    val source: AttemptSource, val grade: Grade?, val gaveUp: Boolean, val variant: Boolean, val assisted: Boolean,
)

data class RecordedPrediction(val sectionId: String, val text: String, val submittedAt: Instant)

/** [verdict] = 저장된 낱말(`SAME` · `SAME_DIRECTION` · `DIFFERENT`) */
data class RecordedContrast(val sectionId: String, val verdict: String, val explanation: String?, val submittedAt: Instant)

data class RecordedConnection(val slot: Int, val text: String, val submittedAt: Instant)

/** 한 사람의 한 주제의 기록 — [readAt] 은 지금 "읽음"일 때만 */
data class TopicRecord(
    val topic: String,
    val readAt: Instant?,
    val attempts: List<RecordedAttempt>,
    val predictions: List<RecordedPrediction>,
    val contrasts: List<RecordedContrast>,
    val connections: List<RecordedConnection>,
) {
    val isEmpty: Boolean get() = readAt == null && attempts.isEmpty() && predictions.isEmpty() && contrasts.isEmpty() && connections.isEmpty()
}

/**
 * 주제의 기록을 마크다운 한 파일로 — 같은 기록과 같은 질문이면 늘 같은 바이트다(지금 시각을 받지 않는다).
 * 사용자의 글과 질문의 글은 모두 줄마다 인용에 가둔다: 닫지 않은 울타리나 HTML 주석도 인용이 끝나면 닫힌다
 */
object StudyRecordFile {
    const val MAX_BYTES = 1_000_000
    private const val NOTICE = "<!-- 학습 사이트가 만든 파일입니다. 여기서 고친 내용은 다음 저장 때 덮어씁니다. 메모는 study-record 폴더 밖에 두세요. -->"
    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withZone(ReviewSchedule.ZONE)
    /** 최근 것부터, 같은 시각이면 시도 번호의 글자 차례 — [UUID.compareTo] 는 부호 있는 수로 견주어 글자 차례와 다르다 */
    private val NEWEST_FIRST: Comparator<RecordedAttempt> = compareByDescending<RecordedAttempt> { it.submittedAt }.thenBy { it.attemptId.toString() }
    /** 기존 질문의 번호순, 그 뒤 새 질문을 수의 차례로 */
    private val QUESTION_ORDER: Comparator<Int> = compareBy({ it < 0 }, { abs(it) })

    /** 파일의 바이트 — 시도를 다 빼도 [MAX_BYTES] 를 넘으면 null */
    fun render(record: TopicRecord, questions: List<QuizQuestion>): ByteArray? {
        val unread = record.attempts.count { it.answer == null }
        if (unread == 0) {
            val whole = bytesOf(record, questions, dropped = 0)
            if (whole.size <= MAX_BYTES) return whole
        }
        var smallest: ByteArray? = null
        // 하나를 뺄 때마다 줄어드는 바이트가 수의 자릿수가 느는 것보다 크므로 반씩 좁혀도 하나씩 뺀 것과 같다
        var low = maxOf(1, unread)
        var high = record.attempts.size
        while (low <= high) {
            val dropped = (low + high) / 2
            val candidate = bytesOf(record, questions, dropped)
            if (candidate.size <= MAX_BYTES) {
                smallest = candidate
                high = dropped - 1
            } else {
                low = dropped + 1
            }
        }
        return smallest
    }

    private fun bytesOf(record: TopicRecord, questions: List<QuizQuestion>, dropped: Int): ByteArray {
        val current = questions.associateBy { it.number }
        val kept = record.attempts.sortedWith(NEWEST_FIRST).dropLast(dropped).groupBy { it.questionNumber }
        val byQuestion = record.attempts.groupBy { it.questionNumber }.toSortedMap(QUESTION_ORDER)
        val blocks = mutableListOf("$NOTICE\n# ${record.topic}")
        val list = buildList {
            record.readAt?.let { add("- 읽음: ${ReviewSchedule.dateOf(it)}") }
            byQuestion.forEach { (number, attempts) -> add("- ${nameOf(number)}: ${summaryOf(attempts, current[number])}") }
            if (dropped > 0) add("- 오래된 답 ${dropped}개는 사이트에만 있습니다")
        }
        if (list.isNotEmpty()) blocks += list.joinToString("\n")
        byQuestion.keys.forEach { number ->
            blocks += "## ${nameOf(number)}"
            blocks += current[number]?.let { quote(it.text) } ?: "지금 글에는 없는 질문입니다."
            kept[number].orEmpty().forEach { attempt ->
                blocks += headingOf(attempt, current[number])
                val answer = checkNotNull(attempt.answer) { "읽지 않은 답은 가장 오래된 것들이라 빠져 있어야 한다" }
                blocks += if (cleaned(answer).isEmpty()) "(쓴 답 없음)" else quote(answer)
            }
        }
        blocks += sectionsOf(record)
        if (record.connections.isNotEmpty()) {
            blocks += "## 연결해 쓴 글"
            record.connections.sortedBy { it.slot }.forEach { connection ->
                blocks += "### ${connection.slot} · ${TIME.format(connection.submittedAt)}"
                blocks += quote(connection.text)
            }
        }
        return (blocks.joinToString("\n\n") + "\n").toByteArray(Charsets.UTF_8)
    }

    private fun nameOf(number: Int): String = if (number < 0) "새 질문 ${-number}" else "질문 $number"

    private fun summaryOf(attempts: List<RecordedAttempt>, question: QuizQuestion?): String {
        val counted = attempts.filter { it.questionHash == question?.hash }
        if (counted.isEmpty()) return "지금 질문의 답 없음"
        val counts = listOf(Grade.CORRECT, Grade.PARTIAL, Grade.WRONG, null).mapNotNull { grade ->
            counted.count { it.grade == grade }.takeIf { it > 0 }?.let { "${gradeWord(grade)} ${it}번" }
        }
        // 같은 시각의 시도는 계산의 차례가 결과를 바꿀 수 있다 — 다른 화면(시각, 번호의 차례)과 같게 놓는다
        val progress = ReviewSchedule.progressOf(counted.sortedWith(compareBy({ it.submittedAt }, { it.attemptId.toString() }))
            .map { ReviewedAttempt(it.submittedAt, it.grade, it.assisted) })
        val next = if (progress.stage == ReviewStage.MASTERED) "익힘" else "다음 복습 ${progress.nextReviewOn}"
        return (counts + next).joinToString(" · ")
    }

    private fun gradeWord(grade: Grade?): String = when (grade) {
        Grade.CORRECT -> "맞음"
        Grade.PARTIAL -> "부분"
        Grade.WRONG -> "틀림"
        null -> "채점 안 함"
    }

    private fun headingOf(attempt: RecordedAttempt, question: QuizQuestion?): String = "### " + listOfNotNull(
        TIME.format(attempt.submittedAt), attempt.source.word, gradeWord(attempt.grade),
        "포기".takeIf { attempt.gaveUp },
        "바꾼 질문".takeIf { attempt.variant },
        "질문이 바뀌기 전에 쓴 답".takeIf { attempt.questionHash != question?.hash },
    ).joinToString(" · ")

    private fun sectionsOf(record: TopicRecord): List<String> {
        val predictions = record.predictions.associateBy { it.sectionId }
        val contrasts = record.contrasts.associateBy { it.sectionId }
        val sections = (predictions.keys + contrasts.keys)
            .sortedWith(compareBy({ listOfNotNull(predictions[it]?.submittedAt, contrasts[it]?.submittedAt).min() }, { it }))
        if (sections.isEmpty()) return emptyList()
        return listOf("## 예측과 대조") + sections.flatMap { sectionId ->
            buildList {
                add("### 절 ${sectionId.map { if (it.isISOControl()) ' ' else it }.joinToString("")}")
                predictions[sectionId]?.let {
                    add("내 예측 · ${TIME.format(it.submittedAt)}")
                    add(quote(it.text))
                }
                contrasts[sectionId]?.let {
                    add("대조 · ${verdictWord(it.verdict)} · ${TIME.format(it.submittedAt)}")
                    if (cleaned(it.explanation.orEmpty()).isNotEmpty()) add(quote(it.explanation!!))
                }
            }
        }
    }

    private fun verdictWord(verdict: String): String = when (verdict) {
        "SAME" -> "같음"
        "SAME_DIRECTION" -> "방향은 같음"
        "DIFFERENT" -> "다름"
        else -> error("모르는 대조의 낱말")
    }

    private fun quote(text: String): String = cleaned(text).split('\n').joinToString("\n") { line -> if (line.isEmpty()) ">" else "> $line" }

    private fun cleaned(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')
        .filter { it == '\n' || it == '\t' || !it.isISOControl() }.trimEnd('\n')
}
