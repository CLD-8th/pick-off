package io.pickoff.app.runtime.database;

import static io.pickoff.app.common.db.DatabaseRole.Kind.WORKER;

import io.pickoff.app.common.db.DatabaseRole;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@DatabaseRole(WORKER)
public class SettlementBacklogRepository {
    private static final int NETWORK_TIMEOUT_MILLIS = 3_000;
    // 서버가 직접 집계를 중단한다. JDBC의 취소 타이머는 별도 MySQL 연결로 KILL QUERY를 보낸다.
    private static final String BACKLOG = """
            SELECT /*+ MAX_EXECUTION_TIME(2000) */ COUNT(*) AS open_count,
                   COALESCE(GREATEST(0, TIMESTAMPDIFF(SECOND, MIN(r.decided_at_utc), UTC_TIMESTAMP(6))), 0) AS oldest_seconds
              FROM predictions p
              JOIN prediction_rounds r ON r.fixture_id = p.fixture_id AND r.round_no = p.round_no
             WHERE p.status = 'OPEN' AND r.reason IS NOT NULL
            """;
    private final JdbcTemplate jdbc;

    public SettlementBacklogRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Sample(long openCount, long oldestSeconds) {}

    public Sample read() {
        return jdbc.execute((ConnectionCallback<Sample>) connection -> {
            BudgetedConnection.limitNetworkWait(connection, NETWORK_TIMEOUT_MILLIS);
            try (var query = connection.prepareStatement(BACKLOG); var rows = query.executeQuery()) {
                rows.next(); // GROUP BY 없는 집계는 빈 테이블에서도 한 행을 반환한다.
                return new Sample(rows.getLong("open_count"), rows.getLong("oldest_seconds"));
            }
        });
    }
}
