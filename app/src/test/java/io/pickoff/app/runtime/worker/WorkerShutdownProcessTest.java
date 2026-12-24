package io.pickoff.app.runtime.worker;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import io.pickoff.app.runtime.AppVersionLogField;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.json.JsonWriter;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;

class WorkerShutdownProcessTest {
    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void sigtermRefusesNewWorkAndWaitsForTheStartedTransaction(@TempDir Path directory) throws Exception {
        String version = "test-build-42";
        Path log = directory.resolve("serve.log");
        var command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("pickoff.test.classpath"), WorkerShutdownProcess.class.getName())
                .directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        command.environment().clear();
        command.environment().put("APP_VERSION", version);
        var child = command.start();
        try {
            awaitMarker(directory, "first-started", child, log);
            awaitMarker(directory, "port", child, log);
            var readiness = URI.create("http://127.0.0.1:" + Files.readString(directory.resolve("port")) + "/readyz");
            try (var client = HttpClient.newHttpClient()) {
                var request = HttpRequest.newBuilder(readiness).timeout(Duration.ofSeconds(5)).GET().build();
                assertEquals(200, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
            }

            var kill = new ProcessBuilder("kill", "-TERM", Long.toString(child.pid())).start();
            assertTrue(kill.waitFor(5, SECONDS));
            assertEquals(0, kill.exitValue());
            awaitMarker(directory, "second-submission", child, log);
            assertEquals("OUT_OF_SERVICE", Files.readString(directory.resolve("readiness-at-stop")));
            assertEquals("false", Files.readString(directory.resolve("second-submission")));
            assertTrue(child.isAlive());
            assertFalse(Files.exists(directory.resolve("first-committed")));

            Files.createFile(directory.resolve("release-first"));
            assertTrue(child.waitFor(20, SECONDS), () -> "진행 중인 건을 풀어도 종료되지 않음: " + log);
            assertEquals(143, child.exitValue());
            assertTrue(Files.exists(directory.resolve("first-committed")));
            assertFalse(Files.exists(directory.resolve("unexpected-next-candidate")));
            assertFalse(Files.exists(directory.resolve("unexpected-second-round")));
            assertVersionLog(log, version);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertTrue(child.waitFor(10, SECONDS));
            }
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {""})
    void structuredLogOmitsMissingOrEmptyAppVersion(@Nullable String version) {
        var environment = new MockEnvironment();
        if (version != null) environment.setProperty("APP_VERSION", version);
        var customizer = new AppVersionLogField(environment);
        var writer = JsonWriter.<Object>of(members -> {
            members.add("message", "sample");
            customizer.customize(members);
        });
        assertEquals("{\"message\":\"sample\"}", writer.writeToString(new Object()));
    }

    private static void assertVersionLog(Path log, String version) throws Exception {
        var json = JsonMapper.builder().build();
        try (var lines = Files.lines(log)) {
            var events = lines.filter(line -> line.startsWith("{")).map(json::readTree)
                    .filter(event -> event.has("logger_name")).toList();
            assertTrue(events.stream().anyMatch(event -> event.path("message").asString().contains("Started WorkerShutdownProcess")),
                    "실제 serve 기동 로그가 구조화 JSON이어야 합니다.");
            for (var event : events) {
                assertEquals(version, event.path("appVersion").asString());
            }
        }
    }

    private static void awaitMarker(Path directory, String name, Process child, Path log) throws Exception {
        long deadline = System.nanoTime() + SECONDS.toNanos(45);
        while (!Files.exists(directory.resolve(name)) && child.isAlive() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(Files.exists(directory.resolve(name)), () -> name + " 누락: " + readLog(log));
    }

    private static String readLog(Path log) {
        try {
            return Files.readString(log);
        } catch (java.io.IOException failure) {
            return failure.getMessage();
        }
    }
}
