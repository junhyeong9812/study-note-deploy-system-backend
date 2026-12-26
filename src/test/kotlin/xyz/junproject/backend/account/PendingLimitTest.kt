package xyz.junproject.backend.account

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import xyz.junproject.backend.account.domain.PendingLimit

class PendingLimitTest {
    /** 문맥을 띄우는 시험은 값의 앞뒤 공백을 떼어 넣으므로 공백은 여기서 본다 */
    @Test
    fun `상한은 숫자만 받고 부호나 공백이 들면 틀린 꼴이다`() {
        listOf("" to 0, "0" to 0, "1000" to 1000).forEach { (raw, limit) -> assertEquals(limit, PendingLimit.parse(raw), "'$raw'") }
        listOf(" ", "   ", "\t", " 50", "50 ", "50\n", "+50", "-0", "1001", "10000", "５０").forEach { assertNull(PendingLimit.parse(it), "'$it'") }
    }
}
