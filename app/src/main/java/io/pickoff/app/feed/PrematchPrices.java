package io.pickoff.app.feed;

import io.pickoff.app.match.StatPalSport;
import static io.pickoff.app.feed.SeasonSchedule.objects;
import static io.pickoff.app.feed.SeasonSchedule.text;

import io.pickoff.app.match.CollectionTargets.PreviewReservation;
import io.pickoff.app.match.CollectionTargets.Target;
import io.pickoff.app.match.FeedObservation;
import io.pickoff.app.match.FeedObservation.PriceSet;
import io.pickoff.app.match.FeedObservation.SourceIds;
import io.pickoff.app.match.FeedObservation.Prices;
import io.pickoff.app.match.MarketPrices.Availability;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/** 서로 다른 경기·시장·업체의 가격은 한 세트로 조립하지 않는다. */
public final class PrematchPrices {
    private PrematchPrices() {}

    public record Identified(FeedObservation observation, SourceIds source) {}

    public static @Nullable Identified read(Target target, SharedFeed raw) {
        if (!(raw.scope() instanceof FeedScope.PrematchOdds scope) || !scope.tournamentId().equals(target.identity().tournamentId())
                || raw.sourceStatus() != 200 || raw.data() == null) return null;
        if (target.identity().leagueFeed()) {
            LeagueFeed.requireLeague(scope, raw.data());
            return LeagueFeed.prices(target, raw);
        }
        JsonNode body = raw.data();
        JsonNode market = null;
        JsonNode match = null;
        for (var group : objects(body.path("prematch_odds"), "league")) {
            if (!target.identity().tournamentId().equals(text(group, "id"))) continue;
            for (var row : objects(group, "match")) {
                if (!target.identity().homeTeamId().equals(text(row.path("home"), "id"))
                        || !target.identity().awayTeamId().equals(text(row.path("away"), "id"))) continue;
                var date = SeasonSchedule.sourceDate(row);
                if (date != null && target.sourceDate() != null && !date.equals(target.sourceDate())) continue;
                if (target.sourceFixtureId() != null && text(row, "main_id") != null
                        && !target.sourceFixtureId().equals(text(row, "main_id"))) continue;
                for (var candidate : objects(row, "odds")) {
                    if (!"1834".equals(text(candidate, "id"))) continue;
                    String name = text(candidate, "name");
                    if (market != null || name != null && !"1x2".equalsIgnoreCase(name)) return null;
                    market = candidate;
                    match = row;
                }
            }
        }
        if (market == null) return null;
        var prices = priceSet(target, market);
        if (prices == null) return null;
        var ids = new SourceIds(raw.request(), target.identity(), SeasonSchedule.sourceDate(match), SeasonSchedule.aliases(match, true));
        return new Identified(new FeedObservation(target.round(), target.identity(), raw.request(), prices), ids);
    }

    private static @Nullable Prices priceSet(Target target, JsonNode market) {
        var reservation = (PreviewReservation) target.reservation();
        String stop = market.path("stop").asString("");
        if ("true".equalsIgnoreCase(stop)) return new Prices(reservation, Availability.SUSPENDED, null);
        if (!"false".equalsIgnoreCase(stop)) return null;
        var books = objects(market, "bookmaker");
        for (String allowed : StatPalSport.SOCCER.bookmakers()) {
            var candidates = books.stream().filter(b -> allowed.equals(text(b, "id"))).toList();
            if (candidates.size() != 1) continue;
            var book = candidates.getFirst();
            var set = choices(book);
            if (set.size() != 3) continue;
            String name = allowed.equals("1849") ? "bet365" : "WilliamHill";
            var quote = new PriceSet("1834", allowed, name, set.get("Home"), set.get("Draw"), set.get("Away"),
                    PreviewData.timestamp(book, "timestamp", false));
            return new Prices(reservation, Availability.OPEN, quote);
        }
        return null;
    }

    private static Map<String, BigDecimal> choices(JsonNode book) {
        var result = new HashMap<String, BigDecimal>();
        for (var row : objects(book, "odd")) {
            String name = text(row, "name");
            if (!"Home".equals(name) && !"Draw".equals(name) && !"Away".equals(name)) continue;
            BigDecimal value;
            try {
                value = new BigDecimal(row.path("value").asString("")).stripTrailingZeros();
            } catch (NumberFormatException invalid) { return Map.of(); }
            if (value.compareTo(BigDecimal.ONE) < 0 || value.scale() > 6 || (long) value.precision()-value.scale() > 10) return Map.of();
            var previous = result.putIfAbsent(name, value);
            if (previous != null && previous.compareTo(value) != 0) return Map.of();
        }
        return result;
    }
}
