package io.pickoff.app.feed.client;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.feed.FeedJob;
import io.pickoff.app.feed.FeedProperties;
import io.pickoff.app.feed.FeedScope;
import io.pickoff.app.feed.repository.FeedCacheRepository;
import io.pickoff.app.feed.service.FeedService;
import io.pickoff.app.match.CollectionTargets;
import io.pickoff.app.match.FeedObservation;
import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.RoundDecided;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.ScheduleObservation;
import io.pickoff.app.match.repository.MatchRepository;
import io.pickoff.app.match.repository.RoundRepository;
import io.pickoff.app.match.service.MatchService;
import io.pickoff.app.runtime.serve.ServeProperties;
import io.pickoff.app.runtime.worker.TrackedFeedPod;

import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import javax.sql.DataSource;

@Tag("mysql")
@Testcontainers
@SpringJUnitConfig(HourlyFeedWorkerIntegrationTest.Writer.class)
class HourlyFeedWorkerIntegrationTest {
    @Container static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");
    @Container static final GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8.1").withExposedPorts(6379);
    static final List<String> LEAGUES = List.of("3037", "3232", "3062", "3102", "3115", "2838");
    static final JsonMapper JSON = JsonMapper.builder().build();
    static LettuceConnectionFactory onprem, eks;

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class Writer {
        @Bean(destroyMethod = "close") HikariDataSource dataSource() {
            var db = new HikariDataSource();
            db.setJdbcUrl(mysql.getJdbcUrl());
            db.setUsername(mysql.getUsername());
            db.setPassword(mysql.getPassword());
            db.setMaximumPoolSize(8);
            return db;
        }
        @Bean PlatformTransactionManager transactionManager(DataSource db) { return new DataSourceTransactionManager(db); }
        @Bean JdbcTemplate jdbc(DataSource db) { return new JdbcTemplate(db); }
        @Bean MatchRepository matchRepository(DataSource db) { return spy(new MatchRepository(JdbcClient.create(db))); }

        @Bean
        DecisionEvents decisionEvents() {
            return new DecisionEvents();
        }

        @Bean
        MatchService matchService(
                MatchRepository repository, DataSource db, ApplicationEventPublisher events) {
            return spy(
                    new MatchService(
                            repository,
                            null,
                            new RoundRepository(JdbcClient.create(db)),
                            null,
                            null,
                            null,
                            events));
        }
    }

    static class DecisionEvents {
        final List<RoundKey> committed = new java.util.concurrent.CopyOnWriteArrayList<>();

        @TransactionalEventListener
        public void afterCommit(RoundDecided event) {
            committed.add(event.round());
        }
    }

    @Autowired DecisionEvents events;
    @Autowired JdbcTemplate sql;
    @Autowired MatchRepository repository;
    @Autowired MatchService matches;
    MatchRepository observed;
    MatchService matchTarget;
    final FeedProperties properties = new FeedProperties(UUID.randomUUID().toString(), "test", "local-only");
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final List<CloseableHttpClient> transports = new ArrayList<>();
    final List<TrackedFeedPod> pods = new ArrayList<>();
    final Map<String, Integer> requests = new ConcurrentHashMap<>();
    final Map<String, Integer> previewRequests = new ConcurrentHashMap<>();
    volatile Function<URI, PreviewResponses.Reply> previewReply = PreviewResponses::forRequest;
    volatile Function<String, String> rows = league -> "[]";
    HttpServer server;
    Instant hour;
    Instant firstTick;

    @BeforeAll static void connect(@Autowired DataSource db) {
        Flyway.configure().dataSource(db).load().migrate();
        onprem = redisConnection();
        eks = redisConnection();
    }

    static LettuceConnectionFactory redisConnection() {
        var factory = new LettuceConnectionFactory(valkey.getHost(), valkey.getMappedPort(6379));
        factory.afterPropertiesSet();
        return factory;
    }

    @AfterAll static void disconnect() {
        onprem.destroy();
        eks.destroy();
    }

    @BeforeEach void prepare() throws Exception {
        observed = AopTestUtils.getUltimateTargetObject(repository);
        matchTarget = AopTestUtils.getUltimateTargetObject(matches);
        reset(observed, matchTarget);
        events.committed.clear();
        for (String table :
                List.of(
                        "fixture_reviews",
                        "predictions",
                        "point_wallets",
                        "members",
                        "fixture_preview_tasks",
                        "fixture_preview_sections",
                        "fixture_results",
                        "fixture_source_ids",
                        "fixture_tracking",
                        "fixture_markets",
                        "prediction_rounds",
                        "fixtures",
                        "teams")) {
            sql.update("DELETE FROM " + table);
        }
        sql.update("UPDATE leagues SET enabled=(sport_code='soccer') WHERE origin='STATPAL'");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v2/soccer/", exchange -> {
            try (exchange) {
                URI uri = exchange.getRequestURI();
                String endpoint = uri.getPath().substring(uri.getPath().lastIndexOf('/') + 1);
                if (!endpoint.equals("matches")) {
                    previewRequests.merge(endpoint, 1, Integer::sum);
                    var reply = previewReply.apply(uri);
                    byte[] bytes = reply.body().getBytes(UTF_8);
                    exchange.sendResponseHeaders(reply.status(), bytes.length);
                    exchange.getResponseBody().write(bytes);
                    return;
                }
                String league = exchange.getRequestURI().getPath().split("/")[5];
                requests.merge(league, 1, Integer::sum);
                byte[] body = """
                        {"matches":{"tournament":{"id":"%s","season":"2026","match":%s}}}
                        """.formatted(league, rows.apply(league)).getBytes(UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        // 실제 Valkey와 writer의 현재 정각에 전송하고, 같은 정각 안에서 워커의 15초 탐색만 앞당긴다.
        Instant now = Instant.now();
        Instant next = now.truncatedTo(ChronoUnit.HOURS).plusSeconds(3600);
        if (Duration.between(now, next).compareTo(Duration.ofSeconds(55)) < 0) {
            Thread.sleep(Duration.between(now, next).plusMillis(30));
        }
        now = Instant.now();
        hour = now.truncatedTo(ChronoUnit.HOURS);
        firstTick = Instant.ofEpochSecond(Math.floorDiv(now.getEpochSecond(), 15) * 15);
    }

    @AfterEach void stop() throws IOException {
        for (var pod : pods) pod.close();
        server.stop(0);
        for (var transport : transports) transport.close();
        meters.close();
    }

    FeedCacheRepository cache(LettuceConnectionFactory factory, String site) {
        return new FeedCacheRepository(new StringRedisTemplate(factory), properties, site);
    }

    record Site(TrackedFeedPod pod, FeedService service) {}

    Site site(FeedCacheRepository cache, String name) {
        var settings = new ServeProperties(name, "local", 9, 3, 3);
        var config = new StatPalHttpConfiguration();
        var transport = config.statPalTransport(properties, settings, meters);
        transports.add(transport);
        var http = config.statPalHttp(RestClient.builder(), transport).mutate()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
        var service = spy(new FeedService(new StatPalClient(http, JSON, settings, meters), cache, matches));
        var pod = new TrackedFeedPod(service);
        pods.add(pod);
        return new Site(pod, service);
    }

    void onlyEpl() {
        sql.update("UPDATE leagues SET enabled=false WHERE origin='STATPAL' AND src_league_id<>'3037'");
    }

    void waiter(int id, String league, String season, Instant due) {
        sql.update("""
                INSERT INTO fixtures (fixture_id,league_id,sport_code,season_key,phase,schedule_obs_utc)
                SELECT ?,league_id,'soccer',?,'SCHEDULED',UTC_TIMESTAMP(6) FROM leagues WHERE src_league_id=?
                """, id, season, league);
        sql.update("INSERT INTO prediction_rounds(fixture_id,round_no,created_at_utc) VALUES (?,1,UTC_TIMESTAMP(6))", id);
        sql.update("""
                INSERT INTO fixture_markets(fixture_id,selection_rule,result_basis,market_key,closes_at_utc)
                VALUES (?,'THREE_WAY','REGULATION','1834','2090-01-01 11:55:00')
                """, id);
        sql.update("""
                INSERT INTO fixture_tracking(fixture_id,detail_step,detail_reason,next_detail_at_utc)
                VALUES (?,'WAIT_HOUR','MISSING_MATCH',?)
                """, id, LocalDateTime.ofInstant(due, ZoneOffset.UTC));
    }

    String state(int id) {
        return sql.queryForObject("SELECT detail_step FROM fixture_tracking WHERE fixture_id=?", String.class, id);
    }

    Instant deadline(int id) {
        return sql.queryForObject("SELECT next_detail_at_utc FROM fixture_tracking WHERE fixture_id=?", LocalDateTime.class, id)
                .toInstant(ZoneOffset.UTC);
    }

    FeedJob epl() { return new FeedJob(new FeedScope.Schedule("3037"), hour, List.of()); }

    void scheduledFixture(int id, Instant kickoff) {
        waiter(id, "3037", "2026", hour);
        int home = id * 10 + 1, away = id * 10 + 2;
        for (int team : List.of(home, away)) {
            sql.update("INSERT INTO teams(team_id,sport_code,src_team_id,name,observed_at_utc) VALUES (?,'soccer',?,?,UTC_TIMESTAMP(6))",
                    team, String.valueOf(team), "Team " + team);
        }
        sql.update("""
                UPDATE fixtures SET home_team_id=?,away_team_id=?,stage_key='regular',source_date=?,starts_at_utc=?,
                    schedule_obs_utc=UTC_TIMESTAMP(6)-INTERVAL 2 DAY WHERE fixture_id=?
                """, home, away, LocalDate.ofInstant(kickoff, ZoneOffset.UTC), utc(kickoff), id);
        sql.update("UPDATE prediction_rounds SET created_at_utc=UTC_TIMESTAMP(6)-INTERVAL 2 DAY WHERE fixture_id=?", id);
        sql.update("UPDATE fixture_markets SET closes_at_utc=? WHERE fixture_id=?", utc(kickoff.minusSeconds(300)), id);
        sql.update("INSERT INTO fixture_source_ids VALUES (?,'MAIN',?)", id, String.valueOf(id));
        sql.update(
                "UPDATE fixture_tracking SET detail_step='IDLE',detail_reason=NULL,next_detail_at_utc=NULL WHERE fixture_id=?",
                id);
    }

    void placePrediction(int id) {
        sql.update(
                "INSERT INTO members(oidc_issuer,oidc_subject,created_at_utc) VALUES('local',?,UTC_TIMESTAMP(6))",
                "p" + id);
        long member =
                sql.queryForObject(
                        "SELECT member_id FROM members WHERE oidc_subject=?", Long.class, "p" + id);
        sql.update("INSERT INTO point_wallets VALUES(?,999,UTC_TIMESTAMP(6))", member);
        sql.update(
                """
                INSERT INTO predictions(member_id,fixture_id,selection_rule,picked_side,stake_points,placed_at_utc)
                VALUES(?,?,'THREE_WAY','DRAW',1,UTC_TIMESTAMP(6))
                """,
                member,
                id);
    }

    static String trackingRow(int id, LocalDate date, String status, String homeFt, String awayFt) {
        return """
                {"main_id":"%d","date":"%s","time":"13:00","status":"%s","home":{"id":"%d","goals":"3"},
                 "away":{"id":"%d","goals":2},"ft":{"home_goals":%s,"away_goals":%s},
                 "penalties":{"home_goals":5,"away_goals":3},"match_context":{"team_lineups":false}}
                """
                .formatted(
                        id,
                        date.format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.uuuu")),
                        status,
                        id * 10 + 1,
                        id * 10 + 2,
                        homeFt,
                        awayFt);
    }

    @Test
    void aNewerFixtureEditionCannotPreventItsNeighbourFromReplayingSharedDetail() throws Exception {
        onlyEpl();
        var kick = Instant.now().minusSeconds(600);
        var day = LocalDate.ofInstant(kick, ZoneOffset.UTC);
        scheduledFixture(1, kick);
        scheduledFixture(2, kick);
        previewReply =
                uri ->
                        new PreviewResponses.Reply(
                                200,
                                "{\"match-stats\":{\"tournament\":{\"id\":\"3037\",\"matches\":["
                                        + trackingRow(1, day, "Full-time", "0", "0")
                                        + ","
                                        + trackingRow(2, day, "Full-time", "1", "0")
                                        + "]}}}");
        var owner = spy(cache(onprem, "onprem"));
        doAnswer(
                        call -> {
                            boolean saved = (boolean) call.callRealMethod();
                            if (saved
                                    && ((FeedJob) call.getArgument(0)).scope()
                                            instanceof FeedScope.Detail)
                                throw new IllegalStateException("수신 뒤 종료");
                            return saved;
                        })
                .when(owner)
                .completeIfOwned(any(), anyString(), any());
        var first = site(owner, "onprem");
        var slot = sendSlot(null);
        first.pod().tick(slot);
        first.pod().awaitIdle();
        first.pod().close();
        var shared = cache(eks, "eks");
        var raw =
                shared.findReusable(new FeedJob(new FeedScope.Detail("3037", day), slot, List.of()))
                        .orElseThrow();
        sql.update(
                "UPDATE fixtures SET schedule_obs_utc=? WHERE fixture_id=2",
                utc(raw.request().checkedAt().plusNanos(1000)));
        var replacement = site(shared, "eks");
        var job =
                replacement.service().findDue(Instant.now()).stream()
                        .filter(t -> t.scope() instanceof FeedScope.Detail)
                        .findFirst()
                        .orElseThrow();
        assertEquals(2, job.targets().size());
        assertEquals(FeedService.Outcome.REUSED, replacement.service().collectDue(job));
        assertEquals(
                List.of(1),
                sql.queryForList("SELECT fixture_id FROM fixture_results", Integer.class));
        assertEquals("DUE", state(2));
        assertEquals(1, previewRequests.get("stats"));
    }

    @Test
    void replacementReplaysCommittedDetail404WithoutANewGetAndFreshReservationsIgnoreIt()
            throws Exception {
        onlyEpl();
        Instant kickoff = Instant.now().minusSeconds(600);
        scheduledFixture(1, kickoff);
        previewReply = uri -> new PreviewResponses.Reply(404, "");
        var owner = spy(cache(onprem, "onprem"));
        doAnswer(
                        call -> {
                            boolean saved = (boolean) call.callRealMethod();
                            if (saved
                                    && ((FeedJob) call.getArgument(0)).scope()
                                            instanceof FeedScope.Detail)
                                throw new IllegalStateException("원본 저장 후 중단");
                            return saved;
                        })
                .when(owner)
                .completeIfOwned(any(), anyString(), any());
        var a = site(owner, "onprem");
        Instant slot = sendSlot(null);
        a.pod().tick(slot);
        a.pod().awaitIdle();
        a.pod().close();
        assertEquals(1, previewRequests.get("stats"));
        assertEquals("DUE", state(1));
        var shared = cache(eks, "eks");
        var b = site(shared, "eks");
        var job =
                b.service().findDue(Instant.now()).stream()
                        .filter(j -> j.scope() instanceof FeedScope.Detail)
                        .findFirst()
                        .orElseThrow();
        var source = shared.findReusable(job).orElseThrow();
        assertEquals(404, source.sourceStatus());
        assertNull(source.data());
        b.pod().recover(slot);
        b.pod().awaitIdle();
        assertEquals("WAIT_HOUR", state(1));
        String stored =
                sql.queryForObject(
                        "SELECT JSON_UNQUOTE(JSON_EXTRACT(evidence,'$.observation.request.requestId')) FROM fixture_tracking WHERE fixture_id=1",
                        String.class);
        assertEquals(source.request().requestId(), stored);
        assertEquals(1, previewRequests.get("stats"));
        Instant next = sendSlot(slot);
        sql.update(
                "UPDATE fixture_tracking SET detail_step='DUE_RECHECK',next_detail_at_utc=? WHERE fixture_id=1",
                utc(next));
        b.pod().tick(next);
        b.pod().awaitIdle();
        assertEquals(2, previewRequests.get("stats"));
        assertEquals("REVIEW", state(1));
        assertEquals(1, sql.queryForObject("SELECT COUNT(*) FROM fixture_reviews", Integer.class));
    }

    @Test
    void recoveryCrossesFailedHundredthRowAndReplacementPodsOpenOnlyOneReview() throws Exception {
        for (int id = 1; id <= 102; id++) waiter(id, "3037", "2026", hour.plusSeconds(3600));
        sql.update(
                "UPDATE prediction_rounds SET result_hold_since_utc=UTC_TIMESTAMP(6)-INTERVAL 25 HOUR");
        // 재시작 시 정각 수집이 생기지 않도록 리그를 비활성화한다. 보류 복구는 여전히 writer를 읽어야 한다.
        sql.update("UPDATE leagues SET enabled=false");
        var failed = new RoundKey(new FixtureId(BigInteger.valueOf(100)), 1);
        doThrow(new org.springframework.dao.TransientDataAccessResourceException("건별 장애"))
                .doCallRealMethod()
                .when(matchTarget)
                .openDueHold(failed);
        var client = mock(StatPalClient.class);
        var shared = mock(FeedCacheRepository.class);
        var service = new FeedService(client, shared, matches);
        service.recoverDueHolds();
        assertEquals(
                101, sql.queryForObject("SELECT COUNT(*) FROM fixture_reviews", Integer.class));
        assertEquals(
                1,
                sql.queryForObject(
                        "SELECT COUNT(*) FROM fixture_reviews WHERE fixture_id=102",
                        Integer.class));
        assertEquals(
                0,
                sql.queryForObject(
                        "SELECT COUNT(*) FROM fixture_reviews WHERE fixture_id=100",
                        Integer.class));
        try (var onpremPod = new TrackedFeedPod(service);
                var eksPod = new TrackedFeedPod(service)) {
            onpremPod.recover(firstTick.plusSeconds(300));
            eksPod.recover(firstTick.plusSeconds(300));
            onpremPod.awaitIdle();
            eksPod.awaitIdle();
        }
        assertEquals(
                102, sql.queryForObject("SELECT COUNT(*) FROM fixture_reviews", Integer.class));
        assertEquals(
                102,
                sql.queryForObject(
                        "SELECT COUNT(DISTINCT open_fixture_id) FROM fixture_reviews",
                        Integer.class));
        assertEquals(
                0,
                sql.queryForObject(
                        "SELECT COUNT(*) FROM prediction_rounds WHERE reason IS NOT NULL",
                        Integer.class));
        assertTrue(events.committed.isEmpty());
        verifyNoInteractions(client, shared);
    }

    @Test
    void twoSitesShareLiveAndOfficialDetailAndEmitOneCommittedDecisionForEachRound()
            throws Exception {
        onlyEpl();
        Instant kickoff = Instant.now().minusSeconds(75);
        LocalDate day = LocalDate.ofInstant(kickoff, ZoneOffset.UTC);
        scheduledFixture(1, kickoff);
        scheduledFixture(2, kickoff);
        placePrediction(2);
        String first = trackingRow(1, day, "AET", "1", "0");
        String second = trackingRow(2, day, "FT", "0", "0");
        String detailPath = "/api/v2/soccer/leagues/3037/matches/stats";
        var days = new java.util.concurrent.CopyOnWriteArrayList<String>();
        previewReply =
                uri -> {
                    if (uri.getPath().endsWith("/live"))
                        return new PreviewResponses.Reply(
                                200,
                                "{\"live_matches\":{\"updated_ts\":"
                                        + Instant.now().getEpochSecond()
                                        + ",\"league\":[{\"id\":\"3037\",\"match\":["
                                        + first
                                        + ","
                                        + second
                                        + "]}]}}");
                    if (uri.getPath().equals(detailPath)) {
                        days.add(uri.getQuery().split("&")[0]);
                        return new PreviewResponses.Reply(
                                200,
                                "{\"match-stats\":{\"tournament\":{\"id\":\"3037\",\"matches\":"
                                        + second.replace("\"FT\"", "\"Full-time\"")
                                        + "}}}");
                    }
                    throw new AssertionError(uri.getPath());
                };
        var a = site(cache(onprem, "onprem"), "onprem");
        var b = site(cache(eks, "eks"), "eks");
        Instant slot = sendSlot(null);
        tickBoth(slot, a, b);
        assertEquals(1, previewRequests.get("live"));
        assertEquals(
                "HOME",
                sql.queryForObject(
                        "SELECT winner FROM fixture_results WHERE fixture_id=1", String.class));
        assertEquals("DUE", state(2));
        assertEquals(
                1,
                sql.queryForObject(
                        "SELECT COUNT(*) FROM prediction_rounds WHERE fixture_id=2 AND candidate IS NOT NULL AND reason IS NULL",
                        Integer.class));
        assertEquals(List.of(new RoundKey(new FixtureId(BigInteger.ONE), 1)), events.committed);
        Instant confirmation = sendSlot(slot);
        tickBoth(confirmation, a, b);
        assertEquals(Map.of("live", 1, "stats", 1), previewRequests);
        assertEquals(
                List.of(
                        "date="
                                + day.format(
                                        java.time.format.DateTimeFormatter.ofPattern(
                                                "dd.MM.uuuu"))),
                days);
        assertEquals(
                "DRAW",
                sql.queryForObject(
                        "SELECT winner FROM fixture_results WHERE fixture_id=2", String.class));
        assertEquals(
                "NORMAL",
                sql.queryForObject(
                        "SELECT reason FROM prediction_rounds WHERE fixture_id=2", String.class));
        assertEquals(2, events.committed.size());
        var candidates =
                new io.pickoff.app.prediction.repository.PredictionRepository(
                        JdbcClient.create(sql));
        var settlements =
                spy(
                        new io.pickoff.app.prediction.service.SettlementService(
                                null, null, candidates));
        doReturn(null).when(settlements).settleOne(any());
        var replacement = site(cache(eks, "eks"), "eks");
        replacement.pod().recoverSettlements(settlements);
        replacement.pod().recover(confirmation);
        replacement.pod().awaitIdle();
        assertEquals(2, events.committed.size());
        var pending = candidates.findCandidates(null, null, 100);
        assertEquals(1, pending.size());
        assertEquals(new RoundKey(new FixtureId(BigInteger.TWO), 1), pending.getFirst().round());
        verify(settlements, timeout(5000)).settleOne(pending.getFirst());
        assertTrue(
                candidates
                        .findCandidates(
                                null,
                                new io.pickoff.app.prediction.SettlementCandidate.Position(
                                        pending.getFirst().round().fixtureId(),
                                        pending.getFirst().predictionId()),
                                100)
                        .isEmpty());
        assertEquals(Map.of("live", 1, "stats", 1), previewRequests);
    }

    private static LocalDateTime utc(Instant instant) { return LocalDateTime.ofInstant(instant, ZoneOffset.UTC); }

    private static Instant sendSlot(Instant previous) throws InterruptedException {
        Instant now = Instant.now();
        Instant slot = Instant.ofEpochSecond(Math.floorDiv(now.getEpochSecond(), 15) * 15);
        if (slot.equals(previous) || Duration.between(slot, now).toMillis() > 4500) {
            slot = slot.plusSeconds(15);
            Thread.sleep(Duration.between(now, slot).plusMillis(50));
        }
        return slot;
    }

    private static void tickBoth(Instant slot, Site first, Site second) throws Exception {
        first.pod().tick(slot);
        second.pod().tick(slot);
        first.pod().awaitIdle();
        second.pod().awaitIdle();
    }

    @Test void fourFixturesThroughFourStagesShareTwentyTwoPreviewGetsAndPublishRealRows() throws Exception {
        onlyEpl();
        Instant kickoff = Instant.now().plusSeconds(86400).truncatedTo(ChronoUnit.SECONDS);
        for (int id = 1; id <= 4; id++) scheduledFixture(id, kickoff);
        var first = site(cache(onprem, "onprem"), "onprem");
        var second = site(cache(eks, "eks"), "eks");
        var redis = new StringRedisTemplate(onprem);
        String prefix = "src:{" + properties.accountAlias() + "}:test:raw:";
        Instant slot = null;
        int[] leads = {86400, 7200, 3600, 1800};
        int[] completed = {12, 24, 32, 40};
        for (int i = 0; i < leads.length; i++) {
            // 24시간 일정을 앞당긴다. 탐색의 기준 시각과 해당 간격에 만료되는 원본만 조절한다.
            // 실제 GET 슬롯·Valkey 소유권·요청 예산·writer 게시 시각은 두 Pod의 실제 시계를 쓴다.
            Instant phase = kickoff.minusSeconds(leads[i]);
            doAnswer(call -> repository.findCollectionTargets(phase)).when(matchTarget).findCollectionTargets(any());
            if (i == 1) redis.delete(prefix + "standings:soccer:3037:2026");
            if (i > 0) redis.delete(prefix + "odds:soccer:3037");
            slot = sendSlot(slot);
            tickBoth(slot, first, second);
            assertEquals(completed[i], sql.queryForObject("SELECT COUNT(*) FROM fixture_preview_tasks WHERE completed_at_utc IS NOT NULL", Integer.class),
                    "lead=" + leads[i] + ", wire=" + previewRequests);
        }
        assertEquals(Map.of("standings", 2, "head-to-head", 4, "team-lineups", 12, "prematch", 4), previewRequests);
        assertEquals(8, sql.queryForObject("SELECT COUNT(*) FROM fixture_preview_sections WHERE display_state='AVAILABLE'", Integer.class));
        assertEquals(4, sql.queryForObject("SELECT COUNT(*) FROM fixture_preview_sections WHERE display_state='PROJECTED' AND payload->>'$.home.formation'='4-4-2'", Integer.class));
        assertEquals(4, sql.queryForObject("""
                SELECT COUNT(*) FROM fixture_markets WHERE availability='OPEN' AND home_odds=1.234567 AND draw_odds=3.4 AND away_odds=2.7
                  AND bookmaker_key='1849' AND odds_source='STATPAL' AND quoted_at_utc<quote_checked_at_utc AND quote_checked_at_utc<=published_at_utc
                """, Integer.class));
        assertEquals(22, sql.queryForObject("SELECT COUNT(DISTINCT request_id) FROM fixture_preview_tasks", Integer.class));
        assertTrue(first.service().findDue(slot).stream().allMatch(j -> j.scope() instanceof FeedScope.Schedule));
    }

    @Test void freshLiveHintSkipsEarlyLineupAndTheFinalReservationStillSendsItsOwnGet() throws Exception {
        onlyEpl();
        Instant kickoff = Instant.now().plusSeconds(7000).truncatedTo(ChronoUnit.SECONDS);
        scheduledFixture(1, kickoff);
        var firstCache = cache(onprem, "onprem");
        var early = site(firstCache, "onprem");
        Instant slot = sendSlot(null);
        var live = new FeedJob(new FeedScope.Live(), slot, List.of());
        Instant now = matches.readWriterTime();
        var liveSource = new ObservedFixture.Request(ObservedFixture.Endpoint.LIVE, "known-live", null, null, now, now, null);
        var match = Map.of("main_id", "1", "home", Map.of("id", "11"), "away", Map.of("id", "12"), "match_context", Map.of("team_lineups", false));
        var body = Map.of("live_matches", Map.of("updated_ts", now.getEpochSecond(), "league", Map.of("id", "3037", "match", match)));
        assertEquals(FeedCacheRepository.Claim.ACQUIRED, firstCache.acquire(live, "live-owner"));
        assertTrue(firstCache.completeIfOwned(live, "live-owner", new io.pickoff.app.feed.SharedFeed(live.scope(), slot, liveSource, 200, JSON.valueToTree(body))));
        early.pod().tick(slot);
        early.pod().awaitIdle();
        assertFalse(previewRequests.containsKey("team-lineups"));
        assertEquals("SKIPPED", sql.queryForObject("SELECT completion FROM fixture_preview_tasks WHERE item='LINEUPS' AND request_id='known-live'", String.class));
        doAnswer(call -> repository.findCollectionTargets(kickoff.minusSeconds(1800))).when(matchTarget).findCollectionTargets(any());
        var late = site(cache(eks, "eks"), "eks");
        late.pod().tick(sendSlot(null));
        late.pod().awaitIdle();
        assertEquals(1, previewRequests.get("team-lineups"));
        assertFalse(previewRequests.containsKey("live"));
        assertEquals("PUBLISHED", sql.queryForObject("SELECT completion FROM fixture_preview_tasks WHERE item='LINEUPS' AND preview_stage='PREVIEW_30M'", String.class));
    }

    @Test void oddsFromAnUnidentifiedRowCannotBorrowAnotherRowsMatchNumber() throws Exception {
        onlyEpl();
        scheduledFixture(1, Instant.now().plusSeconds(80000).truncatedTo(ChronoUnit.SECONDS));
        var site = site(cache(onprem, "onprem"), "onprem");
        previewReply = uri -> {
            var quote = Map.of("id", "1849", "odd", List.of(Map.of("name", "Home", "value", "2"),
                    Map.of("name", "Draw", "value", "3"), Map.of("name", "Away", "value", "4")));
            var unrelated = Map.of("fallback_id_3", "unknown", "home", Map.of("id", "11"), "away", Map.of("id", "12"),
                    "odds", Map.of("id", "1834", "stop", false, "bookmaker", quote));
            var identified = Map.of("main_id", "1", "home", Map.of("id", "11"), "away", Map.of("id", "12"));
            return new PreviewResponses.Reply(200, JSON.writeValueAsString(Map.of("prematch_odds", Map.of(
                    "league", Map.of("id", "3037", "match", List.of(identified, unrelated))))));
        };
        var job = site.service().findDue(sendSlot(null)).stream().filter(j -> j.scope() instanceof FeedScope.PrematchOdds).findFirst().orElseThrow();
        site.service().collectDue(job);
        assertEquals(Map.of("prematch", 1), previewRequests);
        assertEquals("WAITING", sql.queryForObject("SELECT availability FROM fixture_markets WHERE fixture_id=1", String.class));
        assertEquals("RETAINED", sql.queryForObject("SELECT completion FROM fixture_preview_tasks WHERE item='PREMATCH_ODDS'", String.class));
        assertEquals(0, sql.queryForObject("SELECT COUNT(*) FROM fixture_source_ids WHERE source_value='unknown'", Integer.class));
    }

    @Test void oneFixturesTransactionRollsBackWithoutLosingOtherPublicationsFromTheSameGet() throws Exception {
        onlyEpl();
        Instant kickoff = Instant.now().plusSeconds(82000).truncatedTo(ChronoUnit.SECONDS);
        scheduledFixture(1, kickoff);
        scheduledFixture(2, kickoff);
        var failFirst = new AtomicBoolean(true);
        doAnswer(call -> {
            var result = call.callRealMethod();
            CollectionTargets.Target target = call.getArgument(0);
            if (target.work().item() == ObservedFixture.Endpoint.STANDINGS && target.round().fixtureId().value().equals(BigInteger.ONE)
                    && failFirst.getAndSet(false)) throw new DataAccessResourceFailureException("공개 값·완료를 함께 롤백");
            return result;
        }).when(matchTarget).finishPreview(any(), any(), anyString());
        var first = site(cache(onprem,"onprem"), "onprem");
        var replacement = site(cache(eks,"eks"), "eks");
        Instant slot = sendSlot(null);
        first.pod().tick(slot);
        first.pod().awaitIdle();
        assertEquals(List.of(2), sql.queryForList("SELECT fixture_id FROM fixture_preview_sections WHERE section_kind='STANDINGS'", Integer.class));
        assertEquals(List.of(2), sql.queryForList("SELECT fixture_id FROM fixture_preview_tasks WHERE item='STANDINGS' AND completed_at_utc IS NOT NULL", Integer.class));
        replacement.pod().recover(slot.plusSeconds(15));
        replacement.pod().awaitIdle();
        assertEquals(1, previewRequests.get("standings"));
        assertEquals(2, sql.queryForObject("SELECT COUNT(*) FROM fixture_preview_sections WHERE section_kind='STANDINGS'", Integer.class));
        assertEquals(1, sql.queryForObject("SELECT COUNT(DISTINCT request_id) FROM fixture_preview_tasks WHERE item='STANDINGS' AND completion='PUBLISHED'", Integer.class));
    }

    private void recordFinal(int id) {
        waiter(id, "3037", "2026", hour);
        sql.update("UPDATE fixtures SET home_team_id=12,away_team_id=11,phase='FINISHED' WHERE fixture_id=?", id);
        sql.update("""
                INSERT INTO fixture_results(fixture_id,decision,reason,winner,score_home,score_away,decided_at_utc,evidence)
                VALUES (?,'FINAL','NORMAL','DRAW',0,0,UTC_TIMESTAMP(6),JSON_OBJECT())
                """, id);
    }

    private FeedJob h2h(Site site, Instant slot) {
        return site.service().findDue(slot).stream().filter(job -> job.scope() instanceof FeedScope.HeadToHead).findFirst().orElseThrow();
    }

    @Test void changedFinalCountInvalidatesDiscoveryAndAnInFlightHeadToHeadBeforePublication() throws Exception {
        onlyEpl();
        scheduledFixture(1, Instant.now().plusSeconds(80000).truncatedTo(ChronoUnit.SECONDS));
        assertTrue(matches.countFinalMeetings("11", "999").isEmpty());
        var site = site(cache(onprem, "onprem"), "onprem");
        Instant slot = sendSlot(null);
        var old = h2h(site, slot);
        assertEquals(new FeedScope.HeadToHead("11", "12", 0), old.scope());
        recordFinal(91);
        assertEquals(FeedService.Outcome.DEFERRED, site.service().collectDue(old));
        assertTrue(previewRequests.isEmpty());
        var inflight = h2h(site, slot);
        assertEquals(new FeedScope.HeadToHead("11", "12", 1), inflight.scope());
        previewReply = uri -> {
            recordFinal(92);
            return PreviewResponses.forRequest(uri);
        };
        site.service().collectDue(inflight);
        assertEquals(0, sql.queryForObject("SELECT COUNT(*) FROM fixture_preview_sections WHERE section_kind='H2H'", Integer.class));
        previewReply = PreviewResponses::forRequest;
        var latest = h2h(site, sendSlot(null));
        site.service().collectDue(latest);
        assertEquals(new FeedScope.HeadToHead("11", "12", 2), latest.scope());
        assertEquals(1, sql.queryForObject("SELECT COUNT(*) FROM fixture_preview_sections WHERE section_kind='H2H' AND display_state='AVAILABLE'", Integer.class));
        assertEquals(2, previewRequests.get("head-to-head"));
    }

    @Test void replacementReplaysOriginalLineupIncluding404AndPreservesItsEvidence() throws Exception {
        onlyEpl();
        Instant kickoff = Instant.now().plusSeconds(1700).truncatedTo(ChronoUnit.SECONDS);
        scheduledFixture(1, kickoff);
        scheduledFixture(2, kickoff);
        previewReply = uri -> uri.getQuery().startsWith("match_id=2&")
                ? new PreviewResponses.Reply(404, "{}") : PreviewResponses.forRequest(uri);
        var owner = spy(cache(onprem, "onprem"));
        doAnswer(call -> {
            boolean stored = (boolean) call.callRealMethod();
            FeedJob job = call.getArgument(0);
            if (stored && job.scope() instanceof FeedScope.Lineups) throw new IllegalStateException("수신 뒤 게시 전 중단");
            return stored;
        }).when(owner).completeIfOwned(any(), anyString(), any());
        var first = site(owner, "onprem");
        Instant slot = sendSlot(null);
        first.pod().tick(slot);
        first.pod().awaitIdle();
        first.pod().close();
        assertEquals(2, previewRequests.get("team-lineups"));
        assertEquals(0, sql.queryForObject("SELECT COUNT(*) FROM fixture_preview_sections WHERE section_kind='LINEUPS'", Integer.class));

        var replacementCache = cache(eks, "eks");
        var replacement = site(replacementCache, "eks");
        var before = replacement.service().findDue(slot.plusSeconds(15)).stream().filter(j -> j.scope() instanceof FeedScope.Lineups).toList();
        assertEquals(2, before.size());
        for (var job : before) {
            var raw = replacementCache.findReusable(job).orElseThrow();
            var receipt = replacementCache.lineupReceipt(job).orElseThrow();
            assertEquals(slot, job.slotUtc());
            assertEquals(raw.request(), receipt.request());
            assertEquals(raw.sourceStatus(), receipt.status());
            String suffix = "lineups:soccer:" + ((FeedScope.Lineups) job.scope()).sourceFixtureId() + ":" + slot.getEpochSecond();
            String prefix = "src:{" + properties.accountAlias() + "}:test:";
            var expiry = new org.springframework.data.redis.core.script.DefaultRedisScript<>("return redis.call('PEXPIRETIME',KEYS[1])", Long.class);
            var redis = new StringRedisTemplate(eks);
            String stored = raw.sourceStatus() == 404 ? "done:" : "raw:";
            assertEquals(raw.request().checkedAt().plusSeconds(300).toEpochMilli(), redis.execute(expiry, List.of(prefix + stored + suffix)));
            assertEquals(kickoff.minusSeconds(300).toEpochMilli(), redis.execute(expiry, List.of(prefix + "done:" + suffix + ":received")));
        }
        replacement.pod().recover(slot.plusSeconds(15));
        replacement.pod().awaitIdle();
        for (var job : before) {
            var raw = replacementCache.findReusable(job).orElseThrow();
            var id = job.targets().getFirst().round().fixtureId().value();
            var row = sql.queryForMap("""
                    SELECT p.display_state,p.checked_at_utc,t.request_id FROM fixture_preview_sections p
                    JOIN fixture_preview_tasks t USING(fixture_id) WHERE p.fixture_id=? AND p.section_kind='LINEUPS' AND t.item='LINEUPS'
                    """, id);
            assertEquals(raw.sourceStatus() == 404 ? "UNAVAILABLE" : "PROJECTED", row.get("display_state"));
            assertEquals(utc(raw.request().checkedAt()), row.get("checked_at_utc"));
            assertEquals(raw.request().requestId(), row.get("request_id"));
        }
        assertEquals(2, previewRequests.get("team-lineups"));
        assertEquals(0, sql.queryForObject("SELECT COUNT(*) FROM fixture_preview_tasks WHERE recovery_slot_utc IS NOT NULL", Integer.class));
    }

    @Test void expiredLastLineupGetsOneDurableRecoveryAcrossRestartAndTwoOwners() throws Exception {
        onlyEpl();
        Instant kickoff = Instant.now().plusSeconds(1200).truncatedTo(ChronoUnit.SECONDS);
        scheduledFixture(1, kickoff);
        Instant originalSlot = Instant.ofEpochSecond(Math.floorDiv(kickoff.minusSeconds(1800).getEpochSecond(), 15) * 15);
        var target = matches.findCollectionTargets(Instant.now()).fixtures().getFirst();
        var work = matches.reservePreview(target, ObservedFixture.Endpoint.LINEUPS, originalSlot, null).orElseThrow();
        String prefix = "src:{" + properties.accountAlias() + "}:test:";
        String suffix = "lineups:soccer:1:" + originalSlot.getEpochSecond();
        var original = new ObservedFixture.Request(ObservedFixture.Endpoint.LINEUPS, "expired-original", null, null,
                originalSlot.plusSeconds(1), originalSlot.plusSeconds(2), null);
        // 재시작 시점의 Valkey 상태를 준비한다. 공급자 본문은 5분 전에 만료됐고 동일 Lua 형식의 수신 근거만 남는다.
        var redis = new StringRedisTemplate(onprem);
        redis.opsForValue().set(prefix + "done:" + suffix + ":received", JSON.writeValueAsString(Map.of(
                "key", prefix + "raw:" + suffix, "slot", originalSlot, "request", original, "status", 200)),
                Duration.between(Instant.now(), kickoff.minusSeconds(300)));
        var interrupted = spy(cache(onprem, "onprem"));
        doAnswer(call -> {
            FeedJob job = call.getArgument(0);
            if (job.scope() instanceof FeedScope.Lineups) throw new DataAccessResourceFailureException("복구 슬롯 커밋 직후 중단");
            return call.callRealMethod();
        }).when(interrupted).acquire(any(), anyString());
        var stopped = site(interrupted, "onprem");
        Instant slot = sendSlot(null);
        stopped.pod().tick(slot);
        stopped.pod().awaitIdle();
        stopped.pod().close();
        assertFalse(previewRequests.containsKey("team-lineups"));
        assertEquals(utc(slot), sql.queryForObject("SELECT recovery_slot_utc FROM fixture_preview_tasks WHERE task_id=?", LocalDateTime.class, work.id()));

        var replacement = site(cache(onprem, "onprem"), "onprem");
        var other = site(cache(eks, "eks"), "eks");
        // 다음 슬롯으로 넘어가도 같은 복구 예약에서 전송한다.
        Instant next = sendSlot(null);
        tickBoth(next, replacement, other);
        assertEquals(1, previewRequests.get("team-lineups"));
        var result = sql.queryForMap("""
                SELECT task_id,slot_utc,recovery_slot_utc,request_id,completed_at_utc FROM fixture_preview_tasks WHERE item='LINEUPS'
                """);
        assertEquals(work.id(), result.get("task_id"));
        assertEquals(utc(originalSlot), result.get("slot_utc"));
        assertNotEquals(original.requestId(), result.get("request_id"));
        assertNotNull(result.get("completed_at_utc"));
        var used = ((LocalDateTime) result.get("recovery_slot_utc")).toInstant(ZoneOffset.UTC);
        var raw = interrupted.findReusable(new FeedJob(new FeedScope.Lineups("1"), used, List.of())).orElseThrow();
        assertEquals(raw.request().requestId(), result.get("request_id"));
        assertEquals(utc(raw.request().checkedAt()), sql.queryForObject(
                "SELECT checked_at_utc FROM fixture_preview_sections WHERE section_kind='LINEUPS'", LocalDateTime.class));
        assertTrue(other.service().findDue(next).stream().noneMatch(j -> j.scope() instanceof FeedScope.Lineups));
    }

    @Test void anotherExpiredResponseOnAnAlreadyAssignedRecoveryCannotStartAThirdGet() throws Exception {
        onlyEpl();
        Instant kickoff = Instant.now().plusSeconds(960).truncatedTo(ChronoUnit.SECONDS);
        scheduledFixture(1, kickoff);
        var target = matches.findCollectionTargets(Instant.now()).fixtures().getFirst();
        Instant originalSlot = Instant.ofEpochSecond(Math.floorDiv(kickoff.minusSeconds(1800).getEpochSecond(), 15) * 15);
        Instant recoverySlot = originalSlot.plusSeconds(330);
        var original = matches.reservePreview(target, ObservedFixture.Endpoint.LINEUPS, originalSlot, null).orElseThrow();
        assertTrue(matches.movePreview(target.withWork(original), recoverySlot, true));
        var request = new ObservedFixture.Request(ObservedFixture.Endpoint.LINEUPS, "expired-recovery", null, null,
                recoverySlot.plusSeconds(1), recoverySlot.plusSeconds(2), null);
        String prefix = "src:{" + properties.accountAlias() + "}:test:";
        String suffix = "lineups:soccer:1:" + recoverySlot.getEpochSecond();
        new StringRedisTemplate(onprem).opsForValue().set(prefix + "done:" + suffix + ":received", JSON.writeValueAsString(Map.of(
                "key", prefix + "raw:" + suffix, "slot", recoverySlot, "request", request, "status", 200)), Duration.ofMinutes(5));
        var first = site(cache(onprem,"onprem"), "onprem");
        var other = site(cache(eks,"eks"), "eks");
        tickBoth(sendSlot(null), first, other);
        assertFalse(previewRequests.containsKey("team-lineups"));
        assertEquals("RETAINED", sql.queryForObject("SELECT completion FROM fixture_preview_tasks WHERE item='LINEUPS' AND request_id='expired-recovery'", String.class));
        assertEquals(0, sql.queryForObject("SELECT COUNT(*) FROM fixture_preview_sections WHERE section_kind='LINEUPS'", Integer.class));
    }

    @Test void twoPodsPublishOnceEachSixGetsAndOneCommittedWaiterTransition() throws Exception {
        waiter(1, "3037", "2026", hour);
        var atWriter = new CountDownLatch(1);
        var bothRead = new CyclicBarrier(2);
        doAnswer(call -> {
            Object found = call.callRealMethod();
            atWriter.countDown();
            bothRead.await(10, SECONDS);
            return found;
        }).when(observed).findHourlyWaiters("3037", "2026", hour, BigInteger.ZERO);
        var changed = new AtomicInteger();
        doAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            boolean written = (boolean) call.callRealMethod();
            if (written) changed.incrementAndGet();
            return written;
        }).when(observed).advanceHourlyWait(any(), eq("3037"), eq("2026"), eq(hour), any());
        var firstCache = cache(onprem, "onprem");
        var otherCache = cache(eks, "eks");
        var first = site(firstCache, "onprem");
        var other = site(otherCache, "eks");
        first.pod().tick(firstTick);
        assertTrue(atWriter.await(10, SECONDS));
        other.pod().tick(firstTick);
        first.pod().awaitIdle();
        other.pod().awaitIdle();
        for (var side : List.of(first, other)) side.pod().tick(firstTick.plusSeconds(15));
        for (var side : List.of(first, other)) side.pod().awaitIdle();

        assertEquals(Set.copyOf(LEAGUES), requests.keySet());
        assertTrue(requests.values().stream().allMatch(n -> n == 1));
        for (String league : LEAGUES) {
            verify(observed, times(2)).findHourlyWaiters(league, "2026", hour, BigInteger.ZERO);
        }
        verify(observed, times(2)).advanceHourlyWait(any(), eq("3037"), eq("2026"), eq(hour), any());
        assertEquals(1, changed.get());
        assertEquals("DUE_RECHECK", state(1));
        var raw = firstCache.findReusable(epl()).orElseThrow();
        assertEquals(raw.request(), otherCache.findReusable(epl()).orElseThrow().request());
        assertEquals((Math.floorDiv(raw.request().checkedAt().getEpochSecond(), 15) + 1) * 15, deadline(1).getEpochSecond());
        clearInvocations(first.service(), other.service());
        for (var side : List.of(first, other)) side.pod().tick(firstTick.plusSeconds(30));
        for (var side : List.of(first, other)) {
            side.pod().awaitIdle();
            verify(side.service(), never()).collectDue(any());
        }
        assertEquals(6, requests.values().stream().mapToInt(n -> n).sum());
    }

    @Test void replacementPublishesUncommittedRawAfterTheOwnerStops() throws Exception {
        onlyEpl();
        waiter(1, "3037", "2026", hour);
        var interrupted = spy(cache(onprem, "onprem"));
        doAnswer(call -> {
            assertEquals(true, call.callRealMethod());
            throw new IllegalStateException("Valkey 저장 직후 중단");
        }).when(interrupted).completeIfOwned(any(), anyString(), any());
        var first = site(interrupted, "onprem");
        first.pod().tick(firstTick);
        first.pod().awaitIdle();
        assertEquals("WAIT_HOUR", state(1));
        assertEquals(Map.of("3037", 1), requests);
        var original = interrupted.findReusable(epl()).orElseThrow();
        first.pod().close();

        var otherCache = cache(eks, "eks");
        var replacement = site(otherCache, "eks");
        replacement.pod().recover(firstTick.plusSeconds(15));
        replacement.pod().awaitIdle();
        assertEquals("DUE_RECHECK", state(1));
        assertEquals(original, otherCache.findReusable(epl()).orElseThrow());
        verify(matchTarget).advanceHourlyWait(any(), eq("2026"), eq(hour), eq(original.request()));
        assertEquals(Map.of("3037", 1), requests);
    }

    @Test void partialRollbackRetriesOnlyTheMissingRowAndRestartAfterCommitPreservesBothDates() throws Exception {
        onlyEpl();
        waiter(1, "3037", "2026", hour);
        waiter(2, "3037", "2026", hour);
        var firstUpdate = new AtomicBoolean(true);
        doAnswer(call -> {
            Object written = call.callRealMethod();
            if (firstUpdate.getAndSet(false)) throw new DataAccessResourceFailureException("회차 변경 뒤 롤백");
            return written;
        }).when(observed).advanceHourlyWait(eq(new RoundKey(new FixtureId(BigInteger.ONE), 1)),
                eq("3037"), eq("2026"), eq(hour), any());
        var first = site(cache(onprem, "onprem"), "onprem");
        doAnswer(call -> {
            var outcome = (FeedService.Outcome) call.callRealMethod();
            if (outcome == FeedService.Outcome.REUSED) throw new IllegalStateException("커밋 뒤 워커 완료 기록 전 중단");
            return outcome;
        }).when(first.service()).collectDue(epl());
        first.pod().tick(firstTick);
        first.pod().awaitIdle();
        assertEquals("WAIT_HOUR", state(1));
        assertEquals("DUE_RECHECK", state(2));
        Instant saved = deadline(2);
        first.pod().tick(firstTick.plusSeconds(15));
        first.pod().awaitIdle();
        assertEquals("DUE_RECHECK", state(1));
        assertEquals(saved, deadline(1));
        first.pod().close();
        var replacement = site(cache(eks, "eks"), "eks");
        replacement.pod().recover(firstTick.plusSeconds(30));
        replacement.pod().awaitIdle();
        assertEquals(saved, deadline(1));
        assertEquals(saved, deadline(2));
        verify(observed, times(3)).findHourlyWaiters("3037", "2026", hour, BigInteger.ZERO);
        verify(observed, times(3)).advanceHourlyWait(any(), eq("3037"), eq("2026"), eq(hour), any());
        assertEquals(Map.of("3037", 1), requests);
    }

    @Test void crossesTheHundredRowPageWithoutAdvancingIneligibleRounds() throws Exception {
        onlyEpl();
        for (int id = 1; id <= 101; id++) waiter(id, "3037", "2026", hour);
        waiter(102, "3037", "2025", hour);
        waiter(103, "3232", "2026", hour);
        waiter(104, "3037", "2026", hour.plusSeconds(3600));
        waiter(105, "3037", "2026", hour);
        sql.update("""
                UPDATE prediction_rounds SET closed_at_utc=UTC_TIMESTAMP(6),snapshot=JSON_OBJECT(),
                    reason='CANCELLED',decided_at_utc=UTC_TIMESTAMP(6) WHERE fixture_id=105
                """);
        var first = site(cache(onprem, "onprem"), "onprem");
        first.pod().tick(firstTick);
        first.pod().awaitIdle();
        assertEquals(101, sql.queryForObject("SELECT COUNT(*) FROM fixture_tracking WHERE detail_step='DUE_RECHECK'", Integer.class));
        for (int id = 102; id <= 105; id++) assertEquals("WAIT_HOUR", state(id));
        verify(observed).findHourlyWaiters("3037", "2026", hour, BigInteger.valueOf(100));
        verify(observed).findHourlyWaiters("3037", "2026", hour, BigInteger.valueOf(101));
        assertEquals(Map.of("3037", 1), requests);
    }

    @Test void malformedScheduleAndDoneWithoutRawLeaveExistingWaiterAlone() throws Exception {
        onlyEpl();
        waiter(1, "3037", "2026", hour);
        rows = league -> "[{}]";
        var first = site(cache(onprem, "onprem"), "onprem");
        first.pod().tick(firstTick);
        first.pod().awaitIdle();
        assertEquals(Map.of("3037", 2), requests);
        var replacement = site(cache(eks, "eks"), "eks");
        replacement.pod().recover(firstTick.plusSeconds(15));
        replacement.pod().awaitIdle();
        assertEquals(Map.of("3037", 2), requests);
        assertEquals("WAIT_HOUR", state(1));
        verify(observed, never()).advanceHourlyWait(any(), anyString(), anyString(), any(), any());
    }

    @Test void nonemptyScheduleDeliversNewAndChangedObservationsBeforeRescheduling() throws Exception {
        onlyEpl();
        waiter(2, "3037", "2026", hour);
        sql.update("UPDATE fixtures SET starts_at_utc='2026-12-06 12:00:00' WHERE fixture_id=2");
        rows = league -> """
                [{"main_id":"1","date":"06.12.2026","time":"12:00"},{"main_id":"2","date":"07.12.2026","time":"13:00"}]
                """;
        doAnswer(call -> {
            FeedObservation.ScheduleEntry entry = call.getArgument(0);
            return Optional.of(new RoundKey(new FixtureId(new BigInteger(entry.fixture().sourceFixtureId())), 1));
        }).when(matchTarget).resolveScheduledFixture(any());
        doAnswer(call -> {
            ScheduleObservation observation = call.getArgument(0);
            return new MatchService.ScheduleOutcome.Unchanged(observation.expectedRound());
        }).when(matchTarget).applySchedule(any());
        var cache = cache(onprem, "onprem");
        var first = site(cache, "onprem");
        first.pod().tick(firstTick);
        first.pod().awaitIdle();
        var entries = ArgumentCaptor.forClass(ScheduleObservation.class);
        var order = inOrder(matchTarget);
        order.verify(matchTarget, times(2)).applySchedule(entries.capture());
        order.verify(matchTarget).advanceHourlyWait(any(), eq("2026"), eq(hour), any());
        var delivered = entries.getAllValues();
        assertEquals(List.of("1", "2"), delivered.stream().map(o -> o.fixture().sourceFixtureId()).toList());
        assertEquals(Instant.parse("2026-12-07T13:00:00Z"), delivered.getLast().kickoffAt());
        var original = cache.findReusable(epl()).orElseThrow().request();
        assertTrue(delivered.stream().allMatch(o -> o.fixture().request().equals(original)));
        assertEquals("DUE_RECHECK", state(2));
    }
}
