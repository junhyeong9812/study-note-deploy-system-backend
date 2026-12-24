# 단계 학습의 인출 → 통합(S3b) — 테스트

명세: study-note 저장소 `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md` 의 "조각 3b 의 계약 (S3b)" · "고침 1" · "고침 2" · "고침 3" · "고침 4"(뒤의 것이 이긴다). S3a(TESTING-study-predict.md) 위에 쌓는다.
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

시험대(`StudyTestBed`)는 `StudyService(notes, progress, clock, requestLog, newVisitorLimit, grader, gradingQuota, gradingClaim)` 로 만든다.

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
  - 상태: 429(방문자 한도 · busy · 러너 한도) 또는 503(시간 초과 · 못 씀 · 거절 · 꼴 실패). busy 는 저장하지 않고 점유를 푼다(다시 부르면 Claude 를 다시 부른다).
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

## 고침 2(구현 리뷰 루프 1 의 판정)
- 표본 JSON: `src/test/resources/study/topic-contract.json` = 실제 topic 몸 셋(`retrieving` · `connecting` · `integrating` — 질문 상태 다섯 · CONFIRM 의 제안 있음/없음/manual · 포기 · 절의 QUIZ · 통합 LOCKED/CONNECT/QUIZ + connections). 번호 · 시각은 고정값. `StudyTopicContractSampleTest` 가 견주고, 어긋나면 실제 몸을 `build/topic-contract.actual.json` 에 쓴다(검토한 뒤에만 옮긴다). front 는 이 파일을 복사해 쓴다.
- `integration.connections` = `[{slot, text, submitted_at}]`.
- 정답 글(`3-answer.md`)을 질문마다 나눌 수 없거나 퀴즈의 질문이 빠지면 3a 의 malformed(`available: false` · `unavailable_reason: "malformed"`). `answer_text: null` 은 싣지 않는다.
- 인출 중(어느 절이든 글을 가리는 동안)의 학습 채팅은 기록 키가 따로다(국면 `retrieve`). 그 전 대화는 모델 문맥 · 기록 GET 에 없고, 인출이 끝나면 옛 기록이 돌아온다(인출 중의 대화는 옛 기록에 섞이지 않는다).
- 글을 가리는 범위(그 절 · 통합이면 모든 네 단계 절)의 DONE 질문에는 `elements` · `answer_text` 가 없다. RETRY 질문 자신의 `answer_text` 는 있다. 범위의 인출이 끝나면 다시 싣는다.
- 학습 답 = 공백을 뺀 1자 이상 4,000자 이하(넘거나 공백뿐이면 422 — 위키 퀴즈와 같다).
- 제안의 마감 = 부른 때 + 60초(`EscalatePort.ask` 의 deadline).
- DONE 은 지금 판의 요소 · 정답 글이다. CONFIRM · RETRY 의 시도 판을 못 읽으면 topic 은 200 이고 지금 판으로 물러선다.
- 같은 id 의 재전송(힌트 · 답 · 포기 · 연결 쓰기) = 처음 결과에 `already: false`. 이미 낸 연결 쓰기를 다른 id 로 다시 내면 200 · `already: true` 이고 처음 글이 남는다.
- 제안의 차례: CONFIRM 이 아니면 Claude · 방문자 한도 모두 쓰지 않는다 → 러너가 없으면(`grader.available = false`) 한도를 쓰지 않고 manual → 방문자 한도 → 점유(`GradingClaimPort.tryClaim(attemptId)` — 거짓이면 409 `in_progress` 이고 Claude 를 부르지 않는다) → Claude. 한도에 걸린 것도 실패로 저장해 다음 날에도 manual 이다.
- 표지 무력화: 학습자 답의 `[` · `]` 를 모두 전각 `［` · `］` 로 바꿔 싣는다. 근거 구절은 전각을 반각으로 되돌려 견준다. 견줌은 유니코드 공백을 지운 **뒤** NFC 다. 표지 낱말(`[질문]` · `[요소]` · `[학습자 답]`)만인 구절은 받지 않는다(표지 낱말에 다른 글이 붙은 구절은 받는다).
- 껍데기: `study/usecase/GradingQuota.kt` 의 `GradingClaimPort`(`tryClaim(attemptId: UUID): Boolean` · 기본 `NONE` = 늘 쥔다)와 `StudyService` 생성자의 마지막 `gradingClaim`. Redis 판(`SET NX` · 기한 120초)과 조립은 구현이 쓴다.

## 고침 3(구현 리뷰 루프 2 의 판정)
- 인출 국면의 기록 키는 가린 범위마다 다르다 — 키에 `retrieve:<가린 절 id 를 정렬해 이은 것의 짧은 해시>`. 절 C 인출 중의 대화는 통합 인출 때 기록 GET · 모델 문맥에 없다(테스트는 `retrieve:` 가 든 키가 범위마다 하나씩인지만 본다 — 해시의 꼴은 보지 않는다).
- 제안의 차례: CONFIRM → 저장된 제안 → 러너 → **점유** → 점유 뒤 다시 잠금 아래에서 아직 CONFIRM 이고 저장된 제안이 없는지 → **방문자 한도**(점유를 쥔 쪽만) → Claude. 점유를 못 쥔 탭은 한도를 쓰지 않는다. 다른 탭이 한도에 걸려도 성공한 제안이 manual 로 가려지지 않는다(claude 요소 줄이 있으면 표지 줄을 넣지 않고, 화면은 요소 줄을 앞세운다). 점유 뒤 이미 확정된 시도는 한도 · Claude 를 쓰지 않는다.
- 포트의 장애: `GradingAccess { GRANTED, REFUSED, UNAVAILABLE }` · `GradingQuotaPort.use(visitorId)` · `GradingClaimPort.claim(attemptId)`. UNAVAILABLE 이면 표지 줄 없이 503 `unavailable` · `error.manual: true` 이고, 풀리면 다시 부를 수 있다. 점유의 장애에서는 한도를 쓰지 않는다. 껍데기: 두 함수의 기본은 옛 `tryUse` · `tryClaim` 을 GRANTED · REFUSED 로 옮길 뿐이다 — 구현이 Redis 판에서 장애를 가르고 이 함수들을 부른다.
- 확정이 409 `content_changed` 인 CONFIRM 은 포기를 받는다(DONE · WRONG · `gave_up`). 그 밖의 CONFIRM 의 포기는 지금처럼 409.
- 괄호: 근거 구절과 원문 모두 전각 괄호를 반각으로 맞춘 뒤 견준다(원문의 `［메모］` 를 `［메모］` 로도 `[메모]` 로도 인용할 수 있다).
- 가리는 범위의 DONE 에는 `hint_texts` 도 없다(`elements` · `answer_text` 와 함께). 표본 JSON 도 그렇게 고쳤다.

## 고침 4(구현 리뷰 루프 3 의 판정)
- 점유는 주인만 푼다: `GradingClaimPort.acquire(attemptId): GradingClaim(access, token)`(GRANTED 면 이 요청의 토큰) · `release(attemptId, token)`(값이 같을 때만 지운다 — Redis 스크립트). 껍데기: 두 함수의 기본은 옛 `claim` · `release(attemptId)` 를 옮길 뿐이다 — 구현이 Redis 판을 쓰고 서비스가 이 판을 부른다. 테스트의 가짜는 옛 `release(attemptId)` 를 값을 보지 않는 지움으로 흉내 내므로, 옛 판으로 풀면 빨강이다.
- 점유 뒤 일찍 끝나는 길(재확인의 저장소 장애 · 한도 거절 뒤 표지 줄의 쓰기 실패 · 한도 장애 · Claude 의 자리가 참 `busy`)은 점유를 풀어 바로 다시 부를 수 있다.
- `RedisGradingQuota.use`: INCR 이 성공하면 EXPIRE 가 실패해도 센 값으로 GRANTED · REFUSED(장애가 아니다) · INCR 이 실패하면 UNAVAILABLE.

## 계약에서 정해지지 않아 테스트가 정한 것
- 위 JSON 칸의 이름: `quiz` · `text` · `hints_opened` · `hint_texts` · `attempt_ordinal` · `answer_text` · `gave_up` · `suggestion.elements[].present/quote` · `suggestion.manual` · `integration.state` 의 낱말 `CONNECT` 등.
- 절의 새 상태 `QUIZ`.
- 오류 코드: `content_changed` · `in_progress` · `study_attempt` · `daily_limit`.
- 몸의 칸: `hint_id` · `connection_id` · `give_up`.
- 제안 실패 응답의 꼴(429 · 503 + `error.manual`).
- 프롬프트의 구획 표지 셋 · Claude 출력의 꼴(측정 판 B).

## 받아들인 한계 · 확인하지 않은 것
- 쿠키 없는 첫 예측을 여러 탭에서 동시에 내면 방문자가 탭마다 생긴다(3a 고침 2 의 5) — 3b 의 POST 는 방문자를 만들지 않으므로 해당 없다.
- 러너의 한도(용도 `grading` 하루 300 · 시간당 60 · 합계 360 · 80 — 고침 2 의 7)와 front 중계 70초 · 러너 grading 120초는 러너 · front 의 테스트가 맡는다.
- 학습 경로(`/api/learning/path`)의 끝냄 — 시험대에 없다. 퀴즈의 질문 상태 · 복습으로만 본다.
- 주인의 제안(방문자 한도를 쓰지 않는다) — 학습 API 에는 주인 판정이 없어 테스트하지 않았다.
