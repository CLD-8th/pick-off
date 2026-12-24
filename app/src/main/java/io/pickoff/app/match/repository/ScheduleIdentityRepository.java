package io.pickoff.app.match.repository;

import static io.pickoff.app.match.repository.TrackingRepository.instant;
import static io.pickoff.app.match.repository.TrackingRepository.utc;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.match.FeedObservation.Alias;
import io.pickoff.app.match.FeedObservation.IdKind;
import io.pickoff.app.match.FeedObservation.ScheduleEntry;
import io.pickoff.app.match.ObservedFixture.Endpoint;
import io.pickoff.app.match.ObservedFixture.Identity;
import io.pickoff.app.match.ObservedFixture.Phase;
import io.pickoff.app.match.ObservedFixture.Request;
import io.pickoff.app.match.ReviewCommand.IdentityAction;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.TournamentStage;
import io.pickoff.app.match.StatPalSport;
import io.pickoff.app.match.TrackingMatch;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** 대회 writer 잠금 안에서 정각 일정의 후보를 확인하고 최초 저장 또는 대진 보류를 적용한다. */
final class ScheduleIdentityRepository {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcClient jdbc;
    private final TrackingRepository tracking;

    ScheduleIdentityRepository(JdbcClient jdbc, TrackingRepository tracking) {
        this.jdbc = jdbc;
        this.tracking = tracking;
    }

    Optional<RoundKey> resolve(ScheduleEntry entry, Supplier<Instant> writerTime,
                               Consumer<Set<MatchCacheRepository.Key<?>>> invalidate) {
        var changed = new HashSet<MatchCacheRepository.Key<?>>();
        var result = resolve(entry, writerTime, changed);
        if (!changed.isEmpty()) invalidate.accept(changed);
        return result;
    }

    private Optional<RoundKey> resolve(ScheduleEntry entry, Supplier<Instant> writerTime,
                                       Set<MatchCacheRepository.Key<?>> changed) {
        var fixture = entry.fixture();
        var request = fixture.request();
        var pair = fixture.identity();
        if (request.endpoint() != Endpoint.SCHEDULE || request.requestedDate() != null || request.requestId().isBlank()
                || !Objects.equals(request.tournamentId(), pair.tournamentId()) || pair.season() == null
                || pair.season().isBlank() || request.checkedAt().isBefore(request.startedAt())
                || !entry.aliases().contains(new Alias(IdKind.MAIN, fixture.sourceFixtureId()))) {
            throw new IllegalArgumentException("시즌 일정의 원 요청, 시즌 또는 경기 번호가 일치하지 않습니다");
        }
        if (pair.homeTeamId() != null && pair.homeTeamId().equals(pair.awayTeamId())) {
            throw new IllegalArgumentException("일정의 홈·원정 팀 ID가 같습니다");
        }
        if (entry.kickoffAt() != null && fixture.sourceDate() != null
                && !fixture.sourceDate().equals(LocalDate.ofInstant(entry.kickoffAt(), ZoneOffset.UTC))) {
            throw new IllegalArgumentException("일정 원본 날짜와 UTC 킥오프가 일치하지 않습니다");
        }
        var league = jdbc.sql("""
                SELECT league_id,selection_rule,result_basis,market_key,sport_code FROM leagues
                WHERE sport_code=? AND origin='STATPAL' AND enabled AND src_league_id=? FOR UPDATE
                """).params(StatPalSport.forTournament(pair.tournamentId()).code(), pair.tournamentId()).query((r, i) -> new League(r.getBigDecimal(1).toBigIntegerExact(),
                        r.getString(2), r.getString(3), r.getString(4), r.getString(5))).optional();
        if (league.isEmpty()) return Optional.empty();
        var now = writerTime.get();
        if (request.checkedAt().isAfter(now)) throw new IllegalArgumentException("시즌 일정 확인 시각이 writer보다 늦습니다");
        var candidates = candidates(league.get(), entry);
        var fallback = candidates.stream().filter(row -> sharesFallback(row, entry)).toList();
        if (!fallback.isEmpty()) {
            if (fallback.size() == 1 && compatiblePair(fallback.getFirst(), entry)) {
                return useExisting(league.get(), fallback.getFirst(), entry, now, changed);
            }
            return hold(fallback, entry, now);
        }

        var possible = candidates.stream().filter(row -> !distinctFixture(row, entry)).toList();
        var exact = possible.stream().filter(row -> compatiblePair(row, entry) && sameSlot(row, entry)).toList();
        if (exact.size() == 1) return useOrHold(league.get(), exact.getFirst(), entry, now, changed);
        if (possible.size() == 1 && compatiblePair(possible.getFirst(), entry)) {
            return useOrHold(league.get(), possible.getFirst(), entry, now, changed);
        }
        if (!possible.isEmpty()) return hold(possible, entry, now);
        return Optional.of(insert(league.get(), entry, now, changed));
    }

    private Optional<RoundKey> useOrHold(League league, Candidate candidate, ScheduleEntry entry, Instant now,
                                         Set<MatchCacheRepository.Key<?>> changed) {
        return candidate.aliases().stream().anyMatch(entry.aliases()::contains)
                ? useExisting(league, candidate, entry, now, changed)
                : hold(List.of(candidate), entry, now);
    }

    private record League(BigInteger id, String selectionRule, String basis, String marketKey, String sport) {}

    private record Candidate(RoundKey round, @Nullable String home, @Nullable String away, @Nullable LocalDate date,
                             @Nullable Instant kickoff, TournamentStage stage, List<Alias> aliases) {}

    private static final String CANDIDATE_ROWS = """
            SELECT f.fixture_id,m.round_no,h.src_team_id AS home,a.src_team_id AS away,f.source_date,
                f.starts_at_utc,f.stage_key,f.stage_name,
                (SELECT JSON_ARRAYAGG(JSON_OBJECT('kind',s.id_kind,'value',CONVERT(s.source_value USING utf8mb4)))
                 FROM fixture_source_ids s WHERE s.fixture_id=f.fixture_id) AS aliases
            FROM fixtures f JOIN fixture_markets m ON m.fixture_id=f.fixture_id
            LEFT JOIN teams h ON h.team_id=f.home_team_id LEFT JOIN teams a ON a.team_id=f.away_team_id
            """;

    private List<Candidate> candidates(League league, ScheduleEntry entry) {
        return candidates(league, entry.fixture().identity(), entry.aliases(), entry.kickoffAt());
    }

    private List<Candidate> candidates(League league, Identity identity, List<Alias> aliases, @Nullable Instant kickoff) {
        return jdbc.sql(CANDIDATE_ROWS + """
                WHERE f.league_id=:league AND f.season_key=:season AND f.origin='STATPAL'
                    AND (EXISTS (SELECT 1 FROM fixture_source_ids s JOIN JSON_TABLE(:aliases,'$[*]' COLUMNS(
                            alias_kind VARCHAR(16) PATH '$.kind', alias_value VARCHAR(64) PATH '$.value')) ids
                        ON s.id_kind=ids.alias_kind AND s.source_value=ids.alias_value
                        WHERE s.fixture_id=f.fixture_id)
                        OR (f.starts_at_utc=:kickoff AND h.src_team_id=:home AND a.src_team_id=:away))
                ORDER BY f.fixture_id
                """).param("league", league.id()).param("season", identity.season())
                .param("kickoff", utc(kickoff)).param("home", identity.homeTeamId()).param("away", identity.awayTeamId())
                .param("aliases", JSON.writeValueAsString(aliases)).query(ScheduleIdentityRepository::candidate).list();
    }

    private static Candidate candidate(ResultSet row, int index) throws SQLException {
        var aliases = row.getString("aliases");
        return new Candidate(
                new RoundKey(new FixtureId(row.getBigDecimal("fixture_id").toBigIntegerExact()), row.getLong("round_no")),
                row.getString("home"), row.getString("away"), row.getObject("source_date", LocalDate.class),
                instant(row, "starts_at_utc"), new TournamentStage(row.getString("stage_key"), row.getString("stage_name")),
                aliases == null ? List.of() : Arrays.asList(JSON.readValue(aliases, Alias[].class)));
    }

    private static boolean sharesFallback(Candidate row, ScheduleEntry entry) {
        return row.aliases().stream().anyMatch(alias -> alias.kind() != IdKind.MAIN && entry.aliases().contains(alias));
    }

    private static boolean compatiblePair(Candidate row, ScheduleEntry entry) {
        var pair = entry.fixture().identity();
        return compatible(row.home(), pair.homeTeamId()) && compatible(row.away(), pair.awayTeamId())
                && (row.home() == null || !row.home().equals(pair.awayTeamId()))
                && (row.away() == null || !row.away().equals(pair.homeTeamId()));
    }

    private static boolean compatible(@Nullable String saved, @Nullable String observed) {
        return saved == null || observed == null || saved.equals(observed);
    }

    private static boolean sameSlot(Candidate row, ScheduleEntry entry) {
        if (!compatible(row.stage().id(), entry.tournamentStage().id())) return false;
        if (row.kickoff() != null && entry.kickoffAt() != null) return row.kickoff().equals(entry.kickoffAt());
        return row.date() != null && row.date().equals(entry.fixture().sourceDate());
    }

    private static boolean distinctFixture(Candidate row, ScheduleEntry entry) {
        var pair = entry.fixture().identity();
        if (row.home() == null || row.away() == null || pair.homeTeamId() == null || pair.awayTeamId() == null) return false;
        if (row.home().equals(pair.awayTeamId()) && row.away().equals(pair.homeTeamId())) return false;
        boolean separateFallback = row.aliases().stream().filter(alias -> alias.kind() != IdKind.MAIN).anyMatch(
                known -> entry.aliases().stream().anyMatch(incoming -> known.kind() == incoming.kind()
                        && !known.value().equals(incoming.value())));
        if (separateFallback && !sameSlot(row, entry)) return true;
        return !row.home().equals(pair.homeTeamId()) && !row.home().equals(pair.awayTeamId())
                && !row.away().equals(pair.homeTeamId()) && !row.away().equals(pair.awayTeamId());
    }

    private Optional<RoundKey> useExisting(League league, Candidate row, ScheduleEntry entry, Instant now,
                                           Set<MatchCacheRepository.Key<?>> changed) {
        if (!TrackingRepository.lockRound(jdbc, row.round())) return Optional.empty();
        var id = row.round().fixtureId().value();
        var accepted = jdbc.sql("""
                SELECT 1 FROM fixtures f JOIN prediction_rounds r ON r.fixture_id=f.fixture_id
                JOIN fixture_tracking t ON t.fixture_id=f.fixture_id
                WHERE f.fixture_id=? AND r.round_no=? AND f.schedule_obs_utc<?
                  AND (f.phase_obs_utc IS NULL OR f.phase_obs_utc<=?)
                  AND (r.reason IS NULL OR r.reason='POSTPONEMENT_TIMEOUT')
                  AND f.phase NOT IN ('LIVE','FINISHED','CANCELLED')
                  AND t.started_observed_at_utc IS NULL
                  AND NOT EXISTS (SELECT 1 FROM fixture_results x WHERE x.fixture_id=f.fixture_id)
                  AND NOT EXISTS (SELECT 1 FROM fixture_reviews v WHERE v.open_fixture_id=f.fixture_id AND v.review_kind='IDENTITY')
                  AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(t.evidence,'$.identityRecheckPending')),'false')<>'true'
                """).params(id, row.round().roundNo(), utc(entry.fixture().request().startedAt()),
                        utc(entry.fixture().request().startedAt())).query(Integer.class).optional();
        if (accepted.isEmpty()) return Optional.empty();

        var teams = teams(entry, changed);
        var stage = entry.tournamentStage();
        jdbc.sql("""
                UPDATE fixtures SET home_team_id=COALESCE(home_team_id,?),away_team_id=COALESCE(away_team_id,?),
                    stage_key=COALESCE(?,stage_key),stage_name=COALESCE(?,stage_name)
                WHERE fixture_id=?
                """).params(teams.home(), teams.away(), stage.id(), stage.name(), id).update();
        saveAliases(row.round(), entry.aliases());
        if (row.kickoff() != null && (row.home() == null && teams.home() != null || row.away() == null && teams.away() != null)) {
            changed.add(MatchCacheRepository.Calendar.of(league.id(), row.kickoff()));
        }
        if (stage.id() != null && !stage.id().equals(row.stage().id())
                || stage.name() != null && !stage.name().equals(row.stage().name())) {
            tracking.discardPendingPreviews(row.round());
            tracking.invalidateScheduleLineups(row.round(), entry.fixture().request().startedAt(), now);
        }
        return Optional.of(row.round());
    }

    private Optional<RoundKey> hold(List<Candidate> candidates, ScheduleEntry entry, Instant now) {
        record Evidence(String reason, Identity identity, List<Alias> aliases, @Nullable LocalDate sourceDate,
                        @Nullable Instant kickoff, TournamentStage stage, List<RoundKey> candidates,
                        @Nullable String homeTeamName, @Nullable String awayTeamName) {}
        var keys = candidates.stream().map(Candidate::round).toList();
        var aliases = entry.aliases().stream().distinct().sorted(Comparator.comparing(Alias::kind)
                .thenComparing(Alias::value)).toList();
        var evidence = new Evidence("AMBIGUOUS_SCHEDULE", entry.fixture().identity(), aliases, entry.fixture().sourceDate(),
                entry.kickoffAt(), entry.tournamentStage(), keys, entry.homeTeamName(), entry.awayTeamName());
        var json = JSON.writeValueAsString(evidence);
        var started = entry.fixture().request().startedAt();
        for (var key : keys) {
            if (TrackingRepository.lockRound(jdbc, key)) tracking.holdScheduleIdentity(key, json, started, now);
        }
        return Optional.empty();
    }

    private RoundKey insert(League league, ScheduleEntry entry, Instant now, Set<MatchCacheRepository.Key<?>> changed) {
        var f = entry.fixture();
        var teams = teams(entry, changed);
        return insert(league, f.identity().season(), entry.tournamentStage(), teams, f.sourceDate(), entry.kickoffAt(),
                f.phase(), f.sourceStatus(), f.request().startedAt(), entry.aliases(), now, changed);
    }

    private RoundKey insert(League league, String season, TournamentStage stage, Teams teams, @Nullable LocalDate sourceDate,
                            @Nullable Instant kickoff, Phase phase, @Nullable String status, Instant observedAt,
                            List<Alias> aliases, Instant now, Set<MatchCacheRepository.Key<?>> changed) {
        boolean postponed = phase == Phase.POSTPONED && (kickoff == null || !kickoff.isAfter(now));
        jdbc.sql("""
                INSERT INTO fixtures(league_id,sport_code,season_key,stage_key,stage_name,home_team_id,away_team_id,
                    source_date,starts_at_utc,phase,source_status,schedule_obs_utc)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                """).params(league.id(), league.sport(), season, stage.id(), stage.name(),
                teams.home(), teams.away(), sourceDate, postponed ? null : utc(kickoff),
                postponed ? "POSTPONED" : "SCHEDULED", status, utc(observedAt)).update();
        var id = jdbc.sql("SELECT LAST_INSERT_ID()").query(BigInteger.class).single();
        var key = new RoundKey(new FixtureId(id), 1);
        jdbc.sql("""
                INSERT INTO prediction_rounds(fixture_id,round_no,base_starts_at_utc,opens_at_utc,created_at_utc,postponed_since_utc)
                VALUES(?,1,?,?,?,?)
                """).params(id, utc(kickoff), kickoff == null ? null : utc(kickoff.minusSeconds(86400)), utc(now),
                postponed ? utc(now) : null).update();
        jdbc.sql("""
                INSERT INTO fixture_markets(fixture_id,round_no,selection_rule,result_basis,market_key,closes_at_utc)
                VALUES(?,1,?,?,?,?)
                """).params(id, league.selectionRule(), league.basis(), league.marketKey(),
                kickoff == null ? null : utc(kickoff.minusSeconds(300))).update();
        jdbc.sql("INSERT INTO fixture_tracking(fixture_id) VALUES(?)").param(id).update();
        saveAliases(key, aliases);
        var reason = scheduleDetailReason(phase);
        if (reason != null) tracking.requestScheduleDetail(key, reason, now);
        if (kickoff != null && !postponed) changed.add(MatchCacheRepository.Calendar.of(league.id(), kickoff));
        return key;
    }

    private record Original(League league, String tournament, String season, Candidate fixture) {}

    /** 대회와 근거가 가리키는 경기들을 PK 순서로 먼저 잠근다. */
    boolean lockReviewFixtures(RoundKey round, String candidateJson) {
        var original = original(round.fixtureId(), true).orElse(null);
        if (original == null) return false;
        var fixtureIds = new TreeSet<BigInteger>();
        fixtureIds.add(round.fixtureId().value());
        for (var row : scopedRows(original, candidateJson)) {
            candidates(original.league(), row.identity(), row.aliases(), row.kickoff())
                    .forEach(candidate -> fixtureIds.add(candidate.round().fixtureId().value()));
        }
        for (var id : fixtureIds) {
            if (jdbc.sql("SELECT fixture_id FROM fixtures WHERE fixture_id=? FOR UPDATE")
                    .param(id).query(BigInteger.class).optional().isEmpty()) return false;
        }
        return true;
    }

    Optional<FixtureId> applyReview(RoundKey round, IdentityAction action, String candidateJson, Instant now,
                                    Consumer<Set<MatchCacheRepository.Key<?>>> invalidate) {
        var original = original(round.fixtureId(), false).orElseThrow(ScheduleIdentityRepository::changedReview);
        var source = original.fixture();
        var rows = scopedRows(original, candidateJson);
        var eligible = rows.stream().filter(row -> switch (action) {
            case KEEP_ORIGINAL -> samePair(source, row) && sameSchedule(source, row)
                    && (row.kickoff() != null && row.kickoff().equals(source.kickoff()) || sharesAny(source, row));
            case SPLIT -> row.kickoff() != null && !sharesFallback(source, row)
                    && (!samePair(source, row) || !sameSchedule(source, row))
                    && (!samePair(source, row) || !Objects.equals(effectiveDate(source), row.sourceDate())
                        || row.aliases().stream().anyMatch(alias -> alias.kind() != IdKind.MAIN));
            case REPLACED -> row.official() && !samePair(source, row) && row.kickoff() != null
                    && row.kickoff().equals(source.kickoff()) && sameSchedule(source, row) && sharesFallback(source, row);
        }).toList();
        if (eligible.size() != 1) throw changedReview();
        var chosen = eligible.getFirst();
        var otherFixtures = candidates(original.league(), chosen.identity(), chosen.aliases(), chosen.kickoff()).stream()
                .filter(candidate -> !candidate.round().fixtureId().equals(round.fixtureId())).toList();
        var sameFixtures = otherFixtures.stream().filter(candidate -> samePair(candidate, chosen)
                && sameSchedule(candidate, chosen)).toList();
        if (action != IdentityAction.SPLIT) {
            if (!sameFixtures.isEmpty() || otherFixtures.stream().anyMatch(candidate -> sharesFallback(candidate, chosen))) {
                throw changedReview();
            }
            if (action == IdentityAction.KEEP_ORIGINAL) saveAliases(round, chosen.aliases());
            return Optional.empty();
        }

        if (sameFixtures.size() > 1) throw changedReview();
        var split = sameFixtures.isEmpty() ? null : sameFixtures.getFirst();
        if (otherFixtures.stream().anyMatch(candidate -> !candidate.equals(split) && sharesFallback(candidate, chosen))) {
            throw changedReview();
        }
        if (split != null) {
            saveAliases(split.round(), chosen.aliases());
            return Optional.of(split.round().fixtureId());
        }
        var changed = new HashSet<MatchCacheRepository.Key<?>>();
        var teams = teams(chosen.identity(), chosen.homeName(), chosen.awayName(), now, changed);
        if (teams.home() == null || teams.away() == null) throw changedReview();
        var created = insert(original.league(), original.season(), chosen.stage(), teams, chosen.sourceDate(), chosen.kickoff(),
                Phase.SCHEDULED, null, now, chosen.aliases(), now, changed);
        tracking.requestIdentityRecheck(created, now);
        invalidate.accept(changed);
        return Optional.of(created.fixtureId());
    }

    private Optional<Original> original(FixtureId fixture, boolean lockLeague) {
        var league = jdbc.sql("""
                SELECT l.league_id,l.selection_rule,l.result_basis,l.market_key,l.src_league_id,f.season_key,l.sport_code
                FROM fixtures f JOIN leagues l USING(league_id)
                WHERE f.fixture_id=? AND f.origin='STATPAL' AND l.origin='STATPAL' AND l.enabled
                """ + (lockLeague ? " FOR UPDATE OF l" : ""))
                .param(fixture.value()).query((row, index) -> new LeagueContext(
                        new League(row.getBigDecimal(1).toBigIntegerExact(), row.getString(2), row.getString(3), row.getString(4), row.getString(7)),
                        row.getString(5), row.getString(6))).optional();
        if (league.isEmpty()) return Optional.empty();
        var value = league.get();
        return jdbc.sql(CANDIDATE_ROWS + " WHERE f.fixture_id=?")
                .param(fixture.value()).query(ScheduleIdentityRepository::candidate).optional()
                .map(row -> new Original(value.league(), value.tournament(), value.season(), row));
    }

    private record LeagueContext(League league, String tournament, String season) {}

    private record ReviewedRow(Identity identity, List<Alias> aliases, @Nullable LocalDate sourceDate, @Nullable Instant kickoff,
                               TournamentStage stage, @Nullable String homeName, @Nullable String awayName, boolean official) {}

    private static List<ReviewedRow> scopedRows(Original original, String candidateJson) {
        return readEvidence(candidateJson).stream().filter(row ->
                original.tournament().equals(row.identity().tournamentId()) && original.season().equals(row.identity().season())
                && validTeamId(row.identity().homeTeamId()) && validTeamId(row.identity().awayTeamId())
                && !Objects.equals(row.identity().homeTeamId(), row.identity().awayTeamId())
                && row.aliases().stream().filter(alias -> alias.kind() == IdKind.MAIN).map(Alias::value).distinct().count() == 1
                && row.sourceDate() != null && (row.kickoff() == null
                    || row.sourceDate().equals(LocalDate.ofInstant(row.kickoff(), ZoneOffset.UTC))))
                .distinct().toList();
    }

    private static boolean validTeamId(@Nullable String value) {
        return value != null && !value.isBlank() && value.getBytes(StandardCharsets.UTF_8).length <= 64;
    }

    private static List<ReviewedRow> readEvidence(String candidateJson) {
        try {
            var root = JSON.readTree(candidateJson);
            if ("AMBIGUOUS_SCHEDULE".equals(root.path("reason").asString(""))) {
                if (!root.path("identity").isObject() || !root.path("aliases").isArray()) return List.of();
                var kickoff = root.path("kickoff").isString() ? Instant.parse(root.path("kickoff").asString()) : null;
                var date = root.path("sourceDate").isString() ? LocalDate.parse(root.path("sourceDate").asString())
                        : kickoff == null ? null : LocalDate.ofInstant(kickoff, ZoneOffset.UTC);
                var stage = root.path("stage").isObject() ? JSON.treeToValue(root.path("stage"), TournamentStage.class)
                        : new TournamentStage(null, null);
                return List.of(new ReviewedRow(JSON.treeToValue(root.path("identity"), Identity.class),
                        Arrays.stream(JSON.treeToValue(root.path("aliases"), Alias[].class))
                                .filter(Objects::nonNull).toList(), date, kickoff, stage,
                        root.path("homeTeamName").asString(null), root.path("awayTeamName").asString(null), true));
            }
            if (!root.path("request").isObject() || !root.path("rows").isArray()) return List.of();
            var request = JSON.treeToValue(root.path("request"), Request.class);
            return Arrays.stream(JSON.treeToValue(root.path("rows"), TrackingMatch[].class))
                    .filter(row -> row != null && row.fixture() != null && row.fixture().identity() != null
                            && request.equals(row.fixture().request())
                            && (request.endpoint() == Endpoint.LIVE || request.endpoint() == Endpoint.DETAIL
                                && request.coversDetail(row.fixture().identity(), row.fixture().sourceDate())))
                    .filter(row -> row.aliases().contains(new Alias(IdKind.MAIN, row.fixture().sourceFixtureId())))
                    .map(row -> new ReviewedRow(row.fixture().identity(), row.aliases(), row.fixture().sourceDate(),
                            row.kickoffAt(), new TournamentStage(null, null), null, null, request.endpoint() == Endpoint.DETAIL))
                    .toList();
        } catch (JacksonException | IllegalArgumentException | DateTimeException malformed) {
            return List.of();
        }
    }

    private static boolean samePair(Candidate candidate, ReviewedRow row) {
        return Objects.equals(candidate.home(), row.identity().homeTeamId())
                && Objects.equals(candidate.away(), row.identity().awayTeamId());
    }

    private static boolean sameSchedule(Candidate candidate, ReviewedRow row) {
        return compatible(candidate.stage().id(), row.stage().id()) && Objects.equals(effectiveDate(candidate), row.sourceDate())
                && (candidate.kickoff() == null || row.kickoff() == null || candidate.kickoff().equals(row.kickoff()));
    }

    private static @Nullable LocalDate effectiveDate(Candidate candidate) {
        return candidate.date() != null ? candidate.date()
                : candidate.kickoff() == null ? null : LocalDate.ofInstant(candidate.kickoff(), ZoneOffset.UTC);
    }

    private static boolean sharesAny(Candidate candidate, ReviewedRow row) {
        return candidate.aliases().stream().anyMatch(row.aliases()::contains);
    }

    private static boolean sharesFallback(Candidate candidate, ReviewedRow row) {
        return candidate.aliases().stream().anyMatch(alias -> alias.kind() != IdKind.MAIN && row.aliases().contains(alias));
    }

    private static ResponseStatusException changedReview() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "REVIEW_CHANGED");
    }

    static @Nullable String scheduleDetailReason(Phase phase) {
        return switch (phase) {
            case SCHEDULED, POSTPONED -> null;
            case CANCELLED -> "CANCEL_CANDIDATE";
            case UNKNOWN -> "UNKNOWN_STATUS";
            default -> "FEED_CONFLICT";
        };
    }

    private void saveAliases(RoundKey key, List<Alias> aliases) {
        for (var alias : aliases.stream().distinct().toList()) {
            jdbc.sql("""
                    INSERT INTO fixture_source_ids(fixture_id,id_kind,source_value) VALUES(?,?,?)
                    ON DUPLICATE KEY UPDATE source_value=fixture_source_ids.source_value
                    """).params(key.fixtureId().value(), alias.kind().name(), alias.value()).update();
        }
    }

    private record Teams(@Nullable BigInteger home, @Nullable BigInteger away) {}

    private Teams teams(ScheduleEntry entry, Set<MatchCacheRepository.Key<?>> changed) {
        return teams(entry.fixture().identity(), entry.homeTeamName(), entry.awayTeamName(),
                entry.fixture().request().startedAt(), changed);
    }

    private Teams teams(Identity pair, @Nullable String homeName, @Nullable String awayName,
                        Instant observed, Set<MatchCacheRepository.Key<?>> changed) {
        String sport = StatPalSport.forTournament(pair.tournamentId()).code();
        var home = pair.homeTeamId();
        var away = pair.awayTeamId();
        if (home != null && away != null && home.compareTo(away) > 0) {
            var awayId = team(sport, away, awayName, observed, changed);
            return new Teams(team(sport, home, homeName, observed, changed), awayId);
        }
        return new Teams(team(sport, home, homeName, observed, changed), team(sport, away, awayName, observed, changed));
    }

    private @Nullable BigInteger team(String sport, @Nullable String source, @Nullable String name, Instant observed,
                                      Set<MatchCacheRepository.Key<?>> changed) {
        if (source == null) return null;
        record TeamRow(BigInteger id, String name, Instant observed) {}
        var saved = jdbc.sql("""
                SELECT team_id,name,observed_at_utc FROM teams
                WHERE sport_code=? AND origin='STATPAL' AND src_team_id=? FOR UPDATE
                """).params(sport, source).query((row, index) -> new TeamRow(row.getBigDecimal(1).toBigIntegerExact(),
                        row.getString(2), instant(row, "observed_at_utc"))).optional();
        if (name == null || name.isBlank() || (saved.isPresent() && !observed.isAfter(saved.get().observed()))) {
            return saved.map(TeamRow::id).orElse(null);
        }
        jdbc.sql("""
                INSERT INTO teams(sport_code,src_team_id,name,observed_at_utc) VALUES(?,?,?,?) AS incoming
                ON DUPLICATE KEY UPDATE name=IF(incoming.observed_at_utc>teams.observed_at_utc,incoming.name,teams.name),
                    observed_at_utc=GREATEST(teams.observed_at_utc,incoming.observed_at_utc)
                """).params(sport, source, name, utc(observed)).update();
        if (saved.isPresent()) {
            if (!name.equals(saved.get().name())) changed.add(new MatchCacheRepository.TeamName(saved.get().id()));
            return saved.get().id();
        }
        return jdbc.sql("SELECT team_id FROM teams WHERE sport_code=? AND origin='STATPAL' AND src_team_id=?")
                .params(sport, source).query(BigInteger.class).optional().orElse(null);
    }
}
