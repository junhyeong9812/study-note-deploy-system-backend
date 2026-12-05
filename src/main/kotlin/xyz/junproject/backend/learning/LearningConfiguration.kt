package xyz.junproject.backend.learning

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.domain.LearningPlan
import xyz.junproject.backend.learning.usecase.LearningPathService
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.shared.infra.RequestLog

/**
 * 학습 경로의 조립 — 설정은 리소스 `learning-paths.json`(꼴이 틀리면 뜰 때 실패), 기록은 [StudyProgressService] 로만.
 * 서비스가 쥔 읽기 스레드는 문맥이 닫힐 때 내린다(AutoCloseable 의 close). 읽기 스레드를 실행기 빈으로 내놓지 않는다 —
 * Executor 빈이 하나라도 있으면 스프링이 기본 실행기를 만들지 않고 그 빈을 쓸 수 있다
 */
@Configuration
class LearningConfiguration {
    @Bean(destroyMethod = "close")
    fun learningPathService(treeService: TreeService, notes: NoteSourcePort, studyProgressService: StudyProgressService, requestLog: RequestLog): LearningPathService {
        val plan = checkNotNull(LearningConfiguration::class.java.classLoader.getResourceAsStream(LearningPlan.RESOURCE)) { "${LearningPlan.RESOURCE} 가 없다" }
            .use(LearningPlan::read)
        return LearningPathService(plan, treeService, notes, studyProgressService, requestLog)
    }
}
