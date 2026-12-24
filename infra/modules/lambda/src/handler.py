import json
import logging
import math
import os
import re
import time
from dataclasses import dataclass
from datetime import datetime, timezone
from functools import lru_cache

LOGGER = logging.getLogger(__name__)
LOGGER.setLevel(logging.INFO)

NORMAL_WEIGHT = 70
SLOW_WEIGHT = 30
BIG_MATCH_WEIGHT = 20
EKS_ONLY = 0
STATE_KEY = {"id": {"S": "routing"}}
APP_RESERVATIONS_KEY = {"id": {"S": "big-match-reservations"}}
EPOCH = datetime(1970, 1, 1, tzinfo=timezone.utc)
MICROS_PER_SECOND = 1_000_000
MIN_APP_WINDOW_US = 5 * 60 * MICROS_PER_SECOND
INITIAL_STATE = {
    "reservations": [],
    "last_match_end": 0,
    "down_since": None,
    "last_down_alarm": 0,
    "last_down_recovery": None,
    "slow_recovery_from": None,
    "slow_alarm_times": None,
    "ignore_slow_through": 0,
}


@dataclass(frozen=True)
class Settings:
    listener_rule_arn: str
    onprem_target_group_arn: str
    eks_target_group_arn: str
    topic_arn: str
    alarm_names: dict
    state_table_name: str


@dataclass(frozen=True)
class AppWindow:
    revision: int
    start: int
    end: int

    def __post_init__(self):
        if not 0 < self.revision < 2**63 or self.end - self.start < MIN_APP_WINDOW_US:
            raise ValueError("Invalid app reservation window")

    def active_at(self, now):
        return self.start <= now < self.end


@dataclass(frozen=True)
class AppBoundary:
    fixture: str
    boundary: str
    window: AppWindow

    def applies(self, reservations, now):
        if reservations.get(self.fixture) != self.window:
            return False
        return self.window.active_at(now) if self.boundary == "START" else self.window.end <= now


def fixture_id(value):
    if not isinstance(value, str) or not re.fullmatch(r"[1-9][0-9]{0,19}", value) or int(value) >= 2**64:
        raise ValueError("Invalid app fixture ID")
    return value


def utc_micros(value):
    instant = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if instant.utcoffset() is None:
        raise ValueError("Timestamps must include a time zone")
    delta = instant - EPOCH
    return (delta.days * 86400 + delta.seconds) * MICROS_PER_SECOND + delta.microseconds


def timestamp(value):
    if isinstance(value, str):
        try:
            value = datetime.fromisoformat(value.replace("Z", "+00:00"))
        except ValueError:
            value = datetime.strptime(value, "%Y-%m-%dT%H:%M:%S.%f%z")
    if value.utcoffset() is None:
        raise ValueError("Timestamps must include a time zone")
    return value.timestamp()


def alarm_transition(alarm):
    return timestamp(alarm.get("StateTransitionedTimestamp") or alarm["StateUpdatedTimestamp"])


def read_event(event, settings):
    if "Records" in event:
        keys_by_name = {name: key for key, name in settings.alarm_names.items()}
        activation_times = {}
        for record in event["Records"]:
            sns = record["Sns"]
            if sns["TopicArn"] != settings.topic_arn:
                raise ValueError("Unexpected SNS topic")
            message = json.loads(sns["Message"])
            key = keys_by_name.get(message["AlarmName"])
            if key is None:
                raise ValueError("Unexpected CloudWatch alarm")
            if key in ("slow", "down") and message["NewStateValue"] == "ALARM":
                activation_times.setdefault(key, set()).add(timestamp(message["StateChangeTime"]))
        return None, activation_times

    event_type = event.get("type")
    if event_type == "big_match_boundary_v1":
        if event["boundary"] not in ("START", "END") or type(event["revision"]) is not int:
            raise ValueError("Invalid app reservation boundary")
        window = AppWindow(event["revision"], utc_micros(event["starts_at"]), utc_micros(event["ends_at"]))
        return AppBoundary(fixture_id(event["fixture_id"]), event["boundary"], window), {}
    if event_type == "big_match":
        start = timestamp(event["starts_at"])
        end = timestamp(event["ends_at"])
        if start >= end:
            raise ValueError("A big match must end after it starts")
        return [start, end], {}
    if event_type == "reconcile":
        return None, {}
    raise ValueError("Unknown switch event")


def update_reservations(state, reservation, now):
    reservations = list(state["reservations"])
    if reservation is not None and reservation not in reservations:
        reservations.append(reservation)
    for _, end in reservations:
        if end <= now:
            state["last_match_end"] = max(state["last_match_end"], end)
    state["reservations"] = [[start, end] for start, end in reservations if end > now]
    return any(start <= now < end for start, end in state["reservations"])


def read_app_reservations(dynamodb, settings):
    item = dynamodb.get_item(TableName=settings.state_table_name, Key=APP_RESERVATIONS_KEY,
                             ConsistentRead=True).get("Item")
    if item is None:
        return {}
    return {fixture_id(fixture): AppWindow(int(entry["M"]["revision"]["N"]),
                                           int(entry["M"]["starts_at_us"]["N"]),
                                           int(entry["M"]["ends_at_us"]["N"]))
            for fixture, entry in item["reservations"]["M"].items()}


def observe_app_reservations(state, reservations, now):
    active = {fixture: [window.revision, window.end] for fixture, window in reservations.items()
              if window.active_at(now)}
    previous = state.get("active_app_reservations", {})
    for fixture, (revision, ends_at) in previous.items():
        if fixture not in active or active[fixture][0] != revision:
            ended_at = min(ends_at, now) / MICROS_PER_SECOND
            state["last_match_end"] = max(state["last_match_end"], ended_at)
    if active or previous:
        state["active_app_reservations"] = active
    return bool(active)


def read_alarms(cloudwatch, alarm_names):
    response = cloudwatch.describe_alarms(
        AlarmNames=list(alarm_names.values()),
        AlarmTypes=["MetricAlarm"],
    )
    alarms = {alarm["AlarmName"]: alarm for alarm in response["MetricAlarms"]}
    return {key: alarms[name] for key, name in alarm_names.items()}


def has_fresh_slow_recovery(cloudwatch, recovery, since, now):
    period = recovery["Period"]
    required = recovery["DatapointsToAlarm"]
    end = int(now) // period * period
    start = max(end - recovery["EvaluationPeriods"] * period, math.ceil(since / period) * period)
    if end - start < required * period:
        return False

    statistic = recovery["ExtendedStatistic"]
    result = cloudwatch.get_metric_statistics(
        Namespace=recovery["Namespace"],
        MetricName=recovery["MetricName"],
        Dimensions=recovery["Dimensions"],
        Period=period,
        ExtendedStatistics=[statistic],
        StartTime=datetime.fromtimestamp(start, timezone.utc),
        EndTime=datetime.fromtimestamp(end, timezone.utc),
    )
    within_threshold = set()
    for point in result["Datapoints"]:
        observed_at = timestamp(point["Timestamp"])
        value = point.get("ExtendedStatistics", {}).get(statistic)
        if start <= observed_at < end and value is not None and value <= recovery["Threshold"]:
            within_threshold.add(int(observed_at) // period)
    return len(within_threshold) >= required


def pending_slow_times(state):
    if state["slow_recovery_from"] is None:
        return ()
    # 기존 항목은 별도 발생 시각이 없어 저장된 측정 시작 시각을 사용한다.
    return state.get("slow_alarm_times") or (state["slow_recovery_from"],)


def store_slow_times(state, times):
    if times:
        first, last = min(times), max(times)
        # 트래픽을 다시 열면 p95 측정 시작은 바뀌지만 실제 Slow 발생 시각은 보존한다.
        state["slow_alarm_times"] = [first, last]
        state["slow_recovery_from"] = max(state["slow_recovery_from"] or 0, last)
    else:
        state["slow_alarm_times"] = None
        state["slow_recovery_from"] = None


def record_down_recovery(state, recovery):
    previous = state.get("last_down_recovery")
    state["last_down_recovery"] = recovery
    start = recovery["started_at"]
    if start is None:
        return
    end = recovery["recovered_at"]
    match_end = recovery["match_end"]
    pending = pending_slow_times(state)
    if match_end is not None and start <= match_end <= end:
        cutoff = recovery["slow_cutoff"]
        state["ignore_slow_through"] = max(state["ignore_slow_through"], cutoff)
        store_slow_times(state, [at for at in pending if at > cutoff])
    elif pending:
        # 이미 복귀할 때에도 ALARM이었던 Slow는 시작 시각 정정만으로 해제하지 않는다.
        known_start = previous["started_at"] if previous and previous["recovered_at"] == end else None
        retained = [
            at
            for at in pending
            if not start <= at <= end or (known_start is not None and at >= known_start)
        ]
        store_slow_times(state, retained)


def restore_legacy_down_recovery(state, down, recovered_at, onsets, match_end):
    last_alarm = state["last_down_alarm"]
    if (
        state["down_since"] is None
        and down["StateValue"] == "OK"
        and 0 < last_alarm < recovered_at
        and last_alarm < alarm_transition(down) <= recovered_at
        and not any(last_alarm < at < recovered_at for at in onsets)
    ):
        # 기존 항목의 확정된 범위만 복원하고, 이미 저장된 Slow 복귀 대기는 보존한다.
        state["last_down_recovery"] = {
            "started_at": last_alarm,
            "recovered_at": recovered_at,
            "slow_cutoff": recovered_at,
            "history_from": last_alarm,
            "match_end": match_end,
        }


def update_down_state(state, alarms, notifications, match_active, current_onprem_weight, now):
    """예약 종료 판정에는 최초 Down, 복귀 신호의 유효성 판정에는 최근 Down을 사용한다."""
    down = alarms["down"]
    recovery_alarm = alarms["down_recovery"]
    recovered_at = alarm_transition(recovery_alarm) if recovery_alarm["StateValue"] == "ALARM" else 0
    match_end = None if match_active else state["last_match_end"]
    onsets = set(notifications)
    if down["StateValue"] == "ALARM":
        onsets.add(alarm_transition(down))

    if "last_down_recovery" not in state:
        restore_legacy_down_recovery(state, down, recovered_at, onsets, match_end)
    closed = state.get("last_down_recovery")
    previous_end = 0
    if closed:
        previous_end = closed["recovered_at"]
        # 직전 장애의 첫 알림이 복귀 후에 도착할 수도 있다.
        known_start = closed["started_at"] or previous_end
        earlier = [at for at in onsets if closed["history_from"] <= at < known_start]
        if earlier:
            record_down_recovery(state, {**closed, "started_at": min(earlier)})
        onsets = {at for at in onsets if at >= previous_end}
    elif state["down_since"] is None:
        # 이전 버전에서 이미 처리한 Down 알림의 재전달을 건너뛴다.
        previous_end = state["last_down_alarm"]
        onsets = {at for at in onsets if at > previous_end}

    if state["down_since"] is not None:
        onsets.update((state["down_since"], state["last_down_alarm"]))
    if not onsets:
        return

    latest = max(onsets)
    state["last_down_alarm"] = latest
    if recovered_at > previous_end and (down["StateValue"] == "OK" or latest >= recovered_at):
        # 복귀와 같은 시각의 재발은 다음 복귀 신호를 기다린다.
        before_recovery = {at for at in onsets if at < recovered_at}
        # 0:100에서 이제 막 복귀할 때만 처리 시각까지의 Slow를 제외한다.
        reopening = current_onprem_weight == EKS_ONLY and latest < recovered_at
        recovery = {
            "started_at": min(before_recovery, default=None),
            "recovered_at": recovered_at,
            "slow_cutoff": now if reopening else recovered_at,
            "history_from": previous_end,
            "match_end": match_end,
        }
        record_down_recovery(state, recovery)
        onsets -= before_recovery
    state["down_since"] = min(onsets, default=None)


def slow_notification_applies(at, closed):
    if closed is None or at > closed["recovered_at"]:
        return True
    # 직전 Down 전에 온 독립적인 Slow는 유효하다. 완료한 장애 구간의 SNS는 재적용하지 않는다.
    return at > closed["history_from"] and (closed["started_at"] is None or at < closed["started_at"])


def choose_weight(state, alarms, activation_times, match_active, current_onprem_weight, cloudwatch, now):
    down = alarms["down"]
    update_down_state(
        state, alarms, activation_times.get("down", ()), match_active, current_onprem_weight, now
    )
    down_since = state["down_since"]
    if down_since is None and down["StateValue"] != "OK":
        return EKS_ONLY if down["StateValue"] == "ALARM" else None

    slow = alarms["slow"]
    closed = state.get("last_down_recovery")
    notifications = activation_times.get("slow", ())
    slow_times = {at for at in notifications if slow_notification_applies(at, closed)}
    if slow["StateValue"] == "ALARM":
        slow_times.add(alarm_transition(slow))
    if down_since is not None:
        slow_times = {at for at in slow_times if at < down_since}
    new_times = {at for at in slow_times if at > state["ignore_slow_through"]}
    if new_times:
        store_slow_times(state, new_times.union(pending_slow_times(state)))

    if down_since is not None:
        return EKS_ONLY
    healthy_weight = BIG_MATCH_WEIGHT if match_active else NORMAL_WEIGHT
    if state["slow_recovery_from"] is None:
        return healthy_weight
    if not match_active and current_onprem_weight == EKS_ONLY:
        state["slow_recovery_from"] = now
        return SLOW_WEIGHT

    recovery = alarms["slow_recovery"]
    if (
        slow["StateValue"] == "OK"
        and recovery["StateValue"] == "ALARM"
        and has_fresh_slow_recovery(cloudwatch, recovery, state["slow_recovery_from"], now)
    ):
        store_slow_times(state, ())
        state["ignore_slow_through"] = now
        return healthy_weight
    return EKS_ONLY if match_active else SLOW_WEIGHT


def read_forward_action(elbv2, settings):
    rules = elbv2.describe_rules(RuleArns=[settings.listener_rule_arn])["Rules"]
    if len(rules) != 1:
        raise ValueError("Expected one listener rule")
    actions = rules[0]["Actions"]
    if len(actions) != 1 or actions[0]["Type"] != "forward":
        raise ValueError("Expected a single forward action")

    groups = actions[0]["ForwardConfig"]["TargetGroups"]
    weights = {group["TargetGroupArn"]: group["Weight"] for group in groups}
    expected = {settings.onprem_target_group_arn, settings.eks_target_group_arn}
    if len(groups) != 2 or set(weights) != expected:
        raise ValueError("The listener rule target groups do not match the switch configuration")
    return actions, weights


def read_routing_state(dynamodb, settings):
    item = dynamodb.get_item(
        TableName=settings.state_table_name,
        Key=STATE_KEY,
        ConsistentRead=True,
    ).get("Item")
    return json.loads(item["state"]["S"]) if item else INITIAL_STATE


def write_routing_state(dynamodb, settings, state):
    dynamodb.put_item(
        TableName=settings.state_table_name,
        Item={**STATE_KEY, "state": {"S": json.dumps(state, separators=(",", ":"))}},
    )


def update_weights(elbv2, settings, actions, weights, desired, notify):
    if weights == desired:
        return
    for group in actions[0]["ForwardConfig"]["TargetGroups"]:
        group["Weight"] = desired[group["TargetGroupArn"]]
    elbv2.modify_rule(RuleArn=settings.listener_rule_arn, Actions=actions)

    if notify is not None:
        onprem = settings.onprem_target_group_arn
        eks = settings.eks_target_group_arn
        try:
            notify({
                "before": {"onprem": weights[onprem], "eks": weights[eks]},
                "after": {"onprem": desired[onprem], "eks": desired[eks]},
            })
        except Exception as error:
            LOGGER.error(
                "Failed to enqueue Slack weight change notification for %d:%d -> %d:%d (%s)",
                weights[onprem], weights[eks], desired[onprem], desired[eks], type(error).__name__,
            )


def protect_during_reservation_read_failure(settings, cloudwatch, elbv2, dynamodb, notify):
    # 예약을 확인할 수 없으면 복귀를 보류한다. 현재 Down만 0:100으로 보호한다.
    down = read_alarms(cloudwatch, settings.alarm_names)["down"]
    if down["StateValue"] != "ALARM":
        return
    actions, weights = read_forward_action(elbv2, settings)
    try:
        previous = read_routing_state(dynamodb, settings)
        state = previous.copy()
        onset = alarm_transition(down)
        state["down_since"] = onset if state["down_since"] is None else min(onset, state["down_since"])
        state["last_down_alarm"] = max(state["last_down_alarm"], onset)
        if state != previous:
            write_routing_state(dynamodb, settings, state)
    finally:
        update_weights(elbv2, settings, actions, weights,
                       {settings.onprem_target_group_arn: EKS_ONLY, settings.eks_target_group_arn: 100}, notify)


def reconcile(event, settings, cloudwatch, elbv2, dynamodb, now, now_us=None, *, notify=None):
    reservation, activation_times = read_event(event, settings)
    if now_us is None:
        now_us = round(now * MICROS_PER_SECOND)
    try:
        app_reservations = read_app_reservations(dynamodb, settings)
    except Exception:
        if not isinstance(reservation, AppBoundary):
            protect_during_reservation_read_failure(settings, cloudwatch, elbv2, dynamodb, notify)
        raise
    if isinstance(reservation, AppBoundary):
        if not reservation.applies(app_reservations, now_us):
            LOGGER.info("ignored reservation boundary fixture=%s revision=%s boundary=%s",
                        reservation.fixture, reservation.window.revision, reservation.boundary)
            return {"ignored": "obsolete-or-outside-window"}
        reservation = None

    previous = read_routing_state(dynamodb, settings)
    state = previous.copy()
    manual_active = update_reservations(state, reservation, now)
    app_active = observe_app_reservations(state, app_reservations, now_us)
    match_active = manual_active or app_active
    alarms = read_alarms(cloudwatch, settings.alarm_names)
    actions, weights = read_forward_action(elbv2, settings)
    onprem_arn = settings.onprem_target_group_arn
    eks_arn = settings.eks_target_group_arn
    onprem_weight = choose_weight(
        state, alarms, activation_times, match_active, weights[onprem_arn], cloudwatch, now
    )
    desired = weights if onprem_weight is None else {onprem_arn: onprem_weight, eks_arn: 100 - onprem_weight}

    # ALB 호출에 실패해도 재시도에서 같은 장애·예약 상태를 다시 평가할 수 있다.
    if state != previous:
        write_routing_state(dynamodb, settings, state)
    update_weights(elbv2, settings, actions, weights, desired, notify)

    LOGGER.info(
        "match_active=%s down=%s slow=%s onprem=%d eks=%d changed=%s",
        match_active,
        alarms["down"]["StateValue"],
        alarms["slow"]["StateValue"],
        desired[onprem_arn],
        desired[eks_arn],
        weights != desired,
    )
    return {"onprem": desired[onprem_arn], "eks": desired[eks_arn]}


@lru_cache(maxsize=1)
def aws_clients():
    import boto3

    return tuple(boto3.client(service) for service in ("cloudwatch", "elbv2", "dynamodb"))


@lru_cache(maxsize=1)
def notification_client():
    import boto3
    from botocore.config import Config

    config = Config(connect_timeout=1, read_timeout=1, retries={"total_max_attempts": 1})
    return boto3.client("lambda", config=config)


def enqueue_slack_notification(event):
    response = notification_client().invoke(
        FunctionName=os.environ["SLACK_NOTIFIER_ARN"],
        InvocationType="Event",
        Payload=json.dumps(event).encode("utf-8"),
    )
    if response.get("StatusCode") != 202:
        raise RuntimeError("Slack notification enqueue was not accepted")


def handler(event, _context):
    settings = Settings(
        listener_rule_arn=os.environ["LISTENER_RULE_ARN"],
        onprem_target_group_arn=os.environ["ONPREM_TARGET_GROUP_ARN"],
        eks_target_group_arn=os.environ["EKS_TARGET_GROUP_ARN"],
        topic_arn=os.environ["TOPIC_ARN"],
        alarm_names=json.loads(os.environ["ALARM_NAMES"]),
        state_table_name=os.environ["STATE_TABLE_NAME"],
    )
    now_us = time.time_ns() // 1_000
    return reconcile(
        event, settings, *aws_clients(), now=now_us / MICROS_PER_SECOND, now_us=now_us,
        notify=enqueue_slack_notification,
    )
