package io.pickoff.app.match.repository;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.match.CalendarEntry;
import io.pickoff.app.match.CollectionTargets;
import io.pickoff.app.match.DecisionWrite;
import io.pickoff.app.match.FeedObservation;
import io.pickoff.app.match.FixtureMarket;
import io.pickoff.app.match.FixtureResult;
import io.pickoff.app.match.ManualFixtureCommand;
import io.pickoff.app.match.MarketPrices;
import io.pickoff.app.match.StatPalSport;
import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.ResultEvidence.Score;
import io.pickoff.app.match.ReviewCommand;
import io.pickoff.app.match.ReviewResult;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.RoundSnapshot;
import io.pickoff.app.match.RoundState;
import io.pickoff.app.match.ScheduleObservation;
import io.pickoff.app.match.dto.FixtureDetail;
import io.pickoff.app.match.dto.FixturePreview;
import io.pickoff.app.match.dto.FixtureSummary;
import io.pickoff.app.match.dto.FixtureSummary.Team;
import io.pickoff.app.match.dto.LeagueList;

import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import tools.jackson.databind.json.JsonMapper;

/** 경기·현재 시장·프리뷰·실제 경기 결과의 writer 저장소. */
@Repository
public class MatchRepository {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final JdbcClient jdbc;
    private final PreviewTasks previews;
    private final TrackingRepository tracking;
    private final ScheduleIdentityRepository schedules;

    public TrackingRepository tracking() {
        return tracking;
    }

    public MatchRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
        this.previews = new PreviewTasks(jdbc);
        this.tracking = new TrackingRepository(jdbc);
        this.schedules = new ScheduleIdentityRepository(jdbc, tracking);
    }

    public List<LeagueList.League> findEnabledLeagues() {
        return jdbc.sql("""
                SELECT league_id,name,sport_code FROM leagues WHERE enabled ORDER BY league_id
                """).query((row, i) -> new LeagueList.League(row.getBigDecimal("league_id").toPlainString(),
                        row.getString("name"), row.getString("sport_code"))).list();
    }

    public List<FixtureSummary> findFixtures(Instant fromInclusive, Instant toExclusive,
                                             @Nullable BigInteger leagueId, @Nullable FixtureCursor after, int fetchSize) {
        return jdbc.sql("""
                SELECT f.fixture_id,f.league_id,f.starts_at_utc,f.phase,f.home_team_id,f.away_team_id,
                       h.name AS home_name,a.name AS away_name
                FROM fixtures f JOIN leagues l ON l.league_id=f.league_id
                LEFT JOIN teams h ON h.team_id=f.home_team_id LEFT JOIN teams a ON a.team_id=f.away_team_id
                WHERE l.enabled AND f.starts_at_utc>=:first AND f.starts_at_utc<:last
                   AND (:league IS NULL OR f.league_id=:league)
                   AND (:afterAt IS NULL OR f.starts_at_utc>:afterAt OR (f.starts_at_utc=:afterAt AND f.fixture_id>:afterId))
                ORDER BY f.starts_at_utc,f.fixture_id LIMIT :size
                """).param("first", utc(fromInclusive)).param("last", utc(toExclusive)).param("league", leagueId)
                .param("afterAt", after == null ? null : utc(after.startsAt()))
                .param("afterId", after == null ? null : after.fixtureId().value()).param("size", fetchSize)
                .query((r, i) -> new FixtureSummary(r.getBigDecimal("fixture_id").toPlainString(),
                        r.getBigDecimal("league_id").toPlainString(), team(r, "home"), team(r, "away"),
                        TrackingRepository.instant(r, "starts_at_utc"), ObservedFixture.Phase.valueOf(r.getString("phase"))))
                .list();
    }

    public Map<BigInteger, List<CalendarEntry>> findLeagueDays(List<BigInteger> leagueIds,
                                                               Instant fromInclusive, Instant toExclusive) {
        return jdbc.sql("""
                SELECT f.league_id,f.fixture_id,f.starts_at_utc,f.home_team_id,f.away_team_id,f.phase
                FROM fixtures f JOIN leagues l ON l.league_id=f.league_id
                WHERE l.enabled AND f.league_id IN (:leagues) AND f.starts_at_utc>=:first AND f.starts_at_utc<:last
                ORDER BY f.league_id,f.starts_at_utc,f.fixture_id
                """).param("leagues", leagueIds).param("first", utc(fromInclusive)).param("last", utc(toExclusive))
                .query(rows -> {
                    var days = new HashMap<BigInteger, List<CalendarEntry>>();
                    while (rows.next()) {
                        var leagueId = rows.getBigDecimal("league_id").toBigIntegerExact();
                        var entry = new CalendarEntry(new FixtureId(rows.getBigDecimal("fixture_id").toBigIntegerExact()),
                                TrackingRepository.instant(rows, "starts_at_utc"), id(rows, "home_team_id"),
                                id(rows, "away_team_id"), ObservedFixture.Phase.valueOf(rows.getString("phase")));
                        days.computeIfAbsent(leagueId, ignored -> new ArrayList<>()).add(entry);
                    }
                    return days;
                });
    }

    public Map<BigInteger, String> findTeamNames(Set<BigInteger> teamIds) {
        if (teamIds.isEmpty()) return Map.of();
        return jdbc.sql("SELECT team_id,name FROM teams WHERE team_id IN (:teams)").param("teams", teamIds)
                .query(rs -> {
                    var names = new HashMap<BigInteger, String>();
                    while (rs.next()) names.put(rs.getBigDecimal(1).toBigIntegerExact(), rs.getString(2));
                    return Map.copyOf(names);
                });
    }

    public Map<FixtureId, ListState> findFixtureListStates(List<FixtureId> ids) {
        if (ids.isEmpty()) return Map.of();
        return jdbc.sql("SELECT " + MARKET_FIELDS + "," + ADMISSION_FIELDS + """
                ,r.opens_at_utc,(r.snapshot IS NOT NULL OR r.reason IS NOT NULL) AS round_closed,
                t.live_home,t.live_away,t.feed_at_utc,t.seen_at_utc
                """ + MARKET_TABLES + """
                JOIN prediction_rounds r ON r.fixture_id=m.fixture_id AND r.round_no=m.round_no
                WHERE f.fixture_id IN (:ids) AND t.fixture_id IS NOT NULL
                """).param("ids", ids.stream().map(FixtureId::value).toList()).query(rows -> {
                    var states = new HashMap<FixtureId, ListState>();
                    while (rows.next()) {
                        var market = market(rows);
                        states.put(market.currentRound().fixtureId(), new ListState(market,
                                TrackingRepository.instant(rows, "opens_at_utc"), rows.getBoolean("round_closed"),
                                rows.getBoolean("earlier_open"), TrackingRepository.instant(rows, "writer_now"), score(rows)));
                    }
                    return Map.copyOf(states);
                });
    }

    public Optional<DetailRow> findFixtureDetail(FixtureId fixtureId) {
        return jdbc.sql("SELECT " + MARKET_FIELDS + "," + RoundRepository.ROUND_FIELDS + "," + ADMISSION_FIELDS + """
                ,f.league_id,h.name AS home_name,a.name AS away_name,t.fixture_id AS tracking_id,
                r.round_no AS detail_round,t.detail_step,t.next_detail_at_utc,t.live_home,t.live_away,t.feed_at_utc,t.seen_at_utc,
                CASE WHEN r.snapshot IS NULL THEN (SELECT JSON_OBJECTAGG(section_kind,
                        JSON_OBJECT('state',display_state,'checkedAt',checked_at_utc,'data',payload))
                    FROM fixture_preview_sections p WHERE p.fixture_id=f.fixture_id) END AS preview
                """ + MARKET_TABLES + """
                LEFT JOIN prediction_rounds r ON r.fixture_id=m.fixture_id AND r.round_no=m.round_no
                WHERE f.fixture_id=?
                """).param(fixtureId.value()).query((r, i) -> {
                    if (r.getObject("detail_round") == null || r.getObject("tracking_id") == null) {
                        throw new IllegalStateException("경기의 시장·현재 회차·추적 중 누락된 행이 있습니다");
                    }
                    var market = market(r);
                    var round = RoundRepository.round(market.currentRound(), r);
                    return new DetailRow(r.getBigDecimal("league_id").toBigIntegerExact(), team(r, "home"),
                            team(r, "away"), market, round, r.getBoolean("earlier_open"),
                            TrackingRepository.instant(r, "writer_now"), livePreview(r.getString("preview")), score(r));
                }).optional();
    }

    private static FixturePreview livePreview(@Nullable String json) {
        if (json == null) return fixturePreview(null, null, null);
        var sections = JSON.readTree(json);
        return fixturePreview(RoundSnapshotReader.preview(sections.path("STANDINGS")),
                RoundSnapshotReader.preview(sections.path("H2H")), RoundSnapshotReader.preview(sections.path("LINEUPS")));
    }

    public static FixturePreview fixturePreview(RoundSnapshot.@Nullable Preview standings,
                                                 RoundSnapshot.@Nullable Preview h2h,
                                                 RoundSnapshot.@Nullable Preview lineups) {
        return new FixturePreview(section(standings, FixturePreview.Standings.class),
                section(h2h, FixturePreview.HeadToHead.class), section(lineups, FixturePreview.Lineups.class));
    }

    private static <T> FixturePreview.Section<T> section(RoundSnapshot.@Nullable Preview preview, Class<T> type) {
        if (preview == null) return new FixturePreview.Section<>(RoundSnapshot.Display.UNAVAILABLE, null, null);
        var data = preview.dataJson() == null ? null : JSON.readValue(preview.dataJson(), type);
        return new FixturePreview.Section<>(preview.state(), preview.checkedAt(), data);
    }

    private static @Nullable Team team(ResultSet row, String side) throws SQLException {
        var id = row.getBigDecimal(side + "_team_id");
        return id == null ? null : new Team(id.toPlainString(), row.getString(side + "_name"));
    }

    private static @Nullable BigInteger id(ResultSet row, String column) throws SQLException {
        var value = row.getBigDecimal(column);
        return value == null ? null : value.toBigIntegerExact();
    }

    private static FixtureDetail.@Nullable Score score(ResultSet row) throws SQLException {
        var home = row.getObject("live_home", Integer.class);
        var away = row.getObject("live_away", Integer.class);
        return home == null && away == null ? null : new FixtureDetail.Score(home, away,
                TrackingRepository.instant(row, "feed_at_utc"), TrackingRepository.instant(row, "seen_at_utc"));
    }

    public record PublicFixtureState(BigInteger leagueId, @Nullable Instant startsAt, ObservedFixture.Phase phase,
                                     FixtureDetail.@Nullable Score score, @Nullable Instant resultAt) {}

    public Optional<PublicFixtureState> findPublicFixtureState(FixtureId id) {
        return jdbc.sql("""
                SELECT f.league_id,f.starts_at_utc,f.phase,t.live_home,t.live_away,t.feed_at_utc,t.seen_at_utc,x.decided_at_utc
                FROM fixtures f LEFT JOIN fixture_tracking t USING(fixture_id)
                LEFT JOIN fixture_results x USING(fixture_id) WHERE f.fixture_id=?
                """).param(id.value()).query((r, i) -> new PublicFixtureState(r.getBigDecimal(1).toBigIntegerExact(),
                        TrackingRepository.instant(r, "starts_at_utc"), ObservedFixture.Phase.valueOf(r.getString("phase")),
                        score(r), TrackingRepository.instant(r, "decided_at_utc"))).optional();
    }

    public record FixtureCursor(Instant startsAt, FixtureId fixtureId) {}

    public CollectionTargets findCollectionTargets(Instant now) {
        var tournaments = jdbc.sql("""
                SELECT CONVERT(src_league_id USING utf8mb4) FROM leagues
                WHERE enabled AND origin='STATPAL' AND (sport_code='soccer' OR
                      (sport_code,src_league_id) IN (('basketball','nba'),('american_football','nfl'),('hockey','nhl')))
                ORDER BY league_id
                """).query(String.class).list();
        var targets = new java.util.ArrayList<>(previews.discover(now));
        targets.addAll(tracking.discover(now));
        return new CollectionTargets(tournaments, List.copyOf(targets));
    }

    public Optional<CollectionTargets.PreviewWork> reservePreview(CollectionTargets.Target target, ObservedFixture.Endpoint item, Instant slot, @Nullable Long finalCount) {
        return previews.reserve(target, item, slot, finalCount);
    }

    public boolean pendingPreview(CollectionTargets.Target target, boolean lock, @Nullable Instant started) {
        if (lock && !lockCurrentRound(target.round())) return false;
        return eligiblePreview(target.round(), target.identity(), (CollectionTargets.PreviewReservation) target.reservation(),
                target.work().item().name(), started) && previews.pending(target, lock);
    }

    public boolean movePreview(CollectionTargets.Target target, Instant next, boolean recovery) {
        return pendingPreview(target, true, null) && previews.move(target, next, recovery);
    }

    public void finishPreview(long id, CollectionTargets.PreviewResult result, @Nullable String requestId) {
        previews.finish(id, result, requestId);
    }

    public OptionalLong countFinalMeetings(String firstSourceTeamId, String secondSourceTeamId) {
        return jdbc.sql("""
                SELECT (SELECT COUNT(*) FROM fixtures f JOIN fixture_results r USING (fixture_id)
                        WHERE f.origin='STATPAL' AND r.decision='FINAL' AND
                           ((f.home_team_id=a.team_id AND f.away_team_id=b.team_id) OR (f.home_team_id=b.team_id AND f.away_team_id=a.team_id)))
                FROM teams a JOIN teams b ON b.sport_code=a.sport_code
                WHERE a.sport_code='soccer' AND a.src_team_id=? AND b.src_team_id=? AND a.team_id<>b.team_id
                """).params(firstSourceTeamId, secondSourceTeamId).query(Long.class).optional()
                .map(OptionalLong::of).orElseGet(OptionalLong::empty);
    }

    public Optional<RoundKey> resolveScheduledFixture(FeedObservation.ScheduleEntry entry,
                                                      Consumer<Set<MatchCacheRepository.Key<?>>> invalidate) {
        return schedules.resolve(entry, this::readWriterTime, invalidate);
    }

    public Optional<FixtureId> recordSourceIds(FeedObservation.SourceIds observed) {
        return resolveSourceIds(observed, true);
    }

    public Optional<FixtureId> resolveSourceIds(FeedObservation.SourceIds observed, boolean learn) {
        var pair = observed.identity();
        var endpoint = observed.request().endpoint();
        if ((endpoint != ObservedFixture.Endpoint.PREMATCH_ODDS
                        && endpoint != ObservedFixture.Endpoint.LIVE
                        && (learn || endpoint != ObservedFixture.Endpoint.DETAIL))
                || (endpoint == ObservedFixture.Endpoint.PREMATCH_ODDS
                        && observed.request().tournamentId() == null)
                || (observed.request().tournamentId() != null
                        && !observed.request().tournamentId().equals(pair.tournamentId()))
                || pair.season() == null
                || pair.homeTeamId() == null
                || pair.awayTeamId() == null
                || observed.aliases().isEmpty()) {
            return Optional.empty();
        }
        var league = jdbc.sql("SELECT league_id FROM leagues WHERE enabled AND origin='STATPAL' AND sport_code=? AND src_league_id=? FOR UPDATE")
                .params(StatPalSport.forTournament(pair.tournamentId()).code(), pair.tournamentId()).query(BigInteger.class).optional();
        if (league.isEmpty()) return Optional.empty();
        var rows = jdbc.sql("""
                SELECT f.fixture_id,s.id_kind,s.source_value FROM fixtures f
                JOIN teams h ON h.team_id=f.home_team_id JOIN teams a ON a.team_id=f.away_team_id
                JOIN fixture_source_ids s ON s.fixture_id=f.fixture_id
                WHERE f.league_id=:league AND f.season_key=:season AND f.origin='STATPAL' AND h.src_team_id=:home AND a.src_team_id=:away
                  AND (:day IS NULL OR f.source_date IS NULL OR f.source_date=:day)
                """).param("league", league.get()).param("season", pair.season())
                .param("home", pair.homeTeamId()).param("away", pair.awayTeamId())
                .param("day", observed.sourceDate()).query((row, i) -> new KnownId(new FixtureId(row.getBigDecimal(1).toBigIntegerExact()),
                        new FeedObservation.Alias(FeedObservation.IdKind.valueOf(row.getString(2)), row.getString(3)))).list();
        var matches = rows.stream().filter(row -> observed.aliases().contains(row.alias())).toList();
        var fallback = matches.stream().filter(row -> row.alias().kind() != FeedObservation.IdKind.MAIN).toList();
        var candidates = (fallback.isEmpty() ? matches : fallback).stream().map(KnownId::fixture).distinct().toList();
        if (candidates.size() != 1) return Optional.empty();
        var fixture = candidates.getFirst();
        // 공유 MAIN은 허용하되 관측한 번호 중 하나라도 다른 경기에만 연결돼 있으면 붙이지 않는다.
        var confirmed = matches.stream().filter(row -> row.fixture().equals(fixture)).map(KnownId::alias).toList();
        if (matches.stream().anyMatch(row -> !confirmed.contains(row.alias()))) return Optional.empty();
        var current = jdbc.sql("""
                SELECT f.fixture_id FROM fixtures f JOIN teams h ON h.team_id=f.home_team_id
                JOIN teams a ON a.team_id=f.away_team_id
                WHERE f.fixture_id=:fixture AND f.league_id=:league AND f.origin='STATPAL' AND f.season_key=:season
                  AND h.src_team_id=:home AND a.src_team_id=:away AND (:day IS NULL OR f.source_date IS NULL OR f.source_date=:day)
                FOR UPDATE OF f
                """).param("fixture", fixture.value()).param("league", league.get()).param("season", pair.season())
                .param("home", pair.homeTeamId()).param("away", pair.awayTeamId()).param("day", observed.sourceDate())
                .query(BigInteger.class).optional();
        if (current.isEmpty()) return Optional.empty();
        if (jdbc.sql("SELECT 1 FROM fixture_reviews WHERE fixture_id=? AND review_kind='IDENTITY' AND state='OPEN'")
                .param(fixture.value()).query(Integer.class).optional().isPresent()) return Optional.empty();
        if (!learn) return Optional.of(fixture);
        for (var alias : observed.aliases()) {
            jdbc.sql("""
                    INSERT INTO fixture_source_ids(fixture_id,id_kind,source_value) VALUES (?,?,?)
                    ON DUPLICATE KEY UPDATE source_value=fixture_source_ids.source_value
                    """).params(fixture.value(), alias.kind().name(), alias.value()).update();
        }
        return Optional.of(fixture);
    }

    private record KnownId(FixtureId fixture, FeedObservation.Alias alias) {}

    public enum LiveWrite { APPLIED, DUPLICATE, STALE, CONFLICT }

    public LiveWrite updateLive(RoundKey round, ObservedFixture.Identity identity, ObservedFixture.Request request,
                                FeedObservation.Live live, Instant writerNow) {
        var target = tracking.state(round, true);
        if (target.isEmpty()
                || !target.get().identity().equals(identity)
                || request.endpoint() != ObservedFixture.Endpoint.LIVE
                || request.startedAt().isBefore(target.get().edition())) return LiveWrite.STALE;
        return tracking.live(target.get(), request, live, writerNow);
    }

    public boolean lockIdentityReviewFixtures(RoundKey round, String evidenceJson) {
        return schedules.lockReviewFixtures(round, evidenceJson);
    }

    public Optional<FixtureId> applyIdentityMapping(RoundKey round, ReviewCommand.IdentityAction action,
                                                     String evidenceJson, Instant now,
                                                     Consumer<Set<MatchCacheRepository.Key<?>>> invalidate) {
        return schedules.applyReview(round, action, evidenceJson, now, invalidate);
    }

    public void recordReplacementPhase(FixtureId fixture, Instant now) {
        jdbc.sql("UPDATE fixtures SET phase='CANCELLED',phase_obs_utc=? WHERE fixture_id=? AND origin='STATPAL'")
                .params(utc(now), fixture.value()).update();
    }

    public void updateTracking(RoundKey round, ReviewResult.Step step, @Nullable String reason, @Nullable Instant nextCheckAt) {
        boolean due = step == ReviewResult.Step.DUE || step == ReviewResult.Step.DUE_RECHECK || step == ReviewResult.Step.WAIT_HOUR;
        if (due != (nextCheckAt != null) || step != ReviewResult.Step.IDLE && reason == null
                || step == ReviewResult.Step.WAIT_HOUR && !nextCheckAt.equals(nextCheckAt.truncatedTo(java.time.temporal.ChronoUnit.HOURS))) {
            throw new IllegalArgumentException("추적 단계의 다음 예약 시각 또는 사유가 잘못됐습니다");
        }
        if (lockCurrentRound(round)) {
            jdbc.sql("UPDATE fixture_tracking SET detail_step=?,detail_reason=?,next_detail_at_utc=? WHERE fixture_id=?")
                    .params(step.name(), reason, nextCheckAt == null ? null : utc(nextCheckAt), round.fixtureId().value()).update();
        }
    }

    public List<RoundKey> findHourlyWaiters(String league, String season, Instant slot, BigInteger afterFixtureId) {
        return jdbc.sql("""
                SELECT f.fixture_id,m.round_no FROM fixture_tracking t JOIN fixtures f USING (fixture_id)
                JOIN leagues l USING (league_id) JOIN fixture_markets m USING (fixture_id)
                JOIN prediction_rounds r ON r.fixture_id=f.fixture_id AND r.round_no=m.round_no
                WHERE t.detail_step='WAIT_HOUR' AND t.next_detail_at_utc<=? AND f.fixture_id>?
                  AND l.enabled AND l.sport_code=? AND l.src_league_id=? AND f.season_key=?
                  AND f.origin='STATPAL' AND r.reason IS NULL ORDER BY f.fixture_id LIMIT 100
                """).params(utc(slot), afterFixtureId, StatPalSport.forTournament(league).code(), league, season).query((row, i) ->
                        new RoundKey(new FixtureId(row.getBigDecimal(1).toBigIntegerExact()), row.getLong(2))).list();
    }

    public boolean advanceHourlyWait(RoundKey round, String league, String season, Instant slot, Instant checkedAt) {
        if (!lockCurrentRound(round)) return false;
        Instant next = io.pickoff.app.common.time.CollectionSlot.after(checkedAt);
        return jdbc.sql("""
                UPDATE fixture_tracking t SET t.detail_step='DUE_RECHECK',t.next_detail_at_utc=?
                WHERE t.fixture_id=? AND t.detail_step='WAIT_HOUR' AND t.next_detail_at_utc<=?
                  AND EXISTS (SELECT 1 FROM fixtures f JOIN leagues l USING (league_id)
                              WHERE f.fixture_id=t.fixture_id AND f.origin='STATPAL' AND l.enabled AND l.sport_code=?
                                AND l.src_league_id=? AND f.season_key=?)
                """).params(utc(next), round.fixtureId().value(), utc(slot), StatPalSport.forTournament(league).code(), league, season).update() == 1;
    }

    public record DetailRow(BigInteger leagueId, @Nullable Team home, @Nullable Team away,
                            FixtureMarket market, RoundState currentRound, boolean earlierRefundsOpen, Instant writerNow,
                            FixturePreview preview, FixtureDetail.@Nullable Score score) {}

    public record ListState(FixtureMarket market, @Nullable Instant opensAt, boolean roundClosed,
                            boolean earlierRefundsOpen, Instant writerNow, FixtureDetail.@Nullable Score score) {}

    private static final String ADMISSION_FIELDS = """
            UTC_TIMESTAMP(6) AS writer_now,
            EXISTS (SELECT 1 FROM predictions p WHERE p.fixture_id=f.fixture_id AND p.round_no<m.round_no
                    AND p.status='OPEN') AS earlier_open
            """;

    private static final String MARKET_FIELDS = """
            f.fixture_id,f.origin,f.season_key,f.home_team_id,f.away_team_id,f.source_date,f.phase,
            f.schedule_obs_utc,f.phase_obs_utc,f.starts_at_utc,
            l.src_league_id,h.src_team_id AS source_home,a.src_team_id AS source_away,
            m.round_no,m.closes_at_utc,m.closed_at_utc,m.selection_rule,m.result_basis,m.availability,
            m.home_odds,m.draw_odds,m.away_odds,m.odds_source,m.bookmaker_key,m.bookmaker_name,
            m.quoted_at_utc,m.quote_checked_at_utc,m.published_at_utc,m.odds_obs_utc,
            m.manual_odds_operator_member_id,BIN_TO_UUID(m.manual_odds_command_id) AS manual_command_id,
            t.started_observed_at_utc,t.detail_reason,v.review_kind,
            JSON_UNQUOTE(JSON_EXTRACT(t.evidence,'$.identityRecheckPending'))='true' AS identity_recheck_pending,
            x.decision AS result_decision,x.reason AS result_reason,x.winner,x.score_home,x.score_away,x.decided_at_utc
            """;

    private static final String MARKET_TABLES = """
            FROM fixtures f LEFT JOIN fixture_markets m ON m.fixture_id=f.fixture_id
            JOIN leagues l ON l.league_id=f.league_id
            LEFT JOIN fixture_tracking t ON t.fixture_id=f.fixture_id
            LEFT JOIN teams h ON h.team_id=f.home_team_id
            LEFT JOIN teams a ON a.team_id=f.away_team_id
            LEFT JOIN fixture_reviews v ON v.open_fixture_id=f.fixture_id
            LEFT JOIN fixture_results x ON x.fixture_id=f.fixture_id
            """;

    public Optional<FixtureMarket> lockFixtureAndMarketForShare(FixtureId fixtureId) {
        return lockFixtureAndMarket(fixtureId, "FOR SHARE");
    }

    public Optional<FixtureMarket> lockFixtureAndMarketForUpdate(FixtureId fixtureId) {
        return lockFixtureAndMarket(fixtureId, "FOR UPDATE");
    }

    private Optional<FixtureMarket> lockFixtureAndMarket(FixtureId fixtureId, String lock) {
        if (jdbc.sql("SELECT fixture_id FROM fixtures WHERE fixture_id=? " + lock)
                .param(fixtureId.value()).query(BigInteger.class).optional().isEmpty()) {
            return Optional.empty();
        }
        var market = jdbc.sql("SELECT " + MARKET_FIELDS + MARKET_TABLES
                + " WHERE f.fixture_id=? AND m.fixture_id IS NOT NULL AND t.fixture_id IS NOT NULL " + lock + " OF m")
                .param(fixtureId.value()).query((row, index) -> market(row)).optional()
                .orElseThrow(() -> new IllegalStateException("경기의 현재 시장 또는 추적 행이 없습니다"));
        return Optional.of(market);
    }

    private static FixtureMarket market(ResultSet row) throws SQLException {
        var origin = FixtureMarket.Origin.valueOf(row.getString("origin"));
        var identity = origin == FixtureMarket.Origin.STATPAL
                ? new ObservedFixture.Identity(row.getString("src_league_id"), row.getString("season_key"),
                        row.getString("source_home"), row.getString("source_away"))
                : null;
        boolean identityResolved = identity == null
                ? row.getBigDecimal("home_team_id") != null && row.getBigDecimal("away_team_id") != null
                : identity.homeTeamId() != null && identity.awayTeamId() != null;
        var reason = "IDENTITY".equals(row.getString("review_kind")) || row.getBoolean("identity_recheck_pending")
                ? "IDENTITY" : row.getString("detail_reason");
        var block = switch (reason) {
            case "IDENTITY", "CANCEL_CANDIDATE", "UNKNOWN_STATUS", "FEED_CONFLICT" ->
                    FixtureMarket.BlockReason.valueOf(reason);
            case null, default -> null;
        };
        return new FixtureMarket(
                new RoundKey(new FixtureId(row.getBigDecimal("fixture_id").toBigIntegerExact()), row.getLong("round_no")),
                origin, identity, identityResolved, row.getObject("source_date", LocalDate.class),
                ObservedFixture.Phase.valueOf(row.getString("phase")),
                TrackingRepository.instant(row, "schedule_obs_utc"), TrackingRepository.instant(row, "phase_obs_utc"),
                TrackingRepository.instant(row, "starts_at_utc"), TrackingRepository.instant(row, "closes_at_utc"),
                TrackingRepository.instant(row, "started_observed_at_utc"), TrackingRepository.instant(row, "closed_at_utc"),
                fixtureResult(row), block, prices(row));
    }

    private static MarketPrices prices(ResultSet row) throws SQLException {
        var published = TrackingRepository.instant(row, "published_at_utc");
        MarketPrices.Quote quote = null;
        if (published != null) {
            MarketPrices.QuoteSource source = "MANUAL".equals(row.getString("odds_source"))
                    ? new MarketPrices.QuoteSource.Manual(new ManualFixtureCommand(
                            new MemberId(row.getBigDecimal("manual_odds_operator_member_id").toBigIntegerExact()),
                            UUID.fromString(row.getString("manual_command_id"))))
                    : new MarketPrices.QuoteSource.StatPal(row.getString("bookmaker_key"), row.getString("bookmaker_name"),
                            TrackingRepository.instant(row, "quoted_at_utc"));
            quote = new MarketPrices.Quote(row.getBigDecimal("home_odds"), row.getBigDecimal("draw_odds"),
                    row.getBigDecimal("away_odds"), source, TrackingRepository.instant(row, "quote_checked_at_utc"), published);
        }
        return new MarketPrices(MarketPrices.SelectionRule.valueOf(row.getString("selection_rule")),
                MarketPrices.Basis.valueOf(row.getString("result_basis")),
                MarketPrices.Availability.valueOf(row.getString("availability")), quote,
                TrackingRepository.instant(row, "odds_obs_utc"));
    }

    private static @Nullable FixtureResult fixtureResult(ResultSet row) throws SQLException {
        var decidedAt = TrackingRepository.instant(row, "decided_at_utc");
        return switch (row.getString("result_decision")) {
            case "FINAL" -> new FixtureResult.Final(new Score(row.getInt("score_home"), row.getInt("score_away")),
                    MarketPrices.Side.valueOf(row.getString("winner")), decidedAt);
            case "VOID" -> new FixtureResult.Voided(FixtureResult.VoidReason.valueOf(row.getString("result_reason")), decidedAt);
            case null -> null;
            default -> throw new IllegalStateException("저장한 경기 결과 종류를 읽을 수 없습니다");
        };
    }

    public Set<FixtureId> findAppliedScheduleFixtures(String league, String season, Instant startedAt) {
        return Set.copyOf(jdbc.sql("""
                SELECT f.fixture_id FROM fixtures f JOIN leagues l USING (league_id)
                WHERE f.origin='STATPAL' AND l.sport_code=? AND l.src_league_id=? AND f.season_key=?
                  AND f.schedule_obs_utc>=?
                """).params(StatPalSport.forTournament(league).code(), league, season, utc(startedAt))
                .query((row, i) -> new FixtureId(row.getBigDecimal(1).toBigIntegerExact())).list());
    }

    public Instant readWriterTime() {
        return jdbc.sql("SELECT UTC_TIMESTAMP(6)").query(LocalDateTime.class).single().toInstant(ZoneOffset.UTC);
    }

    public boolean hasMainSourceId(FixtureId fixtureId, String main) {
        return jdbc.sql("""
                SELECT 1 FROM fixture_source_ids WHERE fixture_id=? AND id_kind='MAIN' AND source_value=?
                """).params(fixtureId.value(), main).query(Integer.class).optional().isPresent();
    }

    public void recordScheduleObservation(ScheduleObservation observation) {
        var fixture = observation.fixture();
        jdbc.sql("""
                UPDATE fixtures SET source_date=COALESCE(?,source_date),source_status=?,schedule_obs_utc=?
                WHERE fixture_id=?
                """).params(fixture.sourceDate(), fixture.sourceStatus(), utc(fixture.request().startedAt()),
                        observation.expectedRound().fixtureId().value()).update();
    }

    public void resetMarketForNextRound(RoundKey previous, RoundKey next, Instant kickoffAt) {
        tracking.resetMarket(previous, next, kickoffAt.minusSeconds(300));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean publishPriceObservation(FeedObservation observation, FeedObservation.Prices incoming) {
        var req = observation.request();
        if (req.endpoint() != ObservedFixture.Endpoint.PREMATCH_ODDS || req.tournamentId() == null
                || !req.tournamentId().equals(observation.identity().tournamentId()) || req.checkedAt().isBefore(req.startedAt())
                || !lockCurrentRound(observation.round()) || req.checkedAt().isAfter(readWriterTime())
                || !eligiblePreview(observation.round(), observation.identity(), incoming.reservation(), "PREMATCH_ODDS", req.startedAt())) return false;
        var sport = StatPalSport.forTournament(req.tournamentId());
        MarketPrices.Quote quote = null;
        if (incoming.quote() != null) {
            var v = incoming.quote();
            if (!sport.marketKey().equals(v.marketId()) || !sport.bookmakers().contains(v.bookmakerId())) return false;
            quote = new MarketPrices.Quote(v.home(),v.draw(),v.away(),
                    new MarketPrices.QuoteSource.StatPal(v.bookmakerId(),v.bookmakerName(),v.quotedAt()),req.checkedAt(),readWriterTime());
        }
        return publishPrices(observation.round(), incoming.reservation(), new MarketPrices(sport.selectionRule(),
                sport.basis(),incoming.availability(),quote,req.startedAt()));
    }

    /** 호출자가 확인한 대진에 대해, 마지막 쓰기에서도 회차·편성·마감과 가격 순서를 검사한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean publishPrices(RoundKey round, CollectionTargets.PreviewReservation reservation, MarketPrices prices) {
        if (prices.lastRequestAt() == null || !lockCurrentRound(round)) return false;
        boolean twoWay = prices.rule() == MarketPrices.SelectionRule.TWO_WAY;
        if (prices.basis() != (twoWay ? MarketPrices.Basis.INCLUDING_OVERTIME : MarketPrices.Basis.REGULATION)) return false;
        String where = """
                 WHERE m.fixture_id=:fixture AND m.round_no=:round AND m.closed_at_utc IS NULL AND UTC_TIMESTAMP(6)<m.closes_at_utc
                   AND m.market_key=:market AND m.selection_rule=:rule AND m.result_basis=:basis
                   AND (m.odds_obs_utc IS NULL OR m.odds_obs_utc<:requested)
                   AND EXISTS(SELECT 1 FROM fixtures f WHERE f.fixture_id=m.fixture_id AND f.origin='STATPAL'
                       AND f.phase='SCHEDULED' AND f.starts_at_utc=:kickoff AND f.stage_key<=>:stage
                       AND BINARY f.stage_name<=>:name AND f.schedule_obs_utc<=:requested)
                """;
        JdbcClient.StatementSpec sql;
        if (prices.availability() == MarketPrices.Availability.SUSPENDED
                || twoWay && prices.availability() == MarketPrices.Availability.WAITING) {
            // An observed non-tradable market needs an ordering timestamp to prevent an older GET reopening it.
            sql = jdbc.sql("UPDATE fixture_markets m SET m.availability='SUSPENDED',m.odds_obs_utc=:requested " + where);
        } else {
            var q = prices.lastQuote();
            if (prices.availability() != MarketPrices.Availability.OPEN || q == null
                    || !(q.source() instanceof MarketPrices.QuoteSource.StatPal book)
                    || !validPrice(q.home()) || (twoWay ? q.draw() != null : !validPrice(q.draw())) || !validPrice(q.away())) return false;
            sql = jdbc.sql("""
                    UPDATE fixture_markets m SET m.availability='OPEN',m.odds_source='STATPAL',m.odds_obs_utc=:requested,
                        m.home_odds=:home,m.draw_odds=:draw,m.away_odds=:away,m.bookmaker_key=:book,m.bookmaker_name=:bookName,
                        m.quoted_at_utc=:quoted,m.quote_checked_at_utc=:checked,m.published_at_utc=UTC_TIMESTAMP(6)
                    """ + where + """
                     AND :checked<=UTC_TIMESTAMP(6) AND (NOT (m.bookmaker_key<=>:book) OR m.quoted_at_utc IS NULL
                         OR :quoted IS NULL OR m.quoted_at_utc<=:quoted)
                    """).param("home",q.home()).param("draw",q.draw()).param("away",q.away())
                    .param("book",book.bookmakerId()).param("bookName",book.bookmakerName())
                    .param("quoted",book.quotedAt()==null?null:utc(book.quotedAt())).param("checked",utc(q.checkedAt()));
        }
        return sql.param("fixture",round.fixtureId().value()).param("round",round.roundNo()).param("requested",utc(prices.lastRequestAt()))
                .param("kickoff",utc(reservation.kickoffAt())).param("stage",reservation.tournamentStage().id())
                .param("name",reservation.tournamentStage().name())
                .param("market", twoWay ? "1501" : "1834").param("rule", prices.rule().name()).param("basis", prices.basis().name())
                .update()==1;
    }

    private static boolean validPrice(@Nullable BigDecimal value) {
        if (value == null || value.compareTo(BigDecimal.ONE)<0) return false;
        var normalized = value.stripTrailingZeros();
        return normalized.scale()<=6 && (long) normalized.precision() - normalized.scale() <= 10;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void publishManualPrices(RoundKey round, MarketPrices.Quote quote) {
        if (!(quote.source() instanceof MarketPrices.QuoteSource.Manual manual)
                || !validPrice(quote.home()) || !validPrice(quote.draw()) || !validPrice(quote.away())) {
            throw new IllegalArgumentException("수동 배당은 한 명령의 홈·무·원정 가격이어야 합니다");
        }
        var key = manual.command();
        int changed = jdbc.sql("""
                UPDATE fixture_markets m
                JOIN fixtures f ON f.fixture_id=m.fixture_id
                JOIN prediction_rounds r ON r.fixture_id=m.fixture_id AND r.round_no=m.round_no
                JOIN fixture_tracking t ON t.fixture_id=m.fixture_id
                LEFT JOIN fixture_results x ON x.fixture_id=m.fixture_id
                SET m.availability='OPEN',m.odds_source='MANUAL',m.home_odds=:home,m.draw_odds=:draw,m.away_odds=:away,
                    m.quote_checked_at_utc=:checked,m.published_at_utc=:published,
                    m.manual_odds_operator_member_id=:operator,m.manual_odds_command_id=UUID_TO_BIN(:command)
                WHERE m.fixture_id=:fixture AND m.round_no=:round AND f.origin='MANUAL'
                  AND f.phase IN ('SCHEDULED','DELAYED') AND f.starts_at_utc IS NOT NULL
                  AND t.started_observed_at_utc IS NULL AND x.fixture_id IS NULL
                  AND r.reason IS NULL AND r.closed_at_utc IS NULL AND m.closed_at_utc IS NULL
                  AND :published<m.closes_at_utc AND UTC_TIMESTAMP(6)<m.closes_at_utc
                """).param("home", quote.home()).param("draw", quote.draw()).param("away", quote.away())
                .param("checked", utc(quote.checkedAt())).param("published", utc(quote.publishedAt()))
                .param("operator", key.operator().value()).param("command", key.commandId().toString())
                .param("fixture", round.fixtureId().value()).param("round", round.roundNo()).update();
        if (changed != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "MARKET_CLOSED");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean publishPreview(RoundKey round, ObservedFixture.Identity identity, ObservedFixture.Request request,
                                  FeedObservation.Preview observation) {
        var value = observation.value();
        var reservation = observation.reservation();
        if (!request.startedAt().equals(value.requestedAt()) || !request.checkedAt().equals(value.checkedAt())
                || request.startedAt().isAfter(request.checkedAt()) || !lockCurrentRound(round)) return false;
        if (!eligiblePreview(round,identity,reservation,observation.section().name(),request.startedAt())) return false;
        if (observation.section() == RoundSnapshot.Section.H2H &&
                (observation.headToHeadFinalCount() == null || countFinalMeetings(identity.homeTeamId(), identity.awayTeamId())
                        .orElse(-1) != observation.headToHeadFinalCount())) return false;
        var prior = jdbc.sql("SELECT request_at_utc,display_state FROM fixture_preview_sections WHERE fixture_id=? AND section_kind=?")
                .params(round.fixtureId().value(), observation.section().name()).query((row, i) ->
                        new StoredPreview(row.getObject(1, LocalDateTime.class), RoundSnapshot.Display.valueOf(row.getString(2)))).optional();
        if (prior.isPresent() && (!utc(request.startedAt()).isAfter(prior.get().requested())
                || value.state() == RoundSnapshot.Display.UNAVAILABLE && prior.get().state() != RoundSnapshot.Display.UNAVAILABLE
                || prior.get().state() == RoundSnapshot.Display.CONFIRMED)) return false;
        return jdbc.sql("""
                INSERT INTO fixture_preview_sections (fixture_id,section_kind,display_state,payload,request_at_utc,checked_at_utc,source_at_utc)
                SELECT :id,:section,:state,:payload,:requested,:checked,:source FROM fixture_markets m
                WHERE m.fixture_id=:id AND m.closed_at_utc IS NULL AND :checked<=UTC_TIMESTAMP(6) AND UTC_TIMESTAMP(6)<m.closes_at_utc
                ON DUPLICATE KEY UPDATE display_state=:state,payload=:payload,request_at_utc=:requested,
                                        checked_at_utc=:checked,source_at_utc=:source
                """).param("id", round.fixtureId().value()).param("section", observation.section().name())
                .param("state", value.state().name()).param("payload", value.dataJson()).param("requested", utc(request.startedAt()))
                .param("checked", utc(request.checkedAt())).param("source", value.sourceAt() == null ? null : utc(value.sourceAt())).update() > 0;
    }

    private boolean eligiblePreview(RoundKey round, ObservedFixture.Identity identity, CollectionTargets.PreviewReservation reservation,
                                    String section, @Nullable Instant started) {
        return jdbc.sql("""
                SELECT 1 FROM fixtures f JOIN leagues l USING (league_id)
                JOIN teams home ON home.team_id=f.home_team_id JOIN teams away ON away.team_id=f.away_team_id
                JOIN fixture_markets m ON m.fixture_id=f.fixture_id JOIN fixture_tracking t ON t.fixture_id=f.fixture_id
                JOIN prediction_rounds r ON r.fixture_id=f.fixture_id AND r.round_no=m.round_no
                WHERE f.fixture_id=:id AND m.round_no=:round AND r.reason IS NULL AND r.closed_at_utc IS NULL
                  AND l.enabled AND l.origin='STATPAL' AND f.origin='STATPAL' AND l.src_league_id=:league AND f.season_key=:season
                  AND home.src_team_id=:home AND away.src_team_id=:away AND f.starts_at_utc=:kickoff
                  AND f.stage_key <=> :stage AND BINARY f.stage_name <=> :stageName
                  AND f.phase='SCHEDULED' AND t.started_observed_at_utc IS NULL AND m.closed_at_utc IS NULL
                  AND UTC_TIMESTAMP(6)<m.closes_at_utc
                  AND (:requested IS NULL OR :section NOT IN ('LINEUPS','PREMATCH_ODDS') OR GREATEST(f.schedule_obs_utc,r.created_at_utc)<=:requested)
                  AND NOT EXISTS (SELECT 1 FROM fixture_reviews v WHERE v.fixture_id=f.fixture_id
                                  AND v.review_kind='IDENTITY' AND v.state='OPEN')
                """).param("id", round.fixtureId().value()).param("round",round.roundNo()).param("league", identity.tournamentId())
                .param("season", identity.season()).param("home", identity.homeTeamId()).param("away", identity.awayTeamId())
                .param("kickoff", utc(reservation.kickoffAt())).param("stage", reservation.tournamentStage().id())
                .param("stageName", reservation.tournamentStage().name()).param("section", section)
                .param("requested", started == null ? null : utc(started)).query(Integer.class).optional().isPresent();
    }

    private record StoredPreview(LocalDateTime requested, RoundSnapshot.Display state) {}

    private boolean lockCurrentRound(RoundKey round) {
        BigInteger id = round.fixtureId().value();
        return jdbc.sql("SELECT 1 FROM fixtures WHERE fixture_id=? FOR UPDATE").param(id).query(Integer.class).optional().isPresent()
                && jdbc.sql("SELECT round_no FROM fixture_markets WHERE fixture_id=? FOR UPDATE")
                    .param(id).query(Long.class).optional().orElse(0L) == round.roundNo()
                && jdbc.sql("SELECT 1 FROM prediction_rounds WHERE fixture_id=? AND round_no=? AND reason IS NULL FOR UPDATE")
                    .params(id, round.roundNo()).query(Integer.class).optional().isPresent();
    }

    private static LocalDateTime utc(Instant value) {
        return LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    public void markStartedIfAbsent(FixtureId fixtureId, Instant observedAt) {
        tracking.markStarted(fixtureId, observedAt);
    }

    public RoundSnapshot sealCurrentMarket(RoundKey current, Instant writerNow) {
        tracking.seal(current, writerNow);
        return new RoundRepository(jdbc).lockForUpdate(current).map(RoundState::snapshot)
                .orElseThrow(() -> new IllegalStateException("현재 회차를 봉인할 수 없습니다"));
    }

    public Optional<FixtureResult> findFixtureResult(FixtureId fixtureId) {
        return jdbc.sql("""
                SELECT decision AS result_decision,reason AS result_reason,winner,score_home,score_away,decided_at_utc
                FROM fixture_results WHERE fixture_id=?
                """).param(fixtureId.value()).query((row, index) -> fixtureResult(row)).optional();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void observeManualFinish(RoundKey round, ManualFixtureCommand command, Instant now) {
        recordManualPhase(round, ObservedFixture.Phase.FINISHED, command, now);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordManualPhase(RoundKey round, ObservedFixture.Phase phase, ManualFixtureCommand command, Instant now) {
        jdbc.sql("UPDATE fixtures SET phase=?,phase_obs_utc=? WHERE fixture_id=? AND origin='MANUAL'")
                .params(phase.name(), utc(now), round.fixtureId().value()).update();
        tracking.evidence(round, Map.of("commandId", command.commandId(), "operatorMemberId", command.operator().value().toString(),
                "observedAt", now, "phase", phase.name()));
        if (phase == ObservedFixture.Phase.LIVE || phase == ObservedFixture.Phase.FINISHED) {
            markStartedIfAbsent(round.fixtureId(), now);
        }
        tracking.seal(round, now);
    }

    public DecisionWrite<FixtureResult> recordManualResultIfAbsent(
            FixtureId fixtureId, FixtureResult result, ManualFixtureCommand command, String evidence) {
        return recordOperatorResultIfAbsent(fixtureId, result, command.operator(),
                Map.of("commandId", command.commandId(), "evidence", evidence));
    }

    /** 결과를 쓰는 모든 호출자는 경기 행을 먼저 배타 잠근다. */
    public DecisionWrite<FixtureResult> recordOperatorResultIfAbsent(
            FixtureId fixtureId, FixtureResult result, MemberId operator, Object evidence) {
        var stored = findFixtureResult(fixtureId).orElse(null);
        if (stored != null) {
            boolean same = switch (stored) {
                case FixtureResult.Final finalResult -> result instanceof FixtureResult.Final proposed
                        && finalResult.score().equals(proposed.score()) && finalResult.winner() == proposed.winner();
                case FixtureResult.Voided voided -> result instanceof FixtureResult.Voided proposed
                        && voided.reason() == proposed.reason();
            };
            return new DecisionWrite<>(same ? DecisionWrite.Status.ALREADY_SAME : DecisionWrite.Status.CONFLICT, stored);
        }
        tracking.insertResult(fixtureId, result, operator, evidence);
        return new DecisionWrite<>(DecisionWrite.Status.APPLIED, result);
    }
}
