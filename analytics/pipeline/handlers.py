"""Public Lambda entry points. No clients or credentials are resolved on import."""

from datetime import UTC, datetime

from . import export, query, recovery
from .core import Failure, Runtime, emit, identify, iso, parse
from .results import result as generate
from .schedule import reserve
from .store import Conflict, State

START_FIELDS = "batchId scheduledAt snapshotAt exportArn status"
CHECK_FIELDS = "batchId status exportArn queryExecutionIds processedUserCount failedUserCount completedAt mode validatedUserCount publishedUserCount currentUserCount"


def advance(state, kind, context):
    d = state.data
    status = d["status"]
    plan = d.get("schedule")
    if kind == "START" and status != "INITIALIZING":
        # Start repairs delivery only. Catalog and query work stays in Check.
        return reserve(state, "RESULT" if status == "PROCESSING" else "CHECK")
    if plan and parse(plan["at"]) > state.rt.now():
        return reserve(state, plan["target"])
    if status == "INITIALIZING":
        if context.get_remaining_time_in_millis() < 20000:
            raise Failure(11, "start_budget", True)
        return export.start(state)
    if status == "EXPORT_IN_PROGRESS":
        if d.get("dataLocation") or export.check_export(state):
            if context.get_remaining_time_in_millis() < 20000 and not d.get(
                "queryStartedAt"
            ):
                return reserve(state, "CHECK")
            query.submit(state)
    elif status == "QUERY_IN_PROGRESS":
        query.poll(state)
    elif status == "PROCESSING":
        limit = recovery.processing_limit(d, state.rt.now())
        if limit:
            raise Failure(11, limit)
        if kind == "RESULT":
            generate(state, context)
        else:
            reserve(state, "RESULT")
    else:
        raise Failure(11, "unknown_status")


def failed(state, err):
    d = state.data
    attempts = d.get("attempts", 0) + 1
    emit("failure", d, errorCode=err.code, reason=err.reason, attempts=attempts)
    if err.retry and attempts < 3:
        state.save(lease=None, attempts=attempts, errorCode=err.code, reason=err.reason)
        raise err
    # A query with an uncertain outcome retains the lock until confirmed terminal.
    safe = d.get("catalogSafe", False) or not d.get("submitted")
    state.finish("FAILED", errorCode=err.code, reason=err.reason, catalogSafe=safe)
    raise err


def run(kind, event, context, rt=None):
    if kind == "CHECK" and event == recovery.EVENT:
        return recovery.scan(rt or Runtime.environment(), context)
    batch, scheduled = identify(kind, event)
    rt = rt or Runtime.environment()
    state = State(rt, batch)
    started = iso(rt.now())
    emit("begin", {"batchId": batch}, stage=kind, startedAt=started)
    acquired = False
    try:
        acquired = state.acquire(kind, scheduled)
        if acquired:
            try:
                advance(state, kind, context)
            except Conflict:
                raise
            except Failure as err:
                if err.reason == "lease_lost":
                    raise
                if err.code == "ANALYTICS_011" and err.reason == "write":
                    # A failed response can mean a successful PUT. Re-read before releasing.
                    d = state.load()
                    if (d.get("lease") or {}).get("owner") != state.owner:
                        raise
                failed(state, err)
            except Exception:  # noqa: BLE001 - redact SDK and payload details
                failed(state, Failure(11, "internal", True))
    except Conflict:
        d = state.load()
        acquired = False
        if (d.get("lease") or {}).get("owner") == state.owner:
            raise Failure(11, "state_conflict", True) from None
    finally:
        emit(
            "end",
            state.data,
            stage=kind,
            startedAt=started,
            endedAt=iso(rt.now()),
            duplicate=not acquired,
        )
    data = state.data
    if kind == "START" and acquired and data["status"] == "EXPORT_IN_PROGRESS":
        # Today's Export and confirmed follow-up are durable before any older reads.
        try:
            recovery.scan(rt, context, previous_of=batch)
        except Exception as exc:  # noqa: BLE001 - isolate failures after today's reservation
            emit(
                "previous_recovery_failed",
                data,
                errorCode=exc.code if isinstance(exc, Failure) else "ANALYTICS_011",
            )
    fields = START_FIELDS if kind == "START" else CHECK_FIELDS
    reply = {k: data.get(k) for k in fields.split()}
    if kind == "START" and (not acquired or data["status"] != "EXPORT_IN_PROGRESS"):
        reply["status"] = "SKIPPED"
    return reply


def invoke(kind, event, context):
    try:
        return run(kind, event, context)
    except Failure as exc:
        emit(
            "error",
            {},
            stage=kind,
            errorCode=exc.code,
            reason=exc.reason,
            endedAt=iso(datetime.now(UTC)),
        )
        raise RuntimeError(str(exc)) from None
    except Exception:  # noqa: BLE001 - Lambda must never log raw event or SDK details
        raise RuntimeError("ANALYTICS_011/internal") from None


def start(event, context):
    return invoke("START", event, context)


def check(event, context):
    return invoke("CHECK", event, context)


def result(event, context):
    return invoke("RESULT", event, context)
