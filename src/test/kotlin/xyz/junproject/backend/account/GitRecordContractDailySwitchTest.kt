package xyz.junproject.backend.account

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor
import org.springframework.scheduling.config.FixedDelayTask
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.quiz.MutableClock
import java.time.Duration
import java.time.Instant

/** 하루 한 번 저장의 켜짐과 예약(I46) — DB 가 없다 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GitRecordContractDailySwitchTest {
    private val github = GitRecordContractGitHub(GitRecordContractSettings.APP_KEYS.public)

    @AfterAll fun close() = github.close()

    private fun seat(on: Boolean) = GitRecordContractSeat(DriverManagerDataSource("jdbc:postgresql://127.0.0.1:1/study"), MutableClock(Instant.parse("2031-03-10T03:00:00Z")), on)

    @Test
    fun `꺼져 있으면 살핌은 DB 에도 GitHub 에도 닿지 않고 로그도 없다`() {
        LogCapture().use { logs ->
            val off = seat(on = false)
            off.saveDue()
            assertEquals(listOf(0, 0), listOf(off.database.borrowed.get(), github.received.size))
            assertEquals(emptyList<String>(), logs.lines.filter { "git record" in it })
            // 같은 자리가 켜져 있으면 DB 를 읽으려 한다 — 위의 0 이 세지 못한 0 이 아니다
            val on = seat(on = true)
            on.saveDue()
            assertTrue(on.database.borrowed.get() > 0)
            assertEquals(0, github.received.size)
        }
    }

    @Test
    fun `살핌은 앱이 뜨고 1분 뒤 처음 돌고 끝난 뒤 5분마다 돈다`() {
        listOf(GitRecordContractSettings.ON, SignupApplication.LOGIN).forEach { settings ->
            SignupApplication(settings).use { application ->
                val delayed = application.context.getBean(ScheduledAnnotationBeanPostProcessor::class.java).scheduledTasks.map { it.task }.filterIsInstance<FixedDelayTask>()
                assertEquals(1, delayed.count { it.initialDelayDuration == Duration.ofMinutes(1) && it.intervalDuration == Duration.ofMinutes(5) }, delayed.map { "$it ${it.initialDelayDuration} ${it.intervalDuration}" }.toString())
            }
        }
    }
}
