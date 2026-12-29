import httpx
import pytest
from fastapi.testclient import TestClient

import app as service
from evals.cases import CASES
from tests.fake_model import ScriptedModel, calls, report

WORLD = next(c.world for c in CASES if c.name == "twice in one file")
ID = "7d0c4b1e-0000-4000-8000-000000000000"


@pytest.fixture
def client(monkeypatch):
    monkeypatch.setenv("INVESTIGATOR_KEY", "k")
    monkeypatch.setenv("INVESTIGATOR_MODEL", "fake:model")

    def engine(request: httpx.Request) -> httpx.Response:
        query = request.url.params
        answers = {
            f"/evidence/discrepancies/{ID}": WORLD.case,
            "/evidence/payment": lambda: WORLD.payment(query["network_auth_id"]),
            "/evidence/network-records": lambda: WORLD.network_records(query["id"]),
        }
        return httpx.Response(200, json=answers[request.url.path]())

    script = [calls(("get_payment", {"network_auth_id": "a1"}), ("get_network_records", {"id": "a1"})),
              report("sent_twice", "note_only", "network:101", "network:102")]
    service.app.dependency_overrides = {
        service.model: lambda: ScriptedModel(script=script),
        service.engine: lambda: httpx.Client(transport=httpx.MockTransport(engine), base_url="http://engine"),
    }
    yield TestClient(service.app)
    service.app.dependency_overrides = {}


def test_answers_the_engine(client):
    answer = client.post("/investigate", json={"discrepancy_id": ID}, headers={"Authorization": "Bearer k"})
    assert answer.status_code == 200
    assert answer.json()["cause"] == "sent_twice"
    assert answer.json()["model"] == "fake:model"


@pytest.mark.parametrize("header", [{}, {"Authorization": "Bearer wrong"}, {"Authorization": "Bearer "}])
def test_nobody_else_can_spend_the_money(client, header):
    assert client.post("/investigate", json={"discrepancy_id": ID}, headers=header).status_code == 401


def test_a_strangers_body_is_never_read(client):
    def body():
        raise AssertionError("read the body")
        yield b""

    assert client.post("/investigate", content=body()).status_code == 401
