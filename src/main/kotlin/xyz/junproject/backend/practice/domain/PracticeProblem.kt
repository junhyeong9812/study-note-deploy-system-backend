package xyz.junproject.backend.practice.domain

/** `practice.json` 의 칸 */
data class ProblemMeta(val language: String, val kind: String, val title: String, val timeLimitSeconds: Int)

/** 문제 폴더의 파일 하나 — [path] 는 `starter/` · `tests/` · `solution/` 안의 상대 경로, [bytes] 는 글 저장소의 바이트 그대로(엄격한 UTF-8) */
class ProblemFile(val path: String, val bytes: ByteArray) {
    val text: String get() = String(bytes, Charsets.UTF_8)
}

/** 꼴을 통과한 문제 하나 — [contentSha] 판에서 읽었다 */
class PracticeProblem(
    val path: String,
    val contentSha: String,
    val meta: ProblemMeta,
    val problemMarkdown: String,
    val starter: List<ProblemFile>,
    val tests: List<ProblemFile>,
    val solution: List<ProblemFile>,
)

/** 문제 폴더를 읽은 결과 — 꼴이 맞거나, 틀린 까닭([word] 는 로그의 낱말 · [detail] 은 주인에게 보이는 글) */
sealed interface ProblemReading {
    class Valid(val problem: PracticeProblem) : ProblemReading
    class Defective(val word: String, val detail: String) : ProblemReading
}
