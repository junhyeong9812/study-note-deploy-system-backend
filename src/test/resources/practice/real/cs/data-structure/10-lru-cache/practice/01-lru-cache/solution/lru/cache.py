"""LRU 캐시 — "어디 있나"(맵)와 "언제 썼나"(줄)를 겹쳐 찾기 · 넣기 · 버리기를 전부 O(1) 로 만든다."""

from lru.linked_list import DoublyLinkedList, Node


class LRUCache:
    """용량이 정해진 캐시. 꽉 차면 가장 오래 안 쓴 것을 버린다(축출).

    맵의 값은 값(value)이 아니라 노드다 — 키로 노드를 O(1) 에 쥐면 줄에서 빼고 끼우는 것도 O(1) 이다.
    불변식: 맵에 있는 키의 집합과 줄에 있는 키의 집합이 정확히 같다.
    """

    def __init__(self, capacity):
        if capacity < 1:
            raise ValueError(f"용량은 1 이상이어야 한다: {capacity}")
        self._capacity = capacity
        self._index = {}
        self._order = DoublyLinkedList()
        self._hits = 0
        self._misses = 0
        self._evictions = 0

    @property
    def capacity(self):
        """만들 때 정한 용량. 바뀌지 않는다."""
        return self._capacity

    @property
    def hits(self):
        """get 이 값을 찾은 횟수."""
        return self._hits

    @property
    def misses(self):
        """get 이 값을 못 찾은 횟수."""
        return self._misses

    @property
    def evictions(self):
        """자리를 만들려고 캐시가 스스로 버린 횟수. remove 로 지운 것은 세지 않는다."""
        return self._evictions

    def __len__(self):
        return len(self._index)

    def get(self, key):
        """key 의 값. 없으면 None.

        읽기가 아니다 — 찾으면 그 키를 "가장 최근"으로 옮기고, 찾든 못 찾든 통계를 센다.
        """
        node = self._index.get(key)
        if node is None:
            self._misses += 1
            return None
        self._hits += 1
        # LRU 의 정의가 "최근에 쓴 것을 남긴다"이므로, 썼다는 것을 줄의 자리로 기록한다.
        self._order.unlink(node)
        self._order.link_last(node)
        return node.value

    def put(self, key, value):
        """key 에 value 를 넣는다. 이미 있으면 값을 바꾸고 "가장 최근"으로 옮긴다.

        새 키인데 꽉 찼으면 가장 오래 안 쓴 것을 먼저 버리고 넣는다. value 가 None 이면 ValueError.
        """
        if value is None:
            # get 이 None 으로 "없음"을 말하므로, None 값을 받으면 있는 것과 없는 것을 가를 수 없다.
            raise ValueError("값으로 None 을 넣을 수 없다 — get 의 None 은 '없음'이다")
        node = self._index.get(key)
        if node is not None:
            # 경우 1 — 있는 키: 값만 바꾸고 맨 뒤로. 축출도 통계 변화도 없다.
            node.value = value
            self._order.unlink(node)
            self._order.link_last(node)
            return
        if len(self._index) == self._capacity:
            # 경우 3 — 새 키, 꽉 참: 넣기 "전에" 버린다(넣고 나서 버리면 한순간 용량 + 1 개가 된다).
            # 넣기 전에 세므로 == 가 맞다. 넣은 뒤에 세는 쪽이라면 > 가 맞다 — 세는 시점이 부호를 정한다.
            self._evict_oldest()
        # 경우 2 — 새 키, 자리 있음: 노드를 만들어 맵과 줄 양쪽에 넣는다.
        node = Node(key, value)
        self._index[key] = node
        self._order.link_last(node)

    def contains(self, key):
        """key 가 있는가. 순서도 통계도 바꾸지 않는다 — 봤다고 "썼다"고 치지 않는다."""
        return key in self._index

    def remove(self, key):
        """key 를 지우고 그 값을 돌려준다. 없으면 None. 축출이 아니므로 evictions 를 세지 않는다."""
        node = self._index.pop(key, None)
        if node is None:
            return None
        self._order.unlink(node)
        return node.value

    def keys_in_order(self):
        """키를 오래된 것부터 최근 것까지 — 앞에서부터 곧 버려질 차례다."""
        return [node.key for node in self._order]

    def _evict_oldest(self):
        oldest = self._order.oldest()
        # 맵과 줄 양쪽에서 지운다. 줄에서만 떼면 맵에 유령이 남아 영영 축출되지 않고,
        # 맵에서만 지우면 다음 축출이 빈 방을 치우고 끝나 용량을 넘는다. 어느 쪽도 예외 없이 조용히 어긋난다.
        del self._index[oldest.key]
        self._order.unlink(oldest)
        self._evictions += 1
