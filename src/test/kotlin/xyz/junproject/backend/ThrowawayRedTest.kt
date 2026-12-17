package xyz.junproject.backend

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

// 버림 테스트 — PR 검사가 빨강이 되는지 보려고 일부러 늘 실패한다. 병합하지 않는다.
class ThrowawayRedTest {
	@Test
	fun `ThrowawayRed 는 늘 실패한다`() {
		val expectedValue = 1
		val actualValue = 2
		assertEquals(expectedValue, actualValue, "ThrowawayRed: 일부러 실패하는 버림 테스트")
	}
}
