"""캐시(lru/cache.py) — get 은 읽기가 아니다 · 축출은 맵과 줄 양쪽에서 · 용량만큼은 담긴다.

맨 아래 대조 테스트는 같은 연산을 느리지만 뻔한 모형(SlowModel)에도 흘려 매번 결과를 견준다.
"""

import random

import pytest

from lru.cache import LRUCache


def filled(capacity, *keys):
    cache = LRUCache(capacity)
    for key in keys:
        cache.put(key, f"value-{key}")
    return cache


def statistics(cache):
    return (cache.hits, cache.misses, cache.evictions)


# --- 만들기 ---------------------------------------------------------------------------------


@pytest.mark.parametrize("capacity", [0, -1])
def test_capacity_below_one_is_rejected(capacity):
    with pytest.raises(ValueError):
        LRUCache(capacity)


def test_new_cache_is_empty():
    cache = LRUCache(3)
    assert cache.capacity == 3
    assert len(cache) == 0
    assert cache.keys_in_order() == []
    assert statistics(cache) == (0, 0, 0), "새 캐시의 hits · misses · evictions 는 0 이다"


# --- 용량과 축출 -----------------------------------------------------------------------------


def test_fills_exactly_to_capacity_before_evicting():
    # 용량 3 에 셋을 넣었을 때 벌써 하나를 버리면(부등호 하나 차이) 용량 3 짜리가 2 개만 담는다.
    cache = filled(3, 1, 2, 3)
    assert len(cache) == 3, "용량만큼은 담겨야 한다"
    assert cache.evictions == 0, "자리가 있었는데 버렸다"
    assert cache.keys_in_order() == [1, 2, 3]


def test_putting_a_new_key_into_a_full_cache_evicts_the_oldest():
    cache = filled(3, 1, 2, 3)
    cache.put(4, "value-4")
    assert cache.keys_in_order() == [2, 3, 4], "가장 오래 안 쓴 1 이 버려져야 한다"
    assert len(cache) == 3
    assert cache.evictions == 1
    assert cache.get(1) is None, "버린 키를 get 하면 없어야 한다"


def test_capacity_one_keeps_only_the_last_key():
    cache = filled(1, "a", "b", "c")
    assert cache.keys_in_order() == ["c"]
    assert cache.evictions == 2


def test_eviction_removes_the_key_from_both_index_and_order():
    # 줄에서만 떼면 맵에 유령이 남고(contains 가 참, 영영 축출되지 않음),
    # 맵에서만 지우면 keys_in_order 가 len 보다 길어진다. 매 put 마다 둘을 견준다.
    cache = LRUCache(3)
    for key in range(100):
        cache.put(key, f"value-{key}")
        assert len(cache) == len(cache.keys_in_order()), f"len 과 줄 길이가 어긋났다 (key={key})"
        assert len(cache) <= 3, f"용량 3 을 넘었다: {len(cache)} (key={key})"
        if key >= 3:
            assert not cache.contains(key - 3), f"버린 키 {key - 3} 가 아직 있다고 한다"
    assert cache.keys_in_order() == [97, 98, 99]
    assert cache.evictions == 97


# --- get 은 읽기가 아니다 ------------------------------------------------------------------------


def test_get_moves_the_key_to_most_recent():
    cache = filled(3, 1, 2, 3)
    assert cache.get(1) == "value-1"
    assert cache.keys_in_order() == [2, 3, 1], "get 한 키가 맨 뒤(가장 최근)로 가지 않았다"


def test_get_decides_who_is_evicted_next():
    cache = filled(3, 1, 2, 3)
    cache.get(1)
    cache.put(4, "value-4")
    assert cache.contains(1), "방금 get 한 1 이 버려졌다 — get 이 순서를 갱신하지 않는다"
    assert not cache.contains(2), "가장 오래 안 쓴 것은 2 였다"


def test_get_of_missing_key_returns_none_and_changes_nothing_but_misses():
    cache = filled(3, 1, 2)
    assert cache.get(9) is None
    assert cache.keys_in_order() == [1, 2], "없는 키의 get 이 순서를 바꿨다"
    assert statistics(cache) == (0, 1, 0)


def test_hits_and_misses_count_every_get():
    cache = filled(2, "a", "b")
    for key in ["a", "x", "b", "a", "y", "y"]:
        cache.get(key)
    assert cache.hits == 3, "a · b · a 세 번 찾았다"
    assert cache.misses == 3, "x · y · y 세 번 못 찾았다"


def test_falsy_value_is_still_a_hit():
    # 0 · "" · False 도 값이다. "없음"은 None 하나뿐이다.
    cache = LRUCache(3)
    cache.put("zero", 0)
    cache.put("empty", "")
    cache.put("false", False)
    assert cache.get("zero") == 0 and cache.get("empty") == "" and cache.get("false") is False
    assert cache.hits == 3 and cache.misses == 0


# --- contains 는 보기만 한다 -------------------------------------------------------------------


def test_contains_changes_neither_order_nor_statistics():
    cache = filled(3, 1, 2, 3)
    assert cache.contains(1) and not cache.contains(9)
    assert cache.keys_in_order() == [1, 2, 3], "contains 가 순서를 바꿨다 — 봤다고 썼다고 치지 않는다"
    assert statistics(cache) == (0, 0, 0), "contains 가 통계를 바꿨다"


# --- put 의 세 경우 ------------------------------------------------------------------------------


def test_put_existing_key_replaces_value_and_moves_it_to_most_recent():
    cache = filled(3, 1, 2, 3)
    cache.put(1, "new")
    assert cache.keys_in_order() == [2, 3, 1], "이미 있는 키를 put 하면 맨 뒤로 가야 한다"
    assert len(cache) == 3, "이미 있는 키를 put 했는데 항목 수가 바뀌었다"
    assert cache.evictions == 0, "이미 있는 키를 put 했는데 무언가를 버렸다"
    assert cache.get(1) == "new", "값이 바뀌지 않았다"


def test_put_existing_key_into_full_cache_does_not_evict():
    cache = filled(2, 1, 2)
    cache.put(1, "again")
    assert cache.keys_in_order() == [2, 1]
    assert cache.evictions == 0


@pytest.mark.parametrize(
    "case, capacity, keys, key",
    [
        ("full_cache_new_key", 3, [1, 2, 3], 4),
        ("full_cache_existing_key", 3, [1, 2, 3], 1),
        ("cache_with_room", 3, [1, 2], 9),
    ],
)
def test_put_none_value_is_rejected_and_leaves_cache_unchanged(case, capacity, keys, key):
    # 던지기 전에 축출 · 이동 · 통계를 이미 바꿨다면 예외가 나도 캐시는 망가진 채다. 검사는 바꾸기 전에 한다.
    cache = filled(capacity, *keys)
    cache.get(keys[-1])  # 맨 뒤의 키를 쓴다 — 있는 키(1)는 가장 오래된 자리에 남아, 옮겨지면 순서가 바뀐다
    cache.get("missing")
    before = (cache.keys_in_order(), len(cache), statistics(cache))
    with pytest.raises(ValueError):
        cache.put(key, None)
    after = (cache.keys_in_order(), len(cache), statistics(cache))
    assert after == before, f"{case}: put({key}, None) 이 던지기 전에 (순서, 길이, 통계) 를 바꿨다 {before} → {after}"
    for existing in keys:
        assert cache.contains(existing), f"{case}: 있던 키 {existing} 가 사라졌다"
    for existing in keys:
        assert cache.get(existing) == f"value-{existing}", f"{case}: 키 {existing} 의 값이 바뀌었다"


# --- remove 는 축출이 아니다 ---------------------------------------------------------------------


def test_remove_deletes_from_both_sides_and_is_not_an_eviction():
    cache = filled(3, 1, 2, 3)
    assert cache.remove(2) == "value-2"
    assert cache.keys_in_order() == [1, 3]
    assert len(cache) == 2
    assert not cache.contains(2)
    assert cache.evictions == 0, "사용자가 지운 것을 축출로 셌다"


def test_remove_missing_key_returns_none():
    cache = filled(2, 1)
    assert cache.remove(9) is None
    assert cache.keys_in_order() == [1]


def test_remove_frees_a_slot():
    cache = filled(2, 1, 2)
    cache.remove(1)
    cache.put(3, "value-3")
    assert cache.keys_in_order() == [2, 3], "자리가 비었는데 버렸다"
    assert cache.evictions == 0


def test_any_hashable_key_works():
    cache = LRUCache(2)
    cache.put(("user", 7), "profile")
    cache.put("page:/home", "html")
    assert cache.get(("user", 7)) == "profile"
    assert cache.keys_in_order() == ["page:/home", ("user", 7)]


# --- 느린 모형과의 대조 ---------------------------------------------------------------------------


class SlowModel:
    """같은 계약을 파이썬 리스트 하나로 뻔하게 — 느리지만(O(n)) 틀리기 어려운 모형."""

    def __init__(self, capacity):
        self.capacity = capacity
        self.entries = []  # (키, 값) — 앞이 가장 오래된 것
        self.hits = self.misses = self.evictions = 0

    def position(self, key):
        for position, (entry_key, _) in enumerate(self.entries):
            if entry_key == key:
                return position
        return None

    def get(self, key):
        position = self.position(key)
        if position is None:
            self.misses += 1
            return None
        self.hits += 1
        entry = self.entries.pop(position)
        self.entries.append(entry)
        return entry[1]

    def put(self, key, value):
        position = self.position(key)
        if position is not None:
            self.entries.pop(position)
        elif len(self.entries) == self.capacity:
            self.entries.pop(0)
            self.evictions += 1
        self.entries.append((key, value))

    def remove(self, key):
        position = self.position(key)
        return None if position is None else self.entries.pop(position)[1]

    def keys_in_order(self):
        return [key for key, _ in self.entries]


@pytest.mark.parametrize("capacity", [1, 2, 3, 5])
def test_matches_the_slow_model_operation_by_operation(capacity):
    generator = random.Random(20261128 + capacity)  # 씨앗을 고정한다 — 실패가 매번 같은 곳에서 난다
    cache, model = LRUCache(capacity), SlowModel(capacity)
    for step in range(3000):
        operation = generator.choice(["get", "get", "put", "put", "remove", "contains"])
        key = generator.randrange(8)
        where = f"(용량 {capacity}, {step}번째 연산 {operation}({key}))"
        if operation == "get":
            assert cache.get(key) == model.get(key), f"get 의 값이 다르다 {where}"
        elif operation == "put":
            cache.put(key, step)
            model.put(key, step)
        elif operation == "remove":
            assert cache.remove(key) == model.remove(key), f"remove 의 값이 다르다 {where}"
        else:
            assert cache.contains(key) == (model.position(key) is not None), f"contains 가 다르다 {where}"
        assert cache.keys_in_order() == model.keys_in_order(), f"순서가 다르다 {where}"
        assert len(cache) == len(model.entries), f"len 이 다르다 {where}"
        assert statistics(cache) == (model.hits, model.misses, model.evictions), (
            f"(hits, misses, evictions) 가 다르다 {where}"
        )
