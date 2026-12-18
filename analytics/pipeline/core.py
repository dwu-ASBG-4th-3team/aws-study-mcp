import hashlib
import json
import os
import re
from dataclasses import dataclass
from datetime import UTC, datetime
from functools import cache
from zoneinfo import ZoneInfo

import boto3
from botocore.config import Config
from botocore.exceptions import BotoCoreError, ClientError

AWS_ERRORS = (
    BotoCoreError,
    ClientError,
    OSError,
    ValueError,
    KeyError,
    TypeError,
    OverflowError,
)

TERMINAL = {"COMPLETED", "PARTIAL_FAILED", "FAILED"}
REGION = "ap-northeast-2"
ACCOUNT = "202111353453"
TABLE = "clfqa-dev-qa"
TABLE_ARN = f"arn:aws:dynamodb:{REGION}:{ACCOUNT}:table/{TABLE}"
BUCKET = "clfqa-dev-analytics-asbg4"
DATABASE = "clfqa_dev_analytics"
GLUE_TABLE = "qa_export"
WORKGROUP = "clfqa-dev-analytics"
OUTPUT = "athena-output/"
RAW = "raw/snapshots"
FUNCTION = f"arn:aws:lambda:{REGION}:{ACCOUNT}:function:clfqa-dev-analytics-"


class Failure(Exception):
    def __init__(self, number, reason, retry=False):
        self.code = f"ANALYTICS_{number:03d}"
        self.reason = reason
        self.retry = retry
        super().__init__(self.code + "/" + reason)


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


def encode(obj):
    return json.dumps(
        obj, allow_nan=False, ensure_ascii=False, separators=(",", ":")
    ).encode()


def iso(value):
    return (
        value.astimezone(UTC).isoformat(timespec="milliseconds").replace("+00:00", "Z")
    )


def parse(value):
    return datetime.fromisoformat(value)


def identify(kind, event):
    try:
        if (
            not isinstance(event, dict)
            or event.get("eventType") != "ANALYTICS_BATCH_" + kind
        ):
            raise ValueError
        if kind == "START":
            raw = event["scheduledAt"]
            if not re.fullmatch(
                r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?(?:Z|[+-](?:[01]\d|2[0-3]):[0-5]\d)",
                raw,
                re.ASCII,
            ):
                raise ValueError
            stamp = parse(raw)
            return stamp.astimezone(ZoneInfo("Asia/Seoul")).strftime(
                "analytics-%Y%m%d"
            ), iso(stamp)
        batch = event["batchId"]
        if not re.fullmatch(r"analytics-[0-9]{8}", batch):
            raise ValueError
        datetime.strptime(batch, "analytics-%Y%m%d")
        return batch, None
    except (TypeError, KeyError, ValueError, OverflowError):
        raise Failure(5, "event") from None


@cache
def client(service):
    return boto3.client(
        service,
        region_name=REGION,
        config=Config(
            retries={"total_max_attempts": 3, "mode": "standard"},
            connect_timeout=2,
            read_timeout=5,
        ),
    )


@dataclass
class Runtime:
    role: str
    publish: bool = False
    aws: object = client
    now: object = lambda: datetime.now(UTC)

    @classmethod
    def environment(cls):
        role = os.getenv("SCHEDULER_ROLE_ARN", "")
        if not re.fullmatch(f"arn:aws:iam::{ACCOUNT}:role/[A-Za-z0-9_+=,.@/-]+", role):
            raise Failure(12, "scheduler_role")
        if os.getenv("AWS_REGION", REGION) != REGION:
            raise Failure(11, "region")
        return cls(role, os.getenv("ANALYTICS_PUBLISH", "false") == "true")


def emit(action, state, **fields):
    plan = state.get("schedule") or {}
    safe = {
        k: state[k]
        for k in (
            "batchId",
            "status",
            "exportMs",
            "queryMs",
            "scannedBytes",
            "targetCount",
            "processedUserCount",
            "validatedUserCount",
            "publishedUserCount",
            "currentUserCount",
            "failedUserCount",
            "errorCode",
            "recoveryCount",
            "repairAttempts",
            "lastCheckedAt",
            "recoveryReason",
            "mode",
        )
        if k in state
    }
    safe.update(
        scheduleName=plan.get("name"),
        scheduleTarget=plan.get("target"),
        scheduleAt=plan.get("at"),
        scheduleConfirmed=plan.get("confirmed"),
        scheduleSequence=state.get("sequence"),
        leaseUntil=(state.get("lease") or {}).get("until"),
    )
    print(json.dumps({**safe, "action": action, **fields}, separators=(",", ":")))
