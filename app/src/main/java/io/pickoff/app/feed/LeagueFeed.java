package io.pickoff.app.feed;

import static io.pickoff.app.feed.SeasonSchedule.objects;
import static io.pickoff.app.feed.SeasonSchedule.text;

import io.pickoff.app.match.CollectionTargets.PreviewReservation;
import io.pickoff.app.match.CollectionTargets.Target;
import io.pickoff.app.match.FeedObservation;
import io.pickoff.app.match.FeedObservation.Alias;
import io.pickoff.app.match.FeedObservation.IdKind;
import io.pickoff.app.match.FeedObservation.ScheduleEntry;
import io.pickoff.app.match.MarketPrices.Availability;
import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.StatPalSport;
import io.pickoff.app.match.TournamentStage;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** StatPal v1 league responses. Keep one game's identity, price set and final totals together. */
public final class LeagueFeed {
    private static final String NHL_SOURCE_LEAGUE = "2506";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("d.M.uuuu H:mm")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d.M.uuuu")
            .withResolverStyle(ResolverStyle.STRICT);

    private LeagueFeed() {}

    static void requireLeague(FeedScope scope, JsonNode data) {
        if (!Objects.equals(scope.tournamentId(), text(data, "league")) || !data.path("games").isArray())
            throw new IllegalArgumentException("공유 응답의 대회·경기 목록 불일치");
    }

    public static JsonNode project(FeedScope scope, JsonNode body) {
        boolean schedule = scope instanceof FeedScope.Schedule
                || scope instanceof FeedScope.Detail detail && detail.seasonSchedule();
        boolean odds = scope instanceof FeedScope.PrematchOdds;
        var sport = scope.sport();
        boolean football = sport == StatPalSport.NFL;
        String root = schedule ? "scores" : odds ? "odds" : scope instanceof FeedScope.Live ? "livescores" : "liveplays";
        var envelope = body.path(root);
        if (!sport.code().equals(text(envelope, "sport"))) throw new IllegalArgumentException("종목 불일치");
        String groupKey = odds && !football ? "category" : "tournament";
        if (!envelope.hasNonNull(groupKey)) throw new IllegalArgumentException("리그 목록 누락");
        var out = JSON.createObjectNode();
        out.put("league", scope.tournamentId());
        var games = out.putArray("games");
        var groups = objects(envelope, groupKey);
        boolean matched = false;
        for (var group : groups) {
            if (!matchesLeague(group, sport, schedule, odds)) continue;
            matched = true;
            if (football && schedule) {
                for (var stage : objects(group, "stage"))
                    for (var week : objects(stage, "week"))
                        for (var day : objects(week, "matches"))
                            append(day, games, scope, stage, null);
            } else if (odds && !football) {
                for (var day : objects(group, "matches")) append(day, games, scope, null, null);
            } else {
                append(group, games, scope, null, text(group, "season"));
            }
        }
        if (!matched && !groups.isEmpty()) throw new IllegalArgumentException("요청한 리그 누락");
        return out;
    }

    private static boolean matchesLeague(JsonNode group, StatPalSport sport, boolean schedule, boolean odds) {
        if (sport == StatPalSport.NHL) return NHL_SOURCE_LEAGUE.equals(text(group, "id"));
        boolean nba = sport == StatPalSport.NBA;
        String name = text(group, (nba && odds || !nba && schedule) ? "name" : "league");
        if (name == null) return false;
        String league = name.toUpperCase(Locale.ROOT).replaceFirst("^USA:\\s*", "");
        return nba ? league.equals("NBA") || league.equals("NBA CUP") : league.equals("NFL");
    }

    private static void append(JsonNode group, ArrayNode games, FeedScope scope, @Nullable JsonNode stage,
                               @Nullable String season) {
        if (!group.has("match")) return;
        boolean football = scope.sport() == StatPalSport.NFL;
        for (var row : objects(group, "match")) {
            String id = text(row, football ? "contestid" : "id");
            if (id == null || id.equals("0")) continue;
            var item = games.addObject();
            item.put("id", id);
            var dateTime = kickoff(row, football);
            if (dateTime != null) {
                item.put("kickoff", dateTime.toString());
                var day = dateTime.atZone(ZoneOffset.UTC).toLocalDate();
                item.put("day", day.toString());
                if (football) item.put("season", Integer.toString(day.getYear() - (day.getMonthValue() < 3 ? 1 : 0)));
            } else if (!football && text(row, "date") != null) {
                try { item.put("day", LocalDate.parse(text(row, "date"), DAY).toString()); }
                catch (DateTimeParseException unknownDay) { /* A TBD fixture has no admission window. */ }
            }
            if (season != null) item.put("season", season);
            if (stage != null) {
                item.put("stageId", text(stage, "id"));
                item.put("stageName", text(stage, "name"));
            }
            item.put("status", text(row, "status"));
            for (String side : List.of("home", "away")) {
                var team = row.path(side);
                String teamId = text(team, "id");
                if (teamId != null && !"0".equals(teamId)) item.put(side, teamId);
                item.put(side + "Name", text(team, "name"));
                var score = TrackingData.score(team, "totalscore");
                if (score != null) item.put(side + "Score", score.intValue());
            }
            if (scope instanceof FeedScope.PrematchOdds) projectOdds(row, item, scope.sport());
        }
    }

    private static @Nullable Instant kickoff(JsonNode row, boolean football) {
        String utc = text(row, "datetime_utc");
        if (utc == null && !football && text(row, "date") != null && text(row, "time") != null)
            utc = text(row, "date") + " " + text(row, "time");
        if (utc == null) return null;
        try { return LocalDateTime.parse(utc, UTC).toInstant(ZoneOffset.UTC); }
        catch (DateTimeParseException invalid) { return null; }
    }

    static ObservedFixture.Phase phase(StatPalSport sport, @Nullable String status) {
        if (status == null) return ObservedFixture.Phase.UNKNOWN;
        String value = status.strip().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "finished", "final", "final/ot", "after over time", "after overtime", "final/2ot", "final/3ot" -> ObservedFixture.Phase.FINISHED;
            case "after penalties" -> sport == StatPalSport.NHL ? ObservedFixture.Phase.FINISHED : ObservedFixture.Phase.UNKNOWN;
            case "1st period", "2nd period", "3rd period", "end of 1st period", "end of 2nd period", "end of 3rd period",
                    "intermission", "penalties", "shootout" ->
                    sport == StatPalSport.NHL ? ObservedFixture.Phase.LIVE : ObservedFixture.Phase.UNKNOWN;
            case "not started", "scheduled", "tbd" -> ObservedFixture.Phase.SCHEDULED;
            case "postponed" -> ObservedFixture.Phase.POSTPONED;
            case "cancelled", "canceled" -> ObservedFixture.Phase.CANCELLED;
            case "suspended", "interrupted" -> ObservedFixture.Phase.INTERRUPTED;
            case "delayed" -> ObservedFixture.Phase.DELAYED;
            default -> value.matches("(?:q[1-4]|[1-4](?:st|nd|rd|th)(?: quarter)?|(?:end of )?(?:quarter|q) ?[1-4]|half[ -]?time|(?:[0-9]+)?ot|over ?time|in progress|live)")
                    ? ObservedFixture.Phase.LIVE : ObservedFixture.Phase.UNKNOWN;
        };
    }

    static SeasonSchedule schedule(String league, SharedFeed raw) {
        var entries = new ArrayList<ScheduleEntry>();
        var sport = StatPalSport.forTournament(league);
        for (var game : raw.data().path("games")) {
            String season = text(game, "season");
            String homeName = text(game, "homeName");
            String awayName = text(game, "awayName");
            // NFL 포스트시즌의 미정 대진은 두 팀에 같은 TBD ID가 들어올 수 있다.
            if (season == null || "TBD".equalsIgnoreCase(homeName) || "TBD".equalsIgnoreCase(awayName)) continue;
            var identity = new ObservedFixture.Identity(league, season, text(game, "home"), text(game, "away"));
            String id = game.path("id").asString();
            String status = text(game, "status");
            var fixture = new ObservedFixture(raw.request(), identity, id, day(game), phase(sport, status), status);
            entries.add(new ScheduleEntry(fixture, List.of(new Alias(IdKind.MAIN, id)), instant(game),
                    homeName, awayName,
                    new TournamentStage(text(game, "stageId"), text(game, "stageName"))));
        }
        return new SeasonSchedule(league, entries.isEmpty() ? "" : entries.getFirst().fixture().identity().season(), List.copyOf(entries));
    }

    static @Nullable LocalDate day(JsonNode game) {
        String day = text(game, "day");
        return day == null ? null : LocalDate.parse(day);
    }

    static @Nullable Instant instant(JsonNode game) {
        String start = text(game, "kickoff");
        return start == null ? null : Instant.parse(start);
    }

    private static boolean stopped(JsonNode node) {
        if (!node.hasNonNull("stop")) return false;
        return !"false".equalsIgnoreCase(node.path("stop").asString());
    }

    private static void projectOdds(JsonNode row, ObjectNode game, StatPalSport sport) {
        var odds = row.path("odds");
        var markets = objects(odds, "type").stream()
                .filter(m -> "1501".equals(text(m, "id")) && "Home/Away".equalsIgnoreCase(text(m, "value"))).toList();
        if (stopped(odds) || markets.size() == 1 && stopped(markets.getFirst())) {
            game.put("suspended", true);
            return;
        }
        if (markets.size() != 1) return;
        var books = objects(markets.getFirst(), "bookmaker");
        for (String id : sport.bookmakers()) {
            var group = books.stream().filter(b -> id.equals(text(b, "id"))).toList();
            if (group.size() != 1 || stopped(group.getFirst())) continue;
            var book = group.getFirst();
            var rows = objects(book, "odd");
            if (rows.size() != 2 || rows.stream().anyMatch(LeagueFeed::stopped)) continue;
            var home = price(rows, sport == StatPalSport.NFL ? "1" : "Home");
            var away = price(rows, sport == StatPalSport.NFL ? "2" : "Away");
            if (home == null || away == null) continue;
            game.put("homeOdds", home);
            game.put("awayOdds", away);
            game.put("book", id);
            game.put("bookName", text(book, "name") == null ? id : text(book, "name"));
            String ts = text(book, "ts");
            if (ts == null) ts = text(odds, "ts");
            if (ts != null && ts.matches("[0-9]{1,10}")) game.put("quoted", Instant.ofEpochSecond(Long.parseLong(ts)).toString());
            return;
        }
    }

    private static @Nullable BigDecimal price(List<JsonNode> rows, String label) {
        var selected = rows.stream().filter(r -> label.equalsIgnoreCase(text(r, "name"))).toList();
        if (selected.size() != 1) return null;
        try {
            var price = new BigDecimal(selected.getFirst().path("value").asString("")).stripTrailingZeros();
            return price.compareTo(BigDecimal.ONE) >= 0 && price.scale() <= 6 && (long)price.precision() - price.scale() <= 10 ? price : null;
        } catch (NumberFormatException invalid) { return null; }
    }

    static PrematchPrices.@Nullable Identified prices(Target target, SharedFeed raw) {
        var identity = target.identity();
        if (identity.homeTeamId() == null || identity.awayTeamId() == null
                || identity.homeTeamId().equals(identity.awayTeamId()) || target.sourceFixtureId() == null) return null;
        JsonNode match = null;
        var reservation = (PreviewReservation) target.reservation();
        for (var game : raw.data().path("games")) {
            if (!target.sourceFixtureId().equals(text(game, "id"))
                    || !Objects.equals(target.identity().homeTeamId(), text(game, "home"))
                    || !Objects.equals(target.identity().awayTeamId(), text(game, "away"))
                    || !reservation.kickoffAt().equals(instant(game))) continue;
            if (match != null && !match.equals(game)) return null;
            match = game;
        }
        if (match == null) return null;
        String book = text(match, "book");
        var quote = book == null || phase(raw.scope().sport(), text(match, "status")) != ObservedFixture.Phase.SCHEDULED ? null :
                new FeedObservation.PriceSet("1501",book,text(match, "bookName"), match.path("homeOdds").decimalValue(),
                        null, match.path("awayOdds").decimalValue(),text(match, "quoted") == null ? null : Instant.parse(text(match, "quoted")));
        var availability = quote != null ? Availability.OPEN : match.path("suspended").asBoolean(false)
                ? Availability.SUSPENDED : Availability.WAITING;
        var prices = new FeedObservation.Prices(reservation, availability, quote);
        var source = new FeedObservation.SourceIds(raw.request(), target.identity(),day(match), List.of(new Alias(IdKind.MAIN, target.sourceFixtureId())));
        return new PrematchPrices.Identified(new FeedObservation(target.round(), target.identity(), raw.request(), prices), source);
    }
}
