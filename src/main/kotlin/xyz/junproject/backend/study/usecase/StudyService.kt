package xyz.junproject.backend.study.usecase

import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.usecase.NewVisitorLimit
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Clock

/**
 * 단계 학습(예측 → 대조)의 일 — 절 단위 학습 프로세스 조각 3a(S3a) 의 계약과 그 "고침 1".
 * 명세 `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md`(study-note 저장소).
 * 껍데기: 테스트(TESTING-study-predict.md)가 컴파일되게 생성자만 둔다 — S3a 의 구현 워커가 채운다.
 * 생성자의 다섯 인자는 테스트가 부르는 꼴이다(더할 것은 기본값을 둔 뒤 인자로).
 */
class StudyService(
    private val notes: NoteSourcePort,
    private val progress: StudyProgressService,
    private val clock: Clock,
    private val requestLog: RequestLog,
    /** 새 방문자의 분당 상한 — 퀴즈의 첫 답 · 첫 읽음 표시와 같은 빈 하나를 함께 쓴다 */
    private val newVisitorLimit: NewVisitorLimit,
)
