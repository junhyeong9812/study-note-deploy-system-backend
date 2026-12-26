# GitHub 로그인과 기록 합치기(T7) · 가입 승인 — 테스트

설계: study-note 저장소 `docs/cross-cutting/plans/2026-12-06/learning-path/t7-login-design.md`(2판). 번호 I1 ~ I25 는 설계 1.3 의 불변식, T-I… 는 9.1 의 짝 테스트다.
테스트는 두 갈래다 — 구현과 함께 쓴 것(아래 표의 "함께")과, 구현의 본문을 읽지 않고 설계에서 쓴 것("설계에서" · 가입 승인은 "계약에서"). 표의 정의(`ProgressStore.SCHEMA`)와 함수의 시그니처는 둘 다 읽었다.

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
| `.../progress/engine/AccountMergeEngineTest.kt`(`@Tag("engine")`) | 합치기 트랜잭션 — 잠금의 차례 · 다시 시도에서의 포기 · 익명의 지우기와 겹침(옮김 · 입양) · 받아들인 한계 하나 · 5,000 + 5,000 줄 | 함께 |
| `.../account/AccountApplicationTest.kt` | 가입 신청 · 상태마다의 결과와 허용 · 합치기 직전의 바뀜 · 탈퇴의 입구 | 함께 |
| `.../account/AccountAdminControllerTest.kt` | `/internal/accounts` — 비밀값 · 꼴 · 거절의 차례 · 바꿈 열여섯 짝 | 함께 |
| `.../progress/engine/AccountApprovalEngineTest.kt`(`@Tag("engine")`) | 실제 PostgreSQL — 칸 더하기 · 신청의 상한과 겹침 · 합치기 안의 재확인 · 정지 · 탈퇴와 삭제 · 목록의 차례 | 함께 |
| `.../account/engine/AccountApprovalFlowEngineTest.kt`(`@Tag("engine")`) | 실제 앱 — 허용 목록을 쓸 수 없을 때의 어드민 쪽 API · 신청한 사람의 로그인과 겹친 승인 · 거절 · 삭제 | 함께 |
| `.../account/PendingLimitTest.kt` | 상한 값의 꼴 — 숫자만 받는다 | 함께 |
| `.../account/SignupApplication.kt` · `.../account/engine/SignupDatabase.kt` | 가입 시험의 자료 — 환경 변수로 설정한 실제 앱 · 이름을 바꿀 수 있는 가짜 GitHub · 쿠키 상자 · 스키마 하나 | 계약에서 |
| `.../account/AccountSignupSettingsTest.kt` | 가입의 설정 둘 — 닿지 못하는 DB 를 두고, DB 를 보기 전에 정해지는 답 | 계약에서 |
| `.../account/engine/AccountApplicationEngineTest.kt`(`@Tag("engine")`) | 실제 앱 — 콜백의 결과 낱말 · 허용 판정 · 신청의 상한 · 합치는 도중의 바뀜 · 익명 응답은 글자까지 그대로 | 계약에서 |
| `.../account/engine/AccountAdministrationEngineTest.kt`(`@Tag("engine")`) | 실제 앱 — `/internal/accounts` 의 목록 · 바꿈 · 삭제 · 겹침 · DB 의 실패 · 로그 | 계약에서 |
| `.../account/engine/AccountWithdrawalEngineTest.kt`(`@Tag("engine")`) | 실제 앱 — 탈퇴 · 두 기기의 겹침 · DB 의 실패 | 계약에서 |
| `.../account/engine/AccountStatusColumnEngineTest.kt`(`@Tag("engine")`) | 상태 칸이 없던 DB 에서 뜨기 | 계약에서 |

## 불변식 → 지키는 테스트

| 불변식 | 테스트 |
|---|---|
| I1 승인되지 않은 사람이 만드는 것은 자기 `account` 줄 하나뿐 | `AccountFlowEngineTest` T-I1(신청을 받지 않을 때 — 모든 표가 글자까지 그대로 · 차지 없음) · `AccountFailureTest` 허용 목록 밖 · `AccountApplicationTest` 처음 온 계정은 |
| I2 익명은 그대로 | `AccountApiUnchangedTest` 익명 방문자의 모든 응답 · `AccountSessionTest` 익명 꼴은 세션 표를 보지 않고 |
| I3 세션 토큰으로만 판정 · state 의 서명 | `AccountCallbackBoundaryTest` 로그인 쿠키 · state · 로그인은 서버가 적어 둔 세션 토큰으로만 · `AccountApiUnchangedTest` 요청이 말하는 계정 번호는 믿지 않는다 · `LoginStateMarkTest` |
| I4 기록 주인은 하나 · 토큰으로 찾아지지 않음 | `AccountMergeEngineTest` 계정의 줄은 익명 토큰으로도 다른 계정의 세션으로도 · `AccountFlowEngineTest` T-I4a · T-I4b |
| I5 한 번만 합쳐짐 | `AccountFlowEngineTest` T-I5a ~ T-I5d · `AccountMergeConcurrencyEngineTest` 같은 콜백 둘 · `LoginStateConsumptionEngineTest` |
| I6 통째로 되돌아감 | `AccountMergeConcurrencyEngineTest` 어느 자리에서 깨지든 · `AccountFlowEngineTest` T-I6 |
| I7 · I8 비밀값 | `AccountFlowEngineTest` T-I7(DB · Redis · 로그 · 응답) · `AccountFailureTest`(모든 갈래) |
| I9 로그아웃 | `AccountFlowEngineTest` T-I9 · `AccountCallbackBoundaryTest` 로그아웃 둘 |
| I10 세션 고정 | `AccountFlowEngineTest` T-I4b T-I10 |
| I11 돌아갈 주소 | `AccountCallbackBoundaryTest` 돌아갈 주소 둘 · `LoginStateMarkTest` |
| I12 꺼짐 | `AccountWiringTest`(다섯 값과 `CLAUDE_RUNNER_SECRET` 을 하나씩 비움 · 다섯이 모두 비면 INFO · 일부면 WARN) · `AccountApiUnchangedTest` 기능이 꺼지면 · `AccountControllerTest` |
| I13 허용 목록에서 빠짐 | `AccountFlowEngineTest` T-I13 T-I12 · `AccountSessionTest` |
| I14 열쇠와 내용은 그대로 | `AccountMergeRulesEngineTest` 무엇이 어떻게 겹쳐 있든(시도에 매인 다섯 표까지) |
| I15 담아 두지 않음 | `AccountBed.perform` 이 모든 응답에서 본다 · `Referrer-Policy` 는 콜백의 성공과 실패 모두 |
| I16 계산은 그대로 | `AccountFlowEngineTest` T-I16(같은 기록을 처음부터 혼자 남긴 방문자의 여덟 화면과 견줌) |
| I17 내 기록 지우기 | `AccountFlowEngineTest` T-I17 · `AccountMergeEngineTest` 계정의 기록 지우기 · 익명의 기록 지우기가 옮기는 합치기와 · 입양과 겹치면(지우지 못했으면 503 `not_fully_deleted` · 쿠키 그대로 · 계정의 기록과 새 세션이 남음) |
| I18 옮기는 표의 목록 | `AccountSessionTest` 방문자에 매인 표는 모두 · `AccountMergeRulesEngineTest`(계정의 것이 아닌 줄 0) |
| I19 겹친 단위 | `AccountMergeRulesEngineTest` 단위의 어느 줄이 가장 나중이든(165 가지) · 무작위 · `AccountFlowEngineTest` T-I19e |
| I20 합치는 동안과 뒤의 쓰기("저장했다"고 답한 것이 있는지만 본다 — 아래 "받아들인 한계") | `AccountMergeConcurrencyEngineTest` 합치는 동안의 쓰기 일곱 · `AccountFlowEngineTest` T-I20a ~ c |
| I21 1년 정리 | `AccountFlowEngineTest` T-I21 · `AccountMergeRulesEngineTest` 기록 주인의 마지막 방문 · `AccountMergeEngineTest` 1년 정리 |
| I22 세션의 수명 | `AccountFlowEngineTest` T-I22 · T-I21 T-I22c · `AccountSessionTest` |
| I23 잠금의 차례와 상한 | `AccountMergeEngineTest` 계정 줄을 먼저 잠그고 · `AccountMergeConcurrencyEngineTest` 지우기 둘 · 오래 쥔 줄 · `AccountMergeRulesEngineTest` 잠금 3초 · 문장 5초 |
| I24 토큰의 꼴 | `AccountFlowEngineTest` T-I24 · `LoginStateMarkTest` 세션 토큰과 익명 토큰은 |
| I25 두 계정이 한 기록을 두고 | `AccountFlowEngineTest` T-I5d 둘 |
| I26 허용은 목록이거나 `approved` | `AccountApplicationTest` 승인된 계정은 · 거절되거나 정지된 계정은 · 허용 목록의 계정은 · `AccountApprovalEngineTest` 승인된 계정만 합쳐지고 · `AccountApplicationEngineTest` I26 다섯 |
| I27 합치기 직전의 정지 · 탈퇴 | `AccountApprovalEngineTest` 합치기가 계정 줄을 기다리는 사이 · 합치는 중에 온 정지는 · `AccountApplicationTest` 합치기 직전에(차지를 푼다) · `AccountApplicationEngineTest` I27 넷 |
| I28 정지했다 풀어도 옛 세션은 듣지 않음 | `AccountApprovalEngineTest` 정지하면 그 계정의 세션만 · 허용 목록에서 빠진 대기를 거절하면 · `AccountAdministrationEngineTest` I28 둘 |
| I29 계정마다 한 줄 · 상한 | `AccountApprovalEngineTest` 신청은 상한까지만 · 한꺼번에 신청해도 · 아직 끝나지 않은 신청이 있으면 · `AccountApplicationEngineTest` I29 일곱 |
| I30 어드민의 비밀값 | `AccountAdminControllerTest` 비밀값이 없거나 틀리거나 · `AccountWiringTest` 어드민의 비밀값이 짧으면 · `AccountAdministrationEngineTest` I30 · `AccountSignupSettingsTest` 어드민의 비밀값이 |

T-I2c 와 T-front 는 front 저장소의 것이다.

## 돌리기

- 단위 · 통합: `./gradlew test`(JDK 21) — 좁히려면 `--tests '*account.*'`.
- 엔진(실제 PostgreSQL 17 · Redis 7): `scripts/engine-test.sh` — Docker 가 필요하다. 좁히려면 `scripts/engine-test.sh --tests '*AccountFlowEngineTest' --tests '*AccountMerge*'`. 접속 환경 변수가 없으면 건너뛰지 않고 실패한다.
- 스크립트의 컨테이너가 root 로 `build/` 를 쓴다 — 작업 트리를 더럽히지 않으려면 `git archive` 로 뜬 사본에서 돌린다.

## 겹침을 만드는 법

시간을 재지 않는다. 합치기와 지우기는 `ProgressStore` 의 `mergeHook` · `deleteHook`(`AccountTransactionStage`)에서 멈춰 세우고, 원천 차지 직전은 `LoginStatePort` 를 감싸 세우며, 먼저 시작한 쓰기는 커밋하지 않은 트랜잭션으로 만든다. 다음으로 넘어가는 때는 "쓰기가 끝났거나 `pg_stat_activity` 에서 잠금을 기다린다"를 물어 정한다(상한 30초).

## 받아들인 한계

- **합친 결과로 끝난 주제의 보고**: 합친 뒤 비로소 DONE 이 된 주제에는 `study_done` 보고가 생기지 않는다 — `AccountMergeEngineTest` 의 "받아들인 한계 - …" 가 지금의 동작을 고정한다. 합치기도 보고를 넣게 고치면 그 테스트의 0 을 1 로 바꾼다.
- **404 라고 답한 채점**: 합치기를 기다린 채점은 404 로 답하면서 저장될 수 있다(잃는 것은 없다). `AccountMergeConcurrencyEngineTest` 는 "저장했다고 답했으면 있다"만 단언하므로 이 경우를 고정하지도 막지도 않는다.
- **합치는 동안(옮김) 옛 쿠키의 퀴즈 답**: `POST /api/quiz/answers` 는 503 이 아니라 200 `saved: false` 다(다른 저장소 장애와 같은 답) — `AccountFlowEngineTest` T-I20a. 읽음 표시는 503 이다.
- **겹친 지우기 둘**: 같은 익명 방문자의 지우기 둘이 정확히 겹치면 뒤의 것이 503 이다 — 시험하지 않는다.

## 테스트가 보지 않는 것

- 실제 GitHub(콜백 주소의 맞춤 · 권한 화면 · 오류 응답의 HTTP 상태) — 배포 뒤 사용자가 한 번 확인한다(설계 9.2 끝).
- front 의 중계 · 화면 · 기한 30초 · 브라우저가 `__Host-` 접두사를 지키는 일.
- 엣지 nginx 의 접근 로그 · 캐시(설계 10.2).
- 합치기가 5초의 문장 상한을 실제로 넘기는 경우 — 상한이 걸려 있음만 본다(잠금 상한은 실제로 넘겨 본다).
- 빈 `code` 와, `code` 와 `error` 가 함께 온 콜백의 낱말 — 설계가 정하지 않았다.
