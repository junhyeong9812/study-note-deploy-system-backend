# python/python-data-structures/07 — bisect (이진 탐색 모듈) — 정답

> 복습 때 이 파일은 **맨 마지막에만** 연다.\
> 테스트 자료 — 실제 playground 주제(07-bisect)의 글을 퀴즈의 꼴(`### N.` 정답 제목)로 줄여 옮긴 것.

## 정답

### 1. 3 은 1 과 4, 4 는 둘 다 4 — 없는 값은 두 경계가 같다

**출력**

```text
bisect_left(3):  1
bisect_right(3): 4
```

PG-ANSWER-MARK-BISECT-1 `bisect_left` 는 「x 이상인 첫 자리」, `bisect_right` 는 「x 초과인 첫 자리」를 준다.
근거: 2-summary 「동작 방식 (1)」.

### 2. `[1, 3, 4, 4, 5, 7, 9]` — 정수라 어느 4 인지 가릴 수 없다

PG-ANSWER-MARK-BISECT-2 `insort` 는 같은 값의 오른쪽에, `insort_left` 는 왼쪽에 넣는다.

### 3. 70점은 C, 89점은 B, 90점은 A

PG-ANSWER-MARK-BISECT-3 `bisect` 는 `bisect_right` 라서 분기점과 같은 점수는 위 등급으로 간다.

### 4. `lower_bound` 는 `bisect_left`, `upper_bound` 는 `bisect_right`

PG-ANSWER-MARK-BISECT-4 둘 다 「넣을 자리」를 돌려준다.

## 실습 정답

### 실습 1. `bisect` 로 검색 · 개수 · 등급 만들기

**요구 조건 → 정답 코드의 자리**

| 요구 조건 | 정답 코드 |
|---|---|
| 1. 3 · 4 의 두 경계 출력 | `bisect.bisect_left(sorted_list, 3)` 등 |
| 2. `bisect_left` 로 자리 찾기 | `i = bisect.bisect_left(sorted_list, target)` |

**정답 코드**

```python
# [자료구조 & 알고리즘] bisect (이진 탐색 모듈)
# PG-PRACTICE-MARK
import bisect

# === bisect_left / bisect_right ===
def binary_search(sorted_list, target):
    i = bisect.bisect_left(sorted_list, target)
    if i < len(sorted_list) and sorted_list[i] == target:
        return i
    return -1
```

PG-PRACTICE-MARK 실습의 정답 글.

## 실행 검증

- PG-PRACTICE-MARK 위 코드를 `python bisect_practice.py` 로 돌려 출력이 맞는지 본다.
