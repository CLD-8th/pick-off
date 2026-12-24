package io.pickoff.app.perf;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.MeterRegistry;
import io.pickoff.app.PickoffApplication;
import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.identity.repository.SessionRepository;
import io.pickoff.app.match.repository.MatchCacheRepository;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

/** Opt-in comparison of identical HTTP workloads on the local writer and cache. */
@EnabledIfEnvironmentVariable(named = "PICKOFF_BENCHMARK", matches = "true")
@Tag("mysql")
@Testcontainers
@ActiveProfiles("contract")
@SpringBootTest(classes = PickoffApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(locations = "classpath:application-contract.properties")
class BackendHttpPerformanceTest {
    private static final int REQUESTS = 400;
    private static final int RATE = 40;
    private static final int FIXTURES = 10;
    private static final int MEMBERS = FIXTURES + REQUESTS * 60 / 100;
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String TOKEN = "benchmark-csrf";
    @Container static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");
    @Container static final GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8.1")
            .withExposedPorts(6379);
    @Autowired JdbcTemplate db;
    @Autowired SessionRepository sessions;
    @Autowired MatchCacheRepository cache;
    @Autowired MeterRegistry meters;
    @Value("${local.server.port}") int port;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", mysql::getJdbcUrl);
        properties.add("spring.datasource.username", mysql::getUsername);
        properties.add("spring.datasource.password", mysql::getPassword);
        properties.add("spring.data.redis.host", valkey::getHost);
        properties.add("spring.data.redis.port", () -> valkey.getMappedPort(6379));
        properties.add("spring.data.redis.username", () -> "");
        properties.add("spring.data.redis.password", () -> "");
        properties.add("spring.data.redis.ssl.enabled", () -> false);
    }

    @BeforeAll
    static void migrate() {
        var source = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
        Flyway.configure().dataSource(source).load().migrate();
    }

    @Test
    void comparePublicReadsAndEligibleWrites() throws Exception {
        seedMembersAndMatches();
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).build()) {
            for (var scenario : List.of(new Scenario("read", 20, 25), new Scenario("contention", 60, 80))) {
                for (int round = 0; round <= 3; round++) {
                    var date = resetRound(client);
                    var calendar = "/fixtures?date=" + date;
                    var keys = new HashSet<MatchCacheRepository.Key<?>>();
                    keys.add(new MatchCacheRepository.ActiveLeagues());
                    keys.add(new MatchCacheRepository.TeamName(BigInteger.ONE));
                    keys.add(new MatchCacheRepository.TeamName(BigInteger.TWO));
                    db.queryForList("SELECT league_id FROM leagues WHERE enabled", BigInteger.class)
                            .forEach(id -> keys.add(new MatchCacheRepository.Calendar(id, date)));
                    cache.evict(keys);
                    var fallback = meters.get("pickoff.fixture.db.fallbacks").counter();
                    double before = fallback.count();
                    var cold = measure(client, read(calendar));
                    assertEquals(200, cold.status());
                    System.out.printf(Locale.ROOT, "PICKOFF_COLD %s %d %.3f %.0f%n", scenario.name(), round,
                            cold.nanos() / 1e6, fallback.count() - before);

                    var calls = workload(scenario, calendar, round == 0 ? 100 : REQUESTS);
                    var samples = new ArrayList<Sample>();
                    long selectsBefore = serverSelects();
                    long start;
                    long elapsed;
                    try (var clients = Executors.newFixedThreadPool(12)) {
                        List<Future<Sample>> pending = new ArrayList<>();
                        start = System.nanoTime();
                        for (int i = 0; i < calls.size(); i++) {
                            var call = calls.get(i);
                            long due = start + i * TimeUnit.SECONDS.toNanos(1) / RATE;
                            TimeUnit.NANOSECONDS.sleep(due - System.nanoTime());
                            pending.add(clients.submit(() -> measure(client, call)));
                        }
                        for (var future : pending) samples.add(future.get());
                        elapsed = System.nanoTime() - start;
                    }
                    System.out.printf(Locale.ROOT, "PICKOFF_SQL %s %d %d%n", scenario.name(), round,
                            serverSelects() - selectsBefore);
                    writeSamples(scenario, round, samples);
                    double throughput = samples.size() * 1e9 / elapsed;
                    for (var kind : List.of("all", "read", "new", "replay")) {
                        var group = samples.stream().filter(s -> kind.equals("all") || s.kind().equals(kind)).toList();
                        var times = group.stream().mapToLong(Sample::nanos).sorted().toArray();
                        long errors = group.stream().filter(s -> !s.ok()).count();
                        long timeouts = group.stream().filter(s -> s.status() == -1).count();
                        double p95 = times[(int) Math.ceil(times.length * 0.95) - 1] / 1e6;
                        System.out.printf(Locale.ROOT, "PICKOFF_HTTP %s %d %s %d %.3f %.3f %d %d%n",
                                scenario.name(), round, kind, group.size(), throughput, p95, errors, timeouts);
                    }
                    assertTrue(samples.stream().allMatch(Sample::ok),
                            () -> "Unexpected responses: " + samples.stream().filter(s -> !s.ok()).limit(5).toList());
                    int created = FIXTURES + (int) calls.stream().filter(c -> c.kind().equals("new")).count();
                    assertEquals(created, db.queryForObject("SELECT COUNT(*) FROM predictions", Integer.class));
                    assertEquals(created, db.queryForObject(
                            "SELECT COUNT(*) FROM point_entries WHERE entry_kind='STAKE'", Integer.class));
                    assertEquals(0, db.queryForObject("""
                            SELECT COUNT(*) FROM point_wallets w WHERE balance <> 1000 - 101 *
                            (SELECT COUNT(*) FROM predictions p WHERE p.member_id=w.member_id)
                            """, Integer.class));
                }
            }
        }
    }

    private long serverSelects() {
        return db.queryForObject("SHOW GLOBAL STATUS LIKE 'Com_select'", (row, index) -> row.getLong(2));
    }

    private static void writeSamples(Scenario scenario, int round, List<Sample> samples) throws IOException {
        var dir = Files.createDirectories(Path.of("build", "reports", "pickoff-performance"));
        try (var out = Files.newBufferedWriter(dir.resolve(scenario.name() + "-" + round + ".csv"))) {
            out.write("kind,status,ok,latency_ns");
            out.newLine();
            for (var sample : samples) {
                out.write(sample.kind() + "," + sample.status() + "," + sample.ok() + "," + sample.nanos());
                out.newLine();
            }
        }
    }

    private void seedMembersAndMatches() {
        List<Object[]> members = new ArrayList<>();
        for (int id = 1; id <= MEMBERS; id++) {
            members.add(new Object[]{id, "member-" + id});
            assertTrue(sessions.createSessionIfAbsent("bench-" + id,
                    new SessionPrincipal(new MemberId(BigInteger.valueOf(id)), TOKEN)));
        }
        db.batchUpdate("INSERT INTO members(member_id,oidc_issuer,oidc_subject,created_at_utc) VALUES (?,'bench',?,UTC_TIMESTAMP(6))", members);
        db.update("INSERT INTO point_wallets(member_id,balance,updated_at_utc) SELECT member_id,1000,UTC_TIMESTAMP(6) FROM members");
        db.update("INSERT INTO point_entries(member_id,entry_kind,delta_points,created_at_utc) SELECT member_id,'SIGNUP',1000,UTC_TIMESTAMP(6) FROM members");
        db.update("""
                INSERT INTO teams(team_id,sport_code,src_team_id,name,observed_at_utc)
                VALUES (1,'soccer','1','Home',UTC_TIMESTAMP(6)),(2,'soccer','2','Away',UTC_TIMESTAMP(6))
                """);
        for (int id = 1; id <= FIXTURES; id++) {
            db.update("""
                    INSERT INTO fixtures(fixture_id,league_id,sport_code,season_key,home_team_id,away_team_id,phase,schedule_obs_utc)
                    SELECT ?,league_id,'soccer','bench',1,2,'SCHEDULED',UTC_TIMESTAMP(6) FROM leagues WHERE src_league_id='3037'
                    """, id);
            db.update("INSERT INTO prediction_rounds(fixture_id,round_no,created_at_utc) VALUES (?,1,UTC_TIMESTAMP(6))", id);
            db.update("""
                    INSERT INTO fixture_markets(fixture_id,round_no,selection_rule,result_basis,market_key,
                        availability,home_odds,draw_odds,away_odds,bookmaker_key,bookmaker_name,
                        quote_checked_at_utc,published_at_utc,odds_obs_utc,odds_source)
                    VALUES (?,1,'THREE_WAY','REGULATION','1834','OPEN',2.55,3.2,2.8,'desk','Desk',
                        UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),'STATPAL')
                    """, id);
            db.update("INSERT INTO fixture_tracking(fixture_id) VALUES (?)", id);
        }
    }

    private LocalDate resetRound(HttpClient client) throws Exception {
        db.update("DELETE FROM point_entries WHERE entry_kind='STAKE'");
        db.update("DELETE FROM predictions");
        db.update("UPDATE point_wallets SET balance=1000");
        var kickoff = Instant.now().plus(Duration.ofHours(2)).truncatedTo(ChronoUnit.SECONDS);
        var utc = LocalDateTime.ofInstant(kickoff, ZoneOffset.UTC);
        db.update("UPDATE fixtures SET starts_at_utc=?,source_date=?", utc, utc.toLocalDate());
        db.update("UPDATE prediction_rounds SET base_starts_at_utc=?,opens_at_utc=?", utc, utc.minusDays(1));
        db.update("UPDATE fixture_markets SET closes_at_utc=?", utc.minusMinutes(5));
        for (int id = 1; id <= FIXTURES; id++) assertEquals(201, measure(client, write(id, id, false)).status());
        return LocalDate.ofInstant(kickoff, KST);
    }

    private List<Call> workload(Scenario scenario, String calendar, int size) {
        int writes = size * scenario.submitPercent() / 100;
        List<Call> calls = new ArrayList<>();
        for (int i = 0; i < writes; i++) {
            int fixture = target(i, writes, scenario.hotPercent());
            boolean replay = i % 10 == 9;
            calls.add(write(fixture, replay ? fixture : FIXTURES + i + 1, replay));
        }
        int details = (size - writes) / 2;
        for (int i = 0; i < details; i++) {
            calls.add(read("/fixtures/" + target(i, details, scenario.hotPercent())));
            calls.add(read(calendar));
        }
        Collections.shuffle(calls, new Random(20261210));
        return calls;
    }

    private static int target(int ordinal, int count, int hotPercent) {
        return ordinal < count * hotPercent / 100 ? 1 : 2 + ordinal % (FIXTURES - 1);
    }

    private Call read(String path) {
        return new Call("read", 200, request(path).GET().build());
    }

    private Call write(int fixture, int member, boolean replay) {
        var request = request("/fixtures/" + fixture + "/prediction")
                .header("Cookie", "__Host-session=bench-" + member)
                .header("Origin", "https://app.example.test").header("X-CSRF-Token", TOKEN)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"side\":\"HOME\",\"stakePoints\":101}")).build();
        return new Call(replay ? "replay" : "new", replay ? 200 : 201, request);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + path))
                .timeout(Duration.ofSeconds(5));
    }

    private static Sample measure(HttpClient client, Call call) throws InterruptedException {
        long start = System.nanoTime();
        int status;
        try {
            status = client.send(call.request(), HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (HttpTimeoutException timeout) {
            status = -1;
        } catch (IOException failure) {
            status = -2;
        }
        return new Sample(call.kind(), status, status == call.expected(), System.nanoTime() - start);
    }

    private record Scenario(String name, int submitPercent, int hotPercent) {}
    private record Call(String kind, int expected, HttpRequest request) {}
    private record Sample(String kind, int status, boolean ok, long nanos) {}
}
