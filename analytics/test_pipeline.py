"""All network calls are replaced, including the SDK service boundary."""

import csv
import io
import json
import unittest
from contextlib import redirect_stdout
from datetime import timedelta
from pathlib import Path
from unittest.mock import Mock, patch

from botocore.exceptions import ClientError
from botocore.session import Session
from botocore.validate import validate_parameters
from build_results import build
from inspect_batch import inspect
from pipeline import monitor
from pipeline.core import (
    BUCKET,
    FUNCTION,
    TABLE_ARN,
    Failure,
    Runtime,
    encode,
    identify,
    iso,
    parse,
)
from pipeline.handlers import run
from pipeline.query import DEST, SQL, history_columns
from pipeline.recovery import EVENT, recover
from pipeline.results import FIELDS, export_users, publish
from pipeline.store import LOCK, Conflict, State, state_key
from pipeline.validation import validate

ROOT = Path(__file__).resolve().parents[1]
USERS = ROOT / "src/test/resources/analytics/results/users"
EXPECTED = {
    p.parent.name: json.loads(p.read_bytes()) for p in USERS.glob("*/latest.json")
}
FIXTURE = "test-analytics-01"
UID = "00000000-0000-4000-8000-000000000001"
SECOND = UID[:-1] + "2"
THIRD = UID[:-1] + "3"
EMPTY = "test-analytics-empty"
BATCH = "analytics-20261219"
START = {"eventType": "ANALYTICS_BATCH_START", "scheduledAt": "2026-12-18T18:00:00Z"}
KEY = state_key(BATCH)
EXPORT = TABLE_ARN + "/export/01234567890123-abcdef12"
QID = "11111111-2222-3333-4444-555555555555"
MODELS = {
    s: Session().get_service_model(s)
    for s in ("glue", "s3", "scheduler", "athena", "dynamodb")
}


def csv_bytes(rows, extra=()):
    f = io.StringIO()
    writer = csv.DictWriter(f, FIELDS + list(extra))
    writer.writeheader()
    writer.writerows(rows)
    return f.getvalue().encode("utf-8-sig")


def web_answer(cancelled=False):
    # Synthetic DynamoDB JSON from answerMarker, projected as in extract.sql.
    session = "0" * 26
    request = f"abcdef01-0000-4000-8000-{int(cancelled):012d}"
    item = {
        "PK": {"S": f"USER#{UID}"},
        "SK": {"S": f"WEB_ANSWER#{session}#{request}"},
        "cancelled": {"BOOL": cancelled},
        "expiresAt": {"N": "1800000000"},
    }
    return {
        "user_id": item["PK"]["S"][5:],
        "sk": item["SK"]["S"],
        "domain": "UNCLASSIFIED",
        "is_active_qa": "false",
    }


def reconstructed():
    UID = FIXTURE
    # Synthetic, not a copy of the original Athena extract. Use only known QA text.
    records = []

    def qa(uid, domain, rating, tag="", review=None, time="2026-11-22T00:00:00Z"):
        row = EXPECTED[uid]["nextReviewItems"][review] if review is not None else {}
        qid = row.get("qaId", f"{len(records):026}")
        records.append(
            {
                "user_id": uid,
                "sk": "QA#" + qid,
                "qa_id": qid,
                "question": row.get("question", "sample,\ntext"),
                "created_at": time,
                "primary_tag": tag,
                "domain": domain,
                "latest_feedback": rating,
                "source": "USER",
                "session_id": "",
                "is_active_qa": "true",
            }
        )

    qa(UID, "CONCEPTS", "CONFUSED", review=2)
    qa(UID, "CONCEPTS", "WRONG")
    qa(UID, "CONCEPTS", "UNDERSTOOD")
    qa(UID, "SECURITY", "CONFUSED", " IAM ", 0, "2026-11-24T01:09:20.000Z")
    qa(UID, "SECURITY", "CONFUSED", "iam", 1)
    qa(UID, "SECURITY", "UNDERSTOOD", "Iam")
    qa(UID, "SECURITY", "WRONG")
    qa(UID, "SECURITY", "")
    qa(UID, "TECH", "CONFUSED", "s3", 3, "2026-11-24T05:09:20.000Z")
    qa(UID, "TECH", "UNDERSTOOD", "S3")
    qa(UID, "TECH", "UNDERSTOOD", "ec2")
    qa(UID, "TECH", "", "vpc")
    qa(UID, "BILLING", "UNDERSTOOD")
    qa(UID, "BILLING", "UNDERSTOOD")
    qa(UID, "UNCLASSIFIED", "CONFUSED")
    second = "test-analytics-02"
    qa(second, "BILLING", "CONFUSED", review=0, time="2026-11-24T00:00:00Z")
    qa(second, "TECH", "CONFUSED", review=1)
    qa(second, "TECH", "UNDERSTOOD")
    for uid, prefix, n in [(UID, "FB", 4), (UID, "MSG", 2), (EMPTY, "MSG", 1)] + [
        (u, "SESSION", 1) for u in EXPECTED
    ]:
        for i in range(n):
            records.append(
                {"user_id": uid, "sk": f"{prefix}#{i}", "is_active_qa": "false"}
            )
    return sorted(records, key=lambda r: (r["user_id"], r["sk"]))


def error(status, code):
    return ClientError(
        {"Error": {"Code": code}, "ResponseMetadata": {"HTTPStatusCode": status}},
        "test",
    )


class Memory:
    def __init__(self):
        self.files = {}
        self.denied = set()
        self.conflict = set()
        self.drop = None
        self.writes = []
        self.pages = []

    def list_objects_v2(self, **args):
        validate_parameters(
            args, MODELS["s3"].operation_model("ListObjectsV2").input_shape
        )
        self.pages.append(args)
        keys = sorted(k for k in self.files if k.startswith(args["Prefix"]))
        index = int(args.get("ContinuationToken", 0))
        page = [{"Key": k} for k in keys[index : index + 1]]
        return {
            "KeyCount": len(page),
            "Contents": page,
            "IsTruncated": len(keys) > index + 1,
            "NextContinuationToken": str(index + 1),
        }

    def get_object(self, Bucket, Key):
        if Key in self.denied:
            raise error(403, "AccessDenied")
        if Key not in self.files:
            raise error(404, "NoSuchKey")
        raw, tag = self.files[Key]
        return {"Body": io.BytesIO(raw), "ContentLength": len(raw), "ETag": tag}

    def put_object(self, **args):
        validate_parameters(args, MODELS["s3"].operation_model("PutObject").input_shape)
        key = args["Key"]
        if key in self.denied:
            raise error(403, "AccessDenied")
        if key in self.conflict:
            self.conflict.remove(key)
            raise error(412, "PreconditionFailed")
        if key in self.files:
            if args.get("IfMatch") != self.files[key][1]:
                raise error(412, "PreconditionFailed")
        elif args.get("IfNoneMatch") != "*":
            raise AssertionError
        body = args["Body"]
        if self.drop and self.drop(json.loads(body)):
            self.drop = None
            raise error(500, "Unavailable")
        self.writes.append(key)
        tag = f'"{len(self.writes)}"'
        self.files[key] = (body, tag)
        return {"ETag": tag}

    def obj(self, key=KEY):
        return json.loads(self.files[key][0])


class PipelineTest(unittest.TestCase):
    def setUp(self):
        self.logs = io.StringIO()
        output = redirect_stdout(self.logs)
        output.__enter__()
        self.addCleanup(output.__exit__, None, None, None)
        self.time = parse(START["scheduledAt"])
        self.s3 = Memory()
        self.ddb = Mock()
        self.glue = Mock()
        self.athena = Mock()
        self.scheduler = Mock()
        self.context = Mock()
        self.context.get_remaining_time_in_millis.return_value = 290000
        mapping = {
            "s3": self.s3,
            "dynamodb": self.ddb,
            "glue": self.glue,
            "athena": self.athena,
            "scheduler": self.scheduler,
        }
        self.rt = Runtime(
            "arn:aws:iam::000000000000:role/mock",
            True,
            mapping.__getitem__,
            lambda: self.time,
        )
        self.pitr = {
            "PointInTimeRecoveryStatus": "ENABLED",
            "EarliestRestorableDateTime": self.time - timedelta(days=5),
            "LatestRestorableDateTime": self.time - timedelta(minutes=5),
        }
        self.ddb.describe_continuous_backups.return_value = {
            "ContinuousBackupsDescription": {
                "PointInTimeRecoveryDescription": self.pitr
            }
        }
        self.ddb.export_table_to_point_in_time.return_value = {
            "ExportDescription": {"ExportArn": EXPORT}
        }
        self.export = {
            "ItemCount": 28,
            "ExportArn": EXPORT,
            "ExportStatus": "COMPLETED",
            "TableArn": TABLE_ARN,
            "ExportTime": self.pitr["LatestRestorableDateTime"],
            "S3Bucket": BUCKET,
            "S3Prefix": "raw/snapshots",
            "ExportType": "FULL_EXPORT",
            "ExportFormat": "DYNAMODB_JSON",
        }
        self.ddb.describe_export.return_value = {"ExportDescription": self.export}
        self.table = {
            "Name": "qa_export",
            "VersionId": "1",
            "DatabaseName": "clfqa_dev_analytics",
            "StorageDescriptor": {
                "Location": "s3://old/",
                "SerdeInfo": {"Name": "json"},
                "InputFormat": "text",
            },
        }
        self.glue.meta.service_model = MODELS["glue"]
        self.glue.get_table.return_value = {"Table": self.table}
        self.glue.update_table.side_effect = lambda **kw: self.table.update(
            kw["TableInput"]
        )
        self.athena.start_query_execution.return_value = {"QueryExecutionId": QID}
        self.query = {
            "Status": {"State": "SUCCEEDED"},
            "ResultConfiguration": {"OutputLocation": DEST + QID + ".csv"},
        }
        self.athena.get_query_execution.return_value = {"QueryExecution": self.query}
        ids = {FIXTURE: UID, "test-analytics-02": SECOND, EMPTY: THIRD}
        self.rows = [{**r, "user_id": ids[r["user_id"]]} for r in reconstructed()]
        self.rows.append(
            {
                **next(row for row in self.rows if row["sk"].startswith("QA#")),
                "user_id": THIRD,
            }
        )
        self.rows.sort(key=lambda r: (r["user_id"], r["sk"]))
        self.key = f"results/users/{UID}/latest.json"

    def call(self, kind="START", delay=0):
        self.time += timedelta(seconds=delay)
        event = (
            START
            if kind == "START"
            else {"eventType": "ANALYTICS_BATCH_" + kind, "batchId": BATCH}
        )
        return run(kind, event, self.context, self.rt)

    def processing(self):
        self.export["ItemCount"] = len(self.rows)
        self.call()
        self.call("CHECK", 60)
        self.call("CHECK", 60)
        self.s3.files["athena-output/" + QID + ".csv"] = (
            csv_bytes(self.rows, self.s3.obj().get("historyColumns", [])),
            "csv",
        )

    def test_stages(self):
        out = self.call()
        self.assertEqual(out["snapshotAt"], "2026-12-18T17:55:00.000Z")
        self.assertEqual(out["batchId"], BATCH)
        self.assertEqual(self.call()["status"], "SKIPPED")
        self.export["ExportStatus"] = "IN_PROGRESS"
        self.call("CHECK", 60)
        self.call("CHECK")
        self.assertEqual(self.scheduler.create_schedule.call_count, 2)
        self.export["ExportStatus"] = "COMPLETED"
        self.call("CHECK", 60)
        self.assertEqual(
            self.table["StorageDescriptor"],
            {
                "Location": f"s3://{BUCKET}/raw/snapshots/AWSDynamoDB/{EXPORT.split('/')[-1]}/data/",
                "SerdeInfo": {"Name": "json"},
                "InputFormat": "text",
            },
        )
        self.query["Status"]["State"] = "RUNNING"
        self.call("CHECK", 60)
        self.query["Status"]["State"] = "SUCCEEDED"
        self.call("CHECK", 60)
        self.assertEqual(self.s3.obj()["status"], "PROCESSING")
        self.assertEqual(
            self.scheduler.create_schedule.call_args.kwargs["Target"]["Arn"],
            FUNCTION + "result",
        )
        for service, method, op in [
            (
                "dynamodb",
                self.ddb.export_table_to_point_in_time,
                "ExportTableToPointInTime",
            ),
            ("scheduler", self.scheduler.create_schedule, "CreateSchedule"),
            ("glue", self.glue.update_table, "UpdateTable"),
            ("athena", self.athena.start_query_execution, "StartQueryExecution"),
        ]:
            for call in method.call_args_list:
                validate_parameters(
                    call.kwargs, MODELS[service].operation_model(op).input_shape
                )

    def test_identity(self):
        for event in [
            {},
            None,
            dict(START, scheduledAt="2026-12-18"),
            dict(START, eventType="x"),
        ]:
            with self.assertRaisesRegex(Failure, "005"):
                identify("START", event)
        self.assertEqual(
            identify("START", dict(START, scheduledAt="2026-12-19T00:00:00+09:00"))[0],
            BATCH,
        )
        self.pitr["LatestRestorableDateTime"] = self.time + timedelta(minutes=1)
        self.assertEqual(self.call()["snapshotAt"], "2026-12-18T18:00:00.000Z")

    def test_disabled(self):
        self.pitr["PointInTimeRecoveryStatus"] = "DISABLED"
        with self.assertRaisesRegex(Failure, "006"):
            self.call()
        self.assertEqual(self.s3.obj()["status"], "FAILED")

    def test_export_retry(self):
        self.s3.drop = lambda d: bool(d.get("exportArn"))
        with self.assertRaisesRegex(Failure, "011"):
            self.call()
        self.call()
        calls = self.ddb.export_table_to_point_in_time.call_args_list
        self.assertEqual(calls[0], calls[1])
        self.ddb.describe_continuous_backups.assert_called_once()

    def test_expired(self):
        self.ddb.export_table_to_point_in_time.side_effect = error(500, "test")
        with self.assertRaisesRegex(Failure, "006"):
            self.call()
        self.ddb.list_exports.return_value = {"ExportSummaries": []}
        with self.assertRaisesRegex(Failure, "006"):
            self.call(delay=28801)
        self.ddb.export_table_to_point_in_time.assert_called_once()

    def test_reconcile_after_window(self):
        self.s3.drop = lambda d: bool(d.get("exportArn"))
        with self.assertRaisesRegex(Failure, "011"):
            self.call()
        self.ddb.list_exports.return_value = {
            "ExportSummaries": [{"ExportArn": EXPORT}]
        }
        self.export["ClientToken"] = self.s3.obj()["exportRequest"]["ClientToken"]
        with self.assertRaisesRegex(Failure, "007/export_timeout"):
            self.call(delay=28800)
        self.assertEqual(self.s3.obj()["exportArn"], EXPORT)
        self.ddb.export_table_to_point_in_time.assert_called_once()

    def test_committed_put_retried(self):
        put = self.s3.put_object

        def retry(**kwargs):
            put(**kwargs)
            return put(**kwargs)

        self.s3.put_object = retry
        self.assertEqual(self.call()["status"], "EXPORT_IN_PROGRESS")
        self.assertTrue(self.s3.obj()["schedule"]["confirmed"])
        self.ddb.export_table_to_point_in_time.assert_called_once()

    def test_scheduler_repair(self):
        self.scheduler.create_schedule.side_effect = [error(500, "fail"), None]
        with self.assertRaisesRegex(Failure, "012"):
            self.call()
        self.call()
        self.ddb.export_table_to_point_in_time.assert_called_once()
        first, second = self.scheduler.create_schedule.call_args_list
        self.assertEqual(first, second)
        self.scheduler.create_schedule.side_effect = None
        self.call(delay=250)
        self.assertEqual(self.s3.obj()["sequence"], 2)
        self.athena.start_query_execution.assert_not_called()
        self.call("CHECK", 60)
        self.assertTrue(self.athena.start_query_execution.called)

    def test_schedule_saved_late(self):
        self.s3.drop = lambda d: (d.get("schedule") or {}).get("confirmed")
        with self.assertRaisesRegex(Failure, "011"):
            self.call()
        spec = self.scheduler.create_schedule.call_args.kwargs
        self.scheduler.create_schedule.side_effect = error(409, "ConflictException")
        self.scheduler.get_schedule.return_value = {**spec, "State": "ENABLED"}
        self.call()
        self.assertTrue(self.s3.obj()["schedule"]["confirmed"])

    def test_export_failed(self):
        self.seed()
        self.call()
        self.export["ExportStatus"] = "FAILED"
        with self.assertRaisesRegex(Failure, "007"):
            self.call("CHECK", 60)
        self.glue.update_table.assert_not_called()
        self.assertEqual(self.s3.files[self.key][1], "prior")

    def test_export_timeout(self):
        self.call()
        with self.assertRaisesRegex(Failure, "007"):
            self.call("CHECK", 3600)
        self.assertEqual(self.call()["status"], "SKIPPED")

    def test_lock_busy(self):
        self.s3.files[LOCK] = (encode({"owner": "analytics-20261218"}), "tag")
        self.call()
        self.call("CHECK", 60)
        self.glue.update_table.assert_not_called()
        self.assertEqual(self.s3.obj()["sequence"], 2)

    def test_submit_retry(self):
        self.call()
        self.s3.drop = lambda d: bool(d.get("queryExecutionIds"))
        with self.assertRaisesRegex(Failure, "011"):
            self.call("CHECK", 60)
        self.call("CHECK")
        first, second = self.athena.start_query_execution.call_args_list
        self.assertEqual(first, second)
        self.glue.update_table.assert_called_once()

    def test_athena_terminal(self):
        for status in ("FAILED", "CANCELLED"):
            self.s3 = Memory()
            self.rt.aws = lambda name: {
                "s3": self.s3,
                "glue": self.glue,
                "dynamodb": self.ddb,
                "athena": self.athena,
                "scheduler": self.scheduler,
            }[name]
            self.call()
            self.call("CHECK", 60)
            self.query["Status"]["State"] = status
            with self.assertRaisesRegex(Failure, "008"):
                self.call("CHECK", 60)
            self.assertEqual(self.s3.obj()["status"], "FAILED")

    def test_query_timeout(self):
        old = self.seed(SECOND)
        self.call()
        self.call("CHECK", 60)
        self.query["Status"]["State"] = "RUNNING"
        with self.assertRaisesRegex(Failure, "008"):
            self.call("CHECK", 600)
        self.athena.stop_query_execution.assert_called_once()
        self.assertFalse(self.s3.obj()["catalogSafe"])
        self.call("RESULT", 60)
        self.assertNotIn(self.key, self.s3.files)
        self.assertEqual(self.s3.files[old][1], "prior")

    def test_user_results(self):
        self.processing()
        self.s3.conflict.add(self.key)
        out = self.call("RESULT", 60)
        self.assertEqual(out["status"], "COMPLETED")
        self.assertEqual(out["processedUserCount"], 3)
        self.assertEqual(self.s3.obj(self.key)["totalQuestions"], 15)
        writes = len(self.s3.writes)
        self.call("RESULT")
        self.call("CHECK")
        self.assertEqual(writes, len(self.s3.writes))
        self.assertNotIn(UID, self.logs.getvalue())
        self.assertNotIn("sample", self.logs.getvalue())

    def test_empty_targets(self):
        self.rows = []
        self.processing()
        out = self.call("RESULT", 60)
        self.assertEqual((out["status"], out["processedUserCount"]), ("COMPLETED", 0))

    def test_partial(self):
        self.s3.drop = lambda d: d.get("userId") == UID
        self.processing()
        self.assertEqual(self.call("RESULT", 60)["status"], "PARTIAL_FAILED")
        self.assertIn("ANALYTICS_010", self.s3.obj()["users"].values())

    def test_invalid_user_only(self):
        for row in self.rows:
            if row["user_id"] == UID and row["sk"].startswith("QA#"):
                row["qa_id"] = "invalid"
        self.processing()
        self.assertEqual(self.call("RESULT", 60)["status"], "PARTIAL_FAILED")
        self.assertIn("ANALYTICS_009", self.s3.obj()["users"].values())
        self.assertNotIn(self.key, self.s3.files)

    def test_crashed_result_lease(self):
        self.processing()
        self.time += timedelta(seconds=60)
        self.assertTrue(State(self.rt, BATCH).acquire("RESULT", None))
        self.assertEqual(self.call("RESULT", 329)["processedUserCount"], 0)
        self.assertEqual(self.call("RESULT", 2)["processedUserCount"], 3)
        self.assertEqual(self.s3.obj()["recoveryCount"], 1)

    def test_earliest(self):
        self.pitr["EarliestRestorableDateTime"] = self.time
        with self.assertRaisesRegex(Failure, "006/pitr_range"):
            self.call()
        self.ddb.export_table_to_point_in_time.assert_not_called()

    def test_scheduler_exhausted(self):
        self.scheduler.create_schedule.side_effect = error(403, "AccessDenied")
        for _ in range(3):
            with self.assertRaisesRegex(Failure, "012"):
                self.call()
        self.assertEqual(self.s3.obj()["status"], "FAILED")
        self.ddb.export_table_to_point_in_time.assert_called_once()

    def test_orphan(self):
        old = "analytics-20261218"
        self.s3.files[LOCK] = (encode({"owner": old}), "lock")
        self.s3.files[state_key(old)] = (
            encode({"batchId": old, "status": "FAILED", "queryExecutionIds": [QID]}),
            "old",
        )
        self.call()
        self.query["Status"]["State"] = "RUNNING"
        self.call("CHECK", 60)
        self.glue.update_table.assert_not_called()
        self.query["Status"]["State"] = "CANCELLED"
        self.call("CHECK", 60)
        self.glue.update_table.assert_called_once()

    def test_denied(self):
        self.processing()
        self.s3.denied.update(
            f"results/users/{u}/latest.json" for u in [UID, SECOND, THIRD]
        )
        out = self.call("RESULT", 60)
        self.assertEqual((out["status"], out["failedUserCount"]), ("FAILED", 3))

    def test_keep_old(self):
        self.s3.files[self.key] = (b"{}", "broken")
        self.processing()
        out = self.call("RESULT", 60)
        self.assertEqual(out["failedUserCount"], 1)
        self.assertEqual(self.s3.obj(self.key), {})

    def owned_result(self):
        self.processing()
        self.time += timedelta(seconds=60)
        state = State(self.rt, BATCH)
        self.assertTrue(state.acquire("RESULT", None))
        return state, {
            **EXPECTED[FIXTURE],
            "userId": UID,
            "snapshotAt": state.data["snapshotAt"],
            "analyzedAt": iso(self.time),
        }

    def test_equal_and_stale(self):
        state, doc = self.owned_result()
        for stamp in (doc["snapshotAt"], doc["analyzedAt"]):
            self.s3.files[self.key] = (encode({**doc, "snapshotAt": stamp}), "existing")
            self.assertEqual(publish(state, UID, doc), "CURRENT")
        self.assertNotIn(self.key, self.s3.writes)

    def test_expired_writer(self):
        state, doc = self.owned_result()
        self.time += timedelta(seconds=330)
        with self.assertRaisesRegex(Failure, "lease_lost"):
            state.finish("COMPLETED")
        with self.assertRaisesRegex(Failure, "lease_lost"):
            publish(state, UID, doc)
        self.assertNotIn(self.key, self.s3.files)
        self.assertEqual(self.call("RESULT")["publishedUserCount"], 3)

    def test_superseded_writer(self):
        from pipeline.store import Conflict

        state, doc = self.owned_result()
        self.s3.files[KEY] = (encode({**state.data, "lease": None}), "changed")
        with self.assertRaises(Conflict):
            publish(state, UID, doc)
        self.assertNotIn(self.key, self.s3.files)

    def test_wrong_mode(self):
        self.rt.publish = False
        self.processing()
        self.s3.files[KEY] = (encode({**self.s3.obj(), "mode": "unknown"}), "changed")
        with self.assertRaisesRegex(Failure, "mode_changed"):
            self.call("RESULT", 60)
        self.assertFalse(any(k.startswith("results/") for k in self.s3.writes))

    def test_wrong_offset(self):
        with self.assertRaisesRegex(Failure, "005"):
            identify("START", {**START, "scheduledAt": "2026-12-18T18:00:00+00:60"})

    def test_csv_limit(self):
        self.processing()
        get = self.s3.get_object

        def oversized(Bucket, Key):
            response = get(Bucket, Key)
            if Key.startswith("athena-output/"):
                response["ContentLength"] = 32 * 1024 * 1024 + 1
            return response

        self.s3.get_object = oversized
        with self.assertRaisesRegex(Failure, "009/csv_limit"):
            self.call("RESULT", 60)
        self.assertNotIn(self.key, self.s3.files)

    def test_catalog_replaced(self):
        self.call()

        def steal(**kwargs):
            self.s3.files[LOCK] = (encode({"owner": "analytics-20261220"}), "changed")
            return {"Table": self.table}

        self.glue.get_table.side_effect = steal
        with self.assertRaisesRegex(Failure, "catalog_owner"):
            self.call("CHECK", 60)
        self.glue.update_table.assert_not_called()
        self.athena.start_query_execution.assert_not_called()

    def test_conflict_newer_wins(self):
        state, doc = self.owned_result()
        put = self.s3.put_object

        def race(**args):
            if args["Key"] == self.key:
                self.s3.files[self.key] = (
                    encode({**doc, "snapshotAt": doc["analyzedAt"]}),
                    "winner",
                )
            return put(**args)

        self.s3.put_object = race
        self.assertEqual(publish(state, UID, doc), "CURRENT")
        self.assertEqual(self.s3.files[self.key][1], "winner")

    def test_resume_missing_owners(self):
        self.rows = []
        first, second, third = [self.seed(uid) for uid in (UID, SECOND, THIRD)]
        self.processing()
        self.context.get_remaining_time_in_millis.side_effect = [
            210000,
            200000,
            10000,
            200000,
            190000,
            170000,
        ]
        self.assertEqual(self.call("RESULT", 60)["processedUserCount"], 1)
        del self.s3.files[first], self.s3.files[second]
        out = self.call("RESULT", 60)
        self.assertEqual(
            (out["status"], out["processedUserCount"], out["failedUserCount"]),
            ("PARTIAL_FAILED", 2, 1),
        )
        self.assertNotIn(first, self.s3.files)
        self.assertNotIn(second, self.s3.files)
        self.assertEqual(self.s3.obj(third)["totalQuestions"], 0)

    def test_committed_user_put_response_lost(self):
        state, doc = self.owned_result()
        put = self.s3.put_object

        def lost(**args):
            put(**args)
            raise error(500, "InternalError")

        self.s3.put_object = lost
        self.assertEqual(publish(state, UID, doc), "CURRENT")
        self.assertEqual(self.s3.writes.count(self.key), 1)

    def test_unconfirmed_user_put(self):
        self.processing()
        self.s3.drop = lambda obj: obj.get("userId") == UID
        self.assertEqual(self.call("RESULT", 60)["failedUserCount"], 1)
        self.assertNotIn(self.key, self.s3.files)

    def test_nano_order_and_question_whitespace(self):
        state, doc = self.owned_result()
        earlier = doc["snapshotAt"].split(".")[0] + ".000000001Z"
        later = earlier.replace("1Z", "2Z")
        state.data["snapshotAt"] = later
        self.s3.files[self.key] = (encode({**doc, "snapshotAt": earlier}), "old")
        self.assertEqual(publish(state, UID, {**doc, "snapshotAt": later}), "SAVED")
        with self.assertRaises(ValueError):
            validate({**doc, "snapshotAt": later, "analyzedAt": earlier}, UID)
        for question in ("\u00a0", "\u2007", "\u202f", "\u0085", "\t "):
            item = {**doc["nextReviewItems"][0], "question": question}
            obj = {**doc, "nextReviewItems": [item]}
            if question == "\t ":
                with self.assertRaises(ValueError):
                    validate(obj, UID)
            else:
                validate(obj, UID)

    def test_failed_export_audit_without_restart(self):
        self.s3.drop = lambda d: bool(d.get("exportArn"))
        with self.assertRaisesRegex(Failure, "011"):
            self.call()
        with self.assertRaisesRegex(Failure, "007"):
            self.sweep(3601)
        failed = self.s3.obj()
        self.assertEqual(failed["status"], "FAILED")
        self.ddb.list_exports.return_value = {
            "ExportSummaries": [{"ExportArn": EXPORT}]
        }
        self.export["ClientToken"] = failed["exportRequest"]["ClientToken"]
        self.sweep(25200)
        self.sweep(120)
        self.ddb.list_exports.assert_called_once()
        self.ddb.export_table_to_point_in_time.assert_called_once()
        self.scheduler.create_schedule.assert_not_called()
        self.assertEqual(self.s3.obj()["exportArn"], EXPORT)
        for field in ("completedAt", "status", "errorCode"):
            self.assertEqual(self.s3.obj()[field], failed[field])

    def test_resume(self):
        self.processing()
        self.context.get_remaining_time_in_millis.side_effect = [
            210000,
            200000,
            10000,
            200000,
            190000,
            170000,
        ]
        self.assertEqual(self.call("RESULT", 60)["processedUserCount"], 1)
        late = self.seed("later-user")
        self.assertEqual(self.call("RESULT", 60)["processedUserCount"], 3)
        self.assertEqual(self.s3.files[late][1], "prior")
        self.assertEqual(self.s3.writes.count(self.key), 1)

    def test_low_check_budget(self):
        self.call()
        self.context.get_remaining_time_in_millis.return_value = 15000
        self.call("CHECK", 60)
        self.assertIn("dataLocation", self.s3.obj())
        self.glue.update_table.assert_not_called()
        self.context.get_remaining_time_in_millis.return_value = 50000
        self.call("CHECK", 60)
        self.ddb.describe_export.assert_called_once()
        self.athena.start_query_execution.assert_called_once()

    def test_dry_invalid_document(self):
        self.rt.publish = False
        for row in self.rows:
            if row["user_id"] == UID and row["sk"].startswith("QA#"):
                row["question"] = ""
        self.processing()
        out = self.call("RESULT", 60)
        self.assertEqual(
            (out["status"], out["failedUserCount"], out["validatedUserCount"]),
            ("PARTIAL_FAILED", 1, 2),
        )
        self.assertFalse(any(k.startswith("results/") for k in self.s3.writes))

    def test_validation_mode(self):
        self.rt.publish = False
        self.processing()
        protected = encode({**EXPECTED[FIXTURE], "userId": UID})
        self.s3.files[self.key] = (protected, "existing")
        out = self.call("RESULT", 60)
        self.assertEqual(
            (
                out["mode"],
                out["status"],
                out["validatedUserCount"],
                out["publishedUserCount"],
            ),
            ("validate", "COMPLETED", 3, 0),
        )
        self.assertEqual(set(self.s3.obj()["users"].values()), {"VALIDATED"})
        self.assertFalse(any(k.startswith("results/") for k in self.s3.writes))
        self.assertEqual(self.s3.files[self.key], (protected, "existing"))
        self.rt.publish = True
        self.assertEqual(self.call()["status"], "SKIPPED")
        self.assertEqual(self.call("RESULT")["publishedUserCount"], 0)

    def seed(self, uid=UID):
        key = f"results/users/{uid}/latest.json"
        self.s3.files[key] = (encode({**EXPECTED[FIXTURE], "userId": uid}), "prior")
        return key

    def test_last_qa_deleted(self):
        self.rows = []
        self.seed()
        self.processing()
        out = self.call("RESULT", 60)
        self.assertEqual((out["status"], out["publishedUserCount"]), ("COMPLETED", 1))
        doc = self.s3.obj(self.key)
        self.assertEqual(doc["analyzedAt"], iso(self.time))
        self.assertNotIn("analysisAvailable", doc)
        validate(doc, UID)
        self.assertEqual(
            doc,
            {
                **EXPECTED[EMPTY],
                "userId": UID,
                "snapshotAt": self.s3.obj()["snapshotAt"],
                "analyzedAt": self.s3.obj()["analyzedAt"],
            },
        )

    def test_feedback_only_creates_zero(self):
        qid = EXPECTED[FIXTURE]["nextReviewItems"][0]["qaId"]
        when = "2026-12-18T15:00:00.000Z"
        self.rows = [
            {
                "user_id": UID,
                "sk": f"FB#{qid}#{when}",
                "qa_id": qid,
                "created_at": when,
                "is_active_qa": "false",
            }
        ]
        self.processing()
        self.assertEqual(self.call("RESULT", 60)["publishedUserCount"], 1)
        doc = self.s3.obj(self.key)
        self.assertEqual(
            doc,
            {
                **EXPECTED[EMPTY],
                "userId": UID,
                "snapshotAt": self.s3.obj()["snapshotAt"],
                "analyzedAt": iso(self.time),
            },
        )
        self.assertNotIn("analysisAvailable", doc)

    def test_invalid_or_future_history_not_proof(self):
        qid = "0" * 26
        when = "2026-12-19T15:00:00.000Z"
        self.rows = [
            {
                "user_id": UID,
                "sk": f"FB#{qid}#{when}",
                "qa_id": qid,
                "created_at": when,
                "is_active_qa": "false",
            },
            {
                "user_id": SECOND,
                "sk": f"FB#{qid}#2026-12-18T13:00:00Z",
                "qa_id": "1" * 26,
                "created_at": "2026-12-18T13:00:00Z",
                "is_active_qa": "false",
            },
        ]
        self.processing()
        self.assertEqual(self.call("RESULT", 60)["processedUserCount"], 0)

    def test_completed_single_idem_only(self):
        self.rows = [
            {
                "user_id": UID,
                "sk": "IDEM#saved",
                "qa_id": "0" * 26,
                "is_active_qa": "false",
            },
            {"user_id": SECOND, "sk": "IDEM#claim", "is_active_qa": "false"},
        ]
        self.processing()
        self.assertEqual(
            self.athena.start_query_execution.call_args.kwargs["QueryString"], SQL
        )
        self.assertEqual(self.call("RESULT", 60)["publishedUserCount"], 1)
        self.assertEqual(self.s3.obj(self.key)["totalQuestions"], 0)

    def test_optional_history_fields(self):
        schema = "struct<pk:struct<s:string>,lastRecordedMessageId:struct<S:string>,qaIds:struct<L:array<struct<S:string>>>>"
        self.table["StorageDescriptor"]["Columns"] = [{"Name": "Item", "Type": schema}]
        self.rows = [
            {
                "user_id": UID,
                "sk": "SESSION#" + "0" * 26,
                "recorded_message": "1" * 26,
                "is_active_qa": "false",
            },
            {
                "user_id": SECOND,
                "sk": "IDEM#batch",
                "batch_qa": "2" * 26,
                "is_active_qa": "false",
            },
            {"user_id": THIRD, "sk": "SESSION#" + "3" * 26, "is_active_qa": "false"},
        ]
        self.processing()
        self.assertEqual(
            self.s3.obj()["historyColumns"], ["recorded_message", "batch_qa"]
        )
        sql = self.athena.start_query_execution.call_args.kwargs["QueryString"]
        self.assertIn("item.lastrecordedmessageid.s AS recorded_message", sql)
        self.assertIn("element_at(item.qaids.l, 1)", sql)
        self.assertEqual(self.call("RESULT", 60)["publishedUserCount"], 2)
        for uid in (UID, SECOND):
            self.assertEqual(
                self.s3.obj(f"results/users/{uid}/latest.json")["totalQuestions"], 0
            )
        self.assertNotIn(f"results/users/{THIRD}/latest.json", self.s3.files)

    def test_unrelated_nested_field_ignored(self):
        self.table["StorageDescriptor"]["Columns"] = [
            {
                "Name": "item",
                "Type": "struct<other:struct<lastrecordedmessageid:struct<s:string>>,qaids:string>",
            }
        ]
        self.assertEqual(history_columns(self.table), [])

    def test_older_zero_cannot_replace_normal(self):
        self.rows = []
        newer = {
            **EXPECTED[FIXTURE],
            "userId": UID,
            "snapshotAt": iso(self.time),
            "analyzedAt": iso(self.time),
        }
        self.s3.files[self.key] = (encode(newer), "newer")
        self.processing()
        out = self.call("RESULT", 60)
        self.assertEqual((out["publishedUserCount"], out["currentUserCount"]), (0, 1))
        self.assertEqual(self.s3.files[self.key], (encode(newer), "newer"))

    def test_global_list_failure_is_terminal_after_retries(self):
        self.seed()
        self.processing()
        self.s3.list_objects_v2 = Mock(side_effect=error(403, "AccessDenied"))
        for delay in (60, 0, 0):
            with self.assertRaisesRegex(Failure, "010/list_results"):
                self.call("RESULT", delay)
        self.assertEqual(self.s3.obj()["status"], "FAILED")
        self.assertEqual(self.s3.files[self.key][1], "prior")

    def test_web_answer_only_is_not_history(self):
        self.rows = [web_answer(), web_answer(True)]
        self.processing()
        out = self.call("RESULT", 60)
        self.assertEqual(out["status"], "COMPLETED")
        self.assertEqual(self.s3.obj()["exportItemCount"], 2)
        self.assertEqual(self.s3.obj()["targetCount"], 0)
        self.assertNotIn(self.key, self.s3.files)

    def test_web_answer_does_not_change_published_metrics(self):
        original = list(self.rows)
        self.rows.extend([web_answer(), web_answer(True)])
        self.rows.sort(key=lambda r: (r["user_id"], r["sk"]))
        self.processing()
        self.assertEqual(self.call("RESULT", 60)["publishedUserCount"], 3)
        state = self.s3.obj()
        expected = build(original, state["snapshotAt"], state["analyzedAt"])
        for uid, doc in expected.items():
            self.assertEqual(self.s3.obj(f"results/users/{uid}/latest.json"), doc)

    def test_web_answer_after_last_qa_deleted(self):
        self.rows = [web_answer(True)]
        self.seed()
        self.processing()
        self.assertEqual(self.call("RESULT", 60)["publishedUserCount"], 1)
        state = self.s3.obj()
        self.assertEqual(
            self.s3.obj(self.key),
            dict(
                EXPECTED[EMPTY],
                userId=UID,
                snapshotAt=state["snapshotAt"],
                analyzedAt=state["analyzedAt"],
            ),
        )

    def test_web_answer_count_mismatch(self):
        for expected in (0, 2):
            with (
                self.subTest(expected=expected),
                self.assertRaisesRegex(Failure, "008/export_count_mismatch"),
            ):
                export_users([web_answer()], expected, None)

    def test_web_answer_rejects_bad_keys_and_active_flag(self):
        row = web_answer()
        key = row["sk"]
        for sk in (
            key[:-1],
            key + "#extra",
            key.replace("#0", "#8", 1),
            key.replace("abcdef01", "notauuid"),
            key.replace("0" * 26, ""),
            key.replace("WEB_ANSWER", "OTHER"),
            "WEB_ANSWER#bad",
        ):
            with (
                self.subTest(sk=sk),
                self.assertRaisesRegex(Failure, "009/invalid_export_row"),
            ):
                export_users([dict(row, sk=sk)], 1, None)
        for rows in (
            [dict(row, is_active_qa="true")],
            [row, row],
            [web_answer(True), row],
        ):
            with self.assertRaisesRegex(Failure, "009/invalid_export_row"):
                export_users(rows, len(rows), None)

    def test_invalid_web_answer_preserves_prior_result(self):
        self.seed()
        self.rows = [dict(web_answer(), sk="WEB_ANSWER#bad")]
        self.processing()
        with self.assertRaisesRegex(Failure, "009/invalid_export_row"):
            self.call("RESULT", 60)
        self.assertEqual(self.s3.obj()["status"], "FAILED")
        self.assertEqual(self.s3.files[self.key][1], "prior")

    def test_only_auxiliary_rows(self):
        self.rows = [
            {"user_id": UID, "sk": sk, "is_active_qa": "false"}
            for sk in ("FB#1", "IDEM#1", "MSG#1", "SESSION#1")
        ]
        self.processing()
        self.assertEqual(self.call("RESULT", 60)["processedUserCount"], 0)
        self.assertNotIn(self.key, self.s3.files)

    def test_partial_deletion_and_pagination(self):
        self.rows = [
            row
            for row in self.rows
            if row["user_id"] == UID and row["sk"].startswith("QA#")
        ][:2]
        self.seed()
        old = self.seed(SECOND)
        self.processing()
        out = self.call("RESULT", 60)
        self.assertEqual(out["publishedUserCount"], 2)
        self.assertEqual(self.s3.obj(self.key)["totalQuestions"], 2)
        self.assertEqual(self.s3.obj(old)["totalQuestions"], 0)
        self.assertEqual(self.s3.writes.count(self.key), 1)
        self.assertEqual(self.s3.pages[1]["ContinuationToken"], "1")

    def test_new_user_after_session_deleted(self):
        self.rows = [
            row
            for row in self.rows
            if row["user_id"] == UID and row["sk"].startswith("QA#")
        ]
        self.processing()
        self.assertEqual(self.call("RESULT", 60)["publishedUserCount"], 1)
        self.assertEqual(self.s3.obj(self.key)["totalQuestions"], 15)

    def test_exclude_exact_fixture_ids_and_bad_paths(self):
        self.rows = reconstructed()
        for uid, doc in EXPECTED.items():
            self.s3.files[f"results/users/{uid}/latest.json"] = (encode(doc), "fixture")
        for path in ("", "folder/a", "..", "a/..", "%2F"):
            self.s3.files[f"results/users/{path}/latest.json"] = (b"bad", "ignored")
        self.s3.files["results/users/user/latest.json.old"] = (b"bad", "ignored")
        allowed = self.seed("test-analytics-010")
        self.processing()
        self.assertEqual(self.call("RESULT", 60)["processedUserCount"], 1)
        self.assertEqual(
            [k for k in self.s3.writes if k.startswith("results/")], [allowed]
        )

    def test_invalid_prior_isolated(self):
        self.rows = []
        self.s3.files[self.key] = (encode(EXPECTED[FIXTURE]), "mismatch")
        broken = self.seed(SECOND)
        self.s3.files[broken] = (b"{", "broken")
        valid = self.seed(THIRD)
        self.processing()
        out = self.call("RESULT", 60)
        self.assertEqual((out["status"], out["failedUserCount"]), ("PARTIAL_FAILED", 2))
        self.assertEqual(self.s3.files[self.key][1], "mismatch")
        self.assertEqual(self.s3.files[broken][1], "broken")
        self.assertEqual(self.s3.obj(valid)["totalQuestions"], 0)

    def test_list_denied_after_page_one(self):
        self.seed()
        self.processing()
        self.s3.list_objects_v2 = Mock(
            side_effect=[
                {
                    "Contents": [{"Key": self.key}],
                    "KeyCount": 1,
                    "IsTruncated": True,
                    "NextContinuationToken": "next",
                },
                error(403, "AccessDenied"),
            ]
        )
        with self.assertRaisesRegex(Failure, "010/list_results"):
            self.call("RESULT", 60)
        self.assertFalse(any(k.startswith("results/") for k in self.s3.writes))
        self.assertNotIn("roster", self.s3.obj())

    def test_read_denied_prior(self):
        self.rows = []
        self.seed()
        self.s3.denied.add(self.key)
        self.processing()
        self.assertEqual(self.call("RESULT", 60)["status"], "FAILED")
        self.assertEqual(self.s3.files[self.key][1], "prior")

    def test_incomplete_export_not_zero(self):
        self.seed()
        self.processing()
        self.s3.files["athena-output/" + QID + ".csv"] = (csv_bytes([]), "short")
        with self.assertRaisesRegex(Failure, "008/export_count_mismatch"):
            self.call("RESULT", 60)
        self.assertEqual(self.s3.files[self.key][1], "prior")

    def test_missing_count_not_zero(self):
        self.seed()
        del self.export["ItemCount"]
        self.call()
        with self.assertRaisesRegex(Failure, "007/export_count"):
            self.call("CHECK", 60)
        self.assertEqual(self.s3.files[self.key][1], "prior")

    def test_list_repeated_token(self):
        self.seed()
        self.processing()
        self.s3.list_objects_v2 = Mock(
            return_value={
                "KeyCount": 0,
                "IsTruncated": True,
                "NextContinuationToken": "same",
            }
        )
        with self.assertRaisesRegex(Failure, "010/list_incomplete"):
            self.call("RESULT", 60)
        self.assertEqual(self.s3.list_objects_v2.call_count, 2)
        self.assertEqual(self.s3.files[self.key][1], "prior")

    def test_s3_only_disappeared(self):
        self.rows = []
        self.seed()
        self.processing()
        get = self.s3.get_object

        def vanished(Bucket, Key):
            response = get(Bucket, Key)
            if Key == self.key:
                self.s3.files.pop(Key)
            return response

        self.s3.get_object = vanished
        self.assertEqual(self.call("RESULT", 60)["status"], "FAILED")
        self.assertNotIn(self.key, self.s3.writes)

    def test_dry_zero(self):
        self.rows = []
        self.rt.publish = False
        self.seed()
        self.processing()
        out = self.call("RESULT", 60)
        self.assertEqual((out["validatedUserCount"], out["publishedUserCount"]), (1, 0))
        self.assertEqual(self.s3.files[self.key][1], "prior")

    def test_contract_invalid_fields(self):
        import copy

        UID = FIXTURE

        for field, value in (
            ("totalQuestions", True),
            ("userId", "wrong"),
            ("snapshotAt", "invalid"),
            ("domainStats", None),
        ):
            with self.assertRaises(ValueError):
                validate({**EXPECTED[UID], field: value}, UID)
        for name in ("reviewScore", "confusionRate", "questionRatio", "reviewPriority"):
            obj = copy.deepcopy(EXPECTED[UID])
            del obj["domainStats"][0][name]
            with self.assertRaises(KeyError):
                validate(obj, UID)

    def sweep(self, delay=0):
        self.time += timedelta(seconds=delay)
        return run("CHECK", EVENT, self.context, self.rt)["repaired"]

    def test_delivery_policy_and_conflict(self):
        self.scheduler.create_schedule.side_effect = error(409, "ConflictException")

        def existing(**kwargs):
            spec = self.scheduler.create_schedule.call_args.kwargs
            self.assertEqual(
                spec["Target"]["RetryPolicy"],
                {"MaximumRetryAttempts": 3, "MaximumEventAgeInSeconds": 180},
            )
            self.assertEqual(spec["ActionAfterCompletion"], "DELETE")
            self.assertEqual(spec["FlexibleTimeWindow"], {"Mode": "OFF"})
            return {
                **spec,
                "State": "ENABLED",
                "Target": {**spec["Target"], "RetryPolicy": {}},
            }

        self.scheduler.get_schedule.side_effect = existing
        with self.assertRaisesRegex(Failure, "012/schedule_mismatch"):
            self.call()

    def daily_monitor(self, clock="04:00:00"):
        self.time = parse("2026-12-19T19:00:00Z") + timedelta(
            hours=int(clock[:2]) - 4, minutes=int(clock[3:5]), seconds=int(clock[6:])
        )

    def anomalies(self):
        return [
            x
            for x in map(json.loads, self.logs.getvalue().splitlines())
            if x["action"] == "operations_anomaly"
        ]

    def completed_monitor(self):
        self.processing()
        self.call("RESULT", 60)
        self.daily_monitor()
        daily_key = state_key("analytics-20261220")
        state = dict(self.s3.obj(), batchId="analytics-20261220")
        self.s3.files[daily_key] = (encode(state), "daily")
        return daily_key

    def test_monitor_kst_missing_boundary(self):
        self.sweep(600)  # before the first scheduled day
        for clock in ("00:00:00", "03:09:59"):
            self.daily_monitor(clock)
            self.sweep()
        self.assertFalse(self.anomalies())
        self.daily_monitor("03:10:00")
        self.assertEqual(self.sweep(), 0)
        self.assertEqual(self.anomalies()[0]["reason"], "batch_missing")
        self.assertFalse(self.s3.writes)
        self.scheduler.create_schedule.assert_not_called()

    def test_monitor_read_errors_keep_original_failure(self):
        self.daily_monitor()
        get = self.s3.get_object
        for status, code in [(403, "AccessDenied"), (503, "SlowDown")]:

            def blocked(status=status, code=code, **kwargs):
                if kwargs["Key"] == state_key("analytics-20261220"):
                    raise error(status, code)
                return get(**kwargs)

            with patch.object(self.s3, "get_object", side_effect=blocked):
                with self.assertRaises(Failure):
                    self.sweep()
                self.assertEqual(self.anomalies()[-1]["reason"], "state_unavailable")
        self.assertNotIn("batch_missing", self.logs.getvalue())

    def test_monitor_delay_only_warns(self):
        key = self.completed_monitor()
        state = dict(
            self.s3.obj(key),
            status="PROCESSING",
            lease={"until": "2026-12-19T19:31:00Z"},
        )
        self.s3.files[key] = (encode(state), "active")
        before = self.s3.files.copy()
        self.daily_monitor("04:29:59")
        self.sweep()
        self.assertFalse(self.anomalies())
        self.sweep(1)
        self.assertEqual(self.anomalies()[-1]["reason"], "batch_delayed")
        self.assertEqual(self.s3.files, before)

    def test_monitor_normal_publish_read_only(self):
        self.completed_monitor()
        before = self.s3.files.copy()
        self.s3.pages.clear()
        self.sweep()
        self.assertIn("operations_checked", self.logs.getvalue())
        pages = len(self.s3.pages)
        self.assertGreater(pages, 0)
        self.sweep(120)
        self.assertEqual(len(self.s3.pages), pages)
        self.assertFalse(self.anomalies())
        self.assertEqual(self.s3.files, before)

    def test_monitor_zero_and_newer(self):
        self.rows = []
        self.s3.files[self.key] = (
            encode(
                dict(EXPECTED[EMPTY], userId=UID, snapshotAt="2025-01-01T00:00:00Z")
            ),
            "prior",
        )
        self.completed_monitor()
        self.assertEqual(self.s3.obj(self.key)["totalQuestions"], 0)
        self.sweep()
        newer = dict(
            self.s3.obj(self.key), snapshotAt=iso(self.time), analyzedAt=iso(self.time)
        )
        self.s3.files[self.key] = (encode(newer), "newer")
        self.sweep()
        self.assertFalse(self.anomalies())
        self.assertEqual(self.s3.obj(self.key), newer)

    def test_monitor_missing_stale_invalid_denied(self):
        self.completed_monitor()
        obj = self.s3.obj(self.key)
        del self.s3.files[self.key]
        self.sweep()
        self.assertEqual(self.anomalies()[-1]["missing"], 1)
        for field, changed in [
            (
                "stale",
                dict(EXPECTED[EMPTY], userId=UID, snapshotAt="2025-01-01T00:00:00Z"),
            ),
            ("invalid", dict(obj, userId="wrong")),
        ]:
            self.s3.files[self.key] = (encode(changed), "changed")
            self.sweep()
            self.assertEqual(self.anomalies()[-1][field], 1)
        self.s3.denied.add(self.key)
        self.sweep()
        self.assertEqual(self.anomalies()[-1]["unavailable"], 1)
        self.assertNotIn(UID, json.dumps(self.anomalies()))

    def test_monitor_partial_failure_excludes_failed(self):
        self.s3.drop = lambda d: d.get("userId") == UID
        key = self.completed_monitor()
        self.assertEqual(self.s3.obj(key)["status"], "PARTIAL_FAILED")
        self.sweep()
        self.assertFalse(self.anomalies())
        self.assertIn("operations_checked", self.logs.getvalue())

    def test_monitor_no_targets(self):
        self.rows = []
        self.completed_monitor()
        self.s3.pages.clear()
        self.sweep()
        self.assertFalse(self.s3.pages)
        self.assertFalse(self.anomalies())

    def test_monitor_failed_terminal(self):
        key = self.completed_monitor()
        self.s3.files[key] = (encode(dict(self.s3.obj(key), status="FAILED")), "failed")
        self.daily_monitor("05:00:00")
        self.sweep()
        self.assertFalse(self.anomalies())

    def test_monitor_incomplete_list_not_missing(self):
        self.completed_monitor()
        first = min(k for k in self.s3.files if k.startswith("results/users/"))
        self.s3.files[first] = (b"{}", "invalid")
        self.s3.pages.clear()
        with patch("pipeline.monitor.MAX_PAGES", 1):
            self.sweep()
        report = self.anomalies()[-1]
        self.assertEqual(len(self.s3.pages), 1)
        self.assertEqual(report["reason"], "audit_incomplete")
        self.assertEqual(report["sampled"], 1)
        self.assertEqual(report["invalid"], 1)
        self.assertEqual(report["unverified"], report["successfulTargets"] - 1)
        self.assertGreater(report["unverified"], 0)
        self.assertEqual(report["missing"], 0)
        with patch.object(
            self.s3, "list_objects_v2", side_effect=error(403, "AccessDenied")
        ):
            self.sweep()
        self.assertEqual(self.anomalies()[-1]["reason"], "audit_unavailable")

    def test_monitor_validate(self):
        self.rt.publish = False
        self.completed_monitor()
        self.s3.pages.clear()
        self.sweep()
        self.assertFalse(self.s3.pages)
        self.assertFalse(self.anomalies())

    def test_monitor_inconsistent_roster(self):
        key = self.completed_monitor()
        self.s3.files[key] = (encode(dict(self.s3.obj(key), users={})), "broken")
        self.sweep()
        self.assertEqual(self.anomalies()[0]["reason"], "publication_mismatch")

    def test_monitor_failure_does_not_block_repair(self):
        self.call()
        with patch("pipeline.monitor.observe", side_effect=RuntimeError("sensitive")):
            self.assertEqual(self.sweep(241), 1)
        self.assertEqual(self.anomalies()[0]["reason"], "monitor_error")
        self.assertNotIn("sensitive", self.logs.getvalue())

    def test_monitor_budget(self):
        self.completed_monitor()
        self.context.get_remaining_time_in_millis.return_value = 30000
        self.assertEqual(self.sweep(), 0)
        self.assertEqual(self.anomalies()[-1]["reason"], "audit_incomplete")

    def test_completed_repair_defers_hourly_object_reads(self):
        self.completed_monitor()
        previous = dict(
            self.s3.obj(),
            status="PROCESSING",
            lastProgressAt=iso(self.time - timedelta(minutes=5)),
            completedAt=None,
        )
        self.s3.files[KEY] = (encode(previous), "unfinished")
        self.s3.pages.clear()
        self.assertEqual(self.sweep(), 1)
        self.assertEqual(self.s3.obj()["schedule"]["target"], "RESULT")
        self.assertFalse(self.s3.pages)
        self.assertIn("audit_deferred", self.logs.getvalue())
        self.assertNotIn("operations_checked", self.logs.getvalue())
        self.assertFalse(self.anomalies())

    def assert_audit(self, found, issue=None):
        names = [f"u{i}" for i in range(5)]
        s3 = Mock()
        pages = []
        for i in range(4):
            ids = names if found == 5 else names[i : i + 1] if i < found else []
            pages.append(
                {
                    "KeyCount": len(ids),
                    "IsTruncated": found != 5,
                    "NextContinuationToken": str(i + 1),
                    "Contents": [
                        {"Key": f"results/users/{uid}/latest.json"} for uid in ids
                    ],
                }
            )
        s3.list_objects_v2.side_effect = pages

        def get(client, key):
            uid = key.split("/")[2]
            obj = dict(EXPECTED[EMPTY], userId=uid)
            if uid == "u0":
                if issue == "missing":
                    return None, None
                if issue == "invalid":
                    return {}, "etag"
                if issue == "stale":
                    obj["snapshotAt"] = "2020-01-01T00:00:00Z"
                if issue == "unavailable":
                    raise error(403, "AccessDenied")
            return obj, "etag"

        with patch("pipeline.monitor.read", side_effect=get) as read:
            monitor.audit(
                s3,
                self.context,
                BATCH,
                set(map(monitor.digest, names)),
                monitor.stamp(EXPECTED[EMPTY]["snapshotAt"]),
                0,
            )
        self.assertEqual(s3.list_objects_v2.call_count, 1 if found == 5 else 4)
        self.assertEqual(read.call_count, found)
        report = json.loads(self.logs.getvalue().splitlines()[-1])
        self.assertEqual(report["batchId"], BATCH)
        self.assertEqual(report["sampled"], found)
        self.assertEqual(report["successfulTargets"], 5)
        self.assertEqual(report["unverified"], 5 - found)
        for field in ("missing", "stale", "invalid", "unavailable"):
            self.assertEqual(report[field], int(field == issue))
        self.assertEqual(
            report["reason"], "publication_audit" if found == 5 else "audit_incomplete"
        )
        self.assertEqual(report["action"] == "operations_anomaly", bool(issue))
        if not issue:
            self.assertEqual(
                report["action"],
                "operations_checked" if found == 5 else "audit_incomplete",
            )

    def test_publication_filter_coverage(self):
        self.assert_audit(0)
        for found in (4, 5):
            for issue in (None, "missing", "stale", "invalid", "unavailable"):
                with self.subTest(found=found, issue=issue):
                    self.assert_audit(found, issue)

    def test_repair_error_defers_then_resumes(self):
        self.completed_monitor()
        self.s3.pages.clear()
        self.s3.denied.add(LOCK)
        with self.assertRaises(Failure) as caught:
            self.sweep()
        self.assertEqual(caught.exception.code, "ANALYTICS_011")
        self.assertFalse(self.s3.pages)
        reports = [json.loads(line) for line in self.logs.getvalue().splitlines()]
        self.assertEqual(
            [r["reason"] for r in reports if r["action"] == "audit_deferred"],
            ["recovery_priority"],
        )
        self.assertFalse(self.anomalies())
        self.s3.denied.clear()
        self.assertEqual(self.sweep(3600), 0)
        self.assertIn("operations_checked", self.logs.getvalue())

    def test_monitor_rotation(self):
        self.completed_monitor()
        with (
            patch("pipeline.monitor.MAX_USERS", 1),
            patch.object(self.s3, "get_object", wraps=self.s3.get_object) as get,
        ):
            self.sweep()
            self.sweep(3600)
            keys = [
                call.kwargs["Key"]
                for call in get.call_args_list
                if call.kwargs["Key"].startswith("results/")
            ]
            self.assertEqual(len(set(keys)), 2)
            self.assertFalse(self.anomalies())

    def test_missing_check_grace_and_repair(self):
        self.call()
        self.assertEqual(self.sweep(240), 0)
        self.assertEqual(self.sweep(1), 1)
        self.assertEqual(self.sweep(), 0)
        self.assertEqual(self.s3.obj()["schedule"]["target"], "CHECK")
        self.assertEqual(self.s3.obj()["recoveryReason"], "delivery_overdue")
        self.assertEqual(self.scheduler.create_schedule.call_count, 2)
        self.assertFalse(self.s3.pages)
        self.call("CHECK", 60)
        self.ddb.export_table_to_point_in_time.assert_called_once()
        self.athena.start_query_execution.assert_called_once()
        self.assertIn("recovery_scheduled", self.logs.getvalue())

    def test_dropped_result_preserves_newer(self):
        self.processing()
        latest = {
            **EXPECTED[FIXTURE],
            "userId": UID,
            "snapshotAt": iso(self.time),
            "analyzedAt": iso(self.time),
        }
        self.s3.files[self.key] = (encode(latest), "winner")
        self.assertEqual(self.sweep(241), 1)
        self.assertEqual(self.s3.obj()["schedule"]["target"], "RESULT")
        self.assertEqual(self.call("RESULT", 60)["currentUserCount"], 1)
        self.assertEqual(self.s3.files[self.key][1], "winner")

    def test_recovery_validation_only(self):
        self.rt.publish = False
        self.processing()
        self.sweep(241)
        self.assertEqual(self.call("RESULT", 60)["validatedUserCount"], 3)
        self.assertFalse(any(k.startswith("results/") for k in self.s3.writes))
        self.assertEqual(self.sweep(600), 0)

    def test_recovery_mode_mismatch(self):
        self.rt.publish = False
        self.processing()
        self.rt.publish = True
        self.sweep(241)
        with self.assertRaisesRegex(Failure, "mode_changed"):
            self.call("RESULT", 60)
        self.assertEqual(self.s3.obj()["mode"], "validate")
        self.assertNotIn(self.key, self.s3.files)

    def test_crash_early_retry_then_recover(self):
        self.processing()
        self.time += timedelta(seconds=60)
        self.assertTrue(State(self.rt, BATCH).acquire("RESULT", None))
        self.assertEqual(self.call("RESULT", 60)["processedUserCount"], 0)
        self.assertEqual(self.sweep(269), 0)
        self.assertEqual(self.sweep(1), 1)
        self.assertEqual(self.s3.obj()["recoveryReason"], "lease_expired")
        self.assertEqual(self.call("RESULT", 60)["status"], "COMPLETED")

    def test_two_inspectors_race(self):
        self.call()
        self.time += timedelta(seconds=241)
        first, second = State(self.rt, BATCH), State(self.rt, BATCH)
        first.load()
        second.load()
        recover(first, "delivery_overdue")
        with self.assertRaises(Conflict):
            recover(second, "delivery_overdue")
        self.assertEqual(self.scheduler.create_schedule.call_count, 2)

    def test_initializing_start_redelivery(self):
        original = State(self.rt, BATCH)
        self.assertTrue(original.acquire("START", START["scheduledAt"]))
        self.assertEqual(self.sweep(74), 0)
        self.assertEqual(self.sweep(2), 1)
        spec = self.scheduler.create_schedule.call_args.kwargs
        self.assertEqual(json.loads(spec["Target"]["Input"]), START)
        self.assertEqual(spec["Target"]["Arn"], FUNCTION + "start")
        self.assertEqual(self.call(delay=60)["status"], "EXPORT_IN_PROGRESS")
        self.ddb.export_table_to_point_in_time.assert_called_once()

    def test_repair_limit(self):
        self.call()
        for _ in range(3):
            self.assertEqual(self.sweep(241), 1)
        with self.assertRaisesRegex(Failure, "012/repair_exhausted"):
            self.sweep(241)
        self.assertEqual(self.s3.obj()["status"], "FAILED")
        self.assertEqual(self.sweep(241), 0)
        self.assertEqual(self.scheduler.create_schedule.call_count, 4)

    def test_previous_day_repair_at_start(self):
        self.call()
        self.time += timedelta(days=1)
        nxt = {**START, "scheduledAt": iso(self.time)}
        # A recent previous-day batch can still be within the export window.
        old = self.s3.obj()
        old["exportStartedAt"] = iso(self.time - timedelta(minutes=6))
        self.s3.files[KEY] = (encode(old), "old")
        out = run("START", nxt, self.context, self.rt)
        self.assertEqual(out["batchId"], "analytics-20261220")
        self.assertEqual(self.s3.obj()["sequence"], 2)
        self.assertEqual(self.ddb.export_table_to_point_in_time.call_count, 2)

    def test_expired_previous_export(self):
        self.call()
        self.time += timedelta(days=1)
        out = run(
            "START", {**START, "scheduledAt": iso(self.time)}, self.context, self.rt
        )
        self.assertEqual(out["status"], "EXPORT_IN_PROGRESS")
        self.assertEqual(self.s3.obj()["reason"], "export_timeout")
        self.assertEqual(self.s3.obj()["status"], "FAILED")

    def test_previous_read_error_does_not_block_start(self):
        self.s3.denied.add(state_key("analytics-20261218"))
        self.assertEqual(self.call()["status"], "EXPORT_IN_PROGRESS")
        self.assertIn("previous_recovery_failed", self.logs.getvalue())
        with self.assertRaisesRegex(Failure, "011/read"):
            self.sweep()

    def test_old_lock_owner_terminal_query(self):
        self.call()
        self.call("CHECK", 60)
        self.time += timedelta(days=10)
        out = run(
            "START", {**START, "scheduledAt": iso(self.time)}, self.context, self.rt
        )
        self.assertEqual(out["status"], "EXPORT_IN_PROGRESS")
        self.athena.get_query_execution.assert_called_once_with(QueryExecutionId=QID)
        self.assertIsNone(self.s3.obj(LOCK)["owner"])
        self.assertEqual(self.s3.obj()["reason"], "query_timeout")
        self.assertNotIn(self.key, self.s3.files)

    def test_timeout_without_confirmed_stop_keeps_lock(self):
        self.call()
        self.call("CHECK", 60)
        self.query["Status"]["State"] = "RUNNING"
        with self.assertRaisesRegex(Failure, "008/query_timeout"):
            self.sweep(610)
        self.athena.stop_query_execution.assert_called_once()
        self.assertEqual(self.s3.obj(LOCK)["owner"], BATCH)
        self.assertFalse(self.s3.obj()["catalogSafe"])
        self.assertEqual(self.sweep(), 0)

    def test_running_query_repair_keeps_lock(self):
        self.call()
        self.call("CHECK", 60)
        self.query["Status"]["State"] = "RUNNING"
        self.assertEqual(self.sweep(241), 1)
        self.call("CHECK", 60)
        self.assertEqual(self.s3.obj(LOCK)["owner"], BATCH)
        self.assertEqual(self.s3.obj()["status"], "QUERY_IN_PROGRESS")
        self.athena.start_query_execution.assert_called_once()

    def test_missing_query_id_replay(self):
        self.call()
        self.s3.drop = lambda d: bool(d.get("queryExecutionIds"))
        with self.assertRaisesRegex(Failure, "011"):
            self.call("CHECK", 60)
        self.assertEqual(self.sweep(181), 1)
        self.call("CHECK", 60)
        first, second = self.athena.start_query_execution.call_args_list
        self.assertEqual(first, second)
        self.assertEqual(self.s3.obj()["queryExecutionIds"], [QID])
        self.glue.update_table.assert_called_once()

    def test_expired_unknown_query_never_reissued(self):
        self.call()
        self.s3.drop = lambda d: bool(d.get("queryExecutionIds"))
        with self.assertRaisesRegex(Failure, "011"):
            self.call("CHECK", 60)
        with self.assertRaisesRegex(Failure, "008/query_timeout"):
            self.sweep(601)
        self.assertEqual(self.s3.obj(LOCK)["owner"], BATCH)
        self.assertFalse(self.s3.obj()["catalogSafe"])
        self.athena.start_query_execution.assert_called_once()

    def test_no_progress_timeout(self):
        self.processing()
        with self.assertRaisesRegex(Failure, "011/processing_stalled"):
            self.sweep(1800)
        self.assertEqual(self.s3.obj()["status"], "FAILED")
        self.assertNotIn(self.key, self.s3.files)

    def test_long_healthy_processing(self):
        self.processing()
        self.time += timedelta(hours=4)
        d = self.s3.obj()
        d["lastProgressAt"] = iso(self.time - timedelta(minutes=6))
        self.s3.files[KEY] = (encode(d), "healthy")
        self.assertEqual(self.sweep(), 1)
        self.assertEqual(self.call("RESULT", 60)["status"], "COMPLETED")

    def test_recovery_budget_and_terminal(self):
        self.call()
        self.context.get_remaining_time_in_millis.return_value = 10000
        with self.assertRaisesRegex(Failure, "recovery_budget"):
            self.sweep(241)
        self.context.get_remaining_time_in_millis.return_value = 60000
        for status in ("COMPLETED", "FAILED", "PARTIAL_FAILED"):
            self.s3.files[KEY] = (encode({**self.s3.obj(), "status": status}), status)
            self.assertEqual(self.sweep(), 0)
        self.scheduler.create_schedule.assert_called_once()

    def test_inspect_recovery_events(self):
        self.call()
        d = self.s3.obj()
        self.assertEqual(inspect(d, self.time)["action"], "wait_for_delivery")
        later = self.time + timedelta(seconds=241)
        for status, handler in [
            ("INITIALIZING", "start"),
            ("EXPORT_IN_PROGRESS", "check"),
            ("PROCESSING", "result"),
        ]:
            result = inspect({**d, "status": status}, later)
            self.assertEqual(result["handler"], handler)
            self.assertEqual(
                result["event"]["eventType"], "ANALYTICS_BATCH_" + handler.upper()
            )
        self.assertEqual(inspect(d, later + timedelta(hours=2))["event"], EVENT)
        self.assertEqual(inspect({**d, "status": "COMPLETED"}, later)["action"], "none")

    def test_reconstructed_metrics(self):
        UID = FIXTURE
        self.rows = reconstructed()
        self.assertEqual(len(self.rows), 28)
        data = EXPECTED[UID]
        generated = build(
            csv.DictReader(io.StringIO(csv_bytes(self.rows).decode("utf-8-sig"))),
            data["snapshotAt"],
            data["analyzedAt"],
        )
        self.assertEqual(generated, EXPECTED)
        for uid, doc in generated.items():
            validate(doc, uid)
        stats = generated[UID]["domainStats"]
        for group, rate in [
            (stats, 42.86),
            ([s for s in stats if s["domain"] == "SECURITY"], 66.67),
        ]:
            self.assertEqual(
                round(
                    100
                    * sum(s["repeatCount"] for s in group)
                    / sum(s["taggedQuestionCount"] for s in group),
                    2,
                ),
                rate,
            )
