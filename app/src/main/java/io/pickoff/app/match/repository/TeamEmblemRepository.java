package io.pickoff.app.match.repository;

import io.pickoff.app.common.db.DatabaseRole;
import java.math.BigInteger;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@DatabaseRole(DatabaseRole.Kind.WORKER)
@Transactional(isolation = Isolation.READ_COMMITTED)
public class TeamEmblemRepository {
    private final JdbcClient jdbc;

    public TeamEmblemRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Claim> claim() {
        jdbc.sql("""
                INSERT INTO team_emblems(team_id,available_at_utc)
                SELECT team.team_id,UTC_TIMESTAMP(6)
                FROM teams team LEFT JOIN team_emblems emblem ON emblem.team_id=team.team_id
                WHERE team.origin='STATPAL' AND team.sport_code='soccer' AND emblem.team_id IS NULL
                  AND REGEXP_LIKE(CONVERT(team.src_team_id USING ascii),'^[0-9]*[1-9][0-9]*$')
                ORDER BY team.team_id LIMIT 32
                ON DUPLICATE KEY UPDATE team_id=team_emblems.team_id
                """).update();
        String token = UUID.randomUUID().toString();
        var next = jdbc.sql("""
                SELECT emblem.team_id,CONVERT(team.src_team_id USING ascii)
                FROM team_emblems emblem FORCE INDEX (ix_team_emblems_available)
                JOIN teams team ON team.team_id=emblem.team_id
                WHERE emblem.available_at_utc <= UTC_TIMESTAMP(6)
                ORDER BY emblem.available_at_utc,emblem.team_id
                LIMIT 1 FOR UPDATE OF emblem SKIP LOCKED
                """).query((row, i) -> new Claim(row.getBigDecimal(1).toBigIntegerExact(), row.getString(2), token)).optional();
        next.ifPresent(claim -> jdbc.sql("""
                UPDATE team_emblems SET claim_token=?,available_at_utc=UTC_TIMESTAMP(6)+INTERVAL 30 SECOND
                WHERE team_id=?
                """).params(claim.token(), claim.teamId()).update());
        return next;
    }

    public List<LeagueTeam> missingLeagueEmblems() {
        return jdbc.sql("""
                SELECT team.team_id,CONVERT(team.src_team_id USING ascii),league.src_league_id
                FROM teams team
                JOIN leagues league ON league.sport_code=team.sport_code AND league.enabled AND league.origin='STATPAL'
                  AND (league.sport_code,league.src_league_id) IN (
                      ('basketball','nba'),('american_football','nfl'),('hockey','nhl'))
                LEFT JOIN team_emblems emblem USING(team_id)
                WHERE team.origin='STATPAL' AND team.src_team_id IS NOT NULL AND emblem.team_id IS NULL
                ORDER BY team.team_id
                """).query((row, i) -> new LeagueTeam(row.getBigDecimal(1).toBigIntegerExact(), row.getString(2), row.getString(3))).list();
    }

    public void saveLeagueEmblem(LeagueTeam team, byte[] png, byte[] sha256) {
        // 리그 로고는 다운로드한 PNG를 게시한다.
        jdbc.sql("""
                INSERT INTO team_emblems(team_id,png,sha256,fetched_at_utc)
                VALUES(?,?,?,UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE team_id=team_emblems.team_id
                """).params(team.teamId(), png, sha256).update();
    }

    public void save(Claim claim, byte[] png, byte[] sha256) {
        jdbc.sql("""
                UPDATE team_emblems
                SET png=?,sha256=?,fetched_at_utc=UTC_TIMESTAMP(6),available_at_utc=NULL,claim_token=NULL
                WHERE team_id=? AND claim_token=? AND available_at_utc>UTC_TIMESTAMP(6)
                """).params(png, sha256, claim.teamId(), claim.token()).update();
    }

    public void retry(Claim claim, Duration delay) {
        jdbc.sql("""
                UPDATE team_emblems
                SET available_at_utc=TIMESTAMPADD(SECOND,?,UTC_TIMESTAMP(6)),claim_token=NULL
                WHERE team_id=? AND claim_token=? AND available_at_utc>UTC_TIMESTAMP(6)
                """).params(delay.toSeconds(), claim.teamId(), claim.token()).update();
    }

    @DatabaseRole(DatabaseRole.Kind.PUBLIC)
    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public Optional<StoredImage> find(BigInteger teamId) {
        return jdbc.sql("SELECT png,sha256 FROM team_emblems WHERE team_id=? AND png IS NOT NULL")
                .param(teamId)
                .query((row, i) -> new StoredImage(row.getBytes(1), HexFormat.of().formatHex(row.getBytes(2))))
                .optional();
    }

    public record Claim(BigInteger teamId, String sourceId, String token) {}
    public record LeagueTeam(BigInteger teamId, String sourceId, String league) {}
    public record StoredImage(byte[] png, String etag) {}
}
