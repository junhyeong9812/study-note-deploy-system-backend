package xyz.junproject.backend.practice.usecase

import xyz.junproject.backend.practice.domain.PracticePath
import xyz.junproject.backend.practice.domain.ProblemFile
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * 제출 파일의 검사(명세 ⑭ §19 제출 1 — 러너 §14 와 같은 수 · 크기 · 경로). 러너가 다시 보지만 backend 가 먼저 422 와 까닭을 낸다.
 * 테스트와 **같은 경로**의 제출은 겹침이 아니라 러너의 덮어쓰기라 그대로 보낸다. 크기는 UTF-8 바이트로 센다.
 */
object SubmissionFiles {
    private const val MAX_DEPTH = 32

    /** 통과하면 러너에 보낼 파일(받은 차례 그대로), 틀리면 [Rejected] 와 까닭 */
    sealed interface Checked {
        class Accepted(val files: List<RunFile>) : Checked
        class Rejected(val detail: String) : Checked
    }

    fun check(submitted: List<SubmittedFile>, tests: List<ProblemFile>): Checked {
        if (submitted.size + tests.size > ProblemShape.MAX_FILES) {
            return Checked.Rejected("파일이 테스트와 합쳐 ${submitted.size + tests.size}개 — ${ProblemShape.MAX_FILES}개까지")
        }
        val files = mutableListOf<RunFile>()
        for (file in submitted) {
            val segments = file.path.split("/")
            if (!segments.all(PracticePath::isSegment)) return Checked.Rejected("경로 조각은 [A-Za-z0-9._-] 이고 . 으로 시작하지 않는다: ${file.path.take(200)}")
            if (segments.size > MAX_DEPTH) return Checked.Rejected("경로가 ${MAX_DEPTH}단을 넘는다: ${file.path.take(200)}")
            val bytes = utf8Bytes(file.content) ?: return Checked.Rejected("UTF-8 로 쓸 수 없는 글자가 있다: ${file.path}")
            if (bytes.size > ProblemShape.MAX_FILE_BYTES) return Checked.Rejected("${file.path} 가 ${ProblemShape.MAX_FILE_BYTES}바이트를 넘는다")
            files += RunFile(file.path, bytes)
        }
        val total = files.sumOf { it.content.size.toLong() } + tests.sumOf { it.bytes.size.toLong() }
        if (total > ProblemShape.MAX_TOTAL_BYTES) return Checked.Rejected("테스트와 합쳐 ${total}바이트 — ${ProblemShape.MAX_TOTAL_BYTES}바이트까지")
        for (index in files.indices) {
            for (other in index + 1 until files.size) {
                if (PracticePath.collides(files[index].path, files[other].path)) {
                    return Checked.Rejected("경로가 겹친다(같음 · 파일이면서 폴더 · 대소문자만 다름): ${files[index].path} · ${files[other].path}")
                }
            }
            tests.firstOrNull { test -> test.path != files[index].path && PracticePath.collides(files[index].path, test.path) }
                ?.let { return Checked.Rejected("테스트 경로와 겹친다: ${files[index].path} · ${it.path}") }
        }
        return Checked.Accepted(files)
    }

    /** 짝 없는 대리 글자(JSON 의 `\ud800`)가 있으면 null — 바꿔 쓰지 않는다 */
    private fun utf8Bytes(content: String): ByteArray? = try {
        val buffer = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(CharBuffer.wrap(content))
        ByteArray(buffer.remaining()).also { buffer.get(it) }
    } catch (_: CharacterCodingException) {
        null
    }
}
