package xyz.junproject.backend.practice.usecase

import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Clock

/**
 * 실습 경로의 일(명세 ⑭ §19 · §20) — 문제 목록 · 문제 · 모범 답안 · 제출(baseline → judge → 기록) · 제출 목록 · 한 건.
 * 뼈대 — 메서드는 구현 워커가 더한다(계약 = TESTING-practice.md).
 * [baselineEpoch] = 설정 `RUNNER_BASELINE_EPOCH`(기본 "1").
 */
class PracticeService(
    private val source: PracticeSourcePort,
    private val runner: PracticeRunnerPort,
    private val records: PracticeRecords,
    private val clock: Clock,
    private val requestLog: RequestLog,
    private val baselineEpoch: String = "1",
)
