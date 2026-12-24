package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.*;

import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.id.PredictionId;
import io.pickoff.app.common.time.CollectionSlot;
import io.pickoff.app.feed.*;
import io.pickoff.app.feed.service.FeedService;
import io.pickoff.app.identity.repository.SessionRepository;
import io.pickoff.app.match.MarketPrices.Side;
import io.pickoff.app.match.MarketState;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.service.MatchService;
import io.pickoff.app.prediction.PredictionStatus;
import io.pickoff.app.prediction.SettlementCandidate;
import io.pickoff.app.prediction.dto.PlaceCommand;
import io.pickoff.app.prediction.service.PredictionService;
import io.pickoff.app.prediction.service.SettlementService;
import java.math.BigInteger;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

/** Runs against the disposable application writer, shared cache, admission and settlement services. */
final class LeaguePredictionScenario {
    record Ending(String status, int home, int away) {
        Side winner() { return home == away ? Side.DRAW : home > away ? Side.HOME : Side.AWAY; }
    }

    record Game(String league, String stage, String external, FixtureId id, Instant start, Ending ending) {
        Side fanSide() { return ending.winner() == Side.AWAY ? Side.AWAY : Side.HOME; }
        int fanPayout() {
            return switch (ending.winner()) {
                case DRAW -> 100;
                case HOME -> 180;
                case AWAY -> 255;
            };
        }
    }
    final JdbcTemplate db;
    final FeedService feed;
    final MatchService matches;
    final PredictionService picks;
    final SettlementService settlements;
    final MemberId fan;
    final MemberId opponent;
    final String sid = UUID.randomUUID().toString().replace("-", "") + "12345678901";
    final List<Game> games = new ArrayList<>();

    LeaguePredictionScenario(ApplicationContext app, JdbcTemplate db) {
        this.db = db;
        feed = app.getBean(FeedService.class);
        matches = app.getBean(MatchService.class);
        picks = app.getBean(PredictionService.class);
        settlements = app.getBean(SettlementService.class);
        fan = member();
        opponent = member();
        assertTrue(app.getBean(SessionRepository.class).createSessionIfAbsent(sid,
                new SessionPrincipal(fan, UUID.randomUUID().toString())));
    }

    private MemberId member() {
        String subject = UUID.randomUUID().toString();
        db.update("INSERT INTO members(oidc_issuer,oidc_subject,created_at_utc) VALUES('isolated-sports',?,UTC_TIMESTAMP(6))", subject);
        var id = db.queryForObject("SELECT member_id FROM members WHERE oidc_subject=?", BigInteger.class, subject);
        db.update("INSERT INTO point_wallets VALUES(?,1000,UTC_TIMESTAMP(6))", id);
        db.update("INSERT INTO point_entries(member_id,entry_kind,delta_points,created_at_utc) VALUES(?,'SIGNUP',1000,UTC_TIMESTAMP(6))", id);
        return new MemberId(id);
    }

    void open() {
        var start = matches.readWriterTime().plusSeconds(3600).truncatedTo(ChronoUnit.MINUTES);
        String sameId = UUID.randomUUID().toString().substring(0, 8);
        games.add(open("nba", "", sameId, start, new Ending("After Over Time", 113, 117)));
        games.add(open("nfl", "1500", sameId, start, new Ending("Final", 20, 20)));
        games.add(open("nfl", "1501", sameId + "1", start.plusSeconds(600), new Ending("Final/OT", 27, 27)));
        games.add(open("nhl", "", sameId, start, new Ending("Finished", 3, 1)));
        games.add(open("nhl", "", sameId + "1", start.plusSeconds(600), new Ending("After Over Time", 2, 3)));
        games.add(open("nhl", "", sameId + "2", start.plusSeconds(1200), new Ending("After Penalties", 1, 2)));
        assertNotEquals(games.getFirst().id(), games.get(1).id());
        assertNotEquals(games.getFirst().id(), games.get(3).id());
    }

    private Game open(String league, String stage, String external, Instant start, Ending ending) {
        var scope = new FeedScope.Schedule(league);
        var clock = matches.readWriterTime();
        var job = new FeedJob(scope, clock.truncatedTo(ChronoUnit.HOURS), List.of());
        var game = LeagueSample.game(league, external, start, "Not Started", "", "");
        var schedule = LeagueSample.response(job,clock,LeagueSample.envelope(scope,game,stage));
        feed.apply(job,schedule);
        feed.apply(job,schedule);
        var id = new FixtureId(db.queryForObject("""
                SELECT f.fixture_id FROM fixtures f JOIN leagues l USING(league_id) JOIN fixture_source_ids s USING(fixture_id)
                WHERE l.src_league_id=? AND s.id_kind='MAIN' AND s.source_value=?
                """, BigInteger.class, league, external));
        var fixture = new Game(league, stage, external, id, start, ending);
        assertEquals(MarketState.WAITING, matches.getFixture(id).market().state());
        var odds = due(new FeedScope.PrematchOdds(league), id);
        LeagueSample.addOdds(game, league);
        var incomplete = game.deepCopy();
        ((tools.jackson.databind.node.ArrayNode) incomplete.path("odds").path("type").path("bookmaker").path("odd")).remove(1);
        var partial = LeagueSample.response(odds,matches.readWriterTime(),LeagueSample.envelope(odds.scope(),incomplete,stage));
        var first = PrematchPrices.read(odds.targets().getFirst(),partial);
        assertNotNull(first);
        matches.applyFeedObservation(first.observation());
        assertEquals(MarketState.WAITING, matches.getFixture(id).market().state());
        assertThrows(ResponseStatusException.class, () -> pick(opponent,fixture,Side.HOME));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM predictions WHERE fixture_id=?", Integer.class, id.value()));
        apply(odds,game,stage);
        var market = matches.getFixture(id).market();
        assertEquals(MarketState.OPEN, market.state());
        assertEquals(Set.of(Side.HOME,Side.AWAY), market.odds().keySet());
        assertEquals(422, assertThrows(ResponseStatusException.class,
                () -> pick(opponent, fixture, Side.DRAW)).getStatusCode().value());
        return fixture;
    }

    private FeedJob due(FeedScope scope, FixtureId id) {
        var discovered = feed.findDue(matches.readWriterTime()).stream()
                .filter(j -> j.scope().equals(scope))
                .flatMap(j -> j.targets().stream().filter(t -> t.round().fixtureId().equals(id))
                        .map(t -> new FeedJob(j.scope(),j.slotUtc(),List.of(t)))).findFirst();
        return discovered.orElseThrow(() -> new AssertionError("Missing " + scope + " for " + id));
    }

    private void apply(FeedJob job, JsonNode game, String stage) {
        var started = matches.readWriterTime();
        feed.apply(job, LeagueSample.response(job, started, LeagueSample.envelope(job.scope(), game, stage)));
    }

    void pick(MemberId member, Game game, Side side) {
        picks.place(member,game.id(),new PlaceCommand(1,side,BigInteger.valueOf(100)));
    }

    void placeFan() {
        for (var game : games) pick(fan, game, game.fanSide());
    }

    void finish() throws Exception {
        for (var game : games) pick(opponent, game, game.fanSide() == Side.HOME ? Side.AWAY : Side.HOME);
        // Move the disposable fixture clock past tip-off without waiting an hour or rewriting any prediction.
        var start = matches.readWriterTime().minusSeconds(60).truncatedTo(ChronoUnit.MINUTES);
        for (var game : games) {
            db.update("UPDATE fixtures SET starts_at_utc=?,source_date=? WHERE fixture_id=?", LocalDateTime.ofInstant(start,ZoneOffset.UTC),
                    LocalDate.ofInstant(start,ZoneOffset.UTC),game.id().value());
            var scope = new FeedScope.Live(game.league());
            var live = due(scope,game.id());
            String liveStatus = game.league().equals("nhl") ? "3rd Period" : "4th Quarter";
            apply(live, LeagueSample.game(game.league(), game.external(), start, liveStatus, "1", "1"), game.stage());
            assertEquals("OPEN", status(game,fan));
            assertNull(matches.getFixture(game.id()).result());
            var last = finalGame(game, start);
            var finalLive = due(scope,game.id());
            var raw = LeagueSample.response(finalLive,matches.readWriterTime(),LeagueSample.envelope(scope,last,game.stage()));
            feed.apply(finalLive,raw);
            feed.apply(finalLive,raw);
            assertTrue(db.queryForObject("SELECT candidate IS NOT NULL FROM prediction_rounds WHERE fixture_id=?",Boolean.class,game.id().value()));
            assertNull(matches.getFixture(game.id()).result());
        }
        Instant deadline = CollectionSlot.after(matches.readWriterTime()).plusMillis(50);
        Thread.sleep(Duration.between(matches.readWriterTime(),deadline));
        for (var game : games) {
            var detail = due(new FeedScope.Detail(game.league(), null, !game.league().equals("nfl")), game.id());
            var last = finalGame(game, start);
            apply(detail,last,game.stage());
            assertEquals(game.ending().winner(), matches.getFixture(game.id()).result().winner());
            for (var member : List.of(fan,opponent)) {
                var key = new RoundKey(game.id(),1);
                var pid = db.queryForObject("SELECT prediction_id FROM predictions WHERE member_id=? AND fixture_id=?",
                        BigInteger.class,member.value(),game.id().value());
                var c = new SettlementCandidate(key,new PredictionId(pid),member);
                try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                    var first = pool.submit(() -> settlements.settleOne(c));
                    var second = pool.submit(() -> settlements.settleOne(c));
                    first.get(8,TimeUnit.SECONDS);
                    second.get(8,TimeUnit.SECONDS);
                }
                var receipt = picks.getReceipt(member,c.predictionId()).receipt();
                boolean tied = game.ending().winner() == Side.DRAW;
                var expected = tied ? PredictionStatus.VOID : member.equals(fan) ? PredictionStatus.WON : PredictionStatus.LOST;
                assertEquals(expected,receipt.status());
                assertEquals(tied ? "100" : member.equals(fan) ? Integer.toString(game.fanPayout()) : "0", receipt.settledPoints());
                assertEquals(expected == PredictionStatus.LOST ? 0 : 1, db.queryForObject(
                        "SELECT COUNT(*) FROM point_entries WHERE prediction_id=? AND entry_kind='RETURN'",Integer.class,pid));
            }
        }
        assertEquals(fanBalance(), balance(fan));
        assertEquals(600, balance(opponent));
    }

    void rejectImpossibleFinalTies() {
        for (String league : List.of("nba", "nfl", "nhl")) {
            var future = matches.readWriterTime().plusSeconds(9000).truncatedTo(ChronoUnit.MINUTES);
            var ending = new Ending(league.equals("nhl") ? "After Penalties" : "Final", 1, 1);
            var game = open(league, "1502", UUID.randomUUID().toString(), future, ending);
            var start = matches.readWriterTime().minusSeconds(60).truncatedTo(ChronoUnit.MINUTES);
            db.update("UPDATE fixtures SET starts_at_utc=?,source_date=? WHERE fixture_id=?", LocalDateTime.ofInstant(start,ZoneOffset.UTC),
                    LocalDate.ofInstant(start,ZoneOffset.UTC),game.id().value());
            var live = due(new FeedScope.Live(league),game.id());
            apply(live, finalGame(game, start), game.stage());
            assertNull(matches.getFixture(game.id()).result());
            assertEquals("MISSING_SCORE",db.queryForObject("SELECT detail_reason FROM fixture_tracking WHERE fixture_id=?",
                    String.class,game.id().value()));
        }
    }

    private int balance(MemberId member) {
        return db.queryForObject("SELECT balance FROM point_wallets WHERE member_id=?",Integer.class, member.value());
    }

    int fanBalance() {
        return 1000 - games.size() * 100 + games.stream().mapToInt(Game::fanPayout).sum();
    }

    private String status(Game game, MemberId member) {
        return db.queryForObject("SELECT status FROM predictions WHERE fixture_id=? AND member_id=?",String.class,game.id().value(),member.value());
    }

    private static JsonNode finalGame(Game game, Instant start) {
        var ending = game.ending();
        return LeagueSample.game(game.league(), game.external(), start, ending.status(),
                Integer.toString(ending.home()), Integer.toString(ending.away()));
    }
}
