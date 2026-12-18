import json
from datetime import timedelta
from uuid import uuid4

from botocore.exceptions import ClientError

from .core import AWS_ERRORS, BUCKET, TERMINAL, Failure, encode, iso, parse

LOCK = "batch-state/_qa_export.lock.json"


def state_key(batch):
    return f"batch-state/{batch}.json"


def unique(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("duplicate field")
    return result


class Conflict(Exception):
    pass


def read(s3, key):
    try:
        response = s3.get_object(Bucket=BUCKET, Key=key)
    except ClientError as exc:
        if (
            exc.response["Error"]["Code"] == "NoSuchKey"
            and exc.response["ResponseMetadata"]["HTTPStatusCode"] == 404
        ):
            return None, None
        raise
    with response["Body"] as body:
        return json.loads(body.read(), object_pairs_hook=unique), response["ETag"]


def put(s3, key, obj, etag):
    condition = {"IfMatch": etag} if etag else {"IfNoneMatch": "*"}
    try:
        return s3.put_object(
            Bucket=BUCKET,
            Key=key,
            Body=encode(obj),
            ContentType="application/json",
            **condition,
        )["ETag"]
    except ClientError as exc:
        if exc.response["ResponseMetadata"]["HTTPStatusCode"] in (409, 412):
            raise Conflict from None
        raise


class State:
    """One invocation owns one version. Never merge a stale writer into a new ETag."""

    def __init__(self, rt, batch):
        self.rt = rt
        self.key = state_key(batch)
        self.owner = uuid4().hex
        self.data = {}
        self.tag = None

    @property
    def s3(self):
        return self.rt.aws("s3")

    def load(self):
        try:
            data, self.tag = read(self.s3, self.key)
            if self.tag and not isinstance(data, dict):
                raise ValueError
            self.data = data or {}
            if self.tag and state_key(self.data["batchId"]) != self.key:
                raise ValueError
        except AWS_ERRORS:
            raise Failure(11, "read", True) from None
        return self.data

    def guard(self, *, refresh=False, margin=0):
        if refresh:
            expected = self.tag
            self.load()
            if not expected or self.tag != expected:
                raise Conflict
        lease = self.data.get("lease") or {}
        if (
            self.data.get("status") in TERMINAL
            or lease.get("owner") != self.owner
            or parse(lease["until"]) <= self.rt.now() + timedelta(seconds=margin)
        ):
            raise Failure(11, "lease_lost", True)

    def save(self, **changes):
        self.guard()
        self._commit(**changes)

    def _commit(self, **changes):
        d = {
            **self.data,
            **changes,
            "updatedAt": iso(self.rt.now()),
            "revision": self.data.get("revision", 0) + 1,
        }
        try:
            self.tag = put(self.s3, self.key, d, self.tag)
        except Conflict:
            # The SDK may have retried a committed PUT after a lost response.
            if self.load() == d:
                return
            raise
        except AWS_ERRORS:
            raise Failure(11, "write", True) from None
        self.data = d

    def acquire(self, kind, scheduled):
        now = self.rt.now()
        for _ in range(3):
            d = self.load()
            if not d:
                if kind != "START":
                    raise Failure(11, "missing")
                d = {
                    "batchId": self.key.split("/")[-1][:-5],
                    "scheduledAt": scheduled,
                    "status": "INITIALIZING",
                    "snapshotAt": None,
                    "exportArn": None,
                    "queryExecutionIds": [],
                    "startedAt": iso(now),
                    "completedAt": None,
                    "users": {},
                    "processedUserCount": 0,
                    "validatedUserCount": 0,
                    "publishedUserCount": 0,
                    "currentUserCount": 0,
                    "failedUserCount": 0,
                    "sequence": 0,
                    "mode": "publish" if self.rt.publish else "validate",
                }
            if d["status"] in TERMINAL:
                return False
            if kind == "RESULT" and d["status"] != "PROCESSING":
                return False
            if kind == "CHECK" and d["status"] == "INITIALIZING":
                return False
            if d.get("lease") and parse(d["lease"]["until"]) > now:
                return False
            schedule = d.get("schedule")
            if schedule and schedule["confirmed"]:
                due = parse(schedule["at"])
                if (
                    kind == "START"
                    and schedule["target"] != "START"
                    and now <= due + timedelta(seconds=180)
                ):
                    return False
                if now < due:
                    return False
                if (
                    kind == "CHECK"
                    and schedule["target"] == "RESULT"
                    and now <= due + timedelta(seconds=180)
                ):
                    return False
            recovery = bool(
                d.get("lease")
                or d.get("errorCode")
                or (schedule and not schedule["confirmed"])
                or (schedule and now > parse(schedule["at"]) + timedelta(seconds=180))
            )
            d["recoveryCount"] = d.get("recoveryCount", 0) + int(recovery)
            if kind == "CHECK":
                d["lastCheckedAt"] = iso(now)
                d["checks"] = d.get("checks", 0) + 1
            d["lease"] = {
                "owner": self.owner,
                "until": iso(now + timedelta(seconds=330 if kind == "RESULT" else 75)),
            }
            try:
                self._commit(**d)
                return True
            except Conflict:
                continue
        raise Failure(11, "contended", True)

    def record_export_audit(self, arn):
        # Metadata-only CAS. Never reopen a failed batch or change its outcome.
        d = self.data
        if d["status"] != "FAILED" or d.get("exportArn") or d.get("exportCheckedAt"):
            raise Conflict
        self._commit(exportArn=arn, exportCheckedAt=iso(self.rt.now()))

    def claim_repair(self, reason):
        # ETag from the inspected version fences a concurrent worker or inspector.
        now = self.rt.now()
        lease = self.data.get("lease")
        if self.data["status"] in TERMINAL or (lease and parse(lease["until"]) > now):
            raise Conflict
        self._commit(
            lease={"owner": self.owner, "until": iso(now + timedelta(seconds=75))},
            lastCheckedAt=iso(now),
            recoveryReason=reason,
            recoveryCount=self.data.get("recoveryCount", 0) + 1,
            repairAttempts=self.data.get("repairAttempts", 0) + 1,
        )

    def finish(self, status, **fields):
        self.save(
            status=status,
            lease=None,
            completedAt=iso(self.rt.now()),
            schedule=None,
            **fields,
        )

    def glue_lock(self, release=False):
        # Never steal the catalog while an orphaned Athena query might still read it.
        self.guard()
        if release and not self.data.get("catalogSafe"):
            raise Failure(11, "unsafe_release")
        me = self.data["batchId"]
        try:
            for _ in range(3):
                lock, tag = read(self.s3, LOCK)
                owner = lock and lock["owner"]
                if release and owner != me:
                    return False
                if not release and owner == me:
                    return True
                if owner and owner != me:
                    other, _ = read(self.s3, state_key(owner))
                    if not other or other.get("batchId") != owner:
                        return False
                    if not other.get("catalogSafe"):
                        ids = other.get("queryExecutionIds")
                        if other.get("status") != "FAILED" or not ids:
                            return False
                        # A cancellation request alone does not fence the old query.
                        for qid in ids:
                            query = self.rt.aws("athena").get_query_execution(
                                QueryExecutionId=qid
                            )
                            if query["QueryExecution"]["Status"]["State"] not in (
                                "SUCCEEDED",
                                "CANCELLED",
                                "FAILED",
                            ):
                                return False
                try:
                    self.guard(refresh=True)
                    put(
                        self.s3,
                        LOCK,
                        {"owner": None if release else me, "nonce": uuid4().hex},
                        tag,
                    )
                    return True
                except Conflict:
                    continue
            return False
        except AWS_ERRORS:
            raise Failure(11, "catalog_lock", True) from None
