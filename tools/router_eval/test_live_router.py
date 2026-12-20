"""Explicit pytest entry point for the paid model evaluation."""

import os

import pytest

from eval_router import CASES_PATH, run_eval
from router import DEFAULT_MODEL


@pytest.mark.live
def test_live_full_suite() -> None:
    if os.environ.get("RUN_LIVE_ROUTER_TESTS") != "true":
        pytest.skip("Set RUN_LIVE_ROUTER_TESTS=true to run paid model checks")
    if not os.environ.get("OPENROUTER_API_KEY", "").strip():
        pytest.fail("The requested live evaluation requires OPENROUTER_API_KEY")
    assert run_eval(CASES_PATH, os.environ.get("ROUTER_MODEL", DEFAULT_MODEL), 0.0, False) == 0
