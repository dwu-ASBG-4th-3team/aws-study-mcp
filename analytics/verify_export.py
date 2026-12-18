"""Offline regression against the Athena CSV and committed response fixtures."""

import csv
import json
import sys
from pathlib import Path

from build_results import build

ROOT = Path(__file__).resolve().parent
FIXTURES = ROOT.parent / "src/test/resources/analytics/results/users"


def verify(path):
    expected = {
        p.parent.name: json.loads(p.read_bytes())
        for p in FIXTURES.glob("*/latest.json")
    }
    if len(expected) != 3:
        raise ValueError("Expected three reference users")
    reference = expected["test-analytics-01"]
    times = reference["snapshotAt"], reference["analyzedAt"]
    with path.open(encoding="utf-8-sig", newline="") as source:
        rows = list(csv.DictReader(source))
    if build(rows, *times) != expected:
        raise ValueError("Athena CSV did not reproduce all reference fields")
    print("CSV -> JSON: all three documents matched")

    # Reconstruct only the typed columns visible in the CSV. This tests SQL logic,
    # not the live Glue schema, export location or Athena engine.
    import duckdb

    fields = {
        "qaid": "qa_id",
        "question": "question",
        "domain": "domain",
        "primarytag": "primary_tag",
        "latestfeedback": "latest_feedback",
        "source": "source",
        "createdat": "created_at",
        "sessionid": "session_id",
    }
    keys = ["pk", "sk", *fields]
    with duckdb.connect(":memory:") as db:
        db.execute("create schema clfqa_dev_analytics")
        columns = ", ".join(f"{key} struct(s varchar)" for key in keys)
        db.execute(
            f"create table clfqa_dev_analytics.qa_export(item struct({columns}))"
        )
        for row in rows:
            item = {key: {"s": row[name] or None} for key, name in fields.items()}
            item.update(pk={"s": "USER#" + row["user_id"]}, sk={"s": row["sk"]})
            db.execute("insert into clfqa_dev_analytics.qa_export values (?)", [item])
        db.execute(
            "insert into clfqa_dev_analytics.qa_export values (?)",
            [{key: {"s": "OTHER"} for key in keys}],
        )
        query = db.execute((ROOT / "extract.sql").read_text(encoding="utf-8"))
        names = [column[0] for column in query.description]
        extracted = [
            dict(zip(names, ("" if v is None else v for v in values)))
            for values in query.fetchall()
        ]
    if len(extracted) != len(rows) or sum(r["is_active_qa"] for r in extracted) != 18:
        raise ValueError("Unexpected SQL row count")
    if build(extracted, *times) != expected:
        raise ValueError("SQL replay mismatch")
    print("SQL replay -> JSON: all three documents matched")

    owner = "test-analytics-empty"
    if build([], *times) or build([], *times, [owner])[owner] != expected[owner]:
        raise ValueError("Physical deletion regression")
    print("Last partition row deleted: absent without roster, zero with eligible owner")


if __name__ == "__main__":
    verify(Path(sys.argv[1]))
