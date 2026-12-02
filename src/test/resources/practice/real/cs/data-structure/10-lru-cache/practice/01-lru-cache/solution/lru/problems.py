"""캐시를 쓰는 쪽 — 적중률 시뮬레이션과 "최근 capacity 개" 기준 중복 제거."""

from lru.cache import LRUCache

SEEN = True


def hit_ratio(capacity, accesses):
    """접근 순서 accesses 를 용량 capacity 의 LRU 캐시에 흘렸을 때의 적중률(0.0~1.0). 비었으면 0.0."""
    if not accesses:
        return 0.0
    cache = LRUCache(capacity)
    for key in accesses:
        # 캐시를 쓰는 코드의 기본 모양: get 이 None 이면 put 한다.
        # 이미 있으면 get 이 순서를 이미 갱신했으므로 더 할 일이 없다.
        if cache.get(key) is None:
            cache.put(key, SEEN)
    # 적중 판정은 캐시의 일이다. 밖에서 따로 세면 규칙이 두 곳에 생긴다 — 캐시가 센 hits 를 읽는다.
    # / 는 실수 나눗셈이다. // 를 쓰면 적중률이 100% 가 아닌 한 0 이 된다.
    return cache.hits / len(accesses)


def deduplicate_stream(capacity, stream):
    """최근에 본 capacity 개 안에 이미 있는 것은 버리고, 살아남은 것만 차례대로 돌려준다."""
    seen = LRUCache(capacity)
    survivors = []
    for item in stream:
        # contains 가 아니라 get 이다. 다시 본 것은 "최근에 봤다"로 갱신되어야 창의 뜻이
        # "최근에 본 capacity 개"가 된다. contains 를 쓰면 "최근에 넣은 capacity 개"로 바뀐다.
        if seen.get(item) is not None:
            continue
        survivors.append(item)
        seen.put(item, SEEN)
    return survivors
