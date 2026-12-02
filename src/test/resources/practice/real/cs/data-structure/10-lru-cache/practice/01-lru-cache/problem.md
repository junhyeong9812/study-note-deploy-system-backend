# LRU 캐시 — 맵과 줄을 겹쳐 엮기

해시맵(어디 있나)과 이중 연결 리스트(언제 썼나)를 겹쳐 찾기 · 넣기 · 버리기가 전부 O(1)인 LRU 캐시를 만든다.\
부품을 따로 만든다 — 줄(이중 연결 리스트)이 한 모듈, 그 줄을 쓰는 캐시가 한 모듈, 캐시를 쓰는 쪽(적중률 · 중복 제거)이 한 모듈이다.\
요점은 세 가지다. `get`은 읽기가 아니다. 축출은 맵과 줄 양쪽에서 한다. 용량만큼은 담긴다.

## 만들 것

패키지 `lru` 의 세 모듈을 채운다. 시작 폴더(`starter/`)에 뼈대가 있다.

```text
lru/
  __init__.py
  linked_list.py   줄 — Node, DoublyLinkedList
  cache.py         캐시 — LRUCache (줄은 linked_list 의 것을 쓴다)
  problems.py      캐시를 쓰는 쪽 — hit_ratio, deduplicate_stream (캐시는 cache 의 것을 쓴다)
```

공개 표면은 다음과 같다. 이름 앞에 `_`가 붙은 것은 마음대로 더해도 된다. 테스트는 공개 표면만 본다.

```python
# lru/linked_list.py
class Node:                      # 시작 폴더에 이미 있다 — key, value, prev, next
    def __init__(self, key=None, value=None): ...

class DoublyLinkedList:
    head: Node                   # 꼬리표(센티널) — 키 · 값이 없다
    tail: Node                   # 꼬리표(센티널)
    def link_last(self, node): ...   # 맨 뒤(tail 바로 앞)에 끼운다
    def unlink(self, node): ...      # 줄에서 빼낸다
    def oldest(self): ...            # head.next, 비었으면 None
    def __iter__(self): ...          # 노드를 오래된 것부터

# lru/cache.py
class LRUCache:
    def __init__(self, capacity): ...
    capacity: int                # 읽기만 — 아래 넷도 마찬가지
    hits: int
    misses: int
    evictions: int
    def __len__(self): ...
    def get(self, key): ...          # 값, 없으면 None
    def put(self, key, value): ...
    def contains(self, key): ...     # bool
    def remove(self, key): ...       # 지운 값, 없으면 None
    def keys_in_order(self): ...     # 키의 list — 오래된 것부터

# lru/problems.py
def hit_ratio(capacity, accesses): ...         # float
def deduplicate_stream(capacity, stream): ...  # list
```

## 요구사항

줄 — `lru/linked_list.py`

1. `DoublyLinkedList`는 꼬리표 노드 `head` · `tail`을 양 끝에 둔다. 빈 줄은 `head.next`가 `tail`, `tail.prev`가 `head`다. 꼬리표는 바뀌지 않는다.
2. `link_last(node)`는 줄에 없는 `node`를 맨 뒤(`tail` 바로 앞)에 끼운다. `unlink(node)`는 줄에 있는 `node`를 빼내고, 빼낸 노드의 `prev` · `next`를 `None`으로 놓는다. 둘 다 O(1)이다.
3. `oldest()`는 가장 오래된 노드(`head.next`)를, 줄이 비었으면 `None`을 돌려준다. 줄을 훑으면(`for node in 줄`) 노드가 오래된 것부터 나오고 꼬리표는 나오지 않는다.

캐시 — `lru/cache.py`

4. `LRUCache(capacity)`는 `capacity`가 1보다 작으면 `ValueError`를 던진다. `capacity`는 바뀌지 않는다.
5. `get(key)`는 값을, 없으면 `None`을 돌려준다. 찾으면 그 키를 가장 최근으로 옮기고 `hits`를 하나 올린다. 못 찾으면 `misses`를 하나 올리고 순서는 그대로다.
6. `put(key, value)`는 세 경우로 갈린다.
   - 이미 있는 키 — 값을 바꾸고 가장 최근으로 옮긴다. 축출도 통계 변화도 없다.
   - 새 키, 자리 있음 — 가장 최근 자리에 넣는다.
   - 새 키, 꽉 참 — 가장 오래 안 쓴 것을 버리고(`evictions`를 하나 올린다) 넣는다. 용량만큼은 버리지 않고 담는다.
7. `value`가 `None`이면 `put`은 `ValueError`를 던지고 캐시는 그대로다 — 순서 · 길이 · 값 · 통계 모두(`get`의 `None`이 "없음"이기 때문이다). `0` · `""` · `False`는 값이다.
8. `contains(key)`는 있는지만 본다. 순서도 통계도 바꾸지 않는다.
9. `remove(key)`는 지운 값을, 없으면 `None`을 돌려준다. 축출이 아니므로 `evictions`를 세지 않는다.
10. `keys_in_order()`는 키를 오래된 것부터 최근 것까지 돌려준다 — 앞에서부터 곧 버려질 차례다. `len(캐시)`와 그 길이는 언제나 같다.
11. `get` · `put` · `contains` · `remove`와 축출은 O(1)이다(평균) — 넷 모두 시간 테스트가 꽉 찬 큰 캐시에서 잰다. 맵의 값은 값이 아니라 노드이고, 순서는 `DoublyLinkedList`가 든다.

캐시를 쓰는 쪽 — `lru/problems.py`

12. `hit_ratio(capacity, accesses)`는 접근 순서 `accesses`를 용량 `capacity`의 `LRUCache`에 흘렸을 때의 적중률(`hits ÷ 전체 접근 수`, 0.0~1.0)을 돌려준다. `get`이 `None`이면 `put`한다. `accesses`가 비었으면 `0.0`이다.
13. `deduplicate_stream(capacity, stream)`은 최근에 **본** `capacity`개 안에 이미 있는 것을 버리고, 살아남은 것만 차례대로 돌려준다. 다시 본 것은 최근으로 갱신된다. `stream`이 비었으면 빈 리스트다.

요구사항 11의 "순서는 `DoublyLinkedList`가 든다"와 12 · 13의 "`LRUCache`를 쓴다"는 테스트가 가르지 않는다. 지키는지는 스스로 본다.

## 제약

- 키는 해시할 수 있는 값이다(정수 · 문자열 · 튜플). 값은 `None`이 아닌 아무 값이다.
- 용량은 1부터 10만까지, 테스트 하나의 연산 수는 30만까지다.
- 시간: 용량 10만의 꽉 찬 캐시에서 (가) `get` · `put` 20만 번, (나) `contains` · `remove` · 다시 `put` 5만 바퀴가 각각 10초 안에 끝나야 한다. O(1) 풀이는 각각 1초 남짓이다. 연산마다 줄이나 리스트를 훑으면 넘는다.
- 테스트 하나가 5초(시간 테스트는 20초) 안에 끝나지 않으면 실패한다. 줄에 고리가 생겨 훑기가 끝나지 않는 경우다.
- 표준 라이브러리 `collections.OrderedDict` · `functools.lru_cache`를 쓰지 않는다. 맵과 줄을 직접 엮는 것이 이 문제다(테스트가 가르지 않는다).

## 통과의 기준

`tests/`의 테스트가 전부 통과하면 된다. 실행은 `python -m pytest -q`이다.

- `test_linked_list.py` — 빈 줄 · 하나 · 가운데 · 처음 · 끝에서 빼기, 떼어낸 노드의 손 놓기. 줄을 앞뒤로 훑어 서로의 역순인지 본다.
- `test_lru_cache.py` — 용량과 축출 · `get`의 순서 갱신 · `contains` · `put`의 세 경우 · `None`을 거절한 뒤 그대로인 캐시 · `remove`, 그리고 같은 연산을 느린 모형에도 흘려 연산마다 견주는 대조(씨앗 고정).
- `test_cache_problems.py` — 글의 손 추적 예 · 정수 나눗셈 · 순차 스캔 0% · 창의 크기.
- `test_speed.py` — 큰 캐시에서의 시간(`get` · `put`, `contains` · `remove`, 적중률).
- `conftest.py` — 테스트마다 거는 시간 상한.

## 글과의 연결

이 문제는 [10-lru-cache](../../2-summary.md)의 `LRUCache`(TODO 1~6)와 문제 1 · 3(`hitRatio` · `deduplicateStream`)을 Python으로 옮긴 것이다. 정답은 [3-answer.md](../../3-answer.md)에 있다.

- 「구조」 맵의 값이 노드인 까닭, 꼬리표 두 개가 없애 주는 분기(정답 6 · 7번).
- 「동작 — 조회」 `get`은 읽기가 아니다 — 꺼내면서 맨 뒤로 옮긴다. `link_last`는 `tail.prev`를 먼저 읽는다(정답 9번).
- 「동작 — 추가와 축출」 `put`의 세 갈래, 맵과 줄 양쪽에서 지우기, 넣기 전에 버리기(정답 8 · 11번).
- 「문제 1 · 3」 `hits`를 캐시에 맡기기와 정수 나눗셈, `contains`가 아니라 `get`(정답 1 · 3번).
- 「장애 시나리오와 대처」 1 · 2번 — 순차 스캔에서 0%, 용량 하나 차이의 절벽(정답 10번).
