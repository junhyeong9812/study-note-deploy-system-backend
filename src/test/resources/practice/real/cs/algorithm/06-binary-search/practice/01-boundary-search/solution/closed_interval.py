"""닫힌 판 — 구간을 [low, high] 로 들고 간다. high 도 구간 안이다.

values 는 오름차순으로 정렬된 시퀀스다(len 과 [] 만 쓴다). 정렬은 호출하는 쪽의 책임이다.
하는 일은 반열린 판(half_open.py)과 같다. 다른 것은 구간을 들고 가는 방식이다.
"""


def lower_bound(values, key):
    """key 이상인 첫 자리. 없으면 len(values).

    답 후보를 따로 기억할 변수를 둔다.
    """
    low, high = 0, len(values) - 1
    # 아무것도 못 찾으면 len 이다 — "전부 key 보다 작다"는 뜻이고, 그때 넣을 자리는 끝이다.
    answer = len(values)
    while low <= high:
        middle = low + (high - low) // 2
        if values[middle] < key:
            low = middle + 1
        else:
            # middle 은 답 후보다. 기억해 두고 구간에서 뺀다.
            # high 가 구간 안이라 high = middle 로 두면 low == high == middle 일 때 구간이 줄지 않는다(무한 루프).
            answer = middle
            high = middle - 1
    # 끝나면 low 와 high 가 엇갈려 있다. 그 값으로 답을 복원하지 않고 기억해 둔 answer 를 돌려준다.
    return answer


def upper_bound(values, key):
    """key 초과인 첫 자리. 없으면 len(values)."""
    low, high = 0, len(values) - 1
    answer = len(values)
    while low <= high:
        middle = low + (high - low) // 2
        if values[middle] <= key:
            low = middle + 1
        else:
            answer = middle
            high = middle - 1
    return answer


def find(values, key):
    """key 와 같은 원소 하나의 자리. 없으면 -1.

    lower_bound 를 쓰지 않고 직접 찾는다 — 비교 결과를 같다 · 작다 · 크다 세 갈래로 나눈다.
    """
    low, high = 0, len(values) - 1
    while low <= high:
        middle = low + (high - low) // 2
        value = values[middle]
        if value == key:
            # 같으면 그 자리에서 끝난다 — 운이 좋으면 첫 비교에서 끝나는 것이 이 판의 이득이다.
            return middle
        if value < key:
            low = middle + 1
        else:
            high = middle - 1
    return -1


def first_true(low, high, predicate):
    """술어가 거짓에서 참으로 바뀌는 첫 자리를 [low, high] 에서 찾는다. 전부 거짓이면 high + 1.

    술어는 단조여야 한다(거짓...거짓, 참...참). low <= high + 1 이어야 한다.
    """
    # 전부 거짓이면 high + 1 이 답이다. 그 값을 처음부터 답 후보로 들고 간다.
    answer = high + 1
    while low <= high:
        middle = low + (high - low) // 2
        if predicate(middle):
            answer = middle
            high = middle - 1
        else:
            low = middle + 1
    return answer
