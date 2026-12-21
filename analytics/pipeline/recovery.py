"""Bounded recovery using the same state object, lease and one-shot schedules."""

from datetime import datetime, timedelta
from zoneinfo import ZoneInfo

from . import export, monitor, query
from .core import AWS_ERRORS, TERMINAL, Failure, emit, identify, parse
from .schedule import RETRY_POLICY, event_for, reserve
from .store import LOCK, Conflict, State, read

EVENT = {"eventType": "ANALYTICS_BATCH_RECOVERY_CHECK"}
GRACE = timedelta(seconds=RETRY_POLICY["MaximumEventAgeInSeconds"])
MAX_REPAIRS = 3
LOOKBACK = 7
TARGETS = {
    "INITIALIZING": "START",
    "EXPORT_IN_PROGRESS": "CHECK",
    "QUERY_IN_PROGRESS": "CHECK",
    "PROCESSING": "RESULT",
}


def processing_limit(d, now):
    # A healthy split run can take many invocations. Only durable progress renews the idle limit.
    started = parse(
        d.get("processingStartedAt") or d.get("analyzedAt") or d["startedAt"]
    )
    progress = parse(d["lastProgressAt"]) if d.get("lastProgressAt") else started
    source = parse(d["queryStartedAt"]) if d.get("queryStartedAt") else started
    if now - source >= timedelta(days=7):
        return "processing_retention_limit"
    if now - progress >= timedelta(minutes=30):
        return "processing_stalled"
    return None


def decision(d, now):
    status = d["status"]
    if status in TERMINAL:
        return "terminal"
    if status not in TARGETS:
        raise Failure(11, "unknown_status")
    lease = d.get("lease")
    if lease and parse(lease["until"]) > now:
        return "wait_for_lease"
    plan = d.get("schedule")
    if plan and now <= parse(plan["at"]) + GRACE:
        return "wait_for_delivery"
    if status == "PROCESSING":
        limit = processing_limit(d, now)
        if limit:
            return limit
    if status == "QUERY_IN_PROGRESS" or (
        status == "EXPORT_IN_PROGRESS" and d.get("queryStartedAt")
    ):
        if now - parse(d["queryStartedAt"]) >= timedelta(minutes=10):
            return "query_timeout"
    elif (
        status in ("INITIALIZING", "EXPORT_IN_PROGRESS")
        and not d.get("dataLocation")
        and now - parse(d.get("exportStartedAt") or d["startedAt"])
        >= timedelta(hours=1)
    ):
        return "export_timeout"
    if d.get("repairAttempts", 0) >= MAX_REPAIRS:
        return "repair_exhausted"
    if lease:
        return "lease_expired"
    if plan:
        return "delivery_overdue" if plan["confirmed"] else "schedule_unconfirmed"
    if now - parse(d.get("updatedAt") or d["startedAt"]) <= GRACE:
        return "wait_for_delivery"
    return "schedule_missing"


def inspect(d, now):
    reason = decision(d, now)
    if reason == "terminal":
        return {
            "status": d["status"],
            "mode": d.get("mode", "unknown"),
            "publishedUserCount": d.get("publishedUserCount"),
            "validatedUserCount": d.get("validatedUserCount"),
            "action": "review"
            if d["status"] != "COMPLETED" or d.get("catalogSafe") is False
            else "none",
        }
    if reason.startswith("wait_"):
        return {"action": reason}
    if reason in (
        "repair_exhausted",
        "export_timeout",
        "query_timeout",
        "processing_retention_limit",
        "processing_stalled",
    ):
        return {
            "action": "review_before_recovery_check",
            "reason": reason,
            "handler": "check",
            "event": EVENT,
        }
    target = TARGETS[d["status"]]
    return {
        "action": "check_delivery_before_manual_replay",
        "reason": reason,
        "handler": target.lower(),
        "event": event_for(d, target),
    }


def recover(state, reason):
    d = state.data
    target = TARGETS[d["status"]]
    if target == "START" and identify("START", event_for(d, target))[0] != d["batchId"]:
        raise Failure(11, "scheduled_date_mismatch")
    state.claim_repair(reason)
    emit("recovery_detected", state.data)
    if reason == "query_timeout" and d.get("queryExecutionIds"):
        # The owner executes the original cancellation and terminal verification path.
        query.poll(state)
        return
    if reason in (
        "processing_stalled",
        "processing_retention_limit",
        "query_timeout",
        "export_timeout",
        "repair_exhausted",
    ):
        code = {"query_timeout": 8, "export_timeout": 7, "repair_exhausted": 12}.get(
            reason, 11
        )
        raise Failure(code, reason)
    reserve(state, target, repair=True)
    emit("recovery_scheduled", state.data)


def audit_export(state):
    d = state.data
    if (
        d["status"] != "FAILED"
        or d.get("exportArn")
        or d.get("exportCheckedAt")
        or not d.get("exportRequest")
        or not d.get("exportStartedAt")
        or state.rt.now() - parse(d["exportStartedAt"]) < timedelta(hours=8)
    ):
        return
    try:
        arn = export.reconcile(state.rt.aws("dynamodb"), d["exportRequest"])[
            "ExportArn"
        ]
    except Failure as exc:
        if exc.reason != "export_reconciliation_required":
            raise
        arn = None
    except AWS_ERRORS:
        raise Failure(6, "export_history_read", True) from None
    state.record_export_audit(arn)
    emit("export_linked" if arn else "export_review", state.data)


def scan(rt, context, previous_of=None):
    # Fixed keys avoid ListBucket permissions for batch-state and unbounded history scans.
    today = (
        datetime.strptime(previous_of, "analytics-%Y%m%d").date()
        if previous_of
        else rt.now().astimezone(ZoneInfo("Asia/Seoul")).date()
    )
    days = [1] if previous_of else range(LOOKBACK + 1)
    batches = [(today - timedelta(days=i)).strftime("analytics-%Y%m%d") for i in days]
    owner = None
    errors = []
    repaired = 0
    if context.get_remaining_time_in_millis() < 25000:
        raise Failure(11, "recovery_budget", True)
    try:
        lock, tag = read(rt.aws("s3"), LOCK)
        if tag:
            owner = lock["owner"]
            if owner is not None:
                identify(
                    "CHECK", {"eventType": "ANALYTICS_BATCH_CHECK", "batchId": owner}
                )
                if owner != previous_of:
                    batches.insert(0, owner)
    except (Failure, *AWS_ERRORS):
        emit(
            "recovery_failed", {}, errorCode="ANALYTICS_011", recoveryReason="lock_read"
        )
        errors.append(Failure(11, "lock_read", True))
    today_state = None
    today_read = False
    daily = today.strftime("analytics-%Y%m%d")
    for batch in dict.fromkeys(batches):
        if context.get_remaining_time_in_millis() < 20000:
            emit(
                "recovery_deferred",
                {"batchId": batch},
                recoveryReason="recovery_budget",
            )
            errors.append(Failure(11, "recovery_budget", True))
            break
        state = State(rt, batch)
        reason = None
        try:
            d = state.load()
            if batch == daily:
                today_state, today_read = d, True
            if not d:
                if batch == owner:
                    raise Failure(11, "lock_owner_missing")
                continue
            reason = decision(d, rt.now())
            if reason == "terminal" or reason.startswith("wait_"):
                if reason == "terminal":
                    audit_export(state)
                if reason == "terminal" and batch == owner and not d.get("catalogSafe"):
                    emit("lock_review", d, recoveryReason="terminal_lock_owner")
                continue
            if context.get_remaining_time_in_millis() < 20000:
                raise Failure(11, "recovery_budget", True)
            recover(state, reason)
            repaired += 1
        except Conflict:
            emit(
                "recovery_conflict", {"batchId": batch}, recoveryReason="state_changed"
            )
        except Exception as exc:  # noqa: BLE001 - continue other dates without logging payloads
            err = (
                exc if isinstance(exc, Failure) else Failure(11, "recovery_state", True)
            )
            emit(
                "recovery_failed",
                {"batchId": batch},
                errorCode=err.code,
                recoveryReason=err.reason,
            )
            errors.append(err)
            lease = state.data.get("lease") if isinstance(state.data, dict) else None
            if (
                isinstance(lease, dict)
                and lease.get("owner") == state.owner
                and err.reason != "lease_lost"
            ):
                # Avoid releasing a newer owner or overwriting an ambiguous successful PUT.
                try:
                    if (
                        not err.retry
                        or state.data.get("repairAttempts", 0) >= MAX_REPAIRS
                    ):
                        safe = state.data.get("catalogSafe", False) or not (
                            state.data.get("submitted")
                            or state.data.get("queryExecutionIds")
                        )
                        state.finish(
                            "FAILED",
                            errorCode=err.code,
                            reason=err.reason,
                            catalogSafe=safe,
                        )
                        emit("end", state.data, stage="RECOVERY", reason=err.reason)
                    else:
                        state.save(lease=None, errorCode=err.code, reason=err.reason)
                except (Failure, Conflict):
                    emit(
                        "recovery_failed",
                        {"batchId": batch},
                        errorCode="ANALYTICS_011",
                        recoveryReason="repair_write",
                    )
    if not previous_of:
        try:
            # Never wait for a result-object read after committing a repair.
            monitor.observe(
                rt, context, daily, today_read, today_state, not errors and not repaired
            )
        except Exception:  # noqa: BLE001 - observation cannot change recovery outcomes
            try:
                emit("operations_anomaly", {"batchId": daily}, reason="monitor_error")
            except OSError:
                pass  # A broken log stream must not mask the original recovery error.
    if errors:
        raise errors[0]
    return {"repaired": repaired}
