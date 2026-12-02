"""두 판(반열린 · 닫힌)에 같은 테스트를 돌린다 — 하는 일이 같으니 계약도 같다."""

import importlib

import pytest


@pytest.fixture(params=["half_open", "closed_interval"])
def search(request):
    """half_open 모듈과 closed_interval 모듈을 차례로 준다(테스트 이름 끝의 [half_open] · [closed_interval])."""
    return importlib.import_module(request.param)
