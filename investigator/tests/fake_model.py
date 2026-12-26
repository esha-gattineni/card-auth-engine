"""A stand-in for the paid model that plays back a script, so tests are free and always the same."""

from typing import Any
from uuid import uuid4

from langchain_core.language_models import BaseChatModel
from langchain_core.messages import AIMessage
from langchain_core.outputs import ChatGeneration, ChatResult


class ScriptedModel(BaseChatModel):
    script: list[AIMessage]
    asked: list = []

    @property
    def _llm_type(self) -> str:
        return "scripted"

    def bind_tools(self, tools: Any, **kwargs: Any) -> "ScriptedModel":
        return self

    def _generate(self, messages, stop=None, run_manager=None, **kwargs) -> ChatResult:
        self.asked.append(messages)
        # A new id each time, like a real model; the graph would treat a repeated id as an edit
        message = self.script[len(self.asked) - 1].model_copy(update={"id": str(uuid4())})
        return ChatResult(generations=[ChatGeneration(message=message)])


def calls(*named: tuple[str, dict]) -> AIMessage:
    """A model answer that calls these tools."""
    return AIMessage(
        "", tool_calls=[{"name": name, "args": args, "id": f"call-{i}"} for i, (name, args) in enumerate(named)],
        usage_metadata={"input_tokens": 100, "output_tokens": 10, "total_tokens": 110})


def report(cause: str, recommendation: str, *ids: str, summary: str = "It happened.") -> AIMessage:
    return calls(("Report", {
        "cause": cause, "summary": summary, "recommendation": recommendation,
        "evidence": [{"id": i, "says": "It shows this."} for i in ids]}))
