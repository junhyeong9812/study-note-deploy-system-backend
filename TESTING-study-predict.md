# 단계 학습의 예측 → 대조(S3a) — 테스트

명세: study-note 저장소 `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md` 의 "조각 3a 의 계약 (S3a)"과 "조각 3a 의 계약 — 고침 1"(뒤의 것이 이긴다). 기대는 앞 절(1절 표 · 2절 불변식 · 조각 1 · 조각 2 와 그 고침 1 ~ 3).
테스트는 구현을 보지 않고 계약에서만 썼다(구현보다 먼저). 아래 "기대하는 꼴"은 계약에 없던 것을 테스트가 정한 것 — 구현이 따른다.

## 테스트

| 파일 | 무엇 | 수 | 구현 전 |
|---|---|---|---|
| `src/test/kotlin/.../study/StudyTestBed.kt` | 표본(`StudyFixture`)과 시험대(`StudyTestBed` — 실제 `StudyController` · `StudyService` · `StudyProgressService` · `QuizController` 위에 가짜 또는 실제 저장소) | — | — |
| `src/test/kotlin/.../study/api/StudyTopicApiTest.kt` | 주제 상태 · 상태 기계 · 열린 절의 앞쪽 연속 · 닫힌 절의 표지 · 콘텐츠 없음 · 꼴 어긋남 · 404 · 422 · 503 · 쿠키 · no-store · 판의 변화(읽은 뒤 판이 바뀐 id 의 409 포함) | 18 | 빨강 17 · 초록 1(표본이 읽히는가) |
| `src/test/kotlin/.../study/api/StudyPredictionApiTest.kt` | 예측 · 대조의 차례 · 멱등과 겹침 · 입력 422 · 404 · 하루 상한 · 새 방문자 상한 · 503 · 로그 · 퀴즈는 그대로 | 21 | 빨강 21 |
| `src/test/kotlin/.../chat/StudyChatTest.kt` | 채팅의 단계 학습 판(`study_topic`) — 열린 절만 · Claude 프롬프트 · 고른 절 · 닫는 쪽으로 실패 · 기록의 분리 · 진행 조각 없음 · 422 · 읽기 전 질문 · 학습자의 예측 · 4,000 · 로그 | 15 | 빨강 14 · 초록 1(`study_topic` 없는 채팅은 글자까지 같다) |
| `src/test/kotlin/.../progress/engine/StudyPredictionEngineTest.kt`(`@Tag("engine")`) | 실제 PostgreSQL — UNIQUE · CHECK · FK · CASCADE · 표 만들기 반복 · 같은 절의 동시 예측 · 같은 번호 동시 · 남의 번호(동시 · 새 방문자) · 하루 상한의 원자성(예측 · 대조) · 방문자끼리 섞이지 않음 · 줄의 칸 · 퀴즈는 그대로 | 12 | 빨강 12 |

| `src/test/kotlin/.../study/api/StudyAmendmentApiTest.kt` | 고침 2 의 2(같은 id 의 처음 결과 · 다른 주제 · 다른 절의 id_taken) · 3(공백 · 제어 글자 · 서로게이트) · 7(WARN 한 줄) · 하루 상한의 한국 날짜 경계 | 8 | 고침 2 아래 |
| `src/test/kotlin/.../chat/StudyChatAmendmentTest.kt` | 고침 2 의 1(판마다의 기록 키) · 4(예측을 잘라 싣기) · Claude 프롬프트의 학습자의 예측 · 기록 읽기에 두 칸이 같이 올 때 · 닫는 쪽 실패의 intro 만(시범 콘텐츠 리소스 `src/test/resources/study/10-paging-and-tlb/`) | 6 | 고침 2 아래 |
| `src/test/kotlin/.../chat/StudyChatHistoryVisitorTest.kt` | 고침 3 의 1(방문자마다의 기록 키 · anon · 물러선 상태의 기록 없음 · 판이 없으면 기록 없음 · 위키 키에 쓰지 않음) · 예측의 앞 1,000(MB1) | 6 | 고침 3 아래 |

바꾼 테스트 지원(기존 파일): `FakeProgressRecords.failingAll`(참이면 모든 함수가 DB 오류 — 새 함수도 `call(이름)` 을 먼저 부른다) · `TopicAgentFakes.reset` 이 그것을 거짓으로.

## 기대하는 꼴 — 구현이 따를 것

### 자리 · 타입(main — 지금은 껍데기)
- `study/usecase/StudyService.kt` — `StudyService(notes: NoteSourcePort, progress: StudyProgressService, clock: Clock, requestLog: RequestLog, newVisitorLimit: NewVisitorLimit)`(시험대가 이 다섯으로 만든다 · 더할 인자는 기본값을 두고 뒤에).
- `study/api/StudyController.kt` — `StudyController(studyService: StudyService, requestLog: RequestLog)` · `@RequestMapping("/api/study")`.
- `study/StudyConfiguration.kt` — `StudyService` 빈(퀴즈와 같은 `NewVisitorLimit` 빈 · `ObjectProvider<Clock>`).
- 저장소: 새 함수는 `ProgressRecords`(와 `FakeProgressRecords` · `ProgressStore`)에 — 이름 · 서명은 구현이 정한다(테스트는 HTTP 와 SQL 의 표 이름 · 칸 이름에만 기댄다). 기록은 `StudyProgressService` 를 거친다(퀴즈와 같은 관례).

### 표(엔진 테스트가 SQL 로 넣고 센다 — 칸 이름 그대로)
- `study_prediction(prediction_id UUID PK, visitor_id BIGINT NOT NULL → study_visitor(id) ON DELETE CASCADE, topic_path TEXT, section_id TEXT, study_sha TEXT, prediction TEXT, submitted_at TIMESTAMPTZ)` · UNIQUE(visitor_id, topic_path, section_id).
- `study_contrast(contrast_id UUID PK, visitor_id … CASCADE, topic_path, section_id, verdict TEXT CHECK IN ('SAME','SAME_DIRECTION','DIFFERENT'), explanation TEXT NULL, submitted_at TIMESTAMPTZ)` · UNIQUE(visitor_id, topic_path, section_id).
- 칸을 더하면 NULL 을 받거나 기본값이 있어야 한다(엔진 테스트가 위 칸만으로 넣는다). `study_sha` = 그 요청이 읽은 지금 판의 SHA.

### `GET /api/study/topic?topic=<주제 경로>`
`data`:
```json
{"topic": "cs/os/…", "available": true, "unavailable_reason": null,
 "sections": [
   {"order": 0, "kind": "READ_ONLY", "state": "OPEN", "id": "intro", "title": "", "markdown": "…"},
   {"order": 2, "kind": "STAGED", "state": "PREDICT", "id": "…", "pre_reading_question": "…"},
   {"order": 3, "kind": "READ_ONLY", "state": "LOCKED"},
   {"order": 4, "kind": "STAGED", "state": "CONTRAST", "id": "…", "title": "…", "markdown": "…", "pre_reading_question": "…",
    "prediction": {"text": "…", "submitted_at": "…"}},
   {"order": 6, "kind": "STAGED", "state": "CONTRASTED", "id": "…", "title": "…", "markdown": "…", "pre_reading_question": "…",
    "prediction": {"text": "…", "submitted_at": "…"}, "contrast": {"verdict": "DIFFERENT", "explanation": "…", "submitted_at": "…"}}
 ],
 "thinking_prompts": ["내가 풀어야 한다면 가장 단순한 방법은?", "그 방법은 어디서 문제가 생길까?", "비슷한 문제를 어디서 봤나?"]}
```
- `sections` = 정리 글을 `DocumentSections.of` 로 나눈 모든 절, 그 차례(`order` 0 부터 · intro 포함). `kind` = `STAGED`(4-study.md 에 적은 절) · `READ_ONLY`. `state` 는 대문자(계약의 낱말 그대로).
- 닫힌 절의 칸은 정확히: LOCKED = `{order, kind, state}` · PREDICT = `{order, kind, state, id, pre_reading_question}`(고침 1 의 덧붙임 · 테스트가 칸의 집합을 같음으로 본다 — 다른 칸을 더하지 않는다). 잠긴 절(LOCKED)의 `id` 는 응답의 어디에도 없다(글 전체에서 찾는다).
- 열린 절의 `id` · `title` · `markdown` 은 `DocumentSections` 의 그 절 그대로(intro 의 `title` 은 `""`). 다 열리면 `markdown` 을 이으면 정리 글.
- `available=false` 면 `sections` 는 `[]` · `unavailable_reason` = `"no_content"`(4-study.md 없음) · `"malformed"`(읽는 도메인이 거절 — WARN 한 줄, 글자 없이).
- 코드: 주제 경로의 꼴이 틀림(`QuizService.isTopicPath` 가 아님 · 없음) 422 `invalid_request` · 질문 파일이 없는 주제 404 `not_found` · 글 저장소의 장애 503 `content_unavailable` · 쿠키가 있고 DB 장애 503 `storage_unavailable`.
- 읽기는 지금 판의 SHA(`currentHead`)를 한 번 얻어 그 판으로(`readFileAt`) — 장애 테스트는 `currentHeadFails` 와 판 읽기의 장애로 만든다.

### `POST /api/study/predictions` — 본문 `{"prediction_id": "<uuid>", "topic": "…", "section_id": "…", "prediction": "…"}`
- 응답 `data` = 갱신된 주제 상태(위 꼴) + `"already": false|true`. 저장한 응답에 `Set-Cookie: study_visitor`(새 방문자는 발급).
- 판정의 차례(테스트가 기대하는 결과): 같은 방문자의 같은 번호 → 200 처음 결과(대조로 지나간 뒤에도 · 다시 보낸 글은 무시) · 남의 번호 → 409 `id_taken`(내용 없음 · 새 방문자였다면 방문자 줄과 새 방문자의 칸을 되돌린다) · 같은 절에 이미 예측이 있음(다른 번호) → 200 `already: true`(처음 것 그대로 · 대조까지 낸 절도) · `section_id` 가 지금 PREDICT 절이 아님(잠긴 · 읽기만 · 어느 절도 아닌 id · 읽은 뒤 판이 바뀌어 사라진 id) → 409 `not_current`(새 방문자를 만들지 않는다) · 그날(한국 날짜)의 예측이 300 → 429 `daily_limit` · 새 방문자의 분당 상한 → 429 `new_visitor_rate_limited`(쿠키 · 방문자 줄 없음).
- 입력 422 `invalid_request`: `prediction_id` 가 UUID 가 아님 · 칸이 없거나 꼴이 틀림(`section_id` 가 문자열이 아니면 거절) · 몸이 JSON 객체가 아님 · 주제 경로의 꼴 · NUL · 코드 포인트 4,001 이상(4,000 은 받는다 — 짝 글자 4,000 = UTF-16 8,000 · **몸의 상한은 그것이 드는 크기로**) · 유니코드 공백(`Character.isWhitespace` 또는 `isSpaceChar` — NBSP · U+2003 · U+3000 포함)을 뺀 코드 포인트가 10 미만.
- 콘텐츠가 없거나 꼴이 어긋났거나 없는 주제 → 404 `not_found`.
- DB 장애 → 503 `storage_unavailable`(새 방문자도 만들지 않는다).

### `POST /api/study/contrasts` — 본문 `{"contrast_id": "<uuid>", "topic": "…", "section_id": "…", "verdict": "SAME"|"SAME_DIRECTION"|"DIFFERENT", "explanation": "…"|null}`
- 지금 CONTRAST 인 절만(예측 전 · 잠긴 · 읽기만 → 409 `not_current` · 쿠키 없으면 방문자를 만들지 않고 409). 같은 번호 → 처음 결과 · 다른 번호 → `already: true` · 남의 번호 → 409 `id_taken` · 하루 300 → 429.
- 422: `DIFFERENT` 에 설명 없음 · 빈 설명 · 줄바꿈(`\n`) · 1,001 코드 포인트 이상 · NUL · `SAME` · `SAME_DIRECTION` 에 설명이 옴 · 모르는 갈래(소문자 포함) · 칸의 꼴. 설명 1,000 코드 포인트(짝 글자)는 받는다.

### 모든 학습 API 응답 — `Cache-Control: no-store`(200 · 404 · 409 · 422 · 503 · 콘텐츠 없음 포함).

### 채팅의 단계 학습 판
- `POST /api/chat` · `/api/chat/escalate` 본문에 `study_topic`. 있으면 `doc_path` 는 `<study_topic>/2-summary.md` 이어야 하고 · `companion_doc_path` 가 있으면 · `study_topic` 의 꼴이 틀리면 · `Accept` 가 SSE 가 아니면(`/api/chat`) 422(모델을 부르지 않는다).
- 문서 = 그 방문자에게 열린 절만 — 로컬(절을 고르지 않은 앞부분 · 고른 절 · 목차 · 앞 절의 끝)과 Claude(단추 · 자동 넘김) 모두. 닫힌 절을 `section_id` 로 고르면 `[지금 보는 절:` 없이.
- `[지금 절의 읽기 전 질문]` 다음에 지금 PREDICT 절의 읽기 전 질문(지난 절의 것은 싣지 않는다). 고른 열린 절에 그 방문자의 예측이 있으면 `[학습자의 예측]` 다음에 예측의 앞 1,000 코드 포인트 — 예측 안의 표지(`[학습자의 예측]` · `[지금 보는 절:` · `[이 글의 목차]` · `[앞 절의 끝]` · `[문서: ` · `[지금 절의 읽기 전 질문]`)는 무력화(테스트는 각 표지가 system 에 많아야 한 번인지 본다). 절을 고르지 않으면 예측을 싣지 않는다.
- 기록의 키 `chat:{session}:study:{topic}/` · `GET /api/chat/history?study_topic=<주제>`(doc_path 없이) → 그 키의 기록 · 꼴이 틀리면 422. 위키의 키와 서로 섞이지 않는다. 진행 조각은 싣지 않는다.
- 닫는 쪽으로 실패: 4-study.md 를 읽지 못함(작업 트리에서 지우고 판 읽기도 실패) · 꼴 어긋남 → 차례 2 이후(첫 네 단계 절부터)의 표지가 없다 · DB 장애 → intro 와 첫 네 단계 절 앞의 읽기만 절은 싣고 그 뒤는 없다 · 정리 글을 읽지 못함 → 어느 절의 표지도 없다. 어느 경우에도 채팅은 done 으로 끝난다.
- `study_topic` 이 없는 채팅은 지금과 글자까지 같다(기존 테스트 전부 + 이 테스트의 초록 하나).

### 로그 — 예측 · 대조의 설명 · 학습 채팅의 질문 · 절의 제목 · 본문 · 읽기 전 질문의 글자를 남기지 않는다(재전송 · 거절 · 새 방문자 · 꼴 어긋남의 WARN 포함).

## 고침 2(듀얼 리뷰 루프 1회차 뒤) — 테스트가 기대하는 것
- 학습 채팅의 기록 키 = `chat:{session}:study:{topic}/{판}` · 판 = `sha256(정리 글 + 4-study.md)`(두 글을 구분자 없이 이은 UTF-8)의 앞 8자 소문자 16진(`StudyFixture.studyVersion`). 다른 주제의 글이 바뀌어도 판은 그대로. `GET /api/chat/history?study_topic=` 은 지금 판의 키를 읽는다 · `doc_path` 가 같이 와도 학습 기록.
- 같은 번호의 재전송 = 지금의 주제 상태 · `already=false` · 같은 방문자의 같은 번호를 다른 주제 · 다른 절에 → 409 `id_taken`(예측 · 대조).
- 공백 = 유니코드 White_Space(U+0085 포함 · U+FEFF 아님) · 예측 · 설명의 C0 제어 글자(탭 · U+000A · U+000D 밖)와 U+007F 422 · 설명의 줄 바꿈 글자(U+000A ~ U+000D · U+0085 · U+2028 · U+2029) 422 · 홀로 선 서로게이트 422(JSON 의 `\uD800` 이스케이프로 보낸다).
- 고른 열린 절의 예측은 잘라서라도 싣는다(`(예측이 길어 뒤는 싣지 못했다)`) · 차례 = 예측 → 읽기 전 질문 · 메시지 ≤ 4,000.
- `available=false` 의 GET 은 WARN 한 줄.
- 받아들인 한계(테스트 없음 — 고침 2 의 5): 쿠키 없는 첫 예측을 여러 탭에서 동시에 내면 방문자 · 기록이 탭마다 생긴다(퀴즈의 첫 답과 같은 관례).

## 고침 3(듀얼 리뷰 루프 2회차 뒤) — 테스트가 기대하는 것
- 학습 채팅의 기록 키 = `chat:{session}:study:{topic}/{판}/{방문자}`(`StudyFixture.studyHistoryKey`) — 방문자 = 상태를 계산한 방문자의 번호(`study_visitor.id` 의 10진) · 쿠키 없음 · 모르는 토큰 · 지운 방문자 = `anon`. 기록 GET 도 요청의 방문자 쿠키로 같은 키를 읽는다.
- 물러선 상태(꼴 어긋남 · 질문 파일 없음 · 학습 콘텐츠 읽기 장애 · DB 실패)에서는 기록을 싣지도(로컬 · 단추 · 자동 넘김) 쓰지도 않고 기록 GET 은 `messages: []`.
- 학습 콘텐츠가 없거나 정리 글을 읽지 못하면 판이 없다 — 기록 GET 은 빈 목록 · 채팅은 어느 키(위키의 `…/2-summary.md` 키 포함)에도 쓰지 않는다.
- 고른 열린 절의 예측은 몫에 다 들어도 앞 1,000 코드 포인트까지 · 넘으면 자름 표지 · 1,000 이하는 표지 없이 다.

## 계약에서 정해지지 않아 테스트가 정한 것
- JSON 칸 이름(`order` · `kind` · `state` · `pre_reading_question` · `prediction.text` · `contrast.verdict` · `contrast.explanation` · `already` · `thinking_prompts` · `unavailable_reason` 의 값 `no_content` · `malformed`) · 상태 · 갈래는 대문자.
- 오류 코드 `invalid_request` · `not_found` · `not_current` · `id_taken` · `daily_limit` · `new_visitor_rate_limited`(429 — 퀴즈는 200 + `not_saved_reason` 이지만 계약이 429 라 했다) · `storage_unavailable` · `content_unavailable`.
- 판정의 차례(같은 번호 → 남의 번호 → 이미 냄 → 지금 아님 → 하루 상한) · 쿠키 있는 GET 의 DB 장애는 503 · 하루 상한은 방문자의 모든 주제를 함께 센다(엔진의 원자성 테스트가 두 주제로 본다).
- 생각의 실마리 셋의 글은 명세 0절의 세 문장 그대로.

## 확인하지 않은 것
- 끝냄(학습 경로의 주제 상태 `/api/learning/path`)이 예측 · 대조로 바뀌지 않는가 — 시험대에 학습 경로가 없어 퀴즈의 질문 · 복습 · 지워질 수 · 내 기록 지우기로만 본다(새 표를 그 계산에 넣지 않으면 바뀔 길이 없다).
- 몸의 크기 상한 · `Content-Type` 의 415 — 계약에 없어 테스트하지 않는다(4,000 코드 포인트의 짝 글자를 받는 크기여야 한다는 것만).
- 대조의 `section_id` 가 지금 판에 없는 값일 때의 코드(409 로 짐작 — 테스트 없음).
- `study_topic` 이 학습 콘텐츠가 없는 주제일 때의 학습 채팅(테스트 없음).
