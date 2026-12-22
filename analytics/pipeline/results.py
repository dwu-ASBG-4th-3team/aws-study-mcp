import csv
import io
import re
from itertools import groupby

from botocore.exceptions import BotoCoreError, ClientError
from build_results import build

from .core import AWS_ERRORS, BUCKET, Failure, digest, emit, iso
from .schedule import reserve
from .store import Conflict, put, read
from .validation import stamp, validate

FIELDS = [
    "user_id",
    "sk",
    "qa_id",
    "question",
    "domain",
    "primary_tag",
    "latest_feedback",
    "source",
    "created_at",
    "session_id",
    "is_active_qa",
]


PREFIX = "results/users/"
EXCLUDED = frozenset({"test-analytics-01", "test-analytics-02", "test-analytics-empty"})


def existing_users(s3):
    """Finish enumeration before allowing any writes, including on a resumed run."""
    ids = set()
    tokens = set()
    args = {"Bucket": BUCKET, "Prefix": PREFIX}
    try:
        while True:
            page = s3.list_objects_v2(**args)
            objects = page.get("Contents", [])
            if (
                page["KeyCount"] != len(objects)
                or type(page["IsTruncated"]) is not bool
            ):
                raise Failure(10, "list_incomplete", True)
            for obj in objects:
                match = re.fullmatch(
                    r"results/users/([A-Za-z0-9_-]+)/latest\.json", obj["Key"]
                )
                if match and match[1] not in EXCLUDED:
                    ids.add(match[1])
            if not page["IsTruncated"]:
                return ids
            token = page.get("NextContinuationToken")
            if not token or token in tokens:
                raise Failure(10, "list_incomplete", True)
            tokens.add(token)
            args["ContinuationToken"] = token
    except AWS_ERRORS:
        raise Failure(10, "list_results", True) from None


def groups(reader):
    previous = None
    for uid, group in groupby(reader, key=lambda r: r["user_id"]):
        if (
            not uid
            or not re.fullmatch("[A-Za-z0-9_-]+", uid)
            or (previous and uid <= previous)
        ):
            raise ValueError("invalid user ordering")
        previous = uid
        yield uid, group


ULID = re.compile(r"[0-7][0-9A-HJKMNP-TV-Z]{25}")
WEB_ANSWER = re.compile(
    rf"WEB_ANSWER#{ULID.pattern}#"
    r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"
)


def saved_before(row, snapshot):
    """A claim or conversation alone is not proof of a committed QA."""
    sk = row["sk"]
    if sk.startswith("FB#"):
        qa_id, created = row["qa_id"], row["created_at"]
        if not ULID.fullmatch(qa_id) or sk != f"FB#{qa_id}#{created}":
            return False
        try:
            return stamp(created) <= snapshot
        except ValueError:
            return False
    if sk.startswith("IDEM#"):
        single, batch = row["qa_id"], row.get("batch_qa", "")
        return bool(single) != bool(batch) and bool(ULID.fullmatch(single or batch))
    if sk.startswith("SESSION#"):
        return bool(ULID.fullmatch(row.get("recorded_message", ""))) and bool(
            ULID.fullmatch(sk[8:])
        )
    return False


def export_users(reader, expected, snapshot):
    # The current table contains USER# items only. A filtered or truncated
    # extract must never be interpreted as evidence that QA was deleted.
    count = 0
    eligible = set()
    for uid, group in groups(reader):
        last = None
        for row in group:
            count += 1
            sk = row["sk"]
            if (
                None in row
                or None in row.values()
                or not sk
                or (last and sk <= last)
                or row["is_active_qa"].lower() != str(sk.startswith("QA#")).lower()
            ):
                raise Failure(9, "invalid_export_row")
            last = sk
            # Answer/cancel markers count toward Export completeness, not QA history.
            if WEB_ANSWER.fullmatch(sk):
                continue
            if not re.fullmatch(r"(QA|SESSION|MSG|FB|IDEM)#.+", sk, re.DOTALL):
                raise Failure(9, "invalid_export_row")
            if uid not in EXCLUDED and (
                sk.startswith("QA#") or saved_before(row, snapshot)
            ):
                eligible.add(uid)
    if count != expected:
        raise Failure(8, "export_count_mismatch")
    return eligible


def targets(state, rows, signature):
    eligible = export_users(
        rows(), state.data["exportItemCount"], stamp(state.data["snapshotAt"])
    )
    listed = existing_users(state.s3)
    candidates = eligible | listed
    roster = state.data.get("roster")
    if roster is None:
        roster = sorted(digest(uid) for uid in candidates)
        state.save(
            csvTag=signature,
            targetCount=len(roster),
            roster=roster,
            priorOwners=sorted(digest(uid) for uid in listed),
            analyzedAt=iso(state.rt.now()),
        )
    frozen = set(roster)
    selected = {uid for uid in candidates if digest(uid) in frozen}
    prior = set(state.data.get("priorOwners", []))
    missing = prior - {digest(uid) for uid in listed}
    if not eligible <= selected or frozen - {digest(uid) for uid in selected} - missing:
        raise Failure(10, "roster_changed", True)
    # The roster stores hashes only. Never recreate a missing prior object.
    for key in sorted(missing & frozen):
        yield key, None, [], True
    for uid, group in groups(rows()):
        if uid in eligible and digest(uid) not in missing:
            yield (
                digest(uid),
                uid,
                [r for r in group if r["sk"].startswith("QA#")],
                uid in listed,
            )
    for uid in sorted(selected - eligible):
        yield digest(uid), uid, [], True


def publish(state, uid, obj, *, require_existing=False):
    if (
        uid in EXCLUDED
        or not state.rt.publish
        or state.data.get("mode") != "publish"
        or state.data["status"] != "PROCESSING"
    ):
        raise Failure(11, "publication_disabled")
    s3 = state.s3
    snapshot = validate(obj, uid)
    if obj["snapshotAt"] != state.data["snapshotAt"]:
        raise Failure(9, "snapshot_mismatch")
    key = f"results/users/{uid}/latest.json"
    for _ in range(3):
        prior, tag = read(s3, key)
        if require_existing and not tag:
            raise Failure(10, "prior_missing")
        if tag and validate(prior, uid) >= snapshot:
            return "CURRENT"
        state.guard(refresh=True, margin=25)
        try:
            put(s3, key, obj, tag)
            return "SAVED"
        except Conflict:
            continue
        except ClientError as exc:
            status = exc.response["ResponseMetadata"]["HTTPStatusCode"]
            if (
                status < 500
                and status != 408
                and exc.response["Error"]["Code"] != "RequestTimeout"
            ):
                raise
            break
        except (BotoCoreError, OSError):
            # A lost PUT response may hide a committed object. Verify before counting.
            break
    prior, tag = read(s3, key)
    if tag and validate(prior, uid) >= snapshot:
        return "CURRENT"
    raise Failure(10, "publication_conflict")


def process_user(state, uid, rows, listed):
    d = state.data
    if listed:
        try:
            prior, tag = read(state.s3, f"{PREFIX}{uid}/latest.json")
            if not tag:
                return "ANALYTICS_010"
            validate(prior, uid)
        except AWS_ERRORS:
            return "ANALYTICS_010"
    try:
        obj = build(
            rows,
            d["snapshotAt"],
            d["analyzedAt"],
            previous_users=[uid] if not rows else (),
        )[uid]
        validate(obj, uid)
    except (KeyError, TypeError, ValueError, OverflowError):
        return "ANALYTICS_009"
    if d["mode"] == "validate":
        return "VALIDATED"
    try:
        return publish(state, uid, obj, require_existing=listed)
    except Failure as exc:
        if exc.code != "ANALYTICS_010":
            raise
        return exc.code
    except AWS_ERRORS:
        return "ANALYTICS_010"


def result(state, context):
    d = state.data
    if d.get("mode") != ("publish" if state.rt.publish else "validate"):
        raise Failure(11, "mode_changed")
    if context.get_remaining_time_in_millis() < 35000:
        return reserve(state, "RESULT")
    try:
        response = state.s3.get_object(Bucket=BUCKET, Key=d["outputKey"])
        with response["Body"] as body:
            if response["ContentLength"] > 32 * 1024 * 1024:
                raise Failure(9, "csv_limit")
            raw = body.read()
            if len(raw) != response["ContentLength"]:
                raise Failure(8, "csv_truncated", True)
    except Failure:
        raise
    except AWS_ERRORS:
        raise Failure(8, "csv_read", True) from None
    signature = response["ETag"]
    if d.get("csvTag", signature) != signature:
        raise Failure(9, "csv_changed")

    def rows():
        reader = csv.DictReader(
            io.TextIOWrapper(io.BytesIO(raw), encoding="utf-8-sig", newline=""),
            strict=True,
        )
        if reader.fieldnames != FIELDS + d.get("historyColumns", []):
            raise Failure(9, "csv_header")
        return reader

    try:
        for key, uid, group, listed in targets(state, rows, signature):
            d = state.data
            if key in d["users"]:
                continue
            if context.get_remaining_time_in_millis() < 35000:
                return reserve(state, "RESULT")
            outcome = (
                "ANALYTICS_010"
                if uid is None
                else process_user(state, uid, group, listed)
            )
            failed = outcome.startswith("ANALYTICS_")
            state.save(
                users={**d["users"], key: outcome},
                lastProgressAt=iso(state.rt.now()),
                repairAttempts=0,
                validatedUserCount=d.get("validatedUserCount", 0)
                + int(outcome == "VALIDATED"),
                publishedUserCount=d.get("publishedUserCount", 0)
                + int(outcome == "SAVED"),
                currentUserCount=d.get("currentUserCount", 0)
                + int(outcome == "CURRENT"),
                processedUserCount=d["processedUserCount"] + int(not failed),
                failedUserCount=d["failedUserCount"] + int(failed),
            )
            if failed:
                emit("user_failed", state.data, errorCode=outcome)
    except (ValueError, KeyError, csv.Error):
        raise Failure(9, "csv_invalid") from None
    d = state.data
    if len(d["users"]) != d["targetCount"]:
        raise Failure(11, "progress_mismatch")
    status = "COMPLETED"
    code = None
    if d["failedUserCount"]:
        status = "PARTIAL_FAILED" if d["processedUserCount"] else "FAILED"
        code = next(v for v in d["users"].values() if v.startswith("ANALYTICS_"))
    state.finish(status, errorCode=code)
