"""닫힌 판 — 구간을 [low, high] 로 들고 간다. high 도 구간 안이다.

values 는 오름차순으로 정렬된 시퀀스다(len 과 [] 만 쓴다). 정렬은 호출하는 쪽의 책임이다.
하는 일은 반열린 판(half_open.py)과 같다. 다른 것은 구간을 들고 가는 방식이다.
"""


def lower_bound(values, key):
    """key 이상인 첫 자리. 없으면 len(values).

    답 후보를 따로 기억할 변수를 둔다.
    """
    raise NotImplementedError


def upper_bound(values, key):
    """key 초과인 첫 자리. 없으면 len(values)."""
    raise NotImplementedError


def find(values, key):
    """key 와 같은 원소 하나의 자리. 없으면 -1.

    lower_bound 를 쓰지 않고 직접 찾는다 — 비교 결과를 같다 · 작다 · 크다 세 갈래로 나눈다.
    """
    raise NotImplementedError


def first_true(low, high, predicate):
    """술어가 거짓에서 참으로 바뀌는 첫 자리를 [low, high] 에서 찾는다. 전부 거짓이면 high + 1.

    술어는 단조여야 한다(거짓...거짓, 참...참). low <= high + 1 이어야 한다.
    """
    raise NotImplementedError
