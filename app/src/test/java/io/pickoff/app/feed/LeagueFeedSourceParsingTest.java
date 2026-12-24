package io.pickoff.app.feed;

import static org.junit.jupiter.api.Assertions.*;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.match.CollectionTargets.*;
import io.pickoff.app.match.MarketPrices;
import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.StatPalSport;
import java.math.BigInteger;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LeagueFeedSourceParsingTest {
    // Two distinct UTC starts during the repeated US daylight-saving hour.
    private static final Instant START = Instant.parse("2026-11-01T05:30:00Z");
    private static final Instant SLOT = START.minus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.HOURS);

    @ParameterizedTest @ValueSource(strings={"nba","nfl","nhl"})
    void oddsMatchOnlyTheSameEventOrientationAndUtcStart(String league) {
        var game = LeagueSample.game(league, "17", START, "Not Started", "", "");
        var schedule = new FeedJob(new FeedScope.Schedule(league), SLOT, List.of());
        var raw = LeagueSample.response(schedule, SLOT, LeagueSample.envelope(schedule.scope(), game, "1500"));
        var entry = SeasonSchedule.read(schedule, raw).entries().getFirst();
        assertEquals(START, entry.kickoffAt());
        var target = new Target(new RoundKey(new FixtureId(BigInteger.ONE),1), entry.fixture().identity(), entry.tournamentStage(),
                "17", entry.fixture().sourceDate(), new PreviewReservation(START,PreviewStage.PREVIEW_2H,entry.tournamentStage()), SLOT, SLOT, false);
        var odds = new FeedJob(new FeedScope.PrematchOdds(league), SLOT, List.of(target));
        var market = LeagueSample.addOdds(game, league);
        java.util.function.Supplier<PrematchPrices.Identified> read = () -> PrematchPrices.read(target,
                LeagueSample.response(odds, SLOT, LeagueSample.envelope(odds.scope(), game, "1500")));
        var prices = (io.pickoff.app.match.FeedObservation.Prices) read.get().observation().payload();
        assertEquals(MarketPrices.Availability.OPEN, prices.availability());
        assertEquals("2.55", prices.quote().away().toPlainString());
        assertNull(prices.quote().draw());
        market.put("stop","True");
        assertEquals(MarketPrices.Availability.SUSPENDED,
                ((io.pickoff.app.match.FeedObservation.Prices) read.get().observation().payload()).availability());
        market.put("stop","False");
        ((tools.jackson.databind.node.ArrayNode) market.path("bookmaker").path("odd")).remove(1);
        assertNull(((io.pickoff.app.match.FeedObservation.Prices) read.get().observation().payload()).quote());
        game.withObject("home").put("id","442");
        assertNull(read.get());
        game.withObject("home").put("id","441");
        if (league.equals("nfl")) game.put("datetime_utc","01.11.2026 06:30"); else game.put("time","06:30");
        assertNull(read.get());
    }

    @Test
    void nflPlayoffPlaceholdersDoNotBlockConfirmedSchedules() {
        var scope = new FeedScope.Schedule("nfl");
        var job = new FeedJob(scope, SLOT, List.of());
        var placeholder = LeagueSample.game("nfl", "280794", START, "Not Started", "", "");
        placeholder.withObject("home").put("id", "6687").put("name", "TBD");
        placeholder.withObject("away").put("id", "6687").put("name", "TBD");
        var confirmed = LeagueSample.game("nfl", "18", START, "Not Started", "", "");
        var wire = LeagueSample.envelope(scope, confirmed, "1502");
        var day = (tools.jackson.databind.node.ObjectNode) wire.at("/scores/tournament/stage/week/matches");
        day.putArray("match").add(placeholder).add(confirmed);

        var schedule = SeasonSchedule.read(job, LeagueSample.response(job, SLOT, wire));

        assertEquals(List.of("18"), schedule.entries().stream().map(entry -> entry.fixture().sourceFixtureId()).toList());
    }

    @Test void liveStatusAndTotalsDistinguishOvertimeFromAConfirmedFinal() {
        assertEquals(ObservedFixture.Phase.LIVE, LeagueFeed.phase(StatPalSport.NBA, "OT"));
        assertEquals(ObservedFixture.Phase.LIVE, LeagueFeed.phase(StatPalSport.NFL, "4th Quarter"));
        assertEquals(ObservedFixture.Phase.FINISHED, LeagueFeed.phase(StatPalSport.NBA, "After Over Time"));
        assertEquals(ObservedFixture.Phase.FINISHED, LeagueFeed.phase(StatPalSport.NFL, "Final/OT"));
        var game = LeagueSample.game("nba","17",START,"OT","103","103");
        game.withObject("home").put("q4","25");
        var scope = new FeedScope.Live("nba");
        var projected = LeagueFeed.project(scope, LeagueSample.envelope(scope, game, "1500"));
        assertEquals(103, projected.path("games").get(0).path("homeScore").intValue());
        assertFalse(projected.toString().contains("q4"));
        assertThrows(IllegalArgumentException.class, () -> LeagueFeed.project(new FeedScope.Live("nfl"), LeagueSample.envelope(scope, game, "1500")));
    }

    @Test void nhlShootoutAndTournamentIdAreValidatedIndependentlyOfDisplayName() {
        assertEquals(ObservedFixture.Phase.LIVE, LeagueFeed.phase(StatPalSport.NHL, "3rd Period"));
        assertEquals(ObservedFixture.Phase.LIVE, LeagueFeed.phase(StatPalSport.NHL, "Shootout"));
        assertEquals(ObservedFixture.Phase.FINISHED, LeagueFeed.phase(StatPalSport.NHL, "After Penalties"));
        assertEquals(ObservedFixture.Phase.UNKNOWN, LeagueFeed.phase(StatPalSport.NBA, "After Penalties"));

        var scope = new FeedScope.Live("nhl");
        var game = LeagueSample.game("nhl", "17", START, "After Penalties", "2", "3");
        var wire = LeagueSample.envelope(scope, game, "");
        assertEquals(3, LeagueFeed.project(scope, wire).path("games").get(0).path("awayScore").intValue());
        ((tools.jackson.databind.node.ObjectNode) wire.at("/livescores/tournament")).put("id", "9999");
        assertThrows(IllegalArgumentException.class, () -> LeagueFeed.project(scope, wire));
    }
}
