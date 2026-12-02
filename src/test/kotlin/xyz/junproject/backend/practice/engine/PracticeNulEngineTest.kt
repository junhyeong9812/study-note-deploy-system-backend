package xyz.junproject.backend.practice.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.http.MediaType
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.practice.FakeRunnerServer
import xyz.junproject.backend.practice.PracticeFixtures.SUM
import xyz.junproject.backend.practice.PracticeTestBed
import xyz.junproject.backend.practice.api.PracticeController
import xyz.junproject.backend.practice.api.PracticeNulRecordTest.Companion.NUL
import xyz.junproject.backend.practice.api.PracticeNulRecordTest.Companion.NUL_FILE
import xyz.junproject.backend.practice.api.PracticeNulRecordTest.Companion.NUL_MESSAGE
import xyz.junproject.backend.practice.api.PracticeNulRecordTest.Companion.NUL_NAME
import xyz.junproject.backend.practice.api.PracticeNulRecordTest.Companion.NUL_OUTPUT
import xyz.junproject.backend.practice.api.PracticeNulRecordTest.Companion.nulVerdict
import xyz.junproject.backend.practice.api.PracticeNulRecordTest.Companion.replaced
import xyz.junproject.backend.practice.infra.PracticeStore
import xyz.junproject.backend.practice.usecase.PracticeService
import xyz.junproject.backend.progress.engine.EngineSupport
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.shared.api.GlobalErrorHandler
import java.util.UUID

/**
 * 실제 PostgreSQL — NUL 이 든 결과도 기록된다(명세 §21 "NUL 이 든 결과는 기록되지 않는다").
 * PostgreSQL 의 TEXT 와 jsonb 는 `\u0000` 을 받지 않는다 — 실습 경로 전체(컨트롤러 · 서비스 · 실제 `PracticeStore`)로 내고 다시 읽는다
 * (어느 층에서 바꾸든 같은 눈으로 본다). 가짜 글 저장소 · 가짜 러너는 [PracticeTestBed] 의 것.
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PracticeNulEngineTest {
    private val schema = "practice_nul_engine"
    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    private val pool = EngineSupport.schemaPool(schema)
    private val jdbc = JdbcTemplate(pool)
    private val store = PracticeStore(jdbc)
    private lateinit var bed: PracticeTestBed
    private lateinit var mvc: MockMvc

    @BeforeEach
    fun reset() {
        EngineSupport.recreateSchema(administrationJdbc, schema)
        ProgressStore(jdbc).createSchema()
        bed = PracticeTestBed()
        val service = PracticeService(bed.source, bed.client, store, bed.clock, bed.logs.requestLog)
        mvc = MockMvcBuilders.standaloneSetup(
            PracticeController(service, bed.logs.requestLog, OwnerJudge(PracticeTestBed.OWNER_SECRET, bed.clock, bed.logs.requestLog)),
        ).setControllerAdvice(GlobalErrorHandler(bed.logs.requestLog)).build()
    }

    @AfterEach fun closeBed() = bed.close()

    @AfterAll
    fun close() {
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        pool.close()
        administration.close()
    }

    // 지키는 줄: §21 "NUL 이 든 결과는 기록되지 않는다 → 기록하기 전에 NUL 을 U+FFFD 로 바꾼다(제출 파일의 내용 포함 — 응답에 recorded: true)"
    @Test
    fun `NUL 이 든 결과와 제출 파일을 실제 PostgreSQL 에 기록하고 다시 읽으면 NUL 자리가 U+FFFD 다`() {
        bed.runner.reply = { call -> if (call.mode == "baseline") FakeRunnerServer.defaultReply(call) else FakeRunnerServer.Reply(200, nulVerdict()) }
        val body = bed.submitBody(SUM, listOf("sum.py" to NUL_FILE))
        val response = mvc.perform(MockMvcRequestBuilders.post("/api/practice/submissions").contentType(MediaType.APPLICATION_JSON)
            .content(body).cookie(bed.ownerCookie())).andReturn().response
        assertEquals(200, response.status, response.contentAsString)
        val data = bed.data(response)
        assertEquals(true, data["recorded"], "실제 DB 에 NUL 이 든 결과를 기록하지 못했다: ${response.contentAsString}")
        val id = data["submission_id"] as String

        // 저장소에서 다시 읽기
        val found = store.findSubmission(UUID.fromString(id))
        assertNotNull(found, "기록했다는 번호가 저장소에 없다")
        val stored = found!!
        assertEquals(replaced(NUL_OUTPUT), stored.output)
        assertEquals(replaced(NUL_NAME), stored.tests[1].name)
        assertEquals(replaced(NUL_MESSAGE), stored.tests[1].message)
        assertEquals(replaced(NUL_FILE), stored.files.single().content)
        assertFalse(stored.toString().contains(NUL))

        // 길로 다시 읽기
        val again = mvc.perform(MockMvcRequestBuilders.get("/api/practice/submissions/$id").cookie(bed.ownerCookie())).andReturn().response
        assertEquals(200, again.status, again.contentAsString)
        val reread = bed.data(again)
        assertEquals(replaced(NUL_OUTPUT), reread["output"])
        @Suppress("UNCHECKED_CAST")
        assertEquals(replaced(NUL_NAME), (reread["tests"] as List<Map<String, Any?>>)[1]["name"])
        assertEquals(listOf(mapOf("path" to "sum.py", "content" to replaced(NUL_FILE))), reread["files"])
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM practice_submission", Int::class.java))
    }
}
