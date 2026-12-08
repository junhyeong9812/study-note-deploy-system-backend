package xyz.junproject.backend.study

import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.usecase.NewVisitorLimit
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.usecase.StudyService
import java.time.Clock

/**
 * 단계 학습(S3a)의 조립 — 기록은 [StudyProgressService] 로만 · 새 방문자의 분당 상한은 퀴즈와 같은 [NewVisitorLimit] 빈.
 * 시계는 [Clock] 빈이 있으면 그것(테스트가 넣는다), 없으면 UTC 의 시스템 시계 — 학습 경로와 같은 꼴
 * [StudyService] 는 학습 채팅의 재료([xyz.junproject.backend.chat.usecase.StudyChatPort])로도 쓰인다
 */
@Configuration
class StudyConfiguration {
    @Bean
    fun studyService(
        notes: NoteSourcePort, studyProgressService: StudyProgressService, requestLog: RequestLog, clock: ObjectProvider<Clock>,
        newVisitorLimit: NewVisitorLimit,
    ) = StudyService(notes, studyProgressService, clock.getIfAvailable { Clock.systemUTC() }, requestLog, newVisitorLimit)
}
