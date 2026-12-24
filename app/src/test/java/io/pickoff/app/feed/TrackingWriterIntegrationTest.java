package io.pickoff.app.feed;

import static io.pickoff.app.common.time.CollectionSlot.after;
import static io.pickoff.app.common.time.CollectionSlot.at;
import static io.pickoff.app.match.ObservedFixture.Endpoint.DETAIL;
import static io.pickoff.app.match.ObservedFixture.Endpoint.LIVE;

import static org.junit.jupiter.api.Assertions.*;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.match.*;
import io.pickoff.app.match.CollectionTargets.*;
import io.pickoff.app.match.repository.MatchRepository;
import io.pickoff.app.match.repository.RoundRepository;
import io.pickoff.app.match.service.MatchService;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.math.BigInteger;
import java.time.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

@Tag("mysql")
@Testcontainers
class TrackingWriterIntegrationTest {
    @Container static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");
    static final Instant KICK = Instant.parse("2026-12-04T23:50:00Z");
    static final LocalDate DAY = LocalDate.parse("2026-12-04");
    static final RoundKey KEY = new RoundKey(new FixtureId(BigInteger.ONE), 1);
    static final ObservedFixture.Identity PAIR =
            new ObservedFixture.Identity("3037", "2026", "101", "102");
    static final AtomicReference<Instant> time = new AtomicReference<>();
    static MatchService service;
    static JdbcTemplate db;
    static TransactionTemplate tx;

    @BeforeAll
    static void connect() {
        var ds =
                new DriverManagerDataSource(
                        mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
        Flyway.configure().dataSource(ds).load().migrate();
        db = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        var jdbc = JdbcClient.create(ds);
        var matches =
                new MatchRepository(jdbc) {
                    @Override
                    public Instant readWriterTime() {
                        return time.get();
                    }
                };
        service =
                new MatchService(
                        matches,
                        null,
                        new RoundRepository(jdbc),
                        new io.pickoff.app.match.repository.FixtureReviewRepository(jdbc),
                        null,
                        null,
                        e -> {});
        for (int id : List.of(101, 102))
            db.update(
                    "INSERT INTO teams(team_id,sport_code,src_team_id,name,observed_at_utc) VALUES(?,'soccer',?,?,UTC_TIMESTAMP())",
                    id,
                    "" + id,
                    "team" + id);
        db.update(
                "INSERT INTO members(member_id,oidc_issuer,oidc_subject,created_at_utc) VALUES(1,'test','one',UTC_TIMESTAMP())");
        db.update("INSERT INTO point_wallets VALUES(1,999,UTC_TIMESTAMP())");
    }

    @BeforeEach
    void fixture() {
        for (var table :
                List.of(
                        "fixture_reviews",
                        "predictions",
                        "fixture_results",
                        "fixture_source_ids",
                        "fixture_preview_sections",
                        "fixture_tracking",
                        "fixture_markets",
                        "prediction_rounds",
                        "fixtures")) db.update("DELETE FROM " + table);
        db.update(
                """
                INSERT INTO fixtures(fixture_id,league_id,sport_code,season_key,home_team_id,away_team_id,source_date,starts_at_utc,phase,schedule_obs_utc)
                SELECT 1,league_id,'soccer','2026',101,102,'2026-12-04','2026-12-04 23:50:00','SCHEDULED','2026-12-01'
                FROM leagues WHERE src_league_id='3037'
                """);
        db.update(
                "INSERT INTO prediction_rounds(fixture_id,round_no,base_starts_at_utc,created_at_utc) VALUES(1,1,'2026-12-04 23:50:00','2026-12-01')");
        db.update(
                "INSERT INTO fixture_markets(fixture_id,selection_rule,result_basis,market_key,closes_at_utc) VALUES(1,'THREE_WAY','REGULATION','1834','2026-12-04 23:45:00')");
        db.update("INSERT INTO fixture_tracking(fixture_id) VALUES(1)");
        db.update("INSERT INTO fixture_source_ids VALUES(1,'MAIN','55')");
        time.set(KICK);
    }

    static <T> T write(Supplier<T> action) {
        return tx.execute(s -> action.get());
    }

    static String value(String field, String table) {
        return db.queryForObject(
                "SELECT " + field + " FROM " + table + " WHERE fixture_id=1", String.class);
    }

    static Instant due() {
        return db.queryForObject(
                        "SELECT next_detail_at_utc FROM fixture_tracking WHERE fixture_id=1",
                        LocalDateTime.class)
                .toInstant(ZoneOffset.UTC);
    }

    static ObservedFixture.Request req(
            ObservedFixture.Endpoint endpoint, String id, Instant start, Instant provider) {
        return new ObservedFixture.Request(
                endpoint,
                id,
                endpoint == DETAIL ? "3037" : null,
                endpoint == DETAIL ? DAY : null,
                start,
                start,
                provider);
    }

    static MatchService.Publication publish(
            ObservedFixture.Request req,
            String status,
            Integer home,
            Integer away,
            boolean missing) {
        var stage = req.endpoint() == LIVE ? TrackingStage.LIVE : TrackingStage.DETAIL;
        var target =
                new Target(
                        KEY,
                        PAIR,
                        new TournamentStage(null, null),
                        "55",
                        DAY,
                        new TrackingReservation(KICK, stage),
                        at(req.startedAt()),
                        KICK.minusSeconds(86400),
                        false);
        var f = new ObservedFixture(req, PAIR, "55", DAY, SeasonSchedule.phase(status), status);
        var rows =
                missing
                        ? List.<TrackingMatch>of()
                        : List.of(
                                new TrackingMatch(
                                        f,
                                        List.of(
                                                new FeedObservation.Alias(
                                                        FeedObservation.IdKind.MAIN, "55")),
                                        new FeedObservation.LiveContent(
                                                status, home, away, home, away),
                                        null,
                                        null));
        return write(() -> service.publishTracking(target, req, rows, missing));
    }

    static void points() {
        db.update(
                "INSERT INTO predictions(member_id,fixture_id,selection_rule,picked_side,stake_points,placed_at_utc) VALUES(1,1,'THREE_WAY','DRAW',1,'2026-12-04')");
    }

    @Test
    void dueHoldsUseInclusiveResultAndStrictPostponementBoundariesAndRecheckUnderLock() {
        Instant checkpoint = KICK.plusSeconds(86400);
        write(
                () -> {
                    db.execute("SET timestamp=" + checkpoint.getEpochSecond());
                    db.update(
                            "UPDATE prediction_rounds SET result_hold_since_utc=base_starts_at_utc WHERE fixture_id=1");
                    assertEquals(List.of(KEY), service.findDueHolds(null, 100));
                    db.update(
                            "UPDATE prediction_rounds SET result_hold_since_utc=NULL,postponed_since_utc=base_starts_at_utc WHERE fixture_id=1");
                    db.update(
                            "UPDATE fixtures SET phase='POSTPONED',starts_at_utc=NULL WHERE fixture_id=1");
                    assertEquals(MatchService.HoldRecovery.SKIPPED, service.openDueHold(KEY));
                    assertTrue(service.findDueHolds(null, 100).isEmpty());
                    db.execute("SET timestamp=" + checkpoint.plusSeconds(1).getEpochSecond());
                    assertEquals(List.of(KEY), service.findDueHolds(null, 100));
                    db.update(
                            "UPDATE fixture_tracking SET started_observed_at_utc=UTC_TIMESTAMP(6) WHERE fixture_id=1");
                    assertEquals(MatchService.HoldRecovery.SKIPPED, service.openDueHold(KEY));
                    db.update(
                            "UPDATE fixture_tracking SET started_observed_at_utc=NULL WHERE fixture_id=1");
                    db.update(
                            "INSERT INTO fixture_reviews(fixture_id,round_no,review_kind,candidate,opened_at_utc) VALUES(1,1,'IDENTITY',JSON_OBJECT(),UTC_TIMESTAMP(6))");
                    assertEquals(
                            MatchService.HoldRecovery.IDENTITY_PENDING, service.openDueHold(KEY));
                    db.update("DELETE FROM fixture_reviews WHERE fixture_id=1");
                    assertEquals(MatchService.HoldRecovery.OPENED, service.openDueHold(KEY));
                    assertEquals(MatchService.HoldRecovery.ALREADY_OPEN, service.openDueHold(KEY));
                    assertTrue(service.findDueHolds(null, 100).isEmpty());
                    assertNull(value("reason", "prediction_rounds"));
                    return true;
                });
    }

    @Test
    void twoWorkersThatAlreadyReadTheSameDueKeyOpenOneReview() throws Exception {
        db.update(
                "UPDATE prediction_rounds SET result_hold_since_utc=UTC_TIMESTAMP(6)-INTERVAL 25 HOUR WHERE fixture_id=1");
        var discovered = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.Callable<MatchService.HoldRecovery> recover =
                () -> {
                    var keys = service.findDueHolds(null, 100);
                    assertEquals(List.of(KEY), keys);
                    discovered.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    return write(() -> service.openDueHold(keys.getFirst()));
                };
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = workers.submit(recover);
            var second = workers.submit(recover);
            assertEquals(
                    java.util.Set.of(
                            MatchService.HoldRecovery.OPENED,
                            MatchService.HoldRecovery.ALREADY_OPEN),
                    java.util.Set.of(
                            first.get(10, java.util.concurrent.TimeUnit.SECONDS),
                            second.get(10, java.util.concurrent.TimeUnit.SECONDS)));
        }
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM fixture_reviews WHERE open_fixture_id=1",
                        Integer.class));
    }

    @Test
    void cutoffIsPrivateUntilStartAndReplaysCannotChangeTheFrozenRound() {
        time.set(KICK.minusSeconds(300));
        var scheduled = req(LIVE, "scheduled", time.get(), time.get());
        assertEquals(
                MatchService.Publication.APPLIED, publish(scheduled, "00:00", null, null, false));
        assertNull(value("started_observed_at_utc", "fixture_tracking"));
        assertNull(value("snapshot", "prediction_rounds"));
        time.set(KICK);
        var playing = req(LIVE, "playing", KICK, KICK);
        assertEquals(MatchService.Publication.APPLIED, publish(playing, "HT", 0, 1, false));
        var frozen = value("snapshot", "prediction_rounds");
        assertNotNull(frozen);
        assertNotNull(value("started_observed_at_utc", "fixture_tracking"));
        time.set(KICK.plusSeconds(1));
        assertEquals(
                MatchService.Publication.ALREADY_APPLIED,
                publish(req(LIVE, "again", time.get(), KICK), "HT", 0, 1, false));
        assertEquals(
                MatchService.Publication.STALE,
                publish(req(LIVE, "back", time.get(), KICK.minusSeconds(1)), "HT", 2, 1, false));
        assertEquals(
                MatchService.Publication.HELD,
                publish(req(LIVE, "conflict", time.get(), KICK), "HT", 1, 1, false));
        assertEquals("0", value("live_home", "fixture_tracking"));
        assertEquals("FEED_CONFLICT", value("detail_reason", "fixture_tracking"));
        assertEquals(frozen, value("snapshot", "prediction_rounds"));
    }

    @Test
    void conflictRequiresOperatorReservationAndAnotherMatchingOfficialGet() {
        points();
        var initial = req(LIVE, "first", KICK, KICK);
        publish(initial, "FT", 2, 1, false);
        var hold = value("result_hold_since_utc", "prediction_rounds");
        Instant slot = due();
        var tooSoon = req(DETAIL, "early", slot.minusNanos(1000), null);
        time.set(slot);
        assertEquals(MatchService.Publication.STALE, publish(tooSoon, "Full-time", 2, 1, false));
        assertEquals(
                MatchService.Publication.APPLIED,
                publish(req(DETAIL, "official", slot, null), "Full-time", 1, 1, false));
        assertEquals("REVIEW", value("detail_step", "fixture_tracking"));
        assertEquals(hold, value("result_hold_since_utc", "prediction_rounds"));
        assertTrue(value("candidate", "fixture_reviews").contains("official"));
        assertTrue(value("candidate", "fixture_reviews").contains("first"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM fixture_results", Integer.class));
        var next = after(slot);
        // 운영 모듈 거래가 기록하는 예약·영수증을 먼저 분리해 무단 재조회의 확정을 검사한다.
        db.update(
                "UPDATE fixture_tracking SET detail_step='DUE_RECHECK',next_detail_at_utc=? WHERE fixture_id=1",
                LocalDateTime.ofInstant(next, ZoneOffset.UTC));
        time.set(next);
        publish(req(DETAIL, "no-receipt", next, null), "Full-time", 1, 1, false);
        assertNull(value("reason", "prediction_rounds"));
        var id =
                db.queryForObject(
                        "SELECT review_id FROM fixture_reviews WHERE state='OPEN'",
                        BigInteger.class);
        var operator = new io.pickoff.app.common.id.MemberId(BigInteger.ONE);
        assertThrows(
                org.springframework.web.server.ResponseStatusException.class,
                () ->
                        write(
                                () ->
                                        service.scheduleResultRecheck(
                                                new ReviewCommand(id, operator, 2, "재확인"))));
        var command = new ReviewCommand(id, operator, 1, "재확인");
        var receipt = write(() -> service.scheduleResultRecheck(command));
        assertEquals(after(next), receipt.scheduledAt());
        assertEquals(receipt, write(() -> service.scheduleResultRecheck(command)));
        var authorized = receipt.scheduledAt();
        time.set(authorized);
        publish(req(DETAIL, "authorized", authorized, null), "Full-time", 1, 1, false);
        assertEquals("NORMAL", value("reason", "prediction_rounds"));
        assertEquals("DRAW", value("winner", "fixture_results"));
    }

    @Test
    void missingOfficialRowAnd404WaitForHourlyScheduleThenOpenOneReview() {
        publish(req(LIVE, "partial", KICK, KICK), "FT", null, 0, false);
        Instant first = due();
        time.set(first);
        publish(req(DETAIL, "404", first, null), "", null, null, true);
        assertEquals("WAIT_HOUR", value("detail_step", "fixture_tracking"));
        var hour = Instant.parse("2026-12-05T00:00:00Z");
        assertEquals(hour, due());
        var schedule =
                new ObservedFixture.Request(
                        ObservedFixture.Endpoint.SCHEDULE, "hour", "3037", null, hour, hour, null);
        assertTrue(write(() -> service.advanceHourlyWait(KEY, "2026", hour, schedule)));
        assertEquals(after(hour), due());
        time.set(due());
        publish(req(DETAIL, "again", time.get(), null), "", null, null, true);
        assertEquals("REVIEW", value("detail_step", "fixture_tracking"));
        assertEquals("RESULT", value("review_kind", "fixture_reviews"));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM fixture_reviews", Integer.class));
        assertNull(value("reason", "prediction_rounds"));
    }

    @Test
    void singleMissingMatchMidnightAndFeedDelayHaveDifferentTriggers() {
        var first = KICK.plusSeconds(15);
        time.set(first);
        publish(req(LIVE, "first", first, first), "50", 0, 0, false);
        time.set(first.plusSeconds(15));
        publish(req(LIVE, "absent", time.get(), time.get()), "", null, null, true);
        var missing = time.get();
        time.set(missing.plusSeconds(299));
        publish(req(LIVE, "still", time.get(), time.get()), "", null, null, true);
        assertEquals("IDLE", value("detail_step", "fixture_tracking"));
        time.set(missing.plusSeconds(300));
        publish(req(LIVE, "five", time.get(), time.get()), "", null, null, true);
        assertEquals("MISSING_MATCH", value("detail_reason", "fixture_tracking"));
        fixture();
        var before = Instant.parse("2026-12-04T23:59:45Z");
        time.set(before);
        publish(req(LIVE, "before", before, before), "50", 0, 0, false);
        time.set(after(before));
        publish(req(LIVE, "midnight", time.get(), time.get()), "", null, null, true);
        assertEquals("MISSING_MATCH", value("detail_reason", "fixture_tracking"));
        fixture();
        var late = KICK.plusSeconds(300);
        time.set(late);
        var target = service.findCollectionTargets(late).fixtures().getFirst();
        assertEquals(TrackingStage.DETAIL, ((TrackingReservation) target.reservation()).stage());
        assertTrue(write(() -> service.reserveTrackingDetail(target, late, false)).isPresent());
        assertEquals("FEED_DELAY", value("detail_reason", "fixture_tracking"));
    }

    @Test
    void confirmedPostponementUsesOriginalKickoffAndPreservesOnlyTheApplicableRound() {
        for (int extra : List.of(0, 1)) {
            fixture();
            var slot = KICK;
            var newTime = KICK.plusSeconds(480);
            db.update(
                    "UPDATE prediction_rounds SET base_starts_at_utc=? WHERE fixture_id=1",
                    LocalDateTime.ofInstant(newTime.minusSeconds(86400 + extra), ZoneOffset.UTC));
            time.set(slot);
            db.update(
                    "UPDATE fixture_tracking SET detail_step='DUE',detail_reason='POSTPONED',next_detail_at_utc=?",
                    LocalDateTime.ofInstant(slot, ZoneOffset.UTC));
            var request = req(DETAIL, "confirmed", slot, null);
            var observed =
                    new ObservedFixture(
                            request, PAIR, "55", DAY, ObservedFixture.Phase.POSTPONED, "Postp.");
            var target =
                    new Target(
                            KEY,
                            PAIR,
                            new TournamentStage(null, null),
                            "55",
                            DAY,
                            new TrackingReservation(KICK, TrackingStage.DETAIL),
                            slot,
                            KICK.minusSeconds(86400),
                            false);
            var row =
                    new TrackingMatch(
                            observed,
                            List.of(new FeedObservation.Alias(FeedObservation.IdKind.MAIN, "55")),
                            new FeedObservation.LiveContent("Postp.", null, null, null, null),
                            null,
                            newTime);
            write(() -> service.publishTracking(target, request, List.of(row), false));
            assertEquals(
                    1 + extra,
                    db.queryForObject(
                            "SELECT round_no FROM fixture_markets WHERE fixture_id=1",
                            Integer.class));
            assertEquals("SCHEDULED", value("phase", "fixtures"));
            assertEquals(
                    request.startedAt(),
                    db.queryForObject(
                                    "SELECT schedule_obs_utc FROM fixtures WHERE fixture_id=1",
                                    LocalDateTime.class)
                            .toInstant(ZoneOffset.UTC));
            assertEquals(
                    newTime.minusSeconds(300),
                    db.queryForObject(
                                    "SELECT closes_at_utc FROM fixture_markets",
                                    LocalDateTime.class)
                            .toInstant(ZoneOffset.UTC));
            assertEquals(
                    extra,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM prediction_rounds WHERE reason='POSTPONED_OVER_24H'",
                            Integer.class));
        }
    }

    @Test
    void lateOfficialResultKeepsEarlierRefundAndFrozenSnapshot() {
        points();
        db.update("UPDATE fixture_markets SET closed_at_utc=closes_at_utc WHERE fixture_id=1");
        db.update(
                """
                UPDATE prediction_rounds SET closed_at_utc='2026-12-04 23:45:00',snapshot=JSON_OBJECT('frozen',TRUE),
                  result_hold_since_utc='2026-12-02',reason='RESULT_TIMEOUT',decided_at_utc='2026-12-04 23:45:00'
                WHERE fixture_id=1
                """);
        var frozen = value("snapshot", "prediction_rounds");
        publish(req(LIVE, "late", KICK, KICK), "FT", 2, 2, false);
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM fixture_results", Integer.class));
        time.set(due());
        publish(req(DETAIL, "official", time.get(), null), "Full-time", 2, 2, false);
        assertEquals("FINAL", value("decision", "fixture_results"));
        assertEquals("RESULT_TIMEOUT", value("reason", "prediction_rounds"));
        assertEquals(frozen, value("snapshot", "prediction_rounds"));
        assertEquals("OPEN", value("status", "predictions"));
    }

    @Test
    void reversedTeamsAndAnUnrelatedMainCannotPublishAResult() {
        var request = req(LIVE, "swapped", KICK, KICK);
        var reversed = new ObservedFixture.Identity("3037", "2026", "102", "101");
        var f =
                new ObservedFixture(
                        request, reversed, "55", DAY, ObservedFixture.Phase.FINISHED, "FT");
        var row =
                new TrackingMatch(
                        f,
                        List.of(new FeedObservation.Alias(FeedObservation.IdKind.MAIN, "55")),
                        new FeedObservation.LiveContent("FT", 2, 1, 2, 1),
                        null,
                        null);
        var target =
                new Target(
                        KEY,
                        PAIR,
                        new TournamentStage(null, null),
                        "55",
                        DAY,
                        new TrackingReservation(KICK, TrackingStage.LIVE),
                        KICK,
                        KICK.minusSeconds(86400),
                        false);
        assertEquals(
                MatchService.Publication.HELD,
                write(() -> service.publishTracking(target, request, List.of(row), false)));
        assertEquals("IDENTITY", value("review_kind", "fixture_reviews"));
        assertNull(value("reason", "prediction_rounds"));
        assertNull(value("live_home", "fixture_tracking"));
    }

    @Test
    void officialDateAndLeagueAreRequiredAndOnlyExplicitOfficialCancellationVoids() {
        publish(req(LIVE, "cancel?", KICK, KICK), "Canc.", null, null, false);
        assertNull(value("reason", "prediction_rounds"));
        var slot = due();
        time.set(slot);
        for (var bad :
                List.of(
                        new ObservedFixture.Request(
                                DETAIL, "wrong-day", "3037", DAY.plusDays(1), slot, slot, null),
                        new ObservedFixture.Request(
                                DETAIL, "wrong-league", "3232", DAY, slot, slot, null))) {
            assertEquals(
                    MatchService.Publication.STALE, publish(bad, "Cancelled", null, null, false));
        }
        assertNull(value("started_observed_at_utc", "fixture_tracking"));
        publish(req(DETAIL, "official-cancel", slot, null), "Cancelled", null, null, false);
        assertEquals("CANCELLED", value("reason", "prediction_rounds"));
        assertEquals("VOID", value("decision", "fixture_results"));
    }
}
