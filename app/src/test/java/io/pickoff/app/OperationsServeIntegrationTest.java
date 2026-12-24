package io.pickoff.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.awaitility.Awaitility.await;

import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.time.CollectionSlot;
import io.pickoff.app.feed.FeedScope;
import io.pickoff.app.feed.client.StatPalClient;
import io.pickoff.app.feed.service.FeedService;
import io.pickoff.app.identity.repository.SessionRepository;
import io.pickoff.app.match.FixtureMarket;
import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.ResultEvidence;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.RoundState;
import io.pickoff.app.match.dto.ManualFixtureRequests;
import io.pickoff.app.match.repository.MatchRepository;
import io.pickoff.app.match.repository.RoundRepository;
import io.pickoff.app.match.service.MatchService;
import io.pickoff.app.operations.service.OperationsService;
import io.pickoff.app.points.service.WalletService;
import io.pickoff.app.runtime.health.ServiceInitializationHealthIndicator;
import io.pickoff.app.runtime.worker.ReadyWorkerPools;
import io.pickoff.app.runtime.worker.WorkerExecutors;
import java.math.BigInteger;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Tag("mysql")
@Testcontainers
@ActiveProfiles("contract")
@SpringBootTest(classes = PickoffApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(locations = "classpath:application-contract.properties")
class OperationsServeIntegrationTest {
    private static final String ROOT = "/api/v1/ops";
    private static final String SID = "operations-test-session";
    @Container static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");
    @Container static final GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8.1")
            .withCommand("valkey-server", "--requirepass", "test-password").withExposedPorts(6379);
    private static JdbcTemplate db;

    @MockitoBean(enforceOverride = true) StatPalClient statPal;
    @Autowired SessionRepository sessions;
    @Autowired OperationsService operations;
    @Autowired MatchService matches;
    @Autowired MatchRepository matchRows;
    @Autowired RoundRepository roundRows;
    @Autowired FeedService feed;
    @Autowired WalletService wallets;
    @Autowired WorkerExecutors workers;
    @Autowired ServiceInitializationHealthIndicator initialization;
    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired StringRedisTemplate redis;
    @Autowired JsonMapper json;
    @Value("${local.server.port}") int port;
    @Value("${local.management.port}") int managementPort;
    private final HttpClient client = HttpClient.newHttpClient();

    @DynamicPropertySource static void settings(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", mysql::getJdbcUrl);
        registry.add("spring.datasource.username", mysql::getUsername);
        registry.add("spring.datasource.password", mysql::getPassword);
        registry.add("spring.data.redis.host", valkey::getHost);
        registry.add("spring.data.redis.port", () -> valkey.getMappedPort(6379));
        registry.add("spring.data.redis.username", () -> "default");
        registry.add("spring.data.redis.password", () -> "test-password");
        registry.add("spring.data.redis.ssl.enabled", () -> false);
    }

    @BeforeAll static void migrate() {
        var source = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
        Flyway.configure().dataSource(source).load().migrate();
        db = new JdbcTemplate(source);
        db.update("INSERT INTO members(member_id,oidc_issuer,oidc_subject,created_at_utc) VALUES (1,'issuer','sub',UTC_TIMESTAMP(6))");
        db.update("INSERT INTO members(member_id,oidc_issuer,oidc_subject,created_at_utc) VALUES (2,'issuer','second',UTC_TIMESTAMP(6))");
        db.update("""
                INSERT INTO teams(team_id,sport_code,src_team_id,name,observed_at_utc)
                VALUES (1,'soccer','h','Home',UTC_TIMESTAMP(6)),(2,'soccer','a','Away',UTC_TIMESTAMP(6)),
                    (3,'soccer','other','Other',UTC_TIMESTAMP(6))
                """);
    }

    @BeforeEach void reset() {
        db.update("DELETE FROM point_entries");
        db.update("DELETE FROM predictions");
        db.update("DELETE FROM point_wallets");
        db.update("DELETE FROM fixture_results");
        db.update("DELETE FROM fixture_source_ids");
        db.update("DELETE FROM manual_fixture_commands");
        db.update("DELETE FROM fixture_reviews");
        db.update("DELETE FROM fixture_tracking");
        db.update("DELETE FROM fixture_markets");
        db.update("DELETE FROM prediction_rounds");
        db.update("DELETE FROM fixtures");
        db.update("DELETE FROM leagues WHERE origin='MANUAL'");
        db.update("DELETE FROM teams WHERE origin='MANUAL'");
        db.update("UPDATE members SET is_operator=(member_id=1)");
        sessions.createSessionIfAbsent(SID, new SessionPrincipal(new MemberId(BigInteger.ONE), "token"));
    }

    @Test void currentHoldsUseNumericCursorOrderAndKeepMissingReviewFieldsNull() throws Exception {
        fixture(9, 1, "FINISHED", "WAIT_HOUR", "MISSING_SCORE");
        fixture(10, 2, "POSTPONED", "IDLE", null);
        fixture(11, 1, "SCHEDULED", "IDLE", null);
        db.update("UPDATE fixtures SET away_team_id=NULL WHERE fixture_id=10");
        db.update("UPDATE prediction_rounds SET result_hold_since_utc='2026-11-01 12:00:00' WHERE fixture_id=9");
        db.update("UPDATE prediction_rounds SET postponed_since_utc='2026-11-01 13:00:00' WHERE fixture_id=10");

        var first = ok(get("/holds?limit=1", true));
        assertThat(first.path("items").size()).isEqualTo(1);
        var item = first.path("items").get(0);
        assertThat(item.path("fixtureId").asString()).isEqualTo("9");
        assertThat(item.path("homeTeamName").asString()).isEqualTo("Home");
        assertThat(item.path("awayTeamName").asString()).isEqualTo("Away");
        assertThat(item.path("reason").asString()).isEqualTo("MISSING_SCORE");
        assertThat(item.path("nextCheckAt").asString()).isEqualTo("2030-01-01T01:00:00Z");
        assertThat(item.path("refundEligibleAt").asString()).isEqualTo("2026-11-02T12:00:00Z");
        assertThat(item.path("reviewId").isNull()).isTrue();
        assertThat(item.path("reviewKind").isNull()).isTrue();
        assertThat(item.path("evidenceVersion").isNull()).isTrue();

        var second = ok(get("/holds?limit=1&cursor=" + first.path("nextCursor").asString(), true));
        assertThat(second.path("items").size()).isEqualTo(1);
        var postponed = second.path("items").get(0);
        assertThat(postponed.path("fixtureId").asString()).isEqualTo("10");
        assertThat(postponed.path("homeTeamName").asString()).isEqualTo("Home");
        assertThat(postponed.path("awayTeamName").isNull()).isTrue();
        assertThat(postponed.path("roundNo").asLong()).isEqualTo(2);
        assertThat(postponed.path("refundEligibleAt").asString()).isEqualTo("2030-01-02T00:00:00.000001Z");
        assertThat(second.path("nextCursor").isNull()).isTrue();
        verifyNoInteractions(statPal);
    }

    @Test void historicalReviewRetainsItsRoundAndOriginalEvidence() throws Exception {
        fixture(10, 2, "SCHEDULED", "REVIEW", "IDENTITY");
        db.update("""
                INSERT INTO prediction_rounds(fixture_id,round_no,created_at_utc,closed_at_utc,snapshot,
                    result_hold_since_utc,reason,decided_at_utc)
                VALUES(10,1,'2026-11-01','2026-11-02',JSON_OBJECT(),'2026-11-01','RESULT_TIMEOUT','2026-11-02')
                """);
        db.update("""
                INSERT INTO fixture_reviews(review_id,fixture_id,round_no,review_kind,state,candidate,opened_at_utc,
                    reason,decided_at_utc,resolution)
                VALUES(70,10,1,'RESULT','AUTO_CLOSED',CAST(? AS JSON),'2026-11-01','resolved','2026-11-02',JSON_OBJECT('ok',TRUE))
                """, """
                {"reason":"MISSING_SCORE","observation":{"request":{"checkedAt":"2026-10-31T23:59:30Z"}}}
                """);
        db.update("""
                INSERT INTO fixture_reviews(review_id,fixture_id,round_no,review_kind,candidate,opened_at_utc)
                VALUES(71,10,2,'IDENTITY',JSON_OBJECT('rows',JSON_ARRAY('one')),'2026-11-03')
                """);

        var historical = ok(get("/holds/70", true));
        assertThat(historical.path("homeTeamName").asString()).isEqualTo("Home");
        assertThat(historical.path("awayTeamName").asString()).isEqualTo("Away");
        assertThat(historical.path("roundNo").asLong()).isEqualTo(1);
        assertThat(historical.path("step").asString()).isEqualTo("IDLE");
        assertThat(historical.path("reason").asString()).isEqualTo("MISSING_SCORE");
        assertThat(historical.path("observedAt").asString()).isEqualTo("2026-10-31T23:59:30Z");
        assertThat(historical.path("holdSince").asString()).isEqualTo("2026-11-01T00:00:00Z");
        assertThat(historical.path("resolution").path("operatorMemberId").isNull()).isTrue();
        assertThat(historical.path("resolution").path("receipt").path("ok").asBoolean()).isTrue();
        var open = ok(get("/holds", true)).path("items");
        assertThat(open.size()).isEqualTo(1);
        assertThat(open.get(0).path("reviewId").asString()).isEqualTo("71");
        assertThat(open.get(0).path("roundNo").asLong()).isEqualTo(2);
        assertThat(open.get(0).path("refundEligibleAt").isNull()).isTrue();
        var identity = ok(get("/identity-reviews/71", true));
        assertThat(identity.path("original").path("tournamentId").asString()).isEqualTo("3037");
        assertThat(identity.path("original").path("homeTeamId").asString()).isEqualTo("h");
        assertThat(identity.path("candidate").path("rows").get(0).asString()).isEqualTo("one");
        assertProblem(get("/identity-reviews/70", true), 404, "REVIEW_NOT_FOUND");
        assertProblem(get("/identity-reviews/72", true), 404, "REVIEW_NOT_FOUND");

        db.update("UPDATE fixtures SET home_team_id=NULL WHERE fixture_id=10");
        var missingHome = ok(get("/holds/70", true));
        assertThat(missingHome.path("homeTeamName").isNull()).isTrue();
        assertThat(missingHome.path("awayTeamName").asString()).isEqualTo("Away");
    }

    @Test void eachRequestRechecksTheMemberRoleAndValidatesPageArguments() throws Exception {
        assertThat(get("/holds", false).statusCode()).isEqualTo(401);
        for (String query : new String[]{"?limit=0", "?limit=101", "?limit=no", "?cursor=", "?cursor=a",
                "?cursor=" + cursor("18446744073709551616:1"), "?cursor=" + cursor("1:4294967296")}) {
            assertProblem(get("/holds" + query, true), 400, "INVALID_REQUEST");
        }
        assertProblem(get("/holds/0", true), 400, "INVALID_REQUEST");
        assertProblem(get("/holds/18446744073709551616", true), 400, "INVALID_REQUEST");
        assertProblem(get("/holds/18446744073709551615", true), 404, "REVIEW_NOT_FOUND");
        ok(get("/holds", true));
        db.update("UPDATE members SET is_operator=FALSE WHERE member_id=1");
        assertProblem(get("/holds", true), 403, "OPERATOR_REQUIRED");
        db.update("UPDATE members SET is_operator=TRUE WHERE member_id=1");
        ok(get("/holds", true));
    }

    @Test void restoreResetDeniesExistingSessionsUntilTheirMemberIsReapproved() throws Exception {
        String secondSid = "restore-second-session";
        sessions.createSessionIfAbsent(secondSid, new SessionPrincipal(new MemberId(BigInteger.TWO), "token"));
        db.update("UPDATE members SET is_operator=TRUE WHERE member_id=2");
        ok(get("/holds", SID));
        ok(get("/holds", secondSid));

        db.update("UPDATE members SET is_operator=FALSE WHERE is_operator=TRUE");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM members WHERE is_operator", Integer.class)).isZero();
        assertProblem(get("/holds", SID), 403, "OPERATOR_REQUIRED");
        assertProblem(get("/holds", secondSid), 403, "OPERATOR_REQUIRED");

        db.update("UPDATE members SET is_operator=TRUE WHERE member_id=2");
        assertProblem(get("/holds", SID), 403, "OPERATOR_REQUIRED");
        ok(get("/holds", secondSid));
    }

    @Test void recheckRejectsMalformedOrOutOfRangeRequestsBeforeScheduling() throws Exception {
        resultReview();
        assertThat(put("/holds/70/recheck", "not json", "https://other.example.test", "token").statusCode()).isEqualTo(403);
        assertThat(put("/holds/70/recheck", "not json", "https://app.example.test", "wrong").statusCode()).isEqualTo(403);
        for (var body : List.of("[]", "{", """
                {"expectedVersion":1,"expectedVersion":1,"reason":"근거"}
                """, """
                {"expectedVersion":1,"reason":"근거","unknown":true}
                """, """
                {"expectedVersion":"1","reason":"근거"}
                """, """
                {"expectedVersion":1.0,"reason":"근거"}
                """, """
                {"expectedVersion":1,"reason":false}
                """)) {
            assertProblem(recheck(body), 400, "INVALID_REQUEST");
        }
        for (var body : List.of("{}", """
                {"expectedVersion":null,"reason":"근거"}
                """, """
                {"expectedVersion":1,"reason":null}
                """, """
                {"expectedVersion":0,"reason":"근거"}
                """, """
                {"expectedVersion":4294967296,"reason":"근거"}
                """, """
                {"expectedVersion":9223372036854775808,"reason":"근거"}
                """, """
                {"expectedVersion":1,"reason":"  "}
                """, "{\"expectedVersion\":1,\"reason\":\"" + "🏟".repeat(501) + "\"}")) {
            assertProblem(recheck(body), 422, "INVALID_DECISION");
        }
        assertProblem(recheck("{\"expectedVersion\":2,\"reason\":\"근거\"}"), 409, "REVIEW_CHANGED");
        assertThat(db.queryForObject("SELECT state FROM fixture_reviews WHERE review_id=70", String.class)).isEqualTo("OPEN");
        assertThat(db.queryForObject("SELECT detail_step FROM fixture_tracking WHERE fixture_id=10", String.class)).isEqualTo("REVIEW");
        verifyNoInteractions(statPal);
    }

    @Test void simultaneousRecheckRequestsReturnOneStoredReservationWithoutFetchingStatPal() throws Exception {
        resultReview();
        var start = new CountDownLatch(1);
        JsonNode receipt;
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                start.await();
                return accepted(recheck("{\"expectedVersion\":1,\"reason\":\"  공식 확인  \"}"));
            });
            var second = pool.submit(() -> {
                start.await();
                return accepted(recheck("{\"expectedVersion\":1,\"reason\":\"공식 확인\"}"));
            });
            start.countDown();
            receipt = first.get(15, TimeUnit.SECONDS);
            assertThat(second.get(15, TimeUnit.SECONDS)).isEqualTo(receipt);
        }
        var decidedAt = db.queryForObject("SELECT decided_at_utc FROM fixture_reviews WHERE review_id=70", LocalDateTime.class);
        var slot = CollectionSlot.after(decidedAt.toInstant(ZoneOffset.UTC));
        assertThat(Instant.parse(receipt.path("scheduledAt").asString())).isEqualTo(slot);
        assertThat(receipt.path("state").asString()).isEqualTo("RECHECK_REQUESTED");
        assertThat(receipt.path("reviewId").asString()).isEqualTo("70");
        assertThat(receipt.path("fixtureId").asString()).isEqualTo("10");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM fixture_reviews WHERE state='RECHECK_REQUESTED'", Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT detail_step FROM fixture_tracking WHERE fixture_id=10", String.class)).isEqualTo("DUE_RECHECK");
        assertThat(db.queryForObject("SELECT next_detail_at_utc FROM fixture_tracking WHERE fixture_id=10", LocalDateTime.class))
                .isEqualTo(LocalDateTime.ofInstant(slot, ZoneOffset.UTC));
        assertThat(db.queryForObject("SELECT result_hold_since_utc FROM prediction_rounds WHERE fixture_id=10", LocalDateTime.class))
                .isEqualTo(LocalDateTime.parse("2026-11-01T12:00:00"));
        db.update("UPDATE prediction_rounds SET result_hold_since_utc=NULL WHERE fixture_id=10");
        db.update("UPDATE fixture_tracking SET detail_step='IDLE',detail_reason=NULL,next_detail_at_utc=NULL WHERE fixture_id=10");
        var archived = ok(get("/holds/70", true));
        assertThat(archived.path("holdSince").asString()).isEqualTo("2026-11-01T12:00:00Z");
        assertThat(archived.path("refundEligibleAt").asString()).isEqualTo("2026-11-02T12:00:00Z");
        assertThat(archived.path("nextCheckAt")).isEqualTo(receipt.path("scheduledAt"));
        assertProblem(recheck("{\"expectedVersion\":1,\"reason\":\"다른 사유\"}"), 409, "REVIEW_DECIDED");
        db.update("UPDATE members SET is_operator=FALSE WHERE member_id=1");
        assertProblem(recheck("{\"expectedVersion\":1,\"reason\":\"공식 확인\"}"), 403, "OPERATOR_REQUIRED");
        verifyNoInteractions(statPal);
    }

    @Test void manualStateReadsTheCurrentRevisionAndFiltersStatPalFixtures() throws Exception {
        manualFixture();
        fixture(11, 1, "SCHEDULED", "IDLE", null);
        var state = ok(get("/fixtures/10", true));
        assertThat(state.path("fixtureId").asString()).isEqualTo("10");
        assertThat(state.path("homeTeamId").asString()).isEqualTo("1");
        assertThat(state.path("awayTeamId").asString()).isEqualTo("2");
        assertThat(state.path("revision").asLong()).isEqualTo(4);
        assertThat(state.path("roundNo").asLong()).isEqualTo(2);
        assertThat(state.path("startsAt").asString()).isEqualTo("2030-01-01T00:00:00Z");
        assertThat(state.path("closesAt").asString()).isEqualTo("2029-12-31T23:55:00Z");
        assertProblem(get("/fixtures/11", true), 404, "FIXTURE_NOT_FOUND");
        assertProblem(get("/fixtures/12", true), 404, "FIXTURE_NOT_FOUND");
    }

    @Test void manualWritesRejectBadJsonAndInvalidFieldCombinationsWithoutChangingStoredState() throws Exception {
        manualFixture();
        var command = "\"commandId\":\"47638708-aef7-472c-a1df-ea2cea8df261\",";
        var mutation = command + "\"expectedRevision\":4,\"evidence\":\"근거\",";
        var registration = command + "\"home\":{\"existingId\":\"1\"},\"away\":{\"existingId\":\"2\"},"
                + "\"seasonKey\":\"2026\",\"startsAt\":\"2030-01-01T00:00:00Z\",\"evidence\":\"근거\",";
        assertProblem(manualPost("{" + registration + "\"league\":{\"existingId\":\"1\",\"unknown\":1}}"), 400, "INVALID_REQUEST");
        assertProblem(manualPost("{" + registration + "\"league\":{\"existingId\":\"1\",\"existingId\":\"1\"}}"), 400, "INVALID_REQUEST");
        assertProblem(manualPost("{" + registration + "\"league\":{\"existingId\":null,\"newName\":\"대회\"}}"),
                422, "INVALID_MANUAL_FIXTURE");
        assertProblem(manualPut("/odds", "{" + mutation + "\"home\":2,\"draw\":\"3\",\"away\":\"4\"}"), 400, "INVALID_REQUEST");
        assertProblem(manualPut("/odds", "{" + mutation.replace(":4", ":\"4\"") + "\"home\":\"2\",\"draw\":\"3\",\"away\":\"4\"}"),
                400, "INVALID_REQUEST");
        assertProblem(manualPut("/odds", "{" + mutation + "\"home\":\"1.1234567\",\"draw\":\"3\",\"away\":\"4\"}"),
                422, "INVALID_MANUAL_FIXTURE");
        assertProblem(manualPut("/schedule", "{" + mutation + "\"action\":\"POSTPONE\",\"startsAt\":null}"),
                422, "INVALID_MANUAL_FIXTURE");
        for (var wrongTime : List.of("2030-01-01T00:00:00", "2030-01-01T00:00:00.0000001Z", "2030-02-30T00:00:00Z")) {
            assertProblem(manualPut("/schedule", "{" + mutation + "\"action\":\"RESCHEDULE\",\"startsAt\":\"" + wrongTime + "\"}"),
                    422, "INVALID_MANUAL_FIXTURE");
        }
        assertProblem(manualPut("/result", "{" + mutation + "\"action\":\"HOLD\",\"homeGoals\":null}"),
                422, "INVALID_MANUAL_FIXTURE");
        assertProblem(manualPut("/result", "{" + mutation + "\"action\":\"CONFIRM\",\"homeGoals\":\"0\",\"awayGoals\":0}"),
                400, "INVALID_REQUEST");
        assertProblem(manualPut("/result", "{" + mutation + "\"action\":\"CONFIRM\",\"homeGoals\":65536,\"awayGoals\":0}"),
                422, "INVALID_MANUAL_FIXTURE");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM manual_fixture_commands", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM fixtures", Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT manual_revision FROM fixtures WHERE fixture_id=10", Long.class)).isEqualTo(4);
        verifyNoInteractions(statPal);
    }

    @Test void concurrentManualRegistrationsReturnOneStoredReceiptAndEvictOnlyAfterCreation() throws Exception {
        var league = db.queryForObject("SELECT league_id FROM leagues WHERE src_league_id='3037'", String.class);
        var calendar = "public:test-public:calendar:" + league + ":2030-01-02";
        redis.opsForValue().set(calendar, "[]");
        var active = "public:test-public:leagues:active";
        redis.opsForValue().set(active, "old-list");
        var command = "599f370f-35f5-4b0d-9be0-eba775bbe0bd";
        var first = registration(command, "{\"existingId\":\"" + league + "\"}", "2030-01-01T16:00:00.123456Z");
        var second = registration(command, "{\"existingId\":\"" + league + "\"}", "2030-01-02T01:00:00.123456+09:00");
        var responses = concurrentRegistrations(first, SID, second, SID);
        assertThat(responses).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(201, 200);
        JsonNode receipt = json.readTree(responses.getFirst().body());
        assertThat(json.readTree(responses.getLast().body())).isEqualTo(receipt);
        assertThat(receipt.path("action").asString()).isEqualTo("REGISTER");
        var state = receipt.path("state");
        var id = state.path("fixtureId").asString();
        assertThat(state.path("revision").asLong()).isOne();
        assertThat(state.path("roundNo").asLong()).isOne();
        assertThat(state.path("closesAt").asString()).isEqualTo("2030-01-01T15:55:00.123456Z");
        assertThat(responses.stream().filter(res -> res.statusCode() == 201).findFirst().orElseThrow()
                .headers().firstValue("Location")).contains(ROOT + "/fixtures/" + id);
        assertThat(ok(get("/fixtures/" + id, true))).isEqualTo(state);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM manual_fixture_commands WHERE action='REGISTER'", Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT opens_at_utc FROM prediction_rounds", LocalDateTime.class))
                .isEqualTo(LocalDateTime.parse("2029-12-31T16:00:00.123456"));
        assertThat(db.queryForObject("SELECT detail_step FROM fixture_tracking", String.class)).isEqualTo("IDLE");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM fixture_source_ids", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM fixture_preview_tasks", Integer.class)).isZero();
        assertThat(redis.hasKey(calendar)).isFalse();
        assertThat(redis.opsForValue().get(active)).isEqualTo("old-list");

        redis.opsForValue().set(calendar, "unchanged-on-replay");
        db.update("UPDATE fixtures SET manual_revision=2");
        assertThat(ok(manualPost(first))).isEqualTo(receipt);
        assertThat(redis.opsForValue().get(calendar)).isEqualTo("unchanged-on-replay");
        assertProblem(manualPost(first.replace("등록 근거", "다른 근거")), 409, "MANUAL_COMMAND_CONFLICT");
        verifyNoInteractions(statPal);
    }

    @Test void twoOperatorsCompetingForOneNewLeagueNameCreateOnlyOneLeague() throws Exception {
        db.update("UPDATE members SET is_operator=TRUE WHERE member_id IN (1,2)");
        var secondSid = "second-operations-test-session";
        sessions.createSessionIfAbsent(secondSid, new SessionPrincipal(new MemberId(BigInteger.TWO), "token"));
        var active = "public:test-public:leagues:active";
        redis.opsForValue().set(active, "old-list");
        var league = "{\"newName\":\" 새 축구 대회 \"}";
        var first = registration("599f370f-35f5-4b0d-9be0-eba775bbe0bd", league, "2030-01-01T10:00:00Z");
        var second = registration("f0986459-80e3-45d4-bee8-2d6460648d12", league, "2030-01-02T10:00:00Z");
        var responses = concurrentRegistrations(first, SID, second, secondSid);
        assertThat(responses).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(201, 409);
        assertProblem(responses.stream().filter(res -> res.statusCode() == 409).findFirst().orElseThrow(),
                409, "MANUAL_ENTITY_CONFLICT");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM leagues WHERE name='새 축구 대회' AND origin='MANUAL' AND enabled",
                Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM fixtures", Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM manual_fixture_commands", Integer.class)).isOne();
        assertThat(redis.hasKey(active)).isFalse();
        verifyNoInteractions(statPal);
    }

    @Test void aFailedReceiptInsertRollsBackTheWholeRegistrationAndLeavesPublicCacheIntact() throws Exception {
        var active = "public:test-public:leagues:active";
        redis.opsForValue().set(active, "old-list");
        var body = registration("599f370f-35f5-4b0d-9be0-eba775bbe0bd", "{\"newName\":\"Rollback league\"}", "2030-01-01T10:00:00Z")
                .replace("{\"existingId\":\"1\"}", "{\"newName\":\"Rollback home\"}");
        db.execute("ALTER TABLE manual_fixture_commands ADD CONSTRAINT ck_test_reject_registration CHECK (action<>'REGISTER')");
        try {
            var request = json.readValue(body, ManualFixtureRequests.Registration.class);
            assertThatThrownBy(() -> operations.registerManualFixture(new MemberId(BigInteger.ONE), request))
                    .isInstanceOf(DataAccessException.class).hasMessageContaining("ck_test_reject_registration");
        } finally {
            db.execute("ALTER TABLE manual_fixture_commands DROP CHECK ck_test_reject_registration");
        }
        for (var table : List.of("fixtures", "fixture_tracking", "fixture_markets", "prediction_rounds", "manual_fixture_commands")) {
            assertThat(db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class)).as(table).isZero();
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM leagues WHERE origin='MANUAL'", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM teams WHERE origin='MANUAL'", Integer.class)).isZero();
        assertThat(redis.opsForValue().get(active)).isEqualTo("old-list");
        assertThat(manualPost(body).statusCode()).isEqualTo(201);
        assertThat(redis.hasKey(active)).isFalse();
        verifyNoInteractions(statPal);
    }

    @Test void aManualQuoteCanBeAppliedOncePerRevisionAndReplayedAfterTheCutoff() throws Exception {
        manualFixture();
        var secondSid = "second-operations-test-session";
        db.update("UPDATE members SET is_operator=TRUE WHERE member_id IN (1,2)");
        sessions.createSessionIfAbsent(secondSid, new SessionPrincipal(new MemberId(BigInteger.TWO), "token"));
        var first = odds("1803405a-2191-4dbe-8132-d9b5e7249d94", "2.50");
        var second = odds("7c61942c-f284-4488-8067-330a9dfb98f5", "2.50");
        var start = new CountDownLatch(1);
        HttpResponse<String> left;
        HttpResponse<String> right;
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> {
                start.await();
                return manualPut("/odds", first);
            });
            var two = pool.submit(() -> {
                start.await();
                return write("/fixtures/10/odds", second, "https://app.example.test", "token", "PUT", secondSid);
            });
            start.countDown();
            left = one.get(15, TimeUnit.SECONDS);
            right = two.get(15, TimeUnit.SECONDS);
        }
        assertThat(List.of(left, right)).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(200, 409);
        var receipt = ok(left.statusCode() == 200 ? left : right);
        assertProblem(left.statusCode() == 409 ? left : right, 409, "MANUAL_FIXTURE_CHANGED");
        assertThat(receipt.path("state").path("revision").asLong()).isEqualTo(5);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM manual_fixture_commands WHERE action='PUBLISH_ODDS'", Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT home_odds FROM fixture_markets", BigDecimal.class)).isEqualByComparingTo("2.50");
        assertThat(db.queryForObject("SELECT draw_odds FROM fixture_markets", BigDecimal.class)).isEqualByComparingTo("3.20");
        assertThat(db.queryForObject("SELECT away_odds FROM fixture_markets", BigDecimal.class)).isEqualByComparingTo("4");
        assertThat(db.queryForObject("SELECT odds_source FROM fixture_markets", String.class)).isEqualTo("MANUAL");
        assertThat(db.queryForObject("SELECT BIN_TO_UUID(manual_odds_command_id) FROM fixture_markets", String.class))
                .isEqualTo(receipt.path("commandId").asString());
        assertThat(db.queryForObject("""
                SELECT COUNT(*) FROM fixture_markets
                WHERE odds_obs_utc IS NULL AND quoted_at_utc IS NULL AND bookmaker_key IS NULL AND bookmaker_name IS NULL
                """, Integer.class)).isOne();

        db.update("UPDATE fixture_markets SET closes_at_utc=UTC_TIMESTAMP(6)");
        var retry = left.statusCode() == 200 ? first : second;
        var sid = left.statusCode() == 200 ? SID : secondSid;
        assertThat(ok(write("/fixtures/10/odds", retry.replace("2.50", "2.500000"),
                "https://app.example.test", "token", "PUT", sid))).isEqualTo(receipt);
        assertProblem(manualPut("/odds", odds("d2ff77fd-68fb-4dc5-8984-05db3d39752c", "2.6")
                .replace("\"expectedRevision\":4", "\"expectedRevision\":5")), 409, "MARKET_CLOSED");
        assertThat(db.queryForObject("SELECT manual_revision FROM fixtures", Long.class)).isEqualTo(5);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM manual_fixture_commands", Integer.class)).isOne();
        verifyNoInteractions(statPal);
    }

    @Test void atTheExactWriterCutoffANewManualQuoteWritesNothing() {
        manualFixture();
        var cutoff = Instant.parse("2029-12-31T23:55:00Z");
        var input = json.readValue(odds("1803405a-2191-4dbe-8132-d9b5e7249d94", "2.50"), ManualFixtureRequests.Odds.class);
        var tx = new TransactionTemplate(transactions);
        assertThatThrownBy(() -> tx.executeWithoutResult(transaction -> {
            jdbc.sql("SET timestamp=?").param(cutoff.getEpochSecond()).update();
            try {
                assertThat(jdbc.sql("SELECT UTC_TIMESTAMP(6)").query(LocalDateTime.class).single())
                        .isEqualTo(LocalDateTime.ofInstant(cutoff, ZoneOffset.UTC));
                operations.publishManualOdds(new MemberId(BigInteger.ONE), new FixtureId(BigInteger.TEN), input);
            } finally {
                jdbc.sql("SET timestamp=DEFAULT").update();
            }
        })).isInstanceOfSatisfying(ResponseStatusException.class, problem -> assertThat(problem.getReason()).isEqualTo("MARKET_CLOSED"));
        assertThat(db.queryForObject("SELECT manual_revision FROM fixtures", Long.class)).isEqualTo(4);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM fixture_markets WHERE odds_source IS NOT NULL", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM manual_fixture_commands", Integer.class)).isZero();
    }

    @Test void manualStartHoldAndConfirmSettleThroughTheRealWorker() throws Exception {
        var state = registerOpenManualPick();
        String fixtureId = state.path("fixtureId").asString();
        String fixture = "/fixtures/" + fixtureId;
        var kickoff = Instant.parse(state.path("startsAt").asString());
        var calendar = "public:test-public:calendar:" + state.path("leagueId").asString() + ":"
                + kickoff.atZone(java.time.ZoneId.of("Asia/Seoul")).toLocalDate();
        redis.opsForValue().set(calendar, "cached-calendar");
        var start = """
                {"commandId":"d3be85ac-8189-42c3-b568-e5ce4e0366dd","expectedRevision":2,"action":"START","evidence":"실제 시작"}
                """;
        var started = ok(put(fixture + "/schedule", start, "https://app.example.test", "token"));
        assertThat(started.path("state").path("phase").asString()).isEqualTo("LIVE");
        assertThat(redis.hasKey(calendar)).isFalse();
        redis.opsForValue().set(calendar, "cache-after-start");
        assertThat(ok(put(fixture + "/schedule", start, "https://app.example.test", "token"))).isEqualTo(started);
        assertThat(redis.opsForValue().get(calendar)).isEqualTo("cache-after-start");

        var hold = """
                {"commandId":"63c608f7-ec06-4e87-977c-7a9786e25a9c","expectedRevision":3,"action":"HOLD","evidence":"점수 대기"}
                """;
        assertThat(ok(put(fixture + "/result", hold, "https://app.example.test", "token"))
                .path("state").path("phase").asString()).isEqualTo("FINISHED");
        assertThat(db.queryForObject("SELECT detail_reason FROM fixture_tracking WHERE fixture_id=?", String.class, fixtureId))
                .isEqualTo("MANUAL_RESULT_UNVERIFIED");
        assertThat(db.queryForObject("SELECT status FROM predictions", String.class)).isEqualTo("OPEN");
        var reviewPath = "/holds/" + db.queryForObject("SELECT review_id FROM fixture_reviews", String.class);
        var openReview = ok(get(reviewPath, true));
        var holdSince = Instant.parse(openReview.path("holdSince").asString());
        assertThat(Instant.parse(openReview.path("refundEligibleAt").asString())).isEqualTo(holdSince.plusSeconds(86_400));
        await().atMost(Duration.ofSeconds(10)).until(initialization::isReady);
        ReadyWorkerPools.startWithoutPolling(workers);

        var confirm = """
                {"commandId":"cf328b12-ce79-4aac-b87f-709f6cfaaf1f","expectedRevision":4,"action":"CONFIRM",
                 "homeGoals":2,"awayGoals":1,"evidence":"정규시간 결과"}
                """;
        redis.opsForValue().set(calendar, "before-failed-confirmation");
        db.execute("""
                ALTER TABLE manual_fixture_commands
                ADD CONSTRAINT ck_test_reject_confirmation CHECK (action<>'CONFIRM_RESULT')
                """);
        try {
            assertProblem(put(fixture + "/result", confirm, "https://app.example.test", "token"), 500, "INTERNAL_ERROR");
            assertThat(db.queryForObject("SELECT COUNT(*) FROM fixture_results", Integer.class)).isZero();
            assertThat(db.queryForObject("SELECT state FROM fixture_reviews", String.class)).isEqualTo("OPEN");
            assertThat(ok(get(reviewPath, true))).isEqualTo(openReview);
            assertThat(db.queryForObject("SELECT status FROM predictions", String.class)).isEqualTo("OPEN");
            assertThat(redis.opsForValue().get(calendar)).isEqualTo("before-failed-confirmation");
        } finally {
            db.execute("ALTER TABLE manual_fixture_commands DROP CHECK ck_test_reject_confirmation");
        }
        var confirmed = ok(put(fixture + "/result", confirm, "https://app.example.test", "token"));
        assertThat(confirmed.path("state").path("revision").asLong()).isEqualTo(5);
        assertThat(db.queryForObject("SELECT reason FROM prediction_rounds", String.class)).isEqualTo("NORMAL");
        assertThat(db.queryForObject("SELECT state FROM fixture_reviews", String.class)).isEqualTo("MANUAL_CLOSED");
        var closedReview = ok(get(reviewPath, true));
        assertThat(closedReview.path("holdSince")).isEqualTo(openReview.path("holdSince"));
        assertThat(closedReview.path("refundEligibleAt")).isEqualTo(openReview.path("refundEligibleAt"));
        assertThat(closedReview.path("evidence")).isEqualTo(openReview.path("evidence"));
        assertThat(db.queryForObject("SELECT result_hold_since_utc FROM prediction_rounds", LocalDateTime.class)).isNull();
        // 이전 앱이 만든 종결 리뷰는 같은 경기·회차의 수동 명령 영수증으로 시각을 복구한다.
        db.update("UPDATE fixture_reviews SET candidate=JSON_REMOVE(candidate,'$._holdTiming')");
        assertThat(ok(get(reviewPath, true))).isEqualTo(closedReview);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(db.queryForObject("SELECT status FROM predictions", String.class)).isEqualTo("WON");
            assertThat(db.queryForObject("SELECT balance FROM point_wallets", BigDecimal.class)).isEqualByComparingTo("1150");
            assertThat(db.queryForObject("SELECT delta_points FROM point_entries WHERE entry_kind='RETURN'", BigDecimal.class))
                    .isEqualByComparingTo("250");
        });
        assertThat(ok(put(fixture + "/result", confirm, "https://app.example.test", "token"))).isEqualTo(confirmed);
        assertProblem(put(fixture + "/result", confirm.replace("정규시간 결과", "다른 근거"),
                "https://app.example.test", "token"), 409, "MANUAL_COMMAND_CONFLICT");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM point_entries WHERE entry_kind='RETURN'", Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM fixture_preview_tasks", Integer.class)).isZero();
        var scrape = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + managementPort + "/actuator/prometheus"))
                .header("Authorization", "Bearer test-token").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(scrape.statusCode()).isEqualTo(200);
        assertThat(scrape.body()).contains("pickoff_prediction_place_duration_seconds_bucket",
                "outcome=\"created\"", "pickoff_fixture_cache_hits_total", "pickoff_fixture_db_fallbacks_total");
        verifyNoInteractions(statPal);
    }

    @Test void manualSchedulePreservesTheRoundAtTwentyFourHoursAndReplacesItJustAfter() throws Exception {
        manualFixture();
        var shortDelay = """
                {"commandId":"f8ee0408-11b5-4500-8e8e-cff2b7e8bdc1","expectedRevision":4,"action":"RESCHEDULE",
                 "startsAt":"2030-01-02T00:00:00Z","evidence":"24시간 연기"}
                """;
        var first = ok(manualPut("/schedule", shortDelay));
        assertThat(first.path("state").path("roundNo").asLong()).isEqualTo(2);
        assertThat(first.path("state").path("closesAt").asString()).isEqualTo("2030-01-01T23:55:00Z");
        var longDelay = shortDelay.replace("f8ee0408", "f8ee0409").replace("Revision\":4", "Revision\":5")
                .replace("00:00:00Z", "00:00:00.000001Z");
        var second = ok(manualPut("/schedule", longDelay));
        assertThat(second.path("state").path("roundNo").asLong()).isEqualTo(3);
        assertThat(db.queryForObject("SELECT reason FROM prediction_rounds WHERE round_no=2", String.class))
                .isEqualTo("POSTPONED_OVER_24H");
        var postpone = """
                {"commandId":"f8ee0410-11b5-4500-8e8e-cff2b7e8bdc1","expectedRevision":6,"action":"POSTPONE","evidence":"시각 미정"}
                """;
        var suspended = ok(manualPut("/schedule", postpone));
        assertThat(suspended.path("state").path("startsAt").isNull()).isTrue();
        assertThat(suspended.path("state").path("phase").asString()).isEqualTo("POSTPONED");
        var cancel = postpone.replace("f8ee0410", "f8ee0411").replace("Revision\":6", "Revision\":7")
                .replace("POSTPONE", "CANCEL");
        assertThat(ok(manualPut("/schedule", cancel)).path("state").path("phase").asString()).isEqualTo("CANCELLED");
        assertThat(db.queryForObject("SELECT reason FROM fixture_results", String.class)).isEqualTo("CANCELLED");
        assertThat(db.queryForObject("SELECT reason FROM prediction_rounds WHERE round_no=3", String.class)).isEqualTo("CANCELLED");

        assertThat(ok(manualPut("/schedule", shortDelay))).isEqualTo(first);
        assertThat(db.queryForObject("SELECT manual_revision FROM fixtures WHERE fixture_id=10", Long.class)).isEqualTo(8);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM manual_fixture_commands", Integer.class)).isEqualTo(4);
        verifyNoInteractions(statPal);
    }

    @Test void aDueRefundSealsTheRoundAndReplaysTheFirstDecisionWithoutCreatingAFixtureResult() throws Exception {
        resultReview();
        db.update("UPDATE prediction_rounds SET result_hold_since_utc=UTC_TIMESTAMP(6) WHERE fixture_id=10");
        var request = "{\"expectedVersion\":1,\"reason\":\"공식 점수 확인 불가\"}";
        assertProblem(put("/holds/70/refund", request, "https://app.example.test", "token"), 409, "REFUND_NOT_DUE");
        db.update("UPDATE prediction_rounds SET result_hold_since_utc=UTC_TIMESTAMP(6)-INTERVAL 25 HOUR WHERE fixture_id=10");
        var receipt = ok(put("/holds/70/refund", request, "https://app.example.test", "token"));
        assertThat(receipt.path("reason").asString()).isEqualTo("RESULT_TIMEOUT");
        assertThat(ok(put("/holds/70/refund", request, "https://app.example.test", "token"))).isEqualTo(receipt);
        assertProblem(put("/holds/70/refund", request.replace("확인 불가", "다른 근거"), "https://app.example.test", "token"),
                409, "REVIEW_DECIDED");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM fixture_results", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM prediction_rounds WHERE snapshot IS NOT NULL", Integer.class)).isOne();
        verifyNoInteractions(statPal);
    }

    private JsonNode registerOpenManualPick() throws Exception {
        var now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var registration = manualPost(registration("61abd58a-c992-4876-b72b-86585db88be8",
                "{\"newName\":\"Operations Cup\"}", now.plusSeconds(3_600).toString()));
        assertThat(registration.statusCode()).as(registration.body()).isEqualTo(201);
        var state = json.readTree(registration.body()).path("state");
        String fixture = "/fixtures/" + state.path("fixtureId").asString();
        var odds = odds("34163bda-a91a-4380-a69a-aa98b7872c5d", "2.50").replace("\"expectedRevision\":4", "\"expectedRevision\":1");
        ok(put(fixture + "/odds", odds, "https://app.example.test", "token"));
        new TransactionTemplate(transactions).executeWithoutResult(
                transaction -> wallets.openWallet(new MemberId(BigInteger.ONE)));

        var pick = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + fixture + "/prediction"))
                .header("Cookie", "__Host-session=" + SID).header("Origin", "https://app.example.test")
                .header("X-CSRF-Token", "token").header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"side\":\"HOME\",\"stakePoints\":100}")).build();
        var placed = client.send(pick, HttpResponse.BodyHandlers.ofString());
        assertThat(placed.statusCode()).as(placed.body()).isEqualTo(201);
        return state;
    }

    @Test void aLateManualFinalAndARefundKeepOneRoundDecisionAndOneReturn() throws Exception {
        var fixture = "/fixtures/" + registerOpenManualPick().path("fixtureId").asString();
        var hold = """
                {"commandId":"ffcb1c84-2cac-472d-955e-7a01758a34ac","expectedRevision":2,"action":"HOLD","evidence":"종료 확인"}
                """;
        ok(put(fixture + "/result", hold, "https://app.example.test", "token"));
        db.update("UPDATE prediction_rounds SET result_hold_since_utc=UTC_TIMESTAMP(6)-INTERVAL 25 HOUR");
        var reviewId = db.queryForObject("SELECT review_id FROM fixture_reviews", String.class);
        await().atMost(Duration.ofSeconds(10)).until(initialization::isReady);
        ReadyWorkerPools.startWithoutPolling(workers);

        var confirm = """
                {"commandId":"0fd7fc53-d065-4c62-9423-a67319e68416","expectedRevision":3,"action":"CONFIRM",
                 "homeGoals":2,"awayGoals":1,"evidence":"뒤늦게 확인한 득점"}
                """;
        var refund = """
                {"expectedVersion":1,"reason":"결과 보류 기한 경과"}
                """;
        var start = new CountDownLatch(1);
        HttpResponse<String> refundResponse;
        try (var pool = Executors.newFixedThreadPool(2)) {
            var finalCall = pool.submit(() -> {
                start.await();
                return put(fixture + "/result", confirm, "https://app.example.test", "token");
            });
            var refundCall = pool.submit(() -> {
                start.await();
                return put("/holds/" + reviewId + "/refund", refund, "https://app.example.test", "token");
            });
            start.countDown();
            ok(finalCall.get(15, TimeUnit.SECONDS));
            refundResponse = refundCall.get(15, TimeUnit.SECONDS);
        }
        boolean refunded = refundResponse.statusCode() == 200;
        if (refunded) assertThat(ok(refundResponse).path("reason").asString()).isEqualTo("RESULT_TIMEOUT");
        else assertProblem(refundResponse, 409, "REVIEW_DECIDED");
        assertThat(db.queryForObject("SELECT winner FROM fixture_results", String.class)).isEqualTo("HOME");
        assertThat(db.queryForObject("SELECT reason FROM prediction_rounds", String.class))
                .isEqualTo(refunded ? "RESULT_TIMEOUT" : "NORMAL");
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(db.queryForObject("SELECT status FROM predictions", String.class)).isEqualTo(refunded ? "VOID" : "WON");
            assertThat(db.queryForObject("SELECT delta_points FROM point_entries WHERE entry_kind='RETURN'", BigDecimal.class))
                    .isEqualByComparingTo(refunded ? "100" : "250");
        });
        verifyNoInteractions(statPal);
    }

    @Test void resultAndUnscheduledPostponementUseDifferentTwentyFourHourBoundaries() {
        resultReview();
        fixture(11, 1, "POSTPONED", "REVIEW", "POSTPONED");
        db.update("UPDATE prediction_rounds SET result_hold_since_utc='2030-01-01 00:00:00' WHERE fixture_id=10");
        db.update("UPDATE prediction_rounds SET postponed_since_utc='2030-01-01 00:01:00' WHERE fixture_id=11");
        var result = new RoundKey(new FixtureId(BigInteger.TEN), 1);
        var postponed = new RoundKey(new FixtureId(BigInteger.valueOf(11)), 1);
        var edge = BigDecimal.valueOf(Instant.parse("2030-01-02T00:00:00Z").getEpochSecond());
        new TransactionTemplate(transactions).executeWithoutResult(transaction -> {
            try {
                jdbc.sql("SET timestamp=?").param(edge.subtract(new BigDecimal("0.000001"))).update();
                assertThat(roundRows.refundableHold(result)).isEmpty();
                jdbc.sql("SET timestamp=?").param(edge).update();
                assertThat(roundRows.refundableHold(result)).contains(RoundState.Reason.RESULT_TIMEOUT);
                assertThat(roundRows.refundableHold(postponed)).isEmpty();
                jdbc.sql("SET timestamp=?").param(edge.add(new BigDecimal("0.000001"))).update();
                assertThat(roundRows.refundableHold(postponed)).contains(RoundState.Reason.POSTPONEMENT_TIMEOUT);
            } finally {
                jdbc.sql("SET timestamp=DEFAULT").update();
            }
        });
    }

    @Test void keepingTheOriginalBindsTheCorrectionButBlocksAdmissionUntilOfficialDetail() throws Exception {
        identityReview("a", "fixed-main", "original-fallback", "2030-01-01T10:00:00Z");
        var request = identityCommand("KEEP_ORIGINAL");
        var receipt = ok(put("/identity-reviews/70/decision", request, "https://app.example.test", "token"));
        assertThat(receipt.path("step").asString()).isEqualTo("DUE");
        assertThat(ok(put("/identity-reviews/70/decision", request, "https://app.example.test", "token"))).isEqualTo(receipt);
        assertThat(db.queryForObject("SELECT detail_reason FROM fixture_tracking WHERE fixture_id=10", String.class))
                .isEqualTo("UNKNOWN_STATUS");
        var fixture = new FixtureId(BigInteger.TEN);
        var round = new RoundKey(fixture, 1);
        var tx = new TransactionTemplate(transactions);
        var beforeRecheck = tx.execute(transaction -> matchRows.lockFixtureAndMarketForShare(fixture).orElseThrow().blockReason());
        assertThat(beforeRecheck).isEqualTo(FixtureMarket.BlockReason.IDENTITY);

        var slot = Instant.parse("2030-01-01T07:00:00Z");
        db.update("UPDATE fixture_tracking SET next_detail_at_utc='2030-01-01 07:00:01.000001' WHERE fixture_id=10");
        var job = feed.findDue(slot.plusSeconds(2)).stream().filter(candidate -> candidate.scope() instanceof FeedScope.Detail)
                .findFirst().orElseThrow();
        assertThat(job.slotUtc()).isEqualTo(slot);
        assertThat(job.targets().getFirst().evidenceNotBefore()).isEqualTo(slot.plusSeconds(1).plusNanos(1000));
        var identity = new ObservedFixture.Identity("3037", "2026", "h", "a");
        var date = java.time.LocalDate.parse("2030-01-01");
        var req = new ObservedFixture.Request(ObservedFixture.Endpoint.DETAIL, "after-operator-review", "3037", date,
                slot.plusSeconds(2), slot.plusSeconds(3), null);
        tx.executeWithoutResult(transaction -> {
            jdbc.sql("SET timestamp=?").param(slot.plusSeconds(3).getEpochSecond()).update();
            try {
                var observation = new ObservedFixture(req, identity, "fixed-main", date, ObservedFixture.Phase.SCHEDULED, "NS");
                matches.confirmResult(round, new ResultEvidence.Status(observation, null, null));
            } finally {
                jdbc.sql("SET timestamp=DEFAULT").update();
            }
        });
        assertThat(db.queryForObject("SELECT detail_step FROM fixture_tracking WHERE fixture_id=10", String.class)).isEqualTo("IDLE");
        var afterRecheck = tx.execute(transaction -> matchRows.lockFixtureAndMarketForShare(fixture).orElseThrow().blockReason());
        assertThat(afterRecheck).isNull();
        verifyNoInteractions(statPal);
    }

    @Test void aSplitCreatesOnlyOneNewFixtureAndPreservesTheOriginalBindings() throws Exception {
        identityReview("other", "original-main", "independent-fallback", "2030-01-02T14:00:00Z");
        var request = identityCommand("SPLIT");
        var first = ok(put("/identity-reviews/70/decision", request, "https://app.example.test", "token"));
        var split = first.path("splitFixtureId").asString();
        assertThat(split).isNotEqualTo("10");
        assertThat(ok(put("/identity-reviews/70/decision", request, "https://app.example.test", "token"))).isEqualTo(first);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM fixtures", Integer.class)).isEqualTo(2);
        assertThat(db.queryForObject("SELECT away_team_id FROM fixtures WHERE fixture_id=10", Long.class)).isEqualTo(2);
        assertThat(db.queryForObject("SELECT away_team_id FROM fixtures WHERE fixture_id=?", Long.class, split)).isEqualTo(3);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM fixture_source_ids WHERE source_value='original-main'", Integer.class))
                .isEqualTo(2);
        assertThat(db.queryForObject("SELECT fixture_id FROM fixture_source_ids WHERE source_value='independent-fallback'", String.class))
                .isEqualTo(split);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM fixture_results", Integer.class)).isZero();
        verifyNoInteractions(statPal);
    }

    @Test void replacementRequiresCorroboratingEvidenceAndVoidsOnlyTheOriginalRound() throws Exception {
        identityReview("other", "original-main", "independent-fallback", "2030-01-01T10:00:00Z");
        var request = identityCommand("REPLACED");
        assertProblem(put("/identity-reviews/70/decision", request, "https://app.example.test", "token"), 409, "REVIEW_CHANGED");
        assertThat(db.queryForObject("SELECT state FROM fixture_reviews", String.class)).isEqualTo("OPEN");
        db.update("""
                UPDATE fixture_reviews SET candidate=JSON_SET(candidate,'$.aliases[1].value','original-fallback'),
                    evidence_version=evidence_version+1 WHERE review_id=70
                """);
        request = request.replace("\"expectedVersion\":1", "\"expectedVersion\":2");
        var receipt = ok(put("/identity-reviews/70/decision", request, "https://app.example.test", "token"));
        assertThat(receipt.path("decision").asString()).isEqualTo("VOID");
        assertThat(receipt.path("reason").asString()).isEqualTo("REPLACED");
        assertThat(db.queryForObject("SELECT reason FROM prediction_rounds WHERE fixture_id=10", String.class))
                .isEqualTo("REPLACED");
        assertThat(db.queryForObject("SELECT operator_ref FROM fixture_results WHERE fixture_id=10", String.class))
                .isEqualTo("1");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM fixtures", Integer.class)).isOne();
        assertThat(ok(put("/identity-reviews/70/decision", request, "https://app.example.test", "token"))).isEqualTo(receipt);
        verifyNoInteractions(statPal);
    }

    private static String identityCommand(String action) {
        return """
                {"action":"%s","expectedVersion":1,"reason":"공식 자료 확인"}
                """.formatted(action);
    }

    private static void identityReview(String away, String main, String fallback, String kickoff) {
        fixture(10, 1, "SCHEDULED", "REVIEW", "IDENTITY");
        db.update("UPDATE fixtures SET starts_at_utc='2030-01-01 10:00:00' WHERE fixture_id=10");
        db.update("""
                INSERT INTO fixture_source_ids(fixture_id,id_kind,source_value)
                VALUES(10,'MAIN','original-main'),(10,'FALLBACK_1','original-fallback')
                """);
        var candidate = """
                {"reason":"AMBIGUOUS_SCHEDULE",
                 "identity":{"tournamentId":"3037","season":"2026","homeTeamId":"h","awayTeamId":"%s"},
                 "sourceDate":"%s","kickoff":"%s",
                 "aliases":[{"kind":"MAIN","value":"%s"},{"kind":"FALLBACK_1","value":"%s"}]}
                """.formatted(away, kickoff.substring(0, 10), kickoff, main, fallback);
        db.update("""
                INSERT INTO fixture_reviews(review_id,fixture_id,round_no,review_kind,candidate,opened_at_utc)
                VALUES(70,10,1,'IDENTITY',CAST(? AS JSON),UTC_TIMESTAMP(6))
                """, candidate);
    }

    private static String odds(String command, String home) {
        return """
                {"commandId":"%s","expectedRevision":4,"home":"%s","draw":"3.20","away":"4","evidence":"배당 근거"}
                """.formatted(command, home);
    }

    private List<HttpResponse<String>> concurrentRegistrations(String first, String firstSid, String second, String secondSid) throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(() -> {
                start.await();
                return manualPost(first, firstSid);
            });
            var right = pool.submit(() -> {
                start.await();
                return manualPost(second, secondSid);
            });
            start.countDown();
            return List.of(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS));
        }
    }

    private static String registration(String command, String league, String kickoff) {
        return """
                {"commandId":"%s","league":%s,"home":{"existingId":"1"},"away":{"existingId":"2"},
                 "seasonKey":"2030","startsAt":"%s","evidence":"등록 근거"}
                """.formatted(command, league, kickoff);
    }

    private static void manualFixture() {
        db.update("""
                INSERT INTO fixtures(fixture_id,league_id,sport_code,season_key,home_team_id,away_team_id,
                    starts_at_utc,phase,schedule_obs_utc,origin,manual_revision)
                SELECT 10,league_id,'soccer','2026',1,2,'2030-01-01','SCHEDULED',UTC_TIMESTAMP(6),'MANUAL',4
                FROM leagues WHERE src_league_id='3037'
                """);
        db.update("""
                INSERT INTO prediction_rounds(fixture_id,round_no,base_starts_at_utc,created_at_utc)
                VALUES(10,2,'2030-01-01',UTC_TIMESTAMP(6))
                """);
        db.update("""
                INSERT INTO fixture_markets(fixture_id,round_no,selection_rule,result_basis,closes_at_utc)
                VALUES(10,2,'THREE_WAY','REGULATION','2029-12-31 23:55:00')
                """);
        db.update("INSERT INTO fixture_tracking(fixture_id) VALUES(10)");
    }

    private static void resultReview() {
        fixture(10, 1, "FINISHED", "REVIEW", "MISSING_SCORE");
        db.update("UPDATE prediction_rounds SET result_hold_since_utc='2026-11-01 12:00:00' WHERE fixture_id=10");
        db.update("""
                INSERT INTO fixture_reviews(review_id,fixture_id,round_no,review_kind,candidate,opened_at_utc)
                VALUES(70,10,1,'RESULT',JSON_OBJECT('reason','MISSING_SCORE'),'2026-11-01 12:00:00')
                """);
    }

    private static void fixture(long id, int round, String phase, String step, String reason) {
        db.update("""
                INSERT INTO fixtures(fixture_id,league_id,sport_code,season_key,home_team_id,away_team_id,
                    source_date,phase,schedule_obs_utc)
                SELECT ?,league_id,'soccer','2026',1,2,'2030-01-01',?,UTC_TIMESTAMP(6)
                FROM leagues WHERE src_league_id='3037'
                """, id, phase);
        db.update("""
                INSERT INTO prediction_rounds(fixture_id,round_no,base_starts_at_utc,created_at_utc)
                VALUES(?,?,'2030-01-01',UTC_TIMESTAMP(6))
                """, id, round);
        db.update("""
                INSERT INTO fixture_markets(fixture_id,round_no,selection_rule,result_basis,market_key)
                VALUES(?,?,'THREE_WAY','REGULATION','1834')
                """, id, round);
        db.update("""
                INSERT INTO fixture_tracking(fixture_id,detail_step,detail_reason,next_detail_at_utc)
                VALUES(?,?,?,IF(?='WAIT_HOUR','2030-01-01 01:00:00',NULL))
                """, id, step, reason, step);
    }

    private HttpResponse<String> get(String path, boolean authenticated) throws Exception {
        return get(path, authenticated ? SID : null);
    }

    private HttpResponse<String> get(String path, String sid) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + ROOT + path));
        if (sid != null) request.header("Cookie", "__Host-session=" + sid);
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> recheck(String body) throws Exception {
        return put("/holds/70/recheck", body, "https://app.example.test", "token");
    }

    private HttpResponse<String> manualPost(String body) throws Exception {
        return manualPost(body, SID);
    }

    private HttpResponse<String> manualPost(String body, String sid) throws Exception {
        return write("/fixtures", body, "https://app.example.test", "token", "POST", sid);
    }

    private HttpResponse<String> manualPut(String suffix, String body) throws Exception {
        return put("/fixtures/10" + suffix, body, "https://app.example.test", "token");
    }

    private HttpResponse<String> put(String path, String body, String origin, String csrf) throws Exception {
        return write(path, body, origin, csrf, "PUT", SID);
    }

    private HttpResponse<String> write(String path, String body, String origin, String csrf, String method, String sid) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + ROOT + path))
                .header("Cookie", "__Host-session=" + sid).header("Origin", origin)
                .header("X-CSRF-Token", csrf).header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        return json.readTree(response.body());
    }

    private JsonNode accepted(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        return json.readTree(response.body());
    }

    private void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(json.readTree(response.body()).path("code").asString()).isEqualTo(code);
    }

    private static String cursor(String key) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(key.getBytes(StandardCharsets.US_ASCII));
    }
}
