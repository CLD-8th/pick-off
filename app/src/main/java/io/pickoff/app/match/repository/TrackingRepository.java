package io.pickoff.app.match.repository;

import static io.pickoff.app.common.time.CollectionSlot.after;
import static io.pickoff.app.common.time.CollectionSlot.at;
import static io.pickoff.app.match.CollectionTargets.TrackingStage.DETAIL;
import static io.pickoff.app.match.CollectionTargets.TrackingStage.LIVE;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.match.CollectionTargets.Target;
import io.pickoff.app.match.CollectionTargets.TrackingReservation;
import io.pickoff.app.match.CollectionTargets.TrackingStage;
import io.pickoff.app.match.FeedObservation;
import io.pickoff.app.match.FixtureResult;
import io.pickoff.app.match.MarketPrices.Side;
import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.ResultEvidence;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.RoundState;
import io.pickoff.app.match.TournamentStage;
import io.pickoff.app.match.service.MatchService.ScheduleOutcome;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;

import tools.jackson.databind.json.JsonMapper;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/** 추적 대상 발견과 경기별 짧은 writer 거래. 발견 시각과 잠금 뒤에 읽는 확정 시각을 구별한다. */
public class TrackingRepository {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final JdbcClient jdbc;
    private final FixtureReviewRepository reviews;

    TrackingRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
        this.reviews = new FixtureReviewRepository(jdbc);
    }

    public record State(
            RoundKey key,
            ObservedFixture.Identity identity,
            TournamentStage stage,
            @Nullable String main,
            @Nullable LocalDate date,
            @Nullable Instant kickoff,
            Instant edition,
            String phase,
            @Nullable Instant phaseAt,
            @Nullable Instant started,
            String step,
            @Nullable String reason,
            @Nullable Instant due,
            @Nullable Instant detailAt,
            @Nullable Instant feedAt,
            @Nullable Instant fresh,
            @Nullable Instant missing,
            byte @Nullable [] signature,
            ResultEvidence.@Nullable Candidate candidate,
            @Nullable Instant hold,
            @Nullable String decision,
            @Nullable String review) {
        public LocalDate day() {
            return date != null
                    ? date
                    : kickoff == null ? null : LocalDate.ofInstant(kickoff, ZoneOffset.UTC);
        }

        public boolean detailDue() {
            return "DUE".equals(step) || "DUE_RECHECK".equals(step);
        }

        public boolean delayed(Instant now) {
            if (!"IDLE".equals(step)
                    || kickoff == null
                    || now.isBefore(kickoff)
                    || "POSTPONED".equals(phase)) return false;
            Instant reference = kickoff;
            if (fresh != null && fresh.isAfter(reference)) reference = fresh;
            if (detailAt != null && detailAt.isAfter(reference)) reference = detailAt;
            return !now.isBefore(reference.plusSeconds(300));
        }

        Target target(TrackingStage kind, Instant slot) {
            return new Target(
                    key,
                    identity,
                    stage,
                    main,
                    date,
                    new TrackingReservation(kickoff, kind, "DUE_RECHECK".equals(step)),
                    slot,
                    kind == DETAIL && due != null && due.isAfter(edition) ? due : edition,
                    false);
        }

        public boolean same(Target t) {
            return key.equals(t.round())
                    && identity.equals(t.identity())
                    && Objects.equals(date, t.sourceDate())
                    && t.reservation() instanceof TrackingReservation r
                    && Objects.equals(kickoff, r.kickoffAt());
        }
    }

    private static final String FROM =
            """
            FROM fixtures f JOIN leagues l ON f.league_id=l.league_id
            JOIN teams h ON h.team_id=f.home_team_id JOIN teams a ON a.team_id=f.away_team_id
            JOIN fixture_markets m USING(fixture_id) JOIN prediction_rounds r USING(fixture_id,round_no)
            JOIN fixture_tracking t USING(fixture_id)
            LEFT JOIN fixture_reviews v ON v.open_fixture_id=f.fixture_id
            WHERE l.enabled AND l.origin='STATPAL' AND f.origin='STATPAL'
              AND (l.sport_code='soccer' OR (l.sport_code,l.src_league_id)
                  IN (('basketball','nba'),('american_football','nfl'),('hockey','nhl')))
            AND (r.reason IS NULL OR r.reason IN ('RESULT_TIMEOUT','POSTPONEMENT_TIMEOUT'))
            AND NOT EXISTS (SELECT 1 FROM fixture_results x WHERE x.fixture_id=f.fixture_id)
            AND (v.review_kind IS NULL OR v.review_kind<>'IDENTITY')
            """;
    private static final String SELECT =
            """
            SELECT f.fixture_id,m.round_no,l.src_league_id,f.season_key,h.src_team_id AS home,a.src_team_id AS away,
            f.stage_key,f.stage_name,(SELECT MIN(s.source_value) FROM fixture_source_ids s WHERE s.fixture_id=f.fixture_id AND s.id_kind='MAIN') AS main_id,
            f.source_date,f.starts_at_utc,GREATEST(f.schedule_obs_utc,r.created_at_utc) AS edition,f.phase,f.phase_obs_utc,
            t.started_observed_at_utc,t.detail_step,t.detail_reason,t.next_detail_at_utc,t.detail_obs_utc,t.feed_at_utc,
            t.fresh_feed_at_utc,t.missing_since_utc,t.feed_signature,r.candidate,r.result_hold_since_utc,r.reason,v.review_kind
            """;

    static @Nullable LocalDateTime utc(@Nullable Instant time) {
        return time == null ? null : LocalDateTime.ofInstant(time, ZoneOffset.UTC);
    }

    static @Nullable Instant instant(ResultSet row, String name) throws SQLException {
        var date = row.getObject(name, LocalDateTime.class);
        return date == null ? null : date.toInstant(ZoneOffset.UTC);
    }

    private static State state(ResultSet r, int index) throws SQLException {
        String json = r.getString("candidate");
        return new State(
                new RoundKey(
                        new FixtureId(r.getBigDecimal("fixture_id").toBigIntegerExact()),
                        r.getLong("round_no")),
                new ObservedFixture.Identity(
                        r.getString("src_league_id"),
                        r.getString("season_key"),
                        r.getString("home"),
                        r.getString("away")),
                new TournamentStage(r.getString("stage_key"), r.getString("stage_name")),
                r.getString("main_id"),
                r.getObject("source_date", LocalDate.class),
                instant(r, "starts_at_utc"),
                instant(r, "edition"),
                r.getString("phase"),
                instant(r, "phase_obs_utc"),
                instant(r, "started_observed_at_utc"),
                r.getString("detail_step"),
                r.getString("detail_reason"),
                instant(r, "next_detail_at_utc"),
                instant(r, "detail_obs_utc"),
                instant(r, "feed_at_utc"),
                instant(r, "fresh_feed_at_utc"),
                instant(r, "missing_since_utc"),
                r.getBytes("feed_signature"),
                json == null ? null : JSON.readValue(json, ResultEvidence.Candidate.class),
                instant(r, "result_hold_since_utc"),
                r.getString("reason"),
                r.getString("review_kind"));
    }

    List<Target> discover(Instant now) {
        return jdbc
                .sql(
                        SELECT
                                + FROM
                                + """
                AND ((t.detail_step IN ('DUE','DUE_RECHECK') AND t.next_detail_at_utc<=:now)
                  OR (t.detail_step='IDLE' AND f.starts_at_utc<=:start AND f.phase NOT IN ('POSTPONED','CANCELLED')))
                ORDER BY f.fixture_id
                """)
                .param("now", utc(now))
                .param("start", utc(now.plusSeconds(300)))
                .query(TrackingRepository::state)
                .list()
                .stream()
                .map(
                        s ->
                                s.detailDue()
                                        ? s.target(DETAIL, s.due())
                                        : s.target(s.delayed(now) ? DETAIL : LIVE, at(now)))
                .filter(
                        t ->
                                ((TrackingReservation) t.reservation()).stage() == LIVE
                                        || t.sourceDate() != null
                                        || ((TrackingReservation) t.reservation()).kickoffAt()
                                                != null)
                .toList();
    }

    /** 모든 쓰기 경로에서 경기 → 시장 → 현 회차 → 추적을 같은 순서로 잠근다. */
    static boolean lockRound(JdbcClient db, RoundKey key) {
        var id = key.fixtureId().value();
        if (db.sql("SELECT fixture_id FROM fixtures WHERE fixture_id=? FOR UPDATE")
                .param(id)
                .query(BigInteger.class)
                .optional()
                .isEmpty()) return false;
        if (db.sql("SELECT round_no FROM fixture_markets WHERE fixture_id=? FOR UPDATE")
                        .param(id)
                        .query(Long.class)
                        .optional()
                        .orElse(0L)
                != key.roundNo()) return false;
        if (db.sql(
                        "SELECT round_no FROM prediction_rounds WHERE fixture_id=? AND round_no=? FOR UPDATE")
                .params(id, key.roundNo())
                .query(Long.class)
                .optional()
                .isEmpty()) return false;
        return db.sql("SELECT fixture_id FROM fixture_tracking WHERE fixture_id=? FOR UPDATE")
                .param(id)
                .query(BigInteger.class)
                .optional()
                .isPresent();
    }

    public boolean lockCurrentRound(RoundKey key) {
        return lockRound(jdbc, key);
    }

    public Optional<State> state(RoundKey key, boolean lock) {
        if (lock && !lockCurrentRound(key)) return Optional.empty();
        return jdbc.sql(SELECT + FROM + " AND f.fixture_id=? AND m.round_no=?")
                .params(key.fixtureId().value(), key.roundNo())
                .query(TrackingRepository::state)
                .optional();
    }

    public boolean pending(Target t) {
        return state(t.round(), false)
                .filter(
                        s ->
                                s.same(t)
                                        && (((TrackingReservation) t.reservation()).stage() == LIVE
                                                ? s.step().equals("IDLE")
                                                        && !"POSTPONED".equals(s.phase())
                                                : s.detailDue() && t.dueAt().equals(s.due())))
                .isPresent();
    }

    public Optional<Target> reserveDetail(Target t, Instant now, boolean expired) {
        var found = state(t.round(), true);
        if (found.isEmpty() || !found.get().same(t)) return Optional.empty();
        var s = found.get();
        if (s.detailDue()) {
            if (!expired || !s.due().equals(t.dueAt()) || !s.due().isBefore(at(now)))
                return Optional.of(s.target(DETAIL, s.due()));
            step(s, s.step(), s.reason(), at(now));
        } else {
            if (!s.delayed(now)) return Optional.empty();
            hold(s, now);
            step(s, "DUE", "FEED_DELAY", at(now));
        }
        return Optional.of(s.target(DETAIL, at(now)));
    }

    public void step(State s, String step, @Nullable String reason, @Nullable Instant due) {
        step(s.key(), step, reason, due);
    }

    /** 호출자가 현재 회차와 추적 행을 잠근 상태에서 사용한다. */
    public void step(RoundKey key, String step, @Nullable String reason, @Nullable Instant due) {
        jdbc.sql("UPDATE fixture_tracking SET detail_step=?,detail_reason=?,next_detail_at_utc=? WHERE fixture_id=?")
                .params(step, reason, utc(due), key.fixtureId().value())
                .update();
    }

    public void requestIdentityRecheck(RoundKey key, Instant now) {
        jdbc.sql("""
                UPDATE fixture_tracking SET detail_step='DUE',detail_reason='UNKNOWN_STATUS',next_detail_at_utc=?,
                    evidence=JSON_SET(COALESCE(evidence,JSON_OBJECT()),'$.identityRecheckPending',CAST('true' AS JSON))
                WHERE fixture_id=?
                """).params(utc(now), key.fixtureId().value()).update();
    }

    public void completeIdentityRecheck(RoundKey key) {
        jdbc.sql("""
                UPDATE fixture_tracking SET evidence=JSON_REMOVE(evidence,'$.identityRecheckPending')
                WHERE fixture_id=? AND JSON_CONTAINS_PATH(evidence,'one','$.identityRecheckPending')
                """).param(key.fixtureId().value()).update();
    }

    public void hold(State s, Instant now) {
        jdbc.sql(
                        "UPDATE prediction_rounds SET result_hold_since_utc=COALESCE(result_hold_since_utc,?) WHERE fixture_id=? AND round_no=? AND reason IS NULL")
                .params(utc(now), s.key().fixtureId().value(), s.key().roundNo())
                .update();
    }

    public void requestDetail(State s, String reason, Instant now) {
        hold(s, now);
        if ("IDLE".equals(s.step())) step(s, "DUE", reason, after(now));
    }

    public void detailObserved(State s, ObservedFixture.Request req) {
        jdbc.sql("UPDATE fixture_tracking SET detail_obs_utc=? WHERE fixture_id=?")
                .params(utc(req.startedAt()), s.key().fixtureId().value())
                .update();
    }

    public void missing(State s, ObservedFixture.Request req, Instant now) {
        var fresh = req.trackingOrderTime();
        if (fresh == null
                || s.fresh() != null && fresh.isBefore(s.fresh())
                || s.detailAt() != null && fresh.isBefore(s.detailAt())) return;
        if (s.kickoff() != null
                && !now.isBefore(s.kickoff())
                && !req.checkedAt().isBefore(fresh.plusSeconds(300))) {
            if (s.detailAt() == null || !now.isBefore(s.detailAt().plusSeconds(300)))
                requestDetail(s, "FEED_DELAY", now);
            return;
        }
        if (s.fresh() != null && !fresh.isAfter(s.fresh())) return;
        var first = s.missing();
        if (s.kickoff() != null && !fresh.isBefore(s.kickoff()) && first == null)
            first = req.checkedAt();
        jdbc.sql(
                        "UPDATE fixture_tracking SET fresh_feed_at_utc=?, missing_since_utc=? WHERE fixture_id=?")
                .params(utc(fresh), utc(first), s.key().fixtureId().value())
                .update();
        boolean midnight =
                (s.identity().leagueFeed() ? s.signature() != null : s.feedAt() != null)
                        && s.fresh() != null
                        && !LocalDate.ofInstant(s.fresh(), ZoneOffset.UTC)
                                .equals(LocalDate.ofInstant(fresh, ZoneOffset.UTC));
        if (midnight || first != null && !req.checkedAt().isBefore(first.plusSeconds(300)))
            requestDetail(s, "MISSING_MATCH", now);
    }

    public MatchRepository.LiveWrite live(
            State s, ObservedFixture.Request req, FeedObservation.Live live, Instant now) {
        var stamp = req.trackingOrderTime();
        if (stamp == null
                || stamp.isAfter(req.checkedAt())
                || s.fresh() != null && stamp.isBefore(s.fresh())
                || s.detailAt() != null
                        && (req.startedAt().isBefore(s.detailAt()) || stamp.isBefore(s.detailAt())))
            return MatchRepository.LiveWrite.STALE;
        var c = live.content();
        byte[] hash;
        try {
            hash =
                    MessageDigest.getInstance("SHA-256")
                            .digest(
                                    JSON.writeValueAsString(
                                                    Arrays.asList(
                                                            c.sourceStatus(),
                                                            c.homeGoals(),
                                                            c.awayGoals(),
                                                            c.ftHome(),
                                                            c.ftAway()))
                                            .getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        boolean sameUpdate = s.identity().leagueFeed()
                ? stamp.equals(s.fresh()) && s.signature() != null && s.missing() == null
                : stamp.equals(s.feedAt());
        if (sameUpdate) {
            if (Arrays.equals(hash, s.signature())) {
                jdbc.sql(
                                "UPDATE fixture_tracking SET seen_at_utc=GREATEST(COALESCE(seen_at_utc,?),?) WHERE fixture_id=?")
                        .params(
                                utc(req.checkedAt()),
                                utc(req.checkedAt()),
                                s.key().fixtureId().value())
                        .update();
                return MatchRepository.LiveWrite.DUPLICATE;
            }
            evidence(s, Map.of("conflictingRequest", req, "conflictingContent", c));
            requestDetail(s, "FEED_CONFLICT", now);
            return MatchRepository.LiveWrite.CONFLICT;
        }
        if (s.kickoff() != null
                && !now.isBefore(s.kickoff())
                && !now.isBefore(stamp.plusSeconds(300))) {
            if (s.detailAt() == null || !now.isBefore(s.detailAt().plusSeconds(300)))
                requestDetail(s, "FEED_DELAY", now);
            return MatchRepository.LiveWrite.STALE;
        }
        jdbc.sql(
                        """
                UPDATE fixture_tracking SET live_home=?,live_away=?,feed_at_utc=?,fresh_feed_at_utc=?,feed_signature=?,
                seen_at_utc=?,missing_since_utc=NULL,evidence=JSON_SET(COALESCE(evidence,JSON_OBJECT()),'$.live',CAST(? AS JSON))
                WHERE fixture_id=?
                """)
                .params(
                        c.homeGoals(),
                        c.awayGoals(),
                        utc(req.providerUpdatedAt()),
                        utc(stamp),
                        hash,
                        utc(req.checkedAt()),
                        JSON.writeValueAsString(Map.of("request", req, "content", c)),
                        s.key().fixtureId().value())
                .update();
        return MatchRepository.LiveWrite.APPLIED;
    }

    public void evidence(State s, Object value) {
        evidence(s.key(), value);
    }

    void evidence(RoundKey key, Object value) {
        jdbc.sql(
                        "UPDATE fixture_tracking SET evidence=JSON_SET(COALESCE(evidence,JSON_OBJECT()),'$.observation',CAST(? AS JSON)) WHERE fixture_id=?")
                .params(JSON.writeValueAsString(value), key.fixtureId().value())
                .update();
    }

    public void phase(State s, ObservedFixture f, Instant now) {
        var phase = f.phase();
        boolean started =
                phase == ObservedFixture.Phase.LIVE || phase == ObservedFixture.Phase.FINISHED;
        if (s.phaseAt() != null && f.request().startedAt().isBefore(s.phaseAt())
                || phase == ObservedFixture.Phase.UNKNOWN
                || s.started() != null
                        && (phase == ObservedFixture.Phase.SCHEDULED
                                || phase == ObservedFixture.Phase.POSTPONED)) return;
        writeObservedPhase(s.key(), f);
        if (started) {
            markStarted(s.key().fixtureId(), now);
            seal(s.key(), now);
        }
    }

    public void writeObservedPhase(RoundKey key, ObservedFixture fixture) {
        jdbc.sql("UPDATE fixtures SET phase=?,source_status=?,phase_obs_utc=? WHERE fixture_id=?")
                .params(fixture.phase().name(), fixture.sourceStatus(), utc(fixture.request().startedAt()),
                        key.fixtureId().value())
                .update();
    }

    void markStarted(FixtureId fixtureId, Instant now) {
        jdbc.sql("UPDATE fixture_tracking SET started_observed_at_utc=? WHERE fixture_id=? AND started_observed_at_utc IS NULL")
                .params(utc(now), fixtureId.value())
                .update();
    }

    public void seal(State state, Instant now) {
        seal(state.key(), now);
    }

    void seal(RoundKey round, Instant now) {
        var id = round.fixtureId().value();
        jdbc.sql(
                        "UPDATE fixture_markets SET closed_at_utc=LEAST(COALESCE(closes_at_utc,?),?) WHERE fixture_id=? AND round_no=? AND closed_at_utc IS NULL")
                .params(utc(now), utc(now), id, round.roundNo())
                .update();
        jdbc.sql(
                        """
                UPDATE prediction_rounds r JOIN fixture_markets m USING(fixture_id,round_no)
                SET r.closed_at_utc=m.closed_at_utc, r.snapshot=JSON_OBJECT(
                'odds',JSON_OBJECT('HOME',CAST(m.home_odds AS CHAR),'DRAW',CAST(m.draw_odds AS CHAR),'AWAY',CAST(m.away_odds AS CHAR)),
                'selectionRule',m.selection_rule,'basis',m.result_basis,'availability',m.availability,'oddsSource',m.odds_source,
                'manualOddsOperatorMemberId',CAST(m.manual_odds_operator_member_id AS CHAR),
                'manualOddsCommandId',BIN_TO_UUID(m.manual_odds_command_id),
                'bookmakerId',CONVERT(m.bookmaker_key USING utf8mb4),'bookmaker',m.bookmaker_name,'quotedAt',m.quoted_at_utc,
                'quoteCheckedAt',m.quote_checked_at_utc,'publishedAt',m.published_at_utc,'oddsRequestedAt',m.odds_obs_utc,
                'closesAt',m.closes_at_utc,'closedAt',m.closed_at_utc,'sections',COALESCE((SELECT JSON_OBJECTAGG(section_kind,
                JSON_OBJECT('state',display_state,'requestedAt',request_at_utc,'checkedAt',checked_at_utc,'sourceAt',source_at_utc,
                'data',payload)) FROM fixture_preview_sections WHERE fixture_id=r.fixture_id),JSON_OBJECT()))
                WHERE r.fixture_id=? AND r.round_no=? AND r.closed_at_utc IS NULL
                """)
                .params(id, round.roundNo())
                .update();
    }

    public void candidate(State s, ResultEvidence.Candidate candidate) {
        jdbc.sql(
                        "UPDATE prediction_rounds SET candidate=CAST(? AS JSON) WHERE fixture_id=? AND round_no=? AND reason IS NULL")
                .params(
                        JSON.writeValueAsString(candidate),
                        s.key().fixtureId().value(),
                        s.key().roundNo())
                .update();
    }

    public void openReview(State s, String kind, Object evidence, Instant now) {
        var json = JSON.writeValueAsString(evidence);
        if ("IDENTITY".equals(kind) && "RESULT".equals(s.review())) {
            reviews.autoCloseResult(s.key(), "대진 식별 재검토", json, now);
        }
        jdbc.sql(
                        """
                INSERT INTO fixture_reviews(fixture_id,round_no,review_kind,candidate,opened_at_utc)
                VALUES(?,?,?,CAST(? AS JSON),?) ON DUPLICATE KEY UPDATE
                evidence_version=IF(review_kind=VALUES(review_kind) AND candidate<>VALUES(candidate),evidence_version+1,evidence_version),
                candidate=IF(review_kind=VALUES(review_kind),VALUES(candidate),candidate)
                """)
                .params(s.key().fixtureId().value(), s.key().roundNo(), kind, json, utc(now))
                .update();
    }

    public boolean operatorRechecked(
            State s, ResultEvidence.Candidate candidate, Instant requested) {
        return "DUE_RECHECK".equals(s.step())
                && jdbc.sql(
                                """
                SELECT 1 FROM fixture_reviews WHERE fixture_id=? AND round_no=? AND review_kind='RESULT'
                AND state='RECHECK_REQUESTED' AND decided_at_utc>=? AND decided_at_utc<? ORDER BY review_id DESC LIMIT 1
                """)
                        .params(
                                s.key().fixtureId().value(),
                                s.key().roundNo(),
                                utc(candidate.storedAt()),
                                utc(at(requested)))
                        .query(Integer.class)
                        .optional()
                        .isPresent();
    }

    public void resolve(State s, Object evidence, Instant now) {
        reviews.autoCloseResult(s.key(), "공식 경기 근거 확인", JSON.writeValueAsString(evidence), now);
        jdbc.sql(
                        "UPDATE prediction_rounds SET result_hold_since_utc=NULL,candidate=NULL WHERE fixture_id=? AND round_no=? AND reason IS NULL")
                .params(s.key().fixtureId().value(), s.key().roundNo())
                .update();
        step(s, "IDLE", null, null);
    }

    public FixtureResult result(
            State s, ResultEvidence.@Nullable Score score, Object evidence, Instant now) {
        seal(s, now);
        var winner =
                score == null
                        ? null
                        : score.home() == score.away()
                                ? Side.DRAW
                                : score.home() > score.away() ? Side.HOME : Side.AWAY;
        FixtureResult result = score == null
                ? new FixtureResult.Voided(FixtureResult.VoidReason.CANCELLED, now)
                : new FixtureResult.Final(score, winner, now);
        insertResult(s.key().fixtureId(), result, null, evidence);
        resolve(s, evidence, now);
        return result;
    }

    void insertResult(FixtureId fixture, FixtureResult result, @Nullable MemberId operator, Object evidence) {
        switch (result) {
            case FixtureResult.Final finalResult -> jdbc.sql("""
                    INSERT INTO fixture_results(fixture_id,decision,reason,winner,score_home,score_away,decided_at_utc,operator_ref,evidence)
                    VALUES(?,'FINAL','NORMAL',?,?,?,?,?,CAST(? AS JSON))
                    """).params(fixture.value(), finalResult.winner().name(), finalResult.score().home(),
                    finalResult.score().away(), utc(finalResult.decidedAt()), operator == null ? null : operator.value().toString(),
                    JSON.writeValueAsString(evidence)).update();
            case FixtureResult.Voided voided -> jdbc.sql("""
                    INSERT INTO fixture_results(fixture_id,decision,reason,decided_at_utc,operator_ref,evidence)
                    VALUES(?,'VOID',?,?,?,CAST(? AS JSON))
                    """).params(fixture.value(), voided.reason().name(), utc(voided.decidedAt()),
                    operator == null ? null : operator.value().toString(), JSON.writeValueAsString(evidence)).update();
        }
    }

    /** 경기·시장·현재 회차를 잠근 자동·수동 편성에서 공통 접수 경계를 적용한다. */
    public ScheduleOutcome reschedule(RoundKey key, Instant kickoff, Instant requestedAt, Instant now,
                                      Consumer<RoundState.Decision> decide) {
        var id = key.fixtureId().value();
        var previous = jdbc.sql("""
                SELECT r.base_starts_at_utc,r.opens_at_utc,r.closed_at_utc,r.reason,m.closes_at_utc,
                       f.starts_at_utc,f.phase,f.origin,t.started_observed_at_utc
                FROM prediction_rounds r JOIN fixture_markets m USING(fixture_id,round_no)
                JOIN fixtures f USING(fixture_id) JOIN fixture_tracking t USING(fixture_id)
                WHERE fixture_id=? AND round_no=?
                """).params(id, key.roundNo()).query((row, index) -> new ScheduleAnchors(
                instant(row, "base_starts_at_utc"), instant(row, "opens_at_utc"), instant(row, "closed_at_utc"),
                instant(row, "closes_at_utc"), instant(row, "starts_at_utc"), row.getString("phase"),
                row.getString("origin"), row.getString("reason"), instant(row, "started_observed_at_utc"))).single();

        boolean timeout = "POSTPONEMENT_TIMEOUT".equals(previous.decision());
        if (previous.startedAt() != null || (previous.decision() != null && !timeout)
                || (timeout && !kickoff.isAfter(now))) {
            return new ScheduleOutcome.Unchanged(key);
        }
        boolean replace = timeout || (previous.base() != null && kickoff.isAfter(previous.base().plusSeconds(86400)));
        if (previous.sealed() != null && !timeout) return new ScheduleOutcome.Unchanged(key);

        var cutoff = kickoff.minusSeconds(300);
        boolean changed = !kickoff.equals(previous.kickoff()) || !"SCHEDULED".equals(previous.phase()) || replace
                || previous.base() == null || previous.opens() == null || previous.cutoff() == null;
        if (!changed) return new ScheduleOutcome.Unchanged(key);
        boolean statPal = "STATPAL".equals(previous.origin());
        if (statPal) reviews.autoCloseResult(key, "공식 일정 재편성", "{\"reason\":\"RESCHEDULED\"}", now);
        ScheduleOutcome outcome;
        if (replace) {
            if (!timeout) {
                seal(key, now);
                decide.accept(new RoundState.Decision(RoundState.Reason.POSTPONED_OVER_24H, now));
            }
            var next = new RoundKey(key.fixtureId(), key.roundNo() + 1);
            jdbc.sql("""
                    INSERT INTO prediction_rounds(fixture_id,round_no,base_starts_at_utc,opens_at_utc,created_at_utc)
                    VALUES(?,?,?,?,?)
                    """).params(id, next.roundNo(), utc(kickoff), utc(kickoff.minusSeconds(86400)), utc(now)).update();
            resetMarket(key, next, cutoff);
            outcome = new ScheduleOutcome.NextRound(key, next);
        } else {
            var opens = kickoff.minusSeconds(86400);
            if (previous.base() != null) opens = earlier(opens, previous.base().minusSeconds(86400));
            if (previous.opens() != null && !previous.opens().isAfter(now)) opens = earlier(opens, previous.opens());
            if (!cutoff.isAfter(now)) cutoff = previous.cutoff() == null ? now : earlier(now, previous.cutoff());
            jdbc.sql("""
                    UPDATE prediction_rounds SET base_starts_at_utc=COALESCE(base_starts_at_utc,?),
                        opens_at_utc=?,postponed_since_utc=NULL WHERE fixture_id=? AND round_no=?
                    """).params(utc(kickoff), utc(opens), id, key.roundNo()).update();
            jdbc.sql("UPDATE fixture_markets SET closes_at_utc=? WHERE fixture_id=?").params(utc(cutoff), id).update();
            outcome = new ScheduleOutcome.Adjusted(key, cutoff);
        }

        jdbc.sql("""
                UPDATE fixtures SET starts_at_utc=?,phase='SCHEDULED',schedule_obs_utc=? WHERE fixture_id=?
                """).params(utc(kickoff), utc(requestedAt), id).update();
        if (statPal) {
            clearScheduleTracking(key);
            discardPendingPreviews(key);
            if (!replace) invalidateScheduleLineups(key, requestedAt, now);
        }
        return outcome;
    }

    private record ScheduleAnchors(@Nullable Instant base, @Nullable Instant opens, @Nullable Instant sealed,
                                   @Nullable Instant cutoff, @Nullable Instant kickoff, String phase, String origin,
                                   @Nullable String decision, @Nullable Instant startedAt) {}

    private static Instant earlier(Instant first, Instant second) {
        return first.isBefore(second) ? first : second;
    }

    void resetMarket(RoundKey previous, RoundKey next, Instant cutoff) {
        var id = previous.fixtureId().value();
        int changed = jdbc.sql("""
                UPDATE fixture_markets SET round_no=?,closes_at_utc=?,closed_at_utc=NULL,availability='WAITING',
                home_odds=NULL,draw_odds=NULL,away_odds=NULL,bookmaker_key=NULL,bookmaker_name=NULL,quoted_at_utc=NULL,
                quote_checked_at_utc=NULL,published_at_utc=NULL,odds_obs_utc=NULL,odds_source=NULL,
                manual_odds_operator_member_id=NULL,manual_odds_command_id=NULL
                WHERE fixture_id=? AND round_no=?
                """).params(next.roundNo(), utc(cutoff), id, previous.roundNo()).update();
        if (changed == 1) jdbc.sql("DELETE FROM fixture_preview_sections WHERE fixture_id=?").param(id).update();
    }

    private void clearScheduleTracking(RoundKey key) {
        var id = key.fixtureId().value();
        jdbc.sql("""
                UPDATE fixture_tracking SET live_home=NULL,live_away=NULL,feed_at_utc=NULL,fresh_feed_at_utc=NULL,
                feed_signature=NULL,missing_since_utc=NULL,seen_at_utc=NULL,
                detail_step='IDLE',detail_reason=NULL,next_detail_at_utc=NULL WHERE fixture_id=?
                """).param(id).update();
        jdbc.sql("""
                UPDATE prediction_rounds SET candidate=NULL,result_hold_since_utc=NULL
                WHERE fixture_id=? AND round_no=? AND reason IS NULL
                """).params(id, key.roundNo()).update();
    }

    void discardPendingPreviews(RoundKey key) {
        jdbc.sql("DELETE FROM fixture_preview_tasks WHERE fixture_id=? AND round_no=? AND completed_at_utc IS NULL")
                .params(key.fixtureId().value(), key.roundNo()).update();
    }

    void invalidateScheduleLineups(RoundKey key, Instant requestedAt, Instant now) {
        jdbc.sql("""
                INSERT INTO fixture_preview_sections(fixture_id,section_kind,display_state,request_at_utc,checked_at_utc)
                SELECT f.fixture_id,'LINEUPS','UNAVAILABLE',?,? FROM fixtures f JOIN leagues l USING(league_id)
                WHERE f.fixture_id=? AND l.enabled AND l.origin='STATPAL'
                  AND EXISTS (SELECT 1 FROM fixture_source_ids s WHERE s.fixture_id=f.fixture_id AND s.id_kind='MAIN')
                ON DUPLICATE KEY UPDATE display_state='UNAVAILABLE',payload=NULL,source_at_utc=NULL,
                    request_at_utc=VALUES(request_at_utc),checked_at_utc=VALUES(checked_at_utc)
                """).params(utc(requestedAt), utc(now), key.fixtureId().value()).update();
    }

    public void postponed(State state, Instant requestedAt, Instant now) {
        if (state.started() == null) postponed(state.key(), requestedAt, now);
    }

    public void postponed(RoundKey key, Instant requestedAt, Instant now) {
        jdbc.sql("UPDATE fixtures SET starts_at_utc=NULL,phase='POSTPONED',schedule_obs_utc=? WHERE fixture_id=?")
                .params(utc(requestedAt), key.fixtureId().value()).update();
        jdbc.sql("""
                UPDATE prediction_rounds SET postponed_since_utc=COALESCE(postponed_since_utc,?)
                WHERE fixture_id=? AND round_no=? AND reason IS NULL
                """).params(utc(now), key.fixtureId().value(), key.roundNo()).update();
        discardPendingPreviews(key);
    }

    public void requestScheduleDetail(RoundKey key, String reason, Instant now) {
        // WAIT_HOUR는 모든 일정 행이 커밋된 뒤에만 다음 슬롯으로 이동한다.
        jdbc.sql("""
                UPDATE fixture_tracking
                SET next_detail_at_utc=IF(detail_step='IDLE',?,next_detail_at_utc),
                    detail_reason=?,detail_step=IF(detail_step='IDLE','DUE',detail_step)
                WHERE fixture_id=? AND detail_step<>'REVIEW'
                  AND (detail_reason IS NULL OR detail_reason NOT IN ('IDENTITY','SCORE_CONFLICT','AWAITING_CONFIRMATION'))
                """).params(utc(after(now)), reason, key.fixtureId().value()).update();
    }
    public void clearScheduleCandidate(RoundKey key) {
        jdbc.sql("""
                UPDATE fixture_tracking SET detail_step='IDLE',detail_reason=NULL,next_detail_at_utc=NULL
                WHERE fixture_id=? AND detail_step='DUE' AND detail_reason IN ('CANCEL_CANDIDATE','UNKNOWN_STATUS')
                """).param(key.fixtureId().value()).update();
    }

    void holdScheduleIdentity(RoundKey key, String evidence, Instant observed, Instant now) {
        var id = key.fixtureId().value();
        var current = jdbc.sql("""
                SELECT 1 FROM fixtures f JOIN prediction_rounds r USING(fixture_id)
                JOIN fixture_tracking t USING(fixture_id)
                WHERE f.fixture_id=? AND r.round_no=? AND r.reason IS NULL
                  AND f.schedule_obs_utc<=? AND (f.phase_obs_utc IS NULL OR f.phase_obs_utc<=?)
                  AND (JSON_EXTRACT(t.evidence,'$.scheduleIdentityObservedAt') IS NULL
                       OR CAST(JSON_UNQUOTE(JSON_EXTRACT(t.evidence,'$.scheduleIdentityObservedAt')) AS DATETIME(6))<?)
                  AND NOT EXISTS(SELECT 1 FROM fixture_results x WHERE x.fixture_id=f.fixture_id)
                """).params(id, key.roundNo(), utc(observed), utc(observed), utc(observed))
                .query(Integer.class).optional();
        if (current.isEmpty()) return;

        jdbc.sql("""
                UPDATE fixture_tracking SET detail_step='REVIEW',detail_reason='IDENTITY',next_detail_at_utc=NULL,
                    evidence=JSON_SET(COALESCE(evidence,JSON_OBJECT()),'$.scheduleIdentityObservedAt',?)
                WHERE fixture_id=?
                """).params(utc(observed), id).update();
        reviews.autoCloseResult(key, "정각 일정 대진 재검토", evidence, now);
        jdbc.sql("""
                INSERT INTO fixture_reviews(fixture_id,round_no,review_kind,candidate,opened_at_utc)
                VALUES(?,?,'IDENTITY',CAST(? AS JSON),?)
                ON DUPLICATE KEY UPDATE
                    evidence_version=IF(candidate<>VALUES(candidate),evidence_version+1,evidence_version),
                    candidate=VALUES(candidate)
                """).params(id, key.roundNo(), evidence, utc(now)).update();
    }

}
