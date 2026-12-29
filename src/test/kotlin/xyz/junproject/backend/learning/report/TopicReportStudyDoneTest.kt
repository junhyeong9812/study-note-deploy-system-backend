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
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.usecase.NewVisitorLimit
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.RetrieveFixture.ALPHA
import xyz.junproject.backend.study.RetrieveFixture.BRAVO
import xyz.junproject.backend.study.RetrieveFixture.CHARLIE
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.usecase.StudyService
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * ① 단계 학습 — 통합이 DONE 이 되는 쓰기의 `study_done` 보고(설계 2절 · 5.2 · 6절 · 9절의 T-I7a ~ T-I7d · T-I7f · T-I8a(①) · T-I12(①) ·
 * T-I3a · T-I3f · T-I3g · T-I3c(①) · T-I2(①) · T-I10(①) · T-I11(①) · T-M).
 * 실제 앱의 문맥 위에 가짜 글 저장소 · 가짜 기록 · 시계 · 로그([ReportWorld]). 보고는 `GET /api/learning/reports` 로 본다.
 */
@SpringBootTest(
    properties = [
        "study.db.url=jdbc:postgresql://127.0.0.1:1/study",
        "study.db.user=study",
        "study.db.password=unused",
        "management.health.redis.enabled=false",
    ],
)
@Import(TopicReportStudyDoneTest.Fakes::class)
@DirtiesContext
class TopicReportStudyDoneTest {

    companion object {
        val world = ReportWorld()

        @JvmStatic @AfterAll
        fun closeLogs() = world.logs.close()
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary fun studyDoneReportNotes(): NoteSourcePort = world.notes
        @Bean @Primary fun studyDoneReportRequestLog(): RequestLog = world.logs.requestLog
        @Bean @Primary fun studyDoneReportClock(): Clock = world.clock
        @Bean @Primary fun studyDoneReportProgress(): StudyProgressService = world.progress
        @Bean @Primary fun studyDoneReportStudy(newVisitorLimit: NewVisitorLimit): StudyService = world.studyService(newVisitorLimit)
    }

    @Autowired private lateinit var context: WebApplicationContext
    @Autowired private lateinit var treeService: TreeService

    private lateinit var client: ReportClient
    private val topic = RetrieveFixture.TOPIC
    private val studyA = RetrieveFixture.study()

    @BeforeEach
    fun prepare() {
        world.reset()
        world.install(treeService, ReportFixture.baseFiles())
        client = ReportClient(MockMvcBuilders.webAppContextSetup(context).build(), world)
    }

    private fun instantOf(value: Any?): Instant = Instant.parse(value as String)

    private fun assertNoStudyDone(cookie: Cookie, after: String, response: MockHttpServletResponse) {
        assertEquals(200, response.status, "준비: $after: ${client.text(response)}")
        assertEquals(emptyList<Any?>(), client.studyDone(cookie), "$after 뒤에 study_done 보고가 생겼다")
    }

    // ── T-I7 · 언제 생기나 ─────────────────────────────────

    @Test
    fun `T-I7a 통합의 마지막 질문을 맞음으로 확정한 응답 뒤 study_done 보고가 하나이고 그 앞의 모든 쓰기 뒤에는 0개였다`() {
        // 고장 내기: retrieveWrite 의 전이 판정(studyDoneReport 호출)을 빼면 마지막 확정 뒤 보고가 없어 빨강
        val topic = RetrieveFixture.NEW_QUESTION_TOPIC          // 통합 퀴즈가 Q1 · Q3 — "앞 통합 질문의 확정"이 있다 · ALPHA 의 퀴즈는 새 질문 N1
        val (cookie, _) = world.knownVisitor()
        assertNoStudyDone(cookie, "ALPHA 의 예측", client.predict(topic, ALPHA.order, cookie))
        assertNoStudyDone(cookie, "ALPHA 의 대조", client.contrast(topic, ALPHA.order, cookie, verdict = "DIFFERENT"))
        assertNoStudyDone(cookie, "N1 의 힌트", client.hint(topic, "N1", "$LEARNER_MARK 초안 하나 — 둘로 나눠 한쪽만 만진다", cookie))
        val n1 = UUID.randomUUID()
        assertNoStudyDone(cookie, "N1 의 답", client.answer(topic, "N1", cookie, n1))
        assertNoStudyDone(cookie, "N1 의 확정", client.confirm(n1, listOf(true, true), cookie))
        assertNoStudyDone(cookie, "BRAVO 의 예측", client.predict(topic, BRAVO.order, cookie))
        assertNoStudyDone(cookie, "BRAVO 의 대조", client.contrast(topic, BRAVO.order, cookie))
        assertNoStudyDone(cookie, "CHARLIE 의 예측", client.predict(topic, CHARLIE.order, cookie))
        assertNoStudyDone(cookie, "CHARLIE 의 대조", client.contrast(topic, CHARLIE.order, cookie))
        val q2 = UUID.randomUUID()
        assertNoStudyDone(cookie, "Q2 의 답", client.answer(topic, "Q2", cookie, q2))
        assertNoStudyDone(cookie, "Q2(절 퀴즈)의 확정", client.confirm(q2, listOf(true, true), cookie))
        assertNoStudyDone(cookie, "연결 쓰기", client.connect(topic, cookie))
        val q1 = UUID.randomUUID()
        assertNoStudyDone(cookie, "통합 Q1 의 답", client.answer(topic, "Q1", cookie, q1))
        assertNoStudyDone(cookie, "앞 통합 질문(Q1)의 확정", client.confirm(q1, listOf(true, true, true), cookie))
        val q3 = UUID.randomUUID()
        assertNoStudyDone(cookie, "통합 Q3 의 답", client.answer(topic, "Q3", cookie, q3))
        assertNotEquals("DONE", client.integrationState(cookie, topic), "준비: 마지막 확정 전에 DONE 이다")

        val finishedAt = world.clock.instant()
        client.ok(client.confirm(q3, listOf(true, true), cookie), "통합 Q3 의 확정")
        val reports = client.studyDone(cookie)
        assertEquals(1, reports.size, "마지막 확정 뒤의 study_done 보고: $reports")
        val report = reports.single()
        assertEquals(topic, report["topic"])
        assertEquals(ReportFixture.studyVersion(StudyFixture.SUMMARY, RetrieveFixture.study(topic, quizOfAlpha = "N1")), report["version"], "①의 판은 studyVersion")
        assertEquals(world.notes.head, report["content_sha"], "①의 content_sha 는 판정한 head")
        assertEquals(finishedAt, instantOf(report["created_at"]), "①의 created_at 은 그 쓰기의 시각")
        assertDoesNotThrow({ UUID.fromString(report["report_id"] as String) }, "report_id 가 UUID 가 아니다")
        assertEquals(emptyList<Any?>(), client.pathCompleted(cookie), "학습 콘텐츠가 있는 주제에 path_completed 가 생겼다")
    }

    @Test
    fun `T-I7b 마지막 통합 질문을 ANSWER 의 포기 · RETRY 의 포기 · 둘째 시도의 틀림 확정으로 끝내도 보고가 하나 생긴다`() {
        // 고장 내기: 포기(answer give up) 길의 전이 판정을 빼면 포기로 끝낸 두 방문자에게 보고가 없어 빨강
        val ways: Map<String, (Cookie) -> MockHttpServletResponse> = linkedMapOf(
            "ANSWER 에서 포기" to { cookie -> client.giveUp(topic, "Q3", cookie) },
            "RETRY 에서 포기" to { cookie ->
                val first = UUID.randomUUID()
                client.ok(client.answer(topic, "Q3", cookie, first), "Q3 의 첫 답")
                client.ok(client.confirm(first, listOf(true, false), cookie), "Q3 의 부분 확정")
                assertEquals(emptyList<Any?>(), client.studyDone(cookie), "RETRY 에 보고가 생겼다")
                client.giveUp(topic, "Q3", cookie)
            },
            "둘째 시도의 틀림 확정" to { cookie ->
                val first = UUID.randomUUID()
                client.ok(client.answer(topic, "Q3", cookie, first), "Q3 의 첫 답")
                client.ok(client.confirm(first, listOf(false, true), cookie), "Q3 의 부분 확정")
                val second = UUID.randomUUID()
                client.ok(client.answer(topic, "Q3", cookie, second), "Q3 의 둘째 답")
                assertEquals(emptyList<Any?>(), client.studyDone(cookie), "둘째 시도의 CONFIRM 에 보고가 생겼다")
                client.confirm(second, listOf(false, false), cookie)
            },
        )
        ways.forEach { (way, finishWay) ->
            val (cookie, _) = world.knownVisitor()
            client.reachIntegrationQuiz(topic, cookie)
            assertEquals(emptyList<Any?>(), client.studyDone(cookie), "($way) 통합 퀴즈 전에 보고가 생겼다")
            client.ok(finishWay(cookie), "($way) 끝내는 쓰기")
            assertEquals("DONE", client.integrationState(cookie, topic), "준비: ($way) 통합이 DONE 이 아니다")
            val reports = client.studyDone(cookie)
            assertEquals(1, reports.size, "($way) 보고: $reports")
            assertEquals(ReportFixture.studyVersion(StudyFixture.SUMMARY, studyA), reports.single()["version"], "($way)")
        }
    }

    @Test
    fun `T-I7c 판 A 에서 끝낸 방문자에게 퀴즈 없는 네 단계 절이 더해진 판 B 가 오면 예측 뒤에는 B 의 보고가 없고 대조 뒤에 생기며 A 의 보고는 그대로다`() {
        // 고장 내기: 대조(recordContrast)의 고리를 빼면 READ 의 대조 뒤 B 의 보고가 없어 빨강
        val (cookie, _) = world.knownVisitor()
        client.finish(topic, cookie)
        val first = client.studyDone(cookie).single()
        val versionA = ReportFixture.studyVersion(StudyFixture.SUMMARY, studyA)
        assertEquals(versionA, first["version"])

        world.clock.advance(Duration.ofHours(1))
        val studyB = ReportFixture.studyWithStagedRead(topic)
        world.commit(treeService, mapOf("$topic/4-study.md" to studyB))
        assertNotEquals("DONE", client.integrationState(cookie, topic), "준비: 판 B 에서 DONE 이 풀리지 않았다")

        client.ok(client.predict(topic, StudyFixture.READ.order, cookie), "판 B 의 READ 예측")
        assertEquals(listOf(first), client.studyDone(cookie), "예측 뒤에 B 의 보고가 생겼거나 A 의 보고가 바뀌었다")

        val contrastedAt = world.clock.instant()
        client.ok(client.contrast(topic, StudyFixture.READ.order, cookie), "판 B 의 READ 대조")
        assertEquals("DONE", client.integrationState(cookie, topic), "준비: 대조 뒤 DONE 이 되살아나지 않았다")
        val reports = client.studyDone(cookie)
        assertEquals(2, reports.size, "대조 뒤의 보고: $reports")
        val second = reports.single { it["report_id"] != first["report_id"] }
        val versionB = ReportFixture.studyVersion(StudyFixture.SUMMARY, studyB)
        assertNotEquals(versionA, versionB, "준비")
        assertEquals(versionB, second["version"], "대조가 만든 보고의 판(T-I12 — 둘째 보고의 판이 다르다)")
        assertEquals(contrastedAt, instantOf(second["created_at"]))
        assertEquals(first, reports.single { it["report_id"] == first["report_id"] }, "A 의 보고가 바뀌었다")
    }

    @Test
    fun `T-I7d 판 B 에 퀴즈 있는 절이 더해진 경우 그 절 마지막 질문의 확정 뒤에 B 의 보고가 생긴다`() {
        // 고장 내기: confirm 길의 전이 판정을 빼면 Q4 의 확정 뒤 B 의 보고가 없어 빨강
        val (cookie, _) = world.knownVisitor()
        client.finish(topic, cookie)
        val first = client.studyDone(cookie).single()

        world.clock.advance(Duration.ofHours(1))
        val studyB = ReportFixture.studyWithStagedRead(topic, readQuiz = "Q4")
        world.commit(treeService, mapOf("$topic/4-study.md" to studyB, "$topic/1-question.md" to ReportFixture.QUESTIONS_WITH_Q4,
            "$topic/3-answer.md" to ReportFixture.ANSWERS_WITH_Q4))
        assertNotEquals("DONE", client.integrationState(cookie, topic), "준비: 판 B 에서 DONE 이 풀리지 않았다")

        client.predictAndContrast(topic, StudyFixture.READ.order, cookie)
        assertEquals(listOf(first), client.studyDone(cookie), "퀴즈가 남은 절의 대조 뒤에 보고가 생겼다")
        val q4 = UUID.randomUUID()
        client.ok(client.answer(topic, "Q4", cookie, q4), "Q4 의 답")
        assertEquals(listOf(first), client.studyDone(cookie), "Q4 의 답(CONFIRM) 뒤에 보고가 생겼다")
        client.ok(client.confirm(q4, listOf(true, true), cookie), "Q4 의 확정")
        assertEquals("DONE", client.integrationState(cookie, topic), "준비: Q4 의 확정 뒤 DONE 이 아니다")

        val reports = client.studyDone(cookie)
        assertEquals(2, reports.size, "Q4 의 확정 뒤의 보고: $reports")
        val second = reports.single { it["report_id"] != first["report_id"] }
        assertEquals(ReportFixture.studyVersion(StudyFixture.SUMMARY, studyB), second["version"], "T-I12 — 둘째 보고의 판")
        assertNotEquals(first["version"], second["version"])
        assertEquals(first, reports.single { it["report_id"] == first["report_id"] }, "A 의 보고가 바뀌었다")
    }

    @Test
    fun `T-I7f DONE 뒤 정리 글의 글자만 바뀐 판에서 같은 답을 다시 보내도 보고는 옛 판의 하나뿐이다`() {
        // 고장 내기: ①의 before != DONE 판정(studyDoneReport 의 첫 줄)을 빼면 새 판에서의 재전송이 새 판의 보고를 하나 더 만들어 빨강.
        // 같은 시도 번호의 답은 잠금 아래에서 "내 번호"로 Locked.Stored(already = false)가 되어 판정까지 간다(같은 확정의 재전송은 already = true 라 판정 전에 빠진다)
        val (cookie, _) = world.knownVisitor()
        val last = client.finish(topic, cookie)
        val first = client.studyDone(cookie).single()

        world.clock.advance(Duration.ofHours(1))
        val summaryB = StudyFixture.SUMMARY.replace("RELATED-BODY-MARK 관련 주제의 글", "RELATED-BODY-MARK 관련 주제의 글 — 오타를 고친 판")
        assertNotEquals(StudyFixture.SUMMARY, summaryB, "준비")
        world.commit(treeService, mapOf("$topic/2-summary.md" to summaryB))
        assertNotEquals(ReportFixture.studyVersion(StudyFixture.SUMMARY, studyA), ReportFixture.studyVersion(summaryB, studyA), "준비: studyVersion 이 바뀌어야 한다")
        assertEquals("DONE", client.integrationState(cookie, topic), "준비: 글자만 바뀐 판에서 DONE 이 그대로여야 한다")

        val mark = world.logMark()
        client.ok(client.answer(topic, "Q3", cookie, last), "같은 시도 번호의 답 재전송")
        assertTrue(world.linesSince(mark).any { it.contains("study answer saved topic=$topic question=3") },
            "준비: 재전송이 already 가 아닌 길(판정을 지나는 길)로 가지 않았다: ${world.linesSince(mark)}")
        assertEquals(listOf(first), client.studyDone(cookie), "새 판에서의 재전송이 보고를 만들었다")
    }

    @Test
    fun `T-I8a 같은 확정을 다시 보내도 study_done 보고는 하나이고 report_id 와 created_at 이 같다`() {
        // 고장 내기: 재전송(REPLAYED · already)도 판정하게 바꾸고 UNIQUE 가 없으면 보고가 둘 — 가짜의 UNIQUE 를 빼면 빨강
        val (cookie, _) = world.knownVisitor()
        val last = client.finish(topic, cookie)
        val first = client.studyDone(cookie).single()
        world.clock.advance(Duration.ofMinutes(5))
        client.ok(client.confirm(last, listOf(true, true), cookie), "같은 확정의 재전송")
        client.ok(client.confirm(last, listOf(false, false), cookie), "같은 시도의 다른 확정")
        val reports = client.studyDone(cookie)
        assertEquals(1, reports.size, "재전송 뒤 보고: $reports")
        assertEquals(first["report_id"], reports.single()["report_id"])
        assertEquals(first["created_at"], reports.single()["created_at"])
    }

    // ── T-I3 · 실패해도 학습 쓰기는 그대로 ──────────────

    /** 통합의 마지막 확정까지 — 마지막 확정의 응답 */
    private fun finishReturningLast(cookie: Cookie): MockHttpServletResponse {
        client.reachIntegrationQuiz(topic, cookie)
        val q3 = UUID.randomUUID()
        client.ok(client.answer(topic, "Q3", cookie, q3), "Q3 의 답")
        return client.confirm(q3, listOf(true, true), cookie)
    }

    @Test
    fun `T-I3a 보고 넣기가 실패하는 저장소에서 끝냄의 쓰기는 200 이고 응답 몸이 같으며 학습 기록은 저장되고 ERROR 한 줄에 메울 값이 있다`() {
        // 고장 내기: 넣기의 실패(FAILED)를 응답 쪽으로 올리거나(503) 로그를 빼면 빨강
        val (normalCookie, _) = world.knownVisitor()
        val normal = finishReturningLast(normalCookie)
        assertEquals(200, normal.status, "준비: ${client.text(normal)}")
        assertEquals(1, client.studyDone(normalCookie).size, "준비: 실패하지 않는 저장소에서 보고가 생겨야 한다")

        val (failingCookie, failingVisitor) = world.knownVisitor()
        client.reachIntegrationQuiz(topic, failingCookie)
        val q3 = UUID.randomUUID()
        client.ok(client.answer(topic, "Q3", failingCookie, q3), "Q3 의 답")
        world.fake.failing += "insertTopicReport"
        val mark = world.logMark()
        val failing = client.confirm(q3, listOf(true, true), failingCookie)
        val lines = world.linesSince(mark)
        world.fake.failing.clear()

        assertEquals(200, failing.status, "보고 넣기의 실패가 끝냄의 응답을 바꿨다: ${client.text(failing)}")
        assertEquals(ReportFixture.maskIds(client.text(normal)), ReportFixture.maskIds(client.text(failing)), "응답 몸이 글자까지 같아야 한다")
        assertEquals("DONE", client.integrationState(failingCookie, topic), "학습 쓰기가 커밋되지 않았다")
        assertEquals(xyz.junproject.backend.progress.domain.Grade.CORRECT, world.fake.attempts[q3]?.grade, "확정의 채점이 저장되지 않았다")
        assertEquals(emptyList<Any?>(), client.studyDone(failingCookie), "실패한 넣기의 보고가 보인다")

        val errors = lines.filter { it.startsWith("ERROR") && it.contains("study report failed") }
        assertEquals(1, errors.size, "ERROR 한 줄이어야 한다: $lines")
        val error = errors.single()
        listOf("kind=study_done", "topic=$topic", "version=${ReportFixture.studyVersion(StudyFixture.SUMMARY, studyA)}",
            "content_sha=${world.notes.head}", "visitor=${world.visitorLabelOf(failingCookie)}", "stage=insert").forEach { part ->
            assertTrue(error.contains(part), "ERROR 줄에 $part 가 없다: $error")
        }
        assertFalse(error.contains(failingCookie.value), "ERROR 줄에 토큰이 있다")
        assertFalse(error.contains(LEARNER_MARK), "ERROR 줄에 학습자의 글이 있다")
        assertFalse(Regex("visitor=${failingVisitor.id}\\b").containsMatchIn(error), "ERROR 줄에 방문자 번호가 있다(표지여야 한다)")
        assertFalse(lines.any { it.contains("study report saved") }, "실패했는데 saved 로 적었다: $lines")
    }

    /** 그 줄들 가운데 ① 보고 실패의 ERROR — 정확히 하나이고 [stage] 와 예외의 클래스 이름만 실려 있다 */
    private fun assertSingleReportError(lines: List<String>, stage: String, exceptionName: String, version: String) {
        val errors = lines.filter { it.startsWith("ERROR") && it.contains("study report failed") }
        assertEquals(1, errors.size, "ERROR 한 줄이어야 한다: $lines")
        val error = errors.single()
        listOf("kind=study_done", "topic=$topic", "version=$version", "content_sha=${world.notes.head}", "stage=$stage: $exceptionName").forEach { part ->
            assertTrue(error.contains(part), "ERROR 줄에 $part 가 없다: $error")
        }
        assertFalse(error.contains("(fake)"), "ERROR 줄에 예외의 문구가 실렸다(클래스 이름만): $error")
        assertFalse(lines.any { it.contains("study report saved") }, "실패했는데 saved 로 적었다: $lines")
    }

    @Test
    fun `T-I3f 보고 넣기가 예외를 던져도 통합의 마지막 확정은 200 이고 채점이 저장되며 ERROR stage=insert 한 줄이다`() {
        // 고장 내기: studyDoneNote 의 넣기 둘레의 Exception 잡기를 빼면 넣기의 IllegalStateException 이 묶음을 되돌려 500 · 채점 없음이어서 빨강
        val (cookie, _) = world.knownVisitor()
        client.reachIntegrationQuiz(topic, cookie)
        val q3 = UUID.randomUUID()
        client.ok(client.answer(topic, "Q3", cookie, q3), "Q3 의 답")
        world.fake.reportInsertThrows = true
        val mark = world.logMark()
        val callMark = world.fake.calls.size
        val response = client.confirm(q3, listOf(true, true), cookie)
        val lines = world.linesSince(mark)
        world.fake.reportInsertThrows = false

        assertEquals(200, response.status, "보고 넣기의 예외가 확정의 응답을 바꿨다: ${client.text(response)}")
        assertTrue("insertTopicReport" in world.fake.calls.drop(callMark), "준비: 넣기를 시도하지 않았다")
        assertEquals(xyz.junproject.backend.progress.domain.Grade.CORRECT, world.fake.attempts[q3]?.grade, "확정의 채점이 저장되지 않았다")
        assertEquals("DONE", client.integrationState(cookie, topic), "학습 쓰기가 커밋되지 않았다")
        assertEquals(emptyList<Any?>(), client.studyDone(cookie), "실패한 넣기의 보고가 보인다")
        assertSingleReportError(lines, "insert", "IllegalStateException", ReportFixture.studyVersion(StudyFixture.SUMMARY, studyA))
    }

    @Test
    fun `T-I3f 대조의 고리에서 보고 넣기가 예외를 던져도 대조는 200 이고 대조가 저장되며 ERROR stage=insert 한 줄이다`() {
        // 고장 내기: 대조의 고리(onSaved)에서 넣기 둘레의 Exception 잡기를 빼면 대조의 묶음이 되돌려져 500 · 대조 없음이어서 빨강
        val (cookie, _) = world.knownVisitor()
        client.finish(topic, cookie)
        val first = client.studyDone(cookie).single()
        world.clock.advance(Duration.ofHours(1))
        val studyB = ReportFixture.studyWithStagedRead(topic)
        world.commit(treeService, mapOf("$topic/4-study.md" to studyB))
        client.ok(client.predict(topic, StudyFixture.READ.order, cookie), "판 B 의 READ 예측")

        world.fake.reportInsertThrows = true
        val mark = world.logMark()
        val response = client.contrast(topic, StudyFixture.READ.order, cookie)
        val lines = world.linesSince(mark)
        world.fake.reportInsertThrows = false

        assertEquals(200, response.status, "보고 넣기의 예외가 대조의 응답을 바꿨다: ${client.text(response)}")
        assertEquals("DONE", client.integrationState(cookie, topic), "대조가 커밋되지 않았다(DONE 이 되살아나지 않았다)")
        assertEquals(listOf(first), client.studyDone(cookie), "실패한 넣기의 보고가 보이거나 A 의 보고가 바뀌었다")
        assertSingleReportError(lines, "insert", "IllegalStateException", ReportFixture.studyVersion(StudyFixture.SUMMARY, studyB))
    }

    @Test
    fun `T-I3g 넣기가 savepoint 를 만들거나 되돌리지 못해 DB 오류를 던지면 통합의 마지막 확정은 503 이고 채점이 저장되지 않는다`() {
        // 고장 내기: studyDoneNote 의 DataAccessException 다시 던지기를 빼면 Exception 잡기가 삼켜 200 · 채점 저장이어서 빨강
        val (cookie, _) = world.knownVisitor()
        client.reachIntegrationQuiz(topic, cookie)
        val q3 = UUID.randomUUID()
        client.ok(client.answer(topic, "Q3", cookie, q3), "Q3 의 답")
        world.fake.sessionReportInsertFailsStorage = true
        val callMark = world.fake.calls.size
        val response = client.confirm(q3, listOf(true, true), cookie)
        world.fake.sessionReportInsertFailsStorage = false

        assertTrue("insertTopicReport" in world.fake.calls.drop(callMark), "준비: 넣기를 시도하지 않았다")
        assertEquals(503, response.status, "묶음을 이어 쓸 수 없는데 확정이 성공했다: ${client.text(response)}")
        assertEquals(null, world.fake.attempts[q3]?.grade, "묶음이 실패했는데 확정의 채점이 저장되었다")
        assertNotEquals("DONE", client.integrationState(cookie, topic), "묶음이 실패했는데 DONE 이다")
        assertEquals(emptyList<Any?>(), client.studyDone(cookie), "실패한 묶음의 보고가 보인다")
    }

    @Test
    fun `T-I3c ① metrics 계산이 런타임 예외를 던져도 마지막 확정은 200 이고 응답 몸이 같으며 채점이 저장되고 ERROR stage=compute 한 줄이다`() {
        // 고장 내기: studyDoneNote 의 계산 둘레의 Exception 잡기를 빼면 계산의 예외가 묶음을 되돌려 500 · 채점 없음이어서 빨강
        val (normalCookie, _) = world.knownVisitor()
        val normal = finishReturningLast(normalCookie)
        assertEquals(200, normal.status, "준비: ${client.text(normal)}")

        val (cookie, _) = world.knownVisitor()
        client.reachIntegrationQuiz(topic, cookie)
        val q3 = UUID.randomUUID()
        client.ok(client.answer(topic, "Q3", cookie, q3), "Q3 의 답")
        world.study.studyDoneMetrics = { _, _, _, _ -> throw IllegalStateException("metrics failure (fake)") }
        val mark = world.logMark()
        val response = client.confirm(q3, listOf(true, true), cookie)
        val lines = world.linesSince(mark)
        world.study.studyDoneMetrics = xyz.junproject.backend.study.domain.TopicReports::studyDoneMetrics

        assertEquals(200, response.status, "보고 계산의 예외가 확정의 응답을 바꿨다: ${client.text(response)}")
        assertEquals(ReportFixture.maskIds(client.text(normal)), ReportFixture.maskIds(client.text(response)), "응답 몸이 글자까지 같아야 한다")
        assertEquals(xyz.junproject.backend.progress.domain.Grade.CORRECT, world.fake.attempts[q3]?.grade, "확정의 채점이 저장되지 않았다")
        assertEquals("DONE", client.integrationState(cookie, topic), "학습 쓰기가 커밋되지 않았다")
        assertEquals(emptyList<Any?>(), client.studyDone(cookie), "계산이 실패했는데 보고가 있다")
        assertSingleReportError(lines, "compute", "IllegalStateException", ReportFixture.studyVersion(StudyFixture.SUMMARY, studyA))
    }

    @Test
    fun `T-I2 같은 학습 기록을 가진 두 방문자 가운데 하나만 보고가 있어도 주제 · 경로 · 히스토리 응답이 방문자 표시를 뺀 칸에서 같다`() {
        // 고장 내기: 진행 계산(computeOf · groupsOf)이 topic_report 를 읽어 DONE · completed 를 정하게 하면 두 방문자의 응답이 달라 빨강
        val (withReport, _) = world.knownVisitor()
        client.finish(topic, withReport)
        val (withoutReport, _) = world.knownVisitor()
        world.fake.failing += "insertTopicReport"
        client.finish(topic, withoutReport)
        world.fake.failing.clear()
        assertEquals(1, client.studyDone(withReport).size, "준비")
        assertEquals(0, client.studyDone(withoutReport).size, "준비")

        fun normalized(response: MockHttpServletResponse): String {
            val data = client.data(response).toMutableMap()
            data.remove("visitor_label")
            return ReportFixture.maskIds(client.json.writeValueAsString(data))
        }
        listOf<Pair<String, (Cookie) -> MockHttpServletResponse>>(
            "/api/study/topic" to { cookie -> client.studyTopic(cookie, topic) },
            "/api/learning/paths" to { cookie -> client.paths(cookie) },
            "/api/learning/path" to { cookie -> client.path(cookie) },
            "/api/learning/history" to { cookie -> client.history(cookie) },
        ).forEach { (name, call) ->
            assertEquals(normalized(call(withoutReport)), normalized(call(withReport)), "$name 의 응답이 보고에 따라 달라졌다")
        }
    }

    // ── T-I10 · T-I11 · T-M · 보고의 내용 ───────────────────

    @Test
    fun `T-I10 학습자의 글과 글 저장소의 글에 심은 표지가 study_done 보고 어디에도 없고 metrics 의 칸이 설계의 목록과 같다`() {
        // 고장 내기: questions[] 에 first_grade 대신 답의 글(또는 절 제목)을 실으면 표지가 보여 빨강
        val (cookie, _) = world.knownVisitor()
        // 학습자의 글 — 예측 · 대조의 설명 · 힌트의 초안 · 답 · 연결 쓰기에 모두 표지(ReportClient 의 기본 글)
        client.predictAndContrast(topic, ALPHA.order, cookie, verdict = "DIFFERENT")
        client.ok(client.hint(topic, "Q1", "$LEARNER_MARK 초안 — 두 모드를 나눠 지킨다", cookie), "Q1 의 힌트")
        client.pass(topic, "Q1", 3, cookie)
        client.predictAndContrast(topic, BRAVO.order, cookie)
        client.predictAndContrast(topic, CHARLIE.order, cookie)
        client.pass(topic, "Q2", 2, cookie)
        client.ok(client.connect(topic, cookie), "연결 쓰기")
        client.pass(topic, "Q3", 2, cookie)
        assertTrue(world.fake.attempts.values.any { it.answer.contains(LEARNER_MARK) }, "준비: 학습자의 답에 표지가 없다")
        val contentText = studyA + StudyFixture.SUMMARY + RetrieveFixture.QUESTIONS + RetrieveFixture.ANSWERS
        ReportFixture.CONTENT_MARKS.filterNot { it.startsWith("QUESTION-PLAIN") || it.startsWith("ANSWER-PLAIN") }.forEach { mark ->
            assertTrue(contentText.contains(mark), "준비: 표본 글에 $mark 가 없다")
        }

        val response = client.reports(cookie)
        val raw = client.text(response)
        val report = client.reportsOf(client.data(response)).single { it["kind"] == "study_done" }
        client.assertNoMarks(raw, listOf(LEARNER_MARK) + ReportFixture.CONTENT_MARKS, "보고 조회의 응답")
        val metrics = client.metricsOf(report)
        assertEquals(ReportFixture.STUDY_DONE_KEYS, metrics.keys, "study_done metrics 의 칸")
        @Suppress("UNCHECKED_CAST")
        (metrics["sections"] as List<Map<String, Any?>>).forEach { assertEquals(ReportFixture.STUDY_DONE_SECTION_KEYS, it.keys, "sections[] 의 칸") }
        @Suppress("UNCHECKED_CAST")
        (metrics["questions"] as List<Map<String, Any?>>).forEach { assertEquals(ReportFixture.STUDY_DONE_QUESTION_KEYS, it.keys, "questions[] 의 칸") }
    }

    @Test
    fun `T-I11 study_done 보고를 만드는 동안 채점 제안의 Claude 가짜가 불리지 않는다`() {
        // 고장 내기: 보고를 만들 때 grader.ask 를 부르게 하면 부른 수가 늘어 빨강
        val before = world.grader.calls.get()
        val (cookie, _) = world.knownVisitor()
        client.finish(topic, cookie)
        assertEquals(1, client.studyDone(cookie).size, "준비")
        assertEquals(before, world.grader.calls.get(), "보고를 만드는 동안 모델을 불렀다")
        // 그린 위장 막기: 이 문맥의 StudyService 가 실제로 그 가짜를 쓰는지 — 채점 제안은 부른다
        val other = world.loggedIn(world.knownVisitor().first)
        client.predictAndContrast(topic, ALPHA.order, other)
        val attemptId = UUID.randomUUID()
        client.ok(client.answer(topic, "Q1", other, attemptId), "준비: Q1 의 답")
        client.suggest(attemptId, other)
        assertTrue(world.grader.calls.get() > before, "준비: 채점 제안이 가짜 Claude 를 부르지 않는다 — 가짜가 문맥에 들지 않았다")
    }

    @Test
    fun `T-M 정해 둔 기록으로 끝냈을 때 study_done 의 metrics 가 손으로 센 값과 같다`() {
        // 고장 내기: first_grade 를 마지막 시도의 채점으로 · active_days 를 UTC 날짜로 · hints 를 0 으로 세면 빨강
        val (cookie, _) = world.knownVisitor()
        val minute = Duration.ofMinutes(1)
        val startedAt = world.clock.instant()
        // 첫날(한국 12-23): ALPHA 예측 · 대조(DIFFERENT) · Q1 힌트 둘 · Q1 첫 시도 부분 · 둘째 시도 맞음 · BRAVO(SAME) · CHARLIE(SAME_DIRECTION)
        // (새 절의 예측은 복습이 밀리면 잠기므로(S4) 예측은 모두 첫날에)
        client.ok(client.predict(topic, ALPHA.order, cookie), "ALPHA 예측"); world.clock.advance(minute)
        client.ok(client.contrast(topic, ALPHA.order, cookie, verdict = "DIFFERENT"), "ALPHA 대조"); world.clock.advance(minute)
        client.ok(client.hint(topic, "Q1", "$LEARNER_MARK 첫 초안 — 둘로 나눠 지킨다", cookie), "Q1 힌트 1"); world.clock.advance(minute)
        client.ok(client.hint(topic, "Q1", "$LEARNER_MARK 둘째 초안 — 한쪽만 기계를 만진다", cookie), "Q1 힌트 2"); world.clock.advance(minute)
        val q1First = UUID.randomUUID()
        client.ok(client.answer(topic, "Q1", cookie, q1First), "Q1 첫 답"); world.clock.advance(minute)
        client.ok(client.confirm(q1First, listOf(true, false, false), cookie), "Q1 첫 확정(부분)"); world.clock.advance(minute)
        val q1Second = UUID.randomUUID()
        client.ok(client.answer(topic, "Q1", cookie, q1Second), "Q1 둘째 답"); world.clock.advance(minute)
        client.ok(client.confirm(q1Second, listOf(true, true, true), cookie), "Q1 둘째 확정(맞음)"); world.clock.advance(minute)
        client.predictAndContrast(topic, BRAVO.order, cookie, verdict = "SAME"); world.clock.advance(minute)
        client.ok(client.predict(topic, CHARLIE.order, cookie), "CHARLIE 예측"); world.clock.advance(minute)
        client.ok(client.contrast(topic, CHARLIE.order, cookie, verdict = "SAME_DIRECTION"), "CHARLIE 대조")
        // 둘째 날: Q2 를 ANSWER 에서 포기
        world.clock.advance(Duration.ofDays(1))
        client.ok(client.giveUp(topic, "Q2", cookie), "Q2 포기")
        // 셋째 날: 연결 쓰기 · Q3 첫 시도 맞음
        world.clock.advance(Duration.ofDays(1))
        client.ok(client.connect(topic, cookie), "연결 쓰기"); world.clock.advance(minute)
        val q3 = UUID.randomUUID()
        client.ok(client.answer(topic, "Q3", cookie, q3), "Q3 답"); world.clock.advance(minute)
        val completedAt = world.clock.instant()
        client.ok(client.confirm(q3, listOf(true, true), cookie), "Q3 확정")
        assertEquals(3, setOf(ReviewSchedule.dateOf(startedAt), ReviewSchedule.dateOf(startedAt.plus(Duration.ofDays(1))),
            ReviewSchedule.dateOf(completedAt)).size, "준비: 한국 날짜 사흘")

        val metrics = client.metricsOf(client.studyDone(cookie).single())
        val alpha = world.sectionIdAt(topic, ALPHA.order)
        val bravo = world.sectionIdAt(topic, BRAVO.order)
        val charlie = world.sectionIdAt(topic, CHARLIE.order)
        assertEquals(1, metrics["schema"])
        assertEquals(listOf(
            mapOf("section_id" to alpha, "verdict" to "DIFFERENT"),
            mapOf("section_id" to bravo, "verdict" to "SAME"),
            mapOf("section_id" to charlie, "verdict" to "SAME_DIRECTION"),
        ), metrics["sections"], "sections[] — content.staged 의 차례")
        assertEquals(listOf(
            mapOf("question" to "Q1", "section_id" to alpha, "first_grade" to "PARTIAL", "final_grade" to "CORRECT", "attempts" to 2, "hints" to 2, "gave_up" to false),
            mapOf("question" to "Q2", "section_id" to charlie, "first_grade" to "WRONG", "final_grade" to "WRONG", "attempts" to 1, "hints" to 0, "gave_up" to true),
            mapOf("question" to "Q3", "section_id" to null, "first_grade" to "CORRECT", "final_grade" to "CORRECT", "attempts" to 1, "hints" to 0, "gave_up" to false),
        ), metrics["questions"], "questions[] — 절의 퀴즈 다음 통합의 퀴즈")
        assertEquals(3, metrics["questions_total"])
        assertEquals(2, metrics["questions_correct"])
        assertEquals(1, metrics["first_try_correct"])
        assertEquals(1, metrics["connections"])
        assertEquals(startedAt, instantOf(metrics["started_at"]), "started_at = 가장 이른 학습 기록(ALPHA 의 예측)")
        assertEquals(completedAt, instantOf(metrics["completed_at"]), "completed_at = 끝낸 쓰기의 시각")
        assertEquals(3, metrics["active_days"], "active_days = 기록의 서로 다른 한국 날짜 수")
    }
}
