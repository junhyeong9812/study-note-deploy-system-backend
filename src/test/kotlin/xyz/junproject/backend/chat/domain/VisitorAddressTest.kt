package xyz.junproject.backend.chat.domain

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * 방문자 주소의 정규화(명세 7절 "한 주소 = IPv4 는 주소 그대로 · IPv6 는 앞 64비트" · 불변식 4 "꼴이 틀리면 → 넘기지 않는다").
 * 꼴의 정본: TESTING-visitor-escalation.md "방문자 주소의 꼴".
 */
class VisitorAddressTest {
    @Test
    fun `머리글의 이름은 X-Visitor-Address 다`() {
        assertEquals("X-Visitor-Address", VisitorAddress.HEADER)
    }

    @Test
    fun `IPv4 는 그대로다`() {
        listOf("203.0.113.7", "198.51.100.23", "0.0.0.0", "255.255.255.255", "10.0.0.1").forEach { address ->
            assertEquals(address, VisitorAddress.normalize(address), address)
        }
    }

    @Test
    fun `IPv6 는 앞 64비트만 남긴다 - 소문자 앞의 0 없음 네 마디 뒤에 콜론 둘과 64`() {
        val expected = mapOf(
            "2001:db8:1:2:aaaa:bbbb:cccc:dddd" to "2001:db8:1:2::/64",
            "2001:DB8:1:2:AAAA:BBBB:CCCC:DDDD" to "2001:db8:1:2::/64",
            "2001:0db8:0001:0002:0000:0000:0000:0001" to "2001:db8:1:2::/64",
            "2001:db8:1:2::1" to "2001:db8:1:2::/64",
            "2001:db8::1" to "2001:db8:0:0::/64",
            "2001:db8:abcd:12::" to "2001:db8:abcd:12::/64",
        )
        expected.forEach { (raw, normalized) -> assertEquals(normalized, VisitorAddress.normalize(raw), raw) }
    }

    @Test
    fun `IPv6 의 뒤 64비트만 다른 주소는 한 주소로 센다 - 앞 64비트가 다르면 다른 주소다`() {
        val first = VisitorAddress.normalize("2001:db8:1:2:1111:2222:3333:4444")
        val sameNetwork = VisitorAddress.normalize("2001:db8:1:2:5555:6666:7777:8888")
        val otherNetwork = VisitorAddress.normalize("2001:db8:1:3:1111:2222:3333:4444")
        assertNotNull(first)
        assertEquals(first, sameNetwork)
        assertNotEquals(first, otherNetwork)
    }

    @Test
    fun `IPv4 를 담은 IPv6 는 그 IPv4 로 센다 - 모든 IPv4 방문자가 한 64비트로 묶이지 않게`() {
        assertEquals("203.0.113.7", VisitorAddress.normalize("::ffff:203.0.113.7"))
        assertEquals("198.51.100.23", VisitorAddress.normalize("::FFFF:198.51.100.23"))
        assertNotEquals(VisitorAddress.normalize("::ffff:203.0.113.7"), VisitorAddress.normalize("::ffff:198.51.100.23"))
    }

    @Test
    fun `꼴이 틀리면 null 이다`() {
        val malformed = listOf(
            null, "", " ", "unknown", "-",
            "203.0.113", "203.0.113.256", "203.0.113.7.1", "203.0.113.-1", "203.0.113.07", "1.2.3.4a",
            "203.0.113.7:8080", "203.0.113.7, 198.51.100.23", "203.0.113.7 198.51.100.23",
            "２０３.0.113.7",                       // 전각 숫자
            "[2001:db8::1]", "2001:db8::1::2", "2001:db8:1:2:3:4:5:6:7", "2001:db8:1:2:3:4:5", "2001:db8:g::1",
            "fe80::1%eth0", "2001:db8::1/64",
            "localhost", "example.com", "203.0.113.7\n", "203.0.113.7\u0000",
            "1".repeat(100),
        )
        val wrong = malformed.mapNotNull { raw -> VisitorAddress.normalize(raw)?.let { "${raw?.let(::visible)} -> $it" } }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `이름은 풀지 않는다 - 꼴만 본다`() {
        // 이름을 주소로 풀면(DNS) 머리글 하나로 바깥에 질의를 낸다 — 시간이 걸리지 않고 null 이어야 한다
        val started = System.nanoTime()
        assertNull(VisitorAddress.normalize("visitor-address-test.invalid"))
        assertTrue(System.nanoTime() - started < 1_000_000_000L, "이름을 푸는 데 시간이 걸렸다")
    }

    private fun visible(text: String) = text.replace("\n", "\\n").replace("\u0000", "\\0")
}
