"""테스트마다 시간 상한을 건다 — 끝나지 않는 테스트를 실패로 끝낸다.

줄의 링크를 잘못 이으면 고리가 생기고, 고리를 훑는 keys_in_order 는 끝나지 않으며 메모리를 끝없이 먹는다.
상한이 없으면 실행 전체가 멈춰 어느 테스트가 걸렸는지조차 남지 않는다.
상한은 테스트 모듈의 TEST_SECONDS 로 바꿀 수 있다(없으면 5초 — 이 문제의 테스트는 대개 0.1초 안에 끝난다).
"""

import signal

import pytest

DEFAULT_TEST_SECONDS = 5


class TimeLimitExceeded(AssertionError):
    pass


@pytest.fixture(autouse=True)
def time_limit(request):
    seconds = getattr(request.module, "TEST_SECONDS", DEFAULT_TEST_SECONDS)

    def interrupt(signal_number, frame):
        raise TimeLimitExceeded(
            f"테스트가 {seconds}초 안에 끝나지 않았다 — 줄에 고리가 생겨 훑기가 끝나지 않는지, "
            "연산마다 줄 전체를 훑고 있지 않은지 본다"
        )

    previous_handler = signal.signal(signal.SIGALRM, interrupt)
    signal.alarm(seconds)
    try:
        yield
    finally:
        signal.alarm(0)
        signal.signal(signal.SIGALRM, previous_handler)
