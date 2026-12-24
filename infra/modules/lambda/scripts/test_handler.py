import copy
import itertools
import json
import sys
import unittest
from datetime import datetime, timezone
from pathlib import Path
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from src import handler as switch


T = 1_800_000_000
US = 1_000_000
NAMES = {kind: kind for kind in ("slow", "down", "slow_recovery", "down_recovery")}
SETTINGS = switch.Settings("weighted-rule", "onprem", "eks", "topic", NAMES, "switch-state")
TYPES = ("OK", "ALARM", "INSUFFICIENT_DATA")


def iso(seconds):
    return datetime.fromtimestamp(seconds, timezone.utc).isoformat()


def alarm(kind, status="OK", at=T - 60):
    return {"AlarmName": kind, "StateValue": status, "StateTransitionedTimestamp": iso(at),
            "Period": 60, "EvaluationPeriods": 10, "DatapointsToAlarm": 8, "ExtendedStatistic": "p95",
            "Namespace": "AWS/ApplicationELB", "MetricName": "TargetResponseTime", "Dimensions": [], "Threshold": 0.5}


def boundary(revision=1, edge="START", start=T, end=T + 3600, fixture="301"):
    return {"type": "big_match_boundary_v1", "fixture_id": fixture, "revision": revision, "boundary": edge,
            "starts_at": iso(start), "ends_at": iso(end)}


def manual(start, end):
    return {"type": "big_match", "starts_at": iso(start), "ends_at": iso(end)}


def sns(*transitions, topic="topic"):
    return {"Records": [{"Sns": {"TopicArn": topic, "Message": json.dumps({
        "AlarmName": kind, "NewStateValue": status, "StateChangeTime": iso(at),
    })}} for kind, status, at in transitions]}


class CloudWatch:
    def __init__(self):
        self.alarms = {kind: alarm(kind) for kind in NAMES}
        self.metrics = []
        self.calls = 0
        self.metric_calls = []

    def set(self, kind, status, at):
        self.alarms[kind] = alarm(kind, status, at)

    def describe_alarms(self, **request):
        assert set(request["AlarmNames"]) == set(NAMES)
        self.calls += 1
        return {"MetricAlarms": list(self.alarms.values())}

    def get_metric_statistics(self, **request):
        self.metric_calls.append(request)
        return {"Datapoints": self.metrics}

    def healthy_periods(self, now, count=8):
        self.metrics = [{"Timestamp": iso(now - 60 * i), "ExtendedStatistics": {"p95": 0.5}}
                        for i in range(1, count + 1)]


class DynamoDB:
    def __init__(self):
        self.items = {}
        self.get_fail = set()
        self.put_fail = False
        self.reads = []
        self.writes = []

    def publish(self, fixture, revision, start, end):
        item = self.items.setdefault("big-match-reservations", {"reservations": {"M": {}}})
        item["reservations"]["M"][fixture] = {"M": {
            "revision": {"N": str(revision)}, "starts_at_us": {"N": str(round(start * US))},
            "ends_at_us": {"N": str(round(end * US))},
        }}

    def get_item(self, **request):
        assert request["TableName"] == "switch-state"
        assert request["ConsistentRead"] is True
        key = request["Key"]["id"]["S"]
        self.reads.append(key)
        if key in self.get_fail:
            raise RuntimeError(f"read failure: {key}")
        return {"Item": copy.deepcopy(self.items[key])} if key in self.items else {}

    def put_item(self, **request):
        assert request["TableName"] == "switch-state"
        if self.put_fail:
            raise RuntimeError("routing write failure")
        item = request["Item"]
        assert item["id"]["S"] == "routing"
        self.items["routing"] = copy.deepcopy(item)
        self.writes.append(copy.deepcopy(item))

    def route_state(self):
        item = self.items.get("routing")
        return json.loads(item["state"]["S"]) if item else copy.deepcopy(switch.INITIAL_STATE)


class ELB:
    def __init__(self, weight):
        self.groups = [{"TargetGroupArn": "onprem", "Weight": weight}, {"TargetGroupArn": "eks", "Weight": 100 - weight}]
        self.rule_count = 1
        self.action = "forward"
        self.fail = False
        self.changes = []

    @property
    def onprem(self):
        return self.groups[0]["Weight"]

    def describe_rules(self, **request):
        assert request["RuleArns"] == ["weighted-rule"]
        return {"Rules": [{"Actions": [{
            "Type": self.action, "ForwardConfig": {"TargetGroups": copy.deepcopy(self.groups)}
        }]}] * self.rule_count}

    def modify_rule(self, **request):
        assert request["RuleArn"] == "weighted-rule"
        if self.fail:
            raise RuntimeError("ELB write failure")
        self.groups = copy.deepcopy(request["Actions"][0]["ForwardConfig"]["TargetGroups"])
        assert sum(group["Weight"] for group in self.groups) == 100
        self.changes.append(self.onprem)


class Scenario(unittest.TestCase):
    def setUp(self):
        self.cw = CloudWatch()
        self.ddb = DynamoDB()
        self.elb = ELB(70)

    def tick(self, now=T, event=None, expected=None, notify=None):
        result = switch.reconcile({"type": "reconcile"} if event is None else event, SETTINGS, self.cw, self.elb, self.ddb,
                                  now=now, now_us=round(now * US), notify=notify)
        if expected is not None:
            self.assertEqual({"onprem": expected, "eks": 100 - expected}, result)
            self.assertEqual(expected, self.elb.onprem)
        return result

    def ignored(self, event, now=T):
        snapshot = copy.deepcopy(self.ddb.items)
        calls = (len(self.ddb.writes), len(self.elb.changes), self.cw.calls)
        self.assertIn("ignored", self.tick(now, event))
        self.assertEqual(snapshot, self.ddb.items)
        self.assertEqual(calls, (len(self.ddb.writes), len(self.elb.changes), self.cw.calls))


class WeightDecisionMatrix(Scenario):
    def test_every_weight_alarm_reservation_and_pending_slow_combination(self):
        # 각 입력 축은 현재 ALB 가중치, Down/Slow 경보, 예약 활성, 미복귀 Slow 상태다.
        for old, down, slow, active, latched in itertools.product((70, 30, 20, 0), TYPES, TYPES, (False, True), (False, True)):
            with self.subTest(old=old, down=down, slow=slow, active=active, latched=latched):
                self.setUp()
                self.elb = ELB(old)
                self.cw.set("down", down, T - 60)
                self.cw.set("slow", slow, T - 120)
                if latched:
                    previous = copy.deepcopy(switch.INITIAL_STATE)
                    previous["slow_recovery_from"] = T - 180
                    self.ddb.items["routing"] = {"state": {"S": json.dumps(previous)}}
                if active:
                    self.ddb.publish("301", 2, T, T + 3600)
                expected = {True: 0, False: 30}[active] if (slow == "ALARM" or latched) else (20 if active else 70)
                expected = {"ALARM": 0, "INSUFFICIENT_DATA": old, "OK": expected}[down]
                self.tick(expected=expected)
                if down == "ALARM":
                    self.assertEqual(T - 60, self.ddb.route_state()["down_since"])
                self.assertEqual([expected] if expected != old else [], self.elb.changes)
                self.tick(T + 1, expected=expected)
                self.assertEqual([expected] if expected != old else [], self.elb.changes)


class ReservationTransitions(Scenario):
    def test_five_minute_window_reconciles_at_exact_microsecond_boundaries(self):
        self.ddb.publish("301", 1, T + 0.000001, T + 300.000001)
        for offset, expected in ((0, 70), (0.000001, 20), (300, 20), (300.000001, 70)):
            with self.subTest(offset=offset):
                self.tick(T + offset, expected=expected)
        self.assertEqual(T + 300.000001, self.ddb.route_state()["last_match_end"])
        self.assertEqual([20, 70], self.elb.changes)

    def test_old_events_are_fenced_before_the_new_schedule_arrives(self):
        self.ddb.publish("301", 2, T + 1800, T + 5400)
        for event, time in ((boundary(), T), (boundary(edge="END"), T + 3600),
                            (boundary(3), T), (boundary(fixture="302"), T),
                            (boundary(2, start=T + 1799, end=T + 5400), T + 1800)):
            with self.subTest(event=event):
                self.ignored(event, time)
        self.tick(T + 1800, expected=20)
        self.tick(T + 5400, expected=70)

    def test_five_minute_scheduler_boundaries_handle_early_duplicate_and_late_events(self):
        end = T + 300
        self.ddb.publish("301", 1, T, end)
        start_event = boundary(end=end)
        end_event = boundary(edge="END", end=end)
        self.ignored(start_event, T - 0.000001)
        self.ignored(end_event, end - 0.000001)
        self.tick(event=start_event, expected=20)
        self.tick(event=start_event, expected=20)
        self.tick(end, end_event, expected=70)
        self.tick(end, end_event, expected=70)
        self.ignored(start_event, end + 20)
        self.assertEqual([20, 70], self.elb.changes)
        self.assertEqual(2, len(self.ddb.writes))

    def test_scheduler_rejects_app_window_one_microsecond_short_of_five_minutes(self):
        for edge in ("START", "END"):
            with self.subTest(edge=edge):
                with self.assertRaisesRegex(ValueError, "Invalid app reservation window"):
                    self.tick(event=boundary(edge=edge, end=T + 299.999999))
        self.assertEqual(([], [], []), (self.ddb.reads, self.ddb.writes, self.elb.changes))

    def test_registry_rejects_app_window_one_microsecond_short_of_five_minutes(self):
        self.ddb.publish("301", 1, T, T + 3600)
        self.ddb.publish("302", 1, T, T + 299.999999)

        with self.assertRaisesRegex(ValueError, "Invalid app reservation window"):
            self.tick()

        self.assertEqual(["big-match-reservations"], self.ddb.reads)
        self.assertEqual(([], []), (self.ddb.writes, self.elb.changes))

    def test_end_only_then_late_start_does_not_fabricate_activation(self):
        self.ddb.publish("301", 1, T, T + 3600)
        self.tick(T + 3600, boundary(edge="END"), expected=70)
        self.ignored(boundary(), T + 3601)
        self.assertEqual(0, self.ddb.route_state()["last_match_end"])
        self.assertEqual([], self.ddb.writes)

    def test_overlap_of_short_and_long_app_windows_with_a_manual_window(self):
        short_end = T + 300
        long_start = T + 240
        long_end = long_start + 3600
        self.ddb.publish("301", 1, T, short_end)
        self.ddb.publish("302", 1, long_start, long_end)
        self.tick(T - 120, manual(T - 120, T + 60), expected=20)
        self.tick(T + 60, expected=20)
        self.tick(short_end, boundary(edge="END", end=short_end), expected=20)
        self.tick(long_end, expected=70)
        self.assertEqual([20, 70], self.elb.changes)
        self.assertEqual(long_end, self.ddb.route_state()["last_match_end"])

    def test_late_publication_of_replacement_ends_previously_active_window(self):
        self.ddb.publish("301", 1, T, T + 3600)
        self.tick(expected=20)
        self.ddb.publish("301", 2, T + 7200, T + 10800)
        self.ignored(boundary(), T + 60)
        self.tick(T + 62, expected=70)
        self.assertEqual(T + 62, self.ddb.route_state()["last_match_end"])
        self.tick(T + 7200, expected=20)

    def test_manual_duplicate_future_and_expired_reservations(self):
        request = manual(T + 10, T + 3600)
        self.tick(event=request, expected=70)
        self.tick(event=request, expected=70)
        self.assertEqual(1, len(self.ddb.route_state()["reservations"]))
        self.tick(T + 10, expected=20)
        self.tick(T + 3600, expected=70)
        self.assertEqual([], self.ddb.route_state()["reservations"])


class AlarmTransitions(Scenario):
    def test_slow_waits_for_fresh_p95_periods(self):
        self.cw.set("slow", "ALARM", T)
        self.tick(event=sns(("slow", "ALARM", T)), expected=30)
        self.cw.set("slow", "OK", T + 60)
        self.cw.set("slow_recovery", "ALARM", T + 60)
        self.tick(T + 120, expected=30)
        self.assertFalse(self.cw.metric_calls)
        self.cw.healthy_periods(T + 600, count=7)
        self.cw.metrics.extend([self.cw.metrics[0],
                                {"Timestamp": iso(T + 600), "ExtendedStatistics": {"p95": 0.1}},
                                {"Timestamp": iso(T + 120), "ExtendedStatistics": {"p95": 0.9}},
                                {"Timestamp": iso(T + 60), "ExtendedStatistics": {}}])
        self.tick(T + 600, expected=30)
        self.cw.healthy_periods(T + 600)
        self.tick(T + 600, expected=70)
        self.assertIsNone(self.ddb.route_state()["slow_recovery_from"])
        self.tick(T + 601, sns(("slow", "ALARM", T)), expected=70)

    def test_five_minute_match_with_unrecovered_slow_reopens_at_slow_weight_after_end(self):
        end = T + 300
        self.ddb.publish("301", 1, T, end)
        self.tick(expected=20)
        self.cw.set("slow", "ALARM", T + 60)
        self.tick(T + 60, expected=0)
        self.cw.set("slow", "OK", T + 120)
        self.tick(T + 180, expected=0)
        self.tick(end, expected=30)
        self.assertEqual(end, self.ddb.route_state()["slow_recovery_from"])
        recovery_at = end + 600
        self.cw.set("slow_recovery", "ALARM", recovery_at)
        self.cw.healthy_periods(recovery_at)
        self.tick(recovery_at, expected=70)
        self.assertEqual([20, 0, 30, 70], self.elb.changes)

    def test_match_slow_recovers_to_big_match_weight_before_end(self):
        end = T + 3600
        for source in ("app", "manual"):
            with self.subTest(source=source):
                self.setUp()
                if source == "app":
                    self.ddb.publish("301", 1, T, end)
                    start_event = boundary(start=T, end=end)
                    end_event = boundary(edge="END", start=T, end=end)
                else:
                    start_event = manual(T, end)
                    end_event = {"type": "reconcile"}

                self.tick(T - 60, expected=70)
                self.tick(T, start_event, expected=20)

                slow_at = T + 60
                self.cw.set("slow", "ALARM", slow_at)
                self.tick(slow_at, sns(("slow", "ALARM", slow_at)), expected=0)
                self.cw.set("slow", "OK", T + 120)
                self.tick(T + 120, expected=0)

                recovery_at = T + 660
                self.cw.set("slow_recovery", "ALARM", recovery_at)
                self.cw.healthy_periods(recovery_at, count=7)
                self.tick(recovery_at, expected=0)
                self.cw.healthy_periods(recovery_at)
                self.tick(recovery_at, sns(("slow_recovery", "ALARM", recovery_at)), expected=20)
                self.assertIsNone(self.ddb.route_state()["slow_recovery_from"])

                self.tick(end, end_event, expected=70)
                self.assertEqual([20, 0, 20, 70], self.elb.changes)

    def test_down_needs_recovery_and_may_recover_while_match_is_active(self):
        self.ddb.publish("301", 1, T, T + 3600)
        self.tick(expected=20)
        self.cw.set("down", "ALARM", T + 60)
        self.tick(T + 60, sns(("down", "ALARM", T + 60)), expected=0)
        self.cw.set("down", "INSUFFICIENT_DATA", T + 90)
        self.tick(T + 90, expected=0)
        self.cw.set("down", "OK", T + 120)
        self.tick(T + 120, expected=0)
        self.cw.set("down_recovery", "ALARM", T + 180)
        self.tick(T + 180, expected=20)
        self.assertIsNone(self.ddb.route_state()["down_since"])
        self.tick(T + 181, sns(("down", "ALARM", T + 61)), expected=20)

    def test_down_covering_end_drops_completed_slow_and_respects_late_evidence(self):
        self.ddb.publish("301", 1, T, T + 3600)
        self.tick(expected=20)
        self.cw.set("slow", "ALARM", T + 20)
        self.tick(T + 20, expected=0)
        self.cw.set("down", "ALARM", T + 40)
        self.tick(T + 40, sns(("down", "ALARM", T + 40)), expected=0)
        self.cw.set("slow", "OK", T + 120)
        self.cw.set("down", "OK", T + 3601)
        self.tick(T + 3601, expected=0)
        self.cw.set("down_recovery", "ALARM", T + 3660)
        self.tick(T + 3660, expected=70)
        self.tick(T + 3661, sns(("down", "ALARM", T + 30), ("slow", "ALARM", T + 50)), expected=70)
        self.assertEqual(T + 30, self.ddb.route_state()["last_down_recovery"]["started_at"])
        self.assertEqual(T + 3600, self.ddb.route_state()["last_down_recovery"]["match_end"])

    def test_down_refires_at_the_recovery_timestamp(self):
        self.cw.set("down", "ALARM", T)
        self.tick(expected=0)
        self.cw.set("down_recovery", "ALARM", T + 60)
        self.cw.set("down", "ALARM", T + 60)
        self.tick(T + 60, expected=0)
        self.assertEqual(T + 60, self.ddb.route_state()["down_since"])
        self.cw.set("down", "OK", T + 120)
        self.tick(T + 120, expected=0)
        self.cw.set("down_recovery", "ALARM", T + 180)
        self.tick(T + 180, expected=70)

    def test_recovery_preserves_independent_slow_and_drops_evidence_inside_down(self):
        state = copy.deepcopy(switch.INITIAL_STATE)
        switch.store_slow_times(state, [T - 120, T + 30])
        switch.record_down_recovery(state, {"started_at": T, "recovered_at": T + 120, "match_end": None})
        self.assertEqual([T - 120, T - 120], state["slow_alarm_times"])
        switch.store_slow_times(state, [T - 120, T + 30])
        switch.record_down_recovery(state, {"started_at": T - 180, "recovered_at": T + 120, "match_end": None})
        self.assertEqual([T + 30, T + 30], state["slow_alarm_times"])
        switch.record_down_recovery(state, {"started_at": None, "recovered_at": T + 180})
        self.assertEqual([T + 30, T + 30], state["slow_alarm_times"])

    def test_unconfirmed_legacy_history_does_not_invent_a_recovery(self):
        old = copy.deepcopy(switch.INITIAL_STATE)
        del old["last_down_recovery"]
        self.ddb.items["routing"] = {"state": {"S": json.dumps(old)}}
        self.tick(event=sns(("down", "OK", T - 180), ("slow_recovery", "ALARM", T)), expected=70)
        self.assertNotIn("last_down_recovery", self.ddb.route_state())

    def test_legacy_state_recovers_down_history(self):
        old = copy.deepcopy(switch.INITIAL_STATE)
        del old["last_down_recovery"]
        old["last_down_alarm"] = T - 180
        self.ddb.items["routing"] = {"state": {"S": json.dumps(old)}}
        self.cw.set("down", "OK", T - 120)
        self.cw.set("down_recovery", "ALARM", T - 60)
        self.tick(event=sns(("down", "ALARM", T - 240)), expected=70)
        self.assertEqual(T - 180, self.ddb.route_state()["last_down_recovery"]["started_at"])


class FailureAndIngress(Scenario):
    def test_malformed_events_and_unexpected_sns(self):
        for event in ({}, manual(T + 1, T), boundary(revision=True), boundary(revision=0),
                      boundary(revision=2**63), boundary(edge="other"), boundary(fixture="0"),
                      boundary(fixture=str(2**64)),
                      {**boundary(), "starts_at": "2026-12-12T12:00:00"},
                      sns(("slow", "ALARM", T), topic="other"), sns(("unknown", "OK", T))):
            with self.subTest(event=event):
                with self.assertRaises((ValueError, KeyError)):
                    self.tick(event=event)
                self.assertEqual(([], [], []), (self.ddb.reads, self.ddb.writes, self.elb.changes))

    def test_reservation_read_failure_holds_recovery_and_current_down_protects(self):
        self.elb = ELB(20)
        self.ddb.get_fail.add("big-match-reservations")
        with self.assertRaises(RuntimeError):
            self.tick(event=boundary())
        self.assertEqual(0, self.cw.calls)
        with self.assertRaises(RuntimeError):
            self.tick()
        self.assertEqual(([], []), (self.elb.changes, self.ddb.writes))
        self.cw.set("down", "ALARM", T)
        with self.assertRaises(RuntimeError):
            self.tick()
        self.assertEqual([0], self.elb.changes)
        self.assertEqual(T, self.ddb.route_state()["down_since"])
        with self.assertRaises(RuntimeError):
            self.tick(T + 1)
        self.assertEqual(1, len(self.ddb.writes))
        self.assertEqual([0], self.elb.changes)
        self.ddb.get_fail.clear()
        self.cw.set("down", "OK", T + 60)
        self.tick(T + 60, expected=0)
        self.cw.set("down_recovery", "ALARM", T + 120)
        self.tick(T + 120, expected=70)

    def test_corrupt_registry_is_not_read_as_empty(self):
        self.elb = ELB(20)
        self.ddb.items["big-match-reservations"] = {"reservations": {"S": "invalid map"}}
        with self.assertRaises(KeyError):
            self.tick()
        self.assertEqual([], self.elb.changes)

    def test_invalid_alb_rule_does_not_save_state_or_update_weights(self):
        self.ddb.publish("301", 1, T, T + 3600)
        for count, action, eks in ((0, "forward", "eks"), (2, "forward", "eks"),
                                  (1, "redirect", "eks"), (1, "forward", "unexpected")):
            with self.subTest(rule_count=count, action=action, eks=eks):
                self.elb.rule_count, self.elb.action = count, action
                self.elb.groups[1]["TargetGroupArn"] = eks
                with self.assertRaises(ValueError):
                    self.tick()
                self.assertEqual(([], []), (self.ddb.writes, self.elb.changes))

    def test_routing_write_failure_leaves_alb_and_retry_is_idempotent(self):
        self.ddb.publish("301", 1, T, T + 3600)
        self.ddb.put_fail = True
        with self.assertRaises(RuntimeError):
            self.tick()
        self.assertEqual([], self.elb.changes)
        self.ddb.put_fail = False
        self.elb.fail = True
        with self.assertRaises(RuntimeError):
            self.tick()
        self.assertEqual(1, len(self.ddb.writes))
        self.elb.fail = False
        self.tick(expected=20)
        self.tick(expected=20)
        self.assertEqual(1, len(self.ddb.writes))
        self.assertEqual([20], self.elb.changes)

    def test_timestamp_formats_and_naive_rejection(self):
        instant = datetime.fromtimestamp(T, timezone.utc)
        self.assertEqual(T, switch.timestamp(instant))
        self.assertEqual(T, switch.timestamp("2027-1-15T08:00:00.000000+0000"))
        self.assertEqual(T, switch.alarm_transition({"StateUpdatedTimestamp": instant}))
        with self.assertRaisesRegex(ValueError, "time zone"):
            switch.timestamp(instant.replace(tzinfo=None))
        self.assertEqual({"onprem": 70, "eks": 30},
                         switch.reconcile({"type": "reconcile"}, SETTINGS, self.cw, self.elb, self.ddb, now=T))

    def test_client_initialization_reuses_sdk_clients(self):
        from types import SimpleNamespace

        clients = []
        def client(name):
            clients.append(name)
            return name
        switch.aws_clients.cache_clear()
        self.addCleanup(switch.aws_clients.cache_clear)
        with patch.dict(sys.modules, {"boto3": SimpleNamespace(client=client)}):
            self.assertEqual(("cloudwatch", "elbv2", "dynamodb"), switch.aws_clients())
            self.assertEqual(("cloudwatch", "elbv2", "dynamodb"), switch.aws_clients())
        self.assertEqual(["cloudwatch", "elbv2", "dynamodb"], clients)

    def test_deployed_entrypoint_uses_existing_table(self):
        settings = {"LISTENER_RULE_ARN": "weighted-rule", "ONPREM_TARGET_GROUP_ARN": "onprem",
                    "EKS_TARGET_GROUP_ARN": "eks", "TOPIC_ARN": "topic", "ALARM_NAMES": json.dumps(NAMES),
                    "STATE_TABLE_NAME": "switch-state", "SLACK_NOTIFIER_ARN": "slack-notifier"}
        self.ddb.publish("301", 1, T, T + 3600)
        client = Mock()
        client.invoke.return_value = {"StatusCode": 202}
        with (
            patch.dict(switch.os.environ, settings),
            patch.object(switch, "aws_clients", return_value=(self.cw, self.elb, self.ddb)),
            patch.object(switch, "notification_client", return_value=client),
            patch.object(switch.time, "time_ns", return_value=T * 1_000_000_000),
        ):
            self.assertEqual({"onprem": 20, "eks": 80}, switch.handler(boundary(), None))
        self.assertEqual(["big-match-reservations", "routing"], self.ddb.reads)
        client.invoke.assert_called_once()
        request = client.invoke.call_args.kwargs
        self.assertEqual("slack-notifier", request["FunctionName"])
        self.assertEqual("Event", request["InvocationType"])
        self.assertEqual({
            "before": {"onprem": 70, "eks": 30}, "after": {"onprem": 20, "eks": 80},
        }, json.loads(request["Payload"]))


class WeightNotifications(Scenario):
    def test_notifies_after_weight_changes_and_skips_unchanged_weights(self):
        deliveries = []

        def notify(event):
            deliveries.append((self.elb.onprem, event))

        end = T + 300
        self.ddb.publish("301", 1, T, end)
        self.tick(expected=20, notify=notify)
        self.tick(T + 60, expected=20, notify=notify)
        self.tick(end, expected=70, notify=notify)
        self.assertEqual([20, 70], self.elb.changes)
        self.assertEqual([
            (20, {"before": {"onprem": 70, "eks": 30}, "after": {"onprem": 20, "eks": 80}}),
            (70, {"before": {"onprem": 20, "eks": 80}, "after": {"onprem": 70, "eks": 30}}),
        ], deliveries)

    def test_no_notification_after_failed_alb_write(self):
        self.ddb.publish("301", 1, T, T + 3600)
        self.elb.fail = True
        notify = Mock()

        with self.assertRaisesRegex(RuntimeError, "ELB write failure"):
            self.tick(notify=notify)
        notify.assert_not_called()

    def test_enqueue_failure_is_logged_and_applied_weights_are_kept(self):
        self.ddb.publish("301", 1, T, T + 3600)
        notify = Mock(side_effect=RuntimeError("upstream detail"))

        with self.assertLogs(switch.LOGGER, level="ERROR") as logs:
            self.tick(expected=20, notify=notify)
        self.assertIn("Failed to enqueue Slack weight change notification for 70:30 -> 20:80 (RuntimeError)",
                      logs.output[0])
        self.assertNotIn("upstream detail", logs.output[0])
        self.tick(T + 60, expected=20, notify=notify)
        self.assertEqual([20], self.elb.changes)
        notify.assert_called_once()

    def test_notifies_when_eks_only_protection_changes_weights(self):
        self.ddb.get_fail.add("big-match-reservations")
        self.cw.set("down", "ALARM", T)
        notify = Mock()

        with self.assertRaisesRegex(RuntimeError, "read failure: big-match-reservations"):
            self.tick(notify=notify)
        self.assertEqual([0], self.elb.changes)
        notify.assert_called_once_with({
            "before": {"onprem": 70, "eks": 30}, "after": {"onprem": 0, "eks": 100},
        })

    def test_rejects_unaccepted_async_invocation(self):
        client = Mock()
        client.invoke.return_value = {"StatusCode": 200}
        with (
            patch.dict(switch.os.environ, {"SLACK_NOTIFIER_ARN": "slack-notifier"}),
            patch.object(switch, "notification_client", return_value=client),
            self.assertRaisesRegex(RuntimeError, "Slack notification enqueue was not accepted"),
        ):
            switch.enqueue_slack_notification({})


if __name__ == "__main__":
    unittest.main()
