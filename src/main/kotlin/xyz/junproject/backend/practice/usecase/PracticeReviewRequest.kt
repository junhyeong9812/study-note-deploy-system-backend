package xyz.junproject.backend.practice.usecase

import xyz.junproject.backend.practice.domain.PracticeProblem
import xyz.junproject.backend.practice.domain.ProblemReading
import java.text.Normalizer

/** 의견을 부를 준비의 결과 — [Ready] 가 아니면 Claude 를 부르지 않는다 */
sealed interface ReviewPreparation {
    class Ready(val request: PracticeReviewRequest) : ReviewPreparation
    /** 채점한 판의 문제를 읽지 못했다 — 지금 판으로 대신하지 않는다. [note] 는 로그에 실어도 되는 까닭(제출의 글자는 없다) */
    class ContentUnavailable(val note: String) : ReviewPreparation
    /** 마지막 프롬프트가 [length] 자라 상한([PracticeReviewPrompt.MAX_CHARS])을 넘는다 — 자르지 않는다 */
    class TooLarge(val length: Int) : ReviewPreparation
}

/**
 * 제출 하나에 대한 Claude 의 의견 — 저장된 제출에서 [prompt] 를 만들고([prepare]), 돌아온 답을 같은 재료로 확인한다([read]).
 * 부르기 · 저장 · 로그는 하지 않는다. 채점 결과는 읽기만 한다.
 */
class PracticeReviewRequest private constructor(private val materials: ReviewMaterials, val prompt: String) {
    /** Claude 의 답([truncated] = 실행 자리가 뒤를 잘랐다)을 읽어 제출에서 확인된 의견만 남긴다 */
    fun read(answer: String, truncated: Boolean): ReviewReading = PracticeReviewAnswer(materials).read(answer, truncated)

    companion object {
        /** 의견을 줄 수 있는 판정인가 — 러너가 거절한 제출은 코드가 아니라 경로의 문제라 주지 않는다 */
        fun canReview(submission: PracticeSubmission): Boolean = submission.status != RunStatus.REJECTED

        /** 문제는 제출을 채점한 판(`contentSha`)으로 읽는다. [canReview] 가 거짓인 제출은 받지 않는다(IllegalArgumentException) */
        fun prepare(submission: PracticeSubmission, source: PracticeSourcePort): ReviewPreparation {
            require(canReview(submission)) { "의견을 줄 수 없는 판정: ${submission.status.wire}" }
            val reading = try {
                val entries = source.listTree(submission.contentSha, submission.problemPath)
                ProblemShape.read(submission.problemPath, submission.contentSha, entries, source::readBlob)
            } catch (failure: IllegalStateException) {
                return ReviewPreparation.ContentUnavailable(failure.message.orEmpty().take(200))
            }
            val problem = when (reading) {
                is ProblemReading.Valid -> reading.problem
                is ProblemReading.Defective -> return ReviewPreparation.ContentUnavailable("reason=${reading.word}")
            }
            val materials = ReviewMaterials(submission, problem)
            val prompt = PracticeReviewPrompt.of(materials)
            if (prompt.length > PracticeReviewPrompt.MAX_CHARS) return ReviewPreparation.TooLarge(prompt.length)
            return ReviewPreparation.Ready(PracticeReviewRequest(materials, prompt))
        }
    }
}

/** 프롬프트와 답의 확인이 함께 보는 재료 — [problem] 은 [submission] 을 채점한 판이다 */
internal class ReviewMaterials(val submission: PracticeSubmission, val problem: PracticeProblem) {
    val passed: Boolean = submission.status == RunStatus.PASSED

    /** 숨은 결함을 학습자가 직접 찾는 문제(제목이 "코드 리뷰 — ")를 아직 풀지 못했다 — 의견이 결함의 자리나 수를 말하면 답을 대신 주게 된다 */
    val stillHunting: Boolean = !passed && problem.meta.title.startsWith("코드 리뷰 — ")

    /** 채점에 쓰인 제출 파일(경로 → 줄) — 문제의 테스트가 덮어쓴 경로는 뺀다. 줄은 프롬프트에 보이는 그대로다 */
    val gradedFiles: Map<String, List<String>> = submission.files.filter { it.path !in submission.overwrittenPaths }
        .associate { it.path to ReviewText.visibleLines(it.content) }

    /** 제출했지만 채점에 쓰이지 않은 경로 */
    val withheldPaths: List<String> = submission.files.map { it.path }.filter { it in submission.overwrittenPaths }
}

/** 재료와 답의 글자를 다루는 규칙 */
internal object ReviewText {
    /** 탭을 뺀 제어 문자 · 보이지 않는 서식 문자(글의 방향을 바꾸는 것 포함) · 줄 구분 문자 · 짝 없는 서로게이트 */
    private val HIDDEN = Regex("[\\p{Cc}\\p{Cf}\\p{Cs}\\p{Zl}\\p{Zp}&&[^\\t]]")

    /** 보이지 않는 글자를 보이는 글(`\u2028`)로 — 한 줄이 두 줄로 읽히거나 숨은 글이 실리지 않게 */
    fun visible(line: String): String = HIDDEN.replace(line) { hidden -> hidden.value.map { "\\u%04x".format(it.code) }.joinToString("") }

    /** 줄바꿈(`\r\n` · `\n` · `\r`)에서 나눈 줄 — 마지막 줄바꿈 뒤의 빈 줄은 세지 않는다 */
    fun visibleLines(text: String): List<String> {
        val lines = text.split("\r\n", "\n", "\r")
        return (if (lines.last().isEmpty()) lines.dropLast(1) else lines).map(::visible)
    }

    /** 견주기 위한 꼴 — 공백을 모두 지우고 NFC 로 */
    fun compact(text: String): String = Normalizer.normalize(text.filterNot(Char::isWhitespace), Normalizer.Form.NFC)

    fun codePointsOf(text: String): Int = text.codePointCount(0, text.length)
}
