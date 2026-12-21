"""Read-only observations after the recovery sweep. Never claim a batch."""

import re
from datetime import date, time
from zoneinfo import ZoneInfo

from .core import AWS_ERRORS, BUCKET, TERMINAL, digest, emit
from .results import EXCLUDED, PREFIX
from .store import read
from .validation import stamp, validate

FIRST_DAILY = date(2026, 12, 20)
MAX_USERS = 25
MAX_PAGES = 4


def anomaly(batch, reason, **counts):
    emit("operations_anomaly", {"batchId": batch}, reason=reason, **counts)


def observe(rt, context, batch, loaded, state, can_audit):
    local = rt.now().astimezone(ZoneInfo("Asia/Seoul"))
    if (
        local.date() < FIRST_DAILY
        or local.strftime("analytics-%Y%m%d") != batch
        or local.time() < time(3, 10)
    ):
        return
    if not loaded:
        return anomaly(batch, "state_unavailable")
    if not state:
        return anomaly(batch, "batch_missing")
    if state["status"] not in TERMINAL:
        if local.time() >= time(4, 30):
            anomaly(batch, "batch_delayed")
        return
    if state["mode"] == "validate" or state["status"] == "FAILED":
        return
    roster = set(state["roster"])
    outcomes = state["users"]
    success = {key for key, value in outcomes.items() if value in ("SAVED", "CURRENT")}
    failed = {key for key, value in outcomes.items() if value.startswith("ANALYTICS_")}
    values = list(outcomes.values())
    if (
        state["mode"] != "publish"
        or len(roster) != state["targetCount"]
        or len(roster) != len(state["roster"])
        or roster != success | failed
        or set(outcomes) != roster
        or len(success) != state["processedUserCount"]
        or len(failed) != state["failedUserCount"]
        or values.count("SAVED") != state["publishedUserCount"]
        or values.count("CURRENT") != state["currentUserCount"]
        or bool(failed) != (state["status"] == "PARTIAL_FAILED")
    ):
        return anomaly(batch, "publication_mismatch")
    # Failed users retain prior documents and already have a dedicated alarm.
    if success and local.minute < 2:
        if not can_audit:
            emit("audit_deferred", {"batchId": batch}, reason="recovery_priority")
            return
        try:
            audit(
                rt.aws("s3"),
                context,
                batch,
                success,
                stamp(state["snapshotAt"]),
                (local.date() - FIRST_DAILY).days * 20 + local.hour - 4,
            )
        except AWS_ERRORS:
            anomaly(batch, "audit_unavailable")


def audit(s3, context, batch, success, snapshot, slot):
    # The frozen roster contains hashes only. Resolve just this hour's slice in memory.
    ordered = sorted(success)
    start = (slot * MAX_USERS) % len(ordered)
    wanted = set((ordered[start:] + ordered[:start])[:MAX_USERS])
    owners = {}
    unverified = 0
    args = {"Bucket": BUCKET, "Prefix": PREFIX}
    for page_number in range(1, MAX_PAGES + 1):
        if context.get_remaining_time_in_millis() < 35000:
            return anomaly(batch, "audit_incomplete")
        page = s3.list_objects_v2(**args)
        objects = page.get("Contents", [])
        if page["KeyCount"] != len(objects) or type(page["IsTruncated"]) is not bool:
            return anomaly(batch, "audit_incomplete")
        for item in objects:
            match = re.fullmatch(
                r"results/users/([A-Za-z0-9_-]+)/latest\.json", item["Key"]
            )
            if match and match[1] not in EXCLUDED and digest(match[1]) in wanted:
                if item.get("Size", 0) > 4 * 1024 * 1024:
                    return anomaly(batch, "audit_incomplete")
                owners[item["Key"]] = match[1]
        if not page["IsTruncated"] or len(owners) == len(wanted):
            break
        if page_number < MAX_PAGES:
            args["ContinuationToken"] = page["NextContinuationToken"]
    else:
        # A truncated listing cannot establish absence for the unresolved hashes.
        unverified = len(wanted) - len(owners)

    missing = len(wanted) - len(owners) - unverified
    stale = invalid = unavailable = 0
    for index, (key, uid) in enumerate(owners.items()):
        if context.get_remaining_time_in_millis() < 35000:
            unverified += len(owners) - index
            break
        try:
            obj, tag = read(s3, key)
            if not tag:
                missing += 1
            elif validate(obj, uid) < snapshot:
                stale += 1
        except (ValueError, KeyError, TypeError, OverflowError):
            invalid += 1
        except AWS_ERRORS:
            unavailable += 1
    if missing or stale or invalid or unavailable:
        action = "operations_anomaly"
    elif unverified:
        action = "audit_incomplete"
    else:
        action = "operations_checked"
    emit(
        action,
        {"batchId": batch},
        reason="audit_incomplete" if unverified else "publication_audit",
        sampled=len(wanted) - unverified,
        unverified=unverified,
        successfulTargets=len(success),
        missing=missing,
        stale=stale,
        invalid=invalid,
        unavailable=unavailable,
    )
