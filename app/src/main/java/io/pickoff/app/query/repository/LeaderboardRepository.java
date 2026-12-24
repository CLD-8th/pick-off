package io.pickoff.app.query.repository;

import io.pickoff.app.common.id.MemberId;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class LeaderboardRepository {
    private final JdbcClient jdbc;

    public LeaderboardRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Snapshot findTop100() {
        return jdbc.sql("""
                WITH open_stakes AS (
                    SELECT member_id, SUM(CAST(stake_points AS DECIMAL(65,0))) AS points
                    FROM predictions
                    WHERE status = 'OPEN'
                    GROUP BY member_id
                ), top_scores AS (
                    SELECT m.member_id, m.nickname, w.balance + COALESCE(s.points, 0) AS score
                    FROM members m
                    JOIN point_wallets w ON w.member_id = m.member_id
                    LEFT JOIN open_stakes s ON s.member_id = m.member_id
                    ORDER BY score DESC, m.member_id ASC
                    LIMIT 100
                )
                SELECT sampled.as_of, top_scores.member_id, top_scores.nickname, top_scores.score
                FROM (SELECT UTC_TIMESTAMP(6) AS as_of) AS sampled
                LEFT JOIN top_scores ON TRUE
                ORDER BY top_scores.score DESC, top_scores.member_id ASC
                """).query(result -> {
            // The clock row remains present when there are no ranked members.
            result.next();
            var asOf = result.getObject("as_of", LocalDateTime.class).toInstant(ZoneOffset.UTC);
            var rows = new ArrayList<Row>();
            do {
                var id = result.getBigDecimal("member_id");
                if (id != null) {
                    rows.add(new Row(new MemberId(id.toBigIntegerExact()), result.getString("nickname"),
                            result.getBigDecimal("score").toBigIntegerExact()));
                }
            } while (result.next());
            return new Snapshot(asOf, List.copyOf(rows));
        });
    }

    public record Snapshot(Instant asOf, List<Row> rows) {}
    public record Row(MemberId memberId, @Nullable String nickname, BigInteger score) {}
}
