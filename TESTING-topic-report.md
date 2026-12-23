# 주제를 끝낼 때의 보고(T6a) — 테스트

설계: study-note 저장소 `docs/cross-cutting/plans/2026-12-06/learning-path/t6a-report-design.md`(3판). 처음의 테스트는 구현보다 먼저 썼고 구현을 보지 않았다(설계 9절). 검증의 지적을 반영하며 더한 시험(T-I3c ① · T-I3f · T-I3g · T-I13b ~ g · 접기의 견줌 · savepoint)은 구현을 보고 썼다.
보고는 관찰할 수 있는 것으로만 본다 — `GET /api/learning/reports` 의 응답 · 로그의 줄 · (엔진) `topic_report` 의 줄.

## 테스트

| 파일 | 무엇 |
|---|---|
| `src/test/kotlin/.../learning/report/TopicReportTestSupport.kt` | 표본(`ReportFixture` — ② 주제 `cs/os/81-tally-plain` 등 · 판 B 의 학습 콘텐츠) · 가짜들의 묶음(`ReportWorld` — 문맥이 만든 단계 학습 서비스 `study` 를 쥔다: T-I3c ① 이 그 `studyDoneMetrics`(서비스 안쪽의 계산 함수)를 바꿔 끼운다) · 시도 읽기의 고리(`ReportProbeRecords` — 접은 기록을 읽은 직후 `afterFoldedRead` · 주제의 시도를 읽기 직전 `beforeTopicRead` · 직후 `afterTopicRead`) · HTTP 부르기(`ReportClient`) |
| `.../learning/report/TopicReportStudyDoneTest.kt` | ① `study_done` — 생기는 쓰기(T-I7a ~ d · f) · 한 줄(T-I8a) · 넣기 실패에도 쓰기는 그대로(T-I3a — 넣기가 FAILED · T-I3f — 넣기가 예외를 던짐(마지막 확정 · 대조의 고리) · T-I3c ① — 계산이 예외를 던짐) · 묶음을 이어 쓸 수 없으면 요청이 실패(T-I3g — 넣기가 DataAccessResourceFailureException: 503 · 채점 없음) · 기존 응답(T-I2) · 내용(T-I10 · T-I11 · T-M) |
| `.../learning/report/TopicReportPathCompletedTest.kt` | ② `path_completed` — 조회 때만 생김(T-I7e · g) · 두 종류의 경계(T-I9a · b) · 한 줄(T-I8a · b) · 새 판(T-I12) · 끝낸 시각과 수치(T-I13) · 한 번 읽은 한 벌에서의 판정과 수치(T-I13b · c — 읽기 사이에 끝냄이 풀리면 넣지 않고 `completion_check` 는 done · T-I13d — 같은 시각 · 같은 채점의 시도가 더 생겨도 수치가 그 한 벌 그대로 · 그 주제는 한 번만 읽음 · T-I13e — 더 늦은 맞음이 생기면 그 한 벌의 끝낸 시각 · T-I13f — 후보를 고른 읽기 뒤에 끝난 주제는 이번에 없이 done 이고 다음 조회가 채움 · T-I13g — 같은 낸 시각의 first_grade 는 시도 번호의 차례) · 실패(T-I3c ② · T-I3d) · 기존 응답(T-I2 · T-I6) · 내용(T-I10 · T-I11) |
| `.../learning/report/TopicReportApiTest.kt` | 자기 것만(T-I4) · 쪽 나누기 · 꼴 검사가 채우기보다 먼저 · 저장소 장애 · 빈 목록(T-API) |
| `.../progress/usecase/QuestionAttemptsFoldTest.kt` | 메모리 접기(`GradedQuestionAttempts.foldOf`)가 여러 꼴의 시도(없음 · 채점 전 · 차례 · 같은 낸 시각 · 부호 있는 UUID 견줌과 글자 차례가 갈리는 번호 · 옛 해시)에서 가짜 저장소의 접기와 같은 줄을 낸다 — 꼴은 `QuestionAttemptsFoldShapes` 하나를 엔진 시험과 함께 쓴다 |
| `.../progress/infra/TopicReportSavepointTest.kt` | 묶음 안의 보고 넣기 — savepoint 를 만들지 못함 · 되돌리지 못함은 DataAccessResourceFailureException(묶음 전체가 실패) · 넣기만 실패하면 FAILED(DB 없이 연결의 흉내로) |
| `.../learning/report/TopicReportAppendOnlyTest.kt` | 앱의 코드에 `UPDATE` · `DELETE FROM` · `TRUNCATE` `topic_report` 가 없다(T-I1 — 소스 검사) |
| `.../progress/engine/TopicReportStoreEngineTest.kt`(`@Tag("engine")`) | savepoint(T-I3b) · UNIQUE(T-I8c · e) · CASCADE(T-I5) · 표 전체의 글(T-I10) |
| `.../progress/engine/TopicReportApiEngineTest.kt`(`@Tag("engine")`) | 동시 조회(T-I8d) · 식별과 넣기 사이에 지워진 방문자(T-I3e) · 쪽의 끝이 상한을 넘음(T-API) |
| `.../progress/engine/QuestionAttemptsEngineTest.kt`(`@Tag("engine")`) | (더한 것) 메모리 접기가 같은 꼴들에서 실제 SQL 의 접기와 같은 줄을 낸다 — 한 벌에서의 끝냄 판정이 접은 기록의 판정과 같다 |

## 가짜 기록 저장소(`FakeProgressRecords`)의 보고

- 보고는 (방문자 번호, 보고)의 목록 — 같은 (방문자 · 주제 · 종류 · 판)은 한 줄(`Exists`) · 방문자 줄이 없으면 `VisitorGone` · 목록은 `created_at` 내림차순, 같으면 `report_id`(글자) 내림차순.
- `failing` 에 `"insertTopicReport"` 가 들면 보고 넣기만 `Failed` 를 돌려준다(던지지 않는다 — ① 묶음 안 · ② 한 문장 모두). `failingAll` 은 `call` 로 듣는다.
- `reportInsertThrows` 면 보고 넣기가 `IllegalStateException` 을 던진다(T-I3f). `sessionReportInsertFailsStorage` 면 묶음 안의 넣기만 `DataAccessResourceFailureException` 을 던진다 — 저장소가 savepoint 를 만들거나 되돌리지 못한 경우의 흉내(T-I3g). `ReportWorld.reset` 이 둘을 끈다.
- `deleteVisitor` · `deleteVisitorsLastVisitedBefore` 가 그 방문자의 보고도 지운다(표의 CASCADE 처럼).
- `recordContrast` 의 고리(`onSaved`)를 새로 넣은 직후 같은 잠금 안에서 부른다. 묶음(`inStudyLock`)이 실패하면 그 묶음에서 넣은 보고도 되돌린다.

## 돌리기

- 단위 · 통합: `./gradlew test`(JDK 21).
- 엔진(실제 PostgreSQL 17): `scripts/engine-test.sh` — Docker 가 필요하다.
