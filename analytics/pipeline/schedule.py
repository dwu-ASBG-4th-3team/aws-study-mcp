import json
from datetime import timedelta

from botocore.exceptions import ClientError

from .core import AWS_ERRORS, FUNCTION, Failure, digest, encode, iso, parse

RETRY_POLICY = {"MaximumRetryAttempts": 3, "MaximumEventAgeInSeconds": 180}


def event_for(d, target):
    key = "scheduledAt" if target == "START" else "batchId"
    return {"eventType": "ANALYTICS_BATCH_" + target, key: d[key]}


def reserve(state, target, *, repair=False):
    d = state.data
    now = state.rt.now()
    plan = d.get("schedule")
    if not plan or plan["target"] != target or parse(plan["at"]) <= now:
        seq = d["sequence"] + 1
        at = (now + timedelta(seconds=60 + bool(now.microsecond))).replace(
            microsecond=0
        )
        plan = {
            "name": f"clfqa-dev-{d['batchId']}-{target.lower()}-{seq}",
            "target": target,
            "at": iso(at),
            "confirmed": False,
        }
        state.save(sequence=seq, schedule=plan)
    event = event_for(d, target)
    spec = {
        "Name": plan["name"],
        "GroupName": "default",
        "ActionAfterCompletion": "DELETE",
        "ScheduleExpression": "at(" + plan["at"][:19] + ")",
        "ScheduleExpressionTimezone": "UTC",
        "FlexibleTimeWindow": {"Mode": "OFF"},
        "Target": {
            "Arn": FUNCTION + target.lower(),
            "RoleArn": state.rt.role,
            "RetryPolicy": RETRY_POLICY.copy(),
            "Input": encode(event).decode(),
        },
    }
    try:
        state.guard(refresh=True)
        scheduler = state.rt.aws("scheduler")
        try:
            scheduler.create_schedule(**spec, ClientToken=digest(plan["name"]))
        except ClientError as exc:
            if exc.response["Error"]["Code"] != "ConflictException":
                raise
            existing = scheduler.get_schedule(Name=plan["name"], GroupName="default")
            actual = existing["Target"]
            if (
                existing.get("State") != "ENABLED"
                or any(existing.get(k) != v for k, v in spec.items() if k != "Target")
                or actual["Arn"] != spec["Target"]["Arn"]
                or actual["RoleArn"] != state.rt.role
                or actual.get("RetryPolicy") != RETRY_POLICY
                or json.loads(actual["Input"]) != event
            ):
                raise Failure(12, "schedule_mismatch")
    except Failure:
        raise
    except AWS_ERRORS:
        raise Failure(12, "schedule_create", True) from None
    state.save(
        schedule={**plan, "confirmed": True},
        lease=None,
        errorCode=d.get("errorCode") if repair else None,
        attempts=d.get("attempts", 0) if repair else 0,
        repairAttempts=d.get("repairAttempts", 0) if repair else 0,
    )
