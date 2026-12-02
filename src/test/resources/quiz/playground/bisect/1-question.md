# python/python-data-structures/07 — bisect (이진 탐색 모듈) — 질문

> 맨기억으로 먼저 답한다. 막히면 [2-summary.md](2-summary.md), 그래도 막히면 [3-answer.md](3-answer.md).\
> 테스트 자료 — 실제 playground 주제(07-bisect)의 글을 퀴즈의 꼴(`## 질문` + `N. ` 번호 줄)로 줄여 옮긴 것.

## 질문

1. 중복 값이 있는 리스트에서 두 경계 함수 (예측)

```python
# 질문용 발췌
import bisect
sorted_list = [1, 3, 3, 3, 5, 7, 9]
print(f"bisect_left(3):  {bisect.bisect_left(sorted_list, 3)}")
print(f"bisect_right(3): {bisect.bisect_right(sorted_list, 3)}")
```

- 두 줄에 각각 어떤 수가 찍히나?
- 4 에 대해서는 두 함수의 결과를 견주면 어떤 관계인가?

2. `insort` 뒤에 `insort_left` (예측)

```python
# 질문용 발췌
import bisect
data = [1, 3, 5, 7, 9]
bisect.insort(data, 4)
bisect.insort_left(data, 4)
print(data)
```

- 찍히는 리스트는 무엇인가?

3. 분기점과 같은 점수의 등급 (예측)
- 분기점 `[60, 70, 80, 90]` · 등급 `'FDCBA'` 에서 70점 · 89점 · 90점은 각각 어떤 등급인가?

4. C++ 의 두 함수와의 대응 (연결)
- C++ 의 `lower_bound` 와 `upper_bound` 는 `bisect` 모듈의 어느 함수에 각각 해당하나?

## 실습

### 실습 1. `bisect` 로 검색 · 개수 · 등급 만들기

**만들 것** — PG-PRACTICE-MARK `bisect` 모듈의 경계 함수로 검색 함수 · 개수 함수를 만든다.

**요구 조건**

1단계 — 경계 함수
1. PG-PRACTICE-MARK `[1, 3, 3, 3, 5, 7, 9]` 에서 3 과 4 에 대한 `bisect_left` · `bisect_right` 결과를 출력한다.

2단계 — 값 검색
2. `binary_search(sorted_list, target)` 은 `bisect_left` 로 자리를 찾는다.
3. 그 자리가 리스트 길이보다 작고 그 자리의 값이 `target` 과 같으면 인덱스를, 아니면 `-1` 을 돌려준다.

**시작 코드**

```python
import bisect

# === 1단계: bisect_left / bisect_right ===
# TODO: 3 · 4 에 대한 bisect_left / bisect_right 결과를 출력한다
def binary_search(sorted_list, target):
    # TODO: bisect_left 로 자리를 찾는다
    pass
```

## 복습 기록

| 날짜 | 결과 | 틀린 질문 | 다음 복습 |
|------|------|-----------|-----------|
| | | | |
