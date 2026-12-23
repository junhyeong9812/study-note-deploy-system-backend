package xyz.junproject.backend.quiz.usecase

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import xyz.junproject.backend.quiz.LanguagesQuizContent.CS
import xyz.junproject.backend.quiz.LanguagesQuizContent.ENDS_WITH_FILE_NAME
import xyz.junproject.backend.quiz.LanguagesQuizContent.LANGUAGES
import xyz.junproject.backend.quiz.LanguagesQuizContent.REJECTED
import xyz.junproject.backend.study.usecase.StudyService

/**
 * 언어 주제(`languages/`) 경로의 판정 — 명세 study-note 저장소 `docs/cross-cutting/plans/2026-12-23/languages-in-path/requirement-spec.md` 2절의
 * 불변식 1(신뢰 경계가 그대로다)과 설계 `…/learning-path-config/design-languages.md` 1.3 의 받음 · 거절의 값.
 * 계약: `languages` 의 마디 규칙은 `cs` 와 같다(뒤 마디 1 ~ 4개 · 영숫자로 시작하는 ASCII 마디 · 실습 폴더 아님). 퀴즈의 판정([QuizService.isTopicPath])과
 * 단계 학습의 판정([StudyService.isTopicPath])을 함께 본다. `cs` · `playground` · `history` 가 그대로인 것은 [QuizTopicPathTest] 와 [HistoryTopicPathTest] 가 본다.
 * 각 표는 틀린 줄을 모두 모아 한 번에 보인다.
 */
class LanguagesTopicPathTest {
    private val judgements = mapOf<String, (String) -> Boolean>("퀴즈" to QuizService::isTopicPath, "단계 학습" to StudyService::isTopicPath)

    private fun shown(value: String) = "\"" + value.map { if (it.code < 0x20) "\\u%04X".format(it.code) else it.toString() }.joinToString("") + "\""

    private fun mismatches(values: List<String>, expected: Boolean): List<String> =
        judgements.flatMap { (name, isTopicPath) -> values.filter { isTopicPath(it) != expected }.map { "[$name] ${shown(it)}" } }

    /** 글 저장소의 실제 주제 — 언어 열넷에서 하나씩. web-api 는 언어 바로 아래가 주제이고 나머지는 syntax 아래다 */
    private val realTopics = listOf(
        "languages/c/syntax/05-explicit-casts-and-pointer-conversions",
        "languages/cpp/syntax/05-auto-and-decltype-type-deduction",
        "languages/csharp/syntax/05-numeric-types-checked-decimal",
        "languages/css/syntax/05-cascade-layers",
        "languages/go/syntax/05-arrays-vs-slices-value-and-header",
        "languages/html/syntax/05-content-categories-and-models",
        "languages/java/syntax/05-arrays",
        "languages/js/syntax/05-var-let-const-and-tdz",
        "languages/kotlin/syntax/57-kotlin-idioms-for-java-code-if-when-expressions-and-elvis-return",   // 가장 긴 이름
        "languages/python/syntax/05-truthiness-and-short-circuit",
        "languages/rust/syntax/55-async-in-practice-runtime-send-and-pin",   // 이름 안에 practice 가 들지만 실습 폴더가 아니다
        "languages/sql/syntax/05-null-comparison-is-distinct-from",
        "languages/ts/syntax/05-structural-typing",
        "languages/web-api/05-documentfragment-and-template",
        "languages/python/basics",
    )

    @Test
    fun `글 저장소의 실제 언어 주제 경로를 퀴즈와 단계 학습이 받는다 - syntax 아래와 언어 바로 아래`() {
        assertEquals(emptyList<String>(), mismatches(realTopics, expected = true), "받아야 하는데 받지 않은 언어 경로")
    }

    @Test
    fun `languages 아래의 주제 경로는 cs 와 같은 마디 규칙으로 받는다 - 마디 1개부터 4개까지와 마디 100자`() {
        val accepted = { root: String ->
            listOf("$root/java", "$root/a/b", "$root/a/b/c", "$root/a/b/c/d", "$root/v1.2_x-y/A9", "$root/" + "a".repeat(100), "$root/java/practice-basics",
                // 마디의 가운데 점 둘 · 이름 뒤의 .git · 대문자 Practice 는 경로 벗어남도 숨김도 실습 폴더도 아니다 — cs 의 지금 성질
                "$root/a..b", "$root/a.git", "$root/a/Practice")
        }
        assertEquals(emptyList<String>(), mismatches(accepted(CS), expected = true), "대조: 지금의 cs 가 받는 꼴이 아니다")
        assertEquals(emptyList<String>(), mismatches(accepted(LANGUAGES), expected = true), "cs 는 받는데 languages 는 받지 않은 꼴")
    }

    @Test
    fun `cs 가 거절하는 꼴은 뿌리를 languages 로 바꿔도 퀴즈와 단계 학습이 모두 거절한다`() {
        assertEquals(emptyList<String>(), mismatches(REJECTED.map { it.at(CS) }, expected = false), "대조: 지금의 cs 가 거절하는 꼴이 아니다")
        assertEquals(emptyList<String>(), mismatches(REJECTED.map { it.at(LANGUAGES) }, expected = false), "cs 는 거절하는데 languages 는 받은 꼴")
    }

    @Test
    fun `글 파일 이름으로 끝나는 언어 경로는 cs 와 같이 퀴즈의 판정은 받고 단계 학습의 판정은 거절한다`() {
        listOf(CS, LANGUAGES).forEach { root ->
            val paths = ENDS_WITH_FILE_NAME.map { it.at(root) }
            assertEquals(paths, paths.filter(QuizService::isTopicPath), "$root: 퀴즈의 판정")
            assertEquals(emptyList<String>(), paths.filter(StudyService::isTopicPath), "$root: 단계 학습의 판정")
        }
    }
}
