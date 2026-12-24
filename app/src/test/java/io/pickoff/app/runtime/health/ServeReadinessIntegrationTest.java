package io.pickoff.app.runtime.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import io.pickoff.app.PickoffApplication;
import io.pickoff.app.runtime.ReleaseSchemaVerifier;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@Tag("mysql")
@Testcontainers
@ActiveProfiles("contract")
@SpringBootTest(classes = PickoffApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ServeReadinessIntegrationTest {
    @Container static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");
    @Value("${local.server.port}") int app;
    @Value("${local.management.port}") int management;
    @MockitoSpyBean ReleaseSchemaVerifier verifier;
    @MockitoSpyBean StorageWriteProbe writeProbe;
    @Autowired ServiceInitializationHealthIndicator initialization;
    @Autowired ConfigurableApplicationContext context;
    final HttpClient http = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void isolatedWriter(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", mysql::getJdbcUrl);
        // 이 읽기 전용 계정은 앱이 503으로 응답한 뒤 만든다.
        registry.add("spring.datasource.username", () -> "serve_reader");
        registry.add("spring.datasource.password", () -> "test-reader");
    }

    int get(int port, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(3)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    void readiness(int status) throws Exception {
        assertThat(get(app, "/readyz")).isEqualTo(status);
        assertThat(get(management, "/actuator/health/readiness")).isEqualTo(status);
        assertThat(get(management, "/actuator/health/liveness")).isEqualTo(200);
    }

    private void writeProbeRefusedBeforeStorage() throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + management + "/actuator/write-ready"))
                .timeout(Duration.ofSeconds(3)).header("Authorization", "Bearer test-token").GET().build();
        var response = http.send(req, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).isEqualTo("{\"status\":\"DOWN\"}");
        verify(writeProbe, never()).verify(any());
    }

    long attempts() {
        return mockingDetails(verifier).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("verify")).count();
    }

    void remainsUnreadyAfterRecheck() throws Exception {
        long initial = attempts();
        // 두 번째 호출이 시작되면 그 앞의 검사는 끝난 상태다.
        await().atMost(Duration.ofSeconds(15)).until(() -> attempts() >= initial + 2);
        readiness(503);
    }

    @Test
    void sameProcessRecoversFromConnectionDenialFailedHistoryAndMissingSeed() throws Exception {
        remainsUnreadyAfterRecheck();
        writeProbeRefusedBeforeStorage();
        var admin = new DriverManagerDataSource(mysql.getJdbcUrl(), "root", mysql.getPassword());
        var sql = new JdbcTemplate(admin);
        Flyway.configure().dataSource(admin).load().migrate();
        sql.update("UPDATE flyway_schema_history SET version='pending' WHERE version='11'");
        sql.execute("CREATE USER 'serve_reader'@'%' IDENTIFIED BY 'test-reader'");
        sql.execute("GRANT SELECT ON `" + mysql.getDatabaseName() + "`.* TO 'serve_reader'@'%'");
        remainsUnreadyAfterRecheck();
        sql.update("UPDATE flyway_schema_history SET version='11', success=0 WHERE version='pending'");
        remainsUnreadyAfterRecheck();
        sql.update("UPDATE leagues SET enabled=0 WHERE src_league_id='3037'");
        sql.update("UPDATE flyway_schema_history SET success=1 WHERE version='11'");
        remainsUnreadyAfterRecheck();
        sql.update("UPDATE leagues SET enabled=1 WHERE src_league_id='3037'");
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> readiness(200));

        long completed = attempts();
        try (var observer = admin.getConnection(); var statement = observer.createStatement()) {
            String status = "SHOW GLOBAL STATUS LIKE 'Com_select'";
            long before;
            try (var row = statement.executeQuery(status)) {
                row.next();
                before = row.getLong("Value");
            }
            for (int i = 0; i < 8; i++) {
                readiness(200);
            }
            try (var row = statement.executeQuery(status)) {
                row.next();
                assertThat(row.getLong("Value")).isEqualTo(before);
            }
        }
        await().during(Duration.ofMillis(2200)).atMost(Duration.ofSeconds(5))
                .until(() -> attempts() == completed);
        initialization.onApplicationEvent(new ContextClosedEvent(context));
        readiness(503);
        writeProbeRefusedBeforeStorage();
    }
}
