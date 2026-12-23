# 퀴즈가 playground/ · languages/ 주제를 받는다 — 테스트

## 지키는 계약
1. 퀴즈가 받는 주제 경로 = 첫 조각이 `cs` · `playground` · `languages` 가운데 하나, 그 뒤 조각 1~4개(조각의 글자 규칙은 지금 그대로). 변천사의 편은 `history/<갈래>/<편>` 두 조각만 따로 받는다. 그 밖의 첫 조각(`reference` · `practice` · `docs` · `playgroundx` · `Playground` · 조각 없는 `playground`)은 받지 않는다.
2. 실습 폴더(둘째 이후 조각이 `practice`)는 `cs/` · `playground/` · `languages/` 어느 아래에서도 주제가 아니다. `languages/` 의 받음과 거절은 `cs/` 와 같다.
3. `cs/` 주제의 동작은 바뀌지 않는다(기존 테스트 전부 그대로).
4. 퀴즈의 모든 길(질문 받기 · 답 내기 · 채점 · 다시 보기 · 복습 목록 · 진행)이 같은 판정을 쓴다.

## 테스트
| 파일 | 테스트 | 계약 | 지금 구현 |
|---|---|---|---|
| `src/test/kotlin/.../quiz/usecase/QuizTopicPathTest.kt` | cs 아래 받음(조각 1~4) · cs 아래 거절(꼴 · 실습) | 1 · 3 | 초록 |
| 〃 | playground 실제 깊이 셋 · 넷을 받음 · 조각 1~4 를 받음 | 1 | **빨강** |
| 〃 | playground 아래 거절(조각 5 · 빈 조각 · `..` · 대문자 첫 조각 …) · 실습 폴더 거절 · 다른 첫 조각 거절 | 1 · 2 | 초록 |
| `src/test/kotlin/.../quiz/api/QuizPlaygroundTopicTest.kt` | 끝에서 끝까지(조각 넷 · 조각 셋) | 1 · 4 | **빨강**(질문 받기 422) |
| 〃 | 같은 자료를 cs 아래에 두면 같은 흐름 ×2 · cs 주제의 같은 흐름 | 3(자료가 퀴즈의 꼴이라는 증거) | 초록 |
| 〃 | 길마다: 질문 받기 ×2 · 답 내기 · 진행 · 다시 보기 | 4 | **빨강**(422) |
| 〃 | 길마다: 복습 목록(cs 와 함께, 없어진 주제로 세지 않음) | 4 | **빨강**(200 이지만 playground 시도가 `missing_topics` 로 빠진다) |
| 〃 | 길마다: 채점 | 4 | 초록(채점은 주제를 보지 않는다 — 회귀 막기) |
| 〃 | 닮은 경로(playgroundx · Playground · 조각 다섯 · 실습 폴더)는 파일이 있어도 422 · 저장소에 닿지 않음 · 복습 목록에서 받지 않는 경로는 읽지 않음 | 1 · 2 | 초록 |

`languages/` 의 테스트 — 같은 꼴에 뿌리만 바꿔 넣어 `cs/` 와 견준다. 받음 쪽은 주제 경로의 식에 `languages` 를 더하기 전에 빨강이었다.

| 파일 | 테스트 | 계약 |
|---|---|---|
| `src/test/kotlin/.../quiz/usecase/LanguagesTopicPathTest.kt` | 퀴즈와 단계 학습의 판정 — 실제 언어 주제를 받음 · 조각 1~4 · 거절 표 · `.md` 로 끝나는 경로 | 1 · 2 |
| `src/test/kotlin/.../quiz/api/QuizLanguagesTopicTest.kt` | 길마다: 질문 목록(정답 없음) · 답을 냄 · 다시 보기 · 복습 목록 · 질문 글이 없는 편 404 · `### N.` 꼴은 퀴즈 없음 · 거절은 422 이고 저장소에 닿지 않음 | 1 · 2 · 4 |
| `src/test/kotlin/.../study/api/StudyLanguagesTopicTest.kt` | 단계 학습의 주제 상태 · 예측 · 대조 · 힌트 · 답 · 포기 · 연결 쓰기와 오늘의 복습 — 응답이 `cs/` 와 같음 · 거절은 422 | 1 · 2 · 4 |
| `src/test/kotlin/.../chat/StudyChatLanguagesTopicTest.kt` | 학습 채팅 · 주인의 단추 · 기록 — 열린 절만 실림 · 거절은 422 이고 모델을 부르지 않음 | 1 · 2 |
| `src/test/kotlin/.../chat/LearnerProgressLanguagesTopicTest.kt` | 채팅의 진행 조각 — 경로에 든 언어 주제에 붙고 주제 경로가 아닌 폴더에는 붙지 않음 | 1 |

자료(언어): `src/test/kotlin/.../quiz/LanguagesQuizContent.kt` — 거절 표(`REJECTED`)와 언어 글의 꼴.

자료: `src/test/kotlin/.../quiz/PlaygroundQuizContent.kt` · `src/test/resources/quiz/playground/{bisect,number-theory}/{1-question,3-answer}.md`.

조각 세기: 계약의 "그 뒤 조각 1~4개"는 첫 조각(`playground`)을 빼고 센다. 테스트 이름의 "조각 넷 · 셋"은 첫 조각을 넣고 센 실제 주제의 깊이다(`playground/python/python-data-structures/07-bisect` = 첫 조각 뒤 셋, `…/07-bisect/extra` 는 받고 `…/07-bisect/extra/more` 는 받지 않는다).

## 정한 것(자료의 꼴 — 글 쪽이 맞춰야 할 것)
- 질문 파일: `## 질문` 절 안의 0열 `N. ` 번호 줄 하나 = 질문 하나(아래의 글 · 코드 울타리 · `- ` 줄이 그 질문의 글). 묶음 `### 이름` 은 있어도 없어도 된다. 번호 줄 안의 `### N.` 꼴은 쓰지 않는다(`###` 은 묶음 이름이 된다).
- 실습은 `## 실습` 절(2단계 제목)로 질문 절을 끝낸다 — 그 안의 `N. ` 요구 조건 줄은 질문이 아니다. `## 복습 기록` 도 질문 절 밖이다.
- 정답 파일: `### N. 제목` 하나 = 정답 하나(절 이름은 `## 정답` 이든 `## 퀴즈 정답` 이든 상관없다). 실습의 정답은 `## 실습 정답`(2단계) 아래 `### 실습 N. …`(숫자로 시작하지 않는 제목)으로 — 마지막 정답이 거기서 끝난다. 실습 정답 · 실행 검증 절 안에 울타리 밖의 `### 숫자.` 제목을 두면 정답 번호가 늘어 주제가 쪼개지지 않는다(EXTRA/DUPLICATE).

## 돌리는 법
`docker build --target test -t quiz-playground-test:b .` (이 PC 의 java 는 1.8). 실패하면 빌드가 실패하고 끝 부분에 `… FAILED` 줄이 나온다.
