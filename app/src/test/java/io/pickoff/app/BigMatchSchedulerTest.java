package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.pickoff.app.operations.repository.BigMatchScheduleQueue.*;
import io.pickoff.app.operations.scheduler.BigMatchScheduler;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.*;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.scheduler.SchedulerClient;
import software.amazon.awssdk.services.scheduler.model.ConflictException;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;

class BigMatchSchedulerTest {
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final Instant NOW = Instant.parse("2026-12-10T09:00:00Z");
    static final String ROLE = "arn:aws:iam::123456789012:role/test-scheduler";
    static final String TARGET = "arn:aws:lambda:ap-northeast-2:123456789012:function:test-switch";
    final ConcurrentHashMap<String,ObjectNode> schedules = new ConcurrentHashMap<>();
    final CopyOnWriteArrayList<String> methods = new CopyOnWriteArrayList<>();
    HttpServer server;
    SchedulerClient client;
    BigMatchScheduler sender;

    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/schedules/", request -> {
            String name = request.getRequestURI().getPath().substring("/schedules/".length());
            String method = request.getRequestMethod();
            methods.add(method);
            int status = 200;
            String body = "{}";
            if (method.equals("POST")) {
                var incoming = (ObjectNode) JSON.readTree(request.getRequestBody());
                if (schedules.putIfAbsent(name,incoming) != null) {
                    status = 409;
                    request.getResponseHeaders().set("x-amzn-errortype","ConflictException");
                }
            } else if (method.equals("GET")) {
                body = JSON.writeValueAsString(schedules.get(name));
            } else if (method.equals("DELETE") && schedules.remove(name) == null) {
                status = 404;
                request.getResponseHeaders().set("x-amzn-errortype","ResourceNotFoundException");
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            request.getResponseHeaders().set("Content-Type","application/json");
            request.sendResponseHeaders(status,bytes.length);
            try (var response = request.getResponseBody()) { response.write(bytes); }
        });
        server.start();
        client = SchedulerClient.builder().region(Region.AP_NORTHEAST_2)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "fixture")))
                .endpointOverride(URI.create("http://127.0.0.1:" + server.getAddress().getPort())).build();
        sender = new BigMatchScheduler(client,"group",ROLE,TARGET,Clock.fixed(NOW,ZoneOffset.UTC),JSON);
    }

    @AfterEach void stop() { client.close(); server.stop(0); }

    @Test void bothBoundariesCarryExactUtcRevisionAndRetryDoesNotDuplicate() {
        var start = task(Boundary.START, Operation.PUT);
        var end = task(Boundary.END, Operation.PUT);
        sender.deliver(start);
        sender.deliver(end);
        sender.deliver(start);
        assertEquals(java.util.List.of("POST","POST","POST","GET"), methods);
        assertEquals(2,schedules.size());
        for (var edge : java.util.List.of(start,end)) {
            var schedule = schedules.get(edge.name());
            assertEquals("group",schedule.path("GroupName").asString());
            assertEquals("DELETE",schedule.path("ActionAfterCompletion").asString());
            assertEquals("OFF",schedule.path("FlexibleTimeWindow").path("Mode").asString());
            var target = schedule.path("Target");
            assertEquals(ROLE,target.path("RoleArn").asString());
            assertEquals(TARGET,target.path("Arn").asString());
            var payload = JSON.readTree(target.path("Input").asString());
            assertEquals("big_match_boundary_v1",payload.path("type").asString());
            assertEquals("301",payload.path("fixture_id").asString());
            assertEquals(3,payload.path("revision").asInt());
            assertEquals(edge.boundary().name(),payload.path("boundary").asString());
            assertEquals(edge.start().toString(),payload.path("starts_at").asString());
            assertEquals(edge.end().toString(),payload.path("ends_at").asString());
        }
        assertEquals("at(2026-12-10T09:01:00)",schedules.get(start.name()).path("ScheduleExpression").asString());
        assertEquals("at(2026-12-10T11:01:00)",schedules.get(end.name()).path("ScheduleExpression").asString());
        schedules.get(end.name()).put("State","DISABLED");
        assertThrows(ConflictException.class, () -> sender.deliver(end));
        sender.deliver(task(Boundary.START,Operation.DELETE));
        sender.deliver(task(Boundary.START,Operation.DELETE));
        assertEquals(java.util.Set.of(end.name()),schedules.keySet());
    }

    private Task task(Boundary boundary, Operation operation) {
        return new Task(BigInteger.valueOf(301),3,boundary,operation,NOW.plusSeconds(1),NOW.plusSeconds(7200).plusNanos(1000),"claim");
    }

    @Test void passedStartIsRecoveredByReconcileAndOnlyFutureEndIsScheduled() {
        var start = new Task(BigInteger.ONE, 1, Boundary.START, Operation.PUT, NOW, NOW.plusSeconds(3600), "claim");
        var end = new Task(start.fixture(), start.revision(), Boundary.END, Operation.PUT, start.start(), start.end(), start.token());
        sender.deliver(start);
        sender.deliver(end);
        assertEquals(java.util.List.of("POST"), methods);
        assertEquals(java.util.Set.of(end.name()), schedules.keySet());
    }
}
