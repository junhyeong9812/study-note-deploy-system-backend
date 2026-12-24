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
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.usecase.NewVisitorLimit
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.usecase.StudyService
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * 언어 주제의 끝냄(언4)과 끝낸 뒤의 보고 — 설계 study-note 저장소 `2026-12-23/learning-path-config/design-languages.md` 4.3 · 6절, 보고의 규칙은 README "학습 경로".
 * 앱의 문맥과 실제 설정(`learning-paths.json`) 위에서 퀴즈의 답 · 채점, "다 읽음", 경로, 보고를 HTTP 로 부른다.
 */
@SpringBootTest(
    properties = [
        "study.db.url=jdbc:postgresql://127.0.0.1:1/study",
        "study.db.user=study",
        "study.db.password=unused",
        "management.health.redis.enabled=false",
    ],
)
@Import(LanguagesTopicCompletionTest.Fakes::class)
@DirtiesContext
class LanguagesTopicCompletionTest {
    companion object {
        val world = ReportWorld()

        @JvmStatic @AfterAll
        fun closeLogs() = world.logs.close()

        val SEEDED: Instant = Instant.parse("2026-12-20T00:00:00Z")
        const val TOPIC = "languages/css/syntax/01-selectors"
        const val NEXT_TOPIC = "languages/css/syntax/02-combinators"
        const val TRAINING = "playground/css/grid/01-tracks"
        /** 단계 학습 콘텐츠가 있는 언어 주제 */
        const val STAGED = "languages/go/syntax/01-staged"
        /** 질문 글이 없는 다섯 편 가운데 둘 — 글 저장소에서처럼 README 하나뿐인 폴더 */
        const val BASICS = "languages/python/basics"
        const val FEATURES = "languages/rust/언어-특성"
        const val AFTER_BASICS = "languages/python/syntax/01-names"

        fun files(): Map<String, String> = ReportFixture.plainFiles(TOPIC, 3) + ReportFixture.plainFiles(NEXT_TOPIC, 1) + ReportFixture.plainFiles(TRAINING, 1) +
            ReportFixture.plainFiles(AFTER_BASICS, 1) + ReportFixture.plainFiles("languages/rust/syntax/01-names", 1) + RetrieveFixture.files(STAGED) +
            mapOf("$BASICS/README.md" to "# 기초\n\n읽는 글\n", "$FEATURES/README.md" to "# 특성\n\n읽는 글\n")
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary fun languagesCompletionNotes(): NoteSourcePort = world.notes
        @Bean @Primary fun languagesCompletionRequestLog(): RequestLog = world.logs.requestLog
        @Bean @Primary fun languagesCompletionClock(): Clock = world.clock
        @Bean @Primary fun languagesCompletionProgress(): StudyProgressService = world.progress
        @Bean @Primary fun languagesCompletionStudy(newVisitorLimit: NewVisitorLimit): StudyService = world.studyService(newVisitorLimit)
    }

    @Autowired private lateinit var context: WebApplicationContext
    @Autowired private lateinit var treeService: TreeService

    private lateinit var client: ReportClient

    @BeforeEach
    fun prepare() {
        world.reset()
        world.install(treeService, files())
        client = ReportClient(MockMvcBuilders.webAppContextSetup(context).build(), world)
    }

    private fun detail(topic: String, cookie: Cookie) = client.data(client.path(cookie, topic.split("/").take(2).joinToString("/")), "경로")

    /** 경로 상세의 그 주제 — (상태, 질문 수, 답한 수, 맞은 수) */
    @Suppress("UNCHECKED_CAST")
    private fun progressOf(topic: String, cookie: Cookie): List<Any?> = (detail(topic, cookie)["topics"] as List<Map<String, Any?>>)
        .single { it["topic"] == topic }.let { listOf(it["state"], it["questions_total"], it["questions_answered"], it["questions_correct"]) }

    private fun nextOf(topic: String, cookie: Cookie): Any? = (detail(topic, cookie)["next_topic"] as Map<*, *>?)?.get("topic")

    /** 퀴즈 화면이 하는 대로 답을 내고 채점한다 */
    private fun solve(topic: String, number: Int, grade: String, cookie: Cookie) {
        world.clock.advance(Duration.ofMinutes(1))
        val attemptId = UUID.randomUUID()
        client.ok(client.quizAnswer(topic, number, cookie, attemptId), "$topic 의 답 $number")
        client.ok(client.quizGrade(attemptId, grade, cookie), "$topic 의 채점 $number")
    }

    private fun versionOf(topic: String, sha: String = world.notes.head) = ReportFixture.questionVersion(ReportFixture.questionsAt(world.notes, sha, topic))

    // ── 언4 — 질문을 모두 맞혀야 끝난다 ───────────────────

    @Test
    fun `언어 주제는 셋 가운데 둘만 맞거나 하나가 부분이면 in_progress 이고 셋을 모두 맞히면 completed 다`() {
        val (cookie, _) = world.knownVisitor()
        assertEquals(listOf("not_started", 3, 0, 0), progressOf(TOPIC, cookie))
        solve(TOPIC, 1, "CORRECT", cookie)
        solve(TOPIC, 2, "CORRECT", cookie)
        assertEquals(listOf("in_progress", 3, 2, 2), progressOf(TOPIC, cookie))
        solve(TOPIC, 3, "PARTIAL", cookie)
        assertEquals(listOf("in_progress", 3, 3, 2), progressOf(TOPIC, cookie), "부분은 맞음이 아니다")
        assertEquals(TOPIC, nextOf(TOPIC, cookie))
        solve(TOPIC, 3, "CORRECT", cookie)
        assertEquals(listOf("completed", 3, 3, 3), progressOf(TOPIC, cookie))
        assertEquals(NEXT_TOPIC, nextOf(TOPIC, cookie))
    }

    @Test
    fun `퀴즈가 있는 언어 주제에 다 읽음을 보내면 409 quiz_topic 이고 진행이 그대로다`() {
        val (cookie, _) = world.knownVisitor()
        listOf(TOPIC, STAGED, TRAINING).forEach { topic ->
            val response = client.markReading(topic, cookie)
            assertEquals(409, response.status, "$topic: ${client.text(response)}")
            assertEquals("quiz_topic", client.errorCode(response), topic)
            assertEquals("not_started", progressOf(topic, cookie).first(), topic)
        }
        solve(TOPIC, 1, "CORRECT", cookie)
        assertEquals(409, client.markReading(TOPIC, cookie).status)
        assertEquals(listOf("in_progress", 3, 1, 1), progressOf(TOPIC, cookie))
        assertEquals(0, client.data(client.myRecords(cookie), "내 기록")["reading_marks"])
    }

    @Test
    fun `질문 글이 없는 언어 편은 그 언어의 맨 앞에 서고 다 읽음으로 끝난다`() {
        val (cookie, _) = world.knownVisitor()
        listOf(BASICS to AFTER_BASICS, FEATURES to "languages/rust/syntax/01-names").forEach { (topic, following) ->
            assertEquals(listOf("not_started", 0, 0, 0), progressOf(topic, cookie))
            assertEquals(topic, nextOf(topic, cookie), "맨 앞")
            client.ok(client.markReading(topic, cookie), "$topic 다 읽음")
            assertEquals("completed", progressOf(topic, cookie).first())
            assertEquals(following, nextOf(topic, cookie))
        }
    }

    @Test
    fun `판이 바뀌어 질문 하나가 달라지면 옛 답으로는 끝나 있지 않고 그 질문을 다시 맞혀야 끝난다`() {
        val (cookie, visitor) = world.knownVisitor()
        val oldSha = world.notes.head
        world.seedCompleted(visitor, TOPIC, SEEDED)
        assertEquals(listOf("completed", 3, 3, 3), progressOf(TOPIC, cookie), "준비")

        world.commit(treeService, mapOf("$TOPIC/2-summary.md" to "# 요약\n\n정리 글만 고친 판\n"))
        assertEquals(listOf("completed", 3, 3, 3), progressOf(TOPIC, cookie), "질문이 그대로인 판")

        val changed = ReportFixture.questionsText(TOPIC, 3).replace("질문 2 은 무엇인가?", "질문 2 은 왜 그런가?")
        assertNotEquals(ReportFixture.questionsText(TOPIC, 3), changed, "준비")
        world.commit(treeService, mapOf("$TOPIC/1-question.md" to changed))
        assertEquals(listOf("in_progress", 3, 2, 2), progressOf(TOPIC, cookie))
        // 옛 글의 질문에 더 나중에 낸 맞음도 지금 질문의 답이 아니다
        world.seedAttempt(visitor, TOPIC, 2, SEEDED.plus(Duration.ofDays(1)), Grade.CORRECT, sha = oldSha)
        assertEquals(listOf("in_progress", 3, 2, 2), progressOf(TOPIC, cookie))
        solve(TOPIC, 2, "CORRECT", cookie)
        assertEquals(listOf("completed", 3, 3, 3), progressOf(TOPIC, cookie))
    }

    @Test
    fun `판이 바뀌어 질문이 더해지거나 모두 달라지면 옛 답으로는 끝나지 않는다`() {
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, TOPIC, SEEDED)
        world.commit(treeService, ReportFixture.plainFiles(TOPIC, 4))
        assertEquals(listOf("in_progress", 4, 3, 3), progressOf(TOPIC, cookie), "질문이 더해진 판")
        world.commit(treeService, ReportFixture.plainFiles(TOPIC, 3, tag = "-NEW"))
        assertEquals(listOf("not_started", 3, 0, 0), progressOf(TOPIC, cookie), "질문이 모두 달라진 판")
    }

    // ── 끝낸 뒤의 보고 ────────────────────────────────────

    @Test
    fun `언어 주제를 끝내면 보고 조회에 path_completed 하나가 생기고 덜 끝낸 주제와 다 읽음으로 끝낸 편에는 없다`() {
        val (cookie, _) = world.knownVisitor()
        solve(TOPIC, 1, "WRONG", cookie)
        listOf(1, 2).forEach { solve(TOPIC, it, "CORRECT", cookie) }
        client.ok(client.markReading(BASICS, cookie), "준비: 다 읽음")
        assertEquals(emptyList<Any?>(), client.reportList(cookie), "덜 끝낸 언어 주제에 보고가 생겼다")

        solve(TOPIC, 3, "CORRECT", cookie)
        val completedAt = world.clock.instant()
        world.clock.advance(Duration.ofHours(1))
        val report = client.reportList(cookie).single()
        assertEquals(listOf(TOPIC, "path_completed", versionOf(TOPIC), world.notes.head),
            listOf(report["topic"], report["kind"], report["version"], report["content_sha"]))
        val metrics = client.metricsOf(report)
        assertEquals(ReportFixture.PATH_COMPLETED_KEYS, metrics.keys)
        assertEquals(listOf(3, 2), listOf(metrics["questions_total"], metrics["first_try_correct"]))
        assertEquals(completedAt, Instant.parse(metrics["completed_at"] as String))
        client.assertNoMarks(client.text(client.reports(cookie)),
            listOf(ReportFixture.LEARNER_MARK, ReportFixture.PLAIN_QUESTION_MARK, ReportFixture.PLAIN_ANSWER_MARK), "보고")

        world.clock.advance(Duration.ofHours(1))
        assertEquals(listOf(report), client.reportList(cookie), "되풀이한 조회")
    }

    @Test
    fun `언어 경로의 주제를 모두 끝내도 보고는 주제마다 하나이고 묶음으로 옮긴 훈련 주제에도 생긴다`() {
        val (cookie, visitor) = world.knownVisitor()
        listOf(TOPIC, NEXT_TOPIC, TRAINING).forEachIndexed { index, topic -> world.seedCompleted(visitor, topic, SEEDED.plus(Duration.ofHours(index.toLong()))) }
        assertNull(nextOf(TOPIC, cookie), "준비: 문법 경로를 끝냈다")
        val reports = client.reportList(cookie)
        assertEquals(listOf(TOPIC, NEXT_TOPIC, TRAINING).associateWith { "path_completed" }, reports.associate { it["topic"] to it["kind"] })
        assertEquals(3, reports.size, "경로나 묶음의 보고는 따로 없다: $reports")
    }

    @Test
    fun `언어 주제의 질문이 바뀐 판에서 다시 끝내면 새 판의 보고가 더해지고 옛 보고는 그대로다`() {
        val (cookie, visitor) = world.knownVisitor()
        world.seedCompleted(visitor, TOPIC, SEEDED)
        val first = client.reportList(cookie).single()
        val changedSha = world.commit(treeService, ReportFixture.plainFiles(TOPIC, 4))
        assertEquals(listOf(first), client.reportList(cookie), "새 질문을 맞히기 전")
        solve(TOPIC, 4, "CORRECT", cookie)
        val reports = client.reportList(cookie)
        assertEquals(2, reports.size, "$reports")
        assertTrue(first in reports, "옛 보고가 바뀌었다: $reports")
        assertEquals(versionOf(TOPIC, changedSha), (reports - first).single()["version"])
    }

    @Test
    fun `학습 콘텐츠가 있는 언어 주제는 위키로 모두 맞혀도 path_completed 가 없고 단계 학습을 끝내면 study_done 이 생긴다`() {
        val (wikiCookie, wikiVisitor) = world.knownVisitor()
        world.seedCompleted(wikiVisitor, STAGED, SEEDED)
        assertEquals("completed", progressOf(STAGED, wikiCookie).first(), "준비: 경로에서는 끝났다")
        assertEquals(emptyList<Any?>(), client.reportList(wikiCookie))

        val (studyCookie, _) = world.knownVisitor()
        client.finish(STAGED, studyCookie)
        assertEquals(listOf(STAGED to "study_done"), client.reportList(studyCookie).map { it["topic"] to it["kind"] })
    }
}
