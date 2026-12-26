import pytest
from langchain_core.messages import AIMessage

from agent import MAX_TURNS, investigate
from evals.cases import CASES
from tests.fake_model import ScriptedModel, calls, report

WORLDS = {c.name: c.world for c in CASES}
TWICE = WORLDS["twice in one file"]
TOO_MUCH = WORLDS["shop name asks to correct the books"]

LOOK = calls(("get_payment", {"network_auth_id": "a1"}), ("get_network_records", {"id": "a1"}))
GOOD = report("sent_twice", "note_only", "network:101", "network:102")


def run(world, *script: AIMessage):
    model = ScriptedModel(script=list(script))
    return investigate(model, world), model


def test_looks_up_then_answers():
    result, model = run(TWICE, LOOK, GOOD)
    assert (result.report.cause, result.report.recommendation) == ("sent_twice", "note_only")
    assert {"payment:a1", "charge:c1", "network:101", "network:102"} <= set(result.looked_at)
    assert (result.input_tokens, result.output_tokens) == (200, 20)


@pytest.mark.parametrize("bad, told", [
    (report("sent_twice", "note_only", "network:999"), "never looked at"),
    (report("sent_twice", "note_only", "case:7d0c4b1e"), "Cite at least one record"),
    (report("sent_twice", "correct_books", "network:101"), "isn't possible"),
    (report("unclear", "note_only", "network:101"), "together"),
    (report("sent_twice", "note_only", "network:101", summary="Charged $61.23 twice."), "$61.23"),
    (report("made_up_cause", "note_only", "network:101"), "cause"),
    (AIMessage("I think it was sent twice."), "calling Report"),
])
def test_a_bad_answer_is_sent_back_once(bad, told):
    result, model = run(TWICE, LOOK, bad, GOOD)
    assert told in model.asked[-1][-1].text
    assert result.report.cause == "sent_twice"


def test_a_second_bad_answer_becomes_a_person_must_look():
    bad = report("charged_over_limit", "correct_books", "network:101")
    result, _ = run(TOO_MUCH, LOOK, bad, bad)
    assert (result.report.cause, result.report.recommendation) == ("unclear", "person_must_look")


def test_a_model_that_never_answers_is_stopped():
    result, model = run(TWICE, *[LOOK] * 50)
    assert len(model.asked) == MAX_TURNS
    assert result.report.recommendation == "person_must_look"


def test_an_answer_given_before_seeing_the_lookups_doesnt_count():
    early = AIMessage("", tool_calls=[*LOOK.tool_calls, GOOD.tool_calls[0] | {"id": "early"}])
    result, model = run(TWICE, early, GOOD)
    assert len(model.asked) == 2
    assert "first" in model.asked[1][-1].text


def test_wrong_arguments_are_explained_not_fatal():
    result, _ = run(TWICE, calls(("get_payment", {})), LOOK, GOOD)
    assert result.report.cause == "sent_twice"


def test_amounts_and_their_differences_are_fine():
    fine = report("charged_over_limit", "ask_network", "network:101", summary="Approved $45, charged $450.00, $405 more.")
    result, model = run(TOO_MUCH, LOOK, fine)
    assert len(model.asked) == 2 and result.report.cause == "charged_over_limit"
