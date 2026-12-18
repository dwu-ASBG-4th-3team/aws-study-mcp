from datetime import timedelta
from uuid import NAMESPACE_URL, uuid5

from .core import (
    ACCOUNT,
    AWS_ERRORS,
    BUCKET,
    RAW,
    TABLE,
    TABLE_ARN,
    Failure,
    iso,
    parse,
)
from .schedule import reserve
from .store import Conflict


def reconcile(ddb, request):
    # Never resubmit an ambiguous request after the token window.
    page = ddb.list_exports(TableArn=TABLE_ARN, MaxResults=25)
    for item in page.get("ExportSummaries", []):
        desc = ddb.describe_export(ExportArn=item["ExportArn"])["ExportDescription"]
        if desc.get("ClientToken") == request["ClientToken"]:
            return desc
    raise Failure(6, "export_reconciliation_required")


def start(state):
    d = state.data
    try:
        ddb = state.rt.aws("dynamodb")
        if not d.get("snapshotAt"):
            pitr = ddb.describe_continuous_backups(TableName=TABLE)[
                "ContinuousBackupsDescription"
            ]["PointInTimeRecoveryDescription"]
            if pitr.get("PointInTimeRecoveryStatus") != "ENABLED":
                raise Failure(6, "pitr_disabled")
            snapshot = min(parse(d["scheduledAt"]), pitr["LatestRestorableDateTime"])
            if snapshot < pitr["EarliestRestorableDateTime"]:
                raise Failure(6, "pitr_range")
            request = {
                "TableArn": TABLE_ARN,
                "ExportType": "FULL_EXPORT",
                "ExportFormat": "DYNAMODB_JSON",
                "ExportTime": iso(snapshot),
                "S3Bucket": BUCKET,
                "S3BucketOwner": ACCOUNT,
                "S3Prefix": RAW,
                "ClientToken": str(
                    uuid5(NAMESPACE_URL, TABLE_ARN + "/" + d["batchId"])
                ),
            }
            state.save(
                snapshotAt=request["ExportTime"],
                exportRequest=request,
                exportStartedAt=iso(state.rt.now()),
            )
            d = state.data
        arn = d.get("exportArn")
        if not arn:
            req = {**d["exportRequest"], "ExportTime": parse(d["snapshotAt"])}
            elapsed = state.rt.now() - parse(d["exportStartedAt"])
            if elapsed >= timedelta(hours=8):
                desc = reconcile(ddb, req)
            elif elapsed >= timedelta(hours=1):
                raise Failure(7, "export_timeout")
            else:
                state.guard(refresh=True)
                desc = ddb.export_table_to_point_in_time(**req)["ExportDescription"]
            arn = desc["ExportArn"]
    except (Failure, Conflict):
        raise
    except AWS_ERRORS:
        raise Failure(6, "export_request", True) from None
    state.save(exportArn=arn, status="EXPORT_IN_PROGRESS")
    if state.rt.now() - parse(d["exportStartedAt"]) >= timedelta(hours=1):
        raise Failure(7, "export_timeout")
    reserve(state, "CHECK")


def check_export(state):
    d = state.data

    def elapsed():
        return (state.rt.now() - parse(d["exportStartedAt"])).total_seconds()

    if elapsed() >= 3600:
        raise Failure(7, "export_timeout")
    try:
        ex = state.rt.aws("dynamodb").describe_export(ExportArn=d["exportArn"])[
            "ExportDescription"
        ]
    except AWS_ERRORS:
        raise Failure(7, "describe_export", True) from None
    if elapsed() >= 3600:
        raise Failure(7, "export_timeout")
    if ex["ExportStatus"] == "IN_PROGRESS":
        reserve(state, "CHECK")
        return False
    if ex["ExportStatus"] != "COMPLETED":
        raise Failure(7, "export_failed")
    arn = d["exportArn"]
    if (
        not arn.startswith(TABLE_ARN + "/export/")
        or ex["ExportArn"] != arn
        or ex["TableArn"] != TABLE_ARN
        or ex["S3Bucket"] != BUCKET
        or ex["S3Prefix"] != RAW
        or ex["ExportType"] != "FULL_EXPORT"
        or ex["ExportFormat"] != "DYNAMODB_JSON"
        or ex["ExportTime"] != parse(d["snapshotAt"])
    ):
        raise Failure(7, "export_identity")
    prefix = f"{RAW}/AWSDynamoDB/{arn.rsplit('/', 1)[1]}/"
    if ex.get("ExportManifest") and ex["ExportManifest"] not in (
        prefix + "manifest-summary.json",
        prefix + "manifest-files.json",
        f"s3://{BUCKET}/{prefix}manifest-files.json",
        f"s3://{BUCKET}/{prefix}manifest-summary.json",
    ):
        raise Failure(7, "manifest")
    count = ex.get("ItemCount")
    if type(count) is not int or count < 0:
        raise Failure(7, "export_count")
    state.save(
        exportItemCount=count,
        dataLocation=f"s3://{BUCKET}/{prefix}data/",
        exportMs=int(elapsed() * 1000),
    )
    return True
