package io.pickoff.app.runtime.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.pickoff.app.PickoffApplication;
import io.pickoff.app.identity.repository.SessionRepository;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(classes = PickoffApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pickoff.serve.internal-probe-token=fixture-internal-probe-046")
@ActiveProfiles("contract")
@ExtendWith(OutputCaptureExtension.class)
class InternalProbeHttpTest {
    private static final String TOKEN = "fixture-internal-probe-046";
    private static final String WRONG = "fixture-wrong-internal-046";
    @Value("${local.server.port}") int app;
    @Value("${local.management.port}") int management;
    @MockitoBean WriteReadyService probe;
    @MockitoBean SessionRepository sessions;

    @Test
    void missingWrongAndAmbiguousCredentialsNeverCallTheProbe(CapturedOutput log) throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            for (var path : List.of("write-ready", "prometheus")) {
                for (var headers : List.of(List.<String>of(), List.of("Bearer " + WRONG), List.of("Basic " + TOKEN),
                        List.of("Bearer " + TOKEN, "Bearer " + WRONG))) {
                    var response = get(http, management, path, headers);
                    assertThat(response.statusCode()).isEqualTo(401);
                    assertThat(response.body()).doesNotContain(TOKEN, WRONG);
                }
                assertThat(get(http, app, path, List.of("Bearer " + TOKEN)).statusCode()).isEqualTo(403);
            }
        }
        verifyNoInteractions(probe, sessions);
        assertThat(log.getAll()).doesNotContain(TOKEN, WRONG);
    }

    @Test
    void authorizedGetReachesTheIntendedManagementEndpoint(CapturedOutput log) throws Exception {
        when(probe.check()).thenReturn(new WriteReadyService.Report(WriteReadyService.Status.UP),
                new WriteReadyService.Report(WriteReadyService.Status.DOWN));
        try (var http = HttpClient.newHttpClient()) {
            var headers = List.of("bearer " + TOKEN);
            var up = get(http, management, "write-ready", headers);
            assertThat(up.statusCode()).isEqualTo(200);
            assertThat(up.body()).isEqualTo("{\"status\":\"UP\"}");
            var down = get(http, management, "write-ready", headers);
            assertThat(down.statusCode()).isEqualTo(503);
            assertThat(down.body()).isEqualTo("{\"status\":\"DOWN\"}");
            var scrape = get(http, management, "prometheus", headers);
            assertThat(scrape.statusCode()).isEqualTo(200);
            assertThat(scrape.body()).contains("pickoff_worker_inflight{kind=\"feed\",site=\"onprem\"} 0",
                    "pickoff_statpal_requests_total{endpoint=\"schedule\",site=\"onprem\"} 0",
                    "pickoff_statpal_bytes_total{endpoint=\"schedule\",site=\"onprem\"} 0",
                    "pickoff_worker_inflight{kind=\"settlement\",site=\"onprem\"} 0",
                    "pickoff_settlement_open{site=\"onprem\"} NaN",
                    "pickoff_settlement_oldest_seconds{site=\"onprem\"} NaN").doesNotContain(TOKEN);
        }
        verify(probe, times(2)).check();
        verifyNoInteractions(sessions);
        assertThat(log.getAll()).doesNotContain(TOKEN);
    }

    private HttpResponse<String> get(HttpClient client, int port, String path, List<String> authorizations)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/" + path))
                .timeout(Duration.ofSeconds(5)).header("Cookie", "__Host-session=fixture-session");
        authorizations.forEach(value -> request.header("Authorization", value));
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }
}
