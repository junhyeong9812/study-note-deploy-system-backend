# GitHub 로그인과 기록 합치기(T7) — 테스트

설계: study-note 저장소 `docs/cross-cutting/plans/2026-12-06/learning-path/t7-login-design.md`(2판). 번호 I1 ~ I25 는 설계 1.3 의 불변식, T-I… 는 9.1 의 짝 테스트다.
테스트는 두 갈래다 — 구현과 함께 쓴 것(아래 표의 "함께")과, 구현의 본문을 읽지 않고 설계에서 쓴 것("설계에서"). 표의 정의(`ProgressStore.SCHEMA`)와 함수의 시그니처는 둘 다 읽었다.

## 테스트 파일

| 파일 | 무엇 | 갈래 |
|---|---|---|
| `src/test/kotlin/.../account/FakeGitHub.kt` | 실제 소켓을 여는 가짜 GitHub(토큰 교환 · `/user`) — 받은 요청을 남긴다 | 함께 |
| `.../account/AccountTestSupport.kt` | 시험대 `AccountBed`(실제 컨트롤러 · 서비스) · 쿠키 상자를 든 `Browser` · 답을 정할 수 있는 로그인 표시 `ProgrammableLoginStates` · code 가 계정을 말하는 `CodeNamesAccount` · `assertRejected` · `assertNoSecrets` | 설계에서 |
| `.../account/AccountCallbackBoundaryTest.kt` | 신뢰 경계 — state · 로그인 쿠키 · 문의 차례 · 질의의 칸 · 돌아갈 주소 · 내 정보 · 로그아웃 | 설계에서 |
| `.../account/AccountFailureTest.kt` | 설계 6절의 갈래 — 낱말 · 로그의 등급 · 남는 상태 · 비밀값 없음 | 설계에서 |
| `.../account/AccountApiUnchangedTest.kt` | 실제 앱의 문맥 — 기능이 꺼진 판과 켜진 판에서 익명 방문자의 응답이 글자까지 같다 · 꺼진 동안의 세션과 지우기 | 설계에서 |
| `.../account/AccountControllerTest.kt` · `AccountSessionTest.kt` · `LoginStateMarkTest.kt` · `GitHubOAuthClientTest.kt` · `AccountWiringTest.kt` | 흐름 · 세션의 수명 · 순수한 판정 · GitHub 의 두 호출 · 설정의 배선 | 함께 |
| `.../account/engine/LoginStateConsumptionEngineTest.kt`(`@Tag("engine")`) | 실제 Redis — state 소비 · 원천 차지 · 속도 제한 | 함께 |
| `.../account/engine/AccountFlowEngineTest.kt`(`@Tag("engine")`) | 실제 앱의 문맥 + 실제 PostgreSQL + 실제 Redis — 브라우저가 로그인하고 기존 API 를 부르는 흐름 전체 | 설계에서 |
| `.../progress/engine/AccountEngineRows.kt` | 엔진 시험의 자료 — 줄을 SQL 로 넣기 · 모든 표의 사본 · 잠금을 기다리는 문장 세기 | 설계에서 |
| `.../progress/engine/AccountMergeRulesEngineTest.kt`(`@Tag("engine")`) | 합치는 규칙 — 단위마다 쓴 시각의 어느 칸이든 · 무작위 자료 열두 벌을 설계의 표로 따로 계산한 기대값과 견줌 | 설계에서 |
| `.../progress/engine/AccountMergeConcurrencyEngineTest.kt`(`@Tag("engine")`) | 겹침 — 합치기의 네 자리에서 온 쓰기 아홉 가지 · 되돌림 · 지우기 · 1년 정리 · 여러 기기 | 설계에서 |
| `.../progress/engine/AccountMergeEngineTest.kt`(`@Tag("engine")`) | 합치기 트랜잭션 — 잠금의 차례 · 5,000 + 5,000 줄 | 함께 |

## 불변식 → 지키는 테스트

| 불변식 | 테스트 |
|---|---|
| I1 허용 목록 밖 | `AccountFlowEngineTest` T-I1(모든 표가 글자까지 그대로 · 차지 없음) · `AccountFailureTest` 허용 목록 밖 |
| I2 익명은 그대로 | `AccountApiUnchangedTest` 익명 방문자의 모든 응답 · `AccountSessionTest` 익명 꼴은 세션 표를 보지 않고 |
| I3 세션 토큰으로만 판정 · state 의 서명 | `AccountCallbackBoundaryTest` 로그인 쿠키 · state · 로그인은 서버가 적어 둔 세션 토큰으로만 · `AccountApiUnchangedTest` 요청이 말하는 계정 번호는 믿지 않는다 · `LoginStateMarkTest` |
| I4 기록 주인은 하나 · 토큰으로 찾아지지 않음 | `AccountMergeEngineTest` 계정의 줄은 익명 토큰으로도 다른 계정의 세션으로도 · `AccountFlowEngineTest` T-I4a · T-I4b |
| I5 한 번만 합쳐짐 | `AccountFlowEngineTest` T-I5a ~ T-I5d · `AccountMergeConcurrencyEngineTest` 같은 콜백 둘 · `LoginStateConsumptionEngineTest` |
| I6 통째로 되돌아감 | `AccountMergeConcurrencyEngineTest` 어느 자리에서 깨지든 · `AccountFlowEngineTest` T-I6 |
| I7 · I8 비밀값 | `AccountFlowEngineTest` T-I7(DB · Redis · 로그 · 응답) · `AccountFailureTest`(모든 갈래) |
| I9 로그아웃 | `AccountFlowEngineTest` T-I9 · `AccountCallbackBoundaryTest` 로그아웃 둘 |
| I10 세션 고정 | `AccountFlowEngineTest` T-I4b T-I10 |
| I11 돌아갈 주소 | `AccountCallbackBoundaryTest` 돌아갈 주소 둘 · `LoginStateMarkTest` |
| I12 꺼짐 | `AccountWiringTest`(다섯 값을 하나씩 비움) · `AccountApiUnchangedTest` 기능이 꺼지면 · `AccountControllerTest` |
| I13 허용 목록에서 빠짐 | `AccountFlowEngineTest` T-I13 T-I12 · `AccountSessionTest` |
| I14 열쇠와 내용은 그대로 | `AccountMergeRulesEngineTest` 무엇이 어떻게 겹쳐 있든(시도에 매인 다섯 표까지) |
| I15 담아 두지 않음 | `AccountBed.perform` 이 모든 응답에서 본다 · `Referrer-Policy` 는 콜백의 성공과 실패 모두 |
| I16 계산은 그대로 | `AccountFlowEngineTest` T-I16(같은 기록을 처음부터 혼자 남긴 방문자의 여덟 화면과 견줌) |
| I17 내 기록 지우기 | `AccountFlowEngineTest` T-I17 · `AccountMergeEngineTest` 계정의 기록 지우기 |
| I18 옮기는 표의 목록 | `AccountSessionTest` 방문자에 매인 표는 모두 · `AccountMergeRulesEngineTest`(계정의 것이 아닌 줄 0) |
| I19 겹친 단위 | `AccountMergeRulesEngineTest` 단위의 어느 줄이 가장 나중이든(165 가지) · 무작위 · `AccountFlowEngineTest` T-I19e |
| I20 합치는 동안과 뒤의 쓰기 | `AccountMergeConcurrencyEngineTest` 합치는 동안의 쓰기 일곱 · `AccountFlowEngineTest` T-I20a ~ c |
| I21 1년 정리 | `AccountFlowEngineTest` T-I21 · `AccountMergeRulesEngineTest` 기록 주인의 마지막 방문 · `AccountMergeEngineTest` 1년 정리 |
| I22 세션의 수명 | `AccountFlowEngineTest` T-I22 · T-I21 T-I22c · `AccountSessionTest` |
| I23 잠금의 차례와 상한 | `AccountMergeEngineTest` 계정 줄을 먼저 잠그고 · `AccountMergeConcurrencyEngineTest` 지우기 둘 · 오래 쥔 줄 · `AccountMergeRulesEngineTest` 잠금 3초 · 문장 5초 |
| I24 토큰의 꼴 | `AccountFlowEngineTest` T-I24 · `LoginStateMarkTest` 세션 토큰과 익명 토큰은 |
| I25 두 계정이 한 기록을 두고 | `AccountFlowEngineTest` T-I5d 둘 |

T-I2c 와 T-front 는 front 저장소의 것이다.

## 돌리기

- 단위 · 통합: `./gradlew test`(JDK 21) — 좁히려면 `--tests '*account.*'`.
- 엔진(실제 PostgreSQL 17 · Redis 7): `scripts/engine-test.sh` — Docker 가 필요하다. 좁히려면 `scripts/engine-test.sh --tests '*AccountFlowEngineTest' --tests '*AccountMerge*'`. 접속 환경 변수가 없으면 건너뛰지 않고 실패한다.
- 스크립트의 컨테이너가 root 로 `build/` 를 쓴다 — 작업 트리를 더럽히지 않으려면 `git archive` 로 뜬 사본에서 돌린다.

## 겹침을 만드는 법

시간을 재지 않는다. 합치기와 지우기는 `ProgressStore` 의 `mergeHook` · `deleteHook`(`AccountTransactionStage`)에서 멈춰 세우고, 원천 차지 직전은 `LoginStatePort` 를 감싸 세우며, 먼저 시작한 쓰기는 커밋하지 않은 트랜잭션으로 만든다. 다음으로 넘어가는 때는 "쓰기가 끝났거나 `pg_stat_activity` 에서 잠금을 기다린다"를 물어 정한다(상한 30초).

## 테스트가 보지 않는 것

- 실제 GitHub(콜백 주소의 맞춤 · 권한 화면 · 오류 응답의 HTTP 상태) — 배포 뒤 사용자가 한 번 확인한다(설계 9.2 끝).
- front 의 중계 · 화면 · 기한 30초 · 브라우저가 `__Host-` 접두사를 지키는 일.
- 엣지 nginx 의 접근 로그 · 캐시(설계 10.2).
- 합치기가 5초의 문장 상한을 실제로 넘기는 경우 — 상한이 걸려 있음만 본다(잠금 상한은 실제로 넘겨 본다).
- 빈 `code` 와, `code` 와 `error` 가 함께 온 콜백의 낱말 — 설계가 정하지 않았다.
