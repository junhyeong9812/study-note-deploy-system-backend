# 주제를 끝낼 때의 보고(T6a) — 테스트

설계: study-note 저장소 `docs/cross-cutting/plans/2026-12-06/learning-path/t6a-report-design.md`(2판). 테스트는 구현보다 먼저 썼고 구현을 보지 않았다(설계 9절).
보고는 관찰할 수 있는 것으로만 본다 — `GET /api/learning/reports` 의 응답 · 로그의 줄 · (엔진) `topic_report` 의 줄.

## 테스트

| 파일 | 무엇 |
|---|---|
| `src/test/kotlin/.../learning/report/TopicReportTestSupport.kt` | 표본(`ReportFixture` — ② 주제 `cs/os/81-tally-plain` 등 · 판 B 의 학습 콘텐츠) · 가짜들의 묶음(`ReportWorld`) · 시도 읽기의 고리(`ReportProbeRecords`) · HTTP 부르기(`ReportClient`) |
| `.../learning/report/TopicReportStudyDoneTest.kt` | ① `study_done` — 생기는 쓰기(T-I7a ~ d · f) · 한 줄(T-I8a) · 넣기 실패에도 쓰기는 그대로(T-I3a) · 기존 응답(T-I2) · 내용(T-I10 · T-I11 · T-M) |
| `.../learning/report/TopicReportPathCompletedTest.kt` | ② `path_completed` — 조회 때만 생김(T-I7e · g) · 두 종류의 경계(T-I9a · b) · 한 줄(T-I8a · b) · 새 판(T-I12) · 끝낸 시각과 수치(T-I13 · T-I13b) · 실패(T-I3c · d) · 기존 응답(T-I2 · T-I6) · 내용(T-I10 · T-I11) |
| `.../learning/report/TopicReportApiTest.kt` | 자기 것만(T-I4) · 쪽 나누기 · 꼴 검사가 채우기보다 먼저 · 저장소 장애 · 빈 목록(T-API) |
| `.../learning/report/TopicReportAppendOnlyTest.kt` | 앱의 코드에 `UPDATE` · `DELETE FROM` · `TRUNCATE` `topic_report` 가 없다(T-I1 — 소스 검사) |
| `.../progress/engine/TopicReportStoreEngineTest.kt`(`@Tag("engine")`) | savepoint(T-I3b) · UNIQUE(T-I8c · e) · CASCADE(T-I5) · 표 전체의 글(T-I10) |
| `.../progress/engine/TopicReportApiEngineTest.kt`(`@Tag("engine")`) | 동시 조회(T-I8d) · 식별과 넣기 사이에 지워진 방문자(T-I3e) · 쪽의 끝이 상한을 넘음(T-API) |

## 가짜 기록 저장소(`FakeProgressRecords`)의 보고

- 보고는 (방문자 번호, 보고)의 목록 — 같은 (방문자 · 주제 · 종류 · 판)은 한 줄(`Exists`) · 방문자 줄이 없으면 `VisitorGone` · 목록은 `created_at` 내림차순, 같으면 `report_id`(글자) 내림차순.
- `failing` 에 `"insertTopicReport"` 가 들면 보고 넣기만 `Failed` 를 돌려준다(던지지 않는다 — ① 묶음 안 · ② 한 문장 모두). `failingAll` 은 `call` 로 듣는다.
- `deleteVisitor` · `deleteVisitorsLastVisitedBefore` 가 그 방문자의 보고도 지운다(표의 CASCADE 처럼).
- `recordContrast` 의 고리(`onSaved`)를 새로 넣은 직후 같은 잠금 안에서 부른다. 묶음(`inStudyLock`)이 실패하면 그 묶음에서 넣은 보고도 되돌린다.

## 돌리기

- 단위 · 통합: `./gradlew test`(JDK 21).
- 엔진(실제 PostgreSQL 17): `scripts/engine-test.sh` — Docker 가 필요하다.
