"""Reads evidence from the card engine. The engine only lets this key read, never write."""

from typing import Protocol

import httpx


class Evidence(Protocol):
    """Where the agent's evidence comes from: the real engine, or a made-up case in the tests."""

    def case(self) -> dict: ...
    def payment(self, network_auth_id: str) -> list[dict]: ...
    def network_records(self, record_id: str) -> list[dict]: ...
    def ledger(self, network_auth_id: str) -> list[dict]: ...
    def similar(self) -> list[dict]: ...


class EngineEvidence:
    """The evidence for one discrepancy, over HTTP."""

    def __init__(self, http: httpx.Client, discrepancy_id: str):
        self._http = http
        self._id = discrepancy_id

    def _get(self, path: str, **params: str):
        response = self._http.get(f"/evidence{path}", params=params)
        response.raise_for_status()
        return response.json()

    def case(self) -> dict:
        return self._get(f"/discrepancies/{self._id}")

    def payment(self, network_auth_id: str) -> list[dict]:
        return self._get("/payment", network_auth_id=network_auth_id)

    def network_records(self, record_id: str) -> list[dict]:
        return self._get("/network-records", id=record_id)

    def ledger(self, network_auth_id: str) -> list[dict]:
        return self._get("/ledger", network_auth_id=network_auth_id)

    def similar(self) -> list[dict]:
        return self._get(f"/discrepancies/{self._id}/similar")
