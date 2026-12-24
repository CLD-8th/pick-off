package io.pickoff.app.match;

import static org.junit.jupiter.api.Assertions.*;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.time.CollectionSlot;
import io.pickoff.app.feed.FeedJob;
import io.pickoff.app.feed.FeedScope;
import io.pickoff.app.feed.SharedFeed;
import io.pickoff.app.feed.service.FeedService;
import io.pickoff.app.match.MarketPrices.QuoteSource;
import io.pickoff.app.match.repository.MatchRepository;
import io.pickoff.app.match.repository.RoundRepository;
import io.pickoff.app.match.service.MatchGate;
import io.pickoff.app.match.service.MatchService;
import io.pickoff.app.match.service.MatchService.CloseOutcome;
import io.pickoff.app.match.service.MatchService.CloseTrigger;
import io.pickoff.app.match.service.MatchService.ScheduleOutcome;
import io.pickoff.app.match.service.MatchGate.NewAdmission;
import io.pickoff.app.operations.repository.ReviewQueryRepository;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.json.JsonMapper;

@Tag("mysql")
@Testcontainers
class FixtureRoundsWriterIntegrationTest {
    @Container
    static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");
    private static final FixtureId FIXTURE = new FixtureId(BigInteger.ONE);
    private static final RoundKey FIRST = new RoundKey(FIXTURE, 1);
    private static final Instant KICKOFF = Instant.parse("2026-12-09T00:00:00.123456Z");
    private static final Instant OPENS = KICKOFF.minusSeconds(86400);
    private static final Instant CUTOFF = KICKOFF.minusSeconds(300);
    private static JdbcTemplate db;
    private static MatchRepository matches;
    private static JdbcClient jdbc;
    private static RoundRepository rounds;
    private static MatchGate gate;
    private static TransactionTemplate transactions;

    @BeforeAll
    static void migrate() {
        var ds = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
        Flyway.configure().dataSource(ds).load().migrate();
        db = new JdbcTemplate(ds);
        jdbc = JdbcClient.create(ds);
        matches = new MatchRepository(jdbc);
        rounds = new RoundRepository(jdbc);
        gate = new MatchGate(matches, rounds);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(ds));
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        db.update("""
                INSERT INTO teams(team_id,sport_code,src_team_id,name,observed_at_utc)
                VALUES(101,'soccer','101','Home',UTC_TIMESTAMP(6)),(102,'soccer','102','Away',UTC_TIMESTAMP(6))
                """);
        db.update("INSERT INTO members(member_id,oidc_issuer,oidc_subject,created_at_utc) VALUES(1,'test','member',UTC_TIMESTAMP(6))");
        db.update("INSERT INTO point_wallets VALUES(1,999,UTC_TIMESTAMP(6))");
    }

    @BeforeEach
    void fixture() {
        for (var table : List.of("fixture_reviews", "predictions", "fixture_results", "fixture_source_ids",
                "fixture_preview_tasks", "fixture_preview_sections", "fixture_tracking", "fixture_markets",
                "prediction_rounds", "fixtures")) {
            db.update("DELETE FROM " + table);
        }
        db.update("""
                INSERT INTO fixtures(fixture_id,league_id,sport_code,season_key,home_team_id,away_team_id,
                    source_date,starts_at_utc,phase,schedule_obs_utc)
                SELECT 1,league_id,'soccer','2026',101,102,'2026-12-09',?,'SCHEDULED',?
                FROM leagues WHERE src_league_id='3037'
                """, utc(KICKOFF), utc(OPENS.minusSeconds(3600)));
        insertRound(FIRST);
        db.update("""
                INSERT INTO fixture_markets(fixture_id,selection_rule,result_basis,market_key,closes_at_utc,availability,
                    home_odds,draw_odds,away_odds,bookmaker_key,bookmaker_name,odds_source,
                    quote_checked_at_utc,published_at_utc,odds_obs_utc)
                VALUES(1,'THREE_WAY','REGULATION','1834',?,'OPEN',1.870001,3.900000,4.200000,'book','Book','STATPAL',?,?,?)
                """, utc(CUTOFF), utc(OPENS), utc(OPENS), utc(OPENS));
        db.update("INSERT INTO fixture_tracking(fixture_id) VALUES(1)");
        db.update("INSERT INTO fixture_source_ids VALUES(1,'MAIN','55')");
    }

    @Test
    void admissionChecksTheStoredMicrosecondBoundariesAndEarlierRounds() {
        var current = new RoundKey(FIXTURE, 3);
        insertRound(new RoundKey(FIXTURE, 2));
        insertRound(current);
        db.update("UPDATE fixture_markets SET round_no=3 WHERE fixture_id=1");

        write(() -> {
            var old = gate.lockRequestedRound(FIRST).orElseThrow();
            assertEquals(current, old.currentMarket().currentRound());
            assertEquals(FIRST, old.requestedRound().key());
            assertEquals(new NewAdmission.RoundChanged(current), gate.checkNewPrediction(old));
            assertTrue(gate.lockRequestedRound(new RoundKey(new FixtureId(BigInteger.TWO), 1)).isEmpty());
            var locked = gate.lockRequestedRound(current).orElseThrow();
            assertEquals(MarketState.WAITING, gate.state(locked.currentMarket(), locked.requestedRound(),
                    false, OPENS.minusNanos(1000)));
            assertEquals(MarketState.OPEN, gate.state(locked.currentMarket(), locked.requestedRound(), false, OPENS));
            assertEquals(MarketState.OPEN, gate.state(locked.currentMarket(), locked.requestedRound(),
                    false, CUTOFF.minusNanos(1000)));
            assertEquals(MarketState.CLOSED, gate.state(locked.currentMarket(), locked.requestedRound(), true, CUTOFF));
            return null;
        });

        db.update("""
                INSERT INTO predictions(member_id,fixture_id,round_no,selection_rule,picked_side,stake_points,placed_at_utc)
                VALUES(1,1,1,'THREE_WAY','HOME',1,?)
                """, utc(OPENS));
        assertTrue(rounds.hasEarlierOpenPredictions(current));
        db.update("UPDATE fixture_markets SET closes_at_utc=UTC_TIMESTAMP(6)+INTERVAL 1 HOUR WHERE fixture_id=1");
        db.update("UPDATE prediction_rounds SET opens_at_utc=UTC_TIMESTAMP(6)-INTERVAL 1 HOUR WHERE round_no=3");
        var checked = write(() -> (NewAdmission.Current) gate.checkNewPrediction(gate.lockRequestedRound(current).orElseThrow()));
        assertEquals(MarketState.ON_HOLD, checked.state());
    }

    @Test
    void admissionReadsCurrentDbTimeAfterWaitingForTheWalletLock() throws Exception {
        var lockedWallet = new CountDownLatch(1);
        var admissionHasRound = new CountDownLatch(1);
        var releaseWallet = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var holder = workers.submit(() -> write(() -> {
                db.queryForObject("SELECT balance FROM point_wallets WHERE member_id=1 FOR UPDATE", BigDecimal.class);
                lockedWallet.countDown();
                await(releaseWallet);
                return null;
            }));
            try {
                await(lockedWallet);
                db.update("UPDATE prediction_rounds SET opens_at_utc=UTC_TIMESTAMP(6)-INTERVAL 1 HOUR");
                var cutoff = matches.readWriterTime().plusSeconds(3);
                db.update("UPDATE fixture_markets SET closes_at_utc=?", utc(cutoff));
                var checkedBefore = matches.readWriterTime();
                assertTrue(checkedBefore.isBefore(cutoff));
                var admission = workers.submit(() -> write(() -> {
                    var locked = gate.lockRequestedRound(FIRST).orElseThrow();
                    admissionHasRound.countDown();
                    db.queryForObject("SELECT balance FROM point_wallets WHERE member_id=1 FOR UPDATE", BigDecimal.class);
                    return (NewAdmission.Current) gate.checkNewPrediction(locked);
                }));
                await(admissionHasRound);
                assertFalse(admission.isDone());
                var remaining = Duration.between(matches.readWriterTime(), cutoff).plusMillis(30);
                if (remaining.isPositive()) Thread.sleep(remaining);
                releaseWallet.countDown();
                var result = admission.get(10, TimeUnit.SECONDS);
                assertEquals(MarketState.CLOSED, result.state());
                assertFalse(result.checkedAt().isBefore(cutoff));
            } finally {
                releaseWallet.countDown();
            }
            holder.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void earlierSettlementReadsTheV8SnapshotAndCanHaveNoFixtureResult() {
        db.update("""
                UPDATE prediction_rounds SET closed_at_utc=?,reason='POSTPONED_OVER_24H',decided_at_utc=?,
                    snapshot=CAST(? AS JSON) WHERE fixture_id=1 AND round_no=1
                """, utc(CUTOFF), utc(KICKOFF), """
                {"basis":"REGULATION","availability":"OPEN","odds":{"HOME":"1.870001","DRAW":"3.900000","AWAY":"4.200000"},
                 "bookmakerId":"book","bookmaker":"Book","quoteCheckedAt":"2026-12-08 00:00:00.123456",
                 "publishedAt":"2026-12-08 00:00:00.123456","closesAt":"2026-12-08 23:55:00.123456",
                 "sections":{"LINEUPS":{"state":"UNAVAILABLE","checkedAt":"2026-12-08 23:30:00.000001"}}}
                """);
        insertRound(new RoundKey(FIXTURE, 2));
        db.update("UPDATE fixture_markets SET round_no=2,home_odds=5.999999 WHERE fixture_id=1");

        var result = write(() -> gate.lockRoundForSettlement(FIRST).orElseThrow());
        assertNull(result.fixtureResult());
        assertEquals(RoundState.Reason.POSTPONED_OVER_24H, result.round().decision().reason());
        var sealed = result.round().snapshot();
        assertEquals(CUTOFF, sealed.closedAt());
        assertEquals(CUTOFF, sealed.closesAt());
        assertNull(sealed.prices().lastRequestAt());
        assertEquals(new BigDecimal("1.870001"), sealed.prices().lastQuote().home());
        assertEquals(OPENS, sealed.prices().lastQuote().checkedAt());
        assertNull(assertInstanceOf(QuoteSource.StatPal.class, sealed.prices().lastQuote().source()).quotedAt());
        assertNull(sealed.standings());
        assertEquals(RoundSnapshot.Display.UNAVAILABLE, sealed.lineups().state());
        assertNull(sealed.lineups().requestedAt());
        assertNull(sealed.lineups().sourceAt());
        assertEquals(Instant.parse("2026-12-08T23:30:00.000001Z"), sealed.lineups().checkedAt());
    }

    @Test
    void scheduleUsesTheFirstKickoffAndRetiresOnlyOnceBeyondTwentyFourHours() {
        var events = new ArrayList<Object>();
        var now = KICKOFF.minusSeconds(60);
        var service = serviceAt(now, events);
        var exact = schedule(FIRST, KICKOFF.plusSeconds(86400), now.minusSeconds(60), ObservedFixture.Phase.SCHEDULED);
        var adjusted = write(() -> service.applySchedule(exact));
        assertEquals(new ScheduleOutcome.Adjusted(FIRST, exact.kickoffAt().minusSeconds(300)), adjusted);
        assertEquals(OPENS, write(() -> rounds.lockForShare(FIRST).orElseThrow()).opensAt());
        assertEquals(KICKOFF, write(() -> rounds.lockForShare(FIRST).orElseThrow()).baseKickoffAt());
        assertTrue(events.isEmpty());

        var beyond = schedule(FIRST, exact.kickoffAt().plusNanos(1000), now.minusSeconds(30), ObservedFixture.Phase.SCHEDULED);
        var second = new RoundKey(FIXTURE, 2);
        assertEquals(new ScheduleOutcome.NextRound(FIRST, second), write(() -> service.applySchedule(beyond)));
        assertEquals(new ScheduleOutcome.Unchanged(second), write(() -> service.applySchedule(beyond)));
        assertEquals(new ScheduleOutcome.Unchanged(second), write(() -> service.applySchedule(exact)));
        assertEquals(List.of(new RoundDecided(FIRST)), events);
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM prediction_rounds", Integer.class));
        var old = write(() -> gate.lockRoundForSettlement(FIRST).orElseThrow()).round();
        assertEquals(RoundState.Reason.POSTPONED_OVER_24H, old.decision().reason());
        assertEquals(now, old.snapshot().closedAt());
        assertEquals(new BigDecimal("1.870001"), old.snapshot().prices().lastQuote().home());
        assertEquals(RoundSnapshot.Display.UNAVAILABLE, old.snapshot().lineups().state());
        var current = write(() -> gate.lockRequestedRound(second).orElseThrow());
        assertEquals(MarketPrices.Availability.WAITING, current.currentMarket().prices().availability());
        assertNull(current.requestedRound().snapshot());
    }

    @Test
    void earlierKickoffIsKeptWithoutMakingTheCutoffRetroactive() {
        var now = KICKOFF.minusSeconds(3600);
        var service = serviceAt(now, new ArrayList<>());
        var changed = schedule(FIRST, now.plusSeconds(300), now.minusSeconds(60), ObservedFixture.Phase.SCHEDULED);
        assertEquals(new ScheduleOutcome.Adjusted(FIRST, now), write(() -> service.applySchedule(changed)));
        var locked = write(() -> gate.lockRequestedRound(FIRST).orElseThrow());
        assertEquals(changed.kickoffAt(), locked.currentMarket().kickoffAt());
        assertEquals(now, locked.currentMarket().closesAt());
        assertEquals(OPENS.minusSeconds(3300), locked.requestedRound().opensAt());
        assertNull(locked.requestedRound().snapshot());
        assertEquals(CloseOutcome.DEADLINE_REACHED, write(() -> service.closeMarket(FIRST, new CloseTrigger.Deadline())));
        assertNull(db.queryForObject("SELECT closed_at_utc FROM prediction_rounds WHERE fixture_id=1", LocalDateTime.class));
    }

    @Test
    void postponementPreservesFirstAnchorAndCancellationNeedsDetail() {
        var now = KICKOFF.minusSeconds(60);
        var service = serviceAt(now, new ArrayList<>());
        var cancelled = schedule(FIRST, KICKOFF, now.minusSeconds(90), ObservedFixture.Phase.CANCELLED);
        assertEquals(new ScheduleOutcome.OnHold(FIRST), write(() -> service.applySchedule(cancelled)));
        assertEquals("DUE", db.queryForObject("SELECT detail_step FROM fixture_tracking", String.class));
        var market = write(() -> matches.lockFixtureAndMarketForShare(FIXTURE).orElseThrow());
        assertEquals(FixtureMarket.BlockReason.CANCEL_CANDIDATE, market.blockReason());
        assertEquals(ObservedFixture.Phase.SCHEDULED, market.phase());
        assertNull(market.closedAt());
        assertNull(market.fixtureResult());

        var postponed = schedule(FIRST, null, now.minusSeconds(50), ObservedFixture.Phase.POSTPONED);
        assertEquals(new ScheduleOutcome.OnHold(FIRST), write(() -> service.applySchedule(postponed)));
        var held = write(() -> gate.lockRequestedRound(FIRST).orElseThrow());
        assertEquals(now, held.requestedRound().postponedSince());
        assertEquals(KICKOFF, held.requestedRound().baseKickoffAt());
        assertNull(held.currentMarket().kickoffAt());
        var replayAt = serviceAt(now.plusSeconds(600), new ArrayList<>());
        write(() -> replayAt.applySchedule(schedule(FIRST, null, now.plusSeconds(540), ObservedFixture.Phase.POSTPONED)));
        assertEquals(now, write(() -> rounds.lockForShare(FIRST).orElseThrow()).postponedSince());

        db.update("""
                INSERT INTO fixture_reviews(review_id,fixture_id,round_no,review_kind,candidate,opened_at_utc)
                VALUES(70,1,1,'RESULT',JSON_OBJECT('reason','POSTPONED'),?)
                """, utc(now));
        var reviews = new ReviewQueryRepository(jdbc);
        var open = reviews.findHold(BigInteger.valueOf(70)).orElseThrow();
        assertEquals(now, open.holdSince());
        assertEquals(KICKOFF.plusSeconds(86_400).plusNanos(1000), open.refundEligibleAt());

        var rescheduled = schedule(FIRST, KICKOFF.plusSeconds(3600), now.plusSeconds(570), ObservedFixture.Phase.SCHEDULED);
        assertInstanceOf(ScheduleOutcome.Adjusted.class, write(() -> replayAt.applySchedule(rescheduled)));
        assertNull(write(() -> rounds.lockForShare(FIRST).orElseThrow()).postponedSince());
        var closed = reviews.findHold(BigInteger.valueOf(70)).orElseThrow();
        assertEquals("AUTO_CLOSED", closed.state());
        assertEquals(open.holdSince(), closed.holdSince());
        assertEquals(open.refundEligibleAt(), closed.refundEligibleAt());
        assertEquals(open.evidence(), closed.evidence());
    }

    @Test
    void verifiedStartSealsOnceWhileAnOlderScheduleCannotReopenTheMarket() {
        var now = KICKOFF.minusSeconds(3600);
        var service = serviceAt(now, new ArrayList<>());
        var evidence = new ObservedFixture(
                new ObservedFixture.Request(ObservedFixture.Endpoint.DETAIL, "actual-start", "3037",
                    LocalDate.ofInstant(KICKOFF, ZoneOffset.UTC), now.minusSeconds(1), now, null),
                pair(), "55", LocalDate.ofInstant(KICKOFF, ZoneOffset.UTC), ObservedFixture.Phase.LIVE, "1");
        assertEquals(CloseOutcome.BEFORE_DEADLINE, write(() -> service.closeMarket(FIRST, new CloseTrigger.Deadline())));
        assertEquals(CloseOutcome.SEALED, write(() -> service.closeMarket(FIRST, new CloseTrigger.ActualStart(evidence))));
        assertEquals(CloseOutcome.ALREADY_SEALED, write(() -> service.closeMarket(FIRST, new CloseTrigger.ActualStart(evidence))));
        var changed = schedule(FIRST, KICKOFF.plusSeconds(100000), now, ObservedFixture.Phase.SCHEDULED);
        assertEquals(new ScheduleOutcome.Unchanged(FIRST), write(() -> service.applySchedule(changed)));
        var locked = write(() -> gate.lockRequestedRound(FIRST).orElseThrow());
        assertEquals(now, locked.requestedRound().snapshot().closedAt());
        assertEquals(now, locked.currentMarket().startedObservedAt());
        assertEquals(ObservedFixture.Phase.LIVE, locked.currentMarket().phase());
        assertEquals(KICKOFF, locked.currentMarket().kickoffAt());
    }

    @Test
    void manualSealKeepsTheCommandThatPublishedTheOdds() {
        db.update("""
                UPDATE fixture_markets SET market_key=NULL,odds_source='MANUAL',odds_obs_utc=NULL,
                    bookmaker_key=NULL,bookmaker_name=NULL,manual_odds_operator_member_id=1,
                    manual_odds_command_id=UUID_TO_BIN('2292f24b-c753-4ca1-86fa-4b5f60423353') WHERE fixture_id=1
                """);
        db.update("UPDATE fixtures SET origin='MANUAL',manual_revision=1,source_date=NULL,phase='FINISHED' WHERE fixture_id=1");
        var now = KICKOFF.plusSeconds(6000);
        var service = serviceAt(now, new ArrayList<>());
        var command = new ManualFixtureCommand(new io.pickoff.app.common.id.MemberId(BigInteger.ONE),
                java.util.UUID.fromString("d05e8e65-af2c-43d7-8072-208d7916e1a3"));
        assertEquals(CloseOutcome.SEALED, write(() -> service.closeMarket(FIRST, new CloseTrigger.ManualObservation(command))));
        var snapshot = write(() -> gate.lockRoundForSettlement(FIRST).orElseThrow()).round().snapshot();
        var source = assertInstanceOf(QuoteSource.Manual.class, snapshot.prices().lastQuote().source());
        assertEquals("2292f24b-c753-4ca1-86fa-4b5f60423353", source.command().commandId().toString());
        assertEquals(CUTOFF, snapshot.closedAt());
    }

    @Test
    void concurrentScheduleRegisterCreatesOneSetAndKeepsTypedAliasesAndNewestNames() throws Exception {
        var events = new java.util.concurrent.CopyOnWriteArrayList<>();
        var now = KICKOFF.minusSeconds(7200);
        var service = transactional(serviceAt(now, events));
        var requested = now.minusSeconds(60);
        var kickoff = KICKOFF.plusSeconds(14400);
        var entry = entry("77", "A7", "103", "104", "Original", kickoff, requested);
        var begin = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var one = workers.submit(() -> {
                await(begin);
                service.publishScheduledFixture(entry, java.util.Set.of());
            });
            var two = workers.submit(() -> {
                await(begin);
                service.publishScheduledFixture(entry, java.util.Set.of());
            });
            begin.countDown();
            one.get(12, TimeUnit.SECONDS);
            two.get(12, TimeUnit.SECONDS);
        }
        var id = idFor("77");
        for (var table : List.of("fixtures", "fixture_markets", "prediction_rounds", "fixture_tracking")) {
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE fixture_id=?", Integer.class, id));
        }
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM fixtures", Integer.class));
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM fixture_source_ids WHERE fixture_id=?", Integer.class, id));
        assertEquals(utc(kickoff.minusSeconds(86400)), db.queryForObject(
                "SELECT opens_at_utc FROM prediction_rounds WHERE fixture_id=?", LocalDateTime.class, id));

        var adjusted = kickoff.plusSeconds(3600);
        service.publishScheduledFixture(entry("77", "A7", "103", "104", "Newest", adjusted, requested.plusSeconds(10)), java.util.Set.of());
        service.publishScheduledFixture(entry, java.util.Set.of());
        assertEquals("Newest", db.queryForObject("SELECT name FROM teams WHERE src_team_id='103'", String.class));
        assertEquals(utc(adjusted), db.queryForObject("SELECT starts_at_utc FROM fixtures WHERE fixture_id=?", LocalDateTime.class, id));
    }

    @Test
    void sharedMainSeparatesDistinctPairsAndReversedFallbackOpensOneReviewVersion() {
        db.update("INSERT INTO fixture_source_ids VALUES(1,'FALLBACK_1','original')");
        db.update("""
                INSERT INTO fixture_reviews(fixture_id,round_no,review_kind,candidate,opened_at_utc)
                VALUES(1,1,'RESULT',JSON_OBJECT('reason','MISSING_SCORE'),UTC_TIMESTAMP(6))
                """);
        var now = KICKOFF.minusSeconds(5400);
        var service = transactional(serviceAt(now, new ArrayList<>()));
        service.publishScheduledFixture(entry("55", "separate", "201", "202", "Other", KICKOFF, now.minusSeconds(60)), java.util.Set.of());
        assertEquals(2, db.queryForObject(
                "SELECT COUNT(*) FROM fixture_source_ids WHERE id_kind='MAIN' AND source_value='55'", Integer.class));
        var reversed = entry("55", "original", "102", "101", "Away", KICKOFF, now.minusSeconds(45));
        service.publishScheduledFixture(reversed, java.util.Set.of());
        service.publishScheduledFixture(entry("55", "original", "102", "101", "Away", KICKOFF, now.minusSeconds(30)),
                java.util.Set.of());
        assertEquals("AUTO_CLOSED", db.queryForObject(
                "SELECT state FROM fixture_reviews WHERE fixture_id=1 AND review_kind='RESULT'", String.class));
        assertEquals(1, db.queryForObject(
                "SELECT evidence_version FROM fixture_reviews WHERE fixture_id=1 AND review_kind='IDENTITY' AND state='OPEN'", Integer.class));
        assertEquals(101, db.queryForObject("SELECT home_team_id FROM fixtures WHERE fixture_id=1", Integer.class));
        assertEquals(new BigDecimal("1.870001"), db.queryForObject("SELECT home_odds FROM fixture_markets WHERE fixture_id=1", BigDecimal.class));
    }

    @Test
    void failedRowRollsBackIndependentlyAndTheSameGetCompletesTheHourlyWaiter() {
        var now = KICKOFF.minusSeconds(7200);
        var hour = now.truncatedTo(java.time.temporal.ChronoUnit.HOURS);
        var request = new ObservedFixture.Request(ObservedFixture.Endpoint.SCHEDULE, "hourly", "3037",
                null, hour.plusSeconds(2), hour.plusSeconds(7), null);
        var scope = new FeedScope.Schedule("3037");
        var job = new FeedJob(scope, hour, List.of());
        db.update("UPDATE fixture_tracking SET detail_step='WAIT_HOUR',detail_reason='MISSING_MATCH',next_detail_at_utc=? WHERE fixture_id=1",
                utc(hour));
        var data = JsonMapper.builder().build().readTree("""
                {"matches":{"tournament":{"id":"3037","season":"2026","match":[
                  {"main_id":"88","date":"09.12.2026","time":"08:00","status":"NS",
                   "home":{"id":"205","name":"Fail home"},"away":{"id":"206","name":"Fail away"}},
                  {"main_id":"89","date":"09.12.2026","time":"09:00","status":"NS",
                   "home":{"id":"207","name":"Home"},"away":{"id":"208","name":"Away"}}
                ]}}}
                """);
        var raw = new SharedFeed(scope, hour, request, 200, data);
        var service = transactional(serviceAt(hour.plusSeconds(14), new ArrayList<>()));
        var feed = new FeedService(null, null, service);
        db.execute("ALTER TABLE teams ADD CONSTRAINT test_unavailable_team CHECK (src_team_id<>'206')");
        try {
            assertThrows(DataAccessException.class, () -> feed.apply(job, raw));
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM teams WHERE src_team_id IN ('205','206')", Integer.class));
            assertNotNull(idFor("89"));
            assertEquals("WAIT_HOUR", db.queryForObject("SELECT detail_step FROM fixture_tracking WHERE fixture_id=1", String.class));
        } finally {
            db.execute("ALTER TABLE teams DROP CHECK test_unavailable_team");
        }

        feed.apply(job, raw);
        assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM fixtures", Integer.class));
        assertEquals("DUE_RECHECK", db.queryForObject("SELECT detail_step FROM fixture_tracking WHERE fixture_id=1", String.class));
        assertEquals(utc(CollectionSlot.after(request.checkedAt())), db.queryForObject(
                "SELECT next_detail_at_utc FROM fixture_tracking WHERE fixture_id=1", LocalDateTime.class));
    }

    @Test
    void sameTeamsAndKickoffWithUnrelatedAliasesAreHeldWithoutCreatingADuplicate() {
        var now = KICKOFF.minusSeconds(7200);
        var service = transactional(serviceAt(now, new ArrayList<>()));
        service.publishScheduledFixture(entry("new-main", "new-fallback", "101", "102", "Home", KICKOFF, now.minusSeconds(1)),
                java.util.Set.of());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM fixtures", Integer.class));
        assertEquals("IDENTITY", db.queryForObject("SELECT review_kind FROM fixture_reviews WHERE open_fixture_id=1", String.class));
        assertEquals("55", db.queryForObject("SELECT source_value FROM fixture_source_ids WHERE id_kind='MAIN'", String.class));
    }

    @Test
    void shortRescheduleDiscardsOldPendingReservationsAndRetainsTheRound() {
        var now = KICKOFF.minusSeconds(7200);
        db.update("""
                INSERT INTO fixture_preview_tasks(fixture_id,round_no,kickoff_at_utc,edition,preview_stage,item,slot_utc)
                VALUES(1,1,?,UNHEX(SHA2('previous',256)),'PREVIEW_2H','STANDINGS',?)
                """, utc(KICKOFF), utc(now));
        var service = serviceAt(now, new ArrayList<>());
        var moved = schedule(FIRST, KICKOFF.plusSeconds(3600), now.minusSeconds(1), ObservedFixture.Phase.SCHEDULED);
        assertInstanceOf(ScheduleOutcome.Adjusted.class, write(() -> service.applySchedule(moved)));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM fixture_preview_tasks", Integer.class));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM prediction_rounds", Integer.class));
    }

    @Test
    void onlyPostponementTimeoutAllowsAFutureScheduleToStartAnotherRound() {
        var now = KICKOFF.plusSeconds(48 * 3600);
        var service = serviceAt(now, new ArrayList<>());
        assertEquals(MatchService.CloseOutcome.SEALED,
                write(() -> service.closeMarket(FIRST, new CloseTrigger.RetireRound(RoundState.Reason.POSTPONEMENT_TIMEOUT))));
        db.update("UPDATE fixtures SET phase='POSTPONED',starts_at_utc=NULL WHERE fixture_id=1");
        db.update("UPDATE prediction_rounds SET reason='RESULT_TIMEOUT',decided_at_utc=? WHERE fixture_id=1", utc(now));
        var nextSchedule = schedule(FIRST, now.plusSeconds(3600), now.minusSeconds(30), ObservedFixture.Phase.SCHEDULED);
        assertEquals(new ScheduleOutcome.Unchanged(FIRST), write(() -> service.applySchedule(nextSchedule)));
        db.update("UPDATE prediction_rounds SET reason='POSTPONEMENT_TIMEOUT' WHERE fixture_id=1");
        assertEquals(new ScheduleOutcome.NextRound(FIRST, new RoundKey(FIXTURE, 2)),
                write(() -> service.applySchedule(nextSchedule)));
        assertEquals(RoundState.Reason.POSTPONEMENT_TIMEOUT,
                write(() -> rounds.lockForShare(FIRST).orElseThrow()).decision().reason());
    }

    private static BigInteger idFor(String main) {
        return db.queryForObject("SELECT fixture_id FROM fixture_source_ids WHERE id_kind='MAIN' AND source_value=?",
                BigDecimal.class, main).toBigIntegerExact();
    }

    private static FeedObservation.ScheduleEntry entry(String main, String fallback, String home, String away,
                                                       String name, Instant kickoff, Instant started) {
        var request = new ObservedFixture.Request(ObservedFixture.Endpoint.SCHEDULE, started.toString(), "3037",
                null, started, started, null);
        var fixture = new ObservedFixture(request, new ObservedFixture.Identity("3037", "2026", home, away), main,
                LocalDate.ofInstant(kickoff, ZoneOffset.UTC), ObservedFixture.Phase.SCHEDULED, "NS");
        return new FeedObservation.ScheduleEntry(fixture, List.of(new FeedObservation.Alias(FeedObservation.IdKind.MAIN, main),
                new FeedObservation.Alias(FeedObservation.IdKind.FALLBACK_1, fallback)), kickoff, name, "Away",
                new TournamentStage(null, null));
    }

    private static MatchService transactional(MatchService target) {
        var proxy = new ProxyFactory(target);
        var advice = new TransactionInterceptor();
        advice.setTransactionManager(transactions.getTransactionManager());
        advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        proxy.addAdvice(advice);
        return (MatchService) proxy.getProxy();
    }

    private static ObservedFixture.Identity pair() {
        return new ObservedFixture.Identity("3037", "2026", "101", "102");
    }

    private static ScheduleObservation schedule(RoundKey round, Instant kickoff, Instant requested,
                                                ObservedFixture.Phase phase) {
        var request = new ObservedFixture.Request(ObservedFixture.Endpoint.SCHEDULE, requested.toString(), "3037",
                null, requested, requested, null);
        var date = kickoff == null ? null : LocalDate.ofInstant(kickoff, ZoneOffset.UTC);
        return new ScheduleObservation(round, new ObservedFixture(request, pair(), "55", date, phase, phase.name()), kickoff);
    }

    private static MatchService serviceAt(Instant time, List<Object> events) {
        var writer = new MatchRepository(jdbc) {
            @Override
            public Instant readWriterTime() {
                return time;
            }
        };
        return new MatchService(writer, null, rounds, null, gate, null, events::add);
    }

    private static void insertRound(RoundKey round) {
        db.update("""
                INSERT INTO prediction_rounds(fixture_id,round_no,base_starts_at_utc,opens_at_utc,created_at_utc)
                VALUES(1,?,?,?,?)
                """, round.roundNo(), utc(KICKOFF), utc(OPENS), utc(OPENS.minusSeconds(3600)));
    }

    private static LocalDateTime utc(Instant when) {
        return LocalDateTime.ofInstant(when, ZoneOffset.UTC);
    }

    private static <T> T write(Supplier<T> action) {
        return transactions.execute(status -> action.get());
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "거래 잠금 순서 대기 시간 초과");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
