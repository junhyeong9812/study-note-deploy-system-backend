package xyz.junproject.backend.progress.usecase

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate

/**
 * 가짜 저장소의 읽음 표시가 실제 표(reading_mark — 방문자 줄에 ON DELETE CASCADE)와 같은 뜻인지 — 방문자를 지우면(내 기록 지우기 · 1년 삭제)
 * 그 방문자의 표시만 지워진다. 지운 뒤의 HTTP 조회는 방문자가 없어 늘 0 이라 이것을 보지 못한다 — 가짜의 표시 목록을 직접 본다.
 */
class FakeProgressRecordsReadingTest {
    private val now = Instant.parse("2026-12-06T03:00:00Z")
    private val today = LocalDate.of(2026, 12, 6)

    private fun mark(records: FakeProgressRecords, visitorId: Long, topic: String) =
        records.recordReadingMark(visitorId, topic, true, now, now.minusSeconds(86_400), now.plusSeconds(86_400), 300)

    @Test
    fun `방문자를 지우면 그 방문자의 표시만 지워진다`() {
        val records = FakeProgressRecords()
        val mine = records.createVisitor("mine", today, now).id
        val other = records.createVisitor("other", today, now).id
        mark(records, mine, "history/java/a")
        mark(records, other, "history/java/a")

        records.deleteVisitor(mine)

        assertEquals(listOf(other), records.readingMarks.map { it.visitorId })
    }

    @Test
    fun `1년 삭제가 지운 방문자의 표시도 지운다`() {
        val records = FakeProgressRecords()
        val old = records.createVisitor("old", today.minusDays(400), now).id
        val recent = records.createVisitor("recent", today, now).id
        mark(records, old, "history/java/a")
        mark(records, recent, "history/java/a")

        records.deleteVisitorsLastVisitedBefore(today.minusYears(1), 500)

        assertEquals(listOf(recent), records.readingMarks.map { it.visitorId })
    }
}
