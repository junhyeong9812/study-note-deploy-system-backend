# TESTING-practice — 실습 경로(P3)의 테스트

기준: 명세 `docs/cross-cutting/plans/2026-11-27/design-practice-lab/requirement-spec.md`(커밋 `ec31025`) **§19(P3 의 계약) + §20(설계 선검증의 반영 — §19 와 어긋나면 §20 이 우선)** · §2 · §7 · §10 · 러너의 계약 §14~§18 과 러너 저장소 `TESTING.md` 의 "정한 것". backend main `76c3b12` 위.
테스트는 명세에서 썼다(구현을 보지 않았다). 뼈대(`src/main/kotlin/…/practice/**` · `GitRepository` 의 세 메서드)는 테스트가 컴파일되는 데 필요한 공개 표면뿐이고 본문은 `TODO("P3")` — **뼈대로는 새 테스트가 빨강**이다.

## 돌리는 법

```sh
docker build --target test .        # 단위(이 저장소의 그대로 — 실습 테스트 포함 · git 이 있는 이미지라 실제 git 테스트도 돈다)
bash scripts/engine-test.sh         # 엔진(@Tag("engine") — 실제 PostgreSQL · PracticeStoreEngineTest 포함)
bash scripts/engine-test.sh --tests 'xyz.junproject.backend.practice.*'   # 실습의 엔진 테스트만
```

이 PC 의 java 는 1.8 이라 `./gradlew` 를 직접 돌리지 않는다.

## 테스트 목록 — 각각이 지키는 명세의 줄

모두 `src/test/kotlin/xyz/junproject/backend/practice/` 아래.

| 클래스 | 수 | 지키는 줄 |
|---|---|---|
| `api/PracticeOwnerOnlyTest` | 5 | §2 첫 불변식 · §19 "주인 판정이 먼저" · §20 지적 1 — 주인의 길 넷(`GET solution` · `POST submissions` · `GET submissions` · `GET submissions/{id}`)이 주인 쿠키 없음 · 틀린 서명 · 다른 열쇠 · 머리글 · 다른 쿠키 이름에서 **같은 몸의 403** `owner_only` 이고, 없는 문제 · 틀린 경로 · 틀린 JSON · 모르는 칸 · 빈 몸 · 경로 없음 · 틀린 번호의 꼴 · 러너가 꺼져 있음보다 먼저 · 러너 · 글 저장소 · 기록을 부르지 않음(가짜가 센다) · 판정이 로그에 남고 서명은 안 남음 · 주인이면 그 뒤의 검사가 저마다 답함(틀린 JSON 400 `invalid_body` 등) |
| `api/PracticeReadTest` | 11 | §7 가림 · §19 길의 표 · §20 지적 2 · 6 — 방문자 `GET problem` 에 `tests` 칸이 없고 주인에게만 · `solution/` 은 어떤 응답에도 없음 · 목록의 칸 · 빈 주제는 빈 목록 · `GET solution` 은 제출이 있을 때만(없으면 409 `no_submission` · 다른 문제의 제출은 안 침) · 기록 장애 503 · 방문자에게 꼴이 틀린 문제 = 없는 문제(같은 몸의 404) · 주인에게만 422 `problem_invalid` + 까닭 · 글 저장소 장애 503 `content_unavailable` · 꼴이 틀린 판은 읽지 않음 · **모든 응답에 `Cache-Control: no-store`**(403 · 404 · 409 · 422 · 503 포함) · 실제 문제 둘의 사본 |
| `api/PracticePathCheckTest` | 8 | §19 "경로의 검사" · §20 지적 3 · 4 · 5 — `..` · 절대 경로 · `%2F` · 역슬래시 · `.git` · `.` 조각 · 빈 조각 · 401자 · 판 지정자(`HEAD:` · `@{` · `^` · `~`) · 글로브 · 콜론 · 널 · 줄바꿈 · 공백 · 한글 · `practice` 가 없음/둘/끝에서 둘째가 아님 · 주제 없이 `practice/…` · 번호 · 이름의 꼴 → 누구에게나 422 `invalid_path` 이고 **글 저장소를 읽지 않음** · 400자는 꼴이 맞음 · 숨긴 주제(`docs/…` · `templates/…`)는 저장소에 있어도 404(제출 · 모범 답안도) · `topic` 도 같은 규칙(+ `practice` 조각 금지) · 숨긴 주제의 목록 = 없는 주제의 목록 · 판은 한 번(`currentCommit` 1회) · 문제 폴더만 읽음 · **요청 중에 HEAD 가 움직여도 한 판** |
| `api/PracticeProblemShapeTest` | 8 | §10 전부 · §19 "문제의 꼴" · §20 지적 7 — 틀린 꼴 47가지 + 링크 · 서브모듈(아래 표) → 주인 422 · 방문자 404 · 제출 422 · 목록에서 빠지고 맞는 문제는 그대로 · **빠진 것마다 로그에 그 경로** · 폴더 이름의 규칙 · `practice/` 바로 아래 파일 · 경계 안의 값(1초 · 45초 · 80자 · 256KB · 200개 · 모범 답안 없는 code · 모범 답안이 더 가짐 · design + 모범 답안 · kotlin · 빈 파일 · JSON 의 공백)은 맞는 꼴 · 모범 답안 없는 문제의 제출 422 `problem_invalid` · python 아닌 문제는 목록에 보이되 제출 422 `language_not_supported` |
| `api/PracticeSubmissionTest` | 21 | §19 제출 1~5 · §20 지적 9 · 10 · 11 — 첫 제출 = baseline(몸 = `solution/` + `tests/` · `expected_tests` 칸 없음) + judge(몸 = 제출 + `tests/` + baseline 의 이름) · 몸의 `tests` · `expected_tests` · `mode` · `language` · `time_limit_seconds` · 모르는 칸(파일의 칸 포함) → 422 `invalid_submission` 이고 러너 0회 · 테스트와 같은 경로의 제출도 그대로 보냄 · 제출 파일 검사(수 · 바이트 크기 · 경로 · 깊이 · 겹침 · 대소문자) + 경계 안 · 몸 4MB 초과 413(문제 읽기 전) · 둘째 = judge 뿐 · 판이 바뀌면 다시 · epoch 가 바뀌면 다시 · baseline 판정이 `passed` 아님(다섯) → 502 `problem_broken` · 저장 안 함 · judge 안 부름 · 로그에 러너의 상태 · 다음 제출이 다시 baseline · baseline 의 닿지 못함/바쁨/상한/오류 → judge 와 같은 답 · baseline 기록의 장애에도 채점 · 판정 여섯 → 200 + 기록 한 줄 · 판정 없음 15가지 → 기록 0줄 + 503/429 · 설정 없음 → 부르지 않음 · 응답 = 기록 한 줄(칸 전부) · 내용 · 비밀값이 로그에 없음 · 기록 실패 → `recorded:false` · 목록(그 문제만 · 최근 것부터 · 파일 내용 없이 · 통과/전체 수) · 한 건(전부) · 없는 번호 404 · 기록 장애 503 · 추적 ID 를 러너에 |
| `api/PracticeOneAtATimeTest` | 8 | §20 지적 8 · 13 · 14 · 15 — 도는 중의 둘째 제출(같은 문제 · 다른 문제) → 기다리지 않고 429 `runner_busy` · 러너에 가지 않음 · 읽기 길은 열림 · 끝나면 다시 받음 · 예외(500)로 끝나도 · 판정 없이 끝나도 풀림 · 기다리다 포기 → 504 · 기록 0 · **마감 = `time_limit_seconds + 45초` 하나를 baseline · judge 가 같이 받음** · baseline 뒤 남은 시간 < `time_limit + 10초` → judge 를 부르지 않고 504(baseline 은 남음 — 다음 제출은 judge 뿐) · 딱 남으면 부름 · 클라이언트는 기다리기 직전에 남은 시간을 다시 잰다 |
| `infra/PracticeRunnerClientTest` | 12 | §14 P1 의 계약 · §19 "러너를 부르는 꼴" — `POST /runs` · `X-Runner-Secret` · `X-Request-Id` · `X-Caller-Service: backend` · `Content-Length`(chunked 아님) · 표준 base64(CR · 탭 · NUL · 한글 · 빈 파일) · baseline 에 `expected_tests` 칸 없음 · 답의 표(200 다섯 · 422 `rejected` → 판정 / 429 `busy` · `limit_reached` / 그 밖 18가지 → 못 씀) · 연결 실패 · 설정 없음 → 부르지 않음 · 리다이렉트 안 따름 · 다시 안 보냄 · 마감에서 끊음 · 지난 마감은 부르지 않음 |
| `infra/PracticeSourceRealGitTest` | 11 | §19 "실습용 읽기" · §20 지적 4 · 5 — **실제 git**: 전체 커밋 SHA · 폴더 기준 상대 경로 · 크기 · 없는 폴더/파일 경로/앞부분만 같은 폴더 → 빈 목록 · 판 · 객체 ID 는 40자 16진만(`HEAD:docs/plan.md` 등 → IllegalArgumentException) · **바이트 그대로**(CRLF · 끝 개행 없음 · 탭 · 한글 · 빈 파일 · 외톨이 CR — 응답 글과 러너에 간 바이트) · 심볼릭 링크(숨김 글을 가리킴) · 서브모듈 → 틀린 꼴 · 상한(256KB 경계 · 201개 · 2MB) · HEAD 가 움직여도 한 판 · `--all/…` · `cs/-c/…` 가 옵션으로 읽히지 않음 · 숨긴 주제 · 파일인 경로 → 404 · 실제 문제 둘(45초로 고친 사본)이 바이트 그대로 baseline 에 |
| `engine/PracticeStoreEngineTest` | 9 | §19 "기록의 표" · §20 지적 8 · 10 — `@Tag("engine")`(실제 PostgreSQL): 표가 `ProgressStore` 의 표 만들기로 생기고 두 번 만들어도 줄이 남음 · 칸 이름과 jsonb · 지금의 표(`study_visitor` · `quiz_attempt` · `quiz_grade`)의 칸이 그대로 · baseline 의 열쇠 셋 · 같은 열쇠 다시 저장 · jsonb 왕복(CRLF · 한글 · 따옴표 · 제어 문자 · 빈 글) · 목록(그 문제만 · 최근 것부터 · 통과/전체 수) · **50개 보존**(51번째에 가장 오래된 것 · 다른 문제는 그대로) · **넣기와 지우기가 한 트랜잭션**(넣기가 실패하면 지운 것도 되돌림) · DB 에 닿지 못하면 DataAccessException |
| `PracticeWiringTest` | 1 | §19 — 실제 앱(Spring)에 실습 경로가 붙어 있음(403 · 422 · no-store) · 같은 테스트 안에서 층의 방향(컨트롤러는 기록 · DB 연결을 받지 않고 서비스를 받음 · 서비스는 DB 연결을 받지 않음 — 퀴즈의 `QuizStructureTest` 와 같은 규칙) |

자료: `src/test/resources/practice/real/**` — 글 저장소 실습 가지의 실제 문제 둘(`cs/algorithm/06-binary-search/practice/01-boundary-search` · `cs/data-structure/10-lru-cache/practice/01-lru-cache`)의 사본(바이트 그대로). 작은 문제들(맞는 꼴 · 틀린 꼴)은 `PracticeTestSupport.kt` 의 `PracticeFixtures` 가 만든다.

**그대로인 것(명세 §19 · 항목 11)**: 글 읽기 길(`/api/doc` · 트리 · 이력 · 채팅 · 퀴즈)의 실습 숨김은 지금 있는 테스트(`PracticeFolderRealGitTest` · `PracticePathTest` · `ChatPracticePathTest` · `QuizPracticeFolderTest` · `HiddenDocumentPathTest` …)가 전부 그대로 통과하는 것으로 본다 — 고치지 않았다.

## 정한 것 (명세가 정하지 않은 것 — 구현 워커는 이 절을 계약으로 읽는다)

### 패키지와 이름

| 자리 | 이름 | 꼴 |
|---|---|---|
| `practice/usecase/ports.kt` | `PracticeSourcePort` · `TreeEntry` · `TreeEntryKind` · `PracticeRunnerPort` · `RunRequest` · `RunFile` · `RunMode` · `RunResult`(`Verdict` · `Refused`) · `RunStatus` · `RunRefusal` · `TestOutcome` · `PracticeRecords` · `PracticeSubmission` · `PracticeSubmissionSummary` · `SubmittedFile` | **뼈대에 있는 그대로 — 바꾸지 않는다**(테스트가 이 꼴로 가짜를 만든다) |
| `practice/usecase/PracticeService.kt` | `PracticeService(source, runner, records, clock, requestLog, baselineEpoch = "1")` | 생성자만 고정. 메서드는 구현이 정한다 |
| `practice/api/PracticeController.kt` | `PracticeController(practiceService, requestLog, ownerJudge)` · `@RequestMapping("/api/practice")` | 생성자 고정 |
| `practice/infra/PracticeRunnerClient.kt` | `PracticeRunnerClient(runnerUrl, secret, objectMapper, clock = systemUTC, connectTimeout = 3s) : PracticeRunnerPort` · `val available` | 생성자 고정 |
| `practice/infra/PracticeStore.kt` | `PracticeStore(jdbc: JdbcTemplate) : PracticeRecords` · `companion KEEP_PER_PROBLEM = 50` | 생성자 고정. 표는 `ProgressStore.SCHEMA` 에 덧붙인다(엔진 테스트가 `ProgressStore(jdbc).createSchema()` 뒤에 `PracticeStore` 를 쓴다) |
| `practice/PracticeConfiguration.kt` | 빈 셋 — `RUNNER_URL` · `RUNNER_SECRET` · `RUNNER_BASELINE_EPOCH`(기본 `"1"`) | 뼈대에 있다(앱이 뜨게) |
| `shared/infra/GitRepository.kt` | `PracticeSourcePort` 구현 — `currentCommit()` · `listTree(commit, folder)` · `readBlob(objectId)` | 뼈대에 `TODO` |

### 포트의 의미

- `currentCommit()`: 지금 판의 **전체 커밋 SHA**(40자 소문자 16진). 서비스는 요청의 처음에 **한 번** 부르고 그 꼴을 본다(아니면 503 `content_unavailable` · 그 판으로 읽지 않는다).
- `listTree(commit, folder)`: 그 판에서 폴더 아래 항목 전부(재귀) — `path` 는 **폴더 기준 상대 경로**. 폴더가 없거나 파일이면 **빈 목록**(앞부분만 같은 폴더 `01-su` ↔ `01-sum` 은 다른 폴더). `kind`: 100644/100755 → `FILE` · 120000 → `SYMLINK` · 160000 → `SUBMODULE`. `size`: 바이트(서브모듈 null). `commit` 이 40자 16진이 아니면 **IllegalArgumentException**. git 실패 · 시간 초과(5초)는 IllegalStateException.
- `readBlob(objectId)`: 객체 ID(40자 16진 — 아니면 **IllegalArgumentException**)의 바이트 그대로.
- `PracticeRunnerPort.run(requestId, request, deadline)`: 예외 없이 값. `deadline` 은 호출 전체의 절대 마감(기다리기 직전에 다시 잰다).
- `PracticeRecords`: 실패는 `DataAccessException`(서비스가 503 · `recorded:false` 로 바꾼다). **그 밖의 예외는 그대로 올라가 500** 이다(`PracticeOneAtATimeTest` 가 그 길로 자리가 풀리는지 본다). `recordSubmission` 이 넣기 + "그 문제의 최근 50개 밖" 지우기를 한 트랜잭션으로.

### 길과 응답(봉투 `Envelope` — `{"success":true,"data":…}` / `{"success":false,"error":{"code","detail"?}}`)

모든 응답(오류 포함)에 `Cache-Control: no-store`. 주인 판정은 `OwnerJudge.judge(requestId, request).owner`.

| 길 | 성공의 `data` |
|---|---|
| `GET /problems?topic=` | `{topic, content_sha, problems:[{path, title, language, kind, time_limit_seconds}]}` — 경로 순 |
| `GET /problem?path=` | `{path, content_sha, title, language, kind, time_limit_seconds, problem_md, starter:[{path, content}], tests:[{path, content}]}` — `tests` 칸은 **주인일 때만 있다**(방문자에게는 칸 자체가 없다). `path` 는 `starter/` · `tests/` 안의 상대 경로 |
| `GET /solution?path=` | `{path, content_sha, files:[{path, content}]}`(`solution/` 안의 상대 경로) |
| `POST /submissions` 몸 `{path, files:[{path, content}]}` | `{submission_id, problem_path, content_sha, status, reason, tests:[{name, outcome, message, duration_seconds}], output, output_truncated, overwritten_paths, rejected_paths, duration_ms, runtime, submitted_at, recorded}` — 제출한 파일은 되돌려 싣지 않는다. `recorded:false` 면 `submission_id: null` |
| `GET /submissions?path=` | `{problem_path, submissions:[{submission_id, submitted_at, status, passed_count, total_count, duration_ms}]}` — 정확히 이 여섯 칸 |
| `GET /submissions/{id}` | 제출의 응답과 같은 칸(+ `recorded: true`) + `files:[{path, content}]` |

- `submitted_at` = 제출을 받은 때의 시계(`Instant.toString()` — 예 `2026-12-02T03:00:00Z`). `duration_ms` = judge 의 `duration_seconds × 1000` 반올림. `passed_count` = outcome 이 `passed` 인 수 · `total_count` = 테스트 수. `message` 는 러너의 글 그대로(없으면 null).
- `status` 의 글자 = 러너의 것(`passed` · `failed` · `incomplete` · `timeout` · `memory_exceeded` · `rejected`). `rejected` 의 `rejected_paths` 는 러너 422 몸의 것.

### 오류의 표

| HTTP | `code` | 언제 |
|---|---|---|
| 403 | `owner_only` | 주인의 길에서 주인이 아님 — 몸 · 경로 · 번호를 보기 전(같은 몸) |
| 400 | `invalid_body` | 제출의 몸이 비었거나 JSON 이 아님 |
| 413 | `body_too_large` | 제출의 몸 > 4 MiB(4,194,304바이트) — 문제를 읽기 전 |
| 422 | `invalid_submission` | 몸이 객체가 아님 · 모르는 칸(`tests` · `expected_tests` · `mode` · `language` · `time_limit_seconds` 포함) · `files` 가 없거나 배열이 아님 · 파일의 칸이 `{path, content}`(둘 다 글자)가 아님 · 파일 검사(아래) |
| 422 | `invalid_path` | 문제 경로 · 주제의 꼴(아래) — 글 저장소를 읽기 전 · 경로 칸이 없음 |
| 404 | `problem_not_found` | 그 판에 없음 · 숨긴 주제 · 방문자에게 꼴이 틀린 문제 |
| 422 | `problem_invalid` | 주인에게 꼴이 틀린 문제(`detail` = 까닭 — 비지 않은 글) · 모범 답안 없는 문제의 제출 |
| 422 | `language_not_supported` | `language` 가 `python` 이 아닌 문제의 제출 |
| 409 | `no_submission` | 그 문제에 제출이 없는데 모범 답안을 요청 |
| 422 | `invalid_submission_id` | `{id}` 가 UUID 의 꼴이 아님(주인에게만 — 400 도 테스트는 받는다) |
| 404 | `submission_not_found` | 없는 번호 |
| 503 | `content_unavailable` | 글 저장소의 장애(IllegalStateException) · 꼴이 틀린 판 |
| 503 | `storage_unavailable` | 기록의 장애(목록 · 한 건 · 모범 답안의 "제출이 있나") |
| 503 · 429 · 429 · 504 | `runner_unavailable` · `runner_busy` · `runner_limit_reached` · `runner_timeout` | 러너가 판정을 내지 못함(아래) · **backend 의 한 번에 하나**도 `runner_busy` |
| 502 | `problem_broken` | baseline 이 판정을 냈고 `passed` 가 아님 |

차례(제출): 주인 → 몸의 크기(413) → JSON(400) → 몸의 칸(422 `invalid_submission`) → 경로(422 `invalid_path`) → 숨김 · 문제 읽기(404 · 422 · 503) → 언어(422) → 모범 답안 있음(422) → 제출 파일 검사(422) → 한 번에 하나(429) → baseline → judge → 기록.

### 경로의 규칙

- 조각 = `[A-Za-z0-9._-]+` 이고 `.` 으로 시작하지 않는다(`-` 로 시작하는 조각은 **맞는 꼴** — git 에는 `--` 뒤 · `--literal-pathspecs` 로 넘긴다).
- 문제 경로: 조각 셋 이상 · 400자 이하 · `practice` 조각이 **정확히 하나**이고 끝에서 둘째 · 마지막 조각 `^[0-9]{2}-[a-z0-9-]+$`. 첫 조각이 `docs` · `templates`(`PathGuard.HIDDEN_TOP_LEVEL`)면 404.
- 주제: 조각 하나 이상 · 400자 이하 · `practice` 조각 없음. 숨긴 주제의 목록은 빈 목록(200 — 없는 주제와 같다). 목록은 `<topic>/practice` 하나만 `listTree` 한다.

### 문제의 꼴(§10 — 하나라도 어기면 틀린 꼴)

- 항목이 `FILE` 만(링크 · 서브모듈 없음) · 파일 200개 이하(문제 폴더 전체) · 하나 262,144바이트 이하 · 합 2,097,152바이트 이하 — `TreeEntry.size` 로 보고 읽기 전에.
- 모든 경로 조각이 위의 조각 규칙.
- 맨 위에는 `problem.md` · `practice.json` · `starter/…` · `tests/…` · `solution/…` 만. 필수: `problem.md` · `practice.json` · `starter/` 파일 하나 이상 · `tests/` 파일 하나 이상.
- `tests/` 안의 경로가 `starter/` · `solution/` 안의 경로와 **겹치지 않는다**: 같음 · 한쪽이 다른 쪽의 폴더 · **대소문자만 다름** 모두 겹침. 한 무리 안의 대소문자만 다른 두 경로도 틀림.
- `solution/` 에 파일이 있으면 `starter/` 의 모든 경로를 가진다(더 가질 수 있다). `kind: design` 이면 `solution/` 필수.
- 모든 파일이 엄격한 UTF-8.
- `practice.json`: JSON 객체 · 칸은 `language` · `kind` · `title` · `time_limit_seconds` 만 · **같은 칸 두 번은 틀림** · `language` ∈ {python, javascript, typescript, java, kotlin, go, rust}(대소문자 그대로) · `kind` ∈ {code, design} · `title` 은 글자 1~80자(코드 포인트) · 제어 문자(탭 · 줄바꿈 · NUL) 없음 · `time_limit_seconds` 는 정수(`10.5` · `"10"` 틀림) **1~45**(없으면 60 → 틀림).
- 목록에서 뺄 때 로그 한 줄에 **문제 경로**와 까닭(권하는 꼴 `practice problem skipped path=<경로> reason=<낱말>`).

### 제출 파일의 검사(422 `invalid_submission` · 러너 §14 와 같은 수)

경로: 비지 않음 · 조각 규칙 · 깊이 32 이하 · 같은 경로 둘 · 파일이면서 폴더 · 대소문자만 다름(제출 안에서, 그리고 테스트와 같은 경로가 아닌 제출 경로와 테스트 경로 사이) — 테스트와 **같은 경로**는 겹침이 아니라 러너의 덮어쓰기(그대로 보낸다). 수: 제출 + `tests/` ≤ 200. 크기: 하나 ≤ 262,144바이트(**UTF-8 바이트**) · 제출 + `tests/` 합 ≤ 2,097,152. 빈 목록 · 빈 파일은 받는다.

### baseline · judge · 마감

- 열쇠 = (문제 경로 · 판 · `RUNNER_BASELINE_EPOCH`). 없으면 baseline(`files` = `solution/` · `tests` = `tests/` · `expected_tests` **칸 없음**) → `passed` 면 테스트 이름을 저장(`saveBaseline`) → judge(`files` = 제출 · `tests` = `tests/` · `expected_tests` = 그 이름들).
- baseline 이 `Verdict` 이고 `passed` 아님 → 502 `problem_broken` · 저장 안 함 · judge 안 부름 · 로그 한 줄에 **문제 경로와 러너의 상태 글자**(`failed` · `incomplete` · `timeout` · `memory_exceeded` · `rejected`).
- `findBaseline` · `saveBaseline` 의 `DataAccessException` 은 삼킨다(없는 것으로 보고 baseline 을 돌린다 · 저장 못 해도 judge).
- 마감 = 받은 때 + `time_limit_seconds` + **45초** — baseline · judge 가 **같은 `deadline`** 을 받는다. baseline 뒤 남은 시간 < `time_limit_seconds + 10초`(러너의 벽시계 상한)면 judge 를 부르지 않고 504(같으면 부른다).
- 한 번에 하나: 서비스 하나에 자리 하나(`tryAcquire` — 기다리지 않음). 문제 읽기 · 파일 검사 뒤, baseline 앞에서 잡고 `finally` 로 푼다. 읽기 길은 자리를 쓰지 않는다.

### 러너를 부르는 꼴과 답의 표

요청: `POST <RUNNER_URL>/runs` · `Content-Type: application/json` · `X-Runner-Secret` · `X-Request-Id: <그 요청의 추적 ID>` · `X-Caller-Service: backend` · 바이트 배열 몸(`Content-Length`) · HTTP/1.1 · 리다이렉트 안 따름 · 재시도 없음 · 몸 `{mode:"baseline"|"judge", language, time_limit_seconds, files:[{path, content_base64}], tests:[…], expected_tests?}`(표준 base64 · 차례 그대로).

| 러너의 답 | 결과 |
|---|---|
| 200 · 몸이 객체 · `status` ∈ passed/failed/incomplete/timeout/memory_exceeded · `tests` 가 배열이고 항목마다 `name` · `outcome` 글자 | `Verdict` |
| 422 · `status: "rejected"` | `Verdict(REJECTED, rejectedPaths = rejected_paths, tests = [])` |
| 429 · `busy` / `limit_reached` | `Refused(BUSY)` / `Refused(LIMIT_REACHED)` |
| 기다리다 마감 · 마감이 이미 지남(부르지 않음) | `Refused(TIMEOUT)` |
| 그 밖 전부 — 503 · 500 · 401 · 400 · 413 · 418 · 422 `invalid_input` · 429 의 모르는 몸 · JSON 아님 · 빈 몸 · 배열 · 모르는 상태 · 200 의 `rejected` · `runner_error` · `busy` · `tests` 없음/배열 아님/`name` 없음 · 연결 실패 · 리다이렉트 · 설정 없음(부르지 않음) | `Refused(UNAVAILABLE)` |

`Refused` → HTTP: UNAVAILABLE 503 `runner_unavailable` · BUSY 429 `runner_busy` · LIMIT_REACHED 429 `runner_limit_reached` · TIMEOUT 504 `runner_timeout`.

### 표(엔진 테스트가 보는 것)

- `practice_submission`: 적어도 `submission_id`(UUID PK) · `problem_path` · `content_sha` · `status` · `reason` · `tests`(jsonb) · `output` · `output_truncated` · `overwritten_paths`(jsonb) · `files`(jsonb) · `duration_ms` · `runtime` · `submitted_at` — 그리고 `rejected_paths` 를 어딘가에 남겨 `findSubmission` 이 원래의 `PracticeSubmission` 과 **같은 값**을 돌려준다(명세의 칸 목록에 없어 더한 것 — 권하는 이름 `rejected_paths jsonb`).
- `practice_baseline`: 적어도 `problem_path` · `content_sha` · `expected_tests`(jsonb) · `created_at` + epoch 칸(권하는 이름 `baseline_epoch`) — 열쇠 셋. 같은 열쇠를 다시 저장해도 실패하지 않는다.
- 같은 시각의 두 줄의 차례는 테스트가 보지 않는다.

## 명세가 모호했던 곳과 이 테스트의 해석

1. **실제 문제 둘의 `time_limit_seconds` 가 60 · 120** 이라 §19("45초까지만 받는다")대로면 둘 다 실습으로 뜨지 않는다 — 테스트는 명세대로 "사본 그대로는 `problem_invalid`"를 보고, 45초로 고친 사본으로 나머지를 본다. P3-4(끝에서 끝) 전에 글 저장소의 두 문제를 45초 이하로 고치거나 명세를 바꿔야 한다. `time_limit_seconds` 가 없으면 기본 60 이라 **없는 문제도 틀린 꼴**이 된다.
2. 항목 5의 "몸에 넣어도 러너에 간 요청은 글 저장소의 것"과 "모르는 칸은 422"가 함께 걸리면 422 가 먼저다 — 테스트는 422 + 러너 0회를 보고, 글 저장소의 것이 간다는 것은 정상 제출의 몸으로 본다.
3. "judge 에 필요한 시간" = `time_limit_seconds + 10초`(러너의 준비 여유 §14). "모자라면" = 미만.
4. 러너의 422 `invalid_input` · 401 · 413 은 backend 의 잘못이지만 명세의 코드에 없어 503 `runner_unavailable` 로 본다(기록 0줄).
5. 숨긴 주제의 **목록**은 404 가 아니라 빈 목록(없는 주제와 같은 답)으로 본다. 주제에 `practice` 조각이 있으면 422.
6. 틀린 번호의 꼴은 422 `invalid_submission_id`(명세의 "400/422" 가운데) — 테스트는 400 · 422 둘 다 받는다.
7. 기록에 실패하면 `submission_id` 는 null(가리킬 줄이 없다).
8. `rejected_paths` 를 기록에 남긴다(§19 의 칸 목록 밖 — 한 건 조회가 거절된 파일을 보여야 해서).
9. baseline 기록의 장애는 채점을 막지 않는다(명세에 없음 — "기록에 실패해도 결과를 답한다"의 연장).

## 이 테스트를 쓴 쪽이 확인한 것 (2026-12-02)

- 뼈대: 단위 692개 — 통과 605 · 건너뜀 1(기존 `QuizSplitterTest`) · **실패 86 = 새 테스트 전부** · 기존 테스트 실패 0. (이 실행 뒤 `PracticeWiringTest` 의 둘을 하나로 합쳤다 — 층 검사는 뼈대의 생성자로 초록이 되어 앱 연결 검사와 한 테스트로 묶었다. 합친 테스트의 앞부분인 앱 연결 검사가 뼈대에서 실패하는 것은 이 실행에서 보았다 · 합친 뒤 뼈대로 다시 돌리지는 않았다.) 엔진: 새 9개 가운데 8개 실패 — `지금의 표는 그대로다` 하나는 **기존 표가 그대로인지**를 지키는 테스트라 뼈대에서도 초록이 맞다 · 기존 엔진 40개 통과.
- 테스트 쪽이 따로 가진 구현(이 저장소에 없다): 단위 691개 — 통과 690 · 건너뜀 1 · 실패 0 / 엔진 49개 전부 통과.
- 그 구현을 한 줄씩 고장 낸 35가지를 모두 이 테스트가 잡았다(주인 판정을 늦춤 · 방문자에게 `tests` · baseline 매번 · 깨진 baseline 저장 · epoch 무시 · 바쁨을 판정으로 · 모르는 상태를 통과로 · 경로 규칙 다섯 · 숨긴 주제 · 링크 따라감 · 줄 단위 읽기 · 한 번에 하나 없앰 · 예외에 자리 안 풂 · 마감 30초 · judge 시간 검사 없앰 · no-store 빠짐 · 방문자에게 422 · 시간 상한 300 · 겹침 검사 없앰 · 모범 답안 불완전 허용 · UTF-8 검사 없앰 · JSON 모르는 칸/중복 칸 허용 · 리다이렉트 따름 · 호출자 머리글 빠짐 · 크기를 글자 수로 · 움직이는 HEAD 로 읽기 · 51개 보존 · 트랜잭션 밖의 지우기 · 모범 답안을 제출 없이).

## 확인하지 않은 것

- nginx 의 실습 제출 길 4MB(§19 설정) — 이 저장소 밖(테스트 없음).
- `.env.example` · compose · README 의 `RUNNER_URL` · `RUNNER_SECRET` · `RUNNER_BASELINE_EPOCH` 의 글(테스트 없음).
- 앱이 뜰 때 DB 가 없어 표가 아직 없을 때 `PracticeStore` 의 첫 쓰기 — `ProgressStore` 는 첫 사용에 표를 만들지만 `PracticeStore` 가 그 길을 타는지는 보지 않았다(구현이 정한다 — 권함: `PracticeStore` 도 처음 닿을 때 `ProgressStore` 의 표 만들기를 거치게).
- 러너의 출력에 NUL 이 있을 때(PostgreSQL `TEXT` 는 NUL 을 받지 않는다 — 기록 실패 → `recorded:false` 가 될 것).
- git 호출의 5초 기한(실습용 읽기) — 기존 `GitRepositoryTimeoutTest` 꼴의 테스트를 더하지 않았다.
