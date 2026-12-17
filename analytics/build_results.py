import csv
import json
import re
from collections import Counter, defaultdict
from datetime import UTC, datetime, timedelta
from pathlib import Path
from zoneinfo import ZoneInfo

DOMAINS = ["CONCEPTS", "SECURITY", "TECH", "BILLING"]


def ts(s):
    value = datetime.fromisoformat(s)
    if value.utcoffset() != timedelta(0):
        raise ValueError("Expected UTC timestamp")
    return value


def ratio(n, d):
    return 100 * n / d if d else None


def rnd(x):
    return round(x, 2) if x is not None else None


def build(rows, snapshot, analyzed, previous_users=()):
    """Include previous result owners so a physically deleted last QA can yield zero."""
    end = ts(snapshot)
    if end > ts(analyzed):
        raise ValueError("Future snapshot")
    # Java ISO_OFFSET_DATE_TIME requires extended dates even for compact CLI input.
    snapshot_at = end.isoformat(timespec="milliseconds").replace("+00:00", "Z")
    users = defaultdict(dict)
    for uid in previous_users:
        users[uid] = {}
    for r in rows:
        u = users[r["user_id"]]
        if not r["sk"].startswith("QA#"):
            continue
        if r["domain"] not in DOMAINS + ["UNCLASSIFIED", ""] or r[
            "latest_feedback"
        ] not in ("", "CONFUSED", "UNDERSTOOD", "WRONG"):
            raise ValueError("Unknown domain or feedback")
        if ts(r["created_at"]) > end:
            raise ValueError("QA newer than snapshot")
        q = dict(r)
        q["domain"] = q["domain"] or "UNCLASSIFIED"
        q["primary_tag"] = " ".join(q["primary_tag"].lower().split()) or None
        q["latest_feedback"] = q["latest_feedback"] or None
        if not q["qa_id"] or not q["question"]:
            raise ValueError("Missing QA fields")
        if q["qa_id"] in u and u[q["qa_id"]] != q:
            raise ValueError("Conflicting QA ID")
        u[q["qa_id"]] = q
    result = {}
    day = end.astimezone(ZoneInfo("Asia/Seoul")).date()
    for uid, items in users.items():
        if not re.fullmatch(r"[A-Za-z0-9_-]+", uid):
            raise ValueError("Invalid user ID")
        qs = list(items.values())
        groups = defaultdict(list)
        for q in qs:
            if q["primary_tag"]:
                groups[q["domain"], q["primary_tag"]].append(q)

        def recent(q):
            return (
                day - timedelta(days=6)
                <= ts(q["created_at"]).astimezone(ZoneInfo("Asia/Seoul")).date()
                <= day
                and ts(q["created_at"]) <= end
            )

        total = len(qs)
        rc = sum(map(recent, qs))
        stats = []
        scores = {}
        topics = []
        repeats = []
        for (d, t), g in groups.items():
            c = sum(q["latest_feedback"] == "CONFUSED" for q in g)
            n = len(g)
            x = {
                "domain": d,
                "primaryTag": t,
                "questionCount": n,
                "confusedCount": c,
                "confusionRate": rnd(ratio(c, n)),
                "repeatCount": n - 1,
            }
            last = max(ts(q["created_at"]) for q in g)
            if n >= 2:
                repeats.append(
                    {
                        "domain": d,
                        "primaryTag": t,
                        "questionCount": n,
                        "repeatCount": n - 1,
                        "lastQuestionAt": last.isoformat(
                            timespec="milliseconds"
                        ).replace("+00:00", "Z"),
                    }
                )
            if d != "UNCLASSIFIED" and (c or n >= 2):
                topics.append((x, ratio(c, n), last))
        for d in DOMAINS + sorted({q["domain"] for q in qs} - set(DOMAINS)):
            g = [q for q in qs if q["domain"] == d]
            n = len(g)
            f = Counter(q["latest_feedback"] for q in g)
            rated = sum(f[k] for k in ["UNDERSTOOD", "CONFUSED", "WRONG"])
            tagged = sum(q["primary_tag"] is not None for q in g)
            rep = sum(len(v) - 1 for (dom, t), v in groups.items() if dom == d)
            rec = sum(map(recent, g))
            cr = ratio(f["CONFUSED"], n) or 0
            rr = ratio(rep, tagged)
            rr2 = ratio(rec, rc)
            score = None
            if d == "UNCLASSIFIED":
                priority = None
            elif rated < 3:
                priority = "INSUFFICIENT_DATA"
            else:
                parts = [(cr, 0.6), (rr, 0.3), (rr2, 0.1)]
                score = sum(v * w for v, w in parts if v is not None) / sum(
                    w for v, w in parts if v is not None
                )
                priority = "HIGH" if score >= 50 else "MEDIUM" if score >= 25 else "LOW"
            scores[d] = score
            stats.append(
                {
                    "domain": d,
                    "questionCount": n,
                    "questionRatio": rnd(ratio(n, total)),
                    "ratedCount": rated,
                    "understoodCount": f["UNDERSTOOD"],
                    "confusedCount": f["CONFUSED"],
                    "wrongCount": f["WRONG"],
                    "understoodRate": rnd(ratio(f["UNDERSTOOD"], rated)),
                    "confusionRate": rnd(cr),
                    "wrongRate": rnd(ratio(f["WRONG"], rated)),
                    "feedbackRate": rnd(ratio(rated, n)),
                    "taggedQuestionCount": tagged,
                    "repeatCount": rep,
                    "repeatRate": rnd(rr),
                    "recentQuestionCount": rec,
                    "recentQuestionRatio": rnd(rr2),
                    "reviewScore": rnd(score),
                    "reviewPriority": priority,
                }
            )
        topics.sort(
            key=lambda a: (
                -a[1],
                -a[0]["repeatCount"],
                -a[2].timestamp(),
                a[0]["domain"],
                a[0]["primaryTag"],
            )
        )
        weak = [a[0] for a in topics[:5]]
        keys = {(x["domain"], x["primaryTag"]) for x in weak}
        candidates = []
        for q in qs:
            d = q["domain"]
            f = q["latest_feedback"]
            t = q["primary_tag"]
            s = scores[d]
            if d == "UNCLASSIFIED" or not (
                f == "CONFUSED" or (f is None and (d, t) in keys)
            ):
                continue
            reason = "CONFUSED" if f == "CONFUSED" else "WEAK_TOPIC"
            candidates.append(
                (
                    (
                        1 if f == "CONFUSED" else 2,
                        s is None,
                        -(s or 0),
                        -ts(q["created_at"]).timestamp(),
                        q["qa_id"],
                    ),
                    {
                        "qaId": q["qa_id"],
                        "question": q["question"],
                        "domain": d,
                        "primaryTag": t,
                        "reason": reason,
                    },
                )
            )
        candidates.sort(key=lambda x: x[0])
        repeats.sort(
            key=lambda x: (
                -x["repeatCount"],
                -ts(x["lastQuestionAt"]).timestamp(),
                x["domain"],
                x["primaryTag"],
            )
        )
        result[uid] = {
            "userId": uid,
            "snapshotAt": snapshot_at,
            "analyzedAt": analyzed,
            "totalQuestions": total,
            "recentQuestions": rc,
            "domainStats": stats,
            "weakTopics": weak,
            "nextReviewItems": [x[1] for x in candidates[:5]],
            "repeatedTopics": repeats,
        }
    return result


if __name__ == "__main__":
    import argparse

    cli = argparse.ArgumentParser()
    cli.add_argument("csv_file", type=Path)
    cli.add_argument("snapshot")
    cli.add_argument("out", type=Path)
    cli.add_argument(
        "--previous-users",
        type=Path,
        help="Eligible prior result owners, one sub per line",
    )
    args = cli.parse_args()
    previous = (
        args.previous_users.read_text(encoding="utf-8-sig").splitlines()
        if args.previous_users
        else []
    )
    analyzed = (
        datetime.now(UTC).isoformat(timespec="milliseconds").replace("+00:00", "Z")
    )
    with args.csv_file.open(encoding="utf-8-sig", newline="") as f:
        results = build(csv.DictReader(f), args.snapshot, analyzed, previous)
    out = args.out
    for uid, obj in results.items():
        p = out / "results" / "users" / uid / "latest.json"
        p.parent.mkdir(parents=True, exist_ok=True)
        temp = p.with_suffix(".tmp")
        temp.write_text(
            json.dumps(obj, ensure_ascii=False, indent=2, allow_nan=False) + "\n",
            encoding="utf-8",
        )
        temp.replace(p)
