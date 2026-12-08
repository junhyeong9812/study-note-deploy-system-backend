# 오늘의 복습(S4) — 테스트

명세: study-note 저장소 `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md` 의 "조각 4 의 계약 (S4)" · "조각 4 의 계약 — 고침 1"(고침 1 이 이긴다). S3b(TESTING-study-retrieve.md) 위에 쌓는다.
테스트는 구현보다 먼저 썼다(main 은 컴파일만 되는 껍데기). 아래 "기대하는 꼴"은 계약에 없던 것을 테스트가 정한 것이다. 구현은 이 꼴을 따른다.

## 테스트

| 파일 | 무엇 |
|---|---|
| `src/test/kotlin/.../study/ReviewTestSupport.kt` | 표본(`ReviewFixture` — elements 주제 `cs/os/81-review-staged`(S3b 표본 + 바꾼 질문: Q1 둘 · Q2 하나(답 없음) · Q3 하나) · self 주제 `cs/os/80-review-plain`(질문 24 · 콘텐츠 없음)) · 저장소 포트로 시도 심기(`seedAttempt` — 가짜 · 엔진 같게) · 부르기 |
| `.../study/api/ReviewTodayTest.kt` | 목록의 차례 · 칸 · 가림 · 상한 20(시작한 수) · 대기 · DONE 이 끝에 남음 · 채점 없는 복습 시도의 빠짐 · 옛 기록의 재계산 · 새 단계 이름 |
| `.../study/api/ReviewAnswerTest.kt` | 답의 판정 차례(각 코드) · elements(요소 · 제안 · 확정 · RETRY 없음) · self(정답 글 · 스스로 채점 · Claude 없음) · 바꾼 질문(서버 결정 · 돌기 · 원래 질문의 일정) · 포기 · 학습 흐름과의 경계 · 로그 |
| `.../study/api/ReviewGateTest.kt` | `review_gate` · `REVIEW_LOCKED` · 409 `review_pending` · 재전송 · 열린 절 · 풀림(끝냄 · 상한) · 계산 실패 |
| `.../study/api/ReviewTodayContractSampleTest.kt` + `src/test/resources/study/review-today-contract.json` | 오늘의 복습 표본(front 가 같은 파일을 쓴다) |
| `.../study/api/StudyTopicContractSampleTest.kt` + `topic-contract.json` | 셋에 `review_gate: {pending: 0}` · 넷째 `review_locked` |
| `.../progress/domain/ReviewScheduleTest.kt` · `ReviewScheduleAssistedTest.kt` | 일곱 단계의 전이 · 옛 익힘의 재계산 |
| `.../progress/engine/ReviewEngineTest.kt`(`@Tag("engine")`) | `review_attempt` · CASCADE · 기록을 고치지 않는 재계산 · VISIBLE · 동시의 대기 · 상한 |

시험대(`StudyTestBed`)의 MockMvc 에 `ReviewController(studyService, requestLog)` 를 더했다.

## 기대하는 꼴 — 구현이 따를 것

### 껍데기(main)
- `ReviewStage` 에 `TWENTY_ONE_DAYS(21) · SIXTY_DAYS(60) · ONE_HUNDRED_EIGHTY_DAYS(180)`(전이는 구현이 쓴다 — 지금은 옛 규칙).
- `study/api/ReviewController(studyService: StudyService, requestLog: RequestLog)` — `/api/review/{today, answers, suggestions, confirmations, grades, give-ups}` 가 모두 404 `not_found`. 구현은 이 생성자를 지키거나 시험대를 함께 고친다. 저장소의 포트(`review_attempt`)와 가짜 저장소(`FakeProgressRecords`)의 확장은 구현이 정한다 — 테스트는 HTTP 와 기존 포트(`recordAttempt` · `recordGrade` · `studyRecordsOf`) · 가짜의 `attempts` 만 본다.

### `GET /api/review/today`
`data` = `{progress: "none"|"loaded"|"unavailable", items, done_today, cap: 20, remaining, truncated, missing_topics, unsplittable_topics, missing_questions}`.
- 항목: `topic` · `question`(`"Q<n>"`) · `question_hash` · `text` · `variant`(0 부터 — `채점된 복습 시도 수 mod 바꾼 질문 수` · self 는 늘 null) · `mode`(`elements`|`self`) · `stage` · `next_review_on` · `state`(`ANSWER`|`CONFIRM`|`GRADE`|`DONE`).
  - CONFIRM: + `attempt_id` · `elements` · `suggestion`(있을 때 — S3b 의 꼴).
  - GRADE: + `attempt_id` · `answer_text`.
  - DONE: + `attempt_id` · `answer_text` · `grade` · (elements) `elements` · (바꾼 질문에 답이 있으면) `variant_answer`.
  - 없는 칸은 null 로 싣지 않는다(`variant` 만 null 을 싣는다).
- `text`: 바꾼 질문이면 그 줄의 ` — 답:` 앞(`StudyRephrasedQuestion.text`) · 아니면 퀴즈 API 의 질문 글.
- 차례: DONE 이 아닌 것을 (next_review_on, topic, 번호) → DONE 은 끝. `stage` · `next_review_on` 은 지금의 계산(DONE 은 채점 뒤의 값).
- `remaining` = 아직 시작하지 않은 복습일 질문 가운데 상한 밖으로 밀린 수. `done_today` = 오늘 DONE 인 항목 수(표본에서 2).
- 쿠키 없음 → `progress: "none"` · 빈 목록 · 방문자를 만들지 않는다. 저장소 장애 → 200 `progress: "unavailable"`. 내용 장애 → 503 `content_unavailable`.

### POST(응답 = 오늘의 복습 꼴 · no-store · 방문자를 만들지 않는다)
- `/answers {attempt_id, topic, question, question_hash, variant, answer}` · `/give-ups {attempt_id, topic, question, question_hash, variant}` · `/suggestions {attempt_id}` · `/confirmations {attempt_id, elements}` · `/grades {attempt_id, grade}`.
- 확정 대기 중의 포기는 **새 `attempt_id`** 로 보내고 서버가 대기 시도에 틀림을 채점한다(새 시도 줄 없음).
- self 의 시도로 `/suggestions` 는 200 이 아니고 Claude · 한도를 쓰지 않는다(코드는 구현이 정한다).
- 제안의 프롬프트: 보인 바꾼 질문 · 원래 질문 · 원래 요소 · 학습자 답 + 글자 그대로 `기준표는 원래 질문의 요소`. 정답 글 · 바꾼 질문의 답 · 다른 바꾼 질문 · 힌트 · 다른 질문의 요소는 없다.

### `GET /api/study/topic`
- 학습 콘텐츠가 있는 응답에 `review_gate: {pending: N}`(쿠키 없음 = 0) · 계산 실패 = `{pending: null, unavailable: true}`.
- `REVIEW_LOCKED` 절 = `{order, kind, state, id}` 만.

### 표(엔진 테스트가 SQL 로 보는 칸)
`review_attempt(attempt_id, variant, submitted_at)` · 단계 주제의 복습 시도는 `study_attempt(round='review', ordinal=1, hints_used=0)`.

### 고침 2(테스트 `ReviewPendingTest` · `ReviewModeTest` · 표본)
- `give_up_only` 항목 = `topic` · `question` · `question_hash`(대기 시도의 해시) · `text`(지금 판의 원래 질문 글) · `variant`(대기 시도의 값) · `mode` · `stage` · `next_review_on` · `state`(CONFIRM | GRADE) · `attempt_id` · `give_up_only: true`. 요소 · 제안 · 정답 글 · 바꾼 질문의 답은 없다.
- DONE 끼리의 차례 = `next_review_on` 오름차순 · 익힘(날짜 없음)은 맨 끝(표본).
- 잠금 안 다시 판정은 가짜의 `FakeProgressRecords.interleaveBeforeStudyLock(n)`(n 번째 `inStudyLock` 직전에 한 번 — n 은 같은 요청을 다른 시험대에서 돌려 센 마지막 잠금 = 쓰기의 잠금)으로 위키 채점을 끼워 넣어 본다.
- "요소가 0개" = 그 질문의 `## 정답의 요소` 가 비어 학습 콘텐츠가 검사를 통과하지 못하는 경우(검사를 통과한 콘텐츠의 요소는 2 ~ 6).

## 계약에서 정해지지 않아 테스트가 정한 것
- 항목 · 몸의 칸 이름(위) · `variant` 의 0 부터 · DONE 의 차례와 그 `stage` · 확정 대기 중 포기의 번호 · `done_today` 의 뜻.
- 같은 번호의 재전송 = 200 · 처음 결과(첫 답의 글이 남는다) — `already` 의 값은 보지 않는다.

## 확인하지 않은 것
- 자정을 넘긴 확정(시작한 날의 수) · 최근 5,000줄 잘림의 `truncated`(지금 `review` 와 같은 길이라 따로 쓰지 않았다) · 404(없는 주제 · 질문 · 시도)의 자리 · 제안 · 확정의 하루 수를 learn 과 함께 쓰는 것 · front.
