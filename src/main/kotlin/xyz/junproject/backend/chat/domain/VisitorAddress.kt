package xyz.junproject.backend.chat.domain

/**
 * 방문자 주소(머리글 `X-Visitor-Address` — front 의 채팅 중계만 싣는다 · 명세 불변식 8)를 한도의 계수에 쓰는 꼴로 바꾼다.
 * IPv4 는 그대로 · IPv6 는 앞 64비트(`2001:db8:1:2::/64`) · IPv4 를 담은 IPv6(`::ffff:a.b.c.d`)는 그 IPv4 · 꼴이 틀리면 null(방문자를 넘기지 않는다).
 * 글자의 꼴만 본다 — 이름을 풀지 않는다(DNS 를 부르는 `InetAddress` 를 쓰지 않는다). 꼴의 정본: TESTING-visitor-escalation.md
 */
object VisitorAddress {
    const val HEADER = "X-Visitor-Address"

    /** IPv6 의 가장 긴 글자 꼴(`ffff:…:255.255.255.255`) */
    private const val LONGEST = 45

    /** 머리글 [HEADER] 의 값들 — 꼭 하나일 때 그 값의 정규화, 아니면 null(채팅 · 채점 의견의 넘김이 함께 쓴다) */
    fun fromHeaderValues(values: List<String>): String? = if (values.size == 1) normalize(values.single()) else null

    fun normalize(raw: String?): String? {
        if (raw == null || raw.isEmpty() || raw.length > LONGEST) return null
        return if (raw.contains(':')) ipv6Network(raw) else raw.takeIf { ipv4Octets(it) != null }
    }

    /** 점 넷 · 마디마다 ASCII 10진 0~255 · 앞의 0 금지 — 맞으면 네 마디의 값 */
    private fun ipv4Octets(text: String): List<Int>? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        return parts.map { part ->
            if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return null
            if (part.length > 1 && part[0] == '0') return null
            part.toInt().takeIf { it <= 255 } ?: return null
        }
    }

    /** IPv6 의 여덟 마디(16비트) — `::` 는 많아야 한 번 · 끝 마디 자리에 점 IPv4 를 허용 */
    private fun ipv6Groups(text: String): List<Int>? {
        val halves = text.split("::")
        if (halves.size > 2) return null
        val head = groupsOf(halves[0], ipv4AllowedAtEnd = halves.size == 1) ?: return null
        if (halves.size == 1) return head.takeIf { it.size == 8 }
        val tail = groupsOf(halves[1], ipv4AllowedAtEnd = true) ?: return null
        val missing = 8 - head.size - tail.size
        if (missing < 0) return null
        return head + List(missing) { 0 } + tail
    }

    /** `:` 로 이은 마디들(빈 글은 마디 0개) — 마디는 16진 1~4글자, 끝 마디는 점 IPv4(두 마디)일 수 있다 */
    private fun groupsOf(text: String, ipv4AllowedAtEnd: Boolean): List<Int>? {
        if (text.isEmpty()) return emptyList()
        val parts = text.split(':')
        val groups = mutableListOf<Int>()
        parts.forEachIndexed { index, part ->
            if (ipv4AllowedAtEnd && index == parts.lastIndex && part.contains('.')) {
                val octets = ipv4Octets(part) ?: return null
                groups += (octets[0] shl 8) or octets[1]
                groups += (octets[2] shl 8) or octets[3]
            } else {
                if (part.isEmpty() || part.length > 4 || part.any { !isHexDigit(it) }) return null
                groups += part.toInt(16)
            }
        }
        return groups
    }

    private fun isHexDigit(character: Char) = character in '0'..'9' || character in 'a'..'f' || character in 'A'..'F'

    private fun ipv6Network(text: String): String? {
        val groups = ipv6Groups(text) ?: return null
        // IPv4 를 담은 IPv6 — 모든 IPv4 방문자가 `0:0:0:0::/64` 하나로 묶이지 않게 그 IPv4 로
        if (groups.subList(0, 5).all { it == 0 } && groups[5] == 0xffff) {
            return listOf(groups[6] shr 8, groups[6] and 0xff, groups[7] shr 8, groups[7] and 0xff).joinToString(".")
        }
        return groups.subList(0, 4).joinToString(":") { Integer.toHexString(it) } + "::/64"
    }
}
