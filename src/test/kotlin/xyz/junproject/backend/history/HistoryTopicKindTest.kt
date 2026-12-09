package xyz.junproject.backend.history

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xyz.junproject.backend.history.HistoryContent.BIRTH
import xyz.junproject.backend.history.HistoryContent.DEEP
import xyz.junproject.backend.history.HistoryContent.EDITION
import xyz.junproject.backend.history.HistoryContent.NO_ANSWER
import xyz.junproject.backend.history.HistoryContent.OWNERSHIP
import xyz.junproject.backend.history.HistoryContent.RUST_PATH
import xyz.junproject.backend.history.HistoryContent.UNSPLITTABLE
import xyz.junproject.backend.progress.domain.Grade
import java.nio.file.Path
import java.time.Duration

/**
 * 변천사 편의 학습 경로 종류와 끝냄 — 명세 「task 02 의 계약 (확정)」 backend 5 · 6 과 2절 6행(끝냄), 학습 경로 계약
 * (`docs/cross-cutting/plans/2026-12-06/learning-path/requirement-spec.md` — "종류는 트리만으로 · `/reading` 은 기다리지 않는다", 조각 2 의 설계 선검증 반영 4항).
 * - 종류: 트리를 만들 때 쓰는 그 파일 목록(숨김으로 거르기 전)에서 `history` 편에 세 파일(`1-question.md` · `3-answer.md` · `4-study.md`)이 모두 있고
 *   주제 경로의 판정을 통과하면 `quiz`, 아니면 `reading`(세 파일이 있는데 판정 밖이면 `reading` + 경고 로그). 질문 글을 쪼갤 수 없으면 `quiz` + `no_quiz`.
 * - 종류를 쓰는 다섯 곳(경로 목록 · 경로 하나 · 히스토리 · "다 읽음" 쓰기 · 채팅의 주제 자리)이 같은 답 · 요청마다 git 을 읽지 않는다.
 * - 끝냄: `quiz` 는 지금 판의 질문마다 가장 나중 채점이 정답 · 옛 "다 읽음" 줄은 지우지 않되 끝냄 · 읽음 수에 쓰지 않는다 · 그 편의 "다 읽음" 켜기 · 끄기 409 ·
 *   `reading` 편의 "다 읽음"은 그대로.
 * 실제 설정(`learning-paths.json` — history 묶음의 rust 갈래)과 실제 [xyz.junproject.backend.shared.infra.GitRepository](가짜 git — [HistoryGitBed]).
 * 트리 입력에서 질문 · 정답 글이 숨겨진 뒤에도 종류가 맞는지를 보려고 가짜 글 저장소가 아니라 숨김을 거르는 실제 글 저장소를 쓴다.
 */
class HistoryTopicKindTest {
    @TempDir lateinit var temp: Path

    private lateinit var bed: HistoryGitBed

    @BeforeEach
    fun prepare() {
        bed = HistoryGitBed(temp.toFile(), HistoryContent.after())
    }

    @AfterEach
    fun close() = bed.close()

    private fun pathTopics(vararg cookies: jakarta.servlet.http.Cookie) = bed.topicsOf(bed.data(bed.learningPath(RUST_PATH, *cookies)))

    @Suppress("UNCHECKED_CAST")
    private fun rustSummary(vararg cookies: jakarta.servlet.http.Cookie): Map<String, Any?> {
        val groups = bed.data(bed.learningPaths(*cookies))["groups"] as List<Map<String, Any?>>
        return groups.flatMap { it["paths"] as List<Map<String, Any?>> }.single { it["id"] == RUST_PATH }
    }

    @Suppress("UNCHECKED_CAST")
    private fun todayOf(history: Map<String, Any?>): Map<String, Any?>? =
        (history["days"] as List<Map<String, Any?>>).singleOrNull { it["date"] == HistoryGitBed.TODAY.toString() }

    // ── 종류 ────────────────────────────────────────────

    @Test
    fun `세 파일이 모두 있는 변천사 편은 quiz 이고 하나라도 없으면 reading 이다`() {
        val topics = pathTopics()
        assertEquals(setOf(BIRTH, EDITION, OWNERSHIP, DEEP, UNSPLITTABLE, NO_ANSWER), topics.keys, "경로의 편: ${topics.keys}")
        val kinds = topics.mapValues { it.value["kind"] }
        assertEquals(mapOf(BIRTH to "quiz", EDITION to "reading", OWNERSHIP to "reading", DEEP to "reading", UNSPLITTABLE to "quiz", NO_ANSWER to "reading"), kinds,
            "편의 종류 — 01 은 세 파일 · 02 는 학습 콘텐츠 없음 · 03 은 정리 글뿐 · 04/05 는 판정 밖 · 06 은 쪼갤 수 없음 · 07 은 정답 글 없음")
        assertEquals(2, topics.getValue(BIRTH)["questions_total"], "quiz 편의 질문 수(숨긴 질문 글을 판에서 읽어 센다)")
        assertEquals("not_started", topics.getValue(BIRTH)["state"])
        listOf(EDITION, OWNERSHIP, NO_ANSWER, DEEP).forEach { topic -> assertEquals(0, topics.getValue(topic)["questions_total"], "reading 편 $topic 의 질문 수") }
    }

    @Test
    fun `질문 글을 쪼갤 수 없는 변천사 편은 cs 처럼 quiz 이고 no_quiz 다`() {
        val unsplittable = pathTopics().getValue(UNSPLITTABLE)
        assertEquals("quiz", unsplittable["kind"])
        assertEquals("no_quiz", unsplittable["state"], "쪼갤 수 없는 편이 reading 으로 떨어지면 옛 다 읽음이 끝냄을 뒤집는다: $unsplittable")
        val (cookie, _) = bed.knownVisitor()
        assertEquals(409, bed.reading(UNSPLITTABLE, true, cookie).status, "no_quiz 편에 다 읽음을 받았다")
    }

    @Test
    fun `세 파일이 있어도 주제 경로의 판정 밖인 편은 reading 이고 경고 로그를 남긴다`() {
        assertEquals("reading", pathTopics().getValue(DEEP)["kind"])
        assertTrue(bed.logs.lines.any { it.startsWith("WARN") && it.contains(DEEP) }, "판정 밖 편의 경고 로그가 없다: ${bed.logs.lines.filter { it.startsWith("WARN") }}")
        val (cookie, _) = bed.knownVisitor()
        val marked = bed.reading(DEEP, true, cookie)
        assertEquals(200, marked.status, "판정 밖 편은 다 읽음으로 끝낼 수 있어야 한다(끝낼 길이 없는 편이 생긴다): ${bed.text(marked)}")
        assertEquals("completed", pathTopics(cookie).getValue(DEEP)["state"])
    }

    @Test
    fun `종류를 쓰는 다섯 곳이 같은 답을 낸다 - 경로 목록 경로 하나 히스토리 다 읽음 쓰기 채팅의 주제 자리`() {
        val (cookie, visitor) = bed.knownVisitor()
        // reading 편 둘을 오늘 읽음으로 · quiz 편에 옛 읽음 표시(퀴즈가 생기기 전에 누른 것)
        assertEquals(200, bed.reading(EDITION, true, cookie).status, "준비: 02(학습 콘텐츠 없음)는 reading")
        assertEquals(200, bed.reading(OWNERSHIP, true, cookie).status, "준비: 03 은 reading")
        bed.putReadingMark(visitor, BIRTH, bed.clock.instant().minusSeconds(60))

        // 경로 하나
        val detail = pathTopics(cookie)
        assertEquals(mapOf(BIRTH to "not_started", EDITION to "completed", OWNERSHIP to "completed"),
            listOf(BIRTH, EDITION, OWNERSHIP).associateWith { detail.getValue(it)["state"] }, "경로 하나의 상태")
        // 경로 목록 — 끝낸 편은 reading 둘뿐 · 다음 편은 quiz 가 된 01
        val summary = rustSummary(cookie)
        assertEquals(2, summary["topics_completed"], "경로 목록이 quiz 편의 옛 읽음을 끝냄으로 셌다: $summary")
        @Suppress("UNCHECKED_CAST")
        assertEquals(BIRTH, (summary["next_topic"] as Map<String, Any?>?)?.get("topic"), "경로 목록의 다음 편: $summary")
        // 히스토리 — 오늘의 읽음 수는 reading 편의 표시만
        val today = todayOf(bed.data(bed.learningHistory(cookie))) ?: fail("오늘이 히스토리에 없다")
        assertEquals(2, today["read"], "히스토리가 quiz 편의 옛 읽음을 셌다: $today")
        // 다 읽음 쓰기
        assertEquals(409, bed.reading(BIRTH, true, cookie).status, "quiz 편에 다 읽음을 받았다")
        assertEquals(409, bed.reading(UNSPLITTABLE, true, cookie).status, "no_quiz 인 quiz 편에 다 읽음을 받았다")
        // 채팅의 주제 자리 — quiz 편만 자리가 있다
        assertNotNull(bed.learning.quizTopicPlace("kind-test", BIRTH), "quiz 편의 주제 자리가 없다")
        assertNotNull(bed.learning.quizTopicPlace("kind-test", UNSPLITTABLE), "no_quiz 인 quiz 편의 주제 자리가 없다")
        listOf(EDITION, OWNERSHIP, NO_ANSWER, DEEP).forEach { topic -> assertNull(bed.learning.quizTopicPlace("kind-test", topic), "reading 편 $topic 에 주제 자리가 있다") }
        assertEquals(RUST_PATH, bed.learning.quizTopicPlace("kind-test", BIRTH)?.pathId)
    }

    @Test
    fun `종류 판정은 요청마다 git 을 읽지 않는다 - 트리를 만든 뒤 git 이 죽어도 다 읽음 쓰기와 채팅의 주제 자리가 같은 답`() {
        val (cookie, visitor) = bed.knownVisitor()
        bed.putReadingMark(visitor, BIRTH, bed.clock.instant().minusSeconds(120))
        bed.tree.get("prime")                       // 트리를 만든다(동기화 뒤의 상태)
        val placeBefore = bed.learning.quizTopicPlace("kind-test", BIRTH)
        assertNotNull(placeBefore, "준비: git 이 살아 있을 때 quiz 편의 자리가 없다")

        bed.breakGit()
        assertEquals(409, bed.reading(BIRTH, true, cookie).status, "git 이 죽자 quiz 편의 다 읽음 거절이 바뀌었다(요청마다 git 을 읽는다)")
        assertEquals("quiz_topic", bed.errorCode(bed.reading(BIRTH, false, cookie)))
        val saved = bed.reading(OWNERSHIP, true, cookie)
        assertEquals(200, saved.status, "git 이 죽자 reading 편의 다 읽음이 저장되지 않았다(요청마다 git 을 읽는다): ${bed.text(saved)}")
        assertEquals(200, bed.reading(EDITION, true, cookie).status, "git 이 죽자 질문 글이 숨겨진 reading 편의 다 읽음이 저장되지 않았다")
        assertEquals(placeBefore, bed.learning.quizTopicPlace("kind-test", BIRTH), "git 이 죽자 채팅의 주제 자리가 바뀌었다")
        assertNull(bed.learning.quizTopicPlace("kind-test", EDITION), "git 이 죽자 reading 편에 주제 자리가 생겼다")
        // 히스토리는 질문 수를 세지 못해도 읽음 수를 낸다 — 그 수는 reading 편의 표시만(트리만으로 가른다)
        val today = todayOf(bed.data(bed.learningHistory(cookie))) ?: fail("오늘이 히스토리에 없다")
        assertEquals(2, today["read"], "git 이 죽자 히스토리의 읽음 수가 quiz 편의 옛 표시를 셌다: $today")
    }

    // ── 끝냄 ────────────────────────────────────────────

    @Test
    fun `quiz 가 된 편은 지금 판의 질문을 모두 맞혀야 completed 다`() {
        val (cookie, visitor) = bed.knownVisitor()
        val start = bed.clock.instant().minus(Duration.ofHours(3))
        bed.putAttempt(visitor, BIRTH, 1, start, Grade.CORRECT)
        assertEquals("in_progress", pathTopics(cookie).getValue(BIRTH)["state"], "질문 하나만 맞혔는데")
        bed.putAttempt(visitor, BIRTH, 2, start.plusSeconds(600), Grade.WRONG)
        assertEquals("in_progress", pathTopics(cookie).getValue(BIRTH)["state"], "둘째 질문이 틀렸는데")
        bed.putAttempt(visitor, BIRTH, 2, start.plusSeconds(1_200), Grade.CORRECT)
        val done = pathTopics(cookie).getValue(BIRTH)
        assertEquals("completed", done["state"], "모든 질문의 가장 나중 채점이 맞음인데: $done")
        assertEquals(2, done["questions_correct"])
        // 가장 나중 채점이 틀림이면 다시 끝나지 않은 것
        bed.putAttempt(visitor, BIRTH, 1, start.plusSeconds(1_800), Grade.WRONG)
        assertEquals("in_progress", pathTopics(cookie).getValue(BIRTH)["state"], "가장 나중 채점이 틀림인데 completed")
    }

    @Test
    fun `quiz 가 된 편의 옛 다 읽음 줄은 표에 남지만 끝냄과 읽음 수에 쓰지 않고 켜기 끄기 모두 409 다`() {
        val (cookie, visitor) = bed.knownVisitor()
        bed.putReadingMark(visitor, BIRTH, bed.clock.instant().minusSeconds(300))
        val rowsBefore = bed.records.readingMarks.toList()
        assertEquals("not_started", pathTopics(cookie).getValue(BIRTH)["state"], "옛 다 읽음으로 quiz 편을 끝냈다")
        assertEquals(0, rustSummary(cookie)["topics_completed"], "경로 목록이 옛 다 읽음을 끝냄으로 셌다")
        val today = todayOf(bed.data(bed.learningHistory(cookie)))
        assertEquals(0, (today?.get("read") ?: 0), "히스토리의 읽음 수가 옛 다 읽음을 셌다: $today")

        listOf(true, false).forEach { read ->
            val response = bed.reading(BIRTH, read, cookie)
            assertEquals(409, response.status, "quiz 편의 다 읽음 read=$read: ${bed.text(response)}")
            assertEquals("quiz_topic", bed.errorCode(response))
        }
        assertEquals(rowsBefore, bed.records.readingMarks.toList(), "옛 다 읽음 줄이 지워지거나 새 줄이 생겼다")
        assertTrue(bed.records.readingMarks.any { it.topicPath == BIRTH && it.read }, "옛 다 읽음 줄을 지웠다")
    }

    @Test
    fun `reading 편의 다 읽음은 그대로 켜고 끈다 - 질문 글이 숨겨진 편 포함`() {
        val (cookie, _) = bed.knownVisitor()
        listOf(OWNERSHIP, EDITION, NO_ANSWER).forEach { topic ->
            val on = bed.reading(topic, true, cookie)
            assertEquals(200, on.status, "$topic 다 읽음 켜기: ${bed.text(on)}")
            assertEquals(true, bed.data(on)["read"])
            assertEquals("completed", pathTopics(cookie).getValue(topic)["state"], "$topic 이 읽음으로 끝나지 않았다")
            val off = bed.reading(topic, false, cookie)
            assertEquals(200, off.status, "$topic 다 읽음 끄기: ${bed.text(off)}")
            assertEquals(false, bed.data(off)["read"])
            assertEquals("not_started", pathTopics(cookie).getValue(topic)["state"], "$topic 의 읽음을 끄지 못했다")
        }
    }
}
