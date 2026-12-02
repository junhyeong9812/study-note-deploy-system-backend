"""LRU 캐시 — "어디 있나"(맵)와 "언제 썼나"(줄)를 겹쳐 찾기 · 넣기 · 버리기를 전부 O(1) 로 만든다."""

from lru.linked_list import DoublyLinkedList, Node


class LRUCache:
    """용량이 정해진 캐시. 꽉 차면 가장 오래 안 쓴 것을 버린다(축출).

    줄은 lru/linked_list.py 의 DoublyLinkedList 를 쓴다.
    """

    def __init__(self, capacity):
        """capacity 가 1 보다 작으면 ValueError."""
        raise NotImplementedError

    @property
    def capacity(self):
        """만들 때 정한 용량. 바뀌지 않는다."""
        raise NotImplementedError

    @property
    def hits(self):
        """get 이 값을 찾은 횟수."""
        raise NotImplementedError

    @property
    def misses(self):
        """get 이 값을 못 찾은 횟수."""
        raise NotImplementedError

    @property
    def evictions(self):
        """자리를 만들려고 캐시가 스스로 버린 횟수. remove 로 지운 것은 세지 않는다."""
        raise NotImplementedError

    def __len__(self):
        """지금 든 항목의 수."""
        raise NotImplementedError

    def get(self, key):
        """key 의 값. 없으면 None.

        읽기가 아니다 — 찾으면 그 키를 "가장 최근"으로 옮기고, 찾든 못 찾든 통계를 센다.
        """
        raise NotImplementedError

    def put(self, key, value):
        """key 에 value 를 넣는다. 이미 있으면 값을 바꾸고 "가장 최근"으로 옮긴다.

        새 키인데 꽉 찼으면 가장 오래 안 쓴 것을 먼저 버리고 넣는다. value 가 None 이면 ValueError.
        """
        raise NotImplementedError

    def contains(self, key):
        """key 가 있는가. 순서도 통계도 바꾸지 않는다."""
        raise NotImplementedError

    def remove(self, key):
        """key 를 지우고 그 값을 돌려준다. 없으면 None. 축출이 아니므로 evictions 를 세지 않는다."""
        raise NotImplementedError

    def keys_in_order(self):
        """키를 오래된 것부터 최근 것까지 — 앞에서부터 곧 버려질 차례다."""
        raise NotImplementedError
