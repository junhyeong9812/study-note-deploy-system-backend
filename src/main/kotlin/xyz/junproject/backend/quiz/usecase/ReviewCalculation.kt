package xyz.junproject.backend.quiz.usecase

import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.usecase.AttemptSummary
import xyz.junproject.backend.quiz.domain.QuizSplitResult

/**
 * 시도를 지금 판의 질문마다 접은 일정 — [items] = 지금 질문(같은 번호 · 같은 해시)의 시도가 있는 질문 모두(복습일과 상관없이).
 * 계산에 넣지 못한 기록은 수로 드러낸다(없어진 주제 · 쪼갤 수 없게 된 주제 · 없어진 질문 번호)
 */
data class ReviewProgress(val items: List<ReviewItem>, val missingTopics: Int, val unsplittableTopics: Int, val missingQuestions: Int)

/**
 * 복습 일정의 계산 — 위키의 오늘 복습할 것(`GET /api/quiz/review`)과 오늘의 복습(`GET /api/review/today` · 새 절의 잠금 — S4)이 함께 쓴다.
 * 저장하지 않고 시도 기록에서 매번 계산한다([ReviewSchedule.progressOf]).
 */
object ReviewCalculation {
    /**
     * 복습할 것의 차례 — 다음 복습일 · 주제 · 기존 질문의 번호순 뒤에 새 질문(저장 번호가 음수 — 오늘의 복습에만 있다)의 수의 차례
     * (조각 5 의 계약(새 질문 N) 고침 1 의 5 — 기존 질문만이면 번호순 그대로)
     */
    val ORDER: Comparator<ReviewItem> = compareBy({ it.progress.nextReviewOn }, { it.topic }, { it.question.number < 0 }, { kotlin.math.abs(it.question.number) })

    /**
     * [attempts] 를 주제마다 [splitOf] 로 읽은 지금 판의 질문에 대어 같은 번호 · 같은 해시의 시도로만 일정을 계산한다. 저장된 주제 경로도 꼴을 본 뒤에만
     * [splitOf] 에 넘긴다. [splitOf] 가 던지는 것(내용 장애)은 그대로 — "없어진 주제"로 세지 않는다(명세 23)
     */
    fun progressOf(attempts: List<AttemptSummary>, splitOf: (topic: String) -> QuizSplitResult?): ReviewProgress {
        val items = mutableListOf<ReviewItem>()
        var missingTopics = 0
        var unsplittableTopics = 0
        var missingQuestions = 0
        attempts.groupBy { it.topicPath }.forEach { (topic, topicAttempts) ->
            when (val content = if (QuizService.isTopicPath(topic)) splitOf(topic) else null) {
                null -> missingTopics += 1
                is QuizSplitResult.Unsplittable -> unsplittableTopics += 1
                is QuizSplitResult.Split -> topicAttempts.groupBy { it.questionNumber }.forEach { (number, questionAttempts) ->
                    val question = content.questions.firstOrNull { it.number == number }
                    if (question == null) {
                        missingQuestions += 1
                    } else {
                        items += ReviewItem(topic, question, ReviewSchedule.progressOf(questionAttempts.filter { it.questionHash == question.hash }.map { it.reviewed() }))
                    }
                }
            }
        }
        return ReviewProgress(items, missingTopics, unsplittableTopics, missingQuestions)
    }
}

/** (판의 SHA, 주제) → 쪼갠 결과의 기억(명세 23) — [ShaTopicMemory] 의 쪼갠 결과판 */
typealias QuizSplitMemory = ShaTopicMemory<QuizSplitResult>

/**
 * (판의 SHA, 주제) → 그 판의 글로 만든 결과의 기억(명세 23 — 퀴즈의 쪼갠 결과 · 학습 콘텐츠) — 판으로 읽은 글은 바뀌지 않아 기억해도 틀릴 수 없다.
 * 상한([capacity])을 넘으면 오래 안 쓴 것부터 버린다(접근 순서). 넣고 꺼내기만 잠금 안에서 한다 — 읽는 동안(git) 잠금을 쥐지 않는다.
 * 같은 키를 둘이 함께 읽으면 둘 다 읽는다(결과는 같다). 읽기가 던지면(장애) 기억하지 않는다
 */
class ShaTopicMemory<T : Any>(private val capacity: Int) {
    /** 기억한 결과 — [content] 가 null 이면 그 판에 그 주제가 없다 */
    private class Remembered<T>(val content: T?)

    private val remembered = object : LinkedHashMap<Pair<String, String>, Remembered<T>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, Remembered<T>>?): Boolean = size > capacity
    }

    fun at(sha: String, topic: String, read: () -> T?): T? {
        val key = sha to topic
        synchronized(remembered) { remembered[key] }?.let { return it.content }
        val content = read()
        synchronized(remembered) { remembered[key] = Remembered(content) }
        return content
    }
}
