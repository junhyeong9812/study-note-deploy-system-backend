package xyz.junproject.backend.quiz.usecase

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * 퀴즈가 받는 주제 경로의 판정([QuizService.isTopicPath]) — 퀴즈의 모든 길(질문 받기 · 답 내기 · 다시 보기 · 복습 목록 · 진행)이 이 판정 하나를 쓴다.
 * 계약: 첫 조각이 `cs` · `playground` · `languages` 가운데 하나이고 그 뒤 조각 1~4개(조각은 영숫자로 시작하고 영숫자 · `.` `_` `-` 만, 100자까지).
 * 실습 폴더(둘째 이후 조각이 `practice`)는 어느 쪽에서도 주제가 아니다. 그 밖의 첫 조각은 받지 않는다.
 * 여기서는 `cs` · `playground` 를 본다(`languages` 는 [LanguagesTopicPathTest] · `history` 의 두 마디 규칙은 [HistoryTopicPathTest]).
 * 각 표는 틀린 줄을 모두 모아 한 번에 보인다.
 */
class QuizTopicPathTest {
    private fun mismatches(values: List<String>, expected: Boolean): List<String> =
        values.filter { value -> QuizService.isTopicPath(value) != expected }.map { value -> "\"${value.replace("\n", "\\n").replace("\r", "\\r")}\"" }

    @Test
    fun `cs 아래의 주제 경로는 지금처럼 받는다 - 조각 1개부터 4개까지`() {
        val accepted = listOf(
            "cs/os",
            "cs/os/process",
            "cs/algorithm/06-binary-search",
            "cs/architecture/domain-modeling/00-overview",
            "cs/a/b/c/d",
            "cs/v1.2_x-y/A9",
            "cs/" + "a".repeat(100),
        )
        assertEquals(emptyList<String>(), mismatches(accepted, expected = true), "받아야 하는데 받지 않은 cs 경로")
    }

    @Test
    fun `cs 아래라도 꼴이 틀리거나 실습 폴더면 지금처럼 받지 않는다`() {
        val rejected = listOf(
            "cs", "cs/", "cs/a/b/c/d/e", "cs//os", "cs/os/", "/cs/os", "./cs/os", "cs/../languages/kotlin", "cs/os/../net",
            "cs/./os", "cs/.hidden", "cs/-os", "cs/_os", "cs/os process", "cs/os\nx", "cs/os\r", "cs/os:x", "cs\\os\\process",
            "CS/os", "Cs/os", "cs/" + "a".repeat(101),
            "cs/os/practice", "cs/os/process/practice/01-process-table", "cs/practice/x",
        )
        assertEquals(emptyList<String>(), mismatches(rejected, expected = false), "받지 않아야 하는데 받은 cs 경로")
    }

    @Test
    fun `playground 아래의 주제 경로를 받는다 - 실제 주제의 깊이 셋과 넷`() {
        val accepted = listOf(
            "playground/python/python-data-structures/07-bisect",   // 조각 넷: 갈래/분류/NN-id
            "playground/cse/05-number-theory",                      // 조각 셋: cse/장
        )
        assertEquals(emptyList<String>(), mismatches(accepted, expected = true), "받아야 하는데 받지 않은 playground 경로")
    }

    @Test
    fun `playground 아래의 주제 경로는 cs 와 같은 조각 규칙으로 받는다 - 조각 1개부터 4개까지`() {
        val accepted = listOf(
            "playground/cse",
            "playground/a/b/c/d",
            "playground/v1.2_x-y/A9",
            "playground/Python/Data-Structures/07-Bisect",          // 둘째 이후 조각의 대문자는 cs 와 같이 받는다
            "playground/" + "a".repeat(100),
        )
        assertEquals(emptyList<String>(), mismatches(accepted, expected = true), "받아야 하는데 받지 않은 playground 경로")
    }

    @Test
    fun `playground 아래라도 꼴이 틀리면 받지 않는다 - 조각 5개 빈 조각 경로 벗어남 대문자 첫 조각`() {
        val rejected = listOf(
            "playground",                                           // 조각 없이
            "playground/",                                          // 빈 조각
            "playground/a/b/c/d/e",                                 // 조각 다섯
            "playground/python/python-data-structures/07-bisect/extra/more",   // 첫 조각 뒤 조각 다섯
            "playground//cse",
            "playground/cse/",
            "/playground/cse/05-number-theory",
            "./playground/cse/05-number-theory",
            "playground/../cs/os/process",
            "playground/cse/../../cs/os",
            "playground/./cse",
            "playground/.hidden",
            "playground/-cse",
            "playground/cse 05",
            "playground/cse\n05",
            "playground/cse\r",
            "playground/cse:05",
            "playground\\cse\\05-number-theory",
            "playground/" + "a".repeat(101),
            "Playground/cse/05-number-theory",
            "PLAYGROUND/cse/05-number-theory",
        )
        assertEquals(emptyList<String>(), mismatches(rejected, expected = false), "받지 않아야 하는데 받은 playground 경로")
    }

    @Test
    fun `playground 아래의 실습 폴더는 주제가 아니다`() {
        val rejected = listOf(
            "playground/python/python-data-structures/07-bisect/practice",
            "playground/python/python-data-structures/practice/01-x",
            "playground/cse/practice",
            "playground/practice/x",
        )
        assertEquals(emptyList<String>(), mismatches(rejected, expected = false), "받지 않아야 하는데 받은 실습 폴더")
    }

    @Test
    fun `받는 뿌리 밖의 첫 조각은 받지 않는다`() {
        val rejected = listOf(
            "reference/kotlin/basics", "practice/cs/os", "docs/design", "templates/topic",
            "playgroundx/cse/05-number-theory", "playground-extra/cse", "xplayground/cse", "csx/os", "csharp/linq",
            "issue/gc-pause", "", "/", "cse/05-number-theory", "python/python-data-structures/07-bisect",
        )
        assertEquals(emptyList<String>(), mismatches(rejected, expected = false), "받지 않아야 하는데 받은 경로")
    }
}
