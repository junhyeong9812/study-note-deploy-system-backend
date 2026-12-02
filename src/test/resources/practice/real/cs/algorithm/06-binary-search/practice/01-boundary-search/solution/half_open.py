"""반열린 판 — 구간을 [low, high) 로 들고 간다. high 는 구간 밖이다.

values 는 오름차순으로 정렬된 시퀀스다(len 과 [] 만 쓴다). 정렬은 호출하는 쪽의 책임이다.
"""


def lower_bound(values, key):
    """key 이상인 첫 자리. 없으면 len(values).

    key 가 values 에 없어도 "넣을 자리"를 알려준다.
    """
    # 답이 될 수 있는 자리는 0 부터 len(values) 까지다. "전부 key 보다 작다"면 답은 끝(len)이므로
    # high 는 len 으로 시작한다 — len - 1 로 시작하면 그 경우를 잃는다.
    low, high = 0, len(values)
    while low < high:
        middle = low + (high - low) // 2
        if values[middle] < key:
            # middle 은 key 보다 작다. 답이 될 수 없으니 구간에서 뺀다.
            low = middle + 1
        else:
            # middle 은 답일 수 있다. 답 후보를 구간에서 빼면 안 되므로 middle - 1 이 아니라 middle 로 줄인다.
            high = middle
    # 전부 작았다면 low 가 저절로 len 까지 밀려 왔다 — "못 찾음"을 따로 처리하는 줄이 없다.
    return low


def upper_bound(values, key):
    """key 초과인 첫 자리. 없으면 len(values).

    upper_bound - lower_bound 가 key 의 개수다.
    """
    low, high = 0, len(values)
    while low < high:
        middle = low + (high - low) // 2
        # lower_bound 와 다른 곳은 이 부등호 하나다 — key 와 같은 것도 왼쪽(버릴 쪽)으로 본다.
        if values[middle] <= key:
            low = middle + 1
        else:
            high = middle
    return low


def find(values, key):
    """key 와 같은 원소 하나의 자리. 없으면 -1.

    같은 값이 여럿이면 어느 것이든 된다. lower_bound 로 파생한다.
    """
    position = lower_bound(values, key)
    # lower_bound 는 "넣을 자리"를 줄 뿐 "그 값이 있다"를 말하지 않는다. 그래서 한 번 더 확인한다.
    # 범위 검사가 먼저다 — key 가 모든 값보다 크면 position 이 len 이라 values[position] 이 범위 밖이다.
    if position < len(values) and values[position] == key:
        return position
    return -1


def first_true(low, high, predicate):
    """술어가 거짓에서 참으로 바뀌는 첫 자리를 [low, high] 에서 찾는다. 전부 거짓이면 high + 1.

    배열을 받지 않는다 — 자리의 범위와 술어만 받는다.
    술어는 단조여야 한다(거짓...거짓, 참...참). low <= high + 1 이어야 한다.
    """
    # lower_bound 와 같은 구조다. "values[middle] < key" 자리에 "not predicate(middle)" 이 들어갔을 뿐이다.
    # 답은 [low, high + 1] 안에 있으므로 반열린 구간의 끝을 high + 1 로 둔다. 술어는 끝에서 부르지 않는다.
    end = high + 1
    while low < end:
        # Python 의 정수는 넘치지 않지만 low + (end - low) // 2 로 쓴다 — 고정 폭 정수의 언어로 옮겨도 그대로 맞다.
        middle = low + (end - low) // 2
        if predicate(middle):
            end = middle
        else:
            low = middle + 1
    return low
