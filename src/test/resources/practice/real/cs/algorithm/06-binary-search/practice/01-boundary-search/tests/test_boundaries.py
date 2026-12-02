"""경계가 맞는가 — 빈 배열 · 전부 작음 · 전부 큼 · 중복, 그리고 작은 길이와 키를 전부 도는 대조.

정답은 앞에서부터 세는 느린 방법으로 따로 구한다(아래 expected_*). 탐색은 그것과 같은 자리를 내야 한다.
"""

from counted import CountedPredicate, CountedSequence

EXAMPLE = [10, 20, 20, 20, 30, 40, 50]


def loop_guarded(values):
    """읽기 상한을 넉넉히(선형보다 크게) 둔 시퀀스 — 여기서 걸리면 구간이 줄지 않는 것이다."""
    return CountedSequence(
        values,
        read_limit=10 * len(values) + 50,
        limit_reason="구간이 줄지 않고 있다(무한 루프). 답 후보를 남기는 판과 버리는 판의 갱신식을 섞지 않았는지 본다",
    )


def loop_guarded_predicate(threshold, low, high):
    return CountedPredicate(
        threshold,
        low,
        high,
        call_limit=10 * (high - low + 1) + 50,
        limit_reason="구간이 줄지 않고 있다(무한 루프)",
    )


def assert_valid_position(position, values, call):
    """find 가 돌려준 자리를 인덱스로 쓰기 전에 본다 — -1 이거나 0 <= 자리 < len 이어야 한다.

    Python 은 values[-2] 를 뒤에서 두 번째로 읽으므로, 이 검사 없이 values[자리] 로 견주면 음수 자리가 통과한다.
    """
    assert position == -1 or 0 <= position < len(values), (
        f"{call} = {position} — 돌려준 자리는 -1 이거나 0 이상 {len(values)} 미만이어야 한다"
    )


def expected_lower_bound(values, key):
    return sum(1 for value in values if value < key)


def expected_upper_bound(values, key):
    return sum(1 for value in values if value <= key)


def sorted_shapes(length):
    """길이 length 의 정렬된 배열 두 가지 — 값이 모두 다른 것(짝수)과 같은 값이 세 개씩 붙은 것."""
    distinct = [2 * position for position in range(length)]
    with_duplicates = [2 * (position // 3) for position in range(length)]
    return [distinct, with_duplicates]


# --- 글의 예: [10, 20, 20, 20, 30, 40, 50] -------------------------------------------------


def test_example_from_the_note_lower_and_upper_bound_of_20(search):
    assert search.lower_bound(loop_guarded(EXAMPLE), 20) == 1, "20 이상인 첫 자리는 1 이다"
    assert search.upper_bound(loop_guarded(EXAMPLE), 20) == 4, "20 초과인 첫 자리는 4 다"


def test_upper_minus_lower_is_the_count_of_key(search):
    for key, count in [(10, 1), (20, 3), (25, 0), (50, 1), (60, 0)]:
        lower = search.lower_bound(loop_guarded(EXAMPLE), key)
        upper = search.upper_bound(loop_guarded(EXAMPLE), key)
        assert upper - lower == count, f"key={key}: upper({upper}) - lower({lower}) 가 개수 {count} 가 아니다"


def test_lower_bound_of_missing_key_is_the_insert_position(search):
    assert search.lower_bound(loop_guarded(EXAMPLE), 25) == 4, "25 는 없지만 넣을 자리는 4 다"


# --- 경계: 빈 배열 · 하나 · 전부 작음 · 전부 큼 · 전부 같음 ------------------------------


def test_empty_values(search):
    assert search.lower_bound(loop_guarded([]), 7) == 0, "빈 배열의 lower_bound 는 0 이다"
    assert search.upper_bound(loop_guarded([]), 7) == 0, "빈 배열의 upper_bound 는 0 이다"
    assert search.find(loop_guarded([]), 7) == -1, "빈 배열에서는 아무것도 못 찾는다"


def test_single_value(search):
    for key, lower, upper, found in [(4, 0, 0, -1), (5, 0, 1, 0), (6, 1, 1, -1)]:
        assert search.lower_bound(loop_guarded([5]), key) == lower, f"[5] 에서 lower_bound({key})"
        assert search.upper_bound(loop_guarded([5]), key) == upper, f"[5] 에서 upper_bound({key})"
        assert search.find(loop_guarded([5]), key) == found, f"[5] 에서 find({key})"


def test_key_larger_than_every_value_returns_length(search):
    # 처음 high 를 len - 1 로 잡은 반열린 판은 여기서 len - 1 을 낸다.
    values = [1, 3, 5, 7]
    assert search.lower_bound(loop_guarded(values), 100) == 4, "전부 작으면 답은 끝(len)이다"
    assert search.upper_bound(loop_guarded(values), 100) == 4, "전부 작으면 답은 끝(len)이다"


def test_find_of_key_larger_than_every_value_checks_range_first(search):
    # lower_bound 가 len 을 돌려주는 자리다. 값 확인을 먼저 하면 범위 밖을 읽는다.
    assert search.find(loop_guarded([1, 3, 5, 7]), 100) == -1


def test_key_smaller_than_every_value_returns_zero(search):
    values = [1, 3, 5, 7]
    assert search.lower_bound(loop_guarded(values), -100) == 0
    assert search.upper_bound(loop_guarded(values), -100) == 0
    assert search.find(loop_guarded(values), -100) == -1


def test_all_values_equal(search):
    values = [9] * 8
    assert search.lower_bound(loop_guarded(values), 9) == 0, "같은 값 구간의 첫 자리"
    assert search.upper_bound(loop_guarded(values), 9) == 8, "같은 값 구간의 바로 다음 자리"
    position = search.find(loop_guarded(values), 9)
    assert_valid_position(position, values, "find([9] * 8, 9)")
    assert position != -1 and values[position] == 9, f"find([9] * 8, 9) = {position} — 있는 값이다"


def test_find_reports_missing_key_between_values(search):
    # lower_bound 가 준 자리에 다른 값이 있다 — "정말 그 값인가"를 묻지 않으면 없는 값을 찾았다고 답한다.
    assert search.find(loop_guarded([0, 2, 4, 6, 8, 10, 12]), 5) == -1


# --- 작은 길이와 키를 전부 대조한다(길이 0~40 · 키 -1~2n+1) -------------------------------


def test_lower_bound_matches_counting_for_every_small_case(search):
    for length in range(41):
        for values in sorted_shapes(length):
            for key in range(-1, 2 * length + 2):
                actual = search.lower_bound(loop_guarded(values), key)
                expected = expected_lower_bound(values, key)
                assert actual == expected, f"lower_bound({values}, {key}) = {actual}, 기대 {expected}"


def test_upper_bound_matches_counting_for_every_small_case(search):
    for length in range(41):
        for values in sorted_shapes(length):
            for key in range(-1, 2 * length + 2):
                actual = search.upper_bound(loop_guarded(values), key)
                expected = expected_upper_bound(values, key)
                assert actual == expected, f"upper_bound({values}, {key}) = {actual}, 기대 {expected}"


def test_find_matches_membership_for_every_small_case(search):
    for length in range(41):
        for values in sorted_shapes(length):
            for key in range(-1, 2 * length + 2):
                actual = search.find(loop_guarded(values), key)
                assert_valid_position(actual, values, f"find({values}, {key})")
                if key in values:
                    assert actual != -1 and values[actual] == key, (
                        f"find({values}, {key}) = {actual} — 있는 값인데 그 자리의 값이 {key} 가 아니다"
                    )
                else:
                    assert actual == -1, f"find({values}, {key}) = {actual} — 없는 값이면 -1 이다"


# --- first_true: 배열 없이 술어의 경계를 찾는다 ------------------------------------------------


def test_first_true_example_from_the_note(search):
    # 자리 0~6 에서 술어가 F F F F T T T — 경계는 4 다.
    assert search.first_true(0, 6, loop_guarded_predicate(4, 0, 6)) == 4


def test_first_true_all_false_returns_high_plus_one(search):
    assert search.first_true(0, 6, loop_guarded_predicate(100, 0, 6)) == 7, "전부 거짓이면 high + 1"


def test_first_true_all_true_returns_low(search):
    assert search.first_true(3, 9, loop_guarded_predicate(-100, 3, 9)) == 3, "전부 참이면 low"


def test_first_true_empty_range_returns_low(search):
    # low == high + 1 은 빈 구간이다. 술어를 한 번도 부르지 않고 low(= high + 1)를 돌려준다.
    assert search.first_true(5, 4, loop_guarded_predicate(0, 5, 4)) == 5


def test_first_true_works_on_negative_positions(search):
    assert search.first_true(-10, 10, loop_guarded_predicate(-3, -10, 10)) == -3


def test_first_true_matches_counting_for_every_small_range(search):
    for low in range(-3, 4):
        for high in range(low - 1, low + 9):
            for threshold in range(low - 1, high + 3):
                predicate = loop_guarded_predicate(threshold, low, high)
                actual = search.first_true(low, high, predicate)
                expected = min(max(threshold, low), high + 1)
                assert actual == expected, (
                    f"first_true({low}, {high}, x >= {threshold}) = {actual}, 기대 {expected}"
                )
