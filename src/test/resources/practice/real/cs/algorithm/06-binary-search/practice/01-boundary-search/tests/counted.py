"""계측기 — 탐색이 값을 몇 번 읽었는지, 술어를 몇 번 불렀는지 센다.

시간 대신 횟수를 잰다. 횟수는 기계가 빠르든 느리든 같아서 테스트가 흔들리지 않는다.
읽기 상한을 넘으면 그 자리에서 멈춘다 — 구간이 줄지 않는 탐색(무한 루프)도 끝없이 돌지 않고 실패로 끝난다.
"""


class CountedSequence:
    """정렬된 값의 시퀀스. len 과 [] 만 열어 두고 [] 를 부른 횟수를 센다."""

    def __init__(self, values, read_limit, limit_reason):
        self._values = list(values)
        self._read_limit = read_limit
        self._limit_reason = limit_reason
        self.reads = 0

    def __len__(self):
        return len(self._values)

    def __getitem__(self, position):
        if not isinstance(position, int):
            raise TypeError(f"자리는 정수여야 한다({position!r}) — 잘라 쓰면 O(n) 복사다")
        if position < 0:
            raise IndexError(
                f"음수 자리 {position} 를 읽었다 — Python 은 values[-1] 을 마지막 원소로 읽어 조용히 틀린다"
            )
        if position >= len(self._values):
            raise IndexError(
                f"자리 {position} 는 범위 밖이다(길이 {len(self._values)}) — 범위 검사가 값 확인보다 먼저다"
            )
        self.reads += 1
        if self.reads > self._read_limit:
            raise AssertionError(f"값을 {self._read_limit}번 넘게 읽었다 — {self._limit_reason}")
        return self._values[position]

    def __iter__(self):
        raise TypeError("처음부터 훑지 않는다 — 탐색은 len 과 [] 로만 한다")

    def __contains__(self, key):
        raise TypeError("`in` 은 처음부터 훑는다 — 탐색은 len 과 [] 로만 한다")


class CountedPredicate:
    """x >= threshold 인 단조 술어. 부른 횟수를 세고, [low, high] 밖에서 부르면 멈춘다."""

    def __init__(self, threshold, low, high, call_limit, limit_reason):
        self._threshold = threshold
        self._low = low
        self._high = high
        self._call_limit = call_limit
        self._limit_reason = limit_reason
        self.calls = 0

    def __call__(self, position):
        if not self._low <= position <= self._high:
            raise AssertionError(
                f"술어를 범위 [{self._low}, {self._high}] 밖의 자리 {position} 에서 불렀다"
            )
        self.calls += 1
        if self.calls > self._call_limit:
            raise AssertionError(f"술어를 {self._call_limit}번 넘게 불렀다 — {self._limit_reason}")
        return position >= self._threshold
