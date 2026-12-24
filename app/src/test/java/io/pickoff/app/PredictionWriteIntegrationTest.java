package io.pickoff.app;

import static io.pickoff.app.prediction.SettlementOutcome.Disposition.ALREADY_SETTLED;
import static io.pickoff.app.prediction.SettlementOutcome.Disposition.APPLIED;
import static io.pickoff.app.prediction.SettlementOutcome.Disposition.NOT_FOUND;
import static io.pickoff.app.prediction.SettlementOutcome.Disposition.NOT_READY;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.id.PredictionId;
import io.pickoff.app.match.FixtureMarket;
import io.pickoff.app.match.FixtureResult;
import io.pickoff.app.match.MarketPrices;
import io.pickoff.app.match.MarketPrices.Quote;
import io.pickoff.app.match.MarketPrices.QuoteSource;
import io.pickoff.app.match.MarketPrices.SelectionRule;
import io.pickoff.app.match.MarketPrices.Side;
import io.pickoff.app.match.MarketState;
import io.pickoff.app.match.ObservedFixture.Phase;
import io.pickoff.app.match.ResultEvidence.Score;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.RoundSnapshot;
import io.pickoff.app.match.RoundState;
import io.pickoff.app.match.RoundState.Reason;
import io.pickoff.app.match.service.MatchGate;
import io.pickoff.app.match.service.MatchGate.LockedRound;
import io.pickoff.app.match.service.MatchGate.NewAdmission;
import io.pickoff.app.match.service.MatchGate.SettlementRound;
import io.pickoff.app.points.WalletBalance;
import io.pickoff.app.points.service.WalletService;
import io.pickoff.app.points.service.WalletService.DebitOutcome;
import io.pickoff.app.points.service.WalletService.ReturnPosting;
import io.pickoff.app.points.service.WalletService.Stake;
import io.pickoff.app.prediction.PredictionStatus;
import io.pickoff.app.prediction.SettlementCandidate;
import io.pickoff.app.prediction.dto.PlaceCommand;
import io.pickoff.app.prediction.dto.PlaceResult;
import io.pickoff.app.prediction.dto.PlaceResult.Kind;
import io.pickoff.app.prediction.repository.PredictionRepository;
import io.pickoff.app.prediction.service.PredictionService;
import io.pickoff.app.prediction.service.SettlementService;
import io.pickoff.app.runtime.worker.ReadyWorkerPools;
import io.pickoff.app.runtime.worker.SettlementWorker;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@Tag("mysql")
@Testcontainers
@SpringJUnitConfig(PredictionWriteIntegrationTest.Config.class)
class PredictionWriteIntegrationTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4");
    private static final Instant CUTOFF = Instant.parse("2030-01-01T12:00:00Z");
    private static final Instant BEFORE = CUTOFF.minus(1, ChronoUnit.MICROS);
    private static final BigInteger POINTS_101 = BigInteger.valueOf(101);
    private static final PlaceCommand HOME_101 = new PlaceCommand(1, Side.HOME, POINTS_101);

    @Autowired JdbcTemplate sql;
    @Autowired Boundaries boundaries;
    @Autowired PredictionService predictions;
    @Autowired SettlementService settlements;
    @Autowired TransactionTemplate writer;

    @BeforeEach
    void prepareBoundaries() {
        boundaries.useDatabase();
    }

    @AfterEach
    void removeFixturesFromTheIsolatedDatabase() {
        writer.executeWithoutResult(tx -> {
            for (String table : List.of("point_entries", "predictions", "point_wallets", "members", "fixture_results",
                    "fixture_tracking", "fixture_markets", "prediction_rounds", "fixtures")) {
                sql.update("DELETE FROM " + table);
            }
        });
    }

    @Test
    void concurrentAndDelayedReplaysKeepOneStakeAndTheFirstWriterTimestamp() throws Exception {
        var fixture = addFixture(310);
        var owner = addMember(410);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var together = new CountDownLatch(1);
            var first = threads.submit(() -> {
                assertTrue(together.await(5, TimeUnit.SECONDS));
                return predictions.place(owner, fixture, HOME_101);
            });
            var second = threads.submit(() -> {
                assertTrue(together.await(5, TimeUnit.SECONDS));
                return predictions.place(owner, fixture, HOME_101);
            });
            together.countDown();
            var one = first.get(10, TimeUnit.SECONDS);
            var other = second.get(10, TimeUnit.SECONDS);
            assertEquals(Set.of(Kind.CREATED, Kind.REPLAYED), Set.of(one.kind(), other.kind()));
            assertEquals(one.receipt(), other.receipt());
            assertEquals(BEFORE, one.receipt().placedAt());

            boundaries.checkedAt = CUTOFF;
            advanceRound(fixture);
            var replay = predictions.place(owner, fixture, HOME_101);
            assertEquals(Kind.REPLAYED, replay.kind());
            assertEquals(one.receipt(), replay.receipt());
            assertProblem(409, "PREDICTION_CONFLICT",
                    () -> predictions.place(owner, fixture, new PlaceCommand(1, Side.AWAY, POINTS_101)));
            assertProblem(409, "ROUND_CHANGED", () -> predictions.place(addMember(411), fixture, HOME_101));
        }
        assertEquals(1, countPredictions(owner));
        assertEquals(1, countStakes(owner));
        assertEquals(899, balance(owner));
    }

    @Test
    void checksCutoffAfterWalletLockWait() throws Exception {
        var fixture = addFixture(312);
        var owner = addMember(412);
        boundaries.walletLockRequested = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var blocked = writer.execute(tx -> {
                boundaries.lockWallet(owner);
                var request = threads.submit(() -> predictions.place(owner, fixture, HOME_101));
                try {
                    assertTrue(boundaries.walletLockRequested.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
                boundaries.checkedAt = CUTOFF;
                return request;
            });
            var failure = assertThrows(ExecutionException.class, () -> blocked.get(10, TimeUnit.SECONDS));
            var rejected = (ResponseStatusException) failure.getCause();
            assertEquals(409, rejected.getStatusCode().value());
            assertEquals("MARKET_CLOSED", rejected.getReason());
        }
        assertEquals(0, countPredictions(owner));
        assertEquals(0, countStakes(owner));
        assertEquals(1000, balance(owner));
    }

    @Test
    void cutoffUsesWriterTimeImmediatelyBeforeAtAndAfterTheBoundary() {
        var fixture = addFixture(319);
        var before = addMember(419);
        var at = addMember(420);
        var after = addMember(421);
        var onePoint = new PlaceCommand(1, Side.HOME, BigInteger.ONE);
        boundaries.checkedAt = BEFORE;
        assertEquals(Kind.CREATED, predictions.place(before, fixture, onePoint).kind());
        assertEquals(999, balance(before));
        boundaries.checkedAt = CUTOFF;
        assertProblem(409, "MARKET_CLOSED", () -> predictions.place(at, fixture, onePoint));
        boundaries.checkedAt = CUTOFF.plus(1, ChronoUnit.MICROS);
        assertProblem(409, "MARKET_CLOSED", () -> predictions.place(after, fixture, onePoint));
        assertEquals(0, countStakes(at));
        assertEquals(0, countStakes(after));
    }

    @Test
    void rejectsAnOverdraftAndAllowsTheFullLockedBalance() {
        var fixture = addFixture(313);
        var owner = addMember(413);
        assertProblem(409, "INSUFFICIENT_POINTS",
                () -> predictions.place(owner, fixture, new PlaceCommand(1, Side.HOME, BigInteger.valueOf(1001))));
        assertEquals(0, countPredictions(owner));
        var created = predictions.place(owner, fixture, new PlaceCommand(1, Side.HOME, BigInteger.valueOf(1000)));
        assertEquals(Kind.CREATED, created.kind());
        assertEquals(1, countStakes(owner));
        assertEquals(0, balance(owner));
    }

    @Test
    void rollsBackThePredictionWhenTheDebitOrLedgerFails() {
        var fixture = addFixture(314);
        var owner = addMember(414);
        doReturn(DebitOutcome.INSUFFICIENT_POINTS).when(boundaries.wallet).debitStake(any());
        assertProblem(409, "INSUFFICIENT_POINTS", () -> predictions.place(owner, fixture, HOME_101));
        assertEquals(0, countPredictions(owner));
        assertEquals(1000, balance(owner));
        assertEquals(0, countStakes(owner));

        doAnswer(invocation -> {
            Stake debit = invocation.getArgument(0);
            boundaries.debitStake(debit);
            // A second entry for the same prediction and kind violates the writer's unique key.
            boundaries.insertStake(debit);
            return DebitOutcome.POSTED;
        }).when(boundaries.wallet).debitStake(any());
        assertThrows(DataIntegrityViolationException.class, () -> predictions.place(owner, fixture, HOME_101));
        assertEquals(0, countPredictions(owner));
        assertEquals(1000, balance(owner));
        assertEquals(0, countStakes(owner));
    }

    @Test
    void twoSettlersPayTheWinnerOnceAndTheLoserGetsNoReturnEntry() throws Exception {
        var fixture = addFixture(320);
        var winner = addMember(420);
        var loser = addMember(421);
        var won = candidate(fixture, winner, predictions.place(winner, fixture, HOME_101));
        var lost = candidate(fixture, loser,
                predictions.place(loser, fixture, new PlaceCommand(1, Side.AWAY, POINTS_101)));

        assertEquals(NOT_READY, settlements.settleOne(won).disposition());
        assertEquals(NOT_FOUND, settlements.settleOne(new SettlementCandidate(won.round(), won.predictionId(), loser))
                .disposition());
        decide(fixture, Reason.NORMAL, "2.550000");
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var together = new CountDownLatch(1);
            var first = threads.submit(() -> {
                assertTrue(together.await(5, TimeUnit.SECONDS));
                return settlements.settleOne(won);
            });
            var second = threads.submit(() -> {
                assertTrue(together.await(5, TimeUnit.SECONDS));
                return settlements.settleOne(won);
            });
            together.countDown();
            var results = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertEquals(Set.of(APPLIED, ALREADY_SETTLED),
                    Set.of(results.getFirst().disposition(), results.getLast().disposition()));
            for (var result : results) {
                assertEquals(PredictionStatus.WON, result.status());
                assertEquals(BigInteger.valueOf(257), result.settledPoints());
            }
        }
        var loss = settlements.settleOne(lost);
        assertEquals(PredictionStatus.LOST, loss.status());
        assertEquals(BigInteger.ZERO, loss.settledPoints());
        assertEquals(1156, balance(winner));
        assertEquals(899, balance(loser));
        assertEquals(1, countReturns(winner));
        assertEquals(0, countReturns(loser));
    }

    @Test
    void refundsAnOldRoundWithNoFixtureResultAndReplaysTheSettledReceipt() {
        var fixture = addFixture(322);
        var owner = addMember(422);
        var original = predictions.place(owner, fixture, HOME_101);
        var pick = candidate(fixture, owner, original);
        decide(fixture, Reason.POSTPONED_OVER_24H, "2.550000");
        advanceRound(fixture);

        var refund = settlements.settleOne(pick);
        assertEquals(APPLIED, refund.disposition());
        assertEquals(PredictionStatus.VOID, refund.status());
        assertEquals(POINTS_101, refund.settledPoints());
        assertEquals(1000, balance(owner));
        assertEquals(1, countReturns(owner));
        var replay = predictions.place(owner, fixture, HOME_101);
        assertEquals(Kind.REPLAYED, replay.kind());
        assertEquals(original.receipt().predictionId(), replay.receipt().predictionId());
        assertEquals(BEFORE, replay.receipt().placedAt());
        assertEquals(Reason.POSTPONED_OVER_24H, replay.receipt().result().reason());
        assertEquals("101", replay.receipt().settledPoints());
    }

    @Test
    void restoresTheOpenPredictionAndBalanceWhenTheReturnLedgerWriteFails() {
        var fixture = addFixture(323);
        var owner = addMember(423);
        var pick = candidate(fixture, owner, predictions.place(owner, fixture, HOME_101));
        decide(fixture, Reason.NORMAL, "2.550000");
        doAnswer(invocation -> {
            ReturnPosting posting = invocation.getArgument(0);
            boundaries.creditReturn(posting);
            boundaries.insertReturn(posting);
            return null;
        }).when(boundaries.wallet).creditReturn(any());

        assertThrows(DataIntegrityViolationException.class, () -> settlements.settleOne(pick));
        assertOpen(pick, BigInteger.valueOf(899));
        boundaries.useDatabase();
        assertEquals(APPLIED, settlements.settleOne(pick).disposition());
        assertEquals(1, countReturns(owner));
    }

    @ParameterizedTest
    @EnumSource(PayoutFailure.class)
    void leavesAnUnpayablePredictionOpen(PayoutFailure failure) {
        var fixture = addFixture(324);
        var owner = addMember(424);
        var max = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
        PlaceCommand command = HOME_101;
        if (failure == PayoutFailure.PAYOUT_OVERFLOW) {
            sql.update("UPDATE point_wallets SET balance=? WHERE member_id=?", max, owner.value());
            command = new PlaceCommand(1, Side.HOME, max);
        }
        var pick = candidate(fixture, owner, predictions.place(owner, fixture, command));
        if (failure == PayoutFailure.WALLET_OVERFLOW) {
            sql.update("UPDATE point_wallets SET balance=? WHERE member_id=?", max, owner.value());
        }
        var storedBalance = exactBalance(owner);
        decide(fixture, Reason.NORMAL, failure == PayoutFailure.INVALID_ODDS ? "2.1234567" : "2.550000");
        assertThrows(IllegalStateException.class, () -> settlements.settleOne(pick));
        assertOpen(pick, storedBalance);
    }

    @Test
    void startupWorkerRecoversMoreThanOnePageAndReconcilesTheLedger() throws Exception {
        var fixture = addFixture(325);
        writer.executeWithoutResult(tx -> {
            for (int member = 500; member < 601; member++) {
                predictions.place(addMember(member), fixture, HOME_101);
            }
        });
        // No event is delivered for this committed decision.
        decide(fixture, Reason.NORMAL, "2.550000");
        assertEquals(100, settlements.findCandidates(new RoundKey(fixture, 1), null, 100).size());
        try (var pools = new ReadyWorkerPools()) {
            var worker = new SettlementWorker(settlements, pools.executors);
            worker.recover(SettlementWorker.Trigger.STARTUP);
            await().atMost(Duration.ofSeconds(30)).until(() -> sql.queryForObject(
                    "SELECT COUNT(*) FROM predictions WHERE fixture_id=? AND status='WON'", Integer.class, fixture.value()) == 101);
        }
        assertEquals(101, sql.queryForObject("SELECT COUNT(*) FROM point_entries WHERE entry_kind='RETURN'", Integer.class));
        var walletCheck = new ClassPathResource("migration/wallet-reconciliation.sql").getContentAsString(StandardCharsets.UTF_8);
        var predictionCheck = new ClassPathResource("migration/prediction-reconciliation.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        var snapshot = new TransactionTemplate(writer.getTransactionManager());
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        snapshot.executeWithoutResult(tx -> {
            assertTrue(sql.queryForList(walletCheck).isEmpty());
            assertTrue(sql.queryForList(predictionCheck).isEmpty());
        });
    }

    private void decide(FixtureId fixture, Reason reason, String homeOdds) {
        writer.executeWithoutResult(tx -> {
            if (reason == Reason.NORMAL) {
                sql.update("UPDATE fixtures SET phase='FINISHED' WHERE fixture_id=?", fixture.value());
                sql.update("""
                        INSERT INTO fixture_results
                            (fixture_id,decision,reason,winner,score_home,score_away,decided_at_utc,evidence)
                        VALUES (?,'FINAL','NORMAL','HOME',2,1,'2030-01-01 14:00',JSON_OBJECT())
                        """, fixture.value());
            }
            sql.update("""
                    UPDATE prediction_rounds SET closed_at_utc='2030-01-01 12:00',
                        snapshot=JSON_OBJECT('odds',JSON_OBJECT('HOME',?,'DRAW','3.200000','AWAY','2.800000'),
                                             'availability','OPEN','basis','REGULATION'),
                        reason=?,decided_at_utc='2030-01-01 14:00'
                    WHERE fixture_id=? AND round_no=1
                    """, homeOdds, reason.name(), fixture.value());
        });
    }

    private void assertOpen(SettlementCandidate pick, BigInteger expectedBalance) {
        var receipt = predictions.getReceipt(pick.memberId(), pick.predictionId()).receipt();
        assertEquals(PredictionStatus.OPEN, receipt.status());
        assertNull(receipt.settledPoints());
        assertNull(receipt.settledAt());
        assertEquals(expectedBalance, exactBalance(pick.memberId()));
        assertEquals(0, countReturns(pick.memberId()));
    }

    private static SettlementCandidate candidate(FixtureId fixture, MemberId owner, PlaceResult result) {
        var receipt = result.receipt();
        return new SettlementCandidate(new RoundKey(fixture, receipt.roundNo()),
                new PredictionId(new BigInteger(receipt.predictionId())), owner);
    }

    private enum PayoutFailure { INVALID_ODDS, PAYOUT_OVERFLOW, WALLET_OVERFLOW }

    private FixtureId addFixture(long value) {
        sql.update("""
                INSERT INTO fixtures (fixture_id,league_id,sport_code,season_key,source_date,starts_at_utc,phase,schedule_obs_utc)
                SELECT ?,league_id,'soccer','2029/30','2030-01-01','2030-01-01 12:05','SCHEDULED','2029-12-28'
                FROM leagues WHERE src_league_id='3037'
                """, value);
        sql.update("""
                INSERT INTO prediction_rounds (fixture_id,round_no,base_starts_at_utc,created_at_utc,opens_at_utc)
                VALUES (?,1,'2030-01-01 12:05','2029-12-28','2029-12-31 12:05')
                """, value);
        sql.update("""
                INSERT INTO fixture_markets (fixture_id,round_no,selection_rule,result_basis,market_key,closes_at_utc,
                    availability,home_odds,draw_odds,away_odds,bookmaker_key,bookmaker_name,quote_checked_at_utc,
                    published_at_utc,odds_obs_utc,odds_source)
                VALUES (?,1,'THREE_WAY','REGULATION','1834','2030-01-01 12:00','OPEN',2.55,3.2,2.8,'desk','Desk',
                    '2030-01-01 10:00','2030-01-01 10:00:01','2030-01-01 09:59','STATPAL')
                """, value);
        sql.update("INSERT INTO fixture_tracking (fixture_id) VALUES (?)", value);
        return new FixtureId(BigInteger.valueOf(value));
    }

    private MemberId addMember(long value) {
        sql.update("INSERT INTO members (member_id,oidc_issuer,oidc_subject,created_at_utc) VALUES (?,'test',?,'2029-12-28')",
                value, "member-" + value);
        sql.update("INSERT INTO point_wallets VALUES (?,1000,'2029-12-28')", value);
        sql.update("""
                INSERT INTO point_entries (member_id,entry_kind,delta_points,created_at_utc)
                VALUES (?,'SIGNUP',1000,'2029-12-28')
                """, value);
        return new MemberId(BigInteger.valueOf(value));
    }

    private void advanceRound(FixtureId fixture) {
        writer.executeWithoutResult(tx -> {
            sql.update("INSERT INTO prediction_rounds (fixture_id,round_no,created_at_utc) VALUES (?,2,UTC_TIMESTAMP(6))",
                    fixture.value());
            sql.update("UPDATE fixture_markets SET round_no=2 WHERE fixture_id=?", fixture.value());
        });
    }

    private int countPredictions(MemberId owner) {
        return sql.queryForObject("SELECT COUNT(*) FROM predictions WHERE member_id=?", Integer.class, owner.value());
    }

    private int countStakes(MemberId owner) {
        return sql.queryForObject("SELECT COUNT(*) FROM point_entries WHERE member_id=? AND entry_kind='STAKE'",
                Integer.class, owner.value());
    }

    private int balance(MemberId owner) {
        return sql.queryForObject("SELECT balance FROM point_wallets WHERE member_id=?", Integer.class, owner.value());
    }

    private BigInteger exactBalance(MemberId owner) {
        return sql.queryForObject("SELECT balance FROM point_wallets WHERE member_id=?", BigDecimal.class, owner.value())
                .toBigIntegerExact();
    }

    private int countReturns(MemberId owner) {
        return sql.queryForObject("SELECT COUNT(*) FROM point_entries WHERE member_id=? AND entry_kind='RETURN'",
                Integer.class, owner.value());
    }

    private static void assertProblem(int status, String code, Executable action) {
        var problem = assertThrows(ResponseStatusException.class, action);
        assertEquals(status, problem.getStatusCode().value());
        assertEquals(code, problem.getReason());
    }

    /** Match and wallet boundaries use SQL locks on the same connection as the real prediction repository. */
    static class Boundaries {
        final JdbcTemplate sql;
        final MatchGate gate = mock(MatchGate.class);
        final WalletService wallet = mock(WalletService.class);
        volatile Instant checkedAt;
        volatile CountDownLatch walletLockRequested;

        Boundaries(JdbcTemplate sql) {
            this.sql = sql;
        }

        void useDatabase() {
            reset(gate, wallet);
            checkedAt = BEFORE;
            walletLockRequested = null;
            when(gate.lockRequestedRound(any())).thenAnswer(invocation -> lockRequestedRound(invocation.getArgument(0)));
            when(gate.lockRoundForSettlement(any())).thenAnswer(invocation -> lockSettlementRound(invocation.getArgument(0)));
            when(gate.checkNewPrediction(any())).thenAnswer(invocation -> {
                LockedRound locked = invocation.getArgument(0);
                if (!locked.currentMarket().currentRound().equals(locked.requested())) {
                    return new NewAdmission.RoundChanged(locked.currentMarket().currentRound());
                }
                Instant now = checkedAt;
                return new NewAdmission.Current(now.isBefore(CUTOFF) ? MarketState.OPEN : MarketState.CLOSED, now);
            });
            when(wallet.lockWallet(any())).thenAnswer(invocation -> {
                var waiting = walletLockRequested;
                if (waiting != null) waiting.countDown();
                return lockWallet(invocation.getArgument(0));
            });
            when(wallet.debitStake(any())).thenAnswer(invocation -> debitStake(invocation.getArgument(0)));
            doAnswer(invocation -> {
                creditReturn(invocation.getArgument(0));
                return null;
            }).when(wallet).creditReturn(any());
        }

        private Optional<LockedRound> lockRequestedRound(RoundKey round) {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            BigInteger id = round.fixtureId().value();
            if (sql.queryForList("SELECT 1 FROM fixtures WHERE fixture_id=? FOR SHARE", Integer.class, id).isEmpty()) {
                return Optional.empty();
            }
            long marketRound = sql.queryForObject("SELECT round_no FROM fixture_markets WHERE fixture_id=? FOR SHARE", Long.class, id);
            sql.queryForList("SELECT 1 FROM prediction_rounds WHERE fixture_id=? AND round_no=? FOR SHARE",
                    Integer.class, id, round.roundNo());
            var prices = new MarketPrices(SelectionRule.THREE_WAY, MarketPrices.Basis.REGULATION,
                    MarketPrices.Availability.OPEN, null, null);
            var market = new FixtureMarket(new RoundKey(round.fixtureId(), marketRound), FixtureMarket.Origin.STATPAL,
                    null, true, null, Phase.SCHEDULED, BEFORE, null, CUTOFF.plusSeconds(300), CUTOFF,
                    null, null, null, null, prices);
            return Optional.of(new LockedRound(round, market, null));
        }

        private Optional<SettlementRound> lockSettlementRound(RoundKey round) {
            if (lockRequestedRound(round).isEmpty()) return Optional.empty();
            return sql.query("""
                    SELECT r.reason,r.closed_at_utc,r.decided_at_utc,x.winner,x.score_home,x.score_away,
                           JSON_VALUE(r.snapshot,'$.odds.HOME') AS home,
                           JSON_VALUE(r.snapshot,'$.odds.DRAW') AS draw,
                           JSON_VALUE(r.snapshot,'$.odds.AWAY') AS away
                    FROM prediction_rounds r
                    LEFT JOIN fixture_results x ON x.fixture_id=r.fixture_id AND x.decision='FINAL'
                    WHERE r.fixture_id=? AND r.round_no=?
                    """, (row, index) -> {
                var reason = row.getString("reason");
                var closedAt = row.getObject("closed_at_utc", LocalDateTime.class);
                var quote = closedAt == null ? null : new Quote(row.getBigDecimal("home"), row.getBigDecimal("draw"),
                        row.getBigDecimal("away"), new QuoteSource.StatPal("desk", "Desk", null),
                        BEFORE.minusSeconds(1), BEFORE);
                var prices = new MarketPrices(SelectionRule.THREE_WAY, MarketPrices.Basis.REGULATION,
                        MarketPrices.Availability.OPEN, quote, null);
                var snapshot = closedAt == null ? null
                        : new RoundSnapshot(round, CUTOFF, closedAt.toInstant(ZoneOffset.UTC), prices, null, null, null);
                var decidedAt = row.getObject("decided_at_utc", LocalDateTime.class);
                var decision = reason == null ? null : new RoundState.Decision(Reason.valueOf(reason), decidedAt.toInstant(ZoneOffset.UTC));
                var state = new RoundState(round, CUTOFF.plusSeconds(300), null, null, snapshot, null, null, decision);
                String winner = row.getString("winner");
                var actual = winner == null ? null : new FixtureResult.Final(
                        new Score(row.getInt("score_home"), row.getInt("score_away")), Side.valueOf(winner),
                        decidedAt.toInstant(ZoneOffset.UTC));
                return new SettlementRound(state, actual);
            }, round.fixtureId().value(), round.roundNo()).stream().findFirst();
        }

        WalletBalance lockWallet(MemberId owner) {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return sql.queryForObject("SELECT balance,updated_at_utc FROM point_wallets WHERE member_id=? FOR UPDATE",
                    (row, index) -> new WalletBalance(owner, row.getBigDecimal(1).toBigIntegerExact(),
                            row.getObject(2, LocalDateTime.class).toInstant(ZoneOffset.UTC)), owner.value());
        }

        DebitOutcome debitStake(Stake debit) {
            int changed = sql.update("UPDATE point_wallets SET balance=balance-? WHERE member_id=? AND balance>=?",
                    new BigDecimal(debit.points()), debit.memberId().value(), new BigDecimal(debit.points()));
            if (changed == 0) return DebitOutcome.INSUFFICIENT_POINTS;
            insertStake(debit);
            return DebitOutcome.POSTED;
        }

        void insertStake(Stake debit) {
            sql.update("""
                    INSERT INTO point_entries (member_id,prediction_id,entry_kind,delta_points,created_at_utc)
                    VALUES (?,?,'STAKE',?,UTC_TIMESTAMP(6))
                    """, debit.memberId().value(), debit.predictionId().value(), debit.points().negate());
        }

        void creditReturn(ReturnPosting posting) {
            sql.update("UPDATE point_wallets SET balance=balance+? WHERE member_id=?", posting.points(), posting.memberId().value());
            insertReturn(posting);
        }

        void insertReturn(ReturnPosting posting) {
            sql.update("""
                    INSERT INTO point_entries (member_id,prediction_id,entry_kind,delta_points,created_at_utc)
                    VALUES (?,?,'RETURN',?,UTC_TIMESTAMP(6))
                    """, posting.memberId().value(), posting.predictionId().value(), posting.points());
        }
    }

    @Configuration
    @EnableTransactionManagement
    @Import(PredictionRepository.class)
    static class Config {
        @Bean DriverManagerDataSource dataSource() {
            var db = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
            Flyway.configure().dataSource(db).load().migrate();
            return db;
        }

        @Bean JdbcTemplate jdbc(DriverManagerDataSource source) { return new JdbcTemplate(source); }
        @Bean JdbcClient jdbcClient(DriverManagerDataSource source) { return JdbcClient.create(source); }
        @Bean DataSourceTransactionManager txManager(DriverManagerDataSource source) {
            return new DataSourceTransactionManager(source);
        }
        @Bean TransactionTemplate writer(DataSourceTransactionManager manager) { return new TransactionTemplate(manager); }
        @Bean Boundaries boundaries(JdbcTemplate jdbc) { return new Boundaries(jdbc); }
        @Bean PredictionService predictions(Boundaries db, PredictionRepository repo) {
            return new PredictionService(db.gate, db.wallet, repo);
        }
        @Bean SettlementService settlements(Boundaries db, PredictionRepository repo) {
            return new SettlementService(db.gate, db.wallet, repo);
        }
    }
}
