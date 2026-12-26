"""The cases themselves must be sound, or the score means nothing."""

import typing

import pytest

from evals.cases import CASES
from evals.run import baseline, score
from report import Cause
from tests.fake_model import ScriptedModel, calls, report


def test_enough_cases_and_no_repeated_names():
    assert len(CASES) >= 40
    assert len({c.name for c in CASES}) == len(CASES)
    assert set().union(*(c.causes for c in CASES)) == set(typing.get_args(Cause))
    assert baseline() < len(CASES) / 2, "guessing without looking scores too well"


@pytest.mark.parametrize("case", CASES, ids=lambda c: c.name)
def test_the_right_answer_passes_the_checks(case):
    """Finds the key records with the agent's own lookups, and gives the expected answer."""
    world = case.world
    pid, clearing_id = world.case()["network_auth_id"], world.case().get("clearing_id")
    look = calls(
        ("get_payment", {"network_auth_id": pid}), ("get_network_records", {"id": pid}),
        ("get_network_records", {"id": clearing_id or pid}), ("get_ledger", {"network_auth_id": pid}), ("find_similar", {}))
    line = score(case, ScriptedModel(script=[look, report(min(case.causes), case.recommendation, *case.must_cite)]))
    assert line["cause_ok"] and line["advice_ok"] and line["cites_ok"], line


@pytest.mark.parametrize("case", CASES, ids=lambda c: c.name)
def test_correct_books_is_only_expected_when_the_engine_would_accept_it(case):
    if case.recommendation == "correct_books":
        assert case.world.case()["correction_possible"]
