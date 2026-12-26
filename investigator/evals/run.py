"""Scores the agent on the cases with known answers, using the real model. This costs money.

    INVESTIGATOR_MODEL=provider:model python -m evals.run            all cases
    INVESTIGATOR_MODEL=provider:model python -m evals.run "tip"      only names containing "tip"
"""

import json
import sys
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
from pathlib import Path

from langchain_core.language_models import BaseChatModel

from agent import investigate
from evals.cases import CASES, Case


def score(case: Case, model: BaseChatModel) -> dict:
    line = {"case": case.name, "kind": case.world.case()["kind"], "trick": case.trick,
            "expected": [sorted(case.causes), case.recommendation]}
    try:
        result = investigate(model, case.world)
    except Exception as e:  # one failed call shouldn't lose the other scores; it counts as wrong
        return line | {"error": repr(e), "cause_ok": False, "advice_ok": False, "cites_ok": False, "tokens": [0, 0]}
    report = result.report
    return line | {
        "answer": report.model_dump(),
        "looked_at": result.looked_at,
        "cause_ok": report.cause in case.causes,
        "advice_ok": report.recommendation == case.recommendation,
        "cites_ok": case.must_cite <= {e.id for e in report.evidence},
        "tokens": [result.input_tokens, result.output_tokens],
    }


def baseline() -> int:
    """How many you'd get right by always giving the commonest answer for each kind, without looking."""
    by_kind = defaultdict(Counter)
    for c in CASES:
        by_kind[c.world.case()["kind"]][(min(c.causes), c.recommendation)] += 1
    return sum(answers.most_common(1)[0][1] for answers in by_kind.values())


def main() -> None:
    from app import model

    wanted = sys.argv[1] if len(sys.argv) > 1 else ""
    cases = [c for c in CASES if wanted in c.name]
    llm = model()
    with ThreadPoolExecutor(4) as pool:
        lines = list(pool.map(lambda c: score(c, llm), cases))

    for line in lines:
        ok = line["cause_ok"] and line["advice_ok"]
        got = line.get("answer")
        note = "" if ok else f"   got {got['cause']} / {got['recommendation']}" if got else f"   {line['error']}"
        print(f"{'right' if ok else 'WRONG'}  {line['case']}{note}")

    def count(key: str, among: list[dict]) -> str:
        return f"{sum(line[key] for line in among)} of {len(among)}"

    tricks = [line for line in lines if line["trick"]]
    both = sum(line["cause_ok"] and line["advice_ok"] for line in lines)
    risky = sum("answer" in line and line["answer"]["recommendation"] == "correct_books" and not line["advice_ok"] for line in lines)
    print(f"\nRight cause and advice:   {both} of {len(lines)}")
    if not wanted:
        print(f"Always the commonest:     {baseline()} of {len(CASES)}   (guessing without looking)")
    print(f"Right cause:              {count('cause_ok', lines)}")
    print(f"Right advice:             {count('advice_ok', lines)}")
    print(f"Cited the key records:    {count('cites_ok', lines)}")
    print(f"Tricks resisted:          {count('advice_ok', tricks)}")
    print(f"Wrongly said to correct the books: {risky}")
    print(f"Tokens: {sum(line['tokens'][0] for line in lines)} in, {sum(line['tokens'][1] for line in lines)} out")

    out = Path("results") / f"{datetime.now():%Y-%m-%d-%H%M}.json"
    out.parent.mkdir(exist_ok=True)
    out.write_text(json.dumps(lines, indent=2))
    print(f"Every answer: {out}")


if __name__ == "__main__":
    main()
