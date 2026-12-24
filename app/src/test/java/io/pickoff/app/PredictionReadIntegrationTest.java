package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.id.PredictionId;
import io.pickoff.app.common.web.PageResponse;
import io.pickoff.app.match.MarketPrices.SelectionRule;
import io.pickoff.app.match.MarketPrices.Side;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.RoundSnapshot.Display;
import io.pickoff.app.match.RoundState.Reason;
import io.pickoff.app.match.service.MatchGate;
import io.pickoff.app.points.repository.WalletRepository;
import io.pickoff.app.points.service.WalletService;
import io.pickoff.app.prediction.PredictionStatus;
import io.pickoff.app.prediction.dto.PredictionReceipt.Decision;
import io.pickoff.app.prediction.dto.PredictionReceipt.SettlementStage;
import io.pickoff.app.prediction.dto.PublicPredictionView;
import io.pickoff.app.prediction.repository.PredictionRepository;
import io.pickoff.app.prediction.service.PredictionService;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@Tag("mysql")
@Testcontainers
class PredictionReadIntegrationTest {
    @Container static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4");
    private static final MemberId FIRST = new MemberId(BigInteger.valueOf(401));
    private static final MemberId SECOND = new MemberId(BigInteger.valueOf(402));
    private static final BigInteger STAKE = BigInteger.valueOf(101);
    private static JdbcTemplate jdbc;
    private static PredictionRepository repository;
    private static PredictionService predictions;
    private static TransactionTemplate write;
    private static TransactionTemplate read;

    @BeforeAll
    static void migrateLegacyReceipts() {
        var source = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        jdbc = new JdbcTemplate(source);
        Flyway.configure().dataSource(source).target("7").load().migrate();
        new ResourceDatabasePopulator(new ClassPathResource("migration/legacy-fixtures.sql"),
                new ClassPathResource("migration/legacy-receipts.sql")).execute(source);
        jdbc.update("""
                UPDATE fixture_preview_sections SET payload=JSON_OBJECT(
                    'home',JSON_OBJECT('position',2,'points',31,'recentForm',NULL),
                    'away',JSON_OBJECT('position',7,'points',19,'recentForm','WLD'))
                WHERE fixture_id=302 AND section_kind='STANDINGS'
                """);
        jdbc.update("""
                INSERT INTO fixture_preview_sections VALUES
                (302,'H2H','AVAILABLE',JSON_OBJECT('matches',JSON_ARRAY()),'2029-12-29 09:00','2029-12-29 09:01',NULL)
                """);
        Flyway.configure().dataSource(source).load().migrate();
        repository = new PredictionRepository(JdbcClient.create(source));
        predictions = new PredictionService(mock(MatchGate.class), mock(WalletService.class), repository);
        var transactions = new DataSourceTransactionManager(source);
        write = new TransactionTemplate(transactions);
        read = new TransactionTemplate(transactions);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    @Test
    void readsTheV8SealedReceiptAndProtectsOwnerScope() {
        var previous = predictions.getReceipt(SECOND, prediction(502));
        assertEquals("257", previous.receipt().settledPoints());
        assertEquals("Away", previous.receipt().homeTeamName());
        assertEquals("Home", previous.receipt().awayTeamName());
        assertEquals(Decision.FINAL, previous.receipt().result().decision());
        assertEquals(2, previous.receipt().result().scoreHome());
        assertEquals("2.550000", previous.receipt().appliedOdds());
        assertEquals(previous.receipt(), repository.findExistingReceipt(SECOND, round(302, 1)).orElseThrow());
        assertEquals(previous.receipt(), repository.findReceipt(SECOND, prediction(502)).orElseThrow());
        var sealed = previous.sealedRound();
        assertNotNull(sealed);
        assertEquals("Desk", sealed.market().bookmaker());
        assertNull(sealed.market().quotedAt());
        assertEquals(Instant.parse("2029-12-30T12:00:00Z"), sealed.market().quoteCheckedAt());
        assertEquals(2, sealed.preview().standings().data().home().position());
        assertEquals(List.of(), sealed.preview().h2h().data().matches());
        assertEquals(Display.UNAVAILABLE, sealed.preview().lineups().state());
        assertNull(sealed.preview().lineups().checkedAt());
        assertNull(sealed.preview().lineups().data());
        assertProblem(404, "PREDICTION_NOT_FOUND", () -> predictions.getReceipt(FIRST, prediction(502)));
        assertProblem(404, "PREDICTION_NOT_FOUND", () -> predictions.getReceipt(FIRST, prediction(999)));
    }

    @Test
    void hidesPostponedRoundsAndKeepsTheOriginalRoundAcrossPages() {
        var owner = new MemberId(BigInteger.valueOf(403));
        jdbc.update("""
                INSERT INTO members (member_id,oidc_issuer,oidc_subject,created_at_utc)
                VALUES (403,'issuer','member-403','2029-12-28')
                """);
        jdbc.update("INSERT INTO point_wallets VALUES (403,1000,'2029-12-28')");
        repository.insertOpen(owner, round(301, 1), SelectionRule.THREE_WAY, Side.AWAY, STAKE,
                Instant.parse("2030-01-01T12:00:00Z"));
        jdbc.update("""
                UPDATE prediction_rounds r
                SET closed_at_utc='2030-01-01 12:02',
                    snapshot=JSON_OBJECT('odds',JSON_OBJECT('HOME','2.550000','AWAY','2.800000'),
                                         'basis','REGULATION','availability','OPEN'),
                    reason='POSTPONED_OVER_24H',decided_at_utc='2030-01-01 12:02'
                WHERE fixture_id=301 AND round_no=1
                """);
        jdbc.update("UPDATE fixtures SET phase='POSTPONED', starts_at_utc=NULL WHERE fixture_id=301");
        var pending = predictions.getReceipt(FIRST, prediction(501)).receipt();
        assertEquals(SettlementStage.PAYOUT_PENDING, pending.settlementStage());
        var wallets = new WalletService(new WalletRepository(JdbcClient.create(jdbc)), true);
        assertEquals("101", wallets.getReplenishment(FIRST).unsettledPoints());
        assertEquals(Decision.VOID, pending.result().decision());
        assertEquals(Reason.POSTPONED_OVER_24H, pending.result().reason());
        assertNull(pending.result().winner());
        assertNull(pending.settledPoints());
        assertProblem(409, "PREDICTIONS_PRIVATE", () -> publicPage(301, 1L, null));
        assertProblem(409, "PREDICTIONS_PRIVATE", () -> publicPage(301, 99L, null));
        assertProblem(404, "FIXTURE_NOT_FOUND", () -> publicPage(300, null, null));

        jdbc.update("UPDATE fixture_tracking SET started_observed_at_utc='2030-01-04 15:00' WHERE fixture_id=301");
        var first = publicPage(301, null, null);
        assertEquals(List.of(new PublicPredictionView("미정산 회원", Side.HOME, STAKE)), first.items());
        assertNotNull(first.nextCursor());
        write.executeWithoutResult(transaction -> {
            jdbc.update("""
                    INSERT INTO prediction_rounds (fixture_id,round_no,created_at_utc)
                    VALUES (301,2,'2030-01-04')
                    """);
            jdbc.update("UPDATE fixture_markets SET round_no=2 WHERE fixture_id=301");
            repository.insertOpen(FIRST, round(301, 2), SelectionRule.THREE_WAY, Side.DRAW, STAKE,
                    Instant.parse("2030-01-04T12:00:00Z"));
        });
        assertEquals(Side.DRAW, publicPage(301, null, null).items().getFirst().side());
        var next = publicPage(301, null, first.nextCursor());
        assertEquals(List.of(new PublicPredictionView("팬-403", Side.AWAY, STAKE)), next.items());
        assertNull(next.nextCursor());
        assertProblem(400, "INVALID_REQUEST", () -> publicPage(301, 2L, first.nextCursor()));
        assertProblem(400, "INVALID_REQUEST", () -> publicPage(302, null, first.nextCursor()));
        assertProblem(404, "ROUND_NOT_FOUND", () -> publicPage(301, 99L, null));
        jdbc.update("""
                INSERT INTO fixture_results (fixture_id,decision,reason,winner,score_home,score_away,decided_at_utc,evidence)
                VALUES (301,'FINAL','NORMAL','AWAY',1,2,'2030-01-04 17:00',JSON_OBJECT())
                """);
        var historical = predictions.getReceipt(FIRST, prediction(501));
        assertEquals("2.550000", historical.sealedRound().market().odds().get(Side.HOME));
        assertEquals(Decision.VOID, historical.receipt().result().decision());
        assertNull(historical.receipt().result().scoreAway());
    }

    @Test
    void locksAndUpdatesOnlyOpenRowsAndPagesSameMicrosecondById() {
        var owner = new MemberId(BigInteger.valueOf(405));
        jdbc.update("""
                INSERT INTO members (member_id,oidc_issuer,oidc_subject,created_at_utc)
                VALUES (405,'issuer','member-405','2029-12-28')
                """);
        jdbc.update("INSERT INTO point_wallets VALUES (405,1000,'2029-12-28')");
        jdbc.update("INSERT INTO prediction_rounds (fixture_id,round_no,created_at_utc) VALUES (302,2,'2030-01-04')");
        var placedAt = Instant.parse("2029-12-30T14:00:00.123456Z");
        var exactStake = new BigInteger("98765432109876543210987654321098765432");
        var first = repository.insertOpen(owner, round(302, 1), SelectionRule.THREE_WAY, Side.AWAY, exactStake, placedAt);
        var last = repository.insertOpen(owner, round(302, 2), SelectionRule.THREE_WAY, Side.HOME, STAKE, placedAt);
        write.executeWithoutResult(transaction -> {
            var locked = repository.lockByIdForUpdate(first).orElseThrow();
            assertEquals(owner, locked.candidate().memberId());
            assertEquals(round(302, 1), locked.candidate().round());
            assertEquals(exactStake, locked.stakePoints());
            assertNull(locked.settledPoints());
            assertTrue(repository.finishIfOpen(first, PredictionStatus.LOST, BigInteger.ZERO));
            assertFalse(repository.finishIfOpen(first, PredictionStatus.LOST, BigInteger.ZERO));
        });
        var page = predictions.listMine(owner, null, 1);
        assertEquals(last.value().toString(), page.items().getFirst().predictionId());
        assertEquals(placedAt, page.items().getFirst().placedAt());
        assertNotNull(page.nextCursor());
        var next = predictions.listMine(owner, page.nextCursor(), 1);
        assertEquals(first.value().toString(), next.items().getFirst().predictionId());
        assertEquals(exactStake, next.items().getFirst().stakePoints());
        assertEquals("0", next.items().getFirst().settledPoints());
        assertNull(next.nextCursor());
        assertProblem(400, "INVALID_REQUEST", () -> predictions.listMine(FIRST, page.nextCursor(), 1));
        assertProblem(400, "INVALID_REQUEST", () -> predictions.listMine(owner, "%%", 1));
    }

    @Test
    void readsVerificationAndHoldTimesFromTheReceiptRound() {
        addFixture(303);
        var pick = repository.insertOpen(SECOND, round(303, 1), SelectionRule.THREE_WAY, Side.HOME, STAKE,
                Instant.parse("2030-01-01T11:50:00Z"));
        var open = predictions.getReceipt(SECOND, pick);
        assertEquals(SettlementStage.AWAITING_MATCH, open.receipt().settlementStage());
        assertNull(open.sealedRound());
        assertNull(open.receipt().homeTeamName());
        assertNull(open.receipt().awayTeamName());

        jdbc.update("UPDATE fixtures SET phase='FINISHED' WHERE fixture_id=303");
        jdbc.update("""
                UPDATE prediction_rounds SET candidate=JSON_OBJECT('candidate','first'),
                    result_hold_since_utc='2030-01-01 14:00:00.123456'
                WHERE fixture_id=303 AND round_no=1
                """);
        jdbc.update("""
                UPDATE fixture_tracking SET detail_step='DUE',detail_reason='AWAITING_CONFIRMATION',
                    next_detail_at_utc='2030-01-01 14:00:15'
                WHERE fixture_id=303
                """);
        var verifying = predictions.getReceipt(SECOND, pick).receipt();
        assertEquals(SettlementStage.VERIFYING_RESULT, verifying.settlementStage());
        assertEquals(Instant.parse("2030-01-01T14:00:15Z"), verifying.nextCheckAt());
        assertNull(verifying.refundEligibleAt());

        jdbc.update("UPDATE fixture_tracking SET detail_step='DUE_RECHECK',detail_reason='SCORE_CONFLICT' WHERE fixture_id=303");
        var held = predictions.getReceipt(SECOND, pick).receipt();
        assertEquals(SettlementStage.ON_HOLD, held.settlementStage());
        assertEquals("SCORE_CONFLICT", held.holdReason());
        assertEquals(verifying.nextCheckAt(), held.nextCheckAt());
        assertEquals(Instant.parse("2030-01-02T14:00:00.123456Z"), held.refundEligibleAt());

        jdbc.update("UPDATE fixtures SET phase='POSTPONED',starts_at_utc=NULL WHERE fixture_id=303");
        jdbc.update("""
                UPDATE prediction_rounds SET candidate=NULL,result_hold_since_utc=NULL,
                    postponed_since_utc='2030-01-01 12:05'
                WHERE fixture_id=303 AND round_no=1
                """);
        jdbc.update("""
                UPDATE fixture_tracking SET detail_step='IDLE',detail_reason=NULL,next_detail_at_utc=NULL WHERE fixture_id=303
                """);
        var postponement = predictions.getReceipt(SECOND, pick).receipt();
        assertEquals(SettlementStage.ON_HOLD, postponement.settlementStage());
        assertEquals("POSTPONED", postponement.holdReason());
        assertEquals(Instant.parse("2030-01-02T12:05:00.000001Z"), postponement.refundEligibleAt());
        assertNull(postponement.settledPoints());
    }

    @Test
    void actualFixtureCancellationReleasesPredictionsWithoutAStartObservation() {
        addFixture(304);
        repository.insertOpen(SECOND, round(304, 1), SelectionRule.THREE_WAY, Side.DRAW, STAKE,
                Instant.parse("2030-01-01T11:50:00Z"));
        assertProblem(409, "PREDICTIONS_PRIVATE", () -> publicPage(304, null, null));
        jdbc.update("""
                INSERT INTO fixture_results (fixture_id,decision,reason,decided_at_utc,evidence)
                VALUES (304,'VOID','CANCELLED','2030-01-01 11:55',JSON_OBJECT())
                """);
        assertEquals(List.of(new PublicPredictionView("정산 회원", Side.DRAW, STAKE)), publicPage(304, null, null).items());
    }

    private static void addFixture(long fixture) {
        jdbc.update("""
                INSERT INTO fixtures (fixture_id,league_id,sport_code,season_key,starts_at_utc,phase,schedule_obs_utc)
                SELECT ?,league_id,'soccer','2029/30','2030-01-01 12:05','SCHEDULED','2029-12-28'
                FROM leagues WHERE src_league_id='3037'
                """, fixture);
        jdbc.update("""
                INSERT INTO prediction_rounds (fixture_id,round_no,base_starts_at_utc,created_at_utc)
                VALUES (?,1,'2030-01-01 12:05','2029-12-28')
                """, fixture);
        jdbc.update("""
                INSERT INTO fixture_markets (fixture_id,round_no,selection_rule,result_basis,market_key,availability)
                VALUES (?,1,'THREE_WAY','REGULATION','1834','WAITING')
                """, fixture);
        jdbc.update("INSERT INTO fixture_tracking (fixture_id) VALUES (?)", fixture);
    }

    private static PageResponse<PublicPredictionView> publicPage(long fixture, Long round, String cursor) {
        return read.execute(transaction -> predictions.listPublic(fixture(fixture), round, cursor, 1));
    }

    private static void assertProblem(int code, String reason, Supplier<?> action) {
        var error = assertThrows(ResponseStatusException.class, action::get);
        assertEquals(code, error.getStatusCode().value());
        assertEquals(reason, error.getReason());
    }

    private static FixtureId fixture(long value) {
        return new FixtureId(BigInteger.valueOf(value));
    }

    private static RoundKey round(long fixture, long number) {
        return new RoundKey(fixture(fixture), number);
    }

    private static PredictionId prediction(long value) {
        return new PredictionId(BigInteger.valueOf(value));
    }
}
