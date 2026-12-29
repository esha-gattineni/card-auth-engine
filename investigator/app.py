"""The web service the card engine calls. One address, and only the engine has its key."""

import hmac
import os
from collections.abc import Awaitable, Callable
from functools import lru_cache
from typing import Annotated
from uuid import UUID

import httpx
from fastapi import Depends, FastAPI, Request, Response
from fastapi.responses import JSONResponse
from langchain.chat_models import init_chat_model
from langchain_core.language_models import BaseChatModel
from pydantic import BaseModel

from agent import investigate
from engine import EngineEvidence

app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)


def _setting(name: str) -> str:
    value = os.environ.get(name, "").strip()
    if not value:
        raise RuntimeError(f"Set {name}. See docs/investigator.md")
    return value


@lru_cache
def model() -> BaseChatModel:
    """INVESTIGATOR_MODEL is provider:model. The provider's own key is read from its usual variable."""
    return init_chat_model(_setting("INVESTIGATOR_MODEL"), max_tokens=8_000, timeout=30, max_retries=0)


@lru_cache
def engine() -> httpx.Client:
    return httpx.Client(
        base_url=_setting("ENGINE_URL").rstrip("/"),
        headers={"Authorization": f"Bearer {_setting('INVESTIGATOR_KEY')}"},
        timeout=10,
    )


@app.middleware("http")
async def only_the_engine(request: Request, call_next: Callable[[Request], Awaitable[Response]]) -> Response:
    """Checked before the body is read, so a stranger can't fill the memory with a huge one."""
    given = request.headers.get("authorization", "").encode()
    if request.url.path != "/health" and not hmac.compare_digest(given, f"Bearer {_setting('INVESTIGATOR_KEY')}".encode()):
        return JSONResponse({"detail": "Wrong key"}, 401)
    return await call_next(request)


class Question(BaseModel):
    discrepancy_id: UUID


@app.get("/health")
def health() -> dict:
    return {"status": "UP"}


@app.post("/investigate")
def answer(
    question: Question,
    llm: Annotated[BaseChatModel, Depends(model)],
    http: Annotated[httpx.Client, Depends(engine)],
) -> dict:
    result = investigate(llm, EngineEvidence(http, str(question.discrepancy_id)))
    return {
        **result.report.model_dump(),
        "model": os.environ.get("INVESTIGATOR_MODEL", "unknown"),
        "input_tokens": result.input_tokens,
        "output_tokens": result.output_tokens,
    }
