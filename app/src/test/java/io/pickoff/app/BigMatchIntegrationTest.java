package io.pickoff.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.feed.client.StatPalClient;
import io.pickoff.app.identity.repository.SessionRepository;
import io.pickoff.app.operations.dto.BigMatchReservationRequest;
import io.pickoff.app.operations.repository.*;
import io.pickoff.app.operations.repository.BigMatchScheduleQueue.Operation;
import io.pickoff.app.operations.service.OperationsService;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse;
import software.amazon.awssdk.services.scheduler.SchedulerClient;
import software.amazon.awssdk.services.scheduler.model.CreateScheduleRequest;
import software.amazon.awssdk.services.scheduler.model.CreateScheduleResponse;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers
@Tag("mysql")
class BigMatchIntegrationTest {
    @Container static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");
    @Container static final GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8.1")
            .withCommand("valkey-server", "--requirepass", "test-password").withExposedPorts(6379);
    static final MemberId OPERATOR = new MemberId(BigInteger.ONE);
    static final FixtureId FIXTURE = new FixtureId(BigInteger.TEN);
    static final Instant START = Instant.parse("2090-01-01T10:00:00.123456Z");
    static JdbcClient db;
    static TransactionTemplate tx;
    static BigMatchScheduleQueue queue;
    static OperationsService service;

    @BeforeAll static void setup() {
        var source = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
        Flyway.configure().dataSource(source).load().migrate();
        db = JdbcClient.create(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        queue = new BigMatchScheduleQueue(db);
        service = new OperationsService(new OperatorAccessRepository(db), null, null, new BigMatchReservationRepository(db, true, "eks"));
        db.sql("INSERT INTO members(member_id,oidc_issuer,oidc_subject,created_at_utc) VALUES (1,'issuer','subject',UTC_TIMESTAMP(6))").update();
        db.sql("""
                INSERT INTO teams(team_id,sport_code,src_team_id,name,observed_at_utc)
                VALUES (1,'soccer','h','Home',UTC_TIMESTAMP(6)),(2,'soccer','a','Away',UTC_TIMESTAMP(6))
                """).update();
        db.sql("""
                INSERT INTO fixtures(fixture_id,league_id,sport_code,season_key,home_team_id,away_team_id,phase,schedule_obs_utc)
                SELECT 10,league_id,'soccer','2026',1,2,'SCHEDULED',UTC_TIMESTAMP(6) FROM leagues WHERE src_league_id='3037'
                """).update();
    }

    @AfterEach void clearWindow() {
        db.sql("DELETE FROM big_match_schedule_tasks").update();
        db.sql("DELETE FROM big_match_reservations").update();
    }

    @BeforeEach void authorizeOperator() {
        db.sql("UPDATE members SET is_operator=TRUE WHERE member_id=1").update();
    }

    static BigMatchReservationRequest window(Instant start) {
        return new BigMatchReservationRequest(start,start.plusSeconds(1800));
    }

    @Test void listsWindowsChronologicallyAcrossPagesAndSitesWithLiveAuthorization() {
        var onprem = new OperationsService(new OperatorAccessRepository(db), null, null,
                new BigMatchReservationRepository(db, false, "onprem"));
        tx.executeWithoutResult(t -> {
            for (int id : new int[]{11, 12, 13}) {
                db.sql("""
                        INSERT INTO fixtures(fixture_id,league_id,sport_code,season_key,home_team_id,away_team_id,phase,schedule_obs_utc)
                        SELECT ?,league_id,sport_code,season_key,home_team_id,away_team_id,phase,schedule_obs_utc
                        FROM fixtures WHERE fixture_id=10
                        """).param(id).update();
            }
            db.sql("""
                    INSERT INTO big_match_reservations(fixture_id,revision,starts_at_utc,ends_at_utc,operator_member_id,published_at_utc)
                    VALUES (10,1,'2090-01-01','2090-01-02',1,NULL),(11,1,'2090-01-01','2090-01-02',1,NULL),
                           (12,1,UTC_TIMESTAMP()-INTERVAL 1 DAY,UTC_TIMESTAMP()+INTERVAL 1 DAY,1,UTC_TIMESTAMP()),
                           (13,1,'2000-01-01','2000-01-02',1,NULL)
                    """).update();
            var page = onprem.listBigMatches(OPERATOR, false, null, 2);
            var running = page.items().getFirst();
            assertEquals("12", running.fixtureId());
            assertEquals("ACTIVE", running.window().name());
            assertEquals("Home", running.homeName());
            assertEquals("Away", running.awayName());
            assertNotNull(running.publishedAt());
            assertEquals("10", page.items().getLast().fixtureId());
            assertNull(page.items().getLast().publishedAt());
            assertNotNull(page.nextCursor());
            var next = onprem.listBigMatches(OPERATOR, false, page.nextCursor(), 2);
            assertEquals("11", next.items().getFirst().fixtureId());
            assertNull(next.nextCursor());
            assertEquals("ENDED", onprem.listBigMatches(OPERATOR, true, null, 2).items().getFirst().window().name());
            assertCode("INVALID_REQUEST", () -> onprem.listBigMatches(OPERATOR, true, page.nextCursor(), 2));
            assertCode("INVALID_REQUEST", () -> onprem.listBigMatches(OPERATOR, false, "bad", 2));
            db.sql("UPDATE members SET is_operator=FALSE WHERE member_id=1").update();
            assertCode("OPERATOR_REQUIRED", () -> onprem.listBigMatches(OPERATOR, false, null, 2));
            t.setRollbackOnly();
        });
    }

    @Test void concurrentEquivalentPutsCommitOneReceiptAndTwoEdges() throws Exception {
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var calls = java.util.stream.IntStream.range(0,2).mapToObj(i -> pool.submit(() -> {
                gate.await();
                return tx.execute(s -> service.reserveBigMatch(OPERATOR,FIXTURE,window(START)));
            })).toList();
            gate.countDown();
            assertEquals(calls.getFirst().get(10,TimeUnit.SECONDS),calls.getLast().get(10,TimeUnit.SECONDS));
        }
        assertEquals(1,scalar("SELECT revision FROM big_match_reservations"));
        assertTrue(tx.execute(s -> queue.claim()).isEmpty());
        assertFalse(tx.execute(s -> queue.isPublished("10",1)).booleanValue());
        publishCurrent();
        assertTrue(tx.execute(s -> queue.isPublished("10",1)).booleanValue());
        assertEquals(2,scalar("SELECT COUNT(*) FROM big_match_schedule_tasks WHERE pending"));
        var firstLocked = new CountDownLatch(1);
        var allowCommit = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var first = pool.submit(() -> tx.execute(s -> {
                var task = queue.claim().orElseThrow();
                firstLocked.countDown();
                try { assertTrue(allowCommit.await(10,TimeUnit.SECONDS)); }
                catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                return task;
            }));
            assertTrue(firstLocked.await(10,TimeUnit.SECONDS));
            var second = tx.execute(s -> queue.claim().orElseThrow());
            allowCommit.countDown();
            assertNotEquals(first.get(10,TimeUnit.SECONDS).boundary(),second.boundary());
            assertTrue(tx.execute(s -> queue.claim()).isEmpty());
        }
    }

    @Test void replacementFencesOldClaimsAndRecoversFailedOrAbandonedEdges() {
        tx.executeWithoutResult(s -> service.reserveBigMatch(OPERATOR,FIXTURE,window(START)));
        publishCurrent();
        var abandoned = tx.execute(s -> queue.claim().orElseThrow());
        var other = tx.execute(s -> queue.claim().orElseThrow());
        assertTrue(tx.execute(s -> queue.finish(other,true)).booleanValue());
        tx.executeWithoutResult(s -> service.reserveBigMatch(OPERATOR,FIXTURE,window(START.plusSeconds(7200))));
        assertCode("BIG_MATCH_UPDATE_PENDING",
                () -> tx.execute(s -> service.reserveBigMatch(OPERATOR,FIXTURE,window(START.plusSeconds(10800)))));
        assertTrue(tx.execute(s -> queue.claim()).isEmpty());
        publishCurrent();
        assertFalse(tx.execute(s -> queue.finish(abandoned,true)).booleanValue());
        assertEquals(2,scalar("SELECT COUNT(*) FROM big_match_schedule_tasks WHERE revision=1 AND operation='DELETE' AND pending"));
        assertEquals(2,scalar("SELECT COUNT(*) FROM big_match_schedule_tasks WHERE revision=2 AND operation='PUT' AND pending"));
        db.sql("UPDATE big_match_schedule_tasks SET available_at_utc=UTC_TIMESTAMP(6)-INTERVAL 1 MINUTE WHERE claim_token=?")
                .param(abandoned.token()).update();
        var recovered = tx.execute(s -> queue.claim().orElseThrow());
        assertEquals(abandoned.name(),recovered.name());
        assertEquals(Operation.DELETE,recovered.operation());
        var seen = new java.util.HashSet<String>();
        seen.add(recovered.name());
        tx.executeWithoutResult(s -> queue.finish(recovered,true));
        var failed = tx.execute(s -> queue.claim().orElseThrow());
        tx.executeWithoutResult(s -> queue.finish(failed,false));
        while (true) {
            var next = tx.execute(s -> queue.claim());
            if (next.isEmpty()) break;
            assertTrue(seen.add(next.get().name()));
            tx.executeWithoutResult(s -> queue.finish(next.get(),true));
        }
        assertEquals(1,scalar("SELECT COUNT(*) FROM big_match_schedule_tasks WHERE pending"));
        db.sql("UPDATE big_match_schedule_tasks SET available_at_utc=UTC_TIMESTAMP(6) WHERE pending").update();
        var retry = tx.execute(s -> new BigMatchScheduleQueue(db).claim().orElseThrow());
        assertEquals(failed.name(),retry.name());
        assertNotEquals(failed.token(),retry.token());
        tx.executeWithoutResult(s -> queue.finish(retry,true));
        assertEquals(0,scalar("SELECT COUNT(*) FROM big_match_schedule_tasks WHERE pending"));
    }

    @Test void authCutoffReplayAndRollbackAreEvaluatedAtTheWriter() {
        var forbidden = new MemberId(BigInteger.TWO);
        assertCode("OPERATOR_REQUIRED", () -> tx.execute(s -> service.reserveBigMatch(forbidden,FIXTURE,window(START))));
        assertCode("FIXTURE_NOT_FOUND", () -> tx.execute(s -> service.reserveBigMatch(OPERATOR,new FixtureId(BigInteger.ONE),window(START))));
        assertCode("BIG_MATCH_SCHEDULER_UNAVAILABLE", () -> tx.execute(s -> new BigMatchReservationRepository(db,true,"onprem")
                .record(OPERATOR,FIXTURE,START,START.plusSeconds(1800))));
        assertCode("BIG_MATCH_WINDOW_STARTED", () -> tx.execute(s -> service.reserveBigMatch(OPERATOR,FIXTURE,window(Instant.EPOCH))));
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(s -> {
            service.reserveBigMatch(OPERATOR,FIXTURE,window(START));
            throw new IllegalStateException("rollback");
        }));
        assertEquals(0,scalar("SELECT COUNT(*) FROM big_match_schedule_tasks"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM big_match_reservations"));
        tx.executeWithoutResult(s -> service.reserveBigMatch(OPERATOR,FIXTURE,window(START)));
        var past = Instant.parse("2020-01-01T12:00:00Z");
        db.sql("UPDATE big_match_reservations SET starts_at_utc=?,ends_at_utc=?").params(LocalDateTime.ofInstant(past,ZoneOffset.UTC),
                LocalDateTime.ofInstant(past.plusSeconds(1800),ZoneOffset.UTC)).update();
        assertEquals(past, tx.execute(s -> service.reserveBigMatch(OPERATOR,FIXTURE,window(past))).receipt().startsAt());
        assertCode("BIG_MATCH_WINDOW_STARTED", () -> tx.execute(s -> service.reserveBigMatch(OPERATOR,FIXTURE,window(START))));
        assertEquals(1,scalar("SELECT revision FROM big_match_reservations"));
    }

    @Test void committedRevocationSerializesWithAnAuthorizedWrite() throws Exception {
        var attemptingRevoke = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var revoke = tx.execute(status -> {
                service.reserveBigMatch(OPERATOR, FIXTURE, window(START));
                var pending = pool.submit(() -> {
                    attemptingRevoke.countDown();
                    return db.sql("UPDATE members SET is_operator=FALSE WHERE member_id=1").update();
                });
                try {
                    assertTrue(attemptingRevoke.await(5, TimeUnit.SECONDS));
                    assertThrows(java.util.concurrent.TimeoutException.class, () -> pending.get(300, TimeUnit.MILLISECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
                return pending;
            });
            assertEquals(1, revoke.get(10, TimeUnit.SECONDS));
        }
        assertCode("OPERATOR_REQUIRED", () -> tx.execute(s -> service.reserveBigMatch(OPERATOR, FIXTURE, window(START))));
        assertCode("OPERATOR_REQUIRED", () -> tx.execute(s ->
                service.reserveBigMatch(new MemberId(BigInteger.TWO), FIXTURE, window(START))));
        assertEquals(1, scalar("SELECT revision FROM big_match_reservations"));
    }

    private static int scalar(String sql) { return db.sql(sql).query(Integer.class).single(); }

    private static void publishCurrent() {
        var job = tx.execute(s -> queue.claimPublication()).orElseThrow();
        assertTrue(tx.execute(s -> queue.finishPublication(job,true)).booleanValue());
    }
    private static void assertCode(String expected, Runnable action) {
        assertEquals(expected, assertThrows(ResponseStatusException.class, action::run).getReason());
    }

    @Nested
    @SpringBootTest(classes = PickoffApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    @TestPropertySource(locations = "classpath:application-contract.properties")
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
    class ServeApi {
        @MockitoBean(enforceOverride = true) SchedulerClient aws;
        @MockitoBean(enforceOverride = true) DynamoDbClient dynamo;
        @MockitoBean(enforceOverride = true) StatPalClient statPal;
        @Autowired SessionRepository sessions;
        @Autowired JsonMapper json;
        @Value("${local.server.port}") int port;

        @DynamicPropertySource static void settings(DynamicPropertyRegistry r) {
            r.add("spring.datasource.url", mysql::getJdbcUrl);
            r.add("spring.datasource.username", mysql::getUsername);
            r.add("spring.datasource.password", mysql::getPassword);
            r.add("spring.data.redis.host", valkey::getHost);
            r.add("spring.data.redis.port", () -> valkey.getMappedPort(6379));
            r.add("spring.data.redis.username", () -> "default");
            r.add("spring.data.redis.password", () -> "test-password");
            r.add("spring.data.redis.ssl.enabled", () -> false);
            r.add("pickoff.serve.site", () -> "eks");
            r.add("pickoff.big-match.enabled", () -> true);
            r.add("pickoff.big-match.group", () -> "group");
            r.add("pickoff.big-match.routing-table", () -> "test-switch-state");
            r.add("pickoff.big-match.execution-role", () -> "arn:aws:iam::123456789012:role/test-scheduler");
            r.add("pickoff.big-match.target", () -> "arn:aws:lambda:ap-northeast-2:123456789012:function:test-switch");
        }

        @Test void pendingPublicationCanBeRetriedAndTheReceiptPrecedesSchedulerCompletion() throws Exception {
            when(statPal.fetch(any())).thenReturn(new StatPalClient.Response(503, null, null));
            var source = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
            var writer = new JdbcTemplate(source);
            writer.update("""
                    INSERT INTO fixtures(fixture_id,league_id,sport_code,season_key,home_team_id,away_team_id,phase,schedule_obs_utc)
                    SELECT 301,league_id,'soccer','2026',1,2,'SCHEDULED',UTC_TIMESTAMP(6) FROM leagues WHERE src_league_id='3037'
                    """);
            String sid = "operator-session";
            assertThat(sessions.createSessionIfAbsent(sid, new SessionPrincipal(new MemberId(BigInteger.ONE), "token"))).isTrue();

            var delivered = ConcurrentHashMap.<String>newKeySet();
            var published = new AtomicBoolean();
            var releasePublication = new CountDownLatch(1);
            var releaseScheduler = new CountDownLatch(1);
            doAnswer(invocation -> {
                UpdateItemRequest request = invocation.getArgument(0);
                assertThat(request.key().get("id").s()).isEqualTo("big-match-reservations");
                if (request.conditionExpression() != null) {
                    var window = request.expressionAttributeValues().get(":window").m();
                    assertThat(Long.parseLong(window.get("ends_at_us").n()) - Long.parseLong(window.get("starts_at_us").n()))
                            .isEqualTo(300_000_000L);
                    assertThat(releasePublication.await(30, TimeUnit.SECONDS)).isTrue();
                    published.set(true);
                }
                return UpdateItemResponse.builder().build();
            }).when(dynamo).updateItem(any(UpdateItemRequest.class));
            doAnswer(invocation -> {
                CreateScheduleRequest request = invocation.getArgument(0);
                assertThat(published.get()).isTrue();
                assertThat(releaseScheduler.await(30, TimeUnit.SECONDS)).isTrue();
                delivered.add(request.name());
                return CreateScheduleResponse.builder().build();
            }).when(aws).createSchedule(any(CreateScheduleRequest.class));
            try (var client = HttpClient.newHttpClient()) {
                var base = URI.create("http://127.0.0.1:" + port);
                await().atMost(Duration.ofSeconds(20)).until(() -> client.send(HttpRequest.newBuilder(base.resolve("/readyz")).GET().build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode() == 200);
                var api = HttpRequest.newBuilder(base.resolve("/api/v1/ops/fixtures/301/big-match"))
                        .header("Cookie","__Host-session=" + sid).header("Origin","https://app.example.test")
                        .header("X-CSRF-Token","token").header("Content-Type","application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString("""
                                {"startsAt":"2090-01-01T10:00:00Z","endsAt":"2090-01-01T10:05:00Z"}
                                """)).build();
                try {
                    long started = System.nanoTime();
                    var pending = client.send(api, HttpResponse.BodyHandlers.ofString());
                    assertThat(pending.statusCode()).as(pending.body()).isEqualTo(503);
                    assertThat(json.readTree(pending.body()).path("code").asString()).isEqualTo("BIG_MATCH_PUBLICATION_PENDING");
                    assertThat(pending.headers().firstValue("Retry-After")).contains("1");
                    assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofSeconds(4));
                    assertThat(writer.queryForObject("SELECT COUNT(*) FROM big_match_schedule_tasks", Integer.class)).isZero();

                    var change = HttpRequest.newBuilder(api, (name, value) -> true)
                            .PUT(HttpRequest.BodyPublishers.ofString("""
                                    {"startsAt":"2090-01-01T11:00:00Z","endsAt":"2090-01-01T13:00:00Z"}
                                    """)).build();
                    var conflict = client.send(change, HttpResponse.BodyHandlers.ofString());
                    assertThat(conflict.statusCode()).as(conflict.body()).isEqualTo(409);
                    assertThat(json.readTree(conflict.body()).path("code").asString()).isEqualTo("BIG_MATCH_UPDATE_PENDING");

                    releasePublication.countDown();
                    var receipt = client.send(api, HttpResponse.BodyHandlers.ofString());
                    assertThat(receipt.statusCode()).as(receipt.body()).isEqualTo(202);
                    assertThat(receipt.headers().firstValue("Cache-Control")).contains("no-store");
                    assertThat(writer.queryForObject("SELECT revision FROM big_match_reservations WHERE published_at_utc IS NOT NULL",
                            Long.class)).isEqualTo(1L);
                    assertThat(delivered).isEmpty();
                    assertThat(client.send(api, HttpResponse.BodyHandlers.ofString()).body()).isEqualTo(receipt.body());
                } finally {
                    releasePublication.countDown();
                    releaseScheduler.countDown();
                }
                await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                    assertThat(delivered).containsExactlyInAnyOrder("pickoff-f301-r1-start","pickoff-f301-r1-end");
                    assertThat(writer.queryForObject("SELECT COUNT(*) FROM big_match_schedule_tasks WHERE NOT pending", Integer.class)).isEqualTo(2);
                });
                writer.update("UPDATE members SET is_operator=FALSE WHERE member_id=1");
                assertThat(client.send(api,HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
            }
        }
    }
}
