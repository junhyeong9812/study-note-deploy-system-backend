"""줄(lru/linked_list.py) — 꼬리표 노드 · 링크 네 줄 · 떼어낸 노드의 손 놓기.

assert_sound 가 앞으로 훑은 것과 뒤로 훑은 것이 서로의 역순인지 본다.
prev 를 제대로 잇지 않는 줄도 앞으로만 훑으면 멀쩡해 보이기 때문이다.
"""

from lru.linked_list import DoublyLinkedList, Node


def assert_sound(order, expected_keys):
    """줄을 앞뒤로 훑어 expected_keys 와 같은지, 링크가 서로 맞물리는지 본다. 고리가 있으면 멈춘다."""
    limit = len(expected_keys) + 1
    forward = []
    current = order.head.next
    while current is not order.tail:
        assert current is not None, f"앞으로 훑다가 None 을 만났다 — 줄이 끊겼다(여기까지 {forward})"
        assert current.next is not None, f"키 {current.key!r} 의 next 가 None 이다 — 줄이 끊겼다"
        assert current.next.prev is current, f"키 {current.key!r} 의 다음 노드가 이 노드를 prev 로 가리키지 않는다"
        forward.append(current.key)
        assert len(forward) <= limit, f"앞으로 {limit}칸 넘게 훑었다 — 고리가 생겼다({forward})"
        current = current.next
    backward = []
    current = order.tail.prev
    while current is not order.head:
        assert current is not None, f"뒤로 훑다가 None 을 만났다 — prev 가 이어져 있지 않다(여기까지 {backward})"
        backward.append(current.key)
        assert len(backward) <= limit, f"뒤로 {limit}칸 넘게 훑었다 — 뒤쪽에 고리가 생겼다({backward})"
        current = current.prev
    assert forward == list(expected_keys), f"앞으로 훑은 차례 {forward}, 기대 {list(expected_keys)}"
    assert backward == forward[::-1], f"뒤로 훑은 것 {backward} 이 앞으로 훑은 것 {forward} 의 역순이 아니다"


def linked(*keys):
    """keys 를 차례로 link_last 한 줄과 노드들."""
    order = DoublyLinkedList()
    nodes = {key: Node(key, f"value-{key}") for key in keys}
    for key in keys:
        order.link_last(nodes[key])
    return order, nodes


def test_empty_list_links_the_two_sentinels_to_each_other():
    order = DoublyLinkedList()
    assert order.head.next is order.tail, "빈 줄은 head.next 가 tail 이다"
    assert order.tail.prev is order.head, "빈 줄은 tail.prev 가 head 다"
    assert order.head.key is None and order.tail.key is None, "꼬리표는 키를 담지 않는다"
    assert order.oldest() is None, "빈 줄의 oldest() 는 None 이다"
    assert list(order) == [], "빈 줄을 훑으면 아무것도 안 나온다 — 꼬리표는 나오지 않는다"


def test_link_last_appends_in_order_and_keeps_both_directions():
    order, _ = linked("a", "b", "c")
    assert_sound(order, ["a", "b", "c"])
    assert [node.key for node in order] == ["a", "b", "c"], "훑기는 오래된 것부터다"


def test_single_node_is_both_oldest_and_newest():
    order, nodes = linked("only")
    assert order.head.next is nodes["only"] and order.tail.prev is nodes["only"]
    assert order.oldest() is nodes["only"]


def test_oldest_is_the_first_linked_node():
    order, nodes = linked("a", "b", "c")
    assert order.oldest() is nodes["a"]


def test_unlink_middle_first_and_last():
    order, nodes = linked("a", "b", "c", "d")
    order.unlink(nodes["b"])
    assert_sound(order, ["a", "c", "d"])
    order.unlink(nodes["a"])
    assert_sound(order, ["c", "d"])
    assert order.oldest() is nodes["c"], "맨 앞을 뗐으면 그다음이 가장 오래된 것이다"
    order.unlink(nodes["d"])
    assert_sound(order, ["c"])


def test_unlinking_the_only_node_returns_to_the_empty_state():
    order, nodes = linked("only")
    order.unlink(nodes["only"])
    assert order.head.next is order.tail and order.tail.prev is order.head, (
        "다 떼어내면 꼬리표 둘이 다시 서로를 가리켜야 한다"
    )
    assert order.oldest() is None


def test_unlinked_node_lets_go_of_its_neighbours():
    # 떼어낸 노드가 이웃을 붙들고 있으면, 그 노드 하나만 남아 있어도 줄 전체가 메모리에서 풀려나지 않는다.
    order, nodes = linked("a", "b", "c")
    order.unlink(nodes["b"])
    assert nodes["b"].prev is None, "떼어낸 노드의 prev 가 아직 이웃을 가리킨다"
    assert nodes["b"].next is None, "떼어낸 노드의 next 가 아직 이웃을 가리킨다"


def test_unlink_then_link_last_moves_a_node_to_the_back():
    order, nodes = linked("a", "b", "c")
    order.unlink(nodes["a"])
    order.link_last(nodes["a"])
    assert_sound(order, ["b", "c", "a"])
    assert nodes["a"].value == "value-a", "옮겨도 노드의 값은 그대로다"


def test_link_last_onto_a_non_empty_list_keeps_the_old_last_reachable():
    # link_last 가 tail.prev 를 먼저 바꾸면 원래 마지막 노드로 가는 길을 잃는다 — 뒤로 훑으면 드러난다.
    order, nodes = linked("a", "b")
    order.link_last(Node("c"))
    assert_sound(order, ["a", "b", "c"])
    assert nodes["b"].next.key == "c" and order.tail.prev.prev is nodes["b"]


def test_many_moves_keep_the_list_sound():
    keys = list(range(20))
    order, nodes = linked(*keys)
    expected = list(keys)
    for step in range(200):
        key = (step * 7) % 20
        order.unlink(nodes[key])
        order.link_last(nodes[key])
        expected.remove(key)
        expected.append(key)
        assert_sound(order, expected)
