package io.pickoff.app.match.repository;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.match.CollectionTargets.*;
import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.ObservedFixture.Endpoint;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.TournamentStage;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/** 공개 섹션이 바뀌지 않은 조회·생략도 두 워커가 한 번만 처리하기 위한 writer 예약. */
final class PreviewTasks {
    private final JdbcClient jdbc;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    PreviewTasks(JdbcClient jdbc) { this.jdbc = jdbc; }

    List<Target> discover(Instant now) {
        return jdbc.sql("""
                SELECT f.fixture_id, m.round_no, CONVERT(l.src_league_id USING utf8mb4), f.season_key,
                       CONVERT(h.src_team_id USING utf8mb4), CONVERT(a.src_team_id USING utf8mb4),
                       CONVERT(f.stage_key USING utf8mb4), f.stage_name, f.source_date, f.starts_at_utc,
                       GREATEST(f.schedule_obs_utc,r.created_at_utc),
                       (SELECT IF(COUNT(*)=1,CONVERT(MIN(s.source_value) USING utf8mb4),NULL)
                        FROM fixture_source_ids s WHERE s.fixture_id=f.fixture_id AND s.id_kind='MAIN'),
                       EXISTS (SELECT 1 FROM fixture_preview_sections p WHERE p.fixture_id=f.fixture_id AND
                               p.section_kind='LINEUPS' AND p.display_state='CONFIRMED')
                FROM fixtures f JOIN leagues l USING (league_id)
                JOIN teams h ON h.team_id=f.home_team_id JOIN teams a ON a.team_id=f.away_team_id
                JOIN fixture_markets m USING (fixture_id) JOIN fixture_tracking t USING (fixture_id)
                JOIN prediction_rounds r ON r.fixture_id=f.fixture_id AND r.round_no=m.round_no
                WHERE l.enabled AND l.origin='STATPAL' AND f.origin='STATPAL'
                  AND (l.sport_code='soccer' OR (l.sport_code,l.src_league_id)
                      IN (('basketball','nba'),('american_football','nfl'),('hockey','nhl')))
                  AND f.phase='SCHEDULED' AND f.starts_at_utc> :now AND f.starts_at_utc<=:tomorrow
                  AND r.reason IS NULL AND r.closed_at_utc IS NULL AND m.closed_at_utc IS NULL AND m.closes_at_utc>:now
                  AND t.started_observed_at_utc IS NULL AND h.src_team_id IS NOT NULL AND a.src_team_id IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM fixture_reviews v WHERE v.fixture_id=f.fixture_id
                                  AND v.review_kind='IDENTITY' AND v.state='OPEN')
                ORDER BY f.starts_at_utc,f.fixture_id
                """).param("now", utc(now)).param("tomorrow", utc(now.plusSeconds(86400))).query((row, i) -> {
            var round = new RoundKey(new FixtureId(row.getBigDecimal(1).toBigIntegerExact()), row.getLong(2));
            var identity = new ObservedFixture.Identity(row.getString(3), row.getString(4), row.getString(5), row.getString(6));
            var stage = new TournamentStage(row.getString(7), row.getString(8));
            var kickoff = row.getObject(10, LocalDateTime.class).toInstant(ZoneOffset.UTC);
            var reservation = new PreviewReservation(kickoff, previewStage(kickoff, now), stage);
            return new Target(round, identity, stage, row.getString(12), row.getObject(9, LocalDate.class), reservation,
                    kickoff.minusSeconds(reservation.stage().leadSeconds),
                    row.getObject(11, LocalDateTime.class).toInstant(ZoneOffset.UTC), row.getBoolean(13));
        }).list();
    }

    private static PreviewStage previewStage(Instant kickoff, Instant now) {
        for (var stage : List.of(PreviewStage.PREVIEW_30M, PreviewStage.PREVIEW_1H, PreviewStage.PREVIEW_2H)) {
            if (!now.isBefore(kickoff.minusSeconds(stage.leadSeconds))) return stage;
        }
        return PreviewStage.PREVIEW_24H;
    }

    Optional<PreviewWork> reserve(Target target, Endpoint item, Instant slot, @Nullable Long finalCount) {
        var reservation = (PreviewReservation) target.reservation();
        // 정각 재조회가 같은 편성을 돌려주면 원 GET 시각만 바뀐다. 예약 식별에는 편성 값 자체를 쓴다.
        String edition = JSON.writeValueAsString(Arrays.asList(target.identity(), target.tournamentStage(),
                target.sourceDate(), item == Endpoint.LINEUPS ? target.sourceFixtureId() : null, finalCount));
        var params = List.of(target.round().fixtureId().value(), target.round().roundNo(), utc(reservation.kickoffAt()),
                edition, reservation.stage().name(), item.name());
        var select = jdbc.sql("""
                SELECT task_id,slot_utc,recovery_slot_utc,completed_at_utc FROM fixture_preview_tasks
                WHERE fixture_id=? AND round_no=? AND kickoff_at_utc=? AND edition=UNHEX(SHA2(?,256))
                  AND preview_stage=? AND item=?
                """).params(params).query((r, i) -> {
            LocalDateTime recovery = r.getObject(3, LocalDateTime.class);
            return new State(new PreviewWork(r.getLong(1), item,
                    (recovery == null ? r.getObject(2, LocalDateTime.class) : recovery).toInstant(ZoneOffset.UTC),
                    recovery != null), r.getObject(4) != null);
        });
        var found = select.optional();
        if (found.isEmpty()) {
            jdbc.sql("""
                    INSERT INTO fixture_preview_tasks(fixture_id,round_no,kickoff_at_utc,edition,preview_stage,item,slot_utc)
                    VALUES (?,?,?,UNHEX(SHA2(?,256)),?,?,?) ON DUPLICATE KEY UPDATE task_id=task_id
                    """).params(params).param(7, utc(slot)).update();
            found = select.optional();
        }
        return found.filter(s -> !s.done()).map(State::work);
    }

    private record State(PreviewWork work, boolean done) {}

    boolean pending(Target t, boolean lock) {
        var w = t.work();
        return jdbc.sql("""
                SELECT 1 FROM fixture_preview_tasks p JOIN fixtures f USING (fixture_id)
                WHERE p.task_id=:id AND p.fixture_id=:fixture AND p.round_no=:round AND p.completed_at_utc IS NULL
                  AND COALESCE(p.recovery_slot_utc,p.slot_utc)=:slot AND (p.recovery_slot_utc IS NOT NULL)=:recovery
                  AND f.source_date <=> :day
                  AND (p.item<>'LINEUPS' OR (
                      (SELECT COUNT(*) FROM fixture_source_ids s WHERE s.fixture_id=f.fixture_id AND s.id_kind='MAIN')=1
                      AND EXISTS (SELECT 1 FROM fixture_source_ids s WHERE s.fixture_id=f.fixture_id AND s.id_kind='MAIN' AND s.source_value=:main)
                      AND NOT EXISTS (SELECT 1 FROM fixture_source_ids s JOIN fixtures other USING (fixture_id)
                          WHERE s.id_kind='MAIN' AND s.source_value=:main AND other.fixture_id<>f.fixture_id
                            AND other.home_team_id=f.home_team_id AND other.away_team_id=f.away_team_id AND other.phase='SCHEDULED'
                            AND other.starts_at_utc>UTC_TIMESTAMP(6))))
                """ + (lock ? " FOR UPDATE OF p" : "")).param("id", w.id()).param("fixture", t.round().fixtureId().value())
                .param("round", t.round().roundNo()).param("slot", utc(w.slot())).param("recovery", w.recovery())
                .param("day", t.sourceDate()).param("main", t.sourceFixtureId()).query(Integer.class).optional().isPresent();
    }

    boolean move(Target t, Instant next, boolean allocateRecovery) {
        var work = t.work();
        if (!next.isAfter(work.slot()) || allocateRecovery && work.recovery()) return false;
        String column = allocateRecovery || work.recovery() ? "recovery_slot_utc" : "slot_utc";
        return jdbc.sql("UPDATE fixture_preview_tasks SET " + column + "=? WHERE task_id=? AND completed_at_utc IS NULL "
                + "AND COALESCE(recovery_slot_utc,slot_utc)=? AND (recovery_slot_utc IS NOT NULL)=?")
                .params(utc(next), work.id(), utc(work.slot()), work.recovery()).update() == 1;
    }

    void finish(long id, PreviewResult result, @Nullable String requestId) {
        jdbc.sql("UPDATE fixture_preview_tasks SET completed_at_utc=UTC_TIMESTAMP(6),completion=:result,request_id=:request WHERE task_id=:id")
                .param("result", result.name()).param("request", requestId).param("id", id).update();
    }

    private static LocalDateTime utc(Instant time) { return LocalDateTime.ofInstant(time, ZoneOffset.UTC); }
}
