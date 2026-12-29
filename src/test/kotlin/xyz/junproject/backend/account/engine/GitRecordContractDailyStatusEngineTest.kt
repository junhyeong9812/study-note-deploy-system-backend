package xyz.junproject.backend.account.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor
import org.springframework.scheduling.config.FixedDelayTask
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import xyz.junproject.backend.account.SignupApplication.Companion.bodyOf
import xyz.junproject.backend.account.SignupApplication.Companion.dataOf
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant

/** 상태의 응답에 더한 두 칸(계약 2절)과 실제 앱에 붙은 예약. 구현을 보지 않고 계약에서 썼다 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GitRecordContractDailyStatusEngineTest {
    private val bed = GitRecordContractDailyBed("git_record_contract_daily_status")
    private val seat get() = bed.seat
    private val now get() = bed.now
    private val path = "/api/account/git-record"

    @AfterAll fun close() = bed.close()
    @BeforeEach fun start() = bed.start()
    @AfterEach fun stop() = bed.stop()

    @Suppress("UNCHECKED_CAST")
    private fun shown(person: GitRecordContractBed.Person) = dataOf(seat.perform(get(path).cookie(person.cookie)))["link"] as Map<String, Any?>

    @Test
    fun `마지막 성공이 48시간보다 앞이면 상태와 까닭과 저장 중인 것과 무관하게 overdue 다`() {
        val person = bed.connected(7601)
        val states = linkedMapOf(
            "이어짐" to "state = 'linked', reason = NULL, claim_id = NULL, claimed_until = NULL",
            "실패함" to "state = 'linked', reason = 'github_unavailable', claim_id = NULL, claimed_until = NULL",
            "멈춤" to "state = 'stopped', reason = 'became_public', claim_id = NULL, claimed_until = NULL",
            "저장 중" to "state = 'linked', reason = NULL, claim_id = gen_random_uuid(), claimed_until = '${now + Duration.ofMinutes(1)}'",
            "끊김" to "state = 'linked', reason = NULL, claim_id = gen_random_uuid(), claimed_until = '${now - Duration.ofMinutes(1)}'",
        )
        val ages = linkedMapOf(Duration.ZERO to false, Duration.ofHours(48) to false, Duration.ofHours(48).plusMillis(1) to true, Duration.ofDays(30) to true)
        states.forEach { (state, assignment) ->
            ages.forEach { (age, overdue) ->
                person.set("$assignment, last_success_at = ?", Timestamp.from(now - age))
                assertEquals(overdue, shown(person)["overdue"], "$state $age")
            }
            person.set("$assignment, last_success_at = NULL")
            assertEquals(false, shown(person)["overdue"], "$state 성공한 적 없음")
        }
    }

    @Test
    fun `다음 자동 저장은 이어져 있고 저장 중이 아닐 때만 있고 지난 때도 그대로다`() {
        val person = bed.connected(7602)
        listOf(now + Duration.ofHours(17), now, now - Duration.ofDays(2)).forEach { next ->
            person.set("state = 'linked', reason = NULL, claim_id = NULL, claimed_until = NULL, next_save_at = ?", Timestamp.from(next))
            assertEquals(next.toString(), shown(person)["next_auto_save_at"], "이어짐 $next")
            person.set("reason = 'rate_limited', failures = 3")
            assertEquals(next.toString(), shown(person)["next_auto_save_at"], "실패함 $next")
            person.set("claim_id = gen_random_uuid(), claimed_until = ?", Timestamp.from(now))
            assertEquals(listOf(false, "interrupted", next.toString()), listOf("saving", "reason", "next_auto_save_at").map { shown(person)[it] }, "끊김 $next")
            person.set("claimed_until = ?", Timestamp.from(now + Duration.ofMillis(1)))
            assertEquals(listOf(true, null), listOf("saving", "next_auto_save_at").map { shown(person)[it] }, "저장 중 $next")
            person.set("state = 'stopped', reason = 'became_public', claim_id = NULL, claimed_until = NULL")
            assertEquals(listOf("stopped", null), listOf("state", "next_auto_save_at").map { shown(person)[it] }, "멈춤 $next")
        }
        assertTrue(shown(person).containsKey("next_auto_save_at"), "null 이어도 칸은 있다")
    }

    @Test
    fun `앞의 칸은 그대로이고 눌러서 받은 답에도 두 칸이 있다`() {
        val person = bed.connected(7603)
        person.set("last_success_at = ?", Timestamp.from(now - Duration.ofDays(3)))
        val names = setOf("link_id", "repository_name", "private", "state", "reason", "saving", "last_success_at", "last_attempt_at", "next_manual_save_at", "settings_url", "overdue", "next_auto_save_at")
        assertEquals(names, shown(person).keys)
        val waiting = mutableListOf<Runnable>()
        seat.execute = { waiting += it }
        val response = seat.perform(post("$path/save").contentType("application/json").content("""{"link_id":"${person.row()!!["link_id"]}"}""").cookie(person.cookie))
        assertEquals(202, response.status, response.contentAsString)
        val link = (bodyOf(response)["data"] as Map<*, *>)["link"] as Map<*, *>
        assertEquals(names, link.keys)
        assertEquals(listOf(true, true, null), listOf("saving", "overdue", "next_auto_save_at").map { link[it] })
        waiting.single().run()
        assertEquals(listOf(false, false, GitRecordContractBed.nextMorning(now).toString()), listOf("saving", "overdue", "next_auto_save_at").map { shown(person)[it] })
    }

    @Test
    fun `실제 앱의 예약은 일을 넘기고 돌아오며 때가 된 연결을 저장한다`() {
        val person = bed.connected(7604, Instant.now() - Duration.ofMinutes(1))
        val task = bed.base.application.context.getBean(ScheduledAnnotationBeanPostProcessor::class.java).scheduledTasks.map { it.task }.filterIsInstance<FixedDelayTask>()
            .single { it.initialDelayDuration == Duration.ofMinutes(1) && it.intervalDuration == Duration.ofMinutes(5) }
        bed.base.Held().use { held ->
            task.runnable.run()
            held.awaitArrived(1)
            assertNotNull(person.row()!!["claim_id"], "예약의 스레드가 저장이 끝나기를 기다렸다")
        }
        person.finish()
        assertTrue(bed.uploaded(person))
        assertEquals(listOf("linked", null), listOf("state", "reason").map { person.row()!![it] })
    }
}
