package io.pickoff.app.runtime.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import io.pickoff.app.PickoffApplication;
import io.pickoff.app.feed.service.FeedService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.types.Expiration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@Tag("mysql")
@Testcontainers
@ActiveProfiles("contract")
@MockitoBean(types = FeedService.class)
@SpringBootTest(classes = {PickoffApplication.class, WriteReadyIntegrationTest.Config.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WriteReadyIntegrationTest {
    @Container static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");
    @Container static final ProbeValkey valkey = new ProbeValkey();
    private static final LocalDateTime ORIGINAL = LocalDateTime.parse("2000-01-01T00:00:00");
    @Autowired StorageWriteProbe storage;
    @Autowired JdbcTemplate jdbc;
    @Autowired CommitHook hook;
    @Autowired ConfigurableApplicationContext context;
    @MockitoSpyBean WriteReadyService service;
    @MockitoSpyBean StringRedisTemplate redis;
    @Value("${local.management.port}") int management;
    JdbcTemplate observer;

    @DynamicPropertySource
    static void isolatedStores(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", mysql::getJdbcUrl);
        registry.add("spring.datasource.username", mysql::getUsername);
        registry.add("spring.datasource.password", mysql::getPassword);
        valkey.configureClient(registry);
    }

    @BeforeAll
    static void install(@Autowired ServiceInitializationHealthIndicator init, @Autowired JdbcTemplate jdbc) {
        Flyway.configure().dataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword()).load().migrate();
        await().atMost(Duration.ofSeconds(15)).until(init::isReady);
        jdbc.update("INSERT INTO members (member_id,oidc_issuer,oidc_subject,created_at_utc) VALUES (1,'fixture','user',UTC_TIMESTAMP(6))");
        jdbc.update("INSERT INTO point_wallets VALUES (1,1000,UTC_TIMESTAMP(6))");
        jdbc.update("INSERT INTO point_entries (member_id,entry_kind,delta_points,created_at_utc) VALUES (1,'SIGNUP',1000,UTC_TIMESTAMP(6))");
    }

    @BeforeEach
    void initializeSiteRows() {
        AvailabilityChangeEvent.publish(context, ReadinessState.REFUSING_TRAFFIC);
        AvailabilityChangeEvent.publish(context, ReadinessState.ACCEPTING_TRAFFIC);
        observer = new JdbcTemplate(new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword()));
        jdbc.update("DELETE FROM app_write_probe");
        jdbc.update("INSERT INTO app_write_probe VALUES ('eks', ?)", ORIGINAL);
    }

    @Test
    void commitsOnlyTheLocalSiteBeforeWritingAndReadingAnExpiringKey() {
        var before = businessRows();
        long sets = valkey.calls("set");
        long gets = valkey.calls("get");
        var oldKeys = valkey.probeKeys();
        var witnessed = new AtomicBoolean();
        hook.before.set(() -> {
            assertThat(countLocalRows()).isZero(); // 다른 MySQL 세션에는 아직 커밋이 보이지 않는다.
            assertThat(valkey.calls("set")).isEqualTo(sets);
        });

        assertThat(storage.verify(() -> {
            if (countLocalRows() == 1 && valkey.calls("set") == sets) witnessed.set(true);
            return true;
        })).isTrue();
        assertThat(witnessed).isTrue();
        assertThat(valkey.calls("set")).isEqualTo(sets + 1);
        assertThat(valkey.calls("get")).isEqualTo(gets + 1);
        var newKeys = new HashSet<>(valkey.probeKeys());
        newKeys.removeAll(oldKeys);
        assertThat(newKeys).hasSize(1);
        String key = newKeys.iterator().next();
        assertThat(valkey.admin("GET", key)).isEqualTo(key.substring(key.lastIndexOf(':') + 1));
        assertThat(Long.parseLong(valkey.admin("PTTL", key))).isBetween(1L, 5000L);
        await().atMost(Duration.ofSeconds(7)).until(() -> valkey.admin("EXISTS", key).equals("0"));

        var first = siteTime("onprem");
        assertThat(storage.verify(() -> true)).isTrue();
        assertThat(countLocalRows()).isOne();
        assertThat(siteTime("onprem")).isAfter(first);
        assertThat(siteTime("eks")).isEqualTo(ORIGINAL);
        assertThat(businessRows()).isEqualTo(before);
    }

    @Test
    void aLostWriterConnectionAtCommitAndEachValkeyCommandFailureReturn503() throws Exception {
        var before = businessRows();
        long sets = valkey.calls("set");
        long gets = valkey.calls("get");
        hook.before.set(() -> {
            long id = jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class);
            observer.execute("KILL CONNECTION " + id);
        });
        try (var http = HttpClient.newHttpClient()) {
            assertDown(http);
            assertThat(hook.before.get()).isNull();
            assertThat(countLocalRows()).isZero();
            assertThat(valkey.calls("set")).isEqualTo(sets);
            assertThat(valkey.calls("get")).isEqualTo(gets);
            try {
                valkey.admin("ACL", "SETUSER", "probe", "-set");
                assertDown(http);
                assertThat(countLocalRows()).isOne();
                assertThat(valkey.calls("get")).isEqualTo(gets);
                valkey.admin("ACL", "SETUSER", "probe", "+set", "-get");
                assertDown(http);
                assertThat(valkey.calls("set")).isEqualTo(sets + 1);
            } finally {
                valkey.admin("ACL", "SETUSER", "probe", "+set", "+get");
            }
        }
        assertThat(siteTime("eks")).isEqualTo(ORIGINAL);
        assertThat(businessRows()).isEqualTo(before);
    }

    @Test
    void aMissingOrChangedValueBeforeTheRealValkeyReadReturns503() throws Exception {
        var real = redis.opsForValue();
        var intercepted = spy(real);
        doReturn(intercepted).when(redis).opsForValue();
        try (var http = HttpClient.newHttpClient()) {
            for (String mutation : List.of("delete", "replace")) {
                var changed = new AtomicBoolean();
                doAnswer(call -> {
                    String key = call.getArgument(0);
                    assertThat(valkey.admin("GET", key)).isEqualTo(key.substring(key.lastIndexOf(':') + 1));
                    if (mutation.equals("delete")) valkey.admin("DEL", key);
                    else valkey.admin("SET", key, "different", "KEEPTTL");
                    changed.set(true);
                    return real.get(key);
                }).when(intercepted).get(anyString());
                assertDown(http);
                assertThat(changed).isTrue();
            }
        }
    }

    @Test
    void anOccupiedNonceKeyCannotBeOverwrittenOrReportedAsReady() throws Exception {
        var real = redis.opsForValue();
        var intercepted = spy(real);
        doReturn(intercepted).when(redis).opsForValue();
        var occupied = new AtomicReference<String>();
        doAnswer(call -> {
            String key = call.getArgument(0);
            occupied.set(key);
            valkey.admin("SET", key, "previous-value", "EX", "5");
            return real.setIfAbsent(key, call.getArgument(1), call.getArgument(2, Expiration.class));
        }).when(intercepted).setIfAbsent(anyString(), anyString(), any(Expiration.class));
        try (var http = HttpClient.newHttpClient()) {
            assertDown(http);
        }
        assertThat(occupied.get()).isNotNull();
        assertThat(valkey.admin("GET", occupied.get())).isEqualTo("previous-value");
    }

    @Test
    void fourHttpRequestsShareOneCommitAndOneValkeyRoundTrip() throws Exception {
        var before = businessRows();
        int commits = hook.total.get();
        long sets = valkey.calls("set");
        long gets = valkey.calls("get");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        hook.pauseBeforeCommit(entered, release);
        try (var http = HttpClient.newHttpClient()) {
            var pending = new ArrayList<CompletableFuture<HttpResponse<String>>>();
            try {
                pending.add(startRequest(http));
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                for (int i = 0; i < 3; i++) pending.add(startRequest(http));
                verify(service, timeout(1500).times(4)).check();
                assertThat(pending).allSatisfy(future -> assertThat(future).isNotDone());
            } finally {
                release.countDown();
            }
            for (var future : pending) assertUp(future.get(3, TimeUnit.SECONDS));
            assertUp(request(http));
            assertThat(hook.total.get()).isEqualTo(commits + 1);
            assertThat(valkey.calls("set")).isEqualTo(sets + 1);
            assertThat(valkey.calls("get")).isEqualTo(gets + 1);

            // 2초의 캐시 수명은 성공 시점부터 재며, 첫 만료 뒤에만 새 거래가 생긴다.
            await().atMost(Duration.ofSeconds(4)).untilAsserted(() -> {
                assertUp(request(http));
                assertThat(hook.total.get()).isEqualTo(commits + 2);
            });
            AvailabilityChangeEvent.publish(context, ReadinessState.REFUSING_TRAFFIC);
            assertDown(http);
            assertThat(http.send(managementRequest("prometheus"), HttpResponse.BodyHandlers.discarding())
                    .statusCode()).isEqualTo(200);
            assertThat(hook.total.get()).isEqualTo(commits + 2);
            AvailabilityChangeEvent.publish(context, ReadinessState.ACCEPTING_TRAFFIC);
            assertUp(request(http));
            assertThat(hook.total.get()).isEqualTo(commits + 3);
            assertThat(valkey.calls("set")).isEqualTo(sets + 3);
            assertThat(valkey.calls("get")).isEqualTo(gets + 3);
        }
        assertThat(siteTime("eks")).isEqualTo(ORIGINAL);
        assertThat(businessRows()).isEqualTo(before);
    }

    @Test
    void lateJoinerUsesTheFirstDeadlineAndCleanupKeepsTheStorageSlot(TestReporter reporter) throws Exception {
        var before = businessRows();
        int commits = hook.total.get();
        long sets = valkey.calls("set");
        long gets = valkey.calls("get");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        hook.pauseBeforeCommit(entered, release);
        try (var http = HttpClient.newHttpClient()) {
            try {
                long start = System.nanoTime();
                var first = startRequest(http).thenApply(response -> {
                    assertDown(response);
                    return System.nanoTime();
                });
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                Thread.sleep(Duration.ofSeconds(2));
                long joinedAt = System.nanoTime();
                var second = startRequest(http).thenApply(response -> {
                    assertDown(response);
                    return System.nanoTime();
                });
                long firstMs = TimeUnit.NANOSECONDS.toMillis(first.get(3, TimeUnit.SECONDS) - start);
                long joinedMs = TimeUnit.NANOSECONDS.toMillis(second.get(2, TimeUnit.SECONDS) - joinedAt);
                assertThat(firstMs).isBetween(2600L, 4600L);
                assertThat(joinedMs).isBetween(0L, 2200L);
                reporter.publishEntry(Map.of("first_http_ms", String.valueOf(firstMs),
                        "joined_http_ms", String.valueOf(joinedMs)));

                assertDown(http);
                assertThat(countLocalRows()).isZero();
                assertThat(hook.total.get()).isEqualTo(commits + 1);
                assertThat(valkey.calls("set")).isEqualTo(sets);
                assertThat(valkey.calls("get")).isEqualTo(gets);
            } finally {
                release.countDown();
            }
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertUp(request(http)));
            assertThat(hook.total.get()).isEqualTo(commits + 2);
            assertThat(valkey.calls("set")).isEqualTo(sets + 1);
            assertThat(valkey.calls("get")).isEqualTo(gets + 1);
        }
        assertThat(businessRows()).isEqualTo(before);
    }

    @Test
    void trafficRefusalWhileTheWriterIsBusyWakesTheHttpCaller() throws Exception {
        int commits = hook.total.get();
        long sets = valkey.calls("set");
        long gets = valkey.calls("get");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        hook.pauseBeforeCommit(entered, release);
        try (var http = HttpClient.newHttpClient()) {
            try {
                var pending = startRequest(http);
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                AvailabilityChangeEvent.publish(context, ReadinessState.REFUSING_TRAFFIC);
                assertDown(pending.get(1, TimeUnit.SECONDS));
                assertDown(http);
                assertThat(hook.total.get()).isEqualTo(commits + 1);
                assertThat(valkey.calls("set")).isEqualTo(sets);
            } finally {
                release.countDown();
            }
            await().atMost(Duration.ofSeconds(3)).until(() -> countLocalRows() == 1);
            assertDown(http);
            AvailabilityChangeEvent.publish(context, ReadinessState.ACCEPTING_TRAFFIC);
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertUp(request(http)));
            assertThat(hook.total.get()).isEqualTo(commits + 2);
            assertThat(valkey.calls("set")).isEqualTo(sets + 1);
            assertThat(valkey.calls("get")).isEqualTo(gets + 1);
        }
    }

    private Map<String, Object> businessRows() {
        var rows = observer.queryForMap("""
                SELECT (SELECT COUNT(*) FROM members) AS members,
                       (SELECT COUNT(*) FROM point_wallets) AS wallets,
                       (SELECT SUM(balance) FROM point_wallets) AS balance,
                       (SELECT COUNT(*) FROM point_entries) AS entries,
                       (SELECT SUM(delta_points) FROM point_entries) AS delta
                """);
        assertThat(((Number) rows.get("balance")).longValue()).isEqualTo(1000);
        return rows;
    }

    private int countLocalRows() {
        return observer.queryForObject("SELECT COUNT(*) FROM app_write_probe WHERE site='onprem'", Integer.class);
    }

    private LocalDateTime siteTime(String site) {
        return observer.queryForObject("SELECT checked_at_utc FROM app_write_probe WHERE site=?", LocalDateTime.class, site);
    }

    private HttpRequest managementRequest(String endpoint) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + management + "/actuator/" + endpoint))
                .header("Authorization", "Bearer test-token").timeout(Duration.ofSeconds(6)).GET().build();
    }

    private CompletableFuture<HttpResponse<String>> startRequest(HttpClient http) {
        return http.sendAsync(managementRequest("write-ready"), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> request(HttpClient http) throws Exception {
        return http.send(managementRequest("write-ready"), HttpResponse.BodyHandlers.ofString());
    }

    private void assertUp(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("{\"status\":\"UP\"}");
    }

    private void assertDown(HttpClient http) throws Exception {
        assertDown(request(http));
    }

    private void assertDown(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).isEqualTo("{\"status\":\"DOWN\"}");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean CommitHook probeCommitHook() { return new CommitHook(); }
    }

    static class CommitHook implements TransactionExecutionListener {
        final AtomicReference<Runnable> before = new AtomicReference<>();
        final AtomicInteger total = new AtomicInteger();

        void pauseBeforeCommit(CountDownLatch entered, CountDownLatch release) {
            before.set(() -> {
                entered.countDown();
                try {
                    assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            });
        }

        @Override public void beforeCommit(TransactionExecution transaction) {
            if (!transaction.getTransactionName().endsWith("WriterProbeRepository.commitSiteProbe")) return;
            total.incrementAndGet();
            var action = before.getAndSet(null);
            if (action != null) action.run();
        }
    }
}
