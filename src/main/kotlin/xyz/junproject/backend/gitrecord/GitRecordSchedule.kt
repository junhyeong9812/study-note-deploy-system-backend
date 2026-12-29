package xyz.junproject.backend.gitrecord

import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import xyz.junproject.backend.gitrecord.usecase.GitRecordService
import java.util.concurrent.TimeUnit

/** 하루 한 번 저장의 살핌 — 정해진 시각이 아니라 5분마다 때가 된 연결을 찾는다(서버가 꺼져 있던 동안 지난 저장도 켜지면 곧 한다) */
@Component
class GitRecordSchedule(private val gitRecordService: GitRecordService) {
    // 예약 스레드는 다른 일과 함께 쓴다 — 저장은 서비스가 뒤로 넘기고 곧바로 돌아온다
    @Scheduled(initialDelayString = "\${git-record.daily.initial-delay:PT1M}", fixedDelay = 5, timeUnit = TimeUnit.MINUTES)
    fun saveDue() {
        gitRecordService.saveDue()
    }
}
