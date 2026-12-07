package xyz.junproject.backend.content.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * 절 나누기의 코드 울타리 모서리(리뷰 반영) — 울타리 안의 `## ` 는 절의 머리가 아니다.
 * 각 글에서 머리로 본 제목의 목록과, 절들을 이으면 원문과 같은지를 본다.
 */
class DocumentSectionsFenceTest {

    private fun titlesOf(markdown: String): List<String> {
        val sections = DocumentSections.of(markdown)
        assertEquals(markdown, sections.joinToString("") { it.markdown }, "이어 붙인 글이 원문과 다르다")
        return sections.filter { it.level > 1 }.map { it.title }
    }

    @Test
    fun `여는 줄보다 짧은 닫는 줄은 울타리를 닫지 않는다`() {
        assertEquals(listOf("after"), titlesOf("# t\n\n````\n## in\n```\n## still-in\n````\n## after\n"))
    }

    @Test
    fun `0칸에서 3칸 들여 쓴 울타리는 울타리다`() {
        (0..3).forEach { indent ->
            val pad = " ".repeat(indent)
            assertEquals(listOf("after"), titlesOf("# t\n\n$pad```\n## in\n$pad```\n## after\n"), "들여쓰기 $indent 칸")
        }
    }

    @Test
    fun `4칸 들여 쓴 백틱 줄은 울타리가 아니다`() {
        assertEquals(listOf("not-in-fence", "after"), titlesOf("# t\n\n    ```\n## not-in-fence\n    ```\n## after\n"))
    }

    @Test
    fun `백틱 줄은 물결 울타리를 닫지 않는다`() {
        assertEquals(listOf("after"), titlesOf("# t\n\n~~~\n```\n## in\n~~~\n## after\n"))
    }

    @Test
    fun `info 에 백틱이 있는 백틱 줄은 울타리를 열지 않는다`() {
        assertEquals(listOf("A", "B"), titlesOf("# t\n\n```code``` 은 인라인\n\n## A\n\n본문\n\n## B\n"))
        assertEquals(listOf("after"), titlesOf("# t\n\n``` a`b\n## after\n"))
        // 물결 울타리의 info 에는 백틱이 있어도 된다
        assertEquals(listOf("after"), titlesOf("# t\n\n~~~ a`b\n## in\n~~~\n## after\n"))
    }
}
