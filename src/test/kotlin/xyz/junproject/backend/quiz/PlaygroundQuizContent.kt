package xyz.junproject.backend.quiz

import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter

/**
 * 퀴즈의 꼴로 된 playground 주제의 테스트 자료 — 실제 주제(07-bisect · cse/05-number-theory)의 글을 줄여 옮긴 것.
 * 자료: src/test/resources/quiz/playground/{bisect,number-theory}/ — 질문 파일은 `## 질문` 절의 `N. ` 번호 줄(묶음 `###` 은 있어도 없어도),
 * 그 뒤에 `## 실습` 절(번호 줄이 있어도 질문이 아니다) · `## 복습 기록`. 정답 파일은 `### N.` 제목, 실습의 정답은 `## 실습 정답` 아래의
 * `### 실습 N.` 제목(숫자로 시작하지 않는 제목 — 정답 번호가 되지 않는다).
 * 정답 글에는 `PG-ANSWER-MARK`, 실습의 글(질문 · 정답 파일 모두)에는 `PG-PRACTICE-MARK` 표식이 있다.
 */
object PlaygroundQuizContent {
    /** 조각 넷 — `playground/<갈래>/<분류>/<NN-id>` */
    const val BISECT_TOPIC = "playground/python/python-data-structures/07-bisect"
    /** 조각 셋 — `playground/cse/<장>` */
    const val NUMBER_THEORY_TOPIC = "playground/cse/05-number-theory"

    const val ANSWER_MARK = "PG-ANSWER-MARK"
    const val PRACTICE_MARK = "PG-PRACTICE-MARK"

    private fun resource(folder: String, fileName: String): String =
        checkNotNull(javaClass.getResource("/quiz/playground/$folder/$fileName")) { "자료가 없다: $folder/$fileName" }.readText()

    val BISECT_QUESTIONS get() = resource("bisect", "1-question.md")
    val BISECT_ANSWERS get() = resource("bisect", "3-answer.md")
    val NUMBER_THEORY_QUESTIONS get() = resource("number-theory", "1-question.md")
    val NUMBER_THEORY_ANSWERS get() = resource("number-theory", "3-answer.md")

    /** 그 주제 경로에 둔 자료의 (질문 글, 정답 글) — 자료는 경로와 무관하다(같은 글을 cs 아래에 두어 자료 자체가 쪼개지는지 본다) */
    fun filesOf(material: Material): Pair<String, String> = when (material) {
        Material.BISECT -> BISECT_QUESTIONS to BISECT_ANSWERS
        Material.NUMBER_THEORY -> NUMBER_THEORY_QUESTIONS to NUMBER_THEORY_ANSWERS
    }

    enum class Material { BISECT, NUMBER_THEORY }

    fun split(material: Material): QuizSplitResult.Split {
        val (questions, answers) = filesOf(material)
        return QuizSplitter.split(questions, answers) as QuizSplitResult.Split
    }

    fun hashOf(material: Material, number: Int): String = split(material).questions.single { it.number == number }.hash

    /**
     * [topic] 경로에 [material] 의 질문 · 정리 · 정답 · metadata 파일을 지금 판(QuizContent.HEAD)의 판별 글과 작업 트리에 둔다.
     * 실습 폴더도 하나 둔다(`<topic>/practice/01-bisect-search/` — 질문 · 정답 이름의 파일까지).
     */
    fun install(notes: FakeNoteSource, topic: String, material: Material) {
        val (questions, answers) = filesOf(material)
        val files = linkedMapOf(
            "$topic/1-question.md" to questions,
            "$topic/2-summary.md" to "# 요약\n",
            "$topic/3-answer.md" to answers,
            "$topic/metadata.md" to "# metadata\n",
            "$topic/practice/01-bisect-search/problem.md" to "# 실습\n\n1. $PRACTICE_MARK 무엇을 만드는가?\n",
            "$topic/practice/01-bisect-search/1-question.md" to "## 질문\n\n1. $PRACTICE_MARK 숨은 질문\n",
            "$topic/practice/01-bisect-search/3-answer.md" to "## 정답\n\n### 1. $PRACTICE_MARK\n\n숨은 정답\n",
        )
        files.forEach { (path, text) -> notes.history[notes.head to path] = text }
        notes.current.putAll(files)
    }
}
