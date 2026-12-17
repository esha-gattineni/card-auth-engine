"""Run with: pytest mcp-server -q (the engine is faked with httpx.MockTransport)."""

import json

import httpx
import pytest

import server

CARD = {
    "card": {"id": "card-1", "last4": "4242", "status": "active", "controls": {"per_txn_limit_minor": 2000}},
    "mandate": {
        "purpose": "Buy one Figma seat",
        "budget_minor": 5000,
        "allowed_merchants": ["Figma"],
        "single_use": False,
        "mandate_hash": "ab" * 32,
    },
}


@pytest.fixture
def engine(monkeypatch):
    calls = []

    def handler(request: httpx.Request):
        body = json.loads(request.content) if request.content else None
        calls.append((request.method, request.url.path, body))
        if request.url.path == "/agent-cards" and request.method == "POST":
            return httpx.Response(201, json=CARD)
        if request.url.path == "/agent-approvals/appr-1":
            return httpx.Response(
                200,
                json={
                    "status": "approved",
                    "merchant_name": "Delta",
                    "amount_minor": 45000,
                    "decided_by": "Esha",
                    "decided_at": "2026-12-17T10:00:00Z",
                    "expires_at": "2026-12-18T09:00:00Z",
                    "authorization_id": "auth-9",
                    "swipe_approved": True,
                },
            )
        if request.url.path.endswith("/purchases"):
            if body["amount_minor"] > 20000:
                return httpx.Response(
                    200,
                    json={
                        "approved": False,
                        "status": "pending_approval",
                        "approval_id": "appr-1",
                        "intent_verdict": "consistent",
                        "mandate_hash": "ab" * 32,
                    },
                )
            if body["description"].startswith("gift"):
                return httpx.Response(
                    200,
                    json={
                        "approved": False,
                        "decline_reason": "outside_agent_mandate",
                        "intent_verdict": "inconsistent",
                        "intent_reason": "Gift cards are not a seat",
                        "authorization_id": "auth-2",
                        "mandate_hash": "ab" * 32,
                    },
                )
            return httpx.Response(
                200,
                json={
                    "approved": True,
                    "intent_verdict": "consistent",
                    "authorization_id": "auth-1",
                    "mandate_hash": "ab" * 32,
                },
            )
        if request.url.path == "/agent-cards/missing":
            return httpx.Response(404, json={"error": {"code": "not_found", "message": "no card"}})
        return httpx.Response(500)

    monkeypatch.setattr(
        server, "_client", httpx.Client(base_url="http://engine", transport=httpx.MockTransport(handler))
    )
    return calls


def test_request_card_sends_cents_and_caps_expiry(engine):
    result = server.request_agent_card("Design bot", "Buy one Figma seat", 50, 20, ["Figma"], False, 9999)
    method, path, body = engine[0]
    assert (method, path) == ("POST", "/agent-cards")
    assert body["budget_minor"] == 5000 and body["max_amount_minor"] == 2000
    assert body["expires_in_hours"] == server.MAX_HOURS
    assert body["require_intent_check"] is True
    assert result["budget"] == "$50.00" and result["max_per_purchase"] == "$20.00"


def test_budget_cap_is_enforced_before_calling_the_engine(engine):
    with pytest.raises(server.EngineError, match="capped"):
        server.request_agent_card("bot", "anything at all", server.MAX_BUDGET_USD + 1)
    assert engine == []


def test_pay_reports_the_ai_check(engine):
    ok = server.pay("card-1", "Figma", "5817", 15, "Figma Professional seat")
    assert ok["approved"] and ok["ai_check"] == "consistent"
    assert engine[-1][2]["amount_minor"] == 1500

    no = server.pay("card-1", "Figma", "5817", 15, "gift card for a friend")
    assert not no["approved"] and no["decline_reason"] == "outside_agent_mandate"
    assert no["ai_reason"] == "Gift cards are not a seat"


def test_engine_errors_are_readable(engine):
    with pytest.raises(server.EngineError, match="404: no card"):
        server.get_agent_card("missing")


def test_approval_threshold_and_hourly_limit_cant_exceed_the_operator_caps(engine):
    server.request_agent_card(
        "bot", "Book team travel", 50, approval_above_usd=500, max_purchases_per_hour=999
    )
    body = engine[-1][2]
    assert body["approval_above_minor"] == round(server.APPROVAL_ABOVE_USD * 100)
    assert body["max_purchases_per_hour"] == server.MAX_PURCHASES_PER_HOUR

    server.request_agent_card("bot", "Book team travel", 50, approval_above_usd=10, max_purchases_per_hour=3)
    body = engine[-1][2]
    assert body["approval_above_minor"] == 1000 and body["max_purchases_per_hour"] == 3


def test_a_large_purchase_waits_for_a_person(engine):
    pending = server.pay("card-1", "Delta", "4511", 450, "Flight to the offsite")
    assert pending["status"] == "pending_approval" and pending["approval_id"] == "appr-1"
    assert "check_approval" in pending["next_step"]

    done = server.check_approval("appr-1")
    assert done["status"] == "approved" and done["paid"] is True
    assert done["decided_by"] == "Esha" and done["amount"] == "$450.00"


async def test_tools_are_registered():
    names = {t.name for t in await server.mcp.list_tools()}
    assert names == {"request_agent_card", "pay", "get_agent_card", "list_purchases", "check_approval"}
