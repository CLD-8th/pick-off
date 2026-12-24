package io.pickoff.app.feed;

import io.pickoff.app.match.FeedObservation.IdKind;
import io.pickoff.app.match.FeedObservation.Alias;
import io.pickoff.app.match.StatPalSport;
import static io.pickoff.app.feed.SeasonSchedule.objects;
import static io.pickoff.app.feed.SeasonSchedule.text;

import io.pickoff.app.match.CollectionTargets.Target;
import io.pickoff.app.match.CollectionTargets.TrackingReservation;
import io.pickoff.app.match.FeedObservation.LiveContent;
import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.TrackingMatch;

import org.jspecify.annotations.Nullable;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 슬롯 전체의 응답을 한 번 읽는다. 현재 대진과 동일 MAIN을 가진 다른 대진은 분리해 writer에 전달한다. */
public final class TrackingData {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final Map<Pair, List<JsonNode>> pairs = new HashMap<>();
    private final Map<Main, List<JsonNode>> mains = new HashMap<>();

    private record Pair(String league, String home, String away) {}

    private record Main(String league, String id) {}

    public static @Nullable Instant providerTime(FeedScope scope, JsonNode data) {
        return PreviewData.timestamp(
                data.path(scope instanceof FeedScope.Live ? "live_matches" : "match-stats"),
                "updated_ts",
                false);
    }

    /** 대회 전체 공유 범위는 보존하고 득점 이벤트·선수 통계 등 게시에 쓰지 않는 큰 배열을 제거한다. */
    public static JsonNode project(FeedScope scope, JsonNode body) {
        boolean live = scope instanceof FeedScope.Live;
        String root = live ? "live_matches" : "match-stats";
        var envelope = body.path(root);
        if (!envelope.isObject()
                || live
                        && (!envelope.path("league").isArray()
                                || providerTime(scope, body) == null)) {
            throw new IllegalArgumentException("라이브·상세 응답 형식 또는 갱신 시각 오류");
        }
        var projected = JSON.createObjectNode();
        var output = projected.putObject(root);
        copy(envelope, output, "updated_ts");
        if (live) {
            var leagues = output.putArray("league");
            for (var group : objects(envelope, "league")) {
                if (text(group, "id") == null) throw new IllegalArgumentException("라이브 대회 번호 누락");
                projectMatches(group, leagues.addObject(), "match");
            }
        } else {
            var group = envelope.path("tournament");
            if (!(scope instanceof FeedScope.Detail detail)
                    || !detail.tournamentId().equals(text(group, "id"))) {
                throw new IllegalArgumentException("상세 응답 대회 불일치");
            }
            projectMatches(group, output.putObject("tournament"), "matches");
        }
        return projected;
    }

    private static void projectMatches(JsonNode group, ObjectNode output, String key) {
        copy(group, output, "id");
        if (!group.hasNonNull(key)) throw new IllegalArgumentException("경기 목록 누락");
        var list = output.putArray(key);
        for (var row : objects(group, key)) {
            var result = list.addObject();
            copy(
                    row,
                    result,
                    "main_id",
                    "fallback_id_1",
                    "fallback_id_2",
                    "fallback_id_3",
                    "date",
                    "time",
                    "status");
            for (String side : List.of("home", "away"))
                copy(row.path(side), result.putObject(side), "id", "goals");
            copy(row.path("ft"), result.putObject("ft"), "home_goals", "away_goals");
            if (row.path("match_context").has("team_lineups")) {
                copy(row.path("match_context"), result.putObject("match_context"), "team_lineups");
            }
        }
    }

    private static void copy(JsonNode source, ObjectNode out, String... keys) {
        for (String key : keys) if (source.has(key)) out.set(key, source.get(key));
    }

    public TrackingData(FeedJob job, SharedFeed raw) {
        boolean live = job.scope() instanceof FeedScope.Live;
        var req = raw.request();
        if (!job.scope().equals(raw.scope())
                || !job.slotUtc().equals(raw.slotUtc())
                || req.endpoint() != PreviewData.endpoint(job.scope())
                || req.requestId() == null
                || req.requestId().isBlank()
                || req.checkedAt().isBefore(req.startedAt())
                || req.startedAt().isBefore(job.slotUtc())
                || !req.checkedAt().isBefore(job.slotEnd())
                || live && (!Objects.equals(job.scope().tournamentId(), req.tournamentId()) || req.requestedDate() != null)
                || !live
                        && (!(job.scope() instanceof FeedScope.Detail d)
                                || !d.tournamentId().equals(req.tournamentId())
                                || !Objects.equals(d.sourceDate(), req.requestedDate())))
            throw new IllegalArgumentException("추적 원 GET 범위 오류");
        if (!live && raw.sourceStatus() == 404 && raw.data() == null) return;
        if (raw.sourceStatus() != 200 || raw.data() == null)
            throw new IllegalArgumentException("추적 응답 누락");
        if (job.scope().sport() != StatPalSport.SOCCER) {
            LeagueFeed.requireLeague(job.scope(), raw.data());
            for (var game : raw.data().path("games"))
                mains.computeIfAbsent(new Main(req.tournamentId(), text(game, "id")), ignored -> new ArrayList<>()).add(game);
            return;
        }
        if (live) {
            var envelope = raw.data().path("live_matches");
            if (!envelope.path("league").isArray()
                    || req.providerUpdatedAt() == null
                    || !req.providerUpdatedAt().equals(providerTime(job.scope(), raw.data())))
                throw new IllegalArgumentException("라이브 시각 불일치");
            for (var group : objects(envelope, "league")) index(group, "match");
        } else {
            var group = raw.data().path("match-stats").path("tournament");
            if (!req.tournamentId().equals(text(group, "id")))
                throw new IllegalArgumentException("상세 대회 불일치");
            index(group, "matches");
        }
    }

    private void index(JsonNode group, String key) {
        if (!group.hasNonNull(key)) throw new IllegalArgumentException("추적 경기 목록 누락");
        String league = text(group, "id");
        for (var row : objects(group, key)) {
            pairs.computeIfAbsent(
                            new Pair(
                                    league,
                                    text(row.path("home"), "id"),
                                    text(row.path("away"), "id")),
                            ignored -> new ArrayList<>())
                    .add(row);
            String main = text(row, "main_id");
            if (main != null)
                mains.computeIfAbsent(new Main(league, main), ignored -> new ArrayList<>())
                        .add(row);
        }
    }

    public List<TrackingMatch> candidates(Target target, ObservedFixture.Request req) {
        var id = target.identity();
        if (id.leagueFeed()) {
            var result = new ArrayList<TrackingMatch>();
            for (var row : mains.getOrDefault(new Main(id.tournamentId(), target.sourceFixtureId()), List.of())) {
                var kickoff = LeagueFeed.instant(row);
                var start = ((TrackingReservation) target.reservation()).kickoffAt();
                if (kickoff == null || !kickoff.equals(start)) continue;
                var identity = new ObservedFixture.Identity(id.tournamentId(), id.season(), text(row, "home"), text(row, "away"));
                var status = text(row, "status");
                var phase = LeagueFeed.phase(StatPalSport.forTournament(id.tournamentId()), status);
                var observed = new ObservedFixture(req, identity, text(row, "id"), LeagueFeed.day(row), phase, status);
                boolean ended = phase == ObservedFixture.Phase.FINISHED;
                var home = score(row, "homeScore");
                var away = score(row, "awayScore");
                var content = new LiveContent(status, home, away, ended ? home : null, ended ? away : null);
                result.add(new TrackingMatch(observed, List.of(new Alias(
                        IdKind.MAIN, observed.sourceFixtureId())), content, null, kickoff));
            }
            return result.stream().distinct().toList();
        }
        var rows =
                new LinkedHashSet<>(
                        pairs.getOrDefault(
                                new Pair(id.tournamentId(), id.homeTeamId(), id.awayTeamId()),
                                List.of()));
        if (target.sourceFixtureId() != null)
            rows.addAll(
                    mains.getOrDefault(
                            new Main(id.tournamentId(), target.sourceFixtureId()), List.of()));
        var result = new ArrayList<TrackingMatch>();
        var kickoff = ((TrackingReservation) target.reservation()).kickoffAt();
        var expectedDay =
                target.sourceDate() != null
                        ? target.sourceDate()
                        : kickoff == null
                                ? null
                                : LocalDate.ofInstant(kickoff, java.time.ZoneOffset.UTC);
        for (var row : rows) {
            var main = text(row, "main_id");
            if (main == null) continue;
            LocalDate day = SeasonSchedule.sourceDate(row);
            if (req.requestedDate() != null && !req.requestedDate().equals(day)
                    || day != null && expectedDay != null && !day.equals(expectedDay)) continue;
            var pair =
                    new ObservedFixture.Identity(
                            id.tournamentId(),
                            id.season(),
                            text(row.path("home"), "id"),
                            text(row.path("away"), "id"));
            String status = text(row, "status");
            var fixture =
                    new ObservedFixture(req, pair, main, day, SeasonSchedule.phase(status), status);
            var ft = row.path("ft");
            var content =
                    new LiveContent(
                            status,
                            score(row.path("home"), "goals"),
                            score(row.path("away"), "goals"),
                            score(ft, "home_goals"),
                            score(ft, "away_goals"));
            var hint = row.path("match_context").path("team_lineups");
            result.add(
                    new TrackingMatch(
                            fixture,
                            SeasonSchedule.aliases(row, true),
                            content,
                            hint.isBoolean() ? hint.asBoolean() : null,
                            SeasonSchedule.kickoff(day, text(row, "time"))));
        }
        return List.copyOf(result);
    }

    static @Nullable Integer score(JsonNode node, String key) {
        String value = text(node, key);
        if (value == null || !value.matches("[0-9]+")) return null;
        try {
            int score = Integer.parseInt(value);
            return score <= 65535 ? score : null;
        } catch (NumberFormatException outOfRange) {
            return null;
        }
    }
}
