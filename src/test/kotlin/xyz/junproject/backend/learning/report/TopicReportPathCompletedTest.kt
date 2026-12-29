package xyz.junproject.backend.learning.report

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.report.ReportFixture.LEARNER_MARK
import xyz.junproject.backend.learning.report.ReportFixture.OUTSIDE
import xyz.junproject.backend.learning.report.ReportFixture.PLAIN
import xyz.junproject.backend.learning.report.ReportFixture.PLAIN_OTHER
import xyz.junproject.backend.learning.report.ReportFixture.READING
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.usecase.NewVisitorLimit
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.usecase.StudyService
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * ② 단계 학습 콘텐츠가 없는 주제 — 보고를 조회할 때 기록에서 계산해 채우는 `path_completed`(설계 3절 · 4절 · 5.3 · 6절 · 9절의 T-I7e · T-I7g ·
 * T-I9a · T-I9b · T-I8a(②) · T-I8b · T-I12(②) · T-I13 · T-I13b ~ g · T-I3c(②) · T-I3d · T-I2(②) · T-I6 · T-I10(②) · T-I11(②)).
 * 설계 9절: ②의 시각은 API 로 만들지 않는다 — 시도 · 채점 줄을 정한 낸 시각으로 가짜 기록에 직접 심고, 조회의 시각은 시계로 정한다.
 */
@SpringBootTest(
    properties = [
        "study.db.url=jdbc:postgresql://127.0.0.1:1/study",
        "study.db.user=study",
        "study.db.password=unused",
        "management.health.redis.enabled=false",
    ],
)
@Import(TopicReportPathCompletedTest.Fakes::class)
@DirtiesContext
class TopicReportPathCompletedTest {

    companion object {
        val world = ReportWorld()

        @JvmStatic @AfterAll
        fun closeLogs() = world.logs.close()

        /** 첫날 한국 2026-12-20 09:00 — 시도를 심는 기본 시각 */
        val SEEDED: Instant = Instant.parse("2026-12-20T00:00:00Z")
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary fun pathReportNotes(): NoteSourcePort = world.notes
        @Bean @Primary fun pathReportRequestLog(): RequestLog = world.logs.requestLog
        @Bean @Primary fun pathReportClock(): Clock = world.clock
        @Bean @Primary fun pathReportProgress(): StudyProgressService = world.progress
        @Bean @Primary fun pathReportStudy(newVisitorLimit: NewVisitorLimit): StudyService = world.studyService(newVisitorLimit)
    }

    @Autowired private lateinit var context: WebApplicationContext
    @Autowired private lateinit var treeService: TreeService

    private lateinit var client: ReportClient

    @BeforeEach
    fun prepare() {
        world.reset()
        world.install(treeService, ReportFixture.baseFiles())
        client = ReportClient(MockMvcBuilders.webAppContextSetup(context).build(), world)
    }

    private fun instantOf(value: Any?): Instant = Instant.parse(value as String)
    private fun versionOf(topic: String, sha: String = world.notes.head) = ReportFixture.questionVersion(ReportFixture.questionsAt(world.notes, sha, topic))

    /** 보고 조회의 data — 200 이어야 한다 */
    private fun reportData(cookie: Cookie?, vararg params: Pair<String, String>): Map<String, Any?> = client.data(client.reports(cookie, *params), "보고 조회")

    // ── T-I7 · 언제 생기나 ─────────────────────────────────

    @Test
    fun `T-I7e 채점 · 학습 경로 조회 · 제안 · 읽음 표시는 보고를 만들지 않는다 — 학습 콘텐츠가 없는 주제를 위키로 끝낸 직후에도 보고는 조회 때 생긴다`() {
        // 고장 내기: 채점 경로(QuizService.grade)나 학습 경로 조회에 채우기를 붙이면 조회 전에 study report saved 가 찍히고 created_at 이 조회 시각이 아니어서 빨강
        val cookie = world.loggedIn(world.knownVisitor().first)
        val mark = world.logMark()
        // 단계 학습의 제안(채점 제안의 저장 — 가짜 Claude) — 위키 채점보다 먼저(밀린 복습이 새 절의 예측을 잠근다)
        client.predictAndContrast(RetrieveFixture.TOPIC, RetrieveFixture.ALPHA.order, cookie)
        val studyAttempt = UUID.randomUUID()
        client.ok(client.answer(RetrieveFixture.TOPIC, "Q1", cookie, studyAttempt), "Q1 의 답")
        val suggestionsBefore = world.grader.calls.get()
        client.suggest(studyAttempt, cookie)
        assertEquals(suggestionsBefore + 1, world.grader.calls.get(), "준비: 채점 제안이 Claude 를 부르지 않았다")
        listOf(1, 2).forEach { number ->
            val attemptId = UUID.randomUUID()
            client.ok(client.quizAnswer(PLAIN, number, cookie, attemptId), "위키 답 $number")
            client.ok(client.quizGrade(attemptId, "CORRECT", cookie), "위키 채점 $number")
        }
        assertEquals("completed", client.topicStateOnPath(cookie, PLAIN), "준비: 위키로 끝냈다")
        client.ok(client.paths(cookie), "경로 목록")
        client.ok(client.history(cookie), "히스토리")
        client.ok(client.reviewToday(cookie), "오늘의 복습")
        client.ok(client.markReading(READING, cookie), "읽음 표시")
        val beforeQuery = world.linesSince(mark)
        assertFalse(beforeQuery.any { it.contains("study report") }, "조회 전에 보고를 판정 · 저장했다: ${beforeQuery.filter { it.contains("study report") }}")

        world.clock.advance(Duration.ofHours(2))
        val queriedAt = world.clock.instant()
        val reports = client.reportList(cookie)
        assertEquals(listOf(PLAIN), reports.map { it["topic"] }, "조회가 채운 보고: $reports")
        assertEquals("path_completed", reports.single()["kind"])
        assertEquals(queriedAt, instantOf(reports.single()["created_at"]), "보고는 조회 때 생겨야 한다(created_at = 조회 시각)")
    }

    @Test
    fun `T-I7g 학습 콘텐츠가 없는 경로 퀴즈 주제를 끝낸 방문자의 조회에 path_completed 가 하나 실리고 끝내지 않은 · 경로 밖 · reading 주제는 실리지 않는다`() {
        // 고장 내기: 종류가 QUIZ 이고 COMPLETED 인 주제만 고르는 거르기를 빼면 다른 주제가 실려 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, PLAIN, SEEDED)
        world.seedAttempt(visitor, PLAIN_OTHER, 1, SEEDED, Grade.CORRECT)
        world.seedAttempt(visitor, PLAIN_OTHER, 2, SEEDED.plusSeconds(60), Grade.WRONG)
        world.seedCompleted(visitor, OUTSIDE, SEEDED)
        client.ok(client.markReading(READING, cookie), "준비: 읽음 표시")
        assertEquals("completed", client.topicStateOnPath(cookie, READING), "준비: reading 주제를 끝냈다")

        val data = reportData(cookie)
        assertEquals("loaded", data["progress"])
        assertEquals("done", data["completion_check"])
        val reports = client.reportsOf(data)
        assertEquals(1, reports.size, "실린 보고: $reports")
        val report = reports.single()
        assertEquals(PLAIN, report["topic"])
        assertEquals("path_completed", report["kind"])
        assertEquals(versionOf(PLAIN), report["version"], "②의 판 = 질문 집합의 지문(설계 3.4)")
        assertEquals(world.notes.head, report["content_sha"], "②의 content_sha = 트리의 head")
        assertEquals(null, data["next_offset"])
    }

    // ── T-I9 · 두 종류의 경계 ─────────────────────────────

    @Test
    fun `T-I9a 학습 콘텐츠가 있는 주제를 위키로 모두 맞혀 completed 여도 path_completed 가 없고 꼴이 어긋난 학습 콘텐츠의 주제에는 생긴다`() {
        // 고장 내기: ②에서 kindAt 이 AVAILABLE 인 주제를 건너뛰는 줄을 빼면 학습 콘텐츠가 있는 주제에 path_completed 가 생겨 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, RetrieveFixture.TOPIC, SEEDED)
        world.seedCompleted(visitor, StudyFixture.MALFORMED_TOPIC, SEEDED)
        assertEquals("completed", client.topicStateOnPath(cookie, RetrieveFixture.TOPIC), "준비: 학습 경로에서 끝났다")
        assertEquals("completed", client.topicStateOnPath(cookie, StudyFixture.MALFORMED_TOPIC), "준비")

        val reports = client.reportList(cookie)
        assertEquals(listOf(StudyFixture.MALFORMED_TOPIC), reports.map { it["topic"] }, "보고: $reports")
        assertEquals("path_completed", reports.single()["kind"])
    }

    @Test
    fun `T-I9b 트리의 head H0 에 학습 콘텐츠가 없고 지금 판 H1 에 있으면 path_completed 를 content_sha H0 으로 넣는다`() {
        // 고장 내기: ②의 판정에서 layout.sha 대신 currentHead() 를 쓰면 H1 에서 Available 로 보아 보고가 없어 빨강
        val topic = ReportFixture.LATE_STUDY
        val withStudy = RetrieveFixture.files(topic, RetrieveFixture.study(topic))
        val headZero = world.install(treeService, ReportFixture.baseFiles() + withStudy.filterKeys { !it.endsWith("/4-study.md") })
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, topic, SEEDED)
        // H1 — 학습 콘텐츠가 더해진 판. 지금 판의 표시만 옮기고 트리는 H0 그대로
        val headOne = ReportFixture.freshSha()
        world.notes.commit(headOne, mapOf("$topic/4-study.md" to withStudy.getValue("$topic/4-study.md")), workingTree = false, moveHead = true)
        assertEquals(headOne, world.notes.currentHead(), "준비")
        assertEquals(true, client.data(client.studyTopic(cookie, topic), "준비")["available"], "준비: H1 에서는 학습 콘텐츠가 있다")

        val reports = client.reportList(cookie)
        val report = reports.singleOrNull { it["topic"] == topic } ?: fail("H0 의 판정으로 path_completed 가 생겨야 한다: $reports")
        assertEquals("path_completed", report["kind"])
        assertEquals(headZero, report["content_sha"], "판정의 head 는 트리의 head 하나")
        assertEquals(versionOf(topic, headZero), report["version"])
    }

    // ── T-I8 · 한 줄뿐 ─────────────────────────────────────

    @Test
    fun `T-I8a 보고 조회를 세 번 불러도 path_completed 는 하나이고 report_id 와 created_at 이 같다`() {
        // 고장 내기: 가짜 저장소의 UNIQUE 와 이미 있는 키 읽기를 함께 빼면 줄이 늘어 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, PLAIN, SEEDED)
        val firstAt = world.clock.instant()
        val first = client.pathCompleted(cookie).single()
        repeat(2) {
            world.clock.advance(Duration.ofMinutes(10))
            val again = client.pathCompleted(cookie)
            assertEquals(1, again.size, "되풀이 조회의 보고: $again")
            assertEquals(first["report_id"], again.single()["report_id"])
            assertEquals(first["created_at"], again.single()["created_at"])
        }
        assertEquals(firstAt, instantOf(first["created_at"]))
    }

    @Test
    fun `T-I8b 끝낸 뒤 조회 · 복습에서 틀림 · 조회 · 다시 맞음 · 조회 · 다른 주제의 글만 바뀐 head 의 조회에서 보고는 내내 하나이고 내용이 그대로다`() {
        // 고장 내기: ②의 판을 질문 지문 대신 커밋 SHA 로 바꾸면 다른 주제의 글만 바뀐 head 에서 보고가 둘이 되어 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, PLAIN, SEEDED)
        val first = client.pathCompleted(cookie).single()

        world.clock.advance(Duration.ofDays(1))
        world.seedAttempt(visitor, PLAIN, 1, world.clock.instant(), Grade.WRONG)
        assertEquals("in_progress", client.topicStateOnPath(cookie, PLAIN), "준비: 틀림으로 끝냄이 사라졌다")
        assertEquals(listOf(first), client.pathCompleted(cookie), "끝냄이 사라진 동안의 조회가 보고를 바꿨다")

        world.clock.advance(Duration.ofDays(1))
        world.seedAttempt(visitor, PLAIN, 1, world.clock.instant(), Grade.CORRECT)
        assertEquals("completed", client.topicStateOnPath(cookie, PLAIN), "준비: 다시 끝냈다")
        assertEquals(listOf(first), client.pathCompleted(cookie), "같은 판에서 끝냄이 다시 성립했는데 보고가 늘거나 바뀌었다")

        world.clock.advance(Duration.ofHours(1))
        world.commit(treeService, mapOf("$PLAIN_OTHER/2-summary.md" to "# 요약\n\n다른 주제의 글만 고친 판\n"))
        assertEquals("completed", client.topicStateOnPath(cookie, PLAIN), "준비")
        assertEquals(listOf(first), client.pathCompleted(cookie), "다른 주제의 글만 바뀐 head 에서 보고가 늘었다")
    }

    // ── T-I12 · 판이 바뀌면 새 보고 ───────────────────────

    @Test
    fun `T-I12 질문이 하나 더해진 head 에서 그 질문을 맞힌 뒤 조회하면 보고가 둘이고 옛 보고의 칸은 그대로다`() {
        // 고장 내기: 이미 있는 키를 (방문자 · 주제 · 종류)로만 보면(판을 빼면) 새 판의 보고가 생기지 않아 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, PLAIN, SEEDED)
        val first = client.pathCompleted(cookie).single()

        world.clock.advance(Duration.ofDays(1))
        val added = world.commit(treeService, mapOf("$PLAIN/1-question.md" to ReportFixture.questionsText(PLAIN, 3),
            "$PLAIN/3-answer.md" to ReportFixture.answersText(PLAIN, 3)))
        assertEquals(listOf(first), client.pathCompleted(cookie), "새 질문을 맞히기 전에 보고가 생겼다")
        world.seedAttempt(visitor, PLAIN, 3, world.clock.instant(), Grade.CORRECT)
        world.clock.advance(Duration.ofMinutes(5))

        val reports = client.pathCompleted(cookie)
        assertEquals(2, reports.size, "판이 바뀐 뒤의 보고: $reports")
        val second = reports.single { it["report_id"] != first["report_id"] }
        assertEquals(versionOf(PLAIN, added), second["version"])
        assertNotEquals(first["version"], second["version"])
        assertEquals(added, second["content_sha"])
        assertEquals(first, reports.single { it["report_id"] == first["report_id"] }, "옛 보고가 바뀌었다")
    }

    @Test
    fun `T-I12 질문이 하나 빠지기만 한 head 에서 쓰기 없이 조회해도 새 판의 보고가 생겨 둘이다`() {
        // 고장 내기: 판을 질문 지문이 아니라 질문 수로 세거나 첫 보고 뒤로 채우기를 멈추면 둘째 보고가 없어 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.commit(treeService, mapOf("$PLAIN/1-question.md" to ReportFixture.questionsText(PLAIN, 3),
            "$PLAIN/3-answer.md" to ReportFixture.answersText(PLAIN, 3)))
        world.seedCompleted(visitor, PLAIN, SEEDED)
        val first = client.pathCompleted(cookie).single()

        world.clock.advance(Duration.ofDays(1))
        val removed = world.commit(treeService, mapOf("$PLAIN/1-question.md" to ReportFixture.questionsText(PLAIN, 2),
            "$PLAIN/3-answer.md" to ReportFixture.answersText(PLAIN, 2)))
        assertEquals("completed", client.topicStateOnPath(cookie, PLAIN), "준비: 질문이 빠져도 끝나 있다")
        val reports = client.pathCompleted(cookie)
        assertEquals(2, reports.size, "질문이 빠진 판의 보고: $reports")
        val second = reports.single { it["report_id"] != first["report_id"] }
        assertEquals(versionOf(PLAIN, removed), second["version"])
        assertEquals(first, reports.single { it["report_id"] == first["report_id"] }, "옛 보고가 바뀌었다")
    }

    // ── T-I13 · 끝낸 시각과 수치 ─────────────────────────

    @Test
    fun `T-I13 completed_at 은 히스토리의 끝낸 시각과 같고 created_at 은 조회 시각이며 수치는 끝낸 시각까지의 시도만 센다`() {
        // 고장 내기: ②의 "끝낸 시각까지만" 거르기를 빼면 채점 전 시도가 attempts 에 들어 빨강
        world.clock.instant = Instant.parse("2026-12-10T00:00:00Z")
        val (cookie, visitor) = world.knownVisitor()
        val q1Wrong = Instant.parse("2026-12-10T14:59:00Z")          // 한국 12-10 23:59
        val q1Correct = Instant.parse("2026-12-10T15:01:00Z")        // 한국 12-11 00:01 — 자정 뒤
        val q2Partial = Instant.parse("2026-12-11T01:00:00Z")        // 한국 12-11 10:00
        val lastCorrect = Instant.parse("2026-12-11T14:58:00Z")      // 한국 12-11 23:58 — 자정 2분 전
        val ungraded = Instant.parse("2026-12-11T15:05:00Z")         // 한국 12-12 00:05 — 채점 전
        world.seedAttempt(visitor, PLAIN, 1, q1Wrong, Grade.WRONG)
        world.seedAttempt(visitor, PLAIN, 1, q1Correct, Grade.CORRECT)
        world.seedAttempt(visitor, PLAIN, 2, q2Partial, Grade.PARTIAL)
        world.seedAttempt(visitor, PLAIN, 2, lastCorrect, Grade.CORRECT)
        world.seedAttempt(visitor, PLAIN, 2, ungraded, null)
        world.clock.instant = lastCorrect.plus(Duration.ofDays(3))
        val queriedAt = world.clock.instant()

        val report = client.pathCompleted(cookie).single()
        val metrics = client.metricsOf(report)
        assertEquals(lastCorrect, instantOf(metrics["completed_at"]), "completed_at = 마지막 맞음의 낸 시각")
        assertEquals(queriedAt, instantOf(report["created_at"]), "created_at = 넣은 때(조회 시각)")
        @Suppress("UNCHECKED_CAST")
        val historyDays = client.data(client.history(cookie, days = 7), "히스토리")["days"] as List<Map<String, Any?>>
        @Suppress("UNCHECKED_CAST")
        val completedDay = historyDays.single { day -> (day["completed"] as List<Map<String, Any?>>).any { it["topic"] == PLAIN } }["date"]
        assertEquals(ReviewSchedule.dateOf(lastCorrect).toString(), completedDay, "히스토리의 끝낸 날과 보고의 끝낸 시각의 한국 날짜가 다르다")
        assertEquals(1, metrics["schema"])
        assertEquals(2, metrics["questions_total"])
        assertEquals(0, metrics["first_try_correct"])
        assertEquals(listOf(
            mapOf("question" to "Q1", "attempts" to 2, "graded" to 2, "first_grade" to "WRONG", "wrong" to 1, "partial" to 0),
            mapOf("question" to "Q2", "attempts" to 2, "graded" to 2, "first_grade" to "PARTIAL", "wrong" to 0, "partial" to 1),
        ), metrics["questions"], "채점 전 시도(끝낸 시각 뒤)는 세지 않는다")
        assertEquals(q1Wrong, instantOf(metrics["started_at"]))
        assertEquals(2, metrics["active_days"], "자정 앞뒤(한국 12-10 · 12-11)를 둘로 세고 끝낸 뒤의 날(12-12)은 세지 않는다")
    }

    @Test
    fun `T-I13b 두 읽기 사이에 더 늦은 틀림 채점이 생기면 읽은 한 벌에서 끝냄이 아니어서 넣지 않고 completion_check 는 done 이며 다음 조회도 넣지 않는다`() {
        // 고장 내기: 끝냄을 한 벌이 아니라 앞의 접은 기록으로 판정하게 되돌리면 끝나지 않은 기록으로 보고가 들어가 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, PLAIN, SEEDED)
        world.records.beforeTopicRead = { _, topic ->
            if (topic == PLAIN) {
                world.records.beforeTopicRead = null
                world.seedAttempt(visitor, PLAIN, 2, SEEDED.plus(Duration.ofHours(1)), Grade.WRONG)
            }
        }
        val mark = world.logMark()
        val first = reportData(cookie)
        assertEquals(null, world.records.beforeTopicRead, "준비: 고리가 돌지 않았다 — 채우기가 그 주제의 시도를 읽지 않았다")
        assertEquals(emptyList<Any?>(), client.reportsOf(first), "한 벌에서 끝냄이 아닌데 보고를 넣었다")
        assertEquals("done", first["completion_check"], "끝냄이 풀린 후보는 빠진 보고가 아니다 — done")
        val lines = world.linesSince(mark)
        assertTrue(lines.any { it.startsWith("INFO") && it.contains("study report skipped reason=not_completed topic=$PLAIN") }, "reason=not_completed 의 info 가 없다: $lines")
        assertFalse(lines.any { it.startsWith("ERROR") || it.contains("fill skipped") }, "끝냄이 풀린 것을 실패로 적었다: $lines")
        assertEquals("in_progress", client.topicStateOnPath(cookie, PLAIN), "준비")
        assertEquals(emptyList<Any?>(), client.reportList(cookie), "끝나 있지 않은데 다음 조회가 넣었다")
    }

    @Test
    fun `T-I13c 두 읽기 사이에 같은 낸 시각 · 더 큰 시도 번호의 틀림 채점이 생기면 읽은 한 벌에서 끝냄이 아니어서 넣지 않고 completion_check 는 done 이다`() {
        // 고장 내기: 한 벌의 접기에서 같은 낸 시각을 시도 번호로 가르지 않으면(또는 오름차순이면) 맞음이 마지막으로 남아 보고가 들어가 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, PLAIN, SEEDED)
        val q2At = SEEDED.plusSeconds(60)                        // seedCompleted 의 둘째 질문 낸 시각
        val q2Correct = world.fake.attempts.values.single { it.topicPath == PLAIN && it.questionNumber == 2 }.attemptId
        // 접기는 같은 낸 시각이면 시도 번호의 글자 차례로 마지막을 정한다 — 이것은 어떤 번호보다 뒤다
        val laterId = UUID.fromString("ffffffff-ffff-4fff-bfff-ffffffffffff")
        assertTrue(laterId.toString() > q2Correct.toString(), "준비")
        world.records.beforeTopicRead = { _, topic ->
            if (topic == PLAIN) {
                world.records.beforeTopicRead = null
                world.seedAttempt(visitor, PLAIN, 2, q2At, Grade.WRONG, attemptId = laterId)
            }
        }
        val mark = world.logMark()
        val first = reportData(cookie)
        assertEquals(null, world.records.beforeTopicRead, "준비: 고리가 돌지 않았다 — 채우기가 그 주제의 시도를 읽지 않았다")
        assertEquals(emptyList<Any?>(), client.reportsOf(first), "한 벌에서 끝냄이 아닌데 보고를 넣었다")
        assertEquals("done", first["completion_check"])
        val lines = world.linesSince(mark)
        assertTrue(lines.any { it.startsWith("INFO") && it.contains("study report skipped reason=not_completed topic=$PLAIN") }, "reason=not_completed 의 info 가 없다: $lines")
        assertEquals("in_progress", client.topicStateOnPath(cookie, PLAIN), "준비: 같은 시각 · 큰 번호의 틀림이 마지막 채점이어야 한다")
        assertEquals(emptyList<Any?>(), client.reportList(cookie), "끝나 있지 않은데 다음 조회가 넣었다")
    }

    @Test
    fun `T-I13d 두 읽기 사이에 같은 낸 시각 · 같은 채점(CORRECT)의 시도가 하나 더 생기면 들어간 보고의 끝낸 시각과 수치가 읽은 한 벌 그대로다`() {
        // 고장 내기: 수치를 한 벌에서 세지 않고 주제의 시도를 다시 읽어 세게 되돌리면(둘째 읽기 사이에 하나 더 심는 고리) 수치가 끝냄을 정한 한 벌과 달라 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, PLAIN, SEEDED)
        val q2At = SEEDED.plusSeconds(60)
        world.records.beforeTopicRead = { _, topic ->
            if (topic == PLAIN) {
                world.records.beforeTopicRead = null
                world.seedAttempt(visitor, PLAIN, 2, q2At, Grade.CORRECT)
                // 한 벌을 읽은 뒤에 생기는 시도 — 들어간 보고의 어디에도 세지 않아야 한다
                world.records.afterTopicRead = { _, afterTopic ->
                    if (afterTopic == PLAIN) {
                        world.records.afterTopicRead = null
                        world.seedAttempt(visitor, PLAIN, 1, q2At, Grade.CORRECT)
                    }
                }
            }
        }
        val topicReadsBefore = world.fake.calls.count { it == "attemptsOfTopic" }
        val first = reportData(cookie)
        assertEquals(null, world.records.beforeTopicRead, "준비: 고리가 돌지 않았다 — 채우기가 그 주제의 시도를 읽지 않았다")
        assertEquals(null, world.records.afterTopicRead, "준비: 읽은 뒤의 고리가 돌지 않았다")
        assertEquals(1, world.fake.calls.count { it == "attemptsOfTopic" } - topicReadsBefore, "그 주제의 시도는 한 번만 읽는다")
        assertEquals("done", first["completion_check"])
        val report = client.reportsOf(first).single()
        val metrics = client.metricsOf(report)
        assertEquals(q2At, instantOf(metrics["completed_at"]), "completed_at = 한 벌의 마지막 맞음의 낸 시각")
        assertEquals(listOf(
            mapOf("question" to "Q1", "attempts" to 1, "graded" to 1, "first_grade" to "CORRECT", "wrong" to 0, "partial" to 0),
            mapOf("question" to "Q2", "attempts" to 2, "graded" to 2, "first_grade" to "CORRECT", "wrong" to 0, "partial" to 0),
        ), metrics["questions"], "수치는 끝냄을 정한 한 벌(읽기 사이에 생긴 Q2 하나는 들고 읽은 뒤에 생긴 Q1 하나는 없음)과 같아야 한다")
    }

    @Test
    fun `T-I13e 두 읽기 사이에 더 늦은 맞음 채점이 생기면 읽은 한 벌의 끝낸 시각으로 보고가 들어가고 히스토리의 끝낸 날과 같다`() {
        // 고장 내기: 끝낸 시각을 앞의 접은 기록에서 가져오게 되돌리면 completed_at 이 앞의 시각이어서 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, PLAIN, SEEDED)
        val laterCorrect = SEEDED.plus(Duration.ofHours(30))           // 다른 한국 날짜
        world.records.beforeTopicRead = { _, topic ->
            if (topic == PLAIN) {
                world.records.beforeTopicRead = null
                world.seedAttempt(visitor, PLAIN, 2, laterCorrect, Grade.CORRECT)
            }
        }
        val first = reportData(cookie)
        assertEquals(null, world.records.beforeTopicRead, "준비: 고리가 돌지 않았다 — 채우기가 그 주제의 시도를 읽지 않았다")
        assertEquals("done", first["completion_check"])
        val metrics = client.metricsOf(client.reportsOf(first).single())
        assertEquals(laterCorrect, instantOf(metrics["completed_at"]), "completed_at = 한 벌의 마지막 맞음의 낸 시각")
        assertEquals(2, (metrics["questions"] as List<*>).filterIsInstance<Map<*, *>>().single { it["question"] == "Q2" }["attempts"])
        @Suppress("UNCHECKED_CAST")
        val historyDays = client.data(client.history(cookie, days = 7), "히스토리")["days"] as List<Map<String, Any?>>
        @Suppress("UNCHECKED_CAST")
        val completedDay = historyDays.single { day -> (day["completed"] as List<Map<String, Any?>>).any { it["topic"] == PLAIN } }["date"]
        assertEquals(ReviewSchedule.dateOf(laterCorrect).toString(), completedDay, "히스토리의 끝낸 날과 보고의 끝낸 시각의 한국 날짜가 다르다")
    }

    @Test
    fun `T-I13f 후보를 고른 읽기 직후에 마지막 질문이 맞음이 되면 이번 조회는 보고 없이 done 이고 다음 조회가 그 보고를 채운다`() {
        // 고장 내기: 한 번 done 이었던 방문자를 다음 조회에서 다시 보지 않게 하면(채운 방문자를 기억해 건너뜀) 둘째 조회에 보고가 없어 빨강
        val (cookie, visitor) = world.knownVisitor()
        val lastCorrect = SEEDED.plusSeconds(60)
        world.seedAttempt(visitor, PLAIN, 1, SEEDED, Grade.CORRECT)
        world.records.afterFoldedRead = {
            world.records.afterFoldedRead = null
            world.seedAttempt(visitor, PLAIN, 2, lastCorrect, Grade.CORRECT)
        }
        val first = reportData(cookie)
        assertEquals(null, world.records.afterFoldedRead, "준비: 고리가 돌지 않았다 — 접은 기록을 읽지 않았다")
        assertEquals("done", first["completion_check"], "후보를 고른 시점에 끝나 있던 주제 가운데 빠진 것은 없다")
        assertEquals(emptyList<Any?>(), client.reportsOf(first), "후보를 고른 뒤에 끝난 주제가 이번 응답에 있다")

        val second = reportData(cookie)
        assertEquals("done", second["completion_check"])
        val report = client.reportsOf(second).single()
        assertEquals(PLAIN, report["topic"])
        assertEquals(lastCorrect, instantOf(client.metricsOf(report)["completed_at"]))
    }

    @Test
    fun `T-I13g 같은 낸 시각의 두 시도에서 first_grade 는 심은 차례가 아니라 시도 번호의 글자 차례로 앞선 것의 채점이다`() {
        // 고장 내기: 가짜의 attemptsOfTopic 을 낸 시각으로만 정렬하게 되돌리면 먼저 심은 WRONG 이 first_grade 가 되어 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.seedAttempt(visitor, PLAIN, 1, SEEDED, Grade.WRONG, attemptId = UUID.fromString("ffffffff-ffff-4fff-bfff-fffffffffff7"))
        world.seedAttempt(visitor, PLAIN, 1, SEEDED, Grade.CORRECT, attemptId = UUID.fromString("00000000-0000-4000-8000-000000000007"))
        world.seedCompleted(visitor, PLAIN, SEEDED.plus(Duration.ofHours(1)))
        val metrics = client.metricsOf(client.pathCompleted(cookie).single())
        assertEquals(mapOf("question" to "Q1", "attempts" to 3, "graded" to 3, "first_grade" to "CORRECT", "wrong" to 1, "partial" to 0),
            (metrics["questions"] as List<*>).first())
        assertEquals(2, metrics["first_try_correct"])
    }

    // ── T-I3 · 실패해도 목록은 낸다 ─────────────────────

    @Test
    fun `T-I3c 채우기의 계산이 런타임 예외를 던져도 조회는 200 이고 이미 있는 보고를 싣고 completion_check 가 skipped 이며 다음 조회가 다시 채운다`() {
        // 고장 내기: 채우기의 Exception 잡기를 빼면 GET /reports 가 500 이어서 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, PLAIN_OTHER, SEEDED)
        val existing = client.pathCompleted(cookie).single()
        world.seedCompleted(visitor, PLAIN, SEEDED.plus(Duration.ofHours(1)))
        world.records.beforeTopicRead = { _, topic -> if (topic == PLAIN) throw IllegalStateException("fill computation failure (fake)") }
        val mark = world.logMark()
        val response = client.reports(cookie)
        world.records.beforeTopicRead = null

        val data = client.data(response, "채우기가 실패한 조회")
        assertEquals("skipped", data["completion_check"])
        assertEquals("loaded", data["progress"])
        assertEquals(listOf(existing), client.reportsOf(data), "이미 있는 보고를 그대로 실어야 한다")
        val lines = world.linesSince(mark)
        assertTrue(lines.any { it.startsWith("ERROR") && it.contains("study report failed") && it.contains("kind=path_completed") && it.contains("topic=$PLAIN") },
            "② 계산 실패의 ERROR 가 없다: $lines")

        val again = reportData(cookie)
        assertEquals("done", again["completion_check"])
        assertEquals(setOf(PLAIN, PLAIN_OTHER), client.reportsOf(again).map { it["topic"] }.toSet(), "다음 조회가 다시 채우지 않았다")
    }

    @Test
    fun `T-I3d 글 저장소 장애에서 보고 조회는 200 이고 이미 있는 보고를 싣고 completion_check 가 skipped 이며 WARN 한 줄이다`() {
        // 고장 내기: 채우기의 content_unavailable 을 503 으로 올리면 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, PLAIN, SEEDED)
        val existing = client.pathCompleted(cookie).single()

        world.commit(treeService, mapOf("$PLAIN_OTHER/2-summary.md" to "# 요약\n\n새 판\n"))
        world.notes.failingPaths += "$PLAIN_OTHER/1-question.md"
        val mark = world.logMark()
        val data = reportData(cookie)
        assertEquals("loaded", data["progress"])
        assertEquals("skipped", data["completion_check"])
        assertEquals(listOf(existing), client.reportsOf(data))
        val warnings = world.linesSince(mark).filter { it.startsWith("WARN") && it.contains("learning reports fill skipped reason=content_unavailable") }
        assertEquals(1, warnings.size, "WARN 한 줄: ${world.linesSince(mark)}")
    }

    // ── T-I2 · T-I6 · 기존 응답은 그대로 ─────────────────

    @Test
    fun `T-I2 같은 방문자의 학습 경로 · 히스토리 · 오늘의 복습 응답이 보고가 채워지기 전과 뒤에 글자까지 같다`() {
        // 고장 내기: groupsOf · topicProgress 가 topic_report 를 읽어 completed 를 정하게 하면 채운 뒤의 응답이 달라 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, PLAIN, world.clock.instant().minus(Duration.ofDays(2)))
        world.seedAttempt(visitor, PLAIN_OTHER, 1, world.clock.instant().minus(Duration.ofDays(1)), Grade.PARTIAL)
        val calls: List<Pair<String, () -> MockHttpServletResponse>> = listOf(
            "/api/learning/paths" to { client.paths(cookie) },
            "/api/learning/path" to { client.path(cookie) },
            "/api/learning/history" to { client.history(cookie, days = 7) },
            "/api/review/today" to { client.reviewToday(cookie) },
        )
        val before = calls.map { (name, call) -> name to client.text(client.ok(call(), name)) }
        assertEquals(1, client.pathCompleted(cookie).size, "준비: 조회가 보고를 채웠다")
        val after = calls.map { (name, call) -> name to client.text(client.ok(call(), name)) }
        assertEquals(before, after, "보고가 생긴 뒤 기존 응답이 달라졌다")
    }

    @Test
    fun `T-I6 보고가 있는 방문자의 기존 API 몸에 report 낱말의 칸이 없다`() {
        // 고장 내기: 기존 응답(경로 · 히스토리 · 주제 · 내 기록)에 보고의 칸을 더하면 빨강
        val (cookie, visitor) = world.knownVisitor()
        client.finish(RetrieveFixture.TOPIC, cookie)           // 먼저 — 밀린 복습이 있으면 새 절의 예측이 잠긴다(S4)
        world.seedCompleted(visitor, PLAIN, SEEDED)
        val kinds = client.reportList(cookie).map { it["kind"] }.toSet()
        assertEquals(setOf("path_completed", "study_done"), kinds, "준비: 두 종류의 보고가 있어야 한다")
        listOf(
            "/api/learning/paths" to client.paths(cookie),
            "/api/learning/path" to client.path(cookie),
            "/api/learning/history" to client.history(cookie),
            "/api/study/topic" to client.studyTopic(cookie, RetrieveFixture.TOPIC),
            "/api/quiz/my-records" to client.myRecords(cookie),
            "/api/review/today" to client.reviewToday(cookie),
        ).forEach { (name, response) ->
            assertEquals(200, response.status, "준비: $name ${client.text(response)}")
            assertFalse(client.text(response).contains("report", ignoreCase = true), "$name 의 몸에 report 가 있다: ${client.text(response).take(1_500)}")
        }
    }

    // ── T-I10 · T-I11 · 내용 ─────────────────────────────

    @Test
    fun `T-I10 학습자의 답과 질문 · 정답 글에 심은 표지가 path_completed 보고 어디에도 없고 metrics 의 칸이 설계의 목록과 같다`() {
        // 고장 내기: questions[] 에 질문 글이나 답 글을 실으면 표지가 보여 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.seedAttempt(visitor, PLAIN, 1, SEEDED, Grade.WRONG)
        world.seedCompleted(visitor, PLAIN, SEEDED.plus(Duration.ofHours(1)))
        assertTrue(world.fake.attempts.values.all { it.answer.contains(LEARNER_MARK) }, "준비: 답에 표지가 없다")
        val questionText = world.notes.history.getValue(world.notes.head to "$PLAIN/1-question.md")
        assertTrue(questionText.contains(ReportFixture.PLAIN_QUESTION_MARK), "준비")

        val response = client.reports(cookie)
        val report = client.reportsOf(client.data(response)).single()
        client.assertNoMarks(client.text(response), listOf(LEARNER_MARK) + ReportFixture.CONTENT_MARKS, "보고 조회의 응답")
        val metrics = client.metricsOf(report)
        assertEquals(ReportFixture.PATH_COMPLETED_KEYS, metrics.keys, "path_completed metrics 의 칸")
        @Suppress("UNCHECKED_CAST")
        (metrics["questions"] as List<Map<String, Any?>>).forEach { assertEquals(ReportFixture.PATH_COMPLETED_QUESTION_KEYS, it.keys, "questions[] 의 칸") }
    }

    @Test
    fun `T-I11 path_completed 를 채우는 조회 동안 채점 제안의 Claude 가짜가 불리지 않는다`() {
        // 고장 내기: 채우기에서 모델을 부르게 하면 부른 수가 늘어 빨강
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, PLAIN, SEEDED)
        val before = world.grader.calls.get()
        assertEquals(1, client.pathCompleted(cookie).size, "준비")
        assertEquals(before, world.grader.calls.get(), "채우는 동안 모델을 불렀다")
    }
}
