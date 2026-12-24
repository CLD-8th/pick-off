package io.pickoff.app.match;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import io.pickoff.app.common.cache.CacheEpochProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.web.ApiExceptionHandler;
import io.pickoff.app.match.controller.LeagueController;
import io.pickoff.app.match.controller.MatchController;
import io.pickoff.app.match.dto.FixtureListQuery;
import io.pickoff.app.match.repository.MatchCacheRepository;
import io.pickoff.app.match.repository.MatchRepository;
import io.pickoff.app.match.repository.RoundRepository;
import io.pickoff.app.match.service.MatchGate;
import io.pickoff.app.match.service.MatchService;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@Tag("mysql")
@Testcontainers
class PublicFixtureIntegrationTest {
    @Container static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");
    @Container static final GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8.1").withExposedPorts(6379);
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String PREFIX = "public:fixture-test:";
    private static final CacheEpochProperties EPOCHS = new CacheEpochProperties("fixture-test", "auth-test");
    private static final FixtureId FIRST = new FixtureId(BigInteger.ONE);
    private static LettuceConnectionFactory connections;
    private static StringRedisTemplate redis;
    private static JdbcTemplate db;
    private static JdbcClient jdbc;
    private static TransactionTemplate transactions;
    private static RoundRepository rounds;
    private static MatchCacheRepository cache;
    private static BigInteger epl;
    private static BigInteger laliga;
    private LocalDate day;
    private Instant opensDay;

    @BeforeAll
    static void connect() {
        var ds = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
        Flyway.configure().dataSource(ds).load().migrate();
        db = new JdbcTemplate(ds);
        jdbc = JdbcClient.create(ds);
        rounds = new RoundRepository(jdbc);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(ds));
        epl = jdbc.sql("SELECT league_id FROM leagues WHERE src_league_id='3037'").query(BigInteger.class).single();
        laliga = jdbc.sql("SELECT league_id FROM leagues WHERE src_league_id='3232'").query(BigInteger.class).single();
        db.update("""
                INSERT INTO teams(team_id,sport_code,src_team_id,name,observed_at_utc)
                VALUES(101,'soccer','101','Home',UTC_TIMESTAMP(6)),(102,'soccer','102','Away',UTC_TIMESTAMP(6))
                """);
        connections = new LettuceConnectionFactory(valkey.getHost(), valkey.getMappedPort(6379));
        connections.afterPropertiesSet();
        redis = new StringRedisTemplate(connections);
        cache = new MatchCacheRepository(redis, EPOCHS, new SimpleMeterRegistry());
    }

    @AfterAll
    static void disconnect() {
        if (connections != null) connections.destroy();
    }

    @BeforeEach
    void reset() {
        for (var table : List.of("fixture_results", "fixture_source_ids", "fixture_preview_sections",
                "fixture_tracking", "fixture_markets", "prediction_rounds", "fixtures")) db.update("DELETE FROM " + table);
        db.update("DELETE FROM leagues WHERE origin='MANUAL'");
        db.update("UPDATE leagues SET enabled=TRUE");
        redis.delete(redis.keys(PREFIX + "*"));
        day = LocalDate.now(KST);
        opensDay = day.atStartOfDay(KST).toInstant();
    }

    @Test
    void activeLeaguesIncludeManualAndKeepTheOriginalTtlIncludingEmpty() throws Exception {
        db.update("UPDATE leagues SET enabled=FALSE WHERE league_id<>?", epl);
        db.update("""
                INSERT INTO leagues(league_id,sport_code,name,selection_rule,result_basis,origin)
                VALUES(20,'soccer','Manual League','THREE_WAY','REGULATION','MANUAL')
                """);
        var web = mvc(service(new MatchRepository(jdbc), cache));
        web.perform(get("/api/v1/leagues")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2)).andExpect(jsonPath("$.items[1].leagueId").value("20"));
        assertTtl("leagues:active", 60);
        redis.expire(PREFIX + "leagues:active", Duration.ofSeconds(9));
        web.perform(get("/api/v1/leagues")).andExpect(status().isOk());
        assertTtl("leagues:active", 9);

        transactions.executeWithoutResult(status -> {
            db.update("UPDATE leagues SET enabled=FALSE");
            cache.evictAfterCommit(Set.of(new MatchCacheRepository.ActiveLeagues()));
            assertTrue(redis.hasKey(PREFIX + "leagues:active"));
        });
        web.perform(get("/api/v1/leagues")).andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
        assertTtl("leagues:active", 60);
    }

    @Test
    void kstHalfOpenCalendarMergesNumericIdsAndKeepsTheWholeDayForLaterPages() throws Exception {
        db.update("UPDATE leagues SET enabled=FALSE WHERE league_id NOT IN (?,?)", epl, laliga);
        fixture(1, epl, opensDay.minusNanos(1000));
        fixture(2, epl, opensDay);
        fixture(10, epl, opensDay);
        fixture(14, epl, opensDay.plusSeconds(86400).minusNanos(1000));
        fixture(15, epl, opensDay.plusSeconds(86400));
        var service = service(new MatchRepository(jdbc), cache);
        var eplKey = new MatchCacheRepository.Calendar(epl, day);
        var emptyKey = new MatchCacheRepository.Calendar(laliga, day);
        cache.store(emptyKey, List.of());
        redis.opsForValue().set(PREFIX + "calendar:" + epl + ":" + day, "invalid", Duration.ofMinutes(1));
        var page1 = service.listFixtures(new FixtureListQuery(day, null, null, 1));
        assertEquals(List.of("2"), page1.items().stream().map(row -> row.fixtureId()).toList());
        var page2 = service.listFixtures(new FixtureListQuery(day, null, page1.nextCursor(), 1));
        assertEquals(List.of("10"), page2.items().stream().map(row -> row.fixtureId()).toList());
        var page3 = service.listFixtures(new FixtureListQuery(day, null, page2.nextCursor(), 1));
        assertEquals(List.of("14"), page3.items().stream().map(row -> row.fixtureId()).toList());
        assertNull(page3.nextCursor());
        assertEquals(3, cache.findAll(Set.of(eplKey)).get(eplKey).size());
        assertTtl("calendar:" + epl + ":" + day, 60);
        assertTtl("calendar:" + laliga + ":" + day, 15);

        var emptyQuery = new FixtureListQuery(day, laliga, null, 1);
        var empty = service.listFixtures(emptyQuery);
        assertTrue(empty.items().isEmpty());
        assertNull(empty.nextCursor());

        var unavailable = mock(StringRedisTemplate.class);
        when(unavailable.opsForValue()).thenThrow(new RedisConnectionFailureException("Valkey test failure"));
        var writerOnly = service(new MatchRepository(jdbc),
                new MatchCacheRepository(unavailable, EPOCHS, new SimpleMeterRegistry()));
        assertEquals(page1, writerOnly.listFixtures(new FixtureListQuery(day, null, null, 1)));
        assertEquals(page2, writerOnly.listFixtures(new FixtureListQuery(day, null, page1.nextCursor(), 1)));
        assertEquals(page3, writerOnly.listFixtures(new FixtureListQuery(day, null, page2.nextCursor(), 1)));
        assertEquals(empty, writerOnly.listFixtures(emptyQuery));

        var web = mvc(service);
        web.perform(get("/api/v1/fixtures").param("date", day.plusDays(1).toString()).param("cursor", page1.nextCursor()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        web.perform(get("/api/v1/fixtures").param("date", day.toString()).param("leagueId", "700"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("LEAGUE_NOT_FOUND"));
        web.perform(get("/api/v1/fixtures").param("date", day.toString()).param("limit", "101"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void dateRangesPageAcrossKstMidnightsAndExcludeOtherLeagues() throws Exception {
        var nextDay = opensDay.plusSeconds(86400);
        var end = nextDay.plusSeconds(86400);
        fixture(1, epl, opensDay.minusNanos(1000));
        fixture(2, epl, opensDay);
        fixture(9, laliga, nextDay);
        fixture(10, epl, nextDay);
        fixture(14, epl, end.minusNanos(1000));
        fixture(15, epl, end);
        var matches = service(new MatchRepository(jdbc), cache);
        var through = day.plusDays(1);
        var league = epl.toString();
        var first = matches.listFixtures(new FixtureListQuery(day, through, epl, null, 2));
        assertEquals(List.of("2", "10"), first.items().stream().map(row -> row.fixtureId()).toList());
        assertNotNull(first.nextCursor());
        var web = mvc(matches);
        web.perform(get("/api/v1/fixtures").param("fromDate", day.toString()).param("toDate", through.toString())
                .param("leagueId", league).param("cursor", first.nextCursor()).param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].fixtureId").value("14"))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());
        web.perform(get("/api/v1/fixtures").param("fromDate", day.toString()).param("toDate", through.plusDays(1).toString())
                .param("leagueId", league).param("cursor", first.nextCursor()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        web.perform(get("/api/v1/fixtures").param("date", through.toString()).param("leagueId", league))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(2));
    }

    @Test
    void dateRangeRequiresBothBoundsAndAllowsAtMostThirtyOneDates() throws Exception {
        var web = mvc(service(new MatchRepository(jdbc), cache));
        var from = day.toString();
        var to = day.plusDays(30).toString();
        web.perform(get("/api/v1/fixtures").param("fromDate", from).param("toDate", to))
                .andExpect(status().isOk());
        web.perform(get("/api/v1/fixtures").param("fromDate", from).param("toDate", day.plusDays(31).toString()))
                .andExpect(status().isBadRequest());
        web.perform(get("/api/v1/fixtures").param("fromDate", to).param("toDate", from))
                .andExpect(status().isBadRequest());
        web.perform(get("/api/v1/fixtures").param("fromDate", from))
                .andExpect(status().isBadRequest());
        web.perform(get("/api/v1/fixtures").param("date", from).param("fromDate", from).param("toDate", to))
                .andExpect(status().isBadRequest());
        web.perform(get("/api/v1/fixtures")).andExpect(status().isBadRequest());
    }

    @Test
    void listUsesTheCurrentAdmissionAndScoreEvenWhenTheCalendarIsCached() throws Exception {
        Instant kickoff = Instant.now().plusSeconds(1800);
        LocalDate matchDate = kickoff.atZone(KST).toLocalDate();
        fixture(1, epl, kickoff);
        fixture(2, epl, kickoff.plusSeconds(60));
        db.update("""
                UPDATE fixture_markets SET availability='OPEN',home_odds=2.500001,draw_odds=3.100000,away_odds=4.000000,
                    odds_source='STATPAL',bookmaker_key='1849',bookmaker_name='bet365',
                    quote_checked_at_utc=UTC_TIMESTAMP(6),published_at_utc=UTC_TIMESTAMP(6),
                    odds_obs_utc=UTC_TIMESTAMP(6) WHERE fixture_id=1
                """);
        var web = mvc(service(new MatchRepository(jdbc), cache));
        var request = get("/api/v1/fixtures").param("date", matchDate.toString()).param("leagueId", epl.toString());
        web.perform(request).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].marketState").value("OPEN"))
                .andExpect(jsonPath("$.items[0].acceptingPredictions").value(true))
                .andExpect(jsonPath("$.items[0].closesAt").isNotEmpty())
                .andExpect(jsonPath("$.items[0].score").doesNotExist())
                .andExpect(jsonPath("$.items[1].marketState").value("WAITING"))
                .andExpect(jsonPath("$.items[1].acceptingPredictions").value(false));

        db.update("UPDATE fixture_markets SET closes_at_utc=UTC_TIMESTAMP(6) WHERE fixture_id=1");
        web.perform(request).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].marketState").value("CLOSED"))
                .andExpect(jsonPath("$.items[0].acceptingPredictions").value(false));

        db.update("UPDATE fixtures SET phase='LIVE' WHERE fixture_id=1");
        db.update("UPDATE fixture_tracking SET live_home=1,live_away=0 WHERE fixture_id=1");
        web.perform(request).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].phase").value("LIVE"))
                .andExpect(jsonPath("$.items[0].score.homeGoals").value(1))
                .andExpect(jsonPath("$.items[0].score.awayGoals").value(0));

        db.update("UPDATE fixtures SET phase='FINISHED' WHERE fixture_id=1");
        db.update("""
                INSERT INTO fixture_results(fixture_id,decision,reason,winner,score_home,score_away,decided_at_utc,evidence)
                VALUES(1,'FINAL','NORMAL','DRAW',0,0,UTC_TIMESTAMP(6),JSON_OBJECT())
                """);
        var unavailable = mock(StringRedisTemplate.class);
        when(unavailable.opsForValue()).thenThrow(new RedisConnectionFailureException("Valkey test failure"));
        var writerOnly = mvc(service(new MatchRepository(jdbc),
                new MatchCacheRepository(unavailable, EPOCHS, new SimpleMeterRegistry())));
        writerOnly.perform(request).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].phase").value("FINISHED"))
                .andExpect(jsonPath("$.items[0].score.homeGoals").value(0))
                .andExpect(jsonPath("$.items[0].score.awayGoals").value(0));
    }

    @Test
    void detailUsesWriterEvidenceAndSeparatesSealedPricesLiveScoreAndFinalZeroZero() throws Exception {
        fixture(1, epl, null);
        var service = service(new MatchRepository(jdbc), cache);
        var web = mvc(service);
        web.perform(get("/api/v1/fixtures/1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.market.state").value("WAITING"))
                .andExpect(jsonPath("$.preview.standings.state").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.preview.standings.checkedAt").doesNotExist())
                .andExpect(jsonPath("$.result").doesNotExist());
        web.perform(get("/api/v1/fixtures/18446744073709551616")).andExpect(status().isBadRequest());
        web.perform(get("/api/v1/fixtures/18446744073709551615")).andExpect(status().isNotFound());

        var now = Instant.now().minusSeconds(30);
        db.update("""
                UPDATE fixture_markets SET availability='OPEN',home_odds=2.500001,draw_odds=3.100000,away_odds=4.000000,
                    odds_source='STATPAL',bookmaker_key='1849',bookmaker_name='bet365',
                    quote_checked_at_utc=?,published_at_utc=?,odds_obs_utc=? WHERE fixture_id=1
                """, utc(now), utc(now), utc(now));
        db.update("""
                INSERT INTO fixture_preview_sections(fixture_id,section_kind,display_state,request_at_utc,checked_at_utc)
                VALUES(1,'LINEUPS','UNAVAILABLE',?,?)
                """, utc(now), utc(now));
        db.update("UPDATE fixture_tracking SET live_home=1,live_away=0,feed_at_utc=?,seen_at_utc=? WHERE fixture_id=1",
                utc(now), utc(now));
        var round = new RoundKey(FIRST, 1);
        transactions.executeWithoutResult(status -> assertEquals(MatchService.CloseOutcome.SEALED,
                service.closeMarket(round, new MatchService.CloseTrigger.RetireRound(RoundState.Reason.RESULT_TIMEOUT))));
        db.update("UPDATE fixtures SET phase='FINISHED' WHERE fixture_id=1");
        db.update("""
                INSERT INTO fixture_results(fixture_id,decision,reason,winner,score_home,score_away,decided_at_utc,evidence)
                VALUES(1,'FINAL','NORMAL','DRAW',0,0,UTC_TIMESTAMP(6),JSON_OBJECT())
                """);
        web.perform(get("/api/v1/fixtures/1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.market.state").value("CLOSED"))
                .andExpect(jsonPath("$.market.odds.HOME").value("2.500001"))
                .andExpect(jsonPath("$.preview.lineups.checkedAt").exists())
                .andExpect(jsonPath("$.score.homeGoals").value(1))
                .andExpect(jsonPath("$.result.scoreHome").value(0)).andExpect(jsonPath("$.result.scoreAway").value(0));
        var sealed = new MatchCacheRepository.ClosedPreview(round);
        assertEquals(round, cache.findAll(Set.of(sealed)).get(sealed).round());
        var result = new MatchCacheRepository.Result(FIRST);
        assertInstanceOf(FixtureResult.Final.class, cache.findAll(Set.of(result)).get(result));
        assertTtl("score:1", 15);
        assertTtl("closed-preview:1:1", 21600);
    }

    @Test
    void rescheduleDeletesBothCalendarKeysAfterCommitAndSurvivesADeleteFailure() {
        var before = opensDay.plusSeconds(23 * 3600);
        var after = opensDay.plusSeconds(25 * 3600);
        fixture(1, epl, before);
        var oldDay = MatchCacheRepository.Calendar.of(epl, before);
        var newDay = MatchCacheRepository.Calendar.of(epl, after);
        cache.store(oldDay, List.of());
        cache.store(newDay, List.of());
        var now = opensDay.plusSeconds(5);
        var service = serviceAt(now, cache);
        var observation = reschedule(after, now.minusSeconds(1));
        transactions.executeWithoutResult(status -> {
            service.applySchedule(observation);
            assertEquals(2, cache.findAll(Set.of(oldDay, newDay)).size());
            status.setRollbackOnly();
        });
        assertEquals(2, cache.findAll(Set.of(oldDay, newDay)).size());
        transactions.executeWithoutResult(status -> {
            assertInstanceOf(MatchService.ScheduleOutcome.Adjusted.class, service.applySchedule(observation));
            assertEquals(2, cache.findAll(Set.of(oldDay, newDay)).size());
        });
        assertTrue(cache.findAll(Set.of(oldDay, newDay)).isEmpty());

        var unavailable = mock(StringRedisTemplate.class);
        when(unavailable.delete(anyCollection())).thenThrow(new RedisConnectionFailureException("Valkey test failure"));
        var brokenCache = new MatchCacheRepository(unavailable, EPOCHS, new SimpleMeterRegistry());
        var later = after.plusSeconds(60);
        transactions.executeWithoutResult(status ->
                serviceAt(now.plusSeconds(10), brokenCache).applySchedule(reschedule(later, now.plusSeconds(3))));
        assertEquals(utc(later), jdbc.sql("SELECT starts_at_utc FROM fixtures WHERE fixture_id=1").query(LocalDateTime.class).single());
    }

    @Test
    void measuresUsableCacheValuesAndOnlyCacheDrivenWriterQueries() {
        fixture(1, epl, opensDay.plusSeconds(60));
        var meters = new SimpleMeterRegistry();
        var counted = new MatchCacheRepository(redis, EPOCHS, meters);
        var matches = service(new MatchRepository(jdbc), counted);
        var hits = meters.get("pickoff.fixture.cache.hits").counter();
        var fallbacks = meters.get("pickoff.fixture.db.fallbacks").counter();
        var query = new FixtureListQuery(day, epl, null, 1);
        assertEquals(1, matches.listFixtures(query).items().size());
        assertEquals(0.0, hits.count());
        assertEquals(3.0, fallbacks.count()); // Active leagues, calendar and team names.

        assertEquals(1, matches.listFixtures(query).items().size());
        assertEquals(4.0, hits.count());
        assertEquals(3.0, fallbacks.count());
        matches.listFixtures(new FixtureListQuery(day.plusDays(31), epl, null, 1));
        assertEquals(5.0, hits.count());
        assertEquals(3.0, fallbacks.count()); // An out-of-window calendar bypasses the cache.
    }

    @Test
    void severalMissingLeagueCalendarsShareAWriterReadAndKeepSeparatePagesAndTtls() {
        fixture(2, epl, opensDay.plusSeconds(60));
        fixture(10, laliga, opensDay.plusSeconds(60));
        var meters = new SimpleMeterRegistry();
        var matches = service(new MatchRepository(jdbc), new MatchCacheRepository(redis, EPOCHS, meters));
        matches.listFixtures(new FixtureListQuery(day, epl, null, 1));
        var existingKey = "calendar:" + epl + ":" + day;
        redis.expire(PREFIX + existingKey, Duration.ofSeconds(9));
        var fallbacks = meters.get("pickoff.fixture.db.fallbacks").counter();
        double before = fallbacks.count();

        var first = matches.listFixtures(new FixtureListQuery(day, null, null, 1));
        var second = matches.listFixtures(new FixtureListQuery(day, null, first.nextCursor(), 1));

        assertEquals(List.of("2"), first.items().stream().map(row -> row.fixtureId()).toList());
        assertNotNull(first.nextCursor());
        assertEquals(List.of("10"), second.items().stream().map(row -> row.fixtureId()).toList());
        assertNull(second.nextCursor());
        assertEquals(1.0, fallbacks.count() - before);
        assertTtl(existingKey, 9);
        assertTtl("calendar:" + laliga + ":" + day, 60);
        var emptyLeague = jdbc.sql("SELECT league_id FROM leagues WHERE src_league_id='3062'")
                .query(BigInteger.class).single();
        assertTtl("calendar:" + emptyLeague + ":" + day, 15);
    }

    @Test
    void invalidAndUnavailableCacheFallsBackAndTwoUnavailableStoresReturn503() throws Exception {
        fixture(1, epl, opensDay.plusSeconds(60));
        redis.opsForValue().set(PREFIX + "leagues:active", "{\"items\":[{\"leagueId\":\"0\",\"name\":\"bad\"}]}",
                Duration.ofMinutes(1));
        var leagues = service(new MatchRepository(jdbc), cache).listLeagues().items();
        assertEquals(9, leagues.size());
        assertTrue(leagues.stream().anyMatch(league -> league.sportCode().equals("hockey") && league.name().equals("NHL")));

        var unavailable = mock(StringRedisTemplate.class);
        when(unavailable.opsForValue()).thenThrow(new RedisConnectionFailureException("Valkey test failure"));
        var brokenCache = new MatchCacheRepository(unavailable, EPOCHS, new SimpleMeterRegistry());
        assertEquals("1", service(new MatchRepository(jdbc), brokenCache)
                .listFixtures(new FixtureListQuery(day, epl, null, 1)).items().getFirst().fixtureId());
        var brokenDb = new MatchRepository(jdbc) {
            @Override
            public List<io.pickoff.app.match.dto.LeagueList.League> findEnabledLeagues() {
                throw new DataAccessResourceFailureException("writer test failure");
            }
        };
        mvc(service(brokenDb, brokenCache)).perform(get("/api/v1/leagues"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("DB_UNAVAILABLE"))
                .andExpect(header().string("Retry-After", "1"));
    }

    private void fixture(long id, BigInteger league, Instant kickoff) {
        db.update("""
                INSERT INTO fixtures(fixture_id,league_id,sport_code,season_key,home_team_id,away_team_id,
                    source_date,starts_at_utc,phase,schedule_obs_utc)
                VALUES(?,?,'soccer','2026',101,102,?,?,'SCHEDULED',?)
                """, id, league, kickoff == null ? null : LocalDate.ofInstant(kickoff, ZoneOffset.UTC), utc(kickoff),
                utc(opensDay.minusSeconds(86400)));
        db.update("""
                INSERT INTO prediction_rounds(fixture_id,round_no,base_starts_at_utc,opens_at_utc,created_at_utc)
                VALUES(?,1,?,?,?)
                """, id, utc(kickoff), kickoff == null ? null : utc(kickoff.minusSeconds(86400)), utc(opensDay.minusSeconds(86400)));
        db.update("""
                INSERT INTO fixture_markets(fixture_id,selection_rule,result_basis,market_key,closes_at_utc)
                VALUES(?,'THREE_WAY','REGULATION','1834',?)
                """, id, kickoff == null ? null : utc(kickoff.minusSeconds(300)));
        db.update("INSERT INTO fixture_tracking(fixture_id) VALUES(?)", id);
        db.update("INSERT INTO fixture_source_ids VALUES(?,'MAIN',?)", id, Long.toString(id));
    }

    private static LocalDateTime utc(Instant value) {
        return value == null ? null : LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    private static ScheduleObservation reschedule(Instant kickoff, Instant started) {
        var request = new ObservedFixture.Request(ObservedFixture.Endpoint.SCHEDULE, started.toString(), "3037",
                null, started, started, null);
        var identity = new ObservedFixture.Identity("3037", "2026", "101", "102");
        return new ScheduleObservation(new RoundKey(FIRST, 1), new ObservedFixture(request, identity, "1",
                LocalDate.ofInstant(kickoff, ZoneOffset.UTC), ObservedFixture.Phase.SCHEDULED, "NS"), kickoff);
    }

    private static MatchService serviceAt(Instant now, MatchCacheRepository caching) {
        return service(new MatchRepository(jdbc) {
            @Override
            public Instant readWriterTime() {
                return now;
            }
        }, caching);
    }

    private static MatchService service(MatchRepository writer, MatchCacheRepository caching) {
        return new MatchService(writer, caching, rounds, null, new MatchGate(writer, rounds), null, event -> {});
    }

    private static MockMvc mvc(MatchService service) {
        return MockMvcBuilders.standaloneSetup(new LeagueController(service), new MatchController(service))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    private static void assertTtl(String tail, int seconds) {
        var ttl = redis.getExpire(PREFIX + tail, TimeUnit.SECONDS);
        assertTrue(ttl != null && ttl > 0 && ttl <= seconds, tail + " TTL=" + ttl);
    }
}
