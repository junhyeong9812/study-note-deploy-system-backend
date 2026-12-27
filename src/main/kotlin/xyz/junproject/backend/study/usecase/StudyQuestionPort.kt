package xyz.junproject.backend.study.usecase

import xyz.junproject.backend.quiz.domain.QuizQuestion

/** 그 판의 주제에 있는 질문 — 깃 저장이 파일에 싣는다. [StudyService] 가 구현한다 */
fun interface StudyQuestionPort {
    /**
     * 기존 질문과 ([withNew] 이면) 새 질문(저장 번호가 음수). 주제가 없거나 쪼갤 수 없으면 빈 목록 · 새 질문의 글이 없거나 꼴이 어긋나면 새 질문만 빠진다.
     * 글 저장소의 장애는 던진다
     */
    fun questionsAt(head: String, topic: String, withNew: Boolean): List<QuizQuestion>
}
