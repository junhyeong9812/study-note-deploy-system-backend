# 단계 학습의 인출 → 통합(S3b) — 테스트

명세: study-note 저장소 `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md` 의 "조각 3b 의 계약 (S3b)"과 "조각 3b 의 계약 — 고침 1"(뒤의 것이 이긴다). S3a(TESTING-study-predict.md) 위에 쌓는다.
테스트는 구현보다 먼저 썼다(3b 의 구현은 없다 — main 은 컴파일만 되는 껍데기). 아래 "기대하는 꼴"은 계약에 없던 것을 테스트가 정한 것이다. 구현은 이 꼴을 따른다.

## 테스트

| 파일 | 무엇 |
|---|---|
| `src/test/kotlin/.../study/RetrieveTestSupport.kt` | 표본(`RetrieveFixture` — 주제 `cs/os/95-retrieve-sample` · ALPHA = Q1 · BRAVO = 퀴즈 없음 · CHARLIE = Q2 · 통합 = 연결 쓰기 하나 + Q3 · 새 질문 주제 `cs/os/96-new-question`) · 가짜 Claude(`FakeGrader`) · 가짜 한도(`FakeGradingQuota`) · 시험대의 부르기 |
| `.../study/api/StudyRetrieveFlowTest.kt` | 상태 기계 · 열린 범위의 식 · 상태마다의 칸 · 시도 전의 가림 · 힌트 · 확정 · 포기 · 판의 변화 · 인출 중의 글 가림 · 통합 · 새 질문 N |
| `.../study/api/StudyRetrieveBoundaryTest.kt` | 위키와 학습의 경계(1 · 2 · 3) · 멱등 · 남의 id · 쿠키 없음 · no-store · 복습의 assisted(HTTP) · 로그 |
| `.../study/api/StudySuggestionTest.kt` | 채점 제안 — 호출 수 · 실패의 저장 · 진행 중 · 확정 뒤 · 두 탭 · 근거 구절의 검사 · 꼴 실패 · 재료와 무력화 · 한도 · 로그 |
| `.../chat/StudyChatRetrieveTest.kt` | 학습 채팅 — 인출 중인 절의 글이 빠진다 · 요소 · 정답 · 힌트는 늘 없다 |
| `.../progress/domain/ReviewScheduleAssistedTest.kt` | `ReviewedAttempt.assisted` 의 맞음은 1일 단계 |
| `.../study/usecase/RedisGradingQuotaTest.kt` | 채점 제안의 방문자 한도(하루 60 · 한국 날짜 · 닫힘) |
| `.../shared/infra/ClaudeRunnerGradingPurposeTest.kt` | 러너에 보내는 몸의 `purpose` = `grading` |
| `.../progress/engine/StudyRetrieveEngineTest.kt`(`@Tag("engine")`) | 새 표 · CASCADE · 제약 · 포기와 확정의 줄 · 제안 실패의 표지 줄 · 두 탭의 답 · 확정 전 시도의 건너뜀 · 하루 상한(힌트 300 · 연결 300 · 답 1,000) |

시험대(`StudyTestBed`)는 `StudyService(notes, progress, clock, requestLog, newVisitorLimit, grader, gradingQuota)` 로 만든다.

## 기대하는 꼴 — 구현이 따를 것

### 타입 · 자리(main 의 껍데기)
- `StudyService` 의 생성자 뒤에 `grader: EscalatePort`(러너의 용도 `grading` 인 `ClaudeRunnerClient`) · `gradingQuota: GradingQuotaPort` — 기본값은 `UnavailableGrader` · `GradingQuotaPort.CLOSED`.
- `study/usecase/GradingQuota.kt`: `GradingQuotaPort.tryUse(visitorId: Long): Boolean` · `RedisGradingQuota(redis, clock, dailyLimit = 60)`. 키는 한국 날짜와 방문자 번호를 담고 TTL 이 있다. 채팅 넘김의 키(`claude-visitor:`)와 따로 센다. 계수가 실패하면 거짓을 낸다.
- `ClaudeRunnerClient(…, purpose: String = "chat")` — 몸의 `purpose` 에 이 값을 싣는다.
- `ReviewedAttempt(submittedAt, grade, assisted = false)` — assisted 인 CORRECT 는 `restart`(1일 단계 · 다음 날)다. 복습일 전이나 익힘이어도 그렇다. 학습 시도의 assisted = `hints_used > 0` · `kind = GIVE_UP` · `ordinal = 2`.
- 조립(`StudyConfiguration`): grader · quota 빈을 넘긴다. 구현 워커가 정한다 — 테스트는 Spring 문맥에서 제안을 부르지 않는다.

### `GET /api/study/topic` 에 더하는 것
- 절의 상태에 **`QUIZ`** 를 더한다(대조를 냈고 그 절의 퀴즈가 모두 DONE 이 아닐 때). 퀴즈가 모두 DONE 이거나 퀴즈가 없는 절은 `CONTRASTED` 다(고침 1 의 6 의 "DONE" = 3a 의 CONTRASTED).
- 열린 네 단계 절마다 `quiz: [...]`(퀴즈가 없으면 `[]`)를 둔다. 질문 하나의 칸:
  - 공통: `question`(`"Q1"`) · `text`(질문 글) · `state`(LOCKED | ANSWER | CONFIRM | RETRY | DONE) · `hints_opened`(수) · `hint_texts`(연 칸의 글만 · 차례대로).
  - CONFIRM: + `attempt_id` · `attempt_ordinal`(1 | 2) · `elements`(요소의 글 — 그 시도의 판) · `suggestion`(있을 때만).
  - RETRY: + `elements` · `answer_text`(정답 글 — `3-answer.md` 의 그 질문) · `grade`.
  - DONE: + `elements` · `answer_text` · `grade` · `gave_up`.
  - LOCKED · ANSWER 에는 `elements` · `answer_text` · `attempt_id` · `grade` · `suggestion` 이 없다.
- `suggestion`: 성공은 `{"elements": [{"present": true|false|null, "quote": "…"|null}, …]}`, 실패는 `{"manual": true}`. 확정 뒤에는 쓰지 않는다.
- 인출 중(그 절의 질문이 ANSWER · CONFIRM · RETRY)인 절은 `markdown` 칸이 없다(`title` 은 남는다). 통합 퀴즈가 그 상태면 모든 네 단계 절이 그렇다.
- `data.integration`: `{state: LOCKED | CONNECT | QUIZ | DONE, connecting_questions(CONNECT 부터), connections?, quiz: [...]}` — 모든 네 단계 절이 CONTRASTED 가 되어야 CONNECT 다. 연결 쓰기를 내면 QUIZ, 통합 퀴즈가 모두 DONE 이면 DONE.
- 다음 네 단계 절의 PREDICT 와 그 앞의 읽기만 절의 OPEN 은 앞의 모든 네 단계 절이 CONTRASTED 일 때만이다(대조 ∧ 퀴즈 DONE).

### POST(모두 응답 = 갱신된 topic 상태 · 학습 API 의 관례 — no-store · `already` · 409 `not_current` · 쿠키 없음과 모르는 방문자는 409 `not_current` 이고 방문자를 만들지 않는다)
- `POST /api/study/hints {hint_id, topic, question, draft}` — ANSWER 에서만 받는다(아니면 409 `not_current`). 초안은 공백을 뺀 10 ~ 4,000자이고 앞 초안과 글자가 같으면 422다. 세 칸을 다 열었으면 409. 같은 `hint_id` 는 처음 결과를 돌려준다.
- `POST /api/study/answers {attempt_id, topic, question, answer}` — ANSWER · RETRY 에서 받고 → CONFIRM. 둘째 시도인지는 서버가 센다. 다른 방문자의 id · 위키에만 있는 id → 409 `id_taken`. 같은 id 는 처음 결과를 돌려준다.
- 포기: `POST /api/study/answers {attempt_id, topic, question, give_up: true}`(answer 없음).
  - ANSWER 에서 → DONE(`(포기)` 시도 + WRONG + `GIVE_UP`).
  - RETRY 에서 → DONE(새 줄 없음).
  - CONFIRM 에서 → 409 `not_current`.
- `POST /api/study/suggestions {attempt_id}` — CONFIRM 의 자기 시도만 받는다. 아니면 Claude 를 부르지 않고 409(없는 시도 · 남의 시도 포함 · 남의 시도는 404 도 받는다). 진행 중이면 409 `in_progress`. 다시 부르면 저장된 결과를 200 으로 돌려준다(실패였으면 `suggestion.manual = true`). 실패하면:
  - 상태: 429(방문자 한도 · busy · 러너 한도) 또는 503(시간 초과 · 못 씀 · 거절 · 꼴 실패).
  - 몸: `error.code`(구현이 정한다) · `error.manual: true`.
  - 꼴 실패(요소 수 · 줄의 꼴)는 200 + `suggestion.manual` 이어도 받는다.
- `POST /api/study/confirmations {attempt_id, elements: [bool…]}` — 요소 수가 다르면 422 · CONFIRM 이 아니면 409 `not_current` · 같은 시도의 두 번째 확정은 처음 채점에 `already: true` 를 붙인다. 판: 그 시도의 `study_sha` 판의 요소를 쓴다. 그 판을 못 읽으면 지금 판의 요소 수가 같을 때만 쓰고, 아니면 409 `content_changed`. 채점 = 모두 있음 → CORRECT · 하나 이상 → PARTIAL · 없음 → WRONG. 첫 시도가 CORRECT 가 아니면 RETRY, 둘째 시도면 DONE.
- `POST /api/study/connections {connection_id, topic, texts: [...]}` — 통합이 CONNECT 일 때만 받는다(아니면 409). `texts` 의 수 = 연결 쓰기의 수이고 칸마다 공백을 뺀 10자 이상이어야 한다(아니면 422). 같은 id 는 처음 결과를 돌려준다.
- `POST /api/quiz/grades` 는 `study_attempt` 에 있는 시도를 409 `study_attempt` 로 거절한다.

### Claude(채점 제안)
- 출력의 꼴(측정 판 B): 요소마다 한 줄씩 `<번호>. 있음 | "<구절>"` 또는 `<번호>. 없음 | -` 를 요소 번호의 차례대로 쓴다. 요소 수가 다르거나 꼴이 아닌 줄이 있으면 전체를 manual 로 한다.
- 근거 구절의 검사는 학습자 답의 저장된 원문과 견준다. 양쪽의 유니코드 공백(3a 의 집합)을 모두 지우고 NFC 로 맞춘 부분 문자열이어야 하며 대소문자를 구별한다. 공백을 뺀 2 ~ 40 코드 포인트만 받는다. 아니면 그 요소는 `present: null · quote: null` 이다. `quote` 는 Claude 가 쓴 구절 그대로다(큰따옴표를 뺀다).
- 프롬프트의 재료는 질문 글 · 그 질문의 요소(번호와 글) · 학습자 답뿐이다. 학습자 답은 마지막 구획이다. 구획 표지는 `[질문]` · `[요소]` · `[학습자 답]` 이고, 학습자 답 안의 이 표지는 무력화한다. 정리 글 · 정답 글 · 예측 · 힌트 · 바꾼 질문 · 다른 질문의 요소는 싣지 않는다.
- 호출 중에는 DB 잠금을 쥐지 않는다(제안을 기다리는 동안 확정이 200). 확정 뒤에 도착한 제안은 저장하되 그 응답에 `present` 를 싣지 않는다.
- 실패의 표지 줄 = `study_element_check(source='claude', element_no=0, present NULL)`.

### 표(엔진 테스트가 SQL 로 넣는 칸 — 계약 14 그대로)
`study_hint(hint_id, visitor_id, topic_path, question_number, round DEFAULT 'learn', slot, draft, opened_at)` · `study_connection(connection_id, visitor_id, topic_path, slot, text, submitted_at)` · `study_attempt(attempt_id, kind, round, ordinal, hints_used, study_sha, submitted_at)` · `study_element_check(attempt_id, source, element_no, present, quote, created_at)`. 하루 상한은 한국 날짜로 센다: 힌트 300 · 연결 300(줄 수) · 답과 포기 = `quiz_attempt` 1,000.

### 로그
초안 · 답 · 연결 · 근거 구절 · Claude 의 원 출력 · 요소 · 정답 · 힌트의 글자를 남기지 않는다.

## 고침 1 의 덧붙임(메인의 판정)
- 열린 범위는 앞쪽 연속을 지킨다 — 앞 절의 퀴즈가 DONE 이 아니면 뒤 절은 예측이 있어도 LOCKED(글 · 예측이 없다) · 앞 절의 퀴즈가 끝나면 그 예측이 다시 쓰인다(CONTRAST). 3a 의 "네 단계 절이 더해지면 … 다시 닫힐 수 있고" 테스트는 그대로다.
- 한 절의 질문은 대조 뒤에 함께 ANSWER · 모두 DONE 이어야 절이 CONTRASTED(표본 `cs/os/97-two-questions` — ALPHA = Q1 · Q3).
- 확정의 하루 상한 300 = 그날(한국 날짜) 확정한 시도의 수 — 넘으면 429 `daily_limit` 이고 채점을 남기지 않는다(엔진).

## 계약에서 정해지지 않아 테스트가 정한 것
- 위 JSON 칸의 이름: `quiz` · `text` · `hints_opened` · `hint_texts` · `attempt_ordinal` · `answer_text` · `gave_up` · `suggestion.elements[].present/quote` · `suggestion.manual` · `integration.state` 의 낱말 `CONNECT` 등.
- 절의 새 상태 `QUIZ`.
- 오류 코드: `content_changed` · `in_progress` · `study_attempt` · `daily_limit`.
- 몸의 칸: `hint_id` · `connection_id` · `give_up`.
- 제안 실패 응답의 꼴(429 · 503 + `error.manual`).
- 프롬프트의 구획 표지 셋 · Claude 출력의 꼴(측정 판 B).

## 받아들인 한계 · 확인하지 않은 것
- 쿠키 없는 첫 예측을 여러 탭에서 동시에 내면 방문자가 탭마다 생긴다(3a 고침 2 의 5) — 3b 의 POST 는 방문자를 만들지 않으므로 해당 없다.
- 러너의 한도(용도 `grading` 하루 300 · 시간당 60 · 합계 330 · 70)는 러너 저장소의 테스트가 맡는다.
- 학습 경로(`/api/learning/path`)의 끝냄 — 시험대에 없다. 퀴즈의 질문 상태 · 복습으로만 본다.
- 주인의 제안(방문자 한도를 쓰지 않는다) — 학습 API 에는 주인 판정이 없어 테스트하지 않았다.
