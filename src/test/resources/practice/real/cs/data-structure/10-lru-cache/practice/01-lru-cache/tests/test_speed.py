"""get · put · 축출이 O(1) 인가 — 큰 캐시에 많은 연산을 시간 상한 안에.

O(1) 풀이는 상한의 몇 분의 일 안에 끝난다. 상한은 느린 기계에서도 흔들리지 않게 넉넉히 둔다.
한 연산이라도 항목 수에 비례하면(줄을 훑어 키를 찾기 · 리스트에서 지우기 · 가장 오래된 것을 전부 훑어 고르기)
10만 개에서 연산마다 수만 칸을 보게 되어 상한을 넘는다. 넘는 순간 멈추므로 테스트가 끝없이 돌지 않는다.
"""

import random
import time

from lru.cache import LRUCache
from lru.problems import hit_ratio

CAPACITY = 100_000
OPERATIONS = 200_000
BUDGET_SECONDS = 10.0
CHECK_EVERY = 1_000
REMOVE_ROUNDS = 50_000  # 한 바퀴 = contains · remove · put 세 연산
TEST_SECONDS = 20  # conftest 의 테스트별 상한 — 위 상한보다 길게 둔다(상한을 넘는 쪽이 먼저 알맞은 메시지로 실패하게)


class Stopwatch:
    """상한을 넘으면 그 자리에서 실패시킨다."""

    def __init__(self, what):
        self.what = what
        self.started = time.perf_counter()

    def check(self, done):
        elapsed = time.perf_counter() - self.started
        assert elapsed <= BUDGET_SECONDS, (
            f"{self.what}: {done}번째 연산에서 이미 {elapsed:.1f}초 — 상한 {BUDGET_SECONDS:.0f}초. "
            "항목 수에 비례하는 연산이 섞였다(O(1) 이 아니다)"
        )


def test_get_and_put_on_a_full_cache_stay_constant_time():
    generator = random.Random(20261128)  # 씨앗을 고정한다
    cache = LRUCache(CAPACITY)
    stopwatch = Stopwatch(f"용량 {CAPACITY:,} 캐시에 put · get {OPERATIONS:,}번")
    for key in range(CAPACITY):
        cache.put(key, key)
        if key % CHECK_EVERY == 0:
            stopwatch.check(key)
    for step in range(OPERATIONS):
        key = generator.randrange(2 * CAPACITY)  # 절반쯤은 적중, 절반쯤은 미스 뒤 축출
        if cache.get(key) is None:
            cache.put(key, key)
        if step % CHECK_EVERY == 0:
            stopwatch.check(step)
    stopwatch.check(OPERATIONS)
    assert len(cache) == CAPACITY
    assert cache.hits + cache.misses == OPERATIONS
    assert cache.evictions == cache.misses, "꽉 찬 캐시에서는 미스마다 하나씩 버렸어야 한다"


def test_contains_and_remove_on_a_full_cache_stay_constant_time():
    generator = random.Random(20261130)
    cache = LRUCache(CAPACITY)
    for key in range(CAPACITY):
        cache.put(key, key)
    stopwatch = Stopwatch(f"용량 {CAPACITY:,} 캐시에 contains · remove · put {REMOVE_ROUNDS:,}바퀴")
    for step in range(REMOVE_ROUNDS):
        key = generator.randrange(CAPACITY)
        assert cache.contains(key), f"넣어 둔 키 {key} 가 없다고 한다"
        assert cache.remove(key) == key
        cache.put(key, key)  # 지운 자리를 다시 채운다 — 꽉 찬 상태를 유지한다
        if step % CHECK_EVERY == 0:
            stopwatch.check(step)
    stopwatch.check(REMOVE_ROUNDS)
    assert len(cache) == CAPACITY
    assert cache.evictions == 0, "지운 자리를 다시 채웠을 뿐인데 버렸다"


def test_hit_ratio_over_a_long_random_trace():
    generator = random.Random(20261129)
    accesses = [generator.randrange(5_000) for _ in range(OPERATIONS)]
    started = time.perf_counter()
    ratio = hit_ratio(1_000, accesses)
    elapsed = time.perf_counter() - started
    assert elapsed <= BUDGET_SECONDS, f"접근 {OPERATIONS:,}번의 적중률에 {elapsed:.1f}초 — 상한 {BUDGET_SECONDS:.0f}초"
    assert 0.1 < ratio < 0.4, f"키 5000 개 · 용량 1000 이면 적중률은 0.2 근처다 — {ratio}"
