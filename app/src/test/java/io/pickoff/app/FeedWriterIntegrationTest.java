package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.*;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.feed.*;
import io.pickoff.app.feed.service.FeedService;
import io.pickoff.app.match.*;
import io.pickoff.app.match.FeedObservation.Alias;
import io.pickoff.app.match.FeedObservation.IdKind;
import io.pickoff.app.match.repository.MatchRepository;
import io.pickoff.app.match.service.MatchService;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.time.*;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.json.JsonMapper;

@Tag("mysql")
@Testcontainers
class FeedWriterIntegrationTest {
    @Container static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");
    static JdbcTemplate sql;
    static TransactionTemplate tx;
    static MatchService matches;
    static final Instant HOUR = Instant.parse("2026-12-01T10:00:00Z");
    static final Instant KICKOFF = Instant.parse("2090-01-01T12:00:00Z");
    static final JsonMapper json = JsonMapper.builder().build();

    @BeforeAll static void install() {
        var db = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
        Flyway.configure().dataSource(db).load().migrate();
        sql = new JdbcTemplate(db);
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        var repo = new MatchRepository(JdbcClient.create(db));
        matches = new MatchService(repo, null, null, null, null, null, null);
        for (int n = 1; n <= 4; n++) sql.update("INSERT INTO teams(team_id,sport_code,src_team_id,name,observed_at_utc) VALUES (?,'soccer',?,?,UTC_TIMESTAMP(6))",
                n, "team" + n, "Team " + n);
    }

    static void fixture(int id, String league, int home, int away) {
        sql.update("""
                INSERT INTO fixtures(fixture_id,league_id,sport_code,season_key,stage_key,stage_name,home_team_id,away_team_id,source_date,starts_at_utc,phase,schedule_obs_utc)
                SELECT ?,league_id,'soccer','2026','regular','Regular',?,?,'2090-01-01','2090-01-01 12:00:00','SCHEDULED','2026-11-01'
                FROM leagues WHERE src_league_id=?
                """, id, home, away, league);
        sql.update("INSERT INTO prediction_rounds(fixture_id,round_no,created_at_utc) VALUES (?,1,'2026-11-01')",id);
        sql.update("INSERT INTO fixture_markets(fixture_id,selection_rule,result_basis,market_key,closes_at_utc) VALUES (?,'THREE_WAY','REGULATION','1834','2090-01-01 11:55:00')",id);
        sql.update("INSERT INTO fixture_tracking(fixture_id) VALUES (?)",id);
        sql.update("INSERT INTO fixture_source_ids VALUES (?,'MAIN','shared')",id);
    }

    @Test void hourlyDiscoveryUsesEnabledProviderLeaguesEvenBeforeTheyHaveFixtures() {
        tx.executeWithoutResult(status -> {
            sql.update("""
                    INSERT INTO leagues (sport_code,origin,src_league_id,name,selection_rule,result_basis,market_key,enabled)
                    VALUES ('soccer','STATPAL','5001','Disabled','THREE_WAY','REGULATION','1834',false),
                           ('hockey','STATPAL','5002','Other sport','THREE_WAY','REGULATION','1834',true),
                           ('soccer','MANUAL',NULL,'Manual','THREE_WAY','REGULATION',NULL,true),
                           ('soccer','STATPAL','5003','New league','THREE_WAY','REGULATION','1834',true)
                    """);
            var targets = matches.findCollectionTargets(HOUR);
            assertEquals(List.of("3037","3232","3062","3102","3115","2838","nba","nfl","nhl","5003"), targets.tournamentIds());
            assertTrue(targets.fixtures().isEmpty());
            sql.update("UPDATE leagues SET enabled=false WHERE sport_code='soccer' AND origin='STATPAL'");
            assertEquals(List.of("nba", "nfl", "nhl"), matches.findCollectionTargets(HOUR).tournamentIds());
            status.setRollbackOnly();
        });
    }

    @Test void writerTimeAndPreviouslyAppliedFixturesUseOriginalUtcMicroseconds() {
        fixture(41,"3037",2,3);
        Instant before = sql.queryForObject("SELECT UTC_TIMESTAMP(6)", LocalDateTime.class).toInstant(ZoneOffset.UTC);
        Instant sample = matches.readWriterTime();
        Instant after = sql.queryForObject("SELECT UTC_TIMESTAMP(6)", LocalDateTime.class).toInstant(ZoneOffset.UTC);
        assertFalse(sample.isBefore(before));
        assertFalse(sample.isAfter(after));
        assertEquals(0, sample.getNano() % 1000);
        Instant applied = sql.queryForObject("SELECT schedule_obs_utc FROM fixtures WHERE fixture_id=41", LocalDateTime.class)
                .toInstant(ZoneOffset.UTC);
        assertTrue(matches.findAppliedScheduleFixtures("3037", "2026", applied).contains(key(41).fixtureId()));
        assertFalse(matches.findAppliedScheduleFixtures("3037", "2026", applied.plusNanos(1000)).contains(key(41).fixtureId()));
        assertFalse(matches.findAppliedScheduleFixtures("3115", "2026", applied).contains(key(41).fixtureId()));
        assertFalse(matches.findAppliedScheduleFixtures("3037", "2025", applied).contains(key(41).fixtureId()));
    }

    @Test void verifiedEmptyHourAdvancesOnlyEligibleRoundsAndReplayPreservesTheNextDeadline() {
        fixture(11,"3037",1,2); fixture(12,"3115",1,2); fixture(13,"3037",3,4);
        sql.update("UPDATE fixture_tracking SET detail_step='WAIT_HOUR',detail_reason='MISSING_MATCH',next_detail_at_utc='2026-12-01 10:00:00' WHERE fixture_id IN (11,12,13)");
        sql.update("UPDATE fixture_tracking SET next_detail_at_utc='2026-12-01 11:00:00' WHERE fixture_id=13");
        var scope = new FeedScope.Schedule("3037");
        var job = new FeedJob(scope,HOUR,List.of());
        var request = request(ObservedFixture.Endpoint.SCHEDULE,"3037");
        var body = json.readTree("{\"matches\":{\"tournament\":{\"id\":\"3037\",\"season\":\"2026\",\"match\":[]}}}");
        var feed = new FeedService(null,null,matches);
        var malformed = json.readTree("{\"matches\":{\"tournament\":{\"id\":\"3037\",\"season\":\"2026\",\"week\":{}}}}");
        assertThrows(IllegalArgumentException.class, () -> feed.apply(job,new SharedFeed(scope,HOUR,request,200,malformed)));
        assertThrows(IllegalArgumentException.class, () -> feed.apply(job,new SharedFeed(scope,HOUR,request,503,null)));
        assertEquals("WAIT_HOUR",step(11));
        var raw = new SharedFeed(scope,HOUR,request,200,body);
        tx.executeWithoutResult(s -> feed.apply(job,raw));
        assertEquals("DUE_RECHECK",step(11));
        assertEquals("WAIT_HOUR",step(12)); assertEquals("WAIT_HOUR",step(13));
        var deadline = sql.queryForObject("SELECT next_detail_at_utc FROM fixture_tracking WHERE fixture_id=11",LocalDateTime.class);
        assertEquals(LocalDateTime.of(2026,12,1,10,0,15),deadline);
        tx.executeWithoutResult(s -> feed.apply(job,raw));
        assertEquals(deadline,sql.queryForObject("SELECT next_detail_at_utc FROM fixture_tracking WHERE fixture_id=11",LocalDateTime.class));
    }

    @Test void exactFifteenSecondBoundaryUsesTheFollowingSlotAndAnOldGetCannotAdvanceIt() {
        fixture(51, "3037", 1, 3);
        sql.update("UPDATE fixture_tracking SET detail_step='WAIT_HOUR',detail_reason='MISSING_MATCH',next_detail_at_utc=? WHERE fixture_id=51",
                LocalDateTime.ofInstant(HOUR, ZoneOffset.UTC));
        var old = new ObservedFixture.Request(ObservedFixture.Endpoint.SCHEDULE, "old", "3037", null,
                HOUR.minusSeconds(1), HOUR.plusSeconds(15), null);
        assertFalse(tx.<Boolean>execute(s -> matches.advanceHourlyWait(key(51), "2026", HOUR, old)));
        var current = new ObservedFixture.Request(ObservedFixture.Endpoint.SCHEDULE, "current", "3037", null,
                HOUR.plusSeconds(1), HOUR.plusSeconds(15), null);
        assertTrue(tx.<Boolean>execute(s -> matches.advanceHourlyWait(key(51), "2026", HOUR, current)));
        assertFalse(tx.<Boolean>execute(s -> matches.advanceHourlyWait(key(51), "2026", HOUR, current)));
        assertEquals(LocalDateTime.ofInstant(HOUR.plusSeconds(30), ZoneOffset.UTC),
                sql.queryForObject("SELECT next_detail_at_utc FROM fixture_tracking WHERE fixture_id=51", LocalDateTime.class));
    }

    @Test void onlyTheLockedCurrentTournamentStageMayPublishStandings() throws Exception {
        fixture(21,"3115",1,2);
        var request = request(ObservedFixture.Endpoint.STANDINGS,"3115");
        var reserved = new CollectionTargets.PreviewReservation(KICKOFF, CollectionTargets.PreviewStage.PREVIEW_2H,
                new TournamentStage("regular","Regular"));
        var preview = new RoundSnapshot.Preview(RoundSnapshot.Display.AVAILABLE,"{}",request.startedAt(),request.checkedAt(),null);
        var observation = new FeedObservation(key(21),pair("3115",1,2),request,
                new FeedObservation.Preview(reserved,RoundSnapshot.Section.STANDINGS,preview,null));
        try (var competing = Executors.newVirtualThreadPerTaskExecutor()) {
            var started = new CountDownLatch(1);
            var blocked = new AtomicReference<Future<MatchService.Publication>>();
            tx.executeWithoutResult(holder -> {
                sql.queryForObject("SELECT fixture_id FROM fixtures WHERE fixture_id=21 FOR UPDATE", Integer.class);
                blocked.set(competing.submit(() -> tx.execute(transaction -> {
                    started.countDown();
                    return matches.applyFeedObservation(observation);
                })));
                assertDoesNotThrow(() -> assertTrue(started.await(5, TimeUnit.SECONDS)));
                assertThrows(TimeoutException.class, () -> blocked.get().get(150, TimeUnit.MILLISECONDS));
                sql.update("UPDATE fixtures SET stage_key='upper',stage_name='Upper' WHERE fixture_id=21");
            });
            assertEquals(MatchService.Publication.STALE, blocked.get().get(5, TimeUnit.SECONDS));
        }
        assertEquals(0,sql.queryForObject("SELECT COUNT(*) FROM fixture_preview_sections WHERE fixture_id=21",Integer.class));
        var current = new CollectionTargets.PreviewReservation(KICKOFF,reserved.stage(),new TournamentStage("upper","Upper"));
        var fresh = new FeedObservation(key(21),pair("3115",1,2),request,new FeedObservation.Preview(current,RoundSnapshot.Section.STANDINGS,preview,null));
        assertEquals(MatchService.Publication.APPLIED,tx.execute(s -> matches.applyFeedObservation(fresh)));
        assertEquals(MatchService.Publication.STALE,tx.execute(s -> matches.applyFeedObservation(fresh)));
    }

    @Test void idsFromOddsAndLiveAttachOnlyToOneConfirmedFixture() {
        fixture(31,"3037",1,4); fixture(32,"3037",4,1);
        var req = request(ObservedFixture.Endpoint.PREMATCH_ODDS,"3037");
        var ids = List.of(new Alias(IdKind.MAIN,"shared"),new Alias(IdKind.FALLBACK_3,"third-31"));
        var observation = new FeedObservation.SourceIds(req,pair("3037",1,4),LocalDate.of(2090,1,1),ids);
        for (int replay=0; replay<2; replay++) assertEquals(key(31).fixtureId(),
                tx.execute(s -> matches.recordSourceIds(observation)).orElseThrow());
        fixture(33,"3037",1,4);
        var ambiguous = new FeedObservation.SourceIds(request(ObservedFixture.Endpoint.LIVE,null),pair("3037",1,4),observation.sourceDate(),
                List.of(new Alias(IdKind.MAIN,"shared"),new Alias(IdKind.FALLBACK_3,"ambiguous")));
        assertTrue(tx.execute(s -> matches.recordSourceIds(ambiguous)).isEmpty());
        sql.update("INSERT INTO fixture_source_ids VALUES (33,'MAIN','other-only')");
        var contradictory = new FeedObservation.SourceIds(req,pair("3037",1,4),observation.sourceDate(),
                List.of(new Alias(IdKind.MAIN,"other-only"),new Alias(IdKind.FALLBACK_3,"third-31")));
        assertTrue(tx.execute(s -> matches.recordSourceIds(contradictory)).isEmpty());
        assertEquals(0,sql.queryForObject("SELECT COUNT(*) FROM fixture_source_ids WHERE fixture_id=31 AND source_value='other-only'",Integer.class));
        assertEquals(List.of(31),sql.queryForList("SELECT fixture_id FROM fixture_source_ids WHERE id_kind='FALLBACK_3'",Integer.class));
    }

    private static final Instant GAME = Instant.parse("2030-01-01T20:00:00Z");
    private static final Instant CLOSE = GAME.minusSeconds(300);
    private static final TournamentStage STAGE = new TournamentStage("regular", "Regular");

    void actualMarket(int id) {
        fixture(id, "3037", 1, 2);
        sql.update("UPDATE fixtures SET starts_at_utc=? WHERE fixture_id=?", utc(GAME), id);
        sql.update("UPDATE fixture_markets SET closes_at_utc=? WHERE fixture_id=?", utc(CLOSE), id);
    }

    private static LocalDateTime utc(Instant t) { return LocalDateTime.ofInstant(t, ZoneOffset.UTC); }

    FeedObservation preview(int id, Instant started, RoundSnapshot.Display display) {
        var req = new ObservedFixture.Request(ObservedFixture.Endpoint.LINEUPS, "lineup-" + started.getEpochSecond(),
                null, null, started, started.plusSeconds(1), null);
        var section = new RoundSnapshot.Preview(display, display == RoundSnapshot.Display.UNAVAILABLE ? null : "{\"v\":" + started.getEpochSecond() + "}",
                started, req.checkedAt(), started.minusSeconds(10));
        var reservation = new CollectionTargets.PreviewReservation(GAME, CollectionTargets.PreviewStage.PREVIEW_30M, STAGE);
        return new FeedObservation(key(id), pair("3037", 1, 2), req,
                new FeedObservation.Preview(reservation, RoundSnapshot.Section.LINEUPS, section, null));
    }

    FeedObservation price(int id, Instant started, MarketPrices.Availability status, Instant quoted, String home) {
        var req = new ObservedFixture.Request(ObservedFixture.Endpoint.PREMATCH_ODDS, "price-" + started.getEpochSecond(),
                "3037", null, started, started.plusSeconds(1), null);
        var set = status != MarketPrices.Availability.OPEN ? null : new FeedObservation.PriceSet("1834", "1849", "bet365",
                new BigDecimal(home), new BigDecimal("3.4"), new BigDecimal("2"), quoted);
        var reservation = new CollectionTargets.PreviewReservation(GAME, CollectionTargets.PreviewStage.PREVIEW_30M, STAGE);
        return new FeedObservation(key(id), pair("3037", 1, 2), req, new FeedObservation.Prices(reservation, status, set));
    }

    List<MatchService.Publication> publishAt(Instant clock, FeedObservation... observations) {
        return tx.execute(status -> {
            sql.execute("SET SESSION timestamp=" + clock.getEpochSecond());
            try {
                assertEquals(clock, matches.readWriterTime());
                return java.util.Arrays.stream(observations).map(matches::applyFeedObservation).toList();
            } finally {
                sql.execute("SET SESSION timestamp=0");
            }
        });
    }

    Map<String, Object> publicValues(int id) {
        return sql.queryForMap("""
                SELECT m.availability,m.home_odds,m.draw_odds,m.away_odds,m.quoted_at_utc,m.odds_obs_utc,m.quote_checked_at_utc,
                       m.published_at_utc,p.display_state,p.request_at_utc,p.checked_at_utc,CAST(p.payload AS CHAR) AS payload
                FROM fixture_markets m LEFT JOIN fixture_preview_sections p ON p.fixture_id=m.fixture_id AND p.section_kind='LINEUPS'
                WHERE m.fixture_id=?
                """, id);
    }

    @Test void realRowLockThenWriterClockOneSecondBeforeAtAndAfterCutoff() throws Exception {
        var applied = MatchService.Publication.APPLIED;
        var stale = MatchService.Publication.STALE;
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int offset = -1; offset <= 1; offset++) {
                int id = 71 + offset;
                actualMarket(id);
                Instant firstGet = CLOSE.minusSeconds(180), lastGet = CLOSE.minusSeconds(61);
                assertEquals(List.of(applied, applied), publishAt(CLOSE.minusSeconds(120),
                        preview(id, firstGet, RoundSnapshot.Display.PROJECTED),
                        price(id, firstGet, MarketPrices.Availability.OPEN, firstGet, "1.5")));
                var before = publicValues(id);
                Instant writerTime = CLOSE.plusSeconds(offset);
                var waiting = new CountDownLatch(1);
                var result = new AtomicReference<Future<List<MatchService.Publication>>>();
                tx.executeWithoutResult(holder -> {
                    sql.queryForObject("SELECT fixture_id FROM fixtures WHERE fixture_id=? FOR UPDATE", Integer.class, id);
                    result.set(tasks.submit(() -> tx.execute(status -> {
                        // 이 연결의 writer 시각을 경계에 고정한 후 실제 다른 연결의 경기 잠금을 기다린다.
                        waiting.countDown();
                        return publishAt(writerTime, preview(id, lastGet, RoundSnapshot.Display.CONFIRMED),
                                price(id, lastGet, MarketPrices.Availability.OPEN, lastGet, "2.123456"));
                    })));
                    assertDoesNotThrow(() -> assertTrue(waiting.await(5, TimeUnit.SECONDS)));
                    assertThrows(TimeoutException.class, () -> result.get().get(150, TimeUnit.MILLISECONDS));
                });
                assertEquals(offset < 0 ? List.of(applied, applied) : List.of(stale, stale), result.get().get(5, TimeUnit.SECONDS));
                var after = publicValues(id);
                if (offset < 0) {
                    assertEquals(new BigDecimal("2.123456"), after.get("home_odds"));
                    assertEquals("CONFIRMED", after.get("display_state"));
                    assertEquals(utc(lastGet.plusSeconds(1)), after.get("checked_at_utc"));
                    assertEquals(utc(writerTime), after.get("published_at_utc"));
                } else {
                    assertEquals(before, after);
                }
            }
        }
    }

    @Test void stopPreservesAllQuoteFieldsAndResumeRequiresANewerCompleteSet() {
        int id = 74;
        actualMarket(id);
        var start = CLOSE.minusSeconds(200);
        var beforeClose = CLOSE.minusSeconds(1);
        var open = MarketPrices.Availability.OPEN;
        var applied = MatchService.Publication.APPLIED;
        var stale = MatchService.Publication.STALE;
        assertEquals(List.of(applied), publishAt(beforeClose, price(id, start, open, start, "2.123456")));
        var first = publicValues(id);
        assertEquals(List.of(applied), publishAt(beforeClose,
                price(id, start.plusSeconds(5), MarketPrices.Availability.SUSPENDED, null, "0")));
        var stopped = publicValues(id);
        assertEquals("SUSPENDED", stopped.get("availability"));
        for (String column : List.of("home_odds", "away_odds", "draw_odds", "published_at_utc", "quote_checked_at_utc", "quoted_at_utc"))
            assertEquals(first.get(column), stopped.get(column));
        assertEquals(List.of(stale, stale, stale), publishAt(beforeClose,
                price(id, start.plusSeconds(4), open, start, "2"),
                price(id, start.plusSeconds(6), open, start.minusSeconds(1), "2"),
                price(id, start.plusSeconds(7), open, start, "2.1234567")));
        assertEquals(stopped, publicValues(id));
        assertEquals(List.of(applied), publishAt(beforeClose, price(id, start.plusSeconds(8), open, start.plusSeconds(1), "2.2")));
        assertEquals("OPEN", publicValues(id).get("availability"));
    }

    @Test void unavailableConfirmedAndCorrectedSchedulePreserveExistingPublication() {
        int id = 75;
        actualMarket(id);
        var first = CLOSE.minusSeconds(90);
        var applied = MatchService.Publication.APPLIED;
        var stale = MatchService.Publication.STALE;
        assertEquals(List.of(applied, applied), publishAt(CLOSE.minusSeconds(1),
                preview(id, first, RoundSnapshot.Display.UNAVAILABLE), preview(id, first.plusSeconds(3), RoundSnapshot.Display.PROJECTED)));
        var projected = publicValues(id);
        assertEquals(List.of(stale), publishAt(CLOSE.minusSeconds(1), preview(id, first.plusSeconds(5), RoundSnapshot.Display.UNAVAILABLE)));
        assertEquals(projected, publicValues(id));
        assertEquals(List.of(applied), publishAt(CLOSE.minusSeconds(1), preview(id, first.plusSeconds(7), RoundSnapshot.Display.CONFIRMED)));
        var confirmed = publicValues(id);
        assertEquals(List.of(stale, stale), publishAt(CLOSE.minusSeconds(1),
                preview(id, first.plusSeconds(10), RoundSnapshot.Display.PROJECTED), preview(id, first.plusSeconds(11), RoundSnapshot.Display.CONFIRMED)));
        assertEquals(confirmed, publicValues(id));
        sql.update("UPDATE fixtures SET schedule_obs_utc=? WHERE fixture_id=?", utc(first.plusSeconds(30)), id);
        assertEquals(List.of(stale), publishAt(CLOSE.minusSeconds(1), price(id, first.plusSeconds(20), MarketPrices.Availability.OPEN, first, "3")));
    }

    @Test void oldReservationCannotPublishAfterOneDayPostponementOrReplacementRound() {
        for (int id : List.of(76, 77)) {
            actualMarket(id);
            var changed = GAME.plusSeconds(id == 76 ? 86400 : 86401);
            sql.update("UPDATE fixtures SET starts_at_utc=?,source_date=? WHERE fixture_id=?", utc(changed), utc(changed).toLocalDate(), id);
            if (id == 77) {
                sql.update("INSERT INTO prediction_rounds(fixture_id,round_no,created_at_utc) VALUES (?,2,?)", id, utc(CLOSE.minusSeconds(120)));
                sql.update("UPDATE fixture_markets SET round_no=2 WHERE fixture_id=?", id);
            }
            sql.update("UPDATE fixture_markets SET closes_at_utc=? WHERE fixture_id=?", utc(changed.minusSeconds(300)), id);
            var before = publicValues(id);
            var get = CLOSE.minusSeconds(60);
            assertEquals(List.of(MatchService.Publication.STALE, MatchService.Publication.STALE), publishAt(CLOSE.minusSeconds(1),
                    preview(id, get, RoundSnapshot.Display.CONFIRMED), price(id, get, MarketPrices.Availability.OPEN, get, "2")));
            assertEquals(before, publicValues(id));
        }
    }

    private static String step(int id) { return sql.queryForObject("SELECT detail_step FROM fixture_tracking WHERE fixture_id=?",String.class,id); }
    private static RoundKey key(int id) { return new RoundKey(new FixtureId(BigInteger.valueOf(id)),1); }
    private static ObservedFixture.Identity pair(String league,int home,int away) {
        return new ObservedFixture.Identity(league,"2026","team"+home,"team"+away);
    }
    private static ObservedFixture.Request request(ObservedFixture.Endpoint endpoint,String league) {
        return new ObservedFixture.Request(endpoint,"original-get",league,null,HOUR.plusSeconds(1),HOUR.plusSeconds(2),null);
    }
}
