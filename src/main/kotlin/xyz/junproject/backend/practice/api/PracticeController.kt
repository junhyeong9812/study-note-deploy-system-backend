package xyz.junproject.backend.practice.api

import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.practice.usecase.PracticeService
import xyz.junproject.backend.shared.infra.RequestLog

/**
 * 실습 경로 `/api/practice/…`(명세 ⑭ §19 · §20). 뼈대 — 길은 구현 워커가 더한다(계약 = TESTING-practice.md).
 */
@RestController
@RequestMapping("/api/practice")
class PracticeController(
    private val practiceService: PracticeService,
    private val requestLog: RequestLog,
    private val ownerJudge: OwnerJudge,
)
