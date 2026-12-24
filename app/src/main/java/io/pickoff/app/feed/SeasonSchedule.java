package io.pickoff.app.feed;

import io.pickoff.app.match.StatPalSport;
import io.pickoff.app.match.FeedObservation.Alias;
import io.pickoff.app.match.FeedObservation.IdKind;
import io.pickoff.app.match.FeedObservation.ScheduleEntry;
import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.TournamentStage;

import org.jspecify.annotations.Nullable;

import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** 하나의 성공한 정각 조회. entries가 비어 있어도 원 GET과 대회·시즌은 보존한다. */
public record SeasonSchedule(String league, String season, List<ScheduleEntry> entries) {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.uuuu").withResolverStyle(ResolverStyle.STRICT);
    private static final Set<String> STAGE_DESCRIPTOR_FIELDS = Set.of("stage_id", "name", "round", "is_current");

    public static SeasonSchedule read(FeedJob job, SharedFeed raw) {
        var request = raw.request();
        if (!(job.scope() instanceof FeedScope.Schedule scope) || !scope.equals(raw.scope()) || !job.slotUtc().equals(raw.slotUtc())
                || raw.sourceStatus() != 200 || raw.data() == null || request.endpoint() != ObservedFixture.Endpoint.SCHEDULE
                || !scope.tournamentId().equals(request.tournamentId()) || request.checkedAt().isBefore(request.startedAt())
                || !request.startedAt().truncatedTo(ChronoUnit.HOURS).equals(job.slotUtc())) {
            throw new IllegalArgumentException("정각 일정 원 GET의 대회·슬롯·응답을 확인할 수 없습니다");
        }
        if (scope.sport() != StatPalSport.SOCCER) {
            LeagueFeed.requireLeague(scope, raw.data());
            return LeagueFeed.schedule(scope.tournamentId(), raw);
        }
        var tournament = raw.data().path("matches").path("tournament");
        String league = text(tournament, "id");
        String season = text(tournament, "season");
        if (!scope.tournamentId().equals(league) || season == null) throw new IllegalArgumentException("일정 대회·시즌 불일치");
        if (!tournament.has("match") && !tournament.has("week") && !tournament.has("stage")) {
            throw new IllegalArgumentException("일정 경기 목록 누락");
        }
        var entries = new ArrayList<ScheduleEntry>();
        var outer = new TournamentStage(text(tournament, "stage_id"), null);
        readStage(tournament, outer, league, season, request, entries);
        var stages = objects(tournament, "stage");
        var stagesWithSchedules = stages.stream()
                .filter(SeasonSchedule::hasSchedule)
                .map(StageDescriptor::from)
                .collect(Collectors.toSet());
        for (var stage : stages) {
            if (!hasSchedule(stage)) {
                if (isRepeatedInactiveDescriptor(stage, stagesWithSchedules)) continue;
                throw new IllegalArgumentException("단계의 경기 목록 누락");
            }
            var descriptor = StageDescriptor.from(stage);
            var identity = new TournamentStage(descriptor.id() == null ? outer.id() : descriptor.id(), descriptor.name());
            readStage(stage, identity, league, season, request, entries);
        }
        return new SeasonSchedule(league, season, List.copyOf(entries));
    }

    private static boolean hasSchedule(JsonNode stage) {
        return stage.has("match") || stage.has("week");
    }

    private static boolean isRepeatedInactiveDescriptor(JsonNode stage, Set<StageDescriptor> stagesWithSchedules) {
        if (!STAGE_DESCRIPTOR_FIELDS.containsAll(stage.propertyNames())) return false;
        var current = stage.path("is_current");
        boolean inactive = (current.isBoolean() && !current.booleanValue())
                || "false".equalsIgnoreCase(text(stage, "is_current"));
        var descriptor = StageDescriptor.from(stage);
        return inactive && descriptor.id() != null && descriptor.name() != null && descriptor.round() != null
                && stagesWithSchedules.contains(descriptor);
    }

    private record StageDescriptor(@Nullable String id, @Nullable String name, @Nullable String round) {
        static StageDescriptor from(JsonNode stage) {
            return new StageDescriptor(text(stage, "stage_id"), text(stage, "name"), text(stage, "round"));
        }
    }

    private static void readStage(JsonNode node, TournamentStage stage, String league, String season,
                                  ObservedFixture.Request request, List<ScheduleEntry> entries) {
        readMatches(node, stage, league, season, request, entries);
        for (var week : objects(node, "week")) {
            if (!week.has("match")) throw new IllegalArgumentException("라운드의 경기 목록 누락");
            readMatches(week, stage, league, season, request, entries);
        }
    }

    private static void readMatches(JsonNode node, TournamentStage stage, String league, String season,
                                    ObservedFixture.Request request, List<ScheduleEntry> entries) {
        for (var row : objects(node, "match")) {
            var ids = aliases(row, false);
            String mainId = text(row, "main_id");
            if (mainId == null) throw new IllegalArgumentException("일정 경기의 main_id 누락");
            var home = row.path("home");
            var away = row.path("away");
            var identity = new ObservedFixture.Identity(league, season, text(home, "id"), text(away, "id"));
            var status = text(row, "status");
            LocalDate date = sourceDate(row);
            var fixture = new ObservedFixture(request, identity, mainId, date, phase(status), status);
            entries.add(new ScheduleEntry(fixture, ids, kickoff(date, text(row, "time")), text(home, "name"), text(away, "name"), stage));
        }
    }

    static @Nullable LocalDate sourceDate(JsonNode row) {
        var date = text(row, "date");
        return date == null || date.equalsIgnoreCase("TBD") ? null : LocalDate.parse(date, DATE);
    }

    public static List<Alias> aliases(JsonNode row, boolean includeThird) {
        var aliases = new ArrayList<Alias>();
        for (IdKind kind : IdKind.values()) {
            var value = text(row, kind.field);
            if (value != null && (includeThird || kind != IdKind.FALLBACK_3)) aliases.add(new Alias(kind, value));
        }
        return List.copyOf(aliases);
    }

    static List<JsonNode> objects(JsonNode parent, String key) {
        var value = parent.get(key);
        if (value == null) return List.of();
        if (value.isObject()) return List.of(value);
        if (!value.isArray()) throw new IllegalArgumentException("일정 목록 형식 오류: " + key);
        var items = new ArrayList<JsonNode>();
        for (var item : value) {
            if (!item.isObject()) throw new IllegalArgumentException("일정 항목 형식 오류: " + key);
            items.add(item);
        }
        return items;
    }

    static @Nullable String text(JsonNode node, String field) {
        var v = node.path(field);
        if (!v.isString() && !v.isIntegralNumber()) return null;
        String text = v.asString().strip();
        return text.isEmpty() ? null : text;
    }

    static @Nullable Instant kickoff(@Nullable LocalDate date, @Nullable String time) {
        if (date == null || time == null) return null;
        try { return date.atTime(LocalTime.parse(time)).toInstant(ZoneOffset.UTC); }
        catch (DateTimeParseException undetermined) { return null; }
    }

    static ObservedFixture.Phase phase(@Nullable String status) {
        if (status == null) return ObservedFixture.Phase.UNKNOWN;
        return switch (status) {
            case "NS", "Not Started" -> ObservedFixture.Phase.SCHEDULED;
            case "FT", "AET", "FT_PEN", "Full-time", "After Extra Time", "After Penalties" ->
                    ObservedFixture.Phase.FINISHED;
            case "Canc.", "Cancelled", "Canceled" -> ObservedFixture.Phase.CANCELLED;
            case "Postp.", "Postponed" -> ObservedFixture.Phase.POSTPONED;
            case "Int.", "Interrupted" -> ObservedFixture.Phase.INTERRUPTED;
            case "Delayed" -> ObservedFixture.Phase.DELAYED;
            case "HT", "Half-time", "Extra Time" -> ObservedFixture.Phase.LIVE;
            default ->
                    status.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]")
                            ? ObservedFixture.Phase.SCHEDULED
                            : status.matches("[0-9]+(?:\\+[0-9]+)?")
                                    ? ObservedFixture.Phase.LIVE
                                    : ObservedFixture.Phase.UNKNOWN;
        };
    }
}
