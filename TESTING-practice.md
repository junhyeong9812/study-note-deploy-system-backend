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
| `api/PracticeProblemShapeTest` | 9 | §10 전부 · §19 "문제의 꼴" · §20 지적 7 — 틀린 꼴 47가지 + 링크 · 서브모듈(아래 표) → 주인 422 · 방문자 404 · 제출 422 · 목록에서 빠지고 맞는 문제는 그대로 · **빠진 것마다 로그에 그 경로** · 폴더 이름의 규칙 · `practice/` 바로 아래 파일 · 경계 안의 값(1초 · 45초 · 80자 · 256KB · 200개 · 모범 답안 없는 code · 모범 답안이 더 가짐 · design + 모범 답안 · 빈 파일 · JSON 의 공백)은 맞는 꼴 · 모범 답안 없는 문제의 제출 422 `problem_invalid` · 설정 `RUNNER_LANGUAGES` 에 없는 언어의 문제는 목록에 보이되 제출 422 `language_not_supported`(시험대는 설정이 없어 `python` 하나 — 예는 온전한 `go` 문제) · 받아들이는 언어는 모두 테스트 파일의 규칙을 갖는다(목록에만 더하고 규칙을 빠뜨리면 빨강 — 12-24 더함) |
| `api/PracticeSubmissionTest` | 21 | §19 제출 1~5 · §20 지적 9 · 10 · 11 — 첫 제출 = baseline(몸 = `solution/` + `tests/` · `expected_tests` 칸 없음) + judge(몸 = 제출 + `tests/` + baseline 의 이름) · 몸의 `tests` · `expected_tests` · `mode` · `language` · `time_limit_seconds` · 모르는 칸(파일의 칸 포함) → 422 `invalid_submission` 이고 러너 0회 · 테스트와 같은 경로의 제출은 빼고 보내고 덮인 경로로 실음(12-02 §21 로 고침 — 원래는 "그대로 보냄") · 제출 파일 검사(수 · 바이트 크기 · 경로 · 깊이 · 겹침 · 대소문자) + 경계 안 · 몸 4MB 초과 413(문제 읽기 전) · 둘째 = judge 뿐 · 판이 바뀌면 다시 · epoch 가 바뀌면 다시 · baseline 판정이 `passed` 아님(다섯) → 502 `problem_broken` · 저장 안 함 · judge 안 부름 · 로그에 러너의 상태 · 다음 제출이 다시 baseline · baseline 의 닿지 못함/바쁨/상한/오류 → judge 와 같은 답 · baseline 기록의 장애에도 채점 · 판정 여섯 → 200 + 기록 한 줄 · 판정 없음 15가지 → 기록 0줄 + 503/429 · 설정 없음 → 부르지 않음 · 응답 = 기록 한 줄(칸 전부) · 내용 · 비밀값이 로그에 없음 · 기록 실패 → `recorded:false` · 목록(그 문제만 · 최근 것부터 · 파일 내용 없이 · 통과/전체 수) · 한 건(전부) · 없는 번호 404 · 기록 장애 503 · 추적 ID 를 러너에 |
| `api/PracticeOneAtATimeTest` | 8 | §20 지적 8 · 13 · 14 · 15 — 도는 중의 둘째 제출(같은 문제 · 다른 문제) → 기다리지 않고 429 `runner_busy` · 러너에 가지 않음 · 읽기 길은 열림 · 끝나면 다시 받음 · 예외(500)로 끝나도 · 판정 없이 끝나도 풀림 · 기다리다 포기 → 504 · 기록 0 · **마감 = `time_limit_seconds + 45초` 하나를 baseline · judge 가 같이 받음** · baseline 뒤 남은 시간 < `time_limit + 10초` → judge 를 부르지 않고 504(baseline 은 남음 — 다음 제출은 judge 뿐) · 딱 남으면 부름 · 클라이언트는 기다리기 직전에 남은 시간을 다시 잰다 |
| `infra/PracticeRunnerClientTest` | 12 | §14 P1 의 계약 · §19 "러너를 부르는 꼴" — `POST /runs` · `X-Runner-Secret` · `X-Request-Id` · `X-Caller-Service: backend` · `Content-Length`(chunked 아님) · 표준 base64(CR · 탭 · NUL · 한글 · 빈 파일) · baseline 에 `expected_tests` 칸 없음 · 답의 표(200 다섯 · 422 `rejected` → 판정 / 429 `busy` · `limit_reached` / 그 밖 18가지 → 못 씀) · 연결 실패 · 설정 없음 → 부르지 않음 · 리다이렉트 안 따름 · 다시 안 보냄 · 마감에서 끊음 · 지난 마감은 부르지 않음 |
| `infra/PracticeSourceRealGitTest` | 11 | §19 "실습용 읽기" · §20 지적 4 · 5 — **실제 git**: 전체 커밋 SHA · 폴더 기준 상대 경로 · 크기 · 없는 폴더/파일 경로/앞부분만 같은 폴더 → 빈 목록 · 판 · 객체 ID 는 40자 16진만(`HEAD:docs/plan.md` 등 → IllegalArgumentException) · **바이트 그대로**(CRLF · 끝 개행 없음 · 탭 · 한글 · 빈 파일 · 외톨이 CR — 응답 글과 러너에 간 바이트) · 심볼릭 링크(숨김 글을 가리킴) · 서브모듈 → 틀린 꼴 · 상한(256KB 경계 · 201개 · 2MB) · HEAD 가 움직여도 한 판 · `--all/…` · `cs/-c/…` 가 옵션으로 읽히지 않음 · 숨긴 주제 · 파일인 경로 → 404 · 실제 문제 둘(45초로 고친 사본)이 바이트 그대로 baseline 에 |
| `engine/PracticeStoreEngineTest` | 9 | §19 "기록의 표" · §20 지적 8 · 10 — `@Tag("engine")`(실제 PostgreSQL): 표가 `ProgressStore` 의 표 만들기로 생기고 두 번 만들어도 줄이 남음 · 칸 이름과 jsonb · 지금의 표(`study_visitor` · `quiz_attempt` · `quiz_grade`)의 칸이 그대로 · baseline 의 열쇠 셋 · 같은 열쇠 다시 저장 · jsonb 왕복(CRLF · 한글 · 따옴표 · 제어 문자 · 빈 글) · 목록(그 문제만 · 최근 것부터 · 통과/전체 수) · **50개 보존**(51번째에 가장 오래된 것 · 다른 문제는 그대로) · **넣기와 지우기가 한 트랜잭션**(넣기가 실패하면 지운 것도 되돌림) · DB 에 닿지 못하면 DataAccessException |
| `PracticeWiringTest` | 1 | §19 — 실제 앱(Spring)에 실습 경로가 붙어 있음(403 · 422 · no-store) · 같은 테스트 안에서 층의 방향(컨트롤러는 기록 · DB 연결을 받지 않고 서비스를 받음 · 서비스는 DB 연결을 받지 않음 — 퀴즈의 `QuizStructureTest` 와 같은 규칙) |

### §21(P3-3 리뷰 1차의 "지금 고친다")의 테스트 — 12-02 더함(구현을 보지 않은 테스트 워커)

| 클래스 | 수 | 지키는 줄(§21) |
|---|---|---|
| `api/PracticeNulRecordTest` | 1 | "NUL 이 든 결과는 기록되지 않는다" — 러너의 `output` · 테스트의 `name` · `message` · 제출 파일의 내용에 NUL → `recorded: true` · 번호 · 기록 · 응답 · 다시 읽기에서 NUL 자리가 U+FFFD · 러너에는 낸 바이트 그대로 |
| `engine/PracticeNulEngineTest` | 1 | 같은 줄 — `@Tag("engine")` 실제 PostgreSQL: 컨트롤러 · 서비스 · 실제 `PracticeStore` 로 내고 저장소 · 길로 다시 읽음 |
| `api/PracticeTestPathSubmissionTest` | 2 | "테스트와 같은 경로의 제출 파일" — `tests/` 와 같은 경로의 제출 파일은 러너에 가지 않음 · 다른 파일은 그대로 · `overwritten_paths`(응답 · 기록 · 다시 읽기) = 뺀 경로 ∪ 러너의 것, 겹치지 않게 · 경로 순 · 모두 덮이는 제출도 받음 |
| `api/PracticeSubmissionTest` 의 `테스트와 같은 경로의 제출 파일은 러너에 보내지 않고 덮인 경로로 싣는다` | (1 — 고침) | 같은 줄 — 원래의 "그대로 보낸다"를 §21 로 고쳤다 |
| `api/PracticeRunnerAnswerTest` | 6 | "러너의 답을 더 의심한다" — 같은 칸 두 번(status 둘 · tests 둘) · `passed` 인데 tests 빈 배열 · 한 테스트 failed · 같은 이름 두 번 · judge 의 이름 집합이 기대 목록과 다름(빠짐 · 남음) → 503 `runner_unavailable` · 기록 0줄 / baseline 의 `passed` 가 빈 배열 · failed 섞임 · 같은 이름 → 503 · 저장 안 함 · judge 안 부름 / 대조군: 차례만 다른 같은 집합은 판정 · "러너의 응답 몸에 상한" 3MiB → 503(대조군 1MiB 의 출력은 판정) · "러너를 부르다 나는 예외" `ht!tp://x` · 공백 든 주소 · `runner:8080` → 503(500 아님 · 클라이언트를 만들 때 예외 없음) |
| `api/PracticeDeadlineStartTest` | 1 | "마감의 시작은 받은 때" — 요청의 몸을 처음 읽는 순간 주입한 시계를 20초 민다(MockMvc 필터) → baseline · judge 의 마감 = 몸을 읽기 전의 시각 + 10 + 45초 |
| `infra/PracticeSourceReadFailureTest` | 4 | "실습용 읽기의 실패를 드러낸다" — 실제 git: 없는 객체 ID · 없는 판 → IllegalStateException(빈 것이 아님) · 트리 항목의 객체를 못 읽으면 길은 503 `content_unavailable` / 가짜 git: 일부를 쓰고 exit 128 → IllegalStateException · git 은 끝났는데 출력을 쥔 자식이 남음 → 10초 안에 IllegalStateException |
| `api/PracticeProblemShapeReviewTest` | 2 | "문제의 꼴" — python 인데 `tests/` 에 `test_*.py` 없음(다른 이름 · `.txt`) · `practice.json` 뒤의 둘째 객체 · 낱말 → 주인 422 · 방문자 404 · 제출 422 · 목록에서 빠짐 / 대조군: kotlin 은 `test_*.py` 없어도 맞음 · python 에 `test_*.py` 하나 · 값 뒤의 공백 · 줄바꿈은 맞음 |
| `api/PracticeRunnerLogTest` | 2 | "로그" — baseline 실패 · judge 판정 · 러너 503 · 422 `invalid_input` 의 `reason` · 테스트 `message` 의 표지 글자가 로그에 없음(baseline 실패의 로그에 경로 · 상태 낱말은 있음) |
| `PracticeNoStoreWiringTest` | 1 | "no-store 의 빈 곳" — 실제 앱: `PUT /api/practice/submissions` · `DELETE /api/practice/problem` → 405 · `GET /api/practice/nothing` · `GET /api/practice/submissions/a/b` → 404, 모두 `Cache-Control: no-store` |
| `engine/PracticeNginxConfigTest` | 2 | "nginx 의 4MB 를 비켜 가는 길" · "nginx 가 내는 413 에도 no-store" · §19 "실습 제출 길에만 몸 4MB" — `deploy/nginx/nginx.conf` 를 글자로: `location ^~ /api/practice/submissions` 안에 `client_max_body_size 4m` · `add_header Cache-Control "no-store" always` · `proxy_pass` · `location =` 은 없음 / 그 location 이 server 의 `X-Deploy-Slot` · `X-Request-Id` 를 다시 적음(아래 "정한 것") · `@Tag("engine")`(아래) |

### P7-3(명세 §26 · §27 · §28 의 backend 줄 — 다른 언어)의 테스트 — 12-04 더함(구현을 보지 않은 테스트 워커)

| 클래스 | 수 | 지키는 줄 |
|---|---|---|
| `api/PracticeLanguagesTest` | 7(그 뒤에 더한 것은 아래 절) | §26 "받는 언어를 집합으로 — 설정" · §28 설정 — `RUNNER_LANGUAGES` 에 든 언어의 문제는 받고 러너에 간 `language` 는 문제의 언어 그대로(baseline · judge) · 조각의 앞뒤 공백을 뗌 · 목록에 없는 언어의 문제는 목록 · 문제 읽기에 보이되 제출 422 `language_not_supported`(러너 0회) · 비었거나 공백뿐이면 `python` 하나 · `python` 을 빼면 python 문제도 422 · 설정을 주지 않은 서비스는 `python` 하나 · 러너가 켜지 않아 422 `bad_language` 면 503 `runner_unavailable`(기록 · baseline 저장 없음) |
| `api/PracticeNodeTestFileTest` | 2 | §26 "언어마다 '테스트 파일이 있는가'" — `javascript` 는 `tests/` 아래 어느 깊이든 `*.test.{js,mjs,cjs}` · `typescript` 는 `*.test.{ts,mts,cts}` 하나면 맞는 꼴 / 없으면(도우미만 · `test_*.py` · `*.spec.*` · 다른 언어의 테스트 · `*.test.json`) 주인 422 `problem_invalid` + 까닭 · 방문자 404 · 제출 422 · 목록에서 빠지고 로그에 그 경로 |
| `api/PracticeRunnerReasonTest` | 5 | §27 지적 5 — judge 의 `incomplete` 까닭(`build_failed` · `tool_failed` · 모르는 값 · 한글과 공백)이 응답 · 기록 · 다시 읽기에 글자 그대로 · 러너의 실제 답(`runner-answers/*.json`)의 출력(컴파일러의 글)이 남음 · baseline 의 `build_failed` 는 502 `problem_broken` + 까닭의 낱말이 든 WARN(judge 안 부름 · 저장 안 함) |
| `api/PracticeRunnerReasonTest` 의 `javascript 문제의 baseline 이 rejected 면 거절된 경로들이 WARN 한 줄에 실리고 많으면 10개와 남은 수다` | (1 — 더함 · 12-04 리뷰의 반영) | baseline 이 422 `rejected` 면 502 `problem_broken` 의 몸은 그대로(경로 없음)이고, 깨졌다는 WARN 한 줄 끝에 ` rejected_paths=<경로>,…`(러너가 준 차례 · 처음 10개 · 넘으면 ` more=<남은 수>` — 500개 → 10개와 `more=490` · 줄 2,000자 아래) · 줄바꿈 · CR · NUL · 유니코드의 줄 구분 U+2028 · 문단 구분 U+2029 가 든 거짓 경로도 그 한 줄 안(어느 로그 줄에도 그 글자가 날것으로 없다 — 다른 줄을 지어내지 못한다 · U+2028 · U+2029 는 12-04 재점검의 반영) · 러너의 자유로운 글 `reason` 은 싣지 않는다 |

### P7-2b(Java · Kotlin 의 문제 검사 규칙)의 테스트 — 12-05 더함(구현을 보지 않은 테스트 워커)

러너의 계약: 러너 저장소 `README.md` · `TESTING.md` 의 "Java · Kotlin (P7-2b)" — 고정 명령(`javac` / `kotlinc` 로 `*.java` / `*.kt` 를 컴파일 → JUnit 런처가 컴파일한 클래스를 훑어 Jupiter 테스트를 돌림) · 런처가 테스트 클래스로 줍는 이름의 무늬.

| 클래스 | 수 | 지키는 줄 |
|---|---|---|
| `api/PracticeJvmTestFileTest` | 3 | "테스트 파일이 있는가" — `java` 는 `tests/` 아래 어느 깊이든 마지막 조각이 `.java` 이고 확장자를 뗀 이름이 `Test` 로 시작하거나 `Test` · `Tests` 로 끝나는 파일(`MathUtilTest.java` · `TestMathUtil.java` · `MathUtilTests.java` · `Test.java` · `mathutil/deep/MathUtilTest.java`) 하나면 맞는 꼴 · `kotlin` 은 같은 무늬의 `.kt` / 없으면(도우미만 · 다른 쪽 JVM 확장자 · `test_*.py` · `*.test.mjs` · 대소문자가 다른 이웃 `Contest.java` · `testUtil.java` · `MyTester.java` · `TESTS.java` · `Latest.kt` · `mathutiltest.kt` · 소스가 아님 `MathUtilTest.txt` · `MathUtilTest.kts` · 무늬의 이름이 폴더일 뿐 `MathUtilTest/Helper.java`) 주인 422 `problem_invalid` + 까닭 · 방문자 404 · 제출 422(러너 0회) · 목록에서 빠지고 로그에 그 경로 / 그대로인 것: python · javascript 문제의 `tests/` 에 JVM 의 테스트 파일만 있으면 지금처럼 틀린 꼴 |
| `api/PracticeLanguagesTest` 의 `RUNNER_LANGUAGES 에 java kotlin 이 들면 …` | (1 — 더함) | `RUNNER_LANGUAGES=python,java,kotlin` 에서 맞는 꼴의 java · kotlin 문제의 제출은 200 · 러너에 간 `language` 는 문제의 언어 그대로(baseline · judge) · baseline 의 `tests` 는 `tests/` · `files` 는 `solution/` · `time_limit_seconds` 는 문제의 값 그대로 / javascript · typescript 는 그대로 422 · `python,java` 에서 kotlin 은 422 `language_not_supported`(받는 언어의 집합이 날것 값이라 지금도 초록 — 테스트 파일의 규칙이 들어온 뒤에도 맞는 JVM 문제가 받아지는지를 지킨다) |
| `api/PracticeProblemShapeTest` 의 `68-other-language` · `solution 이 없는 문제와 python 이 아닌 문제는 …` | (2 — 고침) | "규칙이 없는 다른 언어"의 예를 `kotlin` 에서 아직 받지 않는 언어로(그 문제의 `tests/` 에는 `test_sum.py` 뿐이라 kotlin 이면 이제 틀린 꼴이다) — 뜻은 그대로. 그때는 `go`, 12-23(P7-5a)에는 `rust` 였고, 12-24(P7-5b)에 규칙이 없는 언어가 없어져 앞의 것은 지웠고 뒤의 것은 켜지 않은 `go` 의 온전한 문제로 본다 |

자료: `PracticeFixtures.javaProblem()` · `kotlinProblem()`(`tests/MathUtilTest.java` · `.kt` — `time_limit_seconds` 20 · 40).

backend 가 보지 않는 것(JavaScript · TypeScript 와 같은 수준 — 지금 backend 는 Node 의 거절 이름도 미리 보지 않는다): `starter/` · `solution/` 의 러너가 거절하는 이름(`module-info.java` · `junit-platform.properties` · `META-INF` · 테스트 무늬의 소스)은 backend 의 꼴 검사에 넣지 않는다 — 글 저장소의 검사기가 병합 전에 잡고, 그래도 들어오면 baseline 이 러너의 422 `rejected` → 502 `problem_broken` 과 거절된 경로의 WARN(`PracticeRunnerReasonTest` 의 길 그대로 · 언어와 상관없다).

### P7-5a(Go 의 문제 검사 규칙)의 테스트 — 12-23 더함

설계: `docs/cross-cutting/plans/2026-11-27/design-practice-lab/p7-5b-go-rest-design.md` 5절의 B1 ~ B4. 러너의 계약: 러너 저장소 `internal/language/go.go`(`go test` 가 줍는 `*_test.go` · 모듈 설정은 문제의 `tests/go.mod`).

| 클래스 | 수 | 지키는 줄 |
|---|---|---|
| `api/PracticeGoTestFileTest` | 3 | B1 — `go` 는 `tests/` 아래 어느 깊이든 `*_test.go` 하나면 맞는 꼴 / 없으면(`go.mod` 만 · `lru.go` · `LruTest.go` · `lru_Test.go` · `x_test.go.txt` · 이름이 폴더일 뿐 `x_test.go/helper.go` · `test_lru.py`) 주인 422 `problem_invalid` + 까닭 · 방문자 404 · 제출 422(러너 0회) · 목록에서 빠지고 로그에 그 경로 / 그대로인 것: python · java 문제의 `tests/` 에 `*_test.go` 만 있으면 틀린 꼴 |
| `api/PracticeLanguagesTest` 의 `RUNNER_LANGUAGES 에 go 가 들면 …` · `go 제출의 루트 go mod 는 …` | (2 — 더함) | B2 — `python,go` 에서 `language` · `time_limit_seconds` · `tests/go.mod` 가 그대로 러너에 간다(baseline · judge) · `go` 를 켜지 않으면 422 / B3 — 제출의 루트 `go.mod` 는 러너에 가지 않고 응답 · 기록의 `overwritten_paths` 에 실린다(이 둘은 테스트 파일의 규칙 줄이 없어도 초록인 회귀 시험이다 — 새 규칙을 지키는 것은 `PracticeGoTestFileTest` 의 틀린 꼴 시험). 문제와 같은 경로의 `*_test.go` 를 낸 제출은 언어와 무관한 기존 시험이 지킨다 — `api/PracticeTestPathSubmissionTest.kt:27` · `api/PracticeSubmissionTest.kt:91`(python 의 `test_sum.py` 로 본다) |
| `api/PracticeProblemShapeTest` 의 `68-other-language` · `solution 이 없는 문제와 python 이 아닌 문제는 …` | (2 — 고침) | B4 — "규칙이 없는 언어"의 예를 `rust` 로(12-24 에 없어짐 — 아래 P7-5b) |

자료: `PracticeFixtures.goProblem()`(`tests/go.mod` · `tests/mathutil_test.go` — `time_limit_seconds` 30).

backend 가 보지 않는 것: `tests/go.mod` 가 있는지, `go test` 가 건너뛰는 자리(`testdata/` · `_` 로 시작하는 이름)의 테스트인지, 러너가 거절하는 이름(`go.work` · `vendor/` · 하위 `go.mod`) — 글 저장소의 검사기가 병합 전에 잡는다. 그래도 들어왔을 때 baseline 이 502 `problem_broken` 으로 드러내는 것은 셋뿐이다: `solution/` 의 거절 이름 · `tests/go.mod` 없음 · 줍는 테스트가 하나도 없음. `tests/` 안의 하위 `go.mod` · `vendor/` · `testdata/` · `_` 로 시작하는 파일 때문에 테스트의 **일부**만 빠지는 문제는 루트에 정상 테스트가 하나라도 있으면 baseline 도 통과한다(빠진 테스트는 돌지 않고 `go test` 는 0 으로 끝난다) — 이것은 검사기만 막는다.

### P7-5b(Rust 의 문제 검사 규칙)의 테스트 — 12-24 더함(구현 워커가 쓴 최소한)

설계: `docs/cross-cutting/plans/2026-11-27/design-practice-lab/p7-5c-rust-design.md` 2.4 · 4.1.

| 클래스 | 수 | 지키는 줄 |
|---|---|---|
| `api/PracticeRustTestFileTest` | 2 | `rust` 는 `tests/` 아래 어느 깊이든 `*.rs` 하나면 맞는 꼴 / 없으면(`Cargo.toml` · `Cargo.lock` 만 · `lru.RS` · `lru.rs.txt` · 이름이 폴더일 뿐 `lru.rs/notes.txt` · `lru_test.go`) 주인 422 `problem_invalid` + 까닭 · 방문자 404 · 제출 422(러너 0회) · 목록에서 빠짐 |
| `api/PracticeProblemShapeTest` 의 `받아들이는 언어는 모두 테스트 파일의 규칙을 갖는다` | (1 — 더함) | "규칙이 없는 언어"가 없어져 `68-other-language` 를 지우고 대신 둔 시험 — 언어의 목록은 "모르는 언어"의 까닭에서 읽는다 |
| `api/PracticeLanguagesTest` 의 `RUNNER_LANGUAGES 에 rust 가 들면 …` · `rust 제출의 Cargo toml …` | (2 — 더함) | `python,rust` 에서 `language` 와 문제의 `tests/` 가 그대로 러너에 간다 · 켜지 않으면 422 / 문제에 있는 `Cargo.toml` · `Cargo.lock` · `tests/mathutil.rs` 는 러너에 가지 않고 `overwritten_paths` 에 실리며, 문제에 없는 `tests/mine.rs` 는 그대로 간다(러너가 거절한다). 이 둘은 테스트 파일의 규칙 줄이 없어도 초록인 회귀 시험이다 |
| `api/PracticeRustAnswerTest` | 4 | 러너의 답이 Rust 문제의 응답 · 기록 · 다시 읽기에 그대로 — 통과 · 실패 · `error` · `build_failed`(컴파일러의 글) · `timeout` · `memory_exceeded` / 422 `rejected` 와 거절된 경로 / 첫 제출이 저장하는 테스트 이름(한글 모듈 포함) / cargo 가 줍지 않는 자리에만 `.rs` 가 있는 문제는 보이되 제출은 502 `problem_broken` + WARN · 저장 0 |
| `api/PracticeRustDeadlineTest` | 2 | 기다리는 한도 = 상한 + 45초(상한 1 · 30 · 45) > 러너의 상한 + 10초 / 상한 45초의 첫 제출은 baseline 35초까지 이어 채점 · 36초면 504 이고 다음 제출이 채점 |
| `api/PracticeRustNeighborLanguagesTest` | 3 | 틀린 꼴이 목록에서 빠질 때의 로그 / 여섯 언어의 `tests/` 에 `.rs` 만 있으면 422 / Rust 를 켜든 끄든 여섯 언어의 응답과 러너에 간 몸이 같다 |

자료: `PracticeFixtures.rustProblem()`(`tests/Cargo.toml` · `tests/Cargo.lock` · `tests/tests/mathutil.rs` — `time_limit_seconds` 30).

backend 가 보지 않는 것: cargo 가 줍는 자리(`tests/tests/<이름>.rs` · `tests/tests/<이름>/main.rs`)인지, `tests/Cargo.toml` · `tests/Cargo.lock` 이 있는지, 러너가 거절하는 이름(루트의 `build.rs` · `rust-toolchain*` 등) — 글 저장소의 검사기가 병합 전에 잡는다. 줍는 테스트가 하나도 없거나 두 파일이 없거나 `solution/` 에 거절 이름이 있으면 baseline 이 502 `problem_broken` 으로 드러내지만, 더 깊은 자리의 파일만 조용히 빠지는 문제는 검사기만 막는다.

자료: `src/test/resources/practice/runner-answers/*.json` — 러너가 실제로 준 몸(Node 26 · 러너의 상한 그대로). `rust-*.json` 은 12-24 에 `runner-rust` 이미지로 받았다 — `rust-timeout` 은 상한 1초 · `rust-rejected` 는 422 의 몸.

자료: `src/test/resources/practice/real/**` — 글 저장소 실습 가지의 실제 문제 둘(`cs/algorithm/06-binary-search/practice/01-boundary-search` · `cs/data-structure/10-lru-cache/practice/01-lru-cache`)의 사본(바이트 그대로). 작은 문제들(맞는 꼴 · 틀린 꼴)은 `PracticeTestSupport.kt` 의 `PracticeFixtures` 가 만든다.

**그대로인 것(명세 §19 · 항목 11)**: 글 읽기 길(`/api/doc` · 트리 · 이력 · 채팅 · 퀴즈)의 실습 숨김은 지금 있는 테스트(`PracticeFolderRealGitTest` · `PracticePathTest` · `ChatPracticePathTest` · `QuizPracticeFolderTest` · `HiddenDocumentPathTest` …)가 전부 그대로 통과하는 것으로 본다 — 고치지 않았다.

## 정한 것 (명세가 정하지 않은 것 — 구현 워커는 이 절을 계약으로 읽는다)

### 패키지와 이름

| 자리 | 이름 | 꼴 |
|---|---|---|
| `practice/usecase/ports.kt` | `PracticeSourcePort` · `TreeEntry` · `TreeEntryKind` · `PracticeRunnerPort` · `RunRequest` · `RunFile` · `RunMode` · `RunResult`(`Verdict` · `Refused`) · `RunStatus` · `RunRefusal` · `TestOutcome` · `PracticeRecords` · `PracticeSubmission` · `PracticeSubmissionSummary` · `SubmittedFile` | **뼈대에 있는 그대로 — 바꾸지 않는다**(테스트가 이 꼴로 가짜를 만든다) |
| `practice/usecase/PracticeService.kt` | `PracticeService(source, runner, records, clock, requestLog, baselineEpoch = "1", runnerLanguages = "python")` — `runnerLanguages` 는 설정 `RUNNER_LANGUAGES` 의 날것 값(P7-3 — 시험대가 이름으로 찾는다) | 생성자만 고정. 메서드는 구현이 정한다 |
| `practice/api/PracticeController.kt` | `PracticeController(practiceService, requestLog, ownerJudge)` · `@RequestMapping("/api/practice")` | 생성자 고정 |
| `practice/infra/PracticeRunnerClient.kt` | `PracticeRunnerClient(runnerUrl, secret, objectMapper, clock = systemUTC, connectTimeout = 3s) : PracticeRunnerPort` · `val available` | 생성자 고정 |
| `practice/infra/PracticeStore.kt` | `PracticeStore(jdbc: JdbcTemplate) : PracticeRecords` · `companion KEEP_PER_PROBLEM = 50` | 생성자 고정. 표는 `ProgressStore.SCHEMA` 에 덧붙인다(엔진 테스트가 `ProgressStore(jdbc).createSchema()` 뒤에 `PracticeStore` 를 쓴다) |
| `practice/PracticeConfiguration.kt` | 빈 셋 — `RUNNER_URL` · `RUNNER_SECRET` · `RUNNER_BASELINE_EPOCH`(기본 `"1"`) · `RUNNER_LANGUAGES`(날것 그대로 — 비면 `python` 하나) | 뼈대에 있다(앱이 뜨게) |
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
| 422 | `language_not_supported` | `language` 가 설정 `RUNNER_LANGUAGES`(없거나 비면 `python` 하나)에 없는 문제의 제출 |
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

경로: 비지 않음 · 조각 규칙 · 깊이 32 이하 · 같은 경로 둘 · 파일이면서 폴더 · 대소문자만 다름(제출 안에서, 그리고 테스트와 같은 경로가 아닌 제출 경로와 테스트 경로 사이) — 테스트와 **같은 경로**는 겹침이 아니라 덮어쓰기다: **§21 부터 backend 가 그 파일을 빼고 러너에 보낸다**(아래 "§21 에서 정한 것"). 수: 제출 + `tests/` ≤ 200. 크기: 하나 ≤ 262,144바이트(**UTF-8 바이트**) · 제출 + `tests/` 합 ≤ 2,097,152. 빈 목록 · 빈 파일은 받는다.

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

### §22(리뷰 2차 · 재점검의 낮은 지적)의 테스트 — 12-02 더함

| 클래스 · 테스트 | 지키는 줄(§22) |
|---|---|
| `api/PracticeProblemShapeReviewTest` 의 `python 의 test_ 파일은 tests 아래 어느 깊이에 있어도 되고 어디에도 없으면 틀린 꼴이다` | python 의 `test_*.py` 는 `tests/` 아래 어느 깊이든(`tests/unit/test_a.py` · `tests/a/b/c/test_deep.py` 만 있어도 맞는 꼴) · 어디에도 없으면(`tests/unit/check_a.py`) 틀린 꼴 |
| `PracticeNoStoreWiringTest` 의 둘 | `GET /api/practice` · `GET /api//practice/nothing` → 404 + no-store / 대조군: `GET /api/nothing` · `PUT /api/doc` 은 지금의 응답 그대로(12-02 에 본 상태 · 오류 코드) · no-store 없음 |
| `engine/PracticeNginxConfigTest` 의 `…Cache-Control 을 숨겨…` | 그 location 에 `proxy_hide_header Cache-Control;` |
| `api/PracticeRunnerAnswerMoreTest` | baseline 의 `passed` 인데 이름에 NUL → 503 · 저장 안 함 · judge 안 부름 / judge 의 `passed` 인데 이름에 NUL → 503 / 응답 몸 2MiB + 1 바이트 → 503 · 2MiB 정확히 → 판정 — 한 덩이(길이 있음) · 여러 덩이(chunked) 둘 다 |
| `infra/PracticeSourceReadFailureTest` 의 `git 을 시작하지 못하면…` | 없는 실행 파일 · 없는 저장소 폴더 → `currentCommit` · `listTree` · `readBlob` 이 IllegalStateException · 길(문제 · 목록)은 503 `content_unavailable` |

### §21 에서 정한 것 (12-02 — 명세 §21 이 정하지 않은 세부 · 테스트가 이 꼴로 본다)

- **NUL**: 기록하기 전에 `\u0000` → U+FFFD(`�`) — `output` · 테스트의 `name` · `message` · 제출 파일의 `content`. **응답도 기록한 값**(§19 제출 5 "응답 = 기록한 것")이라 U+FFFD 다. 러너에 보내는 제출 파일은 **낸 바이트 그대로**(바꾸는 것은 기록뿐). 어느 층에서 바꾸든 테스트는 길(HTTP)로 본다 — 엔진 테스트도 실제 `PracticeStore` 위의 길 전체로.
- **테스트와 같은 경로**: "같은 경로" = 문제의 `tests/` 안 상대 경로와 글자가 같은 제출 경로(대소문자만 다른 것은 지금처럼 422 — 바꾸지 않았다). 뺀 경로와 러너의 `overwritten_paths` 를 **합치고 겹치지 않게 · 경로 순(문자열 순)** 으로 응답 · 기록에. 모두 빠져 빈 목록이 되어도 보낸다(빈 제출은 받는다). 기록의 `files` 에 뺀 파일이 남는지는 정하지 않았다(테스트가 보지 않는다).
- **러너의 답의 의심**(판정이 아니라 `Refused(UNAVAILABLE)` → 503 `runner_unavailable` · 기록 0줄): 같은 칸이 두 번인 JSON(어느 칸이든) · `passed` 인데 `tests` 가 비었음 · `passed` 인데 outcome 이 `passed` 가 아닌 테스트가 있음 · `passed` 인데 이름이 겹침 · judge 의 `passed` 인데 이름의 **집합**이 보낸 `expected_tests` 와 다름(차례는 보지 않는다). baseline 에도 같은 `passed` 의 조건 — 어기면 503 · 저장 안 함 · judge 안 부름(502 `problem_broken` 이 아니다 — 판정으로 받지 않았으므로). `passed` 가 아닌 판정(`failed` 등)의 이름은 보지 않는다.
  - 층은 정하지 않는다 — 다만 **이름 집합 검사(judge)를 클라이언트에 두면 기존 `PracticeRunnerClientTest` 의 `200 의 판정 다섯과 422 rejected 는 판정이다` 가 깨진다**(그 테스트의 judge 요청은 기대 목록이 하나인데 가짜 러너는 이름 둘로 `passed` 를 답한다). 그 검사는 서비스에 두거나, 클라이언트에 두려면 그 테스트를 바꿀지 메인에게 묻는다.
- **러너의 응답 몸의 상한** = 2 MiB(2,097,152바이트). 넘으면 `Refused(UNAVAILABLE)`. 다 읽지 않는지는 테스트가 보지 않는다.
- **러너를 부르다 나는 예외**: 요청을 만들거나 보내다 난 예외(`IllegalArgumentException` 등) → `Refused(UNAVAILABLE)`. `PracticeRunnerClient` 를 **만들 때는 예외를 내지 않는다**(설정이 비었을 때처럼 부를 때 값으로 거절 — 앱이 틀린 `RUNNER_URL` 로도 뜬다).
- **받은 때** = 컨트롤러가 요청의 **몸을 읽기 전**의 시계. 마감 = 받은 때 + `time_limit_seconds` + 45초. 몸을 스프링의 인자(`@RequestBody`)로 받으면 몸은 컨트롤러 전에 읽히므로 받은 때를 그보다 앞에서 잡아야 한다(§20 지적 1 의 "몸을 날것으로 받아 주인 판정 뒤에 푼다"와 함께).
- **실습용 읽기의 실패**: git 이 0 이 아닌 값으로 끝남(일부를 썼어도) · 출력을 다 읽지 못한 채 기한이 지남(git 은 끝났어도 출력을 쥔 자식이 남음) → IllegalStateException. 테스트의 기한은 10초(구현의 기한 5초보다 넉넉히). 길에서는 503 `content_unavailable`.
- **문제의 꼴**: `language: python` 이면 `tests/` 아래에 `test_*.py`(이름이 `test_` 로 시작하고 `.py` 로 끝남) 파일이 하나 이상 — **§22: 하위 폴더 안의 것도 센다(어느 깊이든 — 검사기 `check_notes.py` 와 같은 눈).** python 이 아니면 이 규칙이 없다. → 12-04(P7-3): `javascript` 는 `*.test.{js,mjs,cjs}` · `typescript` 는 `*.test.{ts,mts,cts}` 가 같은 자리에 하나 이상. → 12-05(P7-2b): `java` 는 `.java` · `kotlin` 은 `.kt` 이고 확장자를 뗀 이름이 `Test` 로 시작하거나 `Test` · `Tests` 로 끝나는(대소문자 그대로) 파일이 같은 자리에 하나 이상. → 12-23(P7-5a): `go` 는 `*_test.go` 가 같은 자리에 하나 이상. → 12-24(P7-5b): `rust` 는 `*.rs` 가 같은 자리에 하나 이상 — 일곱 언어가 모두 규칙을 갖는다. `practice.json` 은 값 하나 뒤에 공백(스페이스 · 탭 · 줄바꿈)만 — 둘째 값 · 다른 글자는 틀림.
- **로그**: 러너가 준 `reason` · 테스트의 `message` 를 로그에 싣지 않는다 — baseline 실패의 로그는 경로와 상태의 낱말(`failed` 등)만. 러너의 오류 답(503 · 422 `invalid_input`)의 `reason` 도 싣지 않는다. → 12-04(P7-3 · §27 지적 5): baseline 이 깨졌을 때의 WARN 에만 까닭을 싣는다 — 낱말 꼴(`[a-z0-9_]`, 64자까지)일 때만(`reason=build_failed`).
- **no-store 의 빈 곳**: `/api/practice/**` 의 스프링이 내는 405(지원하지 않는 메서드) · 404(없는 길)도 그 상태 그대로(500 이 아니다)에 `Cache-Control: no-store`.
- **nginx**: `location ^~ /api/practice/submissions` 하나(`location =` 은 지운다) · 그 안에 `client_max_body_size 4m;` · `add_header Cache-Control "no-store" always;` · 그리고 **server 의 `add_header X-Deploy-Slot $deploy_slot always;` · `add_header X-Request-Id $protocol_request_id always;` 를 다시 적는다** — nginx(1.27)는 location 에 `add_header` 가 하나라도 있으면 server 의 것을 물려받지 않는다(배포 agent 가 `X-Deploy-Slot` 으로 전환을 판정한다). 이 테스트는 `@Tag("engine")` 이다 — Docker 빌드의 test 단계에는 `src` 만 들어가 `deploy/` 가 없고, `scripts/engine-test.sh` 는 저장소 전체를 올린다(파일이 없으면 건너뛰지 않고 실패).

### §22 에서 정한 것 (12-02)

- 테스트 이름에 NUL 이 든 `passed` 는 계약 밖(baseline · judge 모두 503 `runner_unavailable` · baseline 은 저장하지 않는다). `passed` 가 아닌 판정의 이름의 NUL 은 §21 대로 기록할 때 U+FFFD.
- 응답 몸의 상한은 **2,097,152바이트까지 받고 2,097,153바이트부터 503** — 길이가 있는 몸 · chunked 몸이 같다.
- 실습 밖의 길(`/api/nothing` · `PUT /api/doc`)의 응답은 이 작업이 바꾸지 않는다(대조군이 12-02 의 값을 적어 둔다 — 그 길을 고치는 작업이 생기면 그 대조군을 함께 고친다).
- 가짜 러너(`FakeRunnerServer.Reply`)에 `chunked`(기본 거짓)를 더했다 — 지금의 테스트의 동작은 그대로.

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

- nginx 의 실습 제출 길 4MB(§19 설정) — 이 저장소 밖(테스트 없음). → 12-02: 설정 글을 읽는 `engine/PracticeNginxConfigTest` 를 더했다(nginx 를 실제로 띄워 413 의 머리글을 보지는 않는다).
- `.env.example` · compose · README 의 `RUNNER_URL` · `RUNNER_SECRET` · `RUNNER_BASELINE_EPOCH` 의 글(테스트 없음).
- 앱이 뜰 때 DB 가 없어 표가 아직 없을 때 `PracticeStore` 의 첫 쓰기 — `ProgressStore` 는 첫 사용에 표를 만들지만 `PracticeStore` 가 그 길을 타는지는 보지 않았다(구현이 정한다 — 권함: `PracticeStore` 도 처음 닿을 때 `ProgressStore` 의 표 만들기를 거치게).
- ~~러너의 출력에 NUL 이 있을 때~~ → 12-02 `PracticeNulRecordTest` · `engine/PracticeNulEngineTest`(§21).
- git 호출의 5초 기한(실습용 읽기) — 12-02 `PracticeSourceReadFailureTest` 가 "기한 안에 실패"를 10초로 본다(정확히 5초인지는 보지 않는다).
- 러너의 답을 기다리다(읽다) 스레드가 인터럽트될 때의 정리(연결 · 자리 · 인터럽트 상태) — 블랙박스로 만들기 어려워 테스트하지 않았다(§22).
