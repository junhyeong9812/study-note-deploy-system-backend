package xyz.junproject.backend.quiz.usecase

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xyz.junproject.backend.study.usecase.StudyService
import java.text.Normalizer

/**
 * 변천사(`history/`) 주제 경로의 판정 — 명세 study-note 저장소 `docs/cross-cutting/plans/2026-12-10/history-update/requirement-spec.md`
 * 「task 02 의 계약 (확정)」 backend 1 · 2절의 신뢰 경계 불변식("판정을 넓혀도 경로 밖 읽기 · 숨김 우회가 생기지 않는다").
 * 계약: `cs` · `playground` 의 식은 글자 그대로 두고, 따로 더한 식 = `history/S/S`, `S = [A-Za-z0-9][A-Za-z0-9가-힣._-]{0,99}` —
 * 정확히 두 마디 · 첫 글자는 ASCII 글자 · 숫자 · 한글은 음절(U+AC00 ~ U+D7A3)만 · 대소문자를 가린다 · 전체 일치. 실습 폴더는 지금처럼 주제가 아니다.
 * 퀴즈의 판정([QuizService.isTopicPath])과 단계 학습의 판정([StudyService.isTopicPath] = 퀴즈의 판정 + `.md` 로 끝나지 않음)을 함께 본다.
 * 각 표는 틀린 줄을 모두 모아 한 번에 보인다(글자는 코드 포인트로 적어 보이지 않는 글자도 드러낸다).
 */
class HistoryTopicPathTest {
    private fun shown(value: String): String =
        "\"$value\"" + (if (value.any { it.code < 0x20 || it.code > 0x7E }) " " + value.codePoints().toArray().joinToString(" ") { "U+%04X".format(it) } else "")

    private fun quizMismatches(values: List<String>, expected: Boolean): List<String> =
        values.filter { value -> QuizService.isTopicPath(value) != expected }.map(::shown)

    private fun studyMismatches(values: List<String>, expected: Boolean): List<String> =
        values.filter { value -> StudyService.isTopicPath(value) != expected }.map(::shown)

    // ── 받는 것 ────────────────────────────────────────────

    /** 받아야 하는 변천사 주제 — 실제 편의 꼴(한글 편 · 숫자로 시작 · 점 · 밑줄 · 붙임표)과 경계(마디 100자 · 한글 음절의 양 끝) */
    private val acceptedHistory = listOf(
        "history/rust/01-탄생-1.0",
        "history/rust/02-에디션",
        "history/java/99-그-뒤",
        "history/database/01-관계형-시대",
        "history/web/03-HTML-CSS-진화",
        "history/spring/boot-4.x",
        "history/java/jdk-1.0",
        "history/2026/x",                                   // QuizTopicPathTest 의 거절 표에서 옮김(계약 backend 1 이 정한 변경)
        "history/a/b",
        "history/A9/Z.z_y-1",
        "history/linux-container/01-cgroups",
        "history/rust/0가",                                 // 한글 음절의 첫 글자 U+AC00
        "history/rust/0힣",                                 // 한글 음절의 끝 글자 U+D7A3
        "history/" + "a".repeat(100) + "/b",                // 마디 100자(첫 마디)
        "history/rust/a" + "가".repeat(99),                 // 마디 100자(한글이 든 둘째 마디)
    )

    @Test
    fun `변천사의 두 마디 주제 경로를 퀴즈와 단계 학습이 받는다 - 한글 편 이름 포함`() {
        assertEquals(emptyList<String>(), quizMismatches(acceptedHistory, expected = true), "퀴즈가 받아야 하는데 받지 않은 history 경로")
        assertEquals(emptyList<String>(), studyMismatches(acceptedHistory, expected = true), "단계 학습이 받아야 하는데 받지 않은 history 경로")
    }

    // ── 거절 표 ────────────────────────────────────────────

    private val nfdBirth: String = Normalizer.normalize("history/rust/01-탄생-1.0", Normalizer.Form.NFD)

    /** 거절해야 하는 변천사 경로 — 계약 backend 1 의 거절 표 + 설계 선검증의 공격 문자열(second.md 2절) */
    private val rejectedHistory = linkedMapOf(
        "한 마디" to listOf("history", "history/", "history/rust", "history/rust/"),
        "세 마디 이상" to listOf("history/rust/a/b", "history/linux-container/linux/01-x", "history/rust/01-탄생-1.0/post.md/x"),
        "경로 벗어남(..)" to listOf("history/rust/..", "history/../cs/os", "history/rust/../../cs/os", "history/../../etc", "history/rust/01-탄생-1.0/../../../cs/os"),
        "점으로 시작하는 마디" to listOf("history/rust/.x", "history/.git/x", "history/rust/.", "history/./rust", "history/rust/.hidden"),
        "조합형(NFD)" to listOf(nfdBirth, Normalizer.normalize("history/rust/02-에디션", Normalizer.Form.NFD)),
        "호환 자모 · 첫가끝 자모 · 반각 한글" to listOf("history/rust/01-ㅌㅐㅇ", "history/rust/0타", "history/rust/01-ᆨ", "history/rust/0ﾾ"),
        "전각 글자" to listOf("history/rust/０１-x", "history／rust／01-x", "history/rust/01／x", "ｈistory/rust/x", "history/ｒust/x"),
        "인코딩된 구분자(%2F)" to listOf("history%2Frust%2F01-x", "history/rust%2F01", "history/rust/01%2Fx", "history/rust/01%252Fx", "history/rust/01-%ED%83%84"),
        "역슬래시" to listOf("history\\rust\\01-x", "history/rust\\01", "history/rust/01\\x"),
        "빈칸 · 보이지 않는 빈칸" to listOf("history/rust/01 탄생", "history/rust/01-탄생 ", " history/rust/x", "history/rust/01 x", "history/rust/01　x", "history/rust/​01"),
        "끝 · 처음의 / 와 빈 마디" to listOf("history/rust/01-x/", "/history/rust/x", "./history/rust/x", "history//rust", "history/rust//x"),
        "한글로 시작하는 마디" to listOf("history/rust/탄생-1.0", "history/러스트/01-x", "history/rust/그-뒤", "history/변천/사"),
        "실습 폴더" to listOf("history/rust/practice", "history/practice/x"),
        "대소문자 · 첫 마디가 다름" to listOf("History/rust/x", "HISTORY/rust/x", "historyx/rust/x", "xhistory/rust/x", "history-old/rust/x", "histories/rust/x"),
        "제어 글자 · 콜론 · NUL" to listOf("history/rust/x\n", "history/rust/x\r", "history/rust/x\ny", "history/rust/x:y", "history/rust/x\u0000", "history/rust/x\u0000.md"),
        "음절 밖의 글자" to listOf("history/rust/01-漢", "history/rust/01-é", "history/rust/0꯿", "history/rust/0힤", "history/rust/01-😀"),
        "마디 101자" to listOf("history/" + "a".repeat(101) + "/b", "history/rust/a" + "가".repeat(100)),
    )

    @Test
    fun `변천사 경로의 거절 표 - 마디 수 경로 벗어남 비슷한 글자 인코딩 빈칸 실습 폴더를 퀴즈와 단계 학습이 모두 거절한다`() {
        assertTrue(nfdBirth != "history/rust/01-탄생-1.0", "준비: NFD 로 바꾼 글자가 NFC 와 같다(테스트가 아무것도 보지 않는다)")
        val wrong = rejectedHistory.flatMap { (what, values) ->
            quizMismatches(values, expected = false).map { "[$what · 퀴즈] $it" } + studyMismatches(values, expected = false).map { "[$what · 단계 학습] $it" }
        }
        assertEquals(emptyList<String>(), wrong, "받지 않아야 하는데 받은 history 경로")
    }

    @Test
    fun `md 로 끝나는 마디는 지금의 성질 그대로 - 퀴즈의 판정은 받고 단계 학습의 판정은 받지 않는다`() {
        val endsWithMd = listOf("history/rust/x.md", "history/rust/01-탄생-1.0.md", "history/rust/X.MD")
        assertEquals(emptyList<String>(), quizMismatches(endsWithMd, expected = true), "퀴즈의 판정이 . 이 든 마디를 받지 않았다(cs 와 같은 지금의 성질)")
        assertEquals(emptyList<String>(), studyMismatches(endsWithMd, expected = false), "단계 학습이 .md 로 끝나는 주제를 받았다")
        // cs 도 같은 성질(대조)
        assertTrue(QuizService.isTopicPath("cs/os/x.md") && !StudyService.isTopicPath("cs/os/x.md"), "cs 의 .md 마디의 성질이 바뀌었다")
    }

    // ── cs · playground 는 글자 그대로 ──────────────────────

    @Test
    fun `cs 와 playground 의 판정은 한 글자도 바뀌지 않는다 - 한글이 든 cs 경로와 다섯 마디는 여전히 거절`() {
        val stillRejected = listOf(
            "cs/운영체제", "cs/os/01-프로세스", "cs/os/01-탄생-1.0", "cs/os/프로세스", "playground/한글/x", "playground/python/07-이분-탐색",
            "cs/a/b/c/d/e", "playground/a/b/c/d/e",
            "cs/os/practice", "playground/cse/practice",
            "cs/history/rust/01-탄생-1.0",                   // cs 아래에 history 라는 폴더가 있어도 cs 의 규칙(한글 없음)
            "cs/" + Normalizer.normalize("탄생", Normalizer.Form.NFD),
        )
        val stillAccepted = listOf(
            "cs/os", "cs/a/b/c/d", "cs/history/x", "cs/history/rust/01-birth", "playground/cse/05-number-theory",
            "playground/python/python-data-structures/07-bisect",
        )
        assertEquals(emptyList<String>(), quizMismatches(stillRejected, expected = false), "cs · playground 의 거절이 바뀌었다(퀴즈)")
        assertEquals(emptyList<String>(), studyMismatches(stillRejected, expected = false), "cs · playground 의 거절이 바뀌었다(단계 학습)")
        assertEquals(emptyList<String>(), quizMismatches(stillAccepted, expected = true), "cs · playground 의 받음이 바뀌었다(퀴즈)")
        assertEquals(emptyList<String>(), studyMismatches(stillAccepted, expected = true), "cs · playground 의 받음이 바뀌었다(단계 학습)")
    }

    @Test
    fun `history 의 두 마디 규칙은 cs 와 playground 로 새지 않고 cs 의 1 에서 4 마디 규칙도 history 로 새지 않는다`() {
        // cs 에 한글 · history 에 1 · 3 · 4 마디가 열리면 두 식을 하나로 합친 것이다
        assertEquals(emptyList<String>(), quizMismatches(listOf("cs/rust/01-탄생-1.0", "playground/rust/01-탄생-1.0"), expected = false), "cs · playground 에 한글이 열렸다")
        assertEquals(emptyList<String>(), quizMismatches(listOf("history/rust", "history/a/b/c", "history/a/b/c/d"), expected = false), "history 에 두 마디 밖이 열렸다")
    }
}
