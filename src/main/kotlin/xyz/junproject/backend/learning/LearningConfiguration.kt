package xyz.junproject.backend.learning

import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.domain.LearningPlan
import xyz.junproject.backend.learning.usecase.LearningPathService
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.usecase.NewVisitorLimit
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.usecase.StudyService
import java.time.Clock

/**
 * 학습 경로의 조립 — 설정은 리소스 `learning-paths.json`(꼴이 틀리면 뜰 때 실패), 기록은 [StudyProgressService] 로만.
 * 새 방문자의 분당 상한은 퀴즈와 같은 [NewVisitorLimit] 빈(첫 읽음 표시와 퀴즈의 첫 답이 한 상한을 함께 쓴다).
 * 서비스가 쥔 읽기 스레드는 문맥이 닫힐 때 내린다(AutoCloseable 의 close). 읽기 스레드를 실행기 빈으로 내놓지 않는다 —
 * Executor 빈이 하나라도 있으면 스프링이 기본 실행기를 만들지 않고 그 빈을 쓸 수 있다.
 * 시계는 [Clock] 빈이 있으면 그것(테스트가 넣는다), 없으면 UTC 의 시스템 시계 — 시계 빈을 새로 내놓지 않는다(다른 빈이 받아 동작이 바뀌지 않게).
 * 보고 ②의 경계(단계 학습 콘텐츠가 있나)는 [StudyService] 빈이 답한다 — StudyService 는 학습 경로를 받지 않아 순환이 없다
 */
@Configuration
class LearningConfiguration {
    @Bean(destroyMethod = "close")
    fun learningPathService(
        treeService: TreeService,
        notes: NoteSourcePort,
        studyProgressService: StudyProgressService,
        requestLog: RequestLog,
        clock: ObjectProvider<Clock>,
        newVisitorLimit: NewVisitorLimit,
        studyService: StudyService,
    ): LearningPathService {
        val plan = checkNotNull(LearningConfiguration::class.java.classLoader.getResourceAsStream(LearningPlan.RESOURCE)) { "${LearningPlan.RESOURCE} 가 없다" }
            .use(LearningPlan::read)
        return LearningPathService(plan, treeService, notes, studyProgressService, requestLog, clock = clock.getIfAvailable { Clock.systemUTC() },
            newVisitorLimit = newVisitorLimit, studyContentKind = studyService)
    }
}
