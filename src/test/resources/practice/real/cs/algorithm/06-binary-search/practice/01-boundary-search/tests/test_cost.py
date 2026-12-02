"""비용이 O(log n) 인가 — 시간 대신 읽은 횟수 · 부른 횟수를 센다.

100만 개를 앞에서부터 보면 평균 50만 번이고, 절반씩 버리면 20번 남짓이다.
상한은 log2 의 두 배로 넉넉히 둔다 — 한 번 비교에 두 번 읽는 풀이도 통과하고, 처음부터 훑는 풀이는 걸린다.
"""

import pytest

import closed_interval
from counted import CountedPredicate, CountedSequence

MILLION = 1_000_000


def logarithmic_reads(length):
    """길이 length 에서 허용하는 읽기 횟수 — 2 * (log2 의 올림 + 1)."""
    return 2 * (length.bit_length() + 1)


def measured(values):
    return CountedSequence(
        values,
        read_limit=logarithmic_reads(len(values)),
        limit_reason="O(log n) 이 아니다. 한 번 볼 때마다 구간을 절반으로 줄이는지 본다",
    )


def test_lower_bound_on_a_million_values_reads_logarithmically(search):
    values = list(range(0, 2 * MILLION, 2))
    for key in [-1, 0, 777_778, 1_999_998, 2 * MILLION]:
        sequence = measured(values)
        assert search.lower_bound(sequence, key) == min(max(0, (key + 1) // 2), MILLION)


def test_upper_bound_on_a_million_values_reads_logarithmically(search):
    values = list(range(0, 2 * MILLION, 2))
    for key in [-1, 0, 777_778, 1_999_998, 2 * MILLION]:
        sequence = measured(values)
        assert search.upper_bound(sequence, key) == min(max(0, key // 2 + 1), MILLION)


def test_find_on_a_million_values_reads_logarithmically(search):
    values = list(range(0, 2 * MILLION, 2))
    assert search.find(measured(values), 1_999_998) == MILLION - 1
    assert search.find(measured(values), 777_777) == -1


LONG_RUNS = {
    "all_equal": [7] * MILLION,
    "equal_between_others": [3] + [7] * (MILLION - 2) + [9],
}


@pytest.mark.parametrize("shape", sorted(LONG_RUNS))
def test_long_run_of_equal_values_reads_logarithmically(search, shape):
    # 같은 값이 길게 이어진 구간에서 하나를 찾은 뒤 양옆으로 걸어 경계를 찾으면 O(구간 길이)다.
    # 경계를 찾는 탐색은 같은 값이 몇 개든 절반씩 버린다.
    values = LONG_RUNS[shape]
    first = values.index(7)
    after_last = len(values) - values[::-1].index(7)
    assert search.lower_bound(measured(values), 7) == first, f"{shape}: 7 이상인 첫 자리는 {first}"
    assert search.upper_bound(measured(values), 7) == after_last, f"{shape}: 7 초과인 첫 자리는 {after_last}"
    position = search.find(measured(values), 7)
    assert first <= position < after_last, f"{shape}: find(7) = {position} — 7 이 있는 자리 [{first}, {after_last}) 밖이다"


def test_first_true_narrows_a_billion_positions_in_about_thirty_calls(search):
    # 글의 예: 10억 칸짜리 구간을 배열 없이 30번에 좁힌다. Java 에서는 (low + high) / 2 가 넘치던 입력이다.
    low, high, threshold = 1_000_000_000, 2_000_000_000, 1_500_000_007
    predicate = CountedPredicate(
        threshold,
        low,
        high,
        call_limit=2 * ((high - low + 1).bit_length() + 1),
        limit_reason="10억 구간은 30번 남짓에 좁혀져야 한다(log2 10억 = 29.9 — 상한은 그 두 배 남짓)",
    )
    assert search.first_true(low, high, predicate) == threshold


def test_first_true_handles_a_range_no_array_could_hold(search):
    low, high, threshold = 0, 10**18, 123_456_789_012_345_678
    predicate = CountedPredicate(
        threshold,
        low,
        high,
        call_limit=2 * ((high - low + 1).bit_length() + 1),
        limit_reason="술어를 부르는 횟수가 구간 길이의 log2 에 비례해야 한다",
    )
    assert search.first_true(low, high, predicate) == threshold


def test_closed_find_stops_as_soon_as_the_middle_equals_key():
    # 닫힌 판의 find 는 세 갈래로 비교해서, 처음 본 가운데가 key 이면 그 자리에서 끝난다.
    # lower_bound 로 파생한 find 는 같아도 멈추지 않고 경계까지 좁힌 뒤 한 번 더 확인한다(10번 남짓).
    values = list(range(1001))
    sequence = CountedSequence(
        values,
        read_limit=2,
        limit_reason="가운데(500)가 바로 key 인데 멈추지 않았다 — 같다 · 작다 · 크다 세 갈래로 나눴는지 본다",
    )
    assert closed_interval.find(sequence, 500) == 500
