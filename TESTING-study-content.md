# 학습 콘텐츠 `4-study.md` 의 숨김과 읽기 — 테스트

명세: study-note 저장소 `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md` 의 "조각 2 의 계약 (S2)".

## 지키는 계약
1. 파일 이름이 `4-study.md` 인 글은 어느 읽기 길로도 나가지 않는다 — 트리 · 글 목록 · `/api/doc` · `/api/doc/sections`(없는 글과 같은 404 `not_found`) · 옛 판(`at`) · 글 하나의 이력(없는 글과 같은 404) · 최근 변경 · 색인 대상 목록(전체 · 변경) · 채팅의 `doc_path` · `companion_doc_path` · 채팅 기록(숨김 폴더와 같은 422 `invalid_request`).
2. `DocClassifier` 는 `4-study.md` 의 `doc_kind` 를 `study` 로.
3. 콘텐츠 파일이 있어도(바른 꼴이든 어긋난 꼴이든) 퀴즈의 질문 · 답 내기 응답과 질문의 해시, 그 주제의 글 · 절 · 채팅이 그대로다.
4. 읽는 한 곳 `StudyContentReader.read` 는 바른 글을 구조로, 규칙 1 ~ 5 를 어긴 글을 어느 규칙인지 가린 "꼴이 어긋남"으로 돌려준다(예외를 던지지 않는다).

## 테스트
| 파일 | 테스트 | 계약 | 구현 전 |
|---|---|---|---|
| `src/test/kotlin/.../content/api/StudyContentHiddenTest.kt` | 트리 · 글 목록 · 글 · 절 · 옛 판 ×2 · 이력 · 최근 변경 · 색인 전체 · 색인 변경 · 채팅 doc_path · 채팅 companion · 분류 (13) | 1 · 2 | **빨강** |
| 〃 | 채팅은 이름이 비슷한 글을 거절하지 않는다 (1) | 1(가리지 않을 것) | 초록 |
| `src/test/kotlin/.../quiz/api/StudyContentQuizUnchangedTest.kt` | 바른 꼴 · 어긋난 꼴 × 질문 · 답 내기 (4) | 3 | 초록(회귀 막기) |
| `src/test/kotlin/.../content/api/StudyContentMalformedUnchangedTest.kt` | 어긋난 꼴이 있어도 글 · 절 · 채팅 메시지가 같다 (3) | 3 | 초록(회귀 막기) |
| `src/test/kotlin/.../study/domain/StudyContentReaderTest.kt` | 바른 글 10 · 빈 파일 · 규칙 1 ×4 · 규칙 2 · 규칙 3 ×5 · 규칙 4 ×6 · 규칙 5 ×2 (29) | 4 | **빨강**(껍데기가 `TODO()`) |

숨김 테스트의 노트 소스는 실제 `GitRepository` 이고 git 은 가짜 셸 스크립트다(테스트 이미지에 git 이 없어 실제 git 테스트는 건너뛰어진다 — 이 테스트는 건너뛰지 않는다).

## 정한 것 — 구현이 따를 꼴
- 숨김의 판정: 경로의 마지막 조각이 `4-study.md` 와 **대소문자를 가리지 않고** 같으면 숨긴다(폴더 깊이 · 저장소 바로 아래와 상관없이). `4-study-notes.md` · `x4-study.md` · `4-study.md` 라는 이름의 폴더 아래 글은 숨기지 않는다. 숨김을 거르는 모든 곳이 한 판정(`PathGuard.isHidden`)을 쓰면 위 테스트가 모두 초록이 된다.
- 분류: 파일 이름이 정확히 `4-study.md` 일 때 `study`(대소문자가 다른 이름의 분류는 정하지 않았다 — 어차피 숨는다).
- 타입(`src/main/kotlin/.../study/domain/` — 지금은 껍데기 · 구현 워커가 채운다):
  - `StudyContentReader.read(studyMarkdown: String, questionMarkdown: String, summaryMarkdown: String): StudyContentReading`
  - `StudyContentReading.Read(content: StudyContent)` · `StudyContentReading.Malformed(problem: StudyContentProblem, reason: String)` — `reason` 은 사람이 읽을 까닭(어긴 제목 · 번호 · 질문 이름을 담는다)
  - `StudyContent(sections: List<StudySection>, integration: StudyIntegration)`
  - `StudySection(sectionId, title, parentTitle, preReadingQuestion, questions: List<StudyQuestion>)` — `sectionId` · `title` · `parentTitle` 은 `DocumentSections.of(정리 글)` 의 그 절 그대로
  - `StudyIntegration(connectingQuestion, questions)`
  - `StudyQuestion(reference: StudyQuestionReference, text, hash, answer: String?, hints, answerElements, rephrasedQuestions)` · `StudyQuestionReference.Existing(number)` / `.New(label)`
  - `StudyContentProblem`: `EMPTY` · `UNKNOWN_SECTION_TITLE` · `AMBIGUOUS_SECTION_TITLE` · `MISSING_PRE_READING_QUESTION` · `UNKNOWN_QUESTION_NUMBER` · `UNDEFINED_NEW_QUESTION` · `QUESTION_IN_TWO_PLACES` · `UNASSIGNED_QUESTION` · `HINT_COUNT` · `ANSWER_ELEMENT_COUNT` · `REPHRASED_QUESTION_COUNT` · `MISSING_CONNECTING_QUESTION` · `MISSING_INTEGRATION_QUIZ`
- 기존 질문의 `text` · `hash` 는 `QuizSplitter` 가 쪼갠 그 질문 그대로 · `answer` 는 null. 새 질문의 `text` 는 `### ` 뒤의 머리 줄(`N1. (개념) …`) · `hash` = `QuizSplitter.questionHash(text)` · `answer` 는 머리 줄 아래 글(앞뒤 빈 줄을 뺌, 코드 울타리 그대로).
- 힌트는 `1. ` 같은 번호를, 요소 · 바꾼 질문은 `- ` 를 뺀 글 · 파일의 차례 그대로. `- 퀴즈:` 줄의 차례가 질문의 차례.
- 절 제목 `<부모 ## 제목> > <제목>` 은 그 부모 아래의 절을 고른다(부모가 틀리면 `UNKNOWN_SECTION_TITLE`). 정리 글 · 학습 글 모두 코드 울타리 안의 `#` 줄은 머리가 아니다.
- `\r\n` 글은 `\n` 글과 같은 구조(읽은 글에 `\r` 이 남지 않는다). 빈 파일 · 공백뿐인 파일은 `EMPTY`.
- `## 통합` 이 아예 없으면 `MISSING_CONNECTING_QUESTION`(테스트하지 않음 — 주석의 약속).

## 정하지 않은 것(메인이 정할 곳)
- 한 글에 여러 규칙을 어겼을 때 어느 까닭을 내는가(첫 것 하나 · 모두) — 테스트는 규칙 하나만 어긴 글만 쓴다.
- `## 절` 이 없거나 절이 하나도 없는 글 · 정의했지만 아무 데도 쓰지 않은 새 질문 · 힌트 등이 있는데 속하지 않은 질문 번호 · 규칙 6(빈 절 · 빈 불릿 · 울타리의 언어 태그) — 테스트 없음.
- 꼴이 어긋난 주제의 WARN 로그 — 이 조각에서 읽는 도메인을 부르는 길이 없어 볼 곳이 없다(S3 의 API 에서).
- 검색의 `doc_kind=study` 요청 · 자동완성은 색인에 들어가지 않는 것으로 막는다(ES 없이 볼 수 있는 색인 대상 목록까지만 테스트).

## 돌리는 법
`IMAGE=eclipse-temurin:21-jdk bash p7-backend-run.sh <worktree> study-content-test --tests '*StudyContent*'`(작업 폴더의 실행 스크립트) · 전체는 `--tests` 없이.
