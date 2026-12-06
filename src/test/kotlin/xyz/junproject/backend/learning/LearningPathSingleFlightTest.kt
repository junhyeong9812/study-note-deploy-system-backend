package xyz.junproject.backend.learning

import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xyz.junproject.backend.content.usecase.CommitChanges
import xyz.junproject.backend.content.usecase.DocHistory
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.domain.LearningPlan
import xyz.junproject.backend.learning.domain.PlanGroup
import xyz.junproject.backend.learning.usecase.LearningOutcome
import xyz.junproject.backend.learning.usecase.LearningPathService
import xyz.junproject.backend.learning.usecase.PathList
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.sync.usecase.HistoryState
import java.io.FileNotFoundException
import java.time.Instant
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 판 하나의 계산은 한 번만(⑩ S4 조각 1 · T1) — 같은 판을 동시에 두 번 물으면 뒤의 요청은 돌고 있는 계산을 기다린다(각자 다시 읽지 않는다).
 * 글 읽기를 문에 걸어 두고, 앞 요청의 계산이 문 앞에 선 동안 뒤 요청을 보내 그것이 기다림에 들어간 뒤에 문을 연다.
 */
class LearningPathSingleFlightTest {

    private val sha = "a".repeat(40)

    /** 판 하나의 글 — 읽기는 [gate] 가 열릴 때까지 멈춘다. 읽은 (판, 경로)를 모두 남긴다(여러 스레드가 함께 쓴다) */
    private class GatedNotes(private val files: Map<String, String>, private val head: String) : NoteSourcePort {
        val gate = CountDownLatch(1)
        val firstRead = CountDownLatch(1)
        val readsAt: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())

        override fun allMarkdown(): List<String> = files.keys.sorted()
        override fun currentHead(): String = head
        override fun readFile(path: String): String = files[path] ?: throw FileNotFoundException(path)
        override fun readFileAt(sha: String, path: String): String {
            readsAt += sha to path
            firstRead.countDown()
            check(gate.await(10, TimeUnit.SECONDS)) { "문이 열리지 않았다" }
            if (sha != head) throw FileNotFoundException("$sha:$path")
            return files[path] ?: throw FileNotFoundException("$sha:$path")
        }
        override fun recentChanges(commitLimit: Int, scanLimit: Int, docLimit: Int): List<CommitChanges> = emptyList()
        override fun documentHistory(path: String, limit: Int): DocHistory = throw FileNotFoundException(path)
        override fun historyState(): HistoryState = HistoryState.UNKNOWN
    }

    private fun quizFiles(topic: String): Map<String, String> = mapOf(
        "$topic/1-question.md" to "# 질문\n\n## 질문\n\n1. $topic 의 질문은?\n",
        "$topic/3-answer.md" to "# 정답\n\n## 정답\n\n### 1. 정답\n\n$topic 의 정답\n",
    )

    @Test
    fun `같은 판을 동시에 두 번 물어도 주제 글은 한 번씩만 읽는다`() {
        val topics = listOf("cs/os/01-process", "cs/os/02-thread", "cs/network/01-tcp", "cs/network/02-udp", "cs/math/01-sets")
        val notes = GatedNotes(topics.flatMap { quizFiles(it).entries }.associate { it.key to it.value } + ("cs/os/03-reading/2-summary.md" to "# 요약\n"), sha)
        val requestLog = RequestLog(mockk(relaxed = true))
        val treeService = TreeService(notes, requestLog).also { it.rebuild("single-flight-test", sha) }
        val plan = LearningPlan(listOf(
            PlanGroup("part-0", "Part 0", true, listOf("math")),
            PlanGroup("part-1", "Part 1", false, listOf("os")),
            PlanGroup("part-2", "Part 2", false, listOf("network")),
        ))
        val progress = StudyProgressService(FakeProgressRecords(), MutableClock(Instant.parse("2026-11-25T01:00:00Z")), requestLog)

        LearningPathService(plan, treeService, notes, progress, requestLog).use { service ->
            val results = Collections.synchronizedList(mutableListOf<LearningOutcome<PathList>>())
            val first = Thread { results += service.paths("first", null) }.also { it.start() }
            assertTrue(notes.firstRead.await(10, TimeUnit.SECONDS), "앞 요청이 글을 읽기 시작하지 않았다")
            val second = Thread { results += service.paths("second", null) }.also { it.start() }
            // 뒤 요청이 기다림에 들어갈 때까지 — 계산을 기다리든(한 번만) 제 계산을 띄워 기다리든(두 번) 문이 닫힌 동안 멈춘다
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (second.state != Thread.State.WAITING && second.state != Thread.State.TIMED_WAITING) {
                check(System.nanoTime() < deadline) { "뒤 요청이 기다림에 들지 않았다: ${second.state}" }
                Thread.sleep(5)
            }
            notes.gate.countDown()
            first.join(10_000)
            second.join(10_000)

            assertEquals(2, results.size, results.toString())
            results.forEach { outcome ->
                val list = (outcome as LearningOutcome.Done).value
                assertEquals(sha, list.contentSha)
                assertEquals(listOf("cs/math", "cs/os", "cs/network"), list.groups.flatMap { it.paths }.map { it.id })
            }
            val counted = notes.readsAt.toList().groupingBy { it }.eachCount()
            // 주제마다 질문 · 정답 둘(요약만 있는 주제는 질문 파일 하나 — 없음)
            // 조각 2: 요약만 있는 주제(03-reading)는 reading 주제라 git 으로 읽지 않는다 — 없음을 읽던 1회가 빠진다
            assertEquals(topics.size * 2, notes.readsAt.size, "읽은 것: $counted")
            assertTrue(counted.values.all { it == 1 }, "같은 글을 두 번 읽었다: ${counted.filterValues { it > 1 }}")
        }
    }
}
