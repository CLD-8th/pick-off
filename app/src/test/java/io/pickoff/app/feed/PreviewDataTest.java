package io.pickoff.app.feed;

import static org.junit.jupiter.api.Assertions.*;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.match.*;
import io.pickoff.app.match.CollectionTargets.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class PreviewDataTest {
    static final Instant NOW = Instant.parse("2026-12-01T12:00:00Z");
    static final JsonMapper JSON = JsonMapper.builder().build();

    Target target(String league, String season, String stage) {
        var source = new ObservedFixture.Identity(league, season, "99", "100");
        var edition = new TournamentStage(stage, null);
        var reservation = new PreviewReservation(NOW.plusSeconds(1800), PreviewStage.PREVIEW_30M, edition);
        return new Target(new RoundKey(new FixtureId(BigInteger.ONE), 1), source, edition, "42", LocalDate.parse("2026-12-01"),
                reservation, NOW, NOW.minusSeconds(100), false);
    }

    SharedFeed raw(FeedScope scope, Object body) {
        String league = scope instanceof FeedScope.Standings s ? s.tournamentId()
                : scope instanceof FeedScope.PrematchOdds s ? s.tournamentId() : null;
        var request = new ObservedFixture.Request(PreviewData.endpoint(scope), "get", league, null, NOW, NOW.plusSeconds(1), null);
        return new SharedFeed(scope, NOW, request, 200, JSON.valueToTree(body));
    }

    RoundSnapshot.Preview preview(Target t, SharedFeed raw) {
        PreviewData.validate(raw.scope(), raw.data());
        return ((FeedObservation.Preview) PreviewData.observation(t, raw).payload()).value();
    }

    @Test void standingsUsesTheSeasonSpecificStageAndRefusesAmbiguousOrMissingTeams() {
        var t = target("3115", "2026", "15155740");
        var teams = List.of(Map.of("id", "100", "position", 2, "total", Map.of("points", "31")),
                Map.of("id", "99", "position", "1", "recent_form", "WWD", "total", Map.of("points", 35)));
        var correct = Map.of("id", "3115", "season", "2026", "stage_id", "15152914", "team", teams);
        var other = Map.of("id", "3115", "season", "2026", "stage_id", "upper", "team", teams);
        var scope = new FeedScope.Standings("3115", "2026");
        var data = raw(scope, Map.of("standings", Map.of("updated_ts", 1700000000, "tournament", List.of(other, correct))));
        var result = preview(t, data);
        assertEquals(RoundSnapshot.Display.AVAILABLE, result.state());
        assertEquals(35, JSON.readTree(result.dataJson()).at("/home/points").asInt());
        assertEquals(2, JSON.readTree(result.dataJson()).at("/away/position").asInt());
        assertEquals(Instant.ofEpochSecond(1700000000), result.sourceAt());
        for (Object groups : List.of(List.of(correct, correct), other, Map.of("id", "3115", "season", "2026", "team", teams),
                Map.of("id", "3115", "season", "2026", "stage_id", "15152914", "team", teams.getFirst()))) {
            assertEquals(RoundSnapshot.Display.UNAVAILABLE, preview(t, raw(scope, Map.of("standings", Map.of("tournament", groups)))).state());
        }
        var next = target("3115", "2027", "15155740");
        assertEquals(RoundSnapshot.Display.UNAVAILABLE, preview(next, raw(new FeedScope.Standings("3115", "2027"),
                Map.of("standings", Map.of("tournament", Map.of("id", "3115", "season", "2027", "stage_id", "15152914", "team", teams))))).state());
    }

    @Test void meetingsUseCurrentHomeAwayIgnoreUnknownAndSameDayAndSortByDate() {
        var t = target("3037", "2026", "regular");
        var scope = new FeedScope.HeadToHead("100", "99", 0);
        var rows = List.of("28.11.2026", "01.12.2026", "TBD", "bad-date", "30.11.2026").stream().map(day ->
                Map.of("date", day, "team1_id", "100", "team2_id", "99", "team1_name", "Away", "team2_name", "Home",
                        "team1_score", "0", "team2_score", "2")).toList();
        var data = raw(scope, Map.of("head-to-head", Map.of("team1_id", "100", "team2_id", "99", "recent_meetings", Map.of("match", rows))));
        var first = JSON.readTree(preview(t, data).dataJson()).path("matches");
        assertEquals(2, first.size());
        assertEquals("2026-11-30", first.get(0).path("date").asString());
        assertEquals("Home", first.get(0).path("homeName").asString());
        assertEquals(0, first.get(0).path("awayScore").asInt());
        assertThrows(IllegalArgumentException.class, () -> PreviewData.validate(new FeedScope.HeadToHead("99","100",0), data.data()));
    }

    @Test void lineupsRequireCurrentMainAndBothTeamsStartingListsAndKeepTheProviderTimestamp() {
        var t = target("3037", "2026", "regular");
        var scope = new FeedScope.Lineups("42");
        var home = Map.of("team_id", "99", "starting_xi", List.of(Map.of("name", "H", "number", 1)));
        var away = Map.of("team_id", "100", "starting_xi", Map.of("name", "A"));
        for (String status : List.of("projected", "confirmed")) {
            var found = preview(t, raw(scope, Map.of("main_id", "42", "status", status, "updated_ts", 1764000123456L, "home", home, "away", away)));
            assertEquals(status.equals("confirmed") ? RoundSnapshot.Display.CONFIRMED : RoundSnapshot.Display.PROJECTED, found.state());
            assertEquals(Instant.ofEpochMilli(1764000123456L), found.sourceAt());
        }
        for (var sides : List.of(List.of(away, home), List.of(home, Map.of("team_id","100","starting_xi",List.of())))) {
            assertEquals(RoundSnapshot.Display.UNAVAILABLE, preview(t, raw(scope, Map.of("main_id", 42, "status", "confirmed",
                    "home", sides.get(0), "away", sides.get(1)))).state());
        }
    }

    @Test void liveHintRequiresFreshUnambiguousMatchingPairAndLiteralFalse() {
        var t = target("3037", "2026", "regular");
        for (int age : List.of(0, 15, 16, -1)) {
            for (Object hint : List.of(false, true, "false")) {
                var match = Map.of("main_id", "42", "home", Map.of("id", "99"), "away", Map.of("id", "100"), "match_context", Map.of("team_lineups", hint));
                var group = Map.of("id", "3037", "match", match);
                var body = Map.of("live_matches", Map.of("updated_ts", NOW.minusSeconds(age).getEpochSecond(), "league", group));
                assertEquals(age >= 0 && age <= 15 && Boolean.FALSE.equals(hint), PreviewData.lineupUnavailableHint(t, raw(new FeedScope.Live(), body), NOW));
                var duplicate = Map.of("live_matches", Map.of("updated_ts", NOW.getEpochSecond(), "league", List.of(group, group)));
                assertFalse(PreviewData.lineupUnavailableHint(t, raw(new FeedScope.Live(), duplicate), NOW));
            }
        }
    }

    private Map<String, Object> book(String id, String home, List<Map<String, String>> rest) {
        var prices = new java.util.ArrayList<>(rest);
        prices.add(Map.of("name", "Home", "value", home));
        return Map.of("id", id, "odd", prices, "timestamp", "1700000000");
    }

    private FeedObservation.Prices prices(Object books, Object stop) {
        var t = target("3037", "2026", "regular");
        var market = Map.of("id", "1834", "stop", stop, "bookmaker", books);
        var match = Map.of("main_id", "42", "home", Map.of("id", "99"), "away", Map.of("id", "100"), "odds", List.of(market));
        var data = raw(new FeedScope.PrematchOdds("3037"), Map.of("prematch_odds", Map.of("league", Map.of("id", "3037", "match", match))));
        var found = PrematchPrices.read(t, data);
        return found == null ? null : (FeedObservation.Prices) found.observation().payload();
    }

    static final Map<String, String> DRAW = Map.of("name", "Draw", "value", "3.4"), AWAY = Map.of("name", "Away", "value", "2.7");

    @ParameterizedTest @ValueSource(strings = {"0.9", "2.1234567", "10000000000", "NaN", "1.2.3"})
    void rejectsInvalidPricesWithoutMixingBooksAndFallsBackOnlyToACompleteSet(String invalid) {
        var partial = book("1849", invalid, List.of(DRAW, AWAY));
        assertNull(prices(List.of(partial, book("1848","2", List.of(AWAY))), "False"));
        var fallback = prices(List.of(partial, book("1848", "1.1234560", List.of(DRAW, AWAY))), false);
        assertEquals("1848", fallback.quote().bookmakerId());
        assertEquals(new BigDecimal("1.123456"), fallback.quote().home());
        assertEquals(Instant.ofEpochSecond(1700000000), fallback.quote().quotedAt());
    }

    @Test void oddsChooseThePreferredBookRejectConflictingChoicesAndRespectExplicitStop() {
        var first = book("1849", "2.1", List.of(DRAW, AWAY));
        var second = book("1848", "3", List.of(DRAW, AWAY));
        assertEquals("1849", prices(List.of(second, first), false).quote().bookmakerId());
        assertNull(prices(book("1849", "2.1", List.of(DRAW, AWAY, Map.of("name", "Home", "value", "3"))), "False"));
        assertNull(prices(List.of(), "unknown"));
        assertEquals(MarketPrices.Availability.SUSPENDED, prices(List.of(), "True").availability());
    }
}
