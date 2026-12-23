package xyz.junproject.backend.learning.usecase

/** 그 판의 주제에 단계 학습 콘텐츠가 있나 — 쓸 수 있음 · 없음(`4-study.md` 가 없다) · 꼴이 어긋남 */
enum class StudyContentKind { AVAILABLE, NONE, MALFORMED }

/**
 * 학습 경로가 보고의 ②(단계 학습 콘텐츠가 없는 주제의 끝냄 — T6a)를 가를 때 묻는 것 — 단계 학습(StudyService)이 구현한다.
 * [head] 는 부르는 쪽이 판정에 쓰는 판 하나(트리의 판)다. 글 저장소의 장애는 예외로 던진다
 */
fun interface StudyContentKindPort {
    fun kindAt(head: String, topic: String): StudyContentKind

    companion object {
        /** 묶지 않았을 때(학습 경로만 만드는 시험) — 늘 장애(②의 채우기는 멈춘다) */
        val UNAVAILABLE = StudyContentKindPort { _, _ -> throw IllegalStateException("study content kind port not wired") }
    }
}
