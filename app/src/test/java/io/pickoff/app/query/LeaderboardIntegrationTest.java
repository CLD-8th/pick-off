package io.pickoff.app.query;

import static io.pickoff.app.common.db.DatabaseRole.Kind.PUBLIC;
import static io.pickoff.app.common.db.DatabaseRole.Kind.WORKER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.pickoff.app.PickoffApplication;
import io.pickoff.app.common.cache.CacheEpochProperties;
import io.pickoff.app.common.db.DatabaseRole;
import io.pickoff.app.query.dto.LeaderboardView;
import io.pickoff.app.query.repository.LeaderboardCacheRepository;
import io.pickoff.app.query.repository.LeaderboardRepository;
import io.pickoff.app.query.repository.LeaderboardRepository.Row;
import io.pickoff.app.query.service.LeaderboardService;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Tag("mysql")
@Testcontainers
@ActiveProfiles("contract")
@SpringBootTest(classes = {PickoffApplication.class, LeaderboardIntegrationTest.Config.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LeaderboardIntegrationTest {
    private static final String KEY = "public:test-public:rank:score:100";
    private static final String NEXT_KEY = "public:next:rank:score:100";
    private static final String PASSWORD = "test-leaderboard";

    @Container
    static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");
    @Container
    static final GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8.1")
            .withCommand("valkey-server", "--requirepass", PASSWORD).withExposedPorts(6379);

    @Autowired JdbcTemplate db;
    @Autowired HikariDataSource pool;
    @Autowired ConnectionRoles roles;
    @Autowired StringRedisTemplate redis;
    @Autowired LeaderboardService leaderboard;
    @Autowired LeaderboardRepository rankingRows;
    @Autowired JsonMapper json;
    @Autowired MeterRegistry meters;
    @Value("${local.server.port}") int port;

    @DynamicPropertySource
    static void configureStores(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", mysql::getJdbcUrl);
        registry.add("spring.datasource.username", mysql::getUsername);
        registry.add("spring.datasource.password", mysql::getPassword);
        registry.add("spring.data.redis.host", valkey::getHost);
        registry.add("spring.data.redis.port", () -> valkey.getMappedPort(6379));
        registry.add("spring.data.redis.username", () -> "default");
        registry.add("spring.data.redis.password", () -> PASSWORD);
        registry.add("spring.data.redis.ssl.enabled", () -> false);
    }

    @BeforeAll
    static void installSchema() {
        var source = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
        Flyway.configure().dataSource(source).load().migrate();
        new ResourceDatabasePopulator(new ClassPathResource("migration/manual-market.sql")).execute(source);
        new JdbcTemplate(source).update("DELETE FROM manual_fixture_commands");
    }

    @BeforeEach
    void clearLeaderboard() {
        redis.delete(KEY);
        redis.delete(NEXT_KEY);
        db.update("DELETE FROM predictions");
        db.update("DELETE FROM prediction_rounds WHERE fixture_id=301 AND round_no>1");
        db.update("DELETE FROM point_wallets");
        db.update("DELETE FROM members");
    }

    @Test
    void anonymousTop100KeepsItsPublicFieldsAndRefreshesAfterExpiration() throws Exception {
        var score = BigInteger.TEN.pow(38);
        var balance = score.subtract(BigInteger.ONE);
        addMember(10, "풋볼팬", balance);
        addMember(2, null, balance);
        IntStream.rangeClosed(20, 118).forEach(id -> addMember(id, null, BigInteger.ONE));
        db.update("""
                INSERT INTO predictions (member_id, fixture_id, round_no, selection_rule, picked_side, stake_points, placed_at_utc)
                VALUES (10, 301, 1, 'THREE_WAY', 'HOME', 1, UTC_TIMESTAMP(6)),
                       (2, 301, 1, 'THREE_WAY', 'HOME', 1, UTC_TIMESTAMP(6))
                """);
        var fallbacks = meters.get("pickoff.leaderboard.db.fallbacks").counter();
        var hits = meters.get("pickoff.leaderboard.cache.hits").counter();
        double fallbacksBefore = fallbacks.count();
        double hitsBefore = hits.count();

        var fresh = readLeaderboard();
        var items = fresh.get("items");
        assertThat(items.size()).isEqualTo(100);
        assertThat(items.get(0)).isEqualTo(json.readTree("""
                {"rank":1,"nickname":"팬-2","score":"%s"}
                """.formatted(score)));
        assertThat(items.get(1)).isEqualTo(json.readTree("""
                {"rank":2,"nickname":"풋볼팬","score":"%s"}
                """.formatted(score)));
        assertThat(IntStream.range(2, 100).mapToObj(index -> items.get(index).get("nickname").asString()).toList())
                .containsExactlyElementsOf(IntStream.rangeClosed(20, 117).mapToObj(id -> "팬-" + id).toList());
        assertThat(items.get(99).get("rank").asInt()).isEqualTo(100);
        assertThat(json.readTree(redis.opsForValue().get(KEY))).isEqualTo(fresh);
        assertThat(redis.getExpire(KEY, TimeUnit.MILLISECONDS)).isBetween(1L, 30_000L);

        db.update("UPDATE members SET nickname = '새 닉네임' WHERE member_id = 2");
        assertThat(redis.expire(KEY, Duration.ofSeconds(5))).isTrue();
        assertThat(readLeaderboard()).isEqualTo(fresh);
        assertThat(redis.getExpire(KEY, TimeUnit.MILLISECONDS)).isBetween(1L, 5_000L);
        assertThat(hits.count()).isEqualTo(hitsBefore + 1);
        assertThat(fallbacks.count()).isEqualTo(fallbacksBefore + 1);

        assertThat(redis.expire(KEY, Duration.ofMillis(1))).isTrue();
        await().atMost(Duration.ofSeconds(3)).until(() -> Boolean.FALSE.equals(redis.hasKey(KEY)));
        var refreshed = readLeaderboard();
        assertThat(refreshed.get("items").get(0).get("nickname").asString()).isEqualTo("새 닉네임");
        assertThat(Instant.parse(refreshed.get("asOf").asString())).isAfter(Instant.parse(fresh.get("asOf").asString()));
        assertThat(fallbacks.count()).isEqualTo(fallbacksBefore + 2);
    }

    @Test
    void emptyCacheHitNeedsNoWriterAndAMissUsesThePublicConnectionBudget() throws Exception {
        Instant before = writerTime();
        var empty = readLeaderboard();
        assertThat(Instant.parse(empty.required("asOf").asString())).isBetween(before, writerTime());
        assertThat(empty.get("items").isArray()).isTrue();
        assertThat(empty.get("items").size()).isZero();
        assertThat(json.readTree(redis.opsForValue().get(KEY))).isEqualTo(empty);

        var nextEpoch = new LeaderboardCacheRepository(redis, new CacheEpochProperties("next", "test-auth"));
        assertThat(nextEpoch.findTop100()).isEmpty();
        addMember(2, null, BigInteger.ZERO);
        try (var one = roles.publicQuery(); var two = roles.publicQuery(); var three = roles.publicQuery()) {
            assertThat(readLeaderboard()).isEqualTo(empty);
            redis.delete(KEY);
            assertProblem("SERVICE_BUSY");
            try (var member = roles.member(); var worker = roles.worker()) {
                assertThat(member.isValid(1)).isTrue();
                assertThat(worker.isValid(1)).isTrue();
            }
        }
        var refreshed = readLeaderboard();
        assertThat(refreshed.get("items").get(0)).isEqualTo(json.readTree("""
                {"rank":1,"nickname":"팬-2","score":"0"}
                """));
        nextEpoch.store(json.treeToValue(refreshed, LeaderboardView.class));
        assertThat(json.readTree(redis.opsForValue().get(NEXT_KEY))).isEqualTo(refreshed);
    }

    @Test
    void concurrentCacheMissesShareOneWriterSnapshot() throws Exception {
        addMember(2, null, BigInteger.TEN);
        var fallbacks = meters.get("pickoff.leaderboard.db.fallbacks").counter();
        double before = fallbacks.count();
        var first = new FutureTask<>(leaderboard::top100);
        var second = new FutureTask<>(leaderboard::top100);

        try (var connection = pool.getConnection(); var lock = connection.createStatement()) {
            lock.execute("LOCK TABLES point_wallets WRITE");
            try {
                Thread.ofPlatform().daemon().start(first);
                await().atMost(Duration.ofSeconds(5)).until(() -> fallbacks.count() == before + 1);
                assertThat(first.isDone()).isFalse();
                var follower = Thread.ofPlatform().daemon().start(second);
                await().atMost(Duration.ofSeconds(5)).until(() -> follower.getState() == Thread.State.WAITING);
                assertThat(fallbacks.count()).isEqualTo(before + 1);
                assertThat(redis.hasKey(KEY)).isFalse();
            } finally {
                lock.execute("UNLOCK TABLES");
            }
        }

        var snapshot = first.get(5, TimeUnit.SECONDS);
        assertThat(second.get(5, TimeUnit.SECONDS)).isSameAs(snapshot);
        assertThat(snapshot.items()).containsExactly(new LeaderboardView.Entry(1, "팬-2", "10"));
        assertThat(fallbacks.count()).isEqualTo(before + 1);
        assertThat(json.readTree(redis.opsForValue().get(KEY))).isEqualTo(json.valueToTree(snapshot));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{invalid",
            "{\"asOf\":\"2026-12-07T00:00:00Z\",\"items\":[{\"rank\":1,\"nickname\":\"fan\",\"score\":10}]}",
            "{\"asOf\":\"not-a-time\",\"items\":[]}",
            "{\"asOf\":\"\",\"items\":[]}",
            "{\"asOf\":\"123\",\"items\":[]}"
    })
    void malformedCacheFallsBackToWriterAndIsReplaced(String corrupt) throws Exception {
        addMember(2, null, BigInteger.TEN);
        redis.opsForValue().set(KEY, corrupt, Duration.ofSeconds(30));
        var fresh = readLeaderboard();
        assertThat(fresh.get("items").get(0).get("nickname").asString()).isEqualTo("팬-2");
        assertThat(json.readTree(redis.opsForValue().get(KEY))).isEqualTo(fresh);
    }

    @Test
    void valkeyReadAndWriteFailuresStillReturnTheWriterSnapshot() throws Exception {
        var cached = readLeaderboard();
        addMember(2, null, BigInteger.TEN);
        valkeyPermission("-get");
        try {
            var fresh = readLeaderboard();
            assertThat(fresh).isNotEqualTo(cached);
            assertThat(fresh.get("items").get(0).get("score").asString()).isEqualTo("10");
        } finally {
            valkeyPermission("+get");
        }

        redis.delete(KEY);
        valkeyPermission("-set");
        try {
            assertThat(readLeaderboard().get("items").get(0).get("score").asString()).isEqualTo("10");
            assertThat(redis.hasKey(KEY)).isFalse();
        } finally {
            valkeyPermission("+set");
        }
    }

    @Test
    void unavailableCacheAndWriterReturnDatabaseUnavailableAndRecover() throws Exception {
        var admin = new JdbcTemplate(new DriverManagerDataSource(mysql.getJdbcUrl(), "root", mysql.getPassword()));
        readLeaderboard();
        valkeyPermission("-get");
        try {
            admin.execute("ALTER USER 'test'@'%' ACCOUNT LOCK");
            try {
                pool.getHikariPoolMXBean().softEvictConnections();
                assertProblem("DB_UNAVAILABLE");
            } finally {
                admin.execute("ALTER USER 'test'@'%' ACCOUNT UNLOCK");
            }
        } finally {
            valkeyPermission("+get");
        }
        redis.delete(KEY);
        await().atMost(Duration.ofSeconds(8)).ignoreExceptions()
                .until(() -> db.queryForObject("SELECT 1", Integer.class) == 1);
        assertThat(readLeaderboard().get("items").size()).isZero();
    }

    @Test
    void sumsOpenStakesAcrossRoundsAndKeepsExactPointsBeyondWalletPrecision() {
        new ResourceDatabasePopulator(new ClassPathResource("worker/settlement-backlog.sql")).execute(pool);
        var expected = BigInteger.TEN.pow(38);
        addMember(2, null, expected.subtract(BigInteger.ONE));
        addOpenPrediction(JdbcClient.create(db), 2, 1);

        var rows = rankingRows.findTop100().rows();
        assertThat(rows.getFirst().score()).isEqualTo(expected);
        // These members hold OPEN stakes on decided rounds and also have WON, LOST or VOID rows.
        assertThat(rows.subList(1, 4)).extracting(row -> row.memberId().value().intValueExact())
                .containsExactly(501, 502, 503);
        assertThat(rows.subList(1, 4)).extracting(Row::score)
                .containsExactly(BigInteger.valueOf(1002), BigInteger.valueOf(1001), BigInteger.valueOf(1000));
    }

    @Test
    void acceptanceCannotExposeTheUncommittedWalletOrDoubleCountItsStake() throws Exception {
        var initialPoints = BigInteger.valueOf(1000);
        addMember(2, null, initialPoints);
        try (var connection = pool.getConnection()) {
            connection.setAutoCommit(false);
            var acceptance = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            acceptance.sql("UPDATE point_wallets SET balance = 600 WHERE member_id = 2").update();
            assertThat(rankingRows.findTop100().rows().getFirst().score()).isEqualTo(initialPoints);

            addOpenPrediction(acceptance, 2, 400);
            assertThat(rankingRows.findTop100().rows().getFirst().score()).isEqualTo(initialPoints);
            connection.commit();
        }
        assertThat(db.queryForObject("SELECT balance FROM point_wallets WHERE member_id = 2", Integer.class))
                .isEqualTo(600);
        assertThat(db.queryForObject("SELECT stake_points FROM predictions WHERE member_id = 2", Integer.class))
                .isEqualTo(400);
        assertThat(rankingRows.findTop100().rows().getFirst().score()).isEqualTo(initialPoints);
    }

    private Instant writerTime() {
        return db.queryForObject("SELECT UTC_TIMESTAMP(6)", LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }

    private static void addOpenPrediction(JdbcClient client, int memberId, int stake) {
        client.sql("""
                INSERT INTO predictions (member_id, fixture_id, round_no, selection_rule, picked_side, stake_points, placed_at_utc)
                VALUES (?, 301, 1, 'THREE_WAY', 'HOME', ?, UTC_TIMESTAMP(6))
                """).params(memberId, stake).update();
    }

    private void addMember(int id, String nickname, BigInteger balance) {
        db.update("""
                INSERT INTO members (member_id, oidc_issuer, oidc_subject, nickname, created_at_utc)
                VALUES (?, 'fixture', ?, ?, UTC_TIMESTAMP(6))
                """, id, "rank-" + id, nickname);
        db.update("""
                INSERT INTO point_wallets (member_id, balance, updated_at_utc)
                VALUES (?, ?, UTC_TIMESTAMP(6))
                """, id, balance);
    }

    private static void valkeyPermission(String permission) throws Exception {
        var result = valkey.execInContainer("valkey-cli", "--no-auth-warning", "-a", PASSWORD, "-e",
                "ACL", "SETUSER", "default", permission);
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        assertThat(result.getStdout().strip()).isEqualTo("OK");
    }

    private JsonNode readLeaderboard() throws Exception {
        var response = request();
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/json");
        var body = json.readTree(response.body());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("asOf", "items");
        assertThat(Instant.parse(body.get("asOf").asString())).isNotNull();
        return body;
    }

    private void assertProblem(String code) throws Exception {
        var response = request();
        assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
        assertThat(response.headers().firstValue("Retry-After")).hasValue("1");
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }

    private HttpResponse<String> request() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/leaderboard"))
                .header("Accept", "application/json").timeout(Duration.ofSeconds(8)).GET().build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean
        ConnectionRoles leaderboardConnectionRoles(HikariDataSource pool) {
            return new ConnectionRoles(pool);
        }
    }

    static class ConnectionRoles {
        private final HikariDataSource pool;

        ConnectionRoles(HikariDataSource pool) {
            this.pool = pool;
        }

        public Connection member() throws SQLException { return pool.getConnection(); }
        @DatabaseRole(PUBLIC)
        public Connection publicQuery() throws SQLException { return pool.getConnection(); }
        @DatabaseRole(WORKER)
        public Connection worker() throws SQLException { return pool.getConnection(); }
    }
}
