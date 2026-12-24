package io.pickoff.app.runtime;

import static io.pickoff.app.common.db.DatabaseRole.Kind.PROBE;

import io.pickoff.app.common.db.DatabaseRole;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** serve와 migrate가 같은 writer 스냅샷에서 출시 조건을 검사한다. */
@DatabaseRole(PROBE)
@Component
public class ReleaseSchemaVerifier {
    private static final Set<String> SOCCER_LEAGUES = Set.of("3037", "3232", "3062", "3102", "3115", "2838");
    private static final Set<String> MANUAL_SCHEMA = Set.of(
            "leagues.origin", "teams.origin", "fixtures.origin", "fixtures.manual_revision",
            "fixture_markets.odds_source", "fixture_markets.manual_odds_operator_member_id",
            "fixture_markets.manual_odds_command_id", "manual_fixture_registry.sport_code",
            "manual_fixture_commands.operator_member_id", "manual_fixture_commands.command_id",
            "manual_fixture_commands.fixture_id", "manual_fixture_commands.action",
            "manual_fixture_commands.canonical_request", "manual_fixture_commands.receipt",
            "manual_fixture_commands.recorded_at_utc");
    private final JdbcClient jdbc;
    private final TransactionTemplate snapshot;

    public ReleaseSchemaVerifier(DataSource writer) {
        this.jdbc = JdbcClient.create(writer);
        this.snapshot = new TransactionTemplate(new JdbcTransactionManager(writer));
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public void verify() {
        snapshot.executeWithoutResult(status -> checkRows());
    }

    private void checkRows() {
        if (jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version='11' AND type='SQL' AND success")
                .query(Integer.class).single() != 1) {
            throw new ReleaseMismatch("Flyway V11 성공 이력이 없습니다.");
        }
        var missing = new TreeSet<>(MANUAL_SCHEMA);
        missing.removeAll(jdbc.sql("""
                SELECT CONCAT(table_name, '.', column_name) FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name IN
                    ('leagues','teams','fixtures','fixture_markets','manual_fixture_registry','manual_fixture_commands')
                """).query(String.class).list());
        if (!missing.isEmpty()) {
            throw new ReleaseMismatch("V11 수동 경기 컬럼 누락: " + missing);
        }
        if (jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version='12' AND type='SQL' AND success")
                .query(Integer.class).single() != 1) throw new ReleaseMismatch("Flyway V12 성공 이력이 없습니다.");
        var scheduleColumns = jdbc.sql("""
                SELECT CONCAT(table_name,'.',column_name) FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name IN ('big_match_reservations','big_match_schedule_tasks')
                """).query(String.class).set();
        if (!scheduleColumns.containsAll(Set.of("big_match_reservations.fixture_id","big_match_reservations.revision",
                "big_match_reservations.starts_at_utc","big_match_reservations.ends_at_utc","big_match_reservations.operator_member_id",
                "big_match_schedule_tasks.fixture_id","big_match_schedule_tasks.revision","big_match_schedule_tasks.boundary",
                "big_match_schedule_tasks.operation","big_match_schedule_tasks.starts_at_utc","big_match_schedule_tasks.ends_at_utc",
                "big_match_schedule_tasks.pending","big_match_schedule_tasks.available_at_utc","big_match_schedule_tasks.claim_token"))) {
            throw new ReleaseMismatch("V12 빅매치 예약 또는 전송 컬럼 누락");
        }
        if (jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version='12.1' AND type='SQL' AND success")
                .query(Integer.class).single() != 1 || !scheduleColumns.containsAll(Set.of(
                        "big_match_reservations.published_at_utc", "big_match_reservations.publication_available_at_utc",
                        "big_match_reservations.publication_claim_token"))) {
            throw new ReleaseMismatch("V12.1 빅매치 반영 이력 또는 컬럼 누락");
        }
        var publicationIndex = jdbc.sql("""
                SELECT column_name FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name='big_match_reservations'
                AND index_name='ix_big_match_publication' ORDER BY seq_in_index
                """).query(String.class).list();
        if (!publicationIndex.equals(List.of("published_at_utc", "publication_available_at_utc", "fixture_id"))) {
            throw new ReleaseMismatch("V12.1 빅매치 반영 인덱스 누락 또는 순서 불일치");
        }
        if (jdbc.sql("SELECT COUNT(*) FROM manual_fixture_registry WHERE sport_code='soccer'")
                .query(Integer.class).single() != 1) {
            throw new ReleaseMismatch("manual_fixture_registry에 soccer 등록 행이 없습니다.");
        }

        if (jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version='13' AND type='SQL' AND success")
                .query(Integer.class).single() != 1 || jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                AND table_name='fixture_preview_tasks' AND column_name IN
                    ('task_id','fixture_id','round_no','kickoff_at_utc','edition','preview_stage','item','slot_utc',
                     'recovery_slot_utc','completed_at_utc','completion','request_id')
                """).query(Integer.class).single() != 12) {
            throw new ReleaseMismatch("V13 프리뷰 예약 이력 또는 컬럼 누락");
        }
        if (jdbc.sql("SELECT COUNT(*) FROM flyway_schema_history WHERE version='14' AND type='SQL' AND success")
                .query(Integer.class).single() != 1 || jdbc.sql("""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                AND table_name='team_emblems' AND column_name IN
                    ('team_id','png','sha256','fetched_at_utc','available_at_utc','claim_token')
                """).query(Integer.class).single() != 6) {
            throw new ReleaseMismatch("V14 팀 엠블럼 이력 또는 컬럼 누락");
        }
        var emblemIndex = jdbc.sql("""
                SELECT column_name FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name='team_emblems'
                AND index_name='ix_team_emblems_available' ORDER BY seq_in_index
                """).query(String.class).list();
        if (!emblemIndex.equals(List.of("available_at_utc", "team_id"))) {
            throw new ReleaseMismatch("V14 팀 엠블럼 작업 인덱스 누락 또는 순서 불일치");
        }
        if (!jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM flyway_schema_history WHERE version='15' AND type='SQL' AND success)
                   AND EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
                       AND table_name='members' AND column_name='is_operator' AND data_type='tinyint'
                       AND is_nullable='NO' AND column_default='0')
                   AND EXISTS (SELECT 1 FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
                       AND table_name='members' AND constraint_name='ck_members_is_operator' AND constraint_type='CHECK' AND enforced='YES')
                   AND NOT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE()
                       AND table_name='app_operator_policy')
                """).query(Boolean.class).single()) {
            throw new ReleaseMismatch("V15 회원 운영 권한 스키마 불일치");
        }
        if (!jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM flyway_schema_history WHERE version='16' AND type='SQL' AND success)
                    AND 2 = (SELECT COUNT(*) FROM leagues WHERE origin='STATPAL'
                        AND ((sport_code='basketball' AND src_league_id='nba')
                          OR (sport_code='american_football' AND src_league_id='nfl'))
                        AND selection_rule='TWO_WAY' AND result_basis='INCLUDING_OVERTIME' AND market_key='1501')
                """).query(Boolean.class).single()) {
            throw new ReleaseMismatch("NBA·NFL 리그 또는 연장 포함 승패 기준 불일치");
        }
        if (!jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM flyway_schema_history WHERE version='17' AND type='SQL' AND success)
                   AND EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
                       AND table_name='point_entries' AND column_name='entry_kind'
                       AND column_type='enum(''SIGNUP'',''STAKE'',''RETURN'',''REPLENISHMENT'')')
                   AND EXISTS (SELECT 1 FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
                       AND table_name='point_entries' AND constraint_name='ck_entry_amount'
                       AND constraint_type='CHECK' AND enforced='YES')
                """).query(Boolean.class).single()) {
            throw new ReleaseMismatch("V17 포인트 지급 원장 스키마 불일치");
        }
        if (!jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM flyway_schema_history WHERE version='18' AND type='SQL' AND success)
                   AND EXISTS (SELECT 1 FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
                       AND table_name='big_match_reservations' AND constraint_name='ck_big_match_window'
                       AND constraint_type='CHECK' AND enforced='YES')
                   AND NOT EXISTS (SELECT 1 FROM information_schema.table_constraints WHERE constraint_schema=DATABASE()
                       AND table_name='big_match_reservations' AND constraint_name='big_match_reservations_chk_2')
                """).query(Boolean.class).single()) {
            throw new ReleaseMismatch("V18 빅매치 예약 구간 제약 불일치");
        }
        if (!jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM flyway_schema_history WHERE version='19' AND type='SQL' AND success)
                   AND EXISTS (SELECT 1 FROM leagues WHERE origin='STATPAL' AND sport_code='hockey' AND src_league_id='nhl'
                       AND selection_rule='TWO_WAY' AND result_basis='INCLUDING_OVERTIME' AND market_key='1501')
                """).query(Boolean.class).single()) {
            throw new ReleaseMismatch("V19 NHL 리그 또는 연장·승부치기 포함 승패 기준 불일치");
        }
        var active = jdbc.sql("""
                SELECT CONVERT(src_league_id USING utf8mb4) AS external_id, selection_rule, result_basis,
                       CONVERT(market_key USING utf8mb4) AS market_key
                FROM leagues WHERE enabled AND sport_code='soccer' AND origin='STATPAL'
                """).query((row, index) -> {
                    String id = row.getString("external_id");
                    if (!"THREE_WAY".equals(row.getString("selection_rule"))
                            || !"REGULATION".equals(row.getString("result_basis"))
                            || !"1834".equals(row.getString("market_key"))) {
                        throw new ReleaseMismatch("StatPal 축구 대회 " + id + "의 시장 규칙이 출시 설정과 다릅니다.");
                    }
                    return id;
                }).list();
        if (active.size() != SOCCER_LEAGUES.size() || !SOCCER_LEAGUES.equals(Set.copyOf(active))) {
            throw new ReleaseMismatch("활성 StatPal 축구 대회 불일치: " + active);
        }
    }

    public static class ReleaseMismatch extends IllegalStateException {
        ReleaseMismatch(String reason) {
            super(reason);
        }
    }
}
