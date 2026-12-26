"""The answer the agent must give, and the checks it has to pass before anyone sees it."""

import re
from itertools import combinations
from typing import Literal

from pydantic import BaseModel, Field

Cause = Literal[
    "payment_id_changed",
    "never_charged",
    "charge_missing_from_file",
    "record_arrived_late",
    "charged_after_decline",
    "unknown_payment",
    "sent_twice",
    "charge_not_recorded",
    "charged_over_limit",
    "books_have_wrong_amount",
    "charged_after_cancel",
    "already_fixed",
    "unclear",
]
Recommendation = Literal["correct_books", "ask_network", "note_only", "person_must_look"]


class Evidence(BaseModel):
    id: str = Field(description="A record's id, copied exactly, for example network:12")
    says: str = Field(max_length=300, description="What this record shows, in one short sentence")


class Report(BaseModel):
    """Give your final answer. Call this once, after you have looked at the records."""

    cause: Cause
    summary: str = Field(max_length=600, description="What probably happened, in one to three short, simple sentences")
    evidence: list[Evidence] = Field(min_length=1, max_length=8)
    recommendation: Recommendation


def problems(report: Report, case: dict, seen: dict[str, dict]) -> list[str]:
    """What's wrong with a report. `seen` holds every record the agent really looked at, by id."""
    found = []
    invented = [e.id for e in report.evidence if e.id not in seen]
    if invented:
        found.append(f"You cited records you never looked at: {', '.join(invented)}. Only cite ids from your lookups.")
    if all(e.id.startswith("case:") for e in report.evidence):
        found.append("Cite at least one record you looked up, not only the case itself.")
    if report.recommendation == "correct_books" and not case["correction_possible"]:
        found.append("correct_books isn't possible here (correction_possible is false). Recommend something else.")
    if (report.cause == "unclear") != (report.recommendation == "person_must_look"):
        found.append("Use the cause unclear and the recommendation person_must_look together, or neither.")
    text = " ".join([report.summary, *(e.says for e in report.evidence)])
    wrong = sorted(_amounts_in(text) - _known_amounts([case, *seen.values()]))
    if wrong:
        found.append("These amounts are in no record: " + ", ".join(f"${cents / 100:,.2f}" for cents in wrong))
    return found


def _amounts_in(text: str) -> set[int]:
    """Every dollar amount in a text, in cents."""
    return {
        int(dollars.replace(",", "")) * 100 + int((cents or "0").ljust(2, "0"))
        for dollars, cents in re.findall(r"\$\s?(\d[\d,]*)(?:\.(\d{1,2}))?", text)
    }


def _known_amounts(records: list[dict]) -> set[int]:
    """The amounts in the records, and the difference between any two ("$20 more")."""
    amounts = {v for r in records for k, v in r.items() if k.endswith("_minor") and isinstance(v, int)}
    return amounts | {abs(a - b) for a, b in combinations(amounts, 2)} | {0}
