"""캐시를 쓰는 쪽 — 적중률 시뮬레이션과 "최근 capacity 개" 기준 중복 제거.

둘 다 lru/cache.py 의 LRUCache 를 쓴다.
"""

from lru.cache import LRUCache


def hit_ratio(capacity, accesses):
    """접근 순서 accesses 를 용량 capacity 의 LRU 캐시에 흘렸을 때의 적중률(0.0~1.0). 비었으면 0.0."""
    raise NotImplementedError


def deduplicate_stream(capacity, stream):
    """최근에 본 capacity 개 안에 이미 있는 것은 버리고, 살아남은 것만 차례대로 돌려준다."""
    raise NotImplementedError
