package xyz.junproject.backend.practice.engine

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File

/**
 * nginx 설정을 글자로 읽는다(명세 §19 "nginx 의 실습 제출 길에만 몸 4MB" · §21 "nginx 의 4MB 를 비켜 가는 길" · "nginx 가 내는 413 에도 no-store").
 * - 실습 제출 길은 접두로 묶는다(`location ^~ /api/practice/submissions`) — 정확히 맞는 location(`=`)은 `/api/practice/submissions;x=1` 이 비켜 간다.
 * - 그 안에 `client_max_body_size 4m` 와 `add_header Cache-Control "no-store" always`(nginx 가 내는 413 에도 붙게 `always`).
 * - nginx 의 `add_header` 는 location 에 하나라도 있으면 위(server)의 것을 물려받지 않는다(nginx 1.27 — compose 의 이미지) →
 *   그 location 도 server 의 `X-Deploy-Slot` · `X-Request-Id` 를 다시 적어야 한다(배포 agent 가 전환을 이 머리글로 판정한다).
 *
 * `@Tag("engine")`: Docker 빌드의 test 단계에는 `src` 만 들어가 `deploy/` 가 없다 — 저장소 전체를 올리는 `scripts/engine-test.sh` 에서 돈다
 * (파일이 없으면 건너뛰지 않고 실패한다).
 */
@Tag("engine")
class PracticeNginxConfigTest {
    private fun nginxConf(): File {
        var directory: File? = File(System.getProperty("user.dir")).absoluteFile
        while (directory != null) {
            val candidate = File(directory, "deploy/nginx/nginx.conf")
            if (candidate.isFile) return candidate
            directory = directory.parentFile
        }
        fail<Unit>("deploy/nginx/nginx.conf 를 찾지 못했다(user.dir=${System.getProperty("user.dir")})")
        throw IllegalStateException()
    }

    /** 주석을 지운 설정 글 */
    private fun config(): String = nginxConf().readLines().joinToString("\n") { it.substringBefore("#") }

    /** `location <머리> {` 의 몸(짝이 맞는 닫는 괄호까지) — 없으면 null */
    private fun locationBody(text: String, head: Regex): String? {
        val match = head.find(text) ?: return null
        var depth = 1
        var index = match.range.last + 1
        while (index < text.length && depth > 0) {
            when (text[index]) { '{' -> depth++; '}' -> depth-- }
            index++
        }
        return text.substring(match.range.last + 1, index - 1)
    }

    private val prefixHead = Regex("""location\s+\^~\s+/api/practice/submissions\s*\{""")

    private fun directive(body: String, pattern: String) = Regex("""(^|[;{\s])$pattern\s*;""").containsMatchIn(body)

    // 지키는 줄: §21 "nginx 의 4MB 를 비켜 가는 길 → 접두로 묶는다(location ^~)" · "nginx 가 내는 413 에도 Cache-Control: no-store" · §19 "nginx 의 실습 제출 길에만 몸 4MB"
    @Test
    fun `실습 제출 길은 접두로 묶이고 그 안에 4m 상한과 always 인 no-store 가 있다`() {
        val text = config()
        val body = locationBody(text, prefixHead)
        assertNotNull(body, "location ^~ /api/practice/submissions 가 없다")
        assertTrue(directive(body!!, """client_max_body_size\s+4m"""), "4m 상한이 없다: $body")
        assertTrue(directive(body, """add_header\s+Cache-Control\s+("no-store"|'no-store'|no-store)\s+always"""), "Cache-Control no-store always 가 없다: $body")
        assertTrue(directive(body, """proxy_pass\s+http://\${'$'}deploy_upstream"""), "앱으로 넘기지 않는다: $body")
        assertFalse(Regex("""location\s+=\s+/api/practice/submissions\s*\{""").containsMatchIn(text),
            "정확히 맞는 location 이 남아 있다 — 접두 location 과 나뉘어 한쪽의 설정이 비켜 간다")
    }

    // 지키는 줄: 같은 줄의 함께 바뀌어야 하는 곳 — location 의 add_header 는 server 의 add_header 를 가린다(nginx 의 물려받기 규칙)
    @Test
    fun `실습 제출 길의 location 은 server 의 X-Deploy-Slot 과 X-Request-Id 머리글을 다시 적는다`() {
        val text = config()
        val body = locationBody(text, prefixHead)
        assertNotNull(body, "location ^~ /api/practice/submissions 가 없다")
        assertTrue(directive(text, """add_header\s+X-Deploy-Slot\s+\${'$'}deploy_slot\s+always"""), "준비: server 에 X-Deploy-Slot 이 없다")
        assertTrue(directive(body!!, """add_header\s+X-Deploy-Slot\s+\${'$'}deploy_slot\s+always"""), "X-Deploy-Slot 을 다시 적지 않았다: $body")
        assertTrue(directive(body, """add_header\s+X-Request-Id\s+\${'$'}protocol_request_id\s+always"""), "X-Request-Id 를 다시 적지 않았다: $body")
    }

    // 지키는 줄: §22 "nginx — 그 location 에 proxy_hide_header Cache-Control; 이 있다(앱이 붙인 것과 겹쳐 두 줄이 되지 않게)"
    @Test
    fun `실습 제출 길의 location 은 앱의 Cache-Control 을 숨겨 no-store 가 두 줄이 되지 않게 한다`() {
        val body = locationBody(config(), prefixHead)
        assertNotNull(body, "location ^~ /api/practice/submissions 가 없다")
        assertTrue(directive(body!!, """proxy_hide_header\s+Cache-Control"""), "proxy_hide_header Cache-Control 이 없다: $body")
    }

    @Test
    fun `몸의 상한은 256k 이고 그보다 크게 여는 길은 실습 제출 하나다`() {
        val limits = Regex("""client_max_body_size\s+(\S+)\s*;""")
        val text = config()
        assertEquals(listOf("256k", "4m"), limits.findAll(text).map { it.groupValues[1] }.toList())
        assertEquals(listOf("4m"), limits.findAll(locationBody(text, prefixHead)!!).map { it.groupValues[1] }.toList())
    }
}
