"""줄 — 꼬리표(센티널) 노드 둘을 양 끝에 둔 이중 연결 리스트.

head.next 가 가장 오래 안 쓴 것, tail.prev 가 가장 최근에 쓴 것이다.
노드를 손에 쥐고 있으면 줄 어디서든 O(1) 에 빼고(unlink) 맨 뒤에 끼운다(link_last).
"""


class Node:
    """줄의 한 칸 — 키 · 값 · 앞(prev) · 뒤(next)."""

    def __init__(self, key=None, value=None):
        self.key = key
        self.value = value
        self.prev = None
        self.next = None


class DoublyLinkedList:
    """꼬리표 노드 head · tail 을 양 끝에 둔 이중 연결 리스트.

    head 와 tail 은 키 · 값이 없는 노드이고 바뀌지 않는다. 빈 줄은 head.next 가 tail, tail.prev 가 head 다.
    """

    def __init__(self):
        raise NotImplementedError

    def link_last(self, node):
        """줄에 없는 node 를 맨 뒤(tail 바로 앞) = "방금 씀" 자리에 끼운다. O(1)."""
        raise NotImplementedError

    def unlink(self, node):
        """줄에 있는 node 를 빼낸다. 빼낸 node 는 앞뒤를 놓는다(prev · next 가 None). O(1)."""
        raise NotImplementedError

    def oldest(self):
        """가장 오래된 노드(head.next). 줄이 비었으면 None."""
        raise NotImplementedError

    def __iter__(self):
        """노드를 오래된 것부터 최근 것까지 차례로 준다. 꼬리표는 주지 않는다."""
        raise NotImplementedError
