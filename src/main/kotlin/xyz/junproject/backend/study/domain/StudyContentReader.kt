package xyz.junproject.backend.study.domain

/**
 * `4-study.md` 의 글 + 같은 주제의 `1-question.md` · `2-summary.md` 의 글 → [StudyContentReading](구조 또는 꼴이 어긋남).
 * 순수 함수 — 예외를 던지지 않는다(꼴이 어긋나면 [StudyContentReading.Malformed]). 규칙은 명세 "조각 2 의 계약" 과 "고침 1" — 한 글이 여러 규칙을 어기면 처음 만난 하나만.
 */
object StudyContentReader {
    fun read(studyMarkdown: String, questionMarkdown: String, summaryMarkdown: String): StudyContentReading =
        TODO("S2 — 구현 워커가 채운다(테스트: study/domain/StudyContentReaderTest)")
}
