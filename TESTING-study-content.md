# 학습 콘텐츠 `4-study.md` 의 숨김과 읽기 — 테스트

명세: study-note 저장소 `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md` 의 "조각 2 의 계약 (S2)" · "고침 1" · "고침 2"(뒤의 것이 이긴다).

## 지키는 계약
1. 파일 이름이 `4-study.md` 인 글은 어느 읽기 길로도 나가지 않는다 — 트리 · 글 목록 · `/api/doc` · `/api/doc/sections`(없는 글과 같은 404 `not_found`) · 옛 판(`at`) · 글 하나의 이력(없는 글과 같은 404) · 최근 변경 · 색인 대상 목록(전체 · 변경) · 채팅의 `doc_path` · `companion_doc_path` · 채팅 기록(숨김 폴더와 같은 422 `invalid_request`).
2. `DocClassifier` 는 `4-study.md` 의 `doc_kind` 를 `study` 로.
3. 콘텐츠 파일이 있어도(바른 꼴이든 어긋난 꼴이든) 퀴즈의 질문 · 답 내기 응답과 질문의 해시, 그 주제의 글 · 절 · 채팅이 그대로다.
4. 읽는 한 곳 `StudyContentReader.read` 는 바른 글을 구조로, 어긴 글을 처음 만난 어긋남 하나의 갈래로 돌려준다(예외를 던지지 않는다).

## 테스트
| 파일 | 테스트 | 계약 | 구현 전 |
|---|---|---|---|
| `src/test/kotlin/.../content/api/StudyContentHiddenTest.kt` | 트리 · 글 목록 · 글 · 절 · 옛 판 ×2 · 이력 · 최근 변경 · 색인 전체 · 색인 변경 · 채팅 doc_path · 채팅 companion · 분류 (13) | 1 · 2 | **빨강** |
| 〃 | 채팅은 이름이 비슷한 글을 거절하지 않는다 (1) | 1(가리지 않을 것) | 초록 |
| `src/test/kotlin/.../quiz/api/StudyContentQuizUnchangedTest.kt` | 바른 꼴 · 어긋난 꼴 × 질문 · 답 내기 (4) | 3 | 초록(회귀 막기) |
| `src/test/kotlin/.../content/api/StudyContentMalformedUnchangedTest.kt` | 어긋난 꼴이 있어도 글 · 절 · 채팅 메시지가 같다 (3) | 3 | 초록(회귀 막기) |
| `src/test/kotlin/.../study/domain/StudyContentReaderTest.kt` | 바른 글 12 · 어긋남 35 (47) | 4 | 고침 1 의 테스트 |
| `src/test/kotlin/.../study/domain/StudyContentReaderAmendmentTest.kt` | 고침 2 의 1 ~ 11 · 리뷰의 M1 ~ M7 (31) | 4 | 아래 "고침 2" |
| `src/test/kotlin/.../study/domain/StudyContentCheckerAgreementTest.kt` | 리뷰 사례 c00 · c01 · c02 · c03 · c04 · c05 · c06 · c14 · c20 · c21 · c26 (11) | 검사기와 같은 판정 | 아래 "고침 2" |

숨김 테스트의 노트 소스는 실제 `GitRepository` 이고 git 은 가짜 셸 스크립트다(테스트 이미지에 git 이 없어 실제 git 테스트는 건너뛰어진다 — 이 테스트는 건너뛰지 않는다).

## 정한 것 — 구현이 따를 꼴
- 숨김의 판정: 경로의 마지막 조각이 `4-study.md` 와 **대소문자를 가리지 않고** 같으면 숨긴다(폴더 깊이 · 저장소 바로 아래와 상관없이). `4-study-notes.md` · `x4-study.md` · `4-study.md` 라는 이름의 폴더 아래 글은 숨기지 않는다. 숨김을 거르는 모든 곳이 한 판정(`PathGuard.isHidden`)을 쓰면 위 테스트가 모두 초록이 된다.
- 분류: 파일 이름이 정확히 `4-study.md` 일 때 `study`.
- 타입(`src/main/kotlin/.../study/domain/` — 지금은 껍데기 · 구현 워커가 채운다):
  - `StudyContentReader.read(studyMarkdown: String, questionMarkdown: String, summaryMarkdown: String): StudyContentReading`
  - `StudyContentReading.Read(content: StudyContent)` · `StudyContentReading.Malformed(problem: StudyContentProblem, reason: String)` — `reason` 은 사람이 읽을 까닭(어긴 제목 · 큰 절의 이름 · 질문의 이름 · 꼴이 아닌 줄을 담는다)
  - `StudyContent(sections: List<StudySection>, integration: StudyIntegration)`
  - `StudySection(sectionId, title, parentTitle, preReadingQuestion, questions: List<StudyQuestion>)` — `sectionId` · `title` · `parentTitle` 은 `DocumentSections.of(정리 글)` 의 그 절 그대로
  - `StudyIntegration(connectingQuestions: List<String>, questions)` — 연결 쓰기는 하나 또는 둘
  - `StudyQuestion(reference: StudyQuestionReference, text, hash, hints, answerElements, rephrasedQuestions: List<StudyRephrasedQuestion>)` · `StudyQuestionReference.Existing(number)`(`Q<번호>`) / `.New(label)`(`N1`)
  - `StudyRephrasedQuestion(text, answer: String?)` — 줄 끝의 ` — 답: <한 줄>` 을 뗀 것이 `answer`(없으면 null) · `text` 에 답이 남지 않는다
- 기존 질문의 `text` · `hash` 는 `QuizSplitter` 가 쪼갠 그 질문 그대로. 새 질문의 `text` 는 `## 새 질문` 의 줄에서 불릿 `- ` 를 뺀 글(`N1. (개념) …`) · `hash` = `QuizSplitter.questionHash(text)`. 새 질문에 따로 정답 글은 없다(정답은 요소).
- 힌트는 `1. ` `2. ` `3. ` 을, 요소 · 바꾼 질문은 `- ` 를 뺀 글 · 파일의 차례 그대로. `- 퀴즈:` 줄의 차례가 질문의 차례.
- 절 제목 `<부모 ## 제목> > <제목>` 은 그 부모 아래의 절을 고른다(부모가 틀리면 `UNKNOWN_SECTION_TITLE`). 정리 글의 코드 울타리 안의 `#` 줄은 머리가 아니다.
- `\r\n` 글은 `\n` 글과 같은 구조(읽은 글에 `\r` 이 남지 않는다). `## 새 질문` 은 없어도 된다.

## 갈래(`StudyContentProblem`)와 테스트
| 갈래 | 뜻 | 테스트의 어긴 글 |
|---|---|---|
| `EMPTY` | 빈 · 공백뿐인 파일 | `""` · `"\n\n  \n"` |
| `TITLE_FORM` | 첫 줄이 `# <경로> — 학습` 이 아님 | `# cs/os/99-sample` · `… — 질문` |
| `UNKNOWN_PART` | 모르는 `##` 이름 | `## 메모` |
| `PART_ORDER` | `##` 차례가 어긋남(같은 `##` 두 번 포함) | 힌트 ↔ 정답의 요소 |
| `MISSING_PART` | 꼭 있어야 하는 `##`(새 질문 밖) 없음 | `## 바꾼 질문` 없음 |
| `UNEXPECTED_LINE` | 그 자리의 꼴이 아닌 줄 | 절 안의 산문 줄 · 통합 안의 `- 메모:` |
| `QUESTION_NAME_FORM` | `Q<번호>` · `N<수>` 가 아닌 이름 | `- 퀴즈: 3, Q4` · 힌트의 `### 3` |
| `UNSPLITTABLE_QUESTIONS` | 질문 파일이 쪼개지지 않음 | `## 질문` 이 없는 질문 파일 |
| `UNKNOWN_SECTION_TITLE` | 정리 글에 없는 절 | 없는 제목 · 울타리 안의 `##` · 틀린 부모 |
| `AMBIGUOUS_SECTION_TITLE` | 같은 제목 둘인데 부모 없음 | `### 정리` |
| `EMPTY_SECTION` | 제목만 있고 본문이 없는 절 | 본문 없이 `###` 가 오는 `## 4. 묶음` |
| `DUPLICATE_SECTION` | 같은 절 두 번 | `### 1. 두 모드` 두 번 |
| `MISSING_PRE_READING_QUESTION` | 읽기 전 질문 없음 | 줄 지움 |
| `UNKNOWN_QUESTION_NUMBER` | 질문 파일에 없는 `Q` | `Q9`(블록은 갖춤) |
| `UNDEFINED_NEW_QUESTION` | 정의 없는 `N` | `N2`(블록은 갖춤) |
| `REPEATED_QUESTION_IN_LINE` | 한 퀴즈 줄에 같은 질문 둘 | `Q1, Q2, Q1` |
| `QUESTION_IN_TWO_PLACES` | 한 질문이 두 곳 | 절 + 통합 · 두 절 |
| `UNASSIGNED_QUESTION` | 속하지 않은 기존 질문 | `Q4` 를 블록까지 지움 |
| `UNUSED_NEW_QUESTION` | 쓰이지 않는 새 질문 정의 | `- N2. …` 만 더함 |
| `STRAY_QUESTION_BLOCK` | 속하지 않는 질문의 블록(정의 여부와 상관없이) | 힌트의 `### N5` |
| `HINT_COUNT` | 힌트가 셋이 아님 | 둘 · 넷 |
| `HINT_NUMBERING` | 힌트 번호가 1 · 2 · 3 이 아님 | `1. 2. 2.` |
| `ANSWER_ELEMENT_COUNT` | 요소가 2 ~ 6 이 아님 | 1줄 · 7줄 |
| `REPHRASED_QUESTION_COUNT` | 바꾼 질문이 1 ~ 3 이 아님 | 0줄(블록 없음) · 4줄 |
| `MISSING_CONNECTING_QUESTION` | 연결 쓰기 없음 | 줄 지움 |
| `CONNECTING_QUESTION_COUNT` | 연결 쓰기가 셋 이상 | 셋 |
| `MISSING_INTEGRATION_QUIZ` | 통합의 퀴즈 없음 | Q3 · Q4 를 절로 옮기고 통합 퀴즈 줄 지움 |

- 처음 만난 하나: 테스트는 대부분 규칙 하나만 어긴 글이다. 다만 큰 꼴(H1 · `##` 의 이름 · 차례 · 빠짐)과 줄의 꼴(꼴이 아닌 줄 · 질문의 이름)은 어기면 내용의 규칙도 함께 어그러지는 글이 있다(`## 바꾼 질문` 이 없으면 바꾼 질문 0줄 · `- 퀴즈: 3` 이면 Q3 이 속하지 않음) — **큰 꼴 → 줄의 꼴 → 내용**의 차례로 본다. 내용 규칙 사이의 차례는 구현에 맡긴다.

## 검사기와 같이 보는 것의 경계
- 같이 보는 것(backend 도 거절): 고침 1 의 1 ~ 7 과 H1 — 위 갈래 전부.
- backend 가 보지 않는 것(검사기만): 머리말 · 깨진 링크 · 빈 불릿 · 울타리의 언어 태그. backend 는 이것들로 거절하지 않는다(테스트 없음 — 보지 않는 것이므로).
- backend 는 처음 만난 하나만, 검사기는 전부.

## 정하지 않은 것
- 꼴이 어긋난 주제의 WARN 로그 — 이 조각에서 읽는 도메인을 부르는 길이 없어 볼 곳이 없다(S3 의 API 에서).
- 검색의 `doc_kind=study` 요청 · 자동완성은 색인에 들어가지 않는 것으로 막는다(ES 없이 볼 수 있는 색인 대상 목록까지만 테스트).
- 힌트 · 요소 · 바꾼 질문 블록의 차례(절에 적은 차례 → 통합)는 사람의 규칙이라 backend 는 보지 않는다(테스트 없음).

## 고침 2 — 기대하는 판정(구현 워커에게)
새 갈래 셋(`StudyContentProblem` 에 더한다 — 테스트는 이름으로 견준다): `EMPTY_SECTION_PART`(`## 절` 에 `###` 가 없다) · `EMPTY_NEW_QUESTION_PART`(목록이 없는 `## 새 질문`) · `ANSWER_SEPARATOR_FORM`(바꾼 질문의 답 구분자가 어긋남).

| 고침 2 | 받는 글 | 거절하는 글 → 갈래 |
|---|---|---|
| 1 H1 | `# <아무 경로> — 학습` · `# 커널 — 사용자 모드 — 학습` · 경로가 폴더와 달라도(c06) | `… — 학습 — 메모` · `…—학습` · `… - 학습` · `… — 학습 노트` → `TITLE_FORM` |
| 2 H1 뒤 | 빈 줄만 | 머리말 줄 → `UNEXPECTED_LINE` |
| 3 이름 | `Q1` … | 퀴즈 줄의 `Q0` · `Q01` · `Q１` · 블록 `### Q01` · 정의 `- N0. …` → `QUESTION_NAME_FORM`(없는 번호 · 속하지 않는 블록보다 먼저) |
| 4 새 질문 줄 | `- N1. (개념) 질문` | `()` · 글 없음 · 공백뿐 · 유형 없음 → `UNEXPECTED_LINE` / 빈 `## 새 질문`(c05) → `EMPTY_NEW_QUESTION_PART` |
| 5 절 목록 | — | `## 절` 에 `###` 없음(c21) → `EMPTY_SECTION_PART`(빠진 질문보다 먼저) |
| 6 답 구분자 | ` — 답: <글>` · 구분자 꼴이 아닌 `답` 낱말 | 뒤가 빔(` — 답: ` · 줄 끝 ` — 답:` · NBSP 뿐) · ` —답:` · ` - 답:` · ` – 답:` · `(답:` · `—답:` · ` — 답:4 MB.`(c14) → `ANSWER_SEPARATOR_FORM` |
| 7 유니코드 공백 | 공백 뒤에 글이 있으면 받고 앞 공백은 뗀다(c03 · c04) | 읽기 전 질문 · 연결 쓰기가 NBSP · U+3000 뿐 → `UNEXPECTED_LINE` |
| 8 절 제목 | `##` 와 같은 제목의 `###`: 제목만 = `##` · `<부모> > <제목>` = `###`(부모가 같은 이름이든 다른 이름이든) | 같은 부모 아래 같은 제목 둘(부모를 적어도 · c01) → `AMBIGUOUS_SECTION_TITLE` |
| 9 울타리 | 정리 글: info 에 백틱이 있는 줄 · 네 칸 들여쓴 백틱 줄은 울타리가 아니다(뒤의 `##` 는 절) | 정리 글: 물결 울타리는 백틱 줄로 닫히지 않는다(안의 `##` → `UNKNOWN_SECTION_TITLE`) · 학습 글의 울타리(안에 `## 가짜`)는 건너뛰지 않는다 → 거절(갈래는 묻지 않는다) · c02 → `UNEXPECTED_LINE` |
| 10 질문 번호 | `## 질문` 밖의 번호 줄은 질문이 아니다(빠진 질문으로 세지 않음) | 그 번호를 `Q` 로 가리킴 · 전각 숫자 줄(c26) → `UNKNOWN_QUESTION_NUMBER` / `## 질문들`(c20) → `UNSPLITTABLE_QUESTIONS` |
| 11 두 번 | — | 같은 블록(M1) · 둘째 읽기 전 질문(M2) · 둘째 퀴즈 줄(절 · 통합 M3) · 같은 `N` 의 정의(M7) · 첫 `###` 앞의 글(M4) → `UNEXPECTED_LINE` / 같은 `##` 두 번 → `PART_ORDER` |

- 사례 파일(`src/test/resources/study/cases/`)은 리뷰의 사례 묶음에서 `1-question.md` · `2-summary.md` · `4-study.md` 만 옮긴 것이다.
- 12: `StudyContentQuizUnchangedTest` 의 쿠키는 `Expires` 를 뺀 나머지(이름=값 · Max-Age · 속성)로 견준다.

## 돌리는 법
`IMAGE=eclipse-temurin:21-jdk bash p7-backend-run.sh <worktree> study-content-test --tests '*StudyContent*'`(작업 폴더의 실행 스크립트) · 전체는 `--tests` 없이.
