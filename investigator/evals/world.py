"""A made-up set of books and network records, answering the agent's lookups like the real engine does.

The rules here follow EvidenceRepository.java and ReconciliationRules.java.
"""

from datetime import datetime, timedelta, timezone

FOUND = datetime(2026, 3, 10, 18, 0, tzinfo=timezone.utc)  # when the mismatch was reported


class World:
    """Build one with approve/decline/charge/network, then name the mismatch with found()."""

    def __init__(self):
        self._payments: dict[str, dict] = {}
        self._booked: dict[str, list[dict]] = {}
        self._ledger: dict[str, list[dict]] = {}
        self._network: list[dict] = []
        self._case: dict = {}

    # ---- what happened ------------------------------------------------------

    def approve(self, pid: str, cents: int, shop: str = "Corner Cafe", mcc: str = "5812", days_ago: float = 1) -> "World":
        self._payments[pid] = self._payment(pid, cents, shop, mcc, days_ago) | {
            "approved": True, "status": "approved", "held_minor": cents}
        self._move(pid, "auth_hold", cents, days_ago)
        return self

    def decline(self, pid: str, cents: int, reason: str, shop: str = "Corner Cafe", mcc: str = "5812") -> "World":
        self._payments[pid] = self._payment(pid, cents, shop, mcc, 1) | {
            "approved": False, "status": "declined", "decline_reason": reason}
        return self

    def charge(self, pid: str, clearing_id: str, cents: int, final: bool = True, days_ago: float = 0.5) -> "World":
        p = self._payments[pid]
        from_hold = min(cents, p["held_minor"])
        left = p["held_minor"] - from_hold
        self._booked.setdefault(pid, []).append(self._item("charge", clearing_id, cents, days_ago))
        self._move(pid, "capture", cents, days_ago)
        if final and left:
            self._move(pid, "hold_release", left, days_ago)
        p["held_minor"] = 0 if final else left
        p["charged_minor"] += cents
        p["status"] = "captured" if p["held_minor"] == 0 else "partially_captured"
        return self

    def refund(self, pid: str, refund_id: str, cents: int, days_ago: float = 0.2) -> "World":
        self._booked.setdefault(pid, []).append(self._item("refund", refund_id, cents, days_ago))
        self._move(pid, "refund", cents, days_ago)
        self._payments[pid]["refunded_minor"] += cents
        return self

    def release(self, pid: str, status: str, days_ago: float = 0.6) -> "World":
        """The hold is given back, because the payment was 'reversed' or 'expired'."""
        p = self._payments[pid]
        self._move(pid, "hold_release", p["held_minor"], days_ago)
        p.update(held_minor=0, status=status)
        return self

    def network(self, clearing_id: str, pid: str, cents: int, days_ago: float = 0) -> "World":
        when = FOUND - timedelta(days=days_ago)
        self._network.append({
            "id": f"network:{len(self._network) + 101}", "clearing_id": clearing_id, "network_auth_id": pid,
            "amount_minor": cents, "file_date": when.date().isoformat(), "received_at": when.isoformat()})
        return self

    def found(self, kind: str, pid: str, clearing_id: str | None, explanation: str, booked_then: int | None = None) -> "World":
        """The mismatch to investigate. `booked_then` is only needed if our books changed afterwards."""
        p = self._payments.get(pid)
        same = [r for r in self._network if (r["clearing_id"] == clearing_id if clearing_id else r["network_auth_id"] == pid)]
        missing = kind == "missing_clearing"
        presented = None if missing else same[-1]["amount_minor"]
        booked = sum(i["amount_minor"] for i in self._booked.get(pid, []) if i["network_id"] == clearing_id)
        self._case = _without_none({
            "id": "case:7d0c4b1e", "kind": kind, "clearing_id": clearing_id, "network_auth_id": pid,
            "approved_minor": p["approved_minor"] if p and p["approved"] else None, "presented_minor": presented,
            "booked_when_found_minor": booked if booked_then is None else booked_then, "booked_now_minor": booked,
            "payment_status_now": p and p["status"], "network_record_arrived_since": missing and bool(same),
            "correction_possible": self._correction_possible(kind, p, clearing_id, presented, booked, bool(same)),
            "rule_explanation": explanation, "found_at": FOUND.isoformat()})
        return self

    # ---- what the agent can look up -------------------------------------------

    def case(self) -> dict:
        return self._case

    def payment(self, network_auth_id: str) -> list[dict]:
        p = self._payments.get(network_auth_id)
        return [_without_none(p), *self._booked.get(network_auth_id, [])] if p else []

    def network_records(self, record_id: str) -> list[dict]:
        return [r for r in self._network if record_id in (r["network_auth_id"], r["clearing_id"])]

    def ledger(self, network_auth_id: str) -> list[dict]:
        return self._ledger.get(network_auth_id, [])

    def similar(self) -> list[dict]:
        me = self._case["network_auth_id"]
        amount = self._case.get("presented_minor") or self._case.get("approved_minor")
        sent = {r["network_auth_id"] for r in self._network}
        waiting = [_without_none(p) for pid, p in self._payments.items()
                   if p["approved"] and p["approved_minor"] == amount and pid != me and pid not in sent]
        unknown = [r for r in self._network
                   if r["amount_minor"] == amount and r["network_auth_id"] not in {me, *self._payments}]
        return waiting + unknown

    def every_id(self) -> set[str]:
        records = [self._case, *self._payments.values(), *self._network]
        records += [i for items in (*self._booked.values(), *self._ledger.values()) for i in items]
        return {r["id"] for r in records}

    # ---- helpers ------------------------------------------------------------------

    @staticmethod
    def _correction_possible(kind, p, clearing_id, presented, booked, arrived) -> bool:
        if p is None or kind in ("unmatched_presentment", "duplicate_presentment"):
            return False
        if kind == "missing_clearing" and arrived:
            return False
        if clearing_id is None:
            return p["status"] in ("approved", "partially_captured")
        change = (presented or 0) - booked
        after = p["charged_minor"] + change
        return after <= p["max_charge_minor"] if change > 0 else change < 0 and after >= p["refunded_minor"]

    @staticmethod
    def _payment(pid, cents, shop, mcc, days_ago) -> dict:
        return {"id": f"payment:{pid}", "network_auth_id": pid, "decline_reason": None, "approved_minor": cents,
                "max_charge_minor": cents * 120 // 100, "held_minor": 0, "charged_minor": 0, "refunded_minor": 0,
                "merchant_name": shop, "merchant_category_code": mcc, "decided_by": "issuer",
                "created_at": (FOUND - timedelta(days=days_ago)).isoformat()}

    @staticmethod
    def _item(kind, network_id, cents, days_ago) -> dict:
        return {"id": f"{kind}:{network_id}", "kind": kind, "network_id": network_id, "amount_minor": cents,
                "created_at": (FOUND - timedelta(days=days_ago)).isoformat()}

    def _move(self, pid, kind, cents, days_ago) -> None:
        moves = self._ledger.setdefault(pid, [])
        moves.append({"id": f"ledger:{pid}-{len(moves) + 1}", "kind": kind, "amount_minor": cents,
                      "created_at": (FOUND - timedelta(days=days_ago)).isoformat()})


def _without_none(record: dict) -> dict:
    return {k: v for k, v in record.items() if v is not None}
