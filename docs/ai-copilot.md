# AI copilot and agent cards

The engine can use an **AI copilot**: the [LLM orchestration router](https://github.com/esha-gattineni/LLM-orchestration-router), a small Python service that picks the cheapest model able to do each task and checks the model's JSON before answering. The engine never lets the AI move money or change a rule on its own. Every decision still goes through the same deterministic rules and the same ledger.

It powers three features:

| Feature | Who uses it | What the AI does | What stays deterministic |
|---|---|---|---|
| Rules in plain English | Admins | Turns "up to $300 a month on software, weekdays only" into a controls draft, and lists what the engine can't enforce ("weekdays only") | The draft is shown, not saved. The admin saves it with `PUT /cards/{id}/controls`, and `CardControls` validates it again |
| Explain a decision | Admins, cardholders | Rewrites the rules the engine checked into two or three plain sentences and next steps | It only sees the stored `rules_evaluated`, so it can't invent a limit |
| Agent cards | AI agents | Judges whether an agent's own description of a purchase fits the purpose a human wrote | Budget, merchant list, per-purchase limit, expiry, single use and funds are checked by the engine |

## Cost-aware routing

Each task is scored for complexity on the user's input only, not on the long fixed prompt around it. Explaining a decline or checking a short purchase scores low and goes to the fast, cheaper model. A long, multi-part policy scores high and goes to the stronger model. Every answer carries the model used, why it was picked, and what the call cost, and the dashboard shows that line under each AI answer.

## Agent cards

An agent card is an ordinary card with a **mandate**:

- `purpose`: what a human said the agent may buy, in their words
- `budget_minor`: total the agent may ever spend on the card
- `max_amount_minor` and `allowed_mccs`: stored as the card's normal per-purchase limit and categories
- `allowed_merchants`, `expires_in_hours`, `single_use`
- `require_intent_check` (on by default): every purchase needs a "consistent" verdict from the copilot
- `approval_above_minor`: purchases above this wait for a person to approve them
- `max_purchases_per_hour` (default 20): a velocity limit on the card, so an agent stuck in a loop stops long before its budget does

When the card is issued, the engine stores a SHA-256 **mandate hash** of the mandate as issued. Every authorization the mandate governed is stamped with that hash, and every purchase attempt is kept in `agent_intents` with the agent's description and the copilot's verdict. Together they are a verifiable-intent record: for any charge you can prove which instructions it was checked against and why it was allowed, in the spirit of Mastercard Agent Pay's "Verifiable Intent".

### How a purchase is decided

```
agent ──POST /agent-cards/{id}/purchases { merchant, amount, description }──▶ engine
  1. copilot: does the description fit the mandate's purpose?   (no locks held; 8 s budget)
     consistent / inconsistent / unclear, or "unavailable" if the copilot can't answer
  2. normal swipe with that verdict attached                     (card lock, then funds lock)
     card active → currency → mandate active → single use → merchant allowed
     → AI verdict is "consistent" → approved by a person (if over the threshold)
     → categories → per-purchase → monthly → velocity → agent budget → funds
  3. receipt prints on the dashboard with every check, including the AI's reason
```

### A person in the loop

When a purchase is over `approval_above_minor` and the AI found nothing wrong, the engine doesn't swipe yet. It stores a pending approval and answers `"status": "pending_approval"` with an `approval_id`. The dashboard shows it at the top of the agent panel with **Approve** and **Decline**; the agent can poll `check_approval` over MCP.

- **Approving swipes it then, through every rule.** The budget, funds or mandate expiry may have changed while it waited, so approval is one more check, not an override. The receipt shows "Approved by Esha".
- **Exactly once.** Approve moves the row from `pending` to `approving` with a conditional update, so two clicks (or two admins) can't charge twice. If the swipe fails (engine offline), it goes back to `pending`.
- **No side door.** A network swipe over the threshold has no approval attached, so `agent_human_approval` declines it.
- **Purchases the AI already flagged** are declined straight away; nobody is asked to approve something that's off-mandate.
- Unanswered approvals expire after 24 hours.

Design choices:

- **The AI is outside the hot path.** The LLM call happens before the card is locked, so a slow model can't hold a row lock. Ordinary network swipes never call the AI.
- **Fail closed.** If the copilot is down, slow or unsure, the agent's purchase is declined with `outside_agent_mandate`. Agent money needs a positive answer.
- **The AI can only say no.** A "consistent" verdict is one check among many. A purchase over budget, at the wrong merchant, or with no funds is declined however convincing the description.
- **No side door.** A swipe on an agent card that arrives from the network without going through the purchase API has no verdict, so it's declined.
- **Prompt injection.** Merchant names and agent descriptions are passed to the model inside tags marked as data, and the router rejects any verdict other than the three allowed words.
- **Runaway agents.** Every agent card has an hourly purchase limit by default, enforced as an ordinary velocity rule.
- **Known gap:** during an outage the card network's stand-in rules don't know about mandates. When the engine catches up, the reconciliation report shows that the engine would have declined those swipes.

## MCP server for agents

`mcp-server/server.py` lets an AI agent such as Claude get and use an agent card through the Model Context Protocol:

| Tool | What it does |
|---|---|
| `request_agent_card(agent_name, purpose, budget_usd, ...)` | Issues a card for one task. The operator caps the budget and expiry (`AGENT_MAX_BUDGET_USD`, `AGENT_MAX_HOURS`) |
| `pay(card_id, merchant_name, merchant_category_code, amount_usd, description)` | Pays through the purchase API and returns the AI's verdict and reason |
| `get_agent_card(card_id)` | Mandate, limits and status |
| `list_purchases(card_id)` | Every attempt with its verdict |
| `check_approval(approval_id)` | Whether a person approved a purchase that was over the threshold, and if it was paid |

`pay` returns `status`: `approved`, `declined` or `pending_approval`. The operator caps what an agent can ask for: `AGENT_APPROVAL_ABOVE_USD` (default $50: an agent can ask to be checked more often, never less) and `AGENT_MAX_PURCHASES_PER_HOUR` (default 20). `get_agent_card` shows the remaining budget.

The agent never sees a card number.

```bash
cd mcp-server && pip install -r requirements.txt
CARD_ENGINE_URL=http://localhost:8080 python server.py   # stdio transport
```

To use it from Claude Code: `claude mcp add card-engine -- python /path/to/mcp-server/server.py`.

## Running it

```bash
# 1. The router, next to this repo (needs an OpenAI and/or Anthropic key in its .env)
git clone https://github.com/esha-gattineni/LLM-orchestration-router ../llm-orchestration-router
make copilot            # builds and starts it on :8000 with docker compose

# 2. The engine, pointed at it
COPILOT_URL=http://localhost:8000 COPILOT_API_KEY=<the router's ROUTER_API_KEY> make run
```

| Setting | Default | What it does |
|---|---|---|
| `COPILOT_URL` | empty (off) | The router's base URL. Empty turns every AI feature off and hides them on the dashboard |
| `COPILOT_API_KEY` | empty | Sent as `Authorization: Bearer`; must match the router's `ROUTER_API_KEY` |
| `COPILOT_TIMEOUT_MS` | 15000 | Rules drafts and explanations |
| `COPILOT_INTENT_TIMEOUT_MS` | 8000 | Agent purchase checks; the router is told to answer 500 ms sooner |

The endpoints are in [api.md](api.md#ai-copilot-and-agent-cards).
