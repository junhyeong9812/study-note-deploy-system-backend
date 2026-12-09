package xyz.junproject.backend.history

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.history.HistoryContent.BIRTH
import xyz.junproject.backend.history.HistoryContent.CS_PATH
import xyz.junproject.backend.history.HistoryContent.CS_QUIZ
import xyz.junproject.backend.history.HistoryContent.CS_STUDY
import xyz.junproject.backend.history.HistoryContent.OWNERSHIP
import xyz.junproject.backend.history.HistoryContent.RUST_PATH
import xyz.junproject.backend.history.HistoryContent.SECRETS
import xyz.junproject.backend.progress.domain.Grade
import java.io.File
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/**
 * 바뀌지 않는 것 — 명세 「task 02 의 계약 (확정)」 backend 7 과 2절 3 · 4행. 방법은 절 단위 학습 조각 5 의 "두 판의 응답 동일성"
 * (`docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md` 고침 1 의 1 · 11): 같은 코드 · 같은 방문자 · 같은 기록 위에
 * 글 저장소의 두 판 — 앞([HistoryContent.before] — 변천사에 정리 글뿐) · 뒤([HistoryContent.after] — 변천사 편에 질문 · 정답 · 학습 콘텐츠가 붙음) — 의 응답을 글자까지 견준다.
 * - `history` 를 푼 적이 없는 방문자의 `cs` 퀴즈 · 단계 학습 · 복습(오늘의 복습 · 위키 복습) · 학습 경로(경로 하나 · 경로 목록의 cs 묶음 · 히스토리)는 글자까지 같다.
 * - 변천사의 읽는 화면 · 트리 · 문서는 학습 콘텐츠가 붙어도 같다(트리 · 글 목록 · 편의 `post.md` 와 그 절).
 * - 콘텐츠가 없는 `history` 편의 학습 경로 칸은 같다 · 그 주제로 부른 퀴즈 · 학습 API 는 404(판정을 넓히기 전의 422 가 아니다).
 * 코드의 앞뒤(기준 SHA 와의 견줌)는 기존 표본 테스트(`StudyTopicContractSampleTest` · `ReviewTodayContractSampleTest`)와 cs 의 기존 테스트가 지킨다.
 */
class HistoryUnchangedResponsesTest {
    @TempDir lateinit var temp: Path

    private lateinit var before: HistoryGitBed
    private lateinit var after: HistoryGitBed
    private val token = "Z".repeat(43)

    @BeforeEach
    fun prepare() {
        before = HistoryGitBed(File(temp.toFile(), "before"), HistoryContent.before())
        after = HistoryGitBed(File(temp.toFile(), "after"), HistoryContent.after())
        listOf(before, after).forEach(::seedCsRecords)
    }

    @AfterEach
    fun close() {
        before.close()
        after.close()
    }

    /** 두 판에 같은 방문자 · 같은 기록(번호 · 시각 고정) — cs 만 풀었다: 어제 맞힌 질문(오늘 복습) · 틀린 질문 · reading 의 읽음 */
    private fun seedCsRecords(bed: HistoryGitBed) {
        val (_, visitor) = bed.knownVisitor(token)
        val yesterday = HistoryGitBed.NOW.minus(Duration.ofDays(1))
        bed.putAttempt(visitor, CS_STUDY, 1, yesterday, Grade.CORRECT, UUID.fromString("00000000-0000-4000-8000-000000000001"))
        bed.putAttempt(visitor, CS_QUIZ, 1, yesterday.plusSeconds(60), Grade.CORRECT, UUID.fromString("00000000-0000-4000-8000-000000000002"))
        bed.putAttempt(visitor, CS_QUIZ, 2, yesterday.plusSeconds(120), Grade.WRONG, UUID.fromString("00000000-0000-4000-8000-000000000003"))
        bed.putReadingMark(visitor, HistoryContent.CS_READING, yesterday.plusSeconds(180))
    }

    private val cookie get() = Cookie(HistoryGitBed.VISITOR_COOKIE, token)

    /** 두 판의 같은 요청 — 상태와 몸이 글자까지 같다 */
    private fun assertSame(what: String, request: HistoryGitBed.(Cookie) -> MockHttpServletResponse) {
        val old = before.request(cookie)
        val new = after.request(cookie)
        assertEquals(200, old.status, "준비: $what 이 앞 판에서 200 이 아니다: ${before.text(old)}")
        assertEquals(old.status, new.status, "$what: 상태가 바뀌었다 — ${after.text(new)}")
        assertEquals(before.text(old), after.text(new), "$what: 응답이 글자까지 같지 않다")
    }

    // ── cs 는 글자까지 같다 ─────────────────────────────

    @Test
    fun `history 를 푼 적이 없는 방문자에게 cs 의 퀴즈 응답이 글자까지 같다`() {
        assertSame("퀴즈 질문(학습 콘텐츠 있는 주제)") { quizQuestions(CS_STUDY, it) }
        assertSame("퀴즈 질문(학습 콘텐츠 없는 주제)") { quizQuestions(CS_QUIZ, it) }
        assertSame("위키 복습 /api/quiz/review") { quizReview(it) }
    }

    @Test
    fun `history 를 푼 적이 없는 방문자에게 cs 의 단계 학습과 오늘의 복습 응답이 글자까지 같다`() {
        assertSame("단계 학습 주제") { studyTopic(CS_STUDY, it) }
        assertSame("오늘의 복습") { reviewToday(it) }
        assertTrue(after.text(after.reviewToday(cookie)).contains(CS_STUDY), "준비: 오늘의 복습에 cs 항목이 없다(견줌이 빈 것끼리다)")
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `history 를 푼 적이 없는 방문자에게 cs 의 학습 경로 응답이 글자까지 같다`() {
        assertSame("경로 하나 cs/os") { learningPath(CS_PATH, it) }
        assertSame("히스토리") { learningHistory(it) }
        // 경로 목록 — cs 묶음(history 묶음이 아닌 것)과 이어서 공부 · 판
        fun csPart(bed: HistoryGitBed): Map<String, Any?> {
            val data = bed.data(bed.learningPaths(cookie))
            return data - "groups" + ("groups" to (data["groups"] as List<Map<String, Any?>>).filter { it["section"] != "history" })
        }
        val old = csPart(before)
        assertTrue((old["groups"] as List<*>).isNotEmpty(), "준비: cs 묶음이 없다")
        assertEquals(old, csPart(after), "경로 목록의 cs 묶음 · 이어서 공부가 바뀌었다")
    }

    // ── 변천사의 읽는 화면 · 트리 · 문서 ───────────────────

    @Test
    fun `학습 콘텐츠가 붙어도 트리와 글 목록이 글자까지 같다`() {
        assertSame("트리") { get("/api/tree") }
        assertSame("글 목록") { get("/api/docs") }
        assertTrue(SECRETS.none { after.text(after.get("/api/tree")).contains(it) })
    }

    @Test
    fun `학습 콘텐츠가 붙어도 변천사 편의 post 와 그 절이 글자까지 같다`() {
        listOf(BIRTH, OWNERSHIP, HistoryContent.EDITION).forEach { topic ->
            assertSame("문서 $topic/post.md") { get("/api/doc", "path" to "$topic/post.md") }
            assertSame("절 $topic/post.md") { get("/api/doc/sections", "path" to "$topic/post.md") }
        }
    }

    // ── 콘텐츠가 없는 편 ───────────────────────────────

    @Test
    fun `콘텐츠가 없는 history 편의 학습 경로 칸은 같고 그 주제의 퀴즈와 학습 요청은 404 다`() {
        val old = before.topicsOf(before.data(before.learningPath(RUST_PATH, cookie))).getValue(OWNERSHIP)
        val new = after.topicsOf(after.data(after.learningPath(RUST_PATH, cookie))).getValue(OWNERSHIP)
        assertEquals(old, new, "콘텐츠가 없는 편의 학습 경로 칸이 바뀌었다")
        assertEquals("reading", new["kind"])
        listOf(before, after).forEach { bed ->
            val quiz = bed.quizQuestions(OWNERSHIP, cookie)
            assertEquals(404, quiz.status, "콘텐츠가 없는 편의 퀴즈 요청: ${bed.text(quiz)}")
            assertEquals("not_found", bed.errorCode(quiz))
            val study = bed.studyTopic(OWNERSHIP, cookie)
            assertEquals(404, study.status, "콘텐츠가 없는 편의 단계 학습 요청: ${bed.text(study)}")
            assertEquals("not_found", bed.errorCode(study))
        }
    }
}
