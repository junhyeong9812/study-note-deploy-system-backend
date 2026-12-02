"""반열린 판 — 구간을 [low, high) 로 들고 간다. high 는 구간 밖이다.

values 는 오름차순으로 정렬된 시퀀스다(len 과 [] 만 쓴다). 정렬은 호출하는 쪽의 책임이다.
"""


def lower_bound(values, key):
    """key 이상인 첫 자리. 없으면 len(values).

    key 가 values 에 없어도 "넣을 자리"를 알려준다.
    """
    raise NotImplementedError


def upper_bound(values, key):
    """key 초과인 첫 자리. 없으면 len(values).

    upper_bound - lower_bound 가 key 의 개수다.
    """
    raise NotImplementedError


def find(values, key):
    """key 와 같은 원소 하나의 자리. 없으면 -1.

    같은 값이 여럿이면 어느 것이든 된다. lower_bound 로 파생한다.
    """
    raise NotImplementedError


def first_true(low, high, predicate):
    """술어가 거짓에서 참으로 바뀌는 첫 자리를 [low, high] 에서 찾는다. 전부 거짓이면 high + 1.

    배열을 받지 않는다 — 자리의 범위와 술어만 받는다.
    술어는 단조여야 한다(거짓...거짓, 참...참). low <= high + 1 이어야 한다.
    """
    raise NotImplementedError
