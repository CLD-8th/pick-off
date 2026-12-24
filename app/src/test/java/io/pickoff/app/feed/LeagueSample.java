package io.pickoff.app.feed;

import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.StatPalSport;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Minimal native v1 envelopes. The sports deliberately use overlapping game and team IDs. */
public final class LeagueSample {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd.MM.uuuu", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT).withZone(ZoneOffset.UTC);
    private LeagueSample() {}

    public static ObjectNode game(String league, String id, Instant start, String status, String home, String away) {
        var game = JSON.createObjectNode();
        if (!league.equals("nfl")) {
            game.put("id", id).put("date", DAY.format(start)).put("time", TIME.format(start));
        } else {
            game.put("contestid", id).put("datetime_utc", DAY.format(start) + " " + TIME.format(start));
            game.put("time", "8:00 PM").put("formatted_date", "01.01.1990");
        }
        game.put("status", status);
        game.putObject("home").put("id", "441").put("name", league + " Home").put("totalscore", home);
        game.putObject("away").put("id", "442").put("name", league + " Away").put("totalscore", away);
        return game;
    }

    public static ObjectNode addOdds(ObjectNode game, String league) {
        var market = game.putObject("odds").putObject("type");
        market.put("id", "1501").put("value", "Home/Away");
        var book = market.putObject("bookmaker").put("id", "1515").put("name", "bet365");
        var odds = book.putArray("odd");
        odds.addObject().put("name", league.equals("nfl") ? "1" : "Home").put("value", "1.80");
        odds.addObject().put("name", league.equals("nfl") ? "2" : "Away").put("value", "2.55");
        return market;
    }

    public static JsonNode envelope(FeedScope scope, JsonNode game, String stage) {
        var root = JSON.createObjectNode();
        var sport = scope.sport();
        boolean schedule = scope instanceof FeedScope.Schedule || scope instanceof FeedScope.Detail d && d.seasonSchedule();
        boolean odds = scope instanceof FeedScope.PrematchOdds;
        var data = root.putObject(schedule ? "scores" : odds ? "odds" : scope instanceof FeedScope.Live ? "livescores" : "liveplays");
        data.put("sport", scope.sport().code());
        var group = data.putObject(odds && sport != StatPalSport.NFL ? "category" : "tournament");
        if (sport == StatPalSport.NHL) {
            group.put("id", "2506");
            if (odds) group.put("name", "Usa: Nhl").putObject("matches").set("match", game);
            else group.put("league", schedule ? "NHL" : "Usa: Nhl").put("season", "2026/2027").set("match", game);
        } else if (sport == StatPalSport.NBA) {
            if (odds) group.put("name", "USA: NBA").putObject("matches").set("match", game);
            else group.put("league", "NBA").put("season", "2026/2027").set("match", game);
        } else if (schedule) {
            var round = group.put("name", "USA: NFL").putObject("stage");
            round.put("id", stage).put("name", switch (stage) {
                case "1500" -> "Pre Season"; case "1502" -> "Post Season"; default -> "Regular Season";
            });
            round.putObject("week").putObject("matches").set("match", game);
        } else group.put("league", "USA: NFL").set("match", game);
        return root;
    }

    public static SharedFeed response(FeedJob job, Instant started, JsonNode wire) {
        var scope = job.scope();
        var request = new ObservedFixture.Request(PreviewData.endpoint(scope), java.util.UUID.randomUUID().toString(),
                scope.tournamentId(), null, started, started, null);
        return new SharedFeed(scope, job.slotUtc(), request, 200, LeagueFeed.project(scope, wire));
    }
}
