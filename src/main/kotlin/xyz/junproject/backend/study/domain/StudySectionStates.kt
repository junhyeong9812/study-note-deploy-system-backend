package xyz.junproject.backend.study.domain

import xyz.junproject.backend.content.domain.DocumentSection

/** 절의 갈래 — 학습 콘텐츠(`4-study.md`)에 적은 네 단계 절 · 적지 않은 읽기만 절 */
enum class SectionKind { STAGED, READ_ONLY }

/**
 * 절의 상태(명세 "조각 3a 의 계약 — 고침 1" · "조각 3b 의 계약 — 고침 1"의 6). 열린 절 = [CONTRAST] · [QUIZ] · [CONTRASTED] · [OPEN] · 닫힌 절 = [LOCKED] · [PREDICT] —
 * 닫힌 절의 제목 · 글은 학습 API 와 학습 채팅에 없다(PREDICT 는 읽기 전 질문만). [QUIZ] = 대조를 냈고 그 절의 퀴즈가 모두 끝나지 않음(그 뒤는 잠긴다) —
 * 인출 중(질문이 ANSWER · CONFIRM · RETRY)이면 글은 따로 가린다
 */
enum class SectionState(val open: Boolean) {
    LOCKED(false), PREDICT(false), CONTRAST(true), QUIZ(true), CONTRASTED(true), OPEN(true),
    /**
     * 오늘의 복습이 남아 잠긴 새 절(S4 — 조각 4 의 계약 backend 4 · 고침 1 의 10) — 이 계산([StudySectionStates])은 내지 않는다. 응답을 만들 때 PREDICT 를
     * 이것으로 바꾼다(`id` 만 싣는다 — 읽기 전 질문도 없다)
     */
    REVIEW_LOCKED(false),
}

/** 정리 글의 차례 [order] 의 절과 그 상태 — [staged] 는 네 단계 절일 때 학습 콘텐츠의 그 절(읽기 전 질문) */
data class SectionStatus(val order: Int, val section: DocumentSection, val staged: StudySection?, val state: SectionState) {
    val kind: SectionKind get() = if (staged == null) SectionKind.READ_ONLY else SectionKind.STAGED
}

/**
 * 한 방문자의 절 상태 — 정리 글을 [xyz.junproject.backend.content.domain.DocumentSections.of] 로 나눈 차례(intro 포함 · 0 부터)로 앞에서부터 본다.
 * 열린 범위의 끝 = 처음으로 대조가 없는 네 단계 절(예측이 있으면 CONTRAST 로 범위 안 · 없으면 PREDICT 로 범위 밖) — 그 뒤는 모두 LOCKED.
 * 그래서 열린 절은 늘 앞쪽 연속이다. `4-study.md` 에 적은 차례는 쓰지 않는다. 기록은 절 id 로만 본다 — 지금 판에 없는 절의 기록은 쓰이지 않는다.
 * 대조는 예측이 있는 절에서만 센다(예측 없는 대조 줄은 없는 것으로).
 * S3b: 대조한 절의 퀴즈가 모두 끝나지 않았으면([quizPending]) QUIZ 이고 열린 범위가 거기서 끝난다 — 다음 네 단계 절과 그 앞의 읽기만 절은 잠긴다.
 */
object StudySectionStates {
    fun of(sections: List<DocumentSection>, staged: List<StudySection>, predicted: Set<String>, contrasted: Set<String>,
           quizPending: Set<String> = emptySet()): List<SectionStatus> {
        val stagedById = staged.associateBy { it.sectionId }
        var open = true
        return sections.mapIndexed { order, section ->
            val stagedSection = stagedById[section.id]
            val state = when {
                !open -> SectionState.LOCKED
                stagedSection == null -> SectionState.OPEN
                section.id in predicted && section.id in contrasted && section.id in quizPending -> SectionState.QUIZ.also { open = false }
                section.id in predicted && section.id in contrasted -> SectionState.CONTRASTED
                section.id in predicted -> SectionState.CONTRAST.also { open = false }
                else -> SectionState.PREDICT.also { open = false }
            }
            SectionStatus(order, section, stagedSection, state)
        }
    }
}
