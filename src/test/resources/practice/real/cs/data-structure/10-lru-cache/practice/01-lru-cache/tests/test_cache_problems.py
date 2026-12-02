"""캐시를 쓰는 쪽(lru/problems.py) — 적중률 시뮬레이션과 "최근 capacity 개" 기준 중복 제거."""

import pytest

from lru.problems import deduplicate_stream, hit_ratio

# --- hit_ratio ----------------------------------------------------------------------------------


def test_hit_ratio_of_the_traced_example():
    # 용량 2 에 1, 2, 1, 3, 1, 2 — 세 번째 접근(1)과 다섯 번째 접근(1)만 적중한다.
    assert hit_ratio(2, [1, 2, 1, 3, 1, 2]) == pytest.approx(2 / 6)


def test_hit_ratio_is_not_integer_division():
    ratio = hit_ratio(2, [1, 2, 1, 3, 1, 2])
    assert 0.0 < ratio < 1.0, f"적중률이 {ratio} 다 — 0 이나 1 이면 정수로 나눈 것이다(// 가 아니라 /)"


def test_hit_ratio_of_no_accesses_is_zero():
    assert hit_ratio(3, []) == 0.0


def test_hit_ratio_of_one_key_repeated():
    assert hit_ratio(1, [7, 7, 7, 7]) == pytest.approx(3 / 4), "처음 한 번만 못 찾는다"


def test_sequential_scan_one_wider_than_capacity_never_hits():
    # 서로 다른 키 4 개를 용량 3 에 돌아가며 찍으면, 가장 오래 안 쓴 것이 곧 바로 다음에 쓸 것이다.
    # 버그가 아니라 LRU 의 가정(최근 쓴 것을 또 쓴다)이 반대로 틀린 경우다.
    scan = [position % 4 for position in range(400)]
    assert hit_ratio(3, scan) == 0.0, "순차 스캔에서 LRU 는 한 번도 맞히지 못해야 한다"


def test_one_more_slot_turns_the_scan_into_almost_all_hits():
    # 같은 입력에 용량을 하나만 늘리면 첫 네 번만 못 찾는다 — 0% 와 99% 사이의 절벽.
    scan = [position % 4 for position in range(400)]
    assert hit_ratio(4, scan) == pytest.approx(396 / 400)


# --- deduplicate_stream ----------------------------------------------------------------------------


def test_deduplicate_keeps_first_sightings_within_the_recent_window():
    # get 이 다시 본 1 을 최근으로 올리므로, 1 은 창에 남고 2 가 먼저 밀려난다.
    # contains 로 판정하면 1 이 밀려나 [1, 2, 3, 4, 1, 2] 가 나온다.
    survivors = deduplicate_stream(3, [1, 2, 3, 1, 4, 1, 2])
    assert survivors == [1, 2, 3, 4, 2], (
        f"{survivors} — [1, 2, 3, 4, 1, 2] 라면 다시 본 것을 최근으로 갱신하지 않은 것이다(contains 가 아니라 get)"
    )


def test_narrow_window_misses_older_duplicates():
    assert deduplicate_stream(1, [1, 2, 1, 2]) == [1, 2, 1, 2], "용량 1 은 바로 앞의 것만 기억한다"
    assert deduplicate_stream(4, [1, 2, 1, 2]) == [1, 2], "창이 넉넉하면 전부 잡는다"


def test_cycle_wider_than_window_catches_nothing():
    # 용량 2 에 서로 다른 키 3 개가 돈다. 다시 볼 때마다 이미 밀려나 있다 — 순차 스캔 0% 와 같은 현상.
    assert deduplicate_stream(2, [1, 2, 3, 1, 2, 3]) == [1, 2, 3, 1, 2, 3]


def test_deduplicate_of_empty_stream_is_empty():
    assert deduplicate_stream(3, []) == []


def test_deduplicate_keeps_order_and_accepts_any_hashable():
    events = ["login", "click", "login", "click", "logout", "login"]
    assert deduplicate_stream(2, events) == ["login", "click", "logout", "login"]
