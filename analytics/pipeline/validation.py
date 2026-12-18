"""Validate both the candidate and the prior document before comparing snapshots."""

import math
import re

from build_results import DOMAINS, ts

DOMAINS_ALL = {*DOMAINS, "UNCLASSIFIED"}
COUNTS = "questionCount ratedCount understoodCount confusedCount wrongCount taggedQuestionCount repeatCount recentQuestionCount"
OPTIONAL = "questionRatio understoodRate wrongRate feedbackRate repeatRate recentQuestionRatio reviewScore"


def require(condition):
    if not condition:
        raise ValueError("analytics contract")


def text(value):
    require(isinstance(value, str) and value.strip())


def number(value):
    require(type(value) in (float, int) and math.isfinite(value) and 0 <= value <= 100)


def counts(row, names):
    for name in names.split():
        require(type(row[name]) is int and 0 <= row[name] <= 2147483647)


def stamp(value):
    require(isinstance(value, str))
    match = re.fullmatch(
        r"([0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2})(?:\.([0-9]{1,9}))?(?:Z|\+00:00)",
        value,
    )
    require(match)
    # Integer nanoseconds avoid datetime truncation and float rounding.
    whole = ts(match[1] + "Z")
    seconds = (
        whole.toordinal() * 86400 + whole.hour * 3600 + whole.minute * 60 + whole.second
    )
    return seconds * 1_000_000_000 + int((match[2] or "").ljust(9, "0"))


def validate(obj, uid):
    text(uid)
    require(re.fullmatch("[A-Za-z0-9_-]+", uid))
    require(obj["userId"] == uid and "analysisAvailable" not in obj)
    snapshot = stamp(obj["snapshotAt"])
    require(snapshot <= stamp(obj["analyzedAt"]))
    counts(obj, "totalQuestions recentQuestions")
    require(obj["recentQuestions"] <= obj["totalQuestions"])
    for field in ("domainStats", "weakTopics", "nextReviewItems", "repeatedTopics"):
        require(isinstance(obj[field], list))
        for item in obj[field]:
            require(item["domain"] in DOMAINS_ALL)
    stats = obj["domainStats"]
    domains = {s["domain"] for s in stats}
    require(len(domains) == len(stats) and domains.issuperset(DOMAINS))
    for name, total in (
        ("questionCount", "totalQuestions"),
        ("recentQuestionCount", "recentQuestions"),
    ):
        require(sum(s[name] for s in stats) == obj[total])
    for s in stats:
        counts(s, COUNTS)
        number(s["confusionRate"])
        for name in OPTIONAL.split():
            if s[name] is not None:
                number(s[name])
        priority = s["reviewPriority"]
        if s["domain"] == "UNCLASSIFIED":
            require(priority is None and s["reviewScore"] is None)
        elif s["ratedCount"] < 3:
            require(priority == "INSUFFICIENT_DATA" and s["reviewScore"] is None)
        else:
            require(
                priority in ("HIGH", "MEDIUM", "LOW") and s["reviewScore"] is not None
            )
        require(
            s["understoodCount"] + s["confusedCount"] + s["wrongCount"]
            == s["ratedCount"]
            <= s["questionCount"]
        )
        require(s["repeatCount"] <= s["taggedQuestionCount"] <= s["questionCount"])
        if not obj["totalQuestions"]:
            require(
                s["confusionRate"] == 0 and all(s[n] is None for n in OPTIONAL.split())
            )
    require(len(obj["weakTopics"]) <= 5 and len(obj["nextReviewItems"]) <= 5)
    if not obj["totalQuestions"]:
        require(
            len(domains) == 4
            and not (
                obj["weakTopics"] or obj["nextReviewItems"] or obj["repeatedTopics"]
            )
        )
    for topic in obj["weakTopics"]:
        counts(topic, "questionCount confusedCount repeatCount")
        number(topic["confusionRate"])
        text(topic["primaryTag"])
        require(topic["domain"] != "UNCLASSIFIED")
    ids = set()
    for item in obj["nextReviewItems"]:
        require(
            re.fullmatch("[0-7][0-9A-HJKMNP-TV-Z]{25}", item["qaId"])
            and item["qaId"] not in ids
        )
        ids.add(item["qaId"])
        # Java String.isBlank excludes non-breaking spaces and NEXT LINE.
        question = item["question"]
        require(
            isinstance(question, str)
            and any(
                not ch.isspace() or ch in "\u0085\u00a0\u2007\u202f" for ch in question
            )
        )
        if item["primaryTag"] is not None:
            text(item["primaryTag"])
        require(
            item["domain"] != "UNCLASSIFIED"
            and item["reason"] in ("CONFUSED", "WEAK_TOPIC")
        )
    order = []
    for item in obj["repeatedTopics"]:
        counts(item, "questionCount repeatCount")
        text(item["primaryTag"])
        last = stamp(item["lastQuestionAt"])
        require(
            last <= snapshot and item["repeatCount"] == item["questionCount"] - 1 >= 1
        )
        order.append(
            (
                -item["repeatCount"],
                -last,
                item["domain"],
                item["primaryTag"],
            )
        )
    require(order == sorted(order))
    return snapshot
