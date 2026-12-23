package xyz.junproject.backend.learning.report

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * T-I1(설계 1.3 · 9절) — 보고는 덧붙이기만 한다: 앱의 코드에 `topic_report` 를 고치거나 지우는 SQL 이 없다(방문자 줄의 삭제에 CASCADE 로 딸려 지워질 뿐).
 * 소스 검사 — 테스트는 저장소의 뿌리(gradle 의 작업 폴더)에서 돈다.
 */
class TopicReportAppendOnlyTest {
    private val sourceRoot = File("src/main")

    private fun sources(): List<File> = sourceRoot.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "sql") }.toList()

    @Test
    fun `T-I1 앱의 코드에 UPDATE topic_report 나 DELETE FROM topic_report 나 덮어쓰는 넣기가 없다`() {
        // 고장 내기: ProgressStore 에 DELETE FROM topic_report(예: 방문자 지우기에서 손으로 지우기)를 더하거나
        // 넣기의 ON CONFLICT … DO NOTHING 을 DO UPDATE SET metrics = EXCLUDED.metrics 로 바꾸면 빨강
        val files = sources()
        assertTrue(files.size > 10, "준비: ${sourceRoot.absolutePath} 에서 소스를 찾지 못했다(${files.size})")
        // 그린 위장 막기: 검사가 보는 글에 표가 실제로 있어야 한다(표를 만드는 SQL)
        assertTrue(files.any { file -> Regex("CREATE\\s+TABLE\\s+IF\\s+NOT\\s+EXISTS\\s+topic_report\\b", RegexOption.IGNORE_CASE).containsMatchIn(file.readText()) },
            "준비: topic_report 를 만드는 SQL 이 앱의 코드에 없다")
        val forbidden = listOf(
            Regex("\\bUPDATE\\s+topic_report\\b", RegexOption.IGNORE_CASE),
            Regex("\\bDELETE\\s+FROM\\s+topic_report\\b", RegexOption.IGNORE_CASE),
            Regex("\\bTRUNCATE\\s+(TABLE\\s+)?topic_report\\b", RegexOption.IGNORE_CASE),
            // 덮어쓰는 넣기 — 같은 문장(다음 INSERT INTO 전 · 문자열 이음 `" + "` 을 넘어) 안의 ON CONFLICT … DO UPDATE
            Regex("\\bINSERT\\s+INTO\\s+topic_report\\b(?:(?!\\bINSERT\\s+INTO\\b)[\\s\\S]){0,800}?\\bON\\s+CONFLICT\\b[^;]{0,200}?\\bDO\\s+UPDATE\\b",
                RegexOption.IGNORE_CASE),
        )
        val found = files.flatMap { file ->
            val text = file.readText()
            forbidden.flatMap { pattern -> pattern.findAll(text).map { "${file.path}: ${it.value}" }.toList() }
        }
        assertEquals(emptyList<String>(), found, "topic_report 를 고치거나 지우는 SQL 이 있다")
    }
}
