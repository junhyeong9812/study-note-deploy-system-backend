"""줄 — 꼬리표(센티널) 노드 둘을 양 끝에 둔 이중 연결 리스트.

head.next 가 가장 오래 안 쓴 것, tail.prev 가 가장 최근에 쓴 것이다.
노드를 손에 쥐고 있으면 줄 어디서든 O(1) 에 빼고(unlink) 맨 뒤에 끼운다(link_last).
"""


class Node:
    """줄의 한 칸 — 키 · 값 · 앞(prev) · 뒤(next)."""

    def __init__(self, key=None, value=None):
        # 축출할 때 줄에서 고른 노드를 맵에서도 지우려면 키를 알아야 한다. 그래서 노드가 키를 든다.
        self.key = key
        self.value = value
        self.prev = None
        self.next = None


class DoublyLinkedList:
    """꼬리표 노드 head · tail 을 양 끝에 둔 이중 연결 리스트.

    head 와 tail 은 키 · 값이 없는 노드이고 바뀌지 않는다. 빈 줄은 head.next 가 tail, tail.prev 가 head 다.
    """

    def __init__(self):
        self.head = Node()
        self.tail = Node()
        # 꼬리표 둘을 서로 잇는다. 이제 실제 노드는 언제나 앞뒤 이웃을 갖는다 —
        # unlink 와 link_last 에 "비었나 · 첫 노드인가 · 끝 노드인가" 분기가 하나도 없는 까닭이다.
        self.head.next = self.tail
        self.tail.prev = self.head

    def link_last(self, node):
        """줄에 없는 node 를 맨 뒤(tail 바로 앞) = "방금 씀" 자리에 끼운다. O(1)."""
        # tail.prev(지금의 마지막)를 먼저 읽어 node 에 담은 뒤에 tail.prev 를 갈아 끼운다.
        # 차례를 뒤집으면 원래 마지막 노드로 가는 길을 잃는다.
        node.prev = self.tail.prev
        node.next = self.tail
        self.tail.prev.next = node
        self.tail.prev = node

    def unlink(self, node):
        """줄에 있는 node 를 빼낸다. 빼낸 node 는 앞뒤를 놓는다(prev · next 가 None). O(1)."""
        # 앞 두 줄이 이웃끼리 직접 잇는다. 노드를 이미 쥐고 있어서 훑지 않는다.
        node.prev.next = node.next
        node.next.prev = node.prev
        # 뒤 두 줄이 떼어낸 노드의 손을 놓는다. 놓지 않으면 바깥에서 이 노드 하나만 붙들어도
        # 이웃, 이웃의 이웃이 줄줄이 메모리에 남는다.
        node.prev = None
        node.next = None

    def oldest(self):
        """가장 오래된 노드(head.next). 줄이 비었으면 None."""
        first = self.head.next
        return None if first is self.tail else first

    def __iter__(self):
        """노드를 오래된 것부터 최근 것까지 차례로 준다. 꼬리표는 주지 않는다."""
        current = self.head.next
        while current is not self.tail:
            yield current
            current = current.next
