package io.pickoff.app.feed;

import io.pickoff.app.match.StatPalSport;
import static io.pickoff.app.feed.SeasonSchedule.objects;
import static io.pickoff.app.feed.SeasonSchedule.text;

import io.pickoff.app.match.CollectionTargets.PreviewReservation;
import io.pickoff.app.match.CollectionTargets.Target;
import io.pickoff.app.match.FeedObservation;
import io.pickoff.app.match.ObservedFixture.Endpoint;
import io.pickoff.app.match.RoundSnapshot;
import io.pickoff.app.match.RoundSnapshot.Display;
import io.pickoff.app.match.RoundSnapshot.Section;
import io.pickoff.app.match.dto.FixturePreview.*;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 전체 GET의 형식을 검사한 뒤 각 예약의 팀·시즌·편성에 맞는 부분만 게시한다. */
public final class PreviewData {
    private PreviewData() {}
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public static void validate(FeedScope scope, @Nullable JsonNode body) {
        if (body == null || !body.isObject()) throw new IllegalArgumentException("프리뷰 응답 누락");
        if (scope instanceof FeedScope.PrematchOdds && scope.sport() != StatPalSport.SOCCER) {
            LeagueFeed.requireLeague(scope, body);
            return;
        }
        boolean valid = switch (scope) {
            case FeedScope.Standings s -> container(body.path("standings").path("tournament"));
            case FeedScope.HeadToHead h -> {
                var data = body.path("head-to-head");
                yield h.firstTeamId().equals(text(data, "team1_id")) && h.secondTeamId().equals(text(data, "team2_id"))
                        && container(data.path("recent_meetings").path("match"));
            }
            case FeedScope.Lineups s -> s.sourceFixtureId().equals(text(body, "main_id"))
                    && body.path("home").isObject() && body.path("away").isObject();
            case FeedScope.PrematchOdds s -> container(body.path("prematch_odds").path("league"));
            default -> false;
        };
        if (!valid) throw new IllegalArgumentException("프리뷰 원 응답의 요청 범위·형식 불일치");
    }

    private static boolean container(JsonNode field) { return field.isArray() || field.isObject(); }

    public static Endpoint endpoint(FeedScope scope) {
        return switch (scope) {
            case FeedScope.Schedule ignored -> Endpoint.SCHEDULE;
            case FeedScope.Standings ignored -> Endpoint.STANDINGS;
            case FeedScope.HeadToHead ignored -> Endpoint.HEAD_TO_HEAD;
            case FeedScope.Lineups ignored -> Endpoint.LINEUPS;
            case FeedScope.PrematchOdds ignored -> Endpoint.PREMATCH_ODDS;
            case FeedScope.Live ignored -> Endpoint.LIVE;
            case FeedScope.Detail ignored -> Endpoint.DETAIL;
        };
    }

    public static @Nullable FeedObservation observation(Target target, SharedFeed raw) {
        var reservation = (PreviewReservation) target.reservation();
        var req = raw.request();
        if (req.endpoint() != endpoint(raw.scope()) || req.checkedAt().isBefore(req.startedAt()))
            throw new IllegalArgumentException("프리뷰 원 GET 불일치");
        var identity = target.identity();
        boolean matchesTarget = switch (raw.scope()) {
            case FeedScope.Standings s -> s.tournamentId().equals(identity.tournamentId()) && identity.season() != null
                    && s.querySeason().equals(identity.season().replace('/', '-'));
            case FeedScope.PrematchOdds s -> s.tournamentId().equals(identity.tournamentId());
            case FeedScope.Lineups s -> s.sourceFixtureId().equals(target.sourceFixtureId());
            case FeedScope.HeadToHead h -> h.firstTeamId().equals(identity.homeTeamId()) && h.secondTeamId().equals(identity.awayTeamId())
                    || h.firstTeamId().equals(identity.awayTeamId()) && h.secondTeamId().equals(identity.homeTeamId());
            default -> false;
        };
        if (!matchesTarget) throw new IllegalArgumentException("프리뷰 예약과 응답의 대상 불일치");
        if (raw.scope() instanceof FeedScope.PrematchOdds) {
            var price = PrematchPrices.read(target, raw);
            return price == null ? null : price.observation();
        }
        Section section;
        Object data = null;
        Long finalCount = null;
        Instant updated = null;
        Display display = Display.AVAILABLE;
        var body = raw.data();
        switch (raw.scope()) {
            case FeedScope.Standings s -> {
                section = Section.STANDINGS;
                if (body != null) {
                    data = standings(target, body.path("standings"), s);
                    updated = timestamp(body.path("standings"), "updated_ts", false);
                }
            }
            case FeedScope.HeadToHead h -> {
                section = Section.H2H;
                finalCount = h.finalCount();
                if (body != null) data = meetings(target, body.path("head-to-head"), reservation.kickoffAt());
            }
            case FeedScope.Lineups s -> {
                section = Section.LINEUPS;
                if (body != null && s.sourceFixtureId().equals(text(body, "main_id"))
                        && Objects.equals(target.identity().homeTeamId(), text(body.path("home"), "team_id"))
                        && Objects.equals(target.identity().awayTeamId(), text(body.path("away"), "team_id"))) {
                    var home = lineup(body.path("home"));
                    var away = lineup(body.path("away"));
                    String status = text(body, "status");
                    if (home != null && away != null && ("confirmed".equals(status) || "projected".equals(status))) {
                        data = new Lineups(home, away);
                        display = "confirmed".equals(status) ? Display.CONFIRMED : Display.PROJECTED;
                        updated = timestamp(body, "updated_ts", true);
                    }
                }
            }
            default -> throw new IllegalArgumentException("프리뷰 범위 불일치");
        }
        var value = new RoundSnapshot.Preview(data == null ? Display.UNAVAILABLE : display,
                data == null ? null : JSON.writeValueAsString(data), req.startedAt(), req.checkedAt(), updated);
        var payload = new FeedObservation.Preview(reservation, section, value, finalCount);
        return new FeedObservation(target.round(), target.identity(), req, payload);
    }

    private static @Nullable Standings standings(Target target, JsonNode data, FeedScope.Standings scope) {
        var candidates = objects(data, "tournament").stream().filter(group -> {
            var season = text(group, "season");
            return scope.tournamentId().equals(text(group, "id")) && season != null && scope.querySeason().equals(season.replace('/', '-'));
        }).toList();
        String expected = target.tournamentStage().id();
        if ("3115".equals(scope.tournamentId()) && "2026".equals(scope.querySeason()) && "15155740".equals(expected))
            expected = "15152914";
        boolean requireStage = "3115".equals(scope.tournamentId()) || candidates.size() != 1;
        Standings result = null;
        for (var group : candidates) {
            String stage = text(group, "stage_id");
            if ((requireStage || expected != null) && (expected == null || !expected.equals(stage))) continue;
            var teams = objects(group, "team");
            var home = standing(teams, target.identity().homeTeamId());
            var away = standing(teams, target.identity().awayTeamId());
            if (home == null || away == null) continue;
            if (result != null) return null;
            result = new Standings(home, away);
        }
        return result;
    }

    private static @Nullable Standing standing(List<JsonNode> teams, String id) {
        var found = teams.stream().filter(row -> id.equals(text(row, "id"))).toList();
        if (found.size() != 1) return null;
        var row = found.getFirst();
        var rank = integer(text(row, "position"));
        var points = integer(text(row.path("total"), "points"));
        return rank == null || rank < 1 || points == null ? null : new Standing(rank, points, text(row, "recent_form"));
    }

    private static HeadToHead meetings(Target target, JsonNode data, Instant kickoff) {
        var matches = new ArrayList<PastMatch>();
        var today = LocalDate.ofInstant(kickoff, ZoneOffset.UTC);
        for (var row : objects(data.path("recent_meetings"), "match")) {
            LocalDate day;
            try { day = SeasonSchedule.sourceDate(row); }
            catch (DateTimeException invalid) { continue; }
            if (day == null || !day.isBefore(today)) continue;
            String home = target.identity().homeTeamId(), away = target.identity().awayTeamId();
            String a = text(row, "team1_id"), b = text(row, "team2_id");
            boolean direct = home.equals(a) && away.equals(b);
            if (!direct && !(home.equals(b) && away.equals(a))) continue;
            String h = direct ? "team1_" : "team2_", v = direct ? "team2_" : "team1_";
            var hs = integer(text(row, h+"score")); var vs = integer(text(row, v+"score"));
            String hn = text(row, h+"name"), vn = text(row, v+"name");
            if (hs != null && vs != null && hs >= 0 && vs >= 0 && hn != null && vn != null)
                matches.add(new PastMatch(day, hn, vn, hs, vs));
        }
        matches.sort(Comparator.comparing(PastMatch::date).reversed());
        return new HeadToHead(List.copyOf(matches));
    }

    private static @Nullable Lineup lineup(JsonNode side) {
        var players = new ArrayList<Player>();
        for (var row : objects(side, "starting_xi")) {
            var name = text(row, "name");
            if (name == null) return null;
            players.add(new Player(name, text(row, "number"), text(row, "position")));
        }
        return players.isEmpty() ? null : new Lineup(text(side, "team_formation"), List.copyOf(players));
    }

    private static @Nullable Integer integer(@Nullable String value) {
        try { return Integer.valueOf(value); }
        catch (NumberFormatException invalid) { return null; }
    }

    static @Nullable Instant timestamp(JsonNode node, String field, boolean millis) {
        try {
            long time = Long.parseLong(text(node, field));
            if (time <= 0) return null;
            var instant = millis && time >= 1_000_000_000_000L ? Instant.ofEpochMilli(time) : Instant.ofEpochSecond(time);
            return instant.isAfter(Instant.parse("9999-12-31T23:59:59Z")) ? null : instant;
        } catch (NumberFormatException | DateTimeException invalid) { return null; }
    }

    public static boolean lineupUnavailableHint(Target target, SharedFeed live, Instant now) {
        if (!(live.scope() instanceof FeedScope.Live) || live.data() == null) return false;
        var data = live.data().path("live_matches");
        var updated = timestamp(data, "updated_ts", false);
        if (updated == null || updated.isAfter(now) || updated.isBefore(now.minusSeconds(15))) return false;
        int matches = 0;
        boolean unavailable = false;
        for (var group : objects(data, "league")) {
            if (!target.identity().tournamentId().equals(text(group, "id"))) continue;
            for (var row : objects(group, "match")) {
                if (!Objects.equals(target.sourceFixtureId(), text(row, "main_id"))
                        || !target.identity().homeTeamId().equals(text(row.path("home"), "id"))
                        || !target.identity().awayTeamId().equals(text(row.path("away"), "id"))) continue;
                matches++;
                var hint = row.path("match_context").path("team_lineups");
                unavailable = hint.isBoolean() && !hint.asBoolean();
            }
        }
        return matches == 1 && unavailable;
    }
}
