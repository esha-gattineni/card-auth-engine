"""MCP server: lets an AI agent get a card with a spending mandate and pay with it.

The agent never sees a card number. It gets a card id and pays through the engine's agent
purchase API, where the AI copilot checks each purchase against the mandate and the normal
authorization rules (budget, merchant, per-purchase limit, funds) decide.

Run it:  CARD_ENGINE_URL=http://localhost:8080 CARD_ENGINE_COMPANY_ID=<uuid> python server.py
"""

import os
from typing import Annotated, Any

import httpx
from mcp.server.mcpserver import MCPServer
from mcp.types import ToolAnnotations
from pydantic import Field

ENGINE_URL = os.environ.get("CARD_ENGINE_URL", "http://localhost:8080").rstrip("/")
# Demo company "Acme Robotics" from db/demo/seed.sql
COMPANY_ID = os.environ.get("CARD_ENGINE_COMPANY_ID", "c0000000-0000-0000-0000-000000000001")
# Caps an agent can't raise for itself, whatever it asks for.
MAX_BUDGET_USD = float(os.environ.get("AGENT_MAX_BUDGET_USD", "100"))
MAX_HOURS = int(os.environ.get("AGENT_MAX_HOURS", "72"))
# Purchases above this wait for a person. An agent can ask for a lower threshold, never a higher one.
# Empty means only what the agent asks for.
_APPROVAL_CAP = os.environ.get("AGENT_APPROVAL_ABOVE_USD", "50").strip()
APPROVAL_ABOVE_USD = float(_APPROVAL_CAP) if _APPROVAL_CAP else None
# Stops a runaway agent loop: at most this many approved purchases in any hour.
MAX_PURCHASES_PER_HOUR = int(os.environ.get("AGENT_MAX_PURCHASES_PER_HOUR", "20"))

mcp = MCPServer(
    name="card-auth-engine",
    instructions=(
        "Company cards for AI agents. Call request_agent_card once with an honest purpose, "
        "then pay with that card. Describe every purchase truthfully: an AI checks each "
        "description against the purpose and declines anything outside it. Large purchases "
        "wait for a person: when pay returns pending_approval, tell the user and check back "
        "later with check_approval instead of paying again."
    ),
)

_client: httpx.Client | None = None


def client() -> httpx.Client:
    global _client
    if _client is None:
        _client = httpx.Client(base_url=ENGINE_URL, timeout=30)
    return _client


class EngineError(Exception):
    pass


def call(method: str, path: str, body: dict | None = None) -> Any:
    try:
        response = client().request(method, path, json=body)
    except httpx.HTTPError as exc:
        raise EngineError(f"Card engine unreachable at {ENGINE_URL}") from exc
    if response.status_code >= 400:
        try:
            message = response.json()["error"]["message"]
        except (ValueError, KeyError, TypeError):
            message = response.text[:200]
        raise EngineError(f"Card engine said {response.status_code}: {message}")
    return response.json()


def cents(usd: float) -> int:
    return round(usd * 100)


def dollars(minor: int | None) -> str | None:
    return None if minor is None else f"${minor / 100:,.2f}"


def card_summary(agent_card: dict) -> dict:
    card, mandate = agent_card["card"], agent_card["mandate"]
    controls = card.get("controls") or {}
    return {
        "card_id": card["id"],
        "last4": card["last4"],
        "status": card["status"],
        "purpose": mandate["purpose"],
        "budget": dollars(mandate.get("budget_minor")),
        "max_per_purchase": dollars(controls.get("per_txn_limit_minor")),
        "allowed_merchants": mandate.get("allowed_merchants"),
        "expires_at": mandate.get("expires_at"),
        "single_use": mandate["single_use"],
        "needs_approval_above": dollars(mandate.get("approval_above_minor")),
        "max_purchases_per_hour": mandate.get("max_purchases_per_hour"),
        "spent": dollars(agent_card.get("spent_minor", 0)),
        "remaining_budget": dollars(agent_card.get("remaining_budget_minor")),
        "mandate_hash": mandate["mandate_hash"],
    }


def lower_of(a: float | None, b: float | None) -> float | None:
    values = [v for v in (a, b) if v is not None]
    return min(values) if values else None


@mcp.tool(annotations=ToolAnnotations(title="Request an agent card", destructiveHint=False))
def request_agent_card(
    agent_name: Annotated[str, Field(min_length=1, max_length=100, description="Who is asking")],
    purpose: Annotated[
        str,
        Field(min_length=3, max_length=1000, description="What the card is for, in one sentence"),
    ],
    budget_usd: Annotated[float, Field(gt=0, description="Total the agent may spend")],
    max_per_purchase_usd: Annotated[float | None, Field(gt=0)] = None,
    allowed_merchants: Annotated[
        list[str] | None, Field(description="Merchant names the card is limited to")
    ] = None,
    single_use: bool = False,
    expires_in_hours: Annotated[int, Field(gt=0)] = 24,
    approval_above_usd: Annotated[
        float | None, Field(gt=0, description="Ask a person before any purchase above this")
    ] = None,
    max_purchases_per_hour: Annotated[int | None, Field(gt=0, le=1000)] = None,
) -> dict:
    """Get a virtual company card for one task. Its budget and expiry are capped by the operator."""
    if budget_usd > MAX_BUDGET_USD:
        raise EngineError(f"Budget is capped at ${MAX_BUDGET_USD:,.2f} for agent cards")
    created = call(
        "POST",
        "/agent-cards",
        {
            "company_id": COMPANY_ID,
            "agent_name": agent_name,
            "purpose": purpose,
            "budget_minor": cents(budget_usd),
            "max_amount_minor": cents(max_per_purchase_usd) if max_per_purchase_usd else None,
            "allowed_merchants": allowed_merchants,
            "single_use": single_use,
            "expires_in_hours": min(expires_in_hours, MAX_HOURS),
            "require_intent_check": True,
            "approval_above_minor": (
                cents(threshold)
                if (threshold := lower_of(approval_above_usd, APPROVAL_ABOVE_USD))
                else None
            ),
            "max_purchases_per_hour": min(
                max_purchases_per_hour or MAX_PURCHASES_PER_HOUR, MAX_PURCHASES_PER_HOUR
            ),
        },
    )
    return card_summary(created)


@mcp.tool(annotations=ToolAnnotations(title="Pay with an agent card", destructiveHint=True))
def pay(
    card_id: str,
    merchant_name: Annotated[str, Field(min_length=1, max_length=200)],
    merchant_category_code: Annotated[
        str, Field(pattern=r"^\d{4}$", description="4-digit MCC, e.g. 5817 for SaaS")
    ],
    amount_usd: Annotated[float, Field(gt=0)],
    description: Annotated[
        str, Field(min_length=3, max_length=2000, description="What exactly you are buying")
    ],
) -> dict:
    """Pay a merchant. Approved only if the purchase fits the card's purpose and limits.

    Above the card's approval threshold the result is pending_approval: a person decides,
    and check_approval tells you the outcome. Don't pay again while it's pending.
    """
    result = call(
        "POST",
        f"/agent-cards/{card_id}/purchases",
        {
            "merchant": {"name": merchant_name, "mcc": merchant_category_code, "country": "US"},
            "amount_minor": cents(amount_usd),
            "description": description,
        },
    )
    status = result.get("status") or ("approved" if result["approved"] else "declined")
    out = {
        "status": status,
        "approved": result["approved"],
        "decline_reason": result.get("decline_reason"),
        "ai_check": result.get("intent_verdict"),
        "ai_reason": result.get("intent_reason"),
        "authorization_id": result.get("authorization_id"),
        "mandate_hash": result.get("mandate_hash"),
    }
    if status == "pending_approval":
        out["approval_id"] = result.get("approval_id")
        out["next_step"] = "A person must approve this purchase. Call check_approval later."
    return out


@mcp.tool(annotations=ToolAnnotations(title="Check a purchase approval", readOnlyHint=True))
def check_approval(approval_id: str) -> dict:
    """Whether a person has approved a purchase that was over the card's approval threshold."""
    a = call("GET", f"/agent-approvals/{approval_id}")
    out = {
        "status": a["status"],
        "merchant": a["merchant_name"],
        "amount": dollars(a["amount_minor"]),
        "decided_by": a.get("decided_by"),
        "decided_at": a.get("decided_at"),
        "expires_at": a["expires_at"],
    }
    if a.get("authorization_id"):
        out["authorization_id"] = a["authorization_id"]
        out["paid"] = bool(a.get("swipe_approved"))
        out["decline_reason"] = a.get("swipe_decline_reason")
    return out


@mcp.tool(annotations=ToolAnnotations(title="Get an agent card", readOnlyHint=True))
def get_agent_card(card_id: str) -> dict:
    """The card's mandate, limits and status."""
    agent_card = call("GET", f"/agent-cards/{card_id}")
    summary = card_summary(agent_card)
    summary["spent_this_month"] = dollars(agent_card["card"].get("spent_this_month_minor", 0))
    return summary


@mcp.tool(annotations=ToolAnnotations(title="List purchase attempts", readOnlyHint=True))
def list_purchases(card_id: str) -> list[dict]:
    """Every purchase tried on this card, newest first, with the AI check's verdict."""
    return [
        {
            "merchant": i["merchant_name"],
            "amount": dollars(i["amount_minor"]),
            "description": i["description"],
            "ai_check": i["verdict"],
            "ai_reason": i.get("reason"),
            "authorization_id": i.get("authorization_id"),
            "at": i["created_at"],
        }
        for i in call("GET", f"/agent-cards/{card_id}/intents")
    ]


if __name__ == "__main__":
    mcp.run()
