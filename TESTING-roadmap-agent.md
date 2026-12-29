# 로드맵 에이전트(T6b) — 테스트

설계: study-note 저장소 `docs/cross-cutting/plans/2026-12-24/roadmap-agent/design.md`(2판). 규칙의 시험(`RoadmapRules…` · `RoadmapUnchangedResponsesTest`)은 구현을 보지 않고 설계에서 썼다. `RoadmapAgentApiTest` · `RoadmapPromptTest` 는 구현과 함께 쓴 것이다.
규칙의 시험은 HTTP 의 입구와 가짜 실행 자리가 받은 것으로만 본다 — 앱의 조립(`RoadmapConfiguration`)과 `ClaudeRunnerClient` 는 그대로 쓴다.

## 테스트

| 파일 | 무엇 |
|---|---|
| `src/test/kotlin/.../learning/roadmap/RoadmapRulesTestSupport.kt` | 소켓을 여는 가짜 실행 자리(`StubRunner`) · 기록 저장소의 모든 부름을 지나는 자리(`RecordsProbe` — 부른 뒤에 일을 끼우고 이름으로 장애를 낸다) · 자료의 묶음(`RoadmapBed`) |
| `.../learning/roadmap/RoadmapRulesContract.kt` | 규칙의 시험 전부. 아래 둘이 물려받는다 |
| `.../learning/roadmap/RoadmapRulesTest.kt` | 메모리의 기록 · Redis 에 |
| `.../progress/engine/RoadmapRulesEngineTest.kt`(`@Tag("engine")`) | 실제 PostgreSQL · Redis 에 — I1 은 스키마의 모든 표의 줄을 견준다. 방문자 번호를 큰 수로 시작해 프롬프트 · 응답 · 로그에서 찾는다 |
| `.../learning/roadmap/RoadmapPromptLimitTest.kt` | 24,000자를 넘을 때 줄이는 차례(이전 대화 → 오래된 보고 → 먼 주제) |
| `.../learning/roadmap/RoadmapUnchangedResponsesTest.kt` | `/api/learning/…` · 채팅의 응답이 로드맵이 들어오기 전의 코드(`5238d96`)에서 뜬 `src/test/resources/roadmap/unchanged-responses.txt` 와 글자까지 같다. 그 응답을 일부러 바꾸는 작업은 파일을 다시 뜬다 |

## 불변식과 시험

| # | 시험(이름의 앞부분) |
|---|---|
| I1 | `I1 모두 끝냄으로 처리했다고 답해도 …` · (엔진) `I1 의 견줌은 …` |
| I2 | `I2 지금 판의 경로에 없거나 …` · `I2 I3 다시 열 때는 …` |
| I3 | `I3 네 뿌리의 없는 경로는 …` · `I2 I3 다시 열 때는 …` · `글 저장소를 읽지 못하면 …` |
| I4 | `I4 묻는 방문자의 기록만 …` · `I4 기록의 어느 읽기 뒤에 …`(읽기마다 "내 기록 지우기"를 끼운다) · `I4 Claude 를 기다리는 동안 …` |
| I5 | `I5 학습자의 답과 의견과 …` · `I5 같은 기록의 두 방문자는 …` · (엔진) `I5 I10 방문자 번호는 …` |
| I6 | `I6 표지를 흉내 낸 …` |
| I7 | `I7 이전 대화는 최근 여섯 항목을 …` · `RoadmapPromptLimitTest`(줄이는 차례) · `RoadmapPromptTest` 의 가장 큰 재료 |
| I8 | `I8 스무 번까지 …` · `I48 실행 자리가 부르지 않고 거절한 …` · `I47 가입자는 하루 세 번이고 …` · `I46 기록이 있어도 살아 있는 세션이 …` · `I8 Redis 를 쓰지 못하면 …` · `I46 I9 아는 방문자가 …` |
| I9 | `I46 I9 아는 방문자가 …` · `학습 기록이 하나도 없는 방문자는 …` · `학습 기록이 한 갈래라도 …`(예측 · 대조 · 힌트 · 연결 쓰기 · 시도 · 읽음) · `학습 기록이 있는지 읽지 못하면 …` |
| I10 | `I10 성공과 거절과 …` · (엔진) `I5 I10 방문자 번호는 …` |
| I11 | `I11 같은 세션에서 …` |
| I12 | front 의 것 — 여기에는 없다 |
| I13 | `I13 답을 저장하지 못하면 …` · front 의 안내는 front 의 것 |

I4 의 로그인(옮김 · 입양) 두 경우는 로그인이 병합된 뒤에 더한다(설계 5.1).

## 돌리기

- 단위 · 통합: `./gradlew test`(JDK 21).
- 엔진(실제 PostgreSQL 17 · Redis 7): `scripts/engine-test.sh` — Docker 가 필요하다.
