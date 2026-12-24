package io.pickoff.app.runtime.health;

import static io.pickoff.app.common.db.DatabaseRole.Kind.WORKER;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

import io.pickoff.app.PickoffApplication;
import io.pickoff.app.common.db.DatabaseBusyException;
import io.pickoff.app.common.db.DatabaseRole;
import io.pickoff.app.feed.FeedJob;
import io.pickoff.app.feed.FeedScope;
import io.pickoff.app.feed.service.FeedService;
import io.pickoff.app.prediction.service.SettlementService;
import io.pickoff.app.runtime.database.SettlementBacklogRepository;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@Tag("mysql")
@Testcontainers
@SpringBootTest(classes = {PickoffApplication.class, WorkerMetricsIntegrationTest.Config.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.config.additional-location=classpath:/application-contract.properties")
class WorkerMetricsIntegrationTest {
    @Container static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");
    @Container static final ProbeValkey valkey = new ProbeValkey();
    private static final Instant BOUNDARY = Instant.parse("2030-01-01T12:05:00Z");
    private static final AtomicReference<Instant> now = new AtomicReference<>(BOUNDARY.minusSeconds(15));
    private static final String OPEN = "pickoff_settlement_open{site=\"onprem\"}";
    private static final String OLDEST = "pickoff_settlement_oldest_seconds{site=\"onprem\"}";
    private static final String FEED = "pickoff_worker_inflight{kind=\"feed\",site=\"onprem\"}";
    private static final String SETTLEMENT = "pickoff_worker_inflight{kind=\"settlement\",site=\"onprem\"}";
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired WorkerConnection budget;
    @MockitoBean FeedService feed;
    @MockitoBean SettlementService settlements;
    @MockitoSpyBean SettlementBacklogRepository backlog;
    @Value("${local.server.port}") int app;
    @Value("${local.management.port}") int management;

    @DynamicPropertySource
    static void stores(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", mysql::getJdbcUrl);
        registry.add("spring.datasource.username", mysql::getUsername);
        registry.add("spring.datasource.password", mysql::getPassword);
        long writerTime = Instant.parse("2030-01-01T12:02:00Z").getEpochSecond();
        registry.add("spring.datasource.hikari.connection-init-sql",
                () -> "SET SESSION innodb_lock_wait_timeout=1, timestamp=" + writerTime);
        valkey.configureClient(registry);
    }

    @BeforeAll
    static void installSchema() {
        Flyway.configure().dataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword()).load().migrate();
    }

    @Test
    void exposesRunningWorkersAndOneWriterSamplePerMinuteAcrossSaturationAndRecovery() throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            awaitSample(http, 0, 0);
            new ResourceDatabasePopulator(new ClassPathResource("migration/manual-market.sql"),
                    new ClassPathResource("worker/settlement-backlog.sql")).execute(dataSource);
            checkRunningWorkers(http);
            // 동시에 들어온 스크레이프도 방금 얻은 한 쌍을 읽는다.
            var requests = IntStream.range(0, 8).mapToObj(i ->
                    http.sendAsync(managementRequest("prometheus"), HttpResponse.BodyHandlers.ofString())).toList();
            for (var request : requests) assertSample(request.join(), 3, 90);
            verify(backlog, times(2)).read();

            assertThat(get(http, managementRequest("write-ready")).statusCode()).isEqualTo(200);
            jdbc.update("UPDATE app_write_probe SET checked_at_utc='2000-01-01' WHERE site='onprem'");
            try (var one = budget.borrow(); var two = budget.borrow(); var three = budget.borrow()) {
                now.set(BOUNDARY.plusSeconds(65));
                awaitSample(http, Double.NaN, Double.NaN);
                assertThat(get(http, HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app + "/readyz"))
                        .timeout(Duration.ofSeconds(3)).build()).statusCode()).isEqualTo(200);
                await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> {
                    assertThat(get(http, managementRequest("write-ready")).statusCode()).isEqualTo(200);
                    assertThat(jdbc.queryForObject("""
                            SELECT COUNT(*) FROM app_write_probe WHERE site='onprem' AND checked_at_utc>'2000-01-01'
                            """, Integer.class)).isOne();
                });
            }
            assertSample(get(http, managementRequest("prometheus")), Double.NaN, Double.NaN);
            now.set(BOUNDARY.plusSeconds(125));
            awaitSample(http, 3, 90);
            assertThat(jdbc.update("""
                    UPDATE predictions SET status='VOID', settled_points=stake_points, settled_at_utc=UTC_TIMESTAMP(6)
                     WHERE fixture_id=301 AND round_no IN (2,3) AND status='OPEN'
                    """)).isEqualTo(3);
            now.set(BOUNDARY.plusSeconds(185));
            awaitSample(http, 0, 0);
            verify(backlog, times(5)).read();
            checkBlockedQuery(http);
        }
    }

    private void checkBlockedQuery(HttpClient http) throws Exception {
        long killsBefore = serverQueryKills();
        try (var locker = dataSource.getConnection(); var lock = locker.createStatement()) {
            lock.execute("LOCK TABLES predictions WRITE");
            try {
                now.set(BOUNDARY.plusSeconds(245));
                awaitSample(http, Double.NaN, Double.NaN);
            } finally {
                lock.execute("UNLOCK TABLES");
            }
        }
        now.set(BOUNDARY.plusSeconds(300));
        verify(feed, timeout(6000)).findDue(BOUNDARY.plusSeconds(300));
        now.set(BOUNDARY.plusSeconds(305));
        awaitSample(http, 0, 0);
        assertThat(serverQueryKills()).as("DB가 받은 별도 KILL 명령").isEqualTo(killsBefore);
    }

    private long serverQueryKills() {
        return jdbc.queryForObject("SHOW GLOBAL STATUS LIKE 'Com_kill'", (row, index) -> row.getLong("Value"));
    }

    private void checkRunningWorkers(HttpClient http) throws Exception {
        var entered = new CountDownLatch(3);
        var busy = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new FeedJob(new FeedScope.Lineups("first"), BOUNDARY, List.of());
        var second = new FeedJob(new FeedScope.Lineups("second"), BOUNDARY, List.of());
        when(feed.findDue(BOUNDARY)).thenReturn(List.of(first, second));
        when(feed.collectDue(any())).thenAnswer(call -> {
            entered.countDown();
            assertThat(release.await(15, SECONDS)).isTrue();
            if (first.equals(call.getArgument(0))) throw new IllegalStateException("시험용 수집 실패");
            return FeedService.Outcome.APPLIED;
        });
        when(settlements.findCandidates(null, null, 100)).thenAnswer(call -> {
            try (var connection = budget.borrow()) {
                entered.countDown();
                assertThat(release.await(15, SECONDS)).isTrue();
                return List.of();
            } catch (DatabaseBusyException failure) {
                busy.countDown();
                throw failure;
            }
        });
        try {
            try (var one = budget.borrow(); var two = budget.borrow(); var three = budget.borrow()) {
                now.set(BOUNDARY);
                assertThat(busy.await(8, SECONDS)).isTrue();
            }
            assertThat(entered.await(8, SECONDS)).isTrue();
            assertSample(get(http, managementRequest("prometheus")), 0, 0);
            verify(backlog).read();
            now.set(BOUNDARY.plusSeconds(5));
            awaitSample(http, 3, 90);
            var scrape = get(http, managementRequest("prometheus"));
            assertThat(value(scrape.body(), FEED)).isEqualTo(2);
            assertThat(value(scrape.body(), SETTLEMENT)).isEqualTo(1);
        } finally {
            release.countDown();
        }
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            var scrape = get(http, managementRequest("prometheus"));
            assertThat(value(scrape.body(), FEED)).isZero();
            assertThat(value(scrape.body(), SETTLEMENT)).isZero();
        });
    }

    private void awaitSample(HttpClient http, double open, double oldest) {
        await().atMost(Duration.ofSeconds(12)).untilAsserted(() ->
                assertSample(get(http, managementRequest("prometheus")), open, oldest));
    }

    private void assertSample(HttpResponse<String> response, double open, double oldest) {
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(List.of(value(response.body(), OPEN), value(response.body(), OLDEST))).containsExactly(open, oldest);
    }

    private double value(String body, String series) {
        String prefix = series + " ";
        return body.lines().filter(line -> line.startsWith(prefix)).findFirst()
                .map(line -> Double.parseDouble(line.substring(prefix.length())))
                .orElseThrow(() -> new AssertionError("누락된 지표 " + series));
    }

    private HttpRequest managementRequest(String endpoint) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + management + "/actuator/" + endpoint))
                .header("Authorization", "Bearer test-token").timeout(Duration.ofSeconds(5)).build();
    }

    private HttpResponse<String> get(HttpClient http, HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean @Primary Clock metricsTestClock() {
            var clock = mock(Clock.class);
            when(clock.instant()).thenAnswer(call -> now.get());
            return clock;
        }
        @Bean WorkerConnection workerConnection(DataSource source) { return new WorkerConnection(source); }
    }

    static class WorkerConnection {
        private final DataSource source;
        WorkerConnection(DataSource source) { this.source = source; }
        @DatabaseRole(WORKER) public Connection borrow() throws SQLException { return source.getConnection(); }
    }
}
