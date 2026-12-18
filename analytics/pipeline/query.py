import re
from pathlib import Path

from .core import (
    AWS_ERRORS,
    BUCKET,
    DATABASE,
    GLUE_TABLE,
    OUTPUT,
    WORKGROUP,
    Failure,
    digest,
    iso,
    parse,
)
from .schedule import reserve
from .store import LOCK, Conflict, read

SQL = (Path(__file__).resolve().parents[1] / "extract.sql").read_text(encoding="utf-8")
DEST = f"s3://{BUCKET}/{OUTPUT}"

# Only fixed expressions can enter SQL. Older Glue schemas omit these attributes.
HISTORY = {
    "recorded_message": (
        "lastrecordedmessageid:struct<s:string>",
        "item.lastrecordedmessageid.s",
    ),
    "batch_qa": (
        "qaids:struct<l:array<struct<s:string>>>",
        "(element_at(item.qaids.l, 1)).s",
    ),
}


def history_columns(table):
    columns = table["StorageDescriptor"].get("Columns", [])
    item = next((c["Type"] for c in columns if c["Name"].lower() == "item"), "")
    # Split only the outer struct; nested fields of the same name are unrelated.
    item = re.sub(r"\s+", "", item.lower())
    if not item.startswith("struct<") or not item.endswith(">"):
        return []
    depth = 0
    fields = set()
    start = 7
    for i in range(start, len(item)):
        if depth == 0 and item[i] in ",>":
            fields.add(item[start:i])
            start = i + 1
        depth += (item[i] == "<") - (item[i] == ">")
    return [alias for alias, (field, _) in HISTORY.items() if field in fields]


def extract_sql(columns):
    if not columns:
        return SQL
    head, separator, tail = SQL.partition("\nFROM ")
    if not separator:
        raise Failure(8, "extract_projection")
    extra = "".join(f",\n       {HISTORY[name][1]} AS {name}" for name in columns)
    return head + extra + separator + tail


def point_table(state, glue, location):
    key = {"DatabaseName": DATABASE, "Name": GLUE_TABLE}
    table = glue.get_table(**key)["Table"]
    if table.get("PartitionKeys") or table.get("TableType") not in (
        None,
        "EXTERNAL_TABLE",
    ):
        raise Failure(8, "unsupported_table")
    if table["StorageDescriptor"]["Location"] == location:
        return history_columns(table)
    allowed = glue.meta.service_model.shape_for("TableInput").members
    fields = {k: v for k, v in table.items() if k in allowed}
    fields["StorageDescriptor"] = {**fields["StorageDescriptor"], "Location": location}
    args = {"DatabaseName": DATABASE, "TableInput": fields, "SkipArchive": True}
    if table.get("VersionId"):
        args["VersionId"] = table["VersionId"]
    check_lock(state)
    glue.update_table(**args)
    if glue.get_table(**key)["Table"]["StorageDescriptor"]["Location"] != location:
        raise Failure(8, "catalog_location", True)
    return history_columns(table)


def check_lock(state):
    try:
        lock, _ = read(state.s3, LOCK)
    except AWS_ERRORS:
        raise Failure(11, "catalog_lock", True) from None
    if not lock or lock.get("owner") != state.data["batchId"]:
        raise Failure(11, "catalog_owner", True)
    state.guard(refresh=True)
    if seconds(state) >= 600:
        raise Failure(8, "query_timeout")


def submit(state):
    d = state.data
    if not state.glue_lock():
        if (state.rt.now() - parse(d["startedAt"])).total_seconds() >= 4200:
            raise Failure(8, "catalog_busy")
        return reserve(state, "CHECK")
    if not d.get("queryStartedAt"):
        state.save(
            queryStartedAt=iso(state.rt.now()),
            queryToken=digest(d["batchId"] + ":extract"),
            baseSqlHash=digest(SQL),
        )
        d = state.data
    if d.get("baseSqlHash", d.get("sqlHash")) != digest(SQL):
        raise Failure(8, "query_changed")
    if seconds(state) >= 600:
        # Never start a new query while trying to reconcile an expired request.
        raise Failure(8, "query_timeout")
    try:
        if not d.get("submitted"):
            columns = point_table(state, state.rt.aws("glue"), d["dataLocation"])
            state.save(
                submitted=True,
                historyColumns=columns,
                sqlHash=digest(extract_sql(columns)),
            )
        sql = extract_sql(state.data.get("historyColumns", []))
        if digest(sql) != state.data["sqlHash"]:
            raise Failure(8, "query_changed")
        check_lock(state)
        # A lost response is recovered by replaying the same request, never a new token.
        query = state.rt.aws("athena").start_query_execution(
            QueryString=sql,
            ClientRequestToken=d["queryToken"],
            QueryExecutionContext={"Catalog": "AwsDataCatalog", "Database": DATABASE},
            ResultConfiguration={"OutputLocation": DEST},
            WorkGroup=WORKGROUP,
            ResultReuseConfiguration={
                "ResultReuseByAgeConfiguration": {"Enabled": False}
            },
        )
    except (Failure, Conflict):
        raise
    except AWS_ERRORS:
        raise Failure(8, "glue_or_submit", True) from None
    state.save(
        queryExecutionIds=[query["QueryExecutionId"]], status="QUERY_IN_PROGRESS"
    )
    if seconds(state) >= 600:
        return poll(state)
    reserve(state, "CHECK")


def seconds(state):
    return (state.rt.now() - parse(state.data["queryStartedAt"])).total_seconds()


def poll(state):
    d = state.data
    qid = d["queryExecutionIds"][0]
    try:
        client = state.rt.aws("athena")
        query = client.get_query_execution(QueryExecutionId=qid)["QueryExecution"]
        status = query["Status"]["State"]
        terminal = status in ("SUCCEEDED", "FAILED", "CANCELLED")
        if seconds(state) >= 600 and not terminal:
            client.stop_query_execution(QueryExecutionId=qid)
            status = client.get_query_execution(QueryExecutionId=qid)["QueryExecution"][
                "Status"
            ]["State"]
            terminal = status in ("SUCCEEDED", "FAILED", "CANCELLED")
    except AWS_ERRORS:
        raise Failure(
            8,
            "query_timeout" if seconds(state) >= 600 else "query_status",
            seconds(state) < 600,
        ) from None
    if not terminal:
        if seconds(state) >= 600:
            raise Failure(8, "query_timeout")
        return reserve(state, "CHECK")
    stats = query.get("Statistics", {})
    state.save(
        catalogSafe=True,
        queryMs=int(seconds(state) * 1000),
        scannedBytes=stats.get("DataScannedInBytes", 0),
    )
    state.glue_lock(release=True)
    if seconds(state) >= 600:
        raise Failure(8, "query_timeout")
    if status != "SUCCEEDED":
        raise Failure(8, "query_" + status.lower())
    location = query.get("ResultConfiguration", {}).get("OutputLocation", "")
    if (
        not location.startswith(DEST)
        or not location.endswith("/" + qid + ".csv")
        or stats.get("ResultReuseInformation", {}).get("ReusedPreviousResult")
    ):
        raise Failure(8, "query_output")
    state.save(
        status="PROCESSING",
        processingStartedAt=iso(state.rt.now()),
        lastProgressAt=iso(state.rt.now()),
        outputKey=location[len("s3://" + BUCKET + "/") :],
        schedule=None,
    )
    reserve(state, "RESULT")
