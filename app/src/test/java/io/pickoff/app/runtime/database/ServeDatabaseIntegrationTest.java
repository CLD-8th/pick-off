package io.pickoff.app.runtime.database;

import static io.pickoff.app.common.db.DatabaseRole.Kind.PROBE;
import static io.pickoff.app.common.db.DatabaseRole.Kind.PUBLIC;
import static io.pickoff.app.common.db.DatabaseRole.Kind.WORKER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.pickoff.app.PickoffApplication;
import io.pickoff.app.common.db.DatabaseBusyException;
import io.pickoff.app.common.db.DatabaseRole;
import io.pickoff.app.common.db.RetryOnWriterLock;
import io.pickoff.app.match.repository.TeamEmblemRepository;
import io.pickoff.app.runtime.health.ServiceInitializationHealthIndicator;
import io.pickoff.fixture.DatabaseProblemFixture;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.json.JsonMapper;

@Tag("mysql")
@Testcontainers
@ActiveProfiles("contract")
@SpringBootTest(classes = {PickoffApplication.class, ServeDatabaseIntegrationTest.Config.class, DatabaseProblemFixture.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.hikari.minimum-idle=16")
class ServeDatabaseIntegrationTest {
    @Container static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");
    @Value("${local.server.port}") int appPort;
    @Autowired Work work;
    @Autowired HikariDataSource pool;
    @Autowired TransactionTemplate transactions;
    @Autowired JdbcTemplate jdbc;
    @Autowired MeterRegistry meters;
    @Autowired TeamEmblemRepository emblems;

    @DynamicPropertySource
    static void isolatedWriter(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", mysql::getJdbcUrl);
        registry.add("spring.datasource.username", mysql::getUsername);
        registry.add("spring.datasource.password", mysql::getPassword);
    }

    @BeforeAll
    static void ready(@Autowired ServiceInitializationHealthIndicator init, @Autowired JdbcTemplate jdbc) {
        Flyway.configure().dataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword()).load().migrate();
        await().atMost(Duration.ofSeconds(15)).until(init::isReady);
        jdbc.execute("CREATE TABLE serve_test_locks (id INT PRIMARY KEY, amount INT NOT NULL)");
        for (int i = 1; i <= 20; i++) {
            jdbc.update("INSERT INTO serve_test_locks VALUES (?, 0)", i);
        }
    }

    @Test
    void fifteenConcurrentBorrowsLeaveExactlyOneProbeConnection() throws Exception {
        // 물리 연결 생성 속도와 역할별 동시 대여 한도를 따로 검증한다.
        await().atMost(Duration.ofSeconds(15)).until(
                () -> pool.getHikariPoolMXBean().getIdleConnections() == pool.getMaximumPoolSize());
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(15);
        var sessions = ConcurrentHashMap.<Long>newKeySet();
        var jobs = new ArrayList<Future<?>>();
        var roles = new ArrayList<Callable<Connection>>();
        roles.addAll(Collections.nCopies(9, work::member));
        roles.addAll(Collections.nCopies(3, work::publicQuery));
        roles.addAll(Collections.nCopies(3, work::worker));
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (var role : roles) {
                    jobs.add(threads.submit(() -> {
                        try (var connection = role.call()) {
                            sessions.add(sessionId(connection));
                            entered.countDown();
                            assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
                        }
                        return null;
                    }));
                }
                assertThat(entered.await(8, TimeUnit.SECONDS)).isTrue();
                assertThat(sessions).hasSize(15);
                assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(15);
                try (var probe = work.probe()) {
                    assertThat(sessions).doesNotContain(sessionId(probe));
                    assertThat(probe.getNetworkTimeout()).isEqualTo(3000);
                    assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(16);
                    long start = System.nanoTime();
                    assertThatThrownBy(work::member).isInstanceOf(DatabaseBusyException.class);
                    assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(
                            Duration.ofMillis(90), Duration.ofMillis(450));
                    assertThatThrownBy(work::publicQuery).isInstanceOf(DatabaseBusyException.class);
                    assertThatThrownBy(work::worker).isInstanceOf(DatabaseBusyException.class);
                    assertThatThrownBy(work::probe).isInstanceOf(DatabaseBusyException.class);
                }
            } finally {
                release.countDown();
            }
            for (var job : jobs) job.get(5, TimeUnit.SECONDS);
        }
        assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
    }

    @Test
    void nestedCallsShareTheConnectionAndIndependentTransactionsUseASecondOne() {
        transactions.executeWithoutResult(outer -> {
            long parent = jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class);
            assertThat(work.shared()).isEqualTo(parent);
            assertThat(work.independent()).isNotEqualTo(parent);
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isOne();
        });
        assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
        assertThatThrownBy(() -> transactions.executeWithoutResult(status -> {
            work.shared();
            throw new IllegalStateException("rollback");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
        try (var connections = new Connections()) {
            for (int i = 0; i < 9; i++) connections.add(work.member());
            assertThatThrownBy(work::member).isInstanceOf(DatabaseBusyException.class);
        } catch (SQLException failure) {
            throw new AssertionError(failure);
        }
    }

    @Test
    void closingTheSameLeaseTwiceDoesNotReleaseAnotherCallersPermit() throws SQLException {
        var first = work.probe();
        first.close();
        try (var current = work.probe()) {
            first.close();
            assertThat(current.isValid(1)).isTrue();
            assertThatThrownBy(work::probe).isInstanceOf(DatabaseBusyException.class);
        }
    }

    @Test
    void cacheHitAndWaitingForAnExternalResponseBorrowNoConnection() throws Exception {
        var started = new CountDownLatch(2);
        var response = new CountDownLatch(1);
        var timer = meters.get("hikaricp.connections.acquire").timer();
        long before = timer.count();
        assertThat(work.cacheHit(Map.of("day", "[]"))).isEqualTo("[]");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor(); var client = HttpClient.newHttpClient()) {
            server.setExecutor(threads);
            server.createContext("/", exchange -> {
                try (exchange) {
                    started.countDown();
                    awaitLatch(response);
                    exchange.sendResponseHeaders(204, -1);
                }
            });
            server.start();
            var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            try {
                var feed = threads.submit(() -> work.feedGet(client, origin.resolve("/statpal")));
                var login = threads.submit(() -> work.oidcGet(client, origin.resolve("/oidc")));
                try {
                    awaitLatch(started);
                    assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
                    assertThat(timer.count()).isEqualTo(before);
                } finally {
                    response.countDown();
                }
                assertThat(feed.get(5, TimeUnit.SECONDS)).isEqualTo(204);
                assertThat(login.get(5, TimeUnit.SECONDS)).isEqualTo(204);
            } finally {
                server.stop(0);
            }
        }
        assertThat(timer.count()).isEqualTo(before);
    }

    @Test
    void publicServiceReturnsDistinctHttpProblemsForAdmissionAndWriterFailure() throws Exception {
        try (var reservations = new Connections()) {
            for (int i = 0; i < 3; i++) reservations.add(work.publicQuery());
            assertHttpProblem("/api/v1/fixtures/runtime-db-test", "SERVICE_BUSY", "application/json");
            assertHttpProblem("/api/v1/teams/1/emblem", "SERVICE_BUSY", "*/*");
        }
        var admin = new JdbcTemplate(new DriverManagerDataSource(mysql.getJdbcUrl(), "root", mysql.getPassword()));
        admin.execute("ALTER USER 'test'@'%' ACCOUNT LOCK");
        try {
            pool.getHikariPoolMXBean().softEvictConnections();
            assertHttpProblem("/api/v1/fixtures/runtime-db-test", "DB_UNAVAILABLE", "*/*");
        } finally {
            admin.execute("ALTER USER 'test'@'%' ACCOUNT UNLOCK");
        }
        await().atMost(Duration.ofSeconds(5)).ignoreExceptions()
                .until(() -> jdbc.queryForObject("SELECT 1", Integer.class) == 1);
    }

    @Test
    void existingNhlTeamIsEligibleForCollectionAndServesTheStoredPng() throws Exception {
        jdbc.update("""
                INSERT INTO teams (sport_code, src_team_id, name, observed_at_utc)
                VALUES ('hockey', '2659', 'Boston Bruins', UTC_TIMESTAMP(6))
                """);
        var teamId = BigInteger.valueOf(jdbc.queryForObject(
                "SELECT team_id FROM teams WHERE sport_code='hockey' AND src_team_id='2659'", Long.class));
        try {
            var team = new TeamEmblemRepository.LeagueTeam(teamId, "2659", "nhl");
            assertThat(emblems.missingLeagueEmblems()).contains(team);
            byte[] png = Base64.getDecoder().decode(
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGNIqVgAAALAAX1NXFWGAAAAAElFTkSuQmCC");
            emblems.saveLeagueEmblem(team, png, MessageDigest.getInstance("SHA-256").digest(png));
            assertThat(emblems.missingLeagueEmblems()).doesNotContain(team);

            var url = URI.create("http://127.0.0.1:" + appPort + "/api/v1/teams/" + teamId + "/emblem");
            var request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(4)).GET().build();
            try (var client = HttpClient.newHttpClient()) {
                var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.headers().firstValue("Content-Type")).hasValue("image/png");
                assertThat(response.body()).isEqualTo(png);
            }
        } finally {
            jdbc.update("DELETE FROM teams WHERE team_id=?", teamId);
        }
    }

    @ParameterizedTest
    @CsvSource({
            "fixtures, /api/v1/fixtures/10",
            "team_emblems, /api/v1/teams/1/emblem"
    })
    void publicReadReturnsDatabaseUnavailableWhenWriterQueryStalls(String table, String path) throws Exception {
        try (var connection = work.member(); var lock = connection.createStatement()) {
            lock.execute("LOCK TABLES " + table + " WRITE");
            try {
                assertHttpProblem(path, "DB_UNAVAILABLE", "*/*");
            } finally {
                lock.execute("UNLOCK TABLES");
            }
        }
    }

    private void assertHttpProblem(String path, String code, String accept) throws Exception {
        var url = URI.create("http://127.0.0.1:" + appPort + path);
        var request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(4)).header("Accept", accept).GET().build();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
            assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
            assertThat(response.headers().firstValue("Retry-After")).hasValue("1");
            assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
            var body = JsonMapper.builder().build().readTree(response.body());
            assertThat(body.get("code").asString()).isEqualTo(code);
            assertThat(body.get("status").asInt()).isEqualTo(503);
            assertThat(body.get("requestId").asString()).isNotBlank();
            assertThat(response.headers().firstValue("X-Request-Id")).hasValue(body.get("requestId").asString());
            assertThat(body.propertyNames()).containsExactlyInAnyOrder("type", "title", "status", "code", "requestId");
        }
    }

    @Test
    void lockTimeoutRetriesTheWholeTransactionAndReadsWriterTimeAfterTheLock() throws Exception {
        assertThat(jdbc.queryForObject("SELECT @@session.innodb_lock_wait_timeout", Integer.class)).isOne();
        var calls = new AtomicInteger();
        var writerTimes = new ArrayList<LocalDateTime>();
        try (var blocker = work.member(); var budget = MemberRequestBudget.open()) {
            blocker.setAutoCommit(false);
            var owner = new JdbcTemplate(new SingleConnectionDataSource(blocker, true));
            owner.update("UPDATE serve_test_locks SET amount=1 WHERE id=1");
            var cutoff = owner.queryForObject("SELECT UTC_TIMESTAMP(6) + INTERVAL 300000 MICROSECOND", LocalDateTime.class);
            work.write(() -> {
                if (calls.incrementAndGet() == 2) owner.execute("ROLLBACK");
                jdbc.update("UPDATE serve_test_locks SET amount=amount+1 WHERE id=2");
                jdbc.queryForObject("SELECT amount FROM serve_test_locks WHERE id=1 FOR UPDATE", Integer.class);
                var afterLock = jdbc.queryForObject("SELECT UTC_TIMESTAMP(6)", LocalDateTime.class);
                writerTimes.add(afterLock);
                if (afterLock.isBefore(cutoff)) jdbc.update("UPDATE serve_test_locks SET amount=1 WHERE id=3");
            });
            assertThat(writerTimes).hasSize(1);
            assertThat(writerTimes.getFirst()).isAfterOrEqualTo(cutoff);
        }
        assertThat(calls).hasValue(2);
        assertThat(amount(2)).isOne();
        assertThat(amount(3)).isZero();
    }

    @Test
    void persistentLockGetsTwoAttemptsAndNoPartialChanges() throws Exception {
        var calls = new AtomicInteger();
        try (var blocker = work.member(); var budget = MemberRequestBudget.open()) {
            blocker.setAutoCommit(false);
            new JdbcTemplate(new SingleConnectionDataSource(blocker, true))
                    .update("UPDATE serve_test_locks SET amount=2 WHERE id=4");
            assertThatThrownBy(() -> work.write(() -> {
                calls.incrementAndGet();
                jdbc.update("UPDATE serve_test_locks SET amount=amount+1 WHERE id=5");
                jdbc.update("UPDATE serve_test_locks SET amount=3 WHERE id=4");
            })).isInstanceOf(DatabaseBusyException.class);
            blocker.rollback();
        }
        assertThat(calls).hasValue(2);
        assertThat(amount(5)).isZero();
    }

    @Test
    void deadlockVictimStartsANewTransactionAndCommitsOnce() throws Exception {
        var smallHasLock = new CountDownLatch(1);
        var largeHasLocks = new CountDownLatch(1);
        var calls = new AtomicInteger();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var large = threads.submit(() -> transactions.executeWithoutResult(status -> {
                jdbc.update("UPDATE serve_test_locks SET amount=amount+1 WHERE id BETWEEN 10 AND 17");
                largeHasLocks.countDown();
                awaitLatch(smallHasLock);
                jdbc.update("UPDATE serve_test_locks SET amount=amount+1 WHERE id=18");
            }));
            awaitLatch(largeHasLocks);
            try (var budget = MemberRequestBudget.open()) {
                work.write(() -> {
                    calls.incrementAndGet();
                    jdbc.update("UPDATE serve_test_locks SET amount=amount+1 WHERE id=18");
                    smallHasLock.countDown();
                    jdbc.update("UPDATE serve_test_locks SET amount=amount+1 WHERE id=10");
                });
            }
            large.get(5, TimeUnit.SECONDS);
        }
        assertThat(calls).hasValue(2);
        assertThat(amount(18)).isEqualTo(2);
        assertThat(amount(10)).isEqualTo(2);
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    @Test
    void expiredBudgetRollsBackAndBlocksFurtherAttempts() {
        var calls = new AtomicInteger();
        try (var budget = MemberRequestBudget.open(Duration.ofMillis(160))) {
            assertThatThrownBy(() -> work.write(() -> {
                calls.incrementAndGet();
                jdbc.update("UPDATE serve_test_locks SET amount=1 WHERE id=6");
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(220));
            })).isInstanceOf(DatabaseBusyException.class);
            assertThatThrownBy(() -> work.write(calls::incrementAndGet)).isInstanceOf(DatabaseBusyException.class);
        }
        assertThat(calls).hasValue(1);
        assertThat(amount(6)).isZero();
    }

    @Test
    void slowWriterQueryIsBoundedByTheMemberDeadline() {
        var calls = new AtomicInteger();
        long start = System.nanoTime();
        try (var budget = MemberRequestBudget.open()) {
            assertThatThrownBy(() -> work.write(() -> {
                calls.incrementAndGet();
                jdbc.queryForObject("SELECT SLEEP(8)", Integer.class);
            })).isInstanceOf(DatabaseBusyException.class);
        }
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(2600), Duration.ofSeconds(5));
        assertThat(calls).hasValue(1);
        assertThat(amount(6)).isZero();
    }

    @Test
    void lockFailureWithNoTimeAfterRollbackDoesNotStartASecondAttempt() {
        var calls = new AtomicInteger();
        try (var budget = MemberRequestBudget.open(Duration.ofMillis(200))) {
            assertThatThrownBy(() -> work.write(() -> {
                calls.incrementAndGet();
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCompletion(int status) {
                        assertThat(status).isEqualTo(STATUS_ROLLED_BACK);
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(260));
                    }
                });
                throw new CannotAcquireLockException("잠금 실패", new SQLException("lock", "40001", 1213));
            })).isInstanceOf(DatabaseBusyException.class);
        }
        assertThat(calls).hasValue(1);
    }

    @Test
    void independentCommitWithinTheOuterWritePreventsReplay() {
        var calls = new AtomicInteger();
        try (var budget = MemberRequestBudget.open()) {
            assertThatThrownBy(() -> work.write(() -> {
                calls.incrementAndGet();
                work.independentWrite();
                throw new CannotAcquireLockException("외부 거래 잠금 실패", new SQLException("lock", "40001", 1213));
            })).isInstanceOf(CannotAcquireLockException.class);
        }
        assertThat(calls).hasValue(1);
        assertThat(amount(8)).isOne();
    }

    @Test
    void integrityViolationAndFailureAfterCommitNeverReplayTheWrite() {
        var calls = new AtomicInteger();
        try (var budget = MemberRequestBudget.open()) {
            assertThatThrownBy(() -> work.write(() -> {
                calls.incrementAndGet();
                jdbc.update("INSERT INTO serve_test_locks VALUES (7,1)");
            })).isInstanceOf(DuplicateKeyException.class);
            assertThat(calls).hasValue(1);

            assertThatThrownBy(() -> work.write(() -> {
                calls.incrementAndGet();
                jdbc.update("UPDATE serve_test_locks SET amount=amount+1 WHERE id=7");
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCommit() {
                        throw new CannotAcquireLockException("커밋 뒤 응답 실패", new SQLException("late", "40001", 1213));
                    }
                });
            })).isInstanceOf(DataAccessResourceFailureException.class);
        }
        assertThat(calls).hasValue(2);
        assertThat(amount(7)).isOne();
    }

    private int amount(int id) {
        return jdbc.queryForObject("SELECT amount FROM serve_test_locks WHERE id=?", Integer.class, id);
    }

    private static long sessionId(Connection connection) throws SQLException {
        try (var stmt = connection.createStatement(); var result = stmt.executeQuery("SELECT CONNECTION_ID()")) {
            result.next();
            return result.getLong(1);
        }
    }

    static class Connections extends ArrayList<Connection> implements AutoCloseable {
        @Override public void close() throws SQLException {
            for (var connection : this) connection.close();
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean Work work(DataSource source, JdbcTemplate jdbc) { return new Work(source, jdbc); }
    }

    static class Work {
        private final DataSource source;
        private final JdbcTemplate jdbc;

        Work(DataSource source, JdbcTemplate jdbc) {
            this.source = source;
            this.jdbc = jdbc;
        }

        @RetryOnWriterLock
        @Transactional
        public void write(Runnable action) { action.run(); }

        public Connection member() throws SQLException { return source.getConnection(); }
        @DatabaseRole(PUBLIC) public Connection publicQuery() throws SQLException { return source.getConnection(); }
        @DatabaseRole(WORKER) public Connection worker() throws SQLException { return source.getConnection(); }
        @DatabaseRole(PROBE) public Connection probe() throws SQLException { return source.getConnection(); }
        @Transactional(propagation = Propagation.MANDATORY)
        public long shared() { return jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class); }
        @Transactional(propagation = Propagation.REQUIRES_NEW)
        public long independent() { return jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class); }
        @Transactional(propagation = Propagation.REQUIRES_NEW)
        public void independentWrite() { jdbc.update("UPDATE serve_test_locks SET amount=amount+1 WHERE id=8"); }
        @DatabaseRole(PUBLIC)
        public String cacheHit(Map<String, String> cache) { return cache.get("day"); }
        @DatabaseRole(WORKER)
        public int feedGet(HttpClient client, URI uri) throws IOException, InterruptedException {
            return oidcGet(client, uri);
        }
        public int oidcGet(HttpClient client, URI uri) throws IOException, InterruptedException {
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(6)).GET().build();
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }
}
