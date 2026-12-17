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

mcp = MCPServer(
    name="card-auth-engine",
    instructions=(
        "Company cards for AI agents. Call request_agent_card once with an honest purpose, "
        "then pay with that card. Describe every purchase truthfully: an AI checks each "
        "description against the purpose and declines anything outside it."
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
        "mandate_hash": mandate["mandate_hash"],
    }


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
    """Pay a merchant. Approved only if the purchase fits the card's purpose and limits."""
    result = call(
        "POST",
        f"/agent-cards/{card_id}/purchases",
        {
            "merchant": {"name": merchant_name, "mcc": merchant_category_code, "country": "US"},
            "amount_minor": cents(amount_usd),
            "description": description,
        },
    )
    return {
        "approved": result["approved"],
        "decline_reason": result.get("decline_reason"),
        "ai_check": result.get("intent_verdict"),
        "ai_reason": result.get("intent_reason"),
        "authorization_id": result.get("authorization_id"),
        "mandate_hash": result.get("mandate_hash"),
    }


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
