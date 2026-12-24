package io.pickoff.app.operations.scheduler;

import io.pickoff.app.operations.repository.BigMatchScheduleQueue.Boundary;
import io.pickoff.app.operations.repository.BigMatchScheduleQueue.Operation;
import io.pickoff.app.operations.repository.BigMatchScheduleQueue.Task;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import software.amazon.awssdk.services.scheduler.SchedulerClient;
import software.amazon.awssdk.services.scheduler.model.*;
import tools.jackson.databind.json.JsonMapper;

/** 한 예약 개정의 두 경계는 서로 다른 이름을 사용한다. SDK 호출은 DB 거래 밖에서 한다. */
public class BigMatchScheduler {
    private static final DateTimeFormatter AT = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);
    private final SchedulerClient client;
    private final String group;
    private final String role;
    private final String function;
    private final Clock clock;
    private final JsonMapper json;

    public BigMatchScheduler(SchedulerClient client, String group, String role, String function, Clock clock, JsonMapper json) {
        if (group.isBlank() || role.isBlank() || function.isBlank()) {
            throw new IllegalArgumentException("EKS 빅매치 전송에는 일정 그룹, Scheduler 실행 역할, 대상 Lambda ARN이 필요합니다");
        }
        this.client = client;
        this.group = group;
        this.role = role;
        this.function = function;
        this.clock = clock;
        this.json = json;
    }

    public void deliver(Task task) {
        if (task.operation() == Operation.DELETE) {
            try {
                client.deleteSchedule(b -> b.groupName(group).name(task.name()));
            } catch (ResourceNotFoundException alreadyAbsent) {
                // 완료 후 자동 삭제한 일정도 목표 상태에 도달했다.
            }
            return;
        }
        Instant boundary = task.boundary() == Boundary.START ? task.start() : task.end();
        // 이미 지난 경계는 Lambda의 1분 재평가가 처리한다.
        if (!boundary.isAfter(clock.instant())) return;
        Instant minute = boundary.truncatedTo(ChronoUnit.MINUTES);
        if (minute.isBefore(boundary)) minute = minute.plus(1, ChronoUnit.MINUTES);
        var payload = json.createObjectNode().put("type", "big_match_boundary_v1")
                .put("fixture_id", task.fixture().toString()).put("revision", task.revision())
                .put("boundary", task.boundary().name()).put("starts_at", task.start().toString()).put("ends_at", task.end().toString());
        String input = json.writeValueAsString(payload);
        var request = CreateScheduleRequest.builder().name(task.name()).groupName(group)
                .scheduleExpression("at(" + AT.format(minute) + ")").scheduleExpressionTimezone("UTC")
                .state(ScheduleState.ENABLED).actionAfterCompletion(ActionAfterCompletion.DELETE)
                .flexibleTimeWindow(w -> w.mode(FlexibleTimeWindowMode.OFF))
                .target(t -> t.arn(function).roleArn(role).input(input)).build();
        try {
            client.createSchedule(request);
        } catch (ConflictException duplicate) {
            var existing = client.getSchedule(b -> b.name(task.name()).groupName(group));
            // 이전 성공 응답 유실도 복구한다.
            if (existing.state() != ScheduleState.ENABLED || existing.actionAfterCompletion() != ActionAfterCompletion.DELETE
                    || !"UTC".equals(existing.scheduleExpressionTimezone()) || existing.flexibleTimeWindow() == null
                    || existing.flexibleTimeWindow().mode() != FlexibleTimeWindowMode.OFF || existing.target() == null
                    || !function.equals(existing.target().arn()) || !role.equals(existing.target().roleArn())
                    || !input.equals(existing.target().input()) || !validExistingTime(existing.scheduleExpression(), boundary, minute)) {
                throw duplicate;
            }
        }
    }

    private static boolean validExistingTime(String expression, Instant boundary, Instant requestedMinute) {
        if (expression == null || !expression.startsWith("at(") || !expression.endsWith(")")) return false;
        try {
            Instant scheduled = Instant.from(AT.parse(expression.substring(3, expression.length() - 1)));
            return !scheduled.isBefore(boundary) && !scheduled.isAfter(requestedMinute);
        } catch (java.time.DateTimeException invalid) {
            return false;
        }
    }
}
