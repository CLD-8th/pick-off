package io.pickoff.app;

import static io.pickoff.app.points.service.WalletService.DebitOutcome.INSUFFICIENT_POINTS;
import static io.pickoff.app.points.service.WalletService.DebitOutcome.POSTED;
import static io.pickoff.app.points.dto.ReplenishmentView.State.ABOVE_LIMIT;
import static io.pickoff.app.points.dto.ReplenishmentView.State.COOLDOWN;
import static io.pickoff.app.points.dto.ReplenishmentView.State.ELIGIBLE;
import static io.pickoff.app.points.dto.ReplenishmentView.State.GRANTED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.id.PredictionId;
import io.pickoff.app.identity.OidcProvider;
import io.pickoff.app.identity.VerifiedSubject;
import io.pickoff.app.identity.repository.MemberRepository;
import io.pickoff.app.identity.repository.MemberRepository.DuplicateIdentityException;
import io.pickoff.app.identity.service.MemberService;
import io.pickoff.app.points.repository.WalletRepository;
import io.pickoff.app.points.service.WalletService;
import io.pickoff.app.points.service.WalletService.ReturnPosting;
import io.pickoff.app.points.service.WalletService.Stake;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@Tag("mysql")
@Testcontainers
class WalletWriterIntegrationTest {
    @Container
    static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");

    private static final BigInteger MAX_POINTS = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    private static AnnotationConfigApplicationContext context;
    private static MemberService members;
    private static WalletService wallets;
    private static TransactionTemplate tx;
    private static JdbcTemplate sql;

    @BeforeAll
    static void createWriter() {
        var dataSource = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
        Flyway.configure().dataSource(dataSource).load().migrate();
        new ResourceDatabasePopulator(new ClassPathResource("migration/manual-market.sql")).execute(dataSource);
        var manager = new DataSourceTransactionManager(dataSource);
        sql = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        sql.update("""
                INSERT INTO fixtures (fixture_id,league_id,sport_code,season_key,home_team_id,away_team_id,starts_at_utc,phase,
                                      schedule_obs_utc,origin,manual_revision)
                VALUES (302,101,'soccer','2029/30',201,202,'2030-01-02 12:00','SCHEDULED','2029-12-28','MANUAL',1)
                """);
        sql.update("""
                INSERT INTO prediction_rounds (fixture_id,round_no,created_at_utc,base_starts_at_utc,opens_at_utc)
                VALUES (302,1,'2029-12-28','2030-01-02 12:00','2030-01-01 12:00')
                """);
        sql.update("""
                INSERT INTO fixture_markets (fixture_id,selection_rule,result_basis,closes_at_utc)
                VALUES (302,'THREE_WAY','REGULATION','2030-01-02 11:55')
                """);
        context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("replenishment-test", Map.of("pickoff.points.replenishment-enabled", "true")));
        context.register(TransactionConfiguration.class, WalletRepository.class, WalletService.class,
                MemberRepository.class, MemberService.class);
        context.registerBean(DataSourceTransactionManager.class, () -> manager);
        context.registerBean(JdbcClient.class, () -> JdbcClient.create(dataSource));
        context.refresh();
        wallets = context.getBean(WalletService.class);
        members = context.getBean(MemberService.class);
    }

    @AfterAll
    static void closeContext() {
        context.close();
    }

    @Test
    void signupRequiresACallerTransactionAndStoresOneCreditAtWriterTime() {
        MemberId member = member(501);
        assertThrows(IllegalTransactionStateException.class, () -> wallets.openWallet(member));
        assertEquals(List.of(), entries(member));

        var before = sql.queryForObject("SELECT UTC_TIMESTAMP(6)", LocalDateTime.class).toInstant(ZoneOffset.UTC);
        var opened = tx.execute(status -> wallets.openWallet(member));
        var after = sql.queryForObject("SELECT UTC_TIMESTAMP(6)", LocalDateTime.class).toInstant(ZoneOffset.UTC);
        assertEquals(BigInteger.valueOf(1000), opened.balance());
        assertTrue(!opened.updatedAt().isBefore(before) && !opened.updatedAt().isAfter(after));
        assertEquals(List.of("SIGNUP:1000"), entries(member));
        assertEquals(opened.balance(), balance(member));
    }

    @ParameterizedTest
    @CsvSource({"502, WON, 257, 1156", "503, VOID, 101, 1000"})
    void stakeAndReturnCommitWithTheirPrediction(int id, String result, int amount, int finalBalance) {
        MemberId member = openWallet(id);
        PredictionId prediction = prediction(id);
        tx.executeWithoutResult(status -> {
            wallets.lockWallet(member);
            insertPrediction(prediction, member, 101);
            assertEquals(POSTED, wallets.debitStake(new Stake(member, prediction, BigInteger.valueOf(101))));
        });
        assertEquals(BigInteger.valueOf(899), balance(member));
        assertEquals(List.of("SIGNUP:1000", "STAKE:-101"), entries(member));

        settle(member, prediction, result, BigInteger.valueOf(amount));
        assertEquals(result, predictionStatus(prediction));
        assertEquals(BigInteger.valueOf(finalBalance), balance(member));
        assertEquals(List.of("SIGNUP:1000", "STAKE:-101", "RETURN:" + amount), entries(member));
    }

    @ParameterizedTest
    @CsvSource({"504, 1, 999", "505, 1000, 0"})
    void permitsTheMinimumAndTheEntireWallet(int id, int amount, int remaining) {
        MemberId member = openWallet(id);
        PredictionId prediction = prediction(id);
        tx.executeWithoutResult(status -> {
            wallets.lockWallet(member);
            insertPrediction(prediction, member, amount);
            assertEquals(POSTED, wallets.debitStake(new Stake(member, prediction, BigInteger.valueOf(amount))));
        });
        assertEquals(BigInteger.valueOf(remaining), balance(member));
        assertEquals(List.of("SIGNUP:1000", "STAKE:-" + amount), entries(member));
    }

    @Test
    void insufficientFundsLetsTheCallerRollbackItsPrediction() {
        MemberId member = openWallet(506);
        PredictionId prediction = prediction(506);
        tx.executeWithoutResult(status -> {
            wallets.lockWallet(member);
            insertPrediction(prediction, member, 1001);
            assertEquals(INSUFFICIENT_POINTS, wallets.debitStake(new Stake(member, prediction, BigInteger.valueOf(1001))));
            status.setRollbackOnly();
        });
        assertEquals(0, sql.queryForObject("SELECT COUNT(*) FROM predictions WHERE prediction_id=?", Integer.class,
                prediction.value()));
        assertEquals(BigInteger.valueOf(1000), balance(member));
        assertEquals(List.of("SIGNUP:1000"), entries(member));
    }

    @Test
    void duplicateStakeRollsBackTheBalanceUpdate() {
        MemberId member = openWallet(507);
        PredictionId prediction = prediction(507);
        tx.executeWithoutResult(status -> {
            wallets.lockWallet(member);
            insertPrediction(prediction, member, 101);
            wallets.debitStake(new Stake(member, prediction, BigInteger.valueOf(101)));
        });
        assertThrows(DataIntegrityViolationException.class, () -> tx.executeWithoutResult(status -> {
            wallets.lockWallet(member);
            wallets.debitStake(new Stake(member, prediction, BigInteger.valueOf(101)));
        }));
        assertEquals(BigInteger.valueOf(899), balance(member));
        assertEquals(List.of("SIGNUP:1000", "STAKE:-101"), entries(member));
    }

    @Test
    void overflowRollsBackThePredictionWhileTheMaximumIsRepresentable() {
        MemberId member = openWallet(508);
        PredictionId prediction = prediction(508);
        sql.update("UPDATE point_wallets SET balance=? WHERE member_id=?", MAX_POINTS, member.value());
        insertPrediction(prediction, member, 1);
        assertThrows(IllegalStateException.class, () -> settle(member, prediction, "WON", BigInteger.ONE));
        assertEquals("OPEN", predictionStatus(prediction));
        assertEquals(MAX_POINTS, balance(member));
        assertEquals(List.of("SIGNUP:1000"), entries(member));

        sql.update("UPDATE point_wallets SET balance=? WHERE member_id=?", MAX_POINTS.subtract(BigInteger.ONE), member.value());
        settle(member, prediction, "WON", BigInteger.ONE);
        assertEquals("WON", predictionStatus(prediction));
        assertEquals(MAX_POINTS, balance(member));
        assertEquals(List.of("SIGNUP:1000", "RETURN:1"), entries(member));
    }

    @Test
    void secondConnectionLocksTheSameWalletAndReadsTheCommittedBalance() throws Exception {
        MemberId member = openWallet(509);
        PredictionId prediction = prediction(509);
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var waiting = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> tx.executeWithoutResult(status -> {
                wallets.lockWallet(member);
                locked.countDown();
                await(release);
                insertPrediction(prediction, member, 101);
                wallets.debitStake(new Stake(member, prediction, BigInteger.valueOf(101)));
            }));
            try {
                await(locked);
                var second = executor.submit(() -> tx.execute(status -> {
                    waiting.countDown();
                    return wallets.lockWallet(member).balance();
                }));
                await(waiting);
                assertThrows(TimeoutException.class, () -> second.get(200, TimeUnit.MILLISECONDS));
                release.countDown();
                first.get(10, TimeUnit.SECONDS);
                assertEquals(BigInteger.valueOf(899), second.get(10, TimeUnit.SECONDS));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void concurrentlyRegistersBothGoogleIssuerFormsAsOneSignup() throws Exception {
        var canonical = new VerifiedSubject(OidcProvider.GOOGLE, "https://accounts.google.com", "concurrent-google");
        var alternate = new VerifiedSubject(OidcProvider.GOOGLE, "accounts.google.com", "concurrent-google");
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> registerConcurrently(canonical, ready, start));
            var second = executor.submit(() -> registerConcurrently(alternate, ready, start));
            try {
                await(ready);
                start.countDown();
                var a = first.get(10, TimeUnit.SECONDS);
                var b = second.get(10, TimeUnit.SECONDS);
                assertEquals(a, b);
                assertEquals(a, members.findBySubject(canonical).orElseThrow());
                assertEquals(a, members.findBySubject(alternate).orElseThrow());
                assertEquals(1, sql.queryForObject("SELECT COUNT(*) FROM members WHERE google_subject='concurrent-google'",
                        Integer.class));
                assertEquals(BigInteger.valueOf(1000), balance(a));
                assertEquals(List.of("SIGNUP:1000"), entries(a));
            } finally {
                start.countDown();
            }
        }
    }

    @Test
    void preservesTheIssuerAndSubjectAndKeepsProvidersAndCaseDistinct() {
        var google = new VerifiedSubject(OidcProvider.GOOGLE, "accounts.google.com", "CaseSensitive");
        var kakao = new VerifiedSubject(OidcProvider.KAKAO, "https://kauth.kakao.com", "CaseSensitive");
        MemberId googleId = members.register(google);
        MemberId kakaoId = members.register(kakao);
        assertTrue(!googleId.equals(kakaoId));
        assertEquals(googleId, members.findBySubject(google).orElseThrow());
        assertEquals(kakaoId, members.findBySubject(kakao).orElseThrow());
        assertTrue(members.findBySubject(new VerifiedSubject(kakao.provider(), kakao.issuer(), "casesensitive")).isEmpty());
        assertEquals("accounts.google.com", sql.queryForObject("SELECT oidc_issuer FROM members WHERE member_id=?",
                String.class, googleId.value()));
        assertEquals("CaseSensitive", sql.queryForObject("SELECT oidc_subject FROM members WHERE member_id=?",
                String.class, googleId.value()));
        assertThrows(DuplicateIdentityException.class, () -> members.register(kakao));
        assertEquals(List.of("SIGNUP:1000"), entries(kakaoId));
    }

    @Test
    void ledgerConstraintFailureRollsBackTheMemberAndWallet() {
        var subject = new VerifiedSubject(OidcProvider.GOOGLE, "accounts.google.com", "failed-signup");
        sql.execute("ALTER TABLE members AUTO_INCREMENT = 10000");
        sql.execute("ALTER TABLE point_entries ADD CONSTRAINT ck_test_reject_signup CHECK (member_id <> 10000)");
        try {
            var failure = assertThrows(DataAccessException.class, () -> members.register(subject));
            assertEquals(3819, ((SQLException) failure.getMostSpecificCause()).getErrorCode());
            assertTrue(members.findBySubject(subject).isEmpty());
            assertEquals(0, sql.queryForObject("SELECT COUNT(*) FROM point_wallets WHERE member_id=10000", Integer.class));
            assertEquals(0, sql.queryForObject("SELECT COUNT(*) FROM point_entries WHERE member_id=10000", Integer.class));
        } finally {
            sql.execute("ALTER TABLE point_entries DROP CHECK ck_test_reject_signup");
        }
    }

    @ParameterizedTest
    @CsvSource({"610,0,true", "611,9,true", "612,10,true", "613,11,false"})
    void replenishmentUsesTheTenPointBoundary(int id, int remaining, boolean eligible) {
        MemberId member = lowWallet(id, remaining);
        assertEquals(eligible ? ELIGIBLE : ABOVE_LIMIT, wallets.getReplenishment(member).state());
        assertEquals(eligible ? GRANTED : ABOVE_LIMIT, wallets.claimReplenishment(member).state());
        assertEquals(BigInteger.valueOf(remaining + (eligible ? 50 : 0)), balance(member));
        assertLedgerMatchesBalance(member);
    }

    @ParameterizedTest
    @CsvSource({"620,0", "621,1"})
    void replenishesAtExactlyTwentyFourHoursOrLater(int id, long afterMicros) {
        MemberId member = lowWallet(id, 10);
        var firstAt = Instant.parse("2030-01-10T12:00:00.123456Z");
        assertEquals(GRANTED, atWriterTime(firstAt, () -> wallets.claimReplenishment(member)).state());
        var prediction = prediction(id);
        placeStake(member, prediction, 301, BigInteger.valueOf(50));
        settle(member, prediction, "LOST", BigInteger.ZERO);
        var boundary = firstAt.plus(Duration.ofHours(24));

        var early = atWriterTime(boundary.minusNanos(1_000), () -> wallets.claimReplenishment(member));
        assertEquals(COOLDOWN, early.state());
        assertEquals(boundary, early.nextClaimAt());
        assertEquals(BigInteger.TEN, balance(member));
        var current = atWriterTime(boundary.plusNanos(afterMicros * 1_000), () -> wallets.claimReplenishment(member));
        assertEquals(GRANTED, current.state());
        assertEquals(boundary.plus(Duration.ofHours(24)).plusNanos(afterMicros * 1_000), current.nextClaimAt());
        assertEquals(BigInteger.valueOf(60), balance(member));
        assertLedgerMatchesBalance(member);
    }

    @Test
    void concurrentClaimsWriteOneGrantForTheSameMember() throws Exception {
        MemberId member = lowWallet(630, 10);
        var ready = new CountDownLatch(8);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(8)) {
            var claims = IntStream.range(0, 8).mapToObj(i -> executor.submit(() -> {
                ready.countDown();
                await(start);
                return wallets.claimReplenishment(member).state();
            })).toList();
            try {
                await(ready);
            } finally {
                start.countDown();
            }
            int granted = 0;
            for (var future : claims) {
                var state = future.get(10, TimeUnit.SECONDS);
                if (state == GRANTED) {
                    granted++;
                } else {
                    assertEquals(COOLDOWN, state);
                }
            }
            assertEquals(1, granted);
        }
        assertEquals(BigInteger.valueOf(60), balance(member));
        assertEquals(1, entries(member).stream().filter("REPLENISHMENT:50"::equals).count());
        assertEquals("REPLENISHMENT", wallets.listLedger(member, null, 20).items().getFirst().kind().name());
        assertLedgerMatchesBalance(member);
    }

    @ParameterizedTest
    @CsvSource({"641,LOST,0,GRANTED,60", "642,VOID,990,ABOVE_LIMIT,1000"})
    void claimSeesTheCompletedSettlementOrRefundAfterTheWalletLock(
            int id, String result, int returned, String expectedState, int expectedBalance) throws Exception {
        MemberId member = openWallet(id);
        PredictionId prediction = prediction(id);
        placeStake(member, prediction, 301, BigInteger.valueOf(990));
        assertEquals(ABOVE_LIMIT, wallets.getReplenishment(member).state());
        assertEquals("990", wallets.getReplenishment(member).unsettledPoints());
        var locked = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var settlement = executor.submit(() -> tx.executeWithoutResult(status -> {
                wallets.lockWallet(member);
                locked.countDown();
                await(finish);
                settle(member, prediction, result, BigInteger.valueOf(returned));
            }));
            try {
                await(locked);
                var claim = executor.submit(() -> wallets.claimReplenishment(member));
                assertThrows(TimeoutException.class, () -> claim.get(200, TimeUnit.MILLISECONDS));
                finish.countDown();
                settlement.get(10, TimeUnit.SECONDS);
                var state = claim.get(10, TimeUnit.SECONDS);
                assertEquals(expectedState, state.state().name());
                assertEquals("0", state.unsettledPoints());
            } finally {
                finish.countDown();
            }
        }
        assertEquals(BigInteger.valueOf(expectedBalance), balance(member));
        assertLedgerMatchesBalance(member);
    }

    @Test
    void readsAnAcceptedStakeCommittedWhileTheClaimWaits() throws Exception {
        MemberId member = lowWallet(650, 10);
        var locked = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var stake = executor.submit(() -> tx.executeWithoutResult(status -> {
                wallets.lockWallet(member);
                locked.countDown();
                await(finish);
                placeStake(member, prediction(650), 301, BigInteger.valueOf(4));
            }));
            try {
                await(locked);
                var claim = executor.submit(() -> wallets.claimReplenishment(member));
                assertThrows(TimeoutException.class, () -> claim.get(200, TimeUnit.MILLISECONDS));
                finish.countDown();
                stake.get(10, TimeUnit.SECONDS);
                var granted = claim.get(10, TimeUnit.SECONDS);
                assertEquals(GRANTED, granted.state());
                assertEquals("56", granted.balance());
                assertEquals("4", granted.unsettledPoints());
            } finally {
                finish.countDown();
            }
        }
        assertLedgerMatchesBalance(member);
    }

    @Test
    void failedGrantPostingRollsBackAndAllowsRetry() {
        MemberId member = lowWallet(660, 0);
        sql.execute("ALTER TABLE point_entries ADD CONSTRAINT ck_test_grant_failure CHECK (entry_kind <> 'REPLENISHMENT' OR member_id <> 660)");
        try {
            assertThrows(DataAccessException.class, () -> wallets.claimReplenishment(member));
            assertEquals(BigInteger.ZERO, balance(member));
            assertLedgerMatchesBalance(member);
            assertEquals(ELIGIBLE, wallets.getReplenishment(member).state());
        } finally {
            sql.execute("ALTER TABLE point_entries DROP CHECK ck_test_grant_failure");
        }
        assertEquals(GRANTED, wallets.claimReplenishment(member).state());
        assertLedgerMatchesBalance(member);
    }

    @Test
    void seededWalletTransitionsPreserveEligibilityAndTheLedger() {
        long seed = 0x50C0FFEEL;
        var random = new Random(seed);
        for (int i = 0; i < 48; i++) {
            int available = random.nextInt(16);
            int open = random.nextInt(13);
            boolean refund = random.nextBoolean();
            String scenario = "seed=" + seed + ", iteration=" + i + ", balance=" + available + ", open=" + open + ", refund=" + refund;
            int id = 800 + i;
            MemberId member = lowWallet(id, available + open);
            var pick = prediction(id);
            if (open > 0) placeStake(member, pick, 301, BigInteger.valueOf(open));

            boolean eligible = available + open <= 10;
            var first = wallets.claimReplenishment(member);
            assertEquals(eligible ? GRANTED : ABOVE_LIMIT, first.state(), scenario);
            assertEquals(Integer.toString(open), first.unsettledPoints(), scenario);
            if (eligible) assertTrue(Integer.parseInt(first.balance()) + open <= 60, scenario);

            if (open > 0) settle(member, pick, refund ? "VOID" : "LOST", BigInteger.valueOf(refund ? open : 0));
            int after = available + (refund ? open : 0);
            boolean becomesEligible = !eligible && after <= 10;
            var next = wallets.claimReplenishment(member);
            assertEquals(eligible ? COOLDOWN : becomesEligible ? GRANTED : ABOVE_LIMIT, next.state(), scenario);
            assertEquals(BigInteger.valueOf(after + (eligible || becomesEligible ? 50 : 0)), balance(member), scenario);
            assertLedgerMatchesBalance(member);
        }
    }

    @Test
    void largeHeldPointValuesRemainExactAndIneligible() {
        MemberId member = openWallet(670);
        sql.update("UPDATE point_wallets SET balance=? WHERE member_id=?", MAX_POINTS, member.value());
        placeStake(member, prediction(670), 301, MAX_POINTS.subtract(BigInteger.TEN));
        var status = wallets.claimReplenishment(member);
        assertEquals(ABOVE_LIMIT, status.state());
        assertEquals("10", status.balance());
        assertEquals(MAX_POINTS.subtract(BigInteger.TEN).toString(), status.unsettledPoints());
    }

    private static MemberId lowWallet(int id, int balance) {
        MemberId member = openWallet(id);
        var spent = prediction(10_000 + id);
        placeStake(member, spent, 302, BigInteger.valueOf(1000 - balance));
        settle(member, spent, "LOST", BigInteger.ZERO);
        return member;
    }

    private static void placeStake(MemberId member, PredictionId prediction, int fixtureId, BigInteger amount) {
        tx.executeWithoutResult(status -> {
            wallets.lockWallet(member);
            insertPrediction(prediction, member, fixtureId, amount);
            assertEquals(POSTED, wallets.debitStake(new Stake(member, prediction, amount)));
        });
    }

    private static <T> T atWriterTime(Instant instant, Supplier<T> action) {
        return tx.execute(status -> {
            var unixSeconds = BigDecimal.valueOf(instant.getEpochSecond()).add(BigDecimal.valueOf(instant.getNano(), 9));
            sql.update("SET timestamp = ?", unixSeconds);
            try {
                return action.get();
            } finally {
                sql.execute("SET timestamp = DEFAULT");
            }
        });
    }

    private static void assertLedgerMatchesBalance(MemberId member) {
        assertEquals(balance(member), sql.queryForObject("SELECT SUM(delta_points) FROM point_entries WHERE member_id=?",
                BigInteger.class, member.value()));
    }

    private static MemberId registerConcurrently(VerifiedSubject subject, CountDownLatch ready, CountDownLatch start) {
        ready.countDown();
        await(start);
        try {
            return members.register(subject);
        } catch (DuplicateIdentityException alreadyRegistered) {
            return members.findBySubject(subject).orElseThrow();
        }
    }

    private static MemberId member(int id) {
        MemberId member = new MemberId(BigInteger.valueOf(id));
        sql.update("""
                INSERT INTO members (member_id, oidc_issuer, oidc_subject, created_at_utc)
                VALUES (?, 'test-wallet', ?, UTC_TIMESTAMP(6))
                """, member.value(), "test-" + id);
        return member;
    }

    private static MemberId openWallet(int id) {
        MemberId member = member(id);
        tx.executeWithoutResult(status -> wallets.openWallet(member));
        return member;
    }

    private static PredictionId prediction(int id) {
        return new PredictionId(BigInteger.valueOf(id));
    }

    private static void insertPrediction(PredictionId prediction, MemberId member, int points) {
        insertPrediction(prediction, member, 301, BigInteger.valueOf(points));
    }

    private static void insertPrediction(PredictionId prediction, MemberId member, int fixtureId, BigInteger points) {
        sql.update("""
                INSERT INTO predictions (prediction_id, member_id, fixture_id, round_no, selection_rule, picked_side,
                                         stake_points, placed_at_utc)
                VALUES (?, ?, ?, 1, 'THREE_WAY', 'HOME', ?, UTC_TIMESTAMP(6))
                """, prediction.value(), member.value(), fixtureId, points);
    }

    private static void settle(MemberId member, PredictionId prediction, String result, BigInteger points) {
        tx.executeWithoutResult(status -> {
            wallets.lockWallet(member);
            assertEquals(1, sql.update("""
                    UPDATE predictions SET status=?, settled_points=?, settled_at_utc=UTC_TIMESTAMP(6)
                    WHERE prediction_id=? AND status='OPEN'
                    """, result, points, prediction.value()));
            if (points.signum() > 0) wallets.creditReturn(new ReturnPosting(member, prediction, points));
        });
    }

    private static String predictionStatus(PredictionId prediction) {
        return sql.queryForObject("SELECT status FROM predictions WHERE prediction_id=?", String.class, prediction.value());
    }

    private static BigInteger balance(MemberId member) {
        return sql.queryForObject("SELECT balance FROM point_wallets WHERE member_id=?", BigInteger.class, member.value());
    }

    private static List<String> entries(MemberId member) {
        return sql.queryForList("SELECT CONCAT(entry_kind, ':', delta_points) FROM point_entries WHERE member_id=? ORDER BY entry_id",
                String.class, member.value());
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class TransactionConfiguration {}
}
